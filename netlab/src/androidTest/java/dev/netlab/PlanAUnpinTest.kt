package dev.netlab

import android.net.http.X509TrustManagerExtensions
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Provider
import java.security.SecureRandom
import java.security.Security
import java.security.Signature
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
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

object PlanANativeHarness {
    init {
        System.loadLibrary("axiom_plan_a_test")
    }

    external fun initPlanA(
        macGen: Long,
        macKey: ByteArray,
        caSha256: String,
        caSubjectHash: String,
    ): Int

    external fun initPlanAWithMode(
        macGen: Long,
        macKey: ByteArray,
        caSha256: String,
        caSubjectHash: String,
        providerMode: Int,
    ): Int

    external fun isJavacryptoPltReady(): Boolean

    external fun setReplayDelegateFallback(enabled: Boolean)
    external fun setSessionKey(macGen: Long, macKey: ByteArray)
    external fun clearSessionKey()

    external fun replayConscryptPeerCertificates(
        sslAddr: Long,
        origChain: Array<ByteArray>,
    ): Array<ByteArray>

    external fun replayConscryptSctList(sslAddr: Long, origScts: ByteArray?): ByteArray?
    external fun replayConscryptOcspResponse(sslAddr: Long, origOcsp: ByteArray?): ByteArray?

    external fun ensureAppConfigWrapped(): Boolean
    external fun getAppConfigTrustManager(): X509TrustManager?
}

@RunWith(AndroidJUnit4::class)
class PlanAUnpinTest {

