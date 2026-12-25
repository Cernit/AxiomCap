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
    full: (Int) -> Unit,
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
    m: Json, response: Boolean, target: String, full: (Int) -> Unit, decode: (ByteArray) -> Unit,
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
    var selected by remember(m) { mutableIntStateOf(-1) }
    val tab = when {
        selected >= 0 -> selected
        !structured && preview != null && image == null && preview.formatted == null && !m.encoded() && !m.protobuf() -> 2
        else -> 0
    }
    val showingArchive = tab == 0 && image?.archived == true
    val text = preview.displayText(data, tab)
    FlowRow(Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp), horizontalArrangement = Arrangement.End,
        itemVerticalAlignment = Alignment.CenterVertically) {
        Label(title, Modifier.padding(vertical = 14.dp), size = 16, bold = true)
        Spacer(Modifier.weight(1f))
        if (data.isNotEmpty() && structured) {
            Link(if (tab == 0) "查看字节" else "查看消息", Muted, Glyph.Binary) { selected = if (tab == 0) 2 else 0 }
        } else if (data.isNotEmpty() && image == null) {
            Link(if (tab == 0) "查看原始" else "格式化", Muted, Glyph.Code) { selected = if (tab == 0) 1 else 0 }
        }
        actions()
    }
    val total = m.optLong("Size")
    if (data.isEmpty()) {
        if (!partial) Note("正文为空  ·  0 B")
        else Note(if (total > 0) "${title}共 ${bytes(total)}，没有可预览的内容。" else "未取得完整的$title。", true)
        return
    }
    if (image != null) {
        Box(Modifier.gutter()) { Segments(listOf("图片", "原始", "十六进制"), tab, 40) { selected = it } }
        Gap(10)
    }
    preview?.imageIssue?.takeIf { it.isNotEmpty() }?.let { Note(it, true) }
    if (showingArchive) Note(archiveImageNotice)
    if (view != null) {
        if (view.str("Notice").isNotEmpty()) Note(view.str("Notice"), true)
        if (!view.isNull("Body") && tab == 0)
            Note("已解压 " + view.str("Encoding") + " · 原始和十六进制保留传输内容")
        if (structured) {
            val selection = remember(target, response) { ProtoSelection() }
            if (tab == 0) {
                if (frames != null) {
                    if (partial) Note("正文不完整，仅显示已采集的 RPC 消息。", true)
                    RpcMessages(frames.objects(), target, response, selection, decode)
                } else ProtoMessage(preview.decoded ?: data, target, response, selection)
                return
            }
        }
    }
    Column(Modifier.fillMaxWidth().gutter().clip(Soft).background(Base)) {
        HLine(Modifier.fillMaxWidth().padding(start = 14.dp, end = 3.dp).heightIn(min = 42.dp), 1) {
            val kind = when {
                tab == 2 -> "HEX"
                tab == 0 && image != null -> image.description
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
            TinyButton(Glyph.Binary, "发送正文到编解码", Muted, 40, 17, enabled = view != null) {
                decode(if (tab == 0) preview?.decoded ?: data else data)
            }
            if (tab != 0 || image == null)
                CopyTextButton(if (tab == 2 && data.size > 4096) "复制十六进制预览" else "复制正文", text)
            TinyButton(Glyph.Maximize2, "全屏", Muted, 40, 17) { full(tab) }
        }
        DividerLine(false)
        when {
            tab == 0 && image != null -> ImagePreview(image, Modifier.height(260.dp)) { full(0) }
            text != null -> BodyText(text, hex = tab == 2)
            else -> LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
    if (tab != 0 && image == null) {
        Gap(10)
        Box(Modifier.gutter()) { Segments(listOf(if (structured) "消息" else "格式化", "原始", "十六进制"), tab, 40) { selected = it } }
    }
    if (tab == 2 && data.size > 4096) Note("预览和复制限前 4096 字节，全屏可查看和复制全部已采集字节。")
}
