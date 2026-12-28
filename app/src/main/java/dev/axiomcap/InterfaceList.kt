package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp

@Composable
internal fun MethodBadge(route: InterfaceKey) {
    Tag(route.badge.take(12), when (route.badge) {
        "GET", "HEAD" -> Tone.GREEN
        "POST" -> Tone.BLUE
        "WS", "MQTT" -> Tone.VIOLET
        "RPC", "PUT", "PATCH" -> Tone.GOLD
        "DELETE" -> Tone.RED
        else -> Tone.NEUTRAL
    }, code = true)
}

@Composable
internal fun AnalysisChoice(text: String, checked: Boolean, icon: Glyph? = null, click: () -> Unit) {
    HLine(Modifier.clip(Soft).background(if (checked) Wash else Base)
        .semantics { selected = checked }.clickable(onClick = click)
        .heightIn(min = 38.dp).padding(horizontal = 11.dp, vertical = 6.dp), 5) {
        if (icon != null) IconLine(icon, if (checked) Active else Body, 15)
        Label(text, Modifier.widthIn(max = 240.dp), 13, if (checked) Active else Body, bold = checked, lines = 2)
    }
}

@Composable
internal fun InterfaceList(nav: WorkspaceNavigator, index: AnalysisIndex, view: AnalysisView, operations: () -> Unit) {
    var filters by rememberSaveable { mutableStateOf(false) }
    var adding by remember { mutableStateOf<SiteScope?>(null) }
    val term = view.search.trim()
    val protocol = view.protocol
    val compact = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() / fontScale < 350.dp }
    val sites = remember(index, term, protocol) {
        index.routes.values.filter { (protocol.isEmpty() || it.route.protocol == protocol) && it.matches(term) }
            .groupBy { it.route.origin }.entries.sortedByDescending { site -> site.value.sumOf { it.records.size } }
    }
    val open = view.expandedOrigin ?: sites.firstOrNull()?.key
    val list = view.listState("sites")
    fun reset() {
        view.collapsed = emptySet()
        view.expandedOrigin = null
        list.requestScrollToItem(0)
    }
    HLine(Modifier.fillMaxWidth().gutter().padding(top = 13.dp), 6) {
        Search(view.search, "搜索域名、路径或字段", Modifier.weight(1f)) {
            view.search = it
            reset()
        }
        TinyButton(Glyph.SlidersHorizontal, "筛选接口",
            if (protocol.isNotEmpty() || !view.merge) Active else Body, 42, 20) { filters = true }
    }
    LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 20.dp)) {
        item {
            if (protocol.isNotEmpty() || !view.merge) HLine(Modifier.gutter().padding(top = 10.dp)) {
                if (protocol.isNotEmpty()) Pill(protocolLabels.getValue(protocol), Glyph.X, Active) {
                    view.protocol = ""
                    reset()
                }
                if (!view.merge) Pill("原始路径", Glyph.X, Active) { view.merge = true; reset() }
            }
            val records = sites.sumOf { site -> site.value.sumOf { it.records.size } }
            HLine(Modifier.fillMaxWidth().gutter(), 4) {
                val count = sites.sumOf { it.value.size }
                val summary = "${sites.size} 个站点 · $count 个接口"
                Label(if (compact) summary else "$summary · $records 条记录", Modifier.weight(1f), 13, Muted)
                Link("按操作查看", Body, Glyph.Flag, operations)
            }
            val rows = nav.app.viewedRows
            val replays = remember(rows, sites) {
                val ids = rows.asSequence().filter { it.isReplay() }.map { it.str("ID") }.toHashSet()
                if (ids.isEmpty()) 0 else sites.sumOf { site ->
                    site.value.sumOf { route -> route.records.count { it.id in ids } }
                }
            }
            if (replays > 0) HLine(Modifier.fillMaxWidth().gutter()) {
                Label("原始 ${records - replays} 条 · 重发 $replays 条", Modifier.weight(1f), 13, Body)
                if (!nav.practicing) Link("发送历史", Active, Glyph.History) { nav.push(WorkspacePage.REPLAY_HISTORY) }
            }
        }
        if (sites.isEmpty()) item {
            if (term.isNotEmpty() || protocol.isNotEmpty()) {
                Empty(Glyph.SearchX, "没有匹配的接口", "可以按域名、路径、方法或字段名查找。") {
                    Link("查看全部接口", Active) { view.search = ""; view.protocol = ""; reset() }
                }
            } else if (index.connections == 0) Note("暂无可显示的接口，收到请求后会自动更新。")
        }
        for ((origin, routes) in sites) {
            val selected = if (term.isNotEmpty()) origin !in view.collapsed else open == origin
            val first = routes.first().route
            val mqtt = first.protocol == "MQTT"
            item(key = origin) {
                HLine(Modifier.fillMaxWidth().gutter().clip(Soft).background(Base).combinedClickable(
                    onClick = {
                        if (term.isEmpty()) view.expandedOrigin = if (selected) "" else origin
                        else view.collapsed = if (selected) view.collapsed + origin else view.collapsed - origin
                    },
                    onLongClickLabel = "加入目标范围",
                    onLongClick = if (mqtt) null else ({ adding = SiteScope(origin) }),
                ).padding(horizontal = 13.dp, vertical = 14.dp), 8) {
                    IconLine(when (first.protocol) {
                        "WebSocket", "MQTT" -> Glyph.MessagesSquare
                        "gRPC" -> Glyph.Network
                        "static" -> Glyph.FileCode2
                        else -> Glyph.Globe
                    }, Body, 18)
                    Label(first.host, Modifier.weight(1f), if (compact) 13 else 14, bold = true, lines = 2, mono = true)
                    if (origin.startsWith("http://")) Tag("HTTP")
                    if (first.protocol != "HTTP" && routes.all { it.route.protocol == first.protocol })
                        Tag(if (compact && first.protocol == "WebSocket") "WS" else first.type, when (first.protocol) {
                            "gRPC" -> Tone.GOLD
                            "WebSocket", "MQTT" -> Tone.VIOLET
                            else -> Tone.NEUTRAL
                        })
                    else if (!compact) Label("${routes.size} 个接口", size = 13, color = Muted)
                    IconLine(if (selected) Glyph.ChevronUp else Glyph.ChevronDown, Muted, 17)
                }
                if (!selected) Gap(11)
            }
            if (selected) itemsIndexed(routes) { i, group ->
                val key = group.route
                val end = i == routes.lastIndex
                val line = Line
                val allowScope = !mqtt && group.records.all { it.path == key.path }
                HLine(Modifier.fillMaxWidth().combinedClickable(
                    onClick = { view.openProfile(key) }, onLongClickLabel = "加入目标范围",
                    onLongClick = if (!allowScope) null else ({ adding = SiteScope(origin, key.method, key.path) }),
                ).gutter().drawBehind {
                    val x = if (compact) 11.dp.toPx() else 21.dp.toPx()
                    val y = size.height / 2
                    val width = 1.dp.toPx()
                    drawLine(line, Offset(x, 0f), Offset(x, if (end) y else size.height), width)
                    drawLine(line, Offset(x, y), Offset(x + 11.dp.toPx(), y), width)
                    if (!end) drawLine(line, Offset(x + 18.dp.toPx(), size.height), Offset(size.width, size.height))
                }.padding(start = if (compact) 29.dp else 39.dp, end = 5.dp, top = 15.dp, bottom = 15.dp), 7) {
                    MethodBadge(key)
                    Endpoint(key.path, Modifier.weight(1f), size = 13, lines = 3)
                    Label("${group.records.size} 次", size = 13, color = Muted)
                    IconLine(Glyph.ChevronRight, Muted, 15)
                }
                if (end) Gap(10)
            }
        }
        if (index.connections > 0) item {
            InfoRow("其他连接", "${index.connections} 条 · 抓包诊断", icon = Glyph.Stethoscope) { nav.push(WorkspacePage.DIAGNOSIS) }
        }
        if (index.incomplete) item { IndexCoverage(index) }
    }
    if (filters) InterfaceFilters(view, { filters = false }, ::reset)
    adding?.let { ScopeEditor(nav.app, { adding = null }, initial = it.origin, path = it.path) }
}

