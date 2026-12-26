package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

internal data class Session(
    val id: String, val rows: List<Json>, val saved: Saved?, val active: Boolean,
    val captureApps: CaptureApps? = saved?.captureApps,
) {
    val sample = saved?.sample
    val at = saved?.time ?: rows.last().optLong("At")
    val endAt =
        listOfNotNull(
                saved?.endAt?.takeIf { it > 0 },
                rows.maxOfOrNull {
                    it.optLong("At") + it.optLong("Duration") + it.optLong("WaitMs")
                },
            )
            .maxOrNull()
    val count = maxOf(rows.size, saved?.count ?: 0)
    val first = rows.lastOrNull()
    val appId = captureApps?.single ?: saved?.appId ?: rows.asSequence().filter { it.str("Parent").isEmpty() }
        .map { it.str("App") }.distinct().singleOrNull().orEmpty()
    val source = first?.str("Source")?.ifEmpty { null } ?: saved?.source?.ifEmpty { null } ?: "本机记录"
    val offline = source == "离线明文" || source == HAR_SOURCE || source == JSON_SOURCE
    val offlineTitle = first?.title() ?: saved?.offlineTitle?.ifEmpty { null } ?: source
    val apps = (rows.mapNotNull { it.str("App").ifBlank { null } } + appId + captureApps?.packages.orEmpty()).toSet()
    private val hosts = rows.mapNotNull { it.str("Host").ifBlank { null } }.toSet()
    private val hostCount = maxOf(hosts.size, saved?.hostCount ?: 0)
    val ips = rows.mapNotNull { it.str("IP").ifBlank { null } }
    val replays = maxOf(rows.count { it.str("Parent") != "" }, saved?.replays ?: 0)
    val modified = maxOf(rows.count { it.modified() }, saved?.modified ?: 0)
    val blocked = maxOf(rows.count { it.str("State") == "已阻断" }, saved?.blocked ?: 0)
    val annotated = rows.any { it.annotated() } ||
        (rows.size < (saved?.count ?: 0) && (saved?.annotations ?: 0) > 0)
    val hasActivity =
        replays > 0 || modified > 0 || (saved?.hits ?: 0) > 0 || rows.any { it.hits().isNotEmpty() }

    fun displayTitle(label: (String) -> String) =
        when {
            sample != null -> sample.title
            source == HAR_SOURCE && hostCount > 1 -> "HAR · $hostCount 个主机"
            source == JSON_SOURCE && appId.isNotEmpty() -> label(appId)
            source == JSON_SOURCE && hostCount > 1 -> "AxiomCap · $hostCount 个主机"
            offline -> offlineTitle
            captureApps?.extended == true -> captureApps.summary
            rows.isEmpty() && at == 0L -> "本地记录 · " + id.take(6)
            else -> label(appId)
        }

    fun matches(query: String, label: (String) -> String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return true
        return id.contains(q, true) ||
            displayTitle(label).contains(q, true) ||
            sample?.asset?.contains(q, true) == true ||
            source.contains(q, true) || summary().contains(q, true) ||
            rows.any { it.str("Comment").contains(q, true) || it.str("Path").contains(q, true) } ||
            hosts.any { it.contains(q, true) } ||
            ips.any { it.contains(q, true) } ||
            apps.any { it.contains(q, true) || label(it).contains(q, true) }
    }
}

// Keep the examples together below the user's sessions, independent of their fixture dates.
private fun historyOrder(oldestFirst: Boolean = false) =
    compareBy<Session> { it.sample?.ordinal ?: -1 }.thenBy { if (oldestFirst) it.at else -it.at }.thenBy { it.id }

@Composable
internal fun CapApp.sessions(): List<Session> =
    remember(rows, saved, session, debug, captureSetup.apps) {
        val groups = rows.groupBy { it.str("Session") }
        val files = saved.associateBy { it.session }
        (groups.keys + files.keys)
            .map { id ->
                val targets = files[id]?.captureApps ?: captureSetup.apps.takeIf { id == session && it.extended }
                Session(id, groups[id].orEmpty(), files[id], debug && id == session, targets)
            }
            .sortedWith(historyOrder())
    }

private val historyTabs = listOf("全部", "抓包记录", "已导入")

internal fun Session.summary() = when {
    sample == SessionSample.SHOP -> "${ShopLesson.entries.size} 道练习 · JSON"
    sample != null -> sample.format.tab
    source == HAR_SOURCE -> "HAR 导入"
    source == JSON_SOURCE -> "JSON 导入"
    offline -> "HTTP 导入"
    endAt != null && endAt > at -> elapsed(at, endAt)
    else -> source.sourceLabel()
}

