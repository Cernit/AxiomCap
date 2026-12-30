package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

@Composable
internal fun RepeaterOverview(
    nav: WorkspaceNavigator, destination: RepeaterDestination, compact: Boolean, pick: () -> Unit,
) {
    val app = nav.app
    val state = app.repeater
    val entries by remember(state) { derivedStateOf { state.entries() } }
    val archived = app.saved.find { it.session == destination.id }?.replays ?: 0
    val open = requestOpener(app)
    @Composable
    fun NewRequest() {
        Setting(uiText(R.string.new_blank_request), Glyph.Plus, tone = Tone.ORANGE) { state.blank() }
    }
    @Composable
    fun SelectRequest() = Setting(uiText(R.string.choose_from_records), Glyph.FileCode2, tone = Tone.BLUE, onClick = pick)
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 14.dp)) {
        item {
            val waiting = app.book.current.waiting.size
            if (waiting > 0) Notice(uiText(R.string.tabs_not_restored_check_the_original, waiting), Tone.GOLD) {
                nav.switchSession(destination.id, WorkspaceTab.REPEATER)
            }
            if (destination.temporary) Note(uiText(R.string.the_temporary_workspace_is_kept_in))
            Gap(if (compact) 6 else 12)
            GroupCard {
                if (compact) {
                    HLine(Modifier.fillMaxWidth(), 0) {
                        Box(Modifier.weight(1f)) { NewRequest() }
                        Box(Modifier.width(1.dp).height(32.dp).background(Hair))
                        Box(Modifier.weight(1f)) { SelectRequest() }
                    }
                } else {
                    NewRequest()
                    DividerLine()
                    SelectRequest()
                }
            }
            if (state.archive.loading) LoadingProgress {
                Note(uiText(R.string.reading_repeater_history_for_this_session))
            }
            if (state.archive.issue.isNotEmpty()) {
                Note(state.archive.issue, true)
                Box(Modifier.gutter()) { Link(uiText(R.string.retry), Active) { state.refreshArchive(retry = true) } }
            }
            if (entries.isNotEmpty() || archived > 0) Section(uiText(R.string.resend_request)) {
                if (archived > 0) Link(uiText(R.string.all_replays), Active, Glyph.Database) {
                    nav.recording = destination.id
                    nav.push(WorkspacePage.RECORDED_REPLAYS)
                }
            }
        }
        if (state.archive.loading) return@LazyColumn
        if (entries.isEmpty() && state.archive.issue.isEmpty()) item {
            Empty(Glyph.Repeat2, uiText(R.string.no_requests_yet), uiText(R.string.tap_choose_from_records_to_add))
        }
        items(entries, key = { it.key }) { entry ->
            RepeaterEntryRow(entry) { open(entry) }
        }
    }
}

@Composable
internal fun RepeaterEntryRow(entry: RepeaterEntry, open: () -> Unit) {
    val tab = entry.tab
    val row = entry.row
    val count = entry.timeline?.rows?.size ?: 0
    val title = tab?.name?.ifBlank { null } ?: row?.str("Path") ?: tab?.title.orEmpty()
    val subtitle = row?.str("Origin") ?: tab?.request?.authority?.substringAfterLast('@').orEmpty()
    val status = when {
        tab?.sending == true -> uiText(R.string.sending)
        tab?.hasUnsentEdits == true -> uiText(R.string.draft)
        count > 0 -> uiText(R.string.sends, count)
        else -> uiText(R.string.unsent)
    }
    HLine(Modifier.fillMaxWidth().clickable(onClick = open).gutter().padding(vertical = 13.dp), 9) {
        Column(Modifier.weight(1f)) {
            HLine(space = 7) {
                Label(row?.str("Method") ?: tab?.request?.method.orEmpty(), Modifier.widthIn(max = 80.dp),
                    color = row?.methodColor() ?: Body,
                    mono = true, bold = true, size = 14, lines = 1)
                Label(title, Modifier.weight(1f), 14, mono = tab?.name.isNullOrEmpty(), lines = 2)
                if (count > 0 && row != null) {
                    Label(row.clientCode().takeIf { it > 0 }?.toString() ?: row.str("State").recordLabel(),
                        color = if (row.isFailure()) Danger else Body, mono = true, size = 13)
                }
            }
            if (subtitle.isNotEmpty()) {
                Gap(4)
                Label(subtitle, size = 12, mono = true, color = Muted, lines = 1)
            }
        }
        Column(horizontalAlignment = Alignment.End) {
            Label(status, color = if (count > 0) Active else Body, size = 13)
            Gap(4)
            if (tab != null) Label(uiText(R.string.tab_open, tab.number), color = Active, size = 12)
            else if (row != null) Label(stamp(row.optLong("At"), "HH:mm:ss"), color = Muted, size = 12, mono = true)
        }
        IconLine(Glyph.ChevronRight, Faint, 16)
    }
    DividerLine()
}

@Composable
internal fun RequestPicker(nav: WorkspaceNavigator, destination: RepeaterDestination, close: () -> Unit) {
    val app = nav.app
    var query by remember { mutableStateOf("") }
    val candidates = remember(app.rows, destination.id) {
        app.rows.filter {
            it.repeaterWorkspace() == destination.id && it.repeaterCandidate()
        }
    }
    val rows = remember(candidates, query) {
        app.selectRows(candidates, RecordFilter(query), preserveOrder = true)
    }
    Gap(8)
    Search(query, uiText(R.string.search_host_method_or_path), Modifier.fillMaxWidth().gutter()) {
        if (it.length <= 256) query = it
    }
    val open = requestOpener(app, close)
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 14.dp)) {
        if (rows.isEmpty()) item {
            if (query.isNotBlank()) Note(uiText(R.string.no_matches_try_another_keyword))
            else {
                Note(uiText(R.string.no_http_requests_available_try_switching))
                Box(Modifier.gutter()) {
                    Link(uiText(R.string.switch_session), Active, Glyph.History) {
                        close()
                        nav.navigate(WorkspaceTab.HISTORY)
                    }
                }
            }
        }
        items(rows, key = { it.str("ID") }) { row ->
            ReplaySummary(app, row, { open(RepeaterEntry(row)) }) {
                IconLine(Glyph.Plus, Active, 18)
            }
        }
    }
}

@Composable
internal fun requestOpener(app: CapApp, close: () -> Unit = {}): (RepeaterEntry) -> Unit {
    val state = app.repeater
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    if (loading) LoadingProgress()
    if (issue.isNotBlank()) Note(issue, true)
    if (state.full) Note(uiText(R.string.open_tabs_close_one_first, REPEATER_LIMIT), true)
    return { entry ->
        if (!loading) {
            loading = true
            issue = ""
            scope.launch {
                try {
                    when {
                        entry.tab != null -> {
                            state.select(entry.tab)
                            close()
                        }
                        entry.timeline != null -> if (state.resume(entry.timeline)) close()
                        entry.row?.archiveOnly == true -> if (state.openArchived(entry.row)) close()
                        else -> {
                            val row = requireNotNull(entry.row)
                            val source = RepeaterSource(row.str("Session"), row.str("ID"))
                            val detail = withContext(Dispatchers.Default) { localDetail(source.id) }
                            check(source.matches(detail)) { uiText(R.string.request_changed_select_again) }
                            if (state.open(detail)) close()
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    issue = e.message ?: uiText(R.string.cant_load_request)
                } finally {
                    loading = false
                }
            }
        }
    }
}