    @Test
    fun planAEndToEndShadowReplayProviderAndroidCaStoreAndAppConfig() {
        assumeTrue("Plan A requires Android 10+ (API 29+)", Build.VERSION.SDK_INT >= 29)

        val nowSec = (System.currentTimeMillis() / 1000L)
        val macGen = 11L
        val macKey = ByteArray(32) { (0x30 + it).toByte() }

        // Pick a real system CA from AndroidCAStore to test AxiomAndroidCaStoreSpi
        // hiding our designated AxiomCapCa from direct X509Util.isKnownRoot lookups while
        // preserving full visibility when aliases() is enumerated.
        val rawStore = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
        val systemAliases = rawStore.aliases().toList().filter { it.startsWith("system:") }
        assertTrue("AndroidCAStore must contain at least 2 system CAs", systemAliases.size >= 2)
        val targetAlias = systemAliases[0]
        val otherAlias = systemAliases[1]
        val targetCert = rawStore.getCertificate(targetAlias) as X509Certificate
        val targetSha256 = sha256Hex(targetCert.encoded)
        val targetSubHash = targetAlias.removePrefix("system:").substringBefore('.')

        val origHostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
        val origProviders = Security.getProviders().map { it.name }
        val origAndroidCaStorePos = origProviders.indexOf("AndroidCAStore")

        val initRc = PlanANativeHarness.initPlanA(macGen, macKey, targetSha256, targetSubHash)
        assertEquals("Plan A Layer 3 provider init must succeed", 1, initRc)

        // D2: No Axiom/Unpin strings in Security.getProviders(); HostnameVerifier untouched.
        for (p: Provider in Security.getProviders()) {
            val lower = "${p.name} ${p.info} ${p.javaClass.name}".lowercase(Locale.US)
            assertFalse("Provider leaks axiom/unpin: $lower", lower.contains("axiom") || lower.contains("unpin"))
        }
        assertSame(
            "Default HostnameVerifier must never be replaced",
            origHostnameVerifier,
            HttpsURLConnection.getDefaultHostnameVerifier(),
        )

        // Generate real upstream server cert + AxiomCap MITM leaf certs with AxiomShadowExt.
        val axiomCapCa = ShadowCertGen.createCa("AxiomCapCa", nowSec - 3600L, nowSec + 86400L * 365L)
        val rogueCa = ShadowCertGen.createCa("Rogue MITM CA", nowSec - 3600L, nowSec + 86400L * 365L)
        val upstreamRoot = ShadowCertGen.createCa("Real Upstream Root", nowSec - 3600L, nowSec + 86400L * 365L)
        val upstreamLeaf = ShadowCertGen.createLeaf(
            issuer = upstreamRoot,
            dnsName = "localhost",
            notBeforeSec = nowSec - 3600L,
            notAfterSec = nowSec + 86400L,
        )
        val realUpstreamPin = spkiPinBase64(upstreamLeaf.cert)
        val sampleScts = byteArrayOf(0x00, 0x06, 0x00, 0x04, 0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte())
        val sampleOcsp = byteArrayOf(0x30, 0x03, 0x0A, 0x01, 0x00)

        val validShadowLeaf = ShadowCertGen.createShadowLeaf(
            issuer = axiomCapCa,
            dnsName = "localhost",
            notBeforeSec = nowSec - 3600L,
            notAfterSec = nowSec + 86400L,
            macKey = macKey,
            macGen = macGen,
            upstreamChain = listOf(upstreamLeaf.cert.encoded, upstreamRoot.cert.encoded),
            sctList = sampleScts,
            ocspResp = sampleOcsp,
        )
        val tamperedMacLeaf = ShadowCertGen.createShadowLeaf(
            issuer = axiomCapCa,
            dnsName = "localhost",
            notBeforeSec = nowSec - 3600L,
            notAfterSec = nowSec + 86400L,
            macKey = macKey.copyOf().apply { this[0] = (this[0].toInt() xor 0xFF).toByte() },
            macGen = macGen,
            upstreamChain = listOf(upstreamLeaf.cert.encoded),
        )
        val wrongSanShadowLeaf = ShadowCertGen.createShadowLeaf(
            issuer = axiomCapCa,
            dnsName = "other.example.test",
            notBeforeSec = nowSec - 3600L,
            notAfterSec = nowSec + 86400L,
            macKey = macKey,
            macGen = macGen,
            upstreamChain = listOf(upstreamLeaf.cert.encoded),
        )
        val roguePlainLeaf = ShadowCertGen.createLeaf(
            issuer = rogueCa,
            dnsName = "localhost",
            notBeforeSec = nowSec - 3600L,
            notAfterSec = nowSec + 86400L,
        )

        // 1. Layer 2 Conscrypt JNI replay + OkHttp 4.12 CertificatePinner + HostnameVerifier + Interceptor
        verifyConscryptReplayAndOkHttpPinning(
            validShadowLeaf = validShadowLeaf.cert,
            tamperedMacLeaf = tamperedMacLeaf.cert,
            roguePlainLeaf = roguePlainLeaf.cert,
            upstreamLeaf = upstreamLeaf.cert,
            realUpstreamPin = realUpstreamPin,
            sampleScts = sampleScts,
            sampleOcsp = sampleOcsp,
            axiomCapCa = axiomCapCa.cert,
            macGen = macGen,
            macKey = macKey,
        )

        // 2. Layer 3 SSLContext input replay + Canary Pin rejection + fallback override
        verifyAxiomProviderSslContext(
            axiomCapCa = axiomCapCa,
            validShadowLeaf = validShadowLeaf,
            tamperedMacLeaf = tamperedMacLeaf,
            rogueCa = rogueCa,
            roguePlainLeaf = roguePlainLeaf,
            upstreamLeaf = upstreamLeaf.cert,
            macGen = macGen,
            macKey = macKey,
        )

        // 3. Layer 3 in-place AndroidCAStore proxy dual check (isKnownRoot=false vs aliases())
        verifyAndroidCaStoreDualBehavior(targetAlias, otherAlias, targetCert, origAndroidCaStorePos)

        // 4. Layer 3 ApplicationConfig.mTrustManager wrapping + X509TrustManagerExtensions returns upstream chain
        verifyAppConfigTrustManagerWrapping(
            validShadowLeaf = validShadowLeaf.cert,
            tamperedMacLeaf = tamperedMacLeaf.cert,
            wrongSanShadowLeaf = wrongSanShadowLeaf.cert,
            roguePlainLeaf = roguePlainLeaf.cert,
            upstreamLeaf = upstreamLeaf.cert,
        )

        // 5. D2: minimal mode leaves stock Priority-1 SSLContext untouched while preserving AndroidCAStore proxy
        val minRc = PlanANativeHarness.initPlanAWithMode(macGen, macKey, targetSha256, targetSubHash, 1)
        assertEquals("minimal mode init must succeed", 1, minRc)
        assertNull("minimal mode must not keep PlatformTLS provider installed", Security.getProvider("PlatformTLS"))
        val minimalCtx = SSLContext.getInstance("TLS")
        assertNotEquals("PlatformTLS", minimalCtx.provider.name)
        verifyAndroidCaStoreDualBehavior(targetAlias, otherAlias, targetCert, origAndroidCaStorePos)

        // 6. D2: auto mode probes live libjavacrypto.so PLT hooks and selects minimal on dynamic Conscrypt
        val autoRc = PlanANativeHarness.initPlanAWithMode(macGen, macKey, targetSha256, targetSubHash, 0)
        assertEquals("auto mode init must succeed", 1, autoRc)
        if (PlanANativeHarness.isJavacryptoPltReady()) {
            assertNull("auto mode must choose minimal when libjavacrypto PLT is ready", Security.getProvider("PlatformTLS"))
            assertNotEquals("PlatformTLS", SSLContext.getInstance("TLS").provider.name)
        } else {
            assertNotNull("auto mode must fall back to PlatformTLS when libjavacrypto PLT is unavailable", Security.getProvider("PlatformTLS"))
        }
        verifyAndroidCaStoreDualBehavior(targetAlias, otherAlias, targetCert, origAndroidCaStorePos)
    }

