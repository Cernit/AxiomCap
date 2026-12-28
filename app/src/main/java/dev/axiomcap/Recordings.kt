package dev.axiomcap

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

// JNI reads happen off the UI thread. Key changes discard obsolete search
// results without ever loading the whole capture into Compose or the engine.
internal class RecordingResult(val value: Json?, val error: String, val retry: () -> Unit)

@Composable
internal fun rememberRecording(vararg keys: Any?, read: suspend () -> Json): RecordingResult =
    key(keys.toList()) {
        var value by remember { mutableStateOf<Json?>(null) }
        var error by remember { mutableStateOf("") }
        var attempt by remember { mutableIntStateOf(0) }
        LaunchedEffect(attempt) {
            try {
                value = read()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message?.take(180).orEmpty().ifBlank { "请检查本机记录文件" }
            }
        }
        RecordingResult(value, error) { error = ""; attempt++ }
    }

@Composable
internal fun RecordingRead(
    vararg keys: Any?,
    back: (() -> Unit)? = null,
    read: suspend () -> Json,
    render: @Composable (Json) -> Unit,
) {
    val result = rememberRecording(*keys, read = read)
    when {
        result.error.isNotBlank() -> RecordingError(result, back)
        result.value == null -> Note("正在读取…")
        else -> key(keys.toList()) { render(result.value) }
    }
}

@Composable
internal fun RecordingError(result: RecordingResult, back: (() -> Unit)? = null) {
    Empty(Glyph.TriangleAlert, "无法读取记录", result.error) {
        HLine {
            if (back != null) Link("返回", click = back)
            Link("重试", Active, click = result.retry)
        }
    }
}

private val filters = linkedMapOf(
    "" to "全部", "replay" to "重发", "issues" to "有发现", "large" to "大正文",
    "errors" to "异常", "marked" to "已标记", "http" to "HTTP",
)

