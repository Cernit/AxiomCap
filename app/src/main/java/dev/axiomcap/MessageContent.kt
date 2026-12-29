package dev.axiomcap

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp

@Composable
internal fun MessageContent(
    x: Json,
    m: Json,
    response: Boolean,
    hit: TextHit?,
    inspect: () -> Unit,
    decode: (ByteArray) -> Unit,
    local: Boolean = false,
    display: BodyDisplay,
    related: @Composable () -> Unit = {},
    bodyActions: @Composable () -> Unit = {},
    full: (BodyMode) -> Unit,
) {
    val target = (if (response) x.optJSONObject("Sent") else m)?.str("URL").orEmpty()
        .ifEmpty { x.str("Path") }.ifEmpty { x.optJSONObject("Request")?.str("URL").orEmpty() }
    if (response) {
        val status = m.optInt("Code")
        val color = if (status >= 400) Danger else Body
        HLine(Modifier.fillMaxWidth().gutter().padding(top = 15.dp, bottom = 4.dp), 7) {
            if (status > 0) StatusCode(status)
            Label((if (local) "本地 · " else "") + statusText(status).substringAfter(' ', ""),
                Modifier.weight(1f), 13, color, mono = true, lines = 2)
            if (x.hasTiming()) Label(x.optLong("Duration").durationLabel(), size = 13,
                color = if (x.optLong("Duration") >= 500) Active else Muted, mono = true)
        }
        val view = display.preview?.view
        val grpcStatus = view?.str("GRPCStatus").orEmpty().ifEmpty {
            if (m === x.optJSONObject("Response")) x.str("GRPCStatus") else ""
        }
        GrpcStatus(grpcStatus, view?.str("GRPCMessage").orEmpty())
        Payload(m, true, target, full, decode, display, bodyActions)
        related()
    } else {
        val query = remember(x, m) { x.queryPreview(m) }
        val count = query.count
        Gap(10)
        if (m.str("URL").isNotEmpty()) {
            Section(if (m === x.optJSONObject("Sent")) "发送地址" else "请求地址")
            SelectionContainer { Label(m.str("URL"), Modifier.gutter(), size = 14, mono = true) }
        }
        if (count > 0) {
            Section("查询参数", "$count 项") { Pill("检查参数", Glyph.Code, click = inspect) }
            query.fields.forEach { p ->
                val value = if (p.flag) "（无等号）" else p.value.preview(160).ifEmpty { "（空值）" }
                InfoRow(p.name.preview(64).ifEmpty { "（空名称）" }, value, true)
            }
            if (count > query.fields.size) InfoRow("查看更多参数", "$count 项", click = inspect)
        } else if (m.str("URL") != "") {
            InfoRow("参数检查器", "表单、Cookie 与 JSON", click = inspect)
        }
    }
    val hitHeader = hit?.field == "headers" ||
        x.optJSONArray("Findings")?.objects()?.any { it.str("location") == "response.headers" } == true
    MessageFields(if (response) "响应头" else "请求头", m.optJSONObject("Headers"), !response || hitHeader)
    m.optJSONObject("Trailers")?.let { MessageFields("尾部字段", it, true) }
    if (!response) Payload(m, false, target, full, decode, display, bodyActions)
    if (m.type().contains("json", true) && !m.lineJson() && m.str("Body").isNotEmpty() &&
        !m.type().startsWith("application/grpc", true) && !m.type().startsWith("application/connect+", true))
        Setting("检查 JSON 字段", Glyph.Braces, onClick = inspect)
    if (m.str("Body").isNotEmpty() || !response) {
        DividerLine()
        Setting("发送到编解码", Glyph.Binary) {
            decode(m.body().takeIf { it.isNotEmpty() } ?: x.str("Path").toByteArray())
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Payload(
    m: Json, response: Boolean, target: String, full: (BodyMode) -> Unit, decode: (ByteArray) -> Unit,
    display: BodyDisplay, actions: @Composable () -> Unit,
) {
    val data = display.raw
    val partial = m.optBoolean("Partial")
    val title = if (response) "响应正文" else "请求正文"
    val preview = display.preview
    val view = preview?.view
    val image = preview?.image
    val frames = view?.optJSONArray("Frames")
    val protobuf = m.protobuf() && !partial && view != null && view.str("Notice").isEmpty()
    val structured = frames != null || protobuf
    FlowRow(Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp), horizontalArrangement = Arrangement.End,
        itemVerticalAlignment = Alignment.CenterVertically) {
        Label(title, Modifier.padding(vertical = 14.dp), size = 16, bold = true)
        Spacer(Modifier.weight(1f))
        actions()
    }
    val total = m.optLong("Size")
    if (data.isEmpty()) {
        if (!partial) Note("正文为空  ·  0 B")
        else Note(if (total > 0) "${title}共 ${bytes(total)}，没有可预览的内容。" else "未取得完整的$title。", true)
        return
    }
    if (preview == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    val modes = remember(preview, structured) { preview.modes(structured) }
    var selected by remember(m) { mutableStateOf<BodyMode?>(null) }
    val mode = selected?.takeIf { it in modes } ?: modes.first()
    val showingArchive = mode == BodyMode.IMAGE && image?.archived == true
    val text = preview.displayText(data, mode)
    if (preview.imageIssue.isNotEmpty()) Note(preview.imageIssue, true)
    if (showingArchive) Note(archiveImageNotice)
    preview.view.str("Notice").takeIf { it.isNotEmpty() }?.let { Note(it, true) }
    if (!mode.wire && preview.decoded != null)
        Note("已解压 " + preview.view.str("Encoding") + " · 十六进制保留传输内容")
    val selection = remember(target, response) { ProtoSelection() }
    if (mode == BodyMode.MESSAGE) {
        if (frames != null) {
            if (partial) Note("正文不完整，仅显示已采集的 RPC 消息。", true)
            RpcMessages(frames.objects(), target, response, selection, decode)
        } else ProtoMessage(preview.decoded ?: data, target, response, selection)
    } else Column(Modifier.fillMaxWidth().gutter().clip(Soft).background(Base)) {
        HLine(Modifier.fillMaxWidth().padding(start = 14.dp, end = 3.dp).heightIn(min = 42.dp), 1) {
            val kind = when {
                mode.hex -> if (modes.size == 1) "十六进制" else "HEX"
                mode == BodyMode.IMAGE && image != null -> image.description
                m.lineJson() -> "NDJSON"
                m.type().contains("json", true) -> "JSON"
                else -> m.type().ifBlank { "文本" }
            }
            // The preview can be shorter than the body available for export.
            val size = when {
                showingArchive -> bytes(total)
                !partial -> bytes(data.size.toLong())
                total > data.size -> "预览 ${data.size} / $total B"
                else -> "不完整 · ${bytes(data.size.toLong())}"
            }
            Label("$kind · $size", Modifier.weight(1f), 12, if (partial && !showingArchive) Gold else Muted,
                mono = true, lines = if (partial) 3 else 2)
            TinyButton(Glyph.Binary, "发送正文到编解码", Muted, 40, 17) {
                decode(mode.bytes(data, preview.decoded))
            }
            if (mode != BodyMode.IMAGE)
                CopyTextButton(if (mode.hex && data.size > 4096) "复制十六进制预览" else "复制正文", text)
            TinyButton(Glyph.Maximize2, "全屏", Muted, 40, 17) { full(mode) }
        }
        DividerLine(false)
        when {
            mode == BodyMode.IMAGE && image != null -> ImagePreview(image, Modifier.height(260.dp)) { full(mode) }
            text != null -> BodyText(text, hex = mode.hex)
            else -> LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
    if (modes.size > 1) {
        Gap(10)
        BodyModes(modes, mode) { selected = it }
    }
    if (mode.hex && data.size > 4096) Note("预览和复制限前 4096 字节，全屏可查看和复制全部已采集字节。")
}
