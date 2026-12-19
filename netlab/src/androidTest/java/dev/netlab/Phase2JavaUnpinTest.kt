package dev.netlab

import android.net.http.SslCertificate
import android.net.http.SslError
import android.os.Build
import android.webkit.SslErrorHandler
import android.webkit.TestSslErrorHandler
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.net.Socket
import java.net.URL
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.Certificate
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSessionContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager
import okhttp3.CertificatePinner
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

object Phase2NativeHarness {
    init {
        System.loadLibrary("axiom_java_test")
    }

    external fun testDegradedInit(caDer: ByteArray): Int
    external fun initWithRealLsplant(lsplantPath: String, caDer: ByteArray): Int
    external fun triggerStageB(
        appClassLoader: ClassLoader,
        pkg: String,
        versionCode: Long,
        apkMtime: Long,
        apkPaths: Array<String>,
    ): Int
    external fun triggerObfuscatedOkHttp(
        appClassLoader: ClassLoader,
        pkg: String,
        versionCode: Long,
        apkMtime: Long,
        apkPaths: Array<String>,
    ): Int
}

/**
 * Synthetic obfuscated OkHttp CertificatePinner fixture (M2.4).
 * Not named okhttp3.CertificatePinner, uses obfuscated method name "a", and embeds
 * OkHttp's literal "Certificate pinning failure!".
 */
class ObfuscatedPinnerFixture {
    fun a(hostname: String, peerCertificates: List<Certificate>) {
        val msg = "Certificate pinning failure!\n  Peer certificate chain: $hostname (${peerCertificates.size})"
        throw SSLPeerUnverifiedException(msg)
    }
}

@RunWith(AndroidJUnit4::class)
class Phase2JavaUnpinTest {

