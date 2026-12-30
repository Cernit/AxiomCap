package dev.netlab

import com.google.protobuf.CodedInputStream
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.decodeBase64
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.URI

class CatalogTest {
    private val local = samples(Target.Emulator)
    private val http = local.filterIsInstance<HttpSample>()
    private fun HttpSample.payload(): ByteString =
        Buffer().also { request.body!!.writeTo(it) }.readByteString()

    @Test fun presetsOnlySendToTheirAdvertisedServices() {
        val public = samples(Target.Public)
        assertEquals(31, public.size)
        assertEquals(5, public.count { it.scene == Scene.Pinning })
        val publicNsc = public.filterIsInstance<HttpSample>().single { it.pinning == PinningMode.NETWORK_SECURITY_CONFIG }
        assertTrue(publicNsc.hint.contains("pin.netlab.test"))
        assertTrue(publicNsc.hint.contains("tools/pin_origin.py"))
        assertEquals(53, local.size)
        assertEquals(10, local.groupBy { it.scene }.size)
        assertEquals(setOf(8765, 8766, 8767), local.map { URI(it.url).port }.toSet())
        assertTrue(local.all { URI(it.url).host == "10.0.2.2" && it.hint.isNotBlank() })
        assertTrue(public.all { URI(it.url).host in setOf("httpbin.org", "ws.postman-echo.com") })
        assertFalse(public.any { it.scene in setOf(Scene.Shop, Scene.Plugins, Scene.DNS, Scene.RPC) })

        val custom = Target("https://example.test:9010/lab/", "")
        val fixtures = samples(custom.copy(echo = true))
        val nonNsc = fixtures.filterNot { it is HttpSample && it.pinning == PinningMode.NETWORK_SECURITY_CONFIG }
        assertTrue(nonNsc.all { it.url.startsWith(custom.base) })
        assertTrue(fixtures.any { it is HttpSample && it.pinning == PinningMode.NETWORK_SECURITY_CONFIG && URI(it.url).host == "pin.netlab.test" })
        assertTrue(fixtures.all { it is HttpSample && !it.h2c && !it.socket })
        assertTrue(samples(custom).none { it.url.contains("/checks/") || it.url.contains("/v2/") })
        assertThrows(IllegalArgumentException::class.java) { samples(Target.Public.copy(echo = true)) }
        assertThrows(IllegalArgumentException::class.java) { samples(Target.Acceptance.copy(echo = true)) }
    }

    @Test fun lanIsExplicitAndKeepsAllTrafficOnOnePrivateAddress() {
        for (host in listOf("192.168.1.15", "172.16.1.1", "172.31.0.3", "10.0.2.2")) {
            val requests = samples(Target.lan(host))
            assertEquals(50, requests.size)
            assertTrue(requests.all { URI(it.url).let { uri -> uri.host == host && uri.port == 8765 } })
            assertEquals(1, requests.count { it.method == "WS" })
        }
        for (bad in listOf("0.0.0.0", "10.1.2.256", "192.168.01.2", "10.0.0.1/path", "172.32.0.1", "8.8.8.8")) {
            assertThrows(IllegalArgumentException::class.java) { Target.lan(bad) }
        }
    }

    @Test fun filtersHavePredictableScopeAndPreserveWorkflowOrder() {
        assertEquals(local.filter { it.method == "GET" }, local.filter { it.matches(" get ") })
        assertEquals(2, local.count { it.matches("/dns-query") })
        assertEquals(2, local.count { it.matches("MQTT") })
        assertEquals(2, local.count { it.matches("gRpC-WeB") })
        assertTrue(local.none { it.matches("unknown-endpoint") })
        val shop = http.filter { it.matches("商城") }
        assertEquals(listOf(200, 503, 200, 200), shop.map { it.expectedCode })
        assertEquals(shop[1].url, shop[2].url)
        assertEquals(listOf("1", "2"), shop.slice(1..2).map { it.request.header("X-NetLab-Attempt") })
    }

    @Test fun itemMatchesTheWireTypesAndValuesInInventoryProto() {
        val sample = http.single { it.path == "/proto/item" }
        val bytes = sample.payload()
        assertEquals(67, bytes.size)
        assertEquals("application/protobuf", sample.request.body!!.contentType().toString())
        val public = samples(Target.Public).filterIsInstance<HttpSample>().filter { it.scene == Scene.Protobuf }
        assertEquals(listOf("http", "https"), public.map { it.request.url.scheme })
        assertTrue(public.all { it.payload() == bytes })
        with(CodedInputStream.newInstance(bytes.toByteArray())) {
            assertEquals(8, readTag())
            assertEquals(150, readUInt32())
            assertEquals(18, readTag())
            assertEquals("青柠", readStringRequireUtf8())
            assertEquals(29, readTag())
            assertEquals(0x12345678, readFixed32())
            assertEquals(33, readTag())
            assertEquals(0x0102030405060708L, readFixed64())
            assertEquals(42, readTag())
            assertArrayEquals(byteArrayOf(0, -1, -128), readByteArray())
            assertEquals(50, readTag())
            val packed = pushLimit(readUInt32())
            assertEquals(listOf(1, 150, 300), List(3) { readUInt32() })
            assertTrue(isAtEnd)
            popLimit(packed)
            assertEquals(58, readTag())
            val nested = pushLimit(readUInt32())
            assertEquals(10, readTag())
            assertEquals("杭州", readStringRequireUtf8())
            assertEquals(16, readTag())
            assertEquals(2, readUInt32())
            assertTrue(isAtEnd)
            popLimit(nested)
            assertEquals(64, readTag())
            assertEquals(-3, readSInt32())
            for (tag in listOf("fruit", "local")) {
                assertEquals(74, readTag())
                assertEquals(tag, readStringRequireUtf8())
            }
            assertEquals(80, readTag())
            assertEquals(12, readUInt32())
            assertTrue(isAtEnd)
        }
    }

