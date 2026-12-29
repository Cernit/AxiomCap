package dev.axiomcap

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

internal const val HAR_SOURCE = "离线 HAR"
internal const val JSON_SOURCE = "离线 JSON"

private val importDispatcher = Dispatchers.IO.limitedParallelism(1)

internal enum class SessionFormat(val tab: String, val suffixes: String, val limit: String) {
    HAR("HAR 1.2", ".har", "512\u00a0MiB"),
    JSON("JSON", ".axcap 或 .json", "8\u00a0GiB"),
}

@Composable
internal fun FormatPicker(format: SessionFormat, busy: Boolean, select: (SessionFormat) -> Unit) {
    Gap(10)
    Box(Modifier.gutter()) {
        Segments(SessionFormat.entries.map { it.tab }, format.ordinal) {
            if (!busy && it != format.ordinal) select(SessionFormat.entries[it])
        }
    }
    Note(when (format) {
        SessionFormat.HAR -> "与其他抓包工具交换 HTTP 记录。"
        SessionFormat.JSON -> "AxiomCap 会话，含连接与改包记录。"
    })
}

internal fun CapApp.readSessionFile(format: SessionFormat, uri: Uri, preview: Json? = null) =
    readImport(format.name.lowercase(), uri, preview)

private fun CapApp.readImport(format: String, uri: Uri, preview: Json? = null): Json {
    val operation = preview?.getString("operationId")
    // A content provider can supply a pipe. The engine owns and closes the
    // descriptor and bounds its reads even when the provider omits the size.
    val file = checkNotNull(contentResolver.openFileDescriptor(uri, "r")) { "无法打开会话文件" }
    val op = if (preview == null) "sessionImportPreview" else "sessionImport"
    val reply = Bridge.invoke(op, "Path" to recordings.root, "Action" to format, "Token" to operation, "FD" to file.detachFd())
    if (preview == null) return reply
    return preview.copy().put("Session", reply.getString("sessionId")).put("ID", reply.str("recordId"))
        .put("Moments", reply.optJSONArray("Moments"))
}

internal fun CapApp.documentName(uri: Uri, limit: Int = 96): String = runCatching {
    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0)?.take(limit) else null
    }
}.getOrNull() ?: "本地文件"

