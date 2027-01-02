package dev.axiomcap

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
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
        saved?.source?.ifEmpty { null } ?: first?.str("Source")?.ifEmpty { null } ?: uiText(R.string.local_records)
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
            temporary -> uiText(R.string.temporary_workspace)
            practice != null -> practice.title
            customName.isNotEmpty() -> customName
            source == HAR_SOURCE && hostCount > 1 -> uiText(R.string.har_hosts, hostCount)
            source == JSON_SOURCE && appId.isNotEmpty() -> label(appId)
            source == JSON_SOURCE && hostCount > 1 -> uiText(R.string.axiomcap_hosts, hostCount)
            offline -> offlineTitle
            captureApps?.extended == true -> captureApps.summary
            rows.isEmpty() && at == 0L -> uiText(R.string.sessions_local_records) + id.take(6)
            else -> label(appId)
        }

    fun matches(query: String, label: (String) -> String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return true
        return id.contains(q, true) ||
            displayTitle(label).contains(q, true) ||
            source.sourceLabel().contains(q, true) || summary().contains(q, true) ||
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

private val historyTabs get() = listOf(uiText(R.string.all), uiText(R.string.captures), uiText(R.string.imported))

internal fun Session.summary() = when {
    source == HAR_SOURCE -> uiText(R.string.har_import)
    source == JSON_SOURCE -> uiText(R.string.json_import)
    offline -> uiText(R.string.http_import)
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
private fun SessionRow(app: CapApp, s: Session, action: (String) -> Unit) {
    val menu = remember { OverflowMenu() }
    val state = app.sessionStatus(s.id)
    val writing = s.active || state == uiText(R.string.saving)
    HLine(Modifier.fillMaxWidth().combinedClickable(
        onClick = { action(uiText(R.string.label_switch)) }, onLongClick = menu::open,
    ).padding(start = 18.dp, end = 6.dp, top = 13.dp, bottom = 13.dp), 10) {
        SessionIcon(s, 37)
        Column(Modifier.weight(1f)) {
            HLine(space = 5) {
                Label(s.displayTitle(app::label), Modifier.weight(1f, false), 15, bold = true, lines = 1)
                AnimatedVisibility(
                    visible = s.id == app.personalSession,
                    enter = fadeIn(tween(180)) + expandHorizontally(tween(180)),
                    exit = fadeOut(tween(120)) + shrinkHorizontally(tween(140)),
                ) { IconLine(Glyph.CircleCheck, Active, 16) }
                if (s.annotated) IconLine(Glyph.BookmarkCheck, Active, 15)
            }
            Gap(4)
            if (s.captureApps != null) {
                Label(memberNames(s.captureApps.packages), size = 13, color = Body, lines = 1)
                Gap(2)
            }
            val disk = app.storedStatus(s.id)
            val changes = listOf(s.replays to uiText(R.string.replay), s.modified to uiText(R.string.edit), s.blocked to uiText(R.string.block))
                .filter { it.first > 0 }.joinToString(" · ") { uiText(R.string.session_change_count, it.first, it.second) }
            val detail = uiText(R.string.session_count_summary, maxOf(s.count, disk?.count ?: 0), s.summary())
            val size = disk?.bytesWritten?.takeIf { it > 0 }?.let { " · " + bytes(it) }.orEmpty()
            val time = stamp(s.at)
            Label("$time · $detail$size", size = 13, color = Muted, lines = 2)
            disk?.packets?.let { Label(uiText(R.string.sessions_raw_packets, it.summary), size = 13, color = Active, lines = 2) }
            if (disk != null && disk.warning.isNotEmpty()) Label(disk.warning, size = 12, color = Gold)
            if (disk != null && (disk.flagged > 0 || disk.unchecked > 0))
                Label(uiText(R.string.findings_unfinished, disk.flagged, disk.unchecked), size = 12, color = Gold)
            val drafts = app.book.draftCount(if (s.temporary) "" else s.id)
            val summary = listOfNotNull(changes.ifEmpty { null },
                if (drafts > 0) uiText(R.string.drafts, drafts) else null).joinToString(" · ")
            if (summary.isNotEmpty()) {
                Gap(3)
                Label(summary, size = 12, color = Body, lines = 2)
            }
        }
        HLine(space = 0) {
            Box(Modifier.widthIn(max = 96.dp)) {
                Tag(state, when (state) {
                    uiText(R.string.saved) -> Tone.GREEN
                    uiText(R.string.sessions_capturing), uiText(R.string.capture_paused), uiText(R.string.saving), uiText(R.string.partially_saved), uiText(R.string.not_saved) -> Tone.ORANGE
                    else -> Tone.NEUTRAL
                })
            }
            menu.Button(uiText(R.string.session_actions), Muted, 18) {
                Item(uiText(R.string.view_records), Glyph.Activity) { action(uiText(R.string.sessions_records)) }
                if (!s.temporary) Item(uiText(R.string.rename), Glyph.SquarePen) { action(uiText(R.string.rename)) }
                Item(uiText(R.string.open_repeater), Glyph.Repeat2) { action(uiText(R.string.repeater)) }
                Item(uiText(R.string.sessions_analyze_session), Glyph.ChartNoAxesColumn) { action(uiText(R.string.analysis)) }
                if (!writing) {
                    Item(uiText(R.string.export), Glyph.Share) { action(uiText(R.string.export)) }
                    Item(uiText(R.string.delete), Glyph.CircleMinus, destructive = true) { action(uiText(R.string.delete)) }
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
    val days = remember(shown, sort) {
        shown.sortedWith(historyOrder(oldestFirst = sort)).groupBy { stamp(it.at, "yyyyMMdd") }
    }
    val list = rememberLazyListState()
    Column {
        AppBar(Feature.HISTORY.title, nav::closeSessions) {
            if (!app.debug) TinyButton(Glyph.Plus, uiText(R.string.new_session)) { nav.launch(Feature.NEW) }
            Link(uiText(R.string.label_import), Active, Glyph.FileInput) { nav.launch(Feature.IMPORT) }
            MoreButton { nav.push(WorkspacePage.MORE) }
        }
        if (app.book.loading) LoadingProgress()
        if (app.book.issue.isNotEmpty()) Notice(app.book.issue, Tone.GOLD)
        HLine(Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp, top = 4.dp, bottom = 4.dp), 6) {
            Search(query, uiText(R.string.search_sessions_hosts_or_notes), Modifier.weight(1f)) {
                query = it
                list.requestScrollToItem(0)
            }
            val filterColor by animateColorAsState(if (filtered || annotated || sort) Active else Ink,
                tween(180), label = "sessionFilter")
            TinyButton(Glyph.ListFilter, uiText(R.string.filter_sessions), filterColor) { want = uiText(R.string.options) }
        }
        Tabs(historyTabs, index) {
            index = it
            list.requestScrollToItem(0)
        }
        LazyColumn(Modifier.fillMaxSize().pageEntrance(index), state = list, contentPadding = PaddingValues(bottom = 16.dp)) {
            if (app.debug && groups.none { it.active }) item {
                GroupCard(Modifier.padding(top = 8.dp)) {
                    Setting(app.captureSetup.displayName(), Glyph.Activity, app.captureStatus, uiText(R.string.no_records), Tone.ORANGE) {
                        nav.switchSession(app.session, WorkspaceTab.CAPTURE)
                    }
                }
            }
            if (index == 0 && q.isEmpty() && !filtered && !annotated && groups.none { it.temporary }) item {
                GroupCard(Modifier.padding(top = 8.dp)) {
                    Setting(uiText(R.string.temporary_workspace), Glyph.Clock, uiText(R.string.in_memory), uiText(R.string.open_temporary_tabs)) {
                        nav.switchSession("", WorkspaceTab.REPEATER)
                    }
                }
            }
            if (filtered) item { Link(uiText(R.string.replays_edits_or_rule_matches_only)) { filtered = false } }
            if (annotated) item { Link(uiText(R.string.marked_or_annotated_sessions_only_clear)) { annotated = false } }
            if (app.historyError.isNotEmpty()) item {
                Notice(uiText(R.string.sessions_retry, app.historyError), Tone.GOLD) { app.work { app.reloadFiles() } }
            }
            if (shown.isEmpty()) item {
                when {
                    savedMatches == null -> LoadingProgress()
                    q.isNotEmpty() || filtered || annotated -> Empty(Glyph.Search, uiText(R.string.no_matching_sessions), uiText(R.string.try_another_keyword_or_adjust_filters)) {
                        Link(uiText(R.string.clear_search_and_filters), Active) { query = ""; filtered = false; annotated = false }
                    }
                    else -> Empty(Glyph.History, uiText(R.string.no_sessions_yet), uiText(R.string.start_a_capture_or_import_records)) {
                        Act(uiText(R.string.import_records), Modifier.widthIn(min = 168.dp), Style.Alt) { nav.launch(Feature.IMPORT) }
                    }
                }
            }
            days.forEach { (day, group) ->
                item(key = "date-$day") {
                    val date = java.util.Calendar.getInstance()
                    val today = stamp(date.timeInMillis, "yyyyMMdd")
                    date.add(java.util.Calendar.DATE, -1)
                    val title = when (day) {
                        today -> uiText(R.string.today)
                        stamp(date.timeInMillis, "yyyyMMdd") -> uiText(R.string.yesterday)
                        else -> stamp(group.first().at, if (day.take(4) == today.take(4)) uiText(R.string.month_day) else uiText(R.string.year_month_day))
                    }
                    Section(title)
                }
                items(group, key = { it.id }) { session ->
                    SessionRow(app, session) { op ->
                        id = session.id
                        when (op) {
                            uiText(R.string.label_switch) -> nav.switchSession(id, if (session.temporary) WorkspaceTab.REPEATER else null)
                            uiText(R.string.sessions_records) -> nav.switchSession(id, WorkspaceTab.CAPTURE)
                            uiText(R.string.repeater) -> nav.openRepeaterSession(id)
                            uiText(R.string.analysis) -> nav.switchSession(id, WorkspaceTab.ANALYSIS)
                            else -> want = op
                        }
                    }
                }
            }
        }
    }
    when (want) {
        uiText(R.string.rename) -> {
            var name by rememberSaveable(id) { mutableStateOf(app.book.name(id)) }
            Sheet(uiText(R.string.rename_session), { want = "" }, footer = {
                Footer(uiText(R.string.save), uiText(R.string.cancel), { want = "" }) {
                    app.book.rename(id, name)
                    want = ""
                }
            }) {
                Entry(name, Modifier.gutter().fillMaxWidth(), uiText(R.string.session_name), mono = false) {
                    if (it.length <= 48) name = it
                }
                Note(uiText(R.string.leave_blank_to_restore_the_default))
            }
        }
        uiText(R.string.options) -> Sheet(uiText(R.string.session_options), { want = "" }) {
            GroupCard {
                Section(uiText(R.string.only_replays_edits_or_rule_matches)) { Toggle(filtered, uiText(R.string.filter_sessions)) { filtered = it } }
                Section(uiText(R.string.only_sessions_with_marks_or_notes)) { Toggle(annotated, uiText(R.string.annotated_sessions_only)) { annotated = it } }
                Section(uiText(R.string.oldest_first)) { Toggle(sort, uiText(R.string.oldest_first)) { sort = it } }
            }
            Note(uiText(R.string.saved_locally_sessions, app.saved.size, bytes(app.saved.sumOf { it.status.bytesWritten })))
        }
        uiText(R.string.export) -> {
            val session = groups.find { it.id == id }
            ExportSheet(app, id, startHar = session?.source != JSON_SOURCE &&
                session?.rows?.all(Json::http) != false) { want = "" }
        }
        uiText(R.string.delete) -> {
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
                val counts = uiText(R.string.working_set_records_archive, target.optInt("workingSetCount"), target.optInt("historyCount"))
                val warning = if (target.optBoolean("damaged")) uiText(R.string.archive_may_be_damaged_or_incomplete) else ""
                val impact = uiText(R.string.this_permanently_deletes_all_records_bodies)
                Confirm(uiText(R.string.delete_session), counts + warning + impact, uiText(R.string.delete), { want = "" }) {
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
            if (s?.captureApps != null) TinyButton(Glyph.LayoutGrid, uiText(R.string.view_app_scope)) { showApps = true }
            TinyButton(Glyph.Share, uiText(R.string.export)) { nav.push(WorkspacePage.EXPORT) }
            MoreButton { nav.push(WorkspacePage.MORE) }
        }
        if (s != null && !WindowInsets.isImeVisible) HLine(Modifier.fillMaxWidth().gutter().padding(vertical = 7.dp), 7) {
            Label(uiText(R.string.session_metadata, stamp(s.at, "MM-dd HH:mm"), s.count, s.source.sourceLabel()), Modifier.weight(1f), 13, Muted, lines = 2)
            if (s.readOnly) Tag(uiText(R.string.read_only))
            TinyButton(Glyph.Repeat2, uiText(R.string.open_repeater)) { nav.openRepeaterSession(s.id) }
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
        Sheet(uiText(R.string.export_records), close) { Note(uiText(R.string.no_records_to_export_adjust_filters)) }
        return
    }
    ExportSheet(app, id, ids.toList(), rows.all { it.http() && it.str("Source") != JSON_SOURCE }, currentList,
        fromSession = app.viewedSession == id && app.pagedSession, close = close)
}
