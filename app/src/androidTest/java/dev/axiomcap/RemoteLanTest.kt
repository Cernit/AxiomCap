package dev.axiomcap

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.net.Proxy
import java.net.URL
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RemoteLanTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as CapApp

    private suspend fun awaitRemote() {
        withTimeout(8000) {
            while (app.remote.busy) delay(20)
            app.remote.refresh()
        }
    }

    @Test fun deniedPermissionKeepsBothListenersClosed() = runBlocking(Dispatchers.Main) {
        assumeTrue(Build.VERSION.SDK_INT >= 37 && !app.lanAllowed())
        assertEquals(0, Bridge.invoke("remoteStatus").getInt("port"))
        app.remote.startLan()
        awaitRemote()
        assertEquals(0, app.remote.state.port)
        assertTrue(app.remote.issue.contains("局域网"))
    }

    // Connect back over the chosen address. Trust only this test window,
    // leaving the default hostname verifier and system trust store intact.
    private suspend fun postLan(state: RemoteState, token: String = "") = withContext(Dispatchers.IO) {
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain: Array<X509Certificate>, auth: String) = throw CertificateException()
            override fun checkServerTrusted(chain: Array<X509Certificate>, auth: String) {
                val leaf = chain.single()
                leaf.checkValidity()
                val hash = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
                if (hash.joinToString("") { "%02x".format(it) } != state.pin) throw CertificateException()
            }
        }
        val origin = "https://${state.lan.substringBefore('/')}:${state.port}"
        val pairing = token.isEmpty()
        val op = if (pairing) "pair" else "capabilities"
        val conn = URL("$origin/v1/$op").openConnection(Proxy.NO_PROXY) as HttpsURLConnection
        try {
            conn.sslSocketFactory = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }.socketFactory
            conn.connectTimeout = 3000
            conn.readTimeout = 3000
            conn.instanceFollowRedirects = false
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Origin", origin)
            if (!pairing) conn.setRequestProperty("Authorization", "Bearer $token")
            val args = if (pairing) json("client" to "web") else json()
            conn.outputStream.use { it.write(args.toString().toByteArray()) }
            val stream = if (conn.responseCode == 200) conn.inputStream else conn.errorStream
            Json(stream.bufferedReader().use { it.readText() })
        } finally {
            conn.disconnect()
        }
    }

    // Explicit opt-in for a test device on a trusted Wi-Fi or Ethernet link.
    // No incoming client is approved, even on the isolated test build.
    @Test fun lanWindowRotatesIdentityAndRejectsStaleClose() = runBlocking(Dispatchers.Main) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("testLan") == "true")
        val link = checkNotNull(app.lanLink())
        assertEquals(0, Bridge.invoke("remoteStatus").getInt("port"))
        val remote = app.remote
        try {
            remote.startLan()
            awaitRemote()
            val first = remote.state
            assertEquals(remote.issue, link.cidr, first.lan)
            assertTrue(first.pin.matches(Regex("[0-9a-f]{64}")))
            assertTrue(first.pairUntilMs in System.currentTimeMillis()..first.expiresMs)
            val pair = postLan(first)
            val token = pair.getString("token")
            awaitRemote()
            val peer = remote.state.peers.single { it.client == "web" }
            assertEquals(pair.getString("code"), peer.code)
            assertEquals(link.cidr.substringBefore('/'), peer.address)
            assertEquals("needs_device_action", postLan(first, token).str("error"))
            remote.revoke(peer)
            awaitRemote()
            assertEquals("unauthorized", postLan(first, token).str("error"))
            remote.openPairing()
            awaitRemote()
            assertEquals(first.expiresMs, remote.state.expiresMs)
            assertEquals(first.pin, remote.state.pin)
            remote.stop()
            awaitRemote()
            assertEquals(0, remote.state.port)
            remote.startLan()
            awaitRemote()
            val second = remote.state
            assertEquals(link.cidr, second.lan)
            assertNotEquals(first.pin, second.pin)
            remote.stop(first.window)
            awaitRemote()
            assertEquals(second.window, remote.state.window)
        } finally {
            remote.stop()
            awaitRemote()
            assertEquals(0, remote.state.port)
        }
    }
}
