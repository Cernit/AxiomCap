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

data class Session(val id: String, val rows: List<Json>, val saved: Saved?, val active: Boolean) {
    private val meta = saved?.meta
    val at = saved?.time ?: rows.last().optLong("At")
    val endAt =
        listOfNotNull(
                meta?.endAt?.takeIf { it > 0 },
                rows.maxOfOrNull {
                    it.optLong("At") + it.optLong("Duration") + it.optLong("WaitMs")
                },
            )
            .maxOrNull()
    val count = maxOf(rows.size, saved?.count ?: 0)
    val first = rows.lastOrNull()
    val appId =
        buildSet {
                meta?.primaryApps?.let(::addAll)
                rows.filter { it.str("Parent").isEmpty() }.forEach { add(it.str("App")) }
            }
            .singleOrNull()
            .orEmpty()
    val source = first?.str("Source")?.ifEmpty { null } ?: meta?.source?.ifEmpty { null } ?: "本地存档"
    val offline = source == "离线明文" || source == HAR_SOURCE || source == JSON_SOURCE
    val offlineTitle = first?.title() ?: meta?.offlineTitle?.ifEmpty { null } ?: source
    val apps = meta?.apps.orEmpty() + rows.mapNotNull { it.str("App").ifBlank { null } }
    val hosts = meta?.hosts.orEmpty() + rows.mapNotNull { it.str("Host").ifBlank { null } }
    val ips = meta?.ips.orEmpty() + rows.mapNotNull { it.str("IP").ifBlank { null } }
    val replays = maxOf(rows.count { it.str("Parent") != "" }, meta?.replays ?: 0)
    val modified = maxOf(rows.count { it.modified() }, meta?.modified ?: 0)
    val blocked = maxOf(rows.count { it.str("State") == "已阻断" }, meta?.blocked ?: 0)
    val annotated = rows.any { it.annotated() } ||
        (rows.size < (saved?.count ?: 0) && (meta?.annotations ?: 0) > 0)
    val hasActivity =
        replays > 0 || modified > 0 || (meta?.hits ?: 0) > 0 || rows.any { it.hits().isNotEmpty() }

    fun displayTitle(label: (String) -> String) =
        when {
            source == HAR_SOURCE && hosts.size > 1 -> "HAR · ${hosts.size} 个主机"
            source == JSON_SOURCE && appId.isNotEmpty() -> label(appId)
            source == JSON_SOURCE && hosts.size > 1 -> "AxiomCap · ${hosts.size} 个主机"
            offline -> offlineTitle
            rows.isEmpty() && meta == null -> "已保存会话 · " + id.take(6)
            else -> label(appId)
        }

    fun matches(query: String, label: (String) -> String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return true
        return id.contains(q, true) ||
            displayTitle(label).contains(q, true) ||
            source.contains(q, true) || summary().contains(q, true) ||
            rows.any { it.str("Comment").contains(q, true) || it.str("Path").contains(q, true) } ||
            hosts.any { it.contains(q, true) } ||
            ips.any { it.contains(q, true) } ||
            apps.any { it.contains(q, true) || label(it).contains(q, true) }
    }
}

@Composable
fun CapApp.sessions(): List<Session> =
    remember(rows, saved, session, debug) {
        val groups = rows.groupBy { it.str("Session") }
        val files = saved.associateBy { it.session }
        (groups.keys + files.keys)
            .map { Session(it, groups[it].orEmpty(), files[it], debug && it == session) }
            .sortedByDescending { it.at }
    }

private val historyTabs = listOf("全部", "已保存", "未保存", "持续抓包", "已导入")

private fun Session.status(app: CapApp) = when {
    active -> app.captureStatus
    saved == null -> "仅在内存"
    id in app.dirtySessions -> "有更改"
    else -> "已保存"
}

