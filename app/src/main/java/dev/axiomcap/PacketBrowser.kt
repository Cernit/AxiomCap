package dev.axiomcap

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

private fun Json.items() = optJSONArray("Items")?.objects().orEmpty()
private fun Json.volume() = "↑ ${bytes(optLong("UpBytes"))}    ↓ ${bytes(optLong("DownBytes"))}"
internal fun Json.packetTime() = stamp(getLong("At") / 1000, "HH:mm:ss.SSS") +
    (getLong("At") % 1000).toString().padStart(3, '0')

internal fun Json.packetInterval(): String {
    val us = optLong("Interval", -1)
    return when {
        optBoolean("Gap") -> "记录中断"
        us < 0 -> "首包"
        us < 1000 -> "+$us µs"
        us < 1_000_000 -> "+%.2f ms".format(us / 1000.0)
        else -> "+%.2f s".format(us / 1_000_000.0)
    }
}

@Composable
private fun ExportPackets(app: CapApp, session: String, flow: Int) {
    var writing by remember { mutableStateOf(false) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-pcapng")) { uri ->
        if (uri != null) {
            writing = true
            app.work {
                try {
                    val n = app.recordings.exportPackets(uri, session, flow)
                    app.message = "已导出 ${bytes(n)} PCAPNG"
                } finally {
                    writing = false
                }
            }
        }
    }
    if (writing) Label("导出中…", color = Muted)
    else Link("PCAPNG", Active, Glyph.Share) {
        val suffix = if (flow == 0) "" else "-$flow"
        save.launch("axiom-${session.take(8)}$suffix.pcapng")
    }
}

// Keep a visible page while a newer checkpoint is being read.
@Composable
internal fun CheckpointRead(
    liveRevision: Any?, vararg keys: Any?, subject: String = "原始包", read: suspend () -> Json, render: @Composable (Json) -> Unit,
) = key(keys.toList()) {
    var result by remember { mutableStateOf<Json?>(null) }
    var error by remember { mutableStateOf("") }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(liveRevision, retry) {
        try {
            result = read()
            error = ""
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: "未能读取$subject"
        }
    }
    when {
        error.isNotEmpty() -> Empty(Glyph.TriangleAlert, "无法读取$subject", error) {
            Link("重试", Active) { retry++ }
        }
        result == null -> Note("正在读取…")
        else -> render(result!!)
    }
}

// Several connections can share one remote address. Let the user select the
// local endpoint rather than assuming a request belongs to the busiest flow.
@Composable
internal fun PacketLink(app: CapApp, x: Json, open: (String) -> Unit) {
    if (x.str("Parent").isNotEmpty() || app.storedStatus(x.str("Session"))?.packets == null) return
    val ip = x.str("IP")
    val port = x.optInt("Port")
    if (ip.isBlank() || port == 0) return
    val term = if (':' in ip) "[$ip]:$port" else "$ip:$port"
    InfoRow("搜索原始包", term, mono = true, color = Active, icon = Glyph.Activity) { open(term) }
}