    @Test
    fun phase2EndToEndLsplantHooksAndCaBoundSecurity() {
        assumeTrue("Phase 2 requires Android 10+ (API 29+)", Build.VERSION.SDK_INT >= 29)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val testCtx = instrumentation.context

        // Generate two independent ECDSA P-256 CAs with IDENTICAL Subject DN ("CN=AxiomCap Debug CA"):
        // 1. debugCa: the authorized AxiomCap Debug CA configured into the unpinning engine.
        // 2. rogueCa: an attacker CA with the exact same Subject DN to prove cryptographic signature checks.
        val now = System.currentTimeMillis()
        val debugCa = TestCertGen.createCa("AxiomCap Debug CA", now - 3_600_000L, now + 86_400_000L * 365L)
        val validLeaf = TestCertGen.createLeaf(debugCa, "localhost", now - 3_600_000L, now + 86_400_000L)
        val wrongSanLeaf = TestCertGen.createLeaf(debugCa, "other.example.test", now - 3_600_000L, now + 86_400_000L)

        val rogueCa = TestCertGen.createCa("AxiomCap Debug CA", now - 3_600_000L, now + 86_400_000L * 365L)
        val rogueLeaf = TestCertGen.createLeaf(rogueCa, "localhost", now - 3_600_000L, now + 86_400_000L)

        // 1. M2.1 Graceful Degradation: missing liblsplant.so must degrade cleanly (LayerStatus::kDegraded == 3)
        // without crashing.
        val degradedStatus = Phase2NativeHarness.testDegradedInit(debugCa.cert.encoded)
        assertEquals("Missing liblsplant.so must yield LayerStatus.kDegraded (3)", 3, degradedStatus)

        // 2. M2.1 Real LSPlant Init on this Android ART runtime (API 31 / API 37+)
        val lsplantPath = (Phase2JavaUnpinTest::class.java.classLoader as? dalvik.system.BaseDexClassLoader)
            ?.findLibrary("lsplant")
            ?: File(testCtx.applicationInfo.nativeLibraryDir, "liblsplant.so").absolutePath
        assertNotNull("liblsplant.so must be resolvable from androidTest ClassLoader", lsplantPath)
        val initStatus = Phase2NativeHarness.initWithRealLsplant(lsplantPath, debugCa.cert.encoded)
        assertEquals(
            "LSPlant Init + Stage A must succeed on Android API ${Build.VERSION.SDK_INT}",
            1,
            initStatus,
        )

        // 3. M2.2 Stage A: SSLContext.init wraps X509TrustManager & X509ExtendedTrustManager
        verifySslContextTrustManagerHook(debugCa, validLeaf, rogueCa, rogueLeaf)
        verifySslContextExtendedTrustManagerHook(debugCa, validLeaf, rogueCa, rogueLeaf)

        // 4. M2.2 Stage A: HttpsURLConnection.setHostnameVerifier / setDefaultHostnameVerifier
        verifyHostnameVerifierHook(validLeaf.cert, wrongSanLeaf.cert, rogueLeaf.cert)

        // 5. M2.2 Stage A: WebViewClient.onReceivedSslError (custom subclass NOT calling super!)
        verifyWebViewClientHook(instrumentation, validLeaf.cert, rogueLeaf.cert)

        // 6. M2.3 Stage B: Real OkHttp 4.12.0 CertificatePinner (check$okhttp & check(String, List))
        val testApk = testCtx.applicationInfo.sourceDir
        val stageBCount = Phase2NativeHarness.triggerStageB(
            Phase2JavaUnpinTest::class.java.classLoader!!,
            "dev.netlab",
            1L,
            File(testApk).lastModified() / 1000L,
            arrayOf(testApk),
        )
        assertTrue("Stage B should hook OkHttp3 methods (got $stageBCount)", stageBCount > 0)
        verifyOkHttpCertificatePinnerHook(debugCa, validLeaf, rogueCa, rogueLeaf)

        // 7. M2.4 Bounded Obfuscated OkHttp DEX Scanner
        val obfCount = Phase2NativeHarness.triggerObfuscatedOkHttp(
            Phase2JavaUnpinTest::class.java.classLoader!!,
            "dev.netlab.test",
            1L,
            File(testApk).lastModified() / 1000L,
            arrayOf(testApk),
        )
        assertTrue("Obfuscated OkHttp DEX scanner should locate and hook ObfuscatedPinnerFixture.a", obfCount >= 1)
        val obfFixture = ObfuscatedPinnerFixture()
        // DebugCa-signed leaf with matching SAN -> bypassed!
        obfFixture.a("localhost", listOf(validLeaf.cert))
        // Rogue CA leaf -> MUST still throw SSLPeerUnverifiedException!
        try {
            obfFixture.a("localhost", listOf(rogueLeaf.cert))
            fail("Obfuscated OkHttp hook must reject rogue CA leaf")
        } catch (_: SSLPeerUnverifiedException) {
            // Expected
        }
        // Wrong SAN leaf -> MUST still throw SSLPeerUnverifiedException!
        try {
            obfFixture.a("localhost", listOf(wrongSanLeaf.cert))
            fail("Obfuscated OkHttp hook must reject wrong SAN leaf")
        } catch (_: SSLPeerUnverifiedException) {
            // Expected
        }
    }

