package dev.netlab

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.FormBody
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.security.KeyFactory
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.TrustManagerFactory
import javax.security.auth.x500.X500Principal

class NetLabTest {
    @Test fun acceptancePresetOnlySendsTheFourLocalRequests() {
        val target = Target("http://10.0.2.2:8888", "")
        assertEquals(Target.Acceptance, target)
        val requests = samples(target)
        assertEquals(listOf("/items?page=1", "/ads", "/feed", "/large").map { target.base + it },
            requests.map { it.url })
        assertTrue(requests.all { it is HttpSample && it.method == "GET" && it.waitForBreakpoints })
        for (other in listOf(Target.Public, Target.Usb, Target.Emulator, Target("http://example.test", ""))) {
            assertTrue(samples(other).none { it is HttpSample && it.waitForBreakpoints })
        }
    }

    @Test fun acceptanceWaitsForBothBreakpointsWithoutChangingNormalTimeouts() = runBlocking {
        val timeouts = mutableListOf<Pair<Long, Int>>()
        val transport = Transport(OkHttpClient.Builder()
            .callTimeout(12, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val callMs = TimeUnit.NANOSECONDS.toMillis(chain.call().timeout().timeoutNanos())
                timeouts.add(callMs to chain.readTimeoutMillis())
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").body("{}".toResponseBody()).build()
            }.build())
        val acceptance = transport.send(samples(Target.Acceptance).first())
        val ordinary = transport.send(samples(Target.Emulator).first())
        assertEquals(200, acceptance.response?.code)
        assertEquals(200, ordinary.response?.code)
        assertTrue(acceptance.sent.contains("Connection: close"))
        assertFalse(ordinary.sent.contains("Connection: close"))
        assertEquals(listOf(135_000L to 135_000, 12_000L to 10_000), timeouts)
    }

    @Test fun catalogPreservesTheSelectedHostAndProtocol() {
        val public = samples(Target.Public)
        assertEquals(2, public.count { it.scene == Scene.Protobuf })
        assertTrue(public.none { it !is HttpSample || it.h2c || it.url.contains("fixture-only") })
        assertEquals(methods.toSet() + "WS", public.map { it.method }.toSet())
        assertTrue(public.any { it.url.startsWith("http://") })
        assertTrue(public.any { it.url.startsWith("wss://") })

        val custom = samples(Target("https://example.test:9010/lab/", ""))
        val nonNsc = custom.filterNot { it is HttpSample && it.pinning == PinningMode.NETWORK_SECURITY_CONFIG }
        assertTrue(nonNsc.all { it.url.startsWith("https://example.test:9010/lab/") })
        assertEquals(5, custom.count { it.scene == Scene.Pinning })
        assertEquals(
            setOf(
                PinningMode.NETWORK_SECURITY_CONFIG,
                PinningMode.CUSTOM_TRUST_MANAGER,
                PinningMode.OKHTTP_PINNER,
                PinningMode.CUSTOM_HOSTNAME_VERIFIER,
                PinningMode.OKHTTP_INTERCEPTOR,
            ),
            custom.filterIsInstance<HttpSample>().filter { it.scene == Scene.Pinning }.map { it.pinning }.toSet(),
        )
        assertTrue(samples(Target.Usb).all { java.net.URI(it.url).host == "127.0.0.1" })
        assertThrows(IllegalArgumentException::class.java) { samples(Target("http://test?query=1", "")) }
        assertThrows(IllegalArgumentException::class.java) { samples(Target("https://test", "http://test")) }
    }

    @Test fun encodedQueryAndDistinctRequestBodies() {
        val tests = samples(Target.Emulator).filterIsInstance<HttpSample>().map { it.request }
        val query = tests.single { it.url.queryParameter("q") != null }.url
        assertEquals(listOf("one", "two"), query.queryParameterValues("tag"))
        assertEquals("抓包测试", query.queryParameter("q"))
        val bodies = tests.mapNotNull { it.body }
        val form = bodies.filterIsInstance<FormBody>().single()
        assertEquals("中文 & a+b=c", form.value(1))
        val upload = bodies.filterIsInstance<MultipartBody>().single()
        assertEquals(2, upload.size)
        assertTrue(upload.part(1).headers!!["Content-Disposition"]!!.contains("sample.txt"))
        assertEquals(4096L, tests.single { it.method == "PUT" }.body!!.contentLength())
    }

