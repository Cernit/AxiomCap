package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import java.util.UUID
import kotlinx.coroutines.*

private enum class RepeaterDialog { ADD, WORKSPACE, RENAME, SAVE, RESET, CLOSE, HISTORY }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RepeaterPage(nav: WorkspaceNavigator) {
    val app = nav.app
    val state = app.repeater
    val active = state.active
    val destination = app.repeaterDestination()
    val focus = LocalFocusManager.current
    var dialog by remember(active) { mutableStateOf<RepeaterDialog?>(null) }
    fun dismiss() { dialog = null }
    fun switch() {
        focus.clearFocus()
        dialog = RepeaterDialog.WORKSPACE
    }
    fun close(tab: RepeaterTab) {
        if (tab.unsaved || tab.sending) dialog = RepeaterDialog.CLOSE else state.close(tab)
    }
    fun library() {
        focus.clearFocus()
        dismiss()
        nav.push(WorkspacePage.DRAFTS)
    }
    WithRecordComparison(app) { compare ->
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val width = maxWidth / LocalDensity.current.fontScale
            val split = width >= 700.dp
            val inline = width >= 620.dp
            val short = maxHeight < (if (inline) 580.dp else 360.dp)
            val typing = WindowInsets.isImeVisible && maxHeight < 200.dp
            Column(Modifier.fillMaxSize()) {
                if (active == null || !short) {
                    HLine(Modifier.fillMaxWidth().heightIn(min = 54.dp).padding(start = 18.dp, end = 6.dp), 0) {
                        Label("重发器", size = 23, bold = true, lines = 1)
                        if (active == null) {
                            if (width > 335.dp) Label("Repeater", Modifier.padding(start = 9.dp), 14, Muted, mono = true)
                            Spacer(Modifier.weight(1f))
                        } else if (width > 298.dp) {
                            Box(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                                RepeaterWorkspaceButton(destination, compact = true, ::switch)
                            }
                        } else {
                            Spacer(Modifier.weight(1f))
                            TinyButton(destination.icon, "切换重发工作区", box = 40, onClick = ::switch)
                        }
                        TinyButton(Glyph.Plus, "新建重发标签", box = 44) { dialog = RepeaterDialog.ADD }
                        TinyButton(Glyph.Bookmark, "草稿与发送历史", box = 44, onClick = ::library)
                        if (active == null) MoreButton { nav.push(WorkspacePage.MORE) }
                        else TabMenu(nav, active, { dialog = it }) { close(active) }
                    }
                }
                if (active == null) {
                    DividerLine(false)
                    RequestPicker(nav, false, destination, ::switch, ::dismiss) { dialog = RepeaterDialog.ADD }
                } else {
                    key(active.number) {
                        RepeaterEditor(app, active, destination, split, inline, typing, compare, { dialog = RepeaterDialog.HISTORY }) {
                            TabStrip(state, active, Modifier.weight(1f)) { close(active) }
                            if (short) {
                                TinyButton(Glyph.Plus, "新建重发标签", box = 42) { dialog = RepeaterDialog.ADD }
                                TabMenu(nav, active, { dialog = it }) { close(active) }
                            }
                        }
                    }
                }
            }
        }
    }
    when (dialog) {
        RepeaterDialog.WORKSPACE -> RepeaterWorkspaces(app, ::dismiss)
        RepeaterDialog.ADD -> Sheet("新建重发标签", ::dismiss, scrollable = false) {
            RequestPicker(nav, true, destination, ::switch, ::dismiss, ::library)
        }
        RepeaterDialog.RENAME -> if (active != null) {
            var name by remember { mutableStateOf(active.name) }
            Sheet("重命名标签", ::dismiss, footer = {
                Footer("保存名称", "取消", ::dismiss) {
                    active.name = name.trim()
                    dismiss()
                }
            }) {
                Gap(10)
                Entry(name, Modifier.gutter().fillMaxWidth(), "标签名称", mono = false) {
                    if (it.length <= 32) name = it
                }
                Note("留空时使用请求路径。")
            }
        }
        RepeaterDialog.SAVE -> if (active != null) {
            DraftNameSheet(null, ::dismiss) { name, group, note ->
                state.save(active, UUID.randomUUID().toString(), name, group, note).also {
                    if (it == null) app.message = "已保存到重放草稿"
                }
            }
        }
        RepeaterDialog.CLOSE -> if (active != null) {
            Confirm("关闭标签？", if (active.sending) "请求仍在发送。关闭标签不会中止请求，可在发送历史中查看结果。"
                else "此标签中尚未保存的修改会丢失。已发送的记录和保存的副本会保留。", "关闭标签", ::dismiss) {
                state.close(active)
            }
        }
        RepeaterDialog.RESET -> if (active != null) {
            val message = if (active.source == null) "放弃当前编辑，恢复初始内容。"
                else "放弃当前编辑，恢复原记录的请求。已收到的响应和命名副本会保留。"
            Confirm("重置请求？", message, "重置", ::dismiss) {
                active.reset()
            }
        }
        RepeaterDialog.HISTORY -> if (active != null) {
            TabHistory(app, active, ::dismiss, ::library)
        }
        null -> Unit
    }
}

