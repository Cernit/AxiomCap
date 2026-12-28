package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

@Composable
internal fun SelectRecords(app: CapApp, close: () -> Unit) {
    WithRecordComparison(app, session = app.viewedSession) { compare ->
        RecordSelection(app, close, compare)
    }
}

@Composable
private fun RecordSelection(app: CapApp, close: () -> Unit, compare: (String, String) -> Unit) {
    val session = app.viewedSession
    // Hold the session boundary or, for a memory-only source, the visible
    // IDs. "Select all" must never include newly arriving requests.
    val base = retain { if (app.sessionSelection) app.listSnapshot() else null }
    val initial = rememberSaveable(session) {
        if (base == null) app.filteredRows.map { it.str("ID") }.toTypedArray() else emptyArray()
    }
    // Even 100k selected IDs must never enter the Android saved-state bundle.
    var selected by retain { mutableStateOf<Set<String>>(emptySet()) }
    var query by rememberSaveable { mutableStateOf("") }
    val list = rememberLazyListState()
    val request = remember(base, query) { base?.copy(within = query) }
    val window = rememberSessionWindow(app, request, list, headers = 0)
    val page = window?.page
    var selecting by remember { mutableStateOf(false) }
    var selectedQuery by remember { mutableStateOf<SessionQuery?>(null) }
    val scope = rememberCoroutineScope()
    var marking by rememberSaveable { mutableStateOf(false) }
    var exporting by rememberSaveable { mutableStateOf(false) }
    val current = remember(app.viewedRows) { app.viewedRows.associateBy { it.str("ID") } }
    val chosen = remember(current, selected) { if (base != null) emptyList() else selected.mapNotNull { current[it] } }
    val candidates = remember(current, initial) { initial.mapNotNull { current[it] } }
    val indexed = sessionTags(app, candidates, query.isNotBlank())
    val shown = remember(candidates, query, indexed) {
        app.selectRows(candidates, RecordFilter(query), indexed = indexed, preserveOrder = true)
    }
    val count = page?.count ?: shown.size
    val missing = if (base == null) selected.size - chosen.size else 0
    val ready = selected.isNotEmpty() && missing == 0 && !selecting
    var comparable by remember(selected) { mutableStateOf(false) }
    LaunchedEffect(selected) {
        if (base != null && selected.size == 2) {
            try {
                comparable = selected.all { app.readRecord(session, it).let { row -> row.http() && !row.ticket() } }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { comparable = false }
        }
    }
    val canCompare = ready && selected.size == 2 &&
        if (base != null) comparable else chosen.all { it.http() && !it.ticket() }
    val hidden = if (query.isBlank() || base != null) 0 else chosen.size - shown.count { it.str("ID") in selected }
    fun clearSelection() {
        selected = emptySet()
        selectedQuery = null
    }
    Page("多选记录", close, action = {
        if (selected.isNotEmpty() && !selecting) Link("取消选择") { clearSelection() }
    }, footer = {
        FooterRow {
            Act("标记颜色", Modifier.weight(1f), Style.Alt, ready, size = 14) { marking = true }
            Act("对比", Modifier.weight(.8f), Style.Alt, canCompare, size = 14) {
                compare(selected.first(), selected.last())
            }
            Act("导出", Modifier.weight(1.2f), enabled = ready, size = 14) {
                exporting = true
            }
        }
    }) {
        Gap(8)
        Search(query, "在当前列表中搜索", Modifier.fillMaxWidth().gutter()) {
            query = it
            list.requestScrollToItem(0)
        }
        HLine(Modifier.gutter().heightIn(min = 48.dp)) {
            Label("已选 ${selected.size} 条", Modifier.weight(1f), size = 16, bold = true)
            if (count > 0 && window?.busy != true && !selecting && window?.issue.isNullOrEmpty()) {
                val selectedAll = if (request != null) selectedQuery == request || query.isBlank() && selected.size == count
                    else shown.all { it.str("ID") in selected }
                Link(if (selectedAll) "取消全选" else "全选结果 ($count)", Active) {
                    selecting = true
                    scope.launch {
                        try {
                            val previous = selected
                            val ids = request?.ids(app) ?: shown.map { it.str("ID") }
                            selected = withContext(Dispatchers.Default) {
                                if (selectedAll) previous - ids.toSet() else previous + ids
                            }
                            selectedQuery = if (selectedAll) null else request
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            app.message = mutationMessage(e.message ?: "无法读取所选记录")
                        } finally { selecting = false }
                    }
                }
            }
        }
        if (missing > 0) HLine(Modifier.gutter()) {
            Label("$missing 条已选记录已移出内存", Modifier.weight(1f), color = Danger)
            Link("从选择中移除") { selected = selected.filterTo(linkedSetOf()) { it in current } }
        } else when {
            hidden > 0 -> Note("还有 $hidden 条已选记录被搜索词隐藏。清除搜索可查看。", true)
            base != null && query.isNotBlank() && selected.isNotEmpty() ->
                Note("标记和导出会包含所有已选记录。清除搜索可查看完整列表。")
            canCompare -> Note("对比顺序为 A → B，取消后重新勾选可调整顺序。")
            else -> Note("选择两条 HTTP 记录即可对比。新到的记录不会加入本次选择。")
        }
        DividerLine(false)
        if (selecting || window?.busy == true) androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth())
        if (window != null && window.issue.isNotEmpty()) Note(window.issue, true)
        if (window == null || page != null) LazyColumn(Modifier.fillMaxSize(), state = list) {
            if (count == 0 && window?.busy != true && window?.issue.isNullOrEmpty()) item {
                Empty(Glyph.Search, "没有可选记录", "可更换搜索词或返回列表调整筛选条件。")
            }
            items(count, key = { (page?.get(it) ?: shown.getOrNull(it))?.str("ID") ?: "loading-$it" }) { i ->
                val row = page?.get(i) ?: shown.getOrNull(i)
                if (row == null) LoadingRow() else {
                    val id = row.str("ID")
                    val slot = if (!canCompare || id !in selected) "" else if (id == selected.first()) "A" else "B"
                    SelectionRow(row, id in selected, slot) { value ->
                        if (!selecting) {
                            selectedQuery = null
                            selected = if (value) selected + id else selected - id
                        }
                    }
                    DividerLine()
                }
            }
        }
    }
    if (marking) {
        val targets = remember { chosen }
        var color by remember { mutableStateOf<String?>(null) }
        var busy by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf("") }
        Sheet("批量标记", { marking = false }, footer = {
            if (error.isNotEmpty()) Note(error, true)
            Footer("应用标记", "取消", { marking = false }, !busy && ready && color != null) {
                val highlight = color ?: return@Footer
                busy = true
                app.work {
                    try {
                        val count = if (base != null) app.markSessionRows(session, selected, highlight)
                            else app.markRecords(session, targets, highlight)
                        app.message = if (count > 0) "已更新 $count 条记录的颜色" else "颜色没有变化"
                        marking = false
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        error = e.message ?: "无法更新标记"
                    } finally {
                        busy = false
                    }
                }
            }
        }) {
            val colorName = color?.let { if (it.isEmpty()) "无颜色" else annotationChoices[it] }.orEmpty()
            Section("已选 ${selected.size} 条", colorName)
            MarkerPicker(color) { color = it }
            Note("替换所选记录的颜色，保留各自的备注。选择无颜色可批量清除标记。")
            if (!ready) Note("部分记录已移出内存，请返回重新选择。", true)
        }
    }
    if (exporting) {
        if (base == null) RecordExportSheet(app, session, chosen) { exporting = false }
        else ExportSheet(app, session, remember { selected.toList() }, startHar = canCompare,
            fromSession = true) { exporting = false }
    }
}