@Composable
internal fun SessionIcon(session: Session, size: Int) {
    when {
        session.sample == SessionSample.SHOP -> Symbol(Glyph.BookOpen, Tone.BLUE, size)
        session.offline -> Symbol(Glyph.FileJson, Tone.BLUE, size)
        else -> AppIcon(session.appId, size)
    }
}

@Composable
private fun SessionRow(app: CapApp, s: Session, action: (String) -> Unit) {
    val menu = remember { OverflowMenu() }
    val state = app.sessionStatus(s.id)
    val writing = s.active || state == "正在写入"
    HLine(Modifier.fillMaxWidth().combinedClickable(
        onClick = { app.open(s.id) }, onLongClick = if (writing) null else menu::open,
    ).padding(start = 18.dp, end = 6.dp, top = 13.dp, bottom = 13.dp), 10) {
        SessionIcon(s, 37)
        Column(Modifier.weight(1f)) {
            HLine(space = 5) {
                Label(s.displayTitle(app::label), Modifier.weight(1f, false), 15, bold = true, lines = if (s.sample == null) 1 else 2)
                if (s.annotated) IconLine(Glyph.BookmarkCheck, Active, 15)
            }
            Gap(3)
            if (s.captureApps != null) Label(memberNames(s.captureApps.packages), size = 13, color = Body, lines = 1)
            val disk = app.storedStatus(s.id)
            val changes = listOf(s.replays to "重放", s.modified to "修改", s.blocked to "阻断")
                .filter { it.first > 0 }.joinToString(" · ") { "${it.first} 次${it.second}" }
            val detail = "${maxOf(s.count, disk?.count ?: 0)} 条 · ${s.summary()}"
            val summary = if (s.sample != null) {
                if (changes.isEmpty()) detail else "$detail · $changes"
            } else {
                val size = disk?.bytesWritten?.takeIf { it > 0 }?.let { " · " + bytes(it) }.orEmpty()
                "${stamp(s.at, "HH:mm")} · $detail$size"
            }
            Label(summary, size = 13, color = Muted, lines = 2)
            if (disk != null && disk.warning.isNotEmpty()) Label(disk.warning, size = 12, color = Gold)
            if (disk != null && (disk.flagged > 0 || disk.unchecked > 0))
                Label("发现 ${disk.flagged} 条 · 未完成 ${disk.unchecked} 条", size = 12, color = Gold)
            if (s.sample == null && changes.isNotEmpty()) Label(changes, size = 12, color = Body)
        }
        HLine(space = 0) {
            if (s.sample == null || state != "已保存") Tag(state, when (state) {
                "已保存" -> Tone.GREEN
                "抓包中", "抓包已暂停", "正在写入", "保存不完整", "未写入" -> Tone.ORANGE
                else -> Tone.NEUTRAL
            })
            if (writing) IconLine(Glyph.ChevronRight, Muted, 18)
            else menu.Button("会话操作", Muted, 18) {
                Item("会话分析", Glyph.ChartNoAxesColumn) { action("分析") }
                Item("导出", Glyph.Share) { action("导出") }
                Item("删除", Glyph.CircleMinus, destructive = true) { action("删除") }
            }
        }
    }
    DividerLine()
}

