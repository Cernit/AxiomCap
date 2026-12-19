package dev.axiomcap

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

@Composable
internal fun SessionAnalysis(nav: WorkspaceNavigator, archive: Boolean = false) {
    val app = nav.app
    val id = app.viewedSession
    val session = app.sessions().firstOrNull { it.id == id }
    val active = app.debug && id == app.session
    val rows = app.viewedRows
    val tab = if (archive) nav.archiveTab else app.analysisTab
    fun select(next: AnalysisTab) {
        if (archive) nav.archiveTab = next else app.analysisTab = next
    }
    BackHandler(enabled = archive, onBack = nav::back)
    Column(Modifier.fillMaxSize().background(Paper)) {
        AppBar(if (archive) "会话分析" else "分析", if (archive) nav::back else null) {
            if (rows.isNotEmpty()) TinyButton(Glyph.Share, "导出会话") { nav.push(WorkspacePage.EXPORT) }
            if (!archive) MoreButton { nav.push(WorkspacePage.MORE) }
        }
        if (id.isEmpty() || !active && session == null) {
            Scroll {
                Empty(Glyph.ChartNoAxesColumn, "选择要分析的会话", "抓包中、停止后和导入的记录都可以分析。") {
                    Act("选择历史会话", Modifier.widthIn(min = 164.dp), icon = Glyph.History) {
                        nav.push(WorkspacePage.SOURCES)
                    }
                }
                GroupCard {
                    Setting("导入 HAR 或 JSON", Glyph.FileInput, "含内置示例") { nav.launch(Feature.IMPORT) }
                    DividerLine()
                    Setting("开始新抓包", Glyph.Activity) { nav.navigate(WorkspaceTab.CAPTURE) }
                }
            }
            return@Column
        }
        HLine(Modifier.fillMaxWidth().background(Base).then(if (archive) Modifier else Modifier
            .semantics { contentDescription = "切换分析会话" }
            .clickable { nav.push(WorkspacePage.SOURCES) }).gutter().heightIn(min = 48.dp), 7) {
            if (session?.offline == true) Symbol(Glyph.FileJson, Tone.BLUE, 28)
            else AppIcon(session?.appId ?: app.currentSetup.target, 28)
            HLine(Modifier.weight(1f), 4) {
                Label(session?.displayTitle(app::label) ?: appName(app.currentSetup.target),
                    Modifier.weight(1f, false), 14, bold = true, lines = 1)
                if (!archive) IconLine(Glyph.ChevronDown, Muted, 16)
            }
            val source = if (active) app.captureStatus else stamp(session?.at ?: 0L, "MM-dd HH:mm")
            val total = app.storedStatus(id)?.count ?: 0
            Label(if (total > rows.size) "$source · 已加载 ${rows.size} / $total 条" else "$source · ${rows.size} 条记录",
                size = 13, color = Muted)
        }
        Tabs(AnalysisTab.entries.map { it.title }, tab.ordinal) { select(AnalysisTab.entries[it]) }
        key(id) {
            val tabs = rememberSaveableStateHolder()
            tabs.SaveableStateProvider(tab.name) {
                when (tab) {
                    AnalysisTab.OVERVIEW -> Overview(nav, rows, ::select)
                    AnalysisTab.TIMING -> Timing(nav, rows)
                    AnalysisTab.SITES -> Sites(nav, rows)
                    AnalysisTab.CHECKS -> ChecksOverview(nav, rows)
                }
            }
        }
    }
}

