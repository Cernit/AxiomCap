package dev.axiomcap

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
            app.book.followCapture()
            app.tab = WorkspaceTab.CAPTURE
            app.session = ""
        }
    }

    @After
    fun restore() {
        ui.runOnIdle {
            app.updateScripts(saved)
            app.configure(setup)
            app.selected = ""
            app.book.followCapture()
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
        tap("规则")
        tap("改写")
        tap("新建脚本")
    }

    private fun assertHeaderAboveBody(name: String) {
        val key = ui.onNodeWithText(name).fetchSemanticsNode().boundsInRoot
        val value = ui.onNodeWithContentDescription("头部 $name").fetchSemanticsNode().boundsInRoot
        val body = ui.onNodeWithContentDescription("编辑正文").fetchSemanticsNode().boundsInRoot
        assertTrue(key.right <= value.left)
        assertEquals(key.center.y, value.center.y, 1f)
        assertTrue(value.bottom <= body.top)
    }

    @Test
    fun packetPluginKeepsBothTabsAndReopensOnlyEdits() {
        tap("规则")
        tap("改写")
        tap("快速改包")
        if (ui.onAllNodesWithText("手动填写").fetchSemanticsNodes().isNotEmpty()) tap("手动填写")
        waitFor("Pine")
        assertHeaderAboveBody("content-type")
        ui.onNodeWithText("替换正文文本").assertDoesNotExist()
        ui.onNodeWithText("保存改包").assertIsNotEnabled()
        val body = ui.onNodeWithContentDescription("编辑正文")
        val text = """{"items":[{"name":"Pear","stock":3}]}"""
        ui.onNodeWithContentDescription("全屏编辑正文").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithText("保存改包").assertDoesNotExist()
        body.performTextReplacement(text)
        tap("完成")
        tap("请求")
        val accept = ui.onNodeWithContentDescription("头部 accept")
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasContentDescription("头部 accept"))
        assertHeaderAboveBody("accept")
        accept.assertTextEquals("application/json").performTextReplacement("text/plain")
        accept.assertTextEquals("text/plain")
        ui.activityRule.scenario.recreate()
        // The restored scroll position can put the edited header outside
        // the lazy viewport while the sample is loading again.
        waitFor("快速改包")
        ui.waitUntil(8000) { ui.onAllNodes(hasScrollToIndexAction()).fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasContentDescription("头部 accept"))
        accept.assertTextEquals("text/plain")
        tap("离线试跑")
        waitFor("试跑结果")
        ui.onNodeWithText("accept: text/plain", substring = true, ignoreCase = true).assertExists()
        tap("继续编辑")
        tap("响应")
        body.assertTextEquals(text)
        tap("离线试跑")
        waitFor("试跑结果")
        ui.onNodeWithText(text).assertExists()
        tap("原始")
        waitFor("Pine")
        tap("继续编辑")
        tap("保存改包")
        ui.onNodeWithContentDescription("改包名称（可选）").performTextReplacement("双向改包")
        tap("确认保存")
        waitFor("已启用 0 / 1")
        ui.onNodeWithContentDescription("启用 双向改包").assertIsOff().performClick()
        tap("确认启用")
        waitFor("已启用 1 / 1")
        ui.runOnIdle {
            val saved = app.readScripts().single()
            assertEquals(text, saved.plugin!!.response.body)
            assertNull(saved.plugin!!.request.body)
            assertFalse(saved.toLocalJson().toString().contains("Pine"))
            val parts = app.config("debug").getJSONArray("Scripts").objects()
            assertEquals(listOf("request", "response"), parts.map { it.str("Action") })
            assertTrue(parts.all { !it.has("PacketPlugin") && it.str("Name") == saved.name })
            assertFalse(parts.first().str("Source").contains("request.body"))
            assertFalse(parts.last().str("Source").contains("content-type"))
        }
        tap("双向改包")
        body.assertTextEquals(text)
        tap("还原")
        tap("请求")
        accept.assertTextEquals("text/plain")
        tap("保存改包")
        tap("确认保存")
        waitFor("已启用 0 / 1")
        ui.runOnIdle {
            val saved = app.readScripts().single()
            assertFalse(saved.enabled)
            assertFalse(saved.stages().single().response)
            assertFalse(saved.toLocalJson().toString().contains("Pear"))
        }
    }

    @Test
    fun packetPluginEditsOneRepeatedHeaderAndLeavesBodyLive() {
        val data = "POST /items?page=1 HTTP/1.1\r\nHost: shop.example.test\r\n" +
            "Cookie: private-cookie\r\nX-Tag: one\r\nX-Tag: two\r\nX-Keep: private-other\r\n" +
            "Content-Length: 8\r\n\r\noriginalHTTP/1.1 200 OK\r\nContent-Length: 3\r\n\r\nold"
        val ref = importFixture(app.recordings.root, "http", data.toByteArray().pluginData())
        session = ref.str("sessionId")
        val before = Bridge.invoke("detail", "ID" to ref.str("recordId"))
        runBlocking {
            withContext(Dispatchers.Main) {
                app.refresh()
                app.book.select(session, WorkspaceTab.CAPTURE)
                app.selected = ref.str("recordId")
            }
        }
        waitFor("请求详情")
        tap("请求")
        ui.onNodeWithContentDescription("更多操作").performClick()
        tap("快速改包")
        waitFor("x-tag")
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasContentDescription("编辑正文"))
        ui.onNodeWithText("private-cookie", substring = true).assertDoesNotExist()
        val body = ui.onNodeWithContentDescription("编辑正文")
        body.assertTextEquals("original").performTextReplacement("")
        tap("还原")
        body.assertTextEquals("original")
        ui.onNodeWithText("保存改包").assertIsNotEnabled()
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasContentDescription("头部 x-tag #2"))
        val second = ui.onNodeWithContentDescription("头部 x-tag #2")
        val height = second.fetchSemanticsNode().boundsInRoot.height
        second.assertTextEquals("two").performTextReplacement("long-value-".repeat(30))
        assertEquals(height, second.fetchSemanticsNode().boundsInRoot.height, 1f)
        ui.onNodeWithContentDescription("还原 x-tag #2").performSemanticsAction(SemanticsActions.OnClick)
        second.assertTextEquals("two").performTextReplacement("new")
        tap("离线试跑")
        waitFor("试跑结果")
        ui.onNodeWithText("x-tag: one\nx-tag: new", substring = true, ignoreCase = true).assertExists()
        ui.onNodeWithText("original").assertExists()
        tap("继续编辑")
        tap("保存改包")
        ui.onNodeWithContentDescription("匹配路径").assertTextEquals("/items")
        ui.onNodeWithContentDescription("方法").assertTextEquals("POST")
        tap("确认保存")
        waitFor("已启用 0 / 1")
        ui.runOnIdle {
            val saved = app.readScripts().single()
            val part = saved.stages().single()
            assertFalse(part.response)
            assertEquals(mapOf(HeaderLine("x-tag", 1) to "new"), saved.plugin!!.request.headers)
            assertNull(saved.plugin!!.request.body)
            for (secret in listOf("original", "private-cookie", "private-other", "page=1"))
                assertFalse(saved.toLocalJson().toString().contains(secret))
            assertEquals(before.toString(), Bridge.invoke("detail", "ID" to ref.str("recordId")).toString())
        }
    }

    @Test
    fun blockIsAnExclusiveRequestRewrite() {
        tap("规则")
        ui.onNodeWithText("本次拦截").assertDoesNotExist()
        tap("改写")
        tap("按规则改写")
        tap("替换正文文本")
        tap("阻断请求")
        ui.onNodeWithText("添加修改").assertDoesNotExist()
        ui.onNodeWithText("查看脚本").assertDoesNotExist()
        ui.onNodeWithText("离线试跑").assertDoesNotExist()
        tap("保存改写")
        waitFor("请至少指定一项匹配条件")
        ui.onNodeWithContentDescription("改包名称（可选）").performTextReplacement("测试阻断")
        ui.onNodeWithContentDescription("域名").performTextReplacement("api.example.com")
        ui.onNodeWithContentDescription("匹配路径").performTextReplacement("/ads")
        ui.onNodeWithContentDescription("请求头").performTextReplacement("X-Example: test")
        ui.activityRule.scenario.recreate()
        waitFor("保存改写")
        ui.onNodeWithContentDescription("匹配路径").assertTextEquals("/ads")
        tap("保存改写")
        waitFor("已启用 0 / 1")
        ui.onNodeWithContentDescription("启用 测试阻断").assertIsOff().performScrollTo().performClick()
        tap("确认启用")
        waitFor("已启用 1 / 1")
        ui.runOnIdle {
            val item = app.readScripts().single()
            assertEquals(RewriteKind.BLOCK, item.decision)
            assertFalse(item.response)
            assertTrue(item.source.isEmpty())
            assertTrue(item.stages().isEmpty())
            assertTrue(app.ruleGroups.members.any { it.key == item.extensionKey && it.enabled })
            val live = app.config("debug").getJSONArray("Scripts").getJSONObject(0)
            assertEquals("block", live.str("Action"))
            assertEquals("X-Example: test", live.str("Header"))
            assertEquals("/ads", live.str("Path"))
            assertFalse(app.ruleSnapshot().toString().contains("X-Example"))
        }
        tap("测试阻断")
        ui.onNodeWithContentDescription("请求头").assertTextEquals("X-Example: test")
        tap("删除")
        ui.onAllNodesWithText("删除").onLast().performClick()
        waitFor("还没有改写")
        ui.runOnIdle { assertTrue(app.readScripts().isEmpty()) }
    }

    @Test
    fun ruleRewritePicksFieldsAndPersistsEditableSteps() {
        tap("规则")
        tap("改写")
        tap("按规则改写")
        ui.onNodeWithContentDescription("脚本代码").assertDoesNotExist()
        ui.onNodeWithContentDescription("改包名称（可选）").performTextReplacement("库存测试")
        tap("替换正文文本")
        tap("修改 JSON 字段")
        tap("从报文选")
        tap("items[1].stock")
        ui.onNodeWithContentDescription("新值，如 9 或 \"Lime\"").performTextReplacement("9")
        tap("添加修改")
        tap("修改状态码")
        ui.onNodeWithContentDescription("新状态码，如 201").performTextReplacement("201")
        ui.onNodeWithContentDescription("上移第 2 项").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNode(hasText("1") and hasText("修改状态码")).assertExists()
        ui.activityRule.scenario.recreate()
        waitFor("保存改包")
        ui.onNode(hasText("1") and hasText("修改状态码")).assertExists()
        ui.onNodeWithContentDescription("字段路径，如 items[1].stock").assertTextEquals("items[1].stock")
        tap("查看脚本")
        waitFor("response.status = 201")
        ui.onNodeWithContentDescription("关闭").performClick()
        tap("离线试跑")
        waitFor("试跑结果")
        ui.onNodeWithText("201 Created").assertExists()
        ui.onNodeWithText("\"stock\":9", substring = true).assertExists()
        tap("继续编辑")
        tap("保存改包")
        waitFor("已启用 0 / 1")
        ui.onNodeWithContentDescription("启用 库存测试").assertIsOff().performClick()
        tap("确认启用")
        waitFor("已启用 1 / 1")
        ui.runOnIdle {
            val saved = app.readScripts().single()
            assertEquals(listOf(RewriteKind.STATUS, RewriteKind.JSON), saved.changes.map { it.kind })
            assertFalse(saved.source.contains("Pine"))
            val config = app.config("debug").getJSONArray("Scripts").getJSONObject(0)
            assertEquals(saved.source, config.str("Source"))
            assertFalse(config.has("Changes"))
        }
        tap("库存测试")
        ui.onNodeWithContentDescription("移除第 1 项").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithContentDescription("新值，如 9 或 \"Lime\"").performTextReplacement("0")
        tap("保存改包")
        waitFor("已启用 0 / 1")
        ui.runOnIdle {
            val saved = app.readScripts().single()
            assertEquals("0", saved.changes.single().value)
            assertFalse(saved.enabled)
            assertFalse(saved.source.contains("response.status"))
        }
    }

    @Test
    fun ruleRequestUsesRecordScopeAndRejectsProtectedHeaders() {
        val data = "GET /items?page=1&flag HTTP/1.1\r\nHost: shop.example.test\r\nCookie: private\r\n\r\n" +
            "HTTP/1.1 200 OK\r\nContent-Length: 3\r\n\r\nold"
        val ref = importFixture(app.recordings.root, "http", data.toByteArray().pluginData())
        session = ref.str("sessionId")
        runBlocking {
            withContext(Dispatchers.Main) {
                app.refresh()
                app.book.select(session, WorkspaceTab.CAPTURE)
                app.selected = ref.str("recordId")
            }
        }
        waitFor("请求详情")
        tap("请求")
        ui.onNodeWithContentDescription("更多操作").performClick()
        tap("用脚本试跑")
        tap("按规则改写")
        ui.onNodeWithContentDescription("匹配路径").assertTextEquals("/items")
        ui.onNodeWithContentDescription("方法").assertTextEquals("GET")
        tap("替换正文文本")
        tap("设置头部")
        ui.onNodeWithContentDescription("头部名称").performTextReplacement("Cookie")
        tap("保存改包")
        waitFor("头部名称无效或受保护")
        ui.runOnIdle { assertTrue(app.scripts.isEmpty()) }
        tap("设置头部")
        tap("设置查询参数")
        tap("从报文选")
        tap("page")
        ui.onNodeWithContentDescription("查询参数值").performTextReplacement("2")
        tap("离线试跑")
        waitFor("试跑结果")
        ui.onNodeWithText("/items?page=2&flag", substring = true).assertExists()
        ui.onNodeWithText("private", substring = true).assertDoesNotExist()
        tap("原始")
        ui.onNodeWithText("/items?page=1&flag", substring = true).assertExists()
        tap("继续编辑")
        tap("保存改包")
        waitFor("已启用 0 / 1")
        ui.runOnIdle {
            val saved = app.readScripts().single()
            assertFalse(saved.response)
            assertEquals("shop.example.test", saved.host)
            assertEquals("/items", saved.path)
        }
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
        ui.onAllNodesWithText("删除").onLast().performSemanticsAction(SemanticsActions.OnClick)
        waitFor("还没有改写")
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
        tap("新建脚本")
        tap("请求发送前")
        ui.onNodeWithContentDescription("脚本名称").performTextReplacement("第二份")
        tap("保存脚本")
        waitFor("已启用 0 / 2")
        tap("调整顺序")
        ui.onNodeWithContentDescription("上移 第二份").performClick()
        ui.runOnIdle {
            val entries = app.readScripts()
            val keys = entries.reversed().map { it.extensionKey }
            assertEquals(keys, app.readRewriteOrder().getValue(RewriteStage.REQUEST))
            assertEquals(keys, app.config("debug").getJSONObject("RewriteOrder").getJSONArray("request").pluginStrings())
            assertEquals("/v2/items", entries.first().path)
            assertFalse(entries.first().response)
        }
    }

    @Test
    fun recordedInputIsSanitizedAndNeverSent() {
        LocalOrigin().use { server ->
            val data = "GET /items?page=1 HTTP/1.1\r\nHost: 127.0.0.1:${server.port}\r\n" +
                "Authorization: private-token\r\nCookie: private-cookie\r\n\r\n" +
                "HTTP/1.1 200 OK\r\nSet-Cookie: private-set\r\nContent-Length: 3\r\n\r\nold"
            val ref = importFixture(app.recordings.root, "http", data.toByteArray().pluginData())
            session = ref.str("sessionId")
            val id = ref.str("recordId")
            val before = Bridge.invoke("detail", "ID" to id)
            runBlocking {
                withContext(Dispatchers.Main) {
                    app.refresh()
                    app.book.select(session, WorkspaceTab.CAPTURE)
                    app.selected = id
                }
            }
            waitFor("请求详情")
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