    private fun verifyConscryptReplayAndOkHttpPinning(
        validShadowLeaf: X509Certificate,
        tamperedMacLeaf: X509Certificate,
        roguePlainLeaf: X509Certificate,
        upstreamLeaf: X509Certificate,
        realUpstreamPin: String,
        sampleScts: ByteArray,
        sampleOcsp: ByteArray,
        axiomCapCa: X509Certificate,
        macGen: Long,
        macKey: ByteArray,
    ) {
        val sslHandle = 0x10002000L
        val cf = CertificateFactory.getInstance("X.509")
        val pinner = CertificatePinner.Builder()
            .add("localhost", "sha256/$realUpstreamPin")
            .build()

        // Valid authenticated AxiomShadowExt -> Conscrypt JNI replays real upstream cert chain + SCT + OCSP.
        val replayed = PlanANativeHarness.replayConscryptPeerCertificates(
            sslHandle,
            arrayOf(validShadowLeaf.encoded, axiomCapCa.encoded),
        )
        assertEquals(2, replayed.size)
        assertArrayEquals(upstreamLeaf.encoded, replayed[0])
        assertArrayEquals(sampleScts, PlanANativeHarness.replayConscryptSctList(sslHandle, null))
        assertArrayEquals(sampleOcsp, PlanANativeHarness.replayConscryptOcspResponse(sslHandle, null))

        // OkHttp 4.12 CertificatePinner naturally succeeds against the replayed upstream chain!
        val replayedCerts = replayed.map {
            cf.generateCertificate(it.inputStream()) as X509Certificate
        }
        pinner.check("localhost", replayedCerts)

        // Simulated custom HostnameVerifier / OkHttp Interceptor SPKI check succeeds on replayed leaf!
        assertEquals(realUpstreamPin, spkiPinBase64(replayedCerts[0]))

        // Tampered MAC -> NOT replayed; OkHttp CertificatePinner rejects MITM leaf!
        val tamperedOut = PlanANativeHarness.replayConscryptPeerCertificates(
            0x10003000L,
            arrayOf(tamperedMacLeaf.encoded, axiomCapCa.encoded),
        )
        assertArrayEquals(tamperedMacLeaf.encoded, tamperedOut[0])
        val tamperedCerts = tamperedOut.map { cf.generateCertificate(it.inputStream()) as X509Certificate }
        try {
            pinner.check("localhost", tamperedCerts)
            fail("OkHttp CertificatePinner must reject unauthenticated tampered MAC leaf")
        } catch (_: SSLPeerUnverifiedException) {
            // Expected
        }

        // Rogue plain leaf (no AxiomShadowExt) -> NOT replayed; rejected!
        val rogueOut = PlanANativeHarness.replayConscryptPeerCertificates(
            0x10004000L,
            arrayOf(roguePlainLeaf.encoded),
        )
        assertArrayEquals(roguePlainLeaf.encoded, rogueOut[0])
        assertNotEquals(realUpstreamPin, spkiPinBase64(cf.generateCertificate(rogueOut[0].inputStream()) as X509Certificate))

        // Instant session revocation: clearing session_mac_key immediately disables replay!
        PlanANativeHarness.clearSessionKey()
        val revokedOut = PlanANativeHarness.replayConscryptPeerCertificates(
            0x10005000L,
            arrayOf(validShadowLeaf.encoded, axiomCapCa.encoded),
        )
        assertArrayEquals(validShadowLeaf.encoded, revokedOut[0])

        // Restore key for remaining assertions.
        PlanANativeHarness.setSessionKey(macGen, macKey)
    }