@Composable
internal fun PacketBrowser(app: CapApp, session: String, back: () -> Unit, initial: String = "") = key(session) {
    var flow by rememberSaveable { mutableIntStateOf(0) }
    var packet by rememberSaveable { mutableLongStateOf(0L) }
    var term by rememberSaveable { mutableStateOf(initial) }
    var offset by rememberSaveable { mutableIntStateOf(0) }
    var number by rememberSaveable { mutableIntStateOf(0) }
    var stats by rememberSaveable { mutableIntStateOf(-1) }
    var jumping by rememberSaveable { mutableStateOf(false) }
    val overview = rememberLazyListState()
    val timeline = rememberLazyListState()
    val status = app.storedStatus(session)?.packets
    val live = app.debug && session == app.session
    val atTop = remember(flow) {
        derivedStateOf { !(if (flow == 0) overview else timeline).canScrollBackward }
    }
    val revision = status?.count?.takeIf { atTop.value && if (flow == 0) offset == 0 else number == 0 }
    fun seek(n: Int) {
        timeline.requestScrollToItem(0)
        number = n
    }
    val store = app.recordings
    when {
        packet > 0 -> PacketDetail(app, session, flow, packet) { packet = 0 }
        flow > 0 -> Page("包时间线", { flow = 0 }, action = { ExportPackets(app, session, flow) }) {
            CheckpointRead(revision to (stats == 0), flow, number, read = {
                store.read("packetPage", session, "ID" to flow.toString(), "Offset" to number,
                    "Action" to if (stats == 0) "rates" else "")
            }) { page ->
                val f = page.getJSONObject("Flow")
                val items = remember(page) { page.items() }
                val total = f.getInt("Count")
                val high = items.first().getInt("Number")
                val low = items.last().getInt("Number")
                if (jumping) JumpToPacket(total, { jumping = false }) {
                    jumping = false
                    seek(it)
                }
                Column(Modifier.weight(1f)) {
                    LazyColumn(Modifier.fillMaxSize(), state = timeline) {
                        item {
                            FlowHeading(f, true)
                            HLine(Modifier.gutter().fillMaxWidth()) {
                                val rate = if (live && number == 0) "上秒 ${previousRate(f)} · " else ""
                                Label("${rate}峰值 ${f.optInt("Peak")} 包/秒", Modifier.weight(1f), 13, Body)
                                Link(if (stats >= 0) "收起统计" else "查看统计", Active) { stats = if (stats == -1) 0 else -1 }
                            }
                            if (stats >= 0) {
                                Box(Modifier.gutter()) {
                                    Segments(listOf("包速率", "包长", "到达间隔"), stats, 38) { stats = it }
                                }
                                when (stats) {
                                    0 -> RateChart(page, high, ::seek)
                                    1 -> Distribution(f, "Sizes", "IP 包长 · B", listOf("<128", "128–255", "256–511", "512–1023", "1024–1279", "≥1280"))
                                    2 -> {
                                        Distribution(f, "Gaps", "相邻包到达间隔 · ms", listOf("<1", "1–5", "5–10", "10–20", "20–50", "≥50"))
                                        Note("间隔按双向相邻包统计，区间含下限。记录中断处不计间隔。")
                                    }
                                }
                            }
                            HLine(Modifier.fillMaxWidth().background(Subtle).gutter()) {
                                Label("#$high – #$low · 最新在前", Modifier.weight(1f), 13, Muted)
                                Link("跳转", Active) { jumping = true }
                            }
                        }
                        items(items) { p ->
                            PacketLine(p) { packet = p.getLong("Position") }
                            DividerLine()
                        }
                    }
                }
                if (low > 1 || number > 0) FooterRow {
                    Act("上一页", Modifier.weight(1f), Style.Alt, enabled = number > 0, height = 40) {
                        seek(if (high + 64 >= total) 0 else high + 64)
                    }
                    if (number > 0) Link("回到最新", Active) { seek(0) }
                    Act("下一页", Modifier.weight(1f), Style.Alt, enabled = low > 1, height = 40) {
                        seek(low - 1)
                    }
                }
            }
        }
        else -> Page("原始包", back, action = {
            if ((status?.count ?: 0) > 0) ExportPackets(app, session, 0)
        }) {
            Entry(term, Modifier.fillMaxWidth().gutter().padding(vertical = 8.dp), "搜索 IP、端口或协议", mono = false) {
                if (it.length <= 64) {
                    term = it
                    offset = 0
                    overview.requestScrollToItem(0)
                }
            }
            CheckpointRead(revision, offset, term, read = {
                if (term.isNotEmpty()) delay(180)
                store.read("packetFlows", session, "Offset" to offset, "Action" to term)
            }) { page ->
                val items = remember(page) { page.items() }
                val matched = page.optInt("Matched")
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = overview) {
                    item {
                        Column(Modifier.fillMaxWidth().background(Wash).gutter().padding(vertical = 12.dp)) {
                            HLine {
                                Label("${page.optInt("Count")} 个连接 · ${page.optLong("Packets")} 个包", Modifier.weight(1f), 16, bold = true)
                                if (live) Tag(if (app.capturePaused) "已暂停" else "录制中", Tone.ORANGE)
                            }
                            Gap(5)
                            Label(page.volume(), size = 14, color = Body, mono = true)
                        }
                        if (status != null && (status.missed > 0 || status.issue.isNotBlank())) {
                            Note(listOf(status.issue, "本机漏记 ${status.missed} 个包 · 队列 ${status.queue} · 存储 ${status.storage} · 连接上限 ${status.overflow} · 无效 ${status.invalid}")
                                .filter(String::isNotBlank).joinToString("\n"), true)
                        }
                        Note("应用侧 TUN · 按 IP 包数排序。协议标签为推测。导出包含${if (live) "当前已写入的" else ""}全部连接和原始载荷。")
                        if (items.isEmpty()) Note(if (term.isEmpty()) "还没有已保存的 TCP 或 UDP 包" else "没有匹配的连接")
                    }
                    items(items, key = { it.getInt("ID") }) { f ->
                        Column(Modifier.fillMaxWidth().clickable(role = Role.Button) {
                            timeline.requestScrollToItem(0)
                            number = 0
                            stats = -1
                            flow = f.getInt("ID")
                        }) {
                            FlowHeading(f, false)
                            DividerLine()
                        }
                    }
                }
                if (offset > 0 || offset + items.size < matched) FooterRow {
                    Act("上一页", Modifier.weight(1f), Style.Alt, enabled = offset > 0, height = 40) {
                        overview.requestScrollToItem(0)
                        offset = maxOf(0, offset - 64)
                    }
                    Label("共 $matched 条", size = 13, color = Body)
                    Act("下一页", Modifier.weight(1f), Style.Alt, enabled = offset + items.size < matched, height = 40) {
                        overview.requestScrollToItem(0)
                        offset += items.size
                    }
                }
            }
        }
    }
}

