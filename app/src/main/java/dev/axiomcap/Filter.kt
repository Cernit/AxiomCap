package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

fun Json.isFailure(): Boolean {
    if (has("IsFailure")) return getBoolean("IsFailure")
    val state = str("State")
    return optInt("Code") in 400..599 ||
        (str("GRPCStatus").toIntOrNull() ?: 0) != 0 ||
        state.endsWith("失败") ||
        state in listOf("请求不完整", "响应不完整", "交付中断", "请求无效")
}

private val searchFields = listOf(
    "App", "Host", "IP", "Path", "Method", "Protocol", "Source", "Connection", "RuleName", "State", "Code",
    "Transport", "Application", "ALPN", "UpstreamProtocol", "StreamID", "GRPCStatus",
    "Comment", "ResponseType", "Origin",
)

enum class RowOrder(val label: String) {
    NEWEST("最新在前"),
    OLDEST("最早在前"),
    DURATION("耗时最长"),
    SIZE("内容最大"),
}

data class RecordFilter(
    val query: String = "",
    val target: String = "",
    val host: String = "",
    val exactHost: Boolean = false,
    val minutes: Int = 0,
    val protocols: Set<String> = emptySet(),
    val methods: Set<String> = emptySet(),
    val status: Int = 0,
    val content: Int = 0,
    val breakpoint: Boolean = false,
    val annotation: String = "",
    val mime: String = "",
    val site: SiteScope? = null,
    val text: TextResults? = null,
    val order: RowOrder = RowOrder.NEWEST,
    val inScope: Boolean = false,
    val withResponse: Boolean = false,
    val withParameters: Boolean = false,
    val hideStatic: Boolean = false,
    val minMillis: Long = 0,
    val minBytes: Long = 0,
    val paused: Boolean = false,
    val since: Long = 0L,
    val until: Long = 0L,
    val tags: TagFilter? = null,
) {
    private val term = query.trim()
    val usesTags get() = tags != null || term.isNotEmpty()
    val effective get() = if (paused) RecordFilter() else this

    val label: String
        get() = when {
            paused -> "筛选已暂停"
            text?.stale == true -> "插件已变更，请重新搜索"
            tags != null -> tags.label
            since > 0 -> stamp(since) + if (until > 0) " – " + stamp(until) else " 之后"
            text != null -> (if (text.query.negative) "排除" else "搜索") + "「${text.query.term}」"
            site != null -> site.label
            inScope -> "目标范围内"
            host.isNotEmpty() -> host
            annotation.isNotEmpty() -> annotationChoices[annotation] ?: "已标记"
            mime.isNotEmpty() -> mime
            order != RowOrder.NEWEST -> order.label
            else -> "已筛选"
        }

    // Reference implementation for differential tests and an expired JNI snapshot.
    fun select(rows: List<Json>, category: Int, included: (Json) -> Boolean = { false },
        inlineHits: Set<String> = emptySet(), indexed: Map<Json, RowTags> = emptyMap(),
        nowMs: Long = System.currentTimeMillis()): List<Json> {
        if (category == 0 && this == RecordFilter()) return rows
        val selected = rows.filter { matches(it, category, included, inlineHits, indexed, nowMs) }
        return when (order) {
            RowOrder.NEWEST -> selected
            RowOrder.OLDEST -> selected.asReversed()
            RowOrder.DURATION -> selected.sortedByDescending { it.optLong("Duration") }
            RowOrder.SIZE -> selected.sortedByDescending { it.optLong("Size") }
        }
    }

    fun matches(x: Json, category: Int, included: (Json) -> Boolean = { false },
        inlineHits: Set<String> = emptySet(), indexed: Map<Json, RowTags> = emptyMap(),
        nowMs: Long = System.currentTimeMillis()): Boolean {
        if (
            category == 1 && !x.http() ||
                category == 2 && x.http() ||
                category == 3 && !x.isFailure()
        )
            return false
        if (since > 0 && x.optLong("At") < since || until > 0 && x.optLong("At") >= until) return false
        if (tags != null && !tags.matches(indexed[x])) return false
        if (site != null && !site.matches(x)) return false
        if (text != null && x.str("ID") !in text.ids) return false
        if (inScope && !included(x) || withResponse && x.clientCode() <= 0 ||
            withParameters && !x.optBoolean("HasParameters")) return false
        if (minMillis > 0 && x.optLong("Duration") < minMillis ||
            minBytes > 0 && x.optLong("Size") < minBytes) return false
        if (hideStatic && x.str("Path").substringBefore('?').substringAfterLast('.', "").lowercase() in staticTypes)
            return false
        if (mime.isNotEmpty() && mime != x.str("ResponseType")) return false
        when (annotation) {
            "" -> Unit
            "any" -> if (!x.annotated()) return false
            "note" -> if (x.str("Comment").isEmpty()) return false
            "color" -> if (x.str("Highlight").isEmpty()) return false
            else -> if (annotation != x.str("Highlight")) return false
        }
        if (target != "" && target != x.str("App")) return false
        if (exactHost && host.isNotEmpty() && !host.equals(x.str("Host"), true)) return false
        if (
            !exactHost && host.isNotEmpty() &&
                !x.str("IP").contains(host, true) && !x.str("Host").contains(host, true)
        )
            return false
        if (minutes > 0 && x.optLong("At") < nowMs - minutes * 60000L)
            return false
        if (protocols.isNotEmpty() && x.protocolTags().none { it in protocols }) return false
        if (content == 3 && !x.encryptedConnection()) return false
        if (methods.isNotEmpty() && x.str("Method") !in methods) return false
        if (status > 0 && x.clientCode() / 100 != status) return false
        if (
            content == 1 && !x.optBoolean("CanReplay") ||
                content == 2 && !x.optBoolean("Partial") ||
                content == 4 && !x.modified() ||
                content == 5 && x.str("Parent") == "" ||
                content == 6 && x.str("State") != "已阻断"
        )
            return false
        if (breakpoint && x.hits().none { it.isBreakpoint() }) return false
        return term.isEmpty() || x.str("ID") in inlineHits ||
            indexed[x]?.labels?.any { it.matches(term) } == true ||
            searchFields.any { x.str(it).contains(term, true) } ||
            x.protocolTags().any { it.contains(term, true) } ||
            x.clientCode().takeIf { it > 0 }?.toString()?.contains(term) == true ||
            (term.all { it.isDigit() || it in "- :" } &&
                stamp(x.optLong("At"), "MM-dd HH:mm:ss").contains(term))
    }
}