@Composable
private fun TabMenu(nav: WorkspaceNavigator, tab: RepeaterTab, open: (RepeaterDialog) -> Unit, close: () -> Unit) {
    val menu = remember(tab) { OverflowMenu() }
    val app = nav.app
    menu.Button("标签操作") {
        Item("切换工作区", Glyph.Database) { open(RepeaterDialog.WORKSPACE) }
        Item("复制标签", Glyph.Copy) { app.repeater.duplicate(tab) }
        Item("重命名标签", Glyph.Pencil) { open(RepeaterDialog.RENAME) }
        tab.source?.let { ref ->
            if (tab.editable) Item("另存为命名副本", Glyph.BookmarkPlus) { open(RepeaterDialog.SAVE) }
            Item(if (tab.timelineOnly) "查看最近发送" else "查看原记录", Glyph.FileCode2) {
                app.previewInOrder(PreviewRef(ref.id, initialTab = 1), emptyList())
            }
        }
        Item("草稿与发送历史", Glyph.History) { nav.push(WorkspacePage.DRAFTS) }
        if (tab.editable) Item("重置请求", Glyph.RotateCcw) { open(RepeaterDialog.RESET) }
        Item("更多操作", Glyph.Settings2) { nav.push(WorkspacePage.MORE) }
        Item("关闭当前标签", Glyph.X, destructive = true, onClick = close)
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
                    else if (!tab.editable) IconLine(Glyph.LockKeyhole, Muted, 14)
                    else if (tab.unsaved) Box(Modifier.size(6.dp).background(Accent, CircleShape)
                        .semantics { stateDescription = "未保存" })
                }
                if (selected) TinyButton(Glyph.X, "关闭标签", color, box = 38, size = 16, onClick = close)
            }
        }
    }
}

