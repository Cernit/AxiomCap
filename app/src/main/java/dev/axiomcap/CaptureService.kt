package dev.axiomcap

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.OsConstants
import androidx.core.net.toUri
import java.net.Inet6Address
import java.util.concurrent.Executors
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray

internal fun Context.targetUids(apps: CaptureApps): Map<String, Int> = apps.packages.associateWith { name ->
    val uid = try {
        packageManager.getApplicationInfo(name, 0).uid
    } catch (_: PackageManager.NameNotFoundException) {
        error(uiText(R.string.app_missing_select_apps_again, name))
    }
    require(uid >= 0 && uid != Process.myUid()) { uiText(R.string.cannot_select_axiomcap_or_apps_sharing) }
    uid
}

internal fun Context.exclusiveTarget(apps: CaptureApps, uids: Map<String, Int>): Boolean {
    val uid = uids[apps.single] ?: return false
    return packageManager.getPackagesForUid(uid)?.singleOrNull() == apps.single
}

// A Wi-Fi interface often has a link-local IPv6 address even on IPv4-only
// networks. Require both a source address and a unicast default route.
internal fun LinkProperties.supportsVpnIpv6() =
    routes.any { it.isDefaultRoute && it.destination.address is Inet6Address } &&
        linkAddresses.any {
            val ip = it.address
            // Android permits optimistic addresses during duplicate address detection.
            val flags = it.flags
            ip is Inet6Address && !ip.isLinkLocalAddress && !ip.isLoopbackAddress &&
                !ip.isAnyLocalAddress && !ip.isMulticastAddress &&
                flags and (OsConstants.IFA_F_DADFAILED or OsConstants.IFA_F_DEPRECATED) == 0 &&
                (flags and OsConstants.IFA_F_TENTATIVE == 0 || flags and OsConstants.IFA_F_OPTIMISTIC != 0)
        }

internal const val CAPTURE_CHANNEL = "vpn"