@Composable
internal fun AnalysisSources(nav: WorkspaceNavigator) {
    val app = nav.app
    val sessions = app.sessions().sortedByDescending { it.id == app.session }
    var loading by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    fun choose(id: String) {
        if (loading) return
        loading = true
        issue = ""
        scope.launch {
            try {
                if (id != app.session || !app.debug) app.loadSession(id)
                app.analysisSource = if (id == app.session) "" else id
                nav.back()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { issue = e.message ?: "无法打开会话" }
            finally { loading = false }
        }
    }
    Sheet("选择分析会话", nav::back, scrollable = false) {
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (issue.isNotEmpty()) Notice(issue, Tone.GOLD)
        LazyColumn(Modifier.weight(1f, fill = false)) {
            if (app.debug && sessions.none { it.active }) item {
                Setting(appName(app.currentSetup.target), Glyph.Activity, "${app.captureStatus} · 0 条") { choose(app.session) }
            }
            if (sessions.isEmpty() && !app.debug) item {
                Note("暂无会话。可以导入记录，或先开始抓包。")
                Setting("导入记录", Glyph.FileInput, "含内置示例") { nav.back(); nav.launch(Feature.IMPORT) }
            }
            items(sessions, key = { it.id }) { session ->
                HLine(Modifier.fillMaxWidth().clickable(!loading) { choose(session.id) }.gutter().padding(vertical = 13.dp), 12) {
                    if (session.offline) Symbol(Glyph.FileJson, Tone.BLUE, 35) else AppIcon(session.appId, 35)
                    Column(Modifier.weight(1f)) {
                        Label(session.displayTitle(app::label), size = 15, bold = true, lines = 1)
                        Gap(3)
                        val date = if (session.active) app.captureStatus else stamp(session.at, "MM-dd HH:mm")
                        Label("$date · ${app.sessionStatus(session.id)} · ${session.count} 条", size = 13, color = Muted)
                    }
                    if (app.viewedSession == session.id) IconLine(Glyph.CircleCheck, Active, 19)
                }
                DividerLine()
            }
        }
    }
}

@Composable
private fun AnalysisMetrics(content: @Composable RowScope.() -> Unit) {
    Gap(20)
    GroupCard(background = Base) {
        HLine(Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(vertical = 13.dp, horizontal = 5.dp), 0, content)
    }
    Gap(8)
}

@Composable
private fun RowScope.Metric(
    name: String, value: String, unit: String = "", color: Color = Ink, last: Boolean = false, click: (() -> Unit)? = null,
) {
    Column(Modifier.weight(1f).tap(click).padding(horizontal = 12.dp, vertical = 4.dp)) {
        Label(name, size = 13, color = Muted)
        Gap(4)
        HLine(space = 2) {
            Label(value, Modifier.weight(1f, false), if (value.length > 4) 19 else 23, color, bold = true, lines = 1)
            if (unit.isNotEmpty()) Label(unit, Modifier.padding(top = 6.dp), 12, Muted)
        }
    }
    if (!last) Spacer(Modifier.fillMaxHeight().width(1.dp).background(Hair))
}

@Composable
private fun RowScope.DurationMetric(name: String, value: Long?, last: Boolean = false, click: (() -> Unit)? = null) {
    val label = value?.durationLabel() ?: "—"
    Metric(name, label.substringBefore(' '), label.substringAfter(' ', ""),
        if (last && name == "最长" && (value ?: 0) >= 500) Active else Ink, last, click)
}

private fun List<Json>.ranked() = filter { it.http() && it.measuredResponse() }.sortedByDescending { it.optLong("Duration") }

internal fun CapApp.openOrdered(row: Json, rows: List<Json>, tab: Int = -1) {
    val refs = rows.map { PreviewRef(it.str("ID"), initialTab = tab) }
    previewInOrder(PreviewRef(row.str("ID"), initialTab = tab), refs)
}

@Composable
private fun Overview(nav: WorkspaceNavigator, rows: List<Json>, select: (AnalysisTab) -> Unit) {
    val app = nav.app
    val ranked = remember(rows) { rows.ranked() }
    val checks = remember(rows) { rows.sumOf { it.optJSONArray("Findings")?.length() ?: 0 } }
    val messages = remember(rows) { rows.sumOf { it.optInt("MessageCount") } }
    val errors = remember(rows) { rows.count(Json::isFailure) }
    val p95 = remember(ranked) { Latencies(ranked).percentile(95) }
    fun timing() {
        app.timelineMode = false
        select(AnalysisTab.TIMING)
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 20.dp)) {
        item {
            AnalysisMetrics {
                Metric("HTTP", rows.count(Json::http).toString()) { nav.list(RecordFilter(), 1) }
                Metric("异常", errors.toString(), color = if (errors > 0) Danger else Ink) { nav.list(RecordFilter(), 3) }
                DurationMetric("P95", p95, last = true, click = ::timing)
            }
            Section("耗时最长的请求") { Link("全部", icon = Glyph.ChevronRight, click = ::timing) }
            if (ranked.isEmpty()) Note(if (rows.isEmpty()) "正在等待请求…" else "暂无可计时的完整 HTTP 响应。")
        }
        items(ranked.take(2), key = { it.str("ID") }) { row ->
            LatencyRow(row, ranked.first().optLong("Duration")) { app.openOrdered(row, ranked, 2) }
        }
        if (app.plugins.tagIndex.enabled) item { TagOverview(nav, rows) }
        item {
            Section("排查问题")
            GroupCard {
                Setting("抓包诊断", Glyph.Stethoscope, "${rows.count { !it.http() }} 条连接") { nav.push(WorkspacePage.DIAGNOSIS) }
                DividerLine()
                Setting("被动检查", Glyph.ShieldCheck, "$checks 项提示") { select(AnalysisTab.CHECKS) }
                DividerLine()
                Setting("记录对比", Glyph.Columns2, "选择两条记录") { nav.push(WorkspacePage.COMPARE) }
                DividerLine()
                Setting("消息历史", Glyph.MessagesSquare, "$messages 条") { nav.push(WorkspacePage.MESSAGES) }
                if (app.plugins.tools.any { it.needsSession }) {
                    DividerLine()
                    Setting("插件工具", Glyph.Puzzle) { nav.extensions.tools() }
                }
            }
        }
    }
}

