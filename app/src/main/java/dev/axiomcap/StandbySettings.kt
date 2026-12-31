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
        if (!notifications) app.message = uiText(R.string.standby_requires_notification_permission_regular_remote)
    }
    fun settings(intent: Intent) {
        runCatching { app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { app.message = uiText(R.string.open_axiomcaps_app_info_in_system) }
    }
    val status = when {
        host.active && host.backgroundStart -> uiText(R.string.on_standby)
        host.active -> uiText(R.string.open_workspace_to_start)
        !host.enabled -> uiText(R.string.off)
        app.remote.state.port == 0 -> uiText(R.string.with_remote_access)
        else -> uiText(R.string.inactive)
    }
    Section(uiText(R.string.remote_standby), status)
    Setting(uiText(R.string.keep_standby_active), subtitle = uiText(R.string.shows_a_notification_while_remote_access), trailing = {
        Toggle(host.enabled, uiText(R.string.keep_standby_active)) { on ->
            if (on && Build.VERSION.SDK_INT >= 33 && app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
            else host.configure(on)
        }
    })
    if (host.issue.isNotEmpty()) Note(host.issue, true)
    if (!notifications) InfoRow(uiText(R.string.standby_notification), uiText(R.string.open_settings)) {
        settings(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName))
    }
    val external = state?.exempt == true && !state.managed
    Setting(uiText(R.string.root_keep_alive), subtitle = when {
        power.busy -> uiText(R.string.checking_battery_settings)
        external -> uiText(R.string.system_exemption_already_active_manage_it)
        state?.managed == true -> uiText(R.string.battery_optimization_exemption_active_turn_off)
        else -> uiText(R.string.exempt_this_app_from_battery_optimization)
    }, trailing = {
        Toggle(state?.managed == true, uiText(R.string.root_keep_alive), !power.busy && state != null && !external) {
            if (it) confirmRoot = true else power.configure(false)
        }
    })
    if (power.issue.isNotEmpty()) Note(power.issue, true)
    Setting(uiText(R.string.environment_check), value = if (showDetails) uiText(R.string.collapse) else uiText(R.string.expand),
        subtitle = if (showDetails) "" else uiText(R.string.environment_check_details)) {
        showDetails = !showDetails
        if (showDetails) power.refresh()
    }
    if (showDetails) RemoteEnvironmentChecks(app)
    if (showDetails || external || power.issue.isNotEmpty()) {
        InfoRow(uiText(R.string.battery_optimization), when (state?.exempt) { true -> uiText(R.string.exempt) ; false -> uiText(R.string.not_exempt) ; null -> uiText(R.string.system_settings) }) {
            settings(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
        if (showDetails && state != null) {
            InfoRow(uiText(R.string.background_activity), if (state.restricted) uiText(R.string.restricted) else uiText(R.string.no_restriction_reported))
            InfoRow(uiText(R.string.low_power_standby), state.lowPower)
            if (state.lastExit.isNotEmpty()) InfoRow(uiText(R.string.last_exit), state.lastExit)
        }
    }
    if (confirmRoot) Sheet(uiText(R.string.enable_root_keep_alive), { confirmRoot = false }, footer = {
        Footer(uiText(R.string.authorize_and_enable), uiText(R.string.cancel), { confirmRoot = false }) {
            confirmRoot = false
            power.configure(true)
        }
    }) {
        Note(uiText(R.string.exempts_only_axiomcap_from_battery_optimization), true)
        Note(uiText(R.string.this_does_not_enable_remote_access))
    }
}

internal enum class VpnConsent(private val labelRes: Int, private val hintRes: Int = 0) {
    CHECKING(R.string.checking_environment),
    GRANTED(R.string.permission_granted),
    MISSING(R.string.permission_missing, R.string.vpn_prompt_on_first_use),
    UNKNOWN(R.string.permission_unavailable, R.string.vpn_permission_unavailable);

    val label get() = uiText(labelRes)
    val hint get() = if (hintRes == 0) "" else uiText(hintRes)
}

// Read this app's VpnService consent without preparing or switching a VPN.
// Android's OPSTR_ACTIVATE_VPN constant is not exported in the public SDK.
internal fun vpnConsent(app: CapApp): VpnConsent = try {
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
    Setting(uiText(R.string.local_vpn_permission), value = consent.label, subtitle = consent.hint)
    // Check for the binary only. Running su could open a permission dialog.
    val hasSu by produceState<Boolean?>(null) {
        value = withContext(Dispatchers.IO) { RootProxy.hasSuBinary() }
    }
    Setting(uiText(R.string.root_check), value = when (hasSu) {
        true -> uiText(R.string.su_found)
        false -> uiText(R.string.su_missing)
        null -> uiText(R.string.checking_environment)
    }, subtitle = uiText(R.string.root_check_description))
}
