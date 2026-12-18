package dev.axiomcap

import android.util.Base64
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

internal class LocalOrigin : AutoCloseable {
    private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    val port: Int = server.localPort
    val requests = CopyOnWriteArrayList<String>()
    private val worker =
        Thread {
                while (!server.isClosed) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    Thread { handle(socket) }.start()
                }
            }
            .apply {
                isDaemon = true
                start()
            }

    private fun handle(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 5000
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            val target = requestLine.split(" ").getOrNull(1) ?: "/"
            requests.add(target)
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }
            val page = target.substringAfter("page=", "1").substringBefore("&")
            val items = if (page == "2") """["pine","fir"]""" else """["oak","lime"]"""
            val body = """{"page":"$page","items":$items}""".toByteArray(Charsets.UTF_8)
            val header =
                "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: application/json; charset=utf-8\r\n" +
                    "Content-Length: ${body.size}\r\n" +
                    "Connection: close\r\n\r\n"
            s.getOutputStream().write(header.toByteArray(Charsets.UTF_8))
            s.getOutputStream().write(body)
            s.getOutputStream().flush()
        }
    }

    override fun close() {
        runCatching { server.close() }
        worker.interrupt()
    }
}

@RunWith(AndroidJUnit4::class)
class WorkflowTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun realCaptureModesAndNoBuiltInClient() {
        val app = ui.activity.application as CapApp
        try {
            ui.runOnIdle {
                app.stop()
                app.selected = ""
                app.filterSession = ""
                app.tab = WorkspaceTab.CAPTURE
            }
            ui.onNodeWithText("开始抓包").assertIsDisplayed()
            ui.onNodeWithText("历史").assertIsDisplayed()
            ui.onNodeWithText("工具").assertIsDisplayed()
            ui.onNodeWithText("本机实验").assertDoesNotExist()
            ui.onNodeWithText("无需 VPN").assertDoesNotExist()

            ui.onNodeWithContentDescription("采集设置").assertDoesNotExist()
            ui.onNodeWithText("抓包方式").performClick()
            ui.onNodeWithText("底层方式").assertIsDisplayed()
            ui.onNodeWithText("Root 透明代理").assertIsDisplayed()
            ui.onNodeWithText("eBPF 旁路").assertIsDisplayed()
            ui.onNodeWithText("原始包旁路").assertDoesNotExist()
            ui.onNodeWithText("抓包证书").assertDoesNotExist()
            ui.onNodeWithText("本机实验").assertDoesNotExist()

            ui.onNode(hasText("Root 透明代理") and isSelectable()).performClick()
            ui.waitForIdle()
            assertEquals("tproxy", app.setup.backend)
            assertEquals("tproxy", app.config("debug").str("Backend"))
            ui.onNode(hasText("本地 VPN") and isSelectable()).performClick()
            ui.waitForIdle()
            assertEquals("vpn", app.setup.backend)

            ui.onNodeWithText("设备信息").performClick()
            ui.onNodeWithText("可用抓包方式").assertIsDisplayed()
            ui.onNodeWithText("本机实验", substring = true).assertDoesNotExist()

            val tproxy =
                Bridge.invoke("switch", "Config" to json("Mode" to "debug", "Backend" to "tproxy"))
            assertTrue(tproxy.optInt("Port4") > 0)
            assertTrue(tproxy.str("Session").isNotEmpty())
            Bridge.invoke("switch", "Config" to json("Mode" to "off"))

            val keys4 = RootProxy.procKeys("10.0.2.15", 54321, "10.0.2.2", 8888)
            assertNotNull(keys4)
            assertEquals("0F02000A:D431", keys4!!.v4Local)
            assertEquals("0202000A:22B8", keys4.v4Remote)
            assertEquals("0000000000000000FFFF00000F02000A:D431", keys4.v6Local)
            assertEquals("0000000000000000FFFF00000202000A:22B8", keys4.v6Remote)
            assertEquals("D431", keys4.localPortHex)

            val keys6 = RootProxy.procKeys("2001:db8::1", 44321, "2606:2800:220:1::1", 443)
            assertNotNull(keys6)
            assertEquals("-", keys6!!.v4Local)
            assertTrue(keys6.v6Remote.endsWith(":01BB"))

            assertThrows(IllegalStateException::class.java) {
                Bridge.invoke("switch", "Config" to json("Mode" to "debug", "Backend" to "lab"))
            }
            assertThrows(IllegalStateException::class.java) {
                Bridge.invoke("sample", "Path" to "/items?page=1")
            }
        } finally {
            ui.runOnIdle {
                app.stop()
                app.tab = WorkspaceTab.CAPTURE
            }
        }
    }

    @Test
    fun observationCannotPauseOrRewrite() {
        val data =
            "GET /items?page=1 HTTP/1.1\r\nHost: api.test\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n[]"
        val observed =
            Bridge.invoke(
                "import",
                "Action" to "https",
                "Data" to Base64.encodeToString(data.toByteArray(), Base64.NO_WRAP),
            )
        val row = Bridge.invoke("detail", "ID" to observed.str("ID"))
        assertFalse(row.ticket())
        assertTrue(row.optBoolean("CanReplay"))
        assertEquals("https://api.test/items?page=1", row.getJSONObject("Request").str("URL"))
        Bridge.invoke("delete", "Session" to observed.str("Session"))
    }

    @Test
    fun protobufWirePreviewPreservesOriginalBytes() {
        val wire = byteArrayOf(8, 42)
        val message = json(
            "Headers" to json("Content-Type" to JSONArray().put("application/protobuf")),
            "Body" to Base64.encodeToString(wire, Base64.NO_WRAP),
        )
        assertEquals("#1  varint  42", message.formattedBody(message.body()))
        assertArrayEquals(wire, message.body())
    }

    @Test
    fun previewDoesNotChangeCompressedBytes() {
        val output = java.io.ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(output).use { it.write("测试正文".toByteArray()) }
        val wire = output.toByteArray()
        val message = json(
            "Headers" to json("Content-Encoding" to JSONArray().put("gzip")),
            "Body" to Base64.encodeToString(wire, Base64.NO_WRAP),
            "Size" to wire.size,
        )
        assertEquals("测试正文", message.formattedBody(message.body()))
        assertArrayEquals(wire, message.body())
    }

    @Test
    fun importDecodedMultiplexedExchanges() {
        for (version in listOf("2", "3")) {
            val data =
                "GET /events HTTP/$version\r\nHost: api.test\r\n\r\n" +
                    "HTTP/$version 200 OK\r\nContent-Type: text/event-stream\r\n\r\ndata: ok\n\n"
            val imported = Bridge.invoke(
                "import", "Action" to "https",
                "Data" to Base64.encodeToString(data.toByteArray(), Base64.NO_WRAP),
            )
            try {
                val row = Bridge.invoke("detail", "ID" to imported.str("ID"))
                assertFalse(row.ticket())
                assertTrue(row.optBoolean("CanReplay"))
                assertEquals("HTTPS/$version", row.str("Protocol"))
                assertEquals("SSE", row.str("Application"))
                assertTrue("HTTP/$version" in row.protocolTags())
                assertEquals("data: ok\n\n", row.getJSONObject("Response").body().decodeToString())
            } finally {
                Bridge.invoke("delete", "Session" to imported.str("Session"))
            }
        }
    }

    @Test
    fun archiveReloadAndIndependentReplay() {
        fun waitFor(predicate: (Json) -> Boolean): Json {
            repeat(100) {
                Bridge.invoke("snapshot")
                    .getJSONArray("Rows")
                    .objects()
                    .firstOrNull(predicate)
                    ?.let {
                        return it
                    }
                Thread.sleep(40)
            }
            error("record did not reach expected state")
        }
        val sessionId = "workflow_replay01"
        val rowId = "wf_row01"
        val seedFile = File.createTempFile("seed", ".json", ui.activity.cacheDir)
        val archiveFile = File.createTempFile("roundtrip", ".json", ui.activity.cacheDir)
        LocalOrigin().use { origin ->
            try {
                val origBody = """{"page":"1","items":["oak","lime"]}"""
                val editedBody = "[]"
                val row =
                    json(
                        "ID" to rowId,
                        "Session" to sessionId,
                        "At" to System.currentTimeMillis(),
                        "Duration" to 12,
                        "Source" to "本地 VPN",
                        "App" to "dev.netlab",
                        "IP" to "127.0.0.1",
                        "Port" to origin.port,
                        "Host" to "127.0.0.1",
                        "Protocol" to "HTTP/1.1",
                        "Method" to "GET",
                        "Path" to "/items?page=1",
                        "State" to "已修改",
                        "ResponseAction" to "修改放行",
                        "Code" to 200,
                        "DeliveredCode" to 200,
                        "CanReplay" to true,
                        "Request" to
                            json(
                                "Method" to "GET",
                                "URL" to "http://127.0.0.1:${origin.port}/items?page=1",
                                "Headers" to json("Accept" to JSONArray().put("application/json")),
                                "Body" to "",
                                "Size" to 0,
                            ),
                        "Response" to
                            json(
                                "Code" to 200,
                                "Headers" to
                                    json("Content-Type" to JSONArray().put("application/json")),
                                "Body" to
                                    Base64.encodeToString(origBody.toByteArray(), Base64.NO_WRAP),
                                "Size" to origBody.length,
                            ),
                        "Delivered" to
                            json(
                                "Code" to 200,
                                "Headers" to
                                    json("Content-Type" to JSONArray().put("application/json")),
                                "Body" to
                                    Base64.encodeToString(editedBody.toByteArray(), Base64.NO_WRAP),
                                "Size" to editedBody.length,
                            ),
                    )
                seedFile.writeText(json("Version" to 1, "Rows" to JSONArray().put(row)).toString())
                Bridge.invoke("open", "Path" to seedFile.path)
                archiveFile.writeBytes(Bridge.bytes("archive", "Session" to sessionId))
                Bridge.invoke("delete", "Session" to sessionId)
                Bridge.invoke("open", "Path" to archiveFile.path)

                val stored = Bridge.invoke("detail", "ID" to rowId)
                assertNotEquals(
                    stored.getJSONObject("Delivered").str("Body"),
                    stored.getJSONObject("Response").str("Body"),
                )
                val copy =
                    stored
                        .getJSONObject("Request")
                        .copy()
                        .put("URL", "http://127.0.0.1:${origin.port}/items?page=2")
                val child = Bridge.invoke("replay", "Original" to stored, "Edit" to copy)
                val result = waitFor {
                    it.str("ID") == child.str("ID") && it.str("State") == "已完成"
                }
                assertEquals(rowId, result.str("Parent"))
                val detail = Bridge.invoke("detail", "ID" to result.str("ID"))
                val body =
                    String(
                        Base64.decode(detail.getJSONObject("Response").str("Body"), Base64.DEFAULT)
                    )
                assertEquals("2", Json(body).str("page"))
                assertTrue(origin.requests.contains("/items?page=2"))
            } finally {
                runCatching { Bridge.invoke("delete", "Session" to sessionId) }
                seedFile.delete()
                archiveFile.delete()
            }
        }
    }
}
