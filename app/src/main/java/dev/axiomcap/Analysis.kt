package dev.axiomcap

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull

// Keep search text and sample values in memory only. A new session gets a
// fresh navigation state, even when it contains identically named routes.
internal class AnalysisView {
    var route by mutableStateOf<InterfaceKey?>(null)
    var trace by mutableStateOf<TraceSelection?>(null)
    var visiting by mutableStateOf<String?>(null)
    var archived by mutableStateOf<ArchivePosition?>(null)
    var operation by mutableStateOf<String?>(null)
    var merge by mutableStateOf(true)
    var protocol by mutableStateOf("")
    var search by mutableStateOf("")
    var collapsed by mutableStateOf(emptySet<String>())
    var fieldSearch by mutableStateOf("")
    var valueSearch by mutableStateOf("")
    var byValue by mutableStateOf(false)
    var compareMode by mutableIntStateOf(0)
    var records by mutableStateOf<Pair<String, String>?>(null)
    var operations by mutableStateOf<Pair<String, String>?>(null)
    var sessions by mutableStateOf<Pair<String, String>?>(null)
}

@Composable
internal fun SessionAnalysis(nav: WorkspaceNavigator, archive: Boolean = false) {
    val app = nav.app
    // Keep the real session's filters and scroll positions alive while the
    // temporary data uses its own copy of the same analysis UI.
    val personalView = key(app.personalSession) { retain { AnalysisView() } }
    val personalPages = key(app.personalSession) { rememberSaveableStateHolder() }
    val practice = app.practice
    BackHandler(enabled = archive || nav.practicing, onBack = nav::back)
    if (nav.practicing && practice == null) {
        PracticeLoading(nav)
        return
    }
    val id = app.viewedSession
    val session = app.analysisSessions().firstOrNull { it.id == id }
    val active = app.debug && id == app.session
    if (id.isEmpty() || !active && session == null) {
        Column(Modifier.fillMaxSize().background(Paper)) {
            AppBar(if (archive) "会话分析" else "分析", if (archive) nav::back else null) {
                Link("练习", Active, Glyph.BookOpen) { nav.push(WorkspacePage.PRACTICE) }
                if (!archive) MoreButton { nav.push(WorkspacePage.MORE) }
            }
            Scroll {
                Empty(Glyph.ChartNoAxesColumn, "选择要分析的会话", "打开已有会话，或点右上角「练习」体验离线分析。") {
                    Act("选择历史会话", Modifier.widthIn(min = 164.dp), icon = Glyph.History) {
                        nav.push(WorkspacePage.SOURCES)
                    }
                }
                GroupCard {
                    Setting("导入记录", Glyph.FileInput, subtitle = "HAR · JSON · HTTP") { nav.launch(Feature.IMPORT) }
                    DividerLine()
                    Setting("开始新抓包", Glyph.Activity) { nav.navigate(WorkspaceTab.CAPTURE) }
                }
            }
        }
        return
    }
    key(id) {
        val view = if (practice == null) personalView else retain { AnalysisView() }
        val pages = if (practice == null) personalPages else rememberSaveableStateHolder()
        val tab = practice?.tab ?: if (archive) nav.archiveTab else app.analysisTab
        fun select(next: AnalysisTab) {
            if (practice != null) practice.tab = next
            else if (archive) nav.archiveTab = next else app.analysisTab = next
        }
        val merge = view.merge
        var result by remember(merge) { mutableStateOf<AnalysisIndex?>(null) }
        var issue by remember { mutableStateOf("") }
        var retry by remember { mutableIntStateOf(0) }
        LaunchedEffect(merge, app.protoLibrary.active, active, retry) {
            // Conflate rapid updates instead of cancelling every in-flight read
            // during a busy capture. Old rows are checked by version in Go.
            snapshotFlow {
                val covered = nav.page != null && nav.page != WorkspacePage.ARCHIVE_ANALYSIS && nav.page != WorkspacePage.PRACTICE
                if (covered || app.selected.isNotEmpty() || view.archived != null || app.viewedSession != id) null
                else app.viewedRows
            }.filterNotNull().distinctUntilChanged().conflate().collect { rows ->
                try {
                    val current = readAnalysisIndex(app.recordings.root, id, rows, merge)
                    result = current
                    issue = ""
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    issue = when (e.message) {
                        "timeout" -> "读取超时"
                        "revision_conflict" -> "记录或类型库已更新"
                        else -> "暂时无法读取当前会话"
                    }
                }
                if (active) delay(750)
            }
        }
        val index = result
        val trace = view.trace
        val visit = view.visiting
        val archived = view.archived
        val route = view.route
        val actions = remember(index, app.viewedMoments) { operationWindows(app.viewedMoments, index?.timeline.orEmpty()) }
        fun compareOperations(a: String, b: String) {
            view.operations = a to b
            view.compareMode = 1
            view.visiting = null
            view.route = null
            pages.removeState("visit")
            pages.removeState("profile")
            select(AnalysisTab.COMPARE)
        }
        WithRecordComparison(app, showTiming = false, action = { QuestionLink(nav) }) { compare ->
            when {
                archived != null -> RecordingDetail(app, archived.session, remember(archived) {
                    json("ID" to archived.id, "Offset" to archived.offset)
                }) { view.archived = null }
                index != null && trace != null -> TracePage(nav, index, trace) { view.trace = it }
                index != null && visit != null -> pages.SaveableStateProvider("visit") {
                    Page("操作", {
                        pages.removeState("visit")
                        view.visiting = null
                    }, action = { QuestionLink(nav) }) {
                        OperationList(app, index, actions, view, true, ::compareOperations)
                    }
                }
                index != null && route != null -> pages.SaveableStateProvider("profile") {
                    InterfaceProfile(nav, index.routes[route], view, actions, compare) {
                        pages.removeState("profile")
                        view.route = null
                    }
                }
                else -> Column(Modifier.fillMaxSize().background(Paper)) {
                    AnalysisHeader(nav, session, archive)
                    Tabs(AnalysisTab.entries.map { it.title }, tab.ordinal) { select(AnalysisTab.entries[it]) }
                    if (issue.isNotEmpty()) Notice("无法更新分析 · $issue · 点击重试", Tone.GOLD) {
                        issue = ""
                        retry++
                    }
                    if (index == null) {
                        if (issue.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
                    } else pages.SaveableStateProvider(tab.name) {
                        when (tab) {
                            AnalysisTab.SITES -> InterfaceList(nav, index, view) { select(AnalysisTab.OPERATIONS) }
                            AnalysisTab.DATA -> DataIndex(index, view)
                            AnalysisTab.COMPARE -> AnalysisCompare(nav, index, actions, view, compare)
                            AnalysisTab.OPERATIONS -> OperationList(app, index, actions, view, false, ::compareOperations)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AnalysisHeader(nav: WorkspaceNavigator, session: Session?, archive: Boolean) {
    val app = nav.app
    var tools by rememberSaveable { mutableStateOf(false) }
    val rows = app.viewedRows
    val total = app.storedStatus(app.viewedSession)?.count ?: 0
    val width = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() / fontScale }
    val practice = nav.practicing
    val back = archive && !practice
    val compact = width < 380.dp
    val narrow = width < 330.dp
    HLine(Modifier.fillMaxWidth().heightIn(min = 58.dp).padding(end = 6.dp), 0) {
        if (back) TinyButton(Glyph.ArrowLeft, "返回", box = 48, onClick = nav::back)
        if (!narrow) Label(if (back) "会话分析" else "分析", Modifier.padding(start = if (back) 0.dp else 16.dp),
            size = if (back) 18 else 23, bold = true)
        HLine(Modifier.weight(1f).padding(start = if (back && narrow) 0.dp else 12.dp).then(if (back) Modifier else Modifier
            .semantics { contentDescription = if (practice) "切换练习记录" else "切换分析会话" }
            .clickable { nav.push(WorkspacePage.SOURCES) }).heightIn(min = 48.dp), 5) {
            if (!compact && !practice && (!back || width >= 440.dp)) {
                if (session != null) SessionIcon(session, 27) else AppIcon(app.currentSetup.target, 27)
            }
            Column(Modifier.weight(1f, false)) {
                Label(session?.displayTitle(app::label) ?: app.currentSetup.displayName(), size = if (back && narrow) 16 else 14,
                    bold = true, lines = 2)
                if (practice && compact) Label("临时会话", size = 12, color = Muted)
                else if (total > rows.size) Label("已加载 ${rows.size} / $total 条", size = 12, color = Muted)
                else if (app.debug && app.session == app.viewedSession) Label(app.captureStatus, size = 12, color = Muted)
            }
            if (practice && !compact) Tag("临时")
            if (!back) IconLine(Glyph.ChevronDown, Muted, 15)
        }
        if (practice) QuestionLink(nav, compact)
        else Link("练习", Active, if (compact) null else Glyph.BookOpen) { nav.push(WorkspacePage.PRACTICE) }
        TinyButton(Glyph.LayoutGrid, "分析工具", box = 44) { tools = true }
        if (practice) HLine(Modifier.clip(Soft).clickable(role = Role.Button, onClick = nav::back)
            .semantics { contentDescription = "退出练习" }.heightIn(min = 46.dp).padding(horizontal = 9.dp)) {
            Label("退出", size = 14, color = Body)
        } else if (!archive) MoreButton { nav.push(WorkspacePage.MORE) }
    }
    if (tools) Sheet("分析工具", { tools = false }) {
        fun open(page: WorkspacePage) {
            tools = false
            nav.push(page)
        }
        GroupCard {
            Setting("详细站点地图", Glyph.Network, "按目录浏览") { open(WorkspacePage.SITES) }
            DividerLine()
            Setting("目标范围", Glyph.Scan) { open(WorkspacePage.SCOPE) }
            DividerLine()
            Setting("记录对比", Glyph.Columns2, "手动选择报文") { open(WorkspacePage.COMPARE) }
            DividerLine()
            Setting("消息历史", Glyph.MessagesSquare, "WebSocket · MQTT") { open(WorkspacePage.MESSAGES) }
            DividerLine()
            Setting("抓包诊断", Glyph.Stethoscope) { open(WorkspacePage.DIAGNOSIS) }
            DividerLine()
            Setting("请求时间线", Glyph.ChartGantt, "瀑布图 · 耗时排行") {
                if (!practice) app.timelineMode = true
                open(WorkspacePage.TIMELINE)
            }
            if (app.plugins.tools.any { it.needsSession }) {
                DividerLine()
                Setting("插件工具", Glyph.Puzzle) { tools = false; nav.extensions.tools() }
            }
            if (rows.isNotEmpty()) {
                DividerLine()
                Setting("导出会话", Glyph.Share) { open(WorkspacePage.EXPORT) }
            }
        }
        if (app.plugins.tagIndex.enabled) TagOverview(nav, rows) { tools = false }
    }
}

@Composable
internal fun AnalysisSources(nav: WorkspaceNavigator) {
    val app = nav.app
    val practice = app.practice
    if (practice != null) {
        Sheet("切换练习记录", nav::back) {
            Note("临时记录不会写入历史。退出练习后，标记和备注也会清除。")
            GroupCard {
                practice.sessions.forEachIndexed { index, session ->
                    val sample = checkNotNull(session.practice)
                    if (index > 0) DividerLine()
                    Setting(sample.title, Glyph.FileJson, subtitle = "${session.count} 条 · ${sample.format.tab}",
                        trailing = {
                            if (sample == practice.sample) IconLine(Glyph.CircleCheck, Active, 19)
                            else IconLine(Glyph.ChevronRight, Muted, 16)
                        }) {
                        practice.select(sample)
                        nav.back()
                    }
                }
            }
        }
        return
    }
    val sessions = app.sessions().sortedByDescending { it.id == app.session }
    var loading by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    fun choose(id: String) {
        if (loading) return
        loading = true
        issue = ""
        scope.launch {
            try {
                if (id != app.session || !app.debug) app.loadSession(id)
                app.analysisSource = if (id == app.session) "" else id
                nav.back()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { issue = e.message ?: "无法打开会话" }
            finally { loading = false }
        }
    }
    Sheet("选择分析会话", nav::back, scrollable = false) {
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (issue.isNotEmpty()) Notice(issue, Tone.GOLD)
        LazyColumn(Modifier.weight(1f, fill = false)) {
            if (app.debug && sessions.none { it.active }) item {
                Setting(app.currentSetup.displayName(), Glyph.Activity, "${app.captureStatus} · 0 条") { choose(app.session) }
            }
            if (sessions.isEmpty() && !app.debug) item {
                Note("暂无会话。可以导入记录，或先开始抓包。")
                Setting("导入记录", Glyph.FileInput, subtitle = "HAR · JSON · HTTP") { nav.back(); nav.launch(Feature.IMPORT) }
            }
            items(sessions, key = { it.id }) { session ->
                HLine(Modifier.fillMaxWidth().clickable(!loading) { choose(session.id) }.gutter().padding(vertical = 13.dp), 12) {
                    SessionIcon(session, 35)
                    Column(Modifier.weight(1f)) {
                        Label(session.displayTitle(app::label), size = 15, bold = true, lines = 2)
                        Gap(3)
                        val date = if (session.active) app.captureStatus else stamp(session.at, "MM-dd HH:mm")
                        Label("$date · ${app.sessionStatus(session.id)} · ${session.count} 条", size = 13, color = Muted)
                    }
                    if (app.viewedSession == session.id) IconLine(Glyph.CircleCheck, Active, 19)
                }
                DividerLine()
            }
        }
    }
}

internal fun CapApp.openOrdered(row: Json, rows: List<Json>, tab: Int = -1) {
    val refs = rows.map { PreviewRef(it.str("ID"), initialTab = tab) }
    previewInOrder(PreviewRef(row.str("ID"), initialTab = tab), refs)
}
