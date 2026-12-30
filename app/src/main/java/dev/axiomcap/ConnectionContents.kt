package dev.axiomcap

import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

// Every request on a multiplexed connection opens the same app-side stream.
// The random connection ID keeps simultaneous sockets to one peer separate.
private val Json.datagrams get() = str("Transport") == "UDP" || str("Transport").startsWith("QUIC")
private val Json.contentTitle get() = if (datagrams) uiText(R.string.udp_datagrams) else uiText(R.string.tcp_stream)
private fun Json.contentBytes() = Base64.decode(str("Data"), Base64.DEFAULT)
private fun sideName(up: Boolean) = if (up) uiText(R.string.upload) else uiText(R.string.connectioncontents_download)
private fun sideKey(up: Boolean) = if (up) "up" else "down"

@Composable
internal fun ContentLink(app: CapApp, x: Json, open: () -> Unit) {
    if (x.str("Parent").isNotEmpty() || x.optBoolean("ReadOnly") || x.str("Connection").isEmpty() ||
        x.str("Transport") != "TCP" && !x.datagrams ||
        app.storedStatus(x.str("Session"))?.payloadCount == null) return
    InfoRow(x.contentTitle, uiText(R.string.view_both_directions), color = Active, icon = Glyph.Binary, click = open)
}

@Composable
internal fun ConnectionContents(app: CapApp, x: Json, back: () -> Unit) {
    val session = x.str("Session")
    val id = x.str("Connection")
    val status = app.storedStatus(session)
    val pages = rememberSaveableStateHolder()
    var selected by rememberSaveable { mutableIntStateOf(0) }
    var direction by rememberSaveable { mutableStateOf("") }
    var offset by rememberSaveable { mutableLongStateOf(0L) }
    var frames by rememberSaveable { mutableStateOf(false) }
    // Restore only position and controls. Binary content stays out of the activity state.
    var decoder by remember { mutableStateOf<ByteArray?>(null) }
    val decode: (ByteArray) -> Unit = { decoder = it }
    fun stream(up: Boolean, start: Long) {
        direction = sideKey(up)
        offset = start
    }
    when {
        decoder != null -> DecoderPage(decoder) { decoder = null }
        frames -> pages.SaveableStateProvider("frames") {
            TCPFrames(app, "tcp-$id-$direction-$offset", direction == "up", offset, decode, { frames = false }) { rule ->
                app.recordings.read("payloadFrames", session, "ID" to id, "Action" to direction, "Rev" to offset, "Read" to rule)
            }
        }
        direction.isNotEmpty() -> pages.SaveableStateProvider("stream") {
            StreamContents(app, session, id, direction, offset, status, ::stream, decode,
                { frames = true }, { direction = "" })
        }
        selected > 0 -> pages.SaveableStateProvider("item") {
            ContentItem(app, session, id, selected, x.datagrams, { selected = it }, ::stream, decode)
        }
        else -> pages.SaveableStateProvider("timeline") {
            ContentTimeline(app, x, status, { selected = it }, ::stream, back)
        }
    }
}