@Composable
internal fun ImportSheet(app: CapApp, close: () -> Unit) {
    var format by rememberSaveable { mutableStateOf(SessionFormat.HAR) }
    var plain by rememberSaveable { mutableStateOf(false) }
    if (plain) {
        PlainHttpImport(app, close) { plain = false }
        return
    }
    var file by rememberSaveable(format) { mutableStateOf<Uri?>(null) }
    var name by rememberSaveable(format) { mutableStateOf("") }
    var previewText by rememberSaveable(format) { mutableStateOf<String?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var issue by remember(format) { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    val uri = file
    val report = remember(previewText) { previewText?.let(::Json) }
    val busy = submitting || uri != null && report == null && issue.isBlank()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { picked ->
        if (picked != null) {
            previewText = null
            issue = ""
            name = ""
            file = picked
            retry++
        }
    }
    LaunchedEffect(format, uri, retry) {
        if (uri == null || report != null) return@LaunchedEffect
        try {
            name = withContext(Dispatchers.IO) { app.documentName(uri) }
            previewText = withContext(importDispatcher) { app.readSessionFile(format, uri).toString() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            issue = e.message?.takeIf { it.isNotBlank() } ?: "无法预览文件"
        }
    }
    Sheet("导入记录", close, previewHeight = if (uri == null) Dp.Unspecified else 550.dp, footer = {
        if (issue.isNotEmpty()) Note(issue, true)
        EvictionWarning(report)
        if (uri != null && report == null) {
            Footer(if (busy) "正在预览…" else "重新预览", "取消", close, !busy) {
                issue = ""
                retry++
            }
        } else if (uri != null && report != null) {
            Footer(if (submitting) "正在导入…" else "导入 ${report.optInt("Count")} 条记录", enabled = !busy) {
                if (submitting) return@Footer
                submitting = true
                issue = ""
                app.work {
                    try {
                        val result = withContext(importDispatcher) { app.readSessionFile(format, uri, report) }
                        app.refresh()
                        app.imported(result.getString("Session"), result.moments())
                        close()
                    } catch (e: Exception) {
                        previewText = null
                        issue = mutationMessage(e.message ?: "导入失败，请重新预览")
                    } finally {
                        submitting = false
                    }
                }
            }
        }
    }) {
        FormatPicker(format, busy) { format = it }
        GroupCard {
            Setting(if (uri == null) "选择 ${format.name} 文件" else "重新选择文件", Glyph.FileInput,
                subtitle = if (uri == null) "${format.suffixes} · ≤ ${format.limit}" else name, tone = Tone.BLUE) {
                if (!busy) picker.launch(arrayOf("*/*"))
            }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (uri == null) Note("每次最多导入 15 万条记录，单侧 HTTP 正文最多 64 MiB。大文件会分块保存到本机。")
        if (report != null) ImportPreview(format, report)
        Box(Modifier.gutter()) {
            Link("导入单条 HTTP 报文", Active) { if (!busy) plain = true }
        }
    }
}

@Composable
private fun ImportPreview(format: SessionFormat, report: Json) {
    val count = report.optInt("Count")
    Section("导入预览", bytes(report.optLong("Bytes")))
    if (format == SessionFormat.HAR) {
        InfoRow("HTTP 记录", "$count 条")
        InfoRow("主机", "${report.optInt("Hosts")} 个")
        HLine(Modifier.fillMaxWidth().gutter().heightIn(min = 48.dp)) {
            Label("异常记录", Modifier.weight(1f), 15, Body)
            val failures = report.optInt("Failures")
            Tag(failures.toString(), if (failures > 0) Tone.RED else Tone.NEUTRAL)
        }
        if (report.optInt("Skipped") > 0) Note("已跳过 ${report.optInt("Skipped")} 条地址、起始时间或字段不支持的记录。", true)
    } else {
        val http = report.optInt("HTTP")
        InfoRow("会话记录", "HTTP $http 条 · 其他 ${count - http} 条")
        InfoRow("长连接消息", "${report.optInt("Messages")} 条")
        InfoRow("时间标记", "${report.optInt("MomentCount")} 个")
        if (report.optInt("Modified") > 0) InfoRow("改包记录", "${report.optInt("Modified")} 条")
        val sharing = report.optJSONObject("Export")
        if (sharing != null) {
            val missing = buildList {
                if (sharing.optBoolean("MaskedHeaders")) add("部分头部原值")
                if (!sharing.optBoolean("IncludeQuery")) add("请求 URL 查询串")
                if (!sharing.optBoolean("IncludeBodies")) add("正文、DNS 和长连接消息")
                if (!sharing.optBoolean("IncludeComments")) add("备注和时间标记")
            }
            if (missing.isNotEmpty()) Note("文件未包含${missing.joinToString("、")}。")
        }
    }
    if (report.optInt("Partial") > 0) Note("有 ${report.optInt("Partial")} 条记录内容不完整。", true)
    val cached = report.optInt("Cached", count)
    if (cached < count) Note("将保存全部 $count 条记录，最近 $cached 条会载入内存。更早的记录可在列表中查看。")
    Notice("确认后会自动保存为本机只读会话，不会发送请求或覆盖原会话。")
}

@Composable
internal fun EvictionWarning(report: Json?) {
    val count = report?.optInt("Evictions") ?: 0
    if (count == 0) return
    val affected = report?.optJSONArray("EvictedSessions").strings().joinToString("、") { it.take(8) }
    Note("将从内存移出较早的 $count 条记录。涉及会话 $affected。已保存的记录仍可从「历史会话」打开。", true)
}

// An offline HTTP exchange has a transport choice of its own. Changing it
// invalidates the preview just like selecting a different document.
@Composable
private fun PlainHttpImport(app: CapApp, close: () -> Unit, back: () -> Unit) {
    var scheme by rememberSaveable { mutableIntStateOf(0) }
    val format = if (scheme == 0) "https" else "http"
    var file by rememberSaveable { mutableStateOf<Uri?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var name by remember { mutableStateOf("") }
    var report by remember(file, scheme, retry) { mutableStateOf<Json?>(null) }
    var issue by remember(file, scheme, retry) { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    val uri = file
    val preview = report
    val busy = submitting || uri != null && preview == null && issue.isBlank()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { picked ->
        if (picked != null) {
            file = picked
            retry++
        }
    }
    LaunchedEffect(uri, scheme, retry) {
        if (uri == null) return@LaunchedEffect
        try {
            name = withContext(Dispatchers.IO) { app.documentName(uri) }
            report = withContext(Dispatchers.IO) { app.readImport(format, uri) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            issue = mutationMessage(e.message ?: "无法读取文件")
        }
    }
    Sheet("导入单条 HTTP 报文", close, footer = {
        if (issue.isNotEmpty()) Note(issue, true)
        EvictionWarning(preview)
        if (uri == null || preview == null) {
            Footer(if (busy) "正在预览…" else "选择明文文件", "返回", back, !busy) { picker.launch(arrayOf("*/*")) }
        } else Footer(if (submitting) "正在导入…" else "确认导入这条报文", "返回", back, !busy) {
            if (submitting) return@Footer
            submitting = true
            app.work {
                try {
                    val result = withContext(Dispatchers.IO) { app.readImport(format, uri, preview) }
                    app.refresh()
                    app.imported(result.getString("Session"))
                    app.selected = result.getString("ID")
                    close()
                } catch (e: Exception) {
                    report = null
                    issue = mutationMessage(e.message ?: "导入失败，请重新预览")
                } finally {
                    submitting = false
                }
            }
        }
    }) {
        Section("原始协议")
        Box(Modifier.gutter()) { Segments(listOf("HTTPS", "HTTP"), scheme) { if (!busy) scheme = it } }
        Note("选择一条已获授权的 HTTP 明文请求，可附上对应响应。HTTP/2、HTTP/3 需使用带 Host 的还原文本，有正文时请写明 Content-Length。文件最多 1 MiB。")
        if (uri != null) {
            Setting("重新选择文件", Glyph.FileInput, name) { if (!busy) picker.launch(arrayOf("*/*")) }
            Section("导入预览") { Link("重新预览", Active) { if (!busy) retry++ } }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (preview != null) {
            InfoRow("文件大小", bytes(preview.optLong("Bytes")))
            if (preview.str("Method").isNotEmpty()) InfoRow("请求", preview.str("Method") + " · " + preview.str("Host"))
            Note(preview.str("Note"))
        }
        Notice("确认后保存到本机，不发送请求。可在「历史会话 → 已导入」查看或删除。")
    }
}
