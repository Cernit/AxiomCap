package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.conflate

@Composable
internal fun RecordList(nav: WorkspaceNavigator) {
    val app = nav.app
    val current = app.viewedSession
    val history = nav.history || nav.practicing
    val rows = app.viewedRows
    val source = app.visibleSource
    val matches = app.filteredRows
    val markers = app.viewedMoments
    val criteria = app.filter.effective
    val marks = remember(matches, markers, criteria, app.frozenIds) {
        if (criteria.order !in setOf(RowOrder.NEWEST, RowOrder.OLDEST) || app.frozenIds != null && !history) emptyMap()
        else momentPositions(matches, markers.filter { it.at >= criteria.since && (criteria.until == 0L || it.at < criteria.until) },
            criteria.order == RowOrder.OLDEST)
    }
    val list = key(current) { rememberLazyListState() }
    val query = criteria.query.trim()
    val indexed = sessionTags(app, source, criteria.usesTags)
    val tagging = criteria.usesTags && app.plugins.tagIndex.enabled && source.any { it !in indexed }
    val failedTags = if (indexed.isEmpty()) 0 else source.count { indexed[it]?.failed == true }
    var searching by remember(current, query) { mutableStateOf(query.isNotEmpty()) }
    // Search only the visible session, off the UI thread. Conflate revisions so that a busy
    // capture cannot keep cancelling an expensive scan of the bodies.
    LaunchedEffect(current, query) {
        if (query.isEmpty() || current.isEmpty()) {
            app.recordLists.clearInlineSearch(current)
            searching = false
            return@LaunchedEffect
        }
        delay(240)
        snapshotFlow { app.viewedRows }.conflate().collect { observed ->
            try {
                val results = withContext(Dispatchers.Default) { TextQuery(query).search(current) }
                app.recordLists.publishSearch(current, observed, results)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                app.message = e.message ?: "正文搜索失败"
            } finally {
                searching = false
            }
        }
    }
    var wasFrozen by remember(current) { mutableStateOf(false) }
    LaunchedEffect(app.frozenIds, current) {
        if (wasFrozen && app.frozenIds == null && !history) list.scrollToItem(0)
        wasFrozen = app.frozenIds != null
    }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxSize()) {
        if (!history && app.debug) {
            NetworkBanner(app) { nav.launch(Feature.WEAK) }
            if (app.frozenIds != null) HLine(
                Modifier.fillMaxWidth().background(Base).clickable { app.freezeList() }.gutter().heightIn(min = 40.dp)
            ) {
                IconLine(Glyph.Pause, Body, 15)
                Label(if (app.capturePaused) "列表已暂停" else "列表已暂停，抓包仍在继续", Modifier.weight(1f), 13, Body)
                Label("恢复 +${rows.size - source.size}", size = 13, color = Active, bold = true)
            }
        }
        val search: @Composable () -> Unit = {
            HLine(Modifier.fillMaxWidth().padding(start = 18.dp, end = 10.dp), 5) {
                Search(
                    app.filter.query, "搜索域名、路径、标签或正文", Modifier.weight(1f),
                    description = "搜索当前会话记录", leadingAction = { nav.push(WorkspacePage.SEARCH) },
                ) {
                    if (it.codePointCount(0, it.length) <= 256) {
                        app.filter = app.filter.copy(query = it, paused = false)
                        list.requestScrollToItem(0)
                    }
                }
                val active = app.filter.copy(query = "") != RecordFilter()
                HLine(Modifier.clip(Soft).background(if (active) Wash else Paper)
                    .clickable(role = Role.Button) { nav.push(WorkspacePage.FILTER) }
                    .semantics { contentDescription = "筛选记录" }.heightIn(min = 44.dp).padding(horizontal = 6.dp), 5) {
                    IconLine(Glyph.ListFilter, if (active) Active else Ink, 18)
                    Label("筛选", color = if (active) Active else Ink, weight = FontWeight.Medium)
                }
            }
        }
        val tabs: @Composable () -> Unit = {
            RecordTabs(source.size, remember(source) { source.count(Json::isFailure) }, app.category,
                select = {
                    app.category = it
                    scope.launch { list.scrollToItem(0) }
                },
                multi = { nav.push(WorkspacePage.SELECT) },
            )
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth / LocalDensity.current.fontScale >= 660.dp) {
                HLine(Modifier.fillMaxWidth(), 0) {
                    Box(Modifier.weight(1f)) { search() }
                    Box(Modifier.weight(1.16f)) { tabs() }
                }
            } else Column {
                search()
                tabs()
            }
        }
        if (app.filter.copy(query = "") != RecordFilter()) FilterSummary(nav, matches.size)
        if (tagging) TagLoading(app, source) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        val multi = (!history && app.currentSetup.target.isEmpty()) || remember(rows) {
            val first = rows.firstOrNull { it.str("Parent").isEmpty() }?.str("App")
            rows.any { it.str("Parent").isEmpty() && it.str("App") != first }
        }
        val quick = app.inlineResults
        LazyColumn(Modifier.fillMaxSize(), state = list) {
            item(key = "notices") {
                ListNotices(nav, rows)
                val search = criteria.text
                val errors = maxOf(failedTags, search?.tagFailures ?: 0)
                if (errors > 0) {
                    if (search != null && search.query.negative && search.tagFailures > 0)
                        Note("排除搜索已跳过 ${search.tagFailures} 条标签读取失败的记录。", true)
                    else Note("$errors 条记录的插件标签读取失败，结果可能不完整。", true)
                }
            }
            if (matches.isEmpty() && !tagging) item {
                if (searching) LinearProgressIndicator(Modifier.fillMaxWidth()) else NoRecords(nav)
            }
            itemsIndexed(matches, key = { _, row -> row.str("ID") }, contentType = { _, _ -> "traffic" }) { i, row ->
                marks[i]?.forEach { MomentLine(it) { nav.push(WorkspacePage.MARKS) } }
                val id = row.str("ID")
                val hit = criteria.text?.hits?.get(id) ?: quick?.hits?.get(id)?.takeIf { it.field.isNotBlank() }
                TrafficRow(app, row, multi, hit)
            }
            marks[matches.size]?.forEach { m -> item(key = m.id) {
                MomentLine(m) { nav.push(WorkspacePage.MARKS) }
            } }
        }
    }
}

