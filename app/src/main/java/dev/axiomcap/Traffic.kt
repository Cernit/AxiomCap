package dev.axiomcap

import android.os.SystemClock
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.*
import kotlinx.coroutines.*

@Composable
fun appName(id: String): String {
    val pm = LocalContext.current.packageManager
    return remember(id) {
        when (id) {
            LAB -> "内置测试客户端"
            "" -> "全部应用"
            else ->
                runCatching { pm.getApplicationLabel(pm.getApplicationInfo(id, 0)).toString() }
                    .getOrDefault(id)
        }
    }
}

@Composable fun Setup.displayName() = appName(if (lab) LAB else target)

fun elapsed(start: Long, now: Long = System.currentTimeMillis()): String {
    val sec = ((now - start) / 1000).coerceAtLeast(0)
    return "%02d:%02d:%02d".format(Locale.ROOT, sec / 3600, sec / 60 % 60, sec % 60)
}

fun Json.methodColor() =
    when (str("Method")) {
        "" -> Muted
        "GET",
        "HEAD",
        "OPTIONS" -> Body
        else -> Blue
    }

fun Json.endpoint() =
    str("IP").ifEmpty { "地址未知" } + if (optInt("Port") > 0) ":" + str("Port") else ""

fun Json.modified() = listOf("RequestAction", "ResponseAction").any { str(it) == "修改放行" }

fun Json.http() = str("Method").isNotBlank() || str("Source") == "离线明文"

fun CapApp.number(x: Json) = "#" + x.str("ID").take(5)

fun CapApp.ruleNo(id: String): String {
    val i = rules.indexOfFirst { it.str("ID") == id }
    return "#" + if (i < 0) id.take(5) else (i + 1).toString().padStart(2, '0')
}

