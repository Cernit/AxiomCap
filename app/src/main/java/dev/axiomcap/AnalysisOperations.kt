package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp

internal data class OperationWindow(val moment: CaptureMoment, val end: Long?, val events: List<AnalysisEvent>)

// Both inputs are chronological. Equal-time markers leave the earlier
// interval empty. Each retained frame belongs to exactly one interval,
// irrespective of when its parent connection was established.
internal fun operationWindows(moments: List<CaptureMoment>, events: List<AnalysisEvent>): List<OperationWindow> {
    var pos = 0
    return moments.mapIndexed { i, moment ->
        val end = moments.getOrNull(i + 1)?.at
        while (pos < events.size && events[pos].at < moment.at) pos++
        val start = pos
        while (pos < events.size && (end == null || events[pos].at < end)) pos++
        OperationWindow(moment, end, events.subList(start, pos))
    }
}

private fun commonValue(events: List<AnalysisEvent>): TraceSelection? {
    val counts = mutableMapOf<TraceSelection, Int>()
    for (event in events) {
        val unique = event.fields.mapNotNull { field ->
            field.trace?.takeIf { !it.boolean && it.text.length > 1 }?.let { TraceSelection(field.name, it) }
        }.toSet()
        for (item in unique) counts[item] = counts.getOrDefault(item, 0) + 1
    }
    return counts.maxByOrNull { it.value }?.takeIf { it.value > 1 }?.key
}

@Composable
internal fun OperationPicker(
    actions: List<OperationWindow>, selected: String, omit: String?, close: () -> Unit, choose: (String) -> Unit,
) {
    Sheet(uiText(R.string.select_action), close, scrollable = false) {
        Note(uiText(R.string.grouped_by_request_or_message_start))
        LazyColumn(Modifier.weight(1f, fill = false)) {
            if (omit == null) item {
                InfoRow(uiText(R.string.all_records), uiText(R.string.all_markers), icon = Glyph.Rows3) { choose("") }
            }
            items(actions.filter { it.moment.id != omit }, key = { it.moment.id }) { action ->
                val moment = action.moment
                HLine(Modifier.fillMaxWidth().clickable { choose(moment.id) }.gutter().padding(vertical = 12.dp)) {
                    Symbol(Glyph.Flag, if (selected == moment.id) Tone.ORANGE else Tone.NEUTRAL)
                    Column(Modifier.weight(1f)) {
                        Label(moment.label, bold = true)
                        Label(uiText(R.string.operation_count, stamp(moment.at, "HH:mm:ss.SSS"), action.events.size), size = 13, color = Muted)
                    }
                    if (moment.id == selected) IconLine(Glyph.Check, Active, 19)
                    else IconLine(Glyph.ChevronRight, Faint, 16)
                }
                DividerLine()
            }
        }
    }
}

