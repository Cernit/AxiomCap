package dev.axiomcap

import android.os.SystemClock
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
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
import kotlinx.coroutines.flow.conflate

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
internal fun Traffic(nav: WorkspaceNavigator, change: (String) -> Unit) {
    val app = nav.app
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = maxHeight < 500.dp
        val inlineStatus = compact && nav.hasCapture && maxWidth >= 600.dp
        Column(Modifier.fillMaxSize()) {
            BrandBar(nav.hasCapture, { nav.push(WorkspacePage.OPTIONS) }, { nav.push(WorkspacePage.MORE) }) {
                if (inlineStatus) Box(Modifier.weight(1.6f).clickable { nav.push(WorkspacePage.SESSION) }.gutter()) {
                    MonitorTitle(app)
                }
            }
            if (app.restoreFailed) HLine(Modifier.fillMaxWidth().background(Amber).gutter()) {
                Label("日常防护未恢复", Modifier.weight(1f), color = Gold)
                if (!app.debug) Link("重试", Gold) { change("guard") }
                TinyButton(Glyph.X, "关闭提示", Gold, 40) { app.restoreFailed = false }
            }
            if (!nav.hasCapture) {
                Idle(nav) { change("debug") }
                return@Column
            }
            if (!compact) CaptureMonitor(nav)
            Box(Modifier.weight(1f)) { RecordList(nav) }
            if (app.debug) CaptureActions(app, { nav.push(WorkspacePage.MARKS) }) { change("off") }
            else Dock {
                DockAction("导出", Glyph.Share, Modifier.weight(.73f)) { nav.push(WorkspacePage.EXPORT) }
                val status = app.storedStatus(app.session)
                DockAction("全部记录", Glyph.Database, Modifier.weight(1f),
                    enabled = status != null && !status.closing && status.count > 0) {
                    nav.recording = app.session
                    nav.push(WorkspacePage.RECORDING)
                }
                Act("新抓包", Modifier.weight(1.2f), enabled = !app.busy, icon = Glyph.Plus, height = 42,
                    size = 14, click = app::newCapture)
            }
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
                "Root 转发检测", Glyph.MonitorCheck, check?.summary ?: "立即检测",
                when {
                    check == null -> "需 Root 授权，不接管流量"
                    check.checking -> "正在检查 TCP 和 UDP"
                    check.coverage == null -> check.issue
                    !check.coverage.complete -> check.coverage.status
                    !check.network?.note.isNullOrEmpty() -> check.network.note
                    else -> "IPv4、IPv6 均可转发 TCP 和 UDP"
                },
                valueColor = when {
                    check == null -> Active
                    check.checking -> Muted
                    check.coverage?.complete == true -> Green
                    else -> Gold
                },
                onClick = if (app.busy || check?.checking == true) null else ({
                    if (check == null) app.checkRoot("debug") else method()
                }),
            )
            DividerLine()
        }
        if (backend.controlsTraffic) {
            Setting(
                "HTTPS 解析", Glyph.LockKeyhole,
                when {
                    app.httpsPolicy.bypass -> "全部透传"
                    https -> "证书就绪"
                    app.certificate == null -> "检测中…"
                    else -> "加密透传"
                },
                hint(if (https) "仅适用于信任证书的应用" else "仅记录加密连接信息"),
                valueColor = if (https) Green else Muted, tall = !compact,
            ) { nav.push(WorkspacePage.CERTIFICATE) }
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
            "抓包选项", Glyph.Settings2, app.optionsLabel,
            hint("自动保存到本机"), tall = !compact,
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
            IconLine(Glyph.ChevronDown, Body, 15)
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

private fun CapApp.captureCount() = maxOf(viewedRows.size, storedStatus(session)?.count ?: 0)

internal fun CapApp.sessionStatus(id: String): String {
    val status = storedStatus(id)
    return when {
        debug && session == id -> captureStatus
        status?.closing == true -> "正在写入"
        status != null && status.warning.isNotBlank() -> "保存不完整"
        status != null -> "已保存"
        else -> "未写入"
    }
}

@Composable
internal fun CaptureSessionSheet(nav: WorkspaceNavigator) {
    val app = nav.app
    val setup = app.captureSetup
    var showApps by remember { mutableStateOf(false) }
    Sheet("本次抓包", nav::back, footer = {
        Box(Modifier.gutter().padding(vertical = 12.dp)) {
            Act(if (app.debug) "停止并新建抓包" else "新抓包", Modifier.fillMaxWidth(), Style.Alt,
                enabled = !app.busy, icon = Glyph.Plus) { nav.launch(Feature.NEW) }
        }
    }) {
        HLine(Modifier.fillMaxWidth().tap(if (setup.apps.extended) ({ showApps = true }) else null)
            .gutter().padding(vertical = 12.dp), 12) {
            AppIdentity(setup.target, setup.displayName(), setup.targetDetail())
            Tag(if (app.debug) app.captureStatus else app.sessionStatus(app.session), if (app.debug) Tone.ORANGE else Tone.NEUTRAL)
            if (setup.apps.extended) IconLine(Glyph.ChevronRight, Muted, 17)
        }
        InfoRow("抓包方式", setup.backendLabel)
        InfoRow("HTTPS", when {
            !setup.capabilities.controlsTraffic -> "eBPF 旁路"
            !setup.https || app.httpsPolicy.bypass -> "加密透传"
            else -> "尝试解析"
        })
        InfoRow("记录", "${app.captureCount()} 条 · " + elapsed(app.started, if (app.debug) rememberNow() else app.stopped))
        if (app.debug && setup.target.isNotBlank()) Setting("打开目标", Glyph.Smartphone, setup.displayName()) {
            nav.back()
            app.launchTarget(setup.target)
        }
        if (app.debug && setup.apps.mode == AppMode.INCLUDE && setup.apps.extended)
            Setting("打开目标", Glyph.Smartphone, "选择应用") { showApps = true }
        Setting("抓包选项", Glyph.Settings2) { nav.push(WorkspacePage.OPTIONS) }
        app.storedStatus(app.session)?.let { status ->
            InfoRow("本次已写入", status.label)
        }
        Setting("时间标记", Glyph.Flag, "${app.viewedMoments.size} 个") { nav.push(WorkspacePage.MARKS) }
        Setting("抓包诊断", Glyph.Stethoscope) { nav.push(WorkspacePage.DIAGNOSIS) }
        Setting("导出当前列表", Glyph.Share, "${app.filteredRows.size} 条记录") { nav.push(WorkspacePage.EXPORT) }
        Setting("导入记录", Glyph.FileInput, "HAR / JSON") { nav.launch(Feature.IMPORT) }
    }
    if (showApps) SessionAppsSheet(app, setup.apps, app.debug) { showApps = false }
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

@Composable
internal fun RecordList(nav: WorkspaceNavigator) {
    val app = nav.app
    val current = app.viewedSession
    val history = nav.history
    val rows = app.viewedRows
    val source = app.visibleSource
    val matches = app.filteredRows
    val markers = app.viewedMoments
    val criteria = app.filter.effective
    val marks = remember(matches, markers, criteria, app.frozenIds) {
        if (criteria.order !in setOf(RowOrder.NEWEST, RowOrder.OLDEST) || app.frozenIds != null && !history) emptyMap()
        else momentPositions(matches, markers.filter { it.at >= criteria.since && (criteria.until == 0L || it.at < criteria.until) },
            criteria.order == RowOrder.OLDEST)
    }
    val list = key(current) { rememberLazyListState() }
    val query = criteria.query.trim()
    val indexed = sessionTags(app, source, criteria.usesTags)
    val tagging = criteria.usesTags && app.plugins.tagIndex.enabled && source.any { it !in indexed }
    val failedTags = if (indexed.isEmpty()) 0 else source.count { indexed[it]?.failed == true }
    var searching by remember(current, query) { mutableStateOf(query.isNotEmpty()) }
    // Search only the visible session, off the UI thread. Conflate revisions so that a busy
    // capture cannot keep cancelling an expensive scan of the bodies.
    LaunchedEffect(current, query) {
        if (query.isEmpty() || current.isEmpty()) {
            if (app.inlineSearch?.first == current) app.inlineSearch = null
            searching = false
            return@LaunchedEffect
        }
        delay(240)
        snapshotFlow { app.viewedRows }.conflate().collect { observed ->
            try {
                val results = withContext(Dispatchers.Default) { TextQuery(query).search(current) }
                if (app.viewedSession == current && app.filter.effective.query.trim() == query) {
                    val retained = app.viewedRows.mapTo(mutableSetOf()) { it.str("ID") }
                    if (observed != app.viewedRows) {
                        val before = observed.associateBy { it.str("ID") }
                        app.viewedRows.filter { it.str("Comment") != before[it.str("ID")]?.str("Comment") }
                            .forEach { retained.remove(it.str("ID")) }
                    }
                    app.inlineSearch = current to results.retained(retained)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                app.message = e.message ?: "正文搜索失败"
            } finally {
                searching = false
            }
        }
    }
    var wasFrozen by remember(current) { mutableStateOf(false) }
    LaunchedEffect(app.frozenIds, current) {
        if (wasFrozen && app.frozenIds == null && !history) list.scrollToItem(0)
        wasFrozen = app.frozenIds != null
    }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxSize()) {
        if (!history && app.debug) {
            NetworkBanner(app) { nav.launch(Feature.WEAK) }
            if (app.frozenIds != null) HLine(
                Modifier.fillMaxWidth().background(Base).clickable { app.freezeList() }.gutter().heightIn(min = 40.dp)
            ) {
                IconLine(Glyph.Pause, Body, 15)
                Label(if (app.capturePaused) "列表已暂停" else "列表已暂停，抓包仍在继续", Modifier.weight(1f), 13, Body)
                Label("恢复 +${rows.size - source.size}", size = 13, color = Active, bold = true)
            }
        }
        val search: @Composable () -> Unit = {
            HLine(Modifier.fillMaxWidth().padding(start = 18.dp, end = 10.dp), 5) {
                Search(
                    app.filter.query, "搜索域名、路径、标签或正文", Modifier.weight(1f),
                    description = "搜索当前会话记录", leadingAction = { nav.push(WorkspacePage.SEARCH) },
                ) {
                    if (it.codePointCount(0, it.length) <= 256) {
                        app.filter = app.filter.copy(query = it, paused = false)
                        list.requestScrollToItem(0)
                    }
                }
                val active = app.filter.copy(query = "") != RecordFilter()
                HLine(Modifier.clip(Soft).background(if (active) Wash else Paper)
                    .clickable(role = Role.Button) { nav.push(WorkspacePage.FILTER) }
                    .semantics { contentDescription = "筛选记录" }.heightIn(min = 44.dp).padding(horizontal = 6.dp), 5) {
                    IconLine(Glyph.ListFilter, if (active) Active else Ink, 18)
                    Label("筛选", color = if (active) Active else Ink, weight = FontWeight.Medium)
                }
            }
        }
        val tabs: @Composable () -> Unit = {
            RecordTabs(source.size, remember(source) { source.count(Json::isFailure) }, app.category,
                select = {
                    app.category = it
                    scope.launch { list.scrollToItem(0) }
                },
                multi = { nav.push(WorkspacePage.SELECT) },
            )
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth / LocalDensity.current.fontScale >= 660.dp) {
                HLine(Modifier.fillMaxWidth(), 0) {
                    Box(Modifier.weight(1f)) { search() }
                    Box(Modifier.weight(1.16f)) { tabs() }
                }
            } else Column {
                search()
                tabs()
            }
        }
        if (app.filter.copy(query = "") != RecordFilter()) FilterSummary(nav, matches.size)
        if (tagging) LinearProgressIndicator(Modifier.fillMaxWidth())
        val multi = (!history && app.currentSetup.target.isEmpty()) || remember(rows) {
            val first = rows.firstOrNull { it.str("Parent").isEmpty() }?.str("App")
            rows.any { it.str("Parent").isEmpty() && it.str("App") != first }
        }
        val quick = app.inlineResults
        LazyColumn(Modifier.fillMaxSize(), state = list) {
            item(key = "notices") {
                ListNotices(nav, rows)
                val search = criteria.text
                val errors = maxOf(failedTags, search?.tagFailures ?: 0)
                if (errors > 0) {
                    if (search != null && search.query.negative && search.tagFailures > 0)
                        Note("排除搜索已跳过 ${search.tagFailures} 条标签读取失败的记录。", true)
                    else Note("$errors 条记录的插件标签读取失败，结果可能不完整。", true)
                }
            }
            if (matches.isEmpty() && !tagging) item {
                if (searching) LinearProgressIndicator(Modifier.fillMaxWidth()) else NoRecords(nav)
            }
            itemsIndexed(matches, key = { _, row -> row.str("ID") }, contentType = { _, _ -> "traffic" }) { i, row ->
                marks[i]?.forEach { MomentLine(it) { nav.push(WorkspacePage.MARKS) } }
                val id = row.str("ID")
                val hit = criteria.text?.hits?.get(id) ?: quick?.hits?.get(id)?.takeIf { it.field.isNotBlank() }
                TrafficRow(app, row, multi, hit)
            }
            marks[matches.size]?.forEach { m -> item(key = m.id) {
                MomentLine(m) { nav.push(WorkspacePage.MARKS) }
            } }
        }
    }
}

@Composable
private fun RecordTabs(count: Int, errors: Int, selected: Int, select: (Int) -> Unit, multi: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val small = maxWidth / androidx.compose.ui.platform.LocalDensity.current.fontScale < 365.dp
        val font = if (small) 13 else 14
        HorizontalDivider(Modifier.align(Alignment.BottomCenter), color = Hair)
        HLine(Modifier.fillMaxWidth().padding(horizontal = 10.dp).height(IntrinsicSize.Min), 0) {
            listOf("全部", "HTTP", "连接", "异常").forEachIndexed { i, label ->
                val on = i == selected
                val text = if (on) Ink else Muted
                Box(
                    Modifier.weight(if (i == 0 || i == 3) 1.3f else 1f).fillMaxHeight().heightIn(min = 47.dp)
                        .selectable(on, role = Role.Tab) { select(i) },
                    contentAlignment = Alignment.Center,
                ) {
                    HLine(space = 4) {
                        Label(label, size = font, color = text, bold = on)
                        if (i == 0) Label("$count", size = 12, color = text, bold = on)
                        if (i == 3 && errors > 0) Label(
                            "$errors", Modifier.background(Rose, RoundedCornerShape(5.dp)).padding(horizontal = 4.dp),
                            11, Danger, bold = true,
                        )
                    }
                    if (on) Box(Modifier.align(Alignment.BottomCenter).size(24.dp, 3.dp).background(Accent, CircleShape))
                }
            }
            VerticalDivider(Modifier.height(15.dp), color = Hair)
            HLine(Modifier.clickable(role = Role.Button, onClick = multi).heightIn(min = 44.dp)
                .padding(horizontal = if (small) 6.dp else 11.dp), 4) {
                IconLine(Glyph.SquareCheckBig, Body, 16)
                Label("多选", size = 13, color = Body, weight = FontWeight.Medium)
            }
        }
    }
}