@Composable
private fun Timing(nav: WorkspaceNavigator, rows: List<Json>) {
    val app = nav.app
    val ranked = remember(rows) { rows.ranked() }
    val latency = remember(ranked) { Latencies(ranked) }
    val timeline = app.timelineMode
    val shown = remember(rows, timeline) {
        if (timeline) rows.filter { it.http() }.sortedBy { it.optLong("At") } else ranked
    }
    val start = if (timeline) shown.firstOrNull()?.optLong("At") else null
    val span = remember(shown, timeline) {
        if (start != null) shown.maxOf { it.optLong("At") - start + it.elapsedMillis() }
        else latency.percentile(100) ?: 0L
    }
    val list = rememberLazyListState()
    LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 16.dp)) {
        item {
            AnalysisMetrics {
                DurationMetric("P50", latency.percentile(50))
                DurationMetric("P95", latency.percentile(95))
                DurationMetric("最长", latency.percentile(100), last = true)
            }
            Gap(12)
            Box(Modifier.gutter()) {
                Segments(listOf("耗时排行", "时间线"), if (timeline) 1 else 0) {
                    app.timelineMode = it == 1
                    list.requestScrollToItem(0)
                }
            }
            HLine(Modifier.gutter().heightIn(min = 49.dp), 4) {
                Label(if (timeline) "${shown.size} 条请求，按开始时间排列" else "${ranked.size} 条有计时的 HTTP 请求",
                    Modifier.weight(1f), 13, Muted)
                Link("详细时间线", icon = Glyph.ChartGantt) { nav.push(WorkspacePage.TIMELINE) }
            }
            if (shown.isEmpty()) Note("暂无可显示的请求。")
        }
        items(shown, key = { it.str("ID") }) { row ->
            LatencyRow(row, span, start) { app.openOrdered(row, shown, if (timeline) 3 else 2) }
        }
        item {
            if (rows.any { it.http() && !it.measuredResponse() }) Notice(
                "排行和分位数只统计有计时的完整上游响应，不计入断点等待、弱网模拟、未完成或缺失计时的请求。"
            )
            InfoRow("按接口分析", "筛选、时间标记与明细", icon = Glyph.ChartGantt) { nav.push(WorkspacePage.TIMELINE) }
        }
    }
}

@Composable
private fun LatencyRow(row: Json, span: Long, start: Long? = null, open: () -> Unit) {
    val duration = if (start == null) row.optLong("Duration") else row.elapsedMillis()
    val slow = duration >= 500
    val track = Hair
    val tint = if (slow) Accent else Ink.copy(alpha = .8f)
    Column(Modifier.fillMaxWidth().clickable(onClick = open).gutter().padding(vertical = 11.dp)) {
        HLine(Modifier.fillMaxWidth(), 7) {
            Label(row.str("Method"), size = 12, mono = true, bold = true, color = row.methodColor())
            Endpoint(row.str("Path"), Modifier.weight(1f), size = 13)
            if (row.clientCode() > 0) StatusCode(row.clientCode())
            Label(if (row.hasTiming()) duration.durationLabel() else "—", size = 12, mono = true,
                color = if (slow) Active else Muted, bold = slow)
        }
        Gap(8)
        Canvas(Modifier.fillMaxWidth().height(6.dp)) {
            val pad = size.height / 2f
            val width = (size.width - 2 * pad).coerceAtLeast(0f)
            val scale = width / span.coerceAtLeast(1)
            val x = if (start == null) 0f else (row.optLong("At") - start) * scale
            drawLine(track, Offset(pad, pad), Offset(pad + width, pad), size.height, StrokeCap.Round)
            if (row.hasTiming()) drawLine(tint, Offset(x + pad, pad),
                Offset((x + duration * scale).coerceIn(0f, width) + pad, pad), size.height, StrokeCap.Round)
        }
    }
}