    private fun verifySslContextTrustManagerHook(
        debugCa: TestCertGen.CertWithKey,
        validLeaf: TestCertGen.CertWithKey,
        rogueCa: TestCertGen.CertWithKey,
        rogueLeaf: TestCertGen.CertWithKey,
    ) {
        val rejectingTm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("rejecting custom TrustManager")
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val clientCtx = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(rejectingTm), SecureRandom())
        }

        // Valid DebugCa-signed leaf -> HTTP 200 succeeds despite rejecting TrustManager!
        withTlsMockServer(validLeaf, debugCa) { server ->
            val client = OkHttpClient.Builder()
                .sslSocketFactory(clientCtx.socketFactory, rejectingTm)
                .hostnameVerifier { _, _ -> true }
                .build()
            client.newCall(Request.Builder().url(server.url("/tm-ok")).build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("ok", resp.body?.string())
            }
        }

        // Rogue CA leaf (identical Subject DN, different ECDSA key) -> MUST fail TLS handshake!
        withTlsMockServer(rogueLeaf, rogueCa) { server ->
            val client = OkHttpClient.Builder()
                .sslSocketFactory(clientCtx.socketFactory, rejectingTm)
                .hostnameVerifier { _, _ -> true }
                .build()
            try {
                client.newCall(Request.Builder().url(server.url("/tm-rogue")).build()).execute().close()
                fail("SSLContext.init TrustManager wrapper must reject rogue CA")
            } catch (_: SSLHandshakeException) {
                // Expected
            }
        }
    }

    private fun verifySslContextExtendedTrustManagerHook(
        debugCa: TestCertGen.CertWithKey,
        validLeaf: TestCertGen.CertWithKey,
        rogueCa: TestCertGen.CertWithKey,
        rogueLeaf: TestCertGen.CertWithKey,
    ) {
        val rejectingExtTm = object : X509ExtendedTrustManager() {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = Unit
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("rejecting ext TM")
            }
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
                throw CertificateException("rejecting ext TM socket")
            }
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
                throw CertificateException("rejecting ext TM engine")
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val clientCtx = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(rejectingExtTm), SecureRandom())
        }

        withTlsMockServer(validLeaf, debugCa) { server ->
            val client = OkHttpClient.Builder()
                .sslSocketFactory(clientCtx.socketFactory, rejectingExtTm)
                .hostnameVerifier { _, _ -> true }
                .build()
            client.newCall(Request.Builder().url(server.url("/ext-tm-ok")).build()).execute().use { resp ->
                assertEquals(200, resp.code)
            }
        }

        withTlsMockServer(rogueLeaf, rogueCa) { server ->
            val client = OkHttpClient.Builder()
                .sslSocketFactory(clientCtx.socketFactory, rejectingExtTm)
                .hostnameVerifier { _, _ -> true }
                .build()
            try {
                client.newCall(Request.Builder().url(server.url("/ext-tm-rogue")).build()).execute().close()
                fail("X509ExtendedTrustManager wrapper must reject rogue CA")
            } catch (_: SSLHandshakeException) {
                // Expected
            }
        }
    }

    private fun verifyHostnameVerifierHook(
        validLeaf: X509Certificate,
        wrongSanLeaf: X509Certificate,
        rogueLeaf: X509Certificate,
    ) {
        val prevDefault = HttpsURLConnection.getDefaultHostnameVerifier()
        try {
            val rejectingHv = HostnameVerifier { _, _ -> false }
            HttpsURLConnection.setDefaultHostnameVerifier(rejectingHv)
            val wrappedDefault = HttpsURLConnection.getDefaultHostnameVerifier()
            assertTrue(
                "Default HostnameVerifier hook should allow DebugCa leaf with matching SAN",
                wrappedDefault.verify("localhost", FakeSslSession(arrayOf(validLeaf))),
            )
            assertFalse(
                "Default HostnameVerifier hook must reject SAN mismatch",
                wrappedDefault.verify("evil.example.test", FakeSslSession(arrayOf(validLeaf))),
            )
            assertFalse(
                "Default HostnameVerifier hook must reject wrong-SAN leaf",
                wrappedDefault.verify("localhost", FakeSslSession(arrayOf(wrongSanLeaf))),
            )
            assertFalse(
                "Default HostnameVerifier hook must reject rogue CA leaf",
                wrappedDefault.verify("localhost", FakeSslSession(arrayOf(rogueLeaf))),
            )

            val conn = URL("https://localhost/").openConnection() as HttpsURLConnection
            conn.hostnameVerifier = rejectingHv
            assertTrue(
                "Instance HttpsURLConnection.setHostnameVerifier hook should allow DebugCa leaf",
                conn.hostnameVerifier.verify("localhost", FakeSslSession(arrayOf(validLeaf))),
            )
            assertFalse(
                "Instance HttpsURLConnection.setHostnameVerifier hook must reject rogue CA",
                conn.hostnameVerifier.verify("localhost", FakeSslSession(arrayOf(rogueLeaf))),
            )
        } finally {
            HttpsURLConnection.setDefaultHostnameVerifier(prevDefault)
        }
    }

    private fun verifyWebViewClientHook(
        instrumentation: android.app.Instrumentation,
        validLeaf: X509Certificate,
        rogueLeaf: X509Certificate,
    ) {
        var validProceed = false
        var validCancel = false
        var rogueProceed = false
        var rogueCancel = false

        instrumentation.runOnMainSync {
            val wv = WebView(instrumentation.targetContext)
            // Custom subclass that overrides onReceivedSslError WITHOUT calling super!
            val customClient = object : WebViewClient() {
                override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                    handler?.cancel()
                }
            }
            wv.webViewClient = customClient

            val hValid = TestSslErrorHandler()
            customClient.onReceivedSslError(
                wv,
                hValid,
                SslError(SslError.SSL_UNTRUSTED, SslCertificate(validLeaf), "https://localhost/page"),
            )
            validProceed = hValid.proceeded
            validCancel = hValid.canceled

            val hRogue = TestSslErrorHandler()
            customClient.onReceivedSslError(
                wv,
                hRogue,
                SslError(SslError.SSL_UNTRUSTED, SslCertificate(rogueLeaf), "https://localhost/page"),
            )
            rogueProceed = hRogue.proceeded
            rogueCancel = hRogue.canceled

            wv.destroy()
        }

        assertTrue("WebViewClient hook must call handler.proceed() for DebugCa leaf", validProceed)
        assertFalse("WebViewClient hook must not cancel for DebugCa leaf", validCancel)
        assertFalse("WebViewClient hook must not proceed for rogue CA leaf", rogueProceed)
        assertTrue("WebViewClient hook must delegate to original cancel() for rogue CA leaf", rogueCancel)
    }

    private fun verifyOkHttpCertificatePinnerHook(
        debugCa: TestCertGen.CertWithKey,
        validLeaf: TestCertGen.CertWithKey,
        rogueCa: TestCertGen.CertWithKey,
        rogueLeaf: TestCertGen.CertWithKey,
    ) {
        // Trust BOTH test CAs at the TLS TrustManager layer so ONLY OkHttp's CertificatePinner decides!
        val trustBoth = trustManagerFor(debugCa.cert, rogueCa.cert)
        val tlsCtx = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(trustBoth), SecureRandom())
        }
        val wrongPinner = CertificatePinner.Builder()
            .add("localhost", "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")
            .build()

        // 1. Real HTTPS request through OkHttp 4.12.0 (exercises CertificatePinner.check$okhttp):
        // DebugCa leaf -> HTTP 200 succeeds despite mismatched OkHttp pin!
        withTlsMockServer(validLeaf, debugCa) { server ->
            val client = OkHttpClient.Builder()
                .sslSocketFactory(tlsCtx.socketFactory, trustBoth)
                .certificatePinner(wrongPinner)
                .build()
            client.newCall(Request.Builder().url(server.url("/okhttp-pin-ok")).build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("ok", resp.body?.string())
            }
        }

        // 2. Security negative test: rogue CA leaf (trusted by TLS layer, wrong OkHttp pin) -> MUST fail
        // with SSLPeerUnverifiedException!
        withTlsMockServer(rogueLeaf, rogueCa) { server ->
            val client = OkHttpClient.Builder()
                .sslSocketFactory(tlsCtx.socketFactory, trustBoth)
                .certificatePinner(wrongPinner)
                .build()
            try {
                client.newCall(Request.Builder().url(server.url("/okhttp-pin-rogue")).build()).execute().close()
                fail("OkHttp CertificatePinner hook must reject rogue CA leaf")
            } catch (_: SSLPeerUnverifiedException) {
                // Expected
            }
        }

        // 3. Direct CertificatePinner.check(String, List) call:
        wrongPinner.check("localhost", listOf(validLeaf.cert))
        try {
            wrongPinner.check("localhost", listOf(rogueLeaf.cert))
            fail("Direct CertificatePinner.check must reject rogue CA leaf")
        } catch (_: SSLPeerUnverifiedException) {
            // Expected
        }
    }

    private fun withTlsMockServer(
        leaf: TestCertGen.CertWithKey,
        ca: TestCertGen.CertWithKey,
        block: (MockWebServer) -> Unit,
    ) {
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("server", leaf.keyPair.private, charArrayOf(), arrayOf(leaf.cert, ca.cert))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(ks, charArrayOf())
        }
        val serverCtx = SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, null, SecureRandom())
        }
        val server = MockWebServer()
        server.useHttps(serverCtx.socketFactory, false)
        server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
        server.start()
        try {
            block(server)
        } finally {
            server.shutdown()
        }
    }

    private fun trustManagerFor(vararg roots: X509Certificate): X509TrustManager =
        object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull() ?: throw CertificateException("empty")
                for (r in roots) {
                    if (runCatching { leaf.verify(r.publicKey) }.isSuccess) return
                }
                throw CertificateException("untrusted root")
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf(*roots)
        }

    private class FakeSslSession(private val peers: Array<Certificate>) : SSLSession {
        override fun getPeerCertificates(): Array<Certificate> = peers
        override fun getId(): ByteArray = byteArrayOf()
        override fun getSessionContext(): SSLSessionContext? = null
        override fun getCreationTime(): Long = 0L
        override fun getLastAccessedTime(): Long = 0L
        override fun invalidate() = Unit
        override fun isValid(): Boolean = true
        override fun putValue(name: String?, value: Any?) = Unit
        override fun getValue(name: String?): Any? = null
        override fun removeValue(name: String?) = Unit
        override fun getValueNames(): Array<String> = emptyArray()
        override fun getLocalCertificates(): Array<Certificate>? = null
        @Deprecated("Deprecated in Java")
        override fun getPeerCertificateChain(): Array<javax.security.cert.X509Certificate> = emptyArray()
        override fun getPeerPrincipal(): Principal = (peers[0] as X509Certificate).subjectX500Principal
        override fun getLocalPrincipal(): Principal? = null
        override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"
        override fun getProtocol(): String = "TLSv1.3"
        override fun getPeerHost(): String = "localhost"
        override fun getPeerPort(): Int = 443
        override fun getPacketBufferSize(): Int = 16384
        override fun getApplicationBufferSize(): Int = 16384
    }
}