@Composable
internal fun RecordingRows(app: CapApp, session: String, initialFilter: String = "", back: () -> Unit) {
    var query by remember { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(initialFilter) }
    // The search text may be private. Reset its page too on recreation.
    var start by remember { mutableIntStateOf(0) }
    var id by rememberSaveable { mutableStateOf("") }
    var position by rememberSaveable { mutableLongStateOf(0L) }
    var marking by rememberSaveable { mutableStateOf(false) }
    var since by rememberSaveable { mutableLongStateOf(0L) }
    var until by rememberSaveable { mutableLongStateOf(0L) }
    val state = key(start, query, filter, since, until) { rememberLazyListState() }
    if (id.isNotEmpty()) {
        val index = remember(id, position) { json("ID" to id, "Offset" to position) }
        RecordingDetail(app, session, index) { id = "" }
        return
    }
    Page("全部记录", back) {
        Box(Modifier.gutter().padding(vertical = 8.dp)) {
            Search(query, "主机、路径、应用、协议或状态码", Modifier.fillMaxWidth()) {
                if (it.length <= 240) { query = it; start = 0 }
            }
        }
        HLine(Modifier.horizontalScroll(rememberScrollState()).gutter().padding(vertical = 6.dp), 8) {
            filters.forEach { (value, label) ->
                Pill(label, color = if (filter == value) Active else Muted) { filter = value; start = 0 }
            }
        }
        RecordingRead(session, start, filter, query, since, until, read = {
            if (query.isNotBlank()) delay(280)
            app.recordings.read("recordPage", session, "Rev" to start, "Token" to query.trim(), "Action" to filter,
                "Since" to since, "Until" to until)
        }) { page ->
            val moments = remember(page) { page.moments() }
            if (marking) MomentPicker(moments, { marking = false }) { a, b -> since = a; until = b; start = 0 }
            if (moments.isNotEmpty()) HLine(Modifier.gutter()) {
                Label(if (since > 0) stamp(since) + if (until > 0) " – " + stamp(until) else " 之后" else "全部时间",
                    Modifier.weight(1f), size = 13, color = Muted)
                Link("时间标记", Active) { marking = true }
            }
            val rows = page.getJSONArray("Rows").objects()
            val size = page.getInt("PageSize")
            val n = page.getInt("Matches")
            if (page.optBoolean("Partial")) Note("文件尾部或部分记录受损，仅显示可读取的内容。", true)
            HLine(Modifier.gutter()) {
                Label("匹配 $n / ${page.optInt("Count")} 条", Modifier.weight(1f), size = 13, color = Muted)
                if (start > 0) Link("上一页", Active) { start = maxOf(0, start - size) }
                if (n > size) Label("${start / size + 1} / ${(n + size - 1) / size}", size = 13, color = Body)
                if (start + size < n) Link("下一页", Active) { start += size }
            }
            if (rows.isEmpty()) Empty(Glyph.Search, "没有匹配的记录", "搜索范围包含主机与路径，不含查询参数和正文。")
            else LazyColumn(Modifier.fillMaxSize(), state = state) {
                items(rows, key = { it.str("ID") }) { row ->
                    Column(Modifier.fillMaxWidth().clickable { id = row.str("ID"); position = row.getLong("Offset") }
                        .gutter().padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        HLine {
                            Label(row.str("Method").ifBlank { row.str("Protocol") }, size = 14, mono = true, color = Active)
                            Label(row.str("Host").ifBlank { row.str("App") }, Modifier.weight(1f), size = 15, bold = true, lines = 1)
                            val code = row.optInt("Code")
                            Label(if (code > 0) "$code" else row.str("State"), size = 14, color = if (code >= 400) Danger else Body)
                        }
                        val path = row.str("Path")
                        if (path.isNotBlank()) Label(path, mono = true, size = 13, lines = 2)
                        HLine {
                            Label(listOfNotNull(stamp(row.optLong("At"), "HH:mm:ss.SSS"), bytes(row.optLong("Size")),
                                "重发".takeIf { row.optBoolean("Replay") },
                                "大正文".takeIf { row.optBoolean("Large") }, "已标记".takeIf { row.optBoolean("Marked") }).joinToString(" · "),
                                Modifier.weight(1f), size = 12, color = Muted)
                            if (row.optInt("Issues") > 0) Label("${row.optInt("Issues")} 项发现", size = 13,
                                color = if (row.str("Severity") == "high") Danger else Gold)
                        }
                    }
                    DividerLine()
                }
            }
        }
    }
}

