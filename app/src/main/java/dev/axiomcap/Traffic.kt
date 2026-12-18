package dev.axiomcap

import android.os.SystemClock
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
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
    if (id.isEmpty()) return "全部应用"
    if (id == "归属未知" || id.startsWith("UID ")) return id
    val app = LocalContext.current.applicationContext as CapApp
    app.cachedLabel(id)?.let { return it }
    return key(id) {
        val name by produceState(id) {
            value = withContext(Dispatchers.IO) { app.label(id) }
        }
        name
    }
}

internal val CapApp.canStartCapture get() = !busy && when {
    setup.managed -> collector.installed
    setup.capabilities.controlsTraffic -> true
    else -> setup.observerPort in 1..65535
}

@Composable fun Setup.displayName() = appName(target)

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

fun Json.endpoint(): String {
    val ip = str("IP").ifEmpty { "地址未知" }
    val port = optInt("Port")
    if (port <= 0) return ip
    return if (':' in ip) "[$ip]:$port" else "$ip:$port"
}

fun Json.modified() = str("RequestAction") == "修改放行" || str("ResponseAction") == "修改放行"

fun Json.http() = str("Method").isNotBlank() || str("Source") == "离线明文"

internal fun Json.hasTiming() = str("Source") != "离线明文" && !optBoolean("TimingMissing")

fun CapApp.number(x: Json) = "#" + x.str("ID").take(5)

fun CapApp.ruleNo(id: String): String {
    val rule = allRules.firstOrNull { it.str("ID") == id } ?: return "#" + id.take(5)
    val group =
        if (rule.has("CaptureSession")) sessionRules
        else rules.filter { it.isBreakpoint() == rule.isBreakpoint() }
    val i = group.indexOf(rule)
    return "#" + if (i < 0) id.take(5) else (i + 1).toString().padStart(2, '0')
}

