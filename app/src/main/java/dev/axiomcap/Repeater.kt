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

private enum class RepeaterDialog { PICK, WORKSPACE, RENAME, RESET, CLOSE, HISTORY }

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
    fun switch() {
        focus.clearFocus()
        dialog = RepeaterDialog.WORKSPACE
    }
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
                    HLine(Modifier.fillMaxWidth().heightIn(min = 54.dp).padding(start = 18.dp, end = 6.dp), 9) {
                        Label("重发器", size = 23, bold = true, lines = 1)
                        if (width > 285.dp) Label("Repeater", size = 14, color = Muted, mono = true)
                        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                            if (inline && short) RepeaterWorkspaceButton(destination, compact = true, ::switch)
                        }
                        MoreButton { nav.push(WorkspacePage.MORE) }
                    }
                    DividerLine(false)
                    RepeaterOverview(nav, destination, inline && short, ::switch) { dialog = RepeaterDialog.PICK }
                } else {
                    if (!short) {
                        HLine(Modifier.fillMaxWidth().heightIn(min = 54.dp).padding(horizontal = 6.dp), 0) {
                            TinyButton(Glyph.ArrowLeft, "返回重发列表", box = 44, onClick = ::overview)
                            Label("重发器", size = 21, bold = true, lines = 1)
                            if (width > 298.dp) {
                                Box(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                                    RepeaterWorkspaceButton(destination, compact = true, ::switch)
                                }
                            } else {
                                Spacer(Modifier.weight(1f))
                                TinyButton(destination.icon, "切换重发工作区", box = 40, onClick = ::switch)
                            }
                            TabMenu(nav, active, { archivedDetail = it }, { dialog = it }) { close(active) }
                        }
                    }
                    key(active.number) {
                        RepeaterEditor(app, active, destination, split, inline, typing, compare, { archivedDetail = it },
                            { dialog = RepeaterDialog.HISTORY }) {
                            if (short) TinyButton(Glyph.ArrowLeft, "返回重发列表", box = 42, onClick = ::overview)
                            TabStrip(state, active, Modifier.weight(1f)) { close(active) }
                            if (short) TabMenu(nav, active, { archivedDetail = it }, { dialog = it }) { close(active) }
                        }
                    }
                }
            }
        }
    }
    when (dialog) {
        RepeaterDialog.WORKSPACE -> RepeaterWorkspaces(app, ::dismiss)
        RepeaterDialog.PICK -> Sheet("从记录选择", ::dismiss, scrollable = false) {
            RequestPicker(nav, destination, ::dismiss)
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
        RepeaterDialog.CLOSE -> if (active != null) {
            val message = when {
                active.sending -> "请求仍在发送。关闭标签不会中止请求，可在发送历史中查看结果。"
                active.source == null -> "关闭后会丢弃这个未发送的请求。"
                else -> "未发送的修改会丢失。原请求和发送历史会保留。"
            }
            Confirm("关闭标签？", message, "关闭标签", ::dismiss) {
                state.close(active)
            }
        }
        RepeaterDialog.RESET -> if (active != null) {
            val message = if (active.source == null) "放弃当前编辑，恢复初始内容。"
                else "放弃当前编辑，恢复原记录的请求。发送历史会保留。"
            Confirm("重置请求？", message, "重置", ::dismiss) {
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
    menu.Button("标签操作") {
        Item("切换工作区", Glyph.Database) { open(RepeaterDialog.WORKSPACE) }
        Item("复制标签", Glyph.Copy) { app.repeater.duplicate(tab) }
        Item("重命名标签", Glyph.Pencil) { open(RepeaterDialog.RENAME) }
        tab.source?.let { ref ->
            val records = app.repeater.records
            val source = records.find(ref::matches)
            val parent = if (tab.timelineOnly) source?.str("Parent")?.takeIf { it.isNotEmpty() } else null
            val original = parent?.let { id -> records.find(RepeaterSource(ref.session, id)::matches) }
            val record = original ?: source
            if (record != null) {
                val label = if (tab.timelineOnly && original == null) "查看最近发送" else "查看原记录"
                Item(label, Glyph.FileCode2) {
                    if (record.archiveOnly) showArchive(record)
                    else app.previewInOrder(PreviewRef(record.str("ID"), initialTab = 1), emptyList())
                }
            }
        }
        Item("全部发送历史", Glyph.History) { nav.push(WorkspacePage.REPLAY_HISTORY) }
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
                    else if (tab.hasUnsentEdits) Box(Modifier.size(6.dp).background(Accent, CircleShape)
                        .semantics { stateDescription = "有未发送的修改" })
                }
                if (selected) TinyButton(Glyph.X, "关闭标签", color, box = 38, size = 16, onClick = close)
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
    Sheet(if (tab.editable || tab.timelineOnly) "本标签发送历史" else "同源记录", close, scrollable = false, footer = {
        Footer("全部发送历史", click = history)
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
                    val label = if (!tab.editable && !tab.timelineOnly && index == 0) "原始" else "${index + 1}"
                    Tag(if (row.archiveOnly) "存档 · $label" else label,
                        if (tab.position == index) Tone.ORANGE else Tone.NEUTRAL, true)
                }
            }
        }
    }
}
