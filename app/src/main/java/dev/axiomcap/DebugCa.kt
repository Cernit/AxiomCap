package dev.axiomcap

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.ByteArrayOutputStream
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Base64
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

internal class DebugCa(val certificate: X509Certificate) {
    val fingerprint = certificate.encoded.sha256()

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

    fun module(context: Context): ByteArray {
        certificate.checkValidity()
        val props =
            """
            id=axiomcap_ca
            name=AxiomCap HTTPS CA
            version=1.0
            versionCode=1
            author=AxiomCap
            description=Local HTTPS capture CA. SHA-256 $fingerprint. Remove after testing and reboot.
        """
                .trimIndent() + "\n"
        val script = context.assets.open("ca/install-ca.sh").use { it.readBytes() }
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            fun add(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
            add("module.prop", props.toByteArray())
            add("ca/$subjectHash.0", pem())
            add("post-fs-data.sh", script)
            add("service.sh", script)
        }
        return output.toByteArray()
    }

    companion object {
        private const val STORE = "AndroidKeyStore"
        private const val ALIAS = "dev.axiomcap.debug.ca"

        private fun store() = KeyStore.getInstance(STORE).apply { load(null) }

        // Only an explicit export may create or renew the device's debug CA.
        @Synchronized
        fun load(generate: Boolean = false): DebugCa? {
            val keys = store()
            val current = keys.getCertificate(ALIAS) as? X509Certificate
            if (current != null && current.basicConstraints >= 0) {
                if (!generate || current.notAfter.time > System.currentTimeMillis()) {
                    if (generate) current.checkValidity()
                    return DebugCa(current)
                }
            }
            if (!generate) return null

            val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, STORE)
            generator.initialize(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                    .build()
            )
            val pair = generator.generateKeyPair()
            val publicKey = Base64.getEncoder().encodeToString(pair.public.encoded)
            val der =
                Base64.getDecoder()
                    .decode(Bridge.invoke("cert", "Data" to publicKey).getString("DER"))
            val cert =
                CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream())
                    as X509Certificate
            cert.verify(pair.public)
            check(cert.basicConstraints >= 0) { "HTTPS 抓包证书无效" }
            // Replace the placeholder certificate, keeping the non-exportable private key.
            keys.setKeyEntry(ALIAS, pair.private, null, arrayOf(cert))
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