@Composable
private fun RecordTabs(count: Int, errors: Int, selected: Int, select: (Int) -> Unit, multi: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val small = maxWidth / LocalDensity.current.fontScale < 365.dp
        val font = if (small) 13 else 14
        HorizontalDivider(Modifier.align(Alignment.BottomCenter), color = Hair)
        HLine(Modifier.fillMaxWidth().padding(horizontal = 10.dp).height(IntrinsicSize.Min), 0) {
            listOf("全部", "HTTP", "连接", "异常").forEachIndexed { i, label ->
                val on = i == selected
                val text = if (on) Ink else Muted
                Box(
                    Modifier.weight(if (i == 0 || i == 3) 1.3f else 1f).fillMaxHeight().heightIn(min = 47.dp)
                        .selectable(on, role = Role.Tab) { select(i) },
                    contentAlignment = Alignment.Center,
                ) {
                    HLine(space = 4) {
                        Label(label, size = font, color = text, bold = on)
                        if (i == 0) Label("$count", size = 12, color = text, bold = on)
                        if (i == 3 && errors > 0) Label(
                            "$errors", Modifier.background(Rose, RoundedCornerShape(5.dp)).padding(horizontal = 4.dp),
                            11, Danger, bold = true,
                        )
                    }
                    if (on) Box(Modifier.align(Alignment.BottomCenter).size(24.dp, 3.dp).background(Accent, CircleShape))
                }
            }
            VerticalDivider(Modifier.height(15.dp), color = Hair)
            HLine(Modifier.clickable(role = Role.Button, onClick = multi).heightIn(min = 44.dp)
                .padding(horizontal = if (small) 6.dp else 11.dp), 4) {
                IconLine(Glyph.SquareCheckBig, Body, 16)
                Label("多选", size = 13, color = Body, weight = FontWeight.Medium)
            }
        }
    }
}

@Composable
private fun FilterSummary(nav: WorkspaceNavigator, count: Int) {
    val app = nav.app
    HLine(Modifier.fillMaxWidth().background(Subtle).padding(start = 18.dp, end = 6.dp), 4) {
        Label(app.filter.label, Modifier.weight(1f), 13, Active, lines = 1)
        Label("$count 条", size = 13, color = Active)
        if (app.filter.effective.text != null) Link("重新搜索") { nav.push(WorkspacePage.SEARCH) }
        TinyButton(if (app.filter.paused) Glyph.EyeOff else Glyph.Eye,
            if (app.filter.paused) "恢复筛选" else "暂停筛选", box = 40, size = 18) {
            app.filter = app.filter.copy(paused = !app.filter.paused)
        }
        Link("重置", Active) { app.filter = RecordFilter() }
    }
}