@Composable
private fun SelectionRow(row: Json, selected: Boolean, slot: String, toggle: (Boolean) -> Unit) {
    HLine(
        Modifier.fillMaxWidth().background(if (selected) Wash else Paper).recordMark(row)
            .toggleable(selected, role = Role.Checkbox, onValueChange = toggle)
            .gutter().padding(vertical = 10.dp),
        space = 12,
    ) {
        Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
            if (slot.isEmpty()) Checkbox(selected, null)
            else Box(Modifier.fillMaxSize().background(Ink, Soft), contentAlignment = Alignment.Center) {
                Label(slot, color = Paper, bold = true, mono = true)
            }
        }
        Column(Modifier.weight(1f)) {
            val info = row.str("Method").ifBlank { row.str("Protocol").substringBefore('/') }
            val status = row.clientCode().takeIf { it > 0 }?.toString() ?: row.str("State")
            HLine(space = 6) {
                Label(info, color = row.methodColor(), mono = true, size = 13, lines = 1)
                Label(row.str("Path").ifBlank { row.endpoint() }, Modifier.weight(1f), mono = true, lines = 3)
                Label(status, Modifier.widthIn(max = 78.dp), color = if (row.isFailure()) Danger else Body,
                    size = 13, mono = true, lines = 1)
            }
            Gap(4)
            HLine(space = 6) {
                Label(row.title(), Modifier.weight(1f), size = 12, color = Muted, lines = 1)
                Label(stamp(row.optLong("At"), "HH:mm:ss.SSS"), mono = true, size = 12, color = Muted)
            }
            if (row.str("Comment").isNotBlank()) {
                Gap(4)
                Label(row.str("Comment"), size = 13, color = Body, lines = 1)
            }
        }
    }
}