@Composable
private fun FilterSummary(nav: WorkspaceNavigator, count: Int) {
    val app = nav.app
    HLine(Modifier.fillMaxWidth().background(Subtle).padding(start = 18.dp, end = 6.dp), 4) {
        Label(app.filter.label, Modifier.weight(1f), 13, Active, lines = 1)
        Label("$count 条", size = 13, color = Active)
        if (app.filter.effective.text != null) Link("重新搜索") { nav.push(WorkspacePage.SEARCH) }
        TinyButton(if (app.filter.paused) Glyph.EyeOff else Glyph.Eye,
            if (app.filter.paused) "恢复筛选" else "暂停筛选", box = 40, size = 18) {
            app.filter = app.filter.copy(paused = !app.filter.paused)
        }
        Link("重置", Active) { app.filter = RecordFilter() }
    }
}

@Composable
private fun ListNotices(nav: WorkspaceNavigator, rows: List<Json>) {
    val app = nav.app
    RecordingBanner(nav)
    if (!nav.history) {
        if (app.debug) app.rootCoverage?.status?.takeIf { it.isNotBlank() }?.let { Note(it, true) }
        val active = app.sessionRules.count { it.optBoolean("Enabled") }
        if (active > 0) HLine(Modifier.fillMaxWidth().background(Wash).gutter()) {
            IconLine(Glyph.Ban, Active, 16)
            Label("本次拦截  $active 条", Modifier.weight(1f), color = Active)
            Link("管理", Active) { nav.rules(RuleTab.INTERCEPT) }
        }
        if (!app.currentSetup.capabilities.controlsTraffic && app.skippedEvents > 0)
            Note("已跳过 ${app.skippedEvents} 个范围外、无法识别或无法配对的事件。")
    }
    if ((nav.history || !app.debug) && app.viewedMoments.isNotEmpty()) {
        HLine(Modifier.fillMaxWidth().gutter()) {
            Label("${app.viewedMoments.size} 个时间标记", Modifier.weight(1f), 13, Muted)
            Link("按标记筛选", Active) { nav.push(WorkspacePage.MARKS) }
        }
    }
    PassiveStatus(app, rows) { nav.analysis(AnalysisTab.CHECKS) }
}

