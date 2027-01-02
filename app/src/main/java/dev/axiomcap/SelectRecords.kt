package dev.axiomcap

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.basic.Checkbox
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
    Page(uiText(R.string.select_records), close, action = {
        if (selected.isNotEmpty() && !selecting) Link(uiText(R.string.deselect)) { clearSelection() }
    }, footer = {
        FooterRow {
            Act(uiText(R.string.mark_color), Modifier.weight(1f), Style.Alt, ready, size = 14) { marking = true }
            Act(uiText(R.string.compare), Modifier.weight(.8f), Style.Alt, canCompare, size = 14) {
                compare(selected.first(), selected.last())
            }
            Act(uiText(R.string.export), Modifier.weight(1.2f), enabled = ready, size = 14) {
                exporting = true
            }
        }
    }) {
        Gap(8)
        Search(query, uiText(R.string.search_current_list), Modifier.fillMaxWidth().gutter()) {
            query = it
            list.requestScrollToItem(0)
        }
        HLine(Modifier.gutter().heightIn(min = 48.dp)) {
            Label(uiText(R.string.selection_count, selected.size), Modifier.weight(1f), size = 16, bold = true)
            if (count > 0 && window?.busy != true && !selecting && window?.issue.isNullOrEmpty()) {
                val selectedAll = if (request != null) selectedQuery == request || query.isBlank() && selected.size == count
                    else shown.all { it.str("ID") in selected }
                Link(if (selectedAll) uiText(R.string.deselect_all) else uiText(R.string.select_all_results, count), Active) {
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
                            app.message = mutationMessage(e.message ?: uiText(R.string.cant_read_selected_records))
                        } finally { selecting = false }
                    }
                }
            }
        }
        if (missing > 0) HLine(Modifier.gutter()) {
            Label(uiText(R.string.selected_records_no_longer_in_memory, missing), Modifier.weight(1f), color = Danger)
            Link(uiText(R.string.remove_from_selection)) { selected = selected.filterTo(linkedSetOf()) { it in current } }
        } else when {
            hidden > 0 -> Note(uiText(R.string.search_hides_more_selected_records_clear, hidden), true)
            base != null && query.isNotBlank() && selected.isNotEmpty() ->
                Note(uiText(R.string.marks_and_exports_apply_to_all))
            canCompare -> Note(uiText(R.string.comparison_follows_a_b_deselect_and))
            else -> Note(uiText(R.string.select_two_http_records_to_compare))
        }
        DividerLine(false)
        if (selecting || window?.busy == true) LoadingProgress()
        if (window != null && window.issue.isNotEmpty()) Note(window.issue, true)
        if (window == null || page != null) LazyColumn(Modifier.fillMaxSize(), state = list) {
            if (count == 0 && window?.busy != true && window?.issue.isNullOrEmpty()) item {
                Empty(Glyph.Search, uiText(R.string.no_selectable_records), uiText(R.string.try_another_search_or_return_to))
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
        Sheet(uiText(R.string.mark_multiple), { marking = false }, footer = {
            if (error.isNotEmpty()) Note(error, true)
            Footer(uiText(R.string.apply_mark), uiText(R.string.cancel), { marking = false }, !busy && ready && color != null) {
                val highlight = color ?: return@Footer
                busy = true
                app.work {
                    try {
                        val count = if (base != null) app.markSessionRows(session, selected, highlight)
                            else app.markRecords(session, targets, highlight)
                        app.message = if (count > 0) uiText(R.string.updated_colors_for_records, count) else uiText(R.string.color_unchanged)
                        marking = false
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        error = e.message ?: uiText(R.string.cant_update_marks)
                    } finally {
                        busy = false
                    }
                }
            }
        }) {
            val colorName = color?.let { if (it.isEmpty()) uiText(R.string.no_color) else annotationChoices[it] }.orEmpty()
            Section(uiText(R.string.selection_count, selected.size), colorName)
            MarkerPicker(color) { color = it }
            Note(uiText(R.string.replace_colors_on_selected_records_and))
            if (!ready) Note(uiText(R.string.some_records_left_memory_go_back), true)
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
    val background = animateColorAsState(if (selected) Wash else Paper, tween(180), label = "record selection")
    HLine(
        Modifier.fillMaxWidth().drawBehind { drawRect(background.value) }.recordMark(row)
            .toggleable(selected, role = Role.Checkbox, onValueChange = toggle)
            .gutter().padding(vertical = 12.dp),
        space = 12,
    ) {
        Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
            if (slot.isEmpty()) Checkbox(ToggleableState(selected), null)
            else Box(Modifier.fillMaxSize().background(Ink, Soft), contentAlignment = Alignment.Center) {
                Label(slot, color = Paper, bold = true, mono = true)
            }
        }
        Column(Modifier.weight(1f)) {
            val info = row.str("Method").ifBlank { row.str("Protocol").substringBefore('/') }
            val status = row.clientCode().takeIf { it > 0 }?.toString() ?: row.str("State").recordLabel()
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
