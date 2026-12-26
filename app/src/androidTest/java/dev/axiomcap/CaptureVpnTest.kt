package dev.axiomcap

import android.app.NotificationManager
import android.net.VpnService
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.net.InetAddress
import java.net.ServerSocket
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

// Opt in only on an isolated device with NetLab installed. Neither test
// accepts an Android permission dialog or changes the VPN permission.
@RunWith(AndroidJUnit4::class)
class CaptureVpnTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as CapApp
    private val target = Setup("vpn", target = "dev.netlab")

    private fun isolated(mode: String) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("controlVpn") == mode)
        check(!app.running && !app.hasVpn && !app.unpin.config.enabled)
        app.targetUids(target.apps)
    }

    @Test fun cannotStartWithoutPermission() {
        isolated("denied")
        check(VpnService.prepare(app) != null)
        val original = app.setup
        val previous = app.session
        try {
            ui.runOnIdle {
                app.configure(target)
                app.capture.start("debug")
            }
            ui.waitUntil(8000) { !app.busy }
            assertFalse(app.running)
            assertNull(app.capture.service)
            assertEquals(previous, app.session)
            assertFalse(Bridge.invoke("capture_status").getBoolean("switching"))
        } finally {
            ui.runOnIdle { app.configure(original) }
        }
    }

    @Test fun guardSurvivesFailureAndReturnsAfterNotificationStop() {
        isolated("allowed")
        check(VpnService.prepare(app) == null)
        val original = app.setup
        val guard = app.guardTarget
        val previous = app.session
        val sessions = mutableSetOf<String>()
        fun status() = Bridge.invoke("capture_status")
        fun waitMode(mode: String) {
            ui.waitUntil(8000) { !app.busy && app.mode == mode }
            assertEquals(mode, status().str("mode"))
            assertEquals(mode != "off", status().getBoolean("running"))
        }
        fun debug() {
            ui.runOnIdle {
                app.configure(target)
                assertEquals("switch", app.capture.preview("debug"))
                app.capture.start("debug", confirmed = true)
            }
            waitMode("debug")
            sessions.add(app.session)
            assertTrue(status().getBoolean("resumeGuard"))
        }
        try {
            ui.runOnIdle {
                app.configureGuard("dev.netlab")
                app.configure(target)
                app.capture.start("guard")
            }
            waitMode("guard")
            val closed = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
            ui.runOnIdle {
                app.configure(Setup("ecapture", observerPort = closed, autoObserver = false))
                app.capture.start("debug", confirmed = true)
            }
            waitMode("guard")
            assertFalse(app.restoreFailed)
            assertEquals(previous, app.session)
            debug()
            val notifications = app.getSystemService(NotificationManager::class.java)
            fun actions() = notifications.activeNotifications.firstOrNull { it.id == 41 }?.notification?.actions
            ui.waitUntil(5000) { actions()?.size == 2 }
            val mark = actions()!!.first().actionIntent
            val stop = actions()!!.last().actionIntent
            mark.send()
            ui.waitUntil(5000) { app.moments[app.session]?.size == 1 }
            stop.send()
            waitMode("guard")
            assertFalse(app.resumeGuard || app.restoreFailed)
            debug()
            // Delivery from the previous notification must not affect this session.
            mark.send()
            stop.send()
            ui.waitForIdle()
            assertTrue(app.debug)
            assertTrue(app.moments[app.session].isNullOrEmpty())
            ui.runOnIdle { app.capture.service!!.onRevoke() }
            waitMode("off")
            assertTrue(status().getBoolean("restoreFailed"))
            assertNull(app.capture.service)
        } finally {
            ui.runOnIdle { if (app.running) app.capture.shutdown() }
            ui.waitUntil(8000) { !app.busy && !Bridge.invoke("recordStatus").optBoolean("Closing") }
            ui.runOnIdle {
                app.configure(original)
                app.configureGuard(guard)
                app.session = previous
                sessions.forEach { app.remove(it) }
            }
        }
    }
}
