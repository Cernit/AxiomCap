package dev.axiomcap

import android.net.Uri
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONArray

internal const val HAR_SOURCE = "离线 HAR"

internal fun CapApp.readHar(uri: Uri?, preview: Json? = null): Json {
    val options = preview?.let { json("Digest" to it.str("Digest"), "Evictions" to it.optInt("Evictions")) }
    val input = if (uri == null) {
        val sample = assets.open("samples/shop.har").use { it.readBytes() }
        "Data" to Base64.encodeToString(sample, Base64.NO_WRAP)
    } else {
        val file = checkNotNull(contentResolver.openFileDescriptor(uri, "r")) { "无法打开 HAR 文件" }
        "FD" to file.detachFd()
    }
    return Bridge.invoke(if (preview == null) "inspectHAR" else "importHAR", "HAR" to options, input)
}

@Composable
internal fun HarImportSheet(app: CapApp, close: () -> Unit, switchToHttp: () -> Unit) {
    var previewText by rememberSaveable { mutableStateOf<String?>(null) }
    val report = remember(previewText) { previewText?.let(::Json) }
    var file by rememberSaveable { mutableStateOf<Uri?>(null) }
    var busy by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    fun inspect(uri: Uri?) {
        if (busy) return
        previewText = null
        file = uri
        issue = ""
        busy = true
        scope.launch {
            try {
                previewText = withContext(Dispatchers.IO) { app.readHar(uri).toString() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                issue = e.message ?: "无法读取 HAR"
            } finally {
                busy = false
            }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) inspect(uri)
    }
    fun pick() {
        if (!busy) picker.launch(arrayOf("*/*"))
    }
    // Previewing the bundled sample is local and side-effect free. The commit
    // still rechecks both the file digest and potential memory evictions.
    LaunchedEffect(Unit) { if (report == null && file == null) inspect(null) }
    Sheet("导入记录", close, previewHeight = 600.dp, footer = {
        if (issue.isNotEmpty()) Note(issue, true)
        val preview = report
        if (preview == null) {
            Footer(if (busy) "正在预览…" else "选择 HAR 文件", "取消", close, !busy, ::pick)
        } else {
            Footer(if (busy) "正在导入…" else "导入 ${preview.optInt("Count")} 条记录", enabled = !busy) {
                val uri = file
                busy = true
                issue = ""
                app.work {
                    try {
                        val result = withContext(Dispatchers.IO) { app.readHar(uri, preview) }
                        app.refresh()
                        app.imported(result.getString("Session"))
                        close()
                    } catch (e: Exception) {
                        previewText = null
                        issue = e.message ?: "导入失败，请重新选择"
                    } finally {
                        busy = false
                    }
                }
            }
        }
    }) {
        Gap(10)
        Box(Modifier.gutter()) {
            Segments(listOf("HAR 1.2", "HTTP 明文"), 0) { if (!busy && it == 1) switchToHttp() }
        }
        Gap(14)
        GroupCard {
            if (file == null) {
                Setting("shop.har", Glyph.FileJson, subtitle = "商城 · 库存与重试", tone = Tone.BLUE,
                    trailing = { Tag("内置示例", Tone.BLUE) })
            } else Setting("预览内置示例", Glyph.FileJson, "shop.har", tone = Tone.BLUE) { inspect(null) }
            DividerLine()
            Setting(if (file == null) "选择 HAR 文件" else "重新选择文件", Glyph.FileInput,
                if (file == null) "最多 16 MiB" else "本地文件") { pick() }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        report?.let { r ->
            Section("导入预览", bytes(r.optLong("Bytes")))
            InfoRow("HTTP 记录", "${r.optInt("Count")} 条")
            InfoRow("主机", "${r.optInt("Hosts")} 个")
            HLine(Modifier.fillMaxWidth().gutter().heightIn(min = 48.dp)) {
                Label("异常记录", Modifier.weight(1f), 15, Body)
                val failures = r.optInt("Failures")
                Tag(failures.toString(), if (failures > 0) Tone.RED else Tone.NEUTRAL, code = true)
            }
            if (r.optInt("Partial") > 0) InfoRow("内容不完整", "${r.optInt("Partial")} 条")
            if (r.optInt("Skipped") > 0) Note("已跳过 ${r.optInt("Skipped")} 条地址、起始时间或字段不支持的记录。", true)
            if (r.optInt("Evictions") > 0)
                Note("导入将从内存移出 ${r.optInt("Evictions")} 条较早的记录。未保存的内容会丢失。", true)
            Notice(if (file == null) "本次仅导入内置示例。导入的会话为只读，保存后才能长期保留。"
                else "只在本机分析，不发送请求。每侧正文保留前 64 KiB，文件中的头、正文和备注可能含敏感数据。保存后才能长期保留。")
        }
    }
}

// The native writer returns complete HAR bytes directly to avoid parsing and
// duplicating a large document on the Android heap.
internal fun harBytes(args: Json): ByteArray {
    val bytes = Bridge.bytes("exportHAR", "Session" to args.str("Session"),
        "Path" to args.str("Path"), "HAR" to args.getJSONObject("HAR"))
    if (!String(bytes, 0, minOf(12, bytes.size)).startsWith("{\"log\":")) {
        error(Json(String(bytes)).str("Error").ifEmpty { "无法生成 HAR 文件" })
    }
    return bytes
}

@Composable
internal fun HarExportSheet(
    app: CapApp, id: String, close: () -> Unit,
    selectedIds: List<String>? = null, switchToJSON: (() -> Unit)? = null,
) {
    val filtered = selectedIds != null || switchToJSON == null
    val ids = if (filtered) rememberSaveable(id) {
        (selectedIds ?: app.filteredRows.map { it.str("ID") }).toTypedArray()
    } else null
    val path = if (filtered) "" else app.saved.find { it.session == id }?.file?.path.orEmpty()
    var mask by rememberSaveable { mutableStateOf(true) }
    var query by rememberSaveable { mutableStateOf(false) }
    var bodies by rememberSaveable { mutableStateOf(false) }
    var comments by rememberSaveable { mutableStateOf(false) }
    var actual by rememberSaveable { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    val busy = pending != null
    val options = remember(ids, mask, query, bodies, comments, actual) {
        json("IDs" to ids?.let { JSONArray(it.toList()) }, "IncludeSensitive" to !mask,
            "IncludeQuery" to query, "IncludeBodies" to bodies, "IncludeComments" to comments, "Actual" to actual)
    }
    var issue by remember(id, path, options, retry) { mutableStateOf("") }
    var report by remember(id, path, options, retry) { mutableStateOf<Json?>(null) }
    // A generic JSON MIME type makes DocumentsUI append .json after .har.
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/har+json")) { uri ->
        val snapshot = pending
        if (uri == null || snapshot == null) pending = null
        else app.work {
            try {
                withContext(Dispatchers.IO) {
                    val data = harBytes(Json(snapshot))
                    checkNotNull(app.contentResolver.openOutputStream(uri, "wt")) { "无法打开保存位置" }.use {
                        it.write(data)
                    }
                }
                app.message = "已导出 HAR 文件"
                close()
            } catch (e: Exception) {
                issue = e.message ?: "导出失败，请重新预览"
                report = null
            } finally {
                pending = null
            }
        }
    }
    val preview = report
    val problem = issue
    Sheet(if (filtered) "导出记录" else "导出会话", close, previewHeight = 695.dp, footer = {
        if (problem.isNotEmpty()) Note(problem, true)
        Footer(if (busy) "正在导出…" else "选择保存位置", "取消", close, preview != null && !busy) {
            val snapshot = options.copy().put("Digest", preview?.str("Digest") ?: return@Footer)
            pending = json("Session" to id, "Path" to path, "HAR" to snapshot).toString()
            export.launch("AxiomCap-${id.take(8)}.har")
        }
    }) {
        // Start after the modal content has entered composition. Both the
        // button and the summary must observe the same completed preview.
        LaunchedEffect(id, path, options, retry) {
            try {
                report = withContext(Dispatchers.IO) {
                    Bridge.invoke("previewHAR", "Session" to id, "Path" to path, "HAR" to options)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                issue = e.message ?: "无法预览 HAR"
            }
        }
        if (switchToJSON != null) {
            Gap(10)
            Box(Modifier.gutter()) {
                Segments(listOf("HAR 1.2", "JSON"), 0) { if (!busy && it == 1) switchToJSON() }
            }
        }
        val source = when {
            selectedIds != null -> "已选记录 · ${ids?.size} 条"
            filtered -> "当前列表 · ${ids?.size} 条"
            path.isNotEmpty() -> "上次保存的版本"
            else -> "内存会话"
        }
        Section(source) { Link("重新预览", Active) { if (!busy) retry++ } }
        val r = preview
        if (r != null) {
            Note("${r.optInt("Count")} 条 HTTP 记录 · 跳过 ${r.optInt("Skipped")} 条 · ${bytes(r.optLong("Bytes"))}")
        } else if (problem.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
        Gap(6)
        Box(Modifier.gutter()) {
            Segments(listOf("原始请求与上游", "实际发送与交付"), if (actual) 1 else 0, 40) {
                if (!busy) actual = it == 1
            }
        }
        Section("遮盖敏感头部") { Toggle(mask, "遮盖 HAR 敏感头", !busy) { mask = it } }
        if (!mask) Note("文件将包含原始认证信息和 Cookie。", true)
        r?.optJSONArray("Preview")?.strings()?.take(2)?.takeIf { it.isNotEmpty() }?.let {
            Label(it.joinToString("\n"), Modifier.fillMaxWidth().background(Base).gutter().padding(vertical = 10.dp),
                color = Body, mono = true, lines = 4)
        }
        Section("包含查询串") { Toggle(query, "包含查询串", !busy) { query = it } }
        Section("包含正文") { Toggle(bodies, "包含正文", !busy) { bodies = it } }
        val echoed = r?.optInt("Echoed") ?: 0
        if (echoed > 0)
            Note("有 $echoed 条记录的正文包含已遮盖的头部原值。分享前可关闭「包含正文」。", true)
        Section("包含备注") { Toggle(comments, "包含备注", !busy) { comments = it } }
        if (r != null && r.optInt("Partial") > 0)
            Note("原记录中有 ${r.optInt("Partial")} 条内容不完整。", true)
        if (bodies && r != null && r.optInt("OmittedBodies") > 0)
            Note("有 ${r.optInt("OmittedBodies")} 份正文无法导出，可能是二进制请求、缺少数据或无法解压。", true)
        Note("HAR 1.2 仅导出 HTTP 交换，不含尾部字段、长连接消息或二进制请求正文。每份最多 16 MiB。")
        Note("请检查路径和自定义头。启用的查询串、正文和备注按原文写入，头部遮盖不适用于这些内容。", true)
    }
}
