package dev.axiomcap

import android.os.SystemClock
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.basic.FloatingActionButton
import io.github.suqi8.coui.kmp.theme.LocalContentColor
import java.util.Locale
import kotlin.math.*
import kotlinx.coroutines.*

@Composable
fun appName(id: String): String {
    if (id.isEmpty()) return uiText(R.string.all_apps)
    if (id == "归属未知") return uiText(R.string.unknown_app)
    if (id.startsWith("UID ")) return id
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
    val names = packages.take(3).map { appName(it) }.joinToString(uiText(R.string.list_separator))
    return names + if (packages.size > 3) uiText(R.string.and_others) else ""
}

@Composable
private fun Setup.targetDetail(): String {
    if (!apps.ready) return uiText(R.string.previous_app_selection_is_invalid)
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
    val ip = str("IP").ifEmpty { uiText(R.string.unknown_address) }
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
    val i = rules.indexOfFirst { it.str("ID") == id }.takeIf { it >= 0 }
        ?: scripts.indexOfFirst { it.id == id }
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
            if (!nav.hasCapture) {
                if (app.debug) {
                    Empty(Glyph.Activity, uiText(R.string.a_capture_is_running), uiText(R.string.return_to_the_active_session_to)) {
                        Link(uiText(R.string.back_to_capture), Active) { nav.switchSession(app.session, WorkspaceTab.CAPTURE) }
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
        val bottom = LocalWorkspaceBottom.current
        val clearance = bottom + 88.dp
        if (maxWidth >= 620.dp && maxHeight < 560.dp) {
            Row(Modifier.fillMaxSize()) {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = bottom + 12.dp)) {
                    TargetCard(nav, compact = true)
                    StartNotices(nav)
                }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = clearance)) {
                    CaptureSettings(nav, compact = true)
                }
            }
        } else {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = clearance)) {
                if (!compact) Gap(6)
                TargetCard(nav, compact)
                Gap(if (compact) 6 else 10)
                CaptureSettings(nav, compact)
                Gap(if (compact) 6 else 10)
                StartNotices(nav)
            }
        }
        StartButton(nav, Modifier.align(Alignment.BottomEnd).padding(end = 20.dp, bottom = bottom + 12.dp), start)
    }
}

