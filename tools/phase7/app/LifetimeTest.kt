package dev.axiomcap

import android.app.KeyguardManager
import android.app.NotificationManager
import android.net.VpnService
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import org.junit.Test

// Only included in the isolated test APK. No shortened Go timers or mock VPN.
class LifetimeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as CapApp
    private val remote = app.remote
    private val power = app.getSystemService(PowerManager::class.java)
    private val keyguard = app.getSystemService(KeyguardManager::class.java)
    private val notifications = app.getSystemService(NotificationManager::class.java)
    private val log = File(app.cacheDir, "lifetime")
    private val started = SystemClock.elapsedRealtime()
    private val elapsed get() = SystemClock.elapsedRealtime() - started

    private fun mark(event: String) {
        val notices = notifications.activeNotifications.map { it.id }.sorted()
        log.appendText("$elapsed $event notices=$notices interactive=${power.isInteractive} locked=${keyguard.isKeyguardLocked} idle=${power.isDeviceIdleMode} " +
            "exempt=${power.isIgnoringBatteryOptimizations(app.packageName)} vpn=${VpnService.prepare(app) == null}\n")
    }

    private suspend fun until(condition: () -> Boolean) {
        withTimeout(15_000) { while (!condition()) delay(100) }
    }

    private suspend fun waitForTime(target: Long) {
        // Handler delays count uptime. Recheck elapsed realtime after suspend.
        while (elapsed < target) delay(minOf(5000, target - elapsed))
    }

    private suspend fun open() {
        withContext(Dispatchers.Main) { remote.startLan() }
        until { !remote.busy }
        check(remote.state.port != 0) { remote.issue }
        until { remote.standby.active }
        check(remote.state.lan.isNotEmpty()) { remote.issue }
    }

    private suspend fun authorize(id: String, profile: String = ""): String {
        val pair = postLan(remote.state)
        withContext(Dispatchers.Main) { remote.refresh() }
        val peer = remote.state.peers.single { it.client == "web" && it.code == pair.getString("code") }
        val controls = if (profile.isEmpty()) emptySet() else setOf("capture_start", "capture_stop")
        withContext(Dispatchers.Main) { remote.approve(peer, setOf(id), true, emptySet(), emptySet(), controls, profile) }
        until { !remote.busy }
        check(remote.issue.isEmpty()) { remote.issue }
        return pair.getString("token")
    }

    private fun page(shop: String) = json("sessionId" to shop, "source" to "closedHistory", "limit" to 1)

    private suspend fun credentials(shop: String, token: String): Json {
        val state = remote.state
        val old = postLan(state, args = json("client" to "mcp"), web = false).getString("token")
        check(postLan(state, old, web = false).str("error") == "needs_device_action")
        val cursor = postLan(state, token, "records_list", page(shop)).getString("nextCursor")
        return json("shop" to shop, "token" to token, "old" to old, "cursor" to cursor, "pin" to state.pin)
    }

    private suspend fun checkNewWindow(previous: Json) {
        open()
        val next = remote.state
        check(next.pin != previous.getString("pin") && next.peers.isEmpty())
        check(postLan(next, previous.getString("token")).str("error") == "unauthorized")
        check(postLan(next, previous.getString("old"), web = false).str("error") == "unauthorized")
        val shop = previous.getString("shop")
        val fresh = authorize(shop)
        val args = page(shop).put("cursor", previous.getString("cursor"))
        check(postLan(next, fresh, "records_list", args).str("error") == "cursor_expired")
    }

    // The test runner intentionally dies in the first invocation. A second
    // invocation checks a fresh process against the same closed HAR session.
    @Test fun processRestart() = runBlocking {
        check(app.packageName == "dev.axiomcap.phase7" && !app.running && !app.hasVpn)
        val args = InstrumentationRegistry.getArguments()
        val step = args.getString("restart")
        check(step in setOf("kill", "revoke", "verify"))
        // A physical test device can opt in to losing this isolated process.
        // Permission changes remain confined to disposable emulators.
        check(Build.HARDWARE in setOf("ranchu", "goldfish") ||
            (step != "revoke" && args.getString("isolatedDevice") == "true"))
        val file = File(app.cacheDir, "restart")
        val activity = workspace(app)
        try {
            check(Bridge.invoke("remoteStatus").getInt("port") == 0 && !remote.standby.active)
            check(notifications.activeNotifications.none { it.id == 42 })
            withContext(Dispatchers.Main) { remote.standby.configure(true) }
            if (step == "verify") {
                val previous = Json(file.readText())
                check(file.delete() && previous.getInt("pid") != Process.myPid())
                checkNewWindow(previous)
            } else {
                check(!file.exists() && app.lanAllowed())
                val preview = app.readSessionFile(SessionFormat.HAR, null)
                val shop = app.readSessionFile(SessionFormat.HAR, null, preview).getString("Session")
                open()
                val snapshot = credentials(shop, authorize(shop)).put("pid", Process.myPid())
                withContext(Dispatchers.Main) { activity.finish() }
                until { activity.isDestroyed }
                file.writeText(snapshot.toString())
                if (step == "kill") Process.killProcess(Process.myPid())
                else {
                    check(Build.VERSION.SDK_INT >= 37)
                    shell("pm revoke dev.axiomcap.phase7 android.permission.ACCESS_LOCAL_NETWORK")
                    delay(5000)
                }
                error("expected process termination")
            }
        } finally {
            withContext(Dispatchers.Main) { remote.stop(); activity.finish() }
            until { remote.state.port == 0 && !remote.standby.active }
        }
        Unit
    }

    @Test fun realDeadline() = runBlocking {
        check(app.packageName == "dev.axiomcap.phase7" && !app.running && !app.hasVpn)
        check(InstrumentationRegistry.getArguments().getString("lifetime") == "true")
        check(VpnService.prepare(app) == null)
        log.writeText("")
        val activity = workspace(app)
        try {
            val preview = app.readSessionFile(SessionFormat.HAR, null)
            val shop = app.readSessionFile(SessionFormat.HAR, null, preview).getString("Session")
            until { app.plugins.loaded && !app.plugins.busy }
            withContext(Dispatchers.Main) {
                app.configure(Setup(target = "dev.netlab.phase7"))
                check(app.setup.target == "dev.netlab.phase7")
                remote.standby.configure(true)
            }
            open()
            val first = remote.state
            val deadline = first.expiresMs - System.currentTimeMillis() + elapsed
            check(deadline - elapsed in 1_790_000..1_800_000)
            val token = authorize(shop, withContext(Dispatchers.Main) { app.capture.savedProfile().also { check(it.isNotEmpty()) } })
            suspend fun call(op: String, args: Json = json()) = postLan(first, token, op, args)
            suspend fun checkState(phase: String, running: Boolean) {
                val s = call("capture_status")
                mark("$phase running=${s.str("mode")} requiresWorkspace=${s.optBoolean("startRequiresWorkspace")}")
                check(!s.getBoolean("workspaceVisible") && s.getBoolean("standby") && s.getBoolean("running") == running)
                check(notifications.activeNotifications.map { it.id }.containsAll(if (running) listOf(41, 42) else listOf(42)))
            }
            suspend fun control(action: String): Json {
                val key = json("operationId" to UUID.randomUUID().toString())
                val request = if (action == "capture_stop") key.copy().put("sessionId", app.session) else key
                var result = call(action, request)
                withTimeout(15_000) {
                    while (result.str("state") == "pending") {
                        delay(100)
                        result = call("operations_get", key)
                    }
                }
                mark("$action ${result.str("state")} ${result.str("error")}")
                check(result.str("state") == "succeeded") { "$result ${app.message}" }
                return result
            }
            withContext(Dispatchers.Main) { activity.finish() }
            mark("ready deadline=$deadline")
            shell("input keyevent KEYCODE_SLEEP")
            val interval = 600_000L
            val sleepAt = elapsed
            delay(1500)
            checkState("closed", false)
            waitForTime(sleepAt + interval)
            checkState("idle10", false)
            control("capture_start")
            val session = app.session
            checkState("first", true)
            control("capture_stop")
            until { !app.busy && !app.hasVpn }
            checkState("stopped", false)
            waitForTime(elapsed + interval)
            checkState("stopped10", false)
            control("capture_start")
            check(app.session != session)
            val second = app.session
            val activeAt = elapsed
            checkState("second", true)
            val mcp = json("client" to "mcp")
            check(postLan(first, args = mcp, web = false).str("error") == "pairing_closed")
            waitForTime(deadline - 110_000)
            withContext(Dispatchers.Main) { remote.openPairing() }
            until { !remote.busy }
            check(remote.state.expiresMs == first.expiresMs && remote.state.pairUntilMs == first.expiresMs)
            mark("pairing reopened")
            waitForTime(deadline - 30_000)
            val previous = credentials(shop, token)
            checkState("before-expiry", true)
            waitForTime(deadline + 1000)
            mark("deadline standby=${remote.standby.active} port=${remote.state.port}")
            until { !remote.standby.active && remote.state.port == 0 }
            check(Bridge.invoke("remoteStatus").getInt("port") == 0)
            waitForTime(activeAt + interval)
            check(app.debug && app.session == second && Bridge.invoke("health").getBoolean("Healthy"))
            check(notifications.activeNotifications.any { it.id == 41 })
            check(notifications.activeNotifications.none { it.id == 42 })
            mark("active10")
            checkNewWindow(previous)
            mark("old credentials and cursor rejected")
        } catch (t: Throwable) {
            mark("failure $t ${remote.issue} ${remote.standby.issue} ${app.message}")
            throw t
        } finally {
            withContext(Dispatchers.Main) {
                remote.stop()
                if (app.running) app.stop()
            }
            until { !app.running && !app.busy && !remote.standby.active }
            withContext(Dispatchers.Main) { activity.finish() }
            mark("cleaned")
        }
        Unit
    }
}
