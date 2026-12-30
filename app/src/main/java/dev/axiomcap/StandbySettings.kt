package dev.axiomcap

import android.Manifest
import android.app.AppOpsManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun StandbySettings(app: CapApp) {
    val host = app.remote.standby
    val power = app.remote.power
    val state = power.state
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var showDetails by rememberSaveable { mutableStateOf(false) }
    var confirmRoot by remember { mutableStateOf(false) }
    var notifications by remember { mutableStateOf(host.notificationsAllowed()) }
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            notifications = host.notificationsAllowed()
            power.refresh()
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        notifications = host.notificationsAllowed()
        host.configure(it && notifications)
        if (!notifications) app.message = "待命需要通知权限，仍可使用普通远程连接。"
    }
    fun settings(intent: Intent) {
        runCatching { app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { app.message = "请在系统设置中打开 AxiomCap 的应用信息。" }
    }
    val status = when {
        host.active && host.backgroundStart -> "待命中"
        host.active -> "开始需打开工作区"
        !host.enabled -> "已关闭"
        app.remote.state.port == 0 -> "随远程开启"
        else -> "未生效"
    }
    Section("远程待命", status)
    Setting("待命保活", subtitle = "仅在开启远程时显示通知，方便退出界面后连接。关闭保活后，系统可能冻结连接。", trailing = {
        Toggle(host.enabled, "待命保活") { on ->
            if (on && Build.VERSION.SDK_INT >= 33 && app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
            else host.configure(on)
        }
    })
    if (host.issue.isNotEmpty()) Note(host.issue, true)
    if (!notifications) InfoRow("待命通知", "去系统设置") {
        settings(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName))
    }
    val external = state?.exempt == true && !state.managed
    Setting("Root 增强保活", subtitle = when {
        power.busy -> "正在核对系统电池设置…"
        external -> "系统已有豁免，无需 Root。请在系统设置中管理。"
        state?.managed == true -> "已豁免电池优化。关闭此开关可恢复，停采或关闭远程不会自动恢复。"
        else -> "为本应用设置持续的电池优化豁免，可能增加耗电。"
    }, trailing = {
        Toggle(state?.managed == true, "Root 增强保活", !power.busy && state != null && !external) {
            if (it) confirmRoot = true else power.configure(false)
        }
    })
    if (power.issue.isNotEmpty()) Note(power.issue, true)
    Setting("环境检查", value = if (showDetails) "收起" else "展开",
        subtitle = if (showDetails) "" else "本地 VPN 授权、Root 和后台运行状态") {
        showDetails = !showDetails
        if (showDetails) power.refresh()
    }
    if (showDetails) RemoteEnvironmentChecks(app)
    if (showDetails || external || power.issue.isNotEmpty()) {
        InfoRow("电池优化", when (state?.exempt) { true -> "已豁免" ; false -> "未豁免" ; null -> "系统设置" }) {
            settings(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
        if (showDetails && state != null) {
            InfoRow("后台运行", if (state.restricted) "受限制" else "未报告限制")
            InfoRow("低功耗待机", state.lowPower)
            if (state.lastExit.isNotEmpty()) InfoRow("上次进程退出", state.lastExit)
        }
    }
    if (confirmRoot) Sheet("启用 Root 增强保活？", { confirmRoot = false }, footer = {
        Footer("授权并开启", "取消", { confirmRoot = false }) {
            confirmRoot = false
            power.configure(true)
        }
    }) {
        Note("仅为 AxiomCap 添加系统电池优化豁免。此设置可能增加耗电，关闭远程或重启后仍然生效，可在这里手动关闭。", true)
        Note("不会开启远程连接或允许电脑使用 Root。")
    }
}

private enum class VpnConsent(val label: String, val hint: String = "") {
    CHECKING("检查中…"),
    GRANTED("已授权"),
    MISSING("未授权", "首次使用时，在手机上选择本地 VPN 并开始抓包，按系统提示授权。"),
    UNKNOWN("无法确认", "系统未返回授权状态，开始抓包时会再次检查。"),
}

// Read this app's VpnService consent without preparing or switching a VPN.
// Android's OPSTR_ACTIVATE_VPN constant is not exported in the public SDK.
private fun vpnConsent(app: CapApp): VpnConsent = try {
    val ops = app.getSystemService(AppOpsManager::class.java)
    when (ops.checkOpNoThrow("android:activate_vpn", Process.myUid(), app.packageName)) {
        AppOpsManager.MODE_ALLOWED -> VpnConsent.GRANTED
        AppOpsManager.MODE_IGNORED, AppOpsManager.MODE_ERRORED, AppOpsManager.MODE_DEFAULT -> VpnConsent.MISSING
        else -> VpnConsent.UNKNOWN
    }
} catch (_: RuntimeException) {
    VpnConsent.UNKNOWN
}

@Composable
private fun RemoteEnvironmentChecks(app: CapApp) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val consent by produceState(VpnConsent.CHECKING, app, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            value = withContext(Dispatchers.IO) { vpnConsent(app) }
        }
    }
    Setting("本地 VPN 授权", value = consent.label, subtitle = consent.hint)
    // Check for the binary only. Running su could open a permission dialog.
    val hasSu by produceState<Boolean?>(null) {
        value = withContext(Dispatchers.IO) { RootProxy.hasSuBinary() }
    }
    Setting("Root 检查", value = when (hasSu) {
        true -> "检测到 su"
        false -> "未检测到 su"
        null -> "检查中…"
    }, subtitle = "仅检查 su 是否存在，不申请权限。普通远程连接和本地 VPN 无需 Root。")
}