@Composable
internal fun OperationList(
    app: CapApp, index: AnalysisIndex, actions: List<OperationWindow>, view: AnalysisView, nested: Boolean,
    compare: (String, String) -> Unit,
) {
    val live = app.debug && app.viewedSession == app.session
    val requested = if (nested) view.visiting else view.operation
    val current = if (requested == null) actions.firstOrNull { it.events.isNotEmpty() } ?: actions.firstOrNull()
        else actions.find { it.moment.id == requested }
    val selected = actions.indexOf(current)
    val events = current?.events ?: index.timeline
    val common = remember(events) { commonValue(events) }
    var picking by rememberSaveable { mutableStateOf(false) }
    var marking by rememberSaveable { mutableStateOf(false) }
    val list = if (nested) rememberLazyListState() else view.listState("operations")
    fun show(id: String) {
        if (nested) view.visiting = id else view.operation = id
        picking = false
        list.requestScrollToItem(0)
    }
    LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = LocalWorkspaceBottom.current + 18.dp)) {
        item {
            if (actions.isEmpty()) {
                Section(uiText(R.string.all_records), uiText(R.string.count_records, events.size)) {
                    if (live) Link(uiText(R.string.add_marker), Active, Glyph.Flag) { marking = true }
                }
                Notice(if (live) uiText(R.string.mark_each_action_before_it_starts)
                    else uiText(R.string.this_session_has_no_time_markers), icon = Glyph.Flag)
            } else {
                HLine(Modifier.fillMaxWidth().gutter().padding(top = 12.dp), 7) {
                    HLine(Modifier.weight(1f).semantics { contentDescription = uiText(R.string.switch_action) }
                        .clickable { picking = true }.heightIn(min = 52.dp), 8) {
                        Symbol(Glyph.Flag, Tone.ORANGE, 34)
                        Column(Modifier.weight(1f)) {
                            HLine(space = 4) {
                                Label(current?.moment?.label ?: uiText(R.string.all_records), Modifier.weight(1f, false), 16, bold = true, lines = 2)
                                IconLine(Glyph.ChevronDown, Muted, 15)
                            }
                            Label(if (current != null) uiText(R.string.marker, selected + 1, actions.size) else uiText(R.string.all_markers),
                                size = 12, color = Muted)
                        }
                    }
                    if (actions.size > 1) Link(uiText(R.string.compare_actions), Active, Glyph.Columns2) {
                        val a = selected.coerceIn(0, actions.lastIndex - 1)
                        compare(actions[a].moment.id, actions[a + 1].moment.id)
                    }
                    if (live) TinyButton(Glyph.Plus, uiText(R.string.add_marker)) { marking = true }
                }
                HLine(Modifier.gutter().padding(vertical = 10.dp)) {
                    Label(uiText(R.string.record_count, events.size), Modifier.weight(1f), 13, Muted)
                    if (current != null) {
                        val end = current.end?.let { stamp(it, "HH:mm:ss.SSS") } ?: if (live) uiText(R.string.now) else uiText(R.string.end_of_session)
                        Label("${stamp(current.moment.at, "HH:mm:ss.SSS")} — $end", size = 12, color = Muted)
                    }
                }
            }
            if (events.isEmpty()) Note(uiText(R.string.no_requests_or_messages_loaded_in))
        }
        itemsIndexed(events, key = { _, row -> row.key }) { i, event ->
            val line = Line
            val recurring = event.fields.firstOrNull { it.name == common?.name && it.trace == common.value }
            val extra = event.fields.firstOrNull { it !== recurring && !it.hidden && it.response && it.kind == "string" }
                ?: event.fields.firstOrNull { it !== recurring && !it.hidden && it.source != "Path" }
            Row(Modifier.fillMaxWidth().clickable { app.openAnalysisEvent(event, events) }.gutter()
                .drawBehind {
                    val x = 14.dp.toPx()
                    drawLine(line, Offset(x, if (i == 0) 25.dp.toPx() else 0f),
                        Offset(x, if (i == events.lastIndex) 25.dp.toPx() else size.height), 1.dp.toPx())
                }.padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(28.dp).background(Base, CircleShape), contentAlignment = Alignment.Center) {
                    Label((i + 1).toString(), size = 12, color = Body, bold = true)
                }
                Column(Modifier.weight(1f)) {
                    HLine {
                        Label("${event.number} · ${stamp(event.at, "HH:mm:ss.SSS")}", Modifier.weight(1f),
                            size = 12, color = Muted, mono = true, lines = 2)
                        Label(event.status, size = 12, color = Muted)
                    }
                    Gap(5)
                    HLine(space = 7) {
                        MethodBadge(event.route)
                        Endpoint(event.path, Modifier.weight(1f), 13, 2)
                    }
                    if (recurring != null) Label("${recurring.title} = ${recurring.display}",
                        Modifier.padding(top = 5.dp), 13, Active, bold = true, mono = true, lines = 2)
                    val detail = when {
                        recurring == null -> event.summary()
                        extra != null -> "${extra.title} = ${extra.display}"
                        else -> ""
                    }
                    if (detail.isNotEmpty()) Label(detail, Modifier.padding(top = 4.dp), 13, Body, lines = 2, mono = true)
                }
                IconLine(Glyph.ChevronRight, Faint, 15)
            }
        }
        if (common != null) item {
            HLine(Modifier.fillMaxWidth().gutter().background(Wash, Soft).clickable { view.trace = common }
                .padding(horizontal = 12.dp, vertical = 14.dp), 7) {
                IconLine(Glyph.Network, Active, 17)
                Label("${common.name} = ${common.value?.display}", Modifier.weight(1f), 13, Active, true, 2, mono = true)
                Label(uiText(R.string.analysisoperations_trace_value), size = 13, color = Active)
                IconLine(Glyph.ChevronRight, Active, 15)
            }
        }
        if (current != null) item {
            HLine(Modifier.fillMaxWidth().gutter()) {
                if (selected > 0) Link(uiText(R.string.previous_action), icon = Glyph.ArrowLeft) { show(actions[selected - 1].moment.id) }
                Spacer(Modifier.weight(1f))
                if (selected < actions.lastIndex) Link(uiText(R.string.next_action), icon = Glyph.ArrowRight) { show(actions[selected + 1].moment.id) }
            }
        }
        if (index.incomplete) item { IndexCoverage(index) }
    }
    if (picking) OperationPicker(actions, current?.moment?.id.orEmpty(), null, { picking = false }, ::show)
    if (marking && live) {
        var name by rememberSaveable { mutableStateOf("") }
        Sheet(uiText(R.string.add_marker), { marking = false }, prioritizeInput = true, footer = {
            Footer(uiText(R.string.mark_now)) {
                app.capture.mark(name.trim())?.let { show(it.id) }
                marking = false
            }
        }) {
            Entry(name, Modifier.fillMaxWidth().gutter(), uiText(R.string.action_name_optional), mono = false) {
                if (it.length <= 60) name = it
            }
        }
    }
}
