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
        packet == null || connection == null -> Page("原始包", back) {
            if (result.error.isEmpty()) Note("正在读取…") else RecordingError(result, back)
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
            Page("数据包 #$num", back, action = {
                if (tcp && body.isNotEmpty()) Link("TCP 分帧", Active) { frames = true }
            }) {
                Scroll {
                    Column(Modifier.fillMaxWidth().gutter().padding(vertical = 12.dp)) {
                        HLine {
                            Tag(if (up) "上行" else "下行", if (up) Tone.ORANGE else Tone.BLUE)
                            Label(packet.packetTime(), Modifier.weight(1f), 14, mono = true)
                            Label(packet.packetInterval(), size = 13, color = Muted)
                        }
                        Gap(7)
                        Label(connection.str("Remote"), size = 15, mono = true)
                        Gap(4)
                        val attributes = listOf(connection.str("Transport"), packet.str("Flags"),
                            if (tcp) "Seq ${packet.getLong("Seq")}" else "",
                            if (connection.optBoolean("Fragment")) "未重组" else "载荷 ${body.size} B", "IP 包 ${raw.size} B")
                        Label(attributes.filter(String::isNotBlank).joinToString(" · "), size = 13, color = Body)
                        if (packet.str("Hint").isNotEmpty()) {
                            Gap(6)
                            Label("疑似 ${packet.str("Hint")} · ${packet.str("Description")}", size = 13, color = Green)
                        }
                        if (body.isNotEmpty()) {
                            Gap(12)
                            Segments(listOf("传输层载荷", "完整 IP 包"), if (whole) 1 else 0) { whole = it == 1 }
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
        Note("消息体为空")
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
    Box(Modifier.gutter()) { Segments(listOf("Hex / ASCII", "文本", "Protobuf"), mode, 38) { mode = it } }
    HLine(Modifier.gutter().fillMaxWidth()) {
        Label("${selected.size} B", Modifier.weight(1f), 13, Muted)
        Link("范围", Active) { editing = true }
        Link("编解码", Active) { decode(selected) }
        Link("保存字节", Active, Glyph.Share) { save("axiom-$name.bin") }
    }
    if (selected !== data) HLine(Modifier.fillMaxWidth().gutter()) {
        Label("偏移 $start · 选中 ${selected.size} / ${data.size} B", Modifier.weight(1f), 13, Muted)
        Link("恢复全部") { firstByte = 0; limit = -1 }
    }
    when (mode) {
        0 -> key(selected) { ProtoRaw(selected, hex = true) }
        1 -> {
            val text = remember(selected) { selected.text() }
            if (text == null) Note("无法按 UTF-8 显示，请查看 Hex / ASCII。") else BodyText(text)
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
    Sheet("选择字节范围", close, footer = {
        Footer("应用", "取消", close, enabled = valid) { apply(first, last) }
    }) {
        Note("共 $size 字节。输入十进制偏移量和长度，便于跳过自定义消息头。查看、解析和保存只使用选中部分。")
        Section("起始偏移 · 从 0 开始")
        Entry(offset, Modifier.fillMaxWidth().gutter(), "起始偏移") { next ->
            if (next.length <= 6 && next.all { it in '0'..'9' }) offset = next
        }
        Section("长度 · 字节")
        Entry(length, Modifier.fillMaxWidth().gutter(), "留空表示一直到末尾") { next ->
            if (next.length <= 6 && next.all { it in '0'..'9' }) length = next
        }
        if (!valid) Note("所选范围为空或超出原始内容。", true)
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
    Page("TCP 分帧", back) {
        Scroll {
            val side = if (up) "上行" else "下行"
            Note(if (streamOffset == null) "从所选包载荷的首字节开始，仅拼接${side}数据。请选择一条消息的起始包。遇到记录中断或序号不连续时停止。"
                else "从${side}字节流的偏移 $streamOffset 开始，遇到记录中断时停止。可返回字节流跳转到其他起点。")
            Section("长度字段宽度")
            Column(Modifier.gutter()) {
                Segments(listOf("1 字节", "2 字节", "4 字节"), width) { width = it; rule = "" }
                if (width > 0) {
                    Gap(8)
                    Segments(listOf("大端", "小端"), if (little) 1 else 0) { little = it == 1; rule = "" }
                }
                Gap(12)
                HLine {
                    listOf("长度字段前" to before, "字段后至正文" to after).forEachIndexed { i, (label, value) ->
                        Column(Modifier.weight(1f)) {
                            Label(label + " · 字节", size = 13, color = Muted)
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
            Setting("长度值包含消息头", subtitle = "消息头共 ${length ?: "—"} 字节", trailing = {
                Toggle(inclusive, "长度值包含消息头") { inclusive = it; rule = "" }
            })
            Act("解析消息", Modifier.fillMaxWidth().gutter(), enabled = length != null && length <= 256) {
                attempt++
                rule = json("Width" to size, "Little" to little, "IncludesHeader" to inclusive,
                    "Offset" to offset, "Header" to length).toString()
            }
            if (length != null && length > 256) Note("消息头不能超过 256 字节", true)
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
                        Label("消息 ${index + 1} / $count", Modifier.weight(1f), bold = true)
                        if (index > 0) Link("上一帧", Active) { selected = index - 1 }
                        if (index + 1 < count) Link("下一帧", Active) { selected = index + 1 }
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