@Composable
private fun TargetCard(nav: WorkspaceNavigator, compact: Boolean) {
    val app = nav.app
    val setup = app.setup
    val target = setup.displayName()
    val allApps = setup.apps.all && (setup.capabilities.controlsTraffic || setup.managed)
    HomeTitle(uiText(R.string.target_apps), compact)
    GroupCard {
        HLine(
            Modifier.fillMaxWidth().clickable(!app.busy) { nav.push(WorkspacePage.TARGET) }
                .heightIn(min = if (compact) 72.dp else 90.dp).padding(if (compact) 12.dp else 16.dp),
            if (compact) 9 else 13,
        ) {
            AppIcon(setup.target, if (compact) 40 else 52)
            Column(Modifier.weight(1f)) {
                Label(target, size = if (compact) 17 else 19, bold = true, lines = 1)
                Gap(if (compact) 3 else 5)
                Label(if (compact && allApps) uiText(R.string.excludes_axiomcap) else setup.targetDetail(),
                    size = 13, color = Muted, lines = 2)
            }
            HLine(space = 3) {
                Label(uiText(R.string.change), Modifier.widthIn(max = 72.dp), color = Active, weight = FontWeight.Medium, lines = 1)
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
    HomeTitle(uiText(R.string.capture_settings), compact)
    GroupCard {
        Setting(uiText(R.string.capture_method), Glyph.Network, setup.backendLabel, hint(when (backend) {
            Backend.VPN -> uiText(R.string.no_root_needed)
            Backend.ROOT_PROXY -> uiText(R.string.requires_root)
            Backend.ECAPTURE -> uiText(R.string.read_only_capture)
        }), tall = !compact, onClick = ::method)
        DividerLine()
        if (backend == Backend.ROOT_PROXY && setup.apps.ready) {
            val check = app.rootCheck
            Setting(
                uiText(R.string.root_forwarding_check), Glyph.MonitorCheck, check?.summary ?: uiText(R.string.checking),
                when {
                    check == null || check.checking -> uiText(R.string.checking_in_background_you_can_start)
                    check.coverage == null -> check.issue
                    !check.coverage.complete -> check.coverage.status
                    !check.networkNote.isNullOrEmpty() -> check.networkNote
                    else -> uiText(R.string.tcp_and_udp_available_over_ipv4)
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
                    app.httpsPolicy.bypass -> uiText(R.string.pass_through_all)
                    https -> uiText(R.string.certificate_ready)
                    app.certificate == null -> uiText(R.string.checking)
                    else -> uiText(R.string.encrypted_passthrough)
                },
                hint(if (https) uiText(R.string.only_for_apps_that_trust_the) else uiText(R.string.encrypted_connection_details_only)),
                valueColor = if (https) Green else Muted, tall = !compact,
            ) { nav.push(WorkspacePage.CERTIFICATE) }
            DividerLine()
            UnpinSetting(nav, tall = !compact)
        } else {
            val collector = app.collector
            Setting(
                "eCapture", Glyph.MonitorCheck,
                when {
                    !setup.managed -> if (invalid) uiText(R.string.check_port) else "127.0.0.1:${setup.observerPort}"
                    collector.installing -> uiText(R.string.installing_and_verifying)
                    collector.installed -> uiText(R.string.traffic_installed, collector.version)
                    else -> uiText(R.string.install)
                },
                hint(if (setup.managed) uiText(R.string.automatic) else uiText(R.string.manual)),
                valueColor = if (invalid) Active else Muted, tall = !compact, onClick = ::method,
            )
        }
        DividerLine()
        Setting(
            Feature.OPTIONS.title, Feature.OPTIONS.icon, app.optionsLabel(),
            hint(uiText(R.string.packets_storage_floating_controls_and_display)), tall = !compact,
        ) { nav.push(WorkspacePage.OPTIONS) }
    }
}

@Composable
private fun StartNotices(nav: WorkspaceNavigator) {
    val app = nav.app
    val setup = app.setup
    val invalid = !app.busy && !app.canStartCapture
    if (!setup.apps.ready) {
        Notice(uiText(R.string.select_a_valid_set_of_apps), Tone.GOLD) { nav.push(WorkspacePage.TARGET) }
    } else if (!setup.capabilities.controlsTraffic) {
        val hint = when {
            invalid && setup.managed -> uiText(R.string.automatic_mode_requires_root_and_a)
            invalid -> uiText(R.string.enter_a_valid_subscription_port_under)
            setup.managed && setup.apps.extended -> uiText(R.string.ecapture_collects_all_traffic_and_filters)
            setup.managed -> uiText(R.string.passive_capture_is_read_only_breakpoints)
            else -> uiText(R.string.manual_mode_is_read_only_stopping)
        }
        Notice(hint, Tone.GOLD, Glyph.TriangleAlert) { nav.push(WorkspacePage.METHOD) }
    } else CaptureEffects(nav)
}

@Composable
private fun StartButton(nav: WorkspaceNavigator, modifier: Modifier, start: () -> Unit) {
    val app = nav.app
    val setup = app.setup
    val invalid = !app.busy && !app.canStartCapture
    val label = when {
        app.busy -> uiText(R.string.switching)
        !setup.apps.ready -> uiText(R.string.select_target_apps)
        invalid -> uiText(R.string.check_capture_method)
        else -> uiText(R.string.start_capture)
    }
    FloatingActionButton(
        modifier = modifier.size(60.dp).semantics {
            text = AnnotatedString(label)
            if (app.busy) disabled()
        },
        enabled = !app.busy,
        onClick = {
            when {
                !setup.apps.ready -> nav.push(WorkspacePage.TARGET)
                invalid -> nav.push(WorkspacePage.METHOD)
                else -> start()
            }
        },
    ) {
        if (app.busy) IconLine(Glyph.Clock, LocalContentColor.current, 24)
        else IconLine(if (invalid) Glyph.Settings2 else Glyph.Play, LocalContentColor.current, 26)
    }
}

@Composable
private fun HomeTitle(title: String, compact: Boolean) {
    Label(title, Modifier.gutter().padding(top = if (compact) 6.dp else 10.dp, bottom = if (compact) 6.dp else 8.dp),
        if (compact) 14 else 16, bold = true)
}

@Composable
private fun CaptureEffects(nav: WorkspaceNavigator) {
    val app = nav.app
    val apps = app.setup.apps
    fun applies(id: String) = apps.appliesTo(id)
    val breaks = app.rules.count { it.optBoolean("Enabled") && applies(it.str("App")) }
    val scripts = app.enabledScripts.count { applies(it.appId) }
    val plugins = app.plugins.enabled.filter { !it.pkg.shapesNetwork && it.pkg.usesRecords && applies(it.scope.str("app")) }
    val effects = buildList {
        if (breaks > 0) add(uiText(R.string.traffic_breakpoint_rules, breaks))
        if (scripts > 0) add(uiText(R.string.traffic_rewrite_rules, scripts))
        addAll(plugins.take(3).map { it.pkg.displayName })
        if (plugins.size > 3) add(uiText(R.string.more_plugins, plugins.size - 3))
    }
    if (effects.isNotEmpty()) Notice(effects.joinToString(uiText(R.string.list_separator)) + uiText(R.string.enabled_in_scope), Tone.GOLD) {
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
    HLine(Modifier.fillMaxWidth(), 6) {
        AppIcon(setup.target, 30)
        HLine(Modifier.weight(1f), 5) {
            Label(setup.displayName(), Modifier.weight(1f, false), 17, bold = true, lines = 1)
            IconLine(Glyph.Info, Muted, 16)
        }
        if (app.capturePaused) IconLine(Glyph.Pause, Active, 14)
        else if (live) Box(Modifier.size(14.dp).background(Wash, CircleShape), contentAlignment = Alignment.Center) {
            Box(Modifier.size(7.dp).background(Accent, CircleShape))
        }
        Label(if (live) app.captureStatus else uiText(R.string.stopped), Modifier.widthIn(max = 90.dp),
            size = 13, color = Body, lines = 2)
        Label(elapsed(app.started, if (live) rememberNow() else app.stopped), size = 13, mono = true, lines = 1)
    }
}

@Composable
private fun CaptureMonitor(nav: WorkspaceNavigator) {
    val app = nav.app
    val setup = app.captureSetup
    val live = app.debug
    Column(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = uiText(R.string.view_capture)) {
            nav.push(WorkspacePage.SESSION)
        }.gutter().padding(top = 10.dp, bottom = 14.dp),
    ) {
        MonitorTitle(app)
        if (live && app.showRate && setup.capabilities.supportsRate) {
            Gap(14)
            RateChart(app)
        } else {
            if (!live) {
                Gap(12)
                DividerLine(false)
            }
            Gap(if (live) 10 else 12)
            HLine {
                Label(uiText(R.string.capture_method_count, setup.backendLabel, app.captureCount()), Modifier.weight(1f), 13, Muted, lines = 2)
                Label(if (live && !setup.capabilities.controlsTraffic) uiText(R.string.read_only_mode) else app.sessionStatus(app.session),
                    Modifier.widthIn(max = 128.dp), size = 13, weight = FontWeight.Medium, lines = 2)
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
        status?.closing == true -> uiText(R.string.saving)
        status != null && status.warning.isNotBlank() -> uiText(R.string.partially_saved)
        status != null -> uiText(R.string.saved)
        rows.any { it.str("Session") == id && it.optBoolean("RepeaterTemporary") } -> uiText(R.string.in_memory)
        else -> uiText(R.string.not_saved)
    }
}

@Composable
internal fun CaptureSessionSheet(app: CapApp, close: () -> Unit) {
    val setup = app.captureSetup
    var showApps by rememberSaveable { mutableStateOf(false) }
    Sheet(uiText(R.string.current_capture), close) {
        GroupCard {
            HLine(Modifier.fillMaxWidth().tap(if (setup.apps.extended) ({ showApps = true }) else null)
                .gutter().padding(vertical = 12.dp), 12) {
                AppIdentity(setup.target, setup.displayName(), setup.targetDetail())
                Tag(if (app.debug) app.captureStatus else app.sessionStatus(app.session), if (app.debug) Tone.ORANGE else Tone.NEUTRAL)
                if (setup.apps.extended) IconLine(Glyph.ChevronRight, Muted, 17)
            }
            DividerLine()
            InfoRow(uiText(R.string.capture_method), setup.backendLabel)
            DividerLine()
            InfoRow("HTTPS", when {
                !setup.capabilities.controlsTraffic -> uiText(R.string.passive_ebpf)
                !setup.https || app.httpsPolicy.bypass -> uiText(R.string.encrypted_passthrough)
                else -> uiText(R.string.inspect_if_possible)
            })
            DividerLine()
            InfoRow(uiText(R.string.duration), elapsed(app.started, if (app.debug) rememberNow() else app.stopped), mono = true)
            DividerLine()
            InfoRow(uiText(R.string.total_records), uiText(R.string.count_records, app.captureCount()))
            app.storedStatus(app.session)?.let { status ->
                DividerLine()
                InfoRow(uiText(R.string.written_so_far), status.label)
                if (status.warning.isNotBlank()) Note(status.warning, true)
            }
        }
    }
    if (showApps) SessionAppsSheet(app, setup.apps, live = false) { showApps = false }
}

@Composable
internal fun SessionAppsSheet(app: CapApp, apps: CaptureApps, live: Boolean, close: () -> Unit) {
    val launch = live && apps.mode == AppMode.INCLUDE
    Sheet(if (launch) uiText(R.string.open_target_app) else apps.summary, close, scrollable = false) {
        if (apps.mode == AppMode.EXCLUDE) Note(uiText(R.string.excluded_apps_hint))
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
