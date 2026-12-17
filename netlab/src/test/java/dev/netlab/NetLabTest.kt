package dev.netlab

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.FormBody
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.zip.GZIPOutputStream

class NetLabTest {
    @Test fun catalogPreservesTheSelectedHostAndProtocol() {
        val public = samples(Target.Public)
        assertEquals(19, public.size)
        assertEquals(methods.toSet() + "WS", public.map { it.method }.toSet())
        assertTrue(public.any { it.url.startsWith("http://") })
        assertTrue(public.any { it.url.startsWith("wss://") })

        val custom = samples(Target("https://example.test:9010/lab/", ""))
        assertTrue(custom.all { it.url.startsWith("https://example.test:9010/lab/") })
        assertTrue(samples(Target.Usb).all { it.request.url.host == "127.0.0.1" })
        assertThrows(IllegalArgumentException::class.java) { samples(Target("http://test?query=1", "")) }
        assertThrows(IllegalArgumentException::class.java) { samples(Target("https://test", "http://test")) }
    }

    @Test fun encodedQueryAndDistinctRequestBodies() {
        val tests = samples(Target.Emulator).map { it.request }
        assertEquals(listOf("one", "two"), tests.first().url.queryParameterValues("tag"))
        assertEquals("抓包测试", tests.first().url.queryParameter("q"))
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

    private fun localRequest(server: HttpServer) = runBlocking {
        val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
        Transport(client).send(Draft(url = "http://127.0.0.1:${server.address.port}/start").sample())
    }
}
