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
) {
    private val term = query.trim()

    val label: String
        get() = when {
            text != null -> "搜索「${text.query.term}」"
            site != null -> site.label
            host.isNotEmpty() -> host
            annotation.isNotEmpty() -> annotationChoices[annotation] ?: "已标记"
            mime.isNotEmpty() -> mime
            order != RowOrder.NEWEST -> order.label
            else -> "已筛选"
        }

    fun select(rows: List<Json>, category: Int): List<Json> {
        if (category == 0 && this == RecordFilter()) return rows
        val selected = rows.filter { matches(it, category) }
        return when (order) {
            RowOrder.NEWEST -> selected
            RowOrder.OLDEST -> selected.asReversed()
            RowOrder.DURATION -> selected.sortedByDescending { it.optLong("Duration") }
            RowOrder.SIZE -> selected.sortedByDescending { it.optLong("Size") }
        }
    }

    fun matches(x: Json, category: Int): Boolean {
        if (
            category == 1 && !x.http() ||
                category == 2 && x.http() ||
                category == 3 && !x.isFailure()
        )
            return false
        if (site != null && !site.matches(x)) return false
        if (text != null && x.str("ID") !in text.hits) return false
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
        if (minutes > 0 && x.optLong("At") < System.currentTimeMillis() - minutes * 60000L)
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
        return term.isEmpty() ||
            searchFields.any { x.str(it).contains(term, true) } ||
            x.protocolTags().any { it.contains(term, true) } ||
            x.clientCode().takeIf { it > 0 }?.toString()?.contains(term) == true ||
            (term.all { it.isDigit() || it in "- :" } &&
                stamp(x.optLong("At"), "MM-dd HH:mm:ss").contains(term))
    }
}

@Composable
fun FilterPage(app: CapApp, close: () -> Unit) {
    var f by remember { mutableStateOf(app.filter) }
    val rows = app.viewedRows
    val count = remember(rows, app.category, f) { rows.count { f.matches(it, app.category) } }
    var open by remember { mutableStateOf("") }
    val times = mapOf(0 to "不限", 5 to "最近 5 分钟", 15 to "最近 15 分钟", 60 to "最近 1 小时")
    val statuses = mapOf(0 to "不限", 2 to "2xx", 3 to "3xx", 4 to "4xx", 5 to "5xx")
    val contents = listOf("不限", "可重放", "内容不完整", "加密连接", "已修改", "独立重放", "已阻断")
    Page(
        "筛选记录",
        close,
        action = { Link("重置") { f = RecordFilter() } },
        footer = {
            Footer("查看 $count 条匹配记录", "取消", close) {
                app.filter = f
                close()
            }
        },
    ) {
        Scroll {
            Gap(10)
            Search(f.query, "搜索域名、IP、路径、应用或备注", Modifier.fillMaxWidth().gutter()) {
                f = f.copy(query = it)
            }
            Gap(14)
            InfoRow("全文搜索", f.text?.query?.term ?: "不限", icon = Glyph.Search) { open = "全文搜索" }
            f.site?.let { site ->
                HLine(Modifier.gutter().heightIn(min = 55.dp)) {
                    Label("站点地图", color = Muted)
                    Label(site.label, Modifier.weight(1f), mono = true, lines = 2)
                    TinyButton(Glyph.X, "移除站点条件") { f = f.copy(site = null) }
                }
                DividerLine()
            }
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
            Gap(12)
            HLine(Modifier.gutter()) {
                Label("只看断点命中", Modifier.weight(1f), 15, Body)
                Toggle(f.breakpoint, "只看断点命中") { f = f.copy(breakpoint = it) }
            }
        }
    }
    if (open == "全文搜索")
        TextSearchSheet(app.viewedSession, f.text, { open = "" }) {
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
