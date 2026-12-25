package dev.axiomcap

import android.util.Base64
import java.math.BigInteger
import java.net.Proxy
import java.net.URL
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.junit.Assert.*

internal fun startTestRemote(app: CapApp, root: String = app.recordings.root,
    out: String = app.noBackupFilesDir.absolutePath): Int {
    // Always persist trust in the same place, even if a particular test
    // uses a separate scratch directory for the schema library.
    Bridge.invoke("remoteStatus", "Out" to app.noBackupFilesDir.absolutePath)
    return Bridge.invoke("remoteStart", "Path" to root, "Out" to out, "Data" to RemoteIdentity.encoded).getInt("port")
}

// Test-only, ephemeral client. Neither a reusable private key nor an
// alternate approval endpoint is shipped in the application.
internal class RemoteComputer(var host: String = "127.0.0.1") {
    private val keys = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()
    private val socketFactory = run {
        val name = X500Name("CN=Test")
        val now = System.currentTimeMillis()
        val leaf = JcaX509v3CertificateBuilder(name, BigInteger.ONE, Date(now - 60_000),
            Date(now + 3_600_000), name, keys.public)
            .addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.digitalSignature))
            .addExtension(Extension.extendedKeyUsage, false, ExtendedKeyUsage(KeyPurposeId.id_kp_clientAuth))
            .build(JcaContentSignerBuilder("SHA256withECDSA").build(keys.private))
        val store = KeyStore.getInstance("PKCS12").apply {
            load(null)
            setKeyEntry("computer", keys.private, charArrayOf(), arrayOf(JcaX509CertificateConverter().getCertificate(leaf)))
        }
        val factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        factory.init(store, charArrayOf())
        val pin = Base64.decode(RemoteIdentity.encoded, Base64.DEFAULT)
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain: Array<X509Certificate>, auth: String) = throw CertificateException()
            override fun checkServerTrusted(chain: Array<X509Certificate>, auth: String) {
                if (chain.size != 1 || !chain[0].publicKey.encoded.contentEquals(pin)) throw CertificateException()
                chain[0].checkValidity()
                chain[0].verify(chain[0].publicKey)
            }
        }
        SSLContext.getInstance("TLSv1.3").apply { init(factory.keyManagers, arrayOf(trust), null) }.socketFactory
    }
    var id = ""
        private set

    fun post(port: Int, operation: String, body: Json = json(), status: Int = 200): Json {
        val connection = URL("https://$host:$port/v1/$operation").openConnection(Proxy.NO_PROXY) as HttpsURLConnection
        return try {
            connection.sslSocketFactory = socketFactory
            connection.setHostnameVerifier { address, _ -> address == host }
            connection.connectTimeout = 5000
            connection.readTimeout = 12000
            connection.instanceFollowRedirects = false
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(body.toString().toByteArray()) }
            val actual = connection.responseCode
            val raw = (if (actual >= 400) connection.errorStream else connection.inputStream).bufferedReader().use { it.readText() }
            assertEquals("$operation $raw", status, actual)
            Json(raw)
        } finally {
            connection.disconnect()
        }
    }

    fun pair(port: Int, approve: Boolean = true) {
        val sha = MessageDigest.getInstance("SHA-256")
        val key = sha.digest(keys.public.encoded).joinToString("") { "%02x".format(it) }
        val nonce = ByteArray(32).also { SecureRandom().nextBytes(it) }
        sha.update("AxiomCap/pair/commit/v1$key".toByteArray())
        val response = post(port, "pair", json("name" to "Test PC", "commitment" to sha.digest(nonce).pluginData()))
        id = response.getString("request")
        val pending = post(port, "pair", json("request" to id, "nonce" to nonce.pluginData()))
        assertFalse(pending.has("code") || pending.has("token"))
        val peer = Bridge.invoke("remoteStatus").getJSONArray("peers").objects().single { it.str("id") == id }
        assertTrue(peer.str("code").matches(Regex("[0-9]{6}")))
        assertEquals("needs_device_action", post(port, "sessions_list", status = 403).str("error"))
        if (approve) Bridge.invoke("remoteApprove", "ID" to id)
    }

    fun revoke() {
        if (id.isNotEmpty()) {
            val peers = Bridge.invoke("remoteStatus").optJSONArray("peers")?.objects().orEmpty()
            if (peers.any { it.str("id") == id }) Bridge.invoke("remoteRevoke", "ID" to id)
        }
    }

    fun await(port: Int, op: String, query: Json, expected: (Json) -> Boolean): Json {
        repeat(150) {
            val result = post(port, op, query)
            if (expected(result)) return result
            Thread.sleep(40)
        }
        error("$op timed out")
    }
}