@Composable
private fun ListNotices(nav: WorkspaceNavigator, rows: List<Json>) {
    val app = nav.app
    RecordingBanner(nav)
    if (!nav.history && !nav.practicing) {
        if (app.debug) app.rootCoverage?.status?.takeIf { it.isNotBlank() }?.let { Note(it, true) }
        val active = app.sessionRules.count { it.optBoolean("Enabled") }
        if (active > 0) HLine(Modifier.fillMaxWidth().background(Wash).gutter()) {
            IconLine(Glyph.Ban, Active, 16)
            Label("本次拦截  $active 条", Modifier.weight(1f), color = Active)
            Link("管理", Active) { nav.rules(RuleTab.INTERCEPT) }
        }
        if (!app.currentSetup.capabilities.controlsTraffic && app.skippedEvents > 0)
            Note("已跳过 ${app.skippedEvents} 个范围外、无法识别或无法配对的事件。")
    }
    if ((nav.history || nav.practicing || !app.debug) && app.viewedMoments.isNotEmpty()) {
        HLine(Modifier.fillMaxWidth().gutter()) {
            Label("${app.viewedMoments.size} 个时间标记", Modifier.weight(1f), 13, Muted)
            Link("按标记筛选", Active) { nav.push(WorkspacePage.MARKS) }
        }
    }
    PassiveStatus(app, rows) { nav.push(WorkspacePage.CHECKS) }
}

@Composable
private fun NoRecords(nav: WorkspaceNavigator) {
    val app = nav.app
    val waiting = app.viewedRows.isEmpty() && !nav.history && !nav.practicing && app.debug &&
        app.category == 0 && app.filter == RecordFilter()
    if (waiting && app.capturePaused) {
        Empty(Glyph.Pause, "暂无记录", "点下方「恢复抓包」后，新的请求才会出现在这里。")
        return
    }
    val setup = app.currentSetup
    var showApps by remember { mutableStateOf(false) }
    val cleared = app.filter.since > 0
    val tags = app.filter.effective.tags
    val unavailable = tags != null && app.plugins.tagIndex.actions.none { action ->
        tags.keys.isEmpty() || tags.keys.any { it.pluginId == action.plugin.pkg.id }
    }
    Empty(
        if (waiting) Glyph.Activity else Glyph.SearchX,
        when {
            waiting -> "正在等待第一条记录"
            cleared -> "当前时间范围内没有记录"
            else -> "没有匹配的记录"
        },
        when {
            waiting && setup.managed -> "已启动 eCapture 旁路抓包。请在目标应用中发起新的 HTTPS 请求。\n仅显示可还原的请求，只读模式不触发断点。"
            waiting && !setup.capabilities.controlsTraffic -> "已连接本机 eCapture。请在目标应用中发起新的 HTTPS 请求。\n仅显示可还原且符合应用范围的请求。"
            waiting && setup.apps.extended -> "请在抓包范围内的应用中发起请求。\n切换应用后，抓包会在后台继续。"
            waiting -> "在 ${setup.displayName()} 中发起请求即可。\n切换应用后，抓包会在后台继续。"
            unavailable -> "请启用提供所选标签的插件，或清除标签筛选。"
            cleared -> "之前的记录仍保留在本次会话中。"
            else -> "试试其他关键词或清除筛选。"
        },
    ) {
        if (waiting && setup.apps.mode == AppMode.INCLUDE) {
            Act(if (setup.apps.extended) "打开目标应用" else "打开 ${setup.displayName()}", Modifier.widthIn(min = 188.dp), Style.Alt) {
                if (setup.apps.extended) showApps = true else app.launchTarget(setup.target)
            }
        } else if (cleared) Link("恢复之前的记录") {
            app.filter = app.filter.copy(since = 0, until = 0)
        } else if (!waiting) Link("清除筛选") {
            app.category = 0
            app.filter = RecordFilter()
        }
    }
    if (showApps) SessionAppsSheet(app, setup.apps, app.debug) { showApps = false }
}

