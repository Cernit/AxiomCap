package dev.axiomcap

import android.net.Uri
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalTestApi::class)
class InterfaceAnalysisTest {
    // Queue recompositions on the test clock when an archive read finishes on a worker.
    @get:Rule val ui = createAndroidComposeRule<MainActivity>(effectContext = StandardTestDispatcher())
    private val app get() = ui.activity.application as CapApp
    private val imports = mutableListOf<String>()

    @After fun clean() {
        ui.runOnIdle {
            app.selected = ""
            app.filterSession = ""
            app.analysisSource = ""
            app.tab = WorkspaceTab.CAPTURE
        }
        for (id in imports) {
            deleteFixture(app.recordings.root, id)
            runBlocking(Dispatchers.Main) { app.forgetSession(id) }
            assertTrue(app.saved.none { it.session == id })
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

    private fun openSample(sample: SessionSample) {
        ui.waitUntil(8000) { app.saved.any { it.sample == sample } }
        val id = ui.runOnIdle { app.saved.first { it.sample == sample }.session }
        ui.runOnIdle { app.open(id) }
        ui.waitUntil(8000) { app.filterSession == id }
        text("分析此会话")
    }

    private fun shop() {
        openSample(SessionSample.SHOP)
        tap("分析此会话")
        waitFor(hasText("6 个站点 · 20 个接口", substring = true))
        ui.runOnIdle { assertEquals(32, app.viewedRows.size) }
    }

    @Test fun bundledSessionsAreSavedOnceAndOpenFromImportedHistory() {
        ui.runOnIdle {
            app.filterSession = ""
            app.tab = WorkspaceTab.HISTORY
        }
        tap("已导入")
        val titles = listOf("商城分析练习（示例）", "商城库存与重试（示例）", "多协议与改包（示例）")
        titles.forEach { text(it).assertHasClickAction() }
        val original = ui.runOnIdle { app.rows.map { it.str("ID") } }
        val saved = ui.runOnIdle { app.saved.filter { it.sample != null } }
        assertEquals(3, saved.size)
        assertEquals(mapOf(SessionSample.SHOP to 32, SessionSample.STOCK to 6, SessionSample.NETLAB to 7),
            saved.associate { it.sample to it.count })
        tap("抓包记录")
        titles.forEach { ui.onNodeWithText(it).assertDoesNotExist() }
        runBlocking(Dispatchers.Main) { app.reloadFiles() }
        ui.activityRule.scenario.recreate()
        ui.runOnIdle {
            assertEquals(saved, app.saved.filter { it.sample != null })
            assertEquals(original, app.rows.map { it.str("ID") })
        }
        tap("已导入")
        tap(titles.first())
        text("分析此会话")
        ui.runOnIdle {
            assertEquals(12, app.viewedMoments.size)
            assertEquals(saved.single { it.sample == SessionSample.SHOP }.session, app.viewedSession)
        }
        tap("开始练习")
        text("商城分析练习")
        ui.activityRule.scenario.recreate()
        text(ShopLesson.ORDERS.question)
        icon("关闭").performClick()
        text("/v2/orders/{id}")
        text("练习")
        back()
        text("分析此会话")
    }

    private fun chooseLesson(lesson: ShopLesson) {
        tap("练习")
        text("商城分析练习")
        waitFor(hasText(lesson.question) and hasText(lesson.tool)).performScrollTo().performClick()
        text(lesson.hint)
    }

    @Test fun aCopyFromTheFilePickerDoesNotBecomeAPracticeSession() {
        val file = File(app.cacheDir, SessionSample.SHOP.asset)
        try {
            file.writeBytes(app.assets.open("samples/${file.name}").use { it.readBytes() })
            val uri = Uri.fromFile(file)
            val preview = app.readSessionFile(SessionFormat.JSON, uri)
            val result = app.readSessionFile(SessionFormat.JSON, uri, preview)
            val id = result.getString("Session")
            imports += id
            runBlocking(Dispatchers.Main) {
                app.refresh()
                assertNull(app.saved.single { it.session == id }.sample)
                app.imported(id, result.moments())
            }
            tap("分析此会话")
            text("/v2/orders/{id}")
            ui.onNodeWithText("练习").assertDoesNotExist()
        } finally {
            file.delete()
        }
    }

    private fun startLesson(lesson: ShopLesson) {
        chooseLesson(lesson)
        tap("去分析")
        text("提示")
    }

    @Test fun lessonsUseRealInterfaceAndDataViews() {
        shop()
        val source = app.viewedRows
        startLesson(ShopLesson.ORDERS)
        text("1 个站点 · 1 个接口 · 3 条记录")
        tap("/v2/orders/{id}")
        tap("记录 3")
        ui.onAllNodesWithText("/v2/orders/8721").assertCountEquals(2)
        text("/v2/orders/8722")
        tap("提示")
        ui.onNodeWithText(ShopLesson.ORDERS.answer).assertDoesNotExist()
        tap("查看答案")
        text(ShopLesson.ORDERS.answer)
        ui.activityRule.scenario.recreate()
        text(ShopLesson.ORDERS.answer)
        tap("下一题")
        text(ShopLesson.ORDER_ID.hint)
        tap("去分析")
        waitFor(hasText("orderId") and hasText("8 处")).performClick()
        text("5 条记录 · 5 处")
        icon("仅看同名字段").performClick()
        text("5 条记录 · 7 处")
        back()
        startLesson(ShopLesson.LINES)
        waitFor(hasText("lines[].sku") and hasText("4 处")).performClick()
        text("2 种")
        tap("T-14")
        text("2 条记录 · 2 处")
        back()
        startLesson(ShopLesson.COUPON)
        text("值追踪").assertIsSelected()
        waitFor(hasText("SAVE8") and hasText("3 处") and hasText("3 个接口")).performClick()
        text("3 条记录 · 3 处")
        text("响应 · JSON · offers[].ref = SAVE8")
        text("请求 · Form · voucher = SAVE8")
        text("响应 · JSON · applied[].code = SAVE8")
        tap("提示")
        tap("查看答案")
        text(ShopLesson.COUPON.answer)
        icon("关闭").performClick()
        back()
        icon("退出练习").performClick()
        ui.onNodeWithText("提示").assertDoesNotExist()
        ui.runOnIdle { assertEquals(source, app.viewedRows) }
    }

    @Test fun lessonsPairCouponsShippingAndRefundMessages() {
        shop()
        startLesson(ShopLesson.APPLY)
        text("报文对比").assertIsSelected()
        text("响应正文").assertIsSelected()
        text("只看差异")
        ui.onAllNodesWithText("/v1/apply").assertCountEquals(2)
        waitFor(hasText("1203", substring = true))
        tap("请求")
        text("请求正文").assertIsSelected()
        waitFor(hasText("SAVE15", substring = true))
        waitFor(hasText("SAVE8", substring = true))
        tap("提示")
        tap("重新定位")
        text("响应正文").assertIsSelected()
        startLesson(ShopLesson.SHIPPING)
        text("操作对比").assertIsSelected()
        text("普通配送")
        text("改为次日达")
        text("响应 · JSON · shippingFee")
        text("响应 · JSON · payable")
        val comparison = ui.onAllNodes(hasScrollToIndexAction()).onFirst()
        for (item in listOf("B 中未配对的记录", "/v2/delivery/slots", "/v2/checkout/confirm")) {
            comparison.performScrollToNode(hasText(item))
            text(item).assertIsDisplayed()
        }
        tap("提示")
        tap("重新定位")
        text("普通配送").assertIsDisplayed()
        startLesson(ShopLesson.REFUND)
        text("查看退款进度")
        text("标记 12 / 12")
        text("stage = reviewing")
        ui.onAllNodesWithText("stage = refunded").assertCountEquals(2)
        waitFor(hasText("消息 #3", substring = true) and hasText("stage = refunded")).performClick()
        ui.runOnIdle { assertEquals(3, app.preview.messageIndex) }
        back()
        tap("提示")
        tap("查看答案")
        text(ShopLesson.REFUND.answer)
    }

    @Test fun sessionLessonReusesTheSavedHarWithoutAddingOrOpeningAnySession() {
        shop()
        val original = app.viewedSession
        val before = app.rows.map { it.str("ID") }
        val files = app.saved
        startLesson(ShopLesson.SESSIONS)
        text("3 → 20 个接口")
        text("新增 17 · 减少 0 · 变化 1")
        icon("交换会话").performClick()
        text("20 → 3 个接口")
        tap("提示")
        tap("重新定位")
        text("3 → 20 个接口")
        ui.runOnIdle {
            assertEquals(original, app.viewedSession)
            assertEquals(before, app.rows.map { it.str("ID") })
            assertEquals(files, app.saved)
        }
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
        openSample(SessionSample.STOCK)
        tap("分析此会话")
        ui.onNodeWithText("练习").assertDoesNotExist()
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
        text("20 → 3 个接口")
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
        shop()
        val id = app.viewedSession
        val original = app.viewedRows
        tap("对比")
        tap("会话对比")
        text("3 → 20 个接口")
        text("新增接口")
        icon("交换会话").performClick()
        text("20 → 3 个接口")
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
        text("20 → 3 个接口")
        ui.runOnIdle {
            assertEquals(id, app.viewedSession)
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
