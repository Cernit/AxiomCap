package dev.axiomcap

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.IOException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.UUID
import java.util.zip.ZipInputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AxiomCapCaKeystoreTest {
    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun withIsolatedAliases(block: (alias: String, legacyAlias: String) -> Unit) {
        val suffix = UUID.randomUUID().toString().replace("-", "").take(12)
        val alias = "dev.axiomcap.test.ca.$suffix"
        val legacyAlias = "dev.axiomcap.test.legacy.$suffix"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        try {
            AxiomCapCa.withAliasesForTest(alias, legacyAlias) {
                block(alias, legacyAlias)
            }
        } finally {
            runCatching { store.deleteEntry(alias) }
            runCatching { store.deleteEntry(legacyAlias) }
        }
    }

    @Test
    fun freshExportAndRetryAfterFailureSucceedWithoutLegacyKey() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withIsolatedAliases { _, _ ->
            assertNull(AxiomCapCa.load())

            // A failed write leaves a non-CA dummy keypair at alias, which load() must ignore.
            assertThrows(IOException::class.java) {
                AxiomCapCa.export { throw IOException("simulated write failure") }
            }
            assertNull(AxiomCapCa.load())

            // Exporting again generates/issues cleanly and commits the CA cert.
            val moduleBytes = AxiomCapCa.export { it.caModule(context) }
            val loaded = AxiomCapCa.load()
            assertNotNull(loaded)
            loaded!!
            assertEquals(AxiomCapCa.EXPECTED_SUBJECT, loaded.certificate.subjectX500Principal.name)
            assertEquals(0, loaded.certificate.basicConstraints)
            loaded.certificate.verify(loaded.certificate.publicKey)

            val entries = buildMap {
                ZipInputStream(moduleBytes.inputStream()).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        put(entry.name, zip.readBytes())
                    }
                }
            }
            assertArrayEquals(loaded.pem(), entries.getValue("ca/${loaded.subjectHash}.0"))
        }
    }

    @Test
    fun migratingFromLegacyAliasSignsNewKeyAndKeepsLegacyKeyUsable() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString().replace("-", "").take(12)
        val newAlias = "dev.axiomcap.test.ca.$suffix"
        val legacyAlias = "dev.axiomcap.test.legacy.$suffix"
        val unusedAlias = "dev.axiomcap.test.unused.$suffix"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        try {
            // 1. Seed a valid CA certificate under legacyAlias (simulating pre-rename install).
            val legacyCa =
                AxiomCapCa.withAliasesForTest(legacyAlias, unusedAlias) {
                    AxiomCapCa.export { it }
                }

            // 2. Switch to newAlias + legacyAlias (upgrade state: legacyAlias has CA, newAlias absent).
            AxiomCapCa.withAliasesForTest(newAlias, legacyAlias) {
                assertEquals(legacyCa.fingerprint, AxiomCapCa.load()?.fingerprint)

                // A failed export must leave legacyAlias active (even though newAlias now has a dummy key).
                assertThrows(IOException::class.java) {
                    AxiomCapCa.export { throw IOException("simulated write failure") }
                }
                assertEquals(legacyCa.fingerprint, AxiomCapCa.load()?.fingerprint)

                // Exporting the system CA module must sign the new keypair (not legacyAlias) and succeed.
                val moduleBytes = AxiomCapCa.export { it.caModule(context) }
                val migratedCa = AxiomCapCa.load()!!
                assertNotEquals(legacyCa.fingerprint, migratedCa.fingerprint)
                assertFalse(
                    legacyCa.certificate.publicKey.encoded.contentEquals(
                        migratedCa.certificate.publicKey.encoded
                    )
                )
                assertEquals(AxiomCapCa.EXPECTED_SUBJECT, migratedCa.certificate.subjectX500Principal.name)
                migratedCa.certificate.verify(migratedCa.certificate.publicKey)

                val entries = buildMap {
                    ZipInputStream(moduleBytes.inputStream()).use { zip ->
                        while (true) {
                            val entry = zip.nextEntry ?: break
                            put(entry.name, zip.readBytes())
                        }
                    }
                }
                assertArrayEquals(migratedCa.pem(), entries.getValue("ca/${migratedCa.subjectHash}.0"))

                // 3. Both legacyAlias (for an active capture session) and newAlias remain signable by key hash.
                val digest = ByteArray(32) { (it * 7 + 3).toByte() }
                for (ca in listOf(legacyCa, migratedCa)) {
                    val pubEncoded = ca.certificate.publicKey.encoded
                    val sig = AxiomCapCa.signDigest(sha256(pubEncoded), digest)
                    val verified =
                        Signature.getInstance("NONEwithECDSA").run {
                            initVerify(ca.certificate.publicKey)
                            update(digest)
                            verify(sig)
                        }
                    assertTrue("signature should verify against matching CA public key", verified)

                    // End-to-end JNI/Go cert issuance also selects the matching key by public key hash.
                    val pubB64 = Base64.getEncoder().encodeToString(pubEncoded)
                    val der =
                        Base64.getDecoder()
                            .decode(Bridge.invoke("cert", "Data" to pubB64).getString("DER"))
                    val reissued =
                        CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream())
                            as X509Certificate
                    reissued.verify(ca.certificate.publicKey)
                }

                // 4. Unknown public key hash is rejected rather than signed with an unrelated key.
                val unknownKeyHash = ByteArray(32) { 0x5a }
                assertThrows(IllegalStateException::class.java) {
                    AxiomCapCa.signDigest(unknownKeyHash, digest)
                }
            }
        } finally {
            runCatching { store.deleteEntry(newAlias) }
            runCatching { store.deleteEntry(legacyAlias) }
            runCatching { store.deleteEntry(unusedAlias) }
        }
    }
}