@Composable
internal fun RecordingDetail(app: CapApp, session: String, index: Json, back: () -> Unit) {
    val args = arrayOf("ID" to index.str("ID"), "Rev" to index.getLong("Offset"))
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var sent by rememberSaveable { mutableStateOf(false) }
    var delivered by rememberSaveable { mutableStateOf(false) }
    var inspect by remember { mutableIntStateOf(-1) }
    var packetTerm by rememberSaveable { mutableStateOf("") }
    var payload by rememberSaveable { mutableStateOf(false) }
    var reader by remember { mutableStateOf<Triple<String, Json, Int>?>(null) }
    var side by rememberSaveable { mutableStateOf("") }
    var input by remember { mutableStateOf<ByteArray?>(null) }
    val decode: (ByteArray) -> Unit = { input = it }
    androidx.activity.compose.BackHandler(onBack = back)
    RecordingRead(session, index, back = back, read = { app.recordings.read("recordDetail", session, *args, "Action" to "view") }) { result ->
        val x = result.getJSONObject("Row")
        val req = x.viewedMessage(response = false, actual = sent)
        val res = x.viewedMessage(response = true, actual = delivered)
        val stored = result.getJSONObject("Stored")
        val message = if (tab == 1) req else res
        val response = tab == 2
        val name = if (response) "res" else "req"
        val original = message != null && message === x.optJSONObject(if (response) "Response" else "Request")
        val saved = if (original && stored.optInt(name) > 0 && !result.optBoolean("Damaged"))
            SavedBody(session, index, name, stored.getInt(name)) else null
        val display = if (message != null && tab in 1..2) rememberBodyDisplay(message, saved) else null
        when {
            payload -> ConnectionContents(app, x) { payload = false }
            packetTerm.isNotEmpty() -> PacketBrowser(app, session, { packetTerm = "" }, packetTerm)
            input != null -> DecoderPage(input!!) { input = null }
            reader != null -> {
                val (title, m, mode) = reader!!
                val body = if (m === message && display != null) display else rememberBodyDisplay(m)
                BodyReader(title, m, mode, "", false, decode, body) { reader = null }
            }
            side.isNotBlank() -> RecordingSlices(app, session, index, side, stored.optInt(side), decode) { side = "" }
            inspect >= 0 && req != null -> InspectorPage(req, res, decode, inspect) { inspect = -1 }
            else -> Page("记录详情", back) {
                Scroll {
                    RequestTitle(app, x)
                    if (tab == 0) {
                        ContentLink(app, x) { payload = true }
                        PacketLink(app, x) { packetTerm = it }
                    }
                    RecordFindings(x, archived = true) { tab = it; sent = false; delivered = false }
                    if (result.optBoolean("Damaged")) Note("正文分段损坏，以下仅显示已验证的预览。", true)
                    if (req != null) Tabs(listOf("概览", "请求", "响应"), tab) { tab = it }
                    if (tab == 0 || req == null) {
                        InfoRow("时间", stamp(x.getLong("At"), "yyyy-MM-dd HH:mm:ss.SSS"), true)
                        InfoRow("状态", x.str("State"))
                        if (x.str("Note").isNotBlank()) Note(x.str("Note"))
                        if (x.str("Comment").isNotBlank()) InfoRow("备注", x.str("Comment"))
                        InfoRow("归属应用", x.str("App").ifBlank { "未知" })
                        InfoRow("协议", x.str("Protocol"), true)
                        if (x.str("IP").isNotBlank()) InfoRow("远端地址", x.str("IP"), true)
                        if (x.has("Simulation")) InfoRow("弱网模拟", x.simulationLabel())
                        HttpsResult(x)
                        ProtocolInfo(x)
                        x.hits().forEach { InfoRow("命中规则", it.str("Name")) }
                        if (x.has("Messages")) StreamMessages(x, 0, decode) { i, m ->
                            reader = Triple("消息 #$i", m, if (m.body().text() == null) 2 else 0)
                        }
                        Note("只读 · 这里是会话存档，展示已保存的请求、响应、检查结果和标注。")
                    } else if (message == null || display == null) {
                        Note("没有捕获到该侧内容。")
                    } else {
                        val local = response && x.isNull("Response")
                        if (!response && !x.isNull("Sent") || response && !x.isNull("Delivered") && !local) {
                            Box(Modifier.gutter().padding(vertical = 8.dp)) {
                                if (response) Segments(listOf("上游响应", "实际交付"), if (delivered) 1 else 0) { delivered = it == 1 }
                                else Segments(listOf("原始请求", "实际发送"), if (sent) 1 else 0) { sent = it == 1 }
                            }
                        }
                        if (local) Note("本地交付，无上游响应。")
                        key(tab, message) {
                            MessageContent(x, message, response, null, { inspect = if (response) 2 else 0 }, decode, local,
                                display = display, bodyActions = {
                                    if (saved != null) RecordingBodyActions(app, saved, message.optLong("Size")) { side = name }
                                }) {
                                reader = Triple(if (response) "响应预览" else "请求预览", message, it)
                            }
                        }
                    }
                }
            }
        }
    }
}

internal data class SavedBody(val session: String, val index: Json, val side: String, val size: Int)

@Composable
internal fun rememberBodyInfo(app: CapApp, row: Json, message: Json): RecordingResult? {
    val session = row.str("Session")
    val id = row.str("ID")
    if (message.optLong("Size") <= 0L || app.debug && session == app.session) return null
    val status = app.storedStatus(session) ?: return null
    if (status.closing) return null
    return rememberRecording(id, status.bytesWritten) {
        app.recordings.read("recordBodyInfo", session, "ID" to id)
    }
}

