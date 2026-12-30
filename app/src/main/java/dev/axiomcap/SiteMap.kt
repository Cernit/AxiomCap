package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp

// The URL path stays escaped. /a%2Fb, /a/b and /a/b/ are distinct routes.
// Only the query is omitted, so pages of the same resource stay together.
data class SiteScope(val origin: String, val method: String = "", val path: String = "") {
    val label get() = if (method.isEmpty()) origin + path else "$method $path"

    fun matches(row: Json) =
        row.str("Origin") == origin && if (method.isEmpty()) row.str("Path").substringBefore('?').startsWith(path)
        else row.str("Method") == method && row.str("Path").substringBefore('?') == path
}

internal data class Route(
    val scope: SiteScope, val records: List<Json>,
    val failures: Int, val slowest: Long, val codes: List<Int>,
)

internal data class Site(
    val origin: String, val routes: List<Route>,
    val count: Int, val failures: Int,
)

// Build one visible level at a time. Even a deeply nested path costs only
// one string scan and cannot overflow the stack or allocate a node per slash.
internal class SiteLevel(site: Site, val prefix: String) {
    private val groups = site.routes.filter { it.scope.path.startsWith(prefix) }.groupBy { route ->
        val path = route.scope.path
        val boundary = path.indexOf('/', prefix.length)
        if (boundary < 0) "" else path.take(boundary + 1)
    }
    val routes = groups[""].orEmpty()
    val folders = groups.filterKeys { it.isNotEmpty() }
    val parent = prefix.dropLast(1).substringBeforeLast('/', "") + "/"
}

