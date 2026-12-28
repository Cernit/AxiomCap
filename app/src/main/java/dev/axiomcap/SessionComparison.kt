package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

internal data class ArchivePosition(val session: String, val id: String, val offset: Long)

private class SessionSide(val index: AnalysisIndex, val archive: Boolean)

@Composable
private fun comparisonSide(app: CapApp, session: Session, current: AnalysisIndex, merge: Boolean): Result<SessionSide>? {
    if (session.id == app.viewedSession) return Result.success(SessionSide(current, false))
    val archive = session.saved != null && !session.saved.status.closing && !session.active
    val rows = if (archive) null else session.rows
    val result by key(session.id, session.saved, rows, merge, app.protoLibrary.active) {
        produceState<Result<SessionSide>?>(null) {
            try {
                value = Result.success(SessionSide(readAnalysisIndex(app.recordings.root, session.id, rows, merge), archive))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { value = Result.failure(e) }
        }
    }
    return result
}

@Composable
internal fun SessionComparison(nav: WorkspaceNavigator, view: AnalysisView, current: AnalysisIndex) {
    val app = nav.app
    val sessions = app.analysisSessions().filter { it.rows.isNotEmpty() || it.saved?.status?.closing == false }
    if (sessions.size < 2) {
        Scroll {
            Empty(Glyph.History, "需要两个会话", "可以导入另一份 HAR 或 AxiomCap 记录，查看接口和字段的变化。") {
                Link("导入记录", Active, Glyph.FileInput) { nav.launch(Feature.IMPORT) }
            }
        }
        return
    }
    val b = sessions.find { it.id == (view.sessions?.second ?: app.viewedSession) } ?: sessions.first()
    val a = sessions.find { it.id == view.sessions?.first && it.id != b.id } ?: sessions.first { it.id != b.id }
    LaunchedEffect(a.id, b.id) { view.sessions = a.id to b.id }
    var slot by rememberSaveable { mutableStateOf("") }
    var attempt by remember { mutableIntStateOf(0) }
    fun Session.description(): Pair<String, String> {
        val round = if (nav.practicing) "" else "第 ${app.book.round(id)} 轮 · "
        return displayTitle(app::label) to "$round${stamp(at, "MM-dd HH:mm")} · $count 条"
    }
    Column(Modifier.fillMaxSize()) {
        ComparisonChoices("会话", a.description(), b.description(), { slot = it }) {
            view.sessions = b.id to a.id
        }
        DividerLine(false)
        key(a.id, b.id, attempt) {
            val left = comparisonSide(app, a, current, view.merge)
            val right = comparisonSide(app, b, current, view.merge)
            when {
                left == null || right == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                left.isFailure || right.isFailure -> Notice("暂时无法读取会话，可切换会话或点击重试。", Tone.GOLD) { attempt++ }
                else -> SessionDeltaList(a to left.getOrThrow(), b to right.getOrThrow()) { side, event, rows ->
                    if (side.second.archive) view.archived = ArchivePosition(side.first.id, event.id, event.offset)
                    else app.openAnalysisEvent(event, rows)
                }
            }
        }
    }
    if (slot.isNotEmpty()) {
        val left = slot == "A"
        val other = if (left) b else a
        Sheet("选择会话 $slot", { slot = "" }, scrollable = false) {
            LazyColumn(Modifier.weight(1f, fill = false)) {
                items(sessions.filter { it.id != other.id }, key = { it.id }) { session ->
                    val (name, sub) = session.description()
                    Setting(name, if (session.offline) Glyph.FileJson else Glyph.History, subtitle = sub) {
                        view.sessions = if (left) session.id to other.id else other.id to session.id
                        slot = ""
                    }
                    DividerLine()
                }
            }
        }
    }
}

@Composable
private fun SessionDeltaList(
    a: Pair<Session, SessionSide>, b: Pair<Session, SessionSide>,
    open: (Pair<Session, SessionSide>, AnalysisEvent, List<AnalysisEvent>) -> Unit,
) {
    val left = a.second.index
    val right = b.second.index
    val changes by produceState<List<RouteDelta>?>(null, left, right) {
        value = withContext(Dispatchers.Default) { sessionChanges(left, right) }
    }
    val all = changes
    if (all == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    val added = all.filter { it.a == null }
    val removed = all.filter { it.b == null }
    val changed = all.filter { it.a != null && it.b != null }
    var selected by remember { mutableStateOf<InterfaceKey?>(null) }
    val limited = left.incomplete || right.incomplete || a.first.count > left.total || b.first.count > right.total
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 18.dp)) {
        item {
            Section("接口变化", "${left.routes.size} → ${right.routes.size} 个接口")
            Label("新增 ${added.size} · 减少 ${removed.size} · 变化 ${changed.size}", Modifier.gutter(), 14, Body)
            if (limited) Note("部分记录或字段未加载，增减仅代表可见样本的差异。", true)
            Note("按接口比较记录数、状态和可见字段值。A 读取 ${left.records.size} 条，B 读取 ${right.records.size} 条。")
            if (all.isEmpty()) Note("已读取的样本中没有接口变化。")
        }
        for ((heading, group) in listOf("新增接口" to added, "减少的接口" to removed, "已有接口的变化" to changed)) {
            if (group.isEmpty()) continue
            item { Section(heading, "${group.size} 个") }
            items(group) { delta ->
                HLine(Modifier.fillMaxWidth().clickable { selected = delta.route }.gutter().padding(vertical = 12.dp), 8) {
                    MethodBadge(delta.route)
                    Column(Modifier.weight(1f)) {
                        Endpoint(delta.route.path, lines = 3)
                        Label(delta.route.host, size = 12, color = Muted, lines = 1)
                        delta.changes.firstOrNull()?.let {
                            Label("${it.label}  ${it.a} → ${it.b}", size = 12, color = Body, lines = 2)
                        }
                    }
                    Label("${delta.a?.records?.size ?: 0} → ${delta.b?.records?.size ?: 0}", size = 13, color = Muted)
                    IconLine(Glyph.ChevronRight, Faint, 16)
                }
                DividerLine()
            }
        }
    }
    val delta = all.find { it.route == selected } ?: return
    Sheet("${delta.route.badge} ${delta.route.path}", { selected = null }, scrollable = false) {
        LazyColumn(Modifier.weight(1f, fill = false)) {
            if (delta.changes.isNotEmpty()) item { Section("样本变化", "A → B") }
            items(delta.changes) { change -> ChangeLine(change) }
            for ((slot, side, samples) in listOf(Triple("A", a, delta.a), Triple("B", b, delta.b))) {
                if (samples == null) continue
                item { Section("$slot · " + if (side.second.archive) "存档记录" else "已加载记录", "${samples.records.size} 条") }
                items(samples.records) { event ->
                    EvidenceRow(event) {
                        selected = null
                        open(side, event, samples.records)
                    }
                }
            }
        }
    }
}