@Composable
internal fun IndexCoverage(index: AnalysisIndex) {
    val details = listOfNotNull(
        "${index.missing} 条记录已更新或移出".takeIf { index.missing > 0 },
        "仅索引部分预览".takeIf { index.limited },
        "部分内容不完整或无法解码".takeIf { index.records.any { it.partial } },
    )
    if (details.isNotEmpty()) Note(details.joinToString("，") + "。统计仅包含可读取的内容。")
}

private val protocolLabels = linkedMapOf(
    "" to "全部", "HTTP" to "HTTP", "WebSocket" to "WebSocket", "gRPC" to "gRPC", "MQTT" to "MQTT", "static" to "静态",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InterfaceFilters(view: AnalysisView, close: () -> Unit, reset: () -> Unit) {
    var protocol by rememberSaveable { mutableStateOf(view.protocol) }
    var merge by rememberSaveable { mutableStateOf(view.merge) }
    Sheet("筛选接口", close, footer = {
        Footer("应用", "重置", { protocol = ""; merge = true }) {
            view.protocol = protocol
            view.merge = merge
            reset()
            close()
        }
    }) {
        Section("接口类型")
        FlowRow(Modifier.gutter(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            protocolLabels.forEach { (key, label) -> AnalysisChoice(label, key == protocol) { protocol = key } }
        }
        Gap(14)
        Setting("合并动态路径", subtitle = "将独立的数字和 UUID 路径段显示为 {id}，保留原始记录。", trailing = {
            Toggle(merge, "合并动态路径") { merge = it }
        })
    }
}
