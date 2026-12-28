package dev.axiomcap

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp

@Composable
internal fun InterfaceProfile(
    nav: WorkspaceNavigator, group: InterfaceGroup?, view: AnalysisView, actions: List<OperationWindow>,
    compare: (String, String) -> Unit, close: () -> Unit,
) {
    if (group == null) return Page("接口画像", close) { Note("这些记录已移出当前会话。") }
    val app = nav.app
    val route = group.route
    val entries by remember(app, group) {
        val ids = group.records.mapTo(hashSetOf()) { it.id }
        derivedStateOf {
            if (app.practice != null) emptyList() else app.repeater.entries().filter { entry ->
                entry.tab?.source?.id in ids || entry.timeline?.source in ids ||
                    entry.row?.str("ID") in ids || entry.timeline?.rows?.any { it.str("ID") in ids } == true
            }
        }
    }
    var relatedOpen by rememberSaveable { mutableStateOf(false) }
    if (relatedOpen) Sheet("关联重发", { relatedOpen = false }, scrollable = false) {
        val open = requestOpener(app) {
            relatedOpen = false
            nav.navigate(WorkspaceTab.REPEATER)
        }
        LazyColumn(Modifier.weight(1f, fill = false)) {
            items(entries, key = { it.key }) { entry -> RepeaterEntryRow(entry) { open(entry) } }
        }
    }
    val messages = remember(group) { group.events.filter { it.message } }
    val stream = messages.isNotEmpty()
    val source = if (stream) messages else group.records
    val unit = if (stream) "条消息" else "条记录"
    val states = remember(source) { source.groupingBy { it.status }.eachCount() }
    val status = view.profileStatus.takeIf { it in states }.orEmpty()
    val rows = remember(source, status) { if (status.isEmpty()) source else source.filter { it.status == status } }
    val related = remember(actions, rows) {
        val keys = rows.mapTo(mutableSetOf()) { it.key }
        actions.filter { action -> action.events.any { it.key in keys } }
    }
    val fields = remember(group, rows) {
        val keys = rows.mapTo(mutableSetOf()) { it.key }
        group.samples.filter { it.event.key in keys }.groupBy { it.field.response }
    }
    val compareRows = if (stream) group.records else rows
    val pair = remember(compareRows) { suggestedPair(compareRows) }
    BackHandler(onBack = close)
    Column(Modifier.fillMaxSize().background(Paper)) {
        HLine(Modifier.fillMaxWidth().padding(end = 10.dp).heightIn(min = 56.dp), 6) {
            TinyButton(Glyph.ArrowLeft, "返回", box = 46, size = 23, onClick = close)
            MethodBadge(route)
            Endpoint(route.path, Modifier.weight(1f), size = 15, lines = 3)
            QuestionLink(nav, compact = true)
            if (pair != null && route.protocol != "MQTT")
                Link(if (stream) "对比握手" else "对比", Active, Glyph.Columns2) { compare(pair.first, pair.second) }
        }
        DividerLine(false)
        val state = view.listState("profile")
        LazyColumn(Modifier.fillMaxSize(), state = state, contentPadding = PaddingValues(bottom = 18.dp)) {
            item {
                HLine(Modifier.fillMaxWidth().gutter().padding(vertical = 13.dp), 7) {
                    IconLine(Glyph.Globe, Muted, 16)
                    Label(route.origin.removePrefix("https://"), Modifier.weight(1f), 13, Body, mono = true, lines = 2)
                    Label("${route.type} · ${source.size} $unit", size = 13, color = Muted)
                }
                Box(Modifier.gutter()) {
                    Segments(listOf("接口画像", (if (stream) "消息 " else "记录 ") + source.size), if (view.profileList) 1 else 0) {
                        view.profileList = it == 1
                    }
                }
                if (entries.isNotEmpty()) {
                    val drafts = entries.count { it.tab?.hasUnsentEdits == true || it.timeline == null && it.tab != null }
                    val sent = entries.sumOf { it.timeline?.rows?.size ?: 0 }
                    val detail = listOfNotNull(if (drafts > 0) "$drafts 份草稿" else null,
                        if (sent > 0) "$sent 次发送" else null).joinToString(" · ")
                    InfoRow("关联重发", detail.ifEmpty { "查看请求" }, icon = Glyph.Repeat2) { relatedOpen = true }
                }
                Section(if (stream) "消息方向" else "响应状态", "共 ${rows.size} $unit")
                LazyRow(contentPadding = PaddingValues(horizontal = 18.dp), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    if (states.size > 1) item { AnalysisChoice("全部", status.isEmpty()) { view.profileStatus = "" } }
                    items(states.keys.toList()) { label ->
                        AnalysisChoice("$label × ${states.getValue(label)}", status == label) {
                            view.profileStatus = if (status == label) "" else label
                        }
                    }
                }
                Gap(8)
            }
            if (view.profileList) {
                items(rows, key = { it.key }) { event ->
                    EvidenceRow(event) { app.openAnalysisEvent(event, rows) }
                }
                if (stream) {
                    item { Section("连接记录", "${group.records.size} 条") }
                    items(group.records, key = { it.key }) { event ->
                        EvidenceRow(event) { app.openAnalysisEvent(event, group.records) }
                    }
                }
                if (route.protocol != "MQTT" && group.records.all { it.path == route.path }) item {
                    InfoRow("在列表中查看", "全部记录", icon = Glyph.Rows3) {
                        nav.list(RecordFilter(site = SiteScope(route.origin, route.method, route.path)))
                    }
                }
            } else {
                if (related.isNotEmpty()) item {
                    Section("出现于", "${related.size} 个操作")
                    LazyRow(contentPadding = PaddingValues(horizontal = 18.dp), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        items(related) { action ->
                            AnalysisChoice(action.moment.label, false, Glyph.Flag) { view.visiting = action.moment.id }
                        }
                    }
                    Gap(8)
                }
                for (response in listOf(false, true)) {
                    val samples = fields[response] ?: continue
                    val grouped = samples.groupBy { it.field.source to it.field.name }.values.toList()
                    val title = when {
                        stream -> if (response) "接收字段" else "发送字段"
                        response -> "响应字段"
                        else -> "请求参数"
                    }
                    item { Section(title, "出现记录 / 样本") }
                    items(grouped) { occurrences ->
                        ProfileField(occurrences, rows.size) {
                            view.trace = TraceSelection(occurrences.first().field.name, occurrences.firstNotNullOfOrNull { it.field.trace })
                        }
                    }
                }
                item {
                    if (fields.isEmpty()) Note("当前样本没有可展开的字段。可打开原始记录查看正文。")
                    if (rows.any { it.partial }) Note("部分预览不完整或缺少解码信息，仅统计已读取的字段。")
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        val only = rows.singleOrNull()
                        Link(if (only == null) "查看 ${rows.size} $unit" else "查看 ${only.number} 原文", Active, Glyph.ChevronRight) {
                            if (only != null) app.openAnalysisEvent(only, rows)
                            else {
                                view.profileList = true
                                state.requestScrollToItem(0)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProfileField(samples: List<Occurrence>, total: Int, click: () -> Unit) {
    val field = samples.first().field
    val count = samples.distinctBy { it.event.key }.size
    val types = samples.map { it.field.kind }.distinct().joinToString(" / ")
    HLine(Modifier.fillMaxWidth().clickable(onClick = click).gutter().padding(vertical = 12.dp), 7) {
        Column(Modifier.weight(1.15f)) {
            Label(field.title, size = 13, mono = true, bold = true, lines = 3)
            Label("${field.source} · $types", size = 12, color = Muted, lines = 2)
        }
        Label(samples.snippets(), Modifier.weight(1f), 13, Body, mono = true, lines = 3)
        Label("$count/$total", size = 13, color = Muted, mono = true)
        IconLine(Glyph.ChevronRight, Faint, 15)
    }
    DividerLine()
}

internal fun List<Occurrence>.snippets(names: Boolean = false) = asSequence()
    .map { if (names) it.field.title else it.field.display }.distinct().take(4)
    .joinToString(" · ", limit = 3, truncated = "…")

internal fun CapApp.openAnalysisEvent(event: AnalysisEvent, order: List<AnalysisEvent>) {
    previewInOrder(event.ref(), order.map { it.ref() })
}

@Composable
internal fun EvidenceRow(event: AnalysisEvent, detail: String = "", click: () -> Unit) {
    HLine(Modifier.fillMaxWidth().clickable(onClick = click).gutter().padding(vertical = 12.dp), 9) {
        Column(Modifier.weight(1f)) {
            HLine(space = 6) {
                Label("${event.number} · ${stamp(event.at, "HH:mm:ss.SSS")}", Modifier.weight(1f),
                    12, Muted, mono = true, lines = 2)
                if (event.message || event.code == 0 || event.grpc.isNotBlank()) Tag(event.status)
                else StatusCode(event.code)
            }
            Gap(5)
            HLine(space = 7) {
                MethodBadge(event.route)
                Endpoint(event.path, Modifier.weight(1f), 13, 2)
            }
            val text = detail.ifEmpty { event.summary() }
            if (text.isNotEmpty()) Label(text, Modifier.padding(top = 5.dp), 13, Body, mono = true, lines = 2)
        }
        IconLine(Glyph.ChevronRight, Faint, 16)
    }
    DividerLine()
}

internal fun AnalysisEvent.summary() = fields.asSequence().filterNot { it.hidden || it.source == "Path" }
    .take(3).joinToString(" · ") { if (it.kind == "flag") it.title else "${it.title}=${it.display}" }
    .ifEmpty { kind }