    private fun verifyAxiomProviderSslContext(
        axiomCapCa: ShadowCertGen.CertWithKey,
        validShadowLeaf: ShadowCertGen.CertWithKey,
        tamperedMacLeaf: ShadowCertGen.CertWithKey,
        rogueCa: ShadowCertGen.CertWithKey,
        roguePlainLeaf: ShadowCertGen.CertWithKey,
        upstreamLeaf: X509Certificate,
        macGen: Long,
        macKey: ByteArray,
    ) {
        // D1-Java positive: real pinning TrustManager executes and receives exact upstream leaf!
        val realPinInvocations = AtomicInteger(0)
        val realPinTm = object : X509ExtendedTrustManager() {
            private fun checkRealPin(chain: Array<out X509Certificate>?) {
                realPinInvocations.incrementAndGet()
                if (chain.isNullOrEmpty() || !chain[0].encoded.contentEquals(upstreamLeaf.encoded)) {
                    throw CertificateException("expected real upstream leaf, got MITM or mismatch")
                }
            }
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: java.net.Socket?) = Unit
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: javax.net.ssl.SSLEngine?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = checkRealPin(chain)
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: java.net.Socket?) = checkRealPin(chain)
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: javax.net.ssl.SSLEngine?) = checkRealPin(chain)
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val ctx = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(realPinTm), SecureRandom())
        }
        assertEquals("PlatformTLS", ctx.provider.name)

        // Valid authenticated AxiomShadowExt -> realPinTm receives upstreamLeaf and returns HTTP 200!
        withTlsMockServer(validShadowLeaf, axiomCapCa) { server ->
            val client = OkHttpClient.Builder()
                .sslSocketFactory(ctx.socketFactory, realPinTm)
                .hostnameVerifier(HostnameVerifier { _, _ -> true })
                .build()
            client.newCall(Request.Builder().url(server.url("/provider-ok")).build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("ok", resp.body?.string())
            }
        }
        assertTrue("Custom TrustManager delegate must actually execute", realPinInvocations.get() >= 1)

        // D1-Canary negative: a Canary Pin TrustManager that rejects real upstream cert MUST FAIL
        // in default ca_bound mode (replay_delegate_fallback = false)!
        val canaryPinTm = object : X509ExtendedTrustManager() {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: java.net.Socket?) = Unit
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: javax.net.ssl.SSLEngine?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("canary fake pin rejected")
            }
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: java.net.Socket?) {
                throw CertificateException("canary fake pin rejected")
            }
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: javax.net.ssl.SSLEngine?) {
                throw CertificateException("canary fake pin rejected")
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val canaryCtx = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(canaryPinTm), SecureRandom())
        }
        PlanANativeHarness.setReplayDelegateFallback(false)
        withTlsMockServer(validShadowLeaf, axiomCapCa) { server ->
            val client = OkHttpClient.Builder()
                .sslSocketFactory(canaryCtx.socketFactory, canaryPinTm)
                .hostnameVerifier(HostnameVerifier { _, _ -> true })
                .build()
            try {
                client.newCall(Request.Builder().url(server.url("/canary-reject")).build()).execute().close()
                fail("Canary Pin must be rejected when replay_delegate_fallback=0")
            } catch (_: SSLHandshakeException) {
                // Expected anti-Canary Pin behavior
            }
        }

        // Enabling explicit replay_delegate_fallback=1 allows troubleshooting override on authenticated leaf.
        PlanANativeHarness.setReplayDelegateFallback(true)
        try {
            withTlsMockServer(validShadowLeaf, axiomCapCa) { server ->
                val client = OkHttpClient.Builder()
                    .sslSocketFactory(canaryCtx.socketFactory, canaryPinTm)
                    .hostnameVerifier(HostnameVerifier { _, _ -> true })
                    .build()
                client.newCall(Request.Builder().url(server.url("/canary-fallback")).build()).execute().use { resp ->
                    assertEquals(200, resp.code)
                }
            }
        } finally {
            PlanANativeHarness.setReplayDelegateFallback(false)
        }

        // Tampered MAC -> MUST fail handshake!
        withTlsMockServer(tamperedMacLeaf, axiomCapCa) { server ->
            val client = OkHttpClient.Builder()
                .sslSocketFactory(ctx.socketFactory, realPinTm)
                .hostnameVerifier(HostnameVerifier { _, _ -> true })
                .build()
            try {
                client.newCall(Request.Builder().url(server.url("/tampered")).build()).execute().close()
                fail("Provider must reject tampered MAC leaf")
            } catch (_: SSLHandshakeException) {
                // Expected
            }
        }

        // Rogue CA plain leaf -> MUST fail handshake!
        withTlsMockServer(roguePlainLeaf, rogueCa) { server ->
            val client = OkHttpClient.Builder()
                .sslSocketFactory(ctx.socketFactory, realPinTm)
                .hostnameVerifier(HostnameVerifier { _, _ -> true })
                .build()
            try {
                client.newCall(Request.Builder().url(server.url("/rogue")).build()).execute().close()
                fail("Provider must reject rogue CA leaf")
            } catch (_: SSLHandshakeException) {
                // Expected
            }
        }

        // Revoked key -> even validShadowLeaf MUST fail handshake!
        PlanANativeHarness.clearSessionKey()
        try {
            withTlsMockServer(validShadowLeaf, axiomCapCa) { server ->
                val client = OkHttpClient.Builder()
                    .sslSocketFactory(ctx.socketFactory, realPinTm)
                    .hostnameVerifier(HostnameVerifier { _, _ -> true })
                    .build()
                try {
                    client.newCall(Request.Builder().url(server.url("/revoked")).build()).execute().close()
                    fail("Provider must reject valid leaf once capture session key is cleared")
                } catch (_: SSLHandshakeException) {
                    // Expected
                }
            }
        } finally {
            PlanANativeHarness.setSessionKey(macGen, macKey)
        }
    }

    private fun verifyAndroidCaStoreDualBehavior(
        targetAlias: String,
        otherAlias: String,
        expectedTargetCert: X509Certificate,
        expectedPos: Int,
    ) {
        // 1. Direct lookup WITHOUT aliases() (Chromium/Cronet/WebView X509Util.isKnownRoot pattern):
        //    designated AxiomCapCa alias MUST return null (isKnownRoot == false), while other CAs remain visible.
        //    Provider name MUST remain exact "AndroidCAStore" (in-place proxy).
        val directStore = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
        assertEquals("AndroidCAStore", directStore.provider.name)
        if (expectedPos >= 0) {
            val curNames = Security.getProviders().map { it.name }
            val delta = if (Security.getProvider("PlatformTLS") != null) 1 else 0
            assertEquals(expectedPos + delta, curNames.indexOf("AndroidCAStore"))
        }
        assertNull(
            "Direct AndroidCAStore.getCertificate($targetAlias) must return null for X509Util.isKnownRoot",
            directStore.getCertificate(targetAlias),
        )
        assertNotNull(
            "Other system CA alias $otherAlias must remain visible on direct lookup",
            directStore.getCertificate(otherAlias),
        )

        // 2. Enumerated lookup WITH aliases() (TrustManagerFactory.init(androidCaStore) pattern):
        //    designated AxiomCapCa MUST remain fully visible!
        val enumStore = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
        val aliases = enumStore.aliases().toList()
        assertTrue(targetAlias in aliases)
        val certAfterEnum = enumStore.getCertificate(targetAlias) as? X509Certificate
        assertNotNull("After aliases(), AxiomCapCa must remain visible for TrustManagerFactory", certAfterEnum)
        assertArrayEquals(expectedTargetCert.encoded, certAfterEnum!!.encoded)
    }

    private fun verifyAppConfigTrustManagerWrapping(
        validShadowLeaf: X509Certificate,
        tamperedMacLeaf: X509Certificate,
        wrongSanShadowLeaf: X509Certificate,
        roguePlainLeaf: X509Certificate,
        upstreamLeaf: X509Certificate,
    ) {
        val wrappedOk = PlanANativeHarness.ensureAppConfigWrapped()
        assertTrue("ApplicationConfig.mTrustManager must be wrapped via clean native thread", wrappedOk)

        val tm = PlanANativeHarness.getAppConfigTrustManager()
        assertNotNull("ApplicationConfig.getTrustManager() must be non-null", tm)

        // Must remain compatible with android.net.http.X509TrustManagerExtensions (Cronet/WebView).
        // Because upstreamRoot in this unit test is self-signed (not in system trust store), enable
        // fallback briefly to verify that X509TrustManagerExtensions returns the UPSTREAM chain
        // (never the MITM leaf!).
        val ext = X509TrustManagerExtensions(tm!!)
        PlanANativeHarness.setReplayDelegateFallback(true)
        try {
            val accepted = ext.checkServerTrusted(arrayOf(validShadowLeaf), "ECDHE_ECDSA", "localhost")
            assertTrue("Returned cleaned chain must be non-empty", accepted.isNotEmpty())
            assertArrayEquals(
                "X509TrustManagerExtensions must return upstream leaf, never MITM leaf",
                upstreamLeaf.encoded,
                accepted[0].encoded,
            )
            assertFalse(
                "MITM leaf must never leak into cleaned chain",
                accepted.any { it.encoded.contentEquals(validShadowLeaf.encoded) },
            )
        } finally {
            PlanANativeHarness.setReplayDelegateFallback(false)
        }

        // Wrong SAN must be rejected!
        try {
            ext.checkServerTrusted(arrayOf(wrongSanShadowLeaf), "ECDHE_ECDSA", "localhost")
            fail("Wrapped ApplicationConfig must reject wrong SAN")
        } catch (_: CertificateException) {
            // Expected
        }

        // Tampered MAC must be rejected!
        try {
            ext.checkServerTrusted(arrayOf(tamperedMacLeaf), "ECDHE_ECDSA", "localhost")
            fail("Wrapped ApplicationConfig must reject tampered MAC")
        } catch (_: CertificateException) {
            // Expected
        }

        // Rogue plain leaf must be rejected!
        try {
            ext.checkServerTrusted(arrayOf(roguePlainLeaf), "ECDHE_ECDSA", "localhost")
            fail("Wrapped ApplicationConfig must reject rogue CA leaf")
        } catch (_: CertificateException) {
            // Expected
        }
    }

    private fun withTlsMockServer(
        leaf: ShadowCertGen.CertWithKey,
        ca: ShadowCertGen.CertWithKey,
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

    private fun spkiPinBase64(cert: X509Certificate): String =
        Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(cert.publicKey.encoded)
        )

    private fun sha256Hex(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
}

