package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

@Composable
internal fun AnalysisCompare(
    nav: WorkspaceNavigator, index: AnalysisIndex, actions: List<OperationWindow>,
    view: AnalysisView, compare: (String, String) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.gutter().padding(top = 13.dp, bottom = 5.dp)) {
            Segments(listOf(uiText(R.string.exchanges), uiText(R.string.analysiscompare_actions), uiText(R.string.analysiscompare_sessions)), view.compareMode) { view.compareMode = it }
        }
        WorkspaceTabs(view.compareMode, Modifier.fillMaxWidth().weight(1f)) { mode ->
            Column(Modifier.fillMaxSize()) {
                when (mode) {
                    0 -> MessageComparison(nav, view, index)
                    1 -> OperationComparison(nav.app, actions, view, compare)
                    2 -> SessionComparison(nav, view, index)
                }
            }
        }
    }
}

@Composable
private fun MessageComparison(nav: WorkspaceNavigator, view: AnalysisView, index: AnalysisIndex) {
    val app = nav.app
    val rows = app.viewedRows
    val candidates = remember(index, rows) {
        val allowed = rows.filter { it.http() && !it.ticket() }.associateBy { it.str("ID") }
        index.records.filter { it.id in allowed && it.route.protocol != "MQTT" }
    }
    val byId = remember(rows) { rows.associateBy { it.str("ID") } }
    val suggestion = remember(candidates) { suggestedPair(candidates) }
    val pair = view.records ?: suggestion
    if (pair == null) {
        Scroll {
            Empty(Glyph.Columns2, uiText(R.string.two_comparable_records_required), uiText(R.string.capture_more_http_requests_or_choose)) {
                Link(uiText(R.string.choose_records), Active) { nav.push(WorkspacePage.COMPARE) }
            }
        }
        return
    }
    LaunchedEffect(pair) { view.records = pair }
    var slot by rememberSaveable { mutableStateOf("") }
    val a = byId[pair.first]
    val b = byId[pair.second]
    if (a == null || b == null) {
        Notice(uiText(R.string.selection_no_longer_available_tap_to), Tone.GOLD) { view.records = null }
        return
    }
    // Re-read only the selected pair, and only when one of their row
    // versions changes. Reuse the same diff engine as record details.
    val data by key(pair, a.optLong("RowVersion"), b.optLong("RowVersion")) {
        produceState<Result<Pair<Json, Json>>?>(null) {
            try {
                value = Result.success(withContext(Dispatchers.Default) { localDetail(pair.first) to localDetail(pair.second) })
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { value = Result.failure(e) }
        }
    }
    val detail = data?.getOrNull()
    when {
        data == null -> LoadingProgress()
        detail == null -> Notice(uiText(R.string.cant_read_selected_exchanges_tap_to), Tone.GOLD) { nav.push(WorkspacePage.COMPARE) }
        else -> ComparisonTable(detail.first, detail.second, replay = false, showTiming = false) {
            CompareHeader(app, detail.first, detail.second, { slot = "A" }, { slot = "B" }, showTiming = false) {
                view.records = pair.second to pair.first
            }
        }
    }
    if (slot.isNotEmpty()) {
        val left = slot == "A"
        val other = if (left) pair.second else pair.first
        var query by remember { mutableStateOf("") }
        val shown = remember(query, candidates, other) {
            val term = query.trim()
            candidates.filter { it.id != other && (it.route.origin.contains(term, true) ||
                it.path.contains(term, true) || it.number.contains(term, true) || it.summary().contains(term, true)) }
        }
        Sheet(uiText(R.string.select_record, slot), { slot = "" }, scrollable = false, headerAction = {
            Link(uiText(R.string.compare_manually), Active) { slot = ""; nav.push(WorkspacePage.COMPARE) }
        }) {
            Search(query, uiText(R.string.search_domain_path_id_or_value), Modifier.fillMaxWidth().gutter()) { query = it }
            LazyColumn(Modifier.weight(1f, fill = false)) {
                if (shown.isEmpty()) item { Note(uiText(R.string.no_other_matching_records)) }
                items(shown, key = { it.id }) { event ->
                    EvidenceRow(event, listOf(event.route.host, event.summary()).filter { it.isNotEmpty() }.joinToString(" · ")) {
                        view.records = if (left) event.id to other else other to event.id
                        slot = ""
                    }
                }
            }
        }
    }
}

@Composable
internal fun ComparisonChoices(
    noun: String, a: Pair<String, String>, b: Pair<String, String>, choose: (String) -> Unit, swap: () -> Unit,
) {
    @Composable
    fun RowScope.Side(slot: String, item: Pair<String, String>) {
        Column(Modifier.weight(1f).semantics { contentDescription = uiText(R.string.analysiscompare_select, noun, slot) }.clickable { choose(slot) }
            .padding(vertical = 11.dp)) {
            HLine(space = 4) {
                Tag(slot, if (slot == "A") Tone.NEUTRAL else Tone.BLUE, code = true)
                Label(item.first, Modifier.weight(1f, false), bold = true, lines = 2)
                IconLine(Glyph.ChevronDown, Muted, 14)
            }
            Gap(4)
            Label(item.second, size = 12, color = Muted, lines = 2)
        }
    }
    HLine(Modifier.fillMaxWidth().gutter(), 5) {
        Side("A", a)
        TinyButton(Glyph.Compare, uiText(R.string.swap, noun), box = 42, onClick = swap)
        Side("B", b)
    }
}

@Composable
internal fun ChangeLine(change: SampleChange) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 9.dp)) {
        Label(change.label, size = 12, color = Muted, mono = true, lines = 2)
        HLine(Modifier.fillMaxWidth().padding(top = 3.dp), 7) {
            Label(change.a, Modifier.weight(1f), 13, Body, mono = true, lines = 4)
            IconLine(Glyph.ArrowRight, Faint, 14)
            Label(change.b, Modifier.weight(1f), 13, Blue, mono = true, lines = 4)
        }
    }
}