@Composable
private fun ContentTimeline(
    app: CapApp, x: Json, status: RecordingStatus?, select: (Int) -> Unit, stream: (Boolean, Long) -> Unit, back: () -> Unit,
) {
    val session = x.str("Session")
    val id = x.str("Connection")
    val live = app.debug && session == app.session
    val scroll = rememberLazyListState()
    var first by rememberSaveable { mutableIntStateOf(1) }
    var jumping by rememberSaveable { mutableStateOf(false) }
    fun seek(position: Int) {
        scroll.requestScrollToItem(0)
        first = position
    }
    Page(x.contentTitle, back) {
        CheckpointRead(status?.payloadCount to status?.closing, session, id, first, subject = uiText(R.string.connection_content), read = {
            app.recordings.read("payloadPage", session, "ID" to id, "Offset" to first)
        }) { page ->
            val count = page.getInt("Count")
            val items = remember(page) { page.optJSONArray("Items")?.objects().orEmpty() }
            val low = items.firstOrNull()?.getInt("Number") ?: 0
            val high = items.lastOrNull()?.getInt("Number") ?: 0
            if (jumping) ContentJump(uiText(R.string.sequence), 1, count.toLong(), { jumping = false }) { seek(it.toInt()) }
            LazyColumn(Modifier.fillMaxWidth().weight(1f), state = scroll) {
                item {
                    Column(Modifier.fillMaxWidth().background(Wash).gutter().padding(vertical = 12.dp)) {
                        HLine {
                            Label(x.endpoint(), Modifier.weight(1f), 15, mono = true, lines = 2)
                            if (live) Tag(if (app.capturePaused) uiText(R.string.paused) else uiText(R.string.recording), Tone.ORANGE)
                        }
                        Gap(8)
                        HLine {
                            for (up in listOf(true, false)) {
                                val side = if (up) "Up" else "Down"
                                val n = page.optLong(side + "Bytes")
                                val text = sideName(up) + " " + bytes(n)
                                if (x.datagrams) Label(uiText(R.string.operation_count, text, page.optInt(side)), Modifier.weight(1f), color = Body)
                                else Act(text, Modifier.weight(1f), Style.Alt, enabled = n > 0, height = 40) { stream(up, 0) }
                            }
                        }
                    }
                    if (!status?.payloadWarning.isNullOrBlank()) Note(status.payloadWarning, true)
                    if (page.optBoolean("UpGap") || page.optBoolean("DownGap")) Note(uiText(R.string.recording_interrupted_resumption_points_are_marked), true)
                    if (items.isEmpty()) Note(if (live || status?.closing == true) uiText(R.string.waiting_for_connection_data) else uiText(R.string.no_saved_payload_for_this_connection))
                    else {
                        Note(if (x.datagrams) uiText(R.string.each_row_is_a_udp_datagram)
                            else uiText(R.string.tap_upload_or_download_for_a))
                        HLine(Modifier.fillMaxWidth().background(Subtle).gutter()) {
                            Label(uiText(R.string.connectioncontents_total, low, high, count), Modifier.weight(1f), 13, Muted)
                            Link(uiText(R.string.jump), Active) { jumping = true }
                        }
                    }
                }
                items(items, key = { it.getInt("Number") }) { item ->
                    ContentLine(item) { select(item.getInt("Number")) }
                    DividerLine()
                }
            }
            if (low > 1 || high < count || first == 0) FooterRow {
                Act(uiText(R.string.previous_page), Modifier.weight(1f), Style.Alt, enabled = low > 1, height = 40) { seek(maxOf(1, low - 64)) }
                Link(if (first == 0) uiText(R.string.first) else uiText(R.string.latest), Active) { seek(if (first == 0) 1 else 0) }
                Act(uiText(R.string.next_page), Modifier.weight(1f), Style.Alt, enabled = high < count, height = 40) { seek(high + 1) }
            }
        }
    }
}

@Composable
private fun ContentLine(item: Json, open: () -> Unit) {
    val up = item.optBoolean("Up")
    val count = item.getInt("Length")
    val sample = remember(item) {
        val data = item.contentBytes()
        val text = data.text()?.takeUnless { s -> s.any { it.isISOControl() } }
        when {
            count == 0 -> uiText(R.string.empty_datagram)
            text != null -> text
            else -> data.toHexString(HexFormat { bytes { byteSeparator = " " } })
        } + if (data.size < count) "…" else ""
    }
    Column(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = open).gutter().padding(vertical = 10.dp)) {
        if (item.optBoolean("Gap")) Label(uiText(R.string.recording_resumed_after_gap), size = 12, color = Gold)
        HLine(space = 7) {
            Tag(sideName(up), if (up) Tone.ORANGE else Tone.BLUE)
            Label("#${item.getInt("Number")}", size = 13, color = Body, mono = true)
            Label(item.packetTime(), Modifier.weight(1f), 13, Muted, mono = true)
            Label("$count B", size = 14, bold = true)
            IconLine(Glyph.ChevronRight, Faint, 15)
        }
        Gap(4)
        Label(sample, size = 13, color = Body, mono = true, lines = 1)
    }
}

@Composable
private fun ContentItem(
    app: CapApp, session: String, id: String, number: Int, udp: Boolean, select: (Int) -> Unit,
    stream: (Boolean, Long) -> Unit, decode: (ByteArray) -> Unit,
) {
    Page((if (udp) uiText(R.string.datagram) else uiText(R.string.i_o_segments)) + " #$number", { select(0) }) {
        RecordingRead(session, id, number, read = {
            app.recordings.read("payloadItem", session, "ID" to id, "Offset" to number)
        }) { page ->
            val item = page.getJSONArray("Items").getJSONObject(0)
            val data = remember(item) { item.contentBytes() }
            val up = item.optBoolean("Up")
            val start = item.getLong("Offset")
            Box(Modifier.weight(1f)) {
                Scroll {
                    HLine(Modifier.gutter().padding(vertical = 12.dp)) {
                        Tag(sideName(up), if (up) Tone.ORANGE else Tone.BLUE)
                        Label(item.packetTime(), Modifier.weight(1f), 13, mono = true)
                        Label("${data.size} B", bold = true)
                    }
                    if (item.optBoolean("Gap")) Note(uiText(R.string.gap_before_this_record), true)
                    if (!udp) InfoRow(uiText(R.string.view_stream_from_here), uiText(R.string.offset, start), color = Active) { stream(up, start) }
                    if (data.isEmpty()) Note(uiText(R.string.empty_datagram))
                    else PacketBytes(app, data, !up, "$id-$number", decode)
                }
            }
            FooterRow {
                Act(uiText(R.string.connectioncontents_previous), Modifier.weight(1f), Style.Alt, enabled = number > 1, height = 40) { select(number - 1) }
                Act(uiText(R.string.connectioncontents_next), Modifier.weight(1f), Style.Alt, enabled = number < page.getInt("Count"), height = 40) { select(number + 1) }
            }
        }
    }
}

