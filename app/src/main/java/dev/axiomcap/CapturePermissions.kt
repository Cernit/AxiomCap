package dev.axiomcap

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect

// These are local UI decisions, never grants or remotely editable preferences.
private val CapApp.permissionPrefs get() = getSharedPreferences("device", Context.MODE_PRIVATE)
internal var CapApp.reviewedCapturePermissions: Boolean
    get() = permissionPrefs.getBoolean("capturePermissionsReviewed", false)
    set(value) = permissionPrefs.edit { putBoolean("capturePermissionsReviewed", value) }

private enum class CaptureNotifications(val label: Int, val description: Int) {
    ALLOWED(R.string.permission_granted, R.string.capture_notifications_hint),
    REQUEST(R.string.allow_capture_notifications, R.string.capture_notifications_hint),
    APP_SETTINGS(R.string.open_settings, R.string.capture_notifications_off),
    CHANNEL_SETTINGS(R.string.open_settings, R.string.capture_notifications_off),
}

private fun CapApp.captureNotifications(): CaptureNotifications {
    if (Build.VERSION.SDK_INT >= 33 &&
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    ) {
        return if (permissionPrefs.getBoolean("captureNotificationsRequested", false))
            CaptureNotifications.APP_SETTINGS else CaptureNotifications.REQUEST
    }
    val manager = getSystemService(NotificationManager::class.java)
    return when {
        !manager.areNotificationsEnabled() -> CaptureNotifications.APP_SETTINGS
        manager.getNotificationChannel(CAPTURE_CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE ->
            CaptureNotifications.CHANNEL_SETTINGS
        else -> CaptureNotifications.ALLOWED
    }
}

internal fun CapApp.needsCapturePermissionReview(): Boolean {
    // VPN consent can be revoked independently of the optional grants.
    if (setup.capabilities.requiresVpn && vpnConsent(this) == VpnConsent.MISSING) return true
    return !reviewedCapturePermissions && ((floatingControls && !Settings.canDrawOverlays(this)) ||
        captureNotifications() != CaptureNotifications.ALLOWED)
}

@Composable
internal fun rememberOverlayAccess(app: CapApp): Boolean {
    var allowed by remember { mutableStateOf(Settings.canDrawOverlays(app)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { allowed = Settings.canDrawOverlays(app) }
    return allowed
}

private data class CaptureAccess(
    val vpn: VpnConsent?,
    val vpnError: String,
    val notifications: CaptureNotifications,
    val needsOverlay: Boolean,
    val requestVpn: () -> Unit,
    val requestNotifications: () -> Unit,
    val requestOverlay: () -> Unit,
) {
    val needsVpn get() = vpn != null && vpn != VpnConsent.GRANTED
    val needsNotifications get() = notifications != CaptureNotifications.ALLOWED
}

@Composable
private fun rememberCaptureAccess(app: CapApp, forceVpn: Boolean = false): CaptureAccess {
    val context = LocalContext.current
    val requiresVpn = app.methodSetup.capabilities.requiresVpn
    val overlay = rememberOverlayAccess(app)
    var notifications by remember { mutableStateOf(app.captureNotifications()) }
    var vpn by remember(requiresVpn) { mutableStateOf(if (requiresVpn) vpnConsent(app) else null) }
    var vpnError by remember(requiresVpn) { mutableStateOf("") }
    var mustAuthorize by rememberSaveable(forceVpn) { mutableStateOf(forceVpn) }
    var confirmSwitch by rememberSaveable(requiresVpn) { mutableStateOf(false) }
    var requestingVpn by rememberSaveable { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        notifications = app.captureNotifications()
        if (requiresVpn && !requestingVpn) {
            val status = vpnConsent(app)
            if (status != VpnConsent.UNKNOWN) vpn = status
            if (vpn == VpnConsent.GRANTED) vpnError = ""
        }
    }
    // Consent here only updates this panel. Capture still needs a separate
    // start action, with another check of the current target and VPN.
    val vpnLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        requestingVpn = false
        if (requiresVpn) {
            val granted = it.resultCode == Activity.RESULT_OK
            mustAuthorize = !granted
            vpn = if (granted) VpnConsent.GRANTED else VpnConsent.MISSING
            vpnError = if (granted) "" else uiText(R.string.vpn_permission_denied_capture_did_not)
        }
    }
    fun prepareVpn() {
        if (!app.setup.capabilities.requiresVpn || app.debug || app.busy || requestingVpn) return
        vpnError = ""
        try {
            val intent = VpnService.prepare(app)
            if (intent == null) {
                mustAuthorize = false
                vpn = VpnConsent.GRANTED
            } else {
                requestingVpn = true
                vpnLauncher.launch(intent)
            }
        } catch (_: RuntimeException) {
            requestingVpn = false
            vpnError = uiText(R.string.capture_vpn_unavailable)
        }
    }
    if (confirmSwitch) Confirm(
        uiText(R.string.another_vpn_detected), uiText(R.string.continuing_may_replace_the_current_vpn),
        uiText(R.string.label_continue), { confirmSwitch = false }, accept = ::prepareVpn,
    )

    val notificationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        app.permissionPrefs.edit { putBoolean("captureNotificationsRequested", true) }
        notifications = app.captureNotifications()
    }
    val uri = "package:${app.packageName}".toUri()
    fun settings(intent: Intent) {
        runCatching { context.startActivity(intent) }
            .recoverCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri)) }
            .onFailure { app.message = uiText(R.string.open_axiomcaps_app_info_in_system) }
    }
    fun requestNotifications() {
        when {
            notifications == CaptureNotifications.REQUEST && Build.VERSION.SDK_INT >= 33 ->
                notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            notifications == CaptureNotifications.CHANNEL_SETTINGS -> settings(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName).putExtra(Settings.EXTRA_CHANNEL_ID, CAPTURE_CHANNEL))
            else -> settings(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName))
        }
    }
    return CaptureAccess(
        if (requiresVpn && mustAuthorize) VpnConsent.MISSING else vpn, vpnError, notifications, app.floatingControls && !overlay,
        requestVpn = { if (app.hasVpn) confirmSwitch = true else prepareVpn() },
        requestNotifications = { requestNotifications() },
        requestOverlay = { settings(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, uri)) },
    )
}

