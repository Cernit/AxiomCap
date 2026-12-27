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
    val workspace = app.repeater.workspace.takeIf { app.tab == WorkspaceTab.REPEATER }
    var all by remember(workspace) { mutableStateOf(workspace == null) }
    var archivedDetail by remember(workspace) { mutableStateOf<Json?>(null) }
    archivedDetail?.let { row ->
        RecordingDetail(app, row.str("Session"), row) { archivedDetail = null }
        return
    }
    val includeArchive = !all && (workspace ?: app.viewedSession) == app.repeater.workspace
    val records = if (includeArchive) app.repeater.records else app.rows
    val history = remember(records, app.viewedSession, workspace, all) {
        records.filter { row ->
            row.isReplay() && when {
                all -> true
                workspace != null -> row.repeaterWorkspace() == workspace
                else -> row.str("Session") == app.viewedSession
            }
        }
    }
    WithRecordComparison(app) { compare ->
        Page("发送历史", nav::back) {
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
                Label(x.clientCode().takeIf { it > 0 }?.toString() ?: x.str("State"),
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
    app: CapApp, history: List<Json>, compare: (String, String) -> Unit, workspace: String?,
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
    Search(query, "搜索重放路径、主机或状态码", Modifier.fillMaxWidth().gutter()) { query = it }
    if (app.viewedSession.isNotEmpty() || workspace != null) {
        Gap(10)
        Box(Modifier.gutter()) {
            Segments(listOf(if (workspace == "") "临时工作区" else "当前会话", "所有内存记录"),
                if (all) 1 else 0, 40) { showAll(it == 1); first = "" }
        }
    }
    if (a != null) HLine(Modifier.fillMaxWidth().background(Wash).gutter()) {
        Label("A  " + a.str("Path"), Modifier.weight(1f), mono = true, lines = 2)
        Link("取消对比", Active) { first = "" }
    }
    LazyColumn(Modifier.fillMaxSize()) {
        if (rows.isEmpty()) item { Empty(Glyph.History, "暂无重放记录", "已发送的重放请求可在这里查看和对比。") }
        items(rows, key = { it.str("ID") }) { x ->
            val id = x.str("ID")
            ReplaySummary(app, x, onClick = {
                if (x.archiveOnly) showArchive(x) else app.previewInOrder(PreviewRef(id), refs)
            }) {
                if (x.archiveOnly) Tag("存档")
                else if (x.str("State") != "发送中" && first != id) {
                    Link(if (a == null) "选作 A" else "与 A 对比", Active) {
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
    Sheet("发送历史", close, scrollable = false) {
        Note("只列出与当前记录同源的重放。点一条恢复当时的请求，替换当前编辑内容。不会自动发送。")
        if (issue.isNotBlank()) Note(issue, true)
        LazyColumn(Modifier.fillMaxSize()) {
            if (history.isEmpty()) item { Empty(Glyph.History, "尚未重放", "发送后可在这里恢复各次请求。") }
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
                                issue = e.message ?: "无法恢复此版本"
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