@Composable
private fun Sites(nav: WorkspaceNavigator, rows: List<Json>) {
    val app = nav.app
    val sites = remember(rows) { observedSites(rows, "", false) }
    var expanded by rememberSaveable { mutableStateOf<String?>(null) }
    val open = expanded ?: sites.firstOrNull()?.origin
    var picked by remember { mutableStateOf<Route?>(null) }
    var adding by remember { mutableStateOf<SiteScope?>(null) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        item {
            Section("站点地图") { Link("目标范围", icon = Glyph.Scan) { nav.push(WorkspacePage.SCOPE) } }
            if (sites.isEmpty()) Note("暂无可识别的 HTTP 站点。")
        }
        for (site in sites) {
            val selected = site.origin == open
            val first = site.routes.first().records.first()
            item(key = site.origin) {
                HLine(Modifier.fillMaxWidth().gutter().background(Base, Soft).combinedClickable(
                    onClick = { expanded = if (selected) "" else site.origin },
                    onLongClickLabel = "加入目标范围", onLongClick = { adding = SiteScope(site.origin) },
                ).padding(horizontal = 14.dp, vertical = 14.dp)) {
                    IconLine(Glyph.Globe, Body, 18)
                    Label(site.origin.substringAfter("://"), Modifier.weight(1f), 14, bold = true, lines = 2, mono = true)
                    if (!first.str("Origin").startsWith("https://")) Tag(site.origin.substringBefore("://").uppercase())
                    Tag(site.count.toString(), if (site.failures > 0) Tone.RED else Tone.NEUTRAL, code = true)
                    IconLine(if (selected) Glyph.ChevronUp else Glyph.ChevronDown, Body, 17)
                }
                if (!selected) Gap(12)
            }
            if (selected) {
                items(site.routes, key = { "${it.scope.origin} ${it.scope.method} ${it.scope.path}" }) { route ->
                    HLine(Modifier.fillMaxWidth().combinedClickable(
                        onClick = { picked = route }, onLongClickLabel = "加入目标范围",
                        onLongClick = { adding = route.scope },
                    ).gutter().padding(horizontal = 14.dp, vertical = 13.dp)) {
                        Column(Modifier.weight(1f)) {
                            HLine(space = 6) {
                                Label(route.scope.method, size = 12, color = route.records.first().methodColor(), mono = true, bold = true)
                                Endpoint(route.scope.path, Modifier.weight(1f), lines = 2)
                            }
                            if (route.failures > 0) Label("含异常请求", Modifier.padding(top = 3.dp), 13, Danger)
                        }
                        Label("${route.records.size} 条", size = 13, color = Muted)
                        IconLine(Glyph.ChevronRight, Muted, 16)
                    }
                    DividerLine()
                }
                item {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Link("仅看此站点的请求", Active, Glyph.ListFilter) {
                            nav.list(RecordFilter(site = SiteScope(site.origin)))
                        }
                    }
                    Gap(8)
                }
            }
        }
        item { InfoRow("详细站点地图", "查找、按目录或异常排序", icon = Glyph.Network) { nav.push(WorkspacePage.SITES) } }
    }
    picked?.let { route ->
        val matches = remember(rows, route) { rows.filter(route.scope::matches) }
        Sheet(route.scope.label, { picked = null }, scrollable = false, footer = {
            Footer("在列表中查看", enabled = matches.isNotEmpty()) { nav.list(RecordFilter(site = route.scope)) }
        }) {
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                if (matches.isEmpty()) item { Note("记录已移出内存。") }
                items(matches, key = { it.str("ID") }) { row ->
                    HLine(Modifier.fillMaxWidth().clickable {
                        picked = null
                        app.openOrdered(row, matches)
                    }.gutter().padding(vertical = 12.dp)) {
                        Column(Modifier.weight(1f)) {
                            Endpoint(row.str("Path"), lines = 3)
                            Label(stamp(row.optLong("At"), "HH:mm:ss.SSS"), size = 13, color = Muted)
                        }
                        if (row.clientCode() > 0) StatusCode(row.clientCode())
                        IconLine(Glyph.ChevronRight, Faint, 16)
                    }
                    DividerLine()
                }
            }
        }
    }
    adding?.let { ScopeEditor(app, { adding = null }, initial = it.origin, path = it.path) }
}
