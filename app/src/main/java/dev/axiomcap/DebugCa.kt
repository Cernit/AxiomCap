package dev.axiomcap

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.ByteArrayOutputStream
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

private fun ByteArray.sha256() = MessageDigest.getInstance("SHA-256").digest(this).hex()

internal enum class CaLocation(val title: String) {
    SYSTEM("已安装到系统证书库"),
    USER("仅安装到用户证书库"),
    BOTH("系统和用户证书库均已安装"),
    DIFFERENT("同名证书与当前证书不符"),
    ABSENT("未在设备证书库中检测到"),
    UNKNOWN("无法读取设备证书库"),
}

internal data class CertificateStatus(val ca: DebugCa?, val location: CaLocation) {
    val installed
        get() =
            location == CaLocation.SYSTEM ||
                location == CaLocation.USER ||
                location == CaLocation.BOTH

    fun usable(now: Long = System.currentTimeMillis()): Boolean {
        val cert = ca?.certificate ?: return false
        return installed && now >= cert.notBefore.time && now < cert.notAfter.time
    }

    val summary: String
        get() =
            when {
                location == CaLocation.UNKNOWN -> "无法检测"
                location == CaLocation.DIFFERENT -> "证书不匹配"
                !installed -> "未安装"
                !usable() -> "证书无效"
                else -> "已安装"
            }

    companion object {
        fun read(): CertificateStatus =
            try {
                val ca = DebugCa.load()
                CertificateStatus(ca, ca?.deviceLocation() ?: CaLocation.ABSENT)
            } catch (_: Exception) {
                CertificateStatus(null, CaLocation.UNKNOWN)
            }
    }
}

internal fun interface ZygiskPayloadProvider {
    fun payloads(): Map<String, ByteArray>
}

internal class BundledZygiskPayloadProvider(private val context: Context) : ZygiskPayloadProvider {
    override fun payloads(): Map<String, ByteArray> {
        val entries = context.assets.list("zygisk-unpin").orEmpty()
            .filter { it in SUPPORTED_ZYGISK_FILES }
            .sorted()
        check(entries.isNotEmpty()) { "缺少 Zygisk 模块组件" }
        return linkedMapOf<String, ByteArray>().apply {
            for (name in entries) {
                put("zygisk/$name", context.assets.open("zygisk-unpin/$name").use { it.readBytes() })
                val abi = name.removeSuffix(".so")
                val lsplantAsset = "zygisk-unpin/lib/$abi/liblsplant.so"
                runCatching {
                    context.assets.open(lsplantAsset).use { it.readBytes() }
                }.onSuccess { bytes ->
                    put("lib/$abi/liblsplant.so", bytes)
                }
            }
        }
    }

    companion object {
        private val SUPPORTED_ZYGISK_FILES = setOf("arm64-v8a.so", "x86_64.so", "armeabi-v7a.so")
    }
}

internal class DebugCa(val certificate: X509Certificate) {
    val fingerprint = certificate.encoded.sha256()

    // Older exports covered 30 days plus one hour of clock skew.
    val legacyLifetime =
        certificate.notAfter.time - certificate.notBefore.time <= TimeUnit.DAYS.toMillis(31)

    // Android's X509_NAME_hash_old is the low 32 bits of MD5 in little-endian
    // order. It is a file index only, never evidence that a CA matches.
    val subjectHash =
        MessageDigest.getInstance("MD5")
            .digest(certificate.subjectX500Principal.encoded)
            .take(4)
            .reversed()
            .toByteArray()
            .hex()

    fun location(store: KeyStore): CaLocation {
        var system = false
        var user = false
        var different = false
        val aliases = store.aliases()
        if (!aliases.hasMoreElements()) return CaLocation.UNKNOWN
        for (alias in aliases) {
            if (!alias.substringAfter(':').startsWith("$subjectHash.")) continue
            val other = store.getCertificate(alias) as? X509Certificate ?: continue
            if (certificate.encoded.contentEquals(other.encoded)) {
                when (alias.substringBefore(':')) {
                    "system" -> system = true
                    "user" -> user = true
                    else -> return CaLocation.UNKNOWN
                }
            } else if (certificate.subjectX500Principal == other.subjectX500Principal) {
                different = true
            }
        }
        return when {
            system && user -> CaLocation.BOTH
            system -> CaLocation.SYSTEM
            user -> CaLocation.USER
            different -> CaLocation.DIFFERENT
            else -> CaLocation.ABSENT
        }
    }

    fun deviceLocation(): CaLocation =
        try {
            location(KeyStore.getInstance("AndroidCAStore").apply { load(null) })
        } catch (_: Exception) {
            CaLocation.UNKNOWN
        }

