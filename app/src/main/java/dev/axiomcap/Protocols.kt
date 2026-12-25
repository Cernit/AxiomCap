package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val opaqueProtocols = setOf("QUIC", "TLS", "DTLS")
private val dnsProtocols = setOf("DoH", "DoT", "DoQ", "mDNS", "LLMNR")

fun Json.encryptedConnection() = if (has("EncryptedConnection")) getBoolean("EncryptedConnection")
    else !http() && str("Protocol") in opaqueProtocols

fun Json.canSuggestCertificate() =
    encryptedConnection() && str("Application").isBlank() && when (str("Protocol")) {
        "TLS" -> str("ALPN").isEmpty() || str("ALPN").split(", ").any { it == "h2" || it == "http/1.1" }
        "QUIC" -> "h3" in str("ALPN").split(", ")
        else -> false
    }

// A request can match several layers, for example HTTP, HTTP/3, QUIC and DoH.
// Keep the broad HTTP filter compatible with sessions saved by older builds.
fun Json.protocolTags(): Set<String> = optJSONArray("ProtocolTags")?.strings() ?: buildSet {
    val proto = str("Protocol")
    if (http()) {
        add("HTTP")
        when (proto.substringAfter('/', "").substringBefore('.')) {
            "1" -> add("HTTP/1.x")
            "2" -> add("HTTP/2")
            "3" -> {
                add("HTTP/3")
                add("QUIC")
            }
        }
    } else {
        proto.substringBefore('/').takeIf { it.isNotBlank() }?.let { add(it) }
    }
    str("Application").takeIf { it.isNotBlank() }?.let { add(it) }
    if (any { it in dnsProtocols }) add("DNS")
}

fun Json.protocolHint(): String = when {
    str("Application") == "WebSocket" -> "WS"
    str("Application").isNotEmpty() -> str("Application")
    http() && str("Protocol").endsWith("/2") -> "H2"
    http() && str("Protocol").endsWith("/3") -> "H3"
    else -> ""
}

@Composable
fun ProtocolInfo(x: Json) {
    val transport = x.str("Transport")
    if (transport.isNotEmpty() && transport != x.str("Protocol")) InfoRow("传输层", transport, true)
    if (x.str("Application").isNotEmpty()) InfoRow("应用协议", x.str("Application"), true)
    if (x.str("ALPN").isNotEmpty())
        InfoRow(if (x.encryptedConnection()) "客户端 ALPN" else "协商 ALPN", x.str("ALPN"), true)
    if (x.str("UpstreamProtocol").isNotEmpty()) InfoRow("上游协议", x.str("UpstreamProtocol"), true)
    if (x.str("StreamID").isNotEmpty()) InfoRow("流 ID", x.str("StreamID"), true)
    if (x.str("GRPCStatus").isNotEmpty())
        GrpcStatus(x.str("GRPCStatus"))
    val dns = x.optJSONObject("DNS") ?: return
    InfoRow("DNS 查询", dns.str("Type") + "  " + dns.str("Name"), true)
    if (dns.str("Code").isNotEmpty()) InfoRow("DNS 结果", dns.str("Code"), true)
    val answers = dns.optJSONArray("Answers")
    if (answers != null)
        for (i in 0 until answers.length()) InfoRow("记录 ${i+1}", answers.getString(i), true)
    if (dns.optBoolean("Truncated")) Note("DNS 应答或预览不完整。", true)
}

