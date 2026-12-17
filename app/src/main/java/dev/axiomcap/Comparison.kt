package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*

@Composable
internal fun WithRecordComparison(
    app: CapApp, content: @Composable (compare: (String, String) -> Unit) -> Unit,
) {
    var requested by remember { mutableStateOf<Pair<String, String>?>(null) }
    var records by remember { mutableStateOf<Pair<Json, Json>?>(null) }
    LaunchedEffect(requested) {
        val ids = requested ?: return@LaunchedEffect
        try {
            records = withContext(Dispatchers.Default) {
                Bridge.invoke("detail", "ID" to ids.first) to Bridge.invoke("detail", "ID" to ids.second)
            }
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
            RecordComparer(app, a, b) {
                records = null
                requested = null
            }
        }
    }
}

@Composable
fun RecordComparer(app: CapApp, first: Json?, second: Json? = null, close: () -> Unit) {
    var a by remember { mutableStateOf(first) }
    var b by remember { mutableStateOf(second) }
    var choosing by remember { mutableIntStateOf(if (first == null) 0 else if (second == null) 1 else -1) }
    if (choosing >= 0) {
        val left = choosing == 0
        val other = if (left) b else a
        key(choosing) {
            ComparePicker(
                app, if (left) "A" else "B", other,
                back = {
                    when {
                        a != null && b != null -> choosing = -1
                        first == null && !left -> choosing = 0
                        else -> close()
                    }
                },
            ) { record ->
                if (left) a = record else b = record
                choosing = if (b == null) 1 else -1
            }
        }
        return
    }
    val before = a ?: return
    val after = b ?: return
    Page(
        "记录对比",
        close,
        action = {
            Link("交换", icon = Glyph.Compare) {
                a = after
                b = before
            }
        },
    ) {
        ComparisonTable(before, after, replay = false) {
            CompareSource(app, before, "A") { choosing = 0 }
            CompareSource(app, after, "B") { choosing = 1 }
        }
    }
}

