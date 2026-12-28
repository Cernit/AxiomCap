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
    val practice: SessionSample? = null,
    val customName: String = "",
) {
    val at = saved?.time ?: rows.lastOrNull()?.optLong("At") ?: 0L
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
    val appId = captureApps?.single ?: saved?.appId ?: rows.asSequence().filterNot { it.isReplay() }
        .map { it.str("App") }.distinct().singleOrNull().orEmpty()
    val source = rows.lastOrNull { !it.isReplay() }?.str("Source")?.ifEmpty { null } ?:
        saved?.source?.ifEmpty { null } ?: first?.str("Source")?.ifEmpty { null } ?: "本机记录"
    val temporary = first?.optBoolean("RepeaterTemporary") == true
    val offline = source == "离线明文" || source == HAR_SOURCE || source == JSON_SOURCE
    val readOnly = offline || rows.isNotEmpty() && rows.all { it.optBoolean("ReadOnly") }
    val offlineTitle = first?.title() ?: saved?.offlineTitle?.ifEmpty { null } ?: source
    val apps = (rows.mapNotNull { it.str("App").ifBlank { null } } + appId + captureApps?.packages.orEmpty()).toSet()
    private val hosts = rows.mapNotNull { it.str("Host").ifBlank { null } }.toSet()
    private val hostCount = maxOf(hosts.size, saved?.hostCount ?: 0)
    val ips = rows.mapNotNull { it.str("IP").ifBlank { null } }
    val replays = maxOf(rows.count { it.isReplay() }, saved?.replays ?: 0)
    val modified = maxOf(rows.count { it.modified() }, saved?.modified ?: 0)
    val blocked = maxOf(rows.count { it.str("State") == "已阻断" }, saved?.blocked ?: 0)
    val annotated = rows.any { it.annotated() } ||
        (rows.size < (saved?.count ?: 0) && (saved?.annotations ?: 0) > 0)
    val hasActivity =
        replays > 0 || modified > 0 || (saved?.hits ?: 0) > 0 || rows.any { it.hits().isNotEmpty() }

    fun displayTitle(label: (String) -> String) =
        when {
            temporary -> "临时工作区"
            practice != null -> practice.title
            customName.isNotEmpty() -> customName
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
            source.contains(q, true) || summary().contains(q, true) ||
            rows.any { it.str("Comment").contains(q, true) || it.str("Path").contains(q, true) } ||
            hosts.any { it.contains(q, true) } ||
            ips.any { it.contains(q, true) } ||
            apps.any { it.contains(q, true) || label(it).contains(q, true) }
    }
}

private fun historyOrder(oldestFirst: Boolean = false) =
    compareBy<Session> { if (oldestFirst) it.at else -it.at }.thenBy { it.id }

@Composable
internal fun CapApp.sessions(): List<Session> =
    remember(rows, saved, session, debug, captureSetup.apps, book.nameRevision) {
        val groups = rows.groupBy { it.str("Session") }
        val files = saved.associateBy { it.session }
        (groups.keys + files.keys)
            .map { id ->
                val targets = files[id]?.captureApps ?: captureSetup.apps.takeIf { id == session && it.extended }
                Session(id, groups[id].orEmpty(), files[id], debug && id == session, targets, customName = book.name(id))
            }
            .sortedWith(historyOrder())
    }

private val historyTabs = listOf("全部", "抓包记录", "已导入")

internal fun Session.summary() = when {
    source == HAR_SOURCE -> "HAR 导入"
    source == JSON_SOURCE -> "JSON 导入"
    offline -> "HTTP 导入"
    endAt != null && endAt > at -> elapsed(at, endAt)
    else -> source.sourceLabel()
}

@Composable
internal fun SessionIcon(session: Session, size: Int) {
    when {
        session.offline -> Symbol(Glyph.FileJson, Tone.BLUE, size)
        else -> AppIcon(session.appId, size)
    }
}