internal fun Session.summary() = when {
    source == HAR_SOURCE -> "HAR 导入"
    source == JSON_SOURCE -> "JSON 导入"
    offline -> "HTTP 导入"
    endAt != null && endAt > at -> elapsed(at, endAt)
    else -> source.sourceLabel()
}

// Stream only unindexed fields. Paths and comments can contain credentials and
// should not be persisted a second time just to make unopened sessions searchable.
private suspend fun Saved.matchesRequest(query: String, live: Set<String>): Boolean {
    val context = currentCoroutineContext()
    android.util.JsonReader(file.bufferedReader()).use { input ->
        input.beginObject()
        while (input.hasNext()) {
            if (input.nextName() != "Rows") {
                input.skipValue()
                continue
            }
            input.beginArray()
            while (input.hasNext()) {
                context.ensureActive()
                input.beginObject()
                var id = ""
                var hit = false
                while (input.hasNext()) {
                    when (input.nextName()) {
                        "ID" -> id = input.nextString()
                        "Path", "Comment" -> hit = input.nextString().contains(query, true) || hit
                        else -> input.skipValue()
                    }
                }
                input.endObject()
                if (hit && id !in live) return true
            }
            return false
        }
    }
    return false
}

@Composable
private fun SessionRow(app: CapApp, s: Session, action: (String) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val state = s.status(app)
    HLine(Modifier.fillMaxWidth().combinedClickable(
        onClick = { app.open(s.id) }, onLongClick = if (s.active) null else ({ menu = true }),
    ).padding(start = 18.dp, end = 6.dp, top = 13.dp, bottom = 13.dp), 10) {
        if (s.offline) Symbol(Glyph.FileJson, Tone.BLUE, 37) else AppIcon(s.appId, 37)
        Column(Modifier.weight(1f)) {
            HLine(space = 5) {
                Label(s.displayTitle(app::label), Modifier.weight(1f, false), 15, bold = true, lines = 1)
                if (s.annotated) IconLine(Glyph.BookmarkCheck, Active, 15)
            }
            Gap(3)
            Label("${stamp(s.at, "HH:mm")} · ${s.count} 条 · ${s.summary()}", size = 13, color = Muted, lines = 2)
            val changes = listOf(s.replays to "重放", s.modified to "修改", s.blocked to "阻断")
                .filter { it.first > 0 }.joinToString(" · ") { "${it.first} 次${it.second}" }
            if (changes.isNotEmpty()) Label(changes, size = 12, color = Body)
        }
        HLine(space = 0) {
            Tag(state, when (state) {
                "已保存" -> Tone.GREEN
                app.captureStatus, "有更改" -> Tone.ORANGE
                else -> Tone.NEUTRAL
            })
            if (s.active) IconLine(Glyph.ChevronRight, Muted, 18)
            else Box {
                TinyButton(Glyph.EllipsisVertical, "会话操作", Muted, 40, 18) { menu = true }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem(
                        text = { Label("会话分析") },
                        onClick = { menu = false; action("分析") },
                    )
                    if (s.rows.isNotEmpty()) DropdownMenuItem(
                        text = { Label(if (s.saved == null) "保存" else "更新存档") },
                        onClick = { menu = false; action("保存") },
                    )
                    DropdownMenuItem(text = { Label("导出") }, onClick = { menu = false; action("导出") })
                    DropdownMenuItem(text = { Label("删除", color = Danger) }, onClick = { menu = false; action("删除") })
                }
            }
        }
    }
    DividerLine()
}

private data class HistoryEntry(val session: Session? = null, val recording: Json? = null) {
    val at = session?.at ?: checkNotNull(recording).optLong("Started")
    val key = session?.id ?: "recording-" + checkNotNull(recording).str("ID")
}

