package dev.netlab

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/** Explicit opt-in: run against a local "uv run netlab/echo.py", never a public service. */
class EchoIntegrationTest {
    @Test fun protobufEditorRoundTripsModifiedFieldsAndRejectsTruncatedInput() = runBlocking {
        assumeTrue(System.getenv("NETLAB_ECHO_TEST") == "1")
        val transport = Transport(OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
            .callTimeout(12, TimeUnit.SECONDS).build())
        val sample = samples(Target.Usb).single { it.path == "/proto/item" }
        val draft = checkNotNull(sample.toDraft())
        // Change the ID to 300 and the stock to 7. The service must preserve
        // the new ID and all the other fields, updating only the stock to 9.
        val edited = draft.body.replaceFirst("089601", "08ac02").dropLast(2) + "07"
        val reply = transport.send(draft.copy(body = edited).sample())
        assertEquals(200, reply.response?.code)
        assertEquals(edited.dropLast(2) + "09", reply.response?.preview)
        assertNull(reply.difference)
        val truncated = transport.send(draft.copy(body = "12 06 61 62 63").sample())
        assertEquals(400, truncated.response?.code)
        assertEquals("Invalid netlab.v1.Item", truncated.response?.preview)
    }

    @Test fun catalogAndLocalServiceAgree() = runBlocking {
        assumeTrue(System.getenv("NETLAB_ECHO_TEST") == "1")
        val raw = mutableMapOf<String, ByteString>()
        val transport = Transport(OkHttpClient.Builder().proxy(Proxy.NO_PROXY).addInterceptor { chain ->
            val response = chain.proceed(chain.request())
            val media = response.header("Content-Type").orEmpty()
            if (media.startsWith("application/grpc") || media.startsWith("application/connect+")) {
                raw[media] = response.peekBody(1024).byteString()
            }
            response
        }
            .callTimeout(12, TimeUnit.SECONDS).build())
        val records = samples(Target.Usb).map { sample ->
            assertEquals("127.0.0.1", java.net.URI(sample.url).host)
            transport.send(sample, "test-run")
        }
        val problems = records.mapNotNull { record ->
            (record.error ?: record.difference)?.let { "${record.sample.title}: $it\n${record.response}" }
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
        assertTrue(records.filter { it.sample is HttpSample }.all { it.sent.contains("X-NetLab-Run: test-run") })
        fun responses(scene: Scene) = records.filter { it.sample.scene == scene }.map { it.response!! }

        val shop = responses(Scene.Shop)
        assertEquals(listOf(200, 503, 200, 200), shop.map { it.code })
        assertTrue(shop.all { it.headers.contains("X-NetLab-Body-SHA256:") })
        assertTrue(shop.first().preview.contains("\"stock\": 12"))
        assertEquals(shop.first().preview.replace("12", "9"), shop.last().preview)
        val plugins = responses(Scene.Plugins)
        assertTrue(plugins[0].preview.contains("Lime"))
        assertTrue(plugins[1].preview.contains("\"errors\""))
        assertTrue(plugins[2].preview.contains("\"shop\", \"android\""))
        assertTrue(plugins[3].preview.contains("\"code\": 1001"))
        assertTrue(plugins[4].headers.contains("Set-Cookie:"))
        assertFalse(plugins[4].headers.contains("sessionid=fixture"))
        val protobuf = responses(Scene.Protobuf)
        val updated = itemBytes.hex().dropLast(2) + "09"
        assertEquals(listOf(updated, updated, "1206616263"), protobuf.map { it.preview })
        assertTrue(protobuf[1].headers.contains("gzip"))
        val rpc = responses(Scene.RPC)
        val binary = Buffer().write(raw.getValue("application/grpc-web+proto"))
        assertEquals(itemBytes, binary.frame(0))
        val compressed = binary.frame(1)
        assertEquals(updated, GZIPInputStream(Buffer().write(compressed).inputStream()).use {
            Buffer().apply { readFrom(it) }.readByteString().hex()
        })
        assertEquals("grpc-status: 0\r\n", binary.frame(0x80).utf8())
        assertTrue(binary.exhausted())
        val text = Buffer().write(raw.getValue("application/grpc-web-text+proto").utf8().decodeBase64()!!)
        assertEquals(itemBytes, text.frame(0))
        assertTrue(text.frame(0x80).utf8().startsWith("grpc-status: 7\r\n"))
        assertTrue(text.exhausted())
        val connect = Buffer().write(raw.getValue("application/connect+proto"))
        assertEquals(itemBytes, connect.frame(0))
        assertEquals(updated, connect.frame(0).hex())
        assertEquals("{}".encodeUtf8(), connect.frame(2))
        assertTrue(connect.exhausted())
        val grpc = Buffer().write(raw.getValue("application/grpc"))
        assertEquals(itemBytes, grpc.frame(0))
        assertEquals(updated, grpc.frame(0).hex())
        assertTrue(grpc.exhausted())
        assertTrue(rpc.last().headers.contains("grpc-status: 0"))
        assertEquals(144L, rpc.last().bytes)
        assertTrue(responses(Scene.Streams).first().preview.contains("id: 3"))
        assertTrue(responses(Scene.Streams).any { it.code == 101 })
        val mqtt = records.filter { it.sample is MqttSample }
        assertEquals(2, mqtt.size)
        assertTrue(mqtt.first().response!!.preview.contains("Lime"))
        assertEquals(itemBytes.hex(), mqtt.last().response!!.preview)
        val dns = responses(Scene.DNS)
        assertEquals(dns.first().preview, dns.last().preview)
        assertTrue(dns.first().preview.endsWith("0000003c0004c000022a"))
        val transfers = responses(Scene.Transfer)
        assertTrue(transfers.any { it.preview.contains("\"bytes\": 262144") })
        assertTrue(transfers.any { it.bytes == 524288L })
    }

    private fun Buffer.frame(flags: Int): ByteString {
        assertEquals(flags, readByte().toInt() and 255)
        return readByteString(readInt().toLong())
    }
}
