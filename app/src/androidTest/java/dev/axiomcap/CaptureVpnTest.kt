package dev.axiomcap

import android.app.NotificationManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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

    // Opt in on a disposable emulator with dual-stack Wi-Fi and IPv4 mobile
    // data. Only the isolated NetLab UID is in scope. No traffic is generated.
    @Test fun vpnTracksIpv6AcrossNetworkChanges() {
        isolated("routes")
        check(Build.HARDWARE == "ranchu" && VpnService.prepare(app) == null)
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        fun shell(command: String) =
            ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
                .bufferedReader().use { it.readText() }
        fun wifi(enabled: Boolean) {
            shell(if (enabled) "svc wifi enable" else "svc wifi disable")
            // An offline emulator may decline to auto-join its virtual AP.
            if (enabled) {
                ui.waitUntil(8000) { shell("cmd wifi status").contains("Wifi is enabled") }
                shell("cmd wifi connect-network AndroidWifi open")
            }
        }
        val cm = app.connectivity
        fun upstream(ipv6: Boolean): Boolean {
            val network = cm.activeNetwork ?: return false
            val transport = if (ipv6) NetworkCapabilities.TRANSPORT_WIFI else NetworkCapabilities.TRANSPORT_CELLULAR
            return cm.getNetworkCapabilities(network)?.hasTransport(transport) == true &&
                cm.getLinkProperties(network)?.supportsVpnIpv6() == ipv6
        }
        @Suppress("DEPRECATION")
        fun vpnMatches(ipv6: Boolean) = cm.allNetworks.any { network ->
            val link = cm.getLinkProperties(network) ?: return@any false
            link.linkAddresses.any { it.address.hostAddress == "10.193.0.1" } &&
                link.linkAddresses.any { it.address is java.net.Inet6Address && !it.address.isLinkLocalAddress } == ipv6 &&
                link.routes.any { it.isDefaultRoute && it.destination.address is java.net.Inet6Address } == ipv6
        }
        ui.waitUntil(15000) { app.plugins.loaded && !app.busy && upstream(true) }
        val original = app.setup
        val previous = app.session
        var session = ""
        try {
            wifi(false)
            ui.waitUntil(20000) { upstream(false) }
            ui.runOnIdle {
                app.configure(target)
                app.capture.start()
            }
            ui.waitUntil(10000) { !app.busy }
            assertTrue(app.message, app.debug)
            session = app.session
            ui.waitUntil(10000) { vpnMatches(false) }
            for (ipv6 in listOf(true, false)) {
                wifi(ipv6)
                ui.waitUntil(30000) { upstream(ipv6) && vpnMatches(ipv6) }
                assertEquals(session, app.session)
                val health = Bridge.invoke("health")
                assertTrue(health.getBoolean("Healthy"))
                assertEquals(session, health.getJSONObject("Recording").str("ID"))
            }
        } finally {
            ui.runOnIdle { if (app.running) app.capture.shutdown() }
            wifi(true)
            ui.waitUntil(8000) { !app.busy && !Bridge.invoke("recordStatus").optBoolean("Closing") }
            ui.runOnIdle {
                app.configure(original)
                app.session = previous
                if (session.isNotEmpty()) app.remove(session)
            }
        }
    }

    // Isolated emulator only. The test helper talks exclusively to the
    // host loopback echo servers. Neither the VPN grant nor UID is changed.
    @Test fun contentWithoutPackets() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("contentVpn") == "yes")
        check(VpnService.prepare(app) == null && !app.running && !app.hasVpn)
        val config = Setup("vpn", target = "com.android.shell")
        assertEquals(mapOf("com.android.shell" to 2000), app.targetUids(config.apps))
        val original = app.setup
        val previous = app.session
        var session = ""
        fun show(label: String): SemanticsNodeInteraction {
            ui.waitUntil(8000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
            return ui.onNodeWithText(label)
        }
        try {
            ui.waitUntil(8000) { app.plugins.loaded && !app.busy }
            ui.runOnIdle {
                app.configure(config)
                app.setPacketRecording(false)
                app.capture.start()
            }
            ui.waitUntil(8000) { !app.busy }
            assertTrue(app.message, app.debug)
            session = app.session
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
                .bufferedReader().use { it.readText().trim() }
            // The VPN service can finish before Android has switched the test
            // UID to its new route. Only open the test socket once it is in scope.
            ui.waitUntil(8000) { shell("ip route get 10.0.2.2").contains("src 10.193.0.1 ") }
            val result = shell("/data/local/tmp/axiomcap-h3 echo")
            assertEquals("OK", result)
            ui.waitUntil(8000) { (app.recordingStatus?.payloadCount ?: 0L) >= 18 }
            assertNull(app.recordingStatus?.packets)
            val echo = app.rows.filter { it.str("Session") == session && it.str("IP") == "10.0.2.2" }
            val tcp = echo.single { it.str("Transport") == "TCP" }
            val udp = echo.single { it.str("Transport") == "UDP" && it.optInt("Port") == 18881 }
            ui.runOnIdle { app.selected = tcp.str("ID") }
            show("查看双向内容").performScrollTo().performClick()
            show("上行 17 B").performClick()
            show("保存整条上行流").assertExists()
            show("文本").performClick()
            show("axiom-stream-2026").assertExists()
            ui.onNodeWithText("下行").performClick()
            show("保存整条下行流").assertExists()
            show("文本").performClick()
            show("axiom-stream-2026").assertExists()
            ui.runOnIdle {
                app.selected = ""
                app.capture.stop(confirmed = true)
            }
            ui.waitUntil(8000) { !app.busy && !app.running && app.recordingStatus?.closing == false }
            val index = runBlocking { app.recordings.read("recordPage", session) }
                .getJSONArray("Rows").objects().single { it.str("ID") == udp.str("ID") }
            ui.runOnIdle {
                ui.activity.setContent { MaterialTheme { RecordingDetail(app, session, index) {} } }
            }
            show("查看双向内容").performScrollTo().performClick()
            show("UDP 数据报").assertExists()
            show("#1").performClick()
            show("数据报 #1").assertExists()
            show("Hex / ASCII").assertExists()
            ui.onNodeWithText("下一条").performClick()
            show("数据报 #2").assertExists()
            show("下行").assertExists()
            ui.onNodeWithText("下一条").performClick()
            show("数据报 #3").assertExists()
            ui.waitUntil(8000) { ui.onAllNodesWithText("1350 B").fetchSemanticsNodes().isNotEmpty() }
        } finally {
            ui.runOnIdle { if (app.running) app.capture.shutdown() }
            ui.waitUntil(8000) { !app.busy && !Bridge.invoke("recordStatus").optBoolean("Closing") }
            ui.runOnIdle {
                app.selected = ""
                app.configure(original)
                app.session = previous
                if (session.isNotEmpty()) app.remove(session)
            }
        }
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
                app.capture.start()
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

    @Test fun notificationActionsStayBoundToTheirCapture() {
        isolated("allowed")
        check(VpnService.prepare(app) == null)
        val original = app.setup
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
                app.capture.start()
            }
            waitMode("debug")
            sessions.add(app.session)
        }
        try {
            debug()
            val notifications = app.getSystemService(NotificationManager::class.java)
            fun actions() = notifications.activeNotifications.firstOrNull { it.id == 41 }?.notification?.actions
            ui.waitUntil(5000) { actions()?.size == 2 }
            val mark = actions()!!.first().actionIntent
            val stop = actions()!!.last().actionIntent
            mark.send()
            ui.waitUntil(5000) { app.moments[app.session]?.size == 1 }
            stop.send()
            waitMode("off")
            debug()
            // Delivery from the previous notification must not affect this session.
            mark.send()
            stop.send()
            ui.waitForIdle()
            assertTrue(app.debug)
            assertTrue(app.moments[app.session].isNullOrEmpty())
            ui.runOnIdle { app.capture.service!!.onRevoke() }
            waitMode("off")
            assertNull(app.capture.service)
        } finally {
            ui.runOnIdle { if (app.running) app.capture.shutdown() }
            ui.waitUntil(8000) { !app.busy && !Bridge.invoke("recordStatus").optBoolean("Closing") }
            ui.runOnIdle {
                app.configure(original)
                app.session = previous
                sessions.forEach { app.remove(it) }
            }
        }
    }
}
