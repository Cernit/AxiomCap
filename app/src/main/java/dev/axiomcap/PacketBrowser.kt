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
        optBoolean("Gap") -> uiText(R.string.recording_gap)
        us < 0 -> uiText(R.string.first_packet)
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
                    app.message = uiText(R.string.exported_pcapng, bytes(n))
                } finally {
                    writing = false
                }
            }
        }
    }
    if (writing) Label(uiText(R.string.packetbrowser_exporting), color = Muted)
    else Link("PCAPNG", Active, Glyph.Share) {
        val suffix = if (flow == 0) "" else "-$flow"
        save.launch("axiom-${session.take(8)}$suffix.pcapng")
    }
}

// Keep a visible page while a newer checkpoint is being read.
@Composable
internal fun CheckpointRead(
    liveRevision: Any?, vararg keys: Any?, subject: String = uiText(R.string.raw_packets), read: suspend () -> Json, render: @Composable (Json) -> Unit,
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
            error = e.message ?: uiText(R.string.couldnt_read, subject)
        }
    }
    when {
        error.isNotEmpty() -> Empty(Glyph.TriangleAlert, uiText(R.string.cant_read, subject), error) {
            Link(uiText(R.string.retry), Active) { retry++ }
        }
        result == null -> Note(uiText(R.string.reading))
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
    InfoRow(uiText(R.string.search_packets), term, mono = true, color = Active, icon = Glyph.Activity) { open(term) }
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
        flow > 0 -> Page(uiText(R.string.packet_timeline), { flow = 0 }, action = { ExportPackets(app, session, flow) }) {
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
                                val rate = if (live && number == 0) uiText(R.string.last_second, previousRate(f)) else ""
                                Label(uiText(R.string.label_1peak_packets_s, rate, f.optInt("Peak")), Modifier.weight(1f), 13, Body)
                                Link(if (stats >= 0) uiText(R.string.hide_statistics) else uiText(R.string.view_statistics), Active) { stats = if (stats == -1) 0 else -1 }
                            }
                            if (stats >= 0) {
                                Box(Modifier.gutter()) {
                                    Segments(listOf(uiText(R.string.packet_rate), uiText(R.string.packet_length), uiText(R.string.arrival_gap)), stats, 38) { stats = it }
                                }
                                when (stats) {
                                    0 -> RateChart(page, high, ::seek)
                                    1 -> Distribution(f, "Sizes", uiText(R.string.ip_packet_length_b), listOf("<128", "128–255", "256–511", "512–1023", "1024–1279", "≥1280"))
                                    2 -> {
                                        Distribution(f, "Gaps", uiText(R.string.packet_arrival_gap_ms), listOf("<1", "1–5", "5–10", "10–20", "20–50", "≥50"))
                                        Note(uiText(R.string.gaps_use_adjacent_packets_in_both))
                                    }
                                }
                            }
                            HLine(Modifier.fillMaxWidth().background(Subtle).gutter()) {
                                Label(uiText(R.string.packetbrowser_newest_first, high, low), Modifier.weight(1f), 13, Muted)
                                Link(uiText(R.string.jump), Active) { jumping = true }
                            }
                        }
                        items(items) { p ->
                            PacketLine(p) { packet = p.getLong("Position") }
                            DividerLine()
                        }
                    }
                }
                if (low > 1 || number > 0) FooterRow {
                    Act(uiText(R.string.previous_page), Modifier.weight(1f), Style.Alt, enabled = number > 0, height = 40) {
                        seek(if (high + 64 >= total) 0 else high + 64)
                    }
                    if (number > 0) Link(uiText(R.string.back_to_latest), Active) { seek(0) }
                    Act(uiText(R.string.next_page), Modifier.weight(1f), Style.Alt, enabled = low > 1, height = 40) {
                        seek(low - 1)
                    }
                }
            }
        }
        else -> Page(uiText(R.string.raw_packets), back, action = {
            if ((status?.count ?: 0) > 0) ExportPackets(app, session, 0)
        }) {
            Entry(term, Modifier.fillMaxWidth().gutter().padding(vertical = 8.dp), uiText(R.string.search_ip_port_or_protocol), mono = false) {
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
                                Label(uiText(R.string.connections_packets, page.optInt("Count"), page.optLong("Packets")), Modifier.weight(1f), 16, bold = true)
                                if (live) Tag(if (app.capturePaused) uiText(R.string.paused) else uiText(R.string.recording), Tone.ORANGE)
                            }
                            Gap(5)
                            Label(page.volume(), size = 14, color = Body, mono = true)
                        }
                        if (status != null && (status.missed > 0 || status.issue.isNotBlank())) {
                            Note(listOf(status.issue, uiText(R.string.missed_packets_queue_storage_connection_limit, status.missed, status.queue, status.storage, status.overflow, status.invalid))
                                .filter(String::isNotBlank).joinToString("\n"), true)
                        }
                        Note(uiText(R.string.app_side_tun_sorted_by_ip, if (live) uiText(R.string.currently_saved) else ""))
                        if (items.isEmpty()) Note(if (term.isEmpty()) uiText(R.string.no_saved_tcp_or_udp_packets) else uiText(R.string.no_matching_connections))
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
                    Act(uiText(R.string.previous_page), Modifier.weight(1f), Style.Alt, enabled = offset > 0, height = 40) {
                        overview.requestScrollToItem(0)
                        offset = maxOf(0, offset - 64)
                    }
                    Label(uiText(R.string.total, matched), size = 13, color = Body)
                    Act(uiText(R.string.next_page), Modifier.weight(1f), Style.Alt, enabled = offset + items.size < matched, height = 40) {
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
            if (f.str("Hint").isNotEmpty()) Tag(uiText(R.string.packetbrowser_likely) + f.str("Hint"), Tone.GREEN)
            if (f.optBoolean("Fragment")) Tag(uiText(R.string.ip_fragment))
            Spacer(Modifier.weight(1f))
            Label(uiText(R.string.packets, f.optInt("Count")), size = 14, bold = true)
            if (!expanded) IconLine(Glyph.ChevronRight, Muted, 16)
        }
        Gap(6)
        Label(f.str("Remote"), size = 15, mono = true)
        Gap(3)
        Label(uiText(R.string.packetbrowser_local) + f.str("Local"), size = 13, color = Muted, mono = true)
        Gap(4)
        Label(if (expanded) uiText(R.string.packets_packets, f.optInt("Up"), bytes(f.optLong("UpBytes")), f.optInt("Down"), bytes(f.optLong("DownBytes")))
            else f.volume() + uiText(R.string.peak_packets_s, f.optInt("Peak")), size = 13, color = Body)
        if (expanded) {
            Gap(4)
            Label(uiText(R.string.pcapng_exports_full_ip_packets_for), size = 12, color = Muted)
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
                val line = listOf("#${p.optInt("Number")}", if (up) uiText(R.string.upload) else uiText(R.string.connectioncontents_download), p.str("Flags"), p.str("Hint"))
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
    Sheet(uiText(R.string.jump_to_packet_number), close, footer = {
        Footer(uiText(R.string.jump), uiText(R.string.cancel), close, enabled = n != null) { n?.let(seek) }
    }) {
        Note(uiText(R.string.enter_a_number_from_to_the, total))
        Entry(text, Modifier.fillMaxWidth().gutter(), uiText(R.string.packet_number)) { next ->
            if (next.length <= 9 && next.all { it in '0'..'9' }) text = next
        }
        Gap(12)
    }
}

@Composable
private fun RateChart(page: Json, high: Int, seek: (Int) -> Unit) {
    val rows = remember(page) { page.optJSONArray("Rates")?.objects().orEmpty() }
    val peak = rows.maxOfOrNull { it.optInt("Count") } ?: return
    Section(uiText(R.string.both_directions_through, high))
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
    Note(uiText(R.string.last_seconds_up_to_the_first))
}
