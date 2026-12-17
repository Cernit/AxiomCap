package dev.axiomcap

import android.util.Base64
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextRange
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScriptTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as CapApp
    private lateinit var saved: List<UserScript>
    private lateinit var setup: Setup
    private var session = ""

    @Before
    fun prepare() {
        ui.runOnIdle {
            saved = app.scripts
            setup = app.setup
            app.updateScripts(emptyList())
            app.configure(setup.copy(backend = "vpn"))
            app.selected = ""
            app.filterSession = ""
            app.tab = 0
            app.session = ""
        }
    }

    @After
    fun restore() {
        ui.runOnIdle {
            app.updateScripts(saved)
            app.configure(setup)
            app.selected = ""
            app.filterSession = ""
            if (session.isNotEmpty()) app.remove(session)
        }
    }

    private fun waitFor(text: String) {
        ui.waitUntil(8000) { ui.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun tap(text: String) {
        waitFor(text)
        ui.onNodeWithText(text).performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun code(source: String) {
        ui.onNodeWithContentDescription("脚本代码").performTextReplacement(source)
    }

    private fun create() {
        ui.onNodeWithContentDescription("更多操作").performClick()
        tap("JavaScript 脚本")
        tap("新建脚本")
    }

    @Test
    fun previewPersistEnableEditAndDelete() {
        create()
        ui.onNodeWithContentDescription("脚本名称").performTextReplacement("改动库存")
        val source = """
            const data = JSON.parse(response.body)
            console.log(data.items[1].name, data.items[1].stock)
            data.items[1].stock = 9
            response.body = JSON.stringify(data)
            response.status = 201
        """.trimIndent()
        code(source)
        tap("离线试跑")
        waitFor("试跑结果")
        ui.onNodeWithText("Lime 12").assertExists()
        ui.onNodeWithText("201 Created").assertExists()
        ui.onNodeWithText("\"stock\":9", substring = true).assertExists()
        tap("原始")
        ui.onNodeWithText("200 OK").assertExists()
        ui.onNodeWithText("\"stock\":12", substring = true).assertExists()
        tap("继续编辑")
        tap("保存脚本")
        waitFor("已启用 0 / 1")
        ui.onNodeWithContentDescription("启用 改动库存").assertIsOff().performClick()
        tap("取消")
        ui.onNodeWithContentDescription("启用 改动库存").assertIsOff().performClick()
        tap("确认启用")
        waitFor("已启用 1 / 1")
        ui.runOnIdle {
            val entry = app.readScripts().single()
            assertTrue(entry.enabled)
            assertEquals(source, entry.source)
            assertEquals(source, app.config("debug").getJSONArray("Scripts").getJSONObject(0).str("Source"))
            assertEquals(0, app.config("guard").getJSONArray("Scripts").length())
            assertEquals(0, app.config("off").getJSONArray("Scripts").length())
            app.configure(app.setup.copy(backend = "ecapture"))
            assertEquals(0, app.config("debug").getJSONArray("Scripts").length())
            app.configure(app.setup.copy(backend = "tproxy"))
            assertEquals(1, app.config("debug").getJSONArray("Scripts").length())
        }
        tap("改动库存")
        code("response.status = 202")
        tap("保存脚本")
        waitFor("已启用 0 / 1")
        ui.runOnIdle { assertFalse(app.readScripts().single().enabled) }
        tap("改动库存")
        tap("删除")
        waitFor("删除脚本？")
        ui.onNode(hasText("删除") and hasAnyAncestor(isDialog())).performClick()
        waitFor("用脚本调试 HTTP")
        ui.runOnIdle { assertTrue(app.readScripts().isEmpty()) }
    }

    @Test
    fun editorReportsErrorsAndRecoversFromTimeout() {
        create()
        tap("请求发送前")
        code("const invalid =")
        tap("保存脚本")
        waitFor("SyntaxError")
        ui.runOnIdle { assertTrue(app.scripts.isEmpty()) }
        code("while (true) {}")
        tap("离线试跑")
        waitFor("执行超时")
        code("request.url += '&device=测试'; return context.stage")
        tap("离线试跑")
        waitFor("试跑结果")
        ui.onNodeWithText("request").assertExists()
        ui.onNodeWithText("device=测试", substring = true).assertExists()
        tap("继续编辑")
        ui.onNodeWithContentDescription("返回").performClick()
        tap("放弃修改")
        ui.runOnIdle { assertTrue(app.scripts.isEmpty()) }
    }

    @Test
    fun largeScriptKeepsSelectionAndCanRunInFullScreen() {
        create()
        val source = "return 'large source OK'\n" + "//x\n".repeat(8170)
        code(source)
        ui.onNodeWithContentDescription("全屏编辑脚本").performSemanticsAction(SemanticsActions.OnClick)
        waitFor("编辑 JavaScript")
        val editor = ui.onNodeWithContentDescription("脚本代码")
        val selection = TextRange(48)
        editor.performTextInputSelection(selection)
        editor.performTextInput("字".repeat(100))
        waitFor("脚本超过 32 KiB")
        editor.assertTextEquals(source)
        assertEquals(selection, editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        tap("离线试跑")
        waitFor("large source OK")
        tap("继续编辑")
        tap("完成")
        ui.onNodeWithText("试跑数据").performScrollTo().assertIsDisplayed()
        editor.assertTextEquals(source)
    }

    @Test
    fun draftSurvivesRecreationAndReorderingIsPersistent() {
        create()
        tap("请求发送前")
        val source = "request.headers['x-order'] = 'one'"
        ui.onNodeWithContentDescription("脚本名称").performTextReplacement("第一份")
        ui.onNodeWithContentDescription("匹配路径").performTextReplacement(" /v2/items ")
        code(source)
        ui.activityRule.scenario.recreate()
        waitFor("新建脚本")
        ui.onNodeWithContentDescription("脚本代码").assertTextEquals(source)
        ui.onNodeWithContentDescription("匹配路径").assertTextEquals(" /v2/items ")
        ui.runOnIdle { assertTrue(app.readScripts().isEmpty()) }
        tap("离线试跑")
        waitFor("样本符合匹配条件")
        ui.onNodeWithText("x-order: one", substring = true, ignoreCase = true).assertExists()
        tap("继续编辑")
        tap("保存脚本")
        waitFor("已启用 0 / 1")
        tap("新建")
        tap("请求发送前")
        ui.onNodeWithContentDescription("脚本名称").performTextReplacement("第二份")
        tap("保存脚本")
        waitFor("已启用 0 / 2")
        ui.onNodeWithContentDescription("上移 第二份").performClick()
        ui.runOnIdle {
            val entries = app.readScripts()
            assertEquals(listOf("第二份", "第一份"), entries.map { it.name })
            assertEquals("/v2/items", entries.last().path)
            assertFalse(entries.last().response)
        }
    }

    @Test
    fun recordedInputIsSanitizedAndNeverSent() {
        LocalOrigin().use { server ->
            val data = "GET /items?page=1 HTTP/1.1\r\nHost: 127.0.0.1:${server.port}\r\n" +
                "Authorization: private-token\r\nCookie: private-cookie\r\n\r\n" +
                "HTTP/1.1 200 OK\r\nSet-Cookie: private-set\r\nContent-Length: 3\r\n\r\nold"
            val ref = Bridge.invoke("import", "Action" to "http", "Data" to Base64.encodeToString(data.toByteArray(), Base64.NO_WRAP))
            session = ref.str("Session")
            val id = ref.str("ID")
            val before = Bridge.invoke("detail", "ID" to id)
            runBlocking {
                withContext(Dispatchers.Main) {
                    app.refresh()
                    app.filterSession = session
                    app.selected = id
                }
            }
            waitFor("请求预览")
            ui.onNodeWithContentDescription("更多操作").performClick()
            tap("用脚本试跑")
            tap("新建脚本")
            ui.onNodeWithContentDescription("匹配路径").assertTextEquals("/items")
            ui.onNodeWithContentDescription("主机名或 IP").assertTextEquals("127.0.0.1")
            val source = "console.log(request.headers, response.headers); response.body += '-changed'"
            code(source)
            tap("离线试跑")
            waitFor("试跑结果")
            ui.onNodeWithText("old-changed").assertExists()
            ui.onNodeWithText("private-", substring = true).assertDoesNotExist()
            tap("原始")
            ui.onNodeWithText("old").assertExists()
            assertTrue(server.requests.isEmpty())
            assertEquals(before.toString(), Bridge.invoke("detail", "ID" to id).toString())
            // Simulate the selected row being removed while the result is open.
            Bridge.invoke("delete", "Session" to session)
            runBlocking { withContext(Dispatchers.Main) { app.refresh() } }
            waitFor("记录已移出内存，请重新选择试跑数据")
            ui.onNodeWithText("试跑结果").assertDoesNotExist()
            ui.onNodeWithContentDescription("脚本代码").assertTextEquals(source)
            tap("试跑数据")
            tap("内置样本")
            tap("离线试跑")
            waitFor("试跑结果")
            ui.onNodeWithText("Pine", substring = true).assertExists()
            assertTrue(server.requests.isEmpty())
        }
    }

    @Test
    fun nativeVmIsBoundedAndIsolated() {
        fun run(source: String) = Bridge.invoke("testScript", "Script" to UserScript(source = source).toJson())
        repeat(3) {
            val result = run("""
                if (globalThis.run) throw Error("shared state")
                globalThis.run = true
                return [typeof fetch, typeof require, typeof process, typeof os]
            """.trimIndent())
            assertEquals("""["undefined","undefined","undefined","undefined"]""", result.str("Log"))
            assertFalse(result.optBoolean("Changed"))
        }
        for (code in listOf("new ArrayBuffer(32 << 20)", "response.headers.Cookie = 'x'", "response.status = 102"))
            assertThrows(IllegalStateException::class.java) { run(code) }
        assertTrue(run("response.status = 207").optBoolean("Changed"))
    }
}
