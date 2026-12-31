package dev.axiomcap

import android.app.NotificationManager
import android.provider.Settings
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CapturePermissionsTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun reviewingOrSkippingOptionalAccessNeverGrantsPermission() {
        val app = ui.activity.application as CapApp
        val setup = app.setup
        val reviewed = app.reviewedCapturePermissions
        val enabled = app.floatingControls
        val overlay = Settings.canDrawOverlays(app)
        val notifications = app.getSystemService(NotificationManager::class.java)
        val allowed = notifications.areNotificationsEnabled()
        val vpn = app.hasVpn
        var continued = false
        val visible = mutableStateOf(true)
        try {
            ui.runOnIdle {
                check(!app.running)
                app.configure(Setup("vpn"))
                app.reviewedCapturePermissions = false
                app.configureFloatingControls(true)
                ui.activity.setContent {
                    WorkspaceTheme(Appearance.LIGHT) {
                        if (visible.value) CapturePermissionSheet(app, { visible.value = false }) { continued = true }
                    }
                }
            }
            if (vpnConsent(app) != VpnConsent.GRANTED) {
                ui.onNodeWithText(uiText(R.string.local_vpn_permission)).assertHasClickAction()
                ui.onNodeWithText(uiText(R.string.capture_authorize_vpn)).assertIsEnabled()
                ui.onNodeWithText(uiText(R.string.capture_skip_and_start)).assertDoesNotExist()
            }
            val notificationRow = ui.onNodeWithText(uiText(R.string.capture_notifications))
            val channelBlocked = notifications.getNotificationChannel(CAPTURE_CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE
            if (allowed && !channelBlocked) notificationRow.assertExists().assertHasNoClickAction()
            else notificationRow.assertHasClickAction()
            ui.onNodeWithText(uiText(R.string.background_activity)).assertDoesNotExist()
            ui.onNodeWithContentDescription(uiText(R.string.floating_controls)).assertDoesNotExist()
            ui.onNodeWithText(uiText(R.string.overlay_permission_required)).assertDoesNotExist()
            val permission = ui.onNodeWithText(uiText(R.string.overlay_permission))
            if (overlay) {
                permission.assertExists().assertHasNoClickAction()
            } else {
                assertTrue(app.needsCapturePermissionReview())
                permission.assertHasClickAction()
            }
            ui.onNodeWithContentDescription(uiText(R.string.close)).performClick()
            ui.onNodeWithText(uiText(R.string.capture_permissions)).assertDoesNotExist()
            ui.runOnIdle {
                assertFalse(continued)
                assertFalse(app.reviewedCapturePermissions)
                assertTrue(app.floatingControls)
                app.configure(Setup("ecapture", autoObserver = false))
                app.configureFloatingControls(false)
                visible.value = true
            }
            ui.onNodeWithText(uiText(R.string.local_vpn_permission)).assertDoesNotExist()
            permission.assertDoesNotExist()
            ui.onNodeWithText(uiText(R.string.capture_authorize_overlay)).assertDoesNotExist()
            ui.runOnIdle { app.configureFloatingControls(true) }
            permission.assertExists()
            val action = if (app.needsCapturePermissionReview()) R.string.capture_skip_and_start else R.string.start_capture
            ui.onNodeWithText(uiText(action)).performClick()
            ui.runOnIdle {
                assertTrue(continued)
                assertTrue(app.reviewedCapturePermissions)
                assertFalse(app.needsCapturePermissionReview())
                assertTrue(app.floatingControls)
                assertEquals(overlay, Settings.canDrawOverlays(app))
                assertEquals(allowed, notifications.areNotificationsEnabled())
                assertEquals(vpn, app.hasVpn)
                assertFalse(app.running)
            }
        } finally {
            ui.runOnIdle {
                app.configure(setup)
                app.configureFloatingControls(enabled)
                app.reviewedCapturePermissions = reviewed
            }
        }
    }
}
