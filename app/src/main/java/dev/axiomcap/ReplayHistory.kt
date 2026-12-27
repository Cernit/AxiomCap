package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.semantics.Role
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
internal fun DraftNameSheet(
    draft: ReplayDraft?,
    close: () -> Unit,
    save: suspend (String, String, String) -> String?,
) {
    var name by remember { mutableStateOf(draft?.name.orEmpty()) }
    var group by remember { mutableStateOf(draft?.group.orEmpty()) }
    var note by remember { mutableStateOf(draft?.note.orEmpty()) }
    var error by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Sheet(if (draft == null) "另存为命名副本" else "编辑副本信息", close, footer = {
        if (error.isNotEmpty()) Note(error, true)
        Footer(if (draft == null) "创建副本" else "保存信息", "取消", close, name.isNotBlank() && !saving) {
            saving = true
            scope.launch {
                try {
                    error = save(name, group, note).orEmpty()
                    if (error.isEmpty()) close()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error = mutationMessage(e.message ?: "无法保存副本")
                } finally {
                    saving = false
                }
            }
        }
    }) {
        Section("名称", "${name.length} / 32")
        Entry(name, Modifier.fillMaxWidth().gutter(), "副本名称", mono = false) { if (it.length <= 32) name = it }
        Section("分组", "选填")
        Entry(group, Modifier.fillMaxWidth().gutter(), "分组名称", mono = false) { if (it.length <= 24) group = it }
        Section("备注", "${note.length} / 240")
        Entry(note, Modifier.fillMaxWidth().gutter(), "副本备注", multi = true, minRows = 2, mono = false) {
            if (it.length <= 240) note = it
        }
        Note("命名副本只在内存中保存。发送后保留上次保存的版本，不随会话存档。")
    }
}

@Composable
internal fun DraftTabs(
    app: CapApp, source: Json, selected: String, choose: (String) -> Unit,
) {
    val id = source.str("ID")
    val drafts = app.replayDrafts.values.filter { it.matches(source) && it.key != id }.sortedBy { it.createdAt }
    if (drafts.isEmpty()) return
    val keys = listOf(id) + drafts.map { it.key }
    val scroll = rememberLazyListState()
    LaunchedEffect(selected, keys) {
        val index = keys.indexOf(selected)
        if (index >= 0) scroll.scrollToItem(index)
    }
    Gap(10)
    LazyRow(state = scroll, contentPadding = PaddingValues(horizontal = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(keys, key = { it }) { key ->
            val draft = app.replayDrafts[key]
            val title = if (key == id || draft == null) "临时副本" else
                listOf(draft.group, draft.name).filter { it.isNotEmpty() }.joinToString(" / ")
            val on = selected == key
            Box(Modifier.widthIn(max = 210.dp).background(if (on) Wash else Base, Soft)
                .selectable(on, role = Role.Tab) { choose(key) }.padding(horizontal = 12.dp, vertical = 10.dp)) {
                Label(title, color = if (on) Active else Body, bold = on, lines = 1)
            }
        }
    }
    Gap(8)
    DividerLine(false)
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
internal fun ReplayHistory(app: CapApp, history: List<Json>, compare: (String, String) -> Unit) {
    var query by remember { mutableStateOf("") }
    var all by remember { mutableStateOf(true) }
    var first by remember { mutableStateOf("") }
    val session = app.viewedSession
    val rows = remember(history, query, session, all) {
        val source = if (all) history else history.filter { it.str("Session") == session }
        app.selectRows(source, RecordFilter(query), preserveOrder = true)
    }
    val a = history.find { it.str("ID") == first }
    val refs = remember(rows) { rows.map { PreviewRef(it.str("ID")) } }
    Gap(10)
    Search(query, "搜索重放路径、主机或状态码", Modifier.fillMaxWidth().gutter()) { query = it }
    if (session.isNotEmpty()) {
        Gap(10)
        Box(Modifier.gutter()) {
            Segments(listOf("当前会话", "所有内存记录"), if (all) 1 else 0, 40) { all = it == 1 }
        }
    }
    if (a != null) HLine(Modifier.fillMaxWidth().background(Wash).gutter()) {
        Label("A  " + a.str("Path"), Modifier.weight(1f), mono = true, lines = 2)
        Link("取消对比", Active) { first = "" }
    }
    LazyColumn(Modifier.fillMaxSize()) {
        if (rows.isEmpty()) item { Empty(Glyph.History, "暂无重放记录", "已发送的重放请求可在这里查看和对比。") }
        itemsIndexed(rows, key = { _, x -> x.str("ID") }) { index, x ->
            val id = x.str("ID")
            ReplaySummary(app, x, onClick = { app.previewInOrder(refs[index], refs) }) {
                if (x.str("State") != "发送中" && first != id) {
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
