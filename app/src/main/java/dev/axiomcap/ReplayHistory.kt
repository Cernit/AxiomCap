package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

// A replay may itself have been edited and resent. Follow the archived parent
// IDs, not the URL, so unrelated requests to the same endpoint stay separate.
internal fun replayFamily(rows: List<Json>, source: Json, includeOriginal: Boolean = false): List<Json> {
    val members = rows.filter { it.str("Session") == source.str("Session") }
    val parents = members.associate { it.str("ID") to it.str("Parent") }
    val family = mutableSetOf<String>()
    var root = source.str("ID")
    while (family.add(root)) {
        root = parents[root]?.takeIf { it.isNotBlank() } ?: break
    }
    val children = members.groupBy { it.str("Parent") }
    val queue = ArrayDeque(family)
    while (queue.isNotEmpty()) {
        children[queue.removeFirst()]?.forEach {
            val id = it.str("ID")
            if (family.add(id)) queue.addLast(id)
        }
    }
    return members.filter { it.str("ID") in family && (includeOriginal || it.str("Parent").isNotEmpty()) }
}

@Composable
internal fun ReplayHistoryPage(nav: WorkspaceNavigator) {
    val app = nav.app
    val workspace = app.repeater.workspace
    var all by remember(workspace) { mutableStateOf(false) }
    var archivedDetail by remember(workspace) { mutableStateOf<Json?>(null) }
    archivedDetail?.let { row ->
        RecordingDetail(app, row.str("Session"), row) { archivedDetail = null }
        return
    }
    val records = if (all) app.rows else app.repeater.records
    val history = remember(records, workspace, all) {
        records.filter { row -> row.isReplay() && (all || row.repeaterWorkspace() == workspace) }
    }
    WithRecordComparison(app) { compare ->
        Page(uiText(R.string.send_history), nav::back) {
            ReplayHistory(app, history, compare, workspace, all, { archivedDetail = it }) { all = it }
        }
    }
}

@Composable
internal fun ReplaySummary(app: CapApp, x: Json, onClick: () -> Unit, action: @Composable () -> Unit = {}) {
    HLine(Modifier.fillMaxWidth().recordMark(x).clickable(onClick = onClick)
        .gutter().padding(vertical = 12.dp)) {
        Column(Modifier.weight(1f)) {
            HLine {
                Label(x.str("Method"), color = x.methodColor(), mono = true)
                Label(x.str("Path"), Modifier.weight(1f), mono = true, lines = 2)
                Label(x.clientCode().takeIf { it > 0 }?.toString() ?: x.str("State").recordLabel(),
                    color = if (x.isFailure()) Danger else Body, mono = true)
            }
            Gap(4)
            Label(x.str("Origin") + " · " + app.number(x), mono = true, size = 12, color = Muted, lines = 1)
            Gap(3)
            Label(stamp(x.optLong("At"), "MM-dd HH:mm:ss") + " · ${x.optLong("Duration")} ms · " +
                bytes(x.optLong("Size")), color = Muted, size = 12)
        }
        action()
    }
    DividerLine()
}

@Composable
private fun ReplayHistory(
    app: CapApp, history: List<Json>, compare: (String, String) -> Unit, workspace: String,
    all: Boolean, showArchive: (Json) -> Unit, showAll: (Boolean) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var first by remember { mutableStateOf("") }
    val rows = remember(history, query) {
        if (query.isBlank()) history else {
            // Native snapshot selection only accepts live IDs. Preserve the
            // same ordering when older, read-only archive hits are included.
            val live = app.selectRows(history.filterNot { it.archiveOnly }, RecordFilter(query), preserveOrder = true).toSet()
            val term = query.trim()
            history.filter { row ->
                if (!row.archiveOnly) row in live
                else row.str("Path").contains(term, true) || row.str("Origin").contains(term, true) ||
                    row.str("Method").contains(term, true) || row.clientCode().toString().contains(term)
            }
        }
    }
    val a = history.find { !it.archiveOnly && it.str("ID") == first }
    val refs = remember(rows) { rows.filterNot { it.archiveOnly }.map { PreviewRef(it.str("ID")) } }
    Gap(10)
    Search(query, uiText(R.string.search_replay_path_host_or_status), Modifier.fillMaxWidth().gutter()) { query = it }
    Gap(10)
    Box(Modifier.gutter()) {
        Segments(listOf(if (workspace.isEmpty()) uiText(R.string.temporary_workspace) else uiText(R.string.comparison_current_session), uiText(R.string.all_in_memory)),
            if (all) 1 else 0, 40) { showAll(it == 1); first = "" }
    }
    if (a != null) HLine(Modifier.fillMaxWidth().background(Wash).gutter()) {
        Label("A  " + a.str("Path"), Modifier.weight(1f), mono = true, lines = 2)
        Link(uiText(R.string.cancel_comparison), Active) { first = "" }
    }
    LazyColumn(Modifier.fillMaxSize()) {
        if (rows.isEmpty()) item { Empty(Glyph.History, uiText(R.string.no_replays_yet), uiText(R.string.view_and_compare_replayed_requests_here)) }
        items(rows, key = { it.str("ID") }) { x ->
            val id = x.str("ID")
            ReplaySummary(app, x, onClick = {
                if (x.archiveOnly) showArchive(x) else app.previewInOrder(PreviewRef(id), refs)
            }) {
                if (x.archiveOnly) Tag(uiText(R.string.replayhistory_archive))
                else if (x.str("State") != "发送中" && first != id) {
                    Link(if (a == null) uiText(R.string.set_as_a) else uiText(R.string.compare_with_a), Active) {
                        if (a == null) first = id
                        else compare(first, id)
                    }
                }
            }
        }
    }
}

@Composable
internal fun ReplayVersionSheet(
    app: CapApp, source: Json, close: () -> Unit, load: (Json) -> Unit,
) {
    val history = remember(app.rows, source.str("ID")) { app.relations(source).replays }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    Sheet(uiText(R.string.send_history), close, scrollable = false) {
        Note(uiText(R.string.showing_replays_of_the_same_original))
        if (issue.isNotBlank()) Note(issue, true)
        LazyColumn(Modifier.fillMaxSize()) {
            if (history.isEmpty()) item { Empty(Glyph.History, uiText(R.string.no_replays), uiText(R.string.restore_previous_requests_here_after_sending)) }
            items(history, key = { it.str("ID") }) { row ->
                ReplaySummary(app, row, onClick = {
                    if (!busy) {
                        busy = true
                        scope.launch {
                            try {
                                val version = withContext(Dispatchers.Default) {
                                    Bridge.invoke("detail", "ID" to row.str("ID")).getJSONObject("Request")
                                }
                                load(version)
                                close()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                issue = e.message ?: uiText(R.string.cant_restore_this_version)
                            } finally {
                                busy = false
                            }
                        }
                    }
                }) { IconLine(Glyph.RotateCcw, Active, 18) }
            }
        }
    }
}
