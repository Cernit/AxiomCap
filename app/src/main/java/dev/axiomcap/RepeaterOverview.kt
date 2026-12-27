package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

@Composable
internal fun RepeaterOverview(
    nav: WorkspaceNavigator, destination: RepeaterDestination, compact: Boolean, switch: () -> Unit, pick: () -> Unit,
) {
    val app = nav.app
    val state = app.repeater
    val entries by remember(state) { derivedStateOf { state.entries() } }
    val archived = app.saved.find { it.session == destination.id }?.replays ?: 0
    val open = requestOpener(app)
    @Composable
    fun NewRequest() {
        Setting("新建空白请求", Glyph.Plus, tone = Tone.ORANGE) {
            if (destination.readOnly && !state.full) state.choose("")
            state.blank()
        }
    }
    @Composable
    fun SelectRequest() = Setting("从记录选择", Glyph.FileCode2, tone = Tone.BLUE, onClick = pick)
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 14.dp)) {
        item {
            if (!compact) {
                Gap(12)
                RepeaterWorkspaceButton(destination, compact = false, switch)
            }
            if (destination.readOnly) Note("本会话仅供查看。新请求会在临时工作区打开。")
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
            if (state.archive.loading) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Note("正在读取此会话的重发记录…")
            }
            if (state.archive.issue.isNotEmpty()) {
                Note(state.archive.issue, true)
                Box(Modifier.gutter()) { Link("重试", Active) { state.refreshArchive(retry = true) } }
            }
            if (entries.isNotEmpty() || archived > 0) Section("重发请求") {
                if (archived > 0) Link("全部重发", Active, Glyph.Database) {
                    nav.recording = destination.id
                    nav.push(WorkspacePage.RECORDED_REPLAYS)
                }
            }
        }
        if (state.archive.loading) return@LazyColumn
        if (entries.isEmpty() && state.archive.issue.isEmpty()) item {
            Empty(Glyph.Repeat2, "暂无重发请求", "从记录详情选择「发送到重发器」，或在这里新建请求。")
        }
        items(entries, key = { it.key }) { entry ->
            RepeaterEntryRow(entry) { open(entry) }
        }
    }
}

@Composable
private fun RepeaterEntryRow(entry: RepeaterEntry, open: () -> Unit) {
    val tab = entry.tab
    val row = entry.row
    val count = entry.timeline?.rows?.size ?: 0
    val title = tab?.name?.ifBlank { null } ?: row?.str("Path") ?: tab?.title.orEmpty()
    val subtitle = row?.str("Origin") ?: tab?.request?.authority?.substringAfterLast('@').orEmpty()
    val status = when {
        tab?.sending == true -> "发送中"
        count > 0 -> "$count 次发送"
        tab?.editable == false || row != null && !row.optBoolean("RepeaterEditable") -> "只读"
        else -> "未发送"
    }
    HLine(Modifier.fillMaxWidth().clickable(onClick = open).gutter().padding(vertical = 13.dp), 9) {
        Column(Modifier.weight(1f)) {
            HLine(space = 7) {
                Label(row?.str("Method") ?: tab?.request?.method.orEmpty(), Modifier.widthIn(max = 80.dp),
                    color = row?.methodColor() ?: Body,
                    mono = true, bold = true, size = 14, lines = 1)
                Label(title, Modifier.weight(1f), 14, mono = tab?.name.isNullOrEmpty(), lines = 2)
                if (count > 0 && row != null) {
                    Label(row.clientCode().takeIf { it > 0 }?.toString() ?: row.str("State"),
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
            if (tab != null) Label("标签 ${tab.number} · 已打开", color = Active, size = 12)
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
            (destination.temporary || it.str("Session") == destination.id) && it.repeaterCandidate()
        }
    }
    val rows = remember(candidates, query) {
        app.selectRows(candidates, RecordFilter(query), preserveOrder = true)
    }
    Gap(8)
    Search(query, "搜索主机、方法或路径", Modifier.fillMaxWidth().gutter()) {
        if (it.length <= 256) query = it
    }
    val open = requestOpener(app, close)
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 14.dp)) {
        if (rows.isEmpty()) item {
            if (query.isNotBlank()) Note("没有匹配的请求，请更换关键词。")
            else {
                Note("当前没有可选择的 HTTP 请求。可以从历史中打开其他会话。")
                Box(Modifier.gutter()) {
                    Link("打开历史", Active, Glyph.History) {
                        close()
                        nav.navigate(WorkspaceTab.HISTORY)
                    }
                }
            }
        }
        items(rows, key = { it.str("ID") }) { row ->
            ReplaySummary(app, row, { open(RepeaterEntry(row)) }) {
                if (!row.optBoolean("RepeaterEditable")) Tag("只读")
                else IconLine(Glyph.Plus, Active, 18)
            }
        }
    }
}

@Composable
private fun requestOpener(app: CapApp, close: () -> Unit = {}): (RepeaterEntry) -> Unit {
    val state = app.repeater
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (issue.isNotBlank()) Note(issue, true)
    if (state.full) Note("已打开 $REPEATER_LIMIT 个标签，请先关闭一个。", true)
    return { entry ->
        if (!loading) {
            loading = true
            issue = ""
            scope.launch {
                try {
                    when {
                        entry.tab != null -> state.select(entry.tab)
                        entry.timeline != null -> if (state.resume(entry.timeline)) close()
                        entry.row?.archiveOnly == true -> if (state.openArchived(entry.row)) close()
                        else -> {
                            val row = requireNotNull(entry.row)
                            val source = RepeaterSource(row.str("Session"), row.str("ID"))
                            val detail = withContext(Dispatchers.Default) { localDetail(source.id) }
                            check(source.matches(detail)) { "此请求已变化，请重新选择。" }
                            if (state.open(detail)) close()
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    issue = e.message ?: "无法载入请求"
                } finally {
                    loading = false
                }
            }
        }
    }
}
