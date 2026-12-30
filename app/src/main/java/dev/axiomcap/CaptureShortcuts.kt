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
// permission-protected tile in this process. It still uses the normal VPN
// and pending-breakpoint flows.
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
                        busy -> uiText(R.string.captureshortcuts_switching)
                        running -> uiText(R.string.stop_capture)
                        else -> uiText(R.string.start_capture)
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
        else app.message = uiText(R.string.overlay_permission_missing_use_the_notification)
    }
    fun configure(on: Boolean) {
        if (on && !Settings.canDrawOverlays(app)) request = true else app.configureFloatingControls(on)
    }
    Setting(uiText(R.string.floating_controls), Glyph.PanelsTopLeft, subtitle = uiText(R.string.show_automatically_during_capture), trailing = {
        Toggle(app.floatingControls, uiText(R.string.floating_controls), !app.busy, ::configure)
    })
    if (app.floatingControls) {
        var authorized by remember { mutableStateOf(Settings.canDrawOverlays(app)) }
        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { authorized = Settings.canDrawOverlays(app) }
        if (!authorized) {
            InfoRow(uiText(R.string.overlay_permission_required), uiText(R.string.grant_access), color = Active) { configure(true) }
        } else if (app.floatingControlsUnavailable) {
            InfoRow(uiText(R.string.couldnt_show_floating_controls), uiText(R.string.retry), color = Active) { configure(true) }
        }
        Note(uiText(R.string.drag_the_counter_to_move_it))
    }
    if (Build.VERSION.SDK_INT >= 33) {
        InfoRow(uiText(R.string.quick_settings_tile), uiText(R.string.add_tile), color = Active, icon = Glyph.LayoutGrid) {
            runCatching {
                context.getSystemService(StatusBarManager::class.java).requestAddTileService(
                    ComponentName(context, CaptureTile::class.java), "AxiomCap", Icon.createWithResource(context, R.drawable.notify),
                    context.mainExecutor,
                ) { result ->
                    app.message = when (result) {
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> uiText(R.string.capture_tile_added)
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> uiText(R.string.already_in_quick_settings)
                        else -> uiText(R.string.you_can_also_add_axiomcap_manually)
                    }
                }
            }.onFailure { app.message = uiText(R.string.add_axiomcap_manually_in_quick_settings) }
        }
    } else Note(uiText(R.string.add_the_axiomcap_tile_in_quick))
    if (request) Confirm(
        uiText(R.string.allow_floating_controls),
        uiText(R.string.allow_display_over_other_apps_to),
        uiText(R.string.open_system_settings), { request = false },
    ) {
        val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:${app.packageName}".toUri())
        runCatching { handoff.launch(intent) }.onFailure { app.message = uiText(R.string.allow_axiomcap_to_display_over_other) }
    }
}
