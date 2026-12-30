package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp

private enum class RepeaterDialog { PICK, RENAME, RESET, CLOSE, HISTORY }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RepeaterPage(nav: WorkspaceNavigator) {
    val app = nav.app
    val state = app.repeater
    val active = state.active
    val destination = app.repeaterDestination()
    val file = app.saved.find { it.session == state.workspace }
    LaunchedEffect(file, state.workspace, app.rows) { state.refreshArchive() }
    var archivedDetail by remember(active) { mutableStateOf<Json?>(null) }
    archivedDetail?.let { row ->
        RecordingDetail(app, row.str("Session"), row) { archivedDetail = null }
        return
    }
    val focus = LocalFocusManager.current
    var dialog by remember(active) { mutableStateOf<RepeaterDialog?>(null) }
    fun dismiss() { dialog = null }
    fun close(tab: RepeaterTab) {
        if (tab.hasUnsentEdits || tab.sending) dialog = RepeaterDialog.CLOSE else state.close(tab)
    }
    fun history() {
        focus.clearFocus()
        dismiss()
        nav.push(WorkspacePage.REPLAY_HISTORY)
    }
    fun overview() {
        focus.clearFocus()
        state.overview()
    }
    WithRecordComparison(app) { compare ->
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val width = maxWidth / LocalDensity.current.fontScale
            val split = width >= 700.dp
            val inline = width >= 620.dp
            val short = maxHeight < (if (inline) 580.dp else 360.dp)
            val typing = WindowInsets.isImeVisible && maxHeight < 200.dp
            Column(Modifier.fillMaxSize()) {
                if (active == null) {
                    SessionBar(nav) { MoreButton { nav.push(WorkspacePage.MORE) } }
                    DividerLine(false)
                    RepeaterOverview(nav, destination, inline && short) { dialog = RepeaterDialog.PICK }
                } else {
                    if (!short) SessionBar(nav, back = ::overview) {
                        TabMenu(nav, active, { archivedDetail = it }, { dialog = it }) { close(active) }
                    }
                    key(active.number) {
                        RepeaterEditor(app, active, destination, split, inline, typing, compare, { archivedDetail = it },
                            { dialog = RepeaterDialog.HISTORY }) {
                            if (short) TinyButton(Glyph.ArrowLeft, uiText(R.string.back_to_repeater_list), box = 42, onClick = ::overview)
                            TabStrip(state, active, Modifier.weight(1f)) { close(active) }
                            if (short) TinyButton(Glyph.History, uiText(R.string.switch_session), box = 40, onClick = nav::sessions)
                            if (short) TabMenu(nav, active, { archivedDetail = it }, { dialog = it }) { close(active) }
                        }
                    }
                }
            }
        }
    }
    when (dialog) {
        RepeaterDialog.PICK -> Sheet(uiText(R.string.choose_from_records), ::dismiss, scrollable = false) {
            RequestPicker(nav, destination, ::dismiss)
        }
        RepeaterDialog.RENAME -> if (active != null) {
            var name by remember { mutableStateOf(active.name) }
            Sheet(uiText(R.string.rename_tab), ::dismiss, footer = {
                Footer(uiText(R.string.save_name), uiText(R.string.cancel), ::dismiss) {
                    active.name = name.trim()
                    dismiss()
                }
            }) {
                Gap(10)
                Entry(name, Modifier.gutter().fillMaxWidth(), uiText(R.string.tab_name), mono = false) {
                    if (it.length <= 32) name = it
                }
                Note(uiText(R.string.leave_blank_to_use_the_request))
            }
        }
        RepeaterDialog.CLOSE -> if (active != null) {
            val message = when {
                active.sending -> uiText(R.string.closing_this_tab_wont_stop_the)
                active.source == null -> uiText(R.string.closing_discards_this_unsent_request)
                else -> uiText(R.string.unsent_edits_will_be_lost_the)
            }
            Confirm(uiText(R.string.close_tab), message, uiText(R.string.repeater_close_tab), ::dismiss) {
                state.close(active)
            }
        }
        RepeaterDialog.RESET -> if (active != null) {
            val message = if (active.source == null) uiText(R.string.discard_edits_and_restore_initial_content)
                else uiText(R.string.discard_edits_and_restore_the_original)
            Confirm(uiText(R.string.reset_request), message, uiText(R.string.reset), ::dismiss) {
                active.reset()
            }
        }
        RepeaterDialog.HISTORY -> if (active != null) {
            TabHistory(app, active, ::dismiss, ::history)
        }
        null -> Unit
    }
}

