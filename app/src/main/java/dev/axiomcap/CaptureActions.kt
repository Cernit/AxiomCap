package dev.axiomcap

import android.Manifest
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*

// Prompts and launchers belong to the visible workspace. A cancelled
// permission prompt leaves no reservation or background start behind.
@Composable
internal fun captureActions(nav: WorkspaceNavigator): (String) -> Unit {
    val app = nav.app
    var ask by remember(app.openQueue) { mutableStateOf("") }
    fun submit() {
        if (app.busy || app.debug) return
        app.capture.start()
    }
    val vpn =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (it.resultCode == ComponentActivity.RESULT_OK) submit()
            else app.message = uiText(R.string.vpn_permission_denied_capture_did_not)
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
            "busy" -> app.message = uiText(R.string.switching_capture_methods)
            "stale_session" -> if (mode == "off") app.capture.stop() else app.message = uiText(R.string.capture_ended)
            else -> ask = prompt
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
    if (ask == "restart")
        Confirm(uiText(R.string.captureactions_start_a_new_capture), uiText(R.string.saved_records_will_remain_available_in), uiText(R.string.start_capture), { ask = "" }) {
            change("debug")
        }
    if (ask == "vpn")
        Confirm(uiText(R.string.another_vpn_detected), uiText(R.string.continuing_may_replace_the_current_vpn), uiText(R.string.label_continue), { ask = "" }) {
            authorize()
        }
    if (ask == "observer")
        Confirm(
            uiText(R.string.confirm_ecapture_scope),
            uiText(R.string.selected_scope_ecapture_collects_global_traffic, app.setup.scope),
            uiText(R.string.start_capture), { ask = "" },
        ) { authorize() }
    if (app.confirmStop && app.debug)
        Confirm(
            uiText(R.string.stop_capture),
            if (app.pending.isEmpty()) uiText(R.string.current_connections_will_close_and_pending)
            else uiText(R.string.captureactions_current_connections_will_close_and_pending, app.pending.size),
            uiText(R.string.stop_capture),
            { app.confirmStop = false },
        ) {
            app.stopCapture(confirmed = true)
        }
    return ::change
}
