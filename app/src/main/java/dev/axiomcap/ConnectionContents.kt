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
private val Json.contentTitle get() = if (datagrams) "UDP 数据报" else "TCP 字节流"
private fun Json.contentBytes() = Base64.decode(str("Data"), Base64.DEFAULT)
private fun sideName(up: Boolean) = if (up) "上行" else "下行"
private fun sideKey(up: Boolean) = if (up) "up" else "down"

@Composable
internal fun ContentLink(app: CapApp, x: Json, open: () -> Unit) {
    if (x.str("Parent").isNotEmpty() || x.optBoolean("ReadOnly") || x.str("Connection").isEmpty() ||
        x.str("Transport") != "TCP" && !x.datagrams ||
        app.storedStatus(x.str("Session"))?.payloadCount == null) return
    InfoRow(x.contentTitle, "查看双向内容", color = Active, icon = Glyph.Binary, click = open)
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
        CheckpointRead(status?.payloadCount to status?.closing, session, id, first, subject = "连接内容", read = {
            app.recordings.read("payloadPage", session, "ID" to id, "Offset" to first)
        }) { page ->
            val count = page.getInt("Count")
            val items = remember(page) { page.optJSONArray("Items")?.objects().orEmpty() }
            val low = items.firstOrNull()?.getInt("Number") ?: 0
            val high = items.lastOrNull()?.getInt("Number") ?: 0
            if (jumping) ContentJump("序号", 1, count.toLong(), { jumping = false }) { seek(it.toInt()) }
            LazyColumn(Modifier.fillMaxWidth().weight(1f), state = scroll) {
                item {
                    Column(Modifier.fillMaxWidth().background(Wash).gutter().padding(vertical = 12.dp)) {
                        HLine {
                            Label(x.endpoint(), Modifier.weight(1f), 15, mono = true, lines = 2)
                            if (live) Tag(if (app.capturePaused) "已暂停" else "录制中", Tone.ORANGE)
                        }
                        Gap(8)
                        HLine {
                            for (up in listOf(true, false)) {
                                val side = if (up) "Up" else "Down"
                                val n = page.optLong(side + "Bytes")
                                val text = sideName(up) + " " + bytes(n)
                                if (x.datagrams) Label("$text · ${page.optInt(side)} 条", Modifier.weight(1f), color = Body)
                                else Act(text, Modifier.weight(1f), Style.Alt, enabled = n > 0, height = 40) { stream(up, 0) }
                            }
                        }
                    }
                    if (!status?.payloadWarning.isNullOrBlank()) Note(status.payloadWarning, true)
                    if (page.optBoolean("UpGap") || page.optBoolean("DownGap")) Note("这条连接的记录有中断，已在恢复处标记。", true)
                    if (items.isEmpty()) Note(if (live || status?.closing == true) "等待写入连接内容…" else "这条连接没有已保存的载荷。")
                    else {
                        Note(if (x.datagrams) "每行对应一个 UDP 数据报。点按查看完整内容。"
                            else "点上行或下行查看连续字节流。下方按应用侧读写时间排列，分段与 TCP 包和消息边界可能不同。")
                        HLine(Modifier.fillMaxWidth().background(Subtle).gutter()) {
                            Label("#$low – #$high · 共 $count 条", Modifier.weight(1f), 13, Muted)
                            Link("跳转", Active) { jumping = true }
                        }
                    }
                }
                items(items, key = { it.getInt("Number") }) { item ->
                    ContentLine(item) { select(item.getInt("Number")) }
                    DividerLine()
                }
            }
            if (low > 1 || high < count || first == 0) FooterRow {
                Act("上一页", Modifier.weight(1f), Style.Alt, enabled = low > 1, height = 40) { seek(maxOf(1, low - 64)) }
                Link(if (first == 0) "最早" else "最新", Active) { seek(if (first == 0) 1 else 0) }
                Act("下一页", Modifier.weight(1f), Style.Alt, enabled = high < count, height = 40) { seek(high + 1) }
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
            count == 0 -> "空数据报"
            text != null -> text
            else -> data.toHexString(HexFormat { bytes { byteSeparator = " " } })
        } + if (data.size < count) "…" else ""
    }
    Column(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = open).gutter().padding(vertical = 10.dp)) {
        if (item.optBoolean("Gap")) Label("记录中断后恢复", size = 12, color = Gold)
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
    Page((if (udp) "数据报" else "读写片段") + " #$number", { select(0) }) {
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
                    if (item.optBoolean("Gap")) Note("这条记录之前有中断。", true)
                    if (!udp) InfoRow("从此处查看字节流", "偏移 $start", color = Active) { stream(up, start) }
                    if (data.isEmpty()) Note("空数据报")
                    else PacketBytes(app, data, !up, "$id-$number", decode)
                }
            }
            FooterRow {
                Act("上一条", Modifier.weight(1f), Style.Alt, enabled = number > 1, height = 40) { select(number - 1) }
                Act("下一条", Modifier.weight(1f), Style.Alt, enabled = number < page.getInt("Count"), height = 40) { select(number + 1) }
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
    Page("TCP 字节流", back) {
        Box(Modifier.gutter().padding(vertical = 8.dp)) {
            Segments(listOf("上行", "下行"), if (up) 0 else 1, 40) { if ((it == 0) != up) seek(it == 0, 0) }
        }
        CheckpointRead(status?.payloadCount to status?.closing, session, id, direction, offset, subject = "字节流", read = {
            app.recordings.read("payloadStream", session, "ID" to id, "Rev" to offset, "Action" to direction)
        }) { slice ->
            val data = remember(slice.str("Data")) { slice.contentBytes() }
            val total = slice.getLong("Size")
            val end = offset + data.size
            if (jumping) ContentJump("字节偏移", 0, total - 1, { jumping = false }) { seek(up, it) }
            if (data.isEmpty()) {
                Note("尚无已保存的${sideName(up)}内容。")
                return@CheckpointRead
            }
            Box(Modifier.weight(1f)) {
                Scroll {
                    HLine(Modifier.gutter()) {
                        Label("偏移 $offset – ${end - 1} · 共 $total B", Modifier.weight(1f), 13, Body, mono = true)
                        Link("跳转", Active) { jumping = true }
                    }
                    val warning = status?.payloadWarning.orEmpty()
                    if (warning.isNotEmpty()) Note(warning, true)
                    if (slice.optBoolean("Gap")) Note("从这里恢复记录，之前的内容有中断。", true)
                    if (slice.optBoolean("Interrupted")) Note("这段末尾有记录中断，可从下一段继续查看。", true)
                    HLine(Modifier.gutter()) {
                        Link("TCP 分帧", Active, Glyph.Binary, click = frames)
                        Spacer(Modifier.weight(1f))
                        if (!slice.optBoolean("HasGap")) ExportStream(app, session, id, direction)
                        else Label("有中断，可分段保存", size = 13, color = Gold)
                    }
                    DividerLine()
                    PacketBytes(app, data, !up, "tcp-$id-$direction-$offset", decode)
                }
            }
            if (offset > 0 || end < total) FooterRow {
                Act("上一段", Modifier.weight(1f), Style.Alt, enabled = offset > 0, height = 40) { seek(up, maxOf(0, offset - 65536)) }
                Link("回到开头", Active) { seek(up, 0) }
                Act("下一段", Modifier.weight(1f), Style.Alt, enabled = end < total, height = 40) { seek(up, end) }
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
                    app.message = "已保存${sideName(direction == "up")}字节流 · ${bytes(n)}"
                } finally {
                    writing = false
                }
            }
        }
    }
    if (writing) Label("保存中…", color = Muted)
    else Link("保存整条${sideName(direction == "up")}流", Active, Glyph.Share) {
        save.launch("axiom-tcp-${id.take(8)}-$direction.bin")
    }
}

@Composable
private fun ContentJump(label: String, first: Long, last: Long, close: () -> Unit, seek: (Long) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    val target = text.toLongOrNull()?.takeIf { it in first..last }
    Sheet("按${label}跳转", close, footer = {
        Footer("跳转", "取消", close, enabled = target != null) {
            close()
            target?.let(seek)
        }
    }) {
        Note("输入 $first 到 $last 之间的十进制数。")
        Entry(text, Modifier.fillMaxWidth().gutter(), label,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)) { next ->
            if (next.length <= 10 && next.all { it in '0'..'9' }) text = next
        }
        Gap(12)
    }
}
