package dev.axiomcap

import android.util.Base64
import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SessionRowsTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as CapApp
    private fun sync(block: suspend () -> Unit) = runBlocking { withContext(Dispatchers.Main) { block() } }
    private fun text(value: String) {
        ui.waitUntil(12000) { ui.onAllNodesWithText(value).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }
    }
    private fun tap(value: String) {
        text(value)
        ui.onNodeWithText(value).performClick()
    }
    private fun action(value: String) = ui.onNodeWithContentDescription(value).performClick()

    // Opt in explicitly. The synthetic writer creates a large test file.
    // The clock starts only after closing the fixture and reopening history.
    @Test fun hundredThousandRows() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("largeSession") == "yes")
        val id = fixtureId()
        val file = File.createTempFile("session-test", ".json", app.cacheDir)
        val output = StringBuilder()
        try {
            file.bufferedWriter().use { writer ->
                writer.write("""{"Version":1,"Rows":[""")
                repeat(100000) { i ->
                    if (i > 0) writer.write(",")
                    val rid = id.take(16) + i.toString(16).padStart(8, '0')
                    val path = "/large/$i"
                    val code = if (i % 4 == 0) 503 else 200
                    val body = if (i == 0) "Zmlyc3QtcmVzdWx0" else "b2s="
                    val size = if (i == 0) 12 else 2
                    writer.write("""{"Session":"$id","ID":"$rid","Path":"$path","Host":"large.test","Source":"本地 VPN","App":"dev.test","State":"已完成","At":${1700000000000L+i},"Duration":${100000-i},"Size":$size,"Method":"GET","Protocol":"HTTP/1.1","Code":$code,"Request":{"URL":"http://large.test$path","Method":"GET"},"Response":{"Code":$code,"Body":"$body","Size":$size}}""")
                }
                writer.write("]}")
            }
            Bridge.invoke("open", "Path" to file.path, "Out" to app.recordings.root)
            Bridge.invoke("delete", "Session" to id)
            sync { app.refresh(); app.reloadFiles() }
            val start = SystemClock.elapsedRealtime()
            sync {
                app.book.open(id, WorkspaceTab.CAPTURE)
                app.filter = RecordFilter()
                app.category = 0
            }
            ui.waitUntil(60000) { app.currentWindow?.page?.count == 100000 }
            text("/large/99999")
            output.append("openMs=${SystemClock.elapsedRealtime() - start}")
            assertEquals(25000, app.currentWindow!!.page!!.failures)
            assertEquals(500, app.viewedRows.size)
            val sort = SystemClock.elapsedRealtime()
            action("排序")
            tap("最早在前")
            text("/large/0")
            output.append(" sortMs=${SystemClock.elapsedRealtime() - sort}")
            for (index in listOf(50000, 98330, 329, 75001)) {
                ui.onNode(hasScrollToIndexAction()).performScrollToIndex(index + 1)
                text("/large/$index")
            }
            tap("/large/75001")
            text("75002/100000")
            action("下一条记录")
            text("75003/100000")
            action("返回")
            text("/large/75001")
            val search = SystemClock.elapsedRealtime()
            ui.onNodeWithContentDescription("搜索当前会话记录").performTextReplacement("first-result")
            Espresso.closeSoftKeyboard()
            ui.waitUntil(90000) { app.currentWindow?.page?.let { !it.more && it.count == 1 } == true }
            text("/large/0")
            output.append(" searchMs=${SystemClock.elapsedRealtime() - search}")
            android.util.Log.i("AxiomSessionTest", output.toString())
            assertEquals(500, app.viewedRows.size)
        } finally {
            file.delete()
            ui.runOnIdle { app.selected = ""; app.book.followCapture(); app.tab = WorkspaceTab.CAPTURE }
            if (app.saved.any { it.session == id }) deleteFixture(app.recordings.root, id)
            sync { app.forgetSession(id) }
        }
    }

    private fun withLiveSession(
        count: Int, stops: List<Int>, test: (String, Map<Int, CountDownLatch>, CountDownLatch) -> Unit,
    ) {
        val original = app.setup
        val exits = CountDownLatch(1)
        val bursts = stops.associateWith { CountDownLatch(1) }
        var session = ""
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            try {
                ObserverFixture.publish(server, exits, requests = count) { i ->
                    bursts[i]?.await(45, TimeUnit.SECONDS)
                }
                ui.runOnIdle {
                    app.stop()
                    app.session = ""
                    app.tab = WorkspaceTab.CAPTURE
                    app.selected = ""
                    app.book.followCapture()
                    app.configure(Setup(backend = "ecapture", observerPort = server.localPort, autoObserver = false))
                    app.capture.start()
                }
                ui.waitUntil(15000) { app.debug && app.viewedRows.size == 499 && app.storedStatus(app.session) != null }
                session = app.session
                text("/observed?i=0498")
                test(session, bursts, exits)
            } finally {
                bursts.values.forEach { it.countDown() }
                ui.runOnIdle {
                    if (session.isEmpty() && app.debug) session = app.session
                    app.stop()
                }
                // The control operation owns the workspace until stop completes.
                ui.waitUntil(8000) { !app.busy && !app.running }
                ui.runOnIdle {
                    app.configure(original)
                    assertEquals(original.backend, app.setup.backend)
                    app.selected = ""
                    app.session = ""
                }
                if (session.isNotEmpty()) {
                    ui.waitUntil(8000) { !Bridge.invoke("recordStatus").optBoolean("Closing") }
                    ui.runOnIdle { app.remove(session) }
                    ui.waitUntil(6000) { app.saved.none { it.session == session } }
                }
            }
        }
    }

    @Test fun liveListKeepsItsPositionAcrossEvictionAndPause() = withLiveSession(
        1320, listOf(499, 640, 1100),
    ) { session, bursts, exits ->
        ui.onNode(hasScrollToIndexAction()).performScrollToIndex(300)
        val anchor = "/observed?i=0199"
        text(anchor)
        val position = ui.onNodeWithText(anchor).fetchSemanticsNode().boundsInRoot.top
        bursts.getValue(499).countDown()
        ui.waitUntil(15000) { app.currentWindow?.page?.count == 640 }
        text(anchor)
        assertEquals(position, ui.onNodeWithText(anchor).fetchSemanticsNode().boundsInRoot.top, 1f)
        text("141 条新记录")
        bursts.getValue(640).countDown()
        ui.waitUntil(15000) { app.currentWindow?.page?.count == 1100 }
        text(anchor)
        assertEquals(position, ui.onNodeWithText(anchor).fetchSemanticsNode().boundsInRoot.top, 1f)
        tap("601 条新记录")
        text("/observed?i=1099")
        tap("暂停列表")
        ui.waitUntil(5000) { app.currentWindow?.query?.through?.let { it > 0 } == true }
        bursts.getValue(1100).countDown()
        ui.waitUntil(15000) { app.dropped >= 820 }
        text("恢复 +220")
        assertEquals(1100, app.currentWindow!!.page!!.count)
        action("排序")
        tap("最早在前")
        tap("/observed?i=0000")
        text("1/1100")
        action("返回")
        tap("恢复列表")
        ui.waitUntil(10000) { app.currentWindow?.page?.count == 1320 }
        text("/observed?i=0000")
        action("排序")
        tap("最新在前")
        text("/observed?i=1319")
        tap("停止")
        ui.waitUntil(10000) { !app.running && app.saved.any { it.session == session && it.count == 1320 } }
        assertTrue(exits.await(3, TimeUnit.SECONDS))
        action("排序")
        tap("最早在前")
        text("/observed?i=0000")
        assertEquals(500, app.viewedRows.size)
    }

    @Test fun readingFirstRequestKeepsItsPlaceAcrossLiveBursts() = withLiveSession(1120, listOf(499)) { _, bursts, _ ->
        val first = "/observed?i=0498"
        val top = ui.onNodeWithText(first).fetchSemanticsNode().boundsInRoot.top
        tap(first)
        text("1/499")
        bursts.getValue(499).countDown()
        ui.waitUntil(15000) { app.currentWindow?.page?.count == 1120 }
        text("622/1120")
        action("上一条记录")
        text("621/1120")
        action("返回")
        text(first)
        assertEquals(top, ui.onNodeWithText(first).fetchSemanticsNode().boundsInRoot.top, 1f)
        tap("621 条新记录")
        text("/observed?i=1119")
    }

    @Test fun liveSelectionExcludesLaterRequests() = withLiveSession(1120, listOf(499)) { session, bursts, _ ->
        action("排序")
        tap("最早在前")
        text("/observed?i=0000")
        tap("多选")
        text("全选结果 (499)")
        bursts.getValue(499).countDown()
        ui.waitUntil(15000) { app.dropped >= 620 }
        tap("全选结果 (499)")
        text("已选 499 条")
        tap("导出")
        text("已选记录 · 499 条")
        text("499 条记录")
        tap("取消")
        tap("标记颜色")
        text("批量标记")
        action("蓝色")
        tap("应用标记")
        ui.waitUntil(12000) { ui.onAllNodesWithText("批量标记").fetchSemanticsNodes().isEmpty() }
        Espresso.pressBack()
        text("/observed?i=0000")
        ui.runOnIdle { app.filter = app.filter.copy(annotation = "blue") }
        ui.waitUntil(12000) { app.currentWindow?.page?.let { !it.more && it.count == 499 } == true }
        text("/observed?i=0000")
        assertTrue(app.viewedRows.none { it.str("Highlight") == "blue" })
        tap("停止")
        ui.waitUntil(12000) { app.saved.any { it.session == session && it.count == 1120 } }
        ui.waitUntil(12000) { app.currentWindow?.page?.let { !it.more && it.count == 499 } == true }
    }

    private fun withSession(
        beforeOpen: suspend (String, Json) -> Unit = { _, _ -> },
        test: (String) -> Unit,
    ) {
        val id = fixtureId()
        val now = System.currentTimeMillis()
        val rows = JSONArray()
        repeat(1240) { i ->
            val path = "/trace/$i"
            val code = if (i % 10 == 0) 503 else 200
            val body = (if (i == 0) "first-result" else "result-$i").toByteArray()
            rows.put(json("Session" to id, "ID" to fixtureId(), "Path" to path,
                "Host" to "paged.example.test", "Source" to "本地 VPN", "App" to "dev.netlab",
                "State" to "已完成", "At" to now + i, "Duration" to 1500 - i, "Size" to i,
                "Method" to "GET", "Protocol" to "HTTP/1.1", "Code" to code,
                "Request" to json("URL" to "http://paged.example.test$path", "Method" to "GET"),
                "Response" to json("Code" to code, "Size" to body.size, "Body" to Base64.encodeToString(body, Base64.NO_WRAP))))
        }
        app.openFixture(json("Version" to 1, "Rows" to rows), persist = true)
        try {
            sync {
                app.refresh()
                app.reloadFiles()
                beforeOpen(id, rows.getJSONObject(0))
                app.book.open(id, WorkspaceTab.CAPTURE)
                app.filter = RecordFilter()
                app.category = 0
            }
            text("/trace/1239")
            assertEquals(500, app.viewedRows.size)
            assertEquals(1240, app.currentWindow?.page?.count)
            test(id)
        } finally {
            ui.runOnIdle { app.selected = ""; app.book.followCapture(); app.tab = WorkspaceTab.CAPTURE }
            deleteFixture(app.recordings.root, id)
            sync { app.forgetSession(id) }
        }
    }

    @Test fun aDraftCanRestoreItsOriginalOutsideTheWorkingSet() = withSession(beforeOpen = { session, first ->
        val id = first.str("ID")
        assertTrue(app.rows.none { it.str("ID") == id })
        val source = first.getJSONObject("Request").repeaterRequest(archived = true)
        val draft = RepeaterTab(1, RepeaterSource(session, id), "HTTP/1.1", source, source, archivedSource = true)
        draft.edit(source.copy(url = "https://sample.invalid/edited"))
        val data = SessionView().snapshot(app, session).put("focus", draft.group)
            .put("tabs", JSONArray().put(draft.draft()))
        SessionJournal(app).write(session, data.toString())
    }) { session ->
        tap("重发")
        ui.onNodeWithContentDescription("目标地址与参数").assertTextContains("https://sample.invalid/edited")
        ui.runOnIdle {
            val tab = app.repeater.active!!
            assertEquals("http://paged.example.test/trace/0", tab.original.url)
            assertEquals(session, tab.source?.session)
            assertTrue(tab.hasUnsentEdits)
            assertTrue(app.book.current.waiting.isEmpty())
            assertEquals(500, app.viewedRows.size)
            assertTrue(app.viewedRows.none { it.str("ID") == tab.source!!.id })
        }
    }

    @Test fun earlyRequestOpensAnUnsentDraft() = withSession { session ->
        action("排序")
        tap("最早在前")
        tap("/trace/0")
        text("请求详情")
        ui.onNodeWithText("发送到重发器").assertDoesNotExist()
        ui.onNodeWithText("重放").assertDoesNotExist()
        val detail = runBlocking { app.readRecord(session, app.selected) }
        action("返回")
        ui.runOnIdle { assertTrue(app.repeater.open(detail)) }
        tap("重发")
        text("请求")
        ui.onNodeWithContentDescription("目标地址与参数").assertTextContains("http://paged.example.test/trace/0")
        ui.runOnIdle {
            val tab = app.repeater.active!!
            assertTrue(tab.archivedSource)
            assertEquals(session, tab.workspace)
            assertTrue(tab.runs.isEmpty())
            assertEquals(500, app.viewedRows.size)
        }
        action("关闭标签")
    }

    @Test fun allResultsCanBeMarkedInOneAction() = withSession { session ->
        tap("多选")
        tap("全选结果 (1240)")
        text("已选 1240 条")
        tap("标记颜色")
        text("批量标记")
        action("紫色")
        tap("应用标记")
        ui.waitUntil(20000) { ui.onAllNodesWithText("批量标记").fetchSemanticsNodes().isEmpty() }
        Espresso.pressBack()
        ui.runOnIdle { app.filter = RecordFilter(annotation = "purple", order = RowOrder.OLDEST) }
        ui.waitUntil(12000) { app.currentWindow?.page?.let { !it.more && it.count == 1240 && it.rows.first().str("Highlight") == "purple" } == true }
        text("/trace/0")
        assertEquals(session, app.viewedSession)
        assertEquals(500, app.viewedRows.size)
    }

    @Test fun scrollAndDetailAreIndependentAcrossPagesAndRecreation() = withSession {
        action("排序")
        tap("最早在前")
        text("/trace/0")
        ui.onNode(hasScrollToIndexAction()).performScrollToIndex(631)
        text("/trace/630")
        val top = ui.onNodeWithText("/trace/630").fetchSemanticsNode().boundsInRoot.top
        ui.activityRule.scenario.recreate()
        text("/trace/630")
        assertEquals(top, ui.onNodeWithText("/trace/630").fetchSemanticsNode().boundsInRoot.top, 1f)
        // Model repeated previous taps up to the first loaded summary.
        val edge = ui.runOnIdle {
            val page = app.currentWindow!!.page!!
            app.selected = page.rows.first().str("ID")
            page.start
        }
        assertTrue(edge > 0)
        text("${edge + 1}/1240")
        action("上一条记录")
        text("$edge/1240")
        text("/trace/${edge - 1}")
        action("返回")
        text("/trace/630")
        assertEquals(top, ui.onNodeWithText("/trace/630").fetchSemanticsNode().boundsInRoot.top, 1f)
    }

    @Test fun sortSearchAndNavigateAcrossWindows() = withSession {
        ui.onNodeWithText("全部记录").assertDoesNotExist()
        action("排序")
        tap("最早在前")
        text("/trace/0")
        ui.onNode(hasScrollToIndexAction()).performScrollToIndex(631)
        text("/trace/630")
        val top = ui.onNodeWithText("/trace/630").fetchSemanticsNode().boundsInRoot.top
        tap("/trace/630")
        text("请求详情")
        text("631/1240")
        action("下一条记录")
        text("/trace/631")
        action("返回")
        text("/trace/630")
        assertEquals(top, ui.onNodeWithText("/trace/630").fetchSemanticsNode().boundsInRoot.top, 1f)
        ui.onNodeWithContentDescription("搜索当前会话记录").performTextReplacement("first-result")
        text("/trace/0")
        ui.waitUntil(10000) { app.currentWindow?.page?.let { !it.more && it.count == 1 } == true }
        tap("/trace/0")
        text("请求详情")
        text("导出")
        ui.onNodeWithText("发送到重发器").assertDoesNotExist()
        action("返回")
        ui.onNodeWithContentDescription("搜索当前会话记录").performTextClearance()
        text("/trace/1")
        tap("异常")
        text("/trace/10")
        assertEquals(124, app.currentWindow?.page?.count)
        action("排序")
        tap("内容最大")
        text("/trace/1230")
        action("筛选记录")
        tap("重置")
        tap("查看 1240 条匹配记录")
        text("/trace/1239")
        assertEquals(RowOrder.SIZE, app.filter.order)
        assertEquals(500, app.viewedRows.size)
    }

    @Test fun filterCountAnnotationsAndListExportCoverEarlyRecords() = withSession { session ->
        action("筛选记录")
        text("查看 1240 条匹配记录")
        tap("排序")
        tap("最早在前")
        tap("查看 1240 条匹配记录")
        tap("/trace/0")
        text("请求详情")
        action("标记与备注")
        text("应用标记")
        ui.onNodeWithContentDescription("填写备注").performTextReplacement("early sample")
        Espresso.closeSoftKeyboard()
        action("蓝色")
        tap("应用标记")
        text("early sample")
        action("返回")
        text("/trace/0")
        action("导出")
        text("当前列表 · 1240 条")
        text("1240 条记录")
        tap("取消")
        ui.onNodeWithContentDescription("搜索当前会话记录").performTextReplacement("early sample")
        Espresso.closeSoftKeyboard()
        ui.waitUntil(12000) { app.currentWindow?.page?.let { !it.more && it.count == 1 } == true }
        val row = app.currentWindow!!.page!!.rows.single()
        assertEquals("/trace/0", row.str("Path"))
        assertEquals("blue", row.str("Highlight"))
        assertTrue(row.optLong("RowVersion") < 0)
        action("导出")
        text("当前列表 · 1 条")
        text("1 条记录")
        tap("取消")
        assertEquals(500, app.viewedRows.size)
        assertEquals(session, app.viewedSession)
    }

    @Test fun selectCompareMarkAndExportAcrossPages() = withSession {
        action("排序")
        tap("最早在前")
        text("/trace/0")
        tap("多选")
        text("全选结果 (1240)")
        tap("/trace/0")
        text("已选 1 条")
        ui.onNode(hasScrollToIndexAction()).performScrollToIndex(980)
        tap("/trace/980")
        text("已选 2 条")
        ui.waitUntil(5000) { ui.onAllNodes(hasText("对比") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        tap("对比")
        text("记录对比")
        Espresso.pressBack()
        text("已选 2 条")
        tap("标记颜色")
        text("批量标记")
        action("蓝色")
        tap("应用标记")
        ui.waitUntil(10000) { app.viewedRows.any { it.str("Path") == "/trace/980" && it.str("Highlight") == "blue" } }
        tap("导出")
        text("已选记录 · 2 条")
        tap("取消")
        tap("取消选择")
        tap("全选结果 (1240)")
        text("已选 1240 条")
        text("/trace/980")
        ui.activityRule.scenario.recreate()
        text("已选 1240 条")
        text("/trace/980")
        tap("导出")
        text("已选记录 · 1240 条")
        text("1240 条记录")
        tap("取消")
        Espresso.pressBack()
        text("/trace/0")
        action("筛选记录")
        tap("标记与备注")
        tap("蓝色")
        tap("查看 2 条匹配记录")
        text("/trace/0")
        text("/trace/980")
        assertEquals(500, app.viewedRows.size)
    }
}
