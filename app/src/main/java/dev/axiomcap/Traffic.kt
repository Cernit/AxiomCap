package dev.axiomcap

import android.os.SystemClock
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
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

internal val CapApp.canStartCapture get() = !busy && setup.apps.ready && when {
    setup.managed -> collector.installed
    setup.capabilities.controlsTraffic -> true
    else -> setup.observerPort in 1..65535
}

@Composable fun Setup.displayName() = if (apps.extended) apps.summary else appName(target)

@Composable
internal fun memberNames(packages: Set<String>): String {
    val names = packages.take(3).map { appName(it) }.joinToString("、")
    return names + if (packages.size > 3) " 等" else ""
}

@Composable
private fun Setup.targetDetail(): String {
    if (!apps.ready) return "上次的应用范围无效"
    return if (apps.extended) memberNames(apps.packages) else scope
}

fun elapsed(start: Long, now: Long = System.currentTimeMillis()): String {
    val sec = ((now - start) / 1000).coerceAtLeast(0)
    return "%02d:%02d:%02d".format(Locale.ROOT, sec / 3600, sec / 60 % 60, sec % 60)
}

@Composable
fun Json.methodColor() =
    when (str("Method")) {
        "" -> Muted
        "GET",
        "HEAD",
        "OPTIONS" -> Green
        else -> Blue
    }

fun Json.endpoint(): String {
    val ip = str("IP").ifEmpty { "地址未知" }
    val port = optInt("Port")
    if (port <= 0) return ip
    return if (':' in ip) "[$ip]:$port" else "$ip:$port"
}

fun Json.modified() = str("RequestAction") == "修改放行" || str("ResponseAction") == "修改放行"

fun Json.http() = if (has("IsHTTP")) getBoolean("IsHTTP")
    else str("Method").isNotBlank() || str("Source") == "离线明文"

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
internal fun Traffic(nav: WorkspaceNavigator, change: (String) -> Unit) {
    val app = nav.app
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = maxHeight < 500.dp
        val inlineStatus = compact && nav.hasCapture && maxWidth >= 600.dp
        Column(Modifier.fillMaxSize()) {
            SessionBar(nav) {
                if (inlineStatus) Box(Modifier.weight(1.6f).clickable { nav.push(WorkspacePage.SESSION) }.gutter()) {
                    MonitorTitle(app)
                }
                if (nav.hasCapture) TinyButton(Glyph.Settings2, Feature.OPTIONS.title) { nav.push(WorkspacePage.OPTIONS) }
                MoreButton { nav.push(WorkspacePage.MORE) }
            }
            if (app.book.continuing.isNotEmpty()) HLine(Modifier.fillMaxWidth().background(Wash).gutter()) {
                val previous = app.book.current.setup
                val different = previous != null && (app.setup.apps != previous.apps || app.setup.backend != previous.backend)
                Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                    Label("核对本轮应用和抓包方式", size = 13, color = Active)
                    if (different && previous != null) {
                        Label("上轮 · ${previous.displayName()} · ${previous.backendLabel}", size = 12, color = Body)
                    }
                }
                if (different && previous != null && previous.apps.ready && !app.busy) {
                    Link("沿用上轮", Active) {
                        app.configure(app.setup.copy(apps = previous.apps, backend = previous.backend))
                    }
                }
                Link("取消", Active) { app.book.cancelContinuation() }
            }
            if (app.restoreFailed) HLine(Modifier.fillMaxWidth().background(Amber).gutter()) {
                Label("日常防护未恢复", Modifier.weight(1f), color = Gold)
                if (!app.debug) Link("重试", Gold) { change("guard") }
                TinyButton(Glyph.X, "关闭提示", Gold, 40) { app.restoreFailed = false }
            }
            if (!nav.hasCapture) {
                if (app.debug) {
                    Empty(Glyph.Activity, "已有会话正在抓包", "可以返回该会话查看实时记录。") {
                        Link("返回抓包", Active) { nav.switchSession(app.session, WorkspaceTab.CAPTURE) }
                    }
                } else Idle(nav) { change("debug") }
                return@Column
            }
            if (!compact) CaptureMonitor(nav)
            Box(Modifier.weight(1f)) { RecordList(nav) }
            if (app.debug) CaptureActions(app, { nav.push(WorkspacePage.MARKS) }) { change("off") }
            else StoppedActions(nav)
        }
    }
}