@Composable
private fun RecordingRow(nav: WorkspaceNavigator, row: Json, remove: () -> Unit) {
    val active = row.optBoolean("Active")
    val id = row.str("ID")
    val status = nav.app.recordingStatus?.takeIf { active && it.id == id } ?: row.asRecordingStatus()
    val label = when {
        active && row.optBoolean("Closing") -> "正在写入"
        active -> nav.app.captureStatus
        row.optLong("Ended") == 0L -> "尝试恢复"
        else -> "已保存"
    }
    var menu by remember { mutableStateOf(false) }
    HLine(Modifier.fillMaxWidth().clickable(!active) {
        nav.recording = id
        nav.push(WorkspacePage.RECORDING)
    }.padding(start = 18.dp, end = 6.dp, top = 13.dp, bottom = 13.dp), 10) {
        Symbol(Glyph.Database, Tone.VIOLET, 37)
        Column(Modifier.weight(1f)) {
            Label(appName(row.str("Target")), size = 15, bold = true, lines = 1)
            Gap(3)
            Label("${stamp(row.optLong("Started"), "HH:mm")} · ${status?.count ?: 0} 条 · 持续抓包", size = 13, color = Muted)
            if (status != null) {
                if (status.flagged > 0 || status.unchecked > 0)
                    Label("发现 ${status.flagged} 条 · 未完成 ${status.unchecked} 条", size = 12, color = Gold)
                if (status.warning.isNotEmpty()) Label(status.warning, size = 12, color = Gold)
            }
        }
        HLine(space = 0) {
            Tag(label, if (label == "已保存") Tone.GREEN else Tone.GOLD)
            if (!active) Box {
                TinyButton(Glyph.EllipsisVertical, "持续抓包操作", Muted, 40, 18) { menu = true }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem(text = { Label("删除", color = Danger) }, onClick = { menu = false; remove() })
                }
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
    var recordings by remember { mutableStateOf<List<Json>>(emptyList()) }
    var issue by remember { mutableStateOf("") }
    var revision by remember { mutableIntStateOf(0) }
    val since = app.recordingStatus?.closing
    LaunchedEffect(revision, since, app.debug) {
        issue = ""
        try {
            recordings = app.recordings.read("recordList").optJSONArray("Items")?.objects().orEmpty()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { issue = e.message ?: "无法读取持续抓包存档" }
    }
    val q = query.trim()
    // Snapshot only cold record IDs. Incoming traffic in another session must not
    // cancel and restart the scan on every refresh.
    val cold = remember(q, index, groups, annotated, filtered) {
        if (q.isEmpty() || index == 2 || index == 3) emptyList()
        else groups.mapNotNull { session ->
            val saved = session.saved ?: return@mapNotNull null
            if (session.rows.size >= saved.count || index == 4 && !session.offline ||
                annotated && !session.annotated || filtered && !session.hasActivity ||
                session.matches(q, app::label)) null
            else saved to session.rows.mapTo(hashSetOf()) { it.str("ID") }
        }
    }
    val savedMatches by key(q, cold) {
        produceState<Set<String>?>(if (cold.isEmpty()) emptySet() else null) {
            if (cold.isEmpty()) return@produceState
            delay(250)
            value = withContext(Dispatchers.IO) {
                cold.mapNotNull { (saved, live) ->
                    ensureActive()
                    try {
                        saved.session.takeIf { saved.matchesRequest(q, live) }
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
    val includeRecordings = index in listOf(0, 1, 3) && !filtered && !annotated
    val shown = remember(groups, index, filtered, annotated, q, savedMatches, recordings, sort, app.dirtySessions.toList()) {
        buildList {
            for (s in groups) {
                val type = when (index) {
                    0 -> true
                    1 -> s.saved != null
                    2 -> s.saved == null
                    4 -> s.offline
                    else -> false
                }
                if (type && (!filtered || s.hasActivity) && (!annotated || s.annotated) &&
                    (s.id in savedMatches.orEmpty() || s.matches(q, app::label) || s.status(app).contains(q)))
                    add(HistoryEntry(session = s))
            }
            if (includeRecordings) for (entry in recordings) {
                val target = entry.str("Target")
                if ((index != 1 || !entry.optBoolean("Active")) &&
                    (q.isEmpty() || listOf("持续抓包", entry.str("ID"), target, app.label(target)).any { it.contains(q, true) }))
                    add(HistoryEntry(recording = entry))
            }
        }.let { list -> if (sort) list.sortedBy { it.at } else list.sortedByDescending { it.at } }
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
            if (includeRecordings && issue.isNotEmpty()) item { Notice("$issue · 重试", Tone.GOLD) { revision++ } }
            if (index == 3) item {
                Setting("持续抓包存档", Glyph.Database, "存储管理", tone = Tone.VIOLET) { nav.push(WorkspacePage.RECORDINGS) }
            }
            if (shown.isEmpty()) item {
                when {
                    savedMatches == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    q.isNotEmpty() || filtered || annotated -> Empty(Glyph.Search, "没有匹配的会话", "换个关键词或调整筛选条件。") {
                        Link("清除搜索和筛选", Active) { query = ""; filtered = false; annotated = false }
                    }
                    index == 3 -> Empty(Glyph.Database, "暂无持续抓包记录", "可在抓包选项中启用，停止后在本机查阅。") {
                        Link("抓包选项", Active) { nav.push(WorkspacePage.OPTIONS) }
                    }
                    else -> Empty(Glyph.History, "暂无会话", "开始抓包或导入记录后，可在这里回看。") {
                        Act("导入记录", Modifier.widthIn(min = 168.dp), Style.Alt) { nav.launch(Feature.IMPORT) }
                    }
                }
            }
            shown.groupBy { stamp(it.at, "yyyyMMdd") }.forEach { (day, group) ->
                item(key = "date-$day") {
                    val date = java.util.Calendar.getInstance()
                    val today = stamp(date.timeInMillis, "yyyyMMdd")
                    date.add(java.util.Calendar.DATE, -1)
                    val title = when (day) {
                        today -> "今天"
                        stamp(date.timeInMillis, "yyyyMMdd") -> "昨天"
                        else -> stamp(group.first().at, if (day.take(4) == today.take(4)) "M 月 d 日" else "yyyy 年 M 月 d 日")
                    }
                    Label(title, Modifier.gutter().padding(top = 16.dp, bottom = 5.dp), 13, Muted, bold = true)
                }
                items(group, key = { it.key }) { entry ->
                    val session = entry.session
                    if (session != null) SessionRow(app, session) { op ->
                        id = session.id
                        if (op == "分析") app.work {
                            app.loadSession(session.id)
                            nav.navigate(WorkspaceTab.ANALYSIS)
                            app.analysisSource = session.id
                            app.analysisTab = AnalysisTab.OVERVIEW
                        } else want = op
                    } else RecordingRow(nav, entry.recording!!) {
                        id = entry.recording.str("ID")
                        want = "删除持续抓包"
                    }
                }
            }
            if (shown.any { it.session?.status(app) == "仅在内存" })
                item { Notice("仅在内存的会话可能被移出。重要记录请及时保存。") }
        }
    }
    val op = want
    when (op) {
        "选项" -> Sheet("历史选项", { want = "" }) {
            Section("仅看重放、修改或命中规则") { Toggle(filtered, "筛选会话") { filtered = it } }
            Section("仅看有标记或备注的会话") { Toggle(annotated, "仅看有标注的会话") { annotated = it } }
            Section("按最早时间排序") { Toggle(sort, "按最早时间排序") { sort = it } }
            Note("持续抓包存档的标记和检查结果可在各存档中检索。")
        }
        "导出" -> {
            val session = groups.find { it.id == id }
            ExportSheet(app, id, startHar = session?.source != JSON_SOURCE &&
                session?.rows?.all(Json::http) != false) { want = "" }
        }
        "删除持续抓包" -> Confirm("删除持续抓包存档？", "将删除这份加密存档及其大正文，无法撤销。单独保存的会话不受影响。", "删除", { want = "" }) {
            app.work {
                app.recordings.read("recordDelete", id)
                if (app.recordingStatus?.id == id) app.recordingStatus = null
                revision++
            }
        }
        "保存", "删除" -> Confirm(
            op + "会话",
            if (op == "保存") "原始头部、Cookie 和正文将保存在应用私有目录。再次保存会更新存档。" else "将删除内存记录与本地存档，无法撤销。",
            op, { want = "" },
        ) {
            if (op == "保存") app.work { app.save(id); index = 1 }
            else app.remove(id)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HistoryRecords(nav: WorkspaceNavigator) {
    val app = nav.app
    val s = app.sessions().find { it.id == app.viewedSession }
    Page(s?.displayTitle(app::label) ?: "会话记录", { app.filterSession = "" }, action = {
        TinyButton(Glyph.Share, "导出") { nav.push(WorkspacePage.EXPORT) }
    }, footer = {
        Dock {
            if (s?.active == true) DockAction("查看实时", Glyph.Activity, Modifier.weight(1f)) {
                nav.navigate(WorkspaceTab.CAPTURE)
            }
            else SaveSessionButton(app, Modifier.weight(1f))
            Act("分析此会话", Modifier.weight(1.25f), enabled = app.viewedRows.isNotEmpty(), icon = Glyph.ChartNoAxesColumn, height = 42,
                size = 14) { nav.analysis(AnalysisTab.OVERVIEW) }
        }
    }) {
        if (s != null && !WindowInsets.isImeVisible) HLine(Modifier.fillMaxWidth().gutter().padding(vertical = 9.dp), 7) {
            Label("${stamp(s.at, "MM-dd HH:mm")} · ${s.count} 条 · ${s.source.sourceLabel()}", Modifier.weight(1f), 13, Muted, lines = 2)
            if (s.offline || s.rows.isNotEmpty() && s.rows.all { it.optBoolean("ReadOnly") }) Tag("只读")
            Tag(s.status(app), if (s.saved != null) Tone.GREEN else Tone.NEUTRAL)
        }
        RecordList(nav)
    }
}

@Composable
internal fun SaveSessionButton(app: CapApp, modifier: Modifier) {
    val session = app.viewedSession
    val exists = app.saved.any { it.session == session }
    val clean = exists && session !in app.dirtySessions
    var confirm by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val label = if (exists) "更新存档" else "保存会话"
    Act(if (clean) "已保存" else if (saving) "保存中" else label, modifier, Style.Alt,
        !saving && !clean && app.viewedRows.isNotEmpty() && !(app.debug && app.session == session),
        if (clean) Glyph.Check else Glyph.Bookmark, height = 42, size = 14) { confirm = true }
    if (confirm) Confirm(
        label, "原始请求、响应和备注可能包含敏感信息，将保存在应用私有目录。",
        "保存到本机", { confirm = false },
    ) {
        saving = true
        app.work {
            try { app.save(session) } finally { saving = false }
        }
    }
}

val sensitiveHeaders =
    setOf(
        "authorization",
        "proxy-authorization",
        "cookie",
        "set-cookie",
        "x-api-key",
        "x-auth-token",
    )

@Composable
internal fun RecordExportSheet(app: CapApp, id: String, rows: List<Json>, close: () -> Unit) {
    // Both formats operate on the same snapshot even if the capture is still running.
    val ids = rememberSaveable(id) { rows.map { it.str("ID") }.toTypedArray() }
    if (ids.isEmpty()) {
        Sheet("导出记录", close) { Note("当前没有可导出的记录。请调整筛选条件或选择其他会话。") }
        return
    }
    ExportSheet(app, id, ids.toList(), rows.all { it.http() && it.str("Source") != JSON_SOURCE }, close)
}
