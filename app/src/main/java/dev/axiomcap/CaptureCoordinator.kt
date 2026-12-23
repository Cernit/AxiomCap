package dev.axiomcap

import android.content.Intent
import android.net.VpnService
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray

internal class CapturePlan(data: Json) {
    val id = data.getString("ID")
    val action = data.getString("Action")
    val mode = data.str("Mode")
    val session = data.str("Session")
    val remote = data.getBoolean("Remote")
    val restoring = data.getBoolean("Restore")
    val fallback = data.getBoolean("Fallback")
}

// All requests, including service callbacks and the JNI wakeup, enter on
// the main thread. The engine owns the reservation and the terminal result.
internal class CaptureCoordinator(private val app: CapApp) {
    private var current: CapturePlan? = null
    private var launching: CapturePlan? = null
    private var preSynced = false
    private var closing = false
    private var workspaceVisible = false
    var service: CaptureService? = null

    fun visible(value: Boolean) {
        workspaceVisible = value
        Bridge.invoke("controlHost", "Device" to json("Visible" to value))
    }

    fun launchDenied(plan: CapturePlan) {
        if (plan.remote && plan.action == "capture_start" && !workspaceVisible) {
            app.remote.standby.restrictStart()
        }
    }

    // The only remotely selectable profile is the already saved next capture.
    // Do not start a root prompt, replace a VPN or enable device hooks remotely.
    fun savedProfile(): String {
        val setup = app.setup
        if (app.running || app.workspace.saving || !setup.apps.ready || setup.managed || setup.capabilities == Backend.ROOT_PROXY ||
            !app.plugins.loaded || app.plugins.busy || app.unpin.config.enabled && setup.capabilities.controlsTraffic
        ) return ""
        val plugins = app.plugins.enabled.map {
            json("digest" to it.pkg.digest, "scope" to it.scope, "values" to it.values, "network" to it.network)
        }
        val snapshot = json("config" to app.config("debug"), "plugins" to JSONArray(plugins),
            "certificate" to if (setup.https) app.certificate?.ca?.encoded else null)
        return android.util.Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(snapshot.toString().toByteArray()), android.util.Base64.NO_WRAP)
    }

    private fun action(next: String) = when (next) {
        "debug" -> "capture_start"
        "guard" -> "guard_start"
        else -> if (app.debug) "capture_stop" else "guard_stop"
    }

    private fun device(mode: String, remote: Boolean = false, preview: Boolean = false): Json {
        if (mode != "debug" && mode != "guard") return json()
        val backend = app.targetBackend(mode)
        val root = if (preview && mode == "guard" && backend == Backend.ROOT_PROXY) app.rootCheckFor(mode) else null
        return json(
            "Backend" to backend.id,
            "AppsReady" to (mode == "guard" || app.setup.apps.ready),
            "Managed" to app.setup.managed,
            "Extended" to app.setup.apps.extended,
            "RootReady" to (root?.fresh(app) == true && root.coverage?.complete == true && root.network?.note.isNullOrEmpty()),
            "VPNReady" to (!backend.requiresVpn || preview || VpnService.prepare(app) == null),
            "OtherVPN" to (backend.requiresVpn && (preview || remote) && app.hasVpn),
            "Profile" to if (remote && mode == "debug") savedProfile() else null,
        )
    }

    fun preview(next: String, confirmed: Boolean = false): String =
        Bridge.invoke("controlPreview", "Action" to action(next), "Confirmed" to confirmed,
            "Session" to if (app.debug) app.session else "", "Device" to device(next, preview = true)).str("Prompt")

    fun start(next: String, confirmed: Boolean = false) {
        if (next == "guard" && !app.guardTargetValid) {
            app.message = "防护范围无效，请重新选择应用。"
            return
        }
        if (next == "debug" || next == "guard") submit(action(next), confirmed = confirmed)
    }

    fun stop(confirmed: Boolean = false, session: String = app.session) {
        if (app.busy || !app.running || app.debug && session != app.session) return
        if (service == null && Bridge.invoke("capture_status").str("mode") == "off") {
            // The engine may already be down while Android still owns resources.
            shutdown()
        } else if (app.debug) submit("capture_stop", session, confirmed)
        else submit("guard_stop")
    }

    fun mark(label: String, session: String = app.session) =
        submit("capture_mark", session, label = label)?.optJSONObject("moment")?.asMoment()

    fun togglePause() =
        submit(if (app.capturePaused) "capture_resume" else "capture_pause", app.session)?.str("state") == "succeeded"

    private fun submit(action: String, session: String = "", confirmed: Boolean = false, label: String = ""): Json? {
        if (app.busy) return null
        val data = runCatching {
            Bridge.invoke("controlSubmit", "Action" to action, "Session" to session,
                "Confirmed" to confirmed, "Comment" to label)
        }.getOrElse {
            if (it.message == "needs_device_action" && action == "capture_stop") {
                app.confirmStop = true
                app.work { app.refresh() }
            } else report(it.message)
            return null
        }
        return accept(CapturePlan(data))
    }

    fun takeRemote() {
        app.remote.standby.checkHost()
        val data = Bridge.invoke("controlTake")
        if (data.has("ID")) accept(CapturePlan(data))
    }

    private fun accept(plan: CapturePlan): Json? {
        if (app.busy || plan.session.isNotEmpty() && (!app.debug || app.session != plan.session)) {
            runCatching { Bridge.invoke("controlFinish", "ID" to plan.id, "Action" to "needs_device_action") }
            return null
        }
        current = plan
        if (plan.mode.isEmpty()) {
            val result = begin(plan) ?: return null
            val status = result.getJSONObject("status")
            app.capturePaused = status.getBoolean("capturePaused")
            result.optJSONObject("moment")?.let {
                app.moments[plan.session] = app.moments[plan.session].orEmpty() + it.asMoment()
            }
            return result
        }
        app.busy = true
        if (plan.mode == "off") {
            if (begin(plan) != null) shutdown(plan)
            return null
        }
        app.tasks.launch {
            try {
                if (plan.mode == "debug") {
                    app.plugins.awaitReady()
                    if (current !== plan) return@launch
                    if (plan.remote && savedProfile().isEmpty()) {
                        finish(plan, "needs_device_action")
                        return@launch
                    }
                    if (app.setup.capabilities.controlsTraffic) {
                        app.refreshCertificate()
                        if (current !== plan) return@launch
                        if (!plan.remote && app.unpin.config.enabled) {
                            app.unpin.rotateSessionMacKey()
                            preSynced = true
                            app.unpin.syncCaptureState(ca = app.certificate?.ca, captureApps = app.setup.apps,
                                captureActive = true, sessionId = "")
                        }
                    }
                }
                if (current !== plan) return@launch
                val active = service
                if (active != null) active.applyPlan(plan)
                else {
                    launching = plan
                    checkNotNull(app.startForegroundService(Intent(app, CaptureService::class.java)
                        .setAction("apply").putExtra("operation", plan.id)))
                    delay(10_000)
                    if (launching === plan) {
                        launchDenied(plan)
                        finish(plan, "needs_device_action")
                    }
                }
            } catch (ex: Exception) {
                if (current === plan) {
                    if (launching === plan) launchDenied(plan)
                    app.message = ex.message ?: "启动失败"
                    finish(plan, if (plan.remote) "needs_device_action" else "switch_failed")
                }
            }
        }
        return null
    }

    fun consume(id: String?): CapturePlan? =
        launching?.takeIf { it.id == id }?.also { launching = null }

    // Recheck authorization *after* asynchronous preparation. The service
    // takes ownership only after this point. Fast operations finish in Go.
    fun begin(plan: CapturePlan): Json? {
        if (current !== plan) return null
        if (plan.remote && plan.action == "capture_start") app.remote.standby.checkHost()
        val result = runCatching {
            Bridge.invoke("controlBegin", "ID" to plan.id, "Device" to device(plan.mode, plan.remote))
        }.getOrElse {
            finish(plan, "needs_device_action")
            return null
        }
        if (result.str("state") == "pending") return result
        release(plan, result.has("error"))
        if (!result.has("error")) return result
        if (!plan.remote && plan.action == "capture_stop" && result.str("error") == "needs_device_action")
            app.confirmStop = true
        report(result.str("error"))
        return null
    }

    private fun report(code: String?) {
        app.message = when (code) {
            "needs_device_action" -> "请在手机核对抓包配置和权限后重试"
            "stale_session" -> "本次抓包已结束"
            "busy" -> "正在切换抓包方式"
            "invalid_argument" -> "标记名称限一行、60 个字符"
            "mark_limit" -> "每次抓包最多 128 个时间标记"
            else -> "采集操作未完成"
        }
    }

    fun finish(plan: CapturePlan, failure: String = "") {
        if (current !== plan) return
        val result = runCatching {
            Bridge.invoke("controlFinish", "ID" to plan.id, "Action" to failure)
        }.getOrNull()
        result?.optJSONObject("status")?.let {
            app.resumeGuard = it.optBoolean("resumeGuard")
            app.restoreFailed = it.optBoolean("restoreFailed")
        }
        release(plan, failure.isNotEmpty())
    }

    private fun release(plan: CapturePlan, failed: Boolean) {
        if (current !== plan) return
        if (failed && preSynced) {
            app.unpin.clearSessionMacKey()
            app.work { app.unpin.sendHeartbeat(active = false) }
        }
        preSynced = false
        launching = null
        current = null
        app.busy = false
    }

    // Unexpected teardown never starts a new operation. It invalidates the
    // outstanding one, including an intent still queued by Android.
    fun shutdown(plan: CapturePlan? = null, failure: String = "") {
        if (closing) return
        closing = true
        app.busy = true
        val owner = service
        owner?.detach()
        service = null
        app.tasks.launch {
            try {
                if (owner != null || app.hasRootSession()) withContext(Dispatchers.IO) {
                    owner?.awaitWorker()
                    runCatching { app.closeRootSession() }
                }
                Bridge.invoke("switch", "Config" to json("Mode" to "off"))
                app.deactivated()
            } finally {
                owner?.stopSelf()
                closing = false
                if (plan != null) finish(plan, failure)
                else {
                    Bridge.invoke("controlReset")
                    app.restoreFailed = Bridge.invoke("capture_status").optBoolean("restoreFailed")
                    current?.let { release(it, true) }
                    app.busy = false
                }
            }
        }
    }
}