@Composable
private fun SessionRow(app: CapApp, s: Session, previous: Session?, action: (String) -> Unit) {
    val menu = remember { OverflowMenu() }
    val state = app.sessionStatus(s.id)
    val writing = s.active || state == "正在写入"
    HLine(Modifier.fillMaxWidth().combinedClickable(
        onClick = { action("切换") }, onLongClick = menu::open,
    ).padding(start = 18.dp, end = 6.dp, top = 13.dp, bottom = 13.dp), 10) {
        SessionIcon(s, 37)
        Column(Modifier.weight(1f)) {
            HLine(space = 5) {
                Label(s.displayTitle(app::label), Modifier.weight(1f, false), 15, bold = true, lines = 1)
                if (s.id == app.personalSession) IconLine(Glyph.CircleCheck, Active, 16)
                if (s.annotated) IconLine(Glyph.BookmarkCheck, Active, 15)
            }
            Gap(3)
            if (s.captureApps != null) Label(memberNames(s.captureApps.packages), size = 13, color = Body, lines = 1)
            val disk = app.storedStatus(s.id)
            val changes = listOf(s.replays to "重放", s.modified to "修改", s.blocked to "阻断")
                .filter { it.first > 0 }.joinToString(" · ") { "${it.first} 次${it.second}" }
            val detail = "${maxOf(s.count, disk?.count ?: 0)} 条 · ${s.summary()}"
            val size = disk?.bytesWritten?.takeIf { it > 0 }?.let { " · " + bytes(it) }.orEmpty()
            val time = stamp(s.at, if (previous != null || app.book.round(s.id) > 1) "MM-dd HH:mm" else "HH:mm")
            Label("$time · $detail$size", size = 13, color = Muted, lines = 2)
            disk?.packets?.let { Label("原始包 · ${it.summary}", size = 13, color = Active) }
            if (disk != null && disk.warning.isNotEmpty()) Label(disk.warning, size = 12, color = Gold)
            if (disk != null && (disk.flagged > 0 || disk.unchecked > 0))
                Label("发现 ${disk.flagged} 条 · 未完成 ${disk.unchecked} 条", size = 12, color = Gold)
            val drafts = app.book.draftCount(if (s.temporary) "" else s.id)
            val summary = listOfNotNull("第 ${app.book.round(s.id)} 轮", changes.ifEmpty { null },
                if (drafts > 0) "$drafts 份草稿" else null).joinToString(" · ")
            Label(summary, size = 12, color = Body, lines = 2)
        }
        HLine(space = 0) {
            Tag(state, when (state) {
                "已保存" -> Tone.GREEN
                "抓包中", "抓包已暂停", "正在写入", "保存不完整", "未写入" -> Tone.ORANGE
                else -> Tone.NEUTRAL
            })
            menu.Button("会话操作", Muted, 18) {
                Item("查看记录", Glyph.Activity) { action("记录") }
                if (!s.temporary) Item("重命名", Glyph.SquarePen) { action("重命名") }
                Item("打开重发器", Glyph.Repeat2) { action("重发") }
                Item("会话分析", Glyph.ChartNoAxesColumn) { action("分析") }
                if (previous != null) Item("对比上一轮", Glyph.Columns2) { action("对比") }
                if (!writing) {
                    Item("导出", Glyph.Share) { action("导出") }
                    Item("删除", Glyph.CircleMinus, destructive = true) { action("删除") }
                }
            }
        }
    }
    DividerLine()
}