@Composable
fun TrafficRow(app: CapApp, x: Json, multi: Boolean = false, hit: TextHit? = null) {
    var annotating by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().recordMark(x)
            .combinedClickable(
                onLongClickLabel = "标记与备注",
                onLongClick = { annotating = true },
                onClick = { app.selected = x.str("ID") },
            )
    ) {
        TrafficData(app, x, multi)
        if (x.has("Simulation")) Label("弱网模拟 · " + x.simulationLabel(), Modifier.gutter().padding(bottom = 6.dp), 12, Gold, lines = 2)
        FindingBadge(x)
        if (app.plugins.items.isNotEmpty()) PluginTags(app, x)
        if (x.str("Comment").isNotEmpty() && hit?.field != "comment")
            HLine(Modifier.gutter().padding(bottom = 8.dp), 6) {
                IconLine(Glyph.Pencil, Muted, 13)
                Label(x.str("Comment"), Modifier.weight(1f), 13, Body, lines = 1)
            }
        if (hit != null) SearchExcerpt(hit)
    }
    DividerLine()
    if (annotating) AnnotationSheet(app, x) { annotating = false }
}

@Composable
private fun TrafficData(app: CapApp, x: Json, multi: Boolean) {
    val code = x.clientCode()
    val deliveredCode = x.deliveredCode()
    val state = x.str("State")
    val blocked = state == "已阻断"
    val http = x.http()
    val tls = x.encryptedConnection()
    val failure = x.isFailure()
    val compact = app.compactRows
    val secondary = when {
        blocked -> appName(x.str("App").ifEmpty { "归属未知" })
        http -> x.title()
        else -> x.endpoint()
    }
    val annotations = buildList {
        if (app.replayDrafts.values.any { it.matches(x) }) add("草稿")
        if (x.has("ScriptRuns")) add(if (state.startsWith("本地应答")) "本地" else "扩展")
        if (x.modified()) add("已修改")
        if (x.str("Parent").isNotEmpty()) add("重放")
        x.protocolHint().takeIf { it.isNotBlank() }?.let(::add)
    }
    val meta = (annotations + secondary).joinToString(" · ") +
        if (multi && !blocked) " · " + appName(x.str("App").ifBlank { "归属未知" }) else ""
    HLine(
        Modifier.fillMaxWidth().heightIn(min = if (compact) 49.dp else 61.dp)
            .gutter().padding(vertical = if (compact) 4.dp else 9.dp),
        8,
    ) {
        Column(Modifier.widthIn(min = 51.dp, max = 74.dp)) {
            Label(
                x.str("Method").ifEmpty { x.str("Protocol").substringBefore("/") },
                size = 13, mono = true, color = x.methodColor(), lines = 1, bold = true,
            )
            if (!compact) Gap(4)
            Label(
                remember(x.optLong("At")) { stamp(x.optLong("At")) },
                size = 11, color = Muted, mono = true, weight = FontWeight.Normal, lines = 1,
            )
        }
        Column(Modifier.weight(1f)) {
            Endpoint(x.str("Path").ifBlank { x.title() })
            if (!compact) Gap(4)
            Label(meta, size = 12, color = Muted, lines = 1)
        }
        Column(Modifier.widthIn(max = 106.dp), horizontalAlignment = Alignment.End) {
            when {
                blocked -> Tag(state, Tone.RED)
                x.ticket() -> Tag(state, Tone.ORANGE)
                state.contains("失败") || state.contains("终止") || state.contains("中断") ||
                    state.contains("取消") -> Label(state, size = 13, color = Danger, lines = 1)
                tls -> HLine(space = 3) {
                    IconLine(Glyph.LockKeyhole, Muted, 13)
                    Label("加密", size = 13, color = Muted)
                }
                code > 0 -> StatusCode(code)
                else -> Label(state, size = 13, color = Muted, lines = 1)
            }
            if (!compact) Gap(3)
            Label(
                when {
                    blocked -> (if (deliveredCode > 0) "本地 $deliveredCode · " else "") +
                        if (x.str("Source") == JSON_SOURCE) "原会话规则" else "规则 " + app.ruleNo(x.str("RuleID"))
                    x.optInt("MessageCount") > 0 -> "${x.optInt("MessageCount")} 条消息"
                    x.str("GRPCStatus").isNotEmpty() -> "gRPC " + x.str("GRPCStatus")
                    x.optBoolean("Partial") -> "不完整"
                    x.optBoolean("ReadOnly") && code == 0 -> "只读"
                    !x.hasTiming() -> "无计时"
                    !http -> bytes(x.optLong("Size"))
                    else -> "${x.optLong("Duration")} ms"
                },
                size = 12, color = if (failure) Danger else Muted, mono = true, align = TextAlign.End,
                weight = if (failure) FontWeight.SemiBold else FontWeight.Normal,
            )
        }
    }
}