@Composable
internal fun Sessions(nav: WorkspaceNavigator) {
    val app = nav.app
    val groups = app.sessions()
    var index by rememberSaveable { mutableIntStateOf(0) }
    var query by rememberSaveable { mutableStateOf("") }
    var want by rememberSaveable { mutableStateOf("") }
    var id by rememberSaveable { mutableStateOf("") }
    var filtered by rememberSaveable { mutableStateOf(false) }
    var annotated by rememberSaveable { mutableStateOf(false) }
    var sort by rememberSaveable { mutableStateOf(false) }
    val q = query.trim()
    // A new live row in a different session must not restart cold searches.
    val cold = remember(q, index, groups, annotated, filtered) {
        if (q.isEmpty()) emptyList()
        else groups.mapNotNull { session ->
            val saved = session.saved ?: return@mapNotNull null
            if (session.rows.size >= saved.count || index == 2 && !session.offline || index == 1 && session.offline ||
                annotated && !session.annotated || filtered && !session.hasActivity ||
                session.matches(q, app::label)) null
            else saved
        }
    }
    val savedMatches by key(q, cold) {
        produceState<Set<String>?>(if (cold.isEmpty()) emptySet() else null) {
            if (cold.isEmpty()) return@produceState
            delay(250)
            value = withContext(Dispatchers.IO) {
                cold.mapNotNull { saved ->
                    ensureActive()
                    try {
                        saved.session.takeIf { app.recordings.read("recordMatch", it, "Token" to q).optBoolean("Match") }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // A missing or corrupt archive must not hide matches in other files.
                        null
                    }
                }.toSet()
            }
        }
    }
    val shown = remember(groups, index, filtered, annotated, q, savedMatches, sort) {
        groups.filter { s ->
            val type = when (index) {
                1 -> !s.offline
                2 -> s.offline
                else -> true
            }
            type && (!filtered || s.hasActivity) && (!annotated || s.annotated) &&
                (s.id in savedMatches.orEmpty() || s.matches(q, app::label))
        }.let { if (sort) it.sortedWith(historyOrder(oldestFirst = true)) else it }
    }
    val list = rememberLazyListState()
    Column {
        AppBar("历史") {
            Link("导入", Active, Glyph.FileInput) { nav.launch(Feature.IMPORT) }
            MoreButton { nav.push(WorkspacePage.MORE) }
        }
        HLine(Modifier.padding(start = 18.dp, end = 7.dp, top = 5.dp, bottom = 6.dp), 4) {
            Search(query, "搜索会话、主机或备注", Modifier.weight(1f)) {
                query = it
                list.requestScrollToItem(0)
            }
            TinyButton(Glyph.ListFilter, "筛选会话", if (filtered || annotated || sort) Active else Ink) { want = "选项" }
        }
        Tabs(historyTabs, index) {
            index = it
            list.requestScrollToItem(0)
        }
        LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 16.dp)) {
            if (filtered) item { Link("仅看重放、修改或命中规则 · 清除") { filtered = false } }
            if (annotated) item { Link("仅看有标记或备注的会话 · 清除") { annotated = false } }
            if (app.historyError.isNotEmpty()) item {
                Notice("${app.historyError} · 重试", Tone.GOLD) { app.work { app.reloadFiles() } }
            }
            if (shown.isEmpty()) item {
                when {
                    savedMatches == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    q.isNotEmpty() || filtered || annotated -> Empty(Glyph.Search, "没有匹配的会话", "换个关键词或调整筛选条件。") {
                        Link("清除搜索和筛选", Active) { query = ""; filtered = false; annotated = false }
                    }
                    else -> Empty(Glyph.History, "暂无会话", "开始抓包或导入记录后，可在这里回看。") {
                        Act("导入记录", Modifier.widthIn(min = 168.dp), Style.Alt) { nav.launch(Feature.IMPORT) }
                    }
                }
            }
            shown.groupBy { if (it.sample == null) stamp(it.at, "yyyyMMdd") else null }.forEach { (day, group) ->
                item(key = "date-$day") {
                    val date = java.util.Calendar.getInstance()
                    val today = stamp(date.timeInMillis, "yyyyMMdd")
                    date.add(java.util.Calendar.DATE, -1)
                    val title = when (day) {
                        null -> "内置示例"
                        today -> "今天"
                        stamp(date.timeInMillis, "yyyyMMdd") -> "昨天"
                        else -> stamp(group.first().at, if (day.take(4) == today.take(4)) "M 月 d 日" else "yyyy 年 M 月 d 日")
                    }
                    Label(title, Modifier.gutter().padding(top = 16.dp, bottom = 5.dp), 13, Muted, bold = true)
                }
                items(group, key = { it.id }) { session ->
                    SessionRow(app, session) { op ->
                        id = session.id
                        if (op == "分析") app.work {
                            app.loadSession(session.id)
                            nav.navigate(WorkspaceTab.ANALYSIS)
                            app.analysisSource = session.id
                            app.analysisTab = AnalysisTab.SITES
                        } else want = op
                    }
                }
            }
        }
    }
    when (want) {
        "选项" -> Sheet("历史选项", { want = "" }) {
            Section("仅看重放、修改或命中规则") { Toggle(filtered, "筛选会话") { filtered = it } }
            Section("仅看有标记或备注的会话") { Toggle(annotated, "仅看有标注的会话") { annotated = it } }
            Section("按最早时间排序") { Toggle(sort, "按最早时间排序") { sort = it } }
            Note("本机已保存 ${app.saved.size} 份会话，共 ${bytes(app.saved.sumOf { it.status.bytesWritten })}。")
            val missing = SessionSample.entries.toSet() - groups.mapNotNull { it.sample }
            if (missing.isNotEmpty()) {
                Setting("恢复内置示例", Glyph.BookOpen, "${missing.size} 份", subtitle = "只补回缺少的示例，保留现有会话。") {
                    want = ""
                    app.work {
                        app.reloadFiles(restore = missing)
                        if (app.historyError.isEmpty()) app.message = "已恢复 ${missing.size} 份示例，可在「已导入」查看"
                    }
                }
            }
        }
        "导出" -> {
            val session = groups.find { it.id == id }
            ExportSheet(app, id, startHar = session?.source != JSON_SOURCE &&
                session?.rows?.all(Json::http) != false) { want = "" }
        }
        "删除" -> {
            var preview by remember(id) { mutableStateOf<Json?>(null) }
            LaunchedEffect(id) {
                try {
                    preview = app.recordings.read("sessionDeletePreview", id)
                } catch (e: IllegalStateException) {
                    app.message = mutationMessage(e.message.orEmpty())
                    want = ""
                }
            }
            preview?.let { target ->
                val counts = "工作集 ${target.optInt("workingSetCount")} 条，存档 ${target.optInt("historyCount")} 条。"
                val warning = if (target.optBoolean("damaged")) "存档可能损坏或未完成，数量可能不准确。" else ""
                val impact = if (groups.any { it.id == id && it.sample != null })
                    "删除后可从「历史」的筛选菜单恢复原始示例。个人标记、备注和草稿无法恢复。"
                else "将删除本次会话的全部记录、正文、标记和草稿，无法撤销。"
                Confirm("删除会话？", counts + warning + impact, "删除", { want = "" }) {
                    app.remove(id, target.getString("operationId"))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HistoryRecords(nav: WorkspaceNavigator) {
    val app = nav.app
    val s = app.sessions().find { it.id == app.viewedSession }
    var showApps by remember { mutableStateOf(false) }
    Page(s?.displayTitle(app::label) ?: "会话记录", { app.filterSession = "" }, action = {
        if (s?.captureApps != null) TinyButton(Glyph.LayoutGrid, "查看应用范围") { showApps = true }
        TinyButton(Glyph.Share, "导出") { nav.push(WorkspacePage.EXPORT) }
    }, footer = {
        Dock {
            if (s?.active == true) DockAction("查看实时", Glyph.Activity, Modifier.weight(1f)) {
                nav.navigate(WorkspaceTab.CAPTURE)
            }
            else if (s?.sample == SessionSample.SHOP) DockAction("开始练习", Glyph.BookOpen, Modifier.weight(1f),
                enabled = app.viewedRows.isNotEmpty()) {
                nav.analysis(AnalysisTab.SITES)
                nav.push(WorkspacePage.PRACTICE)
            }
            else if (s?.saved != null && !s.offline) DockAction("全部记录", Glyph.Database, Modifier.weight(1f)) {
                nav.recording = s.id
                nav.push(WorkspacePage.RECORDING)
            }
            Act("分析此会话", Modifier.weight(1.25f), enabled = app.viewedRows.isNotEmpty(), icon = Glyph.ChartNoAxesColumn, height = 42,
                size = 14) { nav.analysis(AnalysisTab.SITES) }
        }
    }) {
        if (s != null && !WindowInsets.isImeVisible) HLine(Modifier.fillMaxWidth().gutter().padding(vertical = 9.dp), 7) {
            Label("${stamp(s.at, "MM-dd HH:mm")} · ${s.count} 条 · ${s.source.sourceLabel()}", Modifier.weight(1f), 13, Muted, lines = 2)
            if (s.offline || s.rows.isNotEmpty() && s.rows.all { it.optBoolean("ReadOnly") }) Tag("只读")
            Tag(app.sessionStatus(s.id), if (s.saved?.status?.warning == "") Tone.GREEN else Tone.NEUTRAL)
        }
        RecordList(nav)
    }
    if (showApps && s?.captureApps != null) SessionAppsSheet(app, s.captureApps, s.active) { showApps = false }
}

@Composable
internal fun RecordExportSheet(app: CapApp, id: String, rows: List<Json>, currentList: Boolean = false, close: () -> Unit) {
    // Both formats operate on the same snapshot even if the capture is still running.
    val ids = rememberSaveable(id) { rows.map { it.str("ID") }.toTypedArray() }
    if (ids.isEmpty()) {
        Sheet("导出记录", close) { Note("当前没有可导出的记录。请调整筛选条件或选择其他会话。") }
        return
    }
    ExportSheet(app, id, ids.toList(), rows.all { it.http() && it.str("Source") != JSON_SOURCE }, currentList, close)
}
