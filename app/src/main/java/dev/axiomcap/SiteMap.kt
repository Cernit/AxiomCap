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
    val failures: Int = records.count { it.isFailure() },
    val slowest: Long = records.maxOf { it.optLong("Duration") },
    val codes: List<Int> = records.map { it.clientCode() }.filter { it > 0 }.distinct().sorted(),
)

internal data class Site(
    val origin: String, val routes: List<Route>,
    val count: Int = routes.sumOf { it.records.size },
    val failures: Int = routes.sumOf { it.failures },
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

internal fun observedSites(rows: List<Json>, query: String, errorsFirst: Boolean): List<Site> {
    val term = query.trim()
    return rows.asSequence()
        .filter { it.str("Origin").isNotEmpty() && it.str("Method").isNotEmpty() }
        .groupBy { SiteScope(it.str("Origin"), it.str("Method"), it.str("Path").substringBefore('?')) }
        .filterKeys { term.isEmpty() || it.origin.contains(term, true) || it.label.contains(term, true) }
        .map { Route(it.key, it.value) }
        .groupBy { it.scope.origin }
        .map { (origin, routes) ->
            Site(
                origin,
                routes.sortedWith(
                    compareByDescending<Route> { if (errorsFirst) it.failures else 0 }
                        .thenByDescending { it.records.size }
                        .thenBy { it.scope.path }
                        .thenBy { it.scope.method }
                ),
            )
        }
        .sortedWith(
            compareByDescending<Site> { if (errorsFirst) it.failures else 0 }
                .thenByDescending { it.count }
                .thenBy { it.origin }
        )
}

@Composable
fun SiteMapPage(app: CapApp, close: () -> Unit, apply: () -> Unit = close) {
    var query by remember { mutableStateOf("") }
    var errorsFirst by remember { mutableStateOf(false) }
    var directories by remember { mutableStateOf(false) }
    val prefixes = remember(query) { mutableStateMapOf<String, String>() }
    val expanded = remember { mutableStateMapOf<String, Boolean>() }
    val base = app.filter.effective.copy(site = null)
    val targets = app.analysisSettings.scope
    var adding by remember { mutableStateOf<SiteScope?>(null) }
    val narrowed = base != RecordFilter() || app.category != 0
    var all by remember { mutableStateOf(app.category == 2) }
    val source = app.viewedRows
    val inlineHits = app.inlineResults?.ids.orEmpty()
    val category = app.category
    val indexed = sessionTags(app, source, !all && base.usesTags)
    val sites = remember(source, query, all, base, category, errorsFirst, targets, inlineHits, indexed) {
        val rows = if (all) source else app.selectRows(source, base, category, targets, inlineHits, indexed)
        app.analysis(rows).sites(query, errorsFirst)
    }
    fun show(scope: SiteScope) {
        app.filter = (if (all) RecordFilter() else base).copy(site = scope)
        app.category = if (all) 0 else category
        apply()
    }
    adding?.let { ScopeEditor(app, { adding = null }, initial = it.origin, path = it.path) }
    Page("站点地图", close, action = {
        Link(if (directories) "平铺列表" else "按目录", Active, Glyph.LayoutGrid) { directories = !directories }
    }) {
        Gap(8)
        Search(query, "搜索站点、方法或路径", Modifier.gutter().fillMaxWidth()) { query = it }
        if (narrowed) {
            Gap(12)
            Box(Modifier.gutter()) {
                Segments(listOf("当前筛选", "整个会话"), if (all) 1 else 0, 40) { all = it == 1 }
            }
        }
        HLine(Modifier.gutter().heightIn(min = 54.dp)) {
            Label(
                "${sites.size} 个站点 · ${sites.sumOf { it.routes.size }} 个接口",
                Modifier.weight(1f),
                color = Muted,
            )
            Label("异常优先", size = 13)
            Toggle(errorsFirst, "异常优先") { errorsFirst = it }
        }
        DividerLine(false)
        LazyColumn(Modifier.fillMaxSize()) {
            if (sites.isEmpty())
                item {
                    Empty(
                        Glyph.LayoutGrid,
                        "没有匹配的站点",
                        "只汇总已记录的 HTTP 请求。试试调整筛选条件或搜索词。",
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
                                "${site.routes.size} 个接口  ·  ${site.count} 次请求" +
                                    if (site.failures > 0) "  ·  ${site.failures} 次异常" else "",
                                size = 13,
                                color = if (site.failures > 0) Danger else Muted,
                            )
                        }
                        Link("整站", Active) { show(SiteScope(site.origin)) }
                        TinyButton(Glyph.Plus, "添加站点到目标范围", box = 40) { adding = SiteScope(site.origin) }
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
                                Label("上一级", color = Active)
                                Label(level.prefix, Modifier.weight(1f), color = Muted, mono = true, lines = 2)
                                Link("根目录") { prefixes.remove(site.origin) }
                            }
                            DividerLine()
                        }
                        level.folders.forEach { (dir, routes) ->
                            item(key = "dir " + site.origin + dir) {
                                HLine(Modifier.fillMaxWidth().clickable { prefixes[site.origin] = dir }
                                    .gutter().heightIn(min = 56.dp)) {
                                    IconLine(Glyph.ChevronRight, Muted, 18)
                                    Label(dir.removePrefix(level.prefix), Modifier.weight(1f), mono = true, lines = 2)
                                    Label("${routes.size} 个接口", size = 13, color = Muted)
                                    Link("筛选", Active) { show(SiteScope(site.origin, path = dir)) }
                                }
                                DividerLine()
                            }
                        }
                    }
                    items(level?.routes ?: site.routes, key = { it.scope.method + " " + it.scope.origin + " " + it.scope.path }) { route ->
                        HLine(
                            Modifier.fillMaxWidth().combinedClickable(
                                onLongClickLabel = "添加到目标范围", onLongClick = { adding = route.scope },
                                onClick = { show(route.scope) },
                            )
                                .gutter().padding(vertical = 13.dp),
                            9,
                        ) {
                            Column(Modifier.weight(1f)) {
                                HLine {
                                    Label(route.scope.method, color = route.records.first().methodColor(), mono = true)
                                    Label(route.scope.path, Modifier.weight(1f), mono = true, lines = 3)
                                }
                                Gap(5)
                                val code = route.codes.take(4).joinToString(" / ").ifEmpty { "无状态码" } +
                                    if (route.codes.size > 4) " …" else ""
                                val timing = if (route.slowest > 0) "   最慢 ${route.slowest} ms" else ""
                                Label(
                                    code + timing + if (route.failures > 0) "   异常 ${route.failures} 次" else "",
                                    size = 12,
                                    color = if (route.failures > 0) Danger else Muted,
                                )
                            }
                            Label("${route.records.size} 次", color = Body)
                            IconLine(Glyph.ChevronRight, Faint, 16)
                        }
                        DividerLine()
                    }
                }
            }
            if (sites.isNotEmpty())
                item {
                    Gap(8)
                    Note("按原始请求的站点、方法和路径汇总，忽略查询参数。状态码以客户端收到的版本为准。点击筛选记录，长按接口可添加到目标范围。")
                    Gap(16)
                }
        }
    }
}
