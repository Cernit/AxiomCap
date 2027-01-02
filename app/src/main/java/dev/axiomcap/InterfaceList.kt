package dev.axiomcap

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.anim.COUIMoveEaseEasing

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
        Search(view.search, uiText(R.string.search_domain_path_or_field), Modifier.weight(1f)) {
            view.search = it
            reset()
        }
        TinyButton(Glyph.SlidersHorizontal, uiText(R.string.filter_endpoints),
            if (protocol.isNotEmpty() || !view.merge) Active else Body, 42, 20) { filters = true }
    }
    LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = LocalWorkspaceBottom.current + 20.dp)) {
        item {
            if (protocol.isNotEmpty() || !view.merge) HLine(Modifier.gutter().padding(top = 10.dp)) {
                if (protocol.isNotEmpty()) Pill(protocolLabels.getValue(protocol), Glyph.X, Active) {
                    view.protocol = ""
                    reset()
                }
                if (!view.merge) Pill(uiText(R.string.original_path), Glyph.X, Active) { view.merge = true; reset() }
            }
            val records = sites.sumOf { site -> site.value.sumOf { it.records.size } }
            HLine(Modifier.fillMaxWidth().gutter(), 4) {
                val count = sites.sumOf { it.value.size }
                val summary = uiText(R.string.sites_endpoints, sites.size, count)
                Label(if (compact) summary else uiText(R.string.capture_method_count, summary, records), Modifier.weight(1f), 13, Muted)
                Link(uiText(R.string.by_action), Body, Glyph.Flag, operations)
            }
            val rows = nav.app.viewedRows
            val replays = remember(rows, sites) {
                val ids = rows.asSequence().filter { it.isReplay() }.map { it.str("ID") }.toHashSet()
                if (ids.isEmpty()) 0 else sites.sumOf { site ->
                    site.value.sumOf { route -> route.records.count { it.id in ids } }
                }
            }
            if (replays > 0) HLine(Modifier.fillMaxWidth().gutter()) {
                Label(uiText(R.string.original_replays, records - replays, replays), Modifier.weight(1f), 13, Body)
                if (!nav.practicing) Link(uiText(R.string.send_history), Active, Glyph.History) { nav.push(WorkspacePage.REPLAY_HISTORY) }
            }
        }
        if (sites.isEmpty()) item {
            if (term.isNotEmpty() || protocol.isNotEmpty()) {
                Empty(Glyph.SearchX, uiText(R.string.no_matching_endpoints), uiText(R.string.search_by_domain_path_method_or)) {
                    Link(uiText(R.string.all_endpoints), Active) { view.search = ""; view.protocol = ""; reset() }
                }
            } else if (index.connections == 0) Note(uiText(R.string.endpoints_appear_as_requests_arrive))
        }
        for ((origin, routes) in sites) {
            val selected = if (term.isNotEmpty()) origin !in view.collapsed else open == origin
            val first = routes.first().route
            item(key = origin, contentType = "origin") {
                val rotation = animateFloatAsState(
                    if (selected) 180f else 0f, tween(240, easing = COUIMoveEaseEasing), label = "Origin chevron",
                )
                GroupCard(background = if (selected) Wash else Paper) {
                    HLine(Modifier.fillMaxWidth().clickable {
                        if (term.isEmpty()) view.expandedOrigin = if (selected) "" else origin
                        else view.collapsed = if (selected) view.collapsed + origin else view.collapsed - origin
                    }.heightIn(min = 56.dp).padding(horizontal = if (compact) 12.dp else 16.dp, vertical = 12.dp),
                        space = if (compact) 6 else 8) {
                        IconLine(when (first.protocol) {
                            "WebSocket", "MQTT" -> Glyph.MessagesSquare
                            "gRPC" -> Glyph.Network
                            "static" -> Glyph.FileCode2
                            else -> Glyph.Globe
                        }, if (selected) Active else Body, 18)
                        Label(first.host, Modifier.weight(1f), if (compact) 13 else 14, bold = true,
                            lines = if (selected) Int.MAX_VALUE else 3, mono = true)
                        if (origin.startsWith("http://")) Tag("HTTP")
                        if (first.protocol != "HTTP" && routes.all { it.route.protocol == first.protocol })
                            Tag(if (compact && first.protocol == "WebSocket") "WS" else first.type, when (first.protocol) {
                                "gRPC" -> Tone.GOLD
                                "WebSocket", "MQTT" -> Tone.VIOLET
                                else -> Tone.NEUTRAL
                            })
                        else if (!compact) Label(uiText(R.string.analysisdata_endpoints, routes.size), size = 13, color = Muted)
                        Box(Modifier.graphicsLayer { rotationZ = rotation.value }) {
                            IconLine(Glyph.ChevronDown, if (selected) Active else Muted, 17)
                        }
                    }
                }
                if (!selected) Gap(10)
            }
            if (selected) itemsIndexed(routes, contentType = { _, _ -> "route" }) { i, group ->
                val key = group.route
                val end = i == routes.lastIndex
                val line = Line
                HLine(Modifier.fillMaxWidth().clickable { view.openProfile(key) }.gutter().drawBehind {
                    val x = if (compact) 11.dp.toPx() else 21.dp.toPx()
                    val y = size.height / 2
                    val width = 1.dp.toPx()
                    drawLine(line, Offset(x, 0f), Offset(x, if (end) y else size.height), width)
                    drawLine(line, Offset(x, y), Offset(x + 11.dp.toPx(), y), width)
                    if (!end) drawLine(line, Offset(x + 18.dp.toPx(), size.height), Offset(size.width, size.height))
                }.padding(start = if (compact) 29.dp else 39.dp, end = 5.dp, top = 15.dp, bottom = 15.dp), 7) {
                    MethodBadge(key)
                    Endpoint(key.path, Modifier.weight(1f), size = 13, lines = 3)
                    Label(uiText(R.string.times, group.records.size), size = 13, color = Muted)
                    IconLine(Glyph.ChevronRight, Muted, 15)
                }
                if (end) Gap(10)
            }
        }
        if (index.connections > 0) item {
            InfoRow(uiText(R.string.other_connections), uiText(R.string.records_diagnostics, index.connections), icon = Glyph.Stethoscope) { nav.push(WorkspacePage.DIAGNOSIS) }
        }
        if (index.incomplete) item { IndexCoverage(index) }
    }
    if (filters) InterfaceFilters(view, { filters = false }, ::reset)
}

