package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.dp
import java.util.Locale

internal fun Long.durationLabel() = when {
    this < 1000 -> "$this ms"
    this < 60000 -> "%.2f s".format(Locale.ROOT, this / 1000.0)
    else -> "%.1f min".format(Locale.ROOT, this / 60000.0)
}

internal fun Json.measuredResponse() =
    hasTiming() && !has("Simulation") && optInt("Code") >= 200 &&
        str("State") in listOf("已完成", "已修改") && !ticket() &&
        optLong("Duration", -1) >= 0

internal class Latencies(rows: List<Json>) {
    private val sorted = rows.filter { it.measuredResponse() }.map { it.optLong("Duration") }.sorted()

    val count = sorted.size
    // Nearest rank, including zero-millisecond responses and repeated values.
    fun percentile(p: Int): Long? = sorted.getOrNull((count * p + 99) / 100 - 1)
}

internal class RequestTimeline(source: List<Json>) {
    val rows = source.filter { it.str("Origin").isNotEmpty() && it.str("Method").isNotEmpty() }
        .sortedBy { it.optLong("At") }
    val latency = Latencies(rows)
    val failures = rows.count(Json::isFailure)
    val start = rows.firstOrNull()?.optLong("At") ?: 0L
    val span = rows.maxOfOrNull { it.optLong("At") - start + it.elapsedMillis() } ?: 0L
    val longest = latency.percentile(100) ?: 0L
    val routes = observedSites(rows, "", false).flatMap { it.routes }.map { it to Latencies(it.records) }
        .sortedWith(compareByDescending<Pair<Route, Latencies>> { it.second.percentile(95) }
            .thenByDescending { it.first.records.size })
}

internal fun Json.elapsedMillis() = optLong("Duration").coerceAtLeast(0) + optLong("WaitMs").coerceAtLeast(0)

@Composable
internal fun TimelinePage(app: CapApp, close: () -> Unit, apply: () -> Unit = close) {
    var all by remember { mutableStateOf(false) }
    var tab by remember { mutableIntStateOf(0) }
    var help by remember { mutableStateOf(false) }
    val rows = if (all) app.viewedRows else app.filteredRows
    val timeline = remember(rows) { RequestTimeline(rows) }
    val stats = timeline.latency
    var marking by remember { mutableStateOf(false) }
    if (marking) TimePicker(app) { marking = false; all = false }
    Page("请求时间线", close, action = {
        TinyButton(Glyph.Info, "统计说明") { help = true }
    }) {
        SessionSubset(app, all) { all = it }
        Metrics(
            "HTTP / 异常" to "${timeline.rows.size} / ${timeline.failures}",
            "P50" to (stats.percentile(50)?.durationLabel() ?: "—"),
            "P95" to (stats.percentile(95)?.durationLabel() ?: "—"),
        )
        Tabs(listOf("时间瀑布", "耗时排行", "按接口"), tab) { tab = it }
        if (timeline.rows.isEmpty()) {
            Empty(Glyph.Activity, "没有可展示的 HTTP 请求", "可切换到整个会话，或调整记录筛选条件。")
        } else if (tab == 2) {
            Note("按接口 P95 从高到低排列，点击查看该接口的记录。")
            LazyColumn(Modifier.fillMaxSize()) {
                items(timeline.routes, key = { it.first.scope.let { s -> s.origin + " " + s.label } }) { (route, latency) ->
                    Column(Modifier.fillMaxWidth().clickable {
                        app.filter = (if (all) RecordFilter() else app.filter.effective).copy(site = route.scope)
                        if (all) app.category = 0
                        apply()
                    }.gutter().padding(vertical = 12.dp)) {
                        HLine {
                            Label(route.scope.method, mono = true, color = route.records.first().methodColor())
                            Label(route.scope.path, Modifier.weight(1f), mono = true, bold = true, lines = 2)
                            Label("${route.records.size} 次", color = Muted)
                        }
                        Gap(4)
                        Label(route.scope.origin, color = Muted, size = 13, mono = true, lines = 1)
                        Gap(8)
                        HLine {
                            val p50 = latency.percentile(50)?.durationLabel() ?: "—"
                            val p95 = latency.percentile(95)?.durationLabel() ?: "—"
                            Label("P50  $p50", Modifier.weight(1f), size = 13)
                            Label("P95  $p95", Modifier.weight(1f), size = 13, color = Active)
                            Label("异常 ${route.failures}", size = 13, color = if (route.failures > 0) Danger else Muted)
                        }
                    }
                    DividerLine()
                }
            }
        } else key(tab, all) {
            val ranked = tab == 1
            val order = remember(timeline, ranked) {
                if (ranked) timeline.rows.filter { it.measuredResponse() }.sortedByDescending { it.optLong("Duration") }
                else timeline.rows
            }
            val refs = remember(order) { order.map { PreviewRef(it.str("ID")) } }
            val span = if (ranked) timeline.longest else timeline.span
            val criteria = if (all) RecordFilter() else app.filter.effective
            val markers = app.viewedMoments
            val marks = remember(order, markers, criteria) {
                if (ranked) emptyMap() else momentPositions(order, markers.filter {
                    it.at >= criteria.since && (criteria.until == 0L || it.at < criteria.until)
                }, true)
            }
            HLine(Modifier.fillMaxWidth().background(Base).gutter().padding(vertical = 10.dp), 5) {
                Label(if (ranked) "0 ms" else stamp(timeline.start, "HH:mm:ss.SSS"), mono = true, size = 12)
                Spacer(Modifier.weight(1f))
                Label("${stats.count} 条计入分位数", size = 12, color = Muted)
                Spacer(Modifier.weight(1f))
                Label((if (ranked) "" else "+") + span.durationLabel(), mono = true, size = 12)
            }
            LazyColumn(Modifier.fillMaxSize()) {
                if (order.isEmpty()) item {
                    Empty(Glyph.Activity, "暂无可排名的请求", "只对已完成且有上游响应和耗时记录的请求进行排名。")
                }
                itemsIndexed(order, key = { _, x -> x.str("ID") }) { index, row ->
                    marks[index]?.forEach { MomentLine(it) { marking = true } }
                    val start = if (ranked) 0L else row.optLong("At") - timeline.start
                    TimelineRow(row, start, span, ranked) { app.previewInOrder(refs[index], refs) }
                }
                marks[order.size]?.forEach { m -> item(key = m.id) { MomentLine(m) { marking = true } } }
            }
        }
    }
    if (help) Sheet("统计说明", { help = false }) {
        Note("瀑布图按原始开始时间对齐。条形覆盖已记录的总时长，包括断点等待。耗时排行和分位数均扣除断点等待。")
        Note("蓝色表示常规记录，红色表示异常。橙色圆点表示有断点等待。没有真实计时的记录只显示开始位置。")
        Note("P50 和 P95 取已完成或已修改、取得上游响应的 HTTP 请求。按耗时从小到大排列后取第 50% 和 95% 的位置，向上取整。无样本时显示 —。")
        Note("未完成、仅本地响应、升级连接和无计时的离线样本和弱网模拟记录不计入分位数。统计与列表一样，只包含已加载的记录。")
    }
}

