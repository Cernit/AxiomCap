package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp

internal data class TraceSelection(val name: String?, val value: TraceValue?)

private class IndexLine(val selection: TraceSelection, val samples: List<Occurrence>) {
    val routes = samples.map { it.event.route }.distinct().size
    val request = samples.any { !it.field.response }
    val response = samples.any { it.field.response }
    val byValue get() = selection.name == null
    val title = if (byValue) selection.value!!.display else samples.first().field.title
    val examples = samples.snippets(byValue)

    fun matches(term: String) = term.isEmpty() || title.contains(term, true) ||
        !byValue && samples.any { !it.field.hidden && it.field.value.contains(term, true) }
}

@Composable
internal fun DataIndex(index: AnalysisIndex, view: AnalysisView) {
    val byValue = view.byValue
    val query = if (byValue) view.valueSearch else view.fieldSearch
    val lines = remember(index, byValue) {
        val groups = if (byValue) {
            index.fields.filter { it.field.trace != null }.groupBy { it.field.trace }.map { (value, samples) ->
                IndexLine(TraceSelection(null, value), samples)
            }
        } else index.fields.groupBy { it.field.name }.map { (name, samples) ->
            IndexLine(TraceSelection(name, samples.firstNotNullOfOrNull { it.field.trace }), samples)
        }
        groups.sortedWith(compareByDescending<IndexLine> { it.routes }
            .thenByDescending { it.request && it.response }.thenByDescending { it.samples.size })
    }
    val shown = remember(lines, query) { lines.filter { it.matches(query.trim()) } }
    val list = view.listState("data")
    fun search(text: String) {
        if (byValue) view.valueSearch = text else view.fieldSearch = text
        list.requestScrollToItem(0)
    }
    Column(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.gutter().padding(top = 13.dp)) {
            val modes: @Composable () -> Unit = {
                Segments(listOf(uiText(R.string.field_index), uiText(R.string.trace_value)), if (byValue) 1 else 0) {
                    view.byValue = it == 1
                    list.requestScrollToItem(0)
                }
            }
            val input: @Composable () -> Unit = {
                Search(query, if (byValue) uiText(R.string.search_values) else uiText(R.string.search_field_names_or_values), Modifier.fillMaxWidth(), onValue = ::search)
            }
            if (maxWidth / LocalDensity.current.fontScale >= 500.dp) HLine {
                Box(Modifier.weight(1f)) { modes() }
                Box(Modifier.weight(1.2f)) { input() }
            } else Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                modes()
                input()
            }
        }
        LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = LocalWorkspaceBottom.current + 20.dp)) {
            val title = if (byValue) uiText(R.string.values) else uiText(R.string.fields)
            item {
                Section("$title · ${shown.size}", uiText(R.string.current_session))
                if (index.incomplete) IndexCoverage(index)
            }
            if (shown.isEmpty()) item {
                if (query.isNotEmpty()) Empty(Glyph.SearchX, uiText(R.string.no_matches_in, title), uiText(R.string.try_a_different_keyword)) {
                    Link(uiText(R.string.analysisdata_clear_search), Active) { search("") }
                } else Empty(Glyph.Braces, uiText(R.string.nothing_indexed_in, title), uiText(R.string.complete_query_parameters_forms_json_and))
            }
            items(shown) { group ->
                val icon = when {
                    byValue -> Glyph.Network
                    group.request && group.response -> Glyph.ArrowUpDown
                    group.response -> Glyph.ArrowDown
                    else -> Glyph.ArrowUp
                }
                val tone = when {
                    group.request && group.response -> Tone.VIOLET
                    group.response -> Tone.GREEN
                    else -> Tone.BLUE
                }
                HLine(Modifier.fillMaxWidth().clickable {
                    val match = if (!byValue && query.isNotBlank()) group.samples.firstOrNull {
                        it.field.trace != null && it.field.value.contains(query.trim(), true)
                    } else null
                    view.trace = if (match == null) group.selection else group.selection.copy(value = match.field.trace)
                }.gutter().padding(vertical = 12.dp), 9) {
                    Symbol(icon, tone, 34)
                    Column(Modifier.weight(1f)) {
                        Label(group.title, mono = true, bold = true, lines = 2)
                        Gap(3)
                        Label(group.examples, size = 13, color = Muted, lines = 2)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Label(uiText(R.string.occurrences, group.samples.size), size = 13, color = Body)
                        Label(uiText(R.string.analysisdata_endpoints, group.routes), size = 12, color = Muted)
                    }
                    IconLine(Glyph.ChevronRight, Faint, 16)
                }
                DividerLine()
            }
            if (lines.isNotEmpty()) item {
                Note(uiText(R.string.based_on_loaded_previews_hidden_values))
            }
        }
    }
}

@Composable
internal fun TracePage(
    nav: WorkspaceNavigator, index: AnalysisIndex, selection: TraceSelection, select: (TraceSelection?) -> Unit,
) {
    val app = nav.app
    val name = selection.name
    val values = remember(index, name) {
        if (name == null) emptyList() else index.fields.asSequence().filter { it.field.name == name }
            .mapNotNull { it.field.trace }.distinct().toList()
    }
    // Keep the current choice with the session while the index reloads after rotation.
    val value = selection.value
    var same by rememberSaveable { mutableStateOf(name != null) }
    val matches = remember(index, name, value) {
        // If no traceable sample exists, show occurrences by name only.
        index.fields.filter { if (value == null) it.field.name == name else it.field.trace == value }
    }
    val different = name != null && matches.any { it.field.name != name }
    val shown = remember(matches, name, same) { if (same) matches.filter { it.field.name == name } else matches }
    val refs = remember(shown) { shown.map { it.ref() }.distinct() }
    val count = remember(shown) { shown.distinctBy { it.event.key }.size }
    Page(name?.ifEmpty { uiText(R.string.unnamed) } ?: uiText(R.string.trace_value), { select(null) }, action = { QuestionLink(nav) }) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 18.dp)) {
            item {
                if (name != null && values.isNotEmpty()) {
                    Section(uiText(R.string.values_in_session), uiText(R.string.distinct, values.size))
                    val choices = rememberLazyListState(initialFirstVisibleItemIndex = values.indexOf(value).coerceAtLeast(0))
                    LazyRow(state = choices, contentPadding = PaddingValues(horizontal = 18.dp),
                        horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        items(values) { candidate ->
                            AnalysisChoice(candidate.display, value == candidate) { select(selection.copy(value = candidate)) }
                        }
                    }
                }
                if (name == null || (value?.text?.length ?: 0) > 24) HLine(Modifier.gutter().padding(top = 14.dp)) {
                    Symbol(Glyph.Network, Tone.VIOLET, 32)
                    Label(value?.display.orEmpty(), Modifier.weight(1f), 15, bold = true, mono = true)
                }
                if (different) HLine(Modifier.gutter()) {
                    Label(uiText(R.string.same_field_name_only), Modifier.weight(1f))
                    Toggle(same, uiText(R.string.same_field_name_only)) { same = it }
                }
                Section(uiText(R.string.order_of_occurrence), uiText(R.string.records_occurrences, count, shown.size))
                if (value != null) Note(uiText(R.string.equal_values_are_grouped_together_order))
                else Note(uiText(R.string.no_traceable_values_locations_below_match))
                if (shown.isEmpty()) Note(uiText(R.string.related_records_changed_or_are_no))
            }
            items(shown) { sample ->
                val field = sample.field
                val detail = "${sample.side} · ${field.source} · ${field.title} = ${field.display}"
                EvidenceRow(sample.event, detail) { app.previewInOrder(sample.ref(), refs) }
            }
        }
    }
}
