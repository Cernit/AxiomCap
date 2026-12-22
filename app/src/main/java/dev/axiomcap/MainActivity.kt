package dev.axiomcap

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import androidx.activity.compose.*
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.*
import kotlinx.coroutines.*

class MainActivity : ComponentActivity() {
    private val app
        get() = application as CapApp

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) jump(intent)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    app.refresh()
                    delay(if (app.running) 450 else 900)
                }
            }
        }
        setContent {
            WorkspaceTheme(app.appearance) { dark ->
                SideEffect {
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = !dark
                        isAppearanceLightNavigationBars = !dark
                    }
                }
                Workspace(app)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        lifecycleScope.launch {
            app.refreshCertificate()
            if (app.unpin.config.enabled) {
                val targetPkgs = app.unpin.config.effectiveApps(app.methodSetup.apps).packages
                app.unpin.probeStatus(targetPkgs)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        jump(intent)
    }

    private fun jump(intent: Intent) {
        TileLaunch.consume(intent)?.let { requested ->
            if (app.busy || app.debug != (requested == "off")) return
            app.selected = ""
            app.filterSession = ""
            app.tab = WorkspaceTab.CAPTURE
            app.quickAction = requested
            app.openQueue++
            return
        }
        if (intent.getBooleanExtra("askStop", false) && app.debug) {
            app.confirmStop = true
            return
        }
        val guard = intent.getBooleanExtra("guard", false) && app.guarding
        val pending = intent.getBooleanExtra("pending", false)
        if (!guard && !pending && !(app.debug && intent.getBooleanExtra("capture", false))) return
        app.selected = ""
        app.filterSession = ""
        when {
            guard || pending -> {
                app.tab = WorkspaceTab.RULES
                app.ruleTab = if (guard) RuleTab.GUARD else RuleTab.BREAKPOINTS
                app.guardTab = 0
            }
            intent.getBooleanExtra("checks", false) -> {
                app.tab = WorkspaceTab.ANALYSIS
                app.analysisSource = ""
                app.analysisTab = AnalysisTab.CHECKS
            }
            else -> app.tab = WorkspaceTab.CAPTURE
        }
        app.openQueue++
    }
}

@Composable
fun Workspace(app: CapApp) {
    val nav = rememberWorkspaceNavigator(app)
    var next by rememberSaveable { mutableStateOf("") }
    var ask by remember { mutableStateOf("") }
    var rule by remember { mutableStateOf<Json?>(null) }
    var handledQueue by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(app.openQueue) {
        if (app.openQueue > 0 && handledQueue != app.openQueue) {
            handledQueue = app.openQueue
            nav.reset()
            ask = ""
            rule = null
            app.verifying = null
        }
    }
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(app.message) {
        if (app.message.isNotEmpty()) {
            snack.currentSnackbarData?.dismiss()
            val target = app.messageRule
            val message = app.message
            app.messageRule = null
            try {
                if (
                    snack.showSnackbar(
                        message,
                        if (target != null) "查看" else null,
                        duration = SnackbarDuration.Short,
                    ) == SnackbarResult.ActionPerformed
                )
                    rule = app.allRules.find { it.str("ID") == target }
            } finally {
                // Do not show an already-consumed toast over a new activity.
                if (app.message == message) app.message = ""
            }
        }
    }
    val vpn =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (it.resultCode == ComponentActivity.RESULT_OK) app.start(next)
            else app.message = "未获得 VPN 授权，未启动"
        }
    fun prepare() {
        if (!app.targetBackend(next).requiresVpn) {
            app.start(next)
            return
        }
        val intent = VpnService.prepare(app)
        if (intent == null) app.start(next) else vpn.launch(intent)
    }
    val notify =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { prepare() }
    fun authorize() {
        if (
            Build.VERSION.SDK_INT >= 33 &&
                app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
        )
            notify.launch(Manifest.permission.POST_NOTIFICATIONS)
        else prepare()
    }
    fun startAuthorizedMode() {
        when {
            app.targetBackend(next) == Backend.ROOT_PROXY -> {
                val check = app.rootCheckFor(next)
                // A manual check is already visible on the idle screen. Show
                // gaps explicitly on every start, including the quick tile.
                val fresh = check?.fresh(app) == true
                val inspectHttps = app.setup.https && !app.httpsPolicy.bypass
                if (fresh && check?.coverage?.complete == true && check.network?.note.isNullOrEmpty() &&
                    (next == "guard" || inspectHttps)
                ) {
                    authorize()
                } else {
                    ask = "root"
                    if (!fresh) app.checkRoot(next)
                }
            }
            next == "debug" && app.setup.managed && app.setup.apps.extended -> ask = "observer"
            else -> authorize()
        }
    }
    fun change(mode: String) {
        if (app.busy) return
        next = mode
        when {
            mode == "off" && app.debug ->
                if (Bridge.invoke("health").optInt("Pending") == 0) app.stopCapture()
                else {
                    app.confirmStop = true
                    app.work { app.refresh() }
                }
            mode == "off" -> ask = "disable"
            mode == "debug" && !app.setup.apps.ready -> nav.push(WorkspacePage.TARGET)
            mode == "debug" && app.guarding -> ask = "switch"
            app.running -> return
            mode == "guard" && !app.targetBackend(mode).controlsTraffic ->
                app.message = "开启防护前，请先选择本地 VPN 或 Root 透明代理"
            app.hasVpn && app.targetBackend(mode).requiresVpn -> ask = "vpn"
            else -> startAuthorizedMode()
        }
    }
    LaunchedEffect(app.quickAction) {
        val action = app.quickAction.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        app.quickAction = ""
        when {
            action == "off" && app.debug -> change("off")
            action != "debug" || app.debug -> Unit
            !app.setup.apps.ready -> nav.push(WorkspacePage.TARGET)
            !app.canStartCapture -> nav.push(WorkspacePage.METHOD)
            app.reviewing -> ask = "restart"
            else -> change("debug")
        }
    }
    fun add(draft: Json) {
        rule = draft
    }
    val primary = rule == null && app.verifying == null && !nav.active
    BackHandler(enabled = primary && app.tab != WorkspaceTab.CAPTURE) { nav.navigate(WorkspaceTab.CAPTURE) }
    Box(Modifier.fillMaxSize().background(Paper).windowInsetsPadding(WindowInsets.safeDrawing)) {
        val editing = rule != null || app.verifying != null
        Box(if (editing) Modifier.clearAndSetSemantics {} else Modifier) {
            WorkspacePages(nav, ::change, ::add)
        }
        when {
            rule != null -> key(rule) { RuleEditor(app, rule!!, ::add) { rule = null } }
            app.verifying != null -> RuleDetail(app, ::add) { app.verifying = null }
            !nav.extensions.active -> WorkspaceSheets(nav)
        }
        val bottomInset = when {
            !primary -> 80
            app.tab == WorkspaceTab.CAPTURE -> if (app.pending.isEmpty()) 134 else 178
            app.pending.isNotEmpty() -> 118
            else -> 74
        }
        SnackbarHost(
            snack,
            Modifier.align(Alignment.BottomCenter).padding(bottom = bottomInset.dp),
        ) {
            Snackbar(
                it,
                containerColor = Ink,
                contentColor = Paper,
                actionColor = Paper,
                shape = Soft,
            )
        }
    }
    if (ask == "restart")
        Confirm("开始新抓包？", "已写入的记录可从「历史」继续查看。", "开始抓包", { ask = "" }) {
            change("debug")
        }
    if (ask == "vpn")
        Confirm("检测到其他 VPN", "继续授权可能替换现有 VPN，改变网络出口。取消可保留原连接。", "继续授权", { ask = "" }) {
            authorize()
        }
    if (ask == "root")
        RootStartSheet(app, next, { ask = "" }, ::authorize)
    if (ask == "observer")
        Confirm(
            "确认 eCapture 采集范围",
            "本次${app.setup.scope}。eCapture 探针会采集全局流量，AxiomCap 按进程名筛选后才记录，跳过未知来源。仅在获准全局采集的设备上继续。如需在采集前限定应用，请使用本地 VPN 或 Root 透明代理。",
            "开始抓包", { ask = "" },
        ) { authorize() }
    if (ask == "switch")
        Confirm(
            "抓包期间暂停日常防护",
            "${if (app.guardBackend == "tproxy") "Root 透明代理" else "本地 VPN"}将切换到抓包，当前连接会断开。全部日常防护将暂停，停止抓包后自动恢复。",
            "暂停防护并抓包",
            { ask = "" },
        ) {
            if (app.guarding) {
                next = "debug"
                startAuthorizedMode()
            }
        }
    if (ask == "disable")
        Confirm("关闭日常防护", "当前连接将断开，防护规则将停止执行。", "关闭防护", { ask = "" }) {
            if (app.guarding) app.stop()
        }
    if (app.confirmStop && app.debug)
        Confirm(
            "停止抓包",
            if (app.pending.isEmpty()) "当前连接将断开，等待中的断点将终止。"
            else "当前连接将断开，仍在等待的 ${app.pending.size} 个断点将终止。",
            "停止抓包",
            { app.confirmStop = false },
        ) {
            app.stopCapture()
        }
}
