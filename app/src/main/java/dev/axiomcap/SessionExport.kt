package dev.axiomcap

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

// A native preview may still be running when the user changes a switch.
// Serialize the work so successive previews cannot pile up large copies.
private val exportDispatcher = Dispatchers.IO.limitedParallelism(1)

internal fun sessionBytes(format: SessionFormat, args: Json): ByteArray {
    val bytes = Bridge.bytes("export" + format.name, "Session" to args.str("Session"),
        "Path" to args.str("Path"), format.name to args.getJSONObject(format.name))
    // Only errors are parsed on the Android heap. A successful response is
    // the exact byte sequence confirmed by the preview digest.
    if (String(bytes, 0, minOf(9, bytes.size)) == "{\"Error\":") error(Json(String(bytes)).str("Error"))
    check(bytes.isNotEmpty()) { "无法生成 ${format.name} 文件" }
    return bytes
}

@Composable
internal fun ExportSheet(
    app: CapApp, id: String, selectedIds: List<String>? = null,
    startHar: Boolean = true, close: () -> Unit,
) {
    var format by rememberSaveable(id) { mutableStateOf(if (startHar) SessionFormat.HAR else SessionFormat.JSON) }
    val har = format == SessionFormat.HAR
    val saved = app.saved.find { it.session == id }
    val path = app.exportRoot(id, selectedIds != null)
    val partialSession = selectedIds != null && selectedIds.size < (saved?.count ?: 0)
    // Reconfirm sensitive fields when changing formats. The body switch in
    // the native format also exposes DNS, stream messages and other versions.
    var mask by rememberSaveable(format) { mutableStateOf(true) }
    var query by rememberSaveable(format) { mutableStateOf(false) }
    var bodies by rememberSaveable(format) { mutableStateOf(false) }
    var comments by rememberSaveable(format) { mutableStateOf(false) }
    var actual by rememberSaveable { mutableStateOf(false) }
    var jsonSuffix by rememberSaveable(id) { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var pending by rememberSaveable(id) { mutableStateOf<String?>(null) }
    val busy = pending != null
    val options = remember(format, selectedIds, partialSession, mask, query, bodies, comments, actual) {
        json("IDs" to selectedIds?.let { JSONArray(it) }, "IncludeSensitive" to !mask, "IncludeQuery" to query,
            "IncludeBodies" to bodies, "IncludeComments" to comments, "Actual" to (har && actual),
            "OmitMoments" to partialSession)
    }
    var issue by remember(id, path, options, retry) { mutableStateOf("") }
    var report by remember(id, path, options, retry) { mutableStateOf<Json?>(null) }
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
                    val args = Json(snapshot)
                    if (!har && args.str("Path").isNotEmpty()) {
                        // A stored session can be larger than the Android heap. The engine
                        // verifies the preview and streams directly to the selected file.
                        checkNotNull(app.contentResolver.openFileDescriptor(uri, "wt")) { "无法打开保存位置" }.use {
                            Bridge.invoke("exportJSON", "Session" to args.str("Session"), "Path" to args.str("Path"),
                                "JSON" to args.getJSONObject("JSON"), "FD" to it.detachFd())
                        }
                    } else {
                        val data = sessionBytes(format, args)
                        checkNotNull(app.contentResolver.openOutputStream(uri, "wt")) { "无法打开保存位置" }.use {
                            it.write(data)
                        }
                    }
                }
                app.message = if (har) "已导出 HAR 文件" else "已导出 AxiomCap JSON 会话"
                close()
            } catch (e: Exception) {
                issue = e.message ?: "导出失败，请重新预览"
                report = null
            } finally {
                pending = null
            }
        }
    }
    val r = report
    Sheet(if (selectedIds != null) "导出记录" else "导出会话", close, previewHeight = 695.dp, footer = {
        if (issue.isNotEmpty()) Note(issue, true)
        Footer(if (busy) "正在导出…" else "选择保存位置", "取消", close, r != null && !busy) {
            val snapshot = options.copy().put("Digest", r?.str("Digest") ?: return@Footer)
            pending = json("Session" to id, "Path" to path, format.name to snapshot).toString()
            export.launch("AxiomCap-${id.take(8)}.$suffix")
        }
    }) {
        LaunchedEffect(id, path, options, retry) {
            try {
                report = withContext(exportDispatcher) {
                    Bridge.invoke("preview" + format.name, "Session" to id, "Path" to path, format.name to options)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                issue = e.message ?: "无法预览 ${format.name}"
            }
        }
        FormatPicker(format, busy) { format = it }
        val source = when {
            selectedIds != null && har -> "已选记录 · ${selectedIds.size} 条"
            selectedIds != null -> "已选记录"
            path.isNotEmpty() -> "本机会话"
            else -> "当前会话"
        }
        Section(source) { Link("重新预览", Active) { if (!busy) retry++ } }
        if (r == null) {
            if (issue.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
        } else if (har) {
            Note("${r.optInt("Count")} 条 HTTP 记录 · 跳过 ${r.optInt("Skipped")} 条 · ${bytes(r.optLong("Bytes"))}")
        } else HLine(Modifier.gutter().fillMaxWidth()) {
            Label("${r.optInt("Count")} 条记录", Modifier.weight(1f), 14, Body)
            Label(bytes(r.optLong("Bytes")), size = 14, color = Muted)
        }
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
        Section(if (har) "遮盖敏感头部" else "遮盖敏感头部和尾部字段") {
            Toggle(mask, if (har) "遮盖 HAR 敏感头" else "遮盖敏感头", !busy) { mask = it }
        }
        if (!mask) Note("文件将包含原始认证信息和 Cookie。", true)
        Section("包含查询串") { Toggle(query, "包含查询串", !busy) { query = it } }
        Section(if (har) "包含正文" else "包含正文、DNS 和长连接消息") {
            Toggle(bodies, "包含正文", !busy) { bodies = it }
        }
        val echoed = r?.optInt("Echoed") ?: 0
        if (echoed > 0)
            Note("有 $echoed 条记录的正文包含已遮盖的头部原值。分享前可关闭「包含正文」。", true)
        val marks = r?.optInt("Marks") ?: 0
        val annotations = (r?.optInt("Comments") ?: 0) + marks
        if (har || annotations > 0 || comments) {
            Section(if (marks > 0) "包含备注和时间标记" else "包含备注",
                if (!har && annotations > 0) "$annotations 条" else "") {
                Toggle(comments, "包含备注", !busy) { comments = it }
            }
        }
        if (r != null && r.optInt("Partial") > 0)
            Note(if (har) "原记录中有 ${r.optInt("Partial")} 条内容不完整。"
                else "${r.optInt("Partial")} 条记录存在省略或未抓取的内容。", true)
        if (bodies && r != null && r.optInt("OmittedBodies") > 0)
            Note("有 ${r.optInt("OmittedBodies")} 份正文无法导出，可能是二进制请求、缺少数据或无法解压。", true)
        val preview = r?.optJSONArray("Preview")?.strings().orEmpty()
        if (preview.isNotEmpty()) {
            var all by remember(format, mask) { mutableStateOf(false) }
            Section(if (mask) "脱敏预览" else "原值预览") {
                if (preview.size > 2) Link(if (all) "收起" else "展开样本") { all = !all }
            }
            Label(preview.take(if (all) 30 else 2).joinToString("\n"),
                Modifier.fillMaxWidth().background(Base).gutter().padding(vertical = 10.dp), color = Body, mono = true)
        }
        if (har) Note("HAR 1.2 仅导出 HTTP 交换，不含尾部字段、长连接消息或二进制请求正文。每份最多 16 MiB。")
        Note(if (har) "请检查路径和自定义头。启用的查询串、正文和备注按原文写入，头部遮盖不适用于这些内容。"
            else "请检查路径、自定义头和插件记录。启用的查询串、正文、消息和备注按原文导出。", true)
    }
}
