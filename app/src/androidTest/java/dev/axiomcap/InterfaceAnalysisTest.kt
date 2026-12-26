package dev.axiomcap

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InterfaceAnalysisTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as CapApp
    private val imports = mutableListOf<String>()

    @After fun clean() {
        ui.runOnIdle {
            app.selected = ""
            app.filterSession = ""
            app.tab = WorkspaceTab.CAPTURE
        }
        for (id in imports) {
            deleteFixture(app.recordings.root, id)
            runBlocking(Dispatchers.Main) { app.forgetSession(id) }
        }
    }

    private fun waitFor(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        try {
            ui.waitUntil(8000) { ui.onAllNodes(matcher).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }
        } catch (timeout: ComposeTimeoutException) {
            throw AssertionError("Missing ${matcher.description}", timeout)
        }
        return ui.onNode(matcher)
    }

    private fun text(value: String) = waitFor(hasText(value))
    private fun tap(value: String) { text(value).performClick() }
    private fun icon(value: String) = waitFor(hasContentDescription(value))
    private fun back() = Espresso.pressBack()

    private fun import(format: SessionFormat = SessionFormat.JSON) {
        val sample = if (format == SessionFormat.JSON) SHOP_ACTIONS else format.sample
        val preview = app.readSessionFile(format, null, sample = sample)
        val report = app.readSessionFile(format, null, preview, sample)
        val id = report.getString("Session")
        imports += id
        runBlocking(Dispatchers.Main) {
            app.refresh()
            app.reloadFiles()
            app.imported(id, report.moments())
        }
        text("分析此会话")
    }

    private fun shop() {
        import()
        tap("分析此会话")
        waitFor(hasText("4 个站点 · 8 个接口", substring = true))
        ui.runOnIdle { assertEquals(16, app.viewedRows.size) }
    }

    @Test fun extendedSampleIsOptInAndPreviewSurvivesRecreation() {
        val original = app.rows.map { it.str("ID") }
        ui.runOnIdle {
            app.filterSession = ""
            app.tab = WorkspaceTab.HISTORY
        }
        tap("导入")
        text("导入预览")
        tap("JSON")
        text("netlab.axcap")
        text("导入 7 条记录")
        tap("切换到商城示例")
        text(SHOP_ACTIONS)
        text("导入 16 条记录")
        ui.activityRule.scenario.recreate()
        text(SHOP_ACTIONS)
        ui.runOnIdle { assertEquals(original, app.rows.map { it.str("ID") }) }
        tap("导入 16 条记录")
        text("分析此会话")
        imports += app.filterSession
        ui.runOnIdle { assertEquals(6, app.viewedMoments.size) }
        tap("分析此会话")
        text("/v2/orders/{id}")
    }

    @Test fun searchAndUnmergeOnlyChangePresentation() {
        shop()
        val original = app.viewedRows
        text("/v2/orders/{id}").assertIsDisplayed()
        icon("搜索域名、路径或字段").performTextInput("stock")
        Espresso.closeSoftKeyboard()
        text("1 个站点 · 1 个接口 · 4 条记录")
        tap("/v2/items")
        text("接口画像").assertIsSelected()
        tap("503 × 1")
        text("message").assertIsDisplayed()
        tap("记录 4")
        tap("503")
        text("请求详情")
        ui.runOnIdle { assertEquals(1, app.previewOrder.size) }
        back()
        text("记录 4").assertIsSelected()
        back()
        icon("清除搜索").performClick()
        icon("筛选接口").performClick()
        icon("合并动态路径").performClick()
        tap("应用")
        text("/v2/orders/8721").assertIsDisplayed()
        text("/v2/orders/8722").assertIsDisplayed()
        ui.onNodeWithText("/v2/orders/{id}").assertDoesNotExist()
        icon("筛选接口").performClick()
        waitFor(hasText("gRPC") and isSelectable()).performClick()
        tap("应用")
        text("1 个站点 · 1 个接口 · 2 条记录")
        tap("/Delivery/Track")
        text("orderId").assertIsDisplayed()
        ui.runOnIdle { assertEquals(original, app.viewedRows) }
    }

    @Test fun traceReturnsToTheSameFieldAndOpensTheActualFrame() {
        shop()
        tap("数据")
        text("字段索引").assertIsSelected()
        icon("搜索字段名或值").performTextInput("orderId")
        Espresso.closeSoftKeyboard()
        waitFor(hasText("orderId") and hasText("8 处")).performClick()
        text("5 条记录 · 5 处")
        icon("仅看同名字段").performClick()
        text("5 条记录 · 7 处")
        tap("8722")
        text("3 条记录 · 4 处")
        ui.activityRule.scenario.recreate()
        text("3 条记录 · 4 处")
        val frame = hasText("接收 · JSON · orderId = 8722")
        ui.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToNode(frame)
        waitFor(frame).performClick()
        ui.runOnIdle {
            assertEquals(1, app.preview.messageIndex)
            assertEquals("WebSocket", app.viewedRows.single { it.str("ID") == app.selected }.str("Application"))
        }
        back()
        text("出现顺序")
        back()
        text("字段 · 1")
        tap("值追踪")
        icon("搜索值").performTextInput("Lime")
        Espresso.closeSoftKeyboard()
        waitFor(hasText("Lime") and !hasSetTextAction()).performClick()
        text("出现顺序")
        ui.onNodeWithContentDescription("仅看同名字段").assertDoesNotExist()
    }

    @Test fun compareUsesAnEditablePairAndTimeMarkersAreOptional() {
        import(SessionFormat.HAR)
        tap("分析此会话")
        tap("对比")
        text("报文对比").assertIsSelected()
        text("响应正文").assertIsSelected()
        text("只看差异")
        ui.onAllNodesWithText("/v2/items?page=2").assertCountEquals(2)
        ui.onNodeWithText("耗时").assertDoesNotExist()
        tap("A")
        text("选择记录 A")
        tap("/v2/cart/preview")
        text("B")
        icon("交换").performClick()
        tap("请求")
        tap("请求参数")
        text("只看差异")
        tap("操作对比")
        text("需要两个操作标记")
        tap("会话对比")
        text("需要两个会话")
        tap("操作")
        text("全部记录")
        ui.runOnIdle { assertTrue(app.viewedMoments.isEmpty()) }
    }

    @Test fun operationsPreserveOrderAndPairByInterface() {
        shop()
        tap("按操作查看")
        text("打开商城")
        icon("切换操作").performClick()
        tap("预览 2 件")
        tap("对比操作")
        text("操作对比").assertIsSelected()
        text("请求 · Form · qty")
        text("A 中未配对的记录")
        icon("交换操作").performClick()
        text("B 中未配对的记录")
        tap("/v2/cart/preview")
        text("记录对比")
        back()
        tap("操作")
        text("预览 2 件")
        tap("下一个操作")
        text("预览 1 件")
        tap("下一个操作")
        text("提交订单")
        ui.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToNode(hasText("追踪同值"))
        tap("追踪同值")
        text("出现顺序")
        back()
        ui.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToNode(hasText("提交订单"))
        text("提交订单")
    }

    @Test fun sessionComparisonOpensArchiveWithoutReplacingTheCurrentSession() {
        import(SessionFormat.HAR)
        shop()
        val original = app.viewedRows
        tap("对比")
        tap("会话对比")
        text("3 → 8 个接口")
        text("新增接口")
        icon("交换会话").performClick()
        text("8 → 3 个接口")
        text("减少的接口")
        val preview = hasText("/v2/cart/preview")
        ui.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToNode(preview)
        waitFor(preview).performClick()
        text("B · 存档记录")
        ui.onAllNodes(hasScrollToIndexAction()).onLast().performScrollToNode(hasText("B · 存档记录"))
        ui.onAllNodesWithText("/v2/cart/preview").onLast().performClick()
        text("记录详情")
        back()
        waitFor(hasScrollToIndexAction()).performScrollToIndex(0)
        text("8 → 3 个接口")
        ui.runOnIdle {
            assertEquals(imports.last(), app.viewedSession)
            assertEquals(original, app.viewedRows)
        }
    }

    @Test fun largeSessionKeepsRoutesAndDisclosesIncompleteFieldCoverage() {
        val id = fixtureId()
        val rows = org.json.JSONArray()
        repeat(500) { i ->
            val path = "/catalog/$i"
            val body = (1..20).joinToString(",", "{", "}") { n -> "\"property$n\":\"item-$i-$n\"" }
            rows.put(json("ID" to i.toString(16).padStart(6, '0') + id.takeLast(18), "Session" to id,
                "At" to 100000L + i, "Method" to "GET", "Path" to path, "Protocol" to "HTTPS/2",
                "Host" to "shop.example.test", "Code" to 200, "State" to "已完成",
                "Request" to json("Method" to "GET", "URL" to "https://shop.example.test$path"),
                "Response" to json("Code" to 200, "Body" to android.util.Base64.encodeToString(body.toByteArray(), android.util.Base64.NO_WRAP))))
        }
        app.openFixture(json("Version" to 1, "Rows" to rows), persist = true)
        imports += id
        runBlocking(Dispatchers.Main) {
            app.refresh()
            app.imported(id)
        }
        tap("分析此会话")
        text("1 个站点 · 1 个接口 · 500 条记录")
        text("/catalog/{id}").assertIsDisplayed()
        waitFor(hasText("仅索引部分预览", substring = true))
        tap("数据")
        text("字段 · 21")
        tap("值追踪")
        text("值 · 8192")
        icon("搜索值").performTextInput("item-499-20")
        Espresso.closeSoftKeyboard()
        text("值 · 1")
        waitFor(hasText("item-499-20") and hasText("property20")).performClick()
        text("1 条记录 · 1 处")
    }
}
