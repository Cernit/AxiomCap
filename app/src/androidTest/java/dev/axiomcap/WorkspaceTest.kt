package dev.axiomcap

import android.util.Base64
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.suqi8.coui.kmp.theme.COUITheme
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkspaceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun waitText(text: String) {
        ui.waitUntil(8000) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun sync(block: suspend () -> Unit) = runBlocking {
        withContext(Dispatchers.Main) { block() }
    }

    private fun seedSession(sessionId: String, rows: List<Json>, persist: Boolean = false): File {
        val file = File.createTempFile(sessionId, ".json", ui.activity.cacheDir)
        val array = JSONArray()
        rows.forEach { array.put(it) }
        file.writeText(json("Version" to 1, "Rows" to array).toString())
        Bridge.invoke("open", "Path" to file.path, "Out" to if (persist) (ui.activity.application as CapApp).recordings.root else null)
        return file
    }

    @Test
    fun httpsStatusDescribesTheRecordedOutcomeAndSkipsPlainHttp() {
        val tls = json("Protocol" to "TLS", "Host" to "api.example.test")
        val request = json("Protocol" to "HTTPS/2", "Request" to json(), "Host" to "api.example.test")
        var record by mutableStateOf(tls.copy().put("TLSReason", "handshake"))
        ui.runOnUiThread {
            ui.activity.setContent { COUITheme(colors = theme) { HttpsResult(record) } }
        }
        ui.onNodeWithText("握手失败").assertHasNoClickAction()
        ui.runOnIdle { record = tls.copy().put("TLSReason", "excluded") }
        ui.onNodeWithText("加密透传").assertHasNoClickAction()
        ui.runOnIdle { record = request.copy().put("ReadOnly", true) }
        ui.onNodeWithText("旁路已还原").assertHasNoClickAction()
        assertNull(record.passthroughHost(HttpsPolicy()))
        ui.runOnIdle { record = request.copy().put("Source", HAR_SOURCE) }
        ui.onNodeWithText("已导入明文").assertHasNoClickAction()
        assertNull(record.passthroughHost(HttpsPolicy()))
        ui.runOnIdle { record = request.copy().put("Protocol", "HTTP/1.1") }
        ui.onNodeWithText("HTTPS 解析").assertDoesNotExist()
        assertNull(record.passthroughHost(HttpsPolicy()))
        assertNull(request.passthroughHost(HttpsPolicy(exclude = listOf("*.example.test"))))
        assertNull(request.copy().put("Host", "127.0.0.1").passthroughHost(HttpsPolicy()))
        assertNull(request.copy().put("Parent", "original").passthroughHost(HttpsPolicy()))
    }

    @Test
    fun replayCopyAndCompare() {
        val app = ui.activity.application as CapApp
        val sessionId = "replayui01"
        var seedFile: File? = null
        LocalOrigin().use { origin ->
            try {
                val origBody = """{"page":"1","items":["oak","lime"]}"""
                val row =
                    json(
                        "ID" to "replay_orig1",
                        "Session" to sessionId,
                        "At" to System.currentTimeMillis(),
                        "Duration" to 15,
                        "Source" to "本地 VPN",
                        "App" to "dev.netlab",
                        "IP" to "127.0.0.1",
                        "Port" to origin.port,
                        "Host" to "127.0.0.1",
                        "Protocol" to "HTTP/1.1",
                        "Method" to "GET",
                        "Path" to "/items?page=1",
                        "State" to "已完成",
                        "Code" to 200,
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
                    )
                seedFile = seedSession(sessionId, listOf(row))
                sync {
                    app.refresh()
                    app.book.select(sessionId, WorkspaceTab.CAPTURE)
                    app.category = 0
                    app.filter = RecordFilter()
                    app.selected = ""
                }
                waitText("/items?page=1")
                ui.onNodeWithText("/items?page=1").performClick()
                waitText("响应正文")
                ui.onNodeWithText("历史").assertDoesNotExist()
                ui.onNodeWithText("请求").performClick()
                ui.onNodeWithText("正文为空", substring = true).assertExists()
                ui.onNodeWithText("重放").performClick()
                ui.onNodeWithContentDescription("参数值").performTextReplacement("2")
                androidx.test.espresso.Espresso.closeSoftKeyboard()
                ui.onNodeWithText("确认发送").assertIsDisplayed().performClick()
                waitText("发送新请求")
                ui.onNodeWithText("发送新请求").performClick()
                waitText("只看差异")
                ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("items[1]"))
                ui.onNodeWithText("items[1]").assertIsDisplayed()
                assertTrue(origin.requests.contains("/items?page=2"))
                ui.onNodeWithContentDescription("重放记录详情").performClick()
                waitText("请求详情")
                ui.onNodeWithText("响应").performClick()
                waitText("与原记录对比")
                ui.onNodeWithText("与原记录对比").performScrollTo().performClick()
                waitText("记录对比")
                ui.onNodeWithText("完成").performClick()
                waitText("与原记录对比")
                ui.onNodeWithContentDescription("更多操作").performClick()
                ui.onNodeWithText("重放对比").performScrollTo().performClick()
                waitText("查看原记录")
                ui.onNodeWithText("查看原记录").performClick()
                waitText("/items?page=1")
            } finally {
                ui.runOnIdle {
                    app.selected = ""
                    app.book.followCapture()
                    app.tab = WorkspaceTab.CAPTURE
                }
                runCatching { Bridge.invoke("delete", "Session" to sessionId) }
                sync { app.refresh() }
                seedFile?.delete()
            }
        }
    }

    @Test
    fun expiredBreakpointPreservesUnsentText() {
        val app = ui.activity.application as CapApp
        var live by mutableStateOf(true)
        var closed by mutableStateOf(false)
        val body = """{"page":"1","items":["oak","lime"]}"""
        val hold =
            json(
                "ID" to "bp_expired_1",
                "Method" to "GET",
                "Path" to "/items?page=1",
                "Host" to "api.example.test",
                "Source" to "本地 VPN",
                "State" to "等待响应",
                "Ticket" to "tok_expired_1",
                "Deadline" to (System.currentTimeMillis() + 60_000L),
                "Response" to
                    json(
                        "Code" to 200,
                        "Headers" to json("Content-Type" to JSONArray().put("application/json")),
                        "Body" to Base64.encodeToString(body.toByteArray(), Base64.NO_WRAP),
                        "Size" to body.length,
                    ),
            )
        try {
            ui.runOnUiThread {
                ui.activity.setContent {
                    COUITheme(colors = theme) {
                        if (closed) Workspace(app)
                        else
                            ExchangeEditor(app, hold, replay = false, live = live) { closed = true }
                    }
                }
            }
            waitText("响应尚未交付")
            ui.onNodeWithContentDescription("编辑正文").performTextReplacement("[")
            ui.onNodeWithText("JSON 无效").assertExists()
            ui.onNodeWithContentDescription("编辑正文").performTextReplacement("[123]")
            ui.onNodeWithText("JSON 有效").assertExists()
            ui.runOnIdle { live = false }
            waitText("已失效")
            ui.onNodeWithText("修改后放行").assertDoesNotExist()
            ui.onNodeWithContentDescription("编辑正文").assertDoesNotExist()
            ui.onNodeWithText("[123]").assertExists()
            ui.onNodeWithText("返回等待队列").performClick()
            ui.onNodeWithText("暂无等待中的断点").assertExists()
        } finally {
            ui.runOnIdle {
                app.tab = WorkspaceTab.CAPTURE
                app.ruleTab = RuleTab.BREAKPOINTS
                app.book.followCapture()
            }
        }
    }

    @Test
    fun combinedFilterMatchesAcrossDimensions() {
        val row =
            json(
                "Method" to "GET",
                "Protocol" to "HTTPS/1.1",
                "Host" to "api.test",
                "Code" to 200,
                "CanReplay" to true,
                "Partial" to true,
                "Path" to "/items?page=1",
                "Hits" to JSONArray().put(json("Action" to "response")),
            )
        val filter =
            RecordFilter(
                query = "/items",
                host = "api.test",
                protocols = setOf("HTTP", "TLS"),
                methods = setOf("GET", "POST"),
                status = 2,
                content = 1,
                breakpoint = true,
            )
        assertTrue(filter.matches(row, 1))
        assertFalse(filter.matches(row, 2))
        assertFalse(filter.copy(status = 4).matches(row, 1))
        assertFalse(filter.copy(methods = setOf("POST")).matches(row, 1))
        assertFalse(filter.matches(row.copy().put("Hits", JSONArray()), 1))
    }

    @Test
    fun protocolFiltersPreserveApplicationAndTransport() {
        val h3 = json(
            "Method" to "POST", "Protocol" to "HTTPS/3", "Application" to "DoH",
            "Transport" to "QUIC v2", "ALPN" to "h3", "StreamID" to "0",
        )
        for (tag in listOf("HTTP", "HTTP/3", "QUIC", "DoH", "DNS"))
            assertTrue(RecordFilter(protocols = setOf(tag)).matches(h3, 1))
        assertFalse(RecordFilter(protocols = setOf("HTTP/2", "TLS")).matches(h3, 1))
        assertFalse(RecordFilter(content = 3).matches(h3, 0))
        assertTrue(RecordFilter(query = "http/3").matches(h3, 0))
        val opaque = json("Protocol" to "QUIC", "ALPN" to "h3")
        assertTrue(RecordFilter(protocols = setOf("QUIC"), content = 3).matches(opaque, 2))
        assertFalse(RecordFilter(protocols = setOf("HTTP/3")).matches(opaque, 0))
        val grpc = json(
            "Method" to "POST", "Protocol" to "HTTPS/2", "Application" to "gRPC",
            "Code" to 200, "GRPCStatus" to "7",
        )
        assertTrue(RecordFilter(protocols = setOf("HTTP/2")).matches(grpc, 3))
        assertTrue(RecordFilter(query = "grpc").matches(grpc, 1))
        assertFalse(RecordFilter().matches(grpc.put("GRPCStatus", "0"), 3))
    }

    @Test
    fun archiveDisplaysMessagesAndOriginalTrailers() {
        val app = ui.activity.application as CapApp
        val session = "archiveprotocol01"
        val ws = json(
            "ID" to "protocol_ws", "Session" to session, "At" to System.currentTimeMillis(),
            "Host" to "api.test", "Path" to "/live", "Source" to "本地 VPN",
            "Protocol" to "HTTPS/1.1", "Application" to "WebSocket", "Method" to "GET",
            "Code" to 101, "State" to "连接结束", "MessageCount" to 1,
            "Messages" to JSONArray().put(json(
                "At" to System.currentTimeMillis(), "Kind" to "文本", "Size" to 5,
                "Outgoing" to true, "Body" to "aGVsbG8=",
            )),
            "Request" to json("Method" to "GET", "URL" to "https://api.test/live"),
            "Response" to json("Code" to 101),
        )
        val rpc = json(
            "ID" to "protocol_rpc", "Session" to session, "At" to System.currentTimeMillis(),
            "Host" to "api.test", "Path" to "/example.Service/Call", "Source" to "本地 VPN",
            "Protocol" to "HTTPS/2", "Application" to "gRPC", "Method" to "POST",
            "Code" to 200, "State" to "已完成", "GRPCStatus" to "7",
            "Request" to json("Method" to "POST", "URL" to "https://api.test/example.Service/Call"),
            "Response" to json(
                "Code" to 200,
                "Headers" to json("Content-Type" to JSONArray().put("application/grpc")),
                "Body" to "AAAAAARwb25n",
                "Size" to 9,
                "Trailers" to json(
                    "Grpc-Status" to JSONArray().put("7"),
                    "Authorization" to JSONArray().put("never-show"),
                ),
            ),
        )
        val seed = seedSession(session, listOf(ws, rpc))
        try {
            sync {
                app.refresh()
                app.book.select(session, WorkspaceTab.CAPTURE)
                app.category = 0
                app.filter = RecordFilter()
                app.selected = ""
            }
            waitText("/live")
            ui.onNodeWithText("/live").performClick()
            waitText("共 1 条")
            ui.onNodeWithText("发送").performClick()
            waitText("hello")
            ui.onNodeWithText("重放").assertDoesNotExist()
            ui.onNodeWithContentDescription("上一条记录").performClick()
            waitText("尾部字段")
            ui.onNodeWithText("Grpc-Status").assertExists()
            ui.onNodeWithText("never-show").assertExists()
            ui.onNodeWithText("••••••").assertDoesNotExist()
            waitText("1 · 消息")
            ui.onNodeWithText("1 · 消息").performScrollTo().assertIsDisplayed().performClick()
            waitText("pong")
        } finally {
            ui.runOnIdle { app.selected = ""; app.book.followCapture() }
            Bridge.invoke("delete", "Session" to session)
            sync { app.refresh() }
            seed.delete()
        }
    }

    @Test
    fun exportPreservesHeadersInAllVersionsWithoutChangingArchive() {
        // Imported archives preserve a partial flag even when no individual body is truncated.
        val row = json("ID" to "versions", "Session" to "test", "Protocol" to "HTTPS/2",
            "Source" to JSON_SOURCE, "Partial" to true)
        listOf("Request", "Response", "Sent", "Delivered").forEach { version ->
            val headers =
                json(
                    "aUthOrization" to JSONArray().put("secret"),
                    "Set-Cookie" to JSONArray().put("secret1").put("secret2"),
                    "Accept" to JSONArray().put("text/plain"),
                )
            row.put(
                version,
                json(
                    "Headers" to headers,
                    "Trailers" to json("X-Api-Key" to JSONArray().put("secret3")),
                    "URL" to "https://example.test/items",
                ),
            )
        }
        val archive = json("Version" to 1, "Rows" to JSONArray().put(row)).toString().toByteArray()
        val copy = exportCopy(archive)
        assertEquals(1, copy.partial)
        val original = Json(String(copy.data)).getJSONArray("Rows").getJSONObject(0)
        for (version in listOf("Request", "Response", "Sent", "Delivered")) {
            val message = original.getJSONObject(version)
            assertEquals("text/plain", message.getJSONObject("Headers").getJSONArray("Accept").getString(0))
            assertEquals("secret", message.getJSONObject("Headers").getJSONArray("aUthOrization").getString(0))
            assertEquals("secret2", message.getJSONObject("Headers").getJSONArray("Set-Cookie").getString(1))
            assertEquals("secret3", message.getJSONObject("Trailers").getJSONArray("X-Api-Key").getString(0))
        }
    }

    @Test
    fun floatingControlsStayEnabledAcrossCapturesUntilSwitchedOff() {
        val app = ui.activity.application as CapApp
        val prefs = app.getSharedPreferences("workspace", 0)
        val enabled = app.floatingControls
        val session = app.session
        val tab = app.tab
        try {
            ui.runOnIdle {
                app.stop()
                app.tab = WorkspaceTab.CAPTURE
                app.configureFloatingControls(true)
                assertFalse(app.shouldShowFloatingControls)
                app.activated("floating1")
                assertTrue(app.shouldShowFloatingControls)
                app.floatingControlsUnavailable = true
                assertFalse(app.shouldShowFloatingControls)
                app.deactivated()
                assertFalse(app.shouldShowFloatingControls)
                app.activated("floating2")
                assertTrue(app.shouldShowFloatingControls)
                app.capture.shutdown()
                assertFalse(app.shouldShowFloatingControls)
                assertTrue(prefs.getBoolean("floatingControls", false))
            }
            ui.onNodeWithText("其他设置").performScrollTo().performClick()
            ui.onNodeWithContentDescription("悬浮控制").performScrollTo().assertIsOn().performClick().assertIsOff()
            assertFalse(prefs.getBoolean("floatingControls", true))
        } finally {
            ui.runOnIdle {
                if (app.running) app.stop()
                app.session = session
                app.tab = tab
                app.configureFloatingControls(enabled)
            }
        }
    }

    @Test
    fun growingStreamPreservesViewerModeAndRange() {
        val app = ui.activity.application as CapApp
        var sample by mutableStateOf("abc")
        ui.runOnIdle {
            ui.activity.setContent {
                WorkspaceTheme(Appearance.LIGHT) { Scroll { PacketBytes(app, sample.toByteArray(), false, "test-data") {} } }
            }
        }
        ui.onNodeWithText("文本").performClick()
        waitText("abc")
        ui.runOnIdle { sample = "abcdef" }
        waitText("abcdef")
        ui.onNodeWithText("范围").performClick()
        ui.onNodeWithContentDescription("留空表示一直到末尾").performTextInput("2")
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        ui.onNodeWithText("应用").performClick()
        waitText("ab")
        ui.runOnIdle { sample = "abcdefg" }
        waitText("偏移 0 · 选中 2 / 7 B")
        ui.onNodeWithText("恢复全部").performClick()
        waitText("abcdefg")
    }

    @Test
    fun gameCaptureKeepsServerFirstPortOptionalAndCollapsed() {
        val app = ui.activity.application as CapApp
        val original = app.setup
        val tab = app.tab
        val session = app.session
        val toggle = ui.onNodeWithContentDescription("录制原始包")
        val header = ui.onNodeWithText("服务端先发的 TCP 端口")
        val field = ui.onNodeWithContentDescription("服务器 TCP 端口")
        try {
            ui.runOnIdle {
                app.stop()
                app.session = ""
                app.book.followCapture()
                app.tab = WorkspaceTab.CAPTURE
                app.configure(Setup("vpn", target = "dev.netlab"))
                app.setPacketRecording(false)
            }
            ui.onNodeWithText("其他设置").performScrollTo().performClick()
            ui.onNodeWithText("主要用于游戏抓包，可能产生大量数据").performScrollTo().assertIsDisplayed()
            header.assertDoesNotExist()
            toggle.performClick()
            ui.onNodeWithText("可选，不确定请留空").performScrollTo().assertIsDisplayed()
            field.assertDoesNotExist()
            header.performClick()
            ui.onNodeWithText("欢迎包、协议版本或随机挑战值", substring = true).assertExists()
            field.performScrollTo().performTextReplacement("9000")
            androidx.test.espresso.Espresso.closeSoftKeyboard()
            header.performScrollTo().performClick()
            field.assertDoesNotExist()
            ui.onNodeWithText("9000").assertExists()
            header.performClick()
            field.assertTextContains("9000")
            toggle.performScrollTo().performClick().performClick()
            field.assertDoesNotExist()
            ui.runOnIdle { assertEquals("", app.serverFirstPort) }
            ui.runOnIdle { app.configure(Setup("tproxy", target = "dev.netlab")) }
            toggle.assertIsOff().performClick()
            ui.onNodeWithText("本次 TCP 和 UDP 都将走 Root TUN", substring = true).performScrollTo().assertIsDisplayed()
            ui.runOnIdle {
                assertEquals("dev.netlab", app.packetTarget)
                app.configure(Setup("vpn", target = "dev.netlab"))
                assertEquals("", app.packetTarget)
            }
        } finally {
            ui.runOnIdle {
                app.setPacketRecording(false)
                app.configure(original)
                app.tab = tab
                app.session = session
            }
        }
    }

    @Test
    fun httpsAndRecordingOptionsAreScopedToDebugCapture() {
        val app = ui.activity.application as CapApp
        val original = app.setup
        val originalPolicy = app.httpsPolicy
        val originalRecording = app.recordingOptions
        fun fill(field: String, value: String) {
            ui.onNodeWithContentDescription(field).performScrollTo().performTextReplacement(value)
            androidx.test.espresso.Espresso.closeSoftKeyboard()
        }
        try {
            ui.runOnIdle {
                app.stop()
                app.session = ""
                app.selected = ""
                app.book.followCapture()
                app.tab = WorkspaceTab.CAPTURE
                app.configure(Setup("vpn"))
                app.updateHttpsPolicy(HttpsPolicy())
            }
            ui.onNodeWithText("HTTPS 解析").performScrollTo().performClick()
            ui.onNodeWithText("HTTPS 解析范围").performScrollTo().performClick()
            fill("仅尝试解析的域名", "*.Example.Test.\n*.example.test")
            fill("始终透传的域名", "private.example.test")
            ui.onNodeWithText("保存范围").performScrollTo().performClick()
            assertEquals(HttpsPolicy(false, listOf("*.example.test"), listOf("private.example.test")), app.httpsPolicy)
            ui.onNodeWithContentDescription("关闭").performClick()
            ui.onNodeWithText("其他设置").performScrollTo().performClick()
            ui.onNodeWithText("弱网模拟").assertDoesNotExist()
            ui.onNodeWithText("记录存储").performClick()
            ui.onNodeWithText("恢复默认").performClick()
            ui.onNode(hasText("1 GiB") and isSelectable()).assertIsSelected()
            ui.onNode(hasText("64 MiB") and isSelectable()).assertIsSelected()
            for (size in listOf("16 MiB", "32 MiB", "64 MiB")) {
                ui.onAllNodes(hasText(size) and isSelectable()).onLast().performScrollTo().performClick().assertIsSelected()
                ui.onNode(hasText("1 GiB") and isSelectable()).assertIsSelected()
            }
            ui.onNode(hasText("512 MiB") and isSelectable()).performScrollTo().performClick()
            ui.onNode(hasText("2 MiB") and isSelectable()).performScrollTo().performClick()
            ui.onNodeWithText("应用").performClick()
            ui.waitUntil(5000) { !app.workspace.saving }
            ui.runOnIdle {
                val capture = app.config("debug")
                assertEquals("private.example.test", capture.getJSONObject("TLS").getJSONArray("Exclude").getString(0))
                assertFalse(capture.has("Network"))
                assertEquals(512, capture.getJSONObject("Recording").getInt("BudgetMiB"))
                assertEquals(2048, capture.getJSONObject("Recording").getInt("BodyKiB"))
                app.configure(Setup("vpn", target = "dev.netlab"))
                assertEquals(RecordingOptions(512, 2048), app.recordingOptions)
                val prefs = app.getSharedPreferences("workspace", 0)
                assertEquals(512, prefs.getInt("captureBudgetMiB", 0))
                assertEquals(2048, prefs.getInt("captureBodyKiB", 0))
                assertEquals(1, app.httpsPolicy.only.size)
                app.configure(Setup("ecapture"))
                assertFalse(app.config("debug").has("TLS"))
            }
        } finally {
            ui.runOnIdle {
                app.configure(original)
                app.updateHttpsPolicy(originalPolicy)
                app.setRecordingLimits(originalRecording)
            }
        }
    }

    @Test
    fun settingsRequiresPickerConfirmationAndUnifiesHomeNavigation() {
        val app = ui.activity.application as CapApp
        val original = app.setup
        val vpn = Setup("vpn", target = "dev.netlab", https = true)
        try {
            ui.runOnIdle {
                app.stop()
                app.configure(vpn)
                app.newCapture()
            }
            ui.onNodeWithText("导入明文记录").assertDoesNotExist()
            for (tab in WorkspaceTab.entries) {
                val item = ui.onNode(hasText(tab.title) and isSelectable())
                if (tab == WorkspaceTab.HISTORY) item.assertDoesNotExist() else item.assertIsDisplayed()
            }
            ui.onNodeWithContentDescription("切换会话").assertIsDisplayed()
            ui.onNodeWithText("最近会话").assertDoesNotExist()
            ui.onNodeWithText("本机实验").assertDoesNotExist()
            ui.onNodeWithText("无需 VPN").assertDoesNotExist()
            ui.onNodeWithContentDescription("采集设置").assertDoesNotExist()

            // Home clickable entries uniformly open overlay sheets with a close button.
            ui.onNodeWithText("抓包方式").performClick()
            ui.onNodeWithText("底层方式").assertIsDisplayed()
            ui.onNodeWithText("Root 透明代理").assertIsDisplayed()
            ui.onNodeWithText("eBPF 旁路").assertIsDisplayed()
            ui.onNodeWithText("原始包旁路").assertDoesNotExist()
            ui.onNodeWithText("抓包证书").assertDoesNotExist()
            ui.onNodeWithText("仅保存").assertDoesNotExist()
            ui.onNode(hasText("Root 透明代理") and isSelectable()).performClick()
            ui.waitForIdle()
            assertEquals("tproxy", app.setup.backend)
            ui.onNodeWithContentDescription("关闭").performClick()
            ui.onNodeWithText("Root 透明代理").assertIsDisplayed()
            ui.onNodeWithText("开始抓包").assertIsDisplayed()

            ui.onNodeWithText("HTTPS 解析").performClick()
            ui.onNodeWithText("HTTPS 解析范围").assertIsDisplayed()
            ui.onNodeWithContentDescription("关闭").performClick()
            ui.onNodeWithText("开始抓包").assertIsDisplayed()

            ui.onNodeWithContentDescription("切换会话").performClick()
            ui.onNodeWithText("导入").performClick()
            waitText("选择 HAR 文件")
            ui.onNodeWithText("导入预览").assertDoesNotExist()
            ui.onNodeWithText("HTTP 明文").assertDoesNotExist()
            ui.onNodeWithText("JSON").performClick()
            ui.onNodeWithText("选择 JSON 文件").assertIsDisplayed()
            ui.onNodeWithContentDescription("关闭").performClick()
            ui.onNodeWithContentDescription("返回").performClick()
            ui.onNodeWithText("开始抓包").assertIsDisplayed()

            // Breakpoint tab has no duplicate settings gear, and Back returns to Capture.
            ui.onNodeWithText("规则").performClick()
            ui.onNodeWithText("断点").performClick()
            ui.onNodeWithContentDescription("采集设置").assertDoesNotExist()
            androidx.test.espresso.Espresso.pressBack()
            ui.onNodeWithText("开始抓包").assertIsDisplayed()

            // The session manager also returns to Capture instead of exiting the app.
            ui.onNodeWithContentDescription("切换会话").performClick()
            waitText("已导入")
            androidx.test.espresso.Espresso.pressBack()
            ui.onNodeWithText("开始抓包").assertIsDisplayed()

            assertEquals(vpn.target, app.config("debug").str("Target"))
            val https = app.certificate?.usable() == true
            assertEquals(https, app.config("debug").getBoolean("HTTPS"))

            // Target picker opens as an overlay sheet and waits for explicit confirmation.
            ui.onNodeWithText("更换").performClick()
            ui.onNodeWithText("选择目标应用").assertIsDisplayed()
            ui.onNodeWithText("确认选择").assertIsDisplayed()
            ui.onNode(hasText("全部应用") and isSelectable()).performClick().assertIsSelected()
            ui.onNodeWithText("选择目标应用").assertIsDisplayed()
            ui.onNodeWithText("全部应用（不含自身）").assertIsDisplayed()
            assertEquals(vpn.target, app.setup.target)
            ui.onNodeWithText("取消").performClick()
            ui.onNodeWithText("选择目标应用").assertDoesNotExist()
            assertEquals(vpn.target, app.setup.target)

            ui.onNodeWithText("更换").performClick()
            ui.onNode(hasText("全部应用") and isSelectable()).performClick().assertIsSelected()
            ui.onNodeWithText("确认选择").performClick()
            ui.waitUntil(5000) { !app.workspace.saving }
            ui.onNodeWithText("选择目标应用").assertDoesNotExist()
            assertEquals("", app.setup.target)
            assertEquals("tproxy", app.setup.backend)
            assertEquals(https, app.config("debug").getBoolean("HTTPS"))
            val prefs = app.getSharedPreferences("workspace", 0)
            assertEquals("", prefs.getString("target", "missing"))
            assertEquals("tproxy", prefs.getString("backend", "missing"))
            assertFalse(prefs.contains("https"))
            ui.onNodeWithText(if (https) "证书就绪" else "加密透传").assertIsDisplayed()
            ui.onNodeWithText("开始抓包").assertIsDisplayed()

            ui.runOnIdle { app.configure(vpn.copy(backend = "lab")) }
            assertEquals("vpn", app.setup.backend)
            assertEquals(vpn.target, app.setup.target)
        } finally {
            ui.runOnIdle {
                app.stop()
                app.configure(original)
                app.tab = WorkspaceTab.CAPTURE
            }
        }
    }

    @Test
    fun coldStartSavedSessionSearchMatchesBeforeAndAfterOpen() {
        val app = ui.activity.application as CapApp
        val sessionId = "00000000c01d000000000001"
        val now = System.currentTimeMillis()
        val archiveFile = File.createTempFile("history", ".json", app.cacheDir)
        val payload =
            json(
                "Version" to 1,
                "Rows" to
                    JSONArray()
                        .put(
                            json(
                                "ID" to "00000000c01d000000000002",
                                "Session" to sessionId,
                                "At" to now,
                                "Duration" to 12,
                                "Source" to "本地 VPN",
                                "App" to "dev.netlab",
                                "IP" to "10.0.2.2",
                                "Port" to 8888,
                                "Host" to "10.0.2.2",
                                "Protocol" to "HTTP/1.1",
                                "Method" to "GET",
                                "Path" to "/feed",
                                "Comment" to "cold search example",
                                "State" to "已完成",
                                "Code" to 200,
                            )
                        )
                        .put(
                            json(
                                "ID" to "00000000c01d000000000003",
                                "Session" to sessionId,
                                "At" to now + 50,
                                "Duration" to 8,
                                "Source" to "本地 VPN",
                                "App" to "dev.netlab",
                                "IP" to "10.0.2.2",
                                "Port" to 8888,
                                "Host" to "api.test",
                                "Protocol" to "HTTP/1.1",
                                "Method" to "GET",
                                "Path" to "/items",
                                "State" to "已完成",
                                "Code" to 200,
                            )
                        ),
            )
        try {
            archiveFile.writeText(payload.toString())
            Bridge.invoke("open", "Path" to archiveFile.path, "Out" to app.recordings.root)
            // Simulate a cold start with no rows in the working set.
            sync {
                Bridge.invoke("delete", "Session" to sessionId)
                app.refresh()
                app.tab = WorkspaceTab.HISTORY
            }
            ui.waitUntil(5000) { app.saved.any { it.session == sessionId } }
            assertTrue(app.rows.none { it.str("Session") == sessionId })

            fun checkSearches() {
                for (q in listOf("10.0.2.2", "api.test", "dev.netlab", "/items", "cold search example")) {
                    ui.onNodeWithContentDescription("搜索会话、主机或备注").performTextReplacement(q)
                    ui.waitUntil(5000) {
                        ui.onAllNodesWithText("· 2 条 ·", substring = true)
                            .fetchSemanticsNodes()
                            .isNotEmpty()
                    }
                    ui.onNodeWithText("· 2 条 ·", substring = true).assertIsDisplayed()
                }
                ui.onNodeWithContentDescription("搜索会话、主机或备注")
                    .performTextReplacement("no-match-target.invalid")
                waitText("没有匹配的会话")
                ui.onNodeWithContentDescription("清除搜索").performClick()
            }

            // Before opening archive.
            checkSearches()

            // Open archive, then go back and verify identical search results.
            ui.runOnIdle { app.open(sessionId) }
            ui.waitUntil(5000) { app.rows.any { it.str("Session") == sessionId } }
            ui.waitUntil(5000) { app.personalSession == sessionId }
            ui.onNodeWithContentDescription("切换会话").performClick()
            checkSearches()
        } finally {
            ui.runOnIdle {
                app.book.followCapture()
                app.remove(sessionId)
                app.tab = WorkspaceTab.CAPTURE
            }
            archiveFile.delete()
        }
    }

    @Test
    fun blockedRecordMatches4xxAndDistinguishesLocalDelivery() {
        val blocked =
            json(
                "Method" to "GET",
                "Protocol" to "HTTP/1.1",
                "Host" to "api.example.test",
                "Path" to "/ads",
                "State" to "已阻断",
                "Code" to 0,
                "DeliveredCode" to 403,
            )
        val ok =
            json(
                "Method" to "GET",
                "Protocol" to "HTTP/1.1",
                "Host" to "api.example.test",
                "Path" to "/feed",
                "State" to "已完成",
                "Code" to 200,
                "DeliveredCode" to 0,
            )
        val filter4xx = RecordFilter(status = 4)
        assertTrue(filter4xx.matches(blocked, 0))
        assertFalse(filter4xx.matches(blocked, 3))
        assertTrue(RecordFilter(content = 6).matches(blocked, 0))
        assertTrue(RecordFilter().matches(ok.copy().put("Code", 503), 3))
        assertTrue(RecordFilter().matches(ok.copy().put("State", "握手失败"), 3))
        assertFalse(filter4xx.matches(ok, 0))
        assertFalse(RecordFilter(status = 2).matches(blocked, 0))
        assertTrue(RecordFilter(status = 2).matches(ok, 0))

        val app = ui.activity.application as CapApp
        val sessionId = "blockedui01"
        val now = System.currentTimeMillis()
        val blockedBody = "AxiomCap: 已阻断\n"
        val seedFile =
            seedSession(
                sessionId,
                listOf(
                    json(
                        "ID" to "blk_ads",
                        "Session" to sessionId,
                        "At" to now,
                        "Duration" to 2,
                        "Source" to "本地 VPN",
                        "App" to "dev.netlab",
                        "IP" to "10.0.2.2",
                        "Port" to 8888,
                        "Host" to "api.example.test",
                        "Protocol" to "HTTP/1.1",
                        "Method" to "GET",
                        "Path" to "/ads",
                        "State" to "已阻断",
                        "RuleID" to "b1",
                        "RuleName" to "block-ads",
                        "Hits" to
                            JSONArray()
                                .put(
                                    json("ID" to "b1", "Name" to "block-ads", "Action" to "block")
                                ),
                        "Code" to 0,
                        "DeliveredCode" to 403,
                        "Request" to
                            json(
                                "Method" to "GET",
                                "URL" to "http://api.example.test/ads",
                                "Headers" to json(),
                                "Body" to "",
                                "Size" to 0,
                            ),
                        "Delivered" to
                            json(
                                "Code" to 403,
                                "Headers" to
                                    json(
                                        "Content-Type" to
                                            JSONArray().put("text/plain; charset=utf-8")
                                    ),
                                "Body" to
                                    Base64.encodeToString(
                                        blockedBody.toByteArray(),
                                        Base64.NO_WRAP,
                                    ),
                                "Size" to blockedBody.toByteArray().size,
                            ),
                    ),
                    json(
                        "ID" to "ok_items",
                        "Session" to sessionId,
                        "At" to now + 10,
                        "Duration" to 12,
                        "Source" to "本地 VPN",
                        "App" to "dev.netlab",
                        "IP" to "10.0.2.2",
                        "Port" to 8888,
                        "Host" to "api.example.test",
                        "Protocol" to "HTTP/1.1",
                        "Method" to "GET",
                        "Path" to "/items?page=1",
                        "State" to "已完成",
                        "Code" to 200,
                        "DeliveredCode" to 0,
                        "Request" to
                            json(
                                "Method" to "GET",
                                "URL" to "http://api.example.test/items?page=1",
                                "Headers" to json(),
                                "Body" to "",
                                "Size" to 0,
                            ),
                        "Response" to
                            json(
                                "Code" to 200,
                                "Headers" to
                                    json("Content-Type" to JSONArray().put("application/json")),
                                "Body" to Base64.encodeToString("[]".toByteArray(), Base64.NO_WRAP),
                                "Size" to 2,
                            ),
                    ),
                ),
            )
        try {
            sync {
                app.refresh()
                app.book.select(sessionId, WorkspaceTab.CAPTURE)
                app.category = 0
                app.filter = RecordFilter(status = 4)
            }
            // 4xx filter includes locally blocked /ads and excludes 200 /items.
            waitText("/ads")
            ui.onNodeWithText("本地 403", substring = true).assertIsDisplayed()
            ui.onNodeWithText("/items?page=1").assertDoesNotExist()

            // Detail distinguishes local 403 delivery from non-existent upstream response.
            ui.onNodeWithText("/ads").performClick()
            waitText("未发送 · 无上游响应")
            ui.onNodeWithText("403 Forbidden · 已阻断").assertIsDisplayed()
            ui.onNodeWithText("响应").performClick()
            waitText("本地 · Forbidden")
            ui.onNodeWithText("403").assertIsDisplayed()
            ui.runOnIdle {
                app.selected = ""
                app.filter = RecordFilter(content = 6)
                app.category = 0
            }
            waitText("/ads")
            ui.onNodeWithText("/items?page=1").assertDoesNotExist()
        } finally {
            ui.runOnIdle {
                app.selected = ""
                app.book.followCapture()
                app.filter = RecordFilter()
                app.category = 0
            }
            runCatching { Bridge.invoke("delete", "Session" to sessionId) }
            sync { app.refresh() }
            seedFile.delete()
        }
    }

    @Test
    fun previewNavigatesFilteredRowsAndReturnsToTheSameScrollPosition() {
        val app = ui.activity.application as CapApp
        val sessionId = "preview500"
        val now = System.currentTimeMillis()
        val seed = seedSession(sessionId, (0 until 500).map { i ->
            json(
                "ID" to "preview_$i",
                "Session" to sessionId,
                "At" to now + i,
                "Method" to "GET",
                "Path" to "/trace/$i",
                "Host" to if (i % 2 == 0) "api.test" else "other.test",
                "Protocol" to "HTTP/1.1",
                "State" to "已完成",
                "Code" to 200,
                "Request" to json("Method" to "GET", "URL" to "http://api.test/trace/$i"),
                "Response" to json("Code" to 200, "Body" to "W10=", "Size" to 2),
            )
        })
        try {
            sync {
                app.refresh()
                app.book.select(sessionId, WorkspaceTab.CAPTURE)
                app.filter = RecordFilter(host = "api.test")
                app.category = 1
            }
            waitText("250 条")
            assertEquals("api.test", app.filter.host)
            ui.onNode(hasScrollToIndexAction()).performScrollToIndex(110)
            val row = ui.onNodeWithText("/trace/278")
            val top = row.fetchSemanticsNode().boundsInRoot.top
            row.performClick()
            waitText("请求详情")
            ui.onNodeWithText("请求").performClick()
            ui.onNodeWithContentDescription("下一条记录").performClick()
            waitText("/trace/276")
            ui.onNodeWithText("请求").assertIsSelected()
            ui.onNodeWithText("请求头").assertExists()
            ui.onNodeWithContentDescription("上一条记录").performClick()
            waitText("/trace/278")
            ui.onNodeWithContentDescription("返回").performTouchInput { click() }
            ui.onNodeWithText("请求详情").assertDoesNotExist()
            assertEquals(top, row.fetchSemanticsNode().boundsInRoot.top, 1f)
            ui.onNodeWithText("/trace/276").performClick()
            waitText("请求详情")
            ui.onNodeWithContentDescription("返回").performClick()
            row.performClick()
            waitText("请求详情")
            androidx.test.espresso.Espresso.pressBack()
            ui.onNodeWithContentDescription("切换会话").assertIsDisplayed()
            assertEquals(top, row.fetchSemanticsNode().boundsInRoot.top, 1f)
            assertEquals("api.test", app.filter.host)
            assertEquals(1, app.category)
        } finally {
            ui.runOnIdle {
                app.selected = ""
                app.book.followCapture()
                app.tab = WorkspaceTab.CAPTURE
            }
            Bridge.invoke("delete", "Session" to sessionId)
            sync { app.refresh() }
            seed.delete()
        }
    }

    @Test
    fun archiveUpdatePreservesEvictedRecords() {
        val app = ui.activity.application as CapApp
        val sessionId = "0000000000000000e71c0001"
        val base = System.currentTimeMillis()
        var seedFile: File? = null
        LocalOrigin().use { origin ->
            try {
                val respBody =
                    Base64.encodeToString(
                        """{"page":"1","items":["oak"]}""".toByteArray(),
                        Base64.NO_WRAP,
                    )
                val rows =
                    (0 until 500).map { i ->
                        json(
                            "ID" to i.toString(16).padStart(24, '0'),
                            "Session" to sessionId,
                            "At" to base + i,
                            "Duration" to 5,
                            "Source" to "本地 VPN",
                            "App" to "dev.netlab",
                            "IP" to "127.0.0.1",
                            "Port" to origin.port,
                            "Host" to "127.0.0.1",
                            "Protocol" to "HTTP/1.1",
                            "Method" to "GET",
                            "Path" to "/items?page=$i",
                            "State" to "已完成",
                            "Code" to 200,
                            "CanReplay" to true,
                            "Request" to
                                json(
                                    "Method" to "GET",
                                    "URL" to "http://127.0.0.1:${origin.port}/items?page=$i",
                                    "Headers" to json(),
                                    "Body" to "",
                                    "Size" to 0,
                                ),
                            "Response" to
                                json(
                                    "Code" to 200,
                                    "Headers" to
                                        json("Content-Type" to JSONArray().put("application/json")),
                                    "Body" to respBody,
                                    "Size" to 28,
                                ),
                        )
                    }
                seedFile = seedSession(sessionId, rows, persist = true)
                sync { app.refresh() }
                val unchanged = app.rows.first { it.str("ID") == rows.last().str("ID") }
                fun storedIds() = runBlocking {
                    buildList {
                        do {
                            val page = app.recordings.read("recordPage", sessionId, "Rev" to size)
                            addAll(page.getJSONArray("Rows").objects().map { it.str("ID") })
                        } while (size < page.getInt("Count"))
                    }.asReversed()
                }
                val beforeIds = storedIds()
                assertEquals(500, beforeIds.size)

                val originRow = localDetail(beforeIds.last())
                val copy =
                    originRow
                        .getJSONObject("Request")
                        .copy()
                        .put("URL", "http://127.0.0.1:${origin.port}/items?page=501")
                val child =
                    replayReference(originRow, previewReplay(originRow, copy)).str("ID")
                ui.waitUntil(5000) { Bridge.invoke("detail", "ID" to child).str("State") == "已完成" }
                sync { app.refresh() }
                assertSame(unchanged, app.rows.first { it.str("ID") == rows.last().str("ID") })
                val afterIds = storedIds()
                assertEquals(501, afterIds.size)
                assertTrue(afterIds.contains(child))
                assertEquals(emptySet<String>(), beforeIds.toSet() - afterIds.toSet())
            } finally {
                ui.runOnIdle {
                    app.stop()
                    app.remove(sessionId)
                }
                seedFile?.delete()
            }
        }
    }

    @Test
    fun requestShortcutCreatesAPersistentRewrite() {
        val app = ui.activity.application as CapApp
        val before = app.scripts
        val sessionId = fixtureId()
        val row = json(
            "ID" to fixtureId(), "Session" to sessionId,
            "At" to System.currentTimeMillis(), "Source" to "本地 VPN", "App" to "dev.netlab",
            "Host" to "api.example.com", "Method" to "GET", "Path" to "/ads?slot=1",
            "State" to "已完成", "Code" to 200,
            "Request" to json("URL" to "http://api.example.com/ads?slot=1", "Method" to "GET",
                "Headers" to json(), "Body" to "", "Size" to 0),
        )
        val seed = seedSession(sessionId, listOf(row), persist = true)
        try {
            sync {
                app.tab = WorkspaceTab.CAPTURE
                app.activated(sessionId, backend = "vpn")
                app.refresh()
                app.stop()
                app.selected = row.str("ID")
            }
            waitText("请求详情")
            ui.onNodeWithContentDescription("更多操作").performClick()
            ui.onNodeWithText("阻断此请求").performScrollTo().performClick()
            waitText("保存改写")
            ui.onNodeWithText("有效期").assertDoesNotExist()
            ui.onNodeWithContentDescription("域名").assertTextEquals("api.example.com")
            ui.onNodeWithContentDescription("匹配路径").assertTextEquals("/ads")
            ui.onNodeWithContentDescription("应用包名").assertTextEquals("dev.netlab")
            ui.onNodeWithText("保存改写").performClick()
            waitText("我的改写")
            val item = ui.runOnIdle { app.scripts.single { it !in before } }
            assertFalse(item.enabled)
            assertEquals(RewriteKind.BLOCK, item.decision)
            assertTrue(item in app.readScripts())
            assertFalse(app.rules.any { it.str("ID") == item.id })
            ui.onNodeWithContentDescription("启用 ${item.name}").assertIsOff().performScrollTo().performClick()
            waitText("确认启用")
            ui.onNodeWithText("确认启用").performClick()
            ui.runOnIdle {
                assertTrue(item.copy(enabled = true) in app.readScripts())
                assertTrue(app.ruleGroups.members.any { it.key == item.extensionKey && it.enabled })
                app.selected = ""
                app.session = ""
                app.remove(sessionId)
                assertTrue(app.config("debug", app.captureSetup).getJSONArray("Scripts").objects().any {
                    it.str("ID") == item.id && it.str("Action") == "block"
                })
            }
        } finally {
            ui.runOnIdle {
                app.selected = ""
                app.ruleTab = RuleTab.BREAKPOINTS
                app.tab = WorkspaceTab.CAPTURE
                app.stop()
                assertTrue(app.updateScripts(before))
                app.session = ""
                app.remove(sessionId)
            }
            seed.delete()
        }
    }

    @Test
    fun stopKeepsTrafficAndFiltersUntilNewCapture() {
        val app = ui.activity.application as CapApp
        val before = app.scripts
        val sessionId = fixtureId()
        val row =
            json(
                "ID" to fixtureId(),
                "Session" to sessionId,
                "At" to System.currentTimeMillis(),
                "Source" to "本地 VPN",
                "Method" to "GET",
                "Host" to "api.test",
                "Path" to "/trace",
                "State" to "已完成",
                "Code" to 200,
            )
        val seed = seedSession(sessionId, listOf(row), persist = true)
        val draft = UserScript.blockDraft(row.copy().put("App", "test.app"))
        val saved = draft.normalized().copy(id = fixtureId(), enabled = true)
        fun assertActive() {
            assertTrue(saved in app.scripts)
            assertTrue(saved in app.readScripts())
            val config = app.config("debug", app.captureSetup)
            assertTrue(config.getJSONArray("Scripts").objects().any { it.str("ID") == saved.id })
            assertFalse(config.getJSONArray("Rules").objects().any { it.str("ID") == saved.id })
        }
        try {
            sync {
                app.tab = WorkspaceTab.CAPTURE
                app.activated(sessionId, backend = "vpn")
                assertTrue(app.saveRewrite(draft, saved))
                assertActive()
                app.refresh()
                app.filter = RecordFilter(host = "api.test")
                app.category = 1
            }
            waitText("/trace")
            ui.onNodeWithText("停止").performClick()
            waitText("已停止")
            ui.onNodeWithText("/trace").assertIsDisplayed()
            ui.onNodeWithText("保存会话").assertDoesNotExist()
            ui.onNodeWithText("新建会话").assertExists()
            ui.onNodeWithText("继续抓包").assertDoesNotExist()
            assertEquals("api.test", app.filter.host)
            assertEquals(1, app.category)
            ui.runOnIdle { assertActive() }
            ui.onNodeWithText("规则").performClick()
            ui.onNodeWithText("本次拦截").assertDoesNotExist()
            ui.onNode(hasText("改写") and isSelectable()).performClick()
            ui.onNodeWithText("按规则改写").assertIsDisplayed()
            ui.onNodeWithText("抓包").performClick()
            waitText("/trace")
            ui.onNodeWithText("已保存").assertExists()
            ui.waitUntil(5000) { app.saved.any { it.session == sessionId } }
            ui.onNodeWithText("新建会话").performClick()
            waitText("开始抓包")
            ui.onNodeWithText("开始抓包").assertIsDisplayed()
            ui.onNodeWithText("最近会话").assertDoesNotExist()
            ui.onNodeWithText("历史会话").assertIsDisplayed().assertHasClickAction()
            ui.onNodeWithText("核对本轮应用和抓包方式").assertDoesNotExist()
            assertTrue(app.rows.any { it.str("Session") == sessionId })
            assertFalse(app.running)
            ui.runOnIdle { assertActive() }
        } finally {
            ui.runOnIdle {
                app.ruleTab = RuleTab.BREAKPOINTS
                app.stop()
                assertTrue(app.updateScripts(before))
                app.filter = RecordFilter()
                app.category = 0
                app.session = ""
                app.remove(sessionId)
            }
            seed.delete()
        }
    }
}
