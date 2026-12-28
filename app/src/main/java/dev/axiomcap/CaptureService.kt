package dev.axiomcap

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import android.os.Process
import androidx.core.net.toUri
import java.util.concurrent.Executors
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal fun Context.targetUids(apps: CaptureApps): Map<String, Int> = apps.packages.associateWith { name ->
    val uid = try {
        packageManager.getApplicationInfo(name, 0).uid
    } catch (_: PackageManager.NameNotFoundException) {
        error("未找到应用 $name，请重新选择抓包范围")
    }
    require(uid >= 0 && uid != Process.myUid()) { "不能选择 AxiomCap 自身或与其共享 UID 的应用" }
    uid
}

internal fun Context.exclusiveTarget(apps: CaptureApps, uids: Map<String, Int>): Boolean {
    val uid = uids[apps.single] ?: return false
    return packageManager.getPackagesForUid(uid)?.singleOrNull() == apps.single
}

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
    private val markCount get() = if (app.debug) app.moments[app.session]?.size ?: 0 else 0
    private var active = false
    private var preparing: Job? = null
    private var serviceSession = ""
    @Volatile private var destroyed = false
    private var verifyTicks = 0
    @Volatile private var verifyingRoot = false
    private var unpinHeartbeatAtMs = 0L
    @Volatile private var unpinHeartbeatBusy = false

    private fun notice(n: Int, waiting: Boolean = false, report: String = ""): Notification {
        val jump =
            Intent(this, MainActivity::class.java)
                .putExtra("pending", n > 0)
                .putExtra("guard", app.guarding)
                .putExtra("capture", app.debug)
                .putExtra("checks", n == 0 && report.isNotEmpty())
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val subtitle =
            when {
                n > 0 -> "点按处理，超时将终止"
                report.isNotEmpty() -> report
                app.guarding -> app.guardTarget.ifBlank { "全部应用（不含自身）" }
                else -> "${app.captureSetup.backendLabel} · ${app.captureSetup.scope}"
            }
        return Notification.Builder(this, "vpn")
            .setSmallIcon(R.drawable.notify)
            .setContentTitle(
                when {
                    n > 0 -> "$n 个断点等待处理"
                    app.debug -> "AxiomCap · ${app.captureStatus}" + if (markCount > 0) " · $markCount 个标记" else ""
                    else -> "AxiomCap · 日常防护"
                }
            )
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(this, 1, jump, flags))
            .apply {
                if (app.debug) addAction(Notification.Action.Builder(null, "打标记",
                    PendingIntent.getService(this@CaptureService, 5,
                        Intent(this@CaptureService, CaptureService::class.java).setAction("mark")
                            .setData("axiomcap://mark/${app.session}".toUri())
                            .putExtra("session", app.session), flags)).build())
            }
            .addAction(
                Notification.Action.Builder(
                        null,
                        if (app.debug) "停止抓包" else "关闭防护",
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
                                    .setAction(if (app.debug) "end" else "off")
                                    .setData("axiomcap://stop/$serviceSession".toUri())
                                    .putExtra("session", serviceSession),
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
                if (!active || !app.running) return
                if (app.busy) {
                    handler.postDelayed(this, 650L)
                    return
                }
                val health = Bridge.invoke("health")
                val backend = app.activeBackend
                app.skippedEvents = health.optInt("Skipped")
                if (app.debug) app.recordingStatus = health.optJSONObject("Recording")?.asRecordingStatus()
                if (!health.optBoolean("Healthy")) {
                    app.message = health.str("Issue").ifEmpty {
                        "${Backend.from(backend).label}已断开，停止处理流量"
                    }
                    lostBackend()
                    return
                }
                if (backend == "tproxy") {
                    if (!app.rootProxyAlive()) {
                        app.message = "Root 透明代理已断开，停止处理流量"
                        lostBackend()
                        return
                    }
                    verifyTicks++
                    val shouldPing = if (app.debug) verifyTicks >= 8 else true
                    if (shouldPing && !verifyingRoot) {
                        verifyTicks = 0
                        verifyingRoot = true
                        worker.execute {
                            val ok = app.verifyRootProxy()
                            verifyingRoot = false
                            if (!ok) {
                                handler.post {
                                    if (active && app.running && app.activeBackend == "tproxy") {
                                        app.message = "Root 透明代理规则已失效，停止处理流量"
                                        lostBackend()
                                    }
                                }
                            }
                        }
                    }
                }
                if (app.debug && app.captureSetup.capabilities.controlsTraffic && app.unpin.config.enabled) {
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
                val disk = app.recordingStatus?.takeIf { app.debug && it.id == app.session }
                val report = when {
                    disk != null && disk.warning.isNotEmpty() -> "保存不完整 · ${disk.warning}"
                    disk != null && (disk.high > high || disk.flagged > flagged && disk.high >= high) ->
                        "已保存 · ${disk.flagged} 条有发现 · 含高风险 ${disk.high} 条"
                    flagged > 0 -> "被动检查 · $flagged 条有发现" + if (high > 0) " · 含高风险 $high 条" else ""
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
                handler.postDelayed(this, if (app.debug) 650L else 15000L)
            }
        }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val session = intent?.getStringExtra("session")
        when (intent?.action) {
            "apply" -> app.capture.consume(intent.getStringExtra("operation"))?.let { applyPlan(it) }
            "mark" -> if (app.debug && session == app.session)
                app.capture.mark("", session)?.let { floating.feedback("已标记") }
            "end" -> if (app.debug && session == app.session) app.capture.stop(session = session)
            "off" -> if (app.guarding && session == serviceSession) app.capture.stop()
        }
        if (!active && !app.busy) stopSelf(startId)
        return START_NOT_STICKY
    }

    internal fun applyPlan(plan: CapturePlan) {
        // Main.immediate promotes the service before any suspending work.
        preparing = app.tasks.launch {
            try {
                launchBackend(plan)
            } catch (ex: Exception) {
                if (destroyed) return@launch
                val launchFailed = !active && app.capture.service !== this@CaptureService
                app.message = ex.message ?: "网络服务启动失败"
                if (!active) {
                    detach()
                    app.capture.service = null
                    stopSelf()
                }
                if (launchFailed && plan.remote && plan.action == "capture_start") {
                    app.capture.launchDenied(plan)
                    app.capture.finish(plan, "needs_device_action")
                } else app.capture.finish(plan, "switch_failed")
            }
        }
    }

    private suspend fun launchBackend(plan: CapturePlan) {
        val mode = plan.mode
        val restoring = plan.restoring
        val wasGuard = plan.fallback
        if (!active) {
            notifications.createNotificationChannel(
                NotificationChannel("vpn", "网络服务", NotificationManager.IMPORTANCE_LOW)
            )
            startForeground(
                41,
                Notification.Builder(this, "vpn")
                    .setSmallIcon(R.drawable.notify)
                    .setContentTitle("AxiomCap · 正在启动")
                    .build(),
            )
        }
        val approval = app.capture.begin(plan)
        if (approval == null) {
            if (!active) {
                detach()
                stopSelf()
            }
            return
        }
        app.capture.service = this
        val setup = app.capture.prepare(plan)
        if (destroyed) return
        val targetConfig = app.config(mode, setup)
        targetConfig.applyPacketOptions(approval.optJSONObject("launchPackets"))
        // Protection checks its preview. Raw capture separately requires all TUN paths at setup.
        val expected = if (mode == "guard" && !restoring && targetConfig.str("Backend") == "tproxy")
            app.rootCheckFor(mode)?.coverage else null
        val fallbackGuardConfig = if (wasGuard && mode == "debug") app.config("guard") else null
        val ca = if (targetConfig.optBoolean("HTTPS")) app.certificate?.ca?.encoded else null
        worker.execute {
            try {
                // Stop collecting before waiting for guard authorization.
                if (restoring && app.activeBackend == Backend.ECAPTURE.id) app.closeRootSession()
                if (mode == "debug") app.recordings.checkSpace()
                val (session, backend) = activateConfig(targetConfig, ca, expected)
                check(Bridge.invoke("health").optBoolean("Healthy")) { "抓包方式已断开" }
                handler.post {
                    if (destroyed) return@post
                    if (mode != "debug") floating.hide()
                    serviceSession = session
                    app.activated(mode, session, backend, setup, plan.previous, plan.remote)
                    if (mode == "guard") app.restoreFailed = false
                    if (restoring) app.message = "日常防护已恢复"
                    startForeground(41, notice(0))
                    active = true
                    lastPending = 0
                    lastReport = ""
                    lastMarks = 0
                    lastPaused = false
                    lastWaiting = false
                    verifyTicks = 0
                    unpinHeartbeatAtMs = android.os.SystemClock.elapsedRealtime()
                    handler.removeCallbacks(monitor)
                    handler.post(monitor)
                    app.capture.finish(plan)
                }
            } catch (ex: Exception) {
                if (destroyed) return@execute
                val reason =
                    ex.message
                        ?: "${Backend.from(targetConfig.str("Backend")).label}启动失败"
                val failure = if (mode == "debug" && targetConfig.str("Backend") == Backend.ROOT_PROXY.id) {
                    when (ex) {
                        is RootAccessDenied -> "root_required"
                        is RootUnavailable -> "root_unavailable"
                        is RootPacketPathUnavailable -> "packets_require_root_tun"
                        else -> "switch_failed"
                    }
                } else "switch_failed"
                // The observer verifies its local connection before switching sessions.
                // A failed handshake leaves the original guard and its sockets intact.
                if (fallbackGuardConfig != null && targetConfig.str("Backend") == Backend.ECAPTURE.id &&
                    app.activeBackend == fallbackGuardConfig.str("Backend") && Bridge.invoke("health").optBoolean("Healthy")
                ) {
                    handler.post {
                        if (destroyed) return@post
                        app.message = "日常防护仍在运行 · $reason"
                        app.capture.finish(plan, failure)
                    }
                    return@execute
                }
                val restored =
                    if (fallbackGuardConfig != null) {
                        runCatching { activateConfig(fallbackGuardConfig, null) }.getOrNull()
                    } else null
                handler.post {
                    if (destroyed) return@post
                    if (restored != null) {
                        serviceSession = restored.first
                        app.activated("guard", restored.first, restored.second)
                        startForeground(41, notice(0))
                        active = true
                        lastPending = 0
                        lastWaiting = false
                        verifyTicks = 0
                        handler.removeCallbacks(monitor)
                        handler.post(monitor)
                        app.message = "抓包启动失败，已恢复防护 · $reason"
                        app.capture.finish(plan, failure)
                    } else {
                        app.restoreFailed = restoring || wasGuard
                        app.message = if (app.restoreFailed) "日常防护未恢复 · $reason" else reason
                        app.capture.shutdown(plan, failure)
                    }
                }
            }
        }
    }

    private fun activateConfig(config: Json, ca: String?, expected: RootCoverage? = null): Pair<String, String> {
        val backend = Backend.from(config.str("Backend"))
        val apps = CaptureApps.from(config)
        require(apps.ready) { "请重新选择目标应用" }
        val uids = targetUids(apps)
        if (config.optJSONObject("Recording")?.optBoolean("Packets") == true) {
            check(exclusiveTarget(apps, uids)) {
                "录制原始包需要选择一个独占 UID 的应用"
            }
        }
        return when (backend) {
            Backend.ROOT_PROXY -> activateTProxy(config, ca, apps, uids, expected)
            Backend.VPN -> activateVpn(config, ca, apps)
            Backend.ECAPTURE -> activateObserver(config, apps, uids)
        }
    }

    private fun activateObserver(config: Json, apps: CaptureApps, uids: Map<String, Int>): Pair<String, String> {
        val managed = config.optBoolean("AutoObserver")
        // The probe accepts exactly one UID. Multi-app and exclusion scopes
        // filter events in the observer before any payload is stored.
        val target = apps.single
        val uid = uids[target]
        require(!managed || uid != 0) { "eCapture 无法单独采集 UID 0 的应用" }
        val exclusiveUid =
            uid != null && uid > 0 &&
                packageManager.getPackagesForUid(uid)?.singleOrNull() == target
        val collector =
            if (managed) ManagedObserver.start(app, uid ?: 0, exclusiveUid, config)
            else null
        try {
            // The installed package may change while waiting for the Root prompt.
            check(!destroyed) { "抓包服务已关闭" }
            if (managed) check(targetUids(apps) == uids) { "目标应用已变更，请重试" }
            val result = Bridge.invoke("switch", "Config" to config)
            val id = result.getString("Session")
            app.attachBackend(collector, Backend.ECAPTURE.id, target)
            if (destroyed) {
                app.closeRootSession()
                Bridge.invoke("switch", "Config" to json("Mode" to "off"))
                error("抓包服务已关闭")
            }
            return id to Backend.ECAPTURE.id
        } catch (ex: Exception) {
            collector?.close()
            throw ex
        }
    }

    private fun activateTProxy(
        config: Json, ca: String?, apps: CaptureApps, uids: Map<String, Int>, expected: RootCoverage?,
    ): Pair<String, String> {
        // Acquire Root before disrupting any running guard tunnel or engine state.
        val packets = config.optJSONObject("Recording")?.optBoolean("Packets") == true
        val proxy = RootProxy.open(this)
        var switched = false
        try {
            check(!destroyed && uids == targetUids(apps)) { "抓包服务或目标应用已变更，请重试" }
            app.closeRootSession()
            val result = proxy.openTun(this).use { tun ->
                if (packets && tun == null) throw RootPacketPathUnavailable()
                Bridge.invoke("switch", "Config" to config, "Data" to ca, "FD" to (tun?.detachFd() ?: 0))
            }
            switched = true
            val session = result.getString("Session")
            val port4 = result.optInt("Port4")
            val port6 = result.optInt("Port6")
            // Only an exclusive single UID can bypass per-socket owner lookups.
            val exclusive = uids[apps.single]?.let { packageManager.getPackagesForUid(it)?.singleOrNull() }
            if (packets) check(exclusive == apps.single && uids == targetUids(apps)) {
                "录制原始包需要选择一个独占 UID 的应用"
            }
            app.attachBackend(proxy, "tproxy", exclusive?.takeIf { it == apps.single }.orEmpty())
            proxy.setup(Process.myUid(), apps.mode, uids.values.toSet(), port4, port6, result.optBoolean("TUN"), expected, packets)
            check(!destroyed) { "抓包服务已关闭" }
            return session to "tproxy"
        } catch (ex: Exception) {
            app.closeRootSession()
            proxy.close()
            if (switched) {
                runCatching { Bridge.invoke("switch", "Config" to json("Mode" to "off")) }
            }
            throw ex
        }
    }

    private fun activateVpn(config: Json, ca: String?, apps: CaptureApps): Pair<String, String> {
        check(prepare(this) == null) { "缺少 VPN 授权" }
        app.closeRootSession()
        val builder =
            Builder()
                .setSession("AxiomCap")
                .setMtu(1500)
                .addAddress("10.193.0.1", 32)
                .addRoute("0.0.0.0", 0)
                .addAddress("fd21:ac::1", 128)
                .addRoute("::", 0)
                .setBlocking(false)
                .setMetered(false)
        if (apps.mode == AppMode.INCLUDE) {
            apps.packages.forEach { builder.addAllowedApplication(it) }
        } else {
            builder.addDisallowedApplication(packageName)
            apps.packages.forEach { builder.addDisallowedApplication(it) }
        }
        check(!destroyed) { "抓包服务已关闭" }
        val tun = checkNotNull(builder.establish()) { "VPN 建立失败" }
        app.attachBackend(null, "vpn", apps.single)
        val result =
            Bridge.invoke("switch", "Config" to config, "Data" to ca, "FD" to tun.detachFd())
        return result.getString("Session") to "vpn"
    }

    internal fun detach() {
        destroyed = true
        preparing?.cancel()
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
            app.message = "VPN 权限已被收回"
            if (active && !app.busy && app.debug && app.resumeGuard && app.guardBackend != "vpn") {
                lostBackend()
            } else app.capture.shutdown()
        }
    }

    override fun onDestroy() {
        destroyed = true
        floating.hide()
        active = false
        worker.shutdownNow()
        handler.removeCallbacks(monitor)
        if (app.capture.service === this) app.capture.shutdown()
        super.onDestroy()
    }
}