@Composable
private fun previousRate(flow: Json): Int {
    // Once a connection goes idle there are no new checkpoints to drive the
    // display. Advance its last two buckets against the clock, then stop.
    val rate by produceState(0, flow) {
        val last = flow.getLong("Last") / 1_000_000
        while (true) {
            val now = System.currentTimeMillis()
            value = when (now / 1000 - last) {
                0L -> flow.optInt("Previous")
                1L -> flow.optInt("Second")
                else -> { value = 0; break }
            }
            delay(1000 - now % 1000)
        }
    }
    return rate
}

@Composable
private fun FlowHeading(f: Json, expanded: Boolean) {
    Column(Modifier.fillMaxWidth().gutter().padding(vertical = 11.dp)) {
        HLine(space = 6) {
            val protocol = f.str("Transport")
            Tag(protocol, if (protocol == "UDP") Tone.BLUE else Tone.VIOLET, code = true)
            if (f.str("Hint").isNotEmpty()) Tag("疑似 " + f.str("Hint"), Tone.GREEN)
            if (f.optBoolean("Fragment")) Tag("IP 分片")
            Spacer(Modifier.weight(1f))
            Label("${f.optInt("Count")} 包", size = 14, bold = true)
            if (!expanded) IconLine(Glyph.ChevronRight, Muted, 16)
        }
        Gap(6)
        Label(f.str("Remote"), size = 15, mono = true)
        Gap(3)
        Label("本机 " + f.str("Local"), size = 13, color = Muted, mono = true)
        Gap(4)
        Label(if (expanded) "↑ ${f.optInt("Up")} 包 · ${bytes(f.optLong("UpBytes"))}    ↓ ${f.optInt("Down")} 包 · ${bytes(f.optLong("DownBytes"))}"
            else f.volume() + "    峰值 ${f.optInt("Peak")} 包/秒", size = 13, color = Body)
        if (expanded) {
            Gap(4)
            Label("PCAPNG 仅导出此连接，包含完整 IP 包。", size = 12, color = Muted)
        }
    }
}

