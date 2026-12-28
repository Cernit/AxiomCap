package dev.axiomcap

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONArray

// A native preview may still be running when the user changes a switch.
// Serialize the work so successive previews cannot pile up large copies.
private val exportDispatcher = Dispatchers.IO.limitedParallelism(1)

@Composable
internal fun SessionListExport(app: CapApp, all: Boolean, close: () -> Unit) {
    val snapshot = retain { app.listSnapshot(all) }
    var ids by retain { mutableStateOf<List<String>?>(null) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(snapshot) {
        if (ids != null) return@LaunchedEffect
        try {
            ids = snapshot.ids(app)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = mutationMessage(e.message ?: "读取列表失败")
        }
    }
    val selection = ids
    if (selection.isNullOrEmpty()) {
        Sheet("导出记录", close) {
            when {
                error.isNotEmpty() -> Note(error, true)
                selection == null -> {
                    Note("正在整理当前列表…")
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                else -> Note("当前没有可导出的记录。请调整筛选条件或选择其他会话。")
            }
        }
        return
    }
    ExportSheet(app, snapshot.session, selection, startHar = snapshot.category == 1 && selection.size <= 500,
        currentList = true, fromSession = true, close = close)
}

@Composable
internal fun ExportSheet(
    app: CapApp, id: String, selectedIds: List<String>? = null,
    startHar: Boolean = true, currentList: Boolean = false, fromSession: Boolean = false, close: () -> Unit,
) {
    var format by rememberSaveable(id) { mutableStateOf(if (startHar) SessionFormat.HAR else SessionFormat.JSON) }
    val har = format == SessionFormat.HAR
    val scope = when {
        fromSession && currentList -> "sessionList"
        fromSession -> "sessionSelection"
        currentList -> "list"
        else -> "selection"
    }
    val root = if (app.practice?.tokenFor(id) == null) app.recordings.root else app.cacheDir.absolutePath
    var query by rememberSaveable(format) { mutableStateOf(true) }
    var bodies by rememberSaveable(format) { mutableStateOf(true) }
    var comments by rememberSaveable(format) { mutableStateOf(true) }
    var actual by rememberSaveable { mutableStateOf(false) }
    var jsonSuffix by rememberSaveable(id) { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    // A selection can exceed Binder's saved-state limit. Keep its native
    // confirmation and immutable request in-process during the document picker.
    var pending by retain { mutableStateOf<Json?>(null) }
    val busy = pending != null
    val recordIds = remember(selectedIds) { selectedIds?.let { JSONArray(it) } }
    val options = remember(id, format, recordIds, query, bodies, comments, actual) {
        json("sessionId" to id, "format" to format.name.lowercase(),
            "recordIds" to recordIds, "wholeSource" to (selectedIds == null),
            "includeQuery" to query, "includeBodies" to bodies, "includeComments" to comments, "actual" to (har && actual))
    }
    var issue by remember(options, retry) { mutableStateOf("") }
    var report by remember(options, retry) { mutableStateOf<Json?>(null) }
    // DocumentsUI would append .json to .har and .axcap with application/json.
    val (mime, suffix) = when {
        har -> "application/har+json" to "har"
        jsonSuffix -> "application/json" to "json"
        else -> "application/vnd.axiomcap.session+json" to "axcap"
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(mime)) { uri ->
        val snapshot = pending
        if (uri == null || snapshot == null) pending = null
        else app.work {
            try {
                withContext(exportDispatcher) {
                    val args = snapshot
                    val operation = args.getString("operationId")
                    val request = args.getJSONObject("request")
                    Bridge.exportDocument(operation, uri, root, args.str("scope"), request)
                }
                app.message = if (har) "已导出 HAR 文件" else "已导出 AxiomCap JSON 会话"
                close()
            } catch (e: Exception) {
                issue = mutationMessage(e.message ?: "导出失败，请重新预览")
                report = null
            } finally {
                pending = null
            }
        }
    }
    val r = report
    Sheet(if (selectedIds != null) "导出记录" else "导出会话", close, previewHeight = 565.dp, footer = {
        if (issue.isNotEmpty()) Note(issue, true)
        Footer(if (busy) "正在导出…" else "选择保存位置", "取消", close, r != null && !busy) {
            if (busy || r == null) return@Footer
            pending = json("operationId" to r.getString("operationId"), "request" to options, "scope" to scope)
            export.launch("AxiomCap-${id.take(8)}.$suffix")
        }
    }) {
        LaunchedEffect(options, retry) {
            try {
                report = withContext(exportDispatcher) {
                    Bridge.forRecord(id, "sessionExportPreview", "Path" to root, "Action" to scope, "Read" to options)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                issue = mutationMessage(e.message ?: "无法预览 ${format.name}")
            }
        }
        FormatPicker(format, busy) { format = it }
        val source = when {
            fromSession && currentList && selectedIds != null -> "当前列表 · ${selectedIds.size} 条"
            selectedIds != null && (har || fromSession) -> "已选记录 · ${selectedIds.size} 条"
            selectedIds != null -> "已选记录"
            r?.str("source") == "closedHistory" -> "已关闭存档"
            else -> "当前工作集"
        }
        Section(source) { Link("重新预览", Active) { if (!busy) retry++ } }
        if (r == null) {
            if (issue.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
        } else if (har) {
            Note("${r.optInt("Count")} 条 HTTP 记录 · 跳过 ${r.optInt("skipped")} 条 · ${bytes(r.optLong("bytes"))}")
        } else HLine(Modifier.gutter().fillMaxWidth()) {
            Label("${r.optInt("Count")} 条记录", Modifier.weight(1f), 14, Body)
            Label(bytes(r.optLong("bytes")), size = 14, color = Muted)
        }
        if (r != null && selectedIds != null)
            Note(when (r.str("source")) {
                "closedHistory" -> "从已关闭存档读取所选记录。"
                "session" -> "导出本次选择的记录，后续新增的请求不会加入。"
                else -> "从工作集读取所选记录，仅含内存中保留的内容。"
            })
        if (!har && r?.optBoolean("ExceedsImportLimits") == true)
            Note("可保存完整副本，但已超过应用的导入上限。要重新导入，请分批导出或关闭正文。单次最多 500 条、文件 32 MiB、内容 16 MiB、每侧正文 64 KiB。", true)
        if (har) {
            Gap(6)
            Box(Modifier.gutter()) {
                Segments(listOf("原始请求与上游", "实际发送与交付"), if (actual) 1 else 0, 40) {
                    if (!busy) actual = it == 1
                }
            }
        } else Section("文件后缀") {
            Box(Modifier.width(152.dp)) {
                Segments(listOf(".axcap", ".json"), if (jsonSuffix) 1 else 0, 38) {
                    if (!busy) jsonSuffix = it == 1
                }
            }
        }
        Section("包含请求 URL 查询串") { Toggle(query, "包含请求 URL 查询串", !busy) { query = it } }
        Section(if (har) "包含正文" else "包含正文、DNS 和长连接消息") {
            Toggle(bodies, "包含正文", !busy) { bodies = it }
        }
        val marks = r?.optInt("Marks") ?: 0
        val annotations = (r?.optInt("Comments") ?: 0) + marks
        Section(if (marks > 0) "包含备注和时间标记" else "包含备注",
            if (!har && annotations > 0) "$annotations 条" else "") {
            Toggle(comments, "包含备注", !busy) { comments = it }
        }
        if (r != null && r.optInt("partial") > 0)
            Note(if (har) "原记录中有 ${r.optInt("partial")} 条内容不完整。"
                else "${r.optInt("partial")} 条记录存在省略或未抓取的内容。", true)
        if (bodies && r != null && r.optInt("OmittedBodies") > 0)
            Note("有 ${r.optInt("OmittedBodies")} 份正文无法导出，可能是二进制请求、缺少数据或无法解压。", true)
        if (har) Note("HAR 1.2 仅导出 HTTP 交换，不含尾部字段、长连接消息或二进制请求正文。每份最多 16 MiB。")
    }
}