@Composable
private fun ColumnScope.Idle(nav: WorkspaceNavigator, start: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
        val compact = maxHeight < 560.dp || maxWidth / LocalDensity.current.fontScale < 320.dp
        if (maxWidth >= 620.dp && maxHeight < 560.dp) {
            // Keep the target and start action together on short landscape displays.
            Row(Modifier.fillMaxSize()) {
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                        TargetCard(nav, compact = true)
                        StartNotices(nav)
                    }
                    StartButton(nav, compact = true, showHint = false, start)
                }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                    CaptureSettings(nav, compact = true)
                }
            }
        } else {
            val showHint = maxHeight >= 380.dp
            Column(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())) {
                    if (!compact) Gap(12)
                    TargetCard(nav, compact)
                    Gap(if (compact) 6 else 14)
                    CaptureSettings(nav, compact)
                    StartNotices(nav)
                    Gap(12)
                }
                StartButton(nav, compact, showHint, start)
            }
        }
    }
}

@Composable
private fun TargetCard(nav: WorkspaceNavigator, compact: Boolean) {
    val app = nav.app
    val setup = app.setup
    val target = setup.displayName()
    val allApps = setup.apps.all && (setup.capabilities.controlsTraffic || setup.managed)
    HomeTitle("目标应用", compact)
    GroupCard {
        HLine(
            Modifier.fillMaxWidth().clickable(!app.busy) { nav.push(WorkspacePage.TARGET) }
                .heightIn(min = if (compact) 72.dp else 90.dp).padding(if (compact) 12.dp else 16.dp),
            if (compact) 9 else 13,
        ) {
            AppIcon(setup.target, if (compact) 40 else 52)
            Column(Modifier.weight(1f)) {
                Label(target, size = if (compact) 17 else 19, bold = true, lines = 1)
                Gap(3)
                Label(if (compact && allApps) "不含 AxiomCap" else setup.targetDetail(),
                    size = 13, color = Muted, lines = 2)
            }
            HLine(space = 3) {
                Label("更换", color = Active, weight = FontWeight.Medium)
                IconLine(Glyph.ChevronRight, Active, 17)
            }
        }
    }
}

