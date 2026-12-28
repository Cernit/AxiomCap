package dev.axiomcap

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

internal fun examplePluginBytes(name: String) =
    InstrumentationRegistry.getInstrumentation().context.assets.open("examples/$name.axplugin").use { it.boundedBytes() }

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
                app.book.followCapture()
                app.selected = ""
                app.tab = WorkspaceTab.CAPTURE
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
            app.book.followCapture()
            if (session.isNotEmpty()) app.remove(session)
        }
        if (session.isNotEmpty()) ui.waitUntil(8000) {
            app.rows.none { it.str("Session") == session } && app.saved.none { it.session == session }
        }
    }

    private fun waitFor(text: String, substring: Boolean = false) {
        ui.waitUntil(8000) {
            ui.onAllNodesWithText(text, substring = substring)
                .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
    }

    private fun tap(text: String) {
        waitFor(text)
        ui.onNodeWithText(text).performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun openPlugins() {
        tap("工具")
        tap("已安装")
    }

    private fun install(asset: String) = install(app.assets.open("plugins/$asset.axplugin").use { it.boundedBytes() })

    private fun install(raw: ByteArray): AppPlugin {
        val pkg = inspectPlugin(raw).pkg
        pkg.call("install", "Data" to raw.pluginData())
        pkg.call("enable")
        ui.runOnIdle { app.plugins.refresh() }
        assertArrayEquals(raw, pkg.call("export").pluginData())
        return app.plugins.enabled.first { it.pkg.id == pkg.id }
    }

    @Test fun pairedSettingsRefreshTheInstalledPlugin() {
        val plugin = install("business")
        val pc = RemoteComputer()
        val port = startTestRemote(app)
        try {
            pc.pair(port)
            val query = json("includeSettings" to true)
            val list = pc.post(port, "plugins_list", query)
            val item = list.getJSONArray("items").objects().single()
            assertEquals(plugin.pkg.id, item.str("pluginId"))
            assertTrue(item.getBoolean("enabled"))
            assertTrue(item.getJSONObject("values").getBoolean("showOK"))
            val id = java.util.UUID.randomUUID().toString()
            val edit = json("operationId" to id, "pluginId" to plugin.pkg.id, "action" to "settings",
                "expectedRevision" to list.str("version"), "scope" to json("host" to "shop.test"),
                "values" to json("showOK" to false))
            assertEquals("pending", pc.post(port, "plugin_configure", edit).str("state"))
            val receipt = pc.await(port, "operations_get", json("operationId" to id)) {
                it.str("state") !in listOf("pending", "executing")
            }
            assertEquals("succeeded", receipt.str("state"))
            ui.waitUntil(8000) { !app.plugins.busy && !app.plugins.items.single().enabled }
            val saved = app.plugins.items.single()
            assertEquals("shop.test", saved.scope.str("host"))
            assertFalse(saved.values.getBoolean("showOK"))
            assertEquals("code", saved.values.str("field"))
            assertEquals(receipt.str("revision"), pc.post(port, "plugins_list", query).str("version"))
            edit.put("operationId", java.util.UUID.randomUUID().toString())
            assertEquals("revision_conflict", pc.post(port, "plugin_configure", edit, 409).str("error"))
        } finally {
            pc.revoke()
            Bridge.invoke("remoteStop")
            runBlocking(Dispatchers.Main) { app.remote.refresh() }
        }
    }

    private fun sample(responseHeaders: String = ""): Json {
        val post = """{"query":"query Basket { items }","variables":{"section":"store"}}"""
        val body = """{"code":420,"message":"sold out","errors":[{"message":"test error"}]}"""
        val data = "POST /graphql?token=hidden HTTP/1.1\r\nHost: shop.example.test\r\n" +
            "Content-Type: application/json\r\nContent-Length: ${post.length}\r\n\r\n$post" +
            "HTTP/1.1 200 OK\r\n${responseHeaders}Content-Type: application/json\r\nContent-Length: ${body.length}\r\n\r\n$body"
        val ref = importFixture(app.recordings.root, "http", data.toByteArray().pluginData())
        session = ref.str("sessionId")
        runBlocking {
            withContext(Dispatchers.Main) {
                app.refresh()
                app.book.select(session, WorkspaceTab.CAPTURE)
            }
        }
        return ref
    }

    @Test
    fun toolboxFollowsInstalledPluginsAndChecksReturnToTools() {
        val shortcuts = listOf("弱网模拟", "本地 Mock", "JSON 工具", "被动检查")
        tap("工具")
        tap("工具箱")
        waitFor("编解码")
        shortcuts.forEach { ui.onNodeWithText(it).assertDoesNotExist() }
        ui.onNodeWithText("插件快捷方式").assertDoesNotExist()
        ui.onNodeWithText("插件工具").assertDoesNotExist()

        // Configuration shortcuts are useful as soon as the plugin is installed, even before enabling.
        val bundled = listOf("weak-network", "local-mock", "json-tools").map { name ->
            app.assets.open("plugins/$name.axplugin").use { it.boundedBytes() }
        }
        val installed = (bundled + examplePluginBytes("passive")).map { raw ->
            inspectPlugin(raw).pkg.also { it.call("install", "Data" to raw.pluginData()) }
        }
        ui.runOnIdle { app.plugins.refresh() }
        shortcuts.forEach { waitFor(it) }
        ui.onNodeWithText("插件工具").assertDoesNotExist()
        tap("被动检查")
        waitFor("管理插件")
        ui.runOnIdle { assertEquals(WorkspaceTab.TOOLS, app.tab) }
        ui.onNodeWithContentDescription("返回").performClick()
        ui.onNodeWithText("工具箱").assertIsSelected()

        installed.forEach { it.call("remove") }
        ui.runOnIdle { app.plugins.refresh() }
        shortcuts.forEach { ui.onNodeWithText(it).assertDoesNotExist() }
        ui.onNodeWithContentDescription("更多操作").performClick()
        tap("找功能")
        ui.onNodeWithText("被动检查").assertDoesNotExist()
        ui.onNodeWithContentDescription("搜索功能").performTextReplacement("弱网")
        waitFor("未找到相关功能")
    }

    @Test
    fun libraryGroupsOnlyBundledPluginsAndExplainsForwarding() {
        val bundled = listOf("business", "graphql", "json-tools", "local-mock", "weak-network")
        assertEquals(bundled.map { "$it.axplugin" }, app.assets.list("plugins").orEmpty().sorted())
        tap("工具")
        tap("插件库")
        listOf("场景模拟", "本地 Mock", "弱网模拟", "流量分析", "业务状态码", "GraphQL 助手",
            "数据处理", "JSON 工具箱").forEach { waitFor(it) }
        ui.onNodeWithText("被动安全检查").assertDoesNotExist()
        ui.onNodeWithText("Mock 响应").assertDoesNotExist()
        ui.onNodeWithText("会话报告").assertDoesNotExist()
        tap("规则")
        tap("改写")
        waitFor("修改发往服务器的请求或服务器返回的响应")
        waitFor("命中后由手机直接应答，请求不发往服务器")
    }

    @Test
    fun analysisToolsOnlyOfferSessionPluginsWhenEnabled() {
        sample()
        tap("分析此会话")
        ui.onNodeWithContentDescription("分析工具").performClick()
        waitFor("详细站点地图")
        ui.onNodeWithText("插件工具").assertDoesNotExist()
        val report = install(examplePluginBytes("session-report"))
        waitFor("插件工具")
        report.pkg.call("disable")
        ui.runOnIdle { app.plugins.refresh() }
        ui.onNodeWithText("插件工具").assertDoesNotExist()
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
        waitFor("还没有插件", true)
        assertTrue(app.plugins.items.isEmpty())
    }

    @Test
    fun networkProfileRequiresScopeAndApprovalAndExpiresWithCapture() {
        val original = app.setup
        val target = "dev.netlab"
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
            tap("抓包")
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
                app.capture.shutdown()
                assertFalse(app.plugins.items.single().enabled)
                assertEquals("api.example.test", app.plugins.items.single().scope.str("host"))
            }
        } finally {
            ui.runOnIdle {
                if (app.debug) app.capture.shutdown()
                app.configure(original)
            }
        }
    }

    @Test
    fun localProviderPrefillsOnlyAuthorizedFieldsAndFiltersModes() {
        sample("Set-Cookie: private=ignore-this\r\nX-Debug: do-not-copy\r\n")
        ui.runOnIdle { app.book.followCapture() }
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
        val plugin = install(examplePluginBytes("passive"))
        val imported = sample()
        ui.runOnIdle {
            assertFalse(app.viewedRows.single().has("Scan"))
            assertTrue(app.viewedRows.single().str("Path").contains("hidden"))
        }
        runBlocking { withContext(Dispatchers.Main) { app.recheck(session) } }
        ui.waitUntil(6000) { app.viewedRows.singleOrNull()?.str("Scan") == "done" }
        val x = Bridge.invoke("detail", "ID" to imported.str("recordId"))
        assertTrue(x.getJSONArray("Findings").objects().any { it.str("id") == "querySecret" })
        assertFalse(x.getJSONArray("Findings").toString().contains("hidden"))
        assertTrue(x.getJSONObject("Request").str("URL").contains("hidden"))
        plugin.pkg.call("remove")
        ui.runOnIdle { app.plugins.refresh() }
        tap("被动检查")
        waitFor("有发现的请求")
        ui.onNodeWithText("选择检查插件").assertDoesNotExist()
        waitFor("查询参数含疑似凭据")
        tap("查询参数含疑似凭据")
        waitFor("POST  /graphql")
        ui.onAllNodesWithText("hidden", substring = true).assertCountEquals(0)
    }

    @Test
    fun businessTagsFollowTheSwitchOnExistingShopRecords() {
        shop()
        ui.onNodeWithText("业务异常 1001").assertDoesNotExist()

        val business = install("business")
        waitFor("业务成功")
        waitFor("业务异常 1001")
        ui.runOnIdle {
            assertEquals(200, app.viewedRows.single { it.str("Path") == "/v2/cart/preview" }.clientCode())
            assertEquals(503, app.viewedRows.single { it.isFailure() }.clientCode())
        }
        tap("/v2/cart/preview")
        tap("插件分析")
        waitFor("每人限购 1 件")
        waitFor("1001")
        ui.onNodeWithContentDescription("返回").performClick()
        ui.onNodeWithContentDescription("返回").performClick()
        waitFor("业务异常 1001")

        business.pkg.call("disable")
        ui.runOnIdle { app.plugins.refresh() }
        ui.onNodeWithText("业务异常 1001").assertDoesNotExist()
        ui.onNodeWithText("业务成功").assertDoesNotExist()
        tap("/v2/cart/preview")
        waitFor("请求详情")
        ui.onNodeWithText("插件分析").assertDoesNotExist()
    }

    @Test
    fun practiceUsesEnabledTagsInspectorsAndReportsWithoutChangingPersonalResults() {
        val business = install("business")
        val report = install(examplePluginBytes("session-report"))
        val before = app.plugins.tagIndex
        val log = business.pkg.call("events").toString()
        tap("分析")
        tap("练习")
        waitFor("商城练习")
        ui.onNodeWithContentDescription("切换练习记录").performClick()
        tap("商城库存与重试")
        waitFor("2 个站点 · 3 个接口 · 6 条记录")
        val id = app.viewedSession
        val cart = app.viewedRows.single { it.str("Path") == "/v2/cart/preview" }
        ui.onNodeWithContentDescription("分析工具").performClick()
        waitFor("业务异常 1001")
        val results = runBlocking(Dispatchers.Main) { TextQuery("业务异常 1001", "tags").search(app) }
        assertEquals(setOf(cart.str("ID")), results.ids)
        assertTrue(business.actions.single { it.kind == "inspectors" }.run(id, cart.str("ID")).toString().contains("每人限购"))
        assertTrue(report.actions.single { it.kind == "analyzers" }.run(id).toString().contains("HTTP"))
        assertEquals(log, business.pkg.call("events").toString())
        tap("业务异常 1001")
        waitFor("练习记录")
        ui.runOnIdle { assertEquals(listOf(cart), app.filteredRows) }
        ui.onNodeWithContentDescription("返回").performClick()
        waitFor("题目")
        ui.onNodeWithContentDescription("退出练习").performClick()
        waitFor("练习")
        ui.runOnIdle {
            assertSame(before, app.plugins.tagIndex)
            assertTrue(before.results.isEmpty())
        }
    }

    private fun shop() {
        session = app.importShopFixture()
        runBlocking(Dispatchers.Main) {
            app.refresh()
            app.imported(session)
        }
        waitFor("分析此会话")
    }

    @Test
    fun tagSearchFiltersAndStatisticsUseTheSameRecords() {
        val business = install("business")
        shop()
        tap("业务异常 1001")
        waitFor("标签 · 业务异常 1001")
        assertEquals("/v2/cart/preview", app.filteredRows.single().str("Path"))
        tap("重置")
        ui.onNodeWithContentDescription("筛选记录").performClick()
        tap("插件标签")
        tap("业务成功")
        tap("业务异常 1001")
        tap("应用 2 个标签")
        tap("查看 4 条匹配记录")
        assertEquals(4, app.filteredRows.size)
        val preset = FilterPreset("业务", 0, app.filter)
        assertEquals(preset, FilterPreset.from(Json(presetData(listOf(preset)).getJSONObject(0).toString())))
        tap("重置")
        val quick = ui.onNodeWithContentDescription("搜索当前会话记录")
        quick.performTextReplacement("业务异常")
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        ui.waitUntil(8000) { app.filteredRows.size == 1 }
        assertEquals("/v2/cart/preview", app.filteredRows.single().str("Path"))
        quick.performTextClearance()
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        tap("分析此会话")
        ui.onNodeWithContentDescription("分析工具").performClick()
        waitFor("4 / 6 条")
        tap("标签统计")
        waitFor("无插件标签")
        waitFor("50%")
        tap("业务成功")
        waitFor("标签 · 业务成功")
        assertEquals(3, app.filteredRows.size)
        tap("重置")
        ui.onNodeWithContentDescription("全文搜索").performClick()
        tap("插件标签")
        ui.waitUntil(8000) {
            ui.onAllNodesWithContentDescription("输入要查找的内容").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        ui.onNodeWithContentDescription("输入要查找的内容").performTextReplacement("业务异常 [0-9]+")
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        ui.onNodeWithContentDescription("正则表达式").performClick()
        tap("搜索并筛选")
        waitFor("搜索「业务异常 [0-9]+」")
        assertEquals("tags", app.filter.text!!.hits.values.single().field)
        assertEquals("/v2/cart/preview", app.filteredRows.single().str("Path"))
        business.pkg.call("disable")
        ui.runOnIdle { app.plugins.refresh() }
        waitFor("插件已变更，请重新搜索")
        assertTrue(app.filteredRows.isEmpty())
        assertTrue(app.plugins.tagIndex.results.isEmpty())
        tap("重置")
        assertEquals(6, app.filteredRows.size)
    }

    private fun installPostTags(script: String): AppPlugin {
        val archive = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(archive).use { zip ->
            fun entry(path: String, value: String) {
                zip.putNextEntry(java.util.zip.ZipEntry(path))
                zip.write(value.toByteArray())
                zip.closeEntry()
            }
            entry("manifest.json", """{"id":"test.extra.tags","name":"自定义标签","version":"1.0.0","apiVersion":1,
                "scope":{"method":"POST"},"contributes":{"annotations":[{"id":"a"},{"id":"b"}]}}""")
            entry("main.js", script)
        }
        return install(archive.toByteArray())
    }

    @Test
    fun failedTagsAreNotCountedAsUntaggedOrNegativeMatches() {
        installPostTags("""
            axiom.registerAnnotation("a", () => { throw new Error("bad response") })
            axiom.registerAnnotation("b", () => null)
        """)
        shop()
        runBlocking(Dispatchers.Main) {
            val result = TextQuery("业务成功", "tags", negative = true).search(app)
            val index = app.plugins.tagIndex.results
            val stats = TagStats(app.viewedRows, index)
            assertEquals(stats, app.tagStats(app.viewedRows, index))
            for (source in CoreReader.Source.archived) {
                val reader = app.recordings.core
                val version = reader.records(session, source).version
                val q = CoreReader.ExtensionRequest(session, source, version)
                val report = reader.tags(q, TagFilter(tagged = false), result.query).report!!
                assertEquals(1, report.failed.count)
                assertEquals(result.ids, report.selected.refs.map { it.recordId }.toSet())
            }
            assertEquals(1, stats.failed)
            assertEquals(5, stats.untagged)
            assertEquals(1, result.tagFailures)
            assertEquals(5, result.ids.size)
            val cart = app.viewedRows.single { it.str("Method") == "POST" }
            assertFalse(cart.str("ID") in result.ids)
            assertFalse(TagFilter(tagged = false).matches(index[cart]))
        }
    }

    @Test
    fun customTagsKeepTheirSourceAndCountEachRecordOnce() {
        val business = install("business")
        val custom = installPostTags("""
            axiom.registerAnnotation("a", () => ({text:"业务成功", color:"blue"}))
            axiom.registerAnnotation("b", () => ({text:"业务成功", color:"green"}))
        """)
        shop()
        runBlocking(Dispatchers.Main) {
            val index = app.plugins.tagIndex
            index.scan(app.viewedRows)
            val stats = TagStats(app.viewedRows, index.results)
            assertEquals(4, stats.tagged)
            assertEquals(2, stats.untagged)
            assertEquals(listOf(3, 1, 1), stats.counts.map { it.count })
            assertEquals(stats, app.tagStats(app.viewedRows, index.results))
            fun matches(plugin: AppPlugin): List<Json> {
                val key = TagKey(plugin.pkg.id, "业务成功")
                return app.viewedRows.filter { TagFilter(setOf(key)).matches(index.results[it]) }
            }
            assertEquals(3, matches(business).size)
            val cart = matches(custom).single()
            assertEquals("/v2/cart/preview", cart.str("Path"))
            assertEquals(2, app.viewedRows.count { TagFilter(tagged = false).matches(index.results[it]) })
            val query = TextQuery("自定义标签", "tags")
            val preset = FilterPreset("来源", 0, RecordFilter(), query)
            assertEquals(setOf(cart.str("ID")), preset.applyTo(app).text!!.ids)
            assertEquals(5, query.copy(negative = true).search(app).ids.size)
            app.annotate(cart, "red", "备注")
            index.scan(app.viewedRows)
            assertFalse(cart in index.results)
            assertEquals("备注", matches(custom).single().str("Comment"))
        }
    }

    private fun taggedRecording(count: Int) {
        session = fixtureId()
        val rows = org.json.JSONArray()
        repeat(count) { i ->
            val body = if (i == 0) """{"code":789}""" else """{"code":0}"""
            rows.put(json("Session" to session, "ID" to i.toString(16).padStart(6, '0') + session.takeLast(18), "At" to 100000L + i,
                "Path" to "/item/$i", "Host" to "shop.example.test", "Protocol" to "HTTP/1.1",
                "Method" to "GET", "Code" to 200, "State" to "已完成",
                "Request" to json("Method" to "GET", "URL" to "https://shop.example.test/item/$i"),
                "Response" to json("Body" to body.toByteArray().pluginData(), "Code" to 200)))
        }
        app.openFixture(json("Version" to 1, "Rows" to rows), persist = true)
    }

    @Test
    fun archivedTagsAreVisibleAndFilterableAcrossTheFullSession() {
        install("business")
        taggedRecording(620)
        runBlocking(Dispatchers.Main) {
            app.refresh()
            app.reloadFiles()
            app.imported(session)
            app.filter = RecordFilter(order = RowOrder.OLDEST)
        }
        waitFor("/item/0")
        waitFor("业务异常 789")
        ui.onNodeWithContentDescription("筛选记录").performClick()
        tap("插件标签")
        waitFor("共 620 条记录")
        waitFor("619 条")
        tap("业务异常 789")
        tap("应用 1 个标签")
        tap("查看 1 条匹配记录")
        waitFor("/item/0")
        assertEquals(500, app.viewedRows.size)
        assertEquals(1, app.currentWindow!!.page!!.count)
        ui.runOnIdle { app.filter = RecordFilter(query = "业务异常") }
        ui.waitUntil(8000) { app.currentWindow?.let { it.query.filter.query == "业务异常" && it.page?.count == 1 } == true }
        waitFor("/item/0")
    }

    @Test
    fun tagScanIncludesOffscreenRowsBeyondTheOldCacheSize() {
        val business = install("business")
        taggedRecording(500)
        // The scan must use the reloaded history.
        Bridge.invoke("delete", "Session" to session)
        Bridge.invoke("recordOpen", "Path" to app.recordings.root, "Session" to session)
        runBlocking(Dispatchers.Main) {
            app.refresh()
            app.imported(session)
            app.filter = RecordFilter(query = "业务异常")
        }
        waitFor("业务异常 789")
        ui.runOnIdle {
            assertEquals("/item/0", app.filteredRows.single().str("Path"))
            val results = app.plugins.tagIndex.results
            val stats = TagStats(app.viewedRows, results)
            assertEquals(500, stats.tagged)
            assertEquals(listOf(499, 1), stats.counts.map { it.count })
            val key = TagKey(business.pkg.id, "业务成功")
            app.filter = RecordFilter(tags = TagFilter(setOf(key)))
            assertEquals(499, app.filteredRows.size)
        }
        runBlocking(Dispatchers.Main) {
            val original = app.plugins.tagIndex
            for (n in listOf(1, 80, 500)) {
                var calls = 0
                val index = PluginTagIndex(app, original.actions, original.version) { token, args ->
                    calls++
                    Bridge.invoke("snapshot_tags", "Token" to token, "Read" to args)
                }
                val subset = app.viewedRows.take(n)
                index.scan(subset)
                index.scan(subset)
                assertEquals(n, index.results.size)
                assertEquals(1, calls)
            }
        }
    }

    @Test
    fun twoAnnotationsIndependentPanelsAndReport() {
        val business = install("business")
        install("graphql")
        val report = install(examplePluginBytes("session-report"))
        val ref = sample()
        waitFor("业务异常 420")
        waitFor("GraphQL 错误")
        val before = Bridge.invoke("detail", "ID" to ref.str("recordId")).toString()
        ui.runOnIdle { app.selected = ref.str("recordId") }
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
        assertEquals(before, Bridge.invoke("detail", "ID" to ref.str("recordId")).toString())
        assertFalse(business.pkg.call("events").toString().contains("sold out"))
        ui.runOnIdle { app.selected = "" }
        tap("分析此会话")
        ui.onNodeWithContentDescription("分析工具").performClick()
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
        install(examplePluginBytes("mock"))
        tap("工具")
        tap("工具箱")
        tap("插件工具")
        tap("提取 JSON 字段")
        tap("运行")
        waitFor("items.0.name")
        waitFor("Lime", true)
        ui.onNodeWithContentDescription("返回").performClick()
        ui.onNodeWithContentDescription("返回").performClick()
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
        val sourcePlan = JSONArray().put(source.copy().put("refresh", true))
        val cached = verifiedCatalogs(sourcePlan, emptyList()) { _, _ -> envelope }
        assertEquals(verified.toString(), cached.single().toString())
        val storage = app.getSharedPreferences("catalogFixture", 0)
        try {
            val values = mapOf("sources" to JSONArray(cached).toString(), "sourcesRevision" to "ab".repeat(12))
            assertTrue(writeDocument(storage, values))
            val decoded = storage.readWorkspace(extra = json("sources" to storage.getString("sources", null)))
            val saved = decoded.getJSONObject("Domains").getJSONObject("sources").getJSONObject("config")
            assertFalse(saved.has("catalog"))
            assertFalse(saved.toString().contains("sha256"))
            val restored = verifiedCatalogs(saved.getJSONArray("sources"), decoded.getJSONArray("Catalogs").objects()) { _, _ ->
                error("读取缓存不应联网")
            }.single()
            assertEquals(verified.str("digest"), restored.str("digest"))
            val future = restored.copy().apply { getJSONObject("catalog").put("revision", 2) }
            assertTrue(runCatching { verifiedCatalogs(sourcePlan, listOf(future)) { _, _ -> envelope } }.isFailure)
            val decisions = Bridge.invoke("plugin", "Action" to "catalogUpdates", "Read" to restored.getJSONObject("catalog"))
            assertEquals("download", decisions.getJSONObject("Updates").getJSONObject("test.signed").str("action"))
        } finally {
            storage.edit().clear().commit()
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
        val mock = install(examplePluginBytes("mock"))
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
        ui.onNodeWithContentDescription("返回").performClick()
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
        tap("规则")
        tap("改写")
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