@Composable
fun StreamMessages(
    x: Json, initialIndex: Int, decode: (ByteArray) -> Unit, openMessage: (Int, Json) -> Unit,
) {
    val messages = x.optJSONArray("Messages")?.objects().orEmpty()
    val count = x.optInt("MessageCount")
    var selected by remember(initialIndex) { mutableIntStateOf(initialIndex) }
    var all by remember(initialIndex) { mutableStateOf(initialIndex == 0) }
    val retained = initialIndex in (count - messages.size + 1)..count
    val anchor = remember { BringIntoViewRequester() }
    val targetHeight = with(LocalDensity.current) { 124.dp.toPx() }
    Section("消息", "共 $count 条") {
        if (retained && messages.size > 1) Link(if (all) "仅当前消息" else "全部消息", Active) {
            all = !all
            selected = initialIndex
        }
    }
    if (messages.isEmpty()) {
        Note("尚未收到完整消息。")
        return
    }
    if (count > messages.size) Note("仅保留最近 ${messages.size} 条消息，较早的消息已移出。")
    if (initialIndex > 0 && initialIndex <= count - messages.size)
        Note("匹配的消息已移出预览，可重新搜索当前消息。", true)
    LaunchedEffect(initialIndex, all) {
        if (all && retained) {
            withFrameNanos { }
            // Bring the beginning of the expanded payload into view with its header.
            anchor.bringIntoView(Rect(0f, 0f, 1f, targetHeight))
        }
    }
    messages.asReversed().forEachIndexed { i, m ->
        val index = count - i
        if (!all && retained && index != initialIndex) return@forEachIndexed
        val outgoing = m.optBoolean("Outgoing")
        val open = selected == index
        HLine(
            Modifier.fillMaxWidth()
                .then(if (index == initialIndex) Modifier.bringIntoViewRequester(anchor) else Modifier)
                .clickable { selected = if (open) -1 else index }
                .gutter().heightIn(min = 52.dp).padding(vertical = 6.dp)
        ) {
            Label(if (outgoing) "发送" else "接收", size = 13, color = if (outgoing) Blue else Green)
            Column(Modifier.weight(1f)) {
                Label("#$index  " + m.str("Kind"), mono = true)
                Label(stamp(m.optLong("At"), "HH:mm:ss.SSS"), size = 12, color = Muted, mono = true)
            }
            Label(bytes(m.optLong("Size")), size = 13, color = Muted, mono = true)
            IconLine(if (open) Glyph.ChevronUp else Glyph.ChevronDown, Muted, 16)
        }
        if (open) {
            if (m.str("Topic").isNotEmpty()) InfoRow("主题", m.str("Topic"), true)
            if (m.str("CloseInfo").isNotEmpty()) InfoRow("关闭状态", m.str("CloseInfo"), true)
            if (m.optBoolean("Partial")) Note("消息预览已截断。", true)
            if (m.str("Encoding").isNotEmpty()) Note("保留压缩数据 · " + m.str("Encoding"))
            if (m.str("Body").isNotEmpty()) {
                val raw = remember(m) { m.body() }
                val hex = remember(raw) { raw.text() == null || m.str("Encoding").isNotEmpty() }
                HLine(Modifier.gutter()) {
                    Link("发送消息到编解码", Active, Glyph.Code) { decode(raw) }
                    Spacer(Modifier.weight(1f))
                    TinyButton(Glyph.Maximize2, "全屏查看消息") { openMessage(index, m) }
                }
                val text by produceState("正在处理…", raw) {
                    value = withContext(Dispatchers.Default) { renderBody(raw, if (hex) 2 else 0) }
                }
                BodyText(text, hex = hex)
            } else Note(if (m.optLong("Size") == 0L) "空消息" else "仅记录控制包类型和长度。")
        }
        DividerLine()
    }
}

private val grpcCodes = listOf(
    "OK · 成功", "CANCELLED · 已取消", "UNKNOWN · 未知错误",
    "INVALID_ARGUMENT · 参数无效", "DEADLINE_EXCEEDED · 超时", "NOT_FOUND · 未找到",
    "ALREADY_EXISTS · 已存在", "PERMISSION_DENIED · 权限不足", "RESOURCE_EXHAUSTED · 资源耗尽",
    "FAILED_PRECONDITION · 前提条件不满足", "ABORTED · 已中止", "OUT_OF_RANGE · 超出范围",
    "UNIMPLEMENTED · 未实现", "INTERNAL · 内部错误", "UNAVAILABLE · 服务不可用",
    "DATA_LOSS · 数据丢失", "UNAUTHENTICATED · 未通过身份验证",
)

@Composable
internal fun GrpcStatus(code: String, message: String = "") {
    val description = code.toIntOrNull()?.let(grpcCodes::getOrNull)
    if (code.isNotEmpty()) InfoRow("gRPC 状态", listOfNotNull(code, description).joinToString(" "),
        mono = true, color = if (code == "0") Green else Danger)
    if (message.isNotEmpty()) InfoRow("gRPC 消息", message, true)
}

@Composable
internal fun RpcMessages(
    frames: List<Json>, target: String, response: Boolean, selection: ProtoSelection, decode: (ByteArray) -> Unit,
) {
    Section("RPC 消息", "已解析 ${frames.size} 条")
    frames.forEachIndexed { index, frame ->
        val open = selection.frame == index
        val encoding = frame.str("Encoding")
        HLine(
            Modifier.fillMaxWidth().clickable { selection.frame = if (open) -1 else index }
                .gutter().heightIn(min = 44.dp).padding(vertical = 6.dp)
        ) {
            Label("${index + 1} · " + frame.str("Kind"), Modifier.weight(1f))
            if (encoding.isNotEmpty()) Label(encoding.take(18), size = 12, color = Muted)
            Label(bytes(frame.optLong("Size")), size = 13, color = Muted, mono = true)
            IconLine(if (open) Glyph.ChevronUp else Glyph.ChevronDown, Muted, 16)
        }
        if (open) key(frame) {
            if (frame.optBoolean("Partial")) Note("消息预览不完整或暂不支持该压缩编码。", true)
            if (frame.str("Kind") == "尾部字段") {
                val headers = frame.optJSONObject("Trailers")
                if (headers == null) Note("可在原始字节中查看尾部字段。")
                else MessageFields("gRPC-Web 尾部字段", headers, true)
            } else if (!frame.isNull("Body")) {
                val data = remember(frame) { frame.body() }
                if (frame.optBoolean("Protobuf")) ProtoMessage(data, target, response, selection, frame = true)
                else ProtoRaw(data)
                if (data.isNotEmpty()) Box(Modifier.gutter()) {
                    Link("发送消息到编解码", Active, Glyph.Code) { decode(data) }
                }
            }
        }
        DividerLine()
    }
}