@Composable
fun Traffic(
    app: CapApp,
    configure: () -> Unit,
    change: (String) -> Unit,
    filter: () -> Unit,
    importSample: () -> Unit,
) {
    val history = app.filterSession.isNotBlank()
    val guard = app.mode == "guard"
    val current = app.filterSession.ifBlank { app.session }
    val rows = remember(app.rows, current) { app.rows.filter { it.str("Session") == current } }
    val matches =
        remember(rows, app.filter, app.category) {
            rows.filter { app.filter.matches(it, app.category) }
        }
    Column(Modifier.fillMaxSize()) {
        if (!history) {
            HLine(
                Modifier.fillMaxWidth()
                    .padding(start = 20.dp, end = 7.dp, top = 6.dp, bottom = 6.dp)
                    .heightIn(min = 58.dp),
                0,
            ) {
                Column(Modifier.weight(1f).clickable(onClick = configure)) {
                    HLine(space = 5) {
                        Label(
                            app.setup.displayName(),
                            Modifier.weight(1f, fill = false),
                            23,
                            bold = true,
                            lines = 1,
                        )
                        IconLine(Glyph.ChevronDown, Ink, 18)
                    }
                    HLine(space = 6) {
                        Label(
                            app.setup.title,
                            Modifier.weight(1f, fill = false),
                            size = 13,
                            color = Muted,
                            lines = 1,
                        )
                        if (
                            guard ||
                                app.debug &&
                                    app.setup.protect &&
                                    app.rules.any { it.optBoolean("Enabled") && !it.isBreakpoint() }
                        ) {
                            VerticalDivider(Modifier.height(12.dp), color = Line)
                            IconLine(Glyph.ShieldCheck, Body, 14)
                            Label(if (app.setup.lab) "仅内置防护" else "防护中", size = 13, color = Body)
                        }
                    }
                }
                if (app.debug) TinyButton(Glyph.Search, "搜索记录", onClick = filter)
                TinyButton(Glyph.Settings, "采集设置", onClick = configure)
            }
            if (!app.debug) {
                Idle(app, change, importSample)
                return
            }
            CaptureStatus(app) { change("off") }
            if (app.setup.lab) Lab(app)
        }
        Tabs(
            listOf("全部  ${rows.size}", "HTTP", "连接", "已阻断"),
            app.category,
            action = {
                TinyButton(
                    Glyph.ListFilter,
                    "筛选记录",
                    if (app.filter != RecordFilter()) Active else Ink,
                    onClick = filter,
                )
            },
        ) {
            app.category = it
        }
        if (app.filter != RecordFilter())
            HLine(Modifier.fillMaxWidth().background(Base).gutter()) {
                Label("已筛选  ·  ${matches.size} 条记录", Modifier.weight(1f), color = Active)
                Link("重置") { app.filter = RecordFilter() }
            }
        if (app.dropped > 0) Note("内存容量有限，已移出 ${app.dropped} 条记录", true)
        val multi =
            rows.filter { it.str("Parent").isEmpty() }.map { it.str("App") }.distinct().size > 1 ||
                (!history && !app.setup.lab && app.setup.target.isEmpty())
        LazyColumn(Modifier.fillMaxSize()) {
            if (matches.isEmpty())
                item {
                    val waiting =
                        rows.isEmpty() &&
                            !history &&
                            app.category == 0 &&
                            app.filter == RecordFilter()
                    Column(
                        Modifier.fillParentMaxHeight().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Empty(
                            Glyph.Activity,
                            if (waiting) "正在等待第一条记录" else "没有匹配的记录",
                            when {
                                !waiting -> "试试更改筛选条件"
                                app.setup.lab -> "选择上方的请求开始实验。"
                                else -> "在 ${app.setup.displayName()} 中发起请求即可。\n切换应用后，抓包会在后台继续。"
                            },
                        ) {
                            if (waiting && !app.setup.lab && app.setup.target.isNotEmpty()) {
                                Act(
                                    "打开 ${app.setup.displayName()}",
                                    Modifier.widthIn(min = 188.dp),
                                    Style.Alt,
                                ) {
                                    val intent =
                                        app.packageManager.getLaunchIntentForPackage(
                                            app.setup.target
                                        )
                                    if (intent != null)
                                        runCatching { app.startActivity(intent) }
                                            .onFailure { app.message = "无法打开目标应用" }
                                    else app.message = "无法打开目标应用"
                                }
                            } else if (!waiting)
                                Link("清除筛选") {
                                    app.category = 0
                                    app.filter = RecordFilter()
                                }
                        }
                    }
                }
            items(matches, key = { it.str("ID") }) { TrafficRow(app, it, multi) }
        }
    }
}

@Composable
private fun Idle(app: CapApp, change: (String) -> Unit, importSample: () -> Unit) {
    val guard = app.mode == "guard"
    Scroll {
        Gap(22)
        HLine(Modifier.gutter(), 12) {
            if (guard) IconLine(Glyph.ShieldCheck, Ink, 20)
            else Box(Modifier.size(10.dp).background(Dim, CircleShape))
            Label(
                when {
                    app.busy -> "正在启动"
                    guard && app.setup.lab -> "本机实验防护中"
                    guard -> "日常防护中"
                    else -> "已全部停止"
                },
                size = 17,
                bold = true,
            )
        }
        Gap(8)
        Note(
            when {
                guard && app.setup.lab -> "防护仅作用于内置测试客户端，不接管其他应用流量。只记录规则命中信息，不保存请求或响应正文。"
                guard -> "作用于${app.setup.scope}。只记录规则命中信息，不保存请求或响应正文。"
                else -> "当前未采集流量，也未执行防护规则。"
            }
        )
        Gap(22)
        HLine(Modifier.fillMaxWidth().gutter(), 12) {
            Act(if (guard) "临时调试" else "开始抓包", Modifier.weight(1.42f), enabled = !app.busy) {
                change("debug")
            }
            Act(
                if (guard) "管理防护" else "开启防护",
                Modifier.weight(1f),
                Style.Alt,
                enabled = !app.busy,
            ) {
                if (guard) app.tab = 2 else change("guard")
            }
        }
        if (guard && app.setup.lab) Lab(app)
        Gap(32)
        DividerLine(false)
        Gap(14)
        Section("最近会话") {
            HLine(Modifier.clickable { app.tab = 3 }.heightIn(min = 44.dp), 4) {
                Label("全部历史", color = Muted)
                IconLine(Glyph.ChevronRight, Muted, 17)
            }
        }
        val recent = app.sessions().take(2)
        if (recent.isEmpty()) {
            Gap(12)
            Note("暂无会话。结束抓包后，可在这里回看记录。")
            Gap(24)
            DividerLine()
        }
        recent.forEach { SessionRow(app, it, true) }
        Gap(16)
        Section("快捷入口")
        if (!guard)
            InfoRow("本机实验", "无需 VPN", icon = Glyph.FlaskConical, color = Muted) {
                app.enterLab()
            }
        InfoRow("导入明文记录", "HTTP/1.x", icon = Glyph.Import, color = Muted, click = importSample)
    }
}