    @Test fun rpcRequestsWrapOneItemAndReserveH2cForTheNativeListener() {
        val calls = http.filter { it.scene == Scene.RPC }
        assertEquals(4, calls.size)
        assertEquals(1, calls.count { it.h2c })
        for (call in calls) {
            val media = call.request.body!!.contentType().toString()
            val bytes = if ("web-text" in media) call.payload().utf8().decodeBase64()!! else call.payload()
            val buffer = Buffer().write(bytes)
            assertEquals(0, buffer.readByte().toInt())
            assertEquals(itemBytes.size, buffer.readInt())
            assertEquals(itemBytes, buffer.readByteString())
            if (media.startsWith("application/connect+")) assertEquals("1", call.request.header("Connect-Protocol-Version"))
            if (call.h2c) {
                assertEquals("trailers", call.request.header("TE"))
                assertEquals(8766, call.request.url.port)
            } else assertEquals(8765, call.request.url.port)
        }
    }

    @Test fun offlineExampleContainsTheSameCompleteRequestAndResponse() {
        val wire = Buffer().write(File("../tools/fixtures/http/netlab-protobuf.http").readBytes())
        fun message(start: String): ByteString {
            assertEquals(start, wire.readUtf8LineStrict())
            val headers = generateSequence { wire.readUtf8LineStrict().ifEmpty { null } }
                .associate { it.substringBefore(':') to it.substringAfter(':').trim() }
            assertEquals("application/protobuf", headers["Content-Type"])
            val data = wire.readByteString(headers.getValue("Content-Length").toLong())
            headers["X-NetLab-Body-SHA256"]?.let { assertEquals(it, data.sha256().hex()) }
            return data
        }
        assertEquals(itemBytes, message("POST /proto/item HTTP/1.1"))
        assertEquals(itemBytes.hex().dropLast(2) + "09", message("HTTP/1.1 200 OK").hex())
        assertTrue(wire.exhausted())
    }

    @Test fun binaryEditorIsLosslessAndDoesNotCarryGeneratedHeaders() {
        val protobuf = http.single { it.path == "/proto/item" }
        val draft = protobuf.toDraft()!!
        assertEquals(BodyFormat.Hex, draft.format)
        assertEquals("Content-Type: application/protobuf", draft.headers)
        assertEquals(itemBytes, draft.sample().payload())
        val b64 = draft.copy(body = itemBytes.base64(), format = BodyFormat.Base64)
        assertEquals(itemBytes, b64.sample().payload())
        assertEquals(itemBytes, b64.sample().toDraft()!!.sample().payload())
        assertEquals("0080ff", draft.copy(body = "00 80\nFF").sample().payload().hex())
        assertNull(draft.copy(method = "HEAD", body = "invalid hex").sample().request.body)
        assertThrows(IllegalArgumentException::class.java) { draft.copy(body = "012").sample() }
        assertThrows(IllegalArgumentException::class.java) { draft.copy(body = "zz").sample() }
        assertThrows(IllegalArgumentException::class.java) { b64.copy(body = "!!").sample() }
        val order = http.first { it.path == "/v2/orders" }
        val edited = order.toDraft()!!.sample()
        assertEquals(order.payload(), edited.payload())
        assertEquals(listOf("shop", "android"), edited.request.headers("X-Tag"))
        assertTrue(http.filter { it.path == "/upload" || it.h2c || it.socket }.all { it.toDraft() == null })
    }

    @Test fun expectedErrorsAreDistinctFromUnexpectedReplies() {
        fun result(path: String, code: Int, media: String? = null) =
            Record(http.first { it.path == path }, "id", "", 0, "", Exchange(code, "http/1.1", 0, "", "",
                mediaType = media), null)
        assertNull(result("/status/500", 500).difference)
        assertNotNull(result("/status/500", 200).difference)
        assertNull(result("/proto/item", 200, "application/protobuf").difference)
        assertNotNull(result("/proto/item", 200, "application/json").difference)
    }
}