@Composable
private fun OperationComparison(
    app: CapApp, actions: List<OperationWindow>, view: AnalysisView, compare: (String, String) -> Unit,
) {
    if (actions.size < 2) {
        Scroll {
            Empty(Glyph.Flag, uiText(R.string.two_action_markers_required), uiText(R.string.add_a_time_marker_before_each)) {
                Link(uiText(R.string.compare_exchanges), Active) { view.compareMode = 0 }
            }
        }
        return
    }
    val a = actions.find { it.moment.id == view.operations?.first } ?: actions.first()
    val b = actions.find { it.moment.id == view.operations?.second && it != a } ?: actions.first { it != a }
    val aligned = remember(a, b) { alignOperations(a.events, b.events) }
    var slot by rememberSaveable { mutableStateOf("") }
    fun OperationWindow.description() = moment.label to uiText(R.string.operation_count, stamp(moment.at, "HH:mm:ss"), events.size)
    key(a.moment.id, b.moment.id) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 20.dp)) {
            item {
                ComparisonChoices(uiText(R.string.actions), a.description(), b.description(), { slot = it }) {
                    view.operations = b.moment.id to a.moment.id
                }
                DividerLine(false)
                if (aligned.pairs.isEmpty()) Note(uiText(R.string.no_matching_records_between_intervals))
                else Note(uiText(R.string.paired_by_endpoint_original_path_id))
            }
            items(aligned.pairs) { (left, right) ->
                val changes = remember(left, right) { sampleChanges(listOf(left), listOf(right)) }
                val messages = left.message || right.message
                val canCompare = !messages && left.id != right.id && left.route.protocol != "MQTT"
                var expanded by rememberSaveable { mutableStateOf(false) }
                GroupCard(Modifier.padding(top = 10.dp)) {
                    HLine(Modifier.fillMaxWidth().tap(if (!canCompare) null else ({ compare(left.id, right.id) }))
                        .padding(horizontal = 14.dp, vertical = 12.dp), 7) {
                        MethodBadge(left.route)
                        Column(Modifier.weight(1f)) {
                            Endpoint(left.path, lines = 3)
                            Label("${left.number} → ${right.number}", size = 12, color = Muted)
                        }
                        if (canCompare) {
                            Label(uiText(R.string.exchanges), size = 13, color = Active)
                            IconLine(Glyph.ChevronRight, Active, 15)
                        }
                    }
                    if (changes.isEmpty()) Note(uiText(R.string.no_visible_field_changes))
                    else for (change in if (expanded) changes else changes.take(5)) {
                        DividerLine()
                        ChangeLine(change)
                    }
                    if (changes.size > 5) Box(Modifier.gutter()) {
                        Link(if (expanded) uiText(R.string.collapse) else uiText(R.string.show_all_changes, changes.size), Active) { expanded = !expanded }
                    }
                    if (!canCompare) HLine(Modifier.gutter()) {
                        Link(uiText(R.string.view_a), Active) { app.openAnalysisEvent(left, a.events) }
                        Link(uiText(R.string.view_b), Active) { app.openAnalysisEvent(right, b.events) }
                    }
                }
            }
            for ((label, rows) in listOf("A" to aligned.left, "B" to aligned.right)) {
                if (rows.isEmpty()) continue
                item { Section(uiText(R.string.unpaired_records_in, label), uiText(R.string.count_records, rows.size)) }
                items(rows) { event -> EvidenceRow(event) { app.openAnalysisEvent(event, rows) } }
            }
        }
    }
    if (slot.isNotEmpty()) {
        val left = slot == "A"
        val other = if (left) b.moment.id else a.moment.id
        OperationPicker(actions, if (left) a.moment.id else b.moment.id, other, { slot = "" }) {
            view.operations = if (left) it to other else other to it
            slot = ""
        }
    }
}
