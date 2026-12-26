package dev.axiomcap

import android.app.KeyguardManager
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.os.BatteryManager
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock.elapsedRealtime
import android.os.SystemClock.uptimeMillis
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.*
import org.json.JSONArray
import org.junit.Test

private const val TARGET = "dev.netlab.phase7"

class CaptureTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as CapApp
    private val args = InstrumentationRegistry.getArguments()
    private val run = args.getString("run")!!
    private val mode = args.getString("mode")!!
    private val remote = app.remote
    private val battery = app.getSystemService(BatteryManager::class.java)
    private val power = app.getSystemService(PowerManager::class.java)
    private val keyguard = app.getSystemService(KeyguardManager::class.java)
    private val directory = File(app.cacheDir, run)
    private var computer: String? = null

    private fun sample(): Json {
        val status = Bridge.invoke("recordStatus")
        val supply = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        return json("at" to elapsedRealtime(), "uptime" to uptimeMillis(),
            "cpu" to Process.getElapsedCpuTime(), "pss" to Debug.getPss(),
            "artGc" to Debug.getRuntimeStat("art.gc.gc-count")?.toLong(), "goGc" to status.getLong("GoGCCycles"),
            "pending" to status.getLong("PendingBytes"), "interactive" to power.isInteractive,
            "locked" to keyguard.isKeyguardLocked, "idle" to power.isDeviceIdleMode,
            "plugged" to supply?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1),
            "charging" to battery.isCharging, "percent" to battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY),
            "charge" to battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER))
    }

    private suspend fun until(test: () -> Boolean) {
        withTimeout(15_000) { while (!test()) delay(25) }
    }

    private suspend fun prepare() {
        check(!app.running && !app.hasVpn && VpnService.prepare(app) == null)
        val activity = workspace(app)
        until { app.plugins.loaded && !app.plugins.busy }
        withContext(Dispatchers.Main) {
            app.configure(Setup(target = TARGET))
            check(app.setup.target == TARGET && app.setup.backend == "vpn" && !app.setup.https)
            if (mode == "guard") {
                app.configureGuard(TARGET)
                app.capture.start("guard")
            }
        }
        if (mode == "guard") {
            until { !app.busy }
            check(app.guarding && app.guardTarget == TARGET) { app.message }
        }
        if (mode != "headless") {
            withContext(Dispatchers.Main) { app.capture.start("debug", confirmed = true) }
            until { !app.busy }
            check(app.debug && app.captureSetup.target == TARGET) { app.message }
        }
        if (mode == "mutate") {
            withContext(Dispatchers.Main) {
                check(app.update(json("Action" to "request", "Enabled" to true, "Path" to "/phase7/$run/0",
                    "Method" to "GET", "CaptureSession" to app.session)))
            }
        }
        if (mode != "off") {
            withContext(Dispatchers.Main) {
                remote.standby.configure(true)
                if (args.getString("lan") == "true") remote.startLan() else remote.start()
            }
            until { !remote.busy }
            check(remote.state.port > 0) { remote.issue }
            until { remote.standby.active }
        }
        withContext(Dispatchers.Main) { activity.finish() }
        until { activity.isDestroyed }
        val s = remote.state
        directory.publish("ready", json("port" to s.port, "lan" to s.lan, "session" to app.session))
    }

    // Only the isolated test APK accepts this comparison over run-as.
    private suspend fun approve(code: String) {
        require(computer == null && code.matches(Regex("[0-9]{6}")))
        withContext(Dispatchers.Main) { remote.refresh() }
        val peer = remote.state.peers.single { it.pending && it.code == code }
        withContext(Dispatchers.Main) { remote.approve(peer) }
        until { !remote.busy }
        check(remote.issue.isEmpty()) { remote.issue }
        computer = peer.id
    }

    private suspend fun collect(): JSONArray {
        val input = File(directory, "request")
        val samples = JSONArray()
        var measuring = false
        var next = 0L
        while (true) {
            if (input.exists()) {
                val cmd = input.readText().trim().split(" ")
                input.delete()
                when (cmd.first()) {
                    "approve" -> approve(cmd[1])
                    "begin" -> measuring = true
                    "stop" -> break
                    else -> error("invalid test command")
                }
                directory.publish("ack", json("command" to cmd.joinToString(" ")))
            }
            if (measuring && elapsedRealtime() >= next) {
                samples.put(sample())
                next = elapsedRealtime() + 5000
            }
            delay(if (measuring && mode != "mutate") 250 else 50)
        }
        return samples.put(sample())
    }

    private suspend fun finish(samples: JSONArray) {
        if (mode == "headless") {
            check(!app.running && !app.busy && app.captureSetup.target == TARGET)
            check(app.setup.target == TARGET)
        }
        val session = app.session
        val snapshot = Bridge.invoke("snapshot")
        val live = snapshot.getJSONArray("Rows").objects().filter { it.str("Session") == session }
        val start = elapsedRealtime()
        if (mode != "headless") withContext(Dispatchers.Main) { app.stop() }
        until { !app.busy && !app.debug }
        val stopped = elapsedRealtime() - start
        if (mode == "guard") check(app.guarding && app.guardTarget == TARGET)
        until { !Bridge.invoke("recordStatus").optBoolean("Closing") }
        val sealed = elapsedRealtime() - start
        val status = Bridge.invoke("recordStatus")
        check(status.str("ID") == session)
        val rows = JSONArray()
        val root = app.recordings.root
        while (rows.length() < status.getInt("Count")) {
            val page = Bridge.invoke("recordPage", "Path" to root, "Session" to session, "Rev" to rows.length())
            check(!page.getBoolean("Partial") && page.getInt("Count") == status.getInt("Count"))
            val items = page.getJSONArray("Rows").objects()
            check(items.isNotEmpty())
            for (item in items) {
                val detail = Bridge.invoke("recordDetail", "Path" to root, "Session" to session,
                    "ID" to item.str("ID"), "Rev" to item.getLong("Offset"))
                check(!detail.getBoolean("Damaged"))
                val row = detail.getJSONObject("Row")
                val headers = row.optJSONObject("Request")?.optJSONObject("Headers")
                val id = headers?.keys()?.asSequence()?.firstOrNull { it.equals("X-NetLab-Id", ignoreCase = true) }
                rows.put(json("record" to row.str("ID"), "path" to row.str("Path"), "code" to row.optInt("Code"),
                    "id" to id?.let { headers.getJSONArray(it).getString(0) }, "app" to row.str("App"), "ip" to row.str("IP"),
                    "ms" to row.getLong("Duration"), "parent" to row.str("Parent"), "state" to row.str("State")))
            }
        }
        val result = json("samples" to samples, "stop" to stopped, "seal" to sealed, "status" to status,
            "guard" to app.guarding, "dropped" to snapshot.getInt("CaptureDropped"), "rows" to rows,
            "live" to JSONArray(live.map { json("record" to it.str("ID"), "path" to it.str("Path")) }),
            "audit" to Bridge.invoke("remoteStatus").optJSONArray("audit"))
        directory.publish("result", result)
    }

    @Test fun capture() = runBlocking {
        check(app.packageName == "dev.axiomcap.phase7" && run.matches(Regex("[0-9a-f]{12}")))
        check(mode in setOf("off", "standby", "live", "history", "slow", "mutate", "guard", "headless"))
        check(directory.mkdir())
        try {
            prepare()
            val samples = withTimeout(28 * 60_000L) { collect() }
            finish(samples)
        } finally {
            computer?.let { Bridge.invoke("remoteRevoke", "ID" to it) }
            withContext(Dispatchers.Main) {
                remote.stop()
                if (app.running) app.capture.stop(confirmed = true)
            }
            until { !app.busy && !remote.standby.active && remote.state.port == 0 }
            if (app.guarding) withContext(Dispatchers.Main) { app.stop() }
            until { !app.running && !app.busy }
        }
        Unit
    }
}