internal fun Json.savedBody(row: Json, side: String): SavedBody? {
    val size = getJSONObject("Stored").optInt(side)
    if (optBoolean("Damaged") || size <= 0) return null
    val index = json("ID" to row.str("ID"), "Offset" to getLong("Offset"))
    return SavedBody(row.str("Session"), index, side, size)
}

@Composable
internal fun SavedBodyActions(app: CapApp, info: RecordingResult?, saved: SavedBody?, size: Long, read: (SavedBody) -> Unit) {
    when {
        info == null -> return
        info.error.isNotBlank() -> RecordingError(info)
        info.value?.optBoolean("Damaged") == true -> Note("部分正文分段损坏，以下仅显示预览。", true)
        saved != null -> RecordingBodyActions(app, saved, size) { read(saved) }
    }
}

private const val chunkSize = 64 * 1024

@Composable
private fun RecordingBodyActions(
    app: CapApp, saved: SavedBody, size: Long, read: () -> Unit,
) {
    val (session, index, side, stored) = saved
    var writing by remember { mutableStateOf(false) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) {
            writing = true
            app.work {
                try {
                    val n = app.recordings.export(uri, session, index, side)
                    check(n == stored.toLong()) { "已保存的正文大小发生变化，请重新打开记录" }
                    app.message = "已导出 ${bytes(n)} 原始正文"
                } finally {
                    writing = false
                }
            }
        }
    }
    if (writing) Label("写入中", color = Muted)
    else Link("导出正文", Active, Glyph.Share) {
        export.launch("axiom-${index.str("ID").take(8)}-$side.bin")
    }
    if (stored < size || stored > chunkSize) {
        val title = if (side == "req") "请求正文" else "响应正文"
        val hint = if (stored < size) {
            // Rounding to KiB must not make a truncated body look complete.
            val exact = bytes(size) == bytes(stored.toLong())
            fun length(n: Long) = if (exact) "$n B" else bytes(n)
            "${title}共 ${length(size)}，仅保存前 ${length(stored.toLong())}"
        } else "${title}共 ${bytes(stored.toLong())}"
        HLine(Modifier.fillMaxWidth(), 4) {
            Label(hint, Modifier.weight(1f), size = 13, color = if (stored < size) Gold else Muted)
            if (stored > chunkSize) Link("分段查看", Active, click = read)
        }
    }
}

@Composable
internal fun RecordingSlices(
    app: CapApp, session: String, index: Json, side: String, size: Int, decode: (ByteArray) -> Unit, close: () -> Unit,
) {
    var page by rememberSaveable { mutableIntStateOf(0) }
    val offset = page * chunkSize
    val pages = (size + chunkSize - 1) / chunkSize
    androidx.activity.compose.BackHandler(onBack = close)
    Column(Modifier.fillMaxSize()) {
        HLine(Modifier.gutter()) {
            Act("上一段", Modifier.weight(1f), Style.Text, page > 0, height = 42, size = 14) { page-- }
            Label("${page + 1} / $pages 段", color = Active, size = 14)
            Act("下一段", Modifier.weight(1f), Style.Text, page + 1 < pages, height = 42, size = 14) { page++ }
        }
        RecordingRead(session, index, side, offset, back = close, read = {
            app.recordings.read("recordSlice", session, "ID" to index.str("ID"), "Rev" to index.getLong("Offset"),
                "Action" to side, "Offset" to offset)
        }) { result ->
            val m = remember(result) { json("Body" to result.str("Data"), "Size" to minOf(size - offset, chunkSize)) }
            BodyReader("字节 $offset–${minOf(size, offset + chunkSize) - 1}", m, if (m.body().text() == null) 2 else 1, "", false, decode, close = close)
        }
    }
}
