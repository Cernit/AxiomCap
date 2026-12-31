package dev.axiomcap

import android.net.VpnService
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable

// Prompts and launchers belong to the visible workspace. A cancelled
// permission prompt leaves no reservation or background start behind.
@Composable
internal fun captureActions(nav: WorkspaceNavigator): (String) -> Unit {
    val app = nav.app
    var ask by rememberSaveable(app.openQueue, app.setup.backend, app.setup.apps, app.debug) { mutableStateOf("") }
    fun submit() {
        if (!app.canStartCapture || app.debug) return
        // A device status check is advisory. If consent changed, return to
        // the panel rather than launching capture from a permission callback.
        if (app.setup.capabilities.requiresVpn) {
            val prepared = try {
                VpnService.prepare(app) == null
            } catch (_: RuntimeException) {
                app.message = uiText(R.string.capture_vpn_unavailable)
                return
            }
            if (!prepared) {
                ask = "vpnRequired"
                return
            }
        }
        app.capture.start()
    }
    fun change(mode: String, afterReview: Boolean = false) {
        if (app.busy) return
        val prompt = app.capture.preview(mode)
        if (!afterReview && mode == "debug" && prompt in listOf("", "vpn", "observer") && app.needsCapturePermissionReview()) {
            ask = "permissions"
            return
        }
        when (prompt) {
            "" -> if (mode == "off") app.stopCapture() else submit()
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
    if (ask == "permissions" || ask == "vpnRequired")
        CapturePermissionSheet(app, { ask = "" }, forceVpn = ask == "vpnRequired") {
            // The user may have switched VPNs while visiting Android settings.
            change("debug", afterReview = true)
        }
    if (ask == "restart")
        Confirm(uiText(R.string.captureactions_start_a_new_capture), uiText(R.string.saved_records_will_remain_available_in), uiText(R.string.start_capture), { ask = "" }) {
            change("debug")
        }
    if (ask == "vpn")
        Confirm(uiText(R.string.another_vpn_detected), uiText(R.string.continuing_may_replace_the_current_vpn), uiText(R.string.label_continue), { ask = "" }) {
            submit()
        }
    if (ask == "observer")
        Confirm(
            uiText(R.string.confirm_ecapture_scope),
            uiText(R.string.selected_scope_ecapture_collects_global_traffic, app.setup.scope),
            uiText(R.string.start_capture), { ask = "" },
        ) { submit() }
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
    // A local function reference compares equal across recompositions, even
    // when changing the target or method replaced the prompt state it uses.
    return { change(it) }
}
