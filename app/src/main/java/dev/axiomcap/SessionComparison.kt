package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

internal data class ArchivePosition(val session: String, val id: String, val offset: Long)

private class SessionSide(val index: AnalysisIndex, val archive: Boolean)

@Composable
private fun comparisonSide(app: CapApp, session: Session, current: AnalysisIndex, merge: Boolean): Result<SessionSide>? {
    if (session.id == app.viewedSession) return Result.success(SessionSide(current, false))
    val archive = session.saved != null && !session.saved.status.closing && !session.active
    val rows = if (archive) null else session.rows
    val result by key(session.id, session.saved, rows, merge, app.protoLibrary.active) {
        produceState<Result<SessionSide>?>(null) {
            try {
                value = Result.success(SessionSide(readAnalysisIndex(app.recordings.root, session.id, rows, merge), archive))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { value = Result.failure(e) }
        }
    }
    return result
}

@Composable
internal fun SessionComparison(nav: WorkspaceNavigator, view: AnalysisView, current: AnalysisIndex) {
    val app = nav.app
    val sessions = app.analysisSessions().filter { it.rows.isNotEmpty() || it.saved?.status?.closing == false }
    if (sessions.size < 2) {
        Scroll {
            Empty(Glyph.History, uiText(R.string.two_sessions_required), uiText(R.string.import_another_har_or_axiomcap_session)) {
                Link(uiText(R.string.import_records), Active, Glyph.FileInput) { nav.launch(Feature.IMPORT) }
            }
        }
        return
    }
    val b = sessions.find { it.id == (view.sessions?.second ?: app.viewedSession) } ?: sessions.first()
    val a = sessions.find { it.id == view.sessions?.first && it.id != b.id } ?: sessions.first { it.id != b.id }
    LaunchedEffect(a.id, b.id) { view.sessions = a.id to b.id }
    var slot by rememberSaveable { mutableStateOf("") }
    var attempt by remember { mutableIntStateOf(0) }
    fun Session.description() = displayTitle(app::label) to uiText(R.string.operation_count, stamp(at, "MM-dd HH:mm:ss"), count)
    Column(Modifier.fillMaxSize()) {
        ComparisonChoices(uiText(R.string.sessions), a.description(), b.description(), { slot = it }) {
            view.sessions = b.id to a.id
        }
        DividerLine(false)
        key(a.id, b.id, attempt) {
            val left = comparisonSide(app, a, current, view.merge)
            val right = comparisonSide(app, b, current, view.merge)
            when {
                left == null || right == null -> LoadingProgress()
                left.isFailure || right.isFailure -> Notice(uiText(R.string.cant_read_session_switch_sessions_or), Tone.GOLD) { attempt++ }
                else -> SessionDeltaList(a to left.getOrThrow(), b to right.getOrThrow()) { side, event, rows ->
                    if (side.second.archive) view.archived = ArchivePosition(side.first.id, event.id, event.offset)
                    else app.openAnalysisEvent(event, rows)
                }
            }
        }
    }
    if (slot.isNotEmpty()) {
        val left = slot == "A"
        val other = if (left) b else a
        Sheet(uiText(R.string.sessioncomparison_select_session, slot), { slot = "" }, scrollable = false) {
            LazyColumn(Modifier.weight(1f, fill = false)) {
                items(sessions.filter { it.id != other.id }, key = { it.id }) { session ->
                    val (name, sub) = session.description()
                    Setting(name, if (session.offline) Glyph.FileJson else Glyph.History, subtitle = sub) {
                        view.sessions = if (left) session.id to other.id else other.id to session.id
                        slot = ""
                    }
                    DividerLine()
                }
            }
        }
    }
}

@Composable
private fun SessionDeltaList(
    a: Pair<Session, SessionSide>, b: Pair<Session, SessionSide>,
    open: (Pair<Session, SessionSide>, AnalysisEvent, List<AnalysisEvent>) -> Unit,
) {
    val left = a.second.index
    val right = b.second.index
    val changes by produceState<List<RouteDelta>?>(null, left, right) {
        value = withContext(Dispatchers.Default) { sessionChanges(left, right) }
    }
    val all = changes
    if (all == null) {
        LoadingProgress()
        return
    }
    val added = all.filter { it.a == null }
    val removed = all.filter { it.b == null }
    val changed = all.filter { it.a != null && it.b != null }
    var selected by remember { mutableStateOf<InterfaceKey?>(null) }
    val limited = left.incomplete || right.incomplete || a.first.count > left.total || b.first.count > right.total
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 18.dp)) {
        item {
            Section(uiText(R.string.endpoint_changes), uiText(R.string.sessioncomparison_endpoints, left.routes.size, right.routes.size))
            Label(uiText(R.string.added_removed_changed, added.size, removed.size, changed.size), Modifier.gutter(), 14, Body)
            if (limited) Note(uiText(R.string.some_records_or_fields_werent_loaded), true)
            Note(uiText(R.string.comparing_record_counts_statuses_and_visible, left.records.size, right.records.size))
            if (all.isEmpty()) Note(uiText(R.string.no_endpoint_changes_in_loaded_samples))
        }
        for ((heading, group) in listOf(uiText(R.string.added_endpoints) to added, uiText(R.string.removed_endpoints) to removed, uiText(R.string.changed_endpoints) to changed)) {
            if (group.isEmpty()) continue
            item { Section(heading, uiText(R.string.count, group.size)) }
            items(group) { delta ->
                HLine(Modifier.fillMaxWidth().clickable { selected = delta.route }.gutter().padding(vertical = 12.dp), 8) {
                    MethodBadge(delta.route)
                    Column(Modifier.weight(1f)) {
                        Endpoint(delta.route.path, lines = 3)
                        Label(delta.route.host, size = 12, color = Muted, lines = 1)
                        delta.changes.firstOrNull()?.let {
                            Label("${it.label}  ${it.a} → ${it.b}", size = 12, color = Body, lines = 2)
                        }
                    }
                    Label("${delta.a?.records?.size ?: 0} → ${delta.b?.records?.size ?: 0}", size = 13, color = Muted)
                    IconLine(Glyph.ChevronRight, Faint, 16)
                }
                DividerLine()
            }
        }
    }
    val delta = all.find { it.route == selected } ?: return
    Sheet("${delta.route.badge} ${delta.route.path}", { selected = null }, scrollable = false) {
        LazyColumn(Modifier.weight(1f, fill = false)) {
            if (delta.changes.isNotEmpty()) item { Section(uiText(R.string.sample_changes), "A → B") }
            items(delta.changes) { change -> ChangeLine(change) }
            for ((slot, side, samples) in listOf(Triple("A", a, delta.a), Triple("B", b, delta.b))) {
                if (samples == null) continue
                item { Section("$slot · " + if (side.second.archive) uiText(R.string.archived_records) else uiText(R.string.loaded_records), uiText(R.string.count_records, samples.records.size)) }
                items(samples.records) { event ->
                    EvidenceRow(event) {
                        selected = null
                        open(side, event, samples.records)
                    }
                }
            }
        }
    }
}
