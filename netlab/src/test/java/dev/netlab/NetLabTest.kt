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
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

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

    private fun localRequest(server: HttpServer) = runBlocking {
        val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
        Transport(client).send(Draft(url = "http://127.0.0.1:${server.address.port}/start").sample())
    }
}
