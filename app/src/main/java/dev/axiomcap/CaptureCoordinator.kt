package dev.axiomcap

import android.content.Intent
import android.net.VpnService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class CapturePlan(data: Json) {
    val id = data.getString("ID")
    val action = data.getString("Action")
    val mode = data.str("Mode")
    val session = data.str("Session")
    val remote = data.getBoolean("Remote")
}

// All requests, including service callbacks and the JNI wakeup, enter on
// the main thread. The engine owns the reservation and the terminal result.
internal class CaptureCoordinator(private val app: CapApp) {
    private var current: CapturePlan? = null
    private var launching: CapturePlan? = null
    private var inspection: Job? = null
    private var preSynced = false
    private var closing = false
    private var workspaceVisible = false
    var service: CaptureService? = null

    fun visible(value: Boolean) {
        workspaceVisible = value
        Bridge.invoke("controlHost", "Device" to json("Visible" to value))
        if (value && app.remote.state.port != 0) app.remote.standby.foregrounded()
    }

    fun launchDenied(plan: CapturePlan) {
        if (plan.remote && plan.action == "capture_start" && !workspaceVisible) {
            app.remote.standby.restrictStart()
        }
    }

    private fun device(remote: Boolean = false, preview: Boolean = false): Json {
        val setup = app.setup
        val backend = setup.capabilities
        val otherVpn = backend.requiresVpn && (preview || remote) && app.hasVpn
        val target = setup.packetApp
        val packets = target.isNotEmpty() && target == app.packetTarget
        return json(
            "Backend" to backend.id,
            "PacketTarget" to target,
            "Packets" to packets,
            "ServerFirstPort" to if (packets) app.serverFirstPort.validServerFirstPort() else null,
            "AppsReady" to setup.apps.ready,
            "Managed" to setup.managed,
            "Extended" to setup.apps.extended,
            "VPNReady" to (!backend.requiresVpn || preview || !otherVpn && VpnService.prepare(app) == null),
            "OtherVPN" to otherVpn,
            "InvalidPort" to (backend == Backend.ECAPTURE && setup.observerPort !in 1..65535),
            "PluginsBusy" to (!app.plugins.loaded || app.plugins.busy),
            "RemoteReady" to (remote && !app.running && !app.workspace.saving),
        )
    }

    // Keep package manager errors and UID values on the phone.
    private class StartFacts(val device: Json, val issue: String?)

    // Only explicit preflight/start requests reach PackageManager and storage.
    // Never invoke a permission launcher or a privileged backend from here.
    private suspend fun startFacts(remote: Boolean): StartFacts {
        val setup = app.setup
        val apps = setup.apps
        val (target, storage, uidUnavailable) = withContext(Dispatchers.IO) {
            val uids = runCatching { app.targetUids(apps) }
            val checkUid = setup.packetApp.isNotEmpty()
            Triple(uids.exceptionOrNull(), runCatching { app.recordings.checkSpace() }.exceptionOrNull(),
                checkUid && !runCatching { app.exclusiveTarget(apps, uids.getOrThrow()) }.getOrDefault(false))
        }
        if (remote) app.remote.standby.checkHost()
        val facts = device(remote = remote)
            .put("AppsReady", apps.ready && target == null && setup == app.setup)
            .put("PacketUIDUnavailable", uidUnavailable).put("StorageLow", storage != null)
        return StartFacts(facts, (target ?: storage)?.message)
    }

    private fun inspect(data: Json) {
        // The engine grants only one read slot. A new request means the
        // preceding one has completed, timed out or lost its connection.
        inspection?.cancel()
        inspection = app.tasks.launch {
            val id = data.getString("ID")
            val apps = data.str("Action") == "capture_apps"
            val result = runCatching {
                if (apps) withContext(Dispatchers.IO) {
                    app.captureMatches(data.getString("Query"), data.optBoolean("ByLabel"), data.optJSONArray("Configured").strings())
                }
                else startFacts(remote = true).device
            }.getOrNull()
            // Timeout, listener shutdown or revocation can retire the private ID.
            runCatching { Bridge.invoke("controlReport", "ID" to id, (if (apps) "Read" else "Device") to result) }
        }
    }

    fun preview(next: String): String = when (next) {
        "debug" -> Bridge.invoke("controlPreview", "Action" to "capture_start", "Device" to device(preview = true))
        "off" -> Bridge.invoke("controlPreview", "Action" to "capture_stop", "Session" to app.session)
        else -> error(uiText(R.string.invalid_capture_action))
    }.str("Prompt")

    fun start() {
        submit("capture_start")
    }

