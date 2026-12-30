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

private fun ByteArray.sha256Bytes() = MessageDigest.getInstance("SHA-256").digest(this)

private fun ByteArray.sha256() = sha256Bytes().hex()

internal enum class CaLocation(private val titleRes: Int) {
    SYSTEM(R.string.installed_in_system_store),
    USER(R.string.user_store_only),
    BOTH(R.string.installed_in_system_and_user_stores),
    DIFFERENT(R.string.same_name_different_certificate),
    ABSENT(R.string.absent_from_device_stores),
    UNKNOWN(R.string.cant_read_device_certificate_stores);

    val title get() = uiText(titleRes)
}

internal data class CertificateStatus(val ca: AxiomCapCa?, val location: CaLocation) {
    val installed
        get() =
            location == CaLocation.SYSTEM ||
                location == CaLocation.USER ||
                location == CaLocation.BOTH

    fun usable(now: Long = System.currentTimeMillis()): Boolean {
        val cert = ca?.certificate ?: return false
        return installed && now >= cert.notBefore.time && now < cert.notAfter.time
    }

    companion object {
        fun read(): CertificateStatus =
            try {
                val ca = AxiomCapCa.load()
                CertificateStatus(ca, ca?.deviceLocation() ?: CaLocation.ABSENT)
            } catch (_: Exception) {
                CertificateStatus(null, CaLocation.UNKNOWN)
            }
    }
}

internal class AxiomCapCa(val certificate: X509Certificate) {
    val fingerprint = certificate.encoded.sha256()

    // Older exports covered 30 days plus one hour of clock skew.
    val legacyLifetime =
        certificate.notAfter.time - certificate.notBefore.time <= TimeUnit.DAYS.toMillis(31)

    // Older exports used CN=AxiomCap Debug CA before renaming to AxiomCapCa.
    val legacySubject = certificate.subjectX500Principal.name != EXPECTED_SUBJECT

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

    // Builds the standalone system CA Magisk/KernelSU/APatch module (no Zygisk payload).
    fun caModule(context: Context): ByteArray {
        certificate.checkValidity()
        val description =
            uiText(R.string.ca_module_description)
                .replace(Regex("[\\r\\n]+"), " ")
                .trim()
        val props =
            """
            id=$CA_MODULE_ID
            name=AxiomCap CA
            version=$CA_MODULE_VERSION
            versionCode=$CA_MODULE_VERSION_CODE
            author=AxiomCap
            description=$description
        """
                .trimIndent() + "\n"
        val installScript = context.assets.open("ca/install-ca.sh").use { it.readBytes() }
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            fun add(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
            add("module.prop", props.toByteArray(Charsets.UTF_8))
            add("ca/$subjectHash.0", pem())
            add("post-fs-data.sh", installScript)
            add("service.sh", installScript)
        }
        return output.toByteArray()
    }