@Composable
private fun RoundHeader(app: CapApp, rounds: List<Session>, expanded: Boolean, toggle: () -> Unit) {
    val latest = rounds.first()
    val count = rounds.sumOf { maxOf(it.count, app.storedStatus(it.id)?.count ?: 0) }
    val replays = rounds.sumOf { it.replays }
    val selected = rounds.find { it.id == app.personalSession }
    HLine(Modifier.fillMaxWidth().clickable(onClick = toggle).gutter().padding(vertical = 14.dp), 10) {
        SessionIcon(latest, 37)
        Column(Modifier.weight(1f)) {
            Label(latest.displayTitle(app::label), bold = true, lines = 1)
            Gap(3)
            Label("${rounds.size} 轮 · 原始 ${count - replays} 条 · 重发 $replays 条", size = 13, color = Body)
            if (selected != null) Label("正在查看第 ${app.book.round(selected.id)} 轮", size = 12, color = Active)
        }
        if (latest.active) Tag(app.captureStatus, Tone.ORANGE)
        Link(if (expanded) "收起" else "查看轮次", Active, click = toggle)
    }
    DividerLine(false)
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
    val previousRounds = remember(groups) {
        // A search can hide the preceding round. A comparison still refers
        // to that round, not to the preceding search result.
        groups.groupBy { app.book.family(it.id) }.values.flatMap { family ->
            family.sortedBy { app.book.round(it.id) }.zipWithNext { a, b -> b.id to a }
        }.toMap()
    }
    val shown = remember(groups, index, filtered, annotated, q, savedMatches) {
        groups.filter { s ->
            val type = when (index) {
                1 -> !s.offline && !s.temporary
                2 -> s.offline
                else -> true
            }
            type && (!filtered || s.hasActivity) && (!annotated || s.annotated) &&
                (s.id in savedMatches.orEmpty() || s.matches(q, app::label))
        }
    }
    val families = remember(shown, sort) {
        val order = historyOrder(oldestFirst = sort)
        shown.groupBy { app.book.family(it.id) }.values.map { rounds ->
            rounds.sortedByDescending { app.book.round(it.id) }
        }.sortedWith { a, b -> order.compare(a.first(), b.first()) }
            .groupBy { rounds -> stamp(rounds.first().at, "yyyyMMdd") }
    }
    var expanded by rememberSaveable { mutableStateOf("") }
    val list = rememberLazyListState()
    Column {
        AppBar("会话管理", nav::closeSessions) {
            if (!app.debug) TinyButton(Glyph.Plus, "新建会话") { nav.launch(Feature.NEW) }
            Link("导入", Active, Glyph.FileInput) { nav.launch(Feature.IMPORT) }
            MoreButton { nav.push(WorkspacePage.MORE) }
        }
        if (app.book.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (app.book.issue.isNotEmpty()) Notice(app.book.issue, Tone.GOLD)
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
            if (app.debug && groups.none { it.active }) item {
                Setting(app.captureSetup.displayName(), Glyph.Activity, app.captureStatus, "尚无记录", Tone.ORANGE) {
                    nav.switchSession(app.session, WorkspaceTab.CAPTURE)
                }
            }
            if (index == 0 && q.isEmpty() && !filtered && !annotated && groups.none { it.temporary }) item {
                Setting("临时工作区", Glyph.Clock, "仅内存", "打开临时重发标签") {
                    nav.switchSession("", WorkspaceTab.REPEATER)
                }
                DividerLine()
            }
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
            families.forEach { (day, group) ->
                item(key = "date-$day") {
                    val date = java.util.Calendar.getInstance()
                    val today = stamp(date.timeInMillis, "yyyyMMdd")
                    date.add(java.util.Calendar.DATE, -1)
                    val title = when (day) {
                        today -> "今天"
                        stamp(date.timeInMillis, "yyyyMMdd") -> "昨天"
                        else -> stamp(group.first().first().at, if (day.take(4) == today.take(4)) "M 月 d 日" else "yyyy 年 M 月 d 日")
                    }
                    Label(title, Modifier.gutter().padding(top = 16.dp, bottom = 5.dp), 13, Muted, bold = true)
                }
                for (rounds in group) {
                    val latest = rounds.first()
                    val key = app.book.family(latest.id)
                    if (rounds.size > 1) {
                        item(key = "rounds-$key") {
                            RoundHeader(app, rounds, expanded == key) {
                                expanded = if (expanded == key) "" else key
                            }
                        }
                        if (expanded != key) continue
                    }
                    items(rounds, key = { it.id }) { session ->
                        val previous = previousRounds[session.id]
                        SessionRow(app, session, previous) { op ->
                            id = session.id
                            when (op) {
                                "切换" -> nav.switchSession(id, if (session.temporary) WorkspaceTab.REPEATER else null)
                                "记录" -> nav.switchSession(id, WorkspaceTab.CAPTURE)
                                "重发" -> nav.openRepeaterSession(id)
                                "分析" -> nav.switchSession(id, WorkspaceTab.ANALYSIS)
                                "对比" -> if (previous != null) nav.compareRounds(previous.id, id)
                                else -> want = op
                            }
                        }
                    }
                }
            }
        }
    }
    when (want) {
        "重命名" -> {
            var name by rememberSaveable(id) { mutableStateOf(app.book.name(id)) }
            Sheet("重命名会话", { want = "" }, footer = {
                Footer("保存", "取消", { want = "" }) {
                    app.book.rename(id, name)
                    want = ""
                }
            }) {
                Entry(name, Modifier.gutter().fillMaxWidth(), "会话名称", mono = false) {
                    if (it.length <= 48) name = it
                }
                Note("所有轮次使用同一个名称。留空恢复默认名称。")
            }
        }
        "选项" -> Sheet("会话选项", { want = "" }) {
            Section("仅看重放、修改或命中规则") { Toggle(filtered, "筛选会话") { filtered = it } }
            Section("仅看有标记或备注的会话") { Toggle(annotated, "仅看有标注的会话") { annotated = it } }
            Section("按最早时间排序") { Toggle(sort, "按最早时间排序") { sort = it } }
            Note("本机已保存 ${app.saved.size} 份会话，共 ${bytes(app.saved.sumOf { it.status.bytesWritten })}。")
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
                val impact = "将删除本轮的全部记录、正文、标记、重发草稿和历史，无法撤销。"
                Confirm(if (app.book.siblings(id).size > 1) "删除本轮记录？" else "删除会话？", counts + warning + impact, "删除", { want = "" }) {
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
    Column(Modifier.fillMaxSize()) {
        SessionBar(nav) {
            if (s?.captureApps != null) TinyButton(Glyph.LayoutGrid, "查看应用范围") { showApps = true }
            TinyButton(Glyph.Share, "导出") { nav.push(WorkspacePage.EXPORT) }
            MoreButton { nav.push(WorkspacePage.MORE) }
        }
        if (s != null && !WindowInsets.isImeVisible) HLine(Modifier.fillMaxWidth().gutter().padding(vertical = 7.dp), 7) {
            Label("${stamp(s.at, "MM-dd HH:mm")} · ${s.count} 条 · ${s.source.sourceLabel()}", Modifier.weight(1f), 13, Muted, lines = 2)
            if (s.readOnly) Tag("只读")
            TinyButton(Glyph.Repeat2, "打开重发器") { nav.openRepeaterSession(s.id) }
        }
        Box(Modifier.weight(1f)) { RecordList(nav) }
        if (!WindowInsets.isImeVisible) StoppedActions(nav, s != null && !s.offline && !s.temporary)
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
    ExportSheet(app, id, ids.toList(), rows.all { it.http() && it.str("Source") != JSON_SOURCE }, currentList,
        fromSession = app.viewedSession == id && app.pagedSession, close = close)
}