@Composable
private fun CaptureSettings(nav: WorkspaceNavigator, compact: Boolean) {
    val app = nav.app
    val setup = app.setup
    val backend = setup.capabilities
    val invalid = !app.busy && setup.apps.ready && !app.canStartCapture
    val https = setup.https && !app.httpsPolicy.bypass
    fun method() = nav.push(WorkspacePage.METHOD)
    fun hint(text: String) = if (compact) "" else text
    HomeTitle("抓包设置", compact)
    GroupCard {
        Setting("抓包方式", Glyph.Network, setup.backendLabel, hint(when (backend) {
            Backend.VPN -> "无需 Root"
            Backend.ROOT_PROXY -> "需要 Root"
            Backend.ECAPTURE -> "只读抓包"
        }), tall = !compact, onClick = ::method)
        DividerLine()
        if (backend == Backend.ROOT_PROXY && setup.apps.ready) {
            val check = app.rootCheckFor("debug")
            Setting(
                "Root 转发检测", Glyph.MonitorCheck, check?.summary ?: "检测中…",
                when {
                    check == null || check.checking -> "后台检测中，可直接抓包"
                    check.coverage == null -> check.issue
                    !check.coverage.complete -> check.coverage.status
                    !check.network?.note.isNullOrEmpty() -> check.network.note
                    else -> "IPv4、IPv6 均可转发 TCP 和 UDP"
                },
                valueColor = when {
                    check == null || check.checking -> Muted
                    check.coverage?.complete == true -> Green
                    else -> Gold
                },
                onClick = if (app.busy) null else ::method,
            )
            DividerLine()
        }
        if (backend.controlsTraffic) {
            Setting(
                Feature.HTTPS.title, Feature.HTTPS.icon,
                when {
                    app.httpsPolicy.bypass -> "全部透传"
                    https -> "证书就绪"
                    app.certificate == null -> "检测中…"
                    else -> "加密透传"
                },
                hint(if (https) "仅适用于信任证书的应用" else "仅记录加密连接信息"),
                valueColor = if (https) Green else Muted, tall = !compact,
            ) { nav.push(WorkspacePage.CERTIFICATE) }
            DividerLine()
            UnpinSetting(nav, tall = !compact)
        } else {
            val collector = app.collector
            Setting(
                "eCapture", Glyph.MonitorCheck,
                when {
                    !setup.managed -> if (invalid) "检查端口" else "127.0.0.1:${setup.observerPort}"
                    collector.installing -> "安装并校验中…"
                    collector.installed -> "${collector.version} · 已安装"
                    else -> "去安装"
                },
                hint(if (setup.managed) "自动启停" else "手动订阅"),
                valueColor = if (invalid) Active else Muted, tall = !compact, onClick = ::method,
            )
        }
        DividerLine()
        Setting(
            Feature.OPTIONS.title, Feature.OPTIONS.icon, app.optionsLabel,
            hint("原始包、存储、悬浮控制与显示"), tall = !compact,
        ) { nav.push(WorkspacePage.OPTIONS) }
    }
}

@Composable
private fun StartNotices(nav: WorkspaceNavigator) {
    val app = nav.app
    val setup = app.setup
    val invalid = !app.busy && !app.canStartCapture
    if (!setup.apps.ready) {
        Notice("请选择有效的应用范围后再开始抓包。", Tone.GOLD) { nav.push(WorkspacePage.TARGET) }
    } else if (!setup.capabilities.controlsTraffic) {
        val hint = when {
            invalid && setup.managed -> "自动启停需要 Root 和兼容内核，请先安装 eCapture。"
            invalid -> "请在抓包方式中填写有效的订阅端口。"
            setup.managed && setup.apps.extended -> "eCapture 会采集全局流量，再按进程名筛选。无法确认来源的消息会跳过。"
            setup.managed -> "旁路抓包只读，断点、拦截和改写不生效。"
            else -> "手动订阅只读，停止抓包仅断开订阅，采集器需单独停止。"
        }
        Notice(hint, Tone.GOLD, Glyph.TriangleAlert) { nav.push(WorkspacePage.METHOD) }
    } else CaptureEffects(nav)
    if (app.guarding) Notice("日常防护正在运行，抓包时将暂时停用。", Tone.GOLD)
}

@Composable
private fun StartButton(nav: WorkspaceNavigator, compact: Boolean, showHint: Boolean, start: () -> Unit) {
    val app = nav.app
    val setup = app.setup
    val invalid = !app.busy && !app.canStartCapture
    val next = if (setup.target.isBlank()) "切到要测试的应用" else "去「${setup.displayName()}」"
    if (showHint && setup.apps.ready) Label(
        if (compact) "开始后，切到目标应用发起请求。" else "开始后，${next}操作，再回来查看请求。",
        Modifier.fillMaxWidth().gutter().padding(vertical = 6.dp), 13, Muted, align = TextAlign.Center, lines = 2,
    )
    Act(
        when {
            app.busy -> "正在切换…"
            !setup.apps.ready -> "选择目标应用"
            invalid -> "检查抓包方式"
            else -> "开始抓包"
        },
        Modifier.fillMaxWidth().gutter().padding(top = 6.dp, bottom = if (compact) 9.dp else 15.dp),
        enabled = !app.busy, icon = if (invalid) Glyph.Settings2 else Glyph.Play, height = 52, size = 16,
    ) {
        when {
            !setup.apps.ready -> nav.push(WorkspacePage.TARGET)
            invalid -> nav.push(WorkspacePage.METHOD)
            else -> start()
        }
    }
}

