package dev.axiomcap

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.test.StandardTestDispatcher
import org.json.JSONArray
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith

// All flows use bundled, offline data. No service is started or request sent.
@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalTestApi::class)
class SessionBookTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>(effectContext = StandardTestDispatcher())
    private val app get() = ui.activity.application as CapApp
    private val ids = mutableSetOf<String>()

    private fun sample(): String {
        val id = app.importShopFixture()
        ids += id
        runBlocking(Dispatchers.Main) {
            app.refresh()
            app.reloadFiles()
        }
        return id
    }

    private fun open(id: String, target: WorkspaceTab? = null) {
        runBlocking(Dispatchers.Main) { app.book.open(id, target) }
        ui.runOnIdle {
            assertEquals(id, app.personalSession)
            assertEquals(id, app.repeater.workspace)
            assertEquals(id, app.viewedSession)
        }
    }

    private fun node(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        ui.waitUntil(8000) { ui.onAllNodes(matcher).fetchSemanticsNodes(false).isNotEmpty() }
        return ui.onNode(matcher)
    }
    private fun tap(label: String) = node(hasText(label)).performClick()
    private fun switch() = node(hasContentDescription("切换会话")).performClick()
    private fun journal(id: String) = runBlocking { SessionJournal(app).read(id) }
    private fun file(id: String) = File(app.noBackupFilesDir, "session-views/" + UUID.nameUUIDFromBytes(id.toByteArray()))
    private fun delete(id: String) {
        deleteFixture(app.recordings.root, id)
        runBlocking(Dispatchers.Main) { app.forgetSession(id) }
        ids -= id
    }

    @After fun clean() {
        ui.runOnIdle {
            app.selected = ""
            app.book.followCapture()
            app.tab = WorkspaceTab.CAPTURE
        }
        for (id in ids.toList()) delete(id)
    }

    @Test fun startupOpensLastSessionOnCaptureAndKeepsItsFilters() {
        val id = sample()
        val data = ui.runOnIdle {
            app.book.select(id, WorkspaceTab.CAPTURE)
            app.filter = RecordFilter(query = "cart")
            SessionView().apply { page = WorkspaceTab.ANALYSIS }.snapshot(app, id).toString()
        }
        runBlocking { SessionJournal(app).write(id, data) }
        val fresh = SessionBook(app)
        val queue = app.openQueue
        try {
            runBlocking(Dispatchers.Main) {
                app.filter = RecordFilter()
                app.openQueue = 0
                fresh.restoreLast()
            }
            ui.runOnIdle {
                assertEquals(id, fresh.id)
                assertEquals(WorkspaceTab.CAPTURE, app.tab)
                assertEquals("cart", app.filter.query)
            }
        } finally {
            runBlocking(Dispatchers.Main) {
                fresh.view(id).writer?.cancelAndJoin()
                app.openQueue = queue
            }
        }
    }

    @Test fun returningFromTheSessionManagerRestoresTheRightEditorAndAnalysis() {
        val a = sample()
        val b = sample()
        open(a)
        val first = ui.runOnIdle {
            app.book.rename(a, "库存 A")
            app.filter = RecordFilter(query = "cart")
            app.book.current.analysis.search = "preview"
            assertTrue(app.repeater.blank())
            app.tab = WorkspaceTab.REPEATER
            app.repeater.active!!.apply { edit(request.copy(url = "https://a.invalid/draft")) }
        }
        open(b, WorkspaceTab.ANALYSIS)
        ui.runOnIdle {
            app.book.rename(b, "库存 B")
            assertEquals("", app.filter.query)
            assertEquals("", app.book.current.analysis.search)
            assertNull(app.repeater.active)
            app.analysisTab = AnalysisTab.DATA
            app.filter = RecordFilter(query = "orders")
        }
        switch()
        tap("库存 A")
        node(hasContentDescription("目标地址与参数")).assertTextContains("https://a.invalid/draft")
        ui.activityRule.scenario.recreate()
        ui.runOnIdle {
            assertSame(first, app.repeater.active)
            assertEquals(a, app.personalSession)
            assertEquals("cart", app.filter.query)
        }
        tap("分析")
        node(hasContentDescription("搜索域名、路径或字段")).assertTextContains("preview")
        switch()
        tap("库存 B")
        node(hasText("字段索引"))
        ui.runOnIdle {
            assertEquals("orders", app.filter.query)
            assertNull(app.repeater.active)
            assertTrue(app.repeater.visibleTabs.isEmpty())
        }
        ui.waitUntil(8000) { journal(a)?.getJSONArray("tabs")?.length() == 1 }
        // A fresh manager only has the count until the journal is opened.
        val fresh = SessionBook(app)
        ui.waitUntil(5000) { fresh.draftCount(a) == 1 }
        assertEquals(0, fresh.draftCount(b))
        val state = journal(a)!!
        assertEquals(first.group, state.str("focus"))
        assertEquals("cart", state.getJSONObject("filter").str("Query"))
        assertFalse(file(a).readBytes().decodeToString().contains("a.invalid"))
        delete(a)
        assertFalse(file(a).exists())
        assertEquals(0, fresh.draftCount(a))
        ui.runOnIdle {
            assertEquals(b, app.personalSession)
            assertEquals("orders", app.filter.query)
        }
    }

    @Test fun originalsReopenByIdWithUnsentEditsAndMissingOnesStayPending() {
        val id = sample()
        val row = app.rows.first { it.str("Session") == id && it.str("Path") == "/v2/cart/preview" }
        val ref = row.str("ID")
        val source = localDetail(ref).getJSONObject("Request").repeaterRequest(archived = true)
        val draft = RepeaterTab(1, RepeaterSource(id, ref), "HTTP/1.1", source, source,
            history = listOf(fixtureId()), archivedSource = true)
        draft.edit(source.copy(url = "https://changed.invalid/cart"))
        val data = ui.runOnIdle {
            SessionView().apply {
                page = WorkspaceTab.REPEATER
                analysis.search = "cart"
                analysisTab = AnalysisTab.DATA
                scroll = 3 to 10
            }.snapshot(app, id)
        }
        val saved = draft.draft()
        assertFalse(saved.has("headers"))
        assertFalse(saved.has("body"))
        val missing = saved.copy().put("source", fixtureId()).put("group", fixtureId())
        data.put("tabs", JSONArray().put(saved).put(missing)).put("focus", draft.group)
        runBlocking { SessionJournal(app).write(id, data.toString()) }
        open(id)
        ui.runOnIdle {
            val restored = app.repeater.active!!
            assertEquals(draft.request, restored.request)
            assertEquals(source, restored.original)
            assertTrue(restored.hasUnsentEdits)
            assertEquals("cart", app.book.current.analysis.search)
            assertEquals(3 to 10, app.book.current.scroll)
            assertEquals(missing.str("source"), app.book.current.waiting.single().str("source"))
            assertEquals(1, app.repeater.visibleTabs.size)
            assertTrue(app.viewedRows.none { it.isReplay() })
            app.repeater.overview()
        }
        node(hasText("1 个标签未恢复", substring = true))
        tap("分析")
        node(hasText("字段索引"))
        tap("接口")
        tap("/v2/cart/preview")
        tap("关联重发")
        tap("草稿")
        node(hasContentDescription("目标地址与参数")).assertTextContains("https://changed.invalid/cart")
        ui.runOnIdle { assertEquals(draft.group, app.repeater.active?.group) }
    }

    @Test fun unreadableWorkspaceIsPreservedAndDoesNotBlockAccessToTheRecording() {
        val id = sample()
        val broken = byteArrayOf(1, 2, 3, 4)
        file(id).apply { parentFile!!.mkdirs(); writeBytes(broken) }
        open(id)
        ui.runOnIdle {
            assertTrue(app.book.current.unreadable)
            assertTrue(app.viewedRows.isNotEmpty())
            assertNull(app.book.current.writer)
            assertArrayEquals(broken, file(id).readBytes())
        }
    }

    @Test fun aBackgroundRecordingDoesNotChangeTheReaderOrItsRuleHistory() {
        val a = sample()
        val b = sample()
        open(b, WorkspaceTab.ANALYSIS)
        val original = app.session
        val mode = app.mode
        val frozen = app.frozenIds
        try {
            ui.runOnIdle {
                app.book.rename(a, "前台采集")
                app.book.rename(b, "回看样本")
                app.filter = RecordFilter(query = "cart")
                app.session = a
                app.mode = "debug"
                app.frozenIds = app.rows.filter { it.str("Session") == a }
                    .take(1).map { it.str("ID") }.toSet()
                app.book.started(a, remote = true)
                assertEquals(b, app.personalSession)
                assertEquals(WorkspaceTab.ANALYSIS, app.tab)
                assertEquals(6, app.visibleSource.size)
                assertTrue(app.book.current.snapshots.isEmpty())
                assertEquals(1, app.book.view(a).snapshots.size)
            }
            tap("重发")
            node(hasText("回看样本"))
            tap("返回抓包")
            node(hasText("前台采集"))
            ui.runOnIdle {
                assertEquals(a, app.personalSession)
                assertEquals(1, app.visibleSource.size)
                assertEquals("", app.filter.query)
                assertEquals(WorkspaceTab.CAPTURE, app.tab)
            }
            switch()
            tap("回看样本")
            node(hasText("返回抓包"))
            ui.runOnIdle {
                assertEquals(WorkspaceTab.REPEATER, app.tab)
                assertEquals("cart", app.filter.query)
                assertEquals(a, app.session)
                assertEquals(b, app.repeater.workspace)
            }
        } finally {
            ui.runOnIdle {
                app.mode = mode
                app.session = original
                app.frozenIds = frozen
            }
        }
    }

    @Test fun crossSessionListNavigationRestoresTheDestinationBeforeApplyingTheNewFilter() {
        val a = sample()
        val b = sample()
        open(a)
        val data = ui.runOnIdle {
            app.filter = RecordFilter(query = "orders")
            SessionView().apply { analysis.search = "cart" }.snapshot(app, b)
        }
        val request = RepeaterRequest()
        val draft = RepeaterTab(1, null, "HTTP/1.1", request, request, workspace = b)
        draft.edit(request.copy(url = "https://shop.invalid/fresh"))
        data.put("tabs", JSONArray().put(draft.draft())).put("focus", draft.group)
        runBlocking { SessionJournal(app).write(b, data.toString()) }
        ui.runOnIdle { app.showRecords(b, RecordFilter(host = "shop.example.test", exactHost = true)) }
        ui.waitUntil(6000) { app.personalSession == b }
        ui.runOnIdle {
            assertEquals("shop.example.test", app.filter.host)
            assertEquals("cart", app.book.current.analysis.search)
            assertEquals(draft.request, app.repeater.active?.request)
        }
        open(a)
        ui.runOnIdle {
            assertEquals("orders", app.filter.query)
            assertNull(app.repeater.active)
        }
    }

    @Test fun newCapturesHaveIndependentNamesAndViews() {
        val first = sample()
        val next = sample()
        open(first)
        ui.runOnIdle {
            app.book.rename(first, "第一次抓包")
            app.filter = RecordFilter(query = "preview")
            app.book.started(next, remote = false)
            assertEquals(next, app.personalSession)
            assertEquals("", app.book.name(next))
            assertEquals("", app.filter.query)
            assertEquals(1, app.book.current.snapshots.size)
            app.book.rename(next, "第二次抓包")
        }
        node(hasText("历史会话")).assertHasClickAction().performClick()
        node(hasText("第一次抓包")).assertExists()
        node(hasText("第二次抓包")).assertExists()
        ui.onNodeWithText("查看轮次").assertDoesNotExist()
        ui.onNodeWithText("轮", substring = true).assertDoesNotExist()
        tap("第二次抓包")
        node(hasContentDescription("切换会话"))
        delete(first)
        ui.runOnIdle {
            assertEquals(next, app.personalSession)
            assertEquals("第二次抓包", app.book.name(next))
        }
    }

    @Test fun oldSharedNamesSurviveRenamingAndDeletingTheOriginal() {
        val first = sample()
        val next = sample()
        val prefs = app.getSharedPreferences("session_book", 0)
        prefs.edit().putString("name.$first", "原名称").putString("family.$next", first)
            .putInt("round.$next", 2).putInt("last.$first", 2).apply()
        val migrated = SessionBook(app)
        assertEquals("原名称", migrated.name(next))
        assertFalse(prefs.contains("family.$next"))
        assertFalse(prefs.contains("round.$next"))
        assertFalse(prefs.contains("last.$first"))
        ui.runOnIdle { app.book.rename(first, "改名后") }
        assertEquals("原名称", app.book.name(next))
        delete(first)
        assertEquals("原名称", SessionBook(app).name(next))
    }

    @Test fun ruleGroupEditorConfirmsChangesAndRemovingItLeavesOriginalRulesInPlace() {
        val before = app.rules
        val lib = app.ruleGroups
        val name = "规则组 " + fixtureId().take(6)
        try {
            node(hasText("规则") and isSelectable()).performClick()
            if (lib.members.isEmpty() && lib.groups.isEmpty()) {
                tap("规则组")
                node(hasText("还没有可分组的规则"))
                ui.onNodeWithText("新建规则组").assertDoesNotExist()
                tap("返回规则")
            }
            val id = ui.runOnIdle {
                val rule = json("Name" to "本机离线示例", "Host" to "sample.invalid",
                    "Action" to "request", "Enabled" to false)
                assertTrue(app.update(rule))
                rule.getString("ID")
            }
            tap("规则组")
            tap("新建")
            node(hasContentDescription("组名")).performTextReplacement(name)
            Espresso.closeSoftKeyboard()
            node(hasText("本机离线示例") and isToggleable()).performScrollTo().performClick()
            tap("保存分组")
            tap("全部启用")
            node(hasText("确认启用"))
            ui.runOnIdle { assertFalse(app.rules.single { it.str("ID") == id }.optBoolean("Enabled")) }
            tap("确认启用")
            node(hasText("已启用 1 / 1"))
            node(hasContentDescription("规则组操作")).performClick()
            tap("删除分组")
            tap("删除分组")
            ui.waitUntil(6000) { lib.groups.none { it.name == name } }
            ui.runOnIdle { assertTrue(app.rules.single { it.str("ID") == id }.optBoolean("Enabled")) }
        } finally {
            ui.runOnIdle {
                lib.groups.find { it.name == name }?.let { lib.remove(it.id) }
                assertTrue(app.saveRules(before))
            }
        }
    }

    @Test fun globalGroupsReferenceRulesAndRejectAnOutdatedPreview() {
        val first = sample()
        val next = sample()
        val before = app.rules
        val groupId = fixtureId()
        val lib = app.ruleGroups
        try {
            open(first)
            val group = ui.runOnIdle {
                val rule = json("Name" to "离线规则样本", "Host" to "example.invalid",
                    "Action" to "request", "Enabled" to false)
                assertTrue(app.update(rule))
                val group = RuleGroup(groupId, "样本组", setOf("rule:" + rule.getString("ID")))
                assertTrue(lib.save(group))
                assertTrue(lib.apply(lib.preview(group, true)))
                app.book.recordRules(first)
                assertTrue(app.book.current.snapshots.single().getJSONArray("items").objects()
                    .any { it.str("name") == "离线规则样本" })
                group
            }
            open(next)
            ui.runOnIdle {
                assertTrue(lib.members.single { it.key in group.keys }.enabled)
                val preview = lib.preview(group, false)
                assertTrue(lib.save(group.copy(name = "改名后")))
                assertFalse(lib.apply(preview))
                assertTrue(lib.members.single { it.key in group.keys }.enabled)
                assertTrue(lib.apply(lib.preview(lib.groups.single { it.id == groupId }, false)))
            }
            open(first)
            node(hasText("规则") and isSelectable()).performClick()
            tap("规则组")
            node(hasText("改名后"))
            node(hasText("已启用 0 / 1"))
            Espresso.pressBack()
            ui.runOnIdle {
                assertTrue(lib.remove(groupId))
                assertFalse(lib.members.single { it.key in group.keys }.enabled)
                assertEquals(1, app.book.current.snapshots.size)
            }
        } finally {
            ui.runOnIdle {
                if (lib.groups.any { it.id == groupId }) lib.remove(groupId)
                assertTrue(app.saveRules(before))
            }
        }
    }
}
