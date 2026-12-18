package dev.axiomcap

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PluginTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as CapApp
    private var session = ""
    private var isolated = false

    @Before
    fun prepare() {
        ui.waitUntil(8000) { !app.plugins.busy }
        ui.runOnIdle {
            isolated = app.plugins.items.isEmpty() && app.scripts.isEmpty() && !app.running
            if (isolated) {
                app.session = ""
                app.filterSession = ""
                app.selected = ""
                app.tab = 0
            }
        }
        assumeTrue("Requires an emulator with no scripts or plugins", isolated)
    }

    @After
    fun restore() {
        if (!isolated) return
        ui.waitUntil(8000) { !app.plugins.busy }
        app.plugins.items.forEach { it.pkg.call("remove") }
        ui.runOnIdle {
            app.plugins.refresh()
            app.updateScripts(emptyList())
            app.selected = ""
            app.filterSession = ""
            if (session.isNotEmpty()) app.remove(session)
        }
    }

    private fun waitFor(text: String, substring: Boolean = false) {
        ui.waitUntil(8000) { ui.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun tap(text: String) {
        waitFor(text)
        ui.onNodeWithText(text).performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun openPlugins() {
        ui.onNodeWithContentDescription("更多操作").performClick()
        tap("扩展中心")
    }

    private fun install(asset: String): AppPlugin {
        val raw = app.assets.open("plugins/$asset.axplugin").use { it.boundedBytes() }
        val pkg = inspectPlugin(raw).pkg
        pkg.call("install", "Data" to raw.pluginData())
        pkg.call("enable")
        ui.runOnIdle { app.plugins.refresh() }
        assertArrayEquals(raw, pkg.call("export").pluginData())
        return app.plugins.enabled.first { it.pkg.id == pkg.id }
    }

    private fun sample(responseHeaders: String = ""): Json {
        val post = """{"query":"query Basket { items }","variables":{"section":"store"}}"""
        val body = """{"code":420,"message":"sold out","errors":[{"message":"test error"}]}"""
        val data = "POST /graphql?token=hidden HTTP/1.1\r\nHost: shop.example.test\r\n" +
            "Content-Type: application/json\r\nContent-Length: ${post.length}\r\n\r\n$post" +
            "HTTP/1.1 200 OK\r\n${responseHeaders}Content-Type: application/json\r\nContent-Length: ${body.length}\r\n\r\n$body"
        val ref = Bridge.invoke("import", "Action" to "http", "Data" to data.toByteArray().pluginData())
        session = ref.str("Session")
        runBlocking {
            withContext(Dispatchers.Main) {
                app.refresh()
                app.filterSession = session
            }
        }
        return ref
    }

    @Test
    fun libraryApprovalsScopeAndUninstall() {
        openPlugins()
        tap("浏览插件库")
        tap("业务状态码")
        waitFor("安装插件")
        waitFor("读取响应正文", true)
        tap("确认安装")
        waitFor("插件详情")
        val toggle = ui.onNodeWithContentDescription("启用 业务状态码")
        toggle.assertIsOff().performSemanticsAction(SemanticsActions.OnClick)
        tap("取消")
        toggle.assertIsOff().performSemanticsAction(SemanticsActions.OnClick)
        tap("确认启用")
        ui.waitUntil(8000) { app.plugins.enabled.size == 1 }
        tap("设置与范围")
        ui.onNodeWithContentDescription("成功值").performTextReplacement("200")
        ui.onNodeWithContentDescription("精确主机名或 IP").performTextReplacement("shop.example.test")
        tap("保存并停用")
        waitFor("插件详情")
        toggle.assertIsOff()
        ui.runOnIdle {
            val p = app.plugins.items.single()
            assertEquals("200", p.values.str("success"))
            assertEquals("shop.example.test", p.scope.str("host"))
            assertFalse(p.enabled)
        }
        ui.activityRule.scenario.recreate()
        waitFor("插件详情")
        tap("查看源码")
        waitFor("manifest.json")
        ui.onNodeWithContentDescription("返回").performClick()
        tap("卸载插件")
        waitFor("卸载插件？")
        ui.onAllNodesWithText("卸载插件").onLast().performSemanticsAction(SemanticsActions.OnClick)
        waitFor("还没有扩展")
        assertTrue(app.plugins.items.isEmpty())
    }

    @Test
    fun networkProfileRequiresScopeAndApprovalAndExpiresWithCapture() {
        val original = app.setup
        val target = "dev.axiomcap.probe"
        fun toggle() = ui.onNodeWithContentDescription("启用 弱网模拟").performSemanticsAction(SemanticsActions.OnClick)
        fun back() = ui.onNodeWithContentDescription("返回").performClick()
        try {
            ui.runOnIdle { app.configure(Setup("tproxy")) }
            openPlugins()
            tap("浏览插件库")
            tap("弱网模拟")
            waitFor("限制传输速率", true)
            tap("确认安装")
            waitFor("插件详情")
            toggle()
            waitFor("请选择单个应用或在设置与范围中指定精确主机")
            assertNull(app.plugins.network)
            tap("设置与范围")
            tap("弱网")
            tap("自定义")
            waitFor("请求延迟（ms）")
            ui.onNodeWithContentDescription("请求延迟（ms）").performTextReplacement("750")
            tap("自定义")
            tap("高延迟")
            ui.onNodeWithText("请求延迟（ms）").assertDoesNotExist()
            ui.onNodeWithContentDescription("精确主机名或 IP").performTextReplacement("api.example.test")
            ui.onNodeWithContentDescription("HTTP 方法").performTextReplacement("get")
            ui.onNodeWithContentDescription("编码路径，如 /items").performTextReplacement("/items")
            tap("保存设置")
            waitFor("插件详情")
            toggle()
            waitFor("1500 ± 300 ms")
            tap("取消")
            assertNull(app.plugins.network)
            toggle()
            tap("确认启用")
            ui.waitUntil(5000) { app.plugins.network != null }
            ui.runOnIdle {
                val p = app.plugins.network!!
                assertTrue(p.enabled)
                assertEquals(750, p.values.getInt("delayMs"))
                assertEquals(1500, p.network!!.getInt("delayMs"))
                assertEquals("GET", p.scope.str("method"))
                assertEquals("/items", p.scope.str("path"))
                app.configure(Setup("tproxy", target = target))
                assertNull(app.plugins.network)
            }
            toggle()
            waitFor("$target · GET · api.example.test/items")
            tap("确认启用")
            ui.waitUntil(5000) { app.plugins.network != null }
            back()
            back()
            waitFor("下次抓包模拟 · 1500 ± 300 ms")
            // Only start the engine's loopback listener. No root or traffic redirection.
            ui.runOnIdle {
                val reply = Bridge.invoke("switch", "Config" to app.config("debug").put("HTTPS", false))
                app.activated("debug", reply.str("Session"))
            }
            waitFor("弱网模拟 · 1500 ± 300 ms")
            tap("关闭模拟")
            ui.runOnIdle {
                assertNull(app.plugins.network)
                assertEquals("高延迟", app.plugins.items.single().values.str("mode"))
            }
            openPlugins()
            toggle()
            tap("确认启用")
            ui.waitUntil(5000) { app.plugins.network != null }
            ui.runOnIdle {
                app.shutdown()
                assertFalse(app.plugins.items.single().enabled)
                assertEquals("api.example.test", app.plugins.items.single().scope.str("host"))
            }
        } finally {
            ui.runOnIdle {
                if (app.debug) app.shutdown()
                app.configure(original)
            }
        }
    }

    @Test
    fun localProviderPrefillsOnlyAuthorizedFieldsAndFiltersModes() {
        sample("Set-Cookie: private=ignore-this\r\nX-Debug: do-not-copy\r\n")
        ui.runOnIdle { app.filterSession = "" }
        openPlugins()
        tap("浏览插件库")
        tap("本地 Mock")
        tap("确认安装")
        tap("设置与范围")
        ui.onNodeWithText("顺序模式的响应列表（JSON 数组）").assertDoesNotExist()
        ui.onNodeWithText("查询模式的参数名").assertDoesNotExist()
        tap("固定响应")
        tap("按顺序，循环")
        waitFor("顺序模式的响应列表（JSON 数组）")
        tap("按顺序，循环")
        tap("按查询参数")
        waitFor("查询模式的参数名")
        ui.onNodeWithText("顺序模式的响应列表（JSON 数组）").assertDoesNotExist()
        tap("按查询参数")
        tap("固定响应")
        tap("从记录填入设置")
        tap("POST  /graphql?token=hidden")
        tap("填入")
        tap("保存设置")
        waitFor("插件详情")
        ui.runOnIdle {
            val p = app.plugins.items.single()
            assertFalse(p.enabled)
            assertEquals("POST", p.scope.str("method"))
            assertEquals("/graphql", p.scope.str("path"))
            assertEquals("shop.example.test", p.scope.str("host"))
            assertFalse(p.scope.toString().contains("hidden"))
            assertTrue(p.values.str("body").contains("sold out"))
            assertEquals("200", p.values.str("status"))
            val headers = Json(p.values.str("headers"))
            assertEquals(setOf("Content-Type", "Cache-Control"), headers.keys().asSequence().toSet())
            assertEquals("application/json", headers.str("Content-Type"))
            assertEquals("no-store", headers.str("Cache-Control"))
        }
    }

    @Test
    fun onlyExplicitRecheckReadsAnImportedSession() {
        install("passive")
        val imported = sample()
        ui.runOnIdle {
            assertFalse(app.viewedRows.single().has("Scan"))
            assertTrue(app.viewedRows.single().str("Path").contains("hidden"))
        }
        runBlocking { withContext(Dispatchers.Main) { app.recheck(session) } }
        ui.waitUntil(6000) { app.viewedRows.singleOrNull()?.str("Scan") == "done" }
        val x = Bridge.invoke("detail", "ID" to imported.str("ID"))
        assertTrue(x.getJSONArray("Findings").objects().any { it.str("id") == "querySecret" })
        assertFalse(x.getJSONArray("Findings").toString().contains("hidden"))
        assertTrue(x.getJSONObject("Request").str("URL").contains("hidden"))
        tap("被动检查")
        waitFor("查询参数含疑似凭据")
        tap("查询参数含疑似凭据")
        waitFor("POST  /graphql")
        ui.onAllNodesWithText("hidden", substring = true).assertCountEquals(0)
    }

    @Test
    fun twoAnnotationsIndependentPanelsAndReport() {
        val business = install("business")
        install("graphql")
        val report = install("session-report")
        val ref = sample()
        waitFor("业务异常 420")
        waitFor("GraphQL 错误")
        val before = Bridge.invoke("detail", "ID" to ref.str("ID")).toString()
        ui.runOnIdle { app.selected = ref.str("ID") }
        tap("插件分析")
        tap("业务响应详情")
        waitFor("sold out")
        ui.onNodeWithContentDescription("返回").performClick()
        tap("GraphQL 查询")
        waitFor("Basket")
        waitFor("变量")
        waitFor("错误")
        ui.onAllNodesWithText("查看结构").onFirst().performSemanticsAction(SemanticsActions.OnClick)
        waitFor("JSON 结构")
        tap("[0]")
        waitFor("message")
        ui.onNodeWithContentDescription("关闭").performClick()
        assertEquals(before, Bridge.invoke("detail", "ID" to ref.str("ID")).toString())
        assertFalse(business.pkg.call("events").toString().contains("sold out"))
        ui.runOnIdle { app.selected = "" }
        tap("分析")
        tap("插件工具")
        tap("域名耗时统计")
        waitFor("HTTP · 1 个主机")
        ui.onNodeWithContentDescription("返回").performClick()
        tap("导出会话报告")
        waitFor("保存到文件")
        val export = report.actions.single { it.kind == "exporters" }.run(session).str("Text")
        assertTrue(export.contains("shop.example.test"))
        assertFalse(export.contains("hidden"))
        assertFalse(export.contains("sold out"))
    }

    @Test
    fun independentToolsAndDecoderSteps() {
        val tools = install("json-tools")
        install("mock")
        openPlugins()
        tap("工具")
        tap("提取 JSON 字段")
        tap("运行")
        waitFor("items.0.name")
        waitFor("Lime", true)
        ui.onNodeWithContentDescription("返回").performClick()
        ui.onNodeWithContentDescription("返回").performClick()
        ui.onNodeWithContentDescription("更多操作").performClick()
        tap("编解码")
        ui.onNodeWithContentDescription("输入或粘贴文本").performTextReplacement("\"{\\\"item\\\":4}\"")
        tap("多层 JSON")
        waitFor("撤销")
        tap("编码")
        tap("按键排序")
        waitFor("多层 JSON  →  按键排序")
        tap("撤销")
        assertEquals("items.0.name", tools.actions.single { it.kind == "tools" }
            .run().getJSONArray("Sections").getJSONObject(0).str("title"))
    }

    @Test
    fun signedSubscriptionValidatesBeforeInstall() {
        // Fixed Ed25519 test vector. No network access or private key required.
        val source = json("url" to "https://catalog.example.test/v1/index.json", "key" to "1DdRCXSoJFJtBDO4OK7/Tq+bxFOF0cRQvEbrqWDjV70=")
        val envelope = json(
            "index" to ("eyJuYW1lIjoiRXhhbXBsZSIsInJldmlzaW9uIjoxLCJwYWNrYWdlcyI6W3siaWQiOiJ0ZXN0LnNpZ25lZCIsIm5hbWUiOiJE" +
                "ZW1vIiwidmVyc2lvbiI6IjEuMC4wIiwiZmlsZSI6ImRlbW8uYXhwbHVnaW4iLCJzaGEyNTYiOiJlZmE0MzU3ZTM1ZmYyZjM1" +
                "NTRlODAxYmJmNDA1MTM5MWJmNTU4NTRiOTBkOGViNDgxMGM0NDM2OWMwYjI0MDdiIn1dfQ=="),
            "signature" to "5IG1ZUhLY40FGjWkm3mvkJ3MPbOyp/U373D4/1NxpDpg3ZQWdTUs6dQ+zZv7Xdi8TvKNp19qQFawv6jcUCEACw==",
        ).toString().toByteArray()
        val zip = json("Data" to ("UEsDBBQAAAAAADGTkV1QdMYrawAAAGsAAAANAAAAbWFuaWZlc3QuanNvbnsiYXBpVmVyc2lvbiI6MSwiaWQiOiJ0ZXN0LnNp" +
                "Z25lZCIsIm5hbWUiOiJEZW1vIiwidmVyc2lvbiI6IjEuMC4wIiwiY29udHJpYnV0ZXMiOnsidG9vbHMiOlt7ImlkIjoidGVz" +
                "dCJ9XX19UEsDBBQAAAAAADGTkV3hDfJSPwAAAD8AAAAHAAAAbWFpbi5qc2F4aW9tLnJlZ2lzdGVyVG9vbCgidGVzdCIsKCk9" +
                "Pih7c2VjdGlvbnM6W3t0ZXh0OiJ2ZXJpZmllZCJ9XX0pKVBLAQIUAxQAAAAAADGTkV1QdMYrawAAAGsAAAANAAAAAAAAAAAA" +
                "AACAAQAAAABtYW5pZmVzdC5qc29uUEsBAhQDFAAAAAAAMZORXeEN8lI/AAAAPwAAAAcAAAAAAAAAAAAAAIABlgAAAG1haW4u" +
                "anNQSwUGAAAAAAIAAgBwAAAA+gAAAAAA")).pluginData()
        val verified = signedCatalog(source) { uri, _ ->
            assertEquals(source.str("url"), uri.toString())
            envelope
        }
        val item = verified.getJSONObject("catalog").getJSONArray("packages").getJSONObject(0)
        val pkg = downloadPlugin(verified, item) { uri, _ ->
            assertEquals("https://catalog.example.test/v1/demo.axplugin", uri.toString())
            zip
        }
        assertEquals("test.signed", pkg.pkg.id)
        assertTrue(app.plugins.items.isEmpty())
        assertTrue(runCatching { downloadPlugin(verified, item) { _, _ -> zip + byteArrayOf(0) } }.isFailure)
        assertTrue(runCatching { signedCatalog(source) { _, _ -> envelope.take(50).toByteArray() } }.isFailure)
        for (url in listOf("http://example.test/repo","https://user@example.test/file","file:///secret","https://example.test/a?key=b"))
            assertTrue(runCatching { sourceUri(url) }.isFailure)
    }

    @Test
    fun mixedRewriteOrderAndCoverage() {
        val script = UserScript(id = "one", name = "库存", enabled = true, host = "SHOP.example.test.",
            plugin = PacketPlugin(PacketEdits(body = "a"), PacketEdits(body = "b")).compile())
        ui.runOnIdle { app.updateScripts(listOf(script)) }
        val mock = install("mock")
        install("business")
        val response = RewriteStage.RESPONSE
        val request = RewriteStage.REQUEST
        val original = listOf(script.extensionKey, mock.extensionKey)
        val legacy = RewritePlan(listOf(script), app.plugins.items, emptyMap())
        assertEquals(original, legacy.order[response])
        assertEquals(listOf(script.extensionKey), legacy.order[request])
        openPlugins()
        waitFor("响应改写不会执行，已由「库存」覆盖")
        tap("调整")
        ui.onNodeWithText("业务状态码").assertDoesNotExist()
        ui.onNodeWithContentDescription("上移 Mock 响应").performClick()
        waitFor("响应范围部分重叠，重叠时优先执行「Mock 响应」")
        ui.activityRule.scenario.recreate()
        waitFor("响应范围部分重叠，重叠时优先执行「Mock 响应」")
        ui.runOnIdle {
            assertEquals(original.reversed(), app.readRewriteOrder()[response])
            assertEquals(listOf(script.extensionKey), app.readRewriteOrder()[request])
            assertEquals(app.readRewriteOrder(), app.config("debug").getJSONObject("RewriteOrder").rewriteOrder())
            assertFalse(app.config("guard").has("RewriteOrder"))
            assertFalse(app.config("off").has("RewriteOrder"))
        }
        tap("我的扩展")
        ui.onNodeWithContentDescription("启用 Mock 响应").performSemanticsAction(SemanticsActions.OnClick)
        ui.waitUntil(8000) { app.plugins.enabled.none { it.extensionKey == mock.extensionKey } }
        ui.onNodeWithText("调整").assertDoesNotExist()
        ui.onNodeWithContentDescription("启用 Mock 响应").performSemanticsAction(SemanticsActions.OnClick)
        waitFor("启用后本项优先", true)
        tap("确认启用")
        waitFor("响应范围部分重叠", true)
        ui.runOnIdle {
            assertEquals(original.reversed(), app.readRewriteOrder()[response])
            app.updateScripts(listOf(script.copy(path = "/something-else")))
            assertNull(app.rewritePlan.warning(response, script.extensionKey))
            app.updateScripts(emptyList())
            assertEquals(listOf(mock.extensionKey), app.readRewriteOrder()[response])
        }
    }

    @Test
    fun packageSavedScriptKeepsOriginalAndRequiresPermission() {
        val script = UserScript(id = "example", name = "库存", enabled = true, method = "GET",
            host = "shop.example.test", path = "/v2/items", source = "response.status = 201")
        ui.runOnIdle { app.updateScripts(listOf(script)) }
        openPlugins()
        tap("库存")
        tap("生成插件")
        waitFor("导出插件")
        waitFor("自动改写响应", true)
        ui.onNodeWithText("自动改写请求", substring = true).assertDoesNotExist()
        tap("确认安装")
        waitFor("插件详情")
        val plugin = app.plugins.items.single()
        assertEquals(script.host, plugin.scope.str("host"))
        assertEquals(script.path, plugin.scope.str("path"))
        assertFalse(plugin.enabled)
        assertEquals(script, app.readScripts().single())
        ui.onNodeWithContentDescription("启用 库存（插件）").performSemanticsAction(SemanticsActions.OnClick)
        waitFor("响应改写不会执行", true)
        tap("取消")
        assertTrue(app.plugins.enabled.isEmpty())
    }
}