    val encoded: String
        get() = Base64.getEncoder().encodeToString(certificate.encoded)

    fun pem(): ByteArray {
        val body = encoded.chunked(64).joinToString("\n")
        return "-----BEGIN CERTIFICATE-----\n$body\n-----END CERTIFICATE-----\n".toByteArray()
    }

    fun module(
        context: Context,
        provider: ZygiskPayloadProvider = BundledZygiskPayloadProvider(context),
    ): ByteArray {
        certificate.checkValidity()
        val description =
            context
                .getString(R.string.ca_module_description)
                .replace(Regex("[\\r\\n]+"), " ")
                .trim()
        val props =
            """
            id=axiomcap_ca
            name=AxiomCap HTTPS & SSL Unpinning
            version=$AXIOM_MODULE_VERSION
            versionCode=$AXIOM_MODULE_VERSION_CODE
            author=AxiomCap
            description=$description
        """
                .trimIndent() + "\n"
        val installScript = context.assets.open("ca/install-ca.sh").use { it.readBytes() }
        val uninstallScript = context.assets.open("ca/uninstall-module.sh").use { it.readBytes() }
        val zygiskPayloads = provider.payloads()
        check(zygiskPayloads.isNotEmpty()) { "缺少 Zygisk 模块组件" }
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            fun add(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
            add("module.prop", props.toByteArray(Charsets.UTF_8))
            add("ca/$subjectHash.0", pem())
            add("ca/ca_bundled.der", certificate.encoded)
            add("post-fs-data.sh", installScript)
            add("service.sh", installScript)
            add("uninstall.sh", uninstallScript)
            for ((file, bytes) in zygiskPayloads.toSortedMap()) {
                val entryPath = if ('/' in file) file else "zygisk/$file"
                require(entryPath.matches(ALLOWED_MODULE_BIN_REGEX)) { "无效的模块组件名：$file" }
                add(entryPath, bytes)
            }
        }
        return output.toByteArray()
    }

    companion object {
        const val AXIOM_MODULE_VERSION = "2.1.0"
        const val AXIOM_MODULE_VERSION_CODE = 210
        private val ALLOWED_MODULE_BIN_REGEX =
            Regex("^(zygisk/[a-z0-9_-]+\\.so|lib/[a-z0-9_-]+/liblsplant\\.so)$")
        private const val STORE = "AndroidKeyStore"
        private const val ALIAS = "dev.axiomcap.debug.ca"

        private fun store() = KeyStore.getInstance(STORE).apply { load(null) }

        private fun KeyStore.currentCa() =
            (getCertificate(ALIAS) as? X509Certificate)
                ?.takeIf { it.basicConstraints >= 0 }
                ?.let(::DebugCa)

        @Synchronized fun load(): DebugCa? = store().currentCa()

        // Only an explicit export may create or renew the device's debug CA.
        @Synchronized
        fun <T> export(write: (DebugCa) -> T): T {
            val keys = store()
            val current = keys.currentCa()
            val cert = current?.certificate
            val pair =
                if (cert != null && cert.notAfter.time > System.currentTimeMillis()) {
                    cert.checkValidity()
                    if (!current.legacyLifetime) return write(current)
                    // Keep the signing key so an active session can finish.
                    KeyPair(cert.publicKey, keys.getKey(ALIAS, null) as PrivateKey)
                } else generateKeyPair()

            val ca = issue(pair)
            // A failed write must leave a working legacy certificate in place.
            val result = write(ca)
            keys.setKeyEntry(ALIAS, pair.private, null, arrayOf(ca.certificate))
            return result
        }

        private fun generateKeyPair(): KeyPair {
            val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, STORE)
            generator.initialize(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                    .build()
            )
            return generator.generateKeyPair()
        }

        private fun issue(pair: KeyPair): DebugCa {
            val publicKey = Base64.getEncoder().encodeToString(pair.public.encoded)
            val der =
                Base64.getDecoder()
                    .decode(Bridge.invoke("cert", "Data" to publicKey).getString("DER"))
            val cert =
                CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream())
                    as X509Certificate
            cert.verify(pair.public)
            check(cert.basicConstraints >= 0) { "HTTPS 抓包证书无效" }
            return DebugCa(cert)
        }

        fun signDigest(digest: ByteArray): ByteArray {
            require(digest.size == 32)
            val key = store().getKey(ALIAS, null) as PrivateKey
            return Signature.getInstance("NONEwithECDSA").run {
                initSign(key)
                update(digest)
                sign()
            }
        }
    }
}
