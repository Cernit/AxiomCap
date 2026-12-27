package dev.axiomcap

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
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
            app.leavePractice()
            app.selected = ""
            app.filterSession = ""
            app.analysisSource = ""
            app.analysisTab = AnalysisTab.SITES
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

    private fun shop() {
        ui.runOnIdle {
            app.filterSession = ""
            app.tab = WorkspaceTab.ANALYSIS
        }
        tap("练习")
        waitFor(hasText("6 个站点 · 20 个接口", substring = true))
        text("商城练习")
        text("题目")
        ui.onNodeWithText("练习题目").assertDoesNotExist()
        ui.onNodeWithText("提示").assertDoesNotExist()
        ui.runOnIdle { assertEquals(32, app.viewedRows.size) }
    }

    private fun chooseQuestion(question: PracticeQuestion) {
        tap("题目")
        if (app.practice?.question != null) tap("全部题目")
        waitFor(hasText(question.question) and hasText(question.tool)).performScrollTo().performClick()
        text("继续分析")
        ui.onNodeWithText(question.hint).assertDoesNotExist()
        ui.onNodeWithText(question.answer).assertDoesNotExist()
    }

    private fun addImport(sample: SessionSample): String {
        val content = app.assets.open("samples/${sample.asset}").use { it.readBytes() }
        return importFixture(app.recordings.root, sample.format.name.lowercase(), content.pluginData())
            .getString("sessionId").also { imports += it }
    }

    @Test fun practiceIsTemporaryAndSurvivesRotationWithoutMixingSessions() {
        val before = ui.runOnIdle { app.rows to app.saved }
        shop()
        val original = app.viewedSession
        ui.runOnIdle {
            assertEquals(12, app.viewedMoments.size)
            assertEquals("", app.filterSession)
            assertFalse(app.saved.any { it.session == original })
            assertTrue(app.rows.none { it.str("Session") == original })
            assertEquals(listOf(32, 6, 7), app.practice!!.sessions.map { it.count })
        }
        ui.activityRule.scenario.recreate()
        text("/v2/orders/{id}")
        ui.runOnIdle { assertEquals(original, app.viewedSession) }
        icon("切换练习记录").performClick()
        tap("多协议与改包")
        text("/v2/items")
        ui.runOnIdle {
            assertEquals(7, app.viewedRows.size)
            assertEquals(2, app.viewedMoments.size)
        }
        tap("题目")
        text(PracticeQuestion.UPDATES.question)
        tap("继续分析")
        back()
        text("练习")
        ui.runOnIdle {
            assertNull(app.practice)
            assertEquals(before.first, app.rows)
            assertEquals(before.second, app.saved)
        }
        shop()
        ui.runOnIdle { assertNotEquals(original, app.viewedSession) }
        waitFor(hasText("历史") and isSelectable()).performClick()
        tap("已导入")
        ui.onNodeWithText("内置示例").assertDoesNotExist()
        ui.onNodeWithText("商城练习").assertDoesNotExist()
        ui.runOnIdle { assertNull(app.practice) }
    }

    @Test fun anIdenticalImportRemainsPersonalAndRestoresFiltersAfterPractice() {
        val id = addImport(SessionSample.SHOP)
        runBlocking(Dispatchers.Main) {
            app.refresh()
            app.tab = WorkspaceTab.ANALYSIS
            app.analysisSource = id
            app.analysisTab = AnalysisTab.SITES
        }
        text("/v2/orders/{id}")
        ui.onNodeWithText("题目").assertDoesNotExist()
        icon("筛选接口").performClick()
        icon("合并动态路径").performClick()
        tap("应用")
        text("/v2/orders/8721")
        icon("搜索域名、路径或字段").performTextInput("8721")
        Espresso.closeSoftKeyboard()
        text("1 个站点 · 1 个接口 · 2 条记录")
        tap("数据")
        icon("搜索字段名或值").performTextInput("orderId")
        Espresso.closeSoftKeyboard()
        text("字段 · 1")
        val realRows = app.viewedRows
        val history = app.saved
        tap("练习")
        text("/v2/orders/{id}")
        val practice = app.viewedSession
        assertNotEquals(id, practice)
        assertEquals(id, app.analysisSource)
        assertEquals(AnalysisTab.DATA, app.analysisTab)
        tap("操作")
        text("打开商城")
        ui.activityRule.scenario.recreate()
        text("打开商城")
        icon("退出练习").performClick()
        text("字段 · 1")
        icon("搜索字段名或值").assertTextContains("orderId")
        ui.runOnIdle {
            assertEquals(id, app.viewedSession)
            assertEquals(realRows, app.viewedRows)
            assertEquals(history, app.saved)
        }
        tap("接口")
        text("/v2/orders/8721")
        text("1 个站点 · 1 个接口 · 2 条记录")
        icon("搜索域名、路径或字段").assertTextContains("8721")
        text("原始路径")
    }

    @Test fun practiceFromHistoryReturnsToTheSameAnalysisAndFilteredList() {
        val id = addImport(SessionSample.STOCK)
        val filter = RecordFilter(query = "items")
        runBlocking(Dispatchers.Main) {
            app.refresh()
            app.imported(id)
            app.filter = filter
        }
        tap("分析此会话")
        text("2 个站点 · 3 个接口 · 6 条记录")
        tap("数据")
        text("字段索引")
        tap("练习")
        text("/v2/orders/{id}")
        icon("搜索域名、路径或字段").performTextInput("apply")
        Espresso.closeSoftKeyboard()
        tap("/v1/apply")
        tap("记录 2")
        text("在列表中查看").performScrollTo().performClick()
        text("练习记录")
        ui.runOnIdle {
            assertEquals(2, app.filteredRows.size)
            assertTrue(app.filteredRows.all { it.str("Session") == app.viewedSession })
            assertEquals(id, app.filterSession)
        }
        back()
        text("记录 2").assertIsSelected()
        back()
        text("1 个站点 · 1 个接口 · 2 条记录")
        back()
        text("字段索引")
        ui.runOnIdle {
            assertNull(app.practice)
            assertEquals(id, app.viewedSession)
            assertEquals(filter, app.filter)
        }
        back()
        text("分析此会话")
        ui.runOnIdle { assertEquals(filter, app.filter) }
    }

    @Test fun temporaryNotesSearchAndExportUseOnlyThisVisit() {
        val before = app.rows
        shop()
        val row = app.viewedRows.first { it.str("Path") == "/v1/apply" }
        val id = row.str("ID")
        val note = "练习中的临时标注"
        runBlocking(Dispatchers.Main) { app.annotate(row, "blue", note) }
        assertEquals(note, localDetail(id).str("Comment"))
        assertEquals(setOf(id), runBlocking(Dispatchers.Main) { TextQuery(note).search(app).ids })
        val session = app.viewedSession
        val preview = Bridge.forRecord(session, "sessionExportPreview", "Path" to app.cacheDir.absolutePath,
            "Action" to "selection", "Read" to json("sessionId" to session, "format" to "json", "wholeSource" to true))
        assertEquals(32, preview.getInt("Count"))
        icon("退出练习").performClick()
        ui.runOnIdle { assertEquals(before, app.rows) }
        shop()
        assertTrue(runBlocking(Dispatchers.Main) { TextQuery(note).search(app).ids }.isEmpty())
        assertTrue(app.viewedRows.none { it.str("ID") == id || it.str("Comment") == note })
    }

    @Test fun practiceHasItsOwnTargetScopeAndSavedFilters() {
        val personal = ui.runOnIdle { app.analysisSettings }
        val before = ui.runOnIdle { personal.revision }
        shop()
        ui.runOnIdle {
            val settings = app.analysisSettings
            assertTrue(settings.temporary)
            assertTrue(settings.setTarget(TargetScope(listOf(ScopeRule("shop.example.test/v2/items")))))
            val filter = RecordFilter(inScope = true)
            settings.savePresets(listOf(FilterPreset("商品", 1, filter)))
            assertEquals(filter, settings.presets.single().criteria)
            assertEquals(4, app.selectRows(app.viewedRows, filter).size)
        }
        back()
        text("练习")
        ui.runOnIdle {
            assertSame(personal, app.analysisSettings)
            assertEquals(before, personal.revision)
        }
        shop()
        ui.runOnIdle {
            assertTrue(app.analysisSettings.presets.isEmpty())
            assertTrue(app.analysisSettings.scope.rules.isEmpty())
        }
    }

    @Test fun practiceDetailUsesTheOriginalMessageForOfflinePreview() {
        shop()
        val id = app.viewedRows.first { it.str("Path") == "/v1/apply" }.str("ID")
        ui.runOnIdle { app.selected = id }
        text("请求详情")
        tap("请求")
        ui.onNodeWithText("在重发器查看").assertDoesNotExist()
        ui.onNodeWithText("发送到重发器").assertDoesNotExist()
        icon("更多操作").performClick()
        tap("用脚本试跑")
        text("使用原始报文的副本试跑，不会发送请求。")
        tap("按规则改写")
        icon("匹配路径").assertTextEquals("/v1/apply")
        icon("方法").assertTextEquals("POST")
        val request = Bridge.forRecord(id, "scriptSample", "ID" to id).getJSONObject("request")
        assertTrue(request.str("url").endsWith("/v1/apply"))
        assertTrue(request.str("body").contains("voucher="))
    }

    @Test fun exercisesUseTheUsualFieldAndInterfaceComparisonActions() {
        shop()
        tap("数据")
        icon("搜索字段名或值").performTextInput("lines[].sku")
        Espresso.closeSoftKeyboard()
        waitFor(hasText("lines[].sku") and hasText("4 处")).performClick()
        text("2 种")
        tap("T-14")
        text("2 条记录 · 2 处")
        back()
        tap("接口")
        icon("搜索域名、路径或字段").performTextInput("apply")
        Espresso.closeSoftKeyboard()
        tap("/v1/apply")
        tap("对比")
        text("响应正文").assertIsSelected()
        ui.onAllNodesWithText("/v1/apply").assertCountEquals(2)
        waitFor(hasText("1203", substring = true))
        tap("请求")
        text("请求正文").assertIsSelected()
        waitFor(hasText("SAVE15", substring = true))
        waitFor(hasText("SAVE8", substring = true))
        chooseQuestion(PracticeQuestion.LINES)
        tap("继续分析")
        text("请求正文").assertIsSelected()
        ui.onAllNodesWithText("/v1/apply").assertCountEquals(2)
    }

    @Test fun questionsNeverChangeSearchOrDrillDownAndCanStayClosed() {
        shop()
        val source = app.viewedRows
        icon("搜索域名、路径或字段").performTextInput("/v2/orders/")
        Espresso.closeSoftKeyboard()
        text("1 个站点 · 1 个接口 · 3 条记录")
        chooseQuestion(PracticeQuestion.ORDERS)
        tap("提示")
        text(PracticeQuestion.ORDERS.hint)
        tap("查看答案")
        text(PracticeQuestion.ORDERS.answer)
        ui.activityRule.scenario.recreate()
        text(PracticeQuestion.ORDERS.answer)
        tap("继续分析")
        text("1 个站点 · 1 个接口 · 3 条记录")
        ui.onNodeWithText(PracticeQuestion.ORDERS.question).assertDoesNotExist()
        tap("/v2/orders/{id}")
        tap("记录 3")
        ui.onAllNodesWithText("/v2/orders/8721").assertCountEquals(2)
        text("/v2/orders/8722")
        chooseQuestion(PracticeQuestion.COUPON)
        tap("继续分析")
        text("记录 3").assertIsSelected()
        ui.onAllNodesWithText("/v2/orders/8721").assertCountEquals(2)
        back()
        text("1 个站点 · 1 个接口 · 3 条记录")
        tap("数据")
        tap("值追踪")
        icon("搜索值").performTextInput("SAVE8")
        Espresso.closeSoftKeyboard()
        waitFor(hasText("SAVE8") and hasText("3 处") and hasText("3 个接口")).performClick()
        text("3 条记录 · 3 处")
        text("响应 · JSON · offers[].ref = SAVE8")
        text("请求 · Form · voucher = SAVE8")
        text("响应 · JSON · applied[].code = SAVE8")
        tap("题目")
        text(PracticeQuestion.COUPON.question)
        tap("查看答案")
        text(PracticeQuestion.COUPON.answer)
        icon("关闭").performClick()
        text("3 条记录 · 3 处")
        ui.runOnIdle { assertEquals(source, app.viewedRows) }
    }

    @Test fun comparisonAndRefundEvidenceRemainSelectableWithoutALesson() {
        shop()
        tap("对比")
        tap("操作对比")
        icon("选择操作 A").performClick()
        tap("普通配送")
        icon("选择操作 B").performClick()
        tap("改为次日达")
        text("响应 · JSON · shippingFee")
        text("响应 · JSON · payable")
        val comparison = ui.onAllNodes(hasScrollToIndexAction()).onFirst()
        for (item in listOf("B 中未配对的记录", "/v2/delivery/slots", "/v2/checkout/confirm")) {
            comparison.performScrollToNode(hasText(item))
            text(item).assertIsDisplayed()
        }
        chooseQuestion(PracticeQuestion.REFUND)
        tap("继续分析")
        text("操作对比").assertIsSelected()
        text("/v2/checkout/confirm").assertIsDisplayed()
        tap("操作")
        icon("切换操作").performClick()
        ui.onAllNodes(hasScrollToIndexAction()).onLast().performScrollToNode(hasText("查看退款进度"))
        tap("查看退款进度")
        text("标记 12 / 12")
        text("stage = reviewing")
        ui.onAllNodesWithText("stage = refunded").assertCountEquals(2)
        waitFor(hasText("消息 #3", substring = true) and hasText("stage = refunded")).performClick()
        ui.runOnIdle { assertEquals(3, app.preview.messageIndex) }
        back()
        text("标记 12 / 12")
        tap("题目")
        tap("查看答案")
        text(PracticeQuestion.REFUND.answer)
    }

    @Test fun comparisonUsesTemporaryHarAndKeepsTheSelectedPair() {
        shop()
        val original = app.viewedSession
        val before = app.rows.map { it.str("ID") }
        val files = app.saved
        tap("对比")
        tap("会话对比")
        text("3 → 20 个接口")
        text("新增 17 · 减少 0 · 变化 1")
        icon("交换会话").performClick()
        text("20 → 3 个接口")
        chooseQuestion(PracticeQuestion.SESSIONS)
        tap("继续分析")
        text("20 → 3 个接口")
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
        shop()
        icon("切换练习记录").performClick()
        tap("商城库存与重试")
        text("2 个站点 · 3 个接口 · 6 条记录")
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
        addImport(SessionSample.STOCK)
        val id = addImport(SessionSample.SHOP)
        runBlocking(Dispatchers.Main) {
            app.refresh()
            app.imported(id)
        }
        tap("分析此会话")
        text("/v2/orders/{id}")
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
