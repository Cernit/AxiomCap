package dev.axiomcap

import android.util.Base64
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun PacketDetail(app: CapApp, session: String, flow: Int, position: Long, back: () -> Unit) {
    // Keep only navigation, ranges and framing options in the saved state.
    // Payloads are read again from the private recording after recreation.
    val pages = rememberSaveableStateHolder()
    var decoder by remember { mutableStateOf<ByteArray?>(null) }
    var frames by rememberSaveable { mutableStateOf(false) }
    val result = rememberRecording(session, flow, position) {
        app.recordings.read("packetDetail", session, "ID" to flow.toString(), "Rev" to position)
    }
    val packet = result.value?.getJSONArray("Items")?.getJSONObject(0)
    val connection = result.value?.getJSONObject("Flow")
    when {
        decoder != null -> DecoderPage(decoder) { decoder = null }
        packet == null || connection == null -> Page(uiText(R.string.raw_packets), back) {
            if (result.error.isEmpty()) Note(uiText(R.string.reading)) else RecordingError(result, back)
        }
        frames -> pages.SaveableStateProvider("frames") {
            TCPFrames(app, "flow-$flow-$position", packet.optBoolean("Up"), null, { decoder = it }, { frames = false }) { rule ->
                app.recordings.read("packetFrames", session, "ID" to flow.toString(), "Rev" to position, "Read" to rule)
            }
        }
        else -> pages.SaveableStateProvider("packet") {
            val raw = remember(packet) { Base64.decode(packet.str("Raw"), Base64.DEFAULT) }
            val body = remember(packet) { raw.copyOfRange(packet.getInt("Start"), packet.getInt("End")) }
            var whole by rememberSaveable { mutableStateOf(body.isEmpty()) }
            val tcp = connection.str("Transport") == "TCP" && !connection.optBoolean("Fragment")
            val up = packet.optBoolean("Up")
            val num = packet.getInt("Number")
            Page(uiText(R.string.packet, num), back, action = {
                if (tcp && body.isNotEmpty()) Link(uiText(R.string.tcp_framing), Active) { frames = true }
            }) {
                Scroll {
                    Column(Modifier.fillMaxWidth().gutter().padding(vertical = 12.dp)) {
                        HLine {
                            Tag(if (up) uiText(R.string.upload) else uiText(R.string.connectioncontents_download), if (up) Tone.ORANGE else Tone.BLUE)
                            Label(packet.packetTime(), Modifier.weight(1f), 14, mono = true)
                            Label(packet.packetInterval(), size = 13, color = Muted)
                        }
                        Gap(7)
                        Label(connection.str("Remote"), size = 15, mono = true)
                        Gap(4)
                        val attributes = listOf(connection.str("Transport"), packet.str("Flags"),
                            if (tcp) "Seq ${packet.getLong("Seq")}" else "",
                            if (connection.optBoolean("Fragment")) uiText(R.string.not_reassembled) else uiText(R.string.payload_b, body.size), uiText(R.string.ip_packet_b, raw.size))
                        Label(attributes.filter(String::isNotBlank).joinToString(" · "), size = 13, color = Body)
                        if (packet.str("Hint").isNotEmpty()) {
                            Gap(6)
                            Label(uiText(R.string.packetdetail_likely, packet.str("Hint"), packet.str("Description")), size = 13, color = Green)
                        }
                        if (body.isNotEmpty()) {
                            Gap(12)
                            Segments(listOf(uiText(R.string.transport_payload), uiText(R.string.full_ip_packet)), if (whole) 1 else 0) { whole = it == 1 }
                        }
                    }
                    key(whole) {
                        PacketBytes(app, if (whole) raw else body, !up,
                            "flow-$flow-$num-" + if (whole) "ip" else "payload") { decoder = it }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PacketBytes(app: CapApp, data: ByteArray, down: Boolean, name: String, decode: (ByteArray) -> Unit) {
    if (data.isEmpty()) {
        Note(uiText(R.string.empty_message_body))
        return
    }
    // A live TCP page may grow while reading it. Follow its end until a
    // range is selected, then keep the exact selected bytes and viewer mode.
    var firstByte by rememberSaveable { mutableIntStateOf(0) }
    var limit by rememberSaveable { mutableIntStateOf(-1) }
    val end = limit.takeIf { it in 1..data.size } ?: data.size
    val start = firstByte.takeIf { it in 0 until end } ?: 0
    var editing by rememberSaveable { mutableStateOf(false) }
    if (editing) ByteRange(data.size, start, end, { editing = false }) { first, last ->
        firstByte = first
        limit = last
        editing = false
    }
    val selected = remember(data, start, end) {
        if (start == 0 && end == data.size) data else data.copyOfRange(start, end)
    }
    val save = rememberPluginWriter(app, "application/octet-stream") { selected }
    var mode by rememberSaveable { mutableIntStateOf(0) }
    Box(Modifier.gutter()) { Segments(listOf("Hex / ASCII", uiText(R.string.text), "Protobuf"), mode, 38) { mode = it } }
    HLine(Modifier.gutter().fillMaxWidth()) {
        Label("${selected.size} B", Modifier.weight(1f), 13, Muted)
        Link(uiText(R.string.range), Active) { editing = true }
        Link(uiText(R.string.codec), Active) { decode(selected) }
        Link(uiText(R.string.save_bytes), Active, Glyph.Share) { save("axiom-$name.bin") }
    }
    if (selected !== data) HLine(Modifier.fillMaxWidth().gutter()) {
        Label(uiText(R.string.offset_selected_b, start, selected.size, data.size), Modifier.weight(1f), 13, Muted)
        Link(uiText(R.string.restore_all)) { firstByte = 0; limit = -1 }
    }
    when (mode) {
        0 -> key(selected) { ProtoRaw(selected, hex = true) }
        1 -> {
            val text = remember(selected) { selected.text() }
            if (text == null) Note(uiText(R.string.cant_display_as_utf_view_hex)) else BodyText(text)
        }
        else -> ProtoMessage(selected, "", down, remember(selected) { ProtoSelection() })
    }
}

@Composable
private fun ByteRange(size: Int, start: Int, end: Int, close: () -> Unit, apply: (Int, Int) -> Unit) {
    var offset by rememberSaveable { mutableStateOf(start.toString()) }
    var length by rememberSaveable { mutableStateOf(if (end == size) "" else (end - start).toString()) }
    val first = offset.toIntOrNull() ?: -1
    val last = if (length.isEmpty()) size else first + (length.toIntOrNull() ?: 0)
    val valid = first >= 0 && first < last && last <= size
    Sheet(uiText(R.string.select_byte_range), close, footer = {
        Footer(uiText(R.string.apply), uiText(R.string.cancel), close, enabled = valid) { apply(first, last) }
    }) {
        Note(uiText(R.string.total_bytes_enter_a_decimal_offset, size))
        Section(uiText(R.string.starting_offset_zero_based))
        Entry(offset, Modifier.fillMaxWidth().gutter(), uiText(R.string.starting_offset)) { next ->
            if (next.length <= 6 && next.all { it in '0'..'9' }) offset = next
        }
        Section(uiText(R.string.length_bytes))
        Entry(length, Modifier.fillMaxWidth().gutter(), uiText(R.string.leave_blank_to_include_the_rest)) { next ->
            if (next.length <= 6 && next.all { it in '0'..'9' }) length = next
        }
        if (!valid) Note(uiText(R.string.selection_empty_or_outside_original_content), true)
        Gap(12)
    }
}

@Composable
internal fun TCPFrames(
    app: CapApp, name: String, up: Boolean, streamOffset: Long?, decode: (ByteArray) -> Unit, back: () -> Unit,
    read: suspend (Json) -> Json,
) {
    var width by rememberSaveable { mutableIntStateOf(1) }
    var little by rememberSaveable { mutableStateOf(false) }
    var inclusive by rememberSaveable { mutableStateOf(false) }
    var before by rememberSaveable { mutableStateOf("0") }
    var after by rememberSaveable { mutableStateOf("0") }
    var rule by rememberSaveable { mutableStateOf("") }
    var attempt by rememberSaveable { mutableIntStateOf(0) }
    val size = 1 shl width
    val offset = before.toIntOrNull()
    val length = offset?.let { a -> after.toIntOrNull()?.let { b -> a + size + b } }
    Page(uiText(R.string.tcp_framing), back) {
        Scroll {
            val side = if (up) uiText(R.string.upload) else uiText(R.string.connectioncontents_download)
            Note(if (streamOffset == null) uiText(R.string.starts_at_the_first_payload_byte, side)
                else uiText(R.string.starts_at_offset_of_the_stream, side, streamOffset))
            Section(uiText(R.string.length_field_width))
            Column(Modifier.gutter()) {
                Segments(listOf(uiText(R.string.label_byte), uiText(R.string.packetdetail_bytes), uiText(R.string.packetdetail_bytes_value)), width) { width = it; rule = "" }
                if (width > 0) {
                    Gap(8)
                    Segments(listOf(uiText(R.string.big_endian), uiText(R.string.little_endian)), if (little) 1 else 0) { little = it == 1; rule = "" }
                }
                Gap(12)
                HLine {
                    listOf(uiText(R.string.before_length_field) to before, uiText(R.string.field_end_to_body) to after).forEachIndexed { i, (label, value) ->
                        Column(Modifier.weight(1f)) {
                            Label(label + uiText(R.string.packetdetail_bytes_value2), size = 13, color = Muted)
                            Gap(5)
                            Entry(value, Modifier.fillMaxWidth(), label) { next ->
                                if (next.length <= 3 && next.all { it in '0'..'9' }) {
                                    if (i == 0) before = next else after = next
                                    rule = ""
                                }
                            }
                        }
                    }
                }
            }
            Setting(uiText(R.string.length_includes_header), subtitle = uiText(R.string.header_size_bytes, length ?: "—"), trailing = {
                Toggle(inclusive, uiText(R.string.length_includes_header)) { inclusive = it; rule = "" }
            })
            Act(uiText(R.string.parse_messages), Modifier.fillMaxWidth().gutter(), enabled = length != null && length <= 256) {
                attempt++
                rule = json("Width" to size, "Little" to little, "IncludesHeader" to inclusive,
                    "Offset" to offset, "Header" to length).toString()
            }
            if (length != null && length > 256) Note(uiText(R.string.header_exceeds_bytes), true)
            if (rule.isNotEmpty()) RecordingRead(name, rule, attempt, read = {
                read(Json(rule))
            }) { response ->
                val frames = response.optJSONArray("Frames")
                val count = frames?.length() ?: 0
                if (response.str("Notice").isNotBlank()) Note(response.str("Notice"), true)
                if (frames != null && count > 0) {
                    var selected by rememberSaveable { mutableIntStateOf(0) }
                    val index = selected.coerceIn(0, count - 1)
                    HLine(Modifier.gutter()) {
                        Label(uiText(R.string.packetdetail_message, index + 1, count), Modifier.weight(1f), bold = true)
                        if (index > 0) Link(uiText(R.string.previous_frame), Active) { selected = index - 1 }
                        if (index + 1 < count) Link(uiText(R.string.next_frame), Active) { selected = index + 1 }
                    }
                    key(index) {
                        val data = remember(frames, index) { Base64.decode(frames.getString(index), Base64.DEFAULT) }
                        PacketBytes(app, data, !up, "$name-frame-${index+1}", decode)
                    }
                }
            }
        }
    }
}
