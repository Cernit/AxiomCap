package dev.axiomcap

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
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
}