    fun stop(confirmed: Boolean = false, session: String = app.session) {
        if (app.busy || !app.debug || session != app.session) return
        if (service == null && Bridge.invoke("capture_status").str("mode") == "off") {
            // The engine may already be down while Android still owns resources.
            shutdown()
        } else submit("capture_stop", session, confirmed)
    }

    fun mark(label: String = "", session: String = app.session) =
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
        val data = Bridge.invoke("controlTake")
        if (!data.has("ID")) return
        when (data.str("Action")) {
            "capture_apps", "capture_preflight" -> inspect(data)
            else -> accept(CapturePlan(data))
        }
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
                app.plugins.awaitReady()
                if (current !== plan) return@launch
                val facts = startFacts(plan.remote)
                if (current !== plan) return@launch
                val check = Bridge.invoke("controlCheck", "ID" to plan.id, "Device" to facts.device)
                if (check.str("state") != "pending") {
                    release(plan, failed = true)
                    if (!plan.remote) {
                        if (facts.issue != null) app.message = facts.issue
                        else report(check.str("blocker").ifEmpty { check.str("error") })
                    }
                    return@launch
                }
                launching = plan
                checkNotNull(app.startForegroundService(Intent(app, CaptureService::class.java)
                    .setAction("apply").putExtra("operation", plan.id)))
                delay(10_000)
                if (launching === plan) {
                    launchDenied(plan)
                    finish(plan, "needs_device_action")
                }
            } catch (ex: Exception) {
                if (current === plan) {
                    if (launching === plan) launchDenied(plan)
                    app.message = ex.message ?: uiText(R.string.failed_to_start)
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
            Bridge.invoke("controlBegin", "ID" to plan.id, "Device" to if (plan.action == "capture_start") device(plan.remote) else null)
        }.getOrElse {
            finish(plan, "needs_device_action")
            return null
        }
        if (result.str("state") == "pending") return result
        release(plan, result.has("error"))
        if (!result.has("error")) return result
        if (!plan.remote && plan.action == "capture_stop" && result.str("error") == "needs_device_action")
            app.confirmStop = true
        report(result.str("blocker").ifEmpty { result.str("error") })
        return null
    }

    // The service calls this only after controlBegin has rechecked ownership
    // and committed the start. No request can supply or override the setup.
    suspend fun prepare(plan: CapturePlan, deferUnpinSync: Boolean = false): Setup {
        check(current === plan && !closing)
        val unpinEnabled = app.unpin.config.enabled
        if (app.setup.capabilities.controlsTraffic) {
            app.refreshCertificate(syncUnpin = !unpinEnabled)
            check(current === plan && !closing)
        }
        val setup = app.setup
        if (setup.capabilities.controlsTraffic && unpinEnabled) {
            val effectiveApps = app.unpin.config.effectiveApps(setup.apps)
            if (app.unpin.config.isScopeAllowed(effectiveApps)) {
                app.unpin.rotateSessionMacKey()
            } else {
                app.unpin.clearSessionMacKey()
            }
            preSynced = true
            if (!deferUnpinSync) {
                app.unpin.syncCaptureState(ca = app.certificate?.ca, captureApps = setup.apps,
                    captureActive = true, sessionId = "")
                check(current === plan && !closing)
            }
        }
        return setup
    }

    private fun report(code: String?) {
        app.message = when (code) {
            "target_unavailable" -> uiText(R.string.selected_app_missing_select_apps_again)
            "packets_require_single_app" -> uiText(R.string.raw_packets_require_local_vpn_or)
            "packets_require_root_tun" -> uiText(R.string.root_packet_recording_requires_tcp_and)
            "packets_require_exclusive_uid" -> uiText(R.string.raw_packets_require_one_app_with)
            "vpn_permission_required" -> uiText(R.string.vpn_permission_denied_capture_did_not)
            "observer_unconfigured" -> uiText(R.string.check_the_passive_subscription_port)
            "storage_low" -> uiText(R.string.insufficient_storage_capture_did_not_start)
            "plugins_busy" -> uiText(R.string.plugins_loading_or_updating_try_again)
            "needs_device_action" -> uiText(R.string.check_capture_settings_and_permissions_on)
            "stale_session" -> uiText(R.string.capture_ended)
            "busy" -> uiText(R.string.switching_capture_methods)
            "invalid_argument" -> uiText(R.string.marker_names_are_limited_to_one)
            "mark_limit" -> uiText(R.string.up_to_time_markers_per_capture)
            else -> uiText(R.string.capture_action_incomplete)
        }
    }

    fun finish(plan: CapturePlan, failure: String = "") {
        if (current !== plan) return
        runCatching { Bridge.invoke("controlFinish", "ID" to plan.id, "Action" to failure) }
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
                    current?.let { release(it, true) }
                    app.busy = false
                }
            }
        }
    }
}
