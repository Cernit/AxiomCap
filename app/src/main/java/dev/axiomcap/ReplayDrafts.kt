package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

data class ReplayDraft(
    val id: String,
    val session: String,
    val edit: Json,
    val size: Int,
    val savedAt: Long = System.currentTimeMillis(),
    val createdAt: Long = savedAt,
    val key: String = id,
    val name: String = "",
    val group: String = "",
    val note: String = "",
)

// A restored session may reuse a record ID. Never open another session's draft.
internal fun ReplayDraft.matches(row: Json) = id == row.str("ID") && session == row.str("Session")

// Keep one quick slot keyed by the source, plus any explicitly named copies.
internal fun CapApp.storeDraft(
    x: Json, edit: Json, key: String = x.str("ID"),
    name: String = replayDrafts[key]?.name.orEmpty(),
    group: String = replayDrafts[key]?.group.orEmpty(),
    note: String = replayDrafts[key]?.note.orEmpty(),
): String? {
    val id = x.str("ID")
    if (rows.none { it.str("ID") == id && it.str("Session") == x.str("Session") }) return "原记录已移出内存"
    if (replayDrafts[key]?.matches(x) == false) return "无法覆盖其他记录的副本"
    if (key != id && name.isBlank()) return "请填写副本名称"
    if (name.length > 32 || group.length > 24 || note.length > 240) return "名称、分组或备注过长"
    val other = replayDrafts.values.filter { it.key != key }
    if (name.isNotBlank() && other.any { it.matches(x) && it.name == name.trim() && it.group == group.trim() })
        return "同一原记录在该组内已有同名副本"
    if (other.size >= 12) return "最多保留 12 份草稿，请先移除不需要的副本"
    val size = edit.toString().toByteArray().size + (name + group + note).toByteArray().size
    if (other.sumOf { it.size } + size > 2 * 1024 * 1024)
        return "草稿总量超过 2 MiB，请先移除不需要的副本"
    replayDrafts[key] = ReplayDraft(id, x.str("Session"), edit, size, key = key,
        createdAt = replayDrafts[key]?.createdAt ?: System.currentTimeMillis(),
        name = name.trim(), group = group.trim(), note = note.trim())
    return null
}

@Composable
internal fun ReplayDraftPage(nav: WorkspaceNavigator) {
    WithRecordComparison(nav.app) { compare -> ReplayWorkspace(nav, nav::back, compare) }
}

@Composable
private fun ReplayWorkspace(nav: WorkspaceNavigator, close: () -> Unit, compare: (String, String) -> Unit) {
    val app = nav.app
    val drafts = app.replayDrafts.values.sortedByDescending { it.savedAt }
    var editing by remember { mutableStateOf<Pair<Json, String>?>(null) }
    var removing by remember { mutableStateOf<ReplayDraft?>(null) }
    var renaming by remember { mutableStateOf<ReplayDraft?>(null) }
    var query by remember { mutableStateOf("") }
    val history = remember(app.rows) { app.rows.filter { it.isReplay() } }
    val workspace = app.repeater.workspace.takeIf { app.tab == WorkspaceTab.REPEATER }
    var all by remember(workspace) { mutableStateOf(workspace == null) }
    val scoped = remember(history, app.viewedSession, workspace, all) {
        when {
            all -> history
            workspace != null -> history.filter { it.repeaterWorkspace() == workspace }
            else -> history.filter { it.str("Session") == app.viewedSession }
        }
    }
    var tab by remember { mutableIntStateOf(if (workspace != null && drafts.isEmpty() && scoped.isNotEmpty()) 1 else 0) }
    var loading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(app.selected) {
        if (app.selected.isNotBlank() && editing != null) close()
    }
    val source = editing
    if (source != null) {
        ExchangeEditor(app, source.first, replay = true, live = true, initialKey = source.second,
            openRepeater = { nav.openRepeater(source.first, it) }) { editing = null }
        return
    }
    val shown = drafts.filter { draft ->
        listOf(draft.name, draft.group, draft.note, draft.edit.str("URL"), draft.edit.str("Method"))
            .any { it.contains(query.trim(), true) }
    }
    Page("重放草稿", close) {
        Tabs(listOf("副本  ${drafts.size}", "发送历史  ${scoped.size}"), tab) { tab = it }
        if (tab == 1) {
            ReplayHistory(app, scoped, compare, workspace, all) { all = it }
            return@Page
        }
        if (drafts.isEmpty()) {
            Empty(Glyph.Pencil, "暂无重放草稿", "在独立重放中保存副本，或在重发标签发送后打开「标签操作 → 另存为命名副本」。")
        } else {
            Gap(10)
            Search(query, "搜索副本、分组、地址或备注", Modifier.gutter().fillMaxWidth()) { query = it }
            Note("已用 ${drafts.size} / 12 份 · ${bytes(drafts.sumOf { it.size.toLong() })} / 2 MiB。草稿只在内存中保留，原记录移出时一并清除。")
            LazyColumn(Modifier.fillMaxSize()) {
                if (shown.isEmpty()) item { Note("没有匹配的副本。") }
                shown.groupBy { it.group }.forEach { (group, entries) ->
                    item { Section(group.ifEmpty { "未分组" }, "${entries.size} 份") }
                    items(entries, key = { it.key }) { draft ->
                        HLine(
                            Modifier.fillMaxWidth()
                                .clickable(enabled = !loading) {
                                    loading = true
                                    scope.launch {
                                        try {
                                            val record = withContext(Dispatchers.Default) {
                                                localDetail(draft.id)
                                            }
                                            if (app.replayDrafts[draft.key] == draft && draft.matches(record)) {
                                                if (app.tab == WorkspaceTab.REPEATER)
                                                    nav.openRepeater(record, draft.edit.repeaterRequest(), draft.name)
                                                else editing = record to draft.key
                                            } else app.message = "原记录或草稿已变化，请重新选择。"
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            app.message = e.message ?: "无法打开草稿"
                                        } finally {
                                            loading = false
                                        }
                                    }
                                }
                                .gutter().padding(vertical = 12.dp)
                        ) {
                            Column(Modifier.weight(1f)) {
                                if (draft.name.isNotEmpty()) {
                                    Label(draft.name, bold = true, lines = 2)
                                    Gap(4)
                                }
                                HLine {
                                    Label(draft.edit.str("Method"), mono = true, color = draft.edit.methodColor())
                                    Label("#" + draft.id.take(5), Modifier.weight(1f), color = Muted, mono = true)
                                    Label(stamp(draft.savedAt), color = Muted, size = 12, mono = true)
                                }
                                Gap(6)
                                Label(draft.edit.str("URL"), mono = true, lines = 3)
                                if (draft.note.isNotBlank()) Label(draft.note, color = Muted, size = 13, lines = 2)
                            }
                            if (draft.key != draft.id)
                                TinyButton(Glyph.Pencil, "编辑副本信息", box = 40) { renaming = draft }
                            TinyButton(Glyph.CircleMinus, "移除草稿", Danger, box = 40) { removing = draft }
                        }
                        DividerLine()
                    }
                }
            }
        }
    }
    removing?.let { draft ->
        Confirm("移除草稿", "将丢弃这份副本的修改。原记录保持不变。", "移除", { removing = null }) {
            app.replayDrafts.remove(draft.key)
        }
    }
    renaming?.let { draft ->
        DraftNameSheet(draft, { renaming = null }) { name, group, note ->
            if (app.replayDrafts[draft.key] != draft) "原记录或草稿已变化"
            else app.storeDraft(json("ID" to draft.id, "Session" to draft.session), draft.edit, draft.key, name, group, note)
        }
    }
}