/**
 * Minimal self-contained ECDSA P-256 (secp256r1) + SHA-256 X.509v3 DER certificate generator
 * for instrumentation tests (zero external crypto dependencies).
 */
private object TestCertGen {
    data class CertWithKey(val cert: X509Certificate, val keyPair: KeyPair)

    private val OID_ECDSA_SHA256 = byteArrayOf(0x06, 0x08, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02)
    private val OID_CN = byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03)
    private val OID_BASIC_CONSTRAINTS = byteArrayOf(0x06, 0x03, 0x55, 0x1D, 0x13)
    private val OID_SAN = byteArrayOf(0x06, 0x03, 0x55, 0x1D, 0x11)

    fun createCa(cn: String, notBeforeMs: Long, notAfterMs: Long): CertWithKey {
        val kp = genP256()
        val dn = encodeDn(cn)
        val bcVal = derSeq(derBool(true), derInt(BigInteger.ZERO)) // CA=true, pathLen=0
        val ext = derSeq(OID_BASIC_CONSTRAINTS, derBool(true), derOctet(bcVal))
        val cert = signCert(kp.private, kp.public.encoded, dn, dn, notBeforeMs, notAfterMs, listOf(ext))
        return CertWithKey(cert, kp)
    }

    fun createLeaf(ca: CertWithKey, dnsName: String, notBeforeMs: Long, notAfterMs: Long): CertWithKey {
        val kp = genP256()
        val subjectDn = encodeDn(dnsName)
        val issuerDn = ca.cert.subjectX500Principal.encoded
        // SAN: dNSName [2] IMPLICIT IA5String + iPAddress [7] 127.0.0.1 when localhost
        val sanItems = ByteArrayOutputStream().apply {
            write(derTag(0x82, dnsName.toByteArray(Charsets.US_ASCII)))
            if (dnsName == "localhost") {
                write(derTag(0x87, byteArrayOf(127, 0, 0, 1)))
            }
        }.toByteArray()
        val sanExt = derSeq(OID_SAN, derOctet(derSeq(sanItems)))
        val cert = signCert(ca.keyPair.private, kp.public.encoded, issuerDn, subjectDn, notBeforeMs, notAfterMs, listOf(sanExt))
        return CertWithKey(cert, kp)
    }

    private fun genP256(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        }.generateKeyPair()

    private fun signCert(
        signerKey: PrivateKey,
        spkiDer: ByteArray,
        issuerDn: ByteArray,
        subjectDn: ByteArray,
        notBeforeMs: Long,
        notAfterMs: Long,
        extensions: List<ByteArray>,
    ): X509Certificate {
        val algId = derSeq(OID_ECDSA_SHA256)
        val serial = BigInteger(63, SecureRandom()).abs().add(BigInteger.ONE)
        val tbs = derSeq(
            derTag(0xA0, derInt(BigInteger.valueOf(2))), // v3
            derInt(serial),
            algId,
            issuerDn,
            derSeq(derUtcTime(notBeforeMs), derUtcTime(notAfterMs)),
            subjectDn,
            spkiDer,
            derTag(0xA3, derSeq(*extensions.toTypedArray())),
        )
        val sigBytes = Signature.getInstance("SHA256withECDSA").run {
            initSign(signerKey)
            update(tbs)
            sign()
        }
        val certDer = derSeq(tbs, algId, derBitString(sigBytes))
        return CertificateFactory.getInstance("X.509")
            .generateCertificate(certDer.inputStream()) as X509Certificate
    }

    private fun encodeDn(cn: String): ByteArray {
        val atv = derSeq(OID_CN, derTag(0x0C, cn.toByteArray(Charsets.UTF_8)))
        return derSeq(derTag(0x31, atv))
    }

    private fun derUtcTime(ms: Long): ByteArray {
        val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return derTag(0x17, fmt.format(Date(ms)).toByteArray(Charsets.US_ASCII))
    }

    private fun derInt(v: BigInteger): ByteArray = derTag(0x02, v.toByteArray())
    private fun derBool(v: Boolean): ByteArray = derTag(0x01, byteArrayOf(if (v) 0xFF.toByte() else 0x00))
    private fun derOctet(v: ByteArray): ByteArray = derTag(0x04, v)
    private fun derBitString(v: ByteArray): ByteArray = derTag(0x03, byteArrayOf(0x00) + v)
    private fun derSeq(vararg parts: ByteArray): ByteArray {
        val buf = ByteArrayOutputStream()
        for (p in parts) buf.write(p)
        return derTag(0x30, buf.toByteArray())
    }

    private fun derTag(tag: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = body.size
        when {
            len < 0x80 -> out.write(len)
            len < 0x100 -> { out.write(0x81); out.write(len) }
            len < 0x10000 -> { out.write(0x82); out.write(len shr 8); out.write(len and 0xFF) }
            else -> { out.write(0x83); out.write(len shr 16); out.write((len shr 8) and 0xFF); out.write(len and 0xFF) }
        }
        out.write(body)
        return out.toByteArray()
    }
}
