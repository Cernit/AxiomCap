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
)

// At most one independent draft per original. Never silently discard another
// draft to make room, and never persist the unmasked headers in preferences.
internal fun CapApp.storeDraft(x: Json, edit: Json): String? {
    val id = x.str("ID")
    if (rows.none { it.str("ID") == id }) return "原记录已移出内存"
    val other = replayDrafts.values.filter { it.id != id }
    if (other.size >= 12) return "最多保留 12 份草稿，请先移除不需要的副本"
    val size = edit.toString().toByteArray().size
    if (other.sumOf { it.size } + size > 2 * 1024 * 1024)
        return "草稿总量超过 2 MiB，请先移除不需要的副本"
    replayDrafts[id] = ReplayDraft(id, x.str("Session"), edit, size)
    return null
}

@Composable
fun ReplayDraftPage(app: CapApp, close: () -> Unit) {
    val drafts = app.replayDrafts.values.sortedByDescending { it.savedAt }
    var editing by remember { mutableStateOf<Json?>(null) }
    var removing by remember { mutableStateOf<ReplayDraft?>(null) }
    var loading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(app.selected) {
        if (app.selected.isNotBlank()) close()
    }
    val source = editing
    if (source != null) {
        ExchangeEditor(app, source, replay = true, live = true) { editing = null }
        return
    }
    Page("重放草稿", close) {
        if (drafts.isEmpty()) {
            Empty(Glyph.Pencil, "暂无重放草稿", "在「独立重放」里点「保存副本」，就能保留本次编辑。")
        } else {
            Note("每条记录可保留一份副本，共 ${drafts.size} / 12 份。草稿不随会话存档，发送、重置或原记录移出内存后清除。")
            LazyColumn(Modifier.fillMaxSize()) {
                items(drafts, key = { it.id }) { draft ->
                    HLine(
                        Modifier.fillMaxWidth()
                            .clickable(enabled = !loading) {
                                loading = true
                                scope.launch {
                                    try {
                                        editing = withContext(Dispatchers.Default) {
                                            Bridge.invoke("detail", "ID" to draft.id)
                                        }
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
                            HLine {
                                Label(draft.edit.str("Method"), mono = true, color = draft.edit.methodColor())
                                Label("#" + draft.id.take(5), Modifier.weight(1f), color = Muted, mono = true)
                                Label(stamp(draft.savedAt), color = Muted, size = 12, mono = true)
                            }
                            Gap(6)
                            Label(draft.edit.str("URL"), mono = true, lines = 3)
                        }
                        TinyButton(Glyph.CircleMinus, "移除草稿", Danger) { removing = draft }
                    }
                    DividerLine()
                }
            }
        }
    }
    removing?.let { draft ->
        Confirm("移除草稿", "将丢弃这份副本的修改。原记录保持不变。", "移除", { removing = null }) {
            app.replayDrafts.remove(draft.id)
        }
    }
}
