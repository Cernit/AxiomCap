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

internal fun CapApp.readSessionFile(format: SessionFormat, uri: Uri?, preview: Json? = null): Json {
    val options = preview?.let { json("Digest" to it.str("Digest"), "Evictions" to it.optInt("Evictions")) }
    val input = if (uri == null) {
        val sample = assets.open("samples/${format.sample}").use { it.readBytes() }
        "Data" to Base64.encodeToString(sample, Base64.NO_WRAP)
    } else {
        // A content provider can supply a pipe. The engine owns and closes the
        // descriptor and bounds its reads even when the provider omits the size.
        val file = checkNotNull(contentResolver.openFileDescriptor(uri, "r")) { "无法打开会话文件" }
        "FD" to file.detachFd()
    }
    val op = if (preview == null) "inspect" else "import"
    return Bridge.invoke(op + format.name, "Path" to if (preview != null) recordings.root else null,
        format.name to options, input)
}

private fun CapApp.documentName(uri: Uri): String = runCatching {
    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0)?.take(96) else null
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
                previewText = withContext(Dispatchers.IO) { app.readSessionFile(format, uri).toString() }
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
        val evictions = report?.optInt("Evictions") ?: 0
        if (evictions > 0) Note("将从内存移出较早的 $evictions 条记录。已保存的记录仍可从「历史」打开。", true)
        if (report == null) {
            Footer(if (busy) "正在预览…" else "重新预览", "取消", close, !busy) { inspect(file) }
        } else {
            Footer(if (busy) "正在导入…" else "导入 ${report.optInt("Count")} 条记录", enabled = !busy) {
                val uri = file
                busy = true
                issue = ""
                app.work {
                    try {
                        val result = withContext(Dispatchers.IO) { app.readSessionFile(format, uri, report) }
                        app.refresh()
                        app.imported(result.getString("Session"), result.moments())
                        close()
                    } catch (e: Exception) {
                        previewText = null
                        issue = e.message ?: "导入失败，请重新预览"
                    } finally {
                        busy = false
                    }
                }
            }
        }
    }) {
        FormatPicker(format, busy) { format = it }
        GroupCard {
            if (file == null) {
                Setting(format.sample, Glyph.FileJson, subtitle = format.description, tone = Tone.BLUE,
                    trailing = { Tag("内置示例", Tone.BLUE) })
            } else Setting("预览内置示例", Glyph.FileJson, format.sample, tone = Tone.BLUE) { inspect(null) }
            DividerLine()
            val suffixes = if (format == SessionFormat.JSON) ".axcap 或 .json" else ".har"
            Setting(if (file == null) "选择 ${format.name} 文件" else "重新选择文件", Glyph.FileInput,
                subtitle = if (file != null) name else "$suffixes · ≤ ${format.limit}\u00a0MiB") {
                if (!busy) picker.launch(arrayOf("*/*"))
            }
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
                if (!sharing.optBoolean("IncludeQuery")) add("查询串")
                if (!sharing.optBoolean("IncludeBodies")) add("正文、DNS 和长连接消息")
                if (!sharing.optBoolean("IncludeComments")) add("备注和时间标记")
            }
            val masked = sharing.optBoolean("MaskedHeaders")
            if (missing.isNotEmpty() || masked) {
                val changes = buildList {
                    if (masked) add("遮盖常见敏感头")
                    if (missing.isNotEmpty()) add("省略${missing.joinToString("、")}")
                }
                Note("导出时已${changes.joinToString("，")}，导入后无法恢复原值。")
            }
        }
    }
    if (report.optInt("Partial") > 0) Note("有 ${report.optInt("Partial")} 条记录内容不完整。", true)
    Notice(if (sample) "仅导入内置示例。确认后会自动保存为本机只读会话。"
        else "确认后会自动保存为本机只读会话，不会发送请求或覆盖原会话。文件可能包含敏感信息。")
}

// Single reconstructed exchanges have no session metadata or file preview.
// Keep them separate from both session formats and their confirmation flow.
@Composable
private fun PlainHttpImport(app: CapApp, close: () -> Unit, back: () -> Unit) {
    var scheme by rememberSaveable { mutableIntStateOf(0) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) app.work {
            val out = withContext(Dispatchers.IO) {
                val data = checkNotNull(app.contentResolver.openInputStream(uri)).use {
                    it.readBytesLimited(1024 * 1024)
                }
                Bridge.invoke("import", "Path" to app.recordings.root,
                    "Action" to if (scheme == 0) "https" else "http",
                    "Data" to Base64.encodeToString(data, Base64.NO_WRAP))
            }
            app.refresh()
            app.imported(out.getString("Session"))
            app.selected = out.getString("ID")
            close()
        }
    }
    Sheet("导入单条 HTTP 报文", close, footer = {
        Footer("选择明文文件", "返回", back) { picker.launch(arrayOf("*/*")) }
    }) {
        Section("原始协议")
        Box(Modifier.gutter()) { Segments(listOf("HTTPS", "HTTP"), scheme) { scheme = it } }
        Note("选择一条已获授权的 HTTP 明文请求，可附上对应响应。HTTP/2、HTTP/3 需使用带 Host 的还原文本，有正文时请写明 Content-Length。文件最多 1 MiB。")
        Notice("选中文件后自动保存到本机，不发送请求。可在「历史 → 已导入」查看或删除。")
    }
}
