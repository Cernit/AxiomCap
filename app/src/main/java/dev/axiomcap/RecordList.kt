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

private class LastRows {
    var rows: List<Json> = emptyList()
    var total: Int? = null
    var errors: Int? = null
}

// Persist settled positions, never individual frames of a fling.
@Composable
internal fun rememberWorkspaceList(
    restore: () -> Pair<Int, Int>?, save: (Pair<Int, Int>) -> Unit,
): LazyListState {
    val position = remember { restore() ?: (0 to 0) }
    val list = rememberLazyListState(position.first, position.second)
    val onSettled by rememberUpdatedState(save)
    LaunchedEffect(list) {
        snapshotFlow {
            if (list.isScrollInProgress) null else list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset
        }.collect { if (it != null) onSettled(it) }
    }
    return list
}

@Composable
internal fun RecordList(nav: WorkspaceNavigator) {
    val app = nav.app
    val current = app.viewedSession
    val history = nav.history || nav.practicing
    val rows = app.viewedRows
    val source = app.visibleSource
    val markers = app.viewedMoments
    val criteria = app.filter.effective
    val view = if (nav.practicing) null else app.book.current
    val list = key(current) { rememberWorkspaceList({ view?.scroll }) { view?.scroll = it } }
    val paged = app.pagedSession
    // During the transition to a disk-backed list, keep the previous
    // composition until its first page can replace it at the same anchor.
    val prior = remember(current) { LastRows() }
    val snapshot = if (paged) prior.rows else app.filteredRows
    val window = rememberSessionWindow(app, if (paged) app.sessionQuery() else null, list, initial = snapshot)
    if (window != null) VisibleSessionTags(app, window, list, headers = 1)
    DisposableEffect(window) {
        app.recordWindow = window
        onDispose { if (app.recordWindow === window) app.recordWindow = null }
    }
    // The item count, placeholders and empty state must describe the same
    // published page, even when the next search batch is already available.
    val page = window?.page
    val loading = window?.busy == true
    val issue = window?.issue.orEmpty()
    val matches = page?.rows ?: snapshot
    val total = if (paged) page?.total ?: prior.total ?: maxOf(source.size, app.storedStatus(current)?.count ?: 0)
        else source.size
    val errors = if (paged) page?.failures ?: prior.errors ?: 0 else remember(source) { source.count(Json::isFailure) }
    SideEffect {
        if (!paged) prior.rows = snapshot else if (page != null) prior.rows = emptyList()
        prior.total = total
        if (!paged || page != null) prior.errors = errors
    }
    val count = page?.count ?: matches.size
    val start = page?.start ?: 0
    val observing = app.debug && !history && app.frozenIds == null
    val newest = page?.newest ?: remember(matches, criteria.order) {
        when (criteria.order) {
            RowOrder.NEWEST -> 0
            RowOrder.OLDEST -> matches.lastIndex
            else -> matches.indices.maxByOrNull { matches[it].optLong("At") } ?: 0
        }
    }
    val following by remember(list, newest, criteria.order) {
        derivedStateOf {
            when (criteria.order) {
                RowOrder.NEWEST -> !list.canScrollBackward && list.firstVisibleItemIndex == 0
                RowOrder.OLDEST -> !list.canScrollForward
                else -> list.layoutInfo.visibleItemsInfo.any { it.index == newest + 1 }
            }
        }
    }
    var seen by remember(current, observing, criteria, app.category) { mutableIntStateOf(-1) }
    val track = observing && !loading && following && app.selected.isEmpty()
    SideEffect {
        if (observing && !loading && (seen < 0 || count < seen || track)) {
            if (track && criteria.order == RowOrder.NEWEST && count > seen && !list.isScrollInProgress) list.requestScrollToItem(0)
            seen = count
        }
    }
    LaunchedEffect(window, app.selected.isEmpty()) {
        if (app.selected.isEmpty()) window?.previewPage = null
    }
    val marks = remember(matches, markers, criteria, app.frozenIds, start, count) {
        if (criteria.order !in setOf(RowOrder.NEWEST, RowOrder.OLDEST) || app.frozenIds != null && !history) emptyMap()
        else momentPositions(matches, markers.filter { it.at >= criteria.since && (criteria.until == 0L || it.at < criteria.until) },
            criteria.order == RowOrder.OLDEST).filterKeys { i ->
                (i > 0 || start == 0) && (i < matches.size || start + i == count)
            }
    }
    val query = criteria.query.trim()
    val indexed = sessionTags(app, source, !paged && criteria.usesTags)
    val tagging = !paged && criteria.usesTags && app.plugins.tagIndex.enabled && source.any { it !in indexed }
    val failedTags = page?.tagFailures ?: if (indexed.isEmpty()) 0 else source.count { indexed[it]?.failed == true }
    var searching by remember(current, query) { mutableStateOf(query.isNotEmpty()) }
    // Search only the visible session, off the UI thread. Conflate revisions so that a busy
    // capture cannot keep cancelling an expensive scan of the bodies.
    LaunchedEffect(current, query, paged) {
        if (paged || query.isEmpty() || current.isEmpty()) {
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
                app.message = e.message ?: uiText(R.string.body_search_failed)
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
    var sort by remember { mutableStateOf(false) }
    var lastCriteria by remember(current) { mutableStateOf(criteria) }
    LaunchedEffect(criteria) {
        if (criteria != lastCriteria) list.requestScrollToItem(0)
        lastCriteria = criteria
    }
    if (sort) RecordSortSheet(criteria.order, { sort = false }) { order ->
        app.filter = app.filter.copy(order = order)
        sort = false
        list.requestScrollToItem(0)
    }
    Column(Modifier.fillMaxSize()) {
        if (!history && app.debug) {
            NetworkBanner(app) { nav.launch(Feature.WEAK) }
            if (app.frozenIds != null) HLine(
                Modifier.fillMaxWidth().background(Base).clickable { app.freezeList() }.gutter().heightIn(min = 40.dp)
            ) {
                IconLine(Glyph.Pause, Body, 15)
                Label(if (app.capturePaused) uiText(R.string.list_paused) else uiText(R.string.list_paused_capture_continues), Modifier.weight(1f), 13, Body)
                val added = rows.size + app.dropped - app.frozenCount
                Label(uiText(R.string.resume, added.coerceAtLeast(0)), size = 13, color = Active, bold = true)
            }
        }
        val search: @Composable () -> Unit = {
            HLine(Modifier.fillMaxWidth().padding(start = 18.dp, end = 10.dp), 5) {
                Search(
                    app.filter.query, uiText(R.string.search_domain_path_or_body), Modifier.weight(1f),
                    description = uiText(R.string.search_session_records), leadingAction = { nav.push(WorkspacePage.SEARCH) },
                ) {
                    if (it.codePointCount(0, it.length) <= 256) {
                        app.filter = app.filter.copy(query = it, paused = false)
                        list.requestScrollToItem(0)
                    }
                }
                val sorted = criteria.order != RowOrder.NEWEST
                HLine(Modifier.clip(Soft).background(if (sorted) Wash else Paper)
                    .clickable(role = Role.Button) { sort = true }
                    .semantics {
                        contentDescription = uiText(R.string.sort)
                        stateDescription = criteria.order.label
                    }
                    .heightIn(min = 44.dp).padding(horizontal = 6.dp), 4) {
                    IconLine(Glyph.ArrowUpDown, if (sorted) Active else Ink, 18)
                    Label(if (sorted) criteria.order.label else uiText(R.string.sort), color = if (sorted) Active else Ink,
                        weight = FontWeight.Medium, lines = 1)
                }
                val active = app.filter.filtersActive
                HLine(Modifier.clip(Soft).background(if (active) Wash else Paper)
                    .clickable(role = Role.Button) { nav.push(WorkspacePage.FILTER) }
                    .semantics { contentDescription = uiText(R.string.filter_records) }.heightIn(min = 44.dp).padding(horizontal = 6.dp), 5) {
                    IconLine(Glyph.ListFilter, if (active) Active else Ink, 18)
                    Label(uiText(R.string.filter), color = if (active) Active else Ink, weight = FontWeight.Medium)
                }
            }
        }
        val tabs: @Composable () -> Unit = {
            RecordTabs(total, errors, app.category,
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
        if (app.filter.filtersActive) FilterSummary(nav, count)
        else if (query.isNotBlank() && !loading && !searching && !tagging && count > 0)
            Label(uiText(R.string.recordlist_matches, count), Modifier.gutter().padding(vertical = 5.dp), 12, Muted)
        if (tagging) TagLoading(app, source) { LoadingProgress() }
        val awaitingPage = window != null && page == null && snapshot.isEmpty()
        if (loading) LoadingProgress {
            if (page != null) Label(uiText(R.string.searching_matches, page.scanned, page.total, count), Modifier.gutter(), 12, Muted)
            else if (awaitingPage) repeat(6) { LoadingRow(app.compactRows) }
        }
        if (window != null && issue.isNotEmpty()) HLine(Modifier.gutter()) {
            Label(issue, Modifier.weight(1f), 13, Danger)
            Link(uiText(R.string.retry), Active) { window.issue = ""; window.retry++ }
        }
        val multi = (!history && app.currentSetup.target.isEmpty()) || remember(rows) {
            val first = rows.firstOrNull { !it.isReplay() }?.str("App")
            rows.any { !it.isReplay() && it.str("App") != first }
        }
        val quick = app.inlineResults
        Box(Modifier.fillMaxWidth().weight(1f)) {
            // Measuring a header-only list would clamp a restored scroll
            // position to zero before the first disk page can be read.
            if (!awaitingPage) LazyColumn(Modifier.fillMaxSize(), state = list) {
                item(key = "notices") {
                    // Keep the leading key measurable even when no banner is shown.
                    // LazyColumn can then follow live insertions at the top.
                    Spacer(Modifier.height(1.dp))
                    ListNotices(nav, rows)
                    if (page != null && page.unreadable > 0) Note(uiText(R.string.some_records_are_damaged_showing_readable), true)
                    if (window != null && window.labelIssue.isNotEmpty()) Note(window.labelIssue, true)
                    val search = criteria.text
                    val errors = maxOf(failedTags, search?.tagFailures ?: 0)
                    if (errors > 0) {
                        if (search != null && search.query.negative && search.tagFailures > 0)
                            Note(uiText(R.string.exclusion_search_skipped_records_with_unreadable, search.tagFailures), true)
                        else Note(uiText(R.string.plugin_tags_unavailable_for_records_results, errors), true)
                    }
                }
                if (count == 0 && !tagging && !loading && issue.isEmpty()) item {
                    if (searching) LoadingProgress() else NoRecords(nav)
                }
                items(count, key = { matches.getOrNull(it - start)?.str("ID") ?: "loading-$it" },
                    contentType = { if (it - start in matches.indices) "traffic" else "loading" }) { i ->
                    val row = matches.getOrNull(i - start)
                    if (row == null) {
                        LoadingRow(app.compactRows)
                        return@items
                    }
                    marks[i - start]?.forEach { MomentLine(it) { nav.push(WorkspacePage.MARKS) } }
                    val id = row.str("ID")
                    val hit = if (paged) row.searchExcerpt() else criteria.text?.hits?.get(id)
                        ?: quick?.hits?.get(id)?.takeIf { it.field.isNotBlank() }
                    TrafficRow(app, row, multi, hit)
                }
                marks[matches.size]?.forEach { m -> item(key = m.id) {
                    MomentLine(m) { nav.push(WorkspacePage.MARKS) }
                } }
            }
            val added = if (seen < 0 || loading) 0 else count - seen
            if (added > 0 && observing && count > 0) {
                val direction by remember(list, newest) {
                    derivedStateOf { if (newest + 1 > list.firstVisibleItemIndex) Glyph.ArrowDown else Glyph.ArrowUp }
                }
                Act(uiText(R.string.label_new, added), Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp),
                    icon = direction, height = 40, size = 13) {
                    seen = count
                    scope.launch { list.scrollToItem(if (newest == 0) 0 else newest + 1) }
                }
            }
        }
    }
}

@Composable
internal fun LoadingRow(compact: Boolean = false) {
    HLine(Modifier.fillMaxWidth().height(if (compact) 50.dp else 64.dp).gutter()) {
        Box(Modifier.width(42.dp).height(12.dp).background(Shade, Soft))
        Box(Modifier.weight(1f).height(12.dp).background(Shade, Soft))
        Box(Modifier.width(34.dp).height(12.dp).background(Shade, Soft))
    }
    DividerLine()
}

@Composable
internal fun RecordSortSheet(order: RowOrder, close: () -> Unit, select: (RowOrder) -> Unit) {
    Sheet(uiText(R.string.sort), close) {
        RowOrder.entries.forEach { value ->
            HLine(Modifier.fillMaxWidth().selectable(order == value, role = Role.RadioButton) { select(value) }
                .gutter().heightIn(min = 52.dp)) {
                Label(value.label, Modifier.weight(1f), 16, if (order == value) Active else Ink)
                if (order == value) IconLine(Glyph.Check, Active, 19)
            }
        }
    }
}

@Composable
private fun RecordTabs(count: Int, errors: Int, selected: Int, select: (Int) -> Unit, multi: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val scaledWidth = maxWidth / LocalDensity.current.fontScale
        val small = scaledWidth < 365.dp
        val stack = scaledWidth < 300.dp || (small && count >= 1_000) || scaledWidth < 415.dp && count >= 10_000
        val font = if (small) 13 else 14
        HorizontalDivider(Modifier.align(Alignment.BottomCenter), color = Hair)
        HLine(Modifier.fillMaxWidth().padding(horizontal = 10.dp).height(IntrinsicSize.Min), 0) {
            listOf(uiText(R.string.all), "HTTP", uiText(R.string.connections), uiText(R.string.errors)).forEachIndexed { i, label ->
                val on = i == selected
                val text = if (on) Ink else Muted
                Box(
                    Modifier.weight(if (i == 0 || i == 3) 1.3f else 1f).fillMaxHeight().heightIn(min = 47.dp)
                        .selectable(on, role = Role.Tab) { select(i) },
                    contentAlignment = Alignment.Center,
                ) {
                    val content: @Composable () -> Unit = {
                        Label(label, size = font, color = text, bold = on, lines = 1)
                        if (i == 0) Label("$count", size = 12, color = text, bold = on, lines = 1)
                        if (i == 3 && errors > 0) Label(
                            "$errors", Modifier.background(Rose, RoundedCornerShape(5.dp)).padding(horizontal = 4.dp),
                            11, Danger, bold = true, lines = 1,
                        )
                    }
                    if (stack) Column(Modifier.padding(vertical = 5.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        content()
                    } else HLine(space = 4) { content() }
                    if (on) Box(Modifier.align(Alignment.BottomCenter).size(24.dp, 3.dp).background(Accent, CircleShape))
                }
            }
            VerticalDivider(Modifier.height(15.dp), color = Hair)
            HLine(Modifier.clickable(role = Role.Button, onClick = multi).heightIn(min = 44.dp)
                .padding(horizontal = if (small) 6.dp else 11.dp), 4) {
                IconLine(Glyph.SquareCheckBig, Body, 16)
                Label(uiText(R.string.select), size = 13, color = Body, weight = FontWeight.Medium)
            }
        }
    }
}

@Composable
private fun FilterSummary(nav: WorkspaceNavigator, count: Int) {
    val app = nav.app
    HLine(Modifier.fillMaxWidth().background(Subtle).padding(start = 18.dp, end = 6.dp), 4) {
        Label(app.filter.label, Modifier.weight(1f), 13, Active, lines = 1)
        Label(uiText(R.string.count_records, count), size = 13, color = Active)
        if (app.filter.effective.text != null) Link(uiText(R.string.search_again)) { nav.push(WorkspacePage.SEARCH) }
        TinyButton(if (app.filter.paused) Glyph.EyeOff else Glyph.Eye,
            if (app.filter.paused) uiText(R.string.resume_filters) else uiText(R.string.pause_filters), box = 40, size = 18) {
            app.filter = app.filter.copy(paused = !app.filter.paused)
        }
        Link(uiText(R.string.reset), Active) { app.filter = RecordFilter(order = app.filter.order) }
    }
}

@Composable
private fun ListNotices(nav: WorkspaceNavigator, rows: List<Json>) {
    val app = nav.app
    RecordingBanner(nav)
    if (!nav.history && !nav.practicing) {
        if (app.debug) app.rootCoverage?.status?.takeIf { it.isNotBlank() }?.let { Note(it, true) }
        val active = app.enabledScripts.filter { app.captureSetup.apps.appliesTo(it.appId) }
        if (app.debug && app.captureSetup.capabilities.controlsTraffic && active.any { it.decision != null }) HLine(Modifier.fillMaxWidth().background(Wash).gutter()) {
            IconLine(Glyph.ListFilter, Active, 16)
            val blocks = active.count { it.decision == RewriteKind.BLOCK }
            Label(uiText(R.string.active_rewrite_count, active.size) + if (blocks > 0) uiText(R.string.active_block_count, blocks) else "", Modifier.weight(1f), color = Active)
            Link(uiText(R.string.manage), Active) { nav.rules(RuleTab.REWRITES) }
        }
        if (!app.currentSetup.capabilities.controlsTraffic && app.skippedEvents > 0)
            Note(uiText(R.string.skipped_out_of_scope_unknown_or, app.skippedEvents))
    }
    if ((nav.history || nav.practicing || !app.debug) && app.viewedMoments.isNotEmpty()) {
        HLine(Modifier.fillMaxWidth().gutter()) {
            Label(uiText(R.string.time_markers, app.viewedMoments.size), Modifier.weight(1f), 13, Muted)
            Link(uiText(R.string.filter_by_marker), Active) { nav.push(WorkspacePage.MARKS) }
        }
    }
    PassiveStatus(app, rows) { nav.push(WorkspacePage.CHECKS) }
}

@Composable
private fun NoRecords(nav: WorkspaceNavigator) {
    val app = nav.app
    val waiting = app.viewedRows.isEmpty() && !nav.history && !nav.practicing && app.debug &&
        app.category == 0 && app.filter.copy(order = RowOrder.NEWEST) == RecordFilter()
    if (waiting && app.capturePaused) {
        Empty(Glyph.Pause, uiText(R.string.no_records_yet), uiText(R.string.tap_resume_capture_below_to_see))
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
            waiting -> uiText(R.string.waiting_for_the_first_record)
            cleared -> uiText(R.string.no_records_in_this_time_range)
            else -> uiText(R.string.no_matching_records)
        },
        when {
            waiting && setup.managed -> uiText(R.string.passive_ecapture_is_running_make_a)
            waiting && !setup.capabilities.controlsTraffic -> uiText(R.string.connected_to_local_ecapture_make_a)
            waiting && setup.apps.extended -> uiText(R.string.make_a_request_in_an_app)
            waiting -> uiText(R.string.make_a_request_in_ncapture_continues, setup.displayName())
            unavailable -> uiText(R.string.enable_the_plugin_that_provides_the)
            cleared -> uiText(R.string.earlier_records_remain_in_this_session)
            else -> uiText(R.string.try_another_keyword_or_clear_filters)
        },
    ) {
        if (waiting && setup.apps.mode == AppMode.INCLUDE) {
            Act(if (setup.apps.extended) uiText(R.string.open_target_app) else uiText(R.string.recordlist_open, setup.displayName()), Modifier.widthIn(min = 188.dp), Style.Alt) {
                if (setup.apps.extended) showApps = true else app.launchTarget(setup.target)
            }
        } else if (cleared) Link(uiText(R.string.restore_earlier_records)) {
            app.filter = app.filter.copy(since = 0, until = 0)
        } else if (!waiting) Link(uiText(R.string.clear_filters)) {
            app.category = 0
            app.filter = RecordFilter(order = app.filter.order)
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
                onLongClickLabel = uiText(R.string.marks_and_notes),
                onLongClick = { annotating = true },
                onClick = { app.selected = x.str("ID") },
            )
    ) {
        TrafficData(app, x, multi)
        if (x.has("Simulation")) Label(uiText(R.string.simulation) + x.simulationLabel(), Modifier.gutter().padding(bottom = 6.dp), 12, Gold, lines = 2)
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
        blocked -> appName(x.str("App").ifEmpty { uiText(R.string.unknown_app) })
        http -> x.title()
        else -> x.endpoint()
    }
    val annotations = buildList {
        if (x.has("ScriptRuns")) add(if (state.startsWith("本地应答")) uiText(R.string.local) else uiText(R.string.extensions))
        if (x.modified()) add(uiText(R.string.modified))
        if (x.isReplay()) add(uiText(R.string.replay))
        x.protocolHint().takeIf { it.isNotBlank() }?.let(::add)
    }
    val meta = (annotations + secondary).joinToString(" · ") +
        if (multi && !blocked) " · " + appName(x.str("App").ifBlank { uiText(R.string.unknown_app) }) else ""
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
                blocked -> Tag(state.recordLabel(), Tone.RED)
                x.ticket() -> Tag(state.recordLabel(), Tone.ORANGE)
                state == "请求已取消" || state == "握手已取消" -> Label(state.recordLabel(), size = 13, color = Muted, lines = 1)
                state.contains("失败") || state.contains("终止") || state.contains("中断") ||
                    state.contains("取消") -> Label(state.recordLabel(), size = 13, color = Danger, lines = 1)
                tls -> HLine(space = 3) {
                    IconLine(Glyph.LockKeyhole, Muted, 13)
                    Label(uiText(R.string.encrypted), size = 13, color = Muted)
                }
                code > 0 -> StatusCode(code)
                else -> Label(state.recordLabel(), size = 13, color = Muted, lines = 1)
            }
            if (!compact) Gap(3)
            Label(
                when {
                    blocked -> (if (deliveredCode > 0) uiText(R.string.recordlist_local, deliveredCode) else "") +
                        if (x.str("Source") == JSON_SOURCE) uiText(R.string.original_session_rules) else uiText(R.string.rule_prefix) + app.ruleNo(x.str("RuleID"))
                    x.optInt("MessageCount") > 0 -> uiText(R.string.messages, x.optInt("MessageCount"))
                    x.str("GRPCStatus").isNotEmpty() -> "gRPC " + x.str("GRPCStatus")
                    x.optBoolean("Partial") -> if (code == 206 && !failure) uiText(R.string.partial_content) else uiText(R.string.incomplete)
                    x.optBoolean("ReadOnly") && code == 0 -> uiText(R.string.read_only)
                    !x.hasTiming() -> uiText(R.string.no_timing)
                    !http -> bytes(x.optLong("Size"))
                    else -> "${x.optLong("Duration")} ms"
                },
                size = 12, color = if (failure) Danger else Muted, mono = true, align = TextAlign.End,
                weight = if (failure) FontWeight.SemiBold else FontWeight.Normal,
            )
        }
    }
}
