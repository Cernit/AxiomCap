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

    private val pc by lazy { RemoteComputer(remote.state.lan.substringBefore('/')) }

    private fun page(shop: String) = json("sessionId" to shop, "source" to "closedHistory", "limit" to 1)

    private fun credentials(shop: String): Json {
        val state = remote.state
        val cursor = pc.post(state.port, "records_list", page(shop)).getString("nextCursor")
        return json("shop" to shop, "computer" to pc.id, "cursor" to cursor, "key" to RemoteIdentity.encoded)
    }

    private suspend fun checkNewWindow(previous: Json) {
        open()
        val next = remote.state
        val id = previous.getString("computer")
        check(RemoteIdentity.encoded == previous.str("key") && next.peers.any { it.id == id && !it.pending })
        // This process no longer has the first ephemeral client private key.
        // Even the same IP and display name must not restore a lost key.
        pc.post(next.port, "capabilities", status = 401)
        Bridge.invoke("remoteRevoke", "ID" to id)
        pc.pair(next.port)
        val shop = previous.getString("shop")
        val args = page(shop).put("cursor", previous.getString("cursor"))
        check(pc.post(next.port, "records_list", args, 409).str("error") == "cursor_expired")
        pc.post(next.port, "records_list", page(shop))
        pc.revoke()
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
                pc.pair(remote.state.port)
                val snapshot = credentials(shop).put("pid", Process.myPid())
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
            val deadline = elapsed + 1_800_000L
            pc.pair(first.port)
            suspend fun call(op: String, args: Json = json()) = pc.post(first.port, op, args)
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
            waitForTime(maxOf(deadline + 1000, activeAt + interval))
            checkState("after-30-minutes", true)
            check(remote.state.window == first.window && remote.standby.active)
            check(app.debug && app.session == second && Bridge.invoke("health").getBoolean("Healthy"))
            val previous = credentials(shop)
            withContext(Dispatchers.Main) { remote.stop() }
            until { !remote.standby.active && remote.state.port == 0 }
            check(app.debug && app.session == second && notifications.activeNotifications.any { it.id == 41 })
            open()
            val next = remote.state
            check(next.window != first.window && next.peers.any { it.id == pc.id })
            val args = page(shop).put("cursor", previous.getString("cursor"))
            check(pc.post(next.port, "records_list", args, 409).str("error") == "cursor_expired")
            mark("paired client retained, old cursor rejected")
        } catch (t: Throwable) {
            mark("failure $t ${remote.issue} ${remote.standby.issue} ${app.message}")
            throw t
        } finally {
            pc.revoke()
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