@Composable
private fun ComparePicker(
    app: CapApp,
    slot: String,
    other: Json?,
    back: () -> Unit,
    choose: (Json) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val current = app.viewedSession
    val candidates = remember(app.rows, other) {
        app.rows.filter { it.http() && !it.ticket() && it.str("ID") != other?.str("ID") }
    }
    var all by remember { mutableStateOf(candidates.none { it.str("Session") == current }) }
    val choices = remember(query, candidates, all, current) {
        val filter = RecordFilter(query = query)
        candidates.filter { (all || it.str("Session") == current) && filter.matches(it, 0) }
    }
    var loading by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    Page("选择记录 $slot", back) {
        if (other != null) CompareSource(app, other, if (slot == "A") "B" else "A")
        Gap(12)
        Search(query, "搜索路径、域名或备注", Modifier.gutter().fillMaxWidth()) { query = it }
        Gap(12)
        Box(Modifier.gutter()) {
            Segments(listOf("当前会话", "所有内存记录"), if (all) 1 else 0, 40) { all = it == 1 }
        }
        Note("选择一条 HTTP 记录进行本地对比。可先在历史中打开其他会话。")
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (issue.isNotEmpty()) Note(issue, true)
        LazyColumn(Modifier.fillMaxSize()) {
            if (choices.isEmpty()) item {
                Empty(Glyph.Compare, "没有可选的记录", "需要两条不同的 HTTP 记录，等待处理的断点不参与对比。")
            }
            items(choices, key = { it.str("ID") }) { row ->
                CompareSource(app, row, "") {
                    if (!loading) {
                        loading = true
                        scope.launch {
                            try {
                                val record = withContext(Dispatchers.Default) {
                                    Bridge.invoke("detail", "ID" to row.str("ID"))
                                }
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
                Label(x.clientCode().takeIf { it > 0 }?.toString() ?: "—", mono = true)
            }
            Gap(3)
            Label(
                x.str("Origin").ifEmpty { x.title() } + "  ·  " + app.number(x) + "  ·  " +
                    stamp(x.optLong("At"), "MM-dd HH:mm:ss"),
                size = 12, color = Muted, lines = 2,
            )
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
        ComparisonTable(parent, x, replay = true, detail = detail) {
            RequestTitle(app, x)
            DividerLine(false)
            if (parent == null) Note("原记录不在当前内存中。", true)
            if (x.str("State") != "已完成") Note(x.str("State") + "  " + x.str("Note"), true)
        }
    }
}

@Composable
private fun ComparisonTable(
    a: Json?,
    b: Json,
    replay: Boolean,
    detail: (() -> Unit)? = null,
    heading: @Composable () -> Unit,
) {
    var response by remember {
        mutableStateOf(replay || a?.comparisonMessage(true, false) != null || b.comparisonMessage(true, false) != null)
    }
    var part by remember { mutableStateOf(if (response) ComparePart.BODY else ComparePart.PARAMETERS) }
    var only by remember { mutableStateOf(true) }
    var edited by remember { mutableStateOf(false) }
    val before = a?.comparisonMessage(response, edited)
    val after = b.comparisonMessage(response, edited)
    val data by key(before, after, part) {
        produceState<Differences?>(null) {
            value = withContext(Dispatchers.Default) { compareMessages(before, after, part) }
        }
    }
    val labels = if (replay) "原记录" to "重放" else "A" to "B"
    val tabs = if (response) listOf("响应头", "响应正文", "原始字节")
        else listOf("请求参数", "请求头", "请求正文", "原始字节")
    val offset = if (response) 1 else 0
    val versionKey = if (response) "Delivered" else "Sent"
    val versions = listOfNotNull(a, b).any {
        !it.isNull(versionKey) && (!response || !it.isNull("Response"))
    }
    var expanded by remember(before, after, part) { mutableStateOf<FieldDiff?>(null) }
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            heading()
            if (response) {
                fun timing(x: Json?) = if (x == null || !x.hasTiming()) "—"
                    else "${x.optLong("Duration")} ms"
                listOf(
                    Triple("响应", labels.first, labels.second),
                    Triple("状态码", before?.status(), after?.status()),
                    Triple("耗时", timing(a), timing(b)),
                    Triple("正文大小", before?.let { bytes(it.optLong("Size")) }, after?.let { bytes(it.optLong("Size")) }),
                ).forEachIndexed { i, (field, left, right) ->
                    HLine(Modifier.gutter().heightIn(min = 37.dp)) {
                        Label(field, Modifier.weight(.75f), 13, Muted)
                        Label(left ?: "—", Modifier.weight(1f), 13, mono = i != 0, lines = 2)
                        Label(right ?: "—", Modifier.weight(1f), 13, mono = i != 0, lines = 2)
                    }
                }
            }
            Gap(10)
            Box(Modifier.gutter()) {
                Segments(listOf("请求", "响应"), if (response) 1 else 0, 40) {
                    response = it == 1
                    if (response && part == ComparePart.PARAMETERS) part = ComparePart.BODY
                    edited = false
                }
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
            Tabs(tabs, part.ordinal - offset) { part = ComparePart.entries[it + offset] }
        }
        val result = data
        if (result == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        else {
            val changed = result.fields.filter { it.changed }
            val visible = if (only) changed else result.fields
            val byteMode = result.byteChanges != null
            item {
                val count = if (byteMode) "${result.byteChanges} 字节不同" else "${changed.size} 处变化"
                Section(count, "仅看差异") { Toggle(only, "仅看差异") { only = it } }
                result.notices.forEach { Note(it) }
                if (visible.isEmpty()) Note(if (result.fields.isEmpty()) "没有可比较的内容。" else "已比较的内容没有差异。")
                else
                    HLine(Modifier.fillMaxWidth().background(Base).gutter().padding(vertical = 7.dp)) {
                        Label(if (byteMode) "字节偏移" else "字段", Modifier.weight(1f), 13, Muted)
                        Label("${labels.first}  →  ${labels.second}", size = 13, color = Muted)
                    }
            }
            items(visible) { field -> DifferenceRow(field, byteMode) { expanded = field } }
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

@Composable
private fun DifferenceRow(field: FieldDiff, bytes: Boolean, expand: () -> Unit) {
    val a = field.a
    val b = field.b
    val long = maxOf(a?.length ?: 0, b?.length ?: 0) > 96 || a?.contains('\n') == true || b?.contains('\n') == true
    Column(Modifier.fillMaxWidth().clickable(onClick = expand).gutter().padding(vertical = 10.dp)) {
        HLine {
            Label(field.name, Modifier.weight(1f), color = Body, mono = true, lines = 3)
            if (long) Label("展开", size = 12, color = Active)
        }
        Gap(6)
        if (bytes || long) {
            DiffValue(a, b, Danger, Rose, bytes, Modifier.fillMaxWidth())
            Gap(4)
            DiffValue(b, a, Green, Pale, bytes, Modifier.fillMaxWidth())
        } else HLine {
            DiffValue(a, b, Danger, Rose, false, Modifier.weight(1f))
            IconLine(Glyph.ArrowRight, Faint, 16)
            DiffValue(b, a, Green, Pale, false, Modifier.weight(1f))
        }
    }
    DividerLine()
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
                for (i in value.indices step 3) {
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
        fontSize = 14.sp,
        lineHeight = 21.sp,
        fontFamily = Mono,
    )
}
