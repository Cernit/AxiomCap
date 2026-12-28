package dev.axiomcap

import android.Manifest
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable

// Prompts and launchers belong to the visible workspace. A cancelled
// permission prompt leaves no reservation or background start behind.
@Composable
internal fun captureActions(nav: WorkspaceNavigator): (String) -> Unit {
    val app = nav.app
    var previous by rememberSaveable { mutableStateOf("") }
    var ask by remember(app.openQueue) { mutableStateOf("") }
    fun submit() {
        if (app.busy || app.debug) return
        if (previous.isNotEmpty() && previous != app.book.continuing) {
            app.message = "会话已切换，请重新确认抓包。"
            return
        }
        app.capture.start(previous = previous)
    }
    val vpn =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (it.resultCode == ComponentActivity.RESULT_OK) submit()
            else app.message = "未获得 VPN 授权，未启动"
        }
    fun prepare() {
        if (!app.setup.capabilities.requiresVpn) {
            submit()
            return
        }
        val intent = VpnService.prepare(app)
        if (intent == null) submit() else vpn.launch(intent)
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
        when (val prompt = app.capture.preview(mode)) {
            "" -> if (mode == "off") app.stopCapture() else authorize()
            "target" -> nav.push(WorkspacePage.TARGET)
            "pending" -> {
                app.confirmStop = true
                app.work { app.refresh() }
            }
            "busy" -> app.message = "正在切换抓包方式"
            "stale_session" -> if (mode == "off") app.capture.stop() else app.message = "本次抓包已结束"
            else -> ask = prompt
        }
    }
    LaunchedEffect(app.quickAction) {
        val action = app.quickAction.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        app.quickAction = ""
        previous = ""
        when {
            action == "off" && app.debug -> change("off")
            action != "debug" || app.debug -> Unit
            !app.setup.apps.ready -> nav.push(WorkspacePage.TARGET)
            !app.canStartCapture -> nav.push(WorkspacePage.METHOD)
            app.reviewing -> ask = "restart"
            else -> change("debug")
        }
    }
    if (ask == "restart")
        Confirm("开始新抓包？", "已写入的记录可从「会话管理」继续查看。", "开始抓包", { ask = "" }) {
            change("debug")
        }
    if (ask == "vpn")
        Confirm("检测到其他 VPN", "继续授权可能替换现有 VPN，改变网络出口。取消可保留原连接。", "继续授权", { ask = "" }) {
            authorize()
        }
    if (ask == "observer")
        Confirm(
            "确认 eCapture 采集范围",
            "本次${app.setup.scope}。eCapture 探针会采集全局流量，AxiomCap 按进程名筛选后才记录，跳过未知来源。仅在获准全局采集的设备上继续。如需在采集前限定应用，请使用本地 VPN 或 Root 透明代理。",
            "开始抓包", { ask = "" },
        ) { authorize() }
    if (app.confirmStop && app.debug)
        Confirm(
            "停止抓包",
            if (app.pending.isEmpty()) "当前连接将断开，等待中的断点将终止。"
            else "当前连接将断开，仍在等待的 ${app.pending.size} 个断点将终止。",
            "停止抓包",
            { app.confirmStop = false },
        ) {
            app.stopCapture(confirmed = true)
        }
    return {
        previous = if (it == "debug") app.book.continuing else ""
        change(it)
    }
}
