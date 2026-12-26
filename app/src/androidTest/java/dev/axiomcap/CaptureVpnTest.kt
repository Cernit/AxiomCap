package dev.axiomcap

import android.app.NotificationManager
import android.net.VpnService
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

// Opt in only on an isolated device with NetLab installed. The tests do
// not accept an Android permission dialog or change the VPN permission.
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
        val pc = RemoteComputer()
        try {
            ui.runOnIdle {
                app.configure(target)
            }
            val port = startTestRemote(app)
            pc.pair(port)
            val preflight = pc.post(port, "capture_preflight")
            assertFalse(preflight.getBoolean("ready"))
            assertEquals("vpn_permission_required", preflight.str("blocker"))
            val request = json("operationId" to java.util.UUID.randomUUID().toString())
            pc.post(port, "capture_start", request)
            val result = pc.await(port, "operations_get", request) { it.str("state") != "pending" }
            assertEquals("vpn_permission_required", result.str("blocker"))
            assertEquals("failed", result.str("state"))
            assertFalse(app.running || app.busy)
            assertNull(app.capture.service)
            check(VpnService.prepare(app) != null)
            ui.runOnIdle {
                app.capture.start("debug")
            }
            ui.waitUntil(8000) { !app.busy }
            assertFalse(app.running)
            assertNull(app.capture.service)
            assertEquals(previous, app.session)
            assertFalse(Bridge.invoke("capture_status").getBoolean("switching"))
        } finally {
            pc.revoke()
            Bridge.invoke("remoteStop")
            ui.runOnIdle { app.configure(original) }
        }
    }

    @Test fun savedVpnStartsWithWorkspaceClosed() {
        isolated("allowed")
        val app = this.app
        check(VpnService.prepare(app) == null)
        val original = app.setup
        val previous = app.session
        val host = app.remote.standby
        val enabled = host.enabled
        val pc = RemoteComputer()
        var session = ""
        try {
            ui.runOnIdle {
                app.configure(target.copy(backend = Backend.ROOT_PROXY.id))
                host.configure(true)
                app.remote.start()
            }
            ui.waitUntil(8000) { !app.remote.busy && host.active && app.remote.state.port != 0 }
            val port = app.remote.state.port
            pc.pair(port)
            ui.activityRule.scenario.close()
            fun backend() = pc.post(port, "config_get", json("domain" to "backend"))
            fun control(action: String, args: Json): Json {
                val key = json("operationId" to java.util.UUID.randomUUID().toString())
                pc.post(port, action, args.put("operationId", key.str("operationId")))
                val result = pc.await(port, "operations_get", key) { it.str("state") != "pending" }
                assertEquals(result.toString(), "succeeded", result.str("state"))
                return result.getJSONObject("status")
            }
            // Change only the saved backend with the workspace closed. Neither
            // preview nor preflight may launch the previous Root backend.
            val saved = pc.post(port, "config_get").getString("savedRevision")
            val initial = backend().getString("savedRevision")
            val preview = pc.post(port, "config_preview", json(
                "domain" to "backend", "expectedRevision" to initial, "patch" to json("backend" to "vpn")))
            val confirmation = preview.getJSONObject("change").getString("confirmationId")
            val before = pc.post(port, "capture_preflight")
            assertEquals("tproxy", before.str("backend"))
            assertTrue(before.getBoolean("rootCheckOnStart"))
            assertFalse(before.getJSONObject("status").getBoolean("workspaceVisible"))
            assertEquals(initial, backend().getString("savedRevision"))
            pc.post(port, "config_apply", json("expectedRevision" to initial, "confirmationId" to confirmation))
            val updated = pc.await(port, "config_get", json("domain" to "backend")) {
                val change = it.getJSONObject("change")
                change.str("confirmationId") == confirmation && change.str("state") == "saved"
            }
            val revision = updated.getString("savedRevision")
            assertNotEquals(initial, revision)
            assertEquals("vpn", updated.getJSONObject("config").str("backend"))
            assertNull(app.capture.service)
            assertFalse(app.running || app.hasRootSession())
            val ready = pc.post(port, "capture_preflight")
            assertTrue(ready.toString(), ready.getBoolean("ready"))
            assertEquals("vpn", ready.str("backend"))
            assertEquals(target.target, ready.str("packageName"))
            assertFalse(ready.optBoolean("rootCheckOnStart"))
            val started = control("capture_start", json())
            session = started.getString("sessionId")
            assertFalse(started.getBoolean("workspaceVisible"))
            assertEquals("vpn", started.str("backend"))
            assertEquals(target.target, started.str("packageName"))
            assertEquals(app.setup, app.captureSetup)
            assertFalse(app.hasRootSession())
            assertEquals(app.setup.https, app.config("debug").getBoolean("HTTPS"))
            assertEquals(target.apps, app.setup.apps)
            val stopped = control("capture_stop", json("sessionId" to session))
            assertFalse(stopped.getBoolean("workspaceVisible"))
            assertEquals("off", stopped.str("mode"))
            assertEquals(revision, backend().str("savedRevision"))
            assertEquals(saved, pc.post(port, "config_get").str("savedRevision"))
        } finally {
            pc.revoke()
            Bridge.invoke("remoteStop")
            runBlocking(Dispatchers.Main) {
                app.remote.refresh()
                host.configure(enabled)
                if (app.running) app.capture.shutdown()
            }
            ui.waitUntil(8000) { !app.busy && !Bridge.invoke("recordStatus").optBoolean("Closing") }
            runBlocking(Dispatchers.Main) {
                app.configure(original)
                app.session = previous
                if (session.isNotEmpty()) app.remove(session)
            }
        }
    }

    @Test fun missingRootRuntimeIsNotAGrantDenial() {
        isolated("missingRoot")
        check(!RootProxy.hasSuBinary())
        val original = app.setup
        val previous = app.session
        val pc = RemoteComputer()
        try {
            ui.waitUntil(8000) { app.plugins.loaded && !app.plugins.busy }
            ui.runOnIdle { app.configure(target.copy(backend = Backend.ROOT_PROXY.id)) }
            val port = startTestRemote(app)
            pc.pair(port)
            val check = pc.post(port, "capture_preflight")
            assertTrue(check.toString(), check.getBoolean("ready"))
            assertTrue(check.getBoolean("rootCheckOnStart"))
            assertEquals("tproxy", check.str("backend"))
            assertNull(app.capture.service)
            val key = json("operationId" to java.util.UUID.randomUUID().toString())
            pc.post(port, "capture_start", key)
            val failed = pc.await(port, "operations_get", key) { it.str("state") != "pending" }
            assertEquals("failed", failed.str("state"))
            assertEquals("root_unavailable", failed.str("blocker"))
            assertFalse(app.running || app.busy || app.hasRootSession())
            assertNull(app.capture.service)
            assertEquals(previous, app.session)
            assertEquals("tproxy", app.setup.backend)
        } finally {
            pc.revoke()
            Bridge.invoke("remoteStop")
            ui.runOnIdle { if (app.running) app.capture.shutdown() }
            ui.waitUntil(8000) { !app.busy }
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