@Composable
fun SiteMapPage(app: CapApp, close: () -> Unit, apply: () -> Unit = close) {
    var query by remember { mutableStateOf("") }
    var errorsFirst by remember { mutableStateOf(false) }
    var directories by remember { mutableStateOf(false) }
    val prefixes = remember(query) { mutableStateMapOf<String, String>() }
    val expanded = remember { mutableStateMapOf<String, Boolean>() }
    val base = app.filter.effective.copy(site = null)
    val narrowed = base != RecordFilter() || app.category != 0
    var all by remember { mutableStateOf(app.category == 2) }
    val source = app.viewedRows
    val inlineHits = app.inlineResults?.ids.orEmpty()
    val category = app.category
    val indexed = sessionTags(app, source, !all && base.usesTags)
    val sites = remember(source, query, all, base, category, errorsFirst, inlineHits, indexed) {
        val rows = if (all) source else app.selectRows(source, base, category, inlineHits, indexed)
        app.analysis(rows).sites(query, errorsFirst)
    }
        ?: return Page(uiText(R.string.site_map), close) { Note(ANALYSIS_EXPIRED, true) }
    fun show(scope: SiteScope) {
        app.filter = (if (all) RecordFilter() else base).copy(site = scope)
        app.category = if (all) 0 else category
        apply()
    }
    Page(uiText(R.string.site_map), close, action = {
        Link(if (directories) uiText(R.string.flat_list) else uiText(R.string.by_folder), Active, Glyph.LayoutGrid) { directories = !directories }
    }) {
        Gap(8)
        Search(query, uiText(R.string.search_site_method_or_path), Modifier.gutter().fillMaxWidth()) { query = it }
        if (narrowed) {
            Gap(12)
            Box(Modifier.gutter()) {
                Segments(listOf(uiText(R.string.current_filter), uiText(R.string.entire_session)), if (all) 1 else 0, 40) { all = it == 1 }
            }
        }
        HLine(Modifier.gutter().heightIn(min = 54.dp)) {
            Label(
                uiText(R.string.sites_endpoints, sites.size, sites.sumOf { it.routes.size }),
                Modifier.weight(1f),
                color = Muted,
            )
            Label(uiText(R.string.errors_first), size = 13)
            Toggle(errorsFirst, uiText(R.string.errors_first)) { errorsFirst = it }
        }
        DividerLine(false)
        LazyColumn(Modifier.fillMaxSize()) {
            if (sites.isEmpty())
                item {
                    Empty(
                        Glyph.LayoutGrid,
                        uiText(R.string.no_matching_sites),
                        uiText(R.string.only_recorded_http_requests_are_counted),
                    )
                }
            sites.forEach { site ->
                val open = expanded[site.origin] ?: (sites.size == 1 || query.isNotBlank())
                item(key = site.origin) {
                    HLine(
                        Modifier.fillMaxWidth().background(Base)
                            .clickable { expanded[site.origin] = !open }
                            .padding(start = 16.dp, end = 10.dp, top = 9.dp, bottom = 9.dp),
                        8,
                    ) {
                        IconLine(if (open) Glyph.ChevronDown else Glyph.ChevronRight, Body, 16)
                        Column(Modifier.weight(1f)) {
                            Label(site.origin, size = 15, bold = true, mono = true)
                            Gap(3)
                            Label(
                                uiText(R.string.endpoints_requests, site.routes.size, site.count) +
                                    if (site.failures > 0) uiText(R.string.sitemap_errors, site.failures) else "",
                                size = 13,
                                color = if (site.failures > 0) Danger else Muted,
                            )
                        }
                        Link(uiText(R.string.entire_site), Active) { show(SiteScope(site.origin)) }
                    }
                    DividerLine(false)
                }
                if (open) {
                    val level = if (directories) SiteLevel(site, prefixes[site.origin] ?: "/") else null
                    if (level != null) {
                        if (level.prefix != "/") item(key = "parent " + site.origin) {
                            HLine(Modifier.fillMaxWidth().clickable { prefixes[site.origin] = level.parent }
                                .gutter().heightIn(min = 48.dp)) {
                                IconLine(Glyph.ArrowUp, Active, 18)
                                Label(uiText(R.string.up_one_level), color = Active)
                                Label(level.prefix, Modifier.weight(1f), color = Muted, mono = true, lines = 2)
                                Link(uiText(R.string.root_folder)) { prefixes.remove(site.origin) }
                            }
                            DividerLine()
                        }
                        level.folders.forEach { (dir, routes) ->
                            item(key = "dir " + site.origin + dir) {
                                HLine(Modifier.fillMaxWidth().clickable { prefixes[site.origin] = dir }
                                    .gutter().heightIn(min = 56.dp)) {
                                    IconLine(Glyph.ChevronRight, Muted, 18)
                                    Label(dir.removePrefix(level.prefix), Modifier.weight(1f), mono = true, lines = 2)
                                    Label(uiText(R.string.analysisdata_endpoints, routes.size), size = 13, color = Muted)
                                    Link(uiText(R.string.filter), Active) { show(SiteScope(site.origin, path = dir)) }
                                }
                                DividerLine()
                            }
                        }
                    }
                    items(level?.routes ?: site.routes, key = { it.scope.method + " " + it.scope.origin + " " + it.scope.path }) { route ->
                        HLine(
                            Modifier.fillMaxWidth().clickable { show(route.scope) }
                                .gutter().padding(vertical = 13.dp),
                            9,
                        ) {
                            Column(Modifier.weight(1f)) {
                                HLine {
                                    Label(route.scope.method, color = route.records.first().methodColor(), mono = true)
                                    Label(route.scope.path, Modifier.weight(1f), mono = true, lines = 3)
                                }
                                Gap(5)
                                val code = route.codes.take(4).joinToString(" / ").ifEmpty { uiText(R.string.no_status_code) } +
                                    if (route.codes.size > 4) " …" else ""
                                val timing = if (route.slowest > 0) uiText(R.string.slowest_ms, route.slowest) else ""
                                Label(
                                    code + timing + if (route.failures > 0) uiText(R.string.sitemap_errors_value, route.failures) else "",
                                    size = 12,
                                    color = if (route.failures > 0) Danger else Muted,
                                )
                            }
                            Label(uiText(R.string.times, route.records.size), color = Body)
                            IconLine(Glyph.ChevronRight, Faint, 16)
                        }
                        DividerLine()
                    }
                }
            }
            if (sites.isNotEmpty())
                item {
                    Gap(8)
                    Note(uiText(R.string.grouped_by_original_site_method_and))
                    Gap(16)
                }
        }
    }
}
