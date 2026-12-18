package dev.axiomcap

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.*
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.*
import kotlinx.coroutines.*

class MainActivity : ComponentActivity() {
    private val app
        get() = application as CapApp

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(0, 0),
            navigationBarStyle = SystemBarStyle.light(0, 0),
        )
        if (savedInstanceState == null) jump(intent)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    app.refresh()
                    delay(if (app.running) 450 else 900)
                }
            }
        }
        setContent { MaterialTheme(colorScheme = dev.axiomcap.theme) { Workspace(app) } }
    }

    override fun onResume() {
        super.onResume()
        lifecycleScope.launch { app.refreshCertificate() }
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
            app.tab = 0
            app.panel = null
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
        app.panel = if (guard) Panel.GUARD else null
        app.tab = if (pending) 1 else 0
        app.breakTab = 0
        app.openChecks = app.debug && !pending && intent.getBooleanExtra("checks", false)
        app.openQueue++
    }
}

private enum class MethodView { PICKER, GUIDE }

@Composable
fun Workspace(app: CapApp) {
    var captureMethod by rememberSaveable { mutableStateOf<MethodView?>(null) }
    var pickTarget by rememberSaveable { mutableStateOf(false) }
    var certificate by rememberSaveable { mutableStateOf(false) }
    var next by rememberSaveable { mutableStateOf("") }
    var ask by remember { mutableStateOf("") }
    var rule by remember { mutableStateOf<Json?>(null) }
    var filtering by remember { mutableStateOf(false) }
    var analysis by rememberSaveable(app.viewedSession, app.openQueue) { mutableStateOf<AnalysisTool?>(null) }
    var importing by rememberSaveable { mutableStateOf(false) }
    val pages = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    var handledQueue by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(app.openQueue) {
        if (app.openQueue > 0 && handledQueue != app.openQueue) {
            handledQueue = app.openQueue
            pickTarget = false
            certificate = false
            filtering = false
            captureMethod = null
            ask = ""
            rule = null
            importing = false
            app.verifying = null
            if (app.openChecks) {
                analysis = AnalysisTool.CHECKS
                app.openChecks = false
            }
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
            mode == "debug" && app.guarding -> ask = "switch"
            app.running -> return
            mode == "guard" && !app.targetBackend(mode).controlsTraffic ->
                app.message = "开启防护前，请先选择本地 VPN 或 Root 透明代理"
            app.hasVpn && app.targetBackend(mode).requiresVpn -> ask = "vpn"
            else -> authorize()
        }
    }
    LaunchedEffect(app.quickAction) {
        val action = app.quickAction.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        app.quickAction = ""
        when {
            action == "off" && app.debug -> change("off")
            action != "debug" || app.debug -> Unit
            !app.canStartCapture -> captureMethod = MethodView.PICKER
            app.reviewing -> ask = "restart"
            else -> change("debug")
        }
    }
    fun openMethod() {
        captureMethod = MethodView.PICKER
    }
    fun add(draft: Json) {
        rule = draft
    }
    fun importSample() {
        importing = true
    }
    val history = app.filterSession.isNotEmpty()
    val primary =
        rule == null &&
            app.panel == null &&
            analysis == null &&
            !filtering &&
            app.selected.isEmpty() &&
            app.verifying == null &&
            !history
    BackHandler(enabled = primary && app.tab != 0) { app.tab = 0 }
    Box(Modifier.fillMaxSize().background(White).windowInsetsPadding(WindowInsets.safeDrawing)) {
        when {
            rule != null -> key(rule) { RuleEditor(app, rule!!, ::add) { rule = null } }
            filtering -> FilterPage(app) { filtering = false }
            app.verifying != null -> RuleDetail(app, ::add) { app.verifying = null }
            app.panel == Panel.GUARD -> Rules(app, ::change, ::add, guardPage = true)
            app.panel == Panel.INTERCEPT -> SessionRules(app, ::add)
            else -> {
                val preview = app.selected.isNotEmpty()
                // Keep the list and its exact scroll position alive behind the preview.
                val covered = preview || analysis?.fullPage == true || captureMethod == MethodView.GUIDE
                Box(if (covered) Modifier.clearAndSetSemantics {} else Modifier) {
                    if (history)
                        pages.SaveableStateProvider("history-" + app.filterSession) {
                            Page(
                                "会话记录",
                                { app.filterSession = "" },
                                action = {
                                    HistorySaveAction(app)
                                    AnalysisLink { analysis = AnalysisTool.MENU }
                                },
                            ) {
                                Traffic(
                                    app,
                                    ::openMethod,
                                    ::change,
                                    { filtering = true },
                                    ::importSample,
                                    { analysis = it },
                                    openCertificate = { certificate = true },
                                )
                            }
                        }
                    else
                        Column(Modifier.fillMaxSize()) {
                            Box(Modifier.weight(1f)) {
                                pages.SaveableStateProvider(app.tab) {
                                    when (app.tab) {
                                        0 ->
                                            Traffic(
                                                app,
                                                ::openMethod,
                                                ::change,
                                                { filtering = true },
                                                ::importSample,
                                                { analysis = it },
                                                { pickTarget = true },
                                                { certificate = true },
                                            )
                                        1 -> Rules(app, ::change, ::add)
                                        2 -> Sessions(app, ::importSample)
                                    }
                                }
                            }
                            Navigation(app)
                        }
                }
                analysis?.let { tool ->
                    Box(if (preview) Modifier.clearAndSetSemantics {} else Modifier) {
                        Analysis(app, tool) { analysis = it }
                    }
                }
                if (preview)
                    Surface(Modifier.fillMaxSize(), color = Color.Transparent) {
                        Detail(app, { certificate = true }, ::add)
                    }
                if (captureMethod == MethodView.GUIDE) Surface {
                    CaptureMethodGuide(app.methodSetup.capabilities, app.debug, app.rootCoverage, ::openMethod)
                }
            }
        }
        SnackbarHost(
            snack,
            Modifier.align(Alignment.BottomCenter).padding(bottom = if (primary) 74.dp else 80.dp),
        ) {
            Snackbar(
                it,
                containerColor = Ink,
                contentColor = White,
                actionColor = White,
                shape = Soft,
            )
        }
    }
    if (pickTarget) CaptureTargetPicker(app) { pickTarget = false }
    if (captureMethod == MethodView.PICKER)
        CaptureMethodSheet(app, compare = { captureMethod = MethodView.GUIDE }) { captureMethod = null }
    if (certificate) CertificateSheet(app) { certificate = false }
    if (importing) ImportSheet(app) { importing = false }
    if (ask == "restart")
        Confirm("开始新抓包？", "当前记录可从会话历史继续查看。临时记录可能被新流量移出内存。", "开始抓包", { ask = "" }) {
            change("debug")
        }
    if (ask == "vpn")
        Confirm("检测到其他 VPN", "继续授权可能替换现有 VPN，改变网络出口。取消可保留原连接。", "继续授权", { ask = "" }) {
            authorize()
        }
    if (ask == "switch")
        Confirm(
            "抓包期间暂停日常防护",
            "${if (app.guardBackend == "tproxy") "Root 透明代理" else "本地 VPN"}将切换到抓包，当前连接会断开。全部日常防护将暂停，停止抓包后自动恢复。",
            "暂停防护并抓包",
            { ask = "" },
        ) {
            if (app.guarding) {
                next = "debug"
                authorize()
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

@Composable
private fun Navigation(app: CapApp) {
    DividerLine(false)
    HLine(Modifier.fillMaxWidth(), 0) {
        listOf("抓包", "断点", "历史").forEachIndexed { i, title ->
            val selected = app.tab == i
            val color = if (selected) Active else Muted
            Column(
                Modifier.weight(1f)
                    .selectable(selected, role = Role.Tab) { app.tab = i }
                    .heightIn(min = 66.dp)
                    .padding(top = 10.dp, bottom = 7.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box {
                    IconLine(
                        listOf(Glyph.Activity, Glyph.Break, Glyph.History)[i],
                        color,
                        24,
                        if (selected) 2.45f else 1.75f,
                    )
                    if (i == 1 && app.pending.isNotEmpty())
                        Box(
                            Modifier.align(Alignment.TopEnd)
                                .offset(13.dp, (-6).dp)
                                .size(19.dp)
                                .background(Active, CircleShape)
                                .border(1.dp, White, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Label(
                                app.pending.size.toString(),
                                size = 10,
                                color = White,
                                bold = true,
                            )
                        }
                }
                Gap(3)
                Label(title, size = 13, color = color, bold = selected)
            }
        }
    }
}