@Composable
private fun StreamContents(
    app: CapApp, session: String, id: String, direction: String, offset: Long, status: RecordingStatus?,
    seek: (Boolean, Long) -> Unit, decode: (ByteArray) -> Unit, frames: () -> Unit, back: () -> Unit,
) {
    val up = direction == "up"
    var jumping by rememberSaveable { mutableStateOf(false) }
    Page(uiText(R.string.tcp_stream), back) {
        Box(Modifier.gutter().padding(vertical = 8.dp)) {
            Segments(listOf(uiText(R.string.upload), uiText(R.string.connectioncontents_download)), if (up) 0 else 1, 40) { if ((it == 0) != up) seek(it == 0, 0) }
        }
        CheckpointRead(status?.payloadCount to status?.closing, session, id, direction, offset, subject = uiText(R.string.byte_stream), read = {
            app.recordings.read("payloadStream", session, "ID" to id, "Rev" to offset, "Action" to direction)
        }) { slice ->
            val data = remember(slice.str("Data")) { slice.contentBytes() }
            val total = slice.getLong("Size")
            val end = offset + data.size
            if (jumping) ContentJump(uiText(R.string.byte_offset), 0, total - 1, { jumping = false }) { seek(up, it) }
            if (data.isEmpty()) {
                Note(uiText(R.string.no_saved_content_yet, sideName(up)))
                return@CheckpointRead
            }
            Box(Modifier.weight(1f)) {
                Scroll {
                    HLine(Modifier.gutter()) {
                        Label(uiText(R.string.offset_total_b, offset, end - 1, total), Modifier.weight(1f), 13, Body, mono = true)
                        Link(uiText(R.string.jump), Active) { jumping = true }
                    }
                    val warning = status?.payloadWarning.orEmpty()
                    if (warning.isNotEmpty()) Note(warning, true)
                    if (slice.optBoolean("Gap")) Note(uiText(R.string.recording_resumed_here_after_a_gap), true)
                    if (slice.optBoolean("Interrupted")) Note(uiText(R.string.gap_at_the_end_continue_with), true)
                    HLine(Modifier.gutter()) {
                        Link(uiText(R.string.tcp_framing), Active, Glyph.Binary, click = frames)
                        Spacer(Modifier.weight(1f))
                        if (!slice.optBoolean("HasGap")) ExportStream(app, session, id, direction)
                        else Label(uiText(R.string.gaps_present_save_sections_separately), size = 13, color = Gold)
                    }
                    DividerLine()
                    PacketBytes(app, data, !up, "tcp-$id-$direction-$offset", decode)
                }
            }
            if (offset > 0 || end < total) FooterRow {
                Act(uiText(R.string.previous), Modifier.weight(1f), Style.Alt, enabled = offset > 0, height = 40) { seek(up, maxOf(0, offset - 65536)) }
                Link(uiText(R.string.back_to_start), Active) { seek(up, 0) }
                Act(uiText(R.string.next), Modifier.weight(1f), Style.Alt, enabled = end < total, height = 40) { seek(up, end) }
            }
        }
    }
}

@Composable
private fun ExportStream(app: CapApp, session: String, id: String, direction: String) {
    var writing by remember { mutableStateOf(false) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) {
            writing = true
            app.work {
                try {
                    val n = app.recordings.exportStream(uri, session, id, direction)
                    app.message = uiText(R.string.saved_stream, sideName(direction == "up"), bytes(n))
                } finally {
                    writing = false
                }
            }
        }
    }
    if (writing) Label(uiText(R.string.connectioncontents_saving), color = Muted)
    else Link(uiText(R.string.save_full_stream, sideName(direction == "up")), Active, Glyph.Share) {
        save.launch("axiom-tcp-${id.take(8)}-$direction.bin")
    }
}

@Composable
private fun ContentJump(label: String, first: Long, last: Long, close: () -> Unit, seek: (Long) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    val target = text.toLongOrNull()?.takeIf { it in first..last }
    Sheet(uiText(R.string.jump_by, label), close, footer = {
        Footer(uiText(R.string.jump), uiText(R.string.cancel), close, enabled = target != null) {
            close()
            target?.let(seek)
        }
    }) {
        Note(uiText(R.string.enter_a_decimal_number_from_to, first, last))
        Entry(text, Modifier.fillMaxWidth().gutter(), label,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)) { next ->
            if (next.length <= 10 && next.all { it in '0'..'9' }) text = next
        }
        Gap(12)
    }
}