@Composable
private fun Distribution(f: Json, field: String, title: String, labels: List<String>) {
    val values = remember(f, field) { labels.indices.map { f.getJSONArray(field).getInt(it) } }
    val max = maxOf(1, values.max())
    Section(title)
    values.forEachIndexed { i, n ->
        HLine(Modifier.fillMaxWidth().gutter().padding(vertical = 3.dp)) {
            Label(labels[i], Modifier.width(88.dp), 12, Body, mono = true)
            Box(Modifier.weight(1f).height(8.dp).background(Subtle, Soft)) {
                if (n > 0) Box(Modifier.fillMaxHeight().fillMaxWidth(n.toFloat() / max).background(Active, Soft))
            }
            Label(n.toString(), Modifier.width(68.dp), size = 12, mono = true, align = TextAlign.End)
        }
    }
}

@Composable
private fun PacketLine(p: Json, open: () -> Unit) {
    val up = p.getBoolean("Up")
    val color = if (up) Active else Blue
    HLine(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = open).gutter().padding(vertical = 11.dp), 10) {
        IconLine(if (up) Glyph.ArrowUp else Glyph.ArrowDown, color, 18)
        Column(Modifier.weight(1f)) {
            HLine(space = 5) {
                Label(p.packetTime(), Modifier.weight(1f), 14, mono = true)
                Label(p.packetInterval(), size = 12, color = if (p.optBoolean("Gap")) Gold else Muted)
            }
            Gap(3)
            HLine(space = 5) {
                val line = listOf("#${p.optInt("Number")}", if (up) "上行" else "下行", p.str("Flags"), p.str("Hint"))
                Label(line.filter(String::isNotEmpty).joinToString(" · "), Modifier.weight(1f), 13, color)
                Label("${p.getInt("Length")} B", size = 14, bold = true)
            }
        }
        IconLine(Glyph.ChevronRight, Faint, 15)
    }
}

@Composable
private fun JumpToPacket(total: Int, close: () -> Unit, seek: (Int) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    val n = text.toIntOrNull()?.takeIf { it in 1..total }
    Sheet("按包序号跳转", close, footer = {
        Footer("跳转", "取消", close, enabled = n != null) { n?.let(seek) }
    }) {
        Note("输入 1 到 $total 之间的序号，目标包会排在本页首行。")
        Entry(text, Modifier.fillMaxWidth().gutter(), "包序号") { next ->
            if (next.length <= 9 && next.all { it in '0'..'9' }) text = next
        }
        Gap(12)
    }
}

@Composable
private fun RateChart(page: Json, high: Int, seek: (Int) -> Unit) {
    val rows = remember(page) { page.optJSONArray("Rates")?.objects().orEmpty() }
    val peak = rows.maxOfOrNull { it.optInt("Count") } ?: return
    Section("双向包数 · 截至 #$high")
    rows.forEach { row ->
        val n = row.optInt("Count")
        HLine(Modifier.fillMaxWidth().clickable(enabled = n > 0, role = Role.Button) {
            seek(row.getInt("Last"))
        }.gutter().padding(vertical = 6.dp)) {
            Label(stamp(row.getLong("Second") * 1000), Modifier.width(88.dp), 13, Body, mono = true)
            Box(Modifier.weight(1f).height(8.dp).background(Subtle, Soft)) {
                if (n > 0) Box(Modifier.fillMaxHeight().fillMaxWidth(n.toFloat() / peak).background(Blue, Soft))
            }
            Label(n.toString(), Modifier.width(68.dp), 12, mono = true, align = TextAlign.End)
        }
    }
    Note("显示至本页首包的最近 12 秒，首尾秒可能不完整。点按可跳转到该秒的最后一个已记录包。")
}