@Composable
internal fun CapturePermissionSheet(app: CapApp, close: () -> Unit, forceVpn: Boolean = false, proceed: () -> Unit) {
    val access = rememberCaptureAccess(app, forceVpn)
    fun start() {
        if (access.needsVpn || !app.canStartCapture || app.debug) return
        app.reviewedCapturePermissions = true
        close()
        proceed()
    }
    val canSkip = !access.needsVpn && (access.needsNotifications || access.needsOverlay)
    Sheet(uiText(R.string.capture_permissions), close, footer = {
        val (main, action) = when {
            access.needsVpn -> R.string.capture_authorize_vpn to access.requestVpn
            access.notifications == CaptureNotifications.REQUEST -> R.string.capture_enable_notifications to access.requestNotifications
            access.needsOverlay -> R.string.capture_authorize_overlay to access.requestOverlay
            access.needsNotifications -> R.string.capture_notification_settings to access.requestNotifications
            else -> R.string.start_capture to ::start
        }
        Footer(uiText(main), uiText(if (canSkip) R.string.capture_skip_and_start else R.string.cancel),
            if (canSkip) ::start else close, app.canStartCapture && !app.debug, action)
    }) {
        val message = when {
            access.needsVpn -> R.string.capture_vpn_first
            access.needsOverlay && access.needsNotifications -> R.string.capture_skip_both
            access.needsOverlay -> R.string.capture_skip_overlay
            access.needsNotifications -> R.string.capture_notifications_off
            else -> R.string.capture_permissions_ready
        }
        if (access.vpnError.isNotBlank()) Notice(access.vpnError, Tone.GOLD, Glyph.TriangleAlert)
        else if (canSkip || access.needsVpn) Notice(uiText(message), Tone.GOLD, Glyph.TriangleAlert)
        else Notice(uiText(message), Tone.GREEN, Glyph.CircleCheck)
        Gap(10)
        GroupCard {
            CapturePermissionRows(app, access)
            if (app.floatingControls) {
                DividerLine()
                Setting(uiText(R.string.overlay_permission), Glyph.PanelsTopLeft,
                    uiText(if (access.needsOverlay) R.string.grant_access else R.string.permission_granted),
                    overlayDescription(app, access),
                    tone = if (access.needsOverlay) Tone.ORANGE else Tone.GREEN,
                    valueColor = if (access.needsOverlay) Active else Green,
                    onClick = if (access.needsOverlay) access.requestOverlay else null,
                )
            }
        }
    }
}

@Composable
private fun overlayDescription(app: CapApp, access: CaptureAccess): String {
    if (!access.needsOverlay) return uiText(R.string.show_automatically_during_capture)
    val label = remember(app) { app.applicationInfo.loadLabel(app.packageManager).toString() }
    return uiText(R.string.capture_overlay_hint, label)
}

@Composable
private fun CapturePermissionRows(app: CapApp, access: CaptureAccess) {
    if (access.vpn != null) {
        val request = access.needsVpn && !app.debug && !app.busy
        Setting(uiText(R.string.local_vpn_permission), Glyph.Network,
            if (request) uiText(R.string.grant_access) else access.vpn.label,
            uiText(R.string.capture_vpn_required),
            tone = if (access.needsVpn) Tone.ORANGE else Tone.GREEN,
            valueColor = if (access.needsVpn) Active else Green,
            onClick = if (request) access.requestVpn else null,
        )
        DividerLine()
    }
    Setting(uiText(R.string.capture_notifications), Glyph.Bell,
        uiText(access.notifications.label), uiText(access.notifications.description),
        tone = if (access.needsNotifications) Tone.ORANGE else Tone.GREEN,
        valueColor = if (access.needsNotifications) Active else Green,
        onClick = if (access.needsNotifications) access.requestNotifications else null,
    )
}

@Composable
internal fun CapturePermissionSettings(app: CapApp) {
    val access = rememberCaptureAccess(app)
    if (access.vpnError.isNotBlank()) Notice(access.vpnError, Tone.GOLD, Glyph.TriangleAlert)
    CapturePermissionRows(app, access)
    DividerLine()
    Setting(uiText(R.string.floating_controls), Glyph.PanelsTopLeft,
        subtitle = overlayDescription(app, access),
        tone = when {
            !app.floatingControls -> Tone.NEUTRAL
            access.needsOverlay -> Tone.ORANGE
            else -> Tone.GREEN
        },
        trailing = {
            Toggle(app.floatingControls, uiText(R.string.floating_controls), !app.busy, app::configureFloatingControls)
        })
    if (app.floatingControls) {
        when {
            access.needsOverlay -> InfoRow(uiText(R.string.overlay_permission_required), uiText(R.string.grant_access),
                color = Active, click = access.requestOverlay)
            app.floatingControlsUnavailable -> InfoRow(uiText(R.string.couldnt_show_floating_controls),
                uiText(R.string.retry), color = Active) { app.floatingControlsUnavailable = false }
            else -> Note(uiText(R.string.drag_the_counter_to_move_it))
        }
    }
}