    companion object {
        const val CA_MODULE_ID = "axiomcap_ca"
        const val CA_MODULE_VERSION = "1.0.0"
        const val CA_MODULE_VERSION_CODE = 100
        const val EXPECTED_SUBJECT = "CN=AxiomCapCa"
        private const val STORE = "AndroidKeyStore"
        private const val DEFAULT_ALIAS = "dev.axiomcap.ca"
        private const val DEFAULT_LEGACY_ALIAS = "dev.axiomcap.debug.ca"

        @Volatile private var alias = DEFAULT_ALIAS
        @Volatile private var legacyAlias = DEFAULT_LEGACY_ALIAS
        @Volatile private var issuingPair: KeyPair? = null
        private val signingKeyLock = Any()
        @Volatile private var cachedKeyHash: ByteArray? = null
        @Volatile private var cachedSigningKey: PrivateKey? = null

        private fun store() = KeyStore.getInstance(STORE).apply { load(null) }

        private fun clearSigningKeyCache() = synchronized(signingKeyLock) {
            cachedKeyHash = null
            cachedSigningKey = null
        }

        @Synchronized
        internal fun <T> withAliasesForTest(alias: String, legacyAlias: String, block: () -> T): T {
            val prevAlias = this.alias
            val prevLegacyAlias = this.legacyAlias
            this.alias = alias
            this.legacyAlias = legacyAlias
            clearSigningKeyCache()
            return try {
                block()
            } finally {
                this.alias = prevAlias
                this.legacyAlias = prevLegacyAlias
                clearSigningKeyCache()
            }
        }

        private fun KeyStore.caAt(alias: String) =
            (getCertificate(alias) as? X509Certificate)
                ?.takeIf { it.basicConstraints >= 0 }
                ?.let(::AxiomCapCa)

        @Synchronized
        fun load(): AxiomCapCa? {
            val keys = store()
            return keys.caAt(alias) ?: keys.caAt(legacyAlias)
        }

        // Only an explicit export may create or renew the device's AxiomCapCa.
        @Synchronized
        fun <T> export(write: (AxiomCapCa) -> T): T {
            val keys = store()
            val targetAlias = alias
            val current = keys.caAt(targetAlias)
            val cert = current?.certificate
            val pair =
                if (cert != null && cert.notAfter.time > System.currentTimeMillis()) {
                    cert.checkValidity()
                    if (!current.legacyLifetime && !current.legacySubject) return write(current)
                    // Keep the signing key so an active session can finish.
                    KeyPair(cert.publicKey, keys.getKey(targetAlias, null) as PrivateKey)
                } else generateKeyPair(targetAlias)

            val ca = issue(pair)
            // A failed write must leave any previously working certificate in place.
            val result = write(ca)
            keys.setKeyEntry(targetAlias, pair.private, null, arrayOf(ca.certificate))
            clearSigningKeyCache()
            return result
        }

        private fun generateKeyPair(targetAlias: String): KeyPair {
            val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, STORE)
            generator.initialize(
                KeyGenParameterSpec.Builder(targetAlias, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                    .build()
            )
            return generator.generateKeyPair()
        }

        private fun issue(pair: KeyPair): AxiomCapCa {
            issuingPair = pair
            return try {
                val publicKey = Base64.getEncoder().encodeToString(pair.public.encoded)
                val der =
                    Base64.getDecoder()
                        .decode(Bridge.invoke("cert", "Data" to publicKey).getString("DER"))
                val cert =
                    CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream())
                        as X509Certificate
                cert.verify(pair.public)
                check(cert.basicConstraints >= 0) { uiText(R.string.invalid_https_capture_certificate) }
                AxiomCapCa(cert)
            } finally {
                issuingPair = null
            }
        }

        private fun signingKey(publicKeyHash: ByteArray, bypassCache: Boolean = false): PrivateKey {
            issuingPair?.let { pair ->
                if (pair.public.encoded.sha256Bytes().contentEquals(publicKeyHash)) {
                    return pair.private
                }
            }
            if (!bypassCache) {
                val h = cachedKeyHash
                val k = cachedSigningKey
                if (h != null && k != null && h.contentEquals(publicKeyHash)) {
                    return k
                }
            }
            synchronized(signingKeyLock) {
                if (!bypassCache) {
                    val h = cachedKeyHash
                    val k = cachedSigningKey
                    if (h != null && k != null && h.contentEquals(publicKeyHash)) {
                        return k
                    }
                }
                val keys = store()
                for (candidate in listOf(alias, legacyAlias)) {
                    val ca = keys.caAt(candidate) ?: continue
                    if (ca.certificate.publicKey.encoded.sha256Bytes().contentEquals(publicKeyHash)) {
                        val key = keys.getKey(candidate, null) as? PrivateKey
                        if (key != null) {
                            cachedKeyHash = publicKeyHash.copyOf()
                            cachedSigningKey = key
                            return key
                        }
                    }
                }
            }
            error(uiText(R.string.https_capture_certificate_signature_unavailable))
        }

        fun signDigest(publicKeyHash: ByteArray, digest: ByteArray): ByteArray {
            require(publicKeyHash.size == 32 && digest.size == 32)
            fun signWith(key: PrivateKey): ByteArray =
                Signature.getInstance("NONEwithECDSA").run {
                    initSign(key)
                    update(digest)
                    sign()
                }
            val key = signingKey(publicKeyHash)
            return try {
                signWith(key)
            } catch (first: Exception) {
                // Reload from AndroidKeyStore once in case the cached handle was invalidated.
                clearSigningKeyCache()
                val refreshed = try {
                    signingKey(publicKeyHash, bypassCache = true)
                } catch (_: Exception) {
                    throw first
                }
                signWith(refreshed)
            }
        }
    }
}
