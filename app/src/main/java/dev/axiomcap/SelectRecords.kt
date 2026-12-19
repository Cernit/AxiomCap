package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException

@Composable
internal fun SelectRecords(app: CapApp, close: () -> Unit) {
    WithRecordComparison(app) { compare ->
        RecordSelection(app, close, compare)
    }
}

@Composable
private fun RecordSelection(app: CapApp, close: () -> Unit, compare: (String, String) -> Unit) {
    val session = app.viewedSession
    // Freeze only the visible IDs and their order. Requests arriving while
    // the user is selecting must never be included by "select all".
    val initial = rememberSaveable(session) { app.filteredRows.map { it.str("ID") }.toTypedArray() }
    var selected by rememberSaveable(session) { mutableStateOf<List<String>>(emptyList()) }
    var query by remember { mutableStateOf("") }
    var marking by rememberSaveable { mutableStateOf(false) }
    var exporting by rememberSaveable { mutableStateOf(false) }
    val current = remember(app.viewedRows) { app.viewedRows.associateBy { it.str("ID") } }
    val members = remember(selected) { selected.toSet() }
    val chosen = remember(current, selected) { selected.mapNotNull { current[it] } }
    val candidates = remember(current, initial) { initial.mapNotNull { current[it] } }
    val indexed = sessionTags(app, candidates, query.isNotBlank())
    val shown = remember(candidates, query, indexed) {
        val filter = RecordFilter(query)
        candidates.filter { filter.matches(it, 0, indexed = indexed) }
    }
    val missing = selected.size - chosen.size
    val ready = chosen.isNotEmpty() && missing == 0
    val canCompare = ready && chosen.size == 2 && chosen.all { it.http() && !it.ticket() }
    val hidden = if (query.isBlank()) 0 else chosen.size - shown.count { it.str("ID") in members }
    Page("多选记录", close, action = {
        if (selected.isNotEmpty()) Link("取消选择") { selected = emptyList() }
    }, footer = {
        FooterRow {
            Act("标记颜色", Modifier.weight(1f), Style.Alt, ready, size = 14) { marking = true }
            Act("对比", Modifier.weight(.8f), Style.Alt, canCompare, size = 14) {
                compare(selected[0], selected[1])
            }
            Act("导出", Modifier.weight(1.2f), enabled = ready, size = 14) {
                exporting = true
            }
        }
    }) {
        Gap(8)
        Search(query, "在当前列表中搜索", Modifier.fillMaxWidth().gutter()) { query = it }
        HLine(Modifier.gutter().heightIn(min = 48.dp)) {
            Label("已选 ${selected.size} 条", Modifier.weight(1f), size = 16, bold = true)
            if (shown.isNotEmpty()) {
                val selectedAll = shown.all { it.str("ID") in members }
                Link(if (selectedAll) "取消全选" else "全选结果 (${shown.size})", Active) {
                    val ids = shown.map { it.str("ID") }
                    selected = (if (selectedAll) members - ids.toSet() else members + ids).toList()
                }
            }
        }
        if (missing > 0) HLine(Modifier.gutter()) {
            Label("$missing 条已选记录已移出内存", Modifier.weight(1f), color = Danger)
            Link("从选择中移除") { selected = selected.filter { it in current } }
        } else when {
            hidden > 0 -> Note("还有 $hidden 条已选记录被搜索词隐藏。清除搜索可查看。", true)
            canCompare -> Note("对比顺序为 A → B，取消后重新勾选可调整顺序。")
            else -> Note("选择两条 HTTP 记录即可对比。新到的记录不会加入本次选择。")
        }
        DividerLine(false)
        key(query) {
            LazyColumn(Modifier.fillMaxSize()) {
                if (shown.isEmpty()) item { Empty(Glyph.Search, "没有可选记录", "可更换搜索词或返回列表调整筛选条件。") }
                items(shown, key = { it.str("ID") }) { row ->
                    val id = row.str("ID")
                    val slot = if (!canCompare || id !in members) "" else if (id == selected.first()) "A" else "B"
                    SelectionRow(row, id in members, slot) { value ->
                        selected = if (value) selected + id else selected - id
                    }
                    DividerLine()
                }
            }
        }
    }
    if (marking) {
        var color by remember { mutableStateOf<String?>(null) }
        var busy by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf("") }
        Sheet("批量标记", { marking = false }, footer = {
            if (error.isNotEmpty()) Note(error, true)
            Footer("应用标记", "取消", { marking = false }, !busy && ready && color != null) {
                val highlight = color ?: return@Footer
                val ids = selected
                busy = true
                app.work {
                    try {
                        val count = app.markRecords(session, ids, highlight)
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
    if (exporting) RecordExportSheet(app, session, chosen) { exporting = false }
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