@Composable
private fun HomeTitle(title: String, compact: Boolean) {
    Label(title, Modifier.gutter().padding(top = if (compact) 6.dp else 14.dp, bottom = if (compact) 6.dp else 10.dp),
        if (compact) 14 else 16, bold = true)
}

@Composable
private fun CaptureEffects(nav: WorkspaceNavigator) {
    val app = nav.app
    val apps = app.setup.apps
    fun applies(id: String) = apps.appliesTo(id)
    val breaks = app.rules.count { it.isBreakpoint() && it.optBoolean("Enabled") && applies(it.str("App")) }
    val scripts = app.enabledScripts.count { applies(it.appId) }
    val plugins = app.plugins.enabled.filter { !it.pkg.shapesNetwork && it.pkg.usesRecords && applies(it.scope.str("app")) }
    val effects = buildList {
        if (breaks > 0) add("$breaks 条断点规则")
        if (scripts > 0) add("$scripts 条改写规则")
        addAll(plugins.take(3).map { it.pkg.name })
        if (plugins.size > 3) add("另有 ${plugins.size - 3} 个插件")
    }
    if (effects.isNotEmpty()) Notice(effects.joinToString("、") + "已启用，将按各自范围匹配。", Tone.GOLD) {
        when {
            breaks > 0 -> nav.rules(RuleTab.BREAKPOINTS)
            scripts > 0 -> nav.rules(RuleTab.REWRITES)
            else -> nav.tools(ToolsTab.INSTALLED)
        }
    }
    NetworkBanner(app) { nav.launch(Feature.WEAK) }
}

@Composable
private fun MonitorTitle(app: CapApp) {
    val setup = app.captureSetup
    val live = app.debug
    HLine(Modifier.fillMaxWidth(), 8) {
        AppIcon(setup.target, 30)
        HLine(Modifier.weight(1f), 6) {
            Label(setup.displayName(), Modifier.weight(1f, false), 17, bold = true, lines = 1)
            IconLine(Glyph.Info, Muted, 16)
        }
        if (app.capturePaused) IconLine(Glyph.Pause, Active, 14)
        else if (live) Box(Modifier.size(14.dp).background(Wash, CircleShape), contentAlignment = Alignment.Center) {
            Box(Modifier.size(7.dp).background(Accent, CircleShape))
        }
        Label(if (live) app.captureStatus else "已停止", size = 13, color = Body)
        Label(elapsed(app.started, if (live) rememberNow() else app.stopped), size = 13, mono = true)
    }
}

@Composable
private fun CaptureMonitor(nav: WorkspaceNavigator) {
    val app = nav.app
    val setup = app.captureSetup
    val live = app.debug
    Column(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "查看本次抓包") {
            nav.push(WorkspacePage.SESSION)
        }.gutter().padding(top = 12.dp, bottom = 20.dp),
    ) {
        MonitorTitle(app)
        if (live && app.showRate && setup.capabilities.supportsRate) {
            Gap(14)
            RateChart(app)
        } else {
            if (!live) {
                Gap(16)
                DividerLine(false)
            }
            Gap(if (live) 10 else 14)
            HLine {
                Label("${setup.backendLabel} · ${app.captureCount()} 条记录", Modifier.weight(1f), 13, Muted)
                Label(if (live && !setup.capabilities.controlsTraffic) "只读模式" else app.sessionStatus(app.session),
                    size = 13, weight = FontWeight.Medium)
            }
        }
    }
}

