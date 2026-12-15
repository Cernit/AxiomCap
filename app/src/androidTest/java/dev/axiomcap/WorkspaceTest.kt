package dev.axiomcap

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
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

    private fun lab(rules: List<Json> = emptyList(), block: (CapApp) -> Unit) {
        val app = ui.activity.application as CapApp
        val previous = app.setup
        val oldRules = app.rules
        try {
            ui.runOnIdle {
                app.tab = 0
                app.breakTab = 0
                app.guardTab = 0
                app.rules = rules
                app.configure(Setup("lab"))
                app.start("debug")
            }
            block(app)
        } finally {
            ui.runOnIdle {
                app.selected = ""
                app.stop()
                app.rules = oldRules
                app.configure(previous)
                app.tab = 0
            }
        }
    }

    @Test
    fun replayCopyAndCompare() = lab { app ->
        ui.onNodeWithText("GET /items").performClick()
        waitText("/items?page=1")
        ui.onNodeWithText("/items?page=1").performClick()
        waitText("响应正文")
        ui.onNodeWithText("历史").assertDoesNotExist()
        ui.onNodeWithText("请求").performClick()
        ui.onNodeWithText("正文为空", substring = true).assertExists()
        ui.onNodeWithText("独立重放").performClick()
        ui.onNodeWithContentDescription("参数值").performTextReplacement("2")
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        ui.onNodeWithText("发送重放").assertIsDisplayed().performClick()
        waitText("发送新请求")
        ui.onNodeWithText("发送新请求").performClick()
        waitText("3 处变化")
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("items[1]"))
        ui.onNodeWithText("items[1]").assertIsDisplayed()
        assertTrue(app.receipt.contains("松树"))
        ui.onNodeWithText("查看原记录").performClick()
        waitText("/items?page=1")
    }

    @Test
    fun expiredBreakpointPreservesUnsentText() =
        lab(
            listOf(
                json("Enabled" to true, "Action" to "response", "Path" to "/items", "ID" to "break")
            )
        ) { app ->
            ui.onNodeWithText("GET /items").performClick()
            ui.waitUntil(8000) { app.pending.isNotEmpty() }
            ui.onNodeWithText("断点").performClick()
            ui.onNodeWithText("/items?page=1").performClick()
            waitText("响应尚未交付")
            ui.onNodeWithContentDescription("编辑正文").performTextReplacement("[")
            ui.onNodeWithText("JSON 无效").assertExists()
            ui.onNodeWithContentDescription("编辑正文").performTextReplacement("[123]")
            ui.onNodeWithText("JSON 有效").assertExists()
            ui.runOnIdle { app.stop() }
            waitText("已失效")
            ui.onNodeWithText("修改后放行").assertDoesNotExist()
            ui.onNodeWithContentDescription("编辑正文").assertDoesNotExist()
            ui.onNodeWithText("[123]").assertExists()
            ui.onNodeWithText("返回等待队列").performClick()
            ui.onNodeWithText("暂无等待中的断点").assertExists()
        }

    @Test
    fun guardKeepsPathRuleEnabledButSuspended() =
        lab(
            listOf(
                json(
                    "Enabled" to true,
                    "Action" to "block",
                    "Path" to "/ads",
                    "Name" to "path",
                    "ID" to "r1",
                )
            )
        ) { app ->
            ui.runOnIdle {
                app.start("guard")
                app.tab = 2
            }
            ui.onNodeWithText("已启用 · 暂挂").assertIsDisplayed()
            ui.onNodeWithContentDescription("path").assertIsOn().assertIsNotEnabled()
            ui.onNodeWithText("命中记录", substring = true).performClick()
            ui.onNodeWithContentDescription("返回").assertDoesNotExist()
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
    fun exportMasksAllVersionsWithoutChangingArchive() {
        val row = json("Partial" to true)
        listOf("Request", "Response", "Sent", "Delivered").forEach { version ->
            val headers =
                json(
                    "aUthOrization" to JSONArray().put("secret"),
                    "Set-Cookie" to JSONArray().put("secret1").put("secret2"),
                    "Accept" to JSONArray().put("text/plain"),
                )
            row.put(version, json("Headers" to headers, "URL" to "https://example.test/items"))
        }
        val archive = json("Rows" to JSONArray().put(row)).toString().toByteArray()
        val masked = exportCopy(archive, true)
        assertEquals(1, masked.partial)
        assertTrue(masked.preview.all { it.contains("••••••") })
        assertFalse(String(masked.data).contains("secret"))
        assertTrue(String(masked.data).contains("plain"))
        assertTrue(String(archive).contains("secret"))
        assertArrayEquals(archive, exportCopy(archive, false).data)
    }

    @Test
    fun labEntryPreservesVpnSetupAndShowsScope() {
        val app = ui.activity.application as CapApp
        val original = app.setup
        val vpn = Setup("vpn", target = "dev.axiomcap.probe", host = "api.test", protect = false)
        try {
            ui.runOnIdle {
                app.stop()
                app.configure(vpn)
                app.tab = 0
                app.guardTab = 0
            }
            // 1. Quick-entry lab does not overwrite VPN config and restores it on stop.
            ui.onNodeWithText("无需 VPN").performClick()
            ui.waitUntil(5000) { app.debug && app.setup.lab }
            assertEquals("", app.config("debug").str("Target"))
            assertEquals("", app.config("debug").str("TLSHost"))
            ui.onNodeWithText("停止").performClick()
            waitText("结束抓包并返回防护")
            ui.onNodeWithText("本机实验模式下，防护仅作用于内置测试客户端", substring = true).assertIsDisplayed()
            ui.onNodeWithText("结束抓包并返回防护").performClick()
            ui.waitUntil(5000) { app.mode == "guard" && app.tab == 2 && app.guardTab == 0 }
            ui.onNodeWithText("仅内置客户端", substring = true).assertIsDisplayed()
            ui.runOnIdle { app.tab = 0 }
            waitText("本机实验防护中")
            ui.onNodeWithText("防护仅作用于内置测试客户端", substring = true).assertIsDisplayed()
            ui.runOnIdle { app.stop() }
            assertEquals(vpn, app.setup)

            // 2. Switching to lab via Settings preserves target, host, and protect when returning to VPN.
            ui.runOnIdle { app.tab = 0 }
            ui.onNodeWithContentDescription("采集设置").performClick()
            waitText("本机实验")
            ui.onNodeWithText("本机实验").performClick()
            ui.onNodeWithText("仅保存").performClick()
            ui.waitUntil(5000) { app.setup.lab }
            assertEquals(vpn.copy(backend = "lab"), app.setup)

            ui.onNodeWithContentDescription("采集设置").performClick()
            waitText("本地 VPN")
            ui.onNodeWithText("本地 VPN").performClick()
            ui.onNodeWithText("仅保存").performClick()
            ui.waitUntil(5000) { !app.setup.lab }
            assertEquals(vpn, app.setup)
        } finally {
            ui.runOnIdle {
                app.stop()
                app.configure(original)
                app.tab = 0
            }
        }
    }

    @Test
    fun coldStartSavedSessionSearchMatchesBeforeAndAfterOpen() {
        val app = ui.activity.application as CapApp
        val sessionId = "coldsearch01"
        val now = System.currentTimeMillis()
        val archiveFile = File(app.filesDir, "${sessionId}_${now}_2.json")
        val payload =
            json(
                "Version" to 1,
                "Rows" to
                    JSONArray()
                        .put(
                            json(
                                "ID" to "r1",
                                "Session" to sessionId,
                                "At" to now,
                                "Duration" to 12,
                                "Source" to "本地 VPN",
                                "App" to "dev.axiomcap.probe",
                                "IP" to "10.0.2.2",
                                "Port" to 8888,
                                "Host" to "10.0.2.2",
                                "Protocol" to "HTTP/1.1",
                                "Method" to "GET",
                                "Path" to "/feed",
                                "State" to "已完成",
                                "Code" to 200,
                            )
                        )
                        .put(
                            json(
                                "ID" to "r2",
                                "Session" to sessionId,
                                "At" to now + 50,
                                "Duration" to 8,
                                "Source" to "本地 VPN",
                                "App" to "dev.axiomcap.probe",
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
            // Simulate cold start with no rows in memory and no pre-populated index.
            ui.runOnIdle {
                Bridge.invoke("delete", "Session" to sessionId)
                app.reloadFiles()
                app.tab = 3
            }
            ui.waitUntil(5000) {
                app.saved.firstOrNull { it.session == sessionId }?.meta != null
            }
            assertTrue(app.rows.none { it.str("Session") == sessionId })

            fun checkSearches() {
                for (q in listOf("10.0.2.2", "api.test", "dev.axiomcap.probe")) {
                    ui.onNodeWithContentDescription("搜索应用、域名或会话").performTextReplacement(q)
                    ui.waitUntil(5000) {
                        ui.onAllNodesWithText("2 条记录", substring = true)
                            .fetchSemanticsNodes()
                            .isNotEmpty()
                    }
                    ui.onNodeWithText("2 条记录", substring = true).assertIsDisplayed()
                }
                ui.onNodeWithContentDescription("搜索应用、域名或会话")
                    .performTextReplacement("no-match-target.invalid")
                waitText("暂无会话")
                ui.onNodeWithContentDescription("清除搜索").performClick()
            }

            // Before opening archive.
            checkSearches()

            // Open archive, then go back and verify identical search results.
            ui.runOnIdle { app.open(sessionId) }
            ui.waitUntil(5000) { app.rows.any { it.str("Session") == sessionId } }
            ui.runOnIdle { app.filterSession = "" }
            checkSearches()
        } finally {
            ui.runOnIdle {
                app.filterSession = ""
                app.remove(sessionId)
                app.tab = 0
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
                "Host" to "lab.axiom.test",
                "Path" to "/ads",
                "State" to "已阻断",
                "Code" to 0,
                "DeliveredCode" to 403,
            )
        val ok =
            json(
                "Method" to "GET",
                "Protocol" to "HTTP/1.1",
                "Host" to "lab.axiom.test",
                "Path" to "/feed",
                "State" to "已完成",
                "Code" to 200,
                "DeliveredCode" to 0,
            )
        val filter4xx = RecordFilter(status = 4)
        assertTrue(filter4xx.matches(blocked, 0))
        assertTrue(filter4xx.matches(blocked, 3))
        assertFalse(filter4xx.matches(ok, 0))
        assertFalse(RecordFilter(status = 2).matches(blocked, 0))
        assertTrue(RecordFilter(status = 2).matches(ok, 0))

        lab(
            listOf(
                json(
                    "Enabled" to true,
                    "Action" to "block",
                    "Path" to "/ads",
                    "Name" to "block-ads",
                    "ID" to "b1",
                )
            )
        ) { app ->
            ui.onNodeWithText("GET /ads").performClick()
            waitText("/ads")
            ui.onNodeWithText("GET /items").performClick()
            waitText("/items?page=1")

            // 4xx filter includes locally blocked /ads and excludes 200 /items.
            ui.runOnIdle { app.filter = RecordFilter(status = 4) }
            waitText("/ads")
            ui.onNodeWithText("本地 403", substring = true).assertIsDisplayed()
            ui.onNodeWithText("/items?page=1").assertDoesNotExist()

            // Detail distinguishes local 403 delivery from non-existent upstream response.
            ui.onNodeWithText("/ads").performClick()
            waitText("未发送 · 无上游响应")
            ui.onNodeWithText("403 Forbidden · 已阻断").assertIsDisplayed()
            ui.onNodeWithText("响应").performClick()
            waitText("本地状态码")
            ui.onNodeWithText("403 Forbidden").assertIsDisplayed()
            ui.runOnIdle {
                app.selected = ""
                app.filter = RecordFilter()
                app.category = 3
            }
            waitText("/ads")
            ui.onNodeWithText("/items?page=1").assertDoesNotExist()
            ui.runOnIdle { app.category = 0 }
        }
    }

    @Test
    fun archiveUpdatePreservesEvictedRecords() {
        val app = ui.activity.application as CapApp
        val original = app.setup
        fun sync(block: suspend () -> Unit) = runBlocking {
            withContext(Dispatchers.Main) { block() }
        }
        val config = json("Mode" to "debug", "Backend" to "lab", "Rules" to JSONArray())
        Bridge.invoke("switch", "Config" to config)
        val session = Bridge.invoke("snapshot").str("Session")
        try {
            repeat(500) { i -> Bridge.invoke("sample", "Path" to "/items?page=$i") }
            Bridge.invoke("switch", "Config" to json("Mode" to "off"))
            sync {
                app.refresh()
                app.save(session)
            }
            val beforeFile = app.saved.first { it.session == session }.file
            val beforeIds =
                Json(beforeFile.readText()).getJSONArray("Rows").objects().map { it.str("ID") }
            assertEquals(500, beforeIds.size)

            val origin = Bridge.invoke("detail", "ID" to beforeIds.last())
            val copy =
                origin
                    .getJSONObject("Request")
                    .copy()
                    .put("URL", "http://lab.axiom.test/items?page=501")
            val child = Bridge.invoke("replay", "Original" to origin, "Edit" to copy).str("ID")
            ui.waitUntil(5000) { Bridge.invoke("detail", "ID" to child).str("State") == "已完成" }
            sync {
                app.refresh()
                app.save(session)
            }
            val afterFile = app.saved.first { it.session == session }.file
            val afterIds =
                Json(afterFile.readText()).getJSONArray("Rows").objects().map { it.str("ID") }
            assertEquals(501, afterIds.size)
            assertTrue(afterIds.contains(child))
            assertEquals(emptySet<String>(), beforeIds.toSet() - afterIds.toSet())
        } finally {
            ui.runOnIdle {
                app.stop()
                app.remove(session)
                app.configure(original)
            }
        }
    }
}
