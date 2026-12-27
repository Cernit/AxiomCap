package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

internal data class RepeaterDestination(
    val id: String, val title: String, val status: String, val detail: String,
    val readOnly: Boolean = false, val warning: Boolean = false,
) {
    val temporary get() = id.isEmpty()
    val icon get() = when {
        temporary -> Glyph.Clock
        readOnly -> Glyph.LockKeyhole
        else -> Glyph.Database
    }
    val tone get() = when {
        warning -> Tone.GOLD
        temporary || readOnly -> Tone.NEUTRAL
        else -> Tone.BLUE
    }
}

private val temporary = RepeaterDestination("", "临时工作区", "仅内存", "请求和响应仅保留在本次运行中")

private fun CapApp.destination(id: String, sessionInfo: Session?): RepeaterDestination {
    if (id.isEmpty()) return temporary
    val live = debug && session == id
    val stored = storedStatus(id)
    val readOnly = !live && sessionInfo != null && (sessionInfo.offline ||
        sessionInfo.rows.isNotEmpty() && sessionInfo.rows.all { it.optBoolean("ReadOnly") })
    val title = when {
        live -> if (captureSetup.apps.extended) captureSetup.apps.summary else label(captureSetup.target)
        sessionInfo != null -> sessionInfo.displayTitle(::label)
        else -> "会话 #${id.take(6)}"
    }
    val status = when {
        readOnly -> "只读会话"
        live -> captureStatus
        stored == null -> "仅内存"
        else -> sessionStatus(id)
    }
    val time = (if (live) started else sessionInfo?.at)?.takeIf { it > 0 }?.let { stamp(it, "MM-dd HH:mm") }
    val count = sessionInfo?.replays ?: 0
    val detail = listOfNotNull(time, status, if (count > 0) "$count 次重发" else null).joinToString(" · ")
    return RepeaterDestination(id, title, status, detail, readOnly, !stored?.warning.isNullOrBlank())
}

@Composable
internal fun CapApp.repeaterDestination(): RepeaterDestination {
    val id = repeater.workspace
    if (id.isEmpty()) return temporary
    return destination(id, sessions().find { it.id == id })
}

@Composable
internal fun RepeaterWorkspaceButton(destination: RepeaterDestination, compact: Boolean, switch: () -> Unit) {
    val action = Modifier.clip(Soft).clickable(role = Role.Button, onClick = switch)
        .semantics { contentDescription = "切换重发工作区" }
    if (compact) {
        HLine(action.background(Base).heightIn(min = 38.dp).padding(horizontal = 8.dp), 4) {
            Label(destination.title, Modifier.weight(1f, false), 13, Body, lines = 1)
            IconLine(Glyph.ChevronDown, Muted, 15)
        }
    } else {
        HLine(Modifier.fillMaxWidth().gutter().then(action).background(Base)
            .padding(horizontal = 13.dp, vertical = 12.dp), 10) {
            IconLine(destination.icon, if (destination.warning) Gold else Body, 20)
            Column(Modifier.weight(1f)) {
                Label(destination.title, size = 15, bold = true, lines = 1)
                Gap(3)
                Label(destination.detail, size = 13, color = if (destination.warning) Gold else Muted, lines = 2)
            }
            Label("切换", color = Active, size = 14)
            IconLine(Glyph.ChevronDown, Active, 16)
        }
    }
}

@Composable
internal fun RepeaterWorkspaces(app: CapApp, close: () -> Unit) {
    val state = app.repeater
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var search by remember { mutableStateOf("") }
    val groups = app.sessions().filterNot { it.temporary }
    val active = app.session.takeIf { it.isNotEmpty() && app.debug }
    val others = groups.filter { it.id != active && it.matches(search, app::label) }
    val tabCounts = state.tabs.groupingBy { it.workspace }.eachCount()
    fun choose(id: String) {
        if (loading) return
        loading = true
        error = ""
        scope.launch {
            try {
                if (id.isNotBlank()) app.loadSession(id)
                state.choose(id)
                close()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "无法打开会话"
            } finally {
                loading = false
            }
        }
    }
    @Composable
    fun option(item: RepeaterDestination) {
        val selected = item.id == state.workspace
        HLine(Modifier.fillMaxWidth().selectable(selected, enabled = !loading, role = Role.RadioButton) {
            choose(item.id)
        }.gutter().padding(vertical = 13.dp), 11) {
            Symbol(item.icon, item.tone)
            Column(Modifier.weight(1f)) {
                Label(item.title, color = if (selected) Active else Ink, bold = selected, lines = 2)
                Gap(3)
                val tabs = tabCounts[item.id]?.let { " · $it 个标签" }.orEmpty()
                Label(item.detail + tabs, size = 13, color = Muted)
            }
            if (selected) IconLine(Glyph.Check, Active, 20)
        }
        DividerLine()
    }
    val maxHeight = (244 + (groups.size + if (active != null) 1 else 0).coerceAtMost(7) * 88).dp
    Sheet("切换工作区", close, modifier = Modifier.heightIn(max = maxHeight), scrollable = false) {
        Note("新请求跟随所选会话。切换后，已打开的标签和编辑会留在原工作区。")
        if (groups.size > 6) Search(search, "搜索会话", Modifier.fillMaxWidth().gutter()) { search = it }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error.isNotEmpty()) Note(error, true)
        LazyColumn(Modifier.fillMaxWidth().weight(1f, false), contentPadding = PaddingValues(bottom = 18.dp)) {
            active?.let { id -> item(key = id) { option(app.destination(id, groups.find { it.id == id })) } }
            item(key = "temporary") { option(temporary) }
            if (others.isNotEmpty()) item { Section("历史会话") }
            items(others, key = { it.id }) { group -> option(app.destination(group.id, group)) }
            if (groups.isEmpty() && active == null) item { Note("开始抓包后，新请求会默认跟随抓包会话。") }
            if (search.isNotBlank() && others.isEmpty()) item { Note("没有匹配的历史会话。") }
        }
    }
}

@Composable
internal fun RepeaterTimelineRow(app: CapApp, timeline: RepeaterTimeline, onClick: () -> Unit) {
    val row = timeline.latest
    val tab = app.repeater.tabs.find { it.group == timeline.group && it.source?.session == timeline.session }
    HLine(Modifier.fillMaxWidth().clickable(onClick = onClick).gutter().padding(vertical = 13.dp), 9) {
        Column(Modifier.weight(1f)) {
            HLine(space = 7) {
                Label(row.str("Method"), color = row.methodColor(), mono = true, bold = true, size = 14)
                Label(tab?.name?.ifEmpty { null } ?: row.str("Path"), Modifier.weight(1f), 14, mono = true, lines = 1)
                Label(row.clientCode().takeIf { it > 0 }?.toString() ?: row.str("State"),
                    color = if (row.isFailure()) Danger else Body, mono = true, size = 13)
            }
            Gap(4)
            Label(row.str("Origin"), size = 12, mono = true, color = Muted, lines = 1)
        }
        Column(horizontalAlignment = androidx.compose.ui.Alignment.End) {
            Label("${timeline.rows.size} 次发送", color = Active, size = 13)
            Gap(4)
            Label(stamp(row.optLong("At"), "HH:mm:ss"), color = Muted, size = 12, mono = true)
        }
        IconLine(Glyph.ChevronRight, Faint, 16)
    }
    DividerLine()
}
