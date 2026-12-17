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
    val label get() = if (method.isEmpty()) origin else "$method $path"

    fun matches(row: Json) =
        row.str("Origin") == origin && (method.isEmpty() ||
            row.str("Method") == method && row.str("Path").substringBefore('?') == path)
}

internal data class Route(val scope: SiteScope, val records: List<Json>) {
    val failures = records.count { it.isFailure() }
    val slowest = records.maxOf { it.optLong("Duration") }
    val codes = records.map { it.clientCode() }.filter { it > 0 }.distinct().sorted()
}

internal data class Site(val origin: String, val routes: List<Route>) {
    val count = routes.sumOf { it.records.size }
    val failures = routes.sumOf { it.failures }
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
fun SiteMapPage(app: CapApp, close: () -> Unit) {
    var query by remember { mutableStateOf("") }
    var errorsFirst by remember { mutableStateOf(false) }
    val expanded = remember { mutableStateMapOf<String, Boolean>() }
    val base = app.filter.copy(site = null)
    val narrowed = base != RecordFilter() || app.category != 0
    var all by remember { mutableStateOf(app.category == 2) }
    val source = app.viewedRows
    val category = app.category
    val sites = remember(source, query, all, base, category, errorsFirst) {
        val rows = if (all) source else base.select(source, category)
        observedSites(rows, query, errorsFirst)
    }
    fun show(scope: SiteScope) {
        app.filter = (if (all) RecordFilter() else base).copy(site = scope)
        app.category = if (all) 0 else category
        close()
    }
    Page("站点地图", close) {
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
                    }
                    DividerLine(false)
                }
                if (open)
                    items(site.routes, key = { it.scope.method + " " + it.scope.origin + " " + it.scope.path }) { route ->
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
            if (sites.isNotEmpty())
                item {
                    Gap(8)
                    Note("按原始请求的站点、方法和路径汇总，不区分查询参数。状态码以客户端收到的版本为准。点击接口可筛选记录。")
                    Gap(16)
                }
        }
    }
}
