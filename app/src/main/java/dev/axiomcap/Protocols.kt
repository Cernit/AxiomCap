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
    if (transport.isNotEmpty() && transport != x.str("Protocol")) InfoRow(uiText(R.string.transport), transport, true)
    if (x.str("Application").isNotEmpty()) InfoRow(uiText(R.string.application_protocol), x.str("Application"), true)
    if (x.str("ALPN").isNotEmpty())
        InfoRow(if (x.encryptedConnection()) uiText(R.string.client_alpn) else uiText(R.string.negotiated_alpn), x.str("ALPN"), true)
    if (x.str("UpstreamProtocol").isNotEmpty()) InfoRow(uiText(R.string.upstream_protocol), x.str("UpstreamProtocol"), true)
    if (x.str("StreamID").isNotEmpty()) InfoRow(uiText(R.string.stream_id), x.str("StreamID"), true)
    if (x.str("GRPCStatus").isNotEmpty())
        GrpcStatus(x.str("GRPCStatus"))
    val dns = x.optJSONObject("DNS") ?: return
    InfoRow(uiText(R.string.dns_query), dns.str("Type") + "  " + dns.str("Name"), true)
    if (dns.str("Code").isNotEmpty()) InfoRow(uiText(R.string.dns_results), dns.str("Code"), true)
    val answers = dns.optJSONArray("Answers")
    if (answers != null)
        for (i in 0 until answers.length()) InfoRow(uiText(R.string.record, i+1), answers.getString(i), true)
    if (dns.optBoolean("Truncated")) Note(uiText(R.string.incomplete_dns_response_or_preview), true)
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
    Section(uiText(R.string.historysearch_messages), uiText(R.string.total, count)) {
        if (retained && messages.size > 1) Link(if (all) uiText(R.string.current_message_only) else uiText(R.string.all_messages), Active) {
            all = !all
            selected = initialIndex
        }
    }
    if (messages.isEmpty()) {
        Note(uiText(R.string.no_complete_messages_yet))
        return
    }
    if (count > messages.size) Note(uiText(R.string.only_the_latest_messages_are_kept, messages.size))
    if (initialIndex > 0 && initialIndex <= count - messages.size)
        Note(uiText(R.string.match_no_longer_in_preview_search), true)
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
            Label(if (outgoing) uiText(R.string.send) else uiText(R.string.receive), size = 13, color = if (outgoing) Blue else Green)
            Column(Modifier.weight(1f)) {
                Label("#$index  " + m.str("Kind").recordLabel(), mono = true)
                Label(stamp(m.optLong("At"), "HH:mm:ss.SSS"), size = 12, color = Muted, mono = true)
            }
            Label(bytes(m.optLong("Size")), size = 13, color = Muted, mono = true)
            IconLine(if (open) Glyph.ChevronUp else Glyph.ChevronDown, Muted, 16)
        }
        if (open) {
            if (m.str("Topic").isNotEmpty()) InfoRow(uiText(R.string.theme), m.str("Topic"), true)
            if (m.str("CloseInfo").isNotEmpty()) InfoRow(uiText(R.string.close_status), m.str("CloseInfo"), true)
            if (m.optBoolean("Partial")) Note(uiText(R.string.message_preview_truncated), true)
            if (m.str("Encoding").isNotEmpty()) Note(uiText(R.string.compressed_data_retained) + m.str("Encoding"))
            if (m.str("Body").isNotEmpty()) {
                val raw = remember(m) { m.body() }
                val hex = remember(raw) { raw.text() == null || m.str("Encoding").isNotEmpty() }
                HLine(Modifier.gutter()) {
                    Link(uiText(R.string.send_message_to_codec), Active, Glyph.Code) { decode(raw) }
                    Spacer(Modifier.weight(1f))
                    TinyButton(Glyph.Maximize2, uiText(R.string.view_full_screen_message)) { openMessage(index, m) }
                }
                val text by produceState(uiText(R.string.processing), raw) {
                    value = withContext(Dispatchers.Default) { renderBody(raw, if (hex) 2 else 0) }
                }
                BodyText(text, hex = hex)
            } else Note(if (m.optLong("Size") == 0L) uiText(R.string.empty_message) else uiText(R.string.only_control_packet_type_and_length))
        }
        DividerLine()
    }
}

private val grpcCodes get() = listOf(
    uiText(R.string.ok_success), uiText(R.string.cancelled_canceled), uiText(R.string.unknown_unknown_error),
    uiText(R.string.invalid_argument_invalid_argument), uiText(R.string.deadline_exceeded_timed_out), uiText(R.string.not_found_not_found),
    uiText(R.string.already_exists_already_exists), uiText(R.string.permission_denied_permission_denied), uiText(R.string.resource_exhausted_resources_exhausted),
    uiText(R.string.failed_precondition_unmet_precondition), uiText(R.string.aborted_aborted), uiText(R.string.out_of_range_out_of_range),
    uiText(R.string.unimplemented_unimplemented), uiText(R.string.internal_internal_error), uiText(R.string.unavailable_service_unavailable),
    uiText(R.string.data_loss_data_loss), uiText(R.string.unauthenticated_authentication_failed),
)

@Composable
internal fun GrpcStatus(code: String, message: String = "") {
    val description = code.toIntOrNull()?.let(grpcCodes::getOrNull)
    if (code.isNotEmpty()) InfoRow(uiText(R.string.grpc_status), listOfNotNull(code, description).joinToString(" "),
        mono = true, color = if (code == "0") Green else Danger)
    if (message.isNotEmpty()) InfoRow(uiText(R.string.grpc_message), message, true)
}

@Composable
internal fun RpcMessages(
    frames: List<Json>, target: String, response: Boolean, selection: ProtoSelection, decode: (ByteArray) -> Unit,
) {
    Section(uiText(R.string.rpc_messages), uiText(R.string.parsed, frames.size))
    frames.forEachIndexed { index, frame ->
        val open = selection.frame == index
        val encoding = frame.str("Encoding")
        HLine(
            Modifier.fillMaxWidth().clickable { selection.frame = if (open) -1 else index }
                .gutter().heightIn(min = 44.dp).padding(vertical = 6.dp)
        ) {
            Label("${index + 1} · " + frame.str("Kind").recordLabel(), Modifier.weight(1f))
            if (encoding.isNotEmpty()) Label(encoding.take(18), size = 12, color = Muted)
            Label(bytes(frame.optLong("Size")), size = 13, color = Muted, mono = true)
            IconLine(if (open) Glyph.ChevronUp else Glyph.ChevronDown, Muted, 16)
        }
        if (open) key(frame) {
            if (frame.optBoolean("Partial")) Note(uiText(R.string.message_preview_incomplete_or_compression_unsupported), true)
            if (frame.str("Kind") == "尾部字段") {
                val headers = frame.optJSONObject("Trailers")
                if (headers == null) Note(uiText(R.string.view_trailers_in_raw_bytes))
                else MessageFields(uiText(R.string.grpc_web_trailers), headers, true)
            } else if (!frame.isNull("Body")) {
                val data = remember(frame) { frame.body() }
                if (frame.optBoolean("Protobuf")) ProtoMessage(data, target, response, selection, frame = true)
                else ProtoRaw(data)
                if (data.isNotEmpty()) Box(Modifier.gutter()) {
                    Link(uiText(R.string.send_message_to_codec), Active, Glyph.Code) { decode(data) }
                }
            }
        }
        DividerLine()
    }
}