@Composable
internal fun IndexCoverage(index: AnalysisIndex) {
    val details = listOfNotNull(
        uiText(R.string.updated_or_unavailable_records, index.missing).takeIf { index.missing > 0 },
        uiText(R.string.some_previews_were_indexed).takeIf { index.limited },
        uiText(R.string.some_content_is_incomplete_or_unreadable).takeIf { index.records.any { it.partial } },
    )
    if (details.isNotEmpty()) Note(details.joinToString(uiText(R.string.list_separator)) + uiText(R.string.readable_only_suffix))
}

private val protocolLabels get() = linkedMapOf(
    "" to uiText(R.string.all), "HTTP" to "HTTP", "WebSocket" to "WebSocket", "gRPC" to "gRPC", "MQTT" to "MQTT", "static" to uiText(R.string.label_static),
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InterfaceFilters(view: AnalysisView, close: () -> Unit, reset: () -> Unit) {
    var protocol by rememberSaveable { mutableStateOf(view.protocol) }
    var merge by rememberSaveable { mutableStateOf(view.merge) }
    Sheet(uiText(R.string.filter_endpoints), close, footer = {
        Footer(uiText(R.string.apply), uiText(R.string.reset), { protocol = ""; merge = true }) {
            view.protocol = protocol
            view.merge = merge
            reset()
            close()
        }
    }) {
        Section(uiText(R.string.endpoint_type))
        FlowRow(Modifier.gutter(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            protocolLabels.forEach { (key, label) -> AnalysisChoice(label, key == protocol) { protocol = key } }
        }
        Gap(14)
        GroupCard {
            Setting(uiText(R.string.merge_dynamic_paths), subtitle = uiText(R.string.replace_numeric_and_uuid_path_segments), trailing = {
                Toggle(merge, uiText(R.string.merge_dynamic_paths)) { merge = it }
            })
        }
    }
}