@Composable
private fun NoRecords(nav: WorkspaceNavigator) {
    val app = nav.app
    val waiting = app.viewedRows.isEmpty() && !nav.history && app.debug && app.category == 0 && app.filter == RecordFilter()
    if (waiting && app.capturePaused) {
        Empty(Glyph.Pause, "暂无记录", "点下方「恢复抓包」后，新的请求才会出现在这里。")
        return
    }
    val setup = app.currentSetup
    var showApps by remember { mutableStateOf(false) }
    val cleared = app.filter.since > 0
    val tags = app.filter.effective.tags
    val unavailable = tags != null && app.plugins.tagIndex.actions.none { action ->
        tags.keys.isEmpty() || tags.keys.any { it.pluginId == action.plugin.pkg.id }
    }
    Empty(
        if (waiting) Glyph.Activity else Glyph.SearchX,
        when {
            waiting -> "正在等待第一条记录"
            cleared -> "当前时间范围内没有记录"
            else -> "没有匹配的记录"
        },
        when {
            waiting && setup.managed -> "已启动 eCapture 旁路抓包。请在目标应用中发起新的 HTTPS 请求。\n仅显示可还原的请求，只读模式不触发断点。"
            waiting && !setup.capabilities.controlsTraffic -> "已连接本机 eCapture。请在目标应用中发起新的 HTTPS 请求。\n仅显示可还原且符合应用范围的请求。"
            waiting && setup.apps.extended -> "请在抓包范围内的应用中发起请求。\n切换应用后，抓包会在后台继续。"
            waiting -> "在 ${setup.displayName()} 中发起请求即可。\n切换应用后，抓包会在后台继续。"
            unavailable -> "请启用提供所选标签的插件，或清除标签筛选。"
            cleared -> "之前的记录仍保留在本次会话中。"
            else -> "试试其他关键词或清除筛选。"
        },
    ) {
        if (waiting && setup.apps.mode == AppMode.INCLUDE) {
            Act(if (setup.apps.extended) "打开目标应用" else "打开 ${setup.displayName()}", Modifier.widthIn(min = 188.dp), Style.Alt) {
                if (setup.apps.extended) showApps = true else app.launchTarget(setup.target)
            }
        } else if (cleared) Link("恢复之前的记录") {
            app.filter = app.filter.copy(since = 0, until = 0)
        } else if (!waiting) Link("清除筛选") {
            app.category = 0
            app.filter = RecordFilter()
        }
    }
    if (showApps) SessionAppsSheet(app, setup.apps, app.debug) { showApps = false }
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
    val failure = x.isFailure()
    val compact = app.compactRows
    val secondary = when {
        blocked -> appName(x.str("App").ifEmpty { "归属未知" })
        http -> x.title()
        else -> x.endpoint()
    }
    val annotations = buildList {
        if (app.replayDrafts.values.any { it.id == x.str("ID") }) add("草稿")
        if (x.has("ScriptRuns")) add(if (state.startsWith("本地应答")) "本地" else "扩展")
        if (x.modified()) add("已修改")
        if (x.str("Parent").isNotEmpty()) add("重放")
        x.protocolHint().takeIf { it.isNotBlank() }?.let(::add)
    }
    val meta = (annotations + secondary).joinToString(" · ") +
        if (multi && !blocked) " · " + appName(x.str("App").ifBlank { "归属未知" }) else ""
    HLine(
        Modifier.fillMaxWidth().heightIn(min = if (compact) 49.dp else 61.dp)
            .gutter().padding(vertical = if (compact) 4.dp else 9.dp),
        8,
    ) {
        Column(Modifier.widthIn(min = 51.dp, max = 74.dp)) {
            Label(
                x.str("Method").ifEmpty { x.str("Protocol").substringBefore("/") },
                size = 13, mono = true, color = x.methodColor(), lines = 1, bold = true,
            )
            if (!compact) Gap(4)
            Label(
                remember(x.optLong("At")) { stamp(x.optLong("At")) },
                size = 11, color = Muted, mono = true, weight = FontWeight.Normal, lines = 1,
            )
        }
        Column(Modifier.weight(1f)) {
            Endpoint(x.str("Path").ifBlank { x.title() })
            if (!compact) Gap(4)
            Label(meta, size = 12, color = Muted, lines = 1)
        }
        Column(Modifier.widthIn(max = 106.dp), horizontalAlignment = Alignment.End) {
            when {
                blocked -> Tag(state, Tone.RED)
                x.ticket() -> Tag(state, Tone.ORANGE)
                state.contains("失败") || state.contains("终止") || state.contains("中断") ||
                    state.contains("取消") -> Label(state, size = 13, color = Danger, lines = 1)
                tls -> HLine(space = 3) {
                    IconLine(Glyph.LockKeyhole, Muted, 13)
                    Label("加密", size = 13, color = Muted)
                }
                code > 0 -> StatusCode(code)
                else -> Label(state, size = 13, color = Muted, lines = 1)
            }
            if (!compact) Gap(3)
            Label(
                when {
                    blocked -> (if (deliveredCode > 0) "本地 $deliveredCode · " else "") +
                        if (x.str("Source") == JSON_SOURCE) "原会话规则" else "规则 " + app.ruleNo(x.str("RuleID"))
                    x.optInt("MessageCount") > 0 -> "${x.optInt("MessageCount")} 条消息"
                    x.str("GRPCStatus").isNotEmpty() -> "gRPC " + x.str("GRPCStatus")
                    x.optBoolean("Partial") -> "不完整"
                    x.optBoolean("ReadOnly") && code == 0 -> "只读"
                    !x.hasTiming() -> "无计时"
                    !http -> bytes(x.optLong("Size"))
                    else -> "${x.optLong("Duration")} ms"
                },
                size = 12, color = if (failure) Danger else Muted, mono = true, align = TextAlign.End,
                weight = if (failure) FontWeight.SemiBold else FontWeight.Normal,
            )
        }
    }
}