/** Minimal pure-Kotlin ASN.1 DER X.509 + AxiomShadowExt certificate generator for tests. */
private object ShadowCertGen {
    data class CertWithKey(val cert: X509Certificate, val keyPair: KeyPair)

    private val OID_ECDSA_SHA256 = byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02)
    private val OID_CN = byteArrayOf(0x55, 0x04, 0x03)
    private val OID_BASIC_CONSTRAINTS = byteArrayOf(0x55, 0x1D, 0x13)
    private val OID_SAN = byteArrayOf(0x55, 0x1D, 0x11)
    private val OID_AXIOM_SHADOW_EXT = byteArrayOf(0x2B, 0x06, 0x01, 0x03, 0xA0.toByte(), 0x3E, 0x01)

    fun createCa(cn: String, notBeforeSec: Long, notAfterSec: Long): CertWithKey {
        val kp = genEcP256()
        val dn = derNameCn(cn)
        val bcExt = derExtension(OID_BASIC_CONSTRAINTS, critical = true, value = derSeq(derBoolean(true)))
        val cert = signCert(kp, dn, dn, kp.private, notBeforeSec, notAfterSec, listOf(bcExt))
        return CertWithKey(cert, kp)
    }

    fun createLeaf(
        issuer: CertWithKey,
        dnsName: String,
        notBeforeSec: Long,
        notAfterSec: Long,
    ): CertWithKey {
        val kp = genEcP256()
        val sanExt = derExtension(OID_SAN, critical = false, value = derSeq(derTlv(0x82, dnsName.toByteArray(Charsets.US_ASCII))))
        val cert = signCert(kp, issuer.cert.subjectX500Principal.encoded, derNameCn(dnsName), issuer.keyPair.private, notBeforeSec, notAfterSec, listOf(sanExt))
        return CertWithKey(cert, kp)
    }

    fun createShadowLeaf(
        issuer: CertWithKey,
        dnsName: String,
        notBeforeSec: Long,
        notAfterSec: Long,
        macKey: ByteArray,
        macGen: Long,
        upstreamChain: List<ByteArray>,
        sctList: ByteArray = ByteArray(0),
        ocspResp: ByteArray = ByteArray(0),
    ): CertWithKey {
        val kp = genEcP256()
        val spkiRaw = kp.public.encoded
        val canonicalSni = dnsName.lowercase(Locale.US).trimEnd('.')
        val shadowVal = buildShadowExtValue(
            macKey = macKey,
            macGen = macGen,
            spkiRaw = spkiRaw,
            canonicalSni = canonicalSni,
            notBeforeSec = notBeforeSec,
            notAfterSec = notAfterSec,
            upstreamChain = upstreamChain,
            sctList = sctList,
            ocspResp = ocspResp,
        )
        val sanExt = derExtension(OID_SAN, critical = false, value = derSeq(derTlv(0x82, canonicalSni.toByteArray(Charsets.US_ASCII))))
        val shadowExt = derExtension(OID_AXIOM_SHADOW_EXT, critical = false, value = shadowVal)
        val cert = signCert(
            kp,
            issuer.cert.subjectX500Principal.encoded,
            derNameCn(canonicalSni),
            issuer.keyPair.private,
            notBeforeSec,
            notAfterSec,
            listOf(sanExt, shadowExt),
        )
        return CertWithKey(cert, kp)
    }

    private fun buildShadowExtValue(
        macKey: ByteArray,
        macGen: Long,
        spkiRaw: ByteArray,
        canonicalSni: String,
        notBeforeSec: Long,
        notAfterSec: Long,
        upstreamChain: List<ByteArray>,
        sctList: ByteArray,
        ocspResp: ByteArray,
    ): ByteArray {
        var flags = 0
        if (upstreamChain.isNotEmpty()) flags = flags or 1
        if (sctList.isNotEmpty()) flags = flags or 2
        if (ocspResp.isNotEmpty()) flags = flags or 4

        val tailOut = ByteArrayOutputStream()
        tailOut.write(upstreamChain.size)
        tailOut.write(0)
        for (c in upstreamChain) {
            tailOut.write(c.size and 0xFF)
            tailOut.write((c.size ushr 8) and 0xFF)
            tailOut.write(c)
        }
        tailOut.write(sctList.size and 0xFF)
        tailOut.write((sctList.size ushr 8) and 0xFF)
        tailOut.write(sctList)
        tailOut.write(ocspResp.size and 0xFF)
        tailOut.write((ocspResp.size ushr 8) and 0xFF)
        tailOut.write(ocspResp)
        val tail = tailOut.toByteArray()

        val mac = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(macKey, "HmacSHA256"))
        }
        fun u32le(v: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
        fun u64le(v: Long): ByteArray = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array()

        mac.update("axiomcap-shadow-v1\u0000".toByteArray(Charsets.US_ASCII))
        mac.update(u32le(spkiRaw.size))
        mac.update(spkiRaw)
        val sniBytes = canonicalSni.toByteArray(Charsets.US_ASCII)
        mac.update(u32le(sniBytes.size))
        mac.update(sniBytes)
        mac.update(u64le(notBeforeSec))
        mac.update(u64le(notAfterSec))
        mac.update(u64le(macGen))
        mac.update(flags.toByte())
        mac.update(u32le(tail.size))
        mac.update(tail)
        val tag = mac.doFinal()

        val ext = ByteArrayOutputStream()
        ext.write("AXSH".toByteArray(Charsets.US_ASCII))
        ext.write(1)
        ext.write(flags)
        ext.write(0)
        ext.write(0)
        ext.write(u64le(macGen))
        ext.write(tag)
        ext.write(tail)
        return ext.toByteArray()
    }

    private fun genEcP256(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        }.generateKeyPair()

    private fun signCert(
        subjectKp: KeyPair,
        issuerDn: ByteArray,
        subjectDn: ByteArray,
        signerKey: PrivateKey,
        notBeforeSec: Long,
        notAfterSec: Long,
        extensions: List<ByteArray>,
    ): X509Certificate {
        val version = derTlv(0xA0, derInteger(BigInteger.valueOf(2)))
        val serial = derInteger(BigInteger(62, SecureRandom()).abs().add(BigInteger.ONE))
        val sigAlg = derSeq(derTlv(0x06, OID_ECDSA_SHA256))
        val validity = derSeq(derUtcTime(notBeforeSec), derUtcTime(notAfterSec))
        val spki = subjectKp.public.encoded
        val extsField = derTlv(0xA3, derSeq(*extensions.toTypedArray()))
        val tbs = derSeq(version, serial, sigAlg, issuerDn, validity, subjectDn, spki, extsField)

        val sig = Signature.getInstance("SHA256withECDSA").run {
            initSign(signerKey)
            update(tbs)
            sign()
        }
        val sigBitStr = derTlv(0x03, byteArrayOf(0x00) + sig)
        val fullDer = derSeq(tbs, sigAlg, sigBitStr)
        return CertificateFactory.getInstance("X.509")
            .generateCertificate(fullDer.inputStream()) as X509Certificate
    }

    private fun derNameCn(cn: String): ByteArray =
        derSeq(derTlv(0x31, derSeq(derTlv(0x06, OID_CN), derTlv(0x0C, cn.toByteArray(Charsets.UTF_8)))))

    private fun derExtension(oid: ByteArray, critical: Boolean, value: ByteArray): ByteArray {
        val oidTlv = derTlv(0x06, oid)
        val valTlv = derTlv(0x04, value)
        return if (critical) derSeq(oidTlv, derBoolean(true), valTlv) else derSeq(oidTlv, valTlv)
    }

    private fun derBoolean(v: Boolean): ByteArray = derTlv(0x01, byteArrayOf(if (v) 0xFF.toByte() else 0x00))

    private fun derInteger(v: BigInteger): ByteArray = derTlv(0x02, v.toByteArray())

    private fun derUtcTime(epochSec: Long): ByteArray {
        val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return derTlv(0x17, fmt.format(Date(epochSec * 1000L)).toByteArray(Charsets.US_ASCII))
    }

    private fun derSeq(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (p in parts) out.write(p)
        return derTlv(0x30, out.toByteArray())
    }

    private fun derTlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = content.size
        when {
            len < 128 -> out.write(len)
            len < 256 -> {
                out.write(0x81)
                out.write(len)
            }
            else -> {
                out.write(0x82)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
        }
        out.write(content)
        return out.toByteArray()
    }
}