@Composable
private fun Lab(app: CapApp) {
    Column(Modifier.fillMaxWidth().background(Base).gutter().padding(vertical = 10.dp)) {
        HLine {
            Act("GET /items", Modifier.weight(1f), Style.Alt, height = 38, size = 14) {
                app.sample("/items?page=1")
            }
            Act("GET /ads", Modifier.weight(1f), Style.Alt, height = 38, size = 14) {
                app.sample("/ads")
            }
        }
        Gap(6)
        Label(app.receipt.ifBlank { "仅访问本机测试服务" }, size = 13, color = Muted, lines = 3)
    }
}

private data class Rate(val up: Float = 0f, val down: Float = 0f)

@Composable
private fun CaptureStatus(app: CapApp, stop: () -> Unit) {
    var rates by remember(app.started) { mutableStateOf(emptyList<Rate>()) }
    LaunchedEffect(app.started) {
        var previous = Bridge.invoke("traffic")
        var time = SystemClock.elapsedRealtime()
        while (isActive) {
            delay(500)
            val now = SystemClock.elapsedRealtime()
            val stats = Bridge.invoke("traffic")
            fun rate(k: String) =
                (stats.optLong(k) - previous.optLong(k)).coerceAtLeast(0).toFloat() /
                    (now - time).coerceAtLeast(1)
            rates = rates.takeLast(69) + Rate(rate("Up"), rate("Down"))
            previous = stats
            time = now
        }
    }
    Gap(5)
    HLine(Modifier.fillMaxWidth().gutter(), 11) {
        Box(Modifier.size(10.dp).background(Accent, CircleShape))
        Label("抓包中", size = 16, bold = true)
        Label(elapsed(app.started, rememberNow()), Modifier.weight(1f), 22, mono = true, lines = 1)
        HLine(
            Modifier.clip(Soft)
                .background(Ink)
                .clickable(onClick = stop)
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            Box(Modifier.size(10.dp).background(White, RoundedCornerShape(2.dp)))
            Label("停止", size = 14, color = White, bold = true)
        }
    }
    HLine(Modifier.gutter().padding(vertical = 6.dp), 14) {
        Canvas(Modifier.weight(1f).height(56.dp)) {
            val mid = size.height * .43f
            drawLine(
                Dim,
                Offset(0f, mid),
                Offset(size.width, mid),
                1.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(1.5.dp.toPx(), 2.dp.toPx())),
            )
            val step = size.width / 70
            val maxRate = max(0.1f, rates.maxOfOrNull { max(it.up, it.down) } ?: 0f)
            rates.forEachIndexed { i, r ->
                val x = (70 - rates.size + i) * step
                val up = (mid - 4.dp.toPx()) * r.up / maxRate
                val down = (size.height - mid - 4.dp.toPx()) * r.down / maxRate
                drawRect(Body, Offset(x, mid - up - 1.dp.toPx()), Size(step * .56f, up))
                drawRect(Accent, Offset(x, mid + 1.dp.toPx()), Size(step * .56f, down))
            }
        }
        val last = rates.lastOrNull() ?: Rate()
        Column {
            listOf(last.up, last.down).forEachIndexed { i, v ->
                HLine(Modifier.heightIn(min = 24.dp), 4) {
                    IconLine(
                        if (i == 0) Glyph.ArrowUp else Glyph.ArrowDown,
                        if (i == 0) Ink else Active,
                        15,
                        2f,
                    )
                    Label(
                        if (v > 0 && v < 1) "%.1f".format(v) else v.roundToInt().toString(),
                        mono = true,
                    )
                    Label("KB/s", size = 12, color = Muted)
                }
            }
        }
    }
}