@Composable
private fun TabMenu(
    nav: WorkspaceNavigator, tab: RepeaterTab, showArchive: (Json) -> Unit,
    open: (RepeaterDialog) -> Unit, close: () -> Unit,
) {
    val menu = remember(tab) { OverflowMenu() }
    val app = nav.app
    menu.Button(uiText(R.string.tab_actions)) {
        Item(uiText(R.string.switch_session), Glyph.Database, onClick = nav::sessions)
        Item(uiText(R.string.duplicate_tab), Glyph.Copy) { app.repeater.duplicate(tab) }
        Item(uiText(R.string.rename_tab), Glyph.Pencil) { open(RepeaterDialog.RENAME) }
        tab.source?.let { ref ->
            val record = app.repeater.records.find(ref::matches)
            if (record != null) {
                Item(uiText(R.string.comparison_view_original), Glyph.FileCode2) {
                    if (record.archiveOnly) showArchive(record)
                    else app.previewInOrder(PreviewRef(record.str("ID"), initialTab = 1), emptyList())
                }
            }
        }
        Item(uiText(R.string.all_send_history), Glyph.History) { nav.push(WorkspacePage.REPLAY_HISTORY) }
        Item(uiText(R.string.repeater_reset_request), Glyph.RotateCcw) { open(RepeaterDialog.RESET) }
        Item(uiText(R.string.more_options), Glyph.Settings2) { nav.push(WorkspacePage.MORE) }
        Item(uiText(R.string.close_current_tab), Glyph.X, destructive = true, onClick = close)
    }
}

@Composable
private fun TabStrip(state: RepeaterState, active: RepeaterTab, modifier: Modifier, close: () -> Unit) {
    val scroll = rememberLazyListState()
    val tabs = state.visibleTabs
    val focus = LocalFocusManager.current
    LaunchedEffect(active) {
        focus.clearFocus()
        val index = tabs.indexOf(active)
        if (index >= 0) scroll.scrollToItem(index)
    }
    LazyRow(modifier, state = scroll, horizontalArrangement = Arrangement.spacedBy(6.dp),
        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 3.dp, bottom = 7.dp)) {
        items(tabs, key = { it.number }) { tab ->
            val selected = active == tab
            val color = if (selected) Active else Body
            HLine(Modifier.clip(Soft).background(if (selected) Wash else Base), 0) {
                HLine(Modifier.selectable(selected, role = Role.Tab) { state.select(tab) }
                    .heightIn(min = 40.dp).padding(start = 11.dp, end = if (selected) 0.dp else 12.dp), 6) {
                    Label(tab.number.toString(), size = 12, color = color, mono = true, bold = true)
                    Label(tab.title, Modifier.widthIn(max = 148.dp), size = 14, color = color, bold = selected,
                        lines = 1, mono = tab.name.isEmpty() && tab.request.url.isNotBlank())
                    if (tab.sending) IconLine(Glyph.Clock, Active, 15)
                    else if (tab.hasUnsentEdits) Box(Modifier.size(6.dp).background(Accent, CircleShape)
                        .semantics { stateDescription = uiText(R.string.unsent_changes) })
                }
                if (selected) TinyButton(Glyph.X, uiText(R.string.repeater_close_tab), color, box = 38, size = 16, onClick = close)
            }
        }
    }
}

@Composable
private fun TabHistory(app: CapApp, tab: RepeaterTab, close: () -> Unit, history: () -> Unit) {
    val records = app.repeater.records
    val byId = remember(records, tab.source) {
        records.filter { it.str("Session") == tab.source?.session }.associateBy { it.str("ID") }
    }
    Sheet(uiText(R.string.tab_history), close, scrollable = false, footer = {
        Footer(uiText(R.string.all_send_history), click = history)
    }) {
        Note(uiText(R.string.tap_a_record_to_view_its))
        LazyColumn(Modifier.fillMaxSize()) {
            if (tab.runs.isEmpty()) item { Note(uiText(R.string.no_requests_sent_from_this_tab)) }
            items(tab.runs.indices.reversed().toList(), key = { tab.runs[it] }) { index ->
                val row = byId[tab.runs[index]]
                if (row == null) Note(uiText(R.string.send_is_no_longer_in_memory, index + 1))
                else ReplaySummary(app, row, { tab.show(index); close() }) {
                    val label = "${index + 1}"
                    Tag(if (row.archiveOnly) uiText(R.string.archive, label) else label,
                        if (tab.position == index) Tone.ORANGE else Tone.NEUTRAL, true)
                }
            }
        }
    }
}
