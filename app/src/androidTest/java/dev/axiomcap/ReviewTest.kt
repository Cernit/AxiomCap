package dev.axiomcap

import android.util.Base64
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import kotlinx.coroutines.*
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReviewTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as CapApp
    private val session = fixtureId()
    private val now = System.currentTimeMillis()
    private lateinit var previousScope: TargetScope
    private lateinit var previousPresets: List<FilterPreset>
    private val pathA = "/v1/orders/1?page=1"
    private val pathB = "/v1/orders/2?page=2"
    private val pathC = "/v10/avatar.png?cache=1"

    private fun sync(job: suspend () -> Unit) = runBlocking {
        withContext(Dispatchers.Main) { job() }
    }

    private fun waitText(value: String, substring: Boolean = false) {
        try {
            ui.waitUntil(8000) {
                // A sheet can detach before the destination has a Compose root.
                // Keep waiting for the requested node within the same deadline.
                ui.onAllNodesWithText(value, substring = substring)
                    .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
        } catch (timeout: ComposeTimeoutException) {
            val labels = ui.onAllNodes(hasText("", substring = true))
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .flatMap { it.config.getOrElse(SemanticsProperties.Text) { emptyList() } }
                .joinToString(" | ") { it.text.take(70) }
            throw AssertionError("Missing '$value'. Visible labels were $labels", timeout)
        }
    }

    private fun tap(value: String) {
        waitText(value)
        ui.onNodeWithText(value).performClick()
    }

    private fun message(value: String) = json(
        "Body" to Base64.encodeToString(value.toByteArray(), Base64.NO_WRAP),
        "Size" to value.toByteArray().size,
        "Headers" to json("Content-Type" to JSONArray().put("application/json")),
    )

    private fun record(i: Int, path: String, host: String = "https://api.example.test", code: Int = 200) = json(
        "Session" to session, "ID" to "$session-$i", "Source" to "本地 VPN",
        "At" to now + 100 * i, "Duration" to 40 * i, "UpstreamMs" to 25 * i,
        "Host" to host.substringAfter("://").substringBefore(':'), "State" to "已完成",
        "Path" to path, "Method" to "GET", "Protocol" to "HTTP/1.1", "Code" to code,
        "CanReplay" to true, "Request" to message("").put("URL", host + path).put("Method", "GET"),
        "Response" to message("""{"value":$i}""").put("Code", code), "Size" to 11,
    )

    private fun seed(vararg extra: Json) {
        val rows = listOf(record(1, pathA), record(2, pathB, code = 503), record(3, pathC)) + extra
        app.openFixture(json("Version" to 1, "Rows" to JSONArray(rows)))
        sync {
            app.refresh()
            app.filterSession = session
            app.filter = RecordFilter()
            app.category = 0
            app.tab = WorkspaceTab.CAPTURE
            app.selected = ""
        }
        waitText(pathC)
    }

    @Before fun setup() {
        ui.runOnIdle {
            previousScope = app.analysisSettings.scope
            previousPresets = app.analysisSettings.presets
            app.analysisSettings.setTarget(TargetScope())
            app.analysisSettings.savePresets(emptyList())
        }
    }

    @After fun clean() {
        ui.runOnIdle {
            app.selected = ""
            app.filterSession = ""
            app.tab = WorkspaceTab.CAPTURE
            app.analysisSettings.setTarget(previousScope)
            app.analysisSettings.savePresets(previousPresets)
            app.remove(session)
        }
        ui.waitUntil(5000) { app.rows.none { it.str("Session") == session } }
    }

    @Test fun scopeMatchesAuthorityAndEscapedSegmentsOnly() {
        fun row(origin: String, path: String) = json("Origin" to origin, "Path" to path)
        val target = TargetScope(listOf(
            ScopeRule("https://Example.test/v1", subdomains = true),
            ScopeRule("api.example.test/v1/orders", excluded = true),
            ScopeRule("example.test/v1/new", excluded = true, enabled = false),
            ScopeRule("http://[::1]:8080/orders", exact = true),
        )).matcher()
        assertTrue(target(row("https://example.test:443", "/v1/new")))
        assertTrue(target(row("https://a.api.example.test", pathA)))
        assertTrue(target(row("https://api.example.test", "/v1?key=x")))
        assertTrue(target(row("http://[0:0:0:0:0:0:0:1]:8080", "/orders?a=1")))
        assertFalse(target(row("http://[::1]:8080", "/orders/")))
        assertFalse(target(row("https://api.example.test", pathA)))
        assertFalse(target(row("https://example.test", pathC)))
        assertFalse(target(row("https://example.test", "/v1%2Fnew")))
        for (origin in listOf("", "https://badexample.test", "https://example.test.bad",
            "http://example.test", "https://example.test:8080")) {
            assertFalse(origin, target(row(origin, "/v1")))
        }
        for (bad in listOf("https://", "ftp://local", "x:0", "example.test:65536", "u:p@host",
            "https://example.test/?token=demo", "*.example.test", "example.test#x")) {
            assertThrows(Exception::class.java) { ScopeRule(bad) }
        }
        assertFalse(TargetScope().matcher()(row("https://example.test", "/")))
        val negative = TargetScope(listOf(ScopeRule("other.example.test", excluded = true))).matcher()
        assertTrue(negative(row("https://example.test", "/")))
        assertFalse(negative(row("", "/")))
        val international = ScopeRule("例子.test")
        assertTrue(international.matches(TargetAddress.parse("https://xn--fsqu00a.test"), "/"))
        val unicode = TargetScope(listOf(ScopeRule("例子.test/商品")))
        val matcher = unicode.matcher()
        assertTrue(matcher(row("https://xn--fsqu00a.test", "/%E5%95%86%E5%93%81/1")))
        assertFalse(matcher(row("https://xn--fsqu00a.test", "/%E5%95%86%E5%93%81%2F1")))
    }

    @Test fun scopePresetsDirectoryAndPausePreserveSource() {
        seed()
        tap("分析此会话")
        ui.onNodeWithContentDescription("分析工具").performClick()
        tap("详细站点地图")
        tap("按目录")
        tap("v1/")
        tap("orders/")
        tap(pathA.substringBefore('?'))
        waitText("GET /v1/orders/1")
        ui.onNodeWithText("1 条").assertExists()
        tap("重置")
        tap(pathA)
        waitText("请求详情")
        ui.onNodeWithContentDescription("更多操作").performClick()
        tap("添加到目标范围")
        tap("仅当前路径")
        ui.onNodeWithContentDescription("主机或网址").assertTextContains("https://api.example.test/v1/orders/1")
        ui.onNodeWithContentDescription("主机或网址").performTextReplacement("https://api.example.test/v1")
        Espresso.closeSoftKeyboard()
        ui.onNodeWithContentDescription("精确路径").performClick()
        waitText("本会话匹配 2 条")
        tap("保存规则")
        ui.onNodeWithContentDescription("返回").performClick()
        tap("分析此会话")
        ui.onNodeWithContentDescription("分析工具").performClick()
        tap("目标范围")
        tap("仅看范围内记录")
        waitText("目标范围内")
        ui.onNodeWithText("2 条").assertExists()
        ui.onNodeWithText(pathC).assertDoesNotExist()
        ui.onNodeWithContentDescription("暂停筛选").performClick()
        waitText(pathC)
        ui.onNodeWithContentDescription("恢复筛选").performClick()
        ui.onNodeWithText(pathC).assertDoesNotExist()
        ui.onNodeWithContentDescription("筛选记录").performClick()
        tap("预设")
        ui.onNodeWithContentDescription("预设名称").performTextReplacement("订单")
        Espresso.closeSoftKeyboard()
        tap("保存为预设")
        tap("订单")
        tap("查看 2 条匹配记录")
        tap("重置")
        waitText(pathC)
        ui.onNodeWithContentDescription("筛选记录").performClick()
        tap("预设")
        tap("订单")
        tap("查看 2 条匹配记录")
        waitText("目标范围内")
        ui.onNodeWithText("2 条").assertExists()
        val restored = app.workspace.readStored().getJSONObject("Domains").getJSONObject("analysis").getJSONObject("config")
        assertTrue(FilterPreset.from(restored.getJSONArray("presets").objects().single()).criteria.inScope)
        assertEquals("https://api.example.test/v1", ScopeRule.from(restored.getJSONArray("scope").objects().single()).address)
        assertEquals(3, app.viewedRows.size)
        assertFalse(app.config("debug").toString().contains("/v1/orders/1"))
    }

    @Test fun negativeSearchAndFilterPresetsRetainOnlyCriteria() {
        seed()
        val q = TextQuery("value.:1", "responseBody", regex = true, negative = true)
        val result = q.search(session)
        assertEquals(2, result.ids.size)
        assertTrue(result.hits.isEmpty())
        assertEquals(1, result.retained(setOf("$session-2")).ids.size)
        val base = RecordFilter(withParameters = true, withResponse = true, minBytes = 10, minMillis = 35,
            hideStatic = true, protocols = setOf("HTTP"), methods = setOf("GET"), order = RowOrder.OLDEST)
        val preset = FilterPreset("状态", 1, base, q)
        val raw = presetData(listOf(preset)).getJSONObject(0).toString()
        assertFalse(raw.contains(session))
        assertEquals(preset, FilterPreset.from(Json(raw)))
        val applied = runBlocking(Dispatchers.Main) { preset.applyTo(app) }
        assertEquals(pathB, applied.select(app.viewedRows, 1).single().str("Path"))
        ui.onNodeWithContentDescription("全文搜索").performClick()
        tap("响应正文")
        ui.onNodeWithContentDescription("输入要查找的内容").performTextReplacement("value\":1")
        Espresso.closeSoftKeyboard()
        ui.onNodeWithContentDescription("排除匹配记录").performClick()
        tap("搜索并筛选")
        waitText("排除「value\":1」")
        ui.onNodeWithText(pathA).assertDoesNotExist()
        ui.onNodeWithText(pathC).assertExists()
    }

    @Test fun websocketCloseSearchOpensCodeAndKeepsRawControlBytes() {
        val raw = byteArrayOf(3, 0xe8.toByte()) + "done".toByteArray()
        val frame = json("At" to now, "Kind" to "Close", "Outgoing" to true,
            "Body" to Base64.encodeToString(raw, Base64.NO_WRAP), "Size" to raw.size)
        seed(record(4, "/closed", code = 101).put("Application", "WebSocket")
            .put("MessageCount", 1).put("Messages", JSONArray().put(frame)))
        tap("分析此会话")
        ui.onNodeWithContentDescription("分析工具").performClick()
        tap("消息历史")
        waitText("1 条消息")
        ui.waitUntil(8000) {
            ui.onAllNodesWithContentDescription("搜索消息正文或主题")
                .fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
        ui.onNodeWithContentDescription("搜索消息正文或主题").performTextReplacement("1000")
        Espresso.closeSoftKeyboard()
        tap("1000 · \"done\"")
        waitText("关闭状态")
        ui.onNodeWithText("1000 · \"done\"").assertExists()
        tap("发送消息到编解码")
        waitText("编解码")
        waitText("03 e8 64 6f 6e 65", true)
        tap("编码")
        tap("十六进制")
        waitText("03e8646f6e65")
    }

    @Test fun messagesNavigateByOriginalSequenceAcrossConnections() {
        fun frame(at: Int, text: String, out: Boolean, kind: String = "文本") =
            message(text).put("Kind", kind).put("At", now + at).put("Outgoing", out)
        val ws = record(4, "/ws", code = 101).put("Application", "WebSocket")
            .put("MessageCount", 12).put("Messages", JSONArray()
                .put(frame(1, "first echo", true)).put(frame(3, "latest echo", false)))
        val mqtt = json(
            "Session" to session, "ID" to "$session-mqtt", "Protocol" to "MQTT/5.0", "Source" to "本地 VPN",
            "Host" to "broker.example.test", "MessageCount" to 1, "At" to now,
            "Messages" to JSONArray().put(frame(2, "second echo", false, "PUBLISH").put("Topic", "demo/topic")),
        )
        seed(ws, mqtt)
        tap("分析此会话")
        ui.onNodeWithContentDescription("分析工具").performClick()
        tap("消息历史")
        waitText("3 条消息")
        ui.onNodeWithContentDescription("筛选消息").performClick()
        tap("MQTT")
        ui.onNode(hasText("PUBLISH") and hasAnyAncestor(isDialog())).assertExists()
        ui.onNode(hasText("文本") and hasAnyAncestor(isDialog())).assertDoesNotExist()
        tap("应用筛选")
        waitText("1 条消息")
        waitText("1 条连接")
        ui.onNodeWithText("latest echo").assertDoesNotExist()
        tap("重置")
        waitText("3 条消息")
        tap("接收")
        waitText("2 条消息")
        ui.onNodeWithText("first echo").assertDoesNotExist()
        ui.onNodeWithContentDescription("搜索消息正文或主题").performTextReplacement("topic")
        Espresso.closeSoftKeyboard()
        waitText("1 条消息")
        ui.onNodeWithText("second echo").assertExists()
        ui.onNodeWithContentDescription("搜索消息正文或主题").performTextReplacement("")
        Espresso.closeSoftKeyboard()
        waitText("2 条消息")
        tap("latest echo")
        waitText("请求详情")
        waitText("发送消息到编解码")
        ui.runOnIdle {
            assertEquals(12, app.preview.messageIndex)
            assertEquals(listOf(PreviewRef("$session-4", 12), PreviewRef("$session-mqtt", 1)), app.previewOrder)
        }
        ui.onNodeWithText("#11  文本").assertDoesNotExist()
        tap("全部消息")
        waitText("#11  文本")
        tap("仅当前消息")
        ui.onNodeWithContentDescription("下一条消息").assertIsEnabled().performClick()
        ui.runOnIdle { assertEquals(PreviewRef("$session-mqtt", 1), app.preview) }
        waitText("连接详情")
        waitText("second echo")
        ui.runOnIdle { assertEquals(1, app.preview.messageIndex) }
        ui.onNodeWithContentDescription("全屏查看消息").assertIsDisplayed().performClick()
        waitText("消息 #1")
        waitText("second echo")
        Espresso.pressBack()
        waitText("连接详情")
        ui.onNodeWithText("发送消息到编解码").assertIsDisplayed().performClick()
        waitText("编解码")
        Espresso.pressBack()
        ui.onNodeWithContentDescription("上一条消息").performClick()
        waitText("latest echo")
        ui.onNodeWithContentDescription("返回").performClick()
        waitText("2 条消息")
        ui.runOnIdle { assertTrue(app.previewOrder.isEmpty()) }
    }

    @Test fun timelinePercentilesExcludeWaitAndMissingMeasurements() {
        seed(record(4, "/pending").put("State", "传输中"),
            record(5, "/offline").put("Source", "离线明文"),
            record(6, "/slow").put("WaitMs", 1700L),
            record(7, "/blocked", code = 0).put("DeliveredCode", 403).put("State", "已阻断"))
        val timeline = RequestTimeline(app.viewedRows)
        assertEquals(4, timeline.latency.count)
        assertEquals(80L, timeline.latency.percentile(50))
        assertEquals(240L, timeline.latency.percentile(95))
        assertEquals(2440L, timeline.span)
        val analysis = app.analysis(app.viewedRows)
        assertEquals(legacyAnalysis(app.viewedRows, true), analysis.summary(waterfall = true))
        assertEquals(legacyAnalysis(app.viewedRows, false), analysis.summary())
        assertEquals(legacyDiagnosis(app.viewedRows), analysis.diagnosis())
        assertEquals(1, timeline.failures)
        tap("分析此会话")
        ui.onNodeWithContentDescription("分析工具").performClick()
        tap("请求时间线")
        waitText("4 条计入分位数")
        tap("耗时排行")
        tap("/slow")
        waitText("请求详情")
        ui.onNodeWithContentDescription("下一条记录").performClick()
        ui.runOnIdle { assertEquals("$session-3", app.selected) }
        ui.onNodeWithContentDescription("返回").performClick()
        tap("按接口")
        tap("/slow")
        waitText("GET /slow")
        ui.onNodeWithText("1 条").assertExists()
        ui.onNodeWithText(pathA).assertDoesNotExist()
    }

    @Test fun inspectNestedJsonKeepsDuplicateKeysAndExactNumbers() {
        val payload = """{"items":[{"id":9007199254740993,"id":9007199254740994}],"a.b":"line\nbreak","a":{"b":"eyJhIjoxfQ%3D%3D"},"other":[{},[],null,false]}"""
        val fields = jsonFields(payload)!!
        assertEquals("9007199254740993", fields["items[0].id"])
        assertEquals("9007199254740994", fields["items[0].id#2"])
        assertEquals("\"line\\nbreak\"", fields["[\"a.b\"]"])
        assertEquals("{}", fields["other[0]"])
        assertEquals("[]", fields["other[1]"])
        assertEquals("null", fields["other[2]"])
        assertEquals("false", fields["other[3]"])
        assertNull(jsonLeaves("[".repeat(65) + "0" + "]".repeat(65)))
        assertNull(jsonLeaves((0..JSON_FIELD_LIMIT).joinToString(",", "[", "]")))
        assertTrue(message(payload).put("Partial", true).inspectJson()!!.fields.isEmpty())
        val packed = transformBytes("gzip.encode", payload.toByteArray())
        val response = message(payload).put("Body", Base64.encodeToString(packed, Base64.NO_WRAP))
            .put("Code", 200).put("Size", packed.size)
        response.getJSONObject("Headers").put("Content-Encoding", JSONArray().put("gzip"))
        val original = record(4, "/nested").put("Response", response)
        original.put("Request", message("""{"order":{"qty":42}}""").put("Method", "POST")
            .put("URL", "https://api.example.test/nested")).put("Method", "POST")
        seed(original)
        tap("/nested")
        tap("响应")
        ui.onNodeWithText("检查 JSON 字段").performScrollTo().performClick()
        waitText("items[0].id#2")
        ui.onNodeWithText("9007199254740994").assertExists()
        tap("items[0].id#2")
        waitText("JSON 字段")
        ui.onNodeWithContentDescription("复制字段路径").assertExists()
        ui.onNodeWithContentDescription("复制字段值").assertExists()
        Espresso.pressBack()
        tap("请求 JSON")
        waitText("order.qty")
        tap("响应 JSON")
        ui.onNodeWithContentDescription("搜索字段路径或值").performTextReplacement("eyJ")
        Espresso.closeSoftKeyboard()
        ui.onNodeWithText("items[0].id#2").assertDoesNotExist()
        ui.onNodeWithContentDescription("转换字段 a.b").performClick()
        waitText("编解码")
        tap("智能解码")
        waitText("""{"a":1}""")
        waitText("URL 解码  →  Base64 解码")
        tap("撤销")
        waitText("eyJhIjoxfQ==")
        tap("Base64")
        waitText("""{"a":1}""")
        Espresso.pressBack()
        waitText("a.b")
        ui.onNodeWithContentDescription("搜索字段路径或值").assertTextContains("eyJ")
    }

    @Test fun replayHistoryFollowsAncestryAcrossEvictionsWithoutMixingSessions() {
        fun row(id: String, parent: String = "", scope: String = session) =
            json("ID" to id, "Session" to scope, "Parent" to parent, "Path" to pathA)
        val source = row("original")
        val child = row("first", "original")
        val grandchild = row("second", "first")
        val sibling = row("third", "original")
        val rows = listOf(
            sibling, row("other", "original", "another-session"), grandchild,
            row("unrelated"), row("same-url", "unrelated"), child, source,
        )
        val expected = listOf(sibling, grandchild, child)
        assertEquals(expected, replayFamily(rows, source))
        assertEquals(expected, replayFamily(rows, grandchild))
        assertEquals(expected, replayFamily(rows - source, grandchild))
        assertEquals(listOf(grandchild), replayFamily(rows - child, grandchild))
        val cycle = listOf(row("loop1", "loop2"), row("loop2", "loop1"))
        assertEquals(cycle, replayFamily(cycle + rows, cycle.first()))
    }

    @Test fun namedDraftLimitsKeepPreviousContentAndProtectOtherSources() {
        seed()
        val first = record(1, pathA)
        val other = record(2, pathB)
        val edit = first.getJSONObject("Request")
        ui.runOnIdle {
            assertNotNull(app.storeDraft(first, edit, "a", "  "))
            assertNull(app.storeDraft(first, edit, "a", " 首页 ", " 订单 ", " 保留 "))
            val saved = app.replayDrafts.getValue("a")
            assertTrue(saved.matches(first))
            assertFalse(saved.matches(first.copy().put("Session", "restored-session")))
            assertEquals("订单", saved.group)
            assertEquals("保留", saved.note)
            assertNotNull(app.storeDraft(first, edit, "b", "首页", "订单"))
            assertNotNull(app.storeDraft(other, other.getJSONObject("Request"), "a"))
            assertNull(app.storeDraft(first, edit, "b", "首页", "另一组"))
            assertNull(app.storeDraft(other, other.getJSONObject("Request"), "c", "首页", "订单"))
            assertNotNull(app.storeDraft(first, edit, "b", "首页", "订单"))
            assertEquals("另一组", app.replayDrafts.getValue("b").group)
            repeat(9) { i -> assertNull(app.storeDraft(first, edit, "extra-$i", "分页 $i")) }
            assertNotNull(app.storeDraft(first, edit, "overflow", "超出"))
            assertNotNull(app.storeDraft(first, json("Body" to "x".repeat(2 * 1024 * 1024)), "a"))
            assertSame(saved, app.replayDrafts.getValue("a"))
            assertEquals(12, app.replayDrafts.size)
            assertNull(app.storeDraft(first, edit, "a", "第一页", "订单"))
            assertEquals(saved.createdAt, app.replayDrafts.getValue("a").createdAt)
        }
        sync {
            Bridge.invoke("delete", "Session" to session)
            app.refresh()
            assertTrue(app.replayDrafts.isEmpty())
            assertNotNull(app.storeDraft(first, edit, "a", "过期"))
        }
    }

    @Test fun namedReplayTabsAndHistoryCompareOnlyConfirmedRequests() {
        LocalOrigin().use { origin ->
            val base = "http://127.0.0.1:${origin.port}"
            val path = "/versions?page=1"
            val original = record(4, path, base)
            seed(original)
            tap(path)
            tap("独立重放")
            fun page(number: String) {
                ui.onNodeWithContentDescription("参数值").performTextReplacement(number)
                Espresso.closeSoftKeyboard()
            }
            fun duplicate(name: String) {
                tap("另存为")
                waitText("另存为命名副本")
                ui.onNodeWithContentDescription("副本名称").performTextReplacement(name)
                ui.onNodeWithContentDescription("分组名称").performTextReplacement("列表")
                ui.onNodeWithContentDescription("副本备注").performTextReplacement("页码测试")
                Espresso.closeSoftKeyboard()
                tap("创建副本")
                waitText("列表 / $name")
            }
            page("2")
            duplicate("第二页")
            page("3")
            duplicate("第三页")
            page("4")
            tap("列表 / 第二页")
            ui.onNodeWithContentDescription("参数值").assertTextContains("2")
            tap("列表 / 第三页")
            ui.onNodeWithContentDescription("参数值").assertTextContains("4")
            page("3")
            tap("存为草稿")
            tap("列表 / 第二页")
            tap("确认发送")
            tap("取消")
            assertTrue(origin.requests.isEmpty())
            tap("确认发送")
            tap("发送新请求")
            waitText("重放对比")
            ui.waitUntil(5000) { origin.requests.size == 1 && app.rows.any { it.str("Parent") == original.str("ID") && it.optInt("Code") == 200 } }
            tap("查看原记录")
            tap("独立重放")
            tap("列表 / 第三页")
            ui.onNodeWithContentDescription("参数值").assertTextContains("3")
            tap("确认发送")
            tap("发送新请求")
            waitText("重放对比")
            ui.waitUntil(5000) { app.rows.count { it.str("Parent") == original.str("ID") && it.optInt("Code") == 200 } == 2 }
            tap("再次编辑")
            ui.onNodeWithContentDescription("发送历史").performClick()
            tap("/versions?page=2")
            ui.onNodeWithContentDescription("参数值").assertTextContains("2")
            Espresso.pressBack()
            waitText("重放对比")
            ui.onNodeWithContentDescription("返回").performClick()
            Espresso.pressBack()
            tap("工具")
            tap("工具箱")
            tap("重放草稿")
            waitText("列表")
            ui.onNodeWithText("第二页").assertExists()
            ui.onNodeWithText("第三页").assertExists()
            tap("发送历史  2")
            ui.onAllNodesWithText("选作 A")[0].performClick()
            tap("与 A 对比")
            waitText("记录对比")
            waitText("items[1]")
            tap("请求")
            tap("请求参数")
            waitText("查询 · page")
            assertEquals(listOf("/versions?page=2", "/versions?page=3"), origin.requests.toList())
            ui.runOnIdle { assertEquals(2, app.replayDrafts.size) }
            sync {
                Bridge.invoke("delete", "Session" to session)
                app.refresh()
                assertTrue(app.replayDrafts.isEmpty())
            }
        }
    }

    @Test fun multiSelectionComparesAndMarksWithoutChangingHiddenRowsOrNotes() {
        seed()
        sync {
            app.annotate(app.viewedRows.single { it.str("Path") == pathA }, "red", "保留原备注")
        }
        tap("多选")
        waitText("全选结果 (3)")
        ui.onNodeWithText("对比").assertIsNotEnabled()
        tap(pathA)
        waitText("已选 1 条")
        tap(pathB)
        waitText("已选 2 条")
        tap("对比")
        waitText("记录对比")
        waitText("只看差异")
        waitText("value")
        ui.onNodeWithText("减少 40 ms").assertDoesNotExist()
        ui.onNodeWithText("增加 40 ms").assertExists()
        Espresso.pressBack()
        waitText("已选 2 条")
        tap("标记颜色")
        waitText("批量标记")
        ui.onNodeWithText("应用标记").assertIsNotEnabled()
        ui.onNodeWithContentDescription("蓝色").performClick()
        tap("应用标记")
        ui.waitUntil(5000) { app.viewedRows.count { it.str("Highlight") == "blue" } == 2 }
        assertEquals("保留原备注", app.viewedRows.single { it.str("Path") == pathA }.str("Comment"))
        assertFalse(app.viewedRows.single { it.str("Path") == pathC }.annotated())
        tap("导出")
        waitText("已选记录 · 2 条")
        waitText("2 条 HTTP 记录", true)
        tap("取消")
        tap("取消选择")
        ui.onNodeWithContentDescription("在当前列表中搜索").performTextReplacement("orders")
        Espresso.closeSoftKeyboard()
        tap("全选结果 (2)")
        waitText("已选 2 条")
        ui.activityRule.scenario.recreate()
        waitText("已选 2 条")
        tap("标记颜色")
        ui.onNodeWithContentDescription("无颜色").performClick()
        tap("应用标记")
        ui.waitUntil(5000) { app.viewedRows.none { it.str("Highlight").isNotEmpty() } }
        assertEquals("保留原备注", app.viewedRows.single { it.str("Path") == pathA }.str("Comment"))
    }

    @Test fun bundledSampleIsOptInAndUsableOffline() {
        val sessions = app.rows.map { it.str("Session") }.toSet()
        sync {
            app.filterSession = ""
            app.tab = WorkspaceTab.HISTORY
        }
        tap("导入")
        waitText("导入预览")
        ui.onNodeWithText("HAR 1.2").assertIsSelected()
        ui.onNodeWithText("shop.har").assertExists()
        assertEquals(sessions, app.rows.map { it.str("Session") }.toSet())
        ui.activityRule.scenario.recreate()
        waitText("导入预览")
        try {
            tap("导入 6 条记录")
            waitText("分析此会话")
            val records = app.viewedRows
            assertEquals(6, records.size)
            assertTrue(records.all { it.str("Source") == HAR_SOURCE && !it.optBoolean("CanReplay") })
            assertEquals(1, records.count { it.isFailure() })
            tap("分析此会话")
            ui.onNodeWithContentDescription("分析工具").performClick()
            tap("请求时间线")
            waitText("6 / 1")
            waitText("164 ms")
            waitText("910 ms")
            tap("耗时排行")
            ui.onNode(hasText("503") and hasText("910 ms") and hasClickAction()).assertIsDisplayed()
        } finally {
            sync {
                app.rows.filter { it.str("Source") == HAR_SOURCE }.map { it.str("Session") }
                    .distinct().filterNot { it in sessions }.forEach { app.remove(it) }
            }
        }
    }

    @Test fun harExportSummaryOmitsHeaderSamplesAndEchoWarnings() {
        val secret = "sample=only-for-this-test"
        val echo = record(4, "/cookies").put("Response", message("""{"cookie":"$secret"}""").put("Code", 200))
        echo.getJSONObject("Request").getJSONObject("Headers").put("Cookie", JSONArray().put(secret))
        seed(echo)
        ui.onNodeWithContentDescription("导出").performClick()
        waitText("4 条 HTTP 记录", true)
        ui.onNodeWithContentDescription("包含正文").assertIsOn()
        ui.onNodeWithText("选择保存位置").assertIsEnabled()
        ui.onNodeWithText(secret, substring = true).assertDoesNotExist()
        ui.onNodeWithText("已遮盖", substring = true).assertDoesNotExist()
        val request = json("sessionId" to session, "format" to "har", "wholeSource" to true, "includeBodies" to true)
        val report = Bridge.invoke("sessionExportPreview", "Path" to app.recordings.root, "Read" to request)
        assertFalse(report.has("Preview"))
        assertFalse(report.has("Echoed"))
    }

    @Test fun harPreviewAndExportStayBoundToSelectionAndSettings() {
        seed()
        sync { app.category = 3 }
        ui.runOnIdle { assertEquals(listOf(pathB), app.filteredRows.map { it.str("Path") }) }
        ui.onNodeWithContentDescription("导出").performClick()
        waitText("已选记录 · 1 条")
        waitText("1 条 HTTP 记录", true)
        ui.onNodeWithContentDescription("遮盖 HAR 敏感头").assertDoesNotExist()
        ui.onNodeWithContentDescription("包含请求 URL 查询串").assertIsOn()
        ui.onNodeWithContentDescription("包含正文").assertIsOn()
        ui.onNodeWithContentDescription("包含备注").assertIsOn().performClick().assertIsOff()
        waitText("1 条 HTTP 记录", true)
        tap("取消")
        val selection = JSONArray(app.filteredRows.map { it.str("ID") })
        val request = json("sessionId" to session, "format" to "har", "recordIds" to selection,
            "includeQuery" to true, "includeBodies" to true)
        val (bytes, _) = app.exportFixture(request)
        val entry = Json(String(bytes)).getJSONObject("log").getJSONArray("entries").objects().single()
        assertEquals("https://api.example.test$pathB", entry.getJSONObject("request").str("url"))
        assertEquals(503, entry.getJSONObject("response").optInt("status"))
        val file = File.createTempFile("mobile", ".har", app.cacheDir)
        var imported = ""
        try {
            file.writeBytes(bytes)
            val uri = android.net.Uri.fromFile(file)
            val inspection = app.readSessionFile(SessionFormat.HAR, uri)
            assertEquals(1, inspection.optInt("Count"))
            assertTrue(inspection.str("Session").isEmpty())
            val result = app.readSessionFile(SessionFormat.HAR, uri, inspection)
            imported = result.getString("Session")
            sync {
                app.refresh()
                app.filterSession = imported
            }
            tap(pathB)
            waitText("导入记录只读", true)
            tap("概览")
            waitText("HAR 仅供离线分析", true)
            ui.onNodeWithText("独立重放").assertDoesNotExist()
            ui.onNodeWithText("设置断点").assertDoesNotExist()
            ui.onNodeWithText("旁路只读", substring = true).assertDoesNotExist()
        } finally {
            file.delete()
            if (imported.isNotEmpty()) sync { app.remove(imported) }
        }
    }

    @Test fun lateSearchCannotRestoreAnEditedNote() {
        val term = "临时备注"
        seed(record(4, "/a").put("Comment", term), record(5, "/b").put("Comment", term))
        sync {
            val observed = app.viewedRows
            val result = TextQuery(term).search(app)
            assertEquals(setOf("$session-4", "$session-5"), result.ids)
            app.filter = RecordFilter(query = term, text = result)
            app.annotate(observed.single { it.str("ID") == "$session-4" }, "", "新内容")

            // Simulate the in-flight search completing after the annotation.
            app.recordLists.publishSearch(session, observed, result)
            val remaining = setOf("$session-5")
            assertEquals(remaining, app.inlineResults?.hits?.keys)
            assertEquals(remaining, app.filter.text?.ids)
            assertEquals(remaining, app.filteredRows.map { it.str("ID") }.toSet())
        }
    }
}