private fun CapApp.captureCount(): Int {
    val loaded = if (viewedSession == session) viewedRows.size else rows.count { it.str("Session") == session }
    return maxOf(loaded + dropped, storedStatus(session)?.count ?: 0)
}

internal fun CapApp.sessionStatus(id: String): String {
    val status = storedStatus(id)
    return when {
        debug && session == id -> captureStatus
        status?.closing == true -> "正在写入"
        status != null && status.warning.isNotBlank() -> "保存不完整"
        status != null -> "已保存"
        rows.any { it.str("Session") == id && it.optBoolean("RepeaterTemporary") } -> "仅内存"
        else -> "未写入"
    }
}

@Composable
internal fun CaptureSessionSheet(app: CapApp, close: () -> Unit) {
    val setup = app.captureSetup
    var showApps by rememberSaveable { mutableStateOf(false) }
    Sheet("本次抓包", close) {
        HLine(Modifier.fillMaxWidth().tap(if (setup.apps.extended) ({ showApps = true }) else null)
            .gutter().padding(vertical = 12.dp), 12) {
            AppIdentity(setup.target, setup.displayName(), setup.targetDetail())
            Tag(if (app.debug) app.captureStatus else app.sessionStatus(app.session), if (app.debug) Tone.ORANGE else Tone.NEUTRAL)
            if (setup.apps.extended) IconLine(Glyph.ChevronRight, Muted, 17)
        }
        DividerLine()
        InfoRow("抓包方式", setup.backendLabel)
        InfoRow("HTTPS", when {
            !setup.capabilities.controlsTraffic -> "eBPF 旁路"
            !setup.https || app.httpsPolicy.bypass -> "加密透传"
            else -> "尝试解析"
        })
        InfoRow("抓包时长", elapsed(app.started, if (app.debug) rememberNow() else app.stopped), mono = true)
        InfoRow("记录总数", "${app.captureCount()} 条")
        app.storedStatus(app.session)?.let { status ->
            InfoRow("本次已写入", status.label)
            if (status.warning.isNotBlank()) Note(status.warning, true)
        }
    }
    if (showApps) SessionAppsSheet(app, setup.apps, live = false) { showApps = false }
}

@Composable
internal fun SessionAppsSheet(app: CapApp, apps: CaptureApps, live: Boolean, close: () -> Unit) {
    val launch = live && apps.mode == AppMode.INCLUDE
    Sheet(if (launch) "打开目标应用" else apps.summary, close, scrollable = false) {
        if (apps.mode == AppMode.EXCLUDE) Note("以下应用不在本次抓包范围内。")
        LazyColumn(Modifier.weight(1f, fill = false)) {
            items(apps.packages.toList(), key = { it }) { id ->
                HLine(Modifier.fillMaxWidth().then(if (launch) Modifier.clickable {
                    close()
                    app.launchTarget(id)
                } else Modifier).gutter().padding(vertical = 12.dp), 12) {
                    AppIdentity(id)
                    if (launch) IconLine(Glyph.ChevronRight, Muted, 18)
                }
                DividerLine()
            }
        }
    }
}

private data class Rate(val up: Float = 0f, val down: Float = 0f)

@Composable
private fun RateChart(app: CapApp) {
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
    HLine(Modifier.fillMaxWidth(), 15) {
        val colors = LocalPalette.current
        Canvas(Modifier.weight(1f).height(48.dp)) {
            val mid = size.height * .43f
            drawLine(
                colors.dim,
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
                drawRect(colors.body, Offset(x, mid - up - 1.dp.toPx()), Size(step * .56f, up))
                drawRect(colors.accent, Offset(x, mid + 1.dp.toPx()), Size(step * .56f, down))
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
                        size = 13, mono = true,
                    )
                    Label("KB/s", size = 12, color = Muted)
                }
            }
        }
    }
}
