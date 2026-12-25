package dev.axiomcap

import android.app.PendingIntent
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon
import androidx.core.net.toUri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest

// MainActivity is exported. Only consume the one-shot intent minted by the
// permission-protected tile in this process. It still uses the normal VPN,
// guard and pending-breakpoint flows.
internal object TileLaunch {
    private var ticket: String? = null
    private var deadline = 0L
    private var action = ""
    private var session = ""

    fun create(app: CapApp): Intent {
        ticket = UUID.randomUUID().toString()
        deadline = SystemClock.elapsedRealtime() + 15_000
        session = app.session
        action = if (app.debug) "off" else "debug"
        return Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra("captureTicket", ticket)
    }

    fun consume(intent: Intent): String? {
        val expected = ticket ?: return null
        if (intent.getStringExtra("captureTicket") != expected) return null
        ticket = null
        return action.takeIf { SystemClock.elapsedRealtime() <= deadline && session == Bridge.app.session }
    }
}

class CaptureTile : TileService() {
    private var listening: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        val app = application as CapApp
        listening?.cancel()
        listening = CoroutineScope(Dispatchers.Main.immediate).launch {
            snapshotFlow { app.debug to app.busy }.collectLatest { (running, busy) ->
                qsTile?.apply {
                    state = when {
                        busy -> Tile.STATE_UNAVAILABLE
                        running -> Tile.STATE_ACTIVE
                        else -> Tile.STATE_INACTIVE
                    }
                    label = "AxiomCap"
                    subtitle = when {
                        busy -> "正在切换"
                        running -> "停止抓包"
                        else -> "开始抓包"
                    }
                    contentDescription = "$label · $subtitle"
                    updateTile()
                }
            }
        }
    }

    override fun onStopListening() {
        listening?.cancel()
        listening = null
        super.onStopListening()
    }

    override fun onDestroy() {
        listening?.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        if (isLocked) unlockAndRun { launchCapture() } else launchCapture()
    }

    // PendingIntent overload was introduced in API 34. Keep the old call
    // exclusively on Android 10–13 where it is the only available overload.
    @Suppress("DEPRECATION")
    @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated")
    private fun launchCapture() {
        val app = application as CapApp
        if (app.busy) return
        val intent = TileLaunch.create(app)
        if (Build.VERSION.SDK_INT >= 34)
            startActivityAndCollapse(PendingIntent.getActivity(this, 11, intent,
                PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT))
        else startActivityAndCollapse(intent)
    }
}

@Composable
internal fun ShortcutOptions(app: CapApp) {
    val context = LocalContext.current
    var request by remember { mutableStateOf(false) }
    val handoff = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (Settings.canDrawOverlays(app)) app.configureFloatingControls(true)
        else app.message = "未授权悬浮窗，仍可在通知栏打标记或停止抓包"
    }
    fun configure(on: Boolean) {
        if (on && !Settings.canDrawOverlays(app)) request = true else app.configureFloatingControls(on)
    }
    Setting("悬浮控制", Glyph.PanelsTopLeft, subtitle = "每次抓包自动显示", trailing = {
        Toggle(app.floatingControls, "悬浮控制", !app.busy, ::configure)
    })
    if (app.floatingControls) {
        var authorized by remember { mutableStateOf(Settings.canDrawOverlays(app)) }
        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { authorized = Settings.canDrawOverlays(app) }
        if (!authorized) {
            InfoRow("缺少悬浮窗权限", "去授权", color = Active) { configure(true) }
        } else if (app.floatingControlsUnavailable) {
            InfoRow("悬浮窗未能显示", "重试", color = Active) { configure(true) }
        }
        Note("拖动计数条可移动，点按展开操作。收起时也会显示待处理的断点数量，点提醒可前往处理。")
    }
    if (Build.VERSION.SDK_INT >= 33) {
        InfoRow("快速设置磁贴", "添加到通知栏", color = Active, icon = Glyph.LayoutGrid) {
            runCatching {
                context.getSystemService(StatusBarManager::class.java).requestAddTileService(
                    ComponentName(context, CaptureTile::class.java), "AxiomCap", Icon.createWithResource(context, R.drawable.notify),
                    context.mainExecutor,
                ) { result ->
                    app.message = when (result) {
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "已添加抓包磁贴"
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "已在快速设置中"
                        else -> "也可在快速设置面板中手动添加 AxiomCap"
                    }
                }
            }.onFailure { app.message = "请在快速设置面板中手动添加 AxiomCap" }
        }
    } else Note("编辑系统快速设置面板，添加 AxiomCap 磁贴，可按当前配置快速启停抓包。")
    if (request) Confirm(
        "允许悬浮控制？",
        "开启「显示在其他应用上层」后，每次抓包都会显示悬浮窗。可打标记、暂停或恢复抓包、返回应用并查看断点提醒。悬浮窗不显示请求内容。",
        "打开系统设置", { request = false },
    ) {
        val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:${app.packageName}".toUri())
        runCatching { handoff.launch(intent) }.onFailure { app.message = "请在系统设置中允许 AxiomCap 显示在其他应用上层" }
    }
}