class CaptureService : VpnService() {
    private val app
        get() = application as CapApp

    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val handler = Handler(Looper.getMainLooper())
    private val floating by lazy { FloatingControls(app) }
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "axiomcap-capture").apply { isDaemon = true }
    }
    private var lastPending = -1
    private var lastWaiting = false
    private var lastReport = ""
    private var lastMarks = 0
    private var lastPaused = false
    private val markCount get() = app.moments[app.session]?.size ?: 0
    private var active = false
    private var preparing: Job? = null
    @Volatile private var destroyed = false
    private var verifyTicks = 0
    @Volatile private var verifyingRoot = false
    @Volatile private var lastLocalProxies: List<LocalProxyEndpoint> = emptyList()
    @Volatile private var tproxyPackets = false
    private val localProxySyncRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    private val localProxySyncPending = java.util.concurrent.atomic.AtomicBoolean(false)
    private var localProxyCallbacks: List<ConnectivityManager.NetworkCallback> = emptyList()
    private var vpnCallback: ConnectivityManager.NetworkCallback? = null
    // Only accessed on the single capture worker. Never rebuild from UI drafts.
    private data class VpnSession(
        val id: String, val apps: CaptureApps, val uids: Map<String, Int>, val packets: Boolean, val ipv6: Boolean,
    )
    private var vpnSession: VpnSession? = null
    private var unpinHeartbeatAtMs = 0L
    @Volatile private var unpinHeartbeatBusy = false

    private fun notice(n: Int, waiting: Boolean = false, report: String = ""): Notification {
        val jump =
            Intent(this, MainActivity::class.java)
                .putExtra("pending", n > 0)
                .putExtra("capture", app.debug)
                .putExtra("checks", n == 0 && report.isNotEmpty())
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val subtitle =
            when {
                n > 0 -> uiText(R.string.tap_to_review_before_timeout)
                report.isNotEmpty() -> report
                else -> "${app.captureSetup.backendLabel} · ${app.captureSetup.scope}"
            }
        return Notification.Builder(this, CAPTURE_CHANNEL)
            .setSmallIcon(R.drawable.notify)
            .setContentTitle(
                when {
                    n > 0 -> uiText(R.string.breakpoints_waiting, n)
                    else -> "AxiomCap · ${app.captureStatus}" + if (markCount > 0) uiText(R.string.markers, markCount) else ""
                }
            )
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(this, 1, jump, flags))
            .addAction(
                Notification.Action.Builder(null, uiText(R.string.add_marker),
                    PendingIntent.getService(this, 5,
                        Intent(this, CaptureService::class.java).setAction("mark")
                            .setData("axiomcap://mark/${app.session}".toUri())
                            .putExtra("session", app.session), flags)).build()
            )
            .addAction(
                Notification.Action.Builder(
                        null,
                        uiText(R.string.stop_capture),
                        if (waiting)
                            PendingIntent.getActivity(
                                this,
                                3,
                                Intent(this, MainActivity::class.java).setData("axiomcap://ask/${app.session}".toUri()).putExtra("askStop", true)
                                    .putExtra("session", app.session),
                                flags,
                            )
                        else
                            PendingIntent.getService(
                                this,
                                2,
                                Intent(this, CaptureService::class.java)
                                    .setAction("end")
                                    .setData("axiomcap://stop/${app.session}".toUri())
                                    .putExtra("session", app.session),
                                flags,
                            ),
                    )
                    .build()
            )
            .build()
    }

    private fun lostBackend() {
        app.capture.stop(confirmed = true)
        // An already queued remote request may win this turn. Retry the
        // health check instead of silently abandoning a broken backend.
        if (active) {
            handler.removeCallbacks(monitor)
            handler.postDelayed(monitor, 650L)
        }
    }

    private val monitor: Runnable =
        object : Runnable {
            override fun run() {
                if (!active || !app.debug) return
                if (app.busy) {
                    handler.postDelayed(this, 650L)
                    return
                }
                val health = Bridge.invoke("health")
                val backend = app.activeBackend
                app.skippedEvents = health.optInt("Skipped")
                app.recordingStatus = health.optJSONObject("Recording")?.asRecordingStatus()
                if (!health.optBoolean("Healthy")) {
                    app.message = health.str("Issue").ifEmpty {
                        uiText(R.string.disconnected_traffic_processing_stopped, Backend.from(backend).label)
                    }
                    lostBackend()
                    return
                }
                if (backend == "vpn" && ++verifyTicks >= 8) {
                    verifyTicks = 0
                    scheduleVpnRefresh()
                }
                if (backend == "tproxy") {
                    if (!app.rootProxyAlive()) {
                        app.message = uiText(R.string.root_proxy_disconnected_traffic_processing_stopped)
                        lostBackend()
                        return
                    }
                    verifyTicks++
                    if (verifyTicks >= 8 && !verifyingRoot) {
                        verifyTicks = 0
                        verifyingRoot = true
                        val session = app.session
                        worker.execute {
                            val report = app.checkRootProxy()
                            handler.post {
                                verifyingRoot = false
                                if (!active || !app.running || app.activeBackend != "tproxy" || app.session != session) return@post
                                if (report == null) {
                                    app.message = uiText(R.string.root_proxy_rules_or_listener_inactive)
                                    lostBackend()
                                } else {
                                    if (report.warning.isNotEmpty() && report.warning != app.rootTraffic?.warning) {
                                        app.message = report.warning
                                    }
                                    app.rootTraffic = report
                                    scheduleLocalProxySync()
                                }
                            }
                        }
                    }
                }
                if (app.captureSetup.capabilities.controlsTraffic &&
                    app.unpin.config.isEffectivelyEnabled(app.unpin.config.effectiveApps(app.captureSetup.apps))
                ) {
                    val nowMs = android.os.SystemClock.elapsedRealtime()
                    if (!unpinHeartbeatBusy &&
                        (unpinHeartbeatAtMs == 0L || nowMs - unpinHeartbeatAtMs >= 30_000L) &&
                        app.unpin.needsHeartbeat(30_000L)
                    ) {
                        unpinHeartbeatAtMs = nowMs
                        unpinHeartbeatBusy = true
                        worker.execute {
                            try {
                                app.unpin.sendHeartbeatBlocking(active = true)
                            } finally {
                                unpinHeartbeatBusy = false
                            }
                        }
                    }
                }
                floating.update(health)
                val count = health.optInt("Pending")
                val waiting = count > 0
                val n = if (app.pendingAlerts) count else 0
                val flagged = health.optInt("Flagged")
                val high = health.optInt("High")
                val disk = app.recordingStatus?.takeIf { it.id == app.session }
                val rootWarning = app.rootTraffic?.warning.orEmpty()
                val report = when {
                    rootWarning.isNotEmpty() -> rootWarning
                    disk != null && disk.warning.isNotEmpty() -> uiText(R.string.incomplete_save, disk.warning)
                    disk != null && (disk.high > high || disk.flagged > flagged && disk.high >= high) ->
                        uiText(R.string.saved_with_findings_high_risk, disk.flagged, disk.high)
                    flagged > 0 -> uiText(R.string.passive_checks_with_findings, flagged) + if (high > 0) uiText(R.string.captureservice_high_risk, high) else ""
                    else -> ""
                }
                if (n != lastPending || lastWaiting != waiting || lastReport != report || lastMarks != markCount ||
                    lastPaused != app.capturePaused) {
                    lastPaused = app.capturePaused
                    lastMarks = markCount
                    lastWaiting = waiting
                    notifications.notify(41, notice(n, waiting, report))
                    lastReport = report
                    lastPending = n
                }
                handler.postDelayed(this, 650L)
            }
        }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val session = intent?.getStringExtra("session")
        when (intent?.action) {
            "apply" -> app.capture.consume(intent.getStringExtra("operation"))?.let { applyPlan(it) }
            "mark" -> if (app.debug && session == app.session)
                app.capture.mark("", session)?.let { floating.feedback(uiText(R.string.marked)) }
            "end" -> if (app.debug && session == app.session) app.capture.stop(session = session)
        }
        if (!active && !app.busy) stopSelf(startId)
        return START_NOT_STICKY
    }

    private fun applyPlan(plan: CapturePlan) {
        // Main.immediate promotes the service before any suspending work.
        preparing = app.tasks.launch {
            try {
                launchBackend(plan)
            } catch (ex: Exception) {
                if (destroyed) return@launch
                val launchFailed = app.capture.service !== this@CaptureService
                app.message = ex.message ?: uiText(R.string.network_service_failed_to_start)
                detach()
                app.capture.service = null
                stopSelf()
                if (launchFailed && plan.remote && plan.action == "capture_start") {
                    app.capture.launchDenied(plan)
                    app.capture.finish(plan, "needs_device_action")
                } else app.capture.finish(plan, "switch_failed")
            }
        }
    }

    private suspend fun launchBackend(plan: CapturePlan) {
        notifications.createNotificationChannel(
            NotificationChannel(CAPTURE_CHANNEL, uiText(R.string.network_service), NotificationManager.IMPORTANCE_LOW)
        )
        startForeground(
            41,
            Notification.Builder(this, CAPTURE_CHANNEL)
                .setSmallIcon(R.drawable.notify)
                .setContentTitle(uiText(R.string.axiomcap_starting))
                .build(),
        )
        val approval = app.capture.begin(plan)
        if (approval == null) {
            detach()
            stopSelf()
            return
        }
        app.capture.service = this
        // Pre-open the Root shell in parallel with certificate check for tproxy.
        val preOpenedSlot = java.util.concurrent.atomic.AtomicReference<RootProxy?>(null)
        val preOpenedCancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val preOpenedProxy = if (app.setup.capabilities == Backend.ROOT_PROXY) {
            app.tasks.async(Dispatchers.IO) {
                runCatching {
                    val opened = RootProxy.open(this@CaptureService)
                    if (preOpenedCancelled.get()) {
                        opened.close()
                        error(uiText(R.string.capture_service_stopped))
                    }
                    preOpenedSlot.set(opened)
                    if (preOpenedCancelled.get()) {
                        preOpenedSlot.getAndSet(null)?.close()
                        error(uiText(R.string.capture_service_stopped))
                    }
                    opened
                }
            }
        } else null
        fun releasePreOpened() {
            preOpenedCancelled.set(true)
            preOpenedSlot.getAndSet(null)?.let { leaked ->
                app.tasks.launch(Dispatchers.IO) { runCatching { leaked.close() } }
            }
        }
        val setup = try {
            app.capture.prepare(plan, deferUnpinSync = preOpenedProxy != null)
        } catch (ex: Throwable) {
            releasePreOpened()
            throw ex
        }
        if (destroyed) {
            releasePreOpened()
            return
        }
        val targetConfig = app.config("debug", setup)
        targetConfig.applyPacketOptions(approval.optJSONObject("launchPackets"))
        val ca = if (targetConfig.optBoolean("HTTPS")) app.certificate?.ca?.encoded else null
        val unpinDeferred = preOpenedProxy != null && setup.capabilities.controlsTraffic && app.unpin.config.enabled
        val proxyHandle = if (setup.capabilities == Backend.ROOT_PROXY) preOpenedProxy else {
            releasePreOpened()
            null
        }
        worker.execute {
            try {
                app.recordings.checkSpace()
                val (session, backend) = activateConfig(targetConfig, ca, proxyHandle, preOpenedSlot, unpinDeferred)
                check(Bridge.invoke("health").optBoolean("Healthy")) { uiText(R.string.capture_method_disconnected) }
                handler.post {
                    if (destroyed) return@post
                    app.activated(session, backend, setup, remoteStart = plan.remote, unpinSynced = unpinDeferred)
                    startForeground(41, notice(0))
                    active = true
                    lastPending = 0
                    lastReport = ""
                    lastMarks = 0
                    lastPaused = false
                    lastWaiting = false
                    verifyTicks = 0
                    if (backend == "tproxy" && !tproxyPackets) startLocalProxyWatch() else stopLocalProxyWatch()
                    if (backend == "vpn") startVpnWatch() else stopVpnWatch()
                    unpinHeartbeatAtMs = android.os.SystemClock.elapsedRealtime()
                    handler.removeCallbacks(monitor)
                    handler.post(monitor)
                    app.capture.finish(plan)
                }
            } catch (ex: Exception) {
                releasePreOpened()
                if (destroyed) return@execute
                val reason =
                    ex.message
                        ?: uiText(R.string.captureservice_failed_to_start, Backend.from(targetConfig.str("Backend")).label)
                val failure = if (targetConfig.str("Backend") == Backend.ROOT_PROXY.id) {
                    when (ex) {
                        is RootAccessDenied -> "root_required"
                        is RootUnavailable -> "root_unavailable"
                        is RootPacketPathUnavailable -> "packets_require_root_tun"
                        else -> "switch_failed"
                    }
                } else "switch_failed"
                handler.post {
                    if (destroyed) return@post
                    app.message = reason
                    app.capture.shutdown(plan, failure)
                }
            }
        }
    }

    private fun activateConfig(
        config: Json,
        ca: String?,
        preOpenedProxy: Deferred<Result<RootProxy>>? = null,
        preOpenedSlot: java.util.concurrent.atomic.AtomicReference<RootProxy?>? = null,
        syncUnpinDuringSetup: Boolean = false,
    ): Pair<String, String> {
        val backend = Backend.from(config.str("Backend"))
        val apps = CaptureApps.from(config)
        require(apps.ready) { uiText(R.string.select_target_apps_again) }
        val uids = targetUids(apps)
        if (config.optJSONObject("Recording")?.optBoolean("Packets") == true) {
            check(exclusiveTarget(apps, uids)) {
                uiText(R.string.raw_packets_require_one_app_with)
            }
        }
        return when (backend) {
            Backend.ROOT_PROXY -> activateTProxy(config, ca, apps, uids, preOpenedProxy, preOpenedSlot, syncUnpinDuringSetup)
            Backend.VPN -> activateVpn(config, ca, apps, uids)
            Backend.ECAPTURE -> activateObserver(config, apps, uids)
        }
    }

    private fun activateObserver(config: Json, apps: CaptureApps, uids: Map<String, Int>): Pair<String, String> {
        val managed = config.optBoolean("AutoObserver")
        // The probe accepts exactly one UID. Multi-app and exclusion scopes
        // filter events in the observer before any payload is stored.
        val target = apps.single
        val uid = uids[target]
        require(!managed || uid != 0) { uiText(R.string.ecapture_cannot_isolate_apps_with_uid) }
        val exclusiveUid =
            uid != null && uid > 0 &&
                packageManager.getPackagesForUid(uid)?.singleOrNull() == target
        val collector =
            if (managed) ManagedObserver.start(app, uid ?: 0, exclusiveUid, config)
            else null
        try {
            // The installed package may change while waiting for the Root prompt.
            check(!destroyed) { uiText(R.string.capture_service_stopped) }
            if (managed) check(targetUids(apps) == uids) { uiText(R.string.target_app_changed_retry) }
            val result = Bridge.invoke("switch", "Config" to config)
            val id = result.getString("Session")
            app.attachBackend(collector, Backend.ECAPTURE.id, target)
            if (destroyed) {
                app.closeRootSession()
                Bridge.invoke("switch", "Config" to json("Mode" to "off"))
                error(uiText(R.string.capture_service_stopped))
            }
            return id to Backend.ECAPTURE.id
        } catch (ex: Exception) {
            collector?.close()
            throw ex
        }
    }

    private fun unregisterLocalProxyCallbacks() {
        val callbacks = localProxyCallbacks
        localProxyCallbacks = emptyList()
        callbacks.forEach { cb -> runCatching { app.connectivity.unregisterNetworkCallback(cb) } }
    }

    private fun startLocalProxyWatch() {
        unregisterLocalProxyCallbacks()
        val makeCallback = {
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = scheduleLocalProxySync()
                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
                    scheduleLocalProxySync()
                override fun onLost(network: Network) = scheduleLocalProxySync()
            }
        }
        val registered = mutableListOf<ConnectivityManager.NetworkCallback>()
        runCatching {
            val cb = makeCallback()
            app.connectivity.registerNetworkCallback(
                NetworkRequest.Builder().removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(),
                cb,
            )
            registered += cb
        }
        runCatching {
            val cb = makeCallback()
            app.connectivity.registerDefaultNetworkCallback(cb)
            registered += cb
        }
        localProxyCallbacks = registered
        scheduleLocalProxySync()
    }

    private fun stopLocalProxyWatch() {
        unregisterLocalProxyCallbacks()
        lastLocalProxies = emptyList()
        tproxyPackets = false
        localProxySyncPending.set(false)
    }

    private fun scheduleLocalProxySync() {
        if (destroyed || !active || tproxyPackets || app.activeBackend != "tproxy") return
        if (!localProxySyncRunning.compareAndSet(false, true)) {
            localProxySyncPending.set(true)
            return
        }
        runCatching {
            worker.execute {
                try {
                    do {
                        localProxySyncPending.set(false)
                        if (destroyed || !active || tproxyPackets || !app.running || app.activeBackend != "tproxy" || !app.rootProxyAlive()) {
                            return@execute
                        }
                        val current = lastLocalProxies
                        val next = app.localProxySnapshot().endpoints
                        if (next == current) continue
                        val union = normalizeLocalProxies(current + next)
                        if (union.size > current.size) {
                            Bridge.invoke(
                                "localProxies",
                                "Config" to json("LocalProxies" to JSONArray(union.map { it.authority })),
                            )
                        }
                        if (!app.updateRootLocalProxies(next)) return@execute
                        if (union.size > next.size) {
                            Bridge.invoke(
                                "localProxies",
                                "Config" to json("LocalProxies" to JSONArray(next.map { it.authority })),
                            )
                        }
                        lastLocalProxies = next
                    } while (localProxySyncPending.get())
                } catch (_: Exception) {
                    // Health monitor handles a broken Root session cleanly.
                } finally {
                    localProxySyncRunning.set(false)
                    if (localProxySyncPending.getAndSet(false)) {
                        scheduleLocalProxySync()
                    }
                }
            }
        }.onFailure {
            localProxySyncRunning.set(false)
            localProxySyncPending.set(false)
        }
    }

    private fun activateTProxy(
        config: Json,
        ca: String?,
        apps: CaptureApps,
        uids: Map<String, Int>,
        preOpenedProxy: Deferred<Result<RootProxy>>? = null,
        preOpenedSlot: java.util.concurrent.atomic.AtomicReference<RootProxy?>? = null,
        syncUnpinDuringSetup: Boolean = false,
    ): Pair<String, String> {
        val packets = config.optJSONObject("Recording")?.optBoolean("Packets") == true
        val proxy = if (preOpenedProxy != null) {
            val opened = runBlocking { preOpenedProxy.await() }.getOrThrow()
            preOpenedSlot?.compareAndSet(opened, null)
            opened
        } else {
            RootProxy.open(this)
        }
        var switched = false
        var unpinSyncJob: Deferred<Result<Unit>>? = null
        try {
            check(!destroyed && uids == targetUids(apps)) { uiText(R.string.capture_service_or_target_app_changed) }
            app.closeRootSession()
            val localProxies = if (packets) emptyList() else app.localProxySnapshot().endpoints
            val launchConfig = config.copy().put("LocalProxies", JSONArray(localProxies.map { it.authority }))
            // Only open TUN up front for raw packet recording; normal capture opens TUN lazily if TPROXY falls back.
            val result = if (packets) {
                proxy.openTun(this).use { tun ->
                    if (tun == null) throw RootPacketPathUnavailable()
                    Bridge.invoke("switch", "Config" to launchConfig, "Data" to ca, "FD" to tun.detachFd())
                }
            } else {
                Bridge.invoke("switch", "Config" to launchConfig, "Data" to ca, "FD" to 0)
            }
            switched = true
            val session = result.getString("Session")
            val port4 = result.optInt("Port4")
            val port6 = result.optInt("Port6")
            // Run unpin config write (with the real session ID) concurrently with iptables/relay setup,
            // and join it strictly before COMMIT enables OUTPUT hooks.
            if (syncUnpinDuringSetup) {
                val caCert = app.certificate?.ca
                unpinSyncJob = app.tasks.async {
                    app.unpin.syncCaptureState(
                        ca = caCert,
                        captureApps = apps,
                        captureActive = true,
                        sessionId = session,
                    )
                }
            }
            // Only an exclusive single UID can bypass per-socket owner lookups.
            val exclusive = uids[apps.single]?.let { packageManager.getPackagesForUid(it)?.singleOrNull() }
            if (packets) check(exclusive == apps.single && uids == targetUids(apps)) {
                uiText(R.string.raw_packets_require_one_app_with)
            }
            app.attachBackend(proxy, "tproxy", exclusive?.takeIf { it == apps.single }.orEmpty())
            if (!packets) proxy.registerRelay(this, result.str("Relay"))
            val targetUidSet = uids.values.toSet()
            var actual = proxy.prepareSetup(
                Process.myUid(),
                apps.mode,
                targetUidSet,
                port4,
                port6,
                result.optBoolean("TUN"),
                packets = packets,
                localProxies = localProxies,
            )
            if (!packets && !actual.complete) {
                val lazyTun = proxy.openTun(this)
                if (lazyTun != null) {
                    val attached = lazyTun.use { tun ->
                        runCatching {
                            Bridge.invoke("attachRootTun", "Session" to session, "FD" to tun.detachFd())
                        }.isSuccess
                    }
                    if (attached) {
                        proxy.resetPrepared()
                        actual = proxy.prepareSetup(
                            Process.myUid(),
                            apps.mode,
                            targetUidSet,
                            port4,
                            port6,
                            tunReady = true,
                            packets = false,
                            localProxies = localProxies,
                        )
                    }
                }
            }
            if (unpinSyncJob != null) {
                runBlocking { unpinSyncJob.await() }
            }
            check(!destroyed) { uiText(R.string.capture_service_stopped) }
            proxy.commitSetup(actual)
            tproxyPackets = packets
            lastLocalProxies = localProxies
            check(!destroyed) { uiText(R.string.capture_service_stopped) }
            return session to "tproxy"
        } catch (ex: Exception) {
            unpinSyncJob?.cancel()
            tproxyPackets = false
            lastLocalProxies = emptyList()
            app.closeRootSession()
            proxy.close()
            if (switched) {
                runCatching { Bridge.invoke("switch", "Config" to json("Mode" to "off")) }
            }
            throw ex
        }
    }

    // The capture app itself is outside the selected UIDs. Never infer
    // upstream connectivity from our own tunnel or a previous VPN.
    private fun upstreamIpv6(): Boolean {
        val cm = app.connectivity
        val network = cm.activeNetwork ?: return false
        if (cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != false) return false
        return cm.getLinkProperties(network)?.supportsVpnIpv6() == true
    }

    private fun establishVpn(apps: CaptureApps, ipv6: Boolean): ParcelFileDescriptor {
        val builder =
            Builder()
                .setSession("AxiomCap")
                .setMtu(1500)
                .addAddress("10.193.0.1", 32)
                .addRoute("0.0.0.0", 0)
                .setBlocking(false)
                .setMetered(false)
        if (ipv6) builder.addAddress("fd21:ac::1", 128).addRoute("::", 0)
        if (apps.mode == AppMode.INCLUDE) {
            apps.packages.forEach { builder.addAllowedApplication(it) }
        } else {
            builder.addDisallowedApplication(packageName)
            apps.packages.forEach { builder.addDisallowedApplication(it) }
        }
        check(!destroyed) { uiText(R.string.capture_service_stopped) }
        return checkNotNull(builder.establish()) { uiText(R.string.vpn_setup_failed) }
    }

    private fun activateVpn(
        config: Json, ca: String?, apps: CaptureApps, uids: Map<String, Int>,
    ): Pair<String, String> {
        check(prepare(this) == null) { uiText(R.string.vpn_permission_required) }
        app.closeRootSession()
        val ipv6 = upstreamIpv6()
        val tun = establishVpn(apps, ipv6)
        app.attachBackend(null, "vpn", apps.single)
        val result =
            Bridge.invoke("switch", "Config" to config, "Data" to ca, "FD" to tun.detachFd())
        val id = result.getString("Session")
        vpnSession = VpnSession(id, apps, uids, config.optJSONObject("Recording")?.optBoolean("Packets") == true, ipv6)
        return id to "vpn"
    }

    private fun startVpnWatch() {
        stopVpnWatch()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = scheduleVpnRefresh()
            override fun onLost(network: Network) = scheduleVpnRefresh()
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = scheduleVpnRefresh()
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = scheduleVpnRefresh()
        }
        // On some Android versions a default callback follows our VPN, even
        // when activeNetwork returns the physical upstream. Watch non-VPN
        // links and periodically recheck switches between two existing links.
        runCatching {
            val networks = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            app.connectivity.registerNetworkCallback(networks, callback, handler)
            vpnCallback = callback
        }
        scheduleVpnRefresh()
    }

    private fun stopVpnWatch() {
        vpnCallback?.let { runCatching { app.connectivity.unregisterNetworkCallback(it) } }
        vpnCallback = null
        handler.removeCallbacks(refreshVpn)
    }

    private fun scheduleVpnRefresh() {
        if (destroyed || !active || app.activeBackend != "vpn") return
        if (!handler.hasCallbacks(refreshVpn)) handler.postDelayed(refreshVpn, 250L)
    }

    private val refreshVpn = Runnable {
        if (destroyed || !active || app.activeBackend != "vpn") return@Runnable
        val id = app.session
        worker.execute {
            val current = vpnSession ?: return@execute
            if (destroyed || current.id != id) return@execute
            try {
                val ipv6 = upstreamIpv6()
                if (current.ipv6 == ipv6) return@execute
                check(targetUids(current.apps) == current.uids &&
                    (!current.packets || exclusiveTarget(current.apps, current.uids))) {
                    uiText(R.string.target_app_selection_changed)
                }
                establishVpn(current.apps, ipv6).use { tun ->
                    if (destroyed) return@execute
                    Bridge.invoke("replaceVpnTun", "Session" to id, "FD" to tun.detachFd())
                }
                vpnSession = current.copy(ipv6 = ipv6)
            } catch (ex: Exception) {
                handler.post {
                    if (destroyed || !active || app.session != id || app.activeBackend != "vpn") return@post
                    app.message = uiText(R.string.vpn_route_update_failed_capture_stopped) + (ex.message?.let { " · $it" } ?: "")
                    app.capture.shutdown()
                }
            }
        }
    }

    internal fun detach() {
        destroyed = true
        preparing?.cancel()
        stopVpnWatch()
        stopLocalProxyWatch()
        worker.shutdownNow()
        floating.hide()
        active = false
        handler.removeCallbacks(monitor)
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    // A closing worker may still own a just-established tunnel. Drain it
    // before releasing the plan, so it cannot close the next session.
    internal suspend fun awaitWorker() {
        preparing?.join()
        while (!worker.awaitTermination(1, java.util.concurrent.TimeUnit.SECONDS)) Unit
    }

    override fun onRevoke() {
        handler.post {
            if (app.capture.service !== this || app.activeBackend != "vpn") return@post
            app.message = uiText(R.string.vpn_permission_revoked)
            app.capture.shutdown()
        }
    }

    override fun onDestroy() {
        destroyed = true
        stopVpnWatch()
        stopLocalProxyWatch()
        floating.hide()
        active = false
        worker.shutdownNow()
        handler.removeCallbacks(monitor)
        if (app.capture.service === this) app.capture.shutdown()
        super.onDestroy()
    }
}