@Composable
private fun RequestPicker(
    nav: WorkspaceNavigator, all: Boolean, destination: RepeaterDestination,
    switch: () -> Unit, close: () -> Unit, more: () -> Unit,
) {
    val app = nav.app
    val state = app.repeater
    var query by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val candidates = remember(app.rows, destination.id) {
        app.rows.filter {
            (destination.temporary || it.str("Session") == destination.id) && it.repeaterCandidate()
        }
    }
    val timelines = remember(app.rows, destination.id) { repeaterTimelines(app.rows, destination.id) }
    val archived = app.saved.find { it.session == destination.id }?.replays ?: 0
    val rows = remember(candidates, query, all) {
        if (all) app.selectRows(candidates, RecordFilter(query), preserveOrder = true)
        else candidates.asSequence().filter { it.str("RepeaterID").isBlank() }.take(6).toList()
    }
    fun open(action: suspend () -> Boolean) {
        if (loading) return
        loading = true
        issue = ""
        scope.launch {
            try {
                if (action()) close()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                issue = e.message ?: "无法载入请求"
            } finally {
                loading = false
            }
        }
    }
    fun blank(example: Boolean = false) {
        if (loading || state.full) return
        if (destination.readOnly) state.choose("")
        if (state.blank(example)) close()
    }
    if (all) {
        Gap(8)
        Search(query, "搜索主机、方法或路径", Modifier.fillMaxWidth().gutter()) {
            if (it.length <= 256) query = it
        }
    }
    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (issue.isNotBlank()) Note(issue, true)
    if (state.full) Note("已打开 $REPEATER_LIMIT 个标签，请先关闭一个。", true)
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 14.dp)) {
        item {
            if (!all || query.isBlank()) {
                Gap(12)
                RepeaterWorkspaceButton(destination, compact = false, switch)
                if (destination.readOnly) Note("本会话仅供查看。新请求会在临时工作区打开。")
                Gap(12)
                GroupCard {
                    Setting("新建空白请求", Glyph.Plus, tone = Tone.ORANGE) { blank() }
                    DividerLine()
                    if (all) Setting("草稿与发送历史", Glyph.Bookmark, tone = Tone.BLUE, onClick = more)
                    else Setting("从记录选择", Glyph.FileCode2, "${candidates.size} 条", tone = Tone.BLUE, onClick = more)
                    DividerLine()
                    Setting("试用离线示例", Glyph.FlaskConical, tone = Tone.GREEN) { blank(example = true) }
                }
            }
        }
        if ((timelines.isNotEmpty() || archived > 0) && query.isBlank()) {
            item {
                Section(if (timelines.isNotEmpty()) "继续上次调试" else "会话重发",
                    if (archived == 0) "${timelines.size} 个标签" else "") {
                    if (archived > 0) Link("全部重发 · $archived", Active, Glyph.Database) {
                        close()
                        nav.recording = destination.id
                        nav.push(WorkspacePage.RECORDED_REPLAYS)
                    }
                }
                if (archived > timelines.sumOf { it.rows.size })
                    Note("可继续编辑的标签来自最近载入的记录。更早的发送和单次重放可在「全部重发」中查看。")
            }
            items(if (all) timelines else timelines.take(4), key = { "timeline-${it.session}-${it.group}" }) { timeline ->
                RepeaterTimelineRow(app, timeline) { open { state.resume(timeline) } }
            }
            if (!all && timelines.size > 4) item {
                Box(Modifier.gutter()) { Link("查看全部标签", Active, Glyph.History, more) }
            }
        }
        item {
            Section(when {
                all -> "从记录选择"
                destination.temporary && rows.isNotEmpty() -> "从其他会话打开"
                else -> "最近请求"
            }, if (all) "${rows.size} 条" else "")
        }
        if (rows.isEmpty()) item {
            if (query.isNotBlank()) Note("没有匹配的请求，请更换关键词。")
            else {
                Note("这里会列出可查看的 HTTP 请求。也可以从历史中打开其他会话。")
                Box(Modifier.gutter()) { Link("打开历史", Active, Glyph.History) {
                    close()
                    nav.navigate(WorkspaceTab.HISTORY)
                } }
            }
        }
        items(rows, key = { it.str("ID") }) { row ->
            ReplaySummary(app, row, onClick = {
                open {
                    val detail = withContext(Dispatchers.Default) { localDetail(row.str("ID")) }
                    check(detail.str("Session") == row.str("Session") && detail.repeaterCandidate()) {
                        "此请求已变化或无法查看，请重新选择。"
                    }
                    state.open(detail)
                }
            }) {
                if (!row.optBoolean("RepeaterEditable")) Tag("只读")
                else IconLine(Glyph.Plus, Active, 18)
            }
        }
    }
}

@Composable
private fun TabHistory(app: CapApp, tab: RepeaterTab, close: () -> Unit, library: () -> Unit) {
    val byId = remember(app.rows, tab.source) {
        app.rows.filter { it.str("Session") == tab.source?.session }.associateBy { it.str("ID") }
    }
    Sheet(if (tab.editable || tab.timelineOnly) "本标签发送历史" else "同源记录", close, scrollable = false, footer = {
        Footer("全部草稿与发送历史", click = library)
    }) {
        Note(when {
            tab.editable -> "点选记录查看响应。选择「载入请求」才会替换编辑内容。"
            tab.timelineOnly -> "仅显示本标签可用的发送记录。"
            else -> "按时间查看原记录和已有的重放响应。"
        })
        LazyColumn(Modifier.fillMaxSize()) {
            if (tab.runs.isEmpty()) item { Note("当前标签还没有发送过请求。") }
            items(tab.runs.indices.reversed().toList(), key = { tab.runs[it] }) { index ->
                val row = byId[tab.runs[index]]
                if (row == null) Note("第 ${index + 1} 次发送的记录已移出内存。")
                else ReplaySummary(app, row, { tab.show(index); close() }) {
                    Tag(if (!tab.editable && !tab.timelineOnly && index == 0) "原始" else "${index + 1}",
                        if (tab.position == index) Tone.ORANGE else Tone.NEUTRAL, true)
                }
            }
        }
    }
}