private val staticTypes = setOf("css", "js", "mjs", "map", "jpg", "jpeg", "png", "webp", "svg", "avif",
    "gif", "ico", "woff", "woff2", "ttf", "eot", "otf")

@Composable
fun FilterPage(app: CapApp, close: () -> Unit) {
    var f by remember { mutableStateOf(app.filter.copy(paused = false)) }
    var category by remember { mutableIntStateOf(app.category) }
    val rows = app.visibleSource
    val scope = app.analysisSettings.scope
    val inline = app.inlineResults?.takeIf { it.query.term == f.query.trim() }
    val indexed = sessionTags(app, rows, f.usesTags)
    val count = remember(rows, category, f, scope, inline, indexed) {
        app.selectRows(rows, f, category, scope, inline?.ids.orEmpty(), indexed).size
    }
    var open by remember { mutableStateOf("") }
    if (open == "插件标签") {
        TagPage(app, rows, f.tags, { open = "" }) {
            f = f.copy(tags = it)
            open = ""
        }
        return
    }
    if (open == "目标范围") {
        TargetScopePage(app, { open = "" }) {
            f = f.copy(inScope = true)
            if (category == 2) category = 0
            open = ""
        }
        return
    }
    val times = mapOf(0 to "不限", 5 to "最近 5 分钟", 15 to "最近 15 分钟", 60 to "最近 1 小时")
    val statuses = mapOf(0 to "不限", 1 to "1xx", 2 to "2xx", 3 to "3xx", 4 to "4xx", 5 to "5xx")
    val contents = listOf("不限", "可重放", "内容不完整", "加密连接", "已修改", "独立重放", "已阻断")
    Page(
        "筛选记录",
        close,
        action = {
            Link("预设", Active) { open = "预设" }
            Link("重置") {
                f = RecordFilter()
                category = 0
            }
        },
        footer = {
            val loading = f.usesTags && app.plugins.tagIndex.enabled && rows.any { it !in indexed }
            if (loading) TagLoading(app, rows) { Note("正在读取插件标签…") }
            Footer("查看 $count 条匹配记录", "取消", close) {
                app.filter = f
                app.category = category
                close()
            }
        },
    ) {
        Scroll {
            Gap(10)
            Search(f.query, "搜索域名、路径、应用、标签或备注", Modifier.fillMaxWidth().gutter()) {
                f = f.copy(query = it)
            }
            Gap(14)
            Box(Modifier.gutter()) {
                Segments(listOf("全部", "HTTP", "连接", "异常"), category, 40) { category = it }
            }
            Gap(8)
            InfoRow("全文搜索", f.text?.query?.term ?: "不限", icon = Glyph.Search) { open = "全文搜索" }
            HLine(Modifier.fillMaxWidth().clickable { open = "目标范围" }.gutter().heightIn(min = 55.dp)) {
                Label("仅看目标范围", Modifier.weight(1f), 15, Body)
                Link(if (scope.active.isEmpty()) "设置" else "管理 (${scope.active.size})", Active) { open = "目标范围" }
                Toggle(f.inScope, "仅看目标范围") {
                    if (it && scope.active.isEmpty()) open = "目标范围" else f = f.copy(inScope = it)
                }
            }
            DividerLine()
            f.site?.let { site ->
                HLine(Modifier.gutter().heightIn(min = 55.dp)) {
                    Label("站点地图", color = Muted)
                    Label(site.label, Modifier.weight(1f), mono = true, lines = 2)
                    TinyButton(Glyph.X, "移除站点条件") { f = f.copy(site = null) }
                }
                DividerLine()
            }
            if (app.plugins.tagIndex.enabled || f.tags != null)
                InfoRow("插件标签", f.tags?.label ?: "不限", icon = Glyph.Puzzle) { open = "插件标签" }
            InfoRow("标记与备注", annotationChoices.getValue(f.annotation)) { open = "标记与备注" }
            InfoRow("排序", f.order.label) { open = "排序" }
            InfoRow("目标应用", appName(f.target)) { open = "目标应用" }
            InfoRow("域名或 IP", f.host.ifBlank { "不限" }, mono = f.host != "") { open = "域名或 IP" }
            InfoRow("时间范围", times.getValue(f.minutes)) { open = "时间范围" }
            Gap(14)
            Chips(
                "协议",
                (listOf("HTTP", "HTTP/2", "HTTP/3", "QUIC", "TLS", "DNS") +
                    rows.flatMap { it.protocolTags() } + f.protocols).distinct(),
                f.protocols,
            ) {
                f = f.copy(protocols = it)
            }
            Gap(14)
            Chips(
                "请求方法",
                (listOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS") +
                        rows.map { it.str("Method") }.filter { it.isNotEmpty() })
                    .distinct(),
                f.methods,
            ) {
                f = f.copy(methods = it)
            }
            Gap(18)
            InfoRow("响应状态", statuses.getValue(f.status)) { open = "响应状态" }
            InfoRow("响应类型", f.mime.ifBlank { "不限" }) { open = "响应类型" }
            InfoRow("内容状态", contents[f.content]) { open = "内容状态" }
            InfoRow("耗时与大小", listOfNotNull(
                f.minMillis.takeIf { it > 0 }?.let { "≥ $it ms" },
                f.minBytes.takeIf { it > 0 }?.let { "≥ $it B" }
            ).joinToString(" · ").ifEmpty { "不限" }) { open = "耗时与大小" }
            Section("只看有响应的请求") { Toggle(f.withResponse, "只看有响应的请求") { f = f.copy(withResponse = it) } }
            Section("带查询或表单参数") { Toggle(f.withParameters, "带查询或表单参数") { f = f.copy(withParameters = it) } }
            Section("隐藏静态资源") { Toggle(f.hideStatic, "隐藏静态资源") { f = f.copy(hideStatic = it) } }
            if (f.hideStatic) Note("按路径后缀隐藏常见的图片、字体、JS、CSS 和源映射文件。")
            Gap(12)
            HLine(Modifier.gutter()) {
                Label("只看断点命中", Modifier.weight(1f), 15, Body)
                Toggle(f.breakpoint, "只看断点命中") { f = f.copy(breakpoint = it) }
            }
        }
    }
    if (open == "预设")
        PresetSheet(app, f, category, { open = "" }) { next, tab ->
            f = next
            category = tab
            open = ""
        }
    else if (open == "耗时与大小") {
        var duration by remember { mutableStateOf(f.minMillis.takeIf { it > 0 }?.toString().orEmpty()) }
        var size by remember { mutableStateOf(f.minBytes.takeIf { it > 0 }?.toString().orEmpty()) }
        Sheet(open, { open = "" }, footer = {
            Footer("应用下限", "取消", { open = "" }) {
                f = f.copy(minMillis = duration.toLongOrNull() ?: 0, minBytes = size.toLongOrNull() ?: 0)
                open = ""
            }
        }) {
            Section("最短耗时", "毫秒")
            Entry(duration, Modifier.fillMaxWidth().gutter(), "最短耗时（ms）") {
                if (it.length <= 12 && it.all { c -> c in '0'..'9' }) duration = it
            }
            Section("最小内容大小", "字节")
            Entry(size, Modifier.fillMaxWidth().gutter(), "最小内容大小（B）") {
                if (it.length <= 12 && it.all { c -> c in '0'..'9' }) size = it
            }
            Note("留空或填 0 表示不限。耗时不含断点等待，大小沿用列表中的内容大小。")
        }
    }
    else if (open == "全文搜索")
        TextSearchSheet(app, f.text, { open = "" }) {
            f = f.copy(text = it)
            open = ""
        }
    else if (open != "")
        Sheet(open, { open = "" }) {
            if (open == "域名或 IP") {
                Entry(f.host, Modifier.fillMaxWidth().gutter(), open) {
                    f = f.copy(host = it.trim(), exactHost = false)
                }
                Gap(14)
                Act("确定", Modifier.fillMaxWidth().gutter()) { open = "" }
            } else {
                if (open == "响应状态") Note("按客户端实际收到的状态码筛选，含本地阻断或修改后返回的状态码。")
                if (open == "响应类型") Note("按交付响应的 Content-Type 筛选，忽略字符集等附加参数。")
                val options =
                    when (open) {
                        "标记与备注" -> annotationChoices
                        "排序" -> RowOrder.entries.associate { it.name to it.label }
                        "响应类型" -> mapOf("" to "不限") +
                            (rows.map { it.str("ResponseType") } + f.mime)
                                .filter { it.isNotEmpty() }.distinct().sorted().associateWith { it }
                        "目标应用" ->
                            (listOf("") + rows.map { it.str("App") }).distinct().associateWith {
                                it
                            }
                        "时间范围" -> times.mapKeys { it.key.toString() }
                        "响应状态" -> statuses.mapKeys { it.key.toString() }
                        else -> contents.indices.associate { it.toString() to contents[it] }
                    }
                options.forEach { (key, value) ->
                    InfoRow(if (open == "目标应用") appName(key) else value, "") {
                        f =
                            when (open) {
                                "标记与备注" -> f.copy(annotation = key)
                                "排序" -> f.copy(order = RowOrder.valueOf(key))
                                "响应类型" -> f.copy(mime = key)
                                "目标应用" -> f.copy(target = key)
                                "时间范围" -> f.copy(minutes = key.toInt())
                                "响应状态" -> f.copy(status = key.toInt())
                                else -> f.copy(content = key.toInt())
                            }
                        open = ""
                    }
                }
            }
        }
}

@Composable
private fun Chips(
    title: String,
    options: List<String>,
    values: Set<String>,
    change: (Set<String>) -> Unit,
) {
    var more by remember { mutableStateOf(false) }
    Section(title, "可多选")
    val choices = if (more || options.size <= 3) options else options.take(2)
    val all =
        listOf("全部") + choices + if (choices.size == options.size) emptyList() else listOf("更多")
    Column(Modifier.gutter(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        all.chunked(4).forEach { row ->
            HLine(space = 8) {
                row.forEach { name ->
                    val on =
                        name in values ||
                            name == "全部" && values.isEmpty() ||
                            name == "更多" && values.any { it !in choices }
                    Act(
                        if (name == "WebSocket") "WS" else name,
                        Modifier.weight(1f),
                        if (on) Style.Main else Style.Alt,
                        height = 40,
                        size = if (name.length > 6) 12 else 14,
                    ) {
                        when (name) {
                            "全部" -> change(emptySet())
                            "更多" -> more = true
                            else -> change(if (on) values - name else values + name)
                        }
                    }
                }
                repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}
