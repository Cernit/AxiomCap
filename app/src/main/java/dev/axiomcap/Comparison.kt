package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*

// Use the session's loaded rows, even when the list is showing only failures.
// SiteScope keeps escaped paths intact and ignores just the query string.
internal fun relatedRequests(current: Json, rows: List<Json>): List<Json> {
    val session = current.str("Session")
    val id = current.str("ID")
    val route = SiteScope(current.str("Origin"), current.str("Method"), current.str("Path").substringBefore('?'))
    if (current.ticket() || session.isEmpty() || route.method.isBlank() || route.path.isBlank()) return emptyList()
    val host = current.str("Host")
    if (route.origin.isEmpty() && host.isEmpty()) return emptyList()
    return rows.filter { row ->
        row.str("ID") != id && row.str("Session") == session && !row.ticket() &&
            !row.isReplay() && route.matches(row) &&
            (route.origin.isNotEmpty() || host.equals(row.str("Host"), true) &&
                current.optInt("Port") == row.optInt("Port") &&
                current.str("Protocol").substringBefore('/') == row.str("Protocol").substringBefore('/'))
    }
}

@Composable
internal fun WithRecordComparison(
    app: CapApp, showTiming: Boolean = true, action: @Composable RowScope.() -> Unit = {},
    session: String? = null,
    content: @Composable (compare: (String, String) -> Unit) -> Unit,
) {
    var requested by retain { mutableStateOf<Pair<String, String>?>(null) }
    var records by retain { mutableStateOf<Pair<Json, Json>?>(null) }
    LaunchedEffect(requested) {
        val ids = requested ?: return@LaunchedEffect
        if (records != null) return@LaunchedEffect
        try {
            records = if (session != null) app.readRecord(session, ids.first) to app.readRecord(session, ids.second)
                else withContext(Dispatchers.Default) { localDetail(ids.first) to localDetail(ids.second) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            requested = null
            app.message = e.message ?: "无法读取所选记录"
        }
    }
    Box(Modifier.fillMaxSize()) {
        Box(if (records == null) Modifier else Modifier.clearAndSetSemantics {}) {
            content { a, b -> if (requested == null) requested = a to b }
        }
        if (requested != null && records == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        records?.let { (a, b) ->
            RecordComparer(app, a, b, showTiming, action) {
                records = null
                requested = null
            }
        }
    }
}

@Composable
fun RecordComparer(
    app: CapApp, first: Json?, second: Json? = null, showTiming: Boolean = true,
    action: @Composable RowScope.() -> Unit = {}, close: () -> Unit,
) {
    // Keep the selected messages across rotation, without serializing their bodies into a Bundle.
    var a by retain { mutableStateOf(first) }
    var b by retain { mutableStateOf(second) }
    var restart by retain { mutableStateOf(false) }
    var candidate by retain { mutableStateOf<Json?>(null) }
    var choosing by retain { mutableIntStateOf(if (first == null) 0 else if (second == null) 1 else -1) }
    if (choosing >= 0) {
        val left = choosing == 0
        val other = if (restart) candidate else if (left) b else a
        key(choosing) {
            ComparePicker(
                app, if (left) "A" else "B", other,
                fromDetail = first != null && second == null && !restart && other != null,
                back = {
                    when {
                        restart -> {
                            restart = false
                            candidate = null
                            choosing = -1
                        }
                        a != null && b != null -> choosing = -1
                        first == null && !left -> choosing = 0
                        else -> close()
                    }
                },
            ) { record ->
                when {
                    restart && left -> {
                        candidate = record
                        choosing = 1
                    }
                    restart -> {
                        a = candidate
                        b = record
                        candidate = null
                        restart = false
                        choosing = -1
                    }
                    else -> {
                        if (left) a = record else b = record
                        choosing = if (b == null) 1 else -1
                    }
                }
            }
        }
        return
    }
    val before = a ?: return
    val after = b ?: return
    Page("记录对比", close, action = action, footer = {
        Dock {
            Act("重选记录", Modifier.weight(1f), Style.Alt, icon = Glyph.ListFilter, height = 44) {
                restart = true
                choosing = 0
            }
            Act("完成", Modifier.weight(1.3f), icon = Glyph.Check, height = 44, click = close)
        }
    }) {
        ComparisonTable(before, after, replay = false, showTiming = showTiming) {
            CompareHeader(app, before, after, { choosing = 0 }, { choosing = 1 }, showTiming) {
                a = after
                b = before
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CompareHeader(
    app: CapApp, a: Json, b: Json, left: (() -> Unit)? = null, right: (() -> Unit)? = null,
    showTiming: Boolean = true, swap: () -> Unit,
) {
    @Composable
    fun RowScope.Side(row: Json, slot: String, open: (() -> Unit)?) {
        Column(Modifier.weight(1f).tap(open).padding(vertical = 10.dp)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                Tag(slot, if (slot == "A") Tone.NEUTRAL else Tone.BLUE, code = true)
                Label(app.number(row), size = 12, mono = true, color = Body)
                if (open != null) IconLine(Glyph.ChevronDown, Muted, 14)
                Label(stamp(row.optLong("At"), "HH:mm:ss.SSS"), size = 12, mono = true, color = Muted)
            }
            Gap(4)
            Endpoint(row.str("Path").ifEmpty { row.title() }, size = 13, lines = 2)
            if (a.str("Origin") != b.str("Origin") || a.str("Method") != b.str("Method"))
                Label(row.str("Method") + " " + row.title(), size = 12, color = Muted, lines = 2, mono = true)
            Gap(4)
            HLine(space = 6) {
                if (row.clientCode() > 0) StatusCode(row.clientCode()) else Label(row.str("State"), size = 12, color = Body)
                if (showTiming && row.hasTiming()) Label(row.optLong("Duration").durationLabel(), size = 12, mono = true,
                    color = if (row.optLong("Duration") >= 500) Active else Muted)
            }
        }
    }
    HLine(Modifier.fillMaxWidth().gutter(), 6) {
        Side(a, "A", left)
        TinyButton(Glyph.Compare, "交换", box = 42, onClick = swap)
        Side(b, "B", right)
    }
}

@Composable
private fun ComparePicker(
    app: CapApp,
    slot: String,
    other: Json?,
    fromDetail: Boolean,
    back: () -> Unit,
    choose: (Json) -> Unit,
) {
    var query by retain { mutableStateOf("") }
    val current = if (fromDetail && other != null) other.str("Session") else app.viewedSession
    val candidates = remember(app.inspectionRows, other) {
        app.inspectionRows.filter { it.http() && !it.ticket() && it.str("ID") != other?.str("ID") }
    }
    val session = remember(candidates, current) { candidates.filter { it.str("Session") == current } }
    val related = remember(session, other, fromDetail) {
        if (fromDetail && other != null) app.relations(other) else null
    }
    // Keep the selected scope stable if a live capture adds or evicts matches.
    val showRelated = retain { !related?.sameRoute.isNullOrEmpty() }
    var laterOnly by retain { mutableStateOf(false) }
    val labels = if (showRelated) listOf("同类请求", "当前会话", "已加载记录") else listOf("当前会话", "所有内存记录")
    val paged = current == app.viewedSession && app.pagedSession
    var selected by retain { mutableIntStateOf(if (session.isEmpty() && !paged) labels.lastIndex else 0) }
    val request = if (paged && selected == labels.lastIndex - 1)
        app.sessionQuery(RecordFilter(query), 1).copy(picker = true, exclude = other?.str("ID").orEmpty()) else null
    val pool = when {
        showRelated && selected == 0 -> if (laterOnly) related?.laterSameTarget.orEmpty() else related?.sameRoute.orEmpty()
        selected == labels.lastIndex -> candidates
        else -> session
    }
    val choices = remember(query, pool, request) {
        if (request != null) emptyList() else app.selectRows(pool, RecordFilter(query), preserveOrder = true)
    }
    var loading by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    Page("选择记录 $slot", back) {
        val list = rememberLazyListState()
        val window = rememberSessionWindow(app, request, list, if (other == null) 1 else 2)
        val page = window?.page
        val count = page?.count ?: choices.size
        LaunchedEffect(query, selected) { list.requestScrollToItem(0) }
        // Keep the candidates reachable in landscape and with the keyboard open.
        LazyColumn(Modifier.fillMaxSize(), state = list) {
            if (other != null) item { CompareSource(app, other, if (slot == "A") "B" else "A") }
            item {
                BoxWithConstraints(Modifier.gutter().padding(top = 12.dp)) {
                    val search: @Composable () -> Unit = {
                        Search(query, "搜索路径、域名或备注", Modifier.fillMaxWidth()) { query = it }
                    }
                    val tabs: @Composable () -> Unit = { Segments(labels, selected, 40) { selected = it } }
                    if (maxWidth / LocalDensity.current.fontScale >= 520.dp) {
                        HLine {
                            Box(Modifier.weight(1f)) { search() }
                            Box(Modifier.weight(1.2f)) { tabs() }
                        }
                    } else Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        search()
                        tabs()
                    }
                }
                if (showRelated && selected == 0) {
                    HLine(Modifier.gutter()) {
                        Label("仅看后续同目标请求 · ${related?.laterSameTarget.orEmpty().size} 条", Modifier.weight(1f), color = Body)
                        Toggle(laterOnly, "仅看后续同目标请求") { laterOnly = it }
                    }
                    Note(if (laterOnly) "含查询串的目标相同且开始时间更晚，不能据此认定为业务重试。"
                        else "同一会话、站点、方法和路径，忽略查询参数。")
                } else Note("选择一条 HTTP 记录进行本地对比。可先在历史中打开其他会话。")
                if (loading || window?.busy == true) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (issue.isNotEmpty()) Note(issue, true)
                if (window != null && window.issue.isNotEmpty()) Note(window.issue, true)
            }
            if (count == 0 && window?.busy != true && window?.issue.isNullOrEmpty()) item {
                Empty(Glyph.Compare, "没有可选的记录", if (query.isNotBlank()) "请尝试其他关键词或切换范围。"
                    else "需要两条不同的 HTTP 记录，等待处理的断点不参与对比。")
            }
            items(count, key = { (page?.get(it) ?: choices.getOrNull(it))?.str("ID") ?: "loading-$it" }) { i ->
                val row = page?.get(i) ?: choices.getOrNull(i)
                if (row == null) LoadingRow() else CompareSource(app, row, "") {
                    if (!loading) {
                        loading = true
                        scope.launch {
                            try {
                                val record = app.readRecord(row.str("Session"), row.str("ID"))
                                choose(record)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                issue = e.message ?: "读取记录失败"
                            } finally {
                                loading = false
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CompareSource(app: CapApp, x: Json, slot: String, click: (() -> Unit)? = null) {
    HLine(Modifier.fillMaxWidth().recordMark(x).tap(click).gutter().padding(vertical = 10.dp)) {
        if (slot.isNotEmpty()) Pill(slot, color = if (slot == "A") Danger else Green)
        Column(Modifier.weight(1f)) {
            HLine(space = 7) {
                Label(x.str("Method").ifBlank { "HTTP" }, color = x.methodColor(), mono = true)
                Label(x.str("Path").ifEmpty { x.title() }, Modifier.weight(1f), mono = true, lines = 2)
                if (x.clientCode() > 0) StatusCode(x.clientCode()) else Label(x.str("State"), size = 12, color = Body)
            }
            Gap(3)
            Label(x.str("Origin").ifEmpty { x.title() }, size = 12, color = Muted, lines = 1)
            HLine(space = 6) {
                Label(app.number(x), size = 12, color = Muted, mono = true)
                Label(stamp(x.optLong("At"), "MM-dd HH:mm:ss.SSS"), Modifier.weight(1f), size = 12, color = Body)
                if (x.hasTiming()) Label(x.optLong("Duration").durationLabel(), size = 12, color = Muted, mono = true)
            }
            if (slot.isEmpty() && x.str("Comment").isNotEmpty())
                Label(x.str("Comment"), size = 13, color = Body, lines = 1)
        }
        if (click != null) IconLine(Glyph.ChevronRight, Faint, 16)
    }
    DividerLine()
}

@Composable
fun Comparison(
    app: CapApp,
    x: Json,
    parent: Json?,
    back: () -> Unit,
    detail: () -> Unit,
    edit: () -> Unit,
) {
    var reversed by remember { mutableStateOf(false) }
    PreviewPage(
        app,
        "重放对比",
        back,
        action = { TinyButton(Glyph.History, "重放记录详情", onClick = detail) },
        footer = {
            Footer(
                "再次编辑",
                if (parent == null) "返回列表" else "查看原记录",
                { if (parent != null) app.selected = parent.str("ID") else back() },
                x.optBoolean("CanReplay"),
                edit,
            )
        },
    ) {
        val before = if (reversed && parent != null) x else parent
        val after = if (reversed && parent != null) parent else x
        ComparisonTable(before, after, replay = true, reversed = reversed, detail = detail) {
            if (before != null) {
                CompareHeader(app, before, after) { reversed = !reversed }
                Label(if (reversed) "A 重放 · B 原记录" else "A 原记录 · B 重放", Modifier.gutter(), 12, Muted)
            } else {
                RequestTitle(app, x)
                Note("原记录不在当前内存中。", true)
            }
            if (x.str("State") != "已完成") Note(x.str("State") + "  " + x.str("Note"), true)
            if (x.str("State") == "重放失败") Note("请求可能已到达服务端，请先核对处理结果，避免重复提交。", true)
        }
    }
}

@Composable
internal fun ComparisonTable(
    a: Json?,
    b: Json,
    replay: Boolean,
    reversed: Boolean = false,
    detail: (() -> Unit)? = null,
    showTiming: Boolean = true,
    heading: @Composable () -> Unit,
) {
    var response by retain {
        mutableStateOf(replay || a?.viewedMessage(true, false) != null || b.viewedMessage(true, false) != null)
    }
    var part by retain { mutableStateOf(if (response) ComparePart.BODY else ComparePart.PARAMETERS) }
    var only by retain { mutableStateOf(true) }
    var edited by retain { mutableStateOf(false) }
    val before = a?.viewedMessage(response, edited)
    val after = b.viewedMessage(response, edited)
    val responseRows = if (response && part == ComparePart.BODY) a to b else null
    var readError by remember(before, after, part, responseRows) { mutableStateOf<String?>(null) }
    val data by key(before, after, part, responseRows) {
        produceState<Differences?>(null) {
            try {
                value = withContext(Dispatchers.Default) { SnapshotMessages().compare(before, after, part, responseRows) }
            } catch (e: IllegalStateException) {
                readError = e.messageReadError()
            }
        }
    }
    val labels = if (!replay) "A" to "B" else if (reversed) "重放" to "原记录" else "原记录" to "重放"
    val tabs = if (response) listOf("响应头", "响应正文", "原始字节")
        else listOf("请求参数", "请求头", "请求正文", "原始字节")
    val offset = if (response) 1 else 0
    val versionKey = if (response) "Delivered" else "Sent"
    val versions = listOfNotNull(a, b).any {
        !it.isNull(versionKey) && (!response || !it.isNull("Response"))
    }
    var expanded by remember(before, after, part) { mutableStateOf<FieldDiff?>(null) }
    val summary = remember(data, showTiming) {
        data?.formattedSummary().orEmpty().filterIndexed { i, _ -> showTiming || i != 1 }
    }
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            heading()
            Tabs(listOf("请求", "响应"), if (response) 1 else 0) {
                response = it == 1
                if (response && part == ComparePart.PARAMETERS) part = ComparePart.BODY
                edited = false
            }
            if (versions) {
                val label = if (response) "比较实际交付版本" else "比较实际发送版本"
                HLine(Modifier.gutter()) {
                    Label(label, Modifier.weight(1f), color = Body)
                    Toggle(edited, label) { edited = it }
                }
            }
            if (response && listOfNotNull(a, b).any { it.isNull("Response") && !it.isNull("Delivered") })
                Note("无上游响应的记录使用本地交付版本。")
            Box(Modifier.gutter().padding(top = 10.dp)) {
                Segments(tabs, part.ordinal - offset, 36) { part = ComparePart.entries[it + offset] }
            }
        }
        val result = data
        val error = readError
        if (error != null) item { Note(error, true) }
        else if (result == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        else {
            val byteMode = result.byteChanges != null
            val fields = summary + result.fields
            val changed = fields.filter { it.changed }
            val visible = if (only) changed else fields
            item {
                HLine(Modifier.fillMaxWidth().gutter().heightIn(min = 48.dp), 7) {
                    val count = if (byteMode) "${result.byteChanges} 字节不同" else "${visible.size} 个字段"
                    Label(count, Modifier.weight(1f), 13, Muted)
                    Label("只看差异", size = 13, color = Body)
                    Toggle(only, "仅看差异") { only = it }
                }
                result.notices.forEach { Note(it) }
                if (visible.isEmpty()) Note(if (fields.isEmpty()) "没有可比较的内容。" else "已比较的内容没有差异。")
            }
            items(visible) { field ->
                val delta = if (showTiming && summary.getOrNull(1) === field) result.durationDeltaMs ?: 0L else 0L
                DifferenceRow(field, delta) { expanded = field }
            }
        }
        item {
            Gap(12)
            if (detail != null) InfoRow("查看重放请求与响应", "记录详情", click = detail)
            Gap(12)
        }
    }
    expanded?.let { f ->
        Sheet("差异详情", { expanded = null }) {
            Label(f.name, Modifier.gutter(), mono = true)
            listOf(labels.first to f.a, labels.second to f.b).forEach { (label, value) ->
                Section(label) { if (value != null) CopyTextButton("复制$label", value) }
                BodyText(value ?: "—")
            }
        }
    }
}

internal fun Differences.formattedSummary(): List<FieldDiff> = summary.mapIndexed { index, f ->
    when (index) {
        1 -> f.copy(name = "耗时", a = f.a?.let { "$it ms" }, b = f.b?.let { "$it ms" })
        2 -> {
            val left = f.a?.let { bytes(it.toLong()) }
            val right = f.b?.let { bytes(it.toLong()) }
            if (f.changed && left == right) f.copy(name = "响应大小", a = "${f.a} B", b = "${f.b} B")
            else f.copy(name = "响应大小", a = left, b = right)
        }
        else -> f
    }
}

@Composable
private fun DifferenceRow(field: FieldDiff, delta: Long, expand: () -> Unit) {
    val bytes = field.isByteBlock
    val a = field.a
    val b = field.b
    val long = maxOf(a?.length ?: 0, b?.length ?: 0) > 96 || a?.contains('\n') == true || b?.contains('\n') == true
    Column(Modifier.fillMaxWidth().clickable(onClick = expand).gutter().padding(vertical = 6.dp)) {
        HLine {
            Label(field.name, Modifier.weight(1f), color = Body, mono = true, lines = 3)
            if (delta != 0L) Label(if (delta < 0L) "减少 ${-delta} ms" else "增加 $delta ms",
                size = 12, color = if (delta < 0) Green else Danger)
            if (long) Label("展开", size = 12, color = Active)
        }
        Gap(6)
        if (bytes || long) {
            DiffValue(a, b, Danger, Rose, bytes, Modifier.fillMaxWidth())
            Gap(4)
            DiffValue(b, a, Green, Pale, bytes, Modifier.fillMaxWidth())
        } else HLine {
            DiffValue(a, b, Danger, Rose, false, Modifier.weight(1f))
            DiffValue(b, a, Green, Pale, false, Modifier.weight(1f))
        }
    }
}

@Composable
private fun DiffValue(
    value: String?,
    other: String?,
    color: Color,
    background: Color,
    bytes: Boolean,
    modifier: Modifier,
) {
    val changed = value != other
    val line = remember(value, other, bytes, color) {
        buildAnnotatedString {
            val style = SpanStyle(color = color, fontWeight = FontWeight.SemiBold)
            if (value == null) append("—")
            else if (value.isEmpty()) append("（空）")
            else if (bytes) {
                append(value)
                for (i in 0 until value.lastIndex step 3) {
                    if (other == null || !other.regionMatches(i, value, i, 2))
                        addStyle(style, i, i + 2)
                }
            } else {
                val start = if (other == null || !changed) 0 else value.commonPrefixWith(other).length
                var cut = if (value.length > 160) (start - 30).coerceIn(0, value.length - 120) else 0
                if (cut > 0 && value[cut].isLowSurrogate()) cut--
                var end = minOf(value.length, cut + 160)
                if (end < value.length && value[end].isLowSurrogate()) end--
                if (cut > 0) append("…")
                val offset = length
                append(value.substring(cut, end))
                if (end < value.length) append("…")
                if (changed && start < end) {
                    val last = value.length - value.drop(start).commonSuffixWith(other.orEmpty().drop(start)).length
                    if (last > start) addStyle(style, offset + start - cut, offset + minOf(end, last) - cut)
                }
            }
        }
    }
    Text(
        line,
        modifier.background(if (changed) background else Base, Soft).padding(6.dp),
        color = if (changed) Ink else Body,
        fontSize = 13.sp,
        lineHeight = 19.sp,
        fontFamily = Mono,
    )
}