@Composable
fun TrafficRow(app: CapApp, x: Json, multi: Boolean = false) {
    val code = x.clientCode()
    val deliveredCode = x.deliveredCode()
    val state = x.str("State")
    val blocked = state == "已阻断"
    val http = x.http()
    val tls = x.str("Protocol") == "TLS"
    val secondary =
        when {
            blocked -> appName(x.str("App").ifEmpty { "归属未知" })
            http -> x.title()
            else -> x.endpoint()
        }
    HLine(
        Modifier.fillMaxWidth()
            .clickable { app.selected = x.str("ID") }
            .heightIn(min = 66.dp)
            .gutter()
            .padding(vertical = 9.dp),
        8,
    ) {
        Column(Modifier.widthIn(min = 66.dp)) {
            Label(
                x.str("Method").ifEmpty { x.str("Protocol").substringBefore("/") },
                size = 14,
                mono = true,
                color = x.methodColor(),
                lines = 1,
            )
            Gap(4)
            Label(
                stamp(x.optLong("At")),
                size = 12,
                color = Muted,
                mono = true,
                weight = FontWeight.Normal,
            )
        }
        Column(Modifier.weight(1f)) {
            Label(x.str("Path").ifBlank { x.title() }, size = 15, mono = true, lines = 1)
            Gap(4)
            Label(
                secondary +
                    if (multi && !blocked) "  ·  " + appName(x.str("App").ifBlank { "归属未知" })
                    else "",
                size = 13,
                color = Muted,
                lines = 1,
            )
        }
        Column(horizontalAlignment = Alignment.End) {
            HLine(space = 4) {
                if (x.modified()) Label("已修改", size = 12, color = Active)
                if (x.str("Parent") != "") Label("重放", size = 12, color = Active)
                when {
                    blocked -> {
                        IconLine(Glyph.Ban, Danger, 14)
                        Label(state, size = 13, color = Danger)
                    }
                    x.ticket() -> Label(state, size = 13, color = Active)
                    state.contains("失败") ||
                        state.contains("终止") ||
                        state.contains("中断") ||
                        state.contains("取消") ->
                        Label(state, Modifier.widthIn(max = 86.dp), 13, Danger, lines = 1)
                    tls -> {
                        IconLine(Glyph.LockKeyhole, Muted, 14)
                        Label("加密", size = 13, color = Muted)
                    }
                    code > 0 ->
                        Label(
                            "$code",
                            size = 15,
                            color = if (code >= 400) Danger else Ink,
                            mono = true,
                        )
                    else -> Label(state, Modifier.widthIn(max = 84.dp), 13, Muted, lines = 1)
                }
            }
            Gap(4)
            Label(
                when {
                    blocked ->
                        (if (deliveredCode > 0) "本地 $deliveredCode · " else "") +
                            "规则 " +
                            app.ruleNo(x.str("RuleID"))
                    x.optBoolean("Partial") -> "不完整"
                    !http -> bytes(x.optLong("Size"))
                    else -> "${x.optLong("Duration")} ms"
                },
                size = 12,
                color = Muted,
                mono = true,
            )
        }
    }
    DividerLine()
}
