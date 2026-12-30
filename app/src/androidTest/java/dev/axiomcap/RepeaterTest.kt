package dev.axiomcap

import android.util.Base64
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.*
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket

// A synthetic, in-process origin for deterministic UI tests.
private const val REPEATER_DEMO = "https://demo.axiomcap.invalid"

@RunWith(AndroidJUnit4::class)
class RepeaterTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as CapApp
    private val session = fixtureId()
    private val id = fixtureId()
    private val path = "/items?page=1"
    private val created = mutableSetOf<String>()
    private val fixtureApp = "dev.example.inventory"

    private fun sync(job: suspend () -> Unit) = runBlocking { withContext(Dispatchers.Main) { job() } }

    @Before fun start() {
        ui.runOnIdle {
            app.selected = ""
            app.book.followCapture()
            app.tab = WorkspaceTab.CAPTURE
        }
    }

    @After fun clean() {
        ui.runOnIdle {
            app.selected = ""
            app.book.followCapture()
            app.tab = WorkspaceTab.CAPTURE
            app.repeater.tabs.toList().forEach { app.repeater.close(it) }
        }
        for (s in created) {
            deleteFixture(app.recordings.root, s)
            sync { app.forgetSession(s) }
        }
    }

    private fun waitLabel(value: String, substring: Boolean = false) {
        ui.waitUntil(10_000) {
            ui.onAllNodesWithText(value, substring = substring)
                .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
    }

    private fun tap(value: String) {
        waitLabel(value)
        ui.onNodeWithText(value).performClick()
    }

    private fun icon(label: String) = ui.onNodeWithContentDescription(label).performClick()

    private fun type(label: String, value: String) {
        ui.onNodeWithContentDescription(label).performTextReplacement(value)
        Espresso.closeSoftKeyboard()
    }

    private fun message(body: String) = json("Body" to Base64.encodeToString(body.toByteArray(), Base64.NO_WRAP),
        "Headers" to json("Content-Type" to JSONArray().put("application/json")), "Size" to body.toByteArray().size)

    private fun seed(port: Int, openTab: Boolean = true) {
        created.add(session)
        val request = message("").put("URL", "http://127.0.0.1:$port$path").put("Method", "GET")
        val row = json(
            "ID" to id, "Session" to session, "Source" to "本地 VPN", "State" to "已完成",
            "Host" to "127.0.0.1", "Port" to port, "Path" to path, "Method" to "GET",
            "Protocol" to "HTTP/1.1", "At" to System.currentTimeMillis(), "Duration" to 20,
            "Code" to 200, "CanReplay" to true, "Request" to request,
            "Response" to message("""{"page":"1","items":["oak","lime"]}""").put("Code", 200),
        )
        app.openFixture(json("Rows" to JSONArray().put(row)))
        sync {
            app.refresh()
            app.book.select(session, WorkspaceTab.CAPTURE)
        }
        tap(path)
        if (openTab) {
            tap("重放")
            tap("发送到重发器")
            waitLabel("请求")
        }
    }

    private fun newTestRequest() {
        tap("新建空白请求")
        type("目标地址与参数", "$REPEATER_DEMO$path")
    }

    private fun send() {
        tap("发送")
        tap("发送新请求")
        ui.waitUntil(10_000) {
            app.repeater.active?.let { !it.sending && it.result != null && it.response } == true
        }
        waitLabel("响应正文")
    }

    // A persisted, stopped capture with no active network I/O.
    private fun capture() {
        created.add(session)
        val row = json(
            "ID" to id, "Session" to session, "App" to fixtureApp, "Source" to "本地 VPN",
            "State" to "已完成", "Host" to "demo.axiomcap.invalid", "Path" to "/echo", "Method" to "GET",
            "Protocol" to "HTTPS/1.1", "At" to System.currentTimeMillis(), "Duration" to 15,
            "Code" to 200, "CanReplay" to true,
            "Request" to message("").put("URL", "$REPEATER_DEMO/echo").put("Method", "GET"),
            "Response" to message("{}").put("Code", 200),
        )
        app.openFixture(json("Rows" to JSONArray().put(row)), persist = true)
        sync {
            app.refresh()
            app.session = session
        }
    }

    private fun switchTo(title: String) {
        icon("切换会话")
        waitLabel("历史会话")
        tap(title)
        ui.waitUntil(5_000) { app.tab != WorkspaceTab.HISTORY }
    }

    @Test fun blankFollowsCurrentSessionAndReopensSentVersionsFromHistory() {
        capture()
        tap("重发")
        waitLabel(fixtureApp)
        ui.onNodeWithText("127.0.0.1", substring = true).assertDoesNotExist()
        tap("新建空白请求")
        ui.runOnIdle {
            val tab = app.repeater.active!!
            assertEquals(session, tab.workspace)
            assertEquals("", tab.request.url)
            assertNull(tab.source)
        }
        type("目标地址与参数", "$REPEATER_DEMO$path")
        tap("发送")
        waitLabel("记录到「$fixtureApp」")
        tap("取消")
        ui.runOnIdle { assertEquals(1, app.rows.count { it.str("Session") == session }) }
        send()
        tap("请求")
        type("参数值", "2")
        send()
        val runs = ui.runOnIdle { app.repeater.active!!.runs }
        ui.waitUntil(6_000) { app.saved.any { it.session == session && it.replays == 2 } }
        ui.runOnIdle {
            val sessionRows = app.rows.filter { it.str("Session") == session }
            assertEquals(3, sessionRows.size)
            val timeline = repeaterTimelines(sessionRows, session).single()
            assertEquals(runs, timeline.rows.map { it.str("ID") })
            assertEquals(runs.first(), timeline.source)
            assertEquals(2, sessionRows.count { it.isReplay() })
            assertEquals(runs.first(), timeline.latest.str("Parent"))
        }
        icon("关闭标签")
        waitLabel("重发请求")
        tap("全部重发")
        waitLabel("匹配 2 / 3 条")
        icon("返回")
        icon("切换会话")
        waitLabel(fixtureApp)
        ui.onNode(hasContentDescription("会话操作") and hasAnyAncestor(hasAnyDescendant(hasText(fixtureApp))))
            .performClick()
        tap("打开重发器")
        tap("2 次发送")
        ui.onNodeWithContentDescription("参数值").assertTextContains("2")
        ui.runOnIdle {
            val resumed = app.repeater.active!!
            assertEquals(runs, resumed.runs)
            assertEquals(runs.last(), resumed.result)
            assertEquals("$REPEATER_DEMO$path", resumed.original.url)
            assertFalse(resumed.hasUnsentEdits)
            assertFalse(resumed.sending)
        }
        icon("上一次发送")
        waitLabel("oak", true)
        icon("下一次发送")
        waitLabel("pine", true)
        ui.runOnIdle { assertEquals(3, app.rows.count { it.str("Session") == session }) }
    }

    @Test fun sessionSelectionRetainsTheLastTabAndDoesNotCreateNewOnes() {
        capture()
        val other = fixtureId()
        created.add(other)
        app.openFixture(json("Rows" to JSONArray().put(json(
            "ID" to fixtureId(), "Session" to other, "App" to "dev.example.other", "Source" to "本地 VPN",
            "At" to System.currentTimeMillis(), "State" to "已完成",
        ))))
        val detail = localDetail(id)
        sync {
            app.refresh()
            app.session = other
            val state = app.repeater
            assertTrue(state.open(detail))
            state.close(state.active!!)
            app.book.select("")
        }
        icon("切换会话")
        tap(fixtureApp)
        ui.waitUntil(5000) { app.personalSession == session && app.tab == WorkspaceTab.CAPTURE }
        ui.runOnIdle {
            assertEquals(session, app.repeater.workspace)
            assertEquals(other, app.session)
        }
        tap("重发")
        waitLabel("/echo")
        ui.runOnIdle {
            assertEquals(session, app.repeater.workspace)
            assertEquals(id, app.repeater.entries().single().row!!.str("ID"))
            assertNull(app.repeater.active)
            assertTrue(app.repeater.tabs.isEmpty())
        }
        tap("/echo")
        val opened = ui.runOnIdle { app.repeater.active!! }
        assertEquals(id, opened.source!!.id)
        icon("切换会话")
        tap(fixtureApp)
        ui.waitUntil(5000) { app.tab == WorkspaceTab.REPEATER }
        ui.runOnIdle {
            assertSame(opened, app.repeater.active)
            assertEquals(1, app.repeater.tabs.size)
            assertEquals(0, app.saved.single { it.session == session }.replays)
        }
    }

    private data class ArchiveIDs(val original: String, val older: String, val newer: String, val single: String)

    private fun archivedHistory(keepLatest: Boolean): ArchiveIDs {
        created.add(session)
        val group = fixtureId()
        val refs = ArchiveIDs(fixtureId(), fixtureId(), fixtureId(), fixtureId())
        val (original, older, newer, single) = refs
        val rows = JSONArray()
        val time = System.currentTimeMillis() - 1_000
        fun add(rowId: String, route: String, parent: String = "", tab: String = "") {
            rows.put(json(
                "Session" to session, "ID" to rowId, "App" to fixtureApp, "Parent" to parent, "RepeaterID" to tab,
                "Method" to "GET", "Protocol" to "HTTPS/1.1", "Source" to if (parent.isEmpty()) "本地 VPN" else "独立重放",
                "Host" to "demo.axiomcap.invalid", "Path" to route, "At" to time + rows.length(),
                "Code" to 200, "State" to "已完成", "CanReplay" to true,
                "Request" to message("").put("URL", "$REPEATER_DEMO$route").put("Method", "GET"),
                "Response" to message("""{"version":"body$route"}""").put("Code", 200),
            ))
        }
        add(id, "/marked")
        add(original, "/parent")
        add(older, "/first", original, group)
        if (!keepLatest) add(newer, "/second", original, group)
        add(single, "/one-shot", original)
        repeat(500) { add(fixtureId(), "/unrelated-$it") }
        if (keepLatest) add(newer, "/second", original, group)
        app.openFixture(json("Rows" to rows), persist = true)
        sync {
            app.refresh()
            app.reloadFiles()
            assertEquals(505, app.saved.single { it.session == session }.count)
            assertTrue(app.rows.none { it.str("ID") in setOf(id, original, older, single) })
            assertEquals(keepLatest, app.rows.any { it.str("ID") == newer })
            val saved = RepeaterSources(app)
            saved.add(session, RepeaterLink(id, fixtureId()))
            // The mixed case simulates a send from before source markers existed.
            if (!keepLatest) saved.add(session, RepeaterLink(original, group))
            app.book.select("")
        }
        icon("切换会话")
        tap(fixtureApp)
        ui.waitUntil(5000) { app.personalSession == session && app.tab == WorkspaceTab.CAPTURE }
        icon("打开重发器")
        waitLabel("2 次发送")
        return refs
    }

    @Test fun longSessionRestoresMarkedOriginalsAndHistoryBeyondTheLiveWindow() {
        val (original, older, newer, single) = archivedHistory(keepLatest = false)
        waitLabel("/marked")
        ui.onNodeWithText("/one-shot").assertDoesNotExist()
        ui.onNodeWithText("/unrelated-499").assertDoesNotExist()
        ui.runOnIdle {
            val state = app.repeater
            assertNull(state.active)
            assertTrue(state.tabs.isEmpty())
            assertEquals(2, state.entries().size)
            val archive = state.records.filter { it.archiveOnly }
            assertEquals(setOf(id, original, older, newer, single), archive.map { it.str("ID") }.toSet())
            assertTrue(archive.none { it.has("Request") || it.has("Response") })
        }
        tap("/marked")
        ui.onNodeWithContentDescription("目标地址与参数").assertTextContains("$REPEATER_DEMO/marked")
        ui.onNodeWithText("发送").assertIsDisplayed()
        tap("原始响应  200")
        waitLabel("body/marked", true)
        icon("关闭标签")
        tap("2 次发送")
        ui.onNodeWithContentDescription("目标地址与参数").assertTextContains("$REPEATER_DEMO/second")
        ui.onNodeWithText("发送").assertIsDisplayed()
        ui.runOnIdle {
            val state = app.repeater
            assertTrue(state.active!!.archivedSource)
            assertEquals(listOf(older, newer), state.active!!.runs)
            assertEquals(2, state.entries().size)
        }
        icon("上一次发送")
        waitLabel("body/first", true)
        tap("载入请求")
        ui.onNodeWithContentDescription("目标地址与参数").assertTextContains("$REPEATER_DEMO/first")
        tap("1 / 2")
        waitLabel("本标签发送历史")
        tap("全部发送历史")
        waitLabel("/one-shot")
        type("搜索重放路径、主机或状态码", "one-shot")
        ui.onNodeWithText("/first").assertDoesNotExist()
        tap("/one-shot")
        waitLabel("记录详情")
        tap("响应")
        waitLabel("body/one-shot", true)
        Espresso.pressBack()
        waitLabel("发送历史")
        ui.runOnIdle {
            assertTrue(app.rows.none { it.str("ID") in setOf(id, original, older, newer, single) })
            assertEquals(3, app.saved.single { it.session == session }.replays)
            app.book.select("")
            assertFalse(app.repeater.records.any { it.archiveOnly })
        }
        deleteFixture(app.recordings.root, session)
        sync {
            app.forgetSession(session)
            assertTrue(app.repeater.tabs.isEmpty())
            assertFalse(app.getSharedPreferences("repeater_sources", 0).contains(session))
        }
    }

    @Test fun historyMergesArchivedAndLiveSendsWithoutDuplicatingTheLatestResult() {
        val (original, older, newer) = archivedHistory(keepLatest = true)
        tap("2 次发送")
        ui.onNodeWithContentDescription("目标地址与参数").assertTextContains("$REPEATER_DEMO/second")
        ui.runOnIdle {
            val state = app.repeater
            val active = state.active!!
            assertTrue(active.archivedSource)
            assertEquals(2, state.entries().size)
            assertEquals(listOf(older, newer), active.runs)
            assertEquals(newer, active.result)
            assertFalse(state.records.single { it.str("ID") == newer }.archiveOnly)
            assertTrue(state.records.single { it.str("ID") == older }.archiveOnly)
            assertTrue(state.records.single { it.str("ID") == original }.archiveOnly)
        }
        icon("标签操作")
        tap("查看原记录")
        waitLabel("记录详情")
        tap("响应")
        waitLabel("body/parent", true)
        Espresso.pressBack()
        ui.onNodeWithContentDescription("目标地址与参数").assertTextContains("$REPEATER_DEMO/second")
        icon("上一次发送")
        waitLabel("body/first", true)
        ui.onNodeWithText("载入请求").assertIsDisplayed()
        icon("下一次发送")
        waitLabel("body/second", true)
        tap("请求")
        type("目标地址与参数", "$REPEATER_DEMO/items?page=2")
        send()
        waitLabel("pine", true)
        val third = ui.runOnIdle {
            val active = app.repeater.active!!
            assertEquals(3, active.runs.size)
            active.runs.last()
        }
        icon("关闭标签")
        waitLabel("3 次发送")
        ui.runOnIdle {
            val state = app.repeater
            assertEquals(2, state.entries().size)
            assertTrue(state.tabs.isEmpty())
            app.book.select("")
            assertFalse(state.records.any { it.archiveOnly })
            app.book.select(session)
            // A warm archive can finish before the selection returns. Switch
            // immediately and check what each workspace actually displays.
            assertEquals(session, state.workspace)
            app.book.select("")
        }
        ui.waitForIdle()
        ui.runOnIdle {
            assertEquals("", app.repeater.workspace)
            assertFalse(app.repeater.archive.loading)
            assertFalse(app.repeater.records.any { it.archiveOnly })
            assertTrue(app.repeater.entries().isEmpty())
            app.book.select(session)
        }
        ui.waitUntil(10_000) { !app.repeater.archive.loading }
        ui.runOnIdle {
            val state = app.repeater
            assertEquals("", state.archive.issue)
            assertEquals(session, state.workspace)
            assertNull(state.active)
            assertEquals(2, state.entries().size)
            val timeline = state.entries().mapNotNull { it.timeline }.single()
            assertEquals(listOf(older, newer, third), timeline.rows.map { it.str("ID") })
            assertTrue(timeline.rows.first().archiveOnly)
            assertFalse(timeline.latest.archiveOnly)
        }
    }

    @Test fun savedSourcesAreNotTruncatedAtTheWorkingSetLimit() {
        created.add(session)
        val ids = List(601) { fixtureId() }
        val time = System.currentTimeMillis() - ids.size
        val rows = ids.mapIndexed { index, key ->
            json("ID" to key, "Session" to session, "App" to fixtureApp, "Source" to "本地 VPN",
                "Method" to "GET", "State" to "已完成", "At" to time + index, "Path" to "/item/$index",
                "Request" to json("Method" to "GET", "URL" to "$REPEATER_DEMO/item/$index"))
        }
        app.openFixture(json("Rows" to JSONArray(rows)), persist = true)
        val previous = JSONArray(ids.take(500).map { json("id" to it, "group" to fixtureId()) })
        app.getSharedPreferences("repeater_sources", 0).edit().putString(session, previous.toString()).apply()
        sync {
            app.refresh()
            app.reloadFiles()
            RepeaterSources(app).add(session, RepeaterLink(ids.last(), fixtureId()))
            app.book.select(session)
        }
        ui.waitUntil(10_000) { !app.repeater.archive.loading }
        ui.runOnIdle {
            val state = app.repeater
            val entries = state.entries()
            assertEquals("", state.archive.issue)
            assertEquals(501, entries.size)
            assertEquals(listOf(ids.last()) + ids.take(500), entries.map { it.row!!.str("ID") })
            assertEquals(101, entries.count { it.row!!.archiveOnly })
            assertTrue(entries.all { it.timeline == null && it.tab == null })
            assertTrue(state.tabs.isEmpty())
        }
    }

    @Test fun temporaryWorkspaceKeepsEditsAndResultsOutOfTheRecordedSession() {
        capture()
        tap("重发")
        tap("新建空白请求")
        type("目标地址与参数", "$REPEATER_DEMO/echo?unsent=1")
        val captureTab = ui.runOnIdle { app.repeater.active!! }
        switchTo("临时工作区")
        newTestRequest()
        tap("发送")
        waitLabel("记录到「临时工作区」")
        tap("发送新请求")
        waitLabel("oak", true)
        val temp = ui.runOnIdle {
            val tab = app.repeater.active!!
            val ref = tab.source!!
            created.add(ref.session)
            assertNotEquals(session, ref.session)
            assertTrue(app.rows.single(ref::matches).optBoolean("RepeaterTemporary"))
            assertEquals(1, app.rows.count { it.str("Session") == session })
            assertEquals(listOf(tab), app.repeater.visibleTabs)
            assertTrue(app.saved.none { it.session == ref.session })
            tab
        }
        switchTo(fixtureApp)
        ui.runOnIdle {
            assertSame(captureTab, app.repeater.active)
            assertTrue(captureTab.hasUnsentEdits)
            assertNull(captureTab.source)
            assertEquals("$REPEATER_DEMO/echo?unsent=1", captureTab.request.url)
        }
        switchTo("临时工作区")
        ui.runOnIdle {
            assertSame(temp, app.repeater.active)
            assertEquals(1, temp.runs.size)
            assertEquals(0, app.saved.single { it.session == session }.replays)
        }
        deleteFixture(app.recordings.root, session)
        sync { app.forgetSession(session) }
        ui.runOnIdle { assertEquals(listOf(temp), app.repeater.tabs.toList()) }
    }

    @Test fun copiedTabsWithSameOriginRestoreSeparateTimelinesWithoutSending() {
        LocalOrigin().use { server ->
            seed(server.port)
            type("参数值", "2")
            send()
            icon("标签操作")
            tap("复制标签")
            type("参数值", "3")
            send()
            val timelines = ui.runOnIdle {
                val state = app.repeater
                val history = repeaterTimelines(app.rows, session)
                assertEquals(2, history.size)
                assertEquals(setOf(id), history.map { it.source }.toSet())
                assertEquals(2, history.map { it.group }.distinct().size)
                assertEquals(2, state.entries().size)
                state.tabs.toList().forEach { state.close(it) }
                assertEquals(history.toSet(), state.entries().map { it.timeline }.toSet())
                history
            }
            sync {
                for (timeline in timelines) {
                    assertTrue(app.repeater.resume(timeline))
                    val tab = app.repeater.active!!
                    assertEquals(timeline.group, tab.group)
                    assertEquals(listOf(timeline.latest.str("ID")), tab.runs)
                    assertTrue(tab.request.url.endsWith(timeline.latest.str("Path")))
                    assertTrue(app.repeater.resume(timeline))
                    assertSame(tab, app.repeater.active)
                }
            }
            ui.runOnIdle {
                assertEquals(2, app.repeater.tabs.size)
                assertEquals(listOf("/items?page=2", "/items?page=3"), server.requests.toList())
            }
        }
    }

    @Test fun missingSourceKeepsOnlyTheSelectedTabsRecordedVersions() {
        created.add(session)
        val selected = fixtureId()
        val next = fixtureId()
        val rows = JSONArray()
        val time = System.currentTimeMillis()
        val runs = List(3) { fixtureId() }
        for ((n, key) in listOf(selected, next, selected).withIndex()) {
            val route = "/echo?version=$n"
            rows.put(json(
                "Session" to session, "ID" to runs[n], "Parent" to id, "RepeaterID" to key,
                "Method" to "GET", "Protocol" to "HTTPS/1.1", "Source" to "独立重放",
                "Host" to "demo.axiomcap.invalid", "Path" to route, "At" to time + n,
                "Code" to 200, "State" to "已完成", "CanReplay" to true,
                "Request" to message("").put("URL", "$REPEATER_DEMO$route").put("Method", "GET"),
                "Response" to message("""{"version":$n}""").put("Code", 200),
            ))
        }
        app.openFixture(json("Rows" to rows))
        sync {
            app.refresh()
            val state = app.repeater
            app.book.select(session)
            app.tab = WorkspaceTab.REPEATER
            val history = repeaterTimelines(app.rows, session).single { it.group == selected }
            assertTrue(state.resume(history))
            val tab = state.active!!
            assertEquals(listOf(runs[0], runs[2]), tab.runs)
            assertEquals(runs[2], tab.result)
            assertTrue(state.resume(history))
            assertSame(tab, state.active)
        }
        ui.onNodeWithContentDescription("目标地址与参数").assertTextContains("$REPEATER_DEMO/echo?version=2")
        ui.onNodeWithText("发送").assertIsDisplayed()
        icon("上一次发送")
        waitLabel("响应正文")
        ui.runOnIdle {
            assertEquals(runs[0], app.repeater.active!!.result)
            assertEquals(3, app.rows.count { it.str("Session") == session })
        }
    }

    @Test fun overviewContainsOnlyAddedRequestsAndClosingDiscardsUnsentChanges() {
        capture()
        tap("重发")
        waitLabel("暂无重发请求")
        ui.onNodeWithText("最近请求").assertDoesNotExist()
        ui.onNodeWithText("/echo").assertDoesNotExist()
        ui.onNodeWithText("试用离线示例").assertDoesNotExist()
        ui.onNodeWithContentDescription("新建重发标签").assertDoesNotExist()
        ui.onNodeWithContentDescription("草稿与发送历史").assertDoesNotExist()
        ui.onNodeWithContentDescription("更多操作").assertHasClickAction()
        tap("从记录选择")
        waitLabel("/echo")
        Espresso.pressBack()
        waitLabel("暂无重发请求")
        ui.onNodeWithText("/echo").assertDoesNotExist()
        tap("从记录选择")
        tap("/echo")
        waitLabel("请求")
        ui.onNodeWithContentDescription("新建重发标签").assertDoesNotExist()
        ui.onNodeWithContentDescription("草稿与发送历史").assertDoesNotExist()
        type("目标地址与参数", "$REPEATER_DEMO/changed")
        val live = ui.runOnIdle { app.repeater.active!! }
        icon("返回重发列表")
        waitLabel("草稿")
        tap("/echo")
        ui.runOnIdle {
            assertSame(live, app.repeater.active)
            assertEquals("$REPEATER_DEMO/changed", live.request.url)
            assertEquals(1, app.repeater.entries().size)
        }
        icon("关闭标签")
        tap("关闭标签")
        waitLabel("未发送")
        ui.activityRule.scenario.recreate()
        waitLabel("重发请求")
        ui.runOnIdle {
            assertTrue(app.repeater.tabs.isEmpty())
            val fresh = RepeaterState(app)
            app.book.select(session)
            assertEquals(id, fresh.entries().single().row!!.str("ID"))
            assertEquals(0, app.saved.single { it.session == session }.replays)
            val prefs = app.getSharedPreferences("repeater_sources", 0)
            val entry = JSONArray(prefs.getString(session, null)).objects().single()
            assertEquals(setOf("id", "group"), entry.keys().asSequence().toSet())
            assertEquals(id, entry.str("id"))
            assertEquals(live.group, entry.str("group"))
        }
        tap("/echo")
        ui.onNodeWithContentDescription("目标地址与参数").assertTextContains("$REPEATER_DEMO/echo")
        ui.runOnIdle {
            val tab = app.repeater.active!!
            assertNotSame(live, tab)
            assertFalse(tab.hasUnsentEdits)
            assertTrue(tab.runs.isEmpty())
            assertEquals(1, app.rows.count { it.str("Session") == session })
        }
        icon("关闭标签")
        waitLabel("未发送")
        deleteFixture(app.recordings.root, session)
        sync {
            app.forgetSession(session)
            assertFalse(app.getSharedPreferences("repeater_sources", 0).contains(session))
            assertTrue(app.repeater.entries().isEmpty())
        }
    }

    @Test fun sendingTheSameOriginalToAnotherTabDoesNotHideTheUnsentEntry() {
        capture()
        val detail = localDetail(id)
        ui.runOnIdle {
            assertTrue(app.repeater.open(detail))
            app.tab = WorkspaceTab.REPEATER
        }
        type("目标地址与参数", "$REPEATER_DEMO/echo?confirmed")
        send()
        icon("关闭标签")
        waitLabel("1 次发送")
        ui.runOnIdle {
            val state = app.repeater
            assertEquals(1, state.entries().size)
            assertTrue(state.open(detail))
            val next = state.active!!
            next.edit(next.request.copy(url = "$REPEATER_DEMO/do-not-keep"))
            state.close(next)
            val entries = state.entries()
            assertEquals(2, entries.size)
            assertEquals(id, entries.single { it.timeline == null }.row!!.str("ID"))
            assertEquals("/echo?confirmed", entries.single { it.timeline != null }.row!!.str("Path"))
        }
        tap("未发送")
        ui.onNodeWithContentDescription("目标地址与参数").assertTextContains("$REPEATER_DEMO/echo")
        ui.runOnIdle { assertTrue(app.repeater.active!!.runs.isEmpty()) }
    }

    @Test fun backRetainsOpenBlankButClosingItCreatesNoRecord() {
        capture()
        tap("重发")
        tap("新建空白请求")
        type("目标地址与参数", "$REPEATER_DEMO/temporary")
        Espresso.pressBack()
        waitLabel("重发请求")
        tap("/temporary")
        ui.onNodeWithContentDescription("目标地址与参数").assertTextContains("$REPEATER_DEMO/temporary")
        icon("关闭标签")
        tap("关闭标签")
        waitLabel("暂无重发请求")
        ui.runOnIdle {
            assertTrue(app.repeater.entries().isEmpty())
            assertFalse(app.getSharedPreferences("repeater_sources", 0).contains(session))
        }
    }

    @Test fun copiedTabKeepsEditsAndComparesItsOwnSend() {
        tap("重发")
        newTestRequest()
        send()
        waitLabel("oak", true)
        ui.runOnIdle {
            val tab = app.repeater.active!!
            created.add(tab.source!!.session)
            assertEquals("$REPEATER_DEMO/items?page=1", tab.original.url)
            assertTrue(app.rows.single(tab.source!!::matches).str("IP").isBlank())
        }
        tap("请求")
        type("参数值", "2")
        icon("标签操作")
        ui.onNodeWithText("另存为命名副本").assertDoesNotExist()
        tap("复制标签")
        waitLabel("请求")
        ui.onNodeWithContentDescription("参数值").assertTextContains("2")
        ui.runOnIdle {
            assertEquals(2, app.repeater.tabs.size)
            assertTrue(app.repeater.active!!.runs.isEmpty())
            assertEquals(1, app.repeater.tabs.first().runs.size)
        }
        send()
        waitLabel("pine", true)
        tap("对比原记录")
        waitLabel("items[1]")
        tap("完成")
    }

    @Test fun externalRecordWithAuthHeadersIsEditableAndCanRetargetAndSend() {
        created.add(session)
        val request = message("").put("URL", "https://shop.example.test$path").put("Method", "GET")
            .put("Headers", json("Cookie" to JSONArray().put("sid=abc"), "Authorization" to JSONArray().put("Bearer demo")))
        val row = json(
            "ID" to id, "Session" to session, "Source" to "本地 VPN",
            "State" to "已完成", "Host" to "shop.example.test", "Path" to path, "Method" to "GET",
            "Protocol" to "HTTPS/1.1", "At" to System.currentTimeMillis(), "Duration" to 20,
            "Code" to 200, "CanReplay" to true, "Request" to request,
            "Response" to message("""{"items":["item-1"]}""").put("Code", 200),
            "Delivered" to message("""{"items":["display-1"]}""").put("Code", 200),
        )
        app.openFixture(json("Rows" to JSONArray().put(row)))
        sync { app.refresh(); app.book.select(session, WorkspaceTab.CAPTURE) }
        tap("重发")
        tap("从记录选择")
        tap(path)
        waitLabel("请求")
        ui.onNodeWithContentDescription("目标地址与参数").assertTextContains("https://shop.example.test$path")
        ui.onNodeWithText("发送").assertIsDisplayed()
        ui.onNodeWithText("只读", substring = true).assertDoesNotExist()
        tap("原始响应  200")
        waitLabel("item-1", true)
        tap("实际交付")
        waitLabel("display-1", true)
        tap("上游响应")
        waitLabel("item-1", true)
        tap("请求")
        type("目标地址与参数", "$REPEATER_DEMO/items?page=2")
        tap("发送")
        waitLabel("目标已更改", true)
        tap("发送新请求")
        ui.waitUntil(10_000) { app.repeater.active?.let { !it.sending && it.result != null && it.response } == true }
        waitLabel("pine", true)
        tap("对比原记录")
        waitLabel("items[0]")
        tap("完成")
        ui.runOnIdle { assertEquals(2, app.rows.count { it.str("Session") == session }) }
    }

    @Test fun standaloneRequestsAllowExternalUrlsAndAuthHeadersAndRejectInvalidUrls() {
        tap("重发")
        tap("新建空白请求")
        type("目标地址与参数", "https://example.test:65536/items")
        tap("发送")
        waitLabel("端口范围为 1 到 65535", true)
        ui.onNodeWithText("发送新请求").assertDoesNotExist()
        type("目标地址与参数", "https://example.test/items")
        tap("请求头")
        type("编辑请求头", "Cookie: synthetic\nAuthorization: Bearer test")
        tap("发送")
        waitLabel("发送新请求")
        tap("取消")
        type("编辑请求头", "Upgrade: websocket")
        tap("发送")
        waitLabel("不支持发送协议升级请求", true)
        ui.onNodeWithText("发送新请求").assertDoesNotExist()
        ui.runOnIdle {
            val tab = app.repeater.active!!
            assertTrue(tab.runs.isEmpty())
            assertNull(tab.source)
        }
    }

    @Test fun formAndRawViewsKeepTheSameOfflineRequest() {
        tap("重发")
        tap("新建空白请求")
        type("方法", "POST")
        type("目标地址与参数", "$REPEATER_DEMO/echo?x=1&x=2&flag")
        tap("请求头")
        type("编辑请求头", "Content-Type: $FORM_TYPE; charset=UTF-8\nX-Region: en\nX-Region: zh")
        tap("正文")
        type("编辑正文", "label=oak")
        tap("参数")
        ui.onNodeWithContentDescription("表单值").performScrollTo()
        type("表单值", "pine + fir")
        tap("原文")
        val content = "label=pine+%2B+fir"
        ui.onNodeWithContentDescription("编辑请求原文").assertTextContains(content, substring = true)
        send()
        val ref = ui.runOnIdle { app.repeater.active!!.source!! }
        created.add(ref.session)
        val detail = localDetail(ref.id)
        val request = detail.getJSONObject("Request")
        assertEquals("POST", request.str("Method"))
        assertEquals("$REPEATER_DEMO/echo?x=1&x=2&flag", request.str("URL"))
        assertEquals(content, request.body().text())
        val regions = request.getJSONObject("Headers").getJSONArray("X-Region")
        assertEquals(listOf("en", "zh"), List(regions.length(), regions::getString))
        val response = Json(detail.getJSONObject("Response").body().decodeToString())
        assertEquals(content, response.str("body"))
        val repeated = response.getJSONObject("query").getJSONArray("x")
        assertEquals(listOf("1", "2"), List(repeated.length(), repeated::getString))
        tap("请求")
        tap("参数")
        ui.onNodeWithContentDescription("表单值").assertTextContains("pine + fir")
    }

    @Test fun fullScreenRawEditorRejectsOversizedPasteAndKeepsTheLastText() {
        tap("重发")
        newTestRequest()
        tap("原文")
        icon("全屏编辑")
        waitLabel("编辑请求原文")
        val sheet = hasAnyAncestor(isDialog())
        val area = ui.onNode(hasContentDescription("编辑请求原文") and sheet)
        val before = ui.runOnIdle { app.repeater.active!!.raw!! }
        area.performTextReplacement("字".repeat(90_000))
        ui.onNode(hasText("已保留上次输入", substring = true) and sheet).assertIsDisplayed()
        area.assertTextContains(before)
        val after = before.replace("page=1", "page=2")
        area.performTextReplacement(after)
        Espresso.closeSoftKeyboard()
        tap("完成")
        tap("参数")
        ui.onNodeWithContentDescription("参数值").assertTextContains("2")
        ui.runOnIdle {
            assertTrue(app.repeater.active!!.runs.isEmpty())
            assertTrue(app.repeater.active!!.issue.isEmpty())
        }
    }

    @Test fun pickerFindsImportedSampleAndOpensEditableRepeaterTab() {
        created.add(session)
        val route = "/offline-inventory?item=37"
        val request = message("").put("URL", "https://shop.example.test$route").put("Method", "GET")
        val row = json(
            "ID" to id, "Session" to session, "Source" to HAR_SOURCE, "State" to "已完成",
            "Method" to "GET", "Host" to "shop.example.test", "Path" to route, "Port" to 443,
            "Protocol" to "HTTPS/1.1", "At" to System.currentTimeMillis(), "Duration" to 8,
            "CanReplay" to false, "ReadOnly" to true, "Request" to request,
            "Code" to 200, "Response" to message("""{"item":"pencil"}""").put("Code", 200),
        )
        app.openFixture(json("Rows" to JSONArray().put(row)))
        sync { app.refresh() }
        // No current session. The temporary workspace must not expose other sessions.
        tap("重发")
        ui.onNodeWithText(route).assertDoesNotExist()
        tap("从记录选择")
        ui.onNodeWithText(route).assertDoesNotExist()
        Espresso.pressBack()
        sync { app.book.open(session, WorkspaceTab.REPEATER) }
        ui.runOnIdle { assertEquals(session, app.repeater.workspace) }
        tap("从记录选择")
        waitLabel(route)
        ui.onNodeWithText("只读").assertDoesNotExist()
        type("搜索主机、方法或路径", "nothing-here")
        waitLabel("没有匹配的请求", true)
        type("搜索主机、方法或路径", "offline-inventory")
        ui.onNode(hasText(route) and hasAnyAncestor(isDialog())).performScrollTo().performClick()
        ui.onNodeWithContentDescription("目标地址与参数").assertTextContains("https://shop.example.test$route")
        ui.onNodeWithText("发送").assertIsDisplayed()
        tap("原始响应  200")
        waitLabel("pencil", true)
        tap("请求")
        type("目标地址与参数", "$REPEATER_DEMO/items?page=1")
        send()
        waitLabel("oak", true)
        ui.runOnIdle { assertEquals(2, app.rows.count { it.str("Session") == session }) }
    }

    @Test fun stopWhileWaitingAfterRotationDoesNotSubmitAgain() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            seed(server.localPort)
            tap("发送")
            tap("发送新请求")
            server.accept().use { pending ->
                pending.soTimeout = 5_000
                assertTrue(pending.getInputStream().bufferedReader().readLine().contains(path))
                ui.waitUntil(5_000) { app.repeater.active?.result != null }
                // Wait for the confirmation sheet to return focus before recreating its host.
                val host = ui.activity
                ui.waitUntil(5_000) { ui.runOnUiThread { host.hasWindowFocus() } }
                ui.activityRule.scenario.recreate()
                waitLabel("停止等待")
                tap("请求")
                type("参数值", "2")
                tap("停止等待")
                ui.waitUntil(8_000) { app.repeater.active?.sending == false }
                ui.onNodeWithContentDescription("参数值").assertTextContains("2")
                ui.runOnIdle {
                    val tab = app.repeater.active!!
                    assertEquals(1, tab.runs.size)
                    assertTrue(tab.hasUnsentEdits)
                    val reply = app.rows.single { it.str("Parent") == id }
                    assertEquals("重放失败", reply.str("State"))
                    assertEquals("已停止等待响应", reply.str("Note"))
                }
            }
        }
    }

    @Test fun pendingRequestCompletesInItsOwnTabWhileAnOfflineTabIsActive() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 8_000
            seed(server.localPort)
            val first = ui.runOnIdle { app.repeater.active!! }
            tap("发送")
            tap("发送新请求")
            server.accept().use { pending ->
                pending.soTimeout = 8_000
                val input = pending.getInputStream().bufferedReader()
                assertTrue(input.readLine().contains(path))
                while (!input.readLine().isNullOrEmpty()) { /* Drain headers. */ }
                ui.waitUntil(5_000) { first.sending && first.result != null }
                icon("返回重发列表")
                newTestRequest()
                type("参数值", "2")
                send()
                waitLabel("pine", true)
                val second = ui.runOnIdle { app.repeater.active!! }
                created.add(second.source!!.session)
                assertNotSame(first, second)
                assertTrue(first.sending)
                pending.getOutputStream().write(
                    "HTTP/1.1 200 OK\r\nContent-Length: 5\r\nContent-Type: text/plain\r\n\r\nfirst".toByteArray()
                )
                ui.waitUntil(8_000) { !first.sending }
                ui.runOnIdle {
                    assertSame(second, app.repeater.active)
                    assertEquals(1, first.runs.size)
                    assertEquals(1, second.runs.size)
                    assertNotEquals(first.result, second.result)
                    assertEquals(session, first.source!!.session)
                    assertEquals(session, second.source!!.session)
                    assertNotEquals(first.group, second.group)
                    assertEquals(2, repeaterTimelines(app.rows, session).size)
                    app.repeater.select(first)
                }
                waitLabel("first", true)
                ui.runOnIdle { app.repeater.select(second) }
                waitLabel("pine", true)
            }
        }
    }

    @Test fun oneShotEditorCanMoveUnsentChangesIntoANewTab() {
        LocalOrigin().use { server ->
            seed(server.port, openTab = false)
            tap("重放")
            waitLabel("带入当前编辑")
            type("参数值", "2")
            tap("发送到重发器")
            waitLabel("请求")
            ui.onNodeWithContentDescription("参数值").assertTextContains("2")
            ui.runOnIdle {
                val tab = app.repeater.active!!
                assertTrue(tab.hasUnsentEdits)
                assertTrue(tab.original.url.endsWith(path))
                assertTrue(tab.runs.isEmpty())
                assertTrue(server.requests.isEmpty())
            }
            send()
            waitLabel("pine", true)
            assertEquals(listOf("/items?page=2"), server.requests.toList())
            assertTrue(localDetail(id).getJSONObject("Request").str("URL").endsWith(path))
        }
    }

    @Test fun editResendBrowseRestoreAndCompareWithoutLeavingTheTab() {
        LocalOrigin().use { server ->
            seed(server.port)
            tap("原始响应  200")
            waitLabel("oak", true)
            ui.runOnIdle { assertTrue(app.repeater.active!!.runs.isEmpty()) }
            tap("请求")
            type("参数值", "2")
            tap("发送")
            tap("取消")
            assertTrue(server.requests.isEmpty())
            send()
            waitLabel("pine", true)
            tap("请求")
            type("参数值", "3")
            send()
            waitLabel("第 2 次")
            ui.runOnIdle {
                assertEquals(WorkspaceTab.REPEATER, app.tab)
                assertEquals("", app.selected)
                assertEquals("", app.personalSession)
                val tab = app.repeater.active!!
                assertEquals(2, tab.runs.size)
                assertEquals(tab.runs.toSet(), app.rows.filter { it.str("Parent") == id }.map { it.str("ID") }.toSet())
            }
            tap("对比上次")
            waitLabel("记录对比")
            waitLabel("items[1]")
            tap("完成")
            tap("请求")
            type("参数值", "4")
            icon("上一次发送")
            waitLabel("第 1 次")
            tap("请求")
            ui.onNodeWithContentDescription("参数值").assertTextContains("4")
            tap("响应  200")
            tap("载入请求")
            tap("载入")
            ui.onNodeWithContentDescription("参数值").assertTextContains("2")
            assertEquals(listOf("/items?page=2", "/items?page=3"), server.requests.toList())
            assertTrue(localDetail(id).getJSONObject("Request").str("URL").endsWith(path))
        }
    }

    @Test fun standaloneRawRequestCreatesOnlyOneSessionOnConfirmation() {
        LocalOrigin().use { server ->
            tap("重发")
            tap("新建空白请求")
            tap("原文")
            tap("HTTP")
            type("编辑请求原文", "GET /items?page=2 HTTP/1.1\nHost: 127.0.0.1:${server.port}\nX-Test: A\nX-Test: B\n\n")
            tap("发送")
            tap("取消")
            assertTrue(server.requests.isEmpty())
            ui.runOnIdle { assertNull(app.repeater.active!!.source) }
            send()
            ui.runOnIdle {
                val tab = app.repeater.active!!
                val ref = tab.source!!
                created.add(ref.session)
                assertEquals(ref.id, tab.result)
                val row = app.rows.single(ref::matches)
                assertEquals("重发器", row.str("Source"))
                assertTrue(row.str("Parent").isEmpty())
                assertNotEquals(app.session, ref.session)
            }
            tap("请求")
            tap("参数")
            type("参数值", "1")
            send()
            assertEquals(listOf("/items?page=2", path), server.requests.toList())
            ui.runOnIdle {
                val tab = app.repeater.active!!
                val rows = app.rows.filter { it.str("Session") == tab.source!!.session }
                assertEquals(2, rows.size)
                assertEquals(tab.source!!.id, rows.single { it.str("ID") == tab.result }.str("Parent"))
            }
        }
    }

    @Test fun copiesKeepEvenInvalidEditsAcrossNavigationAndRotation() {
        LocalOrigin().use { server ->
            seed(server.port)
            type("参数值", "2")
            icon("标签操作")
            tap("复制标签")
            icon("标签操作")
            tap("重命名标签")
            type("标签名称", "副本")
            tap("保存名称")
            tap("原文")
            type("编辑请求原文", "GET /unfinished")
            tap("发送")
            waitLabel("空行", true)
            tap("工具")
            tap("重发")
            waitLabel("副本")
            ui.activityRule.scenario.recreate()
            waitLabel("副本")
            ui.onNodeWithContentDescription("编辑请求原文").assertTextContains("GET /unfinished")
            tap("/items")
            ui.onNodeWithContentDescription("参数值").assertTextContains("2")
            tap("副本")
            icon("关闭标签")
            tap("关闭标签")
            ui.runOnIdle { assertEquals(1, app.repeater.tabs.size) }
            deleteFixture(app.recordings.root, session)
            sync { app.refresh() }
            ui.runOnIdle {
                assertTrue(app.repeater.tabs.isEmpty())
                assertNull(app.repeater.active)
            }
            assertTrue(server.requests.isEmpty())
        }
    }

    @Test fun searchLimitsAndStaleReviewDoNotSubmit() {
        assertEquals(Feature.REPEATER, findFeatures("Repeater").first())
        assertEquals(Feature.REPEATER, findFeatures("重发").first())
        LocalOrigin().use { server ->
            seed(server.port)
            sync {
                val state = app.repeater
                val tab = state.active!!
                val review = state.review(tab)
                tab.edit(tab.request.copy(url = tab.request.url + "&changed"))
                state.send(tab, review)
                assertFalse(tab.sending)
                assertTrue(tab.issue.isNotEmpty())
                repeat(REPEATER_LIMIT - 1) { assertTrue(state.duplicate(tab)) }
                assertFalse(state.blank())
                assertEquals(REPEATER_LIMIT, state.tabs.size)
                assertEquals(REPEATER_LIMIT, state.tabs.map { it.number }.distinct().size)
                assertTrue(state.tabs.all { it.runs.isEmpty() })
                assertTrue(server.requests.isEmpty())
            }
        }
    }
}
