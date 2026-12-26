package dev.axiomcap

import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

internal const val HAR_SOURCE = "离线 HAR"
internal const val JSON_SOURCE = "离线 JSON"

internal enum class SessionFormat(val tab: String, val sample: String, val description: String, val limit: Int) {
    HAR("HAR 1.2", "shop.har", "商城 · 库存与重试", 16),
    JSON("JSON", "netlab.axcap", "多协议与改包", 32),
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

internal const val SHOP_ACTIONS = "shop-actions.axcap"

internal fun CapApp.readSessionFile(
    format: SessionFormat, uri: Uri?, preview: Json? = null, sample: String = format.sample,
) = readImport(format.name.lowercase(), uri, preview, sample).also {
    if (uri == null && preview != null && (sample == SHOP_ACTIONS || sample == SessionFormat.HAR.sample)) {
        rememberSample(it.getString("Session"), sample)
    }
}

internal fun CapApp.readImport(format: String, uri: Uri?, preview: Json? = null, sampleName: String? = null): Json {
    val operation = preview?.getString("operationId")
    val input = if (uri == null) {
        val sample = assets.open("samples/${checkNotNull(sampleName)}").use { it.readBytes() }
        "Data" to Base64.encodeToString(sample, Base64.NO_WRAP)
    } else {
        // A content provider can supply a pipe. The engine owns and closes the
        // descriptor and bounds its reads even when the provider omits the size.
        val file = checkNotNull(contentResolver.openFileDescriptor(uri, "r")) { "无法打开会话文件" }
        "FD" to file.detachFd()
    }
    val op = if (preview == null) "sessionImportPreview" else "sessionImport"
    val reply = Bridge.invoke(op, "Path" to recordings.root, "Action" to format, "Token" to operation, input)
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
    var sample by rememberSaveable { mutableStateOf(format.sample) }
    var name by rememberSaveable(format) { mutableStateOf("") }
    var previewText by rememberSaveable(format) { mutableStateOf<String?>(null) }
    val report = remember(previewText) { previewText?.let(::Json) }
    var busy by remember { mutableStateOf(false) }
    var issue by remember(format) { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    fun inspect(uri: Uri?) {
        if (busy) return
        previewText = null
        file = uri
        name = ""
        issue = ""
        busy = true
        scope.launch {
            try {
                name = withContext(Dispatchers.IO) { uri?.let(app::documentName).orEmpty() }
                previewText = withContext(Dispatchers.IO) { app.readSessionFile(format, uri, sample = sample).toString() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                issue = e.message ?: "无法预览文件"
            } finally {
                busy = false
            }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) inspect(uri)
    }
    // Both tabs preview a local example. Selecting a real file always clears
    // the previous preview, including when the new document is invalid.
    LaunchedEffect(format) { if (report == null) inspect(file) }
    Sheet("导入记录", close, previewHeight = 645.dp, footer = {
        if (issue.isNotEmpty()) Note(issue, true)
        EvictionWarning(report)
        if (report == null) {
            Footer(if (busy) "正在预览…" else "重新预览", "取消", close, !busy) { inspect(file) }
        } else {
            Footer(if (busy) "正在导入…" else "导入 ${report.optInt("Count")} 条记录", enabled = !busy) {
                if (busy) return@Footer
                val uri = file
                busy = true
                issue = ""
                app.work {
                    try {
                        val result = withContext(Dispatchers.IO) { app.readSessionFile(format, uri, report, sample) }
                        app.refresh()
                        app.imported(result.getString("Session"), result.moments())
                        close()
                    } catch (e: Exception) {
                        previewText = null
                        issue = mutationMessage(e.message ?: "导入失败，请重新预览")
                    } finally {
                        busy = false
                    }
                }
            }
        }
    }) {
        FormatPicker(format, busy) {
            sample = it.sample
            format = it
        }
        GroupCard {
            if (file == null) {
                val practice = sample == SHOP_ACTIONS
                val size = "${ShopLesson.entries.size} 道练习"
                if (practice) Setting("商城分析练习 · ${ShopLesson.entries.size} 题", Glyph.BookOpen, subtitle = sample, tone = Tone.BLUE)
                else Setting(sample, Glyph.FileJson, subtitle = format.description, tone = Tone.BLUE,
                    trailing = { Tag("内置示例", Tone.BLUE) })
                DividerLine()
                if (format == SessionFormat.HAR) {
                    Setting("商城分析练习", Glyph.BookOpen, size, tone = Tone.BLUE) {
                        if (!busy) {
                            sample = SHOP_ACTIONS
                            format = SessionFormat.JSON
                        }
                    }
                } else {
                    Setting(if (practice) "切换到多协议示例" else "切换到商城示例", Glyph.Repeat2,
                        if (practice) "" else size) {
                        if (!busy) {
                            sample = if (practice) format.sample else SHOP_ACTIONS
                            inspect(null)
                        }
                    }
                }
            } else Setting("预览内置示例", Glyph.FileJson, sample, tone = Tone.BLUE) { inspect(null) }
            DividerLine()
            val suffixes = if (format == SessionFormat.JSON) ".axcap 或 .json" else ".har"
            Setting(if (file == null) "选择 ${format.name} 文件" else "重新选择文件", Glyph.FileInput,
                subtitle = if (file != null) name else "$suffixes · ≤ ${format.limit}\u00a0MiB") {
                if (!busy) picker.launch(arrayOf("*/*"))
            }
        }
        if (file == null && sample == SHOP_ACTIONS) {
            Notice("导入后点「分析此会话」→「练习」。用内置离线记录查订单、比运费、核对退款。", Tone.BLUE, Glyph.BookOpen)
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (report != null) ImportPreview(format, report, file == null)
        Box(Modifier.gutter()) {
            Link("导入单条 HTTP 报文", Active) { if (!busy) plain = true }
        }
    }
}

@Composable
private fun ImportPreview(format: SessionFormat, report: Json, sample: Boolean) {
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
    Notice(if (sample) "仅导入内置示例。确认后会自动保存为本机只读会话。"
        else "确认后会自动保存为本机只读会话，不会发送请求或覆盖原会话。")
}

@Composable
internal fun EvictionWarning(report: Json?) {
    val count = report?.optInt("Evictions") ?: 0
    if (count == 0) return
    val affected = report?.optJSONArray("EvictedSessions").strings().joinToString("、") { it.take(8) }
    Note("将从内存移出较早的 $count 条记录。涉及会话 $affected。已保存的记录仍可从「历史」打开。", true)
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
        Notice("确认后保存到本机，不发送请求。可在「历史 → 已导入」查看或删除。")
    }
}
