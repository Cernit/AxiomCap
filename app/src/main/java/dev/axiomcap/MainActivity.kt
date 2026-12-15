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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

class MainActivity : ComponentActivity() {
    private val app
        get() = application as CapApp

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(0, 0),
            navigationBarStyle = SystemBarStyle.light(0, 0),
        )
        jump(intent)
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        jump(intent)
    }

    private fun jump(intent: Intent) {
        if (intent.getBooleanExtra("pending", false)) {
            app.selected = ""
            app.tab = 1
            app.breakTab = 0
            app.filterSession = ""
            app.openQueue++
        }
    }
}

@Composable
fun Workspace(app: CapApp) {
    var config by rememberSaveable { mutableStateOf(false) }
    var next by rememberSaveable { mutableStateOf("") }
    var ask by remember { mutableStateOf("") }
    var rule by remember { mutableStateOf<Json?>(null) }
    var filtering by remember { mutableStateOf(false) }
    var importing by rememberSaveable { mutableStateOf(false) }
    val pages = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    LaunchedEffect(app.openQueue) {
        if (app.openQueue > 0) {
            filtering = false
            config = false
            ask = ""
            rule = null
            importing = false
            app.verifying = null
        }
    }
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(app.message) {
        if (app.message.isNotEmpty()) {
            snack.currentSnackbarData?.dismiss()
            val target = app.messageRule
            app.messageRule = null
            if (
                snack.showSnackbar(
                    app.message,
                    if (target != null) "查看" else null,
                    duration = SnackbarDuration.Short,
                ) == SnackbarResult.ActionPerformed
            )
                rule = app.rules.find { it.str("ID") == target }
            app.message = ""
        }
    }
    val vpn =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (it.resultCode == ComponentActivity.RESULT_OK) app.start(next)
            else app.message = "未获得 VPN 授权，未启动"
        }
    fun prepare() {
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
        next = mode
        when {
            app.debug -> ask = "stop"
            app.running -> ask = "switch"
            app.setup.lab -> app.start(mode)
            app.hasVpn -> ask = "vpn"
            else -> authorize()
        }
    }
    fun settings() {
        config = true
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
            !config &&
            !filtering &&
            app.selected.isEmpty() &&
            app.verifying == null &&
            !history
    Box(Modifier.fillMaxSize().background(White).windowInsetsPadding(WindowInsets.safeDrawing)) {
        when {
            rule != null -> RuleEditor(app, rule!!) { rule = null }
            config ->
                Configuration(app, { config = false }) {
                    config = false
                    app.tab = 0
                    app.selected = ""
                    app.filterSession = ""
                    change("debug")
                }
            filtering -> FilterPage(app) { filtering = false }
            app.selected.isNotEmpty() -> key(app.selected) { Detail(app, ::settings, ::add) }
            app.verifying != null -> RuleDetail(app, ::add) { app.verifying = null }
            history ->
                Page("会话记录", { app.filterSession = "" }) {
                    Traffic(app, ::settings, ::change, { filtering = true }, ::importSample)
                }
            else ->
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f)) {
                        pages.SaveableStateProvider(app.tab) {
                            when (app.tab) {
                                0 ->
                                    Traffic(
                                        app,
                                        ::settings,
                                        ::change,
                                        { filtering = true },
                                        ::importSample,
                                    )
                                1,
                                2 -> Rules(app, ::settings, ::change, ::add)
                                3 -> Sessions(app, ::importSample)
                            }
                        }
                    }
                    Navigation(app)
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
    if (importing) ImportSheet(app) { importing = false }
    if (ask == "vpn")
        Confirm("检测到其他 VPN", "继续授权可能替换现有 VPN，改变网络出口。取消后可在采集设置里改用本机实验。", "继续授权", { ask = "" }) {
            authorize()
        }
    if (ask == "switch")
        Confirm(if (next == "off") "全部停止" else "切换工作模式", "当前连接将断开，已有记录保留。", "确认", { ask = "" }) {
            if (next == "off") app.stop() else app.start(next)
        }
    if (ask == "stop") StopSheet(app) { ask = "" }
}

@Composable
private fun StopSheet(app: CapApp, close: () -> Unit) {
    val session = app.session
    val count = app.rows.count { it.str("Session") == session }
    var save by remember { mutableStateOf(false) }
    val rules = app.rules.filter { !it.isBreakpoint() && it.optBoolean("Enabled") }
    val restricted = rules.count { it.deep() }
    fun finish(guard: Boolean) {
        close()
        if (guard) {
            app.start("guard")
            app.tab = 2
            app.guardTab = 0
        } else app.stop()
        app.work {
            // VPN switching completes asynchronously in CaptureService.
            snapshotFlow { app.busy }.first { !it }
            app.refresh()
            if (save && count > 0) app.save(session)
        }
    }
    Sheet("结束本次抓包", close) {
        Note("${app.setup.displayName()}  ·  ${elapsed(app.started)}  ·  $count 条记录")
        DividerLine()
        Section("保存本次会话") { Toggle(save, "保存本次会话", count > 0) { save = it } }
        Note(if (count > 0) "原始内容将保存在本机，可能包含敏感信息。" else "还没有可保存的记录。")
        Gap(12)
        DividerLine()
        Gap(10)
        Section(
            if (app.setup.lab) "保留实验防护" else "保留日常防护",
            if (app.setup.lab) "仅内置测试客户端" else app.setup.displayName(),
        )
        Note(
            (if (app.setup.lab) "本机实验模式下，防护仅作用于内置测试客户端，不接管其他应用流量。"
            else "作用于${app.setup.scope}。") +
                "${rules.size-restricted} 条基础规则，$restricted 条 HTTP 规则将暂挂。只记录命中信息，停止保存正文。"
        )
        if (app.pending.isNotEmpty()) Note("当前连接将断开，${app.pending.size} 个等待项将终止。", true)
        Gap(14)
        Act("结束抓包并返回防护", Modifier.fillMaxWidth().gutter()) { finish(true) }
        Column(
            Modifier.fillMaxWidth().clickable { finish(false) }.padding(vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Label("全部停止", size = 16, color = Danger, bold = true)
            Gap(6)
            Label("停止抓包和防护", size = 13, color = Muted)
        }
    }
}

@Composable
private fun Navigation(app: CapApp) {
    DividerLine(false)
    HLine(Modifier.fillMaxWidth(), 0) {
        listOf("抓包", "断点", "防护", "历史").forEachIndexed { i, title ->
            val selected = app.tab == i
            val color = if (selected) Active else Muted
            Column(
                Modifier.weight(1f)
                    .selectable(selected, role = Role.Tab) { app.tab = i }
                    .heightIn(min = 74.dp)
                    .padding(top = 13.dp, bottom = 9.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box {
                    IconLine(
                        listOf(Glyph.Activity, Glyph.Break, Glyph.ShieldCheck, Glyph.History)[i],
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
                Gap(6)
                Label(title, size = 13, color = color, bold = selected)
            }
        }
    }
}