@Composable
fun Traffic(
    app: CapApp,
    openMethod: () -> Unit,
    change: (String) -> Unit,
    filter: () -> Unit,
    importSample: () -> Unit,
    analyze: (AnalysisTool) -> Unit,
    pickTarget: () -> Unit = {},
    openCertificate: () -> Unit = {},
) {
    val history = app.filterSession.isNotBlank()
    val current = app.viewedSession
    val setup = app.currentSetup
    var showRate by rememberSaveable { mutableStateOf(true) }
    var searching by rememberSaveable(current) { mutableStateOf(false) }
    val rows = app.viewedRows
    val matches = app.filteredRows
    var marking by rememberSaveable(current) { mutableStateOf(false) }
    if (marking) TimePicker(app) { marking = false }
    val markers = app.viewedMoments
    val criteria = app.filter.effective
    val marks = remember(matches, markers, criteria, app.frozenIds) {
        if (criteria.order !in setOf(RowOrder.NEWEST, RowOrder.OLDEST) || app.frozenIds != null) emptyMap()
        else momentPositions(matches, markers.filter { it.at >= criteria.since && (criteria.until == 0L || it.at < criteria.until) },
            criteria.order == RowOrder.OLDEST)
    }
    Column(Modifier.fillMaxSize()) {
        if (!history) {
            if (app.restoreFailed)
                HLine(Modifier.fillMaxWidth().background(Amber).gutter()) {
                    Label("日常防护未恢复", Modifier.weight(1f), color = Gold)
                    if (!app.debug) Link("重试", Gold) { change("guard") }
                    TinyButton(Glyph.X, "关闭提示", Gold, 40) { app.restoreFailed = false }
                }
            if (!app.debug && !app.reviewing) {
                AppBar("抓包") {
                    CaptureMenu(app, openMethod, openCertificate, false, analyze)
                }
                Idle(app, change, importSample, pickTarget, openMethod, openCertificate, analyze)
                return
            }
            HLine(
                Modifier.fillMaxWidth().padding(start = 20.dp, end = 6.dp).heightIn(min = 68.dp),
                0,
            ) {
                if (searching) {
                    Search(app.filter.query, "搜索域名、路径或状态码", Modifier.weight(1f)) {
                        app.filter = app.filter.copy(query = it, paused = false)
                    }
                    TinyButton(Glyph.X, "关闭搜索") {
                        app.filter = app.filter.copy(query = "")
                        searching = false
                    }
                } else {
                    Column(Modifier.weight(1f)) {
                        Label(
                            setup.displayName(),
                            size = 22,
                            bold = true,
                            lines = 1,
                        )
                        Label(
                            if (app.debug && setup.capabilities.controlsTraffic && app.httpsPolicy.bypass)
                                setup.backendLabel + "  ·  HTTPS 加密透传" else setup.title,
                            size = 13,
                            color = Muted,
                            lines = 1,
                        )
                    }
                    TinyButton(Glyph.Search, "搜索记录") { searching = true }
                    AnalysisLink { analyze(AnalysisTool.MENU) }
                }
                CaptureMenu(app, openMethod, openCertificate, true, analyze, showRate) { showRate = !showRate }
            }
            if (app.debug) {
                CaptureStatus(app, showRate && setup.capabilities.supportsRate) { change("off") }
                app.rootCoverage?.status?.takeIf { it.isNotBlank() }?.let { Note(it, true) }
            } else Stopped(app, current)
            RecordingBanner(app) { analyze(if (app.debug) AnalysisTool.OPTIONS else AnalysisTool.RECORDINGS) }
            if (app.debug) NetworkBanner(app) { analyze(AnalysisTool.EXTENSIONS) }
            val active = app.sessionRules.count { it.optBoolean("Enabled") }
            if (active > 0)
                HLine(Modifier.fillMaxWidth().background(Wash).gutter()) {
                    IconLine(Glyph.Ban, Active, 16)
                    Label("本次拦截  $active 条", Modifier.weight(1f), color = Active)
                    Link("管理", Active) { app.panel = Panel.INTERCEPT }
                }
        }
        if (!history && app.debug) CaptureActions(app) { marking = true }
        else if (markers.isNotEmpty()) HLine(Modifier.fillMaxWidth().gutter()) {
            Label("${markers.size} 个时间标记", Modifier.weight(1f), color = Muted, size = 13)
            Link("按标记筛选", Active) { marking = true }
        }
        Tabs(
            listOf("全部  ${rows.size}", "HTTP", "连接", "异常"),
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
        if ((if (searching) app.filter.copy(query = "") else app.filter) != RecordFilter())
            HLine(Modifier.fillMaxWidth().background(Base).gutter()) {
                val scope = app.filter.label
                Label(
                    if (app.filter.text != null || scope.length > 20) scope else "$scope  ·  ${matches.size} 条记录",
                    Modifier.weight(1f),
                    color = Active,
                    lines = 1,
                )
                if (app.filter.text != null || scope.length > 20)
                    Label("${matches.size} 条", color = Active)
                if (app.filter.effective.text != null) Link("重新搜索") { analyze(AnalysisTool.SEARCH) }
                TinyButton(if (app.filter.paused) Glyph.EyeOff else Glyph.Eye,
                    if (app.filter.paused) "恢复筛选" else "暂停筛选", box = 40, size = 19) {
                    app.filter = app.filter.copy(paused = !app.filter.paused)
                }
                Link("重置") { app.filter = RecordFilter() }
            }
        PassiveStatus(app, rows) { analyze(AnalysisTool.CHECKS) }
        if (!history && app.dropped > 0) Note("内存容量有限，已移出 ${app.dropped} 条记录", true)
        if (!history && !setup.capabilities.controlsTraffic && app.skippedEvents > 0)
            Note("已跳过 ${app.skippedEvents} 个范围外、无法识别或无法配对的事件。")
        val multi = (!history && setup.target.isEmpty()) || remember(rows) {
            val first = rows.firstOrNull { it.str("Parent").isEmpty() }?.str("App")
            rows.any { it.str("Parent").isEmpty() && it.str("App") != first }
        }
        val listState = key(current) { rememberLazyListState() }
        // Preserve position on ordinary refresh, but reveal the buffered rows
        // when the user explicitly resumes the list.
        var wasFrozen by remember(current) { mutableStateOf(false) }
        LaunchedEffect(app.frozenIds, current) {
            if (wasFrozen && app.frozenIds == null && !history) listState.scrollToItem(0)
            wasFrozen = app.frozenIds != null
        }
        LazyColumn(Modifier.fillMaxSize(), state = listState) {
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
                            if (waiting && !setup.capabilities.controlsTraffic)
                                if (setup.managed)
                                    "已启动 eCapture 旁路抓包。请在目标应用中发起新的 HTTPS 请求。\n仅显示可还原的请求，只读模式不触发断点。"
                                else
                                    "已连接本机 eCapture。请在目标应用中发起新的 HTTPS 请求。\n仅显示可还原且符合应用范围的请求。"
                            else if (waiting) "在 ${app.setup.displayName()} 中发起请求即可。\n切换应用后，抓包会在后台继续。"
                            else "试试更改筛选条件",
                        ) {
                            if (waiting && app.setup.target.isNotEmpty()) {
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
            itemsIndexed(matches, key = { _, row -> row.str("ID") }, contentType = { _, _ -> "traffic" }) { i, row ->
                marks[i]?.forEach { MomentLine(it) { marking = true } }
                TrafficRow(app, row, multi, criteria.text?.hits?.get(row.str("ID")))
            }
            marks[matches.size]?.forEach { m -> item(key = m.id) { MomentLine(m) { marking = true } } }
        }
    }
}

@Composable
private fun CaptureMenu(
    app: CapApp,
    openMethod: () -> Unit,
    openCertificate: () -> Unit,
    showOptions: Boolean,
    analyze: (AnalysisTool) -> Unit,
    showRate: Boolean = true,
    toggleRate: () -> Unit = {},
) {
    var open by remember { mutableStateOf(false) }
    Box {
        TinyButton(Glyph.EllipsisVertical, "更多操作") { open = true }
        DropdownMenu(open, { open = false }) {
            if (!showOptions && (app.replayDrafts.isNotEmpty() || app.rows.any { it.str("Parent").isNotEmpty() }))
                DropdownMenuItem(
                    text = { Label("重放草稿") },
                    leadingIcon = { IconLine(Glyph.Pencil) },
                    onClick = {
                        open = false
                        analyze(AnalysisTool.DRAFTS)
                    },
                )
            if (!showOptions)
                DropdownMenuItem(
                    text = { Label("编解码") },
                    leadingIcon = { IconLine(Glyph.Code) },
                    onClick = {
                        open = false
                        analyze(AnalysisTool.DECODER)
                    },
                )
            DropdownMenuItem(
                text = { Label("快速改包") },
                leadingIcon = { IconLine(Glyph.Pencil) },
                onClick = {
                    open = false
                    analyze(AnalysisTool.REWRITE)
                },
            )
            DropdownMenuItem(
                text = { Label("扩展中心") },
                leadingIcon = { IconLine(Glyph.Package) },
                onClick = {
                    open = false
                    analyze(AnalysisTool.EXTENSIONS)
                },
            )
            DropdownMenuItem(text = { Label("抓包选项") }, leadingIcon = { IconLine(Glyph.Settings) }, onClick = {
                open = false
                analyze(AnalysisTool.OPTIONS)
            })
            if (showOptions) {
                DropdownMenuItem(
                    text = { Label("抓包方式") },
                    leadingIcon = { IconLine(Glyph.Activity) },
                    onClick = {
                        open = false
                        openMethod()
                    },
                )
                DropdownMenuItem(
                    text = { Label("抓包诊断") },
                    leadingIcon = { IconLine(Glyph.Activity) },
                    onClick = { open = false; analyze(AnalysisTool.DIAGNOSIS) },
                )
                if (app.currentSetup.capabilities.controlsTraffic) DropdownMenuItem(
                    text = { Label("HTTPS 抓包") },
                    leadingIcon = { IconLine(Glyph.LockKeyhole) },
                    onClick = {
                        open = false
                        openCertificate()
                    },
                )
            }
            if (app.debug && app.captureSetup.capabilities.supportsRate)
                DropdownMenuItem(
                    text = { Label(if (showRate) "收起速率图" else "显示速率图") },
                    leadingIcon = { IconLine(Glyph.Activity) },
                    onClick = {
                        open = false
                        toggleRate()
                    },
                )
            if (app.debug && app.captureSetup.capabilities.controlsTraffic)
                DropdownMenuItem(
                    text = { Label("本次拦截") },
                    leadingIcon = { IconLine(Glyph.Ban) },
                    onClick = {
                        open = false
                        app.panel = Panel.INTERCEPT
                    },
                )
            DropdownMenuItem(
                text = {
                    Label(
                        when {
                            app.guarding -> "日常防护 · 运行中"
                            app.resumeGuard -> "日常防护 · 已暂停"
                            else -> "日常防护"
                        }
                    )
                },
                leadingIcon = { IconLine(Glyph.ShieldCheck) },
                onClick = {
                    open = false
                    app.panel = Panel.GUARD
                },
            )
        }
    }
}

@Composable
private fun Stopped(app: CapApp, id: String) {
    var saving by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    val saved = app.saved.any { it.session == id }
    val dirty = id in app.dirtySessions
    if (confirm)
        Confirm("保存本次会话", "单独保存当前内存中的记录，不包含另存的大正文。原始请求和响应将保存在应用私有目录，可能含敏感信息。", "保存到本机", { confirm = false }) {
            saving = true
            app.work {
                try {
                    app.save(id)
                } finally {
                    saving = false
                }
            }
        }
    HLine(Modifier.fillMaxWidth().gutter().heightIn(min = 102.dp), 8) {
        Column(Modifier.weight(1f)) {
            HLine(space = 7) {
                Box(Modifier.size(9.dp).background(Dim, CircleShape))
                Label("已停止", size = 16, bold = true)
            }
            Gap(5)
            val status =
                when {
                    saving -> "保存中"
                    !saved && app.recordingStatus?.id == id -> "持续抓包"
                    !saved -> "仅在内存"
                    dirty -> "有未保存更改"
                    else -> "已保存"
                }
            Label(elapsed(app.started, app.stopped) + " · " + status, size = 12, color = Muted)
        }
        if (!saved || dirty)
            Act(
                if (saved) "更新" else "保存",
                Modifier.width(64.dp),
                Style.Alt,
                !saving,
                height = 42,
                size = 14,
            ) {
                confirm = true
            }
        Act(
            "新抓包",
            Modifier.width(90.dp),
            enabled = !app.busy && !saving,
            icon = Glyph.Plus,
            height = 42,
            size = 14,
            click = { app.session = "" },
        )
    }
}

@Composable
private fun Idle(
    app: CapApp,
    change: (String) -> Unit,
    importSample: () -> Unit,
    pickTarget: () -> Unit,
    openMethod: () -> Unit,
    openCertificate: () -> Unit,
    analyze: (AnalysisTool) -> Unit,
) {
    val setup = app.setup
    Scroll {
        Gap(10)
        Section("目标应用")
        HLine(
            Modifier.fillMaxWidth()
                .clickable(enabled = !app.busy, onClick = pickTarget)
                .gutter()
                .heightIn(min = 76.dp),
            14,
        ) {
            if (setup.capabilities.controlsTraffic || setup.managed) AppIdentity(setup.target)
            else AppIdentity(setup.target, scope = "按 eCapture 上报范围")
            IconLine(Glyph.ChevronRight, Faint, 18)
        }
        DividerLine()
        InfoRow("抓包方式", setup.backendLabel, click = openMethod)
        if (setup.capabilities.controlsTraffic) {
            InfoRow(
                "HTTPS",
                when {
                    app.httpsPolicy.bypass -> "全部透传"
                    setup.https -> "证书就绪 · 尝试解析"
                    app.certificate == null -> "检测中…"
                    else -> "加密透传"
                },
                color = if (setup.https && !app.httpsPolicy.bypass) Green else Ink,
                click = openCertificate,
            )
            val count = app.rules.count { it.isBreakpoint() && it.optBoolean("Enabled") }
            if (count > 0) InfoRow("已启用断点", "$count 条")
        } else if (setup.managed) {
            val pkg = app.collector
            InfoRow(
                "eCapture",
                when {
                    pkg.installing -> "安装并校验中…"
                    pkg.installed -> "${pkg.version} · 已安装"
                    else -> "去安装"
                },
                color = if (pkg.installed) Green else Active,
                click = openMethod,
            )
            Note("需要 Root 和兼容内核。免证书抓取受支持的 HTTPS 内容，不占用系统 VPN。只读模式，断点和拦截不生效。")
        } else {
            InfoRow("eCapture 订阅", "127.0.0.1:${setup.observerPort}", true, click = openMethod)
            Note("免证书只读观察。按上报的进程名筛选，断点和拦截不生效。停止时只断开订阅。")
            Act("切换为自动启停", Modifier.gutter().fillMaxWidth(), Style.Text, enabled = !app.busy) {
                app.configure(setup.copy(autoObserver = true))
            }
            if (setup.observerPort !in 1..65535) Note("请在抓包方式中填写有效端口。", true)
        }
        InfoRow("抓包选项", app.optionsLabel, color = if (app.recordingOptions != null) Gold else Muted,
            icon = Glyph.Settings) { analyze(AnalysisTool.OPTIONS) }
        NetworkBanner(app) { analyze(AnalysisTool.EXTENSIONS) }
        val checks = app.plugins.enabled.count { "passive" in it.pkg.kinds }
        InfoRow("被动检查", if (checks > 0) "已启用 $checks 个插件" else "选择插件",
            color = if (checks > 0) Active else Muted, icon = Glyph.ShieldCheck) { analyze(AnalysisTool.CHECKS) }
        if (app.enabledExtensionCount > 0)
            InfoRow("已启用扩展", "${app.enabledExtensionCount} 项", color = Active) { analyze(AnalysisTool.EXTENSIONS) }
        Gap(20)
        Act(
            if (app.busy) "正在启动" else "开始抓包",
            Modifier.fillMaxWidth().gutter(),
            enabled = app.canStartCapture,
            icon = Glyph.Activity,
        ) {
            change("debug")
        }
        Gap(10)
        Note(if (app.recordingOptions != null) "本次将加密保存到「会话历史 → 持续抓包」。"
            else "记录暂存在内存中，停止后可继续分析或保存。")
        Gap(24)
        DividerLine(false)
        Gap(8)
        InfoRow("导入明文记录", "HTTP / HAR 1.2", icon = Glyph.Import, color = Muted, click = importSample)
    }
}

private data class Rate(val up: Float = 0f, val down: Float = 0f)

@Composable
private fun CaptureStatus(app: CapApp, showRate: Boolean, stop: () -> Unit) {
    var rates by remember(app.started) { mutableStateOf(emptyList<Rate>()) }
    LaunchedEffect(app.started, showRate) {
        if (!showRate) return@LaunchedEffect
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
    Gap(4)
    HLine(Modifier.fillMaxWidth().gutter(), 10) {
        Box(Modifier.size(10.dp).background(Accent, CircleShape))
        Label("抓包中", size = 16, bold = true)
        Label(elapsed(app.started, rememberNow()), Modifier.weight(1f), 19, mono = true, lines = 1)
        HLine(
            Modifier.clip(Soft)
                .background(Ink)
                .clickable(enabled = !app.busy, onClick = stop)
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            Box(Modifier.size(10.dp).background(White, RoundedCornerShape(2.dp)))
            Label("停止", size = 14, color = White, bold = true)
        }
    }
    if (!showRate) return
    HLine(Modifier.gutter().padding(vertical = 4.dp), 14) {
        Canvas(Modifier.weight(1f).height(48.dp)) {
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
    val secondary =
        when {
            blocked -> appName(x.str("App").ifEmpty { "归属未知" })
            http -> x.title()
            else -> x.endpoint()
        }
    HLine(
        Modifier.fillMaxWidth()
            .heightIn(min = 60.dp)
            .gutter()
            .padding(vertical = 7.dp),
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
                remember(x.optLong("At")) { stamp(x.optLong("At")) },
                size = 12,
                color = Muted,
                mono = true,
                weight = FontWeight.Normal,
            )
        }
        Column(Modifier.weight(1f)) {
            Label(x.str("Path").ifBlank { x.title() }, size = 14, mono = true, lines = 1)
            Gap(4)
            Label(
                x.protocolHint().let { if (it.isEmpty()) secondary else "$it  ·  $secondary" } +
                    if (multi && !blocked) "  ·  " + appName(x.str("App").ifBlank { "归属未知" })
                    else "",
                size = 13,
                color = Muted,
                lines = 1,
            )
        }
        Column(horizontalAlignment = Alignment.End) {
            HLine(space = 4) {
                if (app.replayDrafts.values.any { it.id == x.str("ID") }) Label("草稿", size = 12, color = Blue)
                if (x.has("ScriptRuns")) Label(if (state.startsWith("本地应答")) "本地" else "扩展", size = 12, color = Blue)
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
                    x.optInt("MessageCount") > 0 -> "${x.optInt("MessageCount")} 条消息"
                    x.str("GRPCStatus").isNotEmpty() -> "gRPC " + x.str("GRPCStatus")
                    x.optBoolean("Partial") -> "不完整"
                    x.optBoolean("ReadOnly") && code == 0 -> "只读"
                    !x.hasTiming() -> "无计时"
                    !http -> bytes(x.optLong("Size"))
                    else -> "${x.optLong("Duration")} ms"
                },
                size = 12,
                color = Muted,
                mono = true,
            )
        }
    }
}