    @Test fun customHeadersAndMethodChanges() {
        val draft = Draft("POST", "http://example.test", "X-Sample: a:b\nX-Sample: c\nContent-Type: application/json", "{}")
        val post = draft.sample().request
        assertEquals(listOf("a:b", "c"), post.headers("X-Sample"))
        assertEquals("application/json", post.header("Content-Type"))
        assertEquals("{}", Buffer().also { post.body!!.writeTo(it) }.readUtf8())
        assertNull(draft.copy(method = "GET").sample().request.body)
        assertNull(draft.copy(method = "HEAD").sample().request.body)
        assertTrue(runCatching { draft.copy(headers = "missing separator").sample() }.isFailure)
        assertTrue(runCatching { draft.copy(url = "file:///tmp/file").sample() }.isFailure)
    }

    @Test fun redirectGzipAndErrorResponseShareTheRequestId() {
        val seen = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                seen.add(it.requestHeaders.getFirst("X-NetLab-Id"))
                if (it.requestURI.path == "/start") {
                    it.responseHeaders.add("Location", "/end")
                    it.sendResponseHeaders(302, -1)
                } else {
                    val data = ByteArrayOutputStream().apply {
                        GZIPOutputStream(this).use { zip -> zip.write("测试".toByteArray()) }
                    }.toByteArray()
                    it.responseHeaders.add("Content-Type", "text/plain")
                    it.responseHeaders.add("Content-Encoding", "gzip")
                    it.sendResponseHeaders(404, data.size.toLong())
                    it.responseBody.write(data)
                }
            }
        }
        server.start()
        try {
            val result = localRequest(server)
            assertEquals(listOf(result.id, result.id), seen)
            val reply = checkNotNull(result.response) { result.error.orEmpty() }
            assertEquals(404, reply.code)
            assertTrue(reply.headers.contains("302"))
            assertTrue(reply.headers.contains("gzip"))
            assertEquals("测试", reply.preview)
            assertEquals(6L, reply.bytes)
        } finally {
            server.stop(0)
        }
    }

    @Test fun binaryReadAndPreviewHaveLimits() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                val data = ByteArray(1024 * 1024 + 1) { it.toByte() }
                it.sendResponseHeaders(200, data.size.toLong())
                it.responseBody.write(data)
            }
        }
        server.start()
        try {
            val reply = checkNotNull(localRequest(server).response)
            assertTrue(reply.truncated)
            assertEquals(1024L * 1024, reply.bytes)
            assertTrue(reply.preview.startsWith("00010203"))
            assertEquals(257, reply.preview.length)
        } finally {
            server.stop(0)
        }
    }

    @Test fun unchangedStatusCanStillCarryARewrittenBody() = runBlocking {
        val digest = "stock=12".encodeUtf8().sha256().hex()
        val transport = Transport(OkHttpClient.Builder().addInterceptor { chain ->
            val value = chain.request().url.queryParameter("value")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("X-NetLab-Body-SHA256", digest).body("stock=$value".toResponseBody()).build()
        }.build())
        suspend fun get(value: Int) = transport.send(Draft(url = "http://example.test/?value=$value").sample())
        assertNull(get(12).difference)
        val changed = get(9)
        assertEquals(200, changed.response?.code)
        assertTrue(changed.difference!!.contains("SHA-256"))
    }

    @Test fun expectedPinsUseCurrentHttpbinRootsAndProbeOffCallingThread() = runBlocking {
        val defaultTransport = Transport()
        assertEquals(
            setOf(Transport.REAL_TEST_SERVER_PIN, Transport.REAL_TEST_ROOT_PIN),
            defaultTransport.expectedPinsFor("pin.netlab.test", 8766),
        )
        assertEquals(
            setOf(Transport.ISRG_ROOT_X2_PIN, Transport.ISRG_ROOT_X1_PIN),
            defaultTransport.expectedPinsFor("httpbin.org", 443),
        )

        // Dynamic TLS probe for a custom host must run on Dispatchers.IO (not caller thread)
        // and return the server's real SPKI pin.
        val fixtureDir = File("../tools/fixtures/netlab_pin")
        val cf = CertificateFactory.getInstance("X.509")
        val serverCert = fixtureDir.resolve("pin_server.pem").inputStream().use {
            cf.generateCertificate(it) as X509Certificate
        }
        val rootCert = fixtureDir.resolve("pin_root.pem").inputStream().use {
            cf.generateCertificate(it) as X509Certificate
        }
        val keyPem = fixtureDir.resolve("pin_server.key").readText()
            .lineSequence().filterNot { it.startsWith("-----") }.joinToString("")
        val sec1 = Base64.getDecoder().decode(keyPem)
        // Wrap SEC1 P-256 EC private key in PKCS#8 PrivateKeyInfo for JDK KeyFactory.
        fun derLen(n: Int): ByteArray = if (n < 128) byteArrayOf(n.toByte()) else byteArrayOf(0x81.toByte(), n.toByte())
        val pkcs8Body = byteArrayOf(
            0x02, 0x01, 0x00,
            0x30, 0x13,
            0x06, 0x07, 0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x02, 0x01,
            0x06, 0x08, 0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x03, 0x01, 0x07,
            0x04,
        ) + derLen(sec1.size) + sec1
        val pkcs8 = byteArrayOf(0x30) + derLen(pkcs8Body.size) + pkcs8Body
        val privateKey = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(pkcs8))

        val serverKs = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("server", privateKey, charArrayOf(), arrayOf(serverCert, rootCert))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(serverKs, charArrayOf())
        }
        val serverCtx = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }

        val trustKs = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("root", rootCert)
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(trustKs)
        }
        val clientCtx = SSLContext.getInstance("TLS").apply { init(null, tmf.trustManagers, null) }

        val callerThread = Thread.currentThread()
        var probeThread: Thread? = null
        val recordingFactory = object : javax.net.ssl.SSLSocketFactory() {
            private val delegate = clientCtx.socketFactory
            override fun getDefaultCipherSuites() = delegate.defaultCipherSuites
            override fun getSupportedCipherSuites() = delegate.supportedCipherSuites
            override fun createSocket(s: java.net.Socket, host: String, port: Int, autoClose: Boolean): java.net.Socket {
                probeThread = Thread.currentThread()
                return delegate.createSocket(s, host, port, autoClose)
            }
            override fun createSocket(host: String, port: Int) = delegate.createSocket(host, port)
            override fun createSocket(host: String, port: Int, localHost: java.net.InetAddress, localPort: Int) =
                delegate.createSocket(host, port, localHost, localPort)
            override fun createSocket(host: java.net.InetAddress, port: Int) = delegate.createSocket(host, port)
            override fun createSocket(address: java.net.InetAddress, port: Int, localAddress: java.net.InetAddress, localPort: Int) =
                delegate.createSocket(address, port, localAddress, localPort)
        }

        val serverSocket = serverCtx.serverSocketFactory.createServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        val acceptThread = Thread {
            runCatching {
                serverSocket.accept().use { sock ->
                    (sock as javax.net.ssl.SSLSocket).startHandshake()
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            val transport = Transport(probeSocketFactory = recordingFactory)
            val pins = transport.expectedPinsFor("127.0.0.1", serverSocket.localPort)
            assertNotNull(probeThread)
            assertNotSame("TLS probe must run off caller thread (Dispatchers.IO)", callerThread, probeThread)
            val expectedLeafPin = Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(serverCert.publicKey.encoded)
            )
            assertTrue(expectedLeafPin in pins)
        } finally {
            serverSocket.close()
            acceptThread.join(2_000)
        }

        // AxiomCap MITM certificates (by AxiomShadowExt OID or AxiomCap Debug CA CN) must be detected.
        assertFalse(defaultTransport.isAxiomMitmCert(serverCert))
        val mitmByOid = object : X509Certificate() {
            override fun getExtensionValue(oid: String?): ByteArray? =
                if (oid == Transport.AXIOM_SHADOW_EXT_OID) byteArrayOf(1, 2, 3) else null
            override fun getIssuerX500Principal() = serverCert.issuerX500Principal
            override fun getSubjectX500Principal() = serverCert.subjectX500Principal
            override fun getCriticalExtensionOIDs() = serverCert.criticalExtensionOIDs
            override fun getNonCriticalExtensionOIDs() = serverCert.nonCriticalExtensionOIDs
            override fun hasUnsupportedCriticalExtension() = false
            override fun checkValidity() {}
            override fun checkValidity(date: java.util.Date?) {}
            override fun getVersion() = serverCert.version
            override fun getSerialNumber() = serverCert.serialNumber
            @Deprecated("Deprecated in Java") override fun getIssuerDN() = serverCert.issuerDN
            @Deprecated("Deprecated in Java") override fun getSubjectDN() = serverCert.subjectDN
            override fun getNotBefore() = serverCert.notBefore
            override fun getNotAfter() = serverCert.notAfter
            override fun getTBSCertificate() = serverCert.tbsCertificate
            override fun getSignature() = serverCert.signature
            override fun getSigAlgName() = serverCert.sigAlgName
            override fun getSigAlgOID() = serverCert.sigAlgOID
            override fun getSigAlgParams() = serverCert.sigAlgParams
            override fun getIssuerUniqueID() = serverCert.issuerUniqueID
            override fun getSubjectUniqueID() = serverCert.subjectUniqueID
            override fun getKeyUsage() = serverCert.keyUsage
            override fun getBasicConstraints() = serverCert.basicConstraints
            override fun getEncoded() = serverCert.encoded
            override fun verify(key: java.security.PublicKey?) {}
            override fun verify(key: java.security.PublicKey?, sigProvider: String?) {}
            override fun toString() = "MitmOidCert"
            override fun getPublicKey() = serverCert.publicKey
        }
        assertTrue(defaultTransport.isAxiomMitmCert(mitmByOid))

        val mitmByCn = object : X509Certificate() {
            override fun getExtensionValue(oid: String?): ByteArray? = null
            override fun getIssuerX500Principal() = X500Principal("CN=AxiomCap Debug CA")
            override fun getSubjectX500Principal() = serverCert.subjectX500Principal
            override fun getCriticalExtensionOIDs() = serverCert.criticalExtensionOIDs
            override fun getNonCriticalExtensionOIDs() = serverCert.nonCriticalExtensionOIDs
            override fun hasUnsupportedCriticalExtension() = false
            override fun checkValidity() {}
            override fun checkValidity(date: java.util.Date?) {}
            override fun getVersion() = serverCert.version
            override fun getSerialNumber() = serverCert.serialNumber
            @Deprecated("Deprecated in Java") override fun getIssuerDN() = serverCert.issuerDN
            @Deprecated("Deprecated in Java") override fun getSubjectDN() = serverCert.subjectDN
            override fun getNotBefore() = serverCert.notBefore
            override fun getNotAfter() = serverCert.notAfter
            override fun getTBSCertificate() = serverCert.tbsCertificate
            override fun getSignature() = serverCert.signature
            override fun getSigAlgName() = serverCert.sigAlgName
            override fun getSigAlgOID() = serverCert.sigAlgOID
            override fun getSigAlgParams() = serverCert.sigAlgParams
            override fun getIssuerUniqueID() = serverCert.issuerUniqueID
            override fun getSubjectUniqueID() = serverCert.subjectUniqueID
            override fun getKeyUsage() = serverCert.keyUsage
            override fun getBasicConstraints() = serverCert.basicConstraints
            override fun getEncoded() = serverCert.encoded
            override fun verify(key: java.security.PublicKey?) {}
            override fun verify(key: java.security.PublicKey?, sigProvider: String?) {}
            override fun toString() = "MitmCnCert"
            override fun getPublicKey() = serverCert.publicKey
        }
        assertTrue(defaultTransport.isAxiomMitmCert(mitmByCn))
    }

    private fun localRequest(server: HttpServer) = runBlocking {
        val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
        Transport(client).send(Draft(url = "http://127.0.0.1:${server.address.port}/start").sample())
    }
}