@Composable
private fun TimelineRow(row: Json, start: Long, span: Long, ranked: Boolean, open: () -> Unit) {
    val wait = row.optLong("WaitMs")
    val duration = row.optLong("Duration")
    val measured = row.hasTiming()
    val color = if (row.isFailure()) Danger else Blue
    val elapsed = if (ranked) duration else row.elapsedMillis()
    Column(Modifier.fillMaxWidth().recordMark(row).clickable(onClick = open).gutter().padding(vertical = 10.dp)) {
        HLine {
            Label(row.str("Method"), size = 13, color = row.methodColor(), mono = true)
            Label(row.str("Path"), Modifier.weight(1f), size = 14, mono = true, lines = 1)
            Label(row.clientCode().takeIf { it > 0 }?.toString() ?: "—", mono = true, color = color)
        }
        Gap(4)
        HLine {
            Label(row.title(), Modifier.weight(1f), size = 12, color = Muted, lines = 1)
            if (!ranked) Label("+" + start.durationLabel(), size = 12, color = Muted)
            if (wait > 0) Label("等待 " + wait.durationLabel(), size = 12, color = Active)
            val label = when {
                !measured -> "无计时"
                row.ticket() || row.str("State") in listOf("等待上游", "发送中", "传输中") -> row.str("State")
                else -> elapsed.durationLabel()
            }
            Label(label, size = 13, bold = true)
        }
        val colors = LocalPalette.current
        Canvas(Modifier.fillMaxWidth().height(16.dp)) {
            val scale = size.width / span.coerceAtLeast(1)
            repeat(5) { i ->
                val at = i * size.width / 4
                drawLine(colors.hair, Offset(at, 0f), Offset(at, size.height), 1.dp.toPx())
            }
            drawLine(colors.shade, Offset(0f, center.y), Offset(size.width, center.y), 1.dp.toPx())
            val left = (start * scale).coerceIn(0f, size.width)
            val width = (elapsed * scale).coerceIn(0f, size.width - left)
            if (measured && width >= 2.dp.toPx()) {
                drawRect(color, Offset(left, center.y - 3.dp.toPx()), Size(width, 6.dp.toPx()))
            } else {
                drawLine(if (measured) color else colors.muted, Offset(left, center.y - 2.dp.toPx()),
                    Offset(left, center.y + 2.dp.toPx()), 2.dp.toPx(), StrokeCap.Round)
            }
            if (wait > 0) drawCircle(colors.accent, 3.dp.toPx(), Offset(left + width, center.y))
        }
    }
    DividerLine()
}
