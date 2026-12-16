package dev.axiomcap

import android.app.*
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import android.os.Process
import java.util.concurrent.Executors

class CaptureService : VpnService() {
    private val app
        get() = application as CapApp

    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "axiomcap-capture").apply { isDaemon = true }
    }
    private var lastPending = -1
    private var lastWaiting = false
    private var active = false
    private var verifyTicks = 0
    @Volatile private var verifyingRoot = false

    private fun notice(n: Int, waiting: Boolean = false): Notification {
        val jump =
            Intent(this, MainActivity::class.java)
                .putExtra("pending", n > 0)
                .putExtra("guard", app.guarding)
                .putExtra("capture", app.debug)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val subtitle =
            when {
                n > 0 -> "点按处理，超时将终止"
                app.guarding -> app.guardTarget.ifBlank { "全部应用（不含自身）" }
                else -> "${app.captureSetup.backendLabel} · ${app.captureSetup.scope}"
            }
        return Notification.Builder(this, "vpn")
            .setSmallIcon(R.drawable.notify)
            .setContentTitle(
                when {
                    n > 0 -> "$n 个断点等待处理"
                    app.debug -> "AxiomCap · 抓包中"
                    else -> "AxiomCap · 日常防护"
                }
            )
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(this, 1, jump, flags))
            .addAction(
                Notification.Action.Builder(
                        null,
                        if (app.debug) "停止抓包" else "关闭防护",
                        if (waiting)
                            PendingIntent.getActivity(
                                this,
                                3,
                                Intent(this, MainActivity::class.java).putExtra("askStop", true),
                                flags,
                            )
                        else
                            PendingIntent.getService(
                                this,
                                2,
                                Intent(this, CaptureService::class.java)
                                    .setAction(if (app.debug) "end" else "off"),
                                flags,
                            ),
                    )
                    .build()
            )
            .build()
    }

    private val monitor =
        object : Runnable {
            override fun run() {
                if (!active || !app.running) return
                val health = Bridge.invoke("health")
                val backend = app.activeBackend
                if (!health.optBoolean("Healthy")) {
                    app.message =
                        if (backend == "tproxy") "Root 透明代理已断开，停止处理流量"
                        else "VPN 已断开，停止处理流量"
                    finishCapture()
                    return
                }
                if (backend == "tproxy") {
                    if (!app.rootProxyAlive()) {
                        app.message = "Root 透明代理已断开，停止处理流量"
                        finishCapture()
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
                                        finishCapture()
                                    }
                                }
                            }
                        }
                    }
                }
                val count = health.optInt("Pending")
                val waiting = count > 0
                val n = if (app.pendingAlerts) count else 0
                if (n != lastPending || lastWaiting != waiting) {
                    lastWaiting = waiting
                    notifications.notify(41, notice(n, waiting))
                    lastPending = n
                }
                handler.postDelayed(this, if (app.debug) 650L else 15000L)
            }
        }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val mode =
            when (action) {
                "debug",
                "guard" -> action
                "end" -> {
                    if (!app.debug) return START_NOT_STICKY
                    val pending = Bridge.invoke("health").optInt("Pending")
                    if (pending > 0) {
                        notifications.notify(
                            41,
                            notice(if (app.pendingAlerts) pending else 0, true),
                        )
                        return START_NOT_STICKY
                    }
                    if (!app.resumeGuard) {
                        finishCapture()
                        return START_NOT_STICKY
                    }
                    "guard"
                }
                else -> {
                    if (!app.debug) finishCapture()
                    return START_NOT_STICKY
                }
            }
        val wasGuard = app.guarding
        val restoring = mode == "guard" && app.debug && app.resumeGuard
        val targetConfig = app.config(mode)
        val fallbackGuardConfig = if (wasGuard && mode == "debug") app.config("guard") else null
        val ca = if (targetConfig.optBoolean("HTTPS")) app.certificate?.ca?.encoded else null
        notifications.createNotificationChannel(
            NotificationChannel("vpn", "网络服务", NotificationManager.IMPORTANCE_LOW)
        )
        // Do not publish a new mode until the backend and engine both succeeded.
        if (!active)
            startForeground(
                41,
                Notification.Builder(this, "vpn")
                    .setSmallIcon(R.drawable.notify)
                    .setContentTitle("AxiomCap · 正在启动")
                    .build(),
            )
        worker.execute {
            try {
                val (session, backend) = activateConfig(targetConfig, ca)
                handler.post {
                    app.activated(mode, session, backend)
                    if (mode == "guard") app.restoreFailed = false
                    if (restoring) app.message = "日常防护已恢复"
                    startForeground(41, notice(0))
                    active = true
                    lastPending = 0
                    lastWaiting = false
                    verifyTicks = 0
                    handler.removeCallbacks(monitor)
                    handler.post(monitor)
                    app.busy = false
                }
            } catch (ex: Exception) {
                val reason =
                    ex.message
                        ?: if (targetConfig.str("Backend") == "tproxy") "Root 透明代理启动失败"
                        else "VPN 启动失败"
                val restored =
                    if (fallbackGuardConfig != null) {
                        runCatching { activateConfig(fallbackGuardConfig, null) }.getOrNull()
                    } else null
                handler.post {
                    if (restored != null) {
                        app.activated("guard", restored.first, restored.second)
                        startForeground(41, notice(0))
                        active = true
                        lastPending = 0
                        lastWaiting = false
                        verifyTicks = 0
                        handler.removeCallbacks(monitor)
                        handler.post(monitor)
                        app.message = "抓包启动失败，已恢复防护 · $reason"
                        app.busy = false
                    } else {
                        app.restoreFailed = restoring || wasGuard
                        app.message = if (app.restoreFailed) "日常防护未恢复 · $reason" else reason
                        finishCapture()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun activateConfig(config: Json, ca: String?): Pair<String, String> {
        val backend = normalizeBackend(config.str("Backend"))
        val target = config.str("Target")
        require(target != packageName) { "不能选择 AxiomCap 自身" }
        return if (backend == "tproxy") activateTProxy(config, ca, target)
        else activateVpn(config, ca, target)
    }

    private fun activateTProxy(config: Json, ca: String?, target: String): Pair<String, String> {
        val targetUid =
            if (target.isEmpty()) null
            else
                try {
                    packageManager.getApplicationInfo(target, 0).uid
                } catch (_: PackageManager.NameNotFoundException) {
                    error("未找到目标应用")
                }
        // Acquire Root before disrupting any running guard tunnel or engine state.
        val proxy = RootProxy.open()
        var switched = false
        try {
            app.closeRootProxy()
            val result = Bridge.invoke("switch", "Config" to config, "Data" to ca)
            switched = true
            val session = result.getString("Session")
            val port4 = result.optInt("Port4")
            val port6 = result.optInt("Port6")
            app.attachBackend(proxy, "tproxy", target)
            proxy.setup(Process.myUid(), targetUid, port4, port6)
            return session to "tproxy"
        } catch (ex: Exception) {
            app.closeRootProxy()
            proxy.close()
            if (switched) {
                runCatching { Bridge.invoke("switch", "Config" to json("Mode" to "off")) }
            }
            throw ex
        }
    }

    private fun activateVpn(config: Json, ca: String?, target: String): Pair<String, String> {
        check(prepare(this) == null) { "缺少 VPN 授权" }
        app.closeRootProxy()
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
        if (target.isEmpty()) builder.addDisallowedApplication(packageName)
        else builder.addAllowedApplication(target)
        val tun = checkNotNull(builder.establish()) { "VPN 建立失败" }
        app.attachBackend(null, "vpn", target)
        val result =
            Bridge.invoke("switch", "Config" to config, "Data" to ca, "FD" to tun.detachFd())
        return result.getString("Session") to "vpn"
    }

    private fun finishCapture() {
        active = false
        handler.removeCallbacks(monitor)
        if (app.hasRootProxy()) {
            worker.execute {
                app.closeRootProxy()
                handler.post {
                    app.shutdown()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
            return
        }
        app.shutdown()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onRevoke() {
        handler.post {
            if (!active || !app.running || app.activeBackend != "vpn") return@post
            app.message = "VPN 权限已被收回"
            finishCapture()
        }
    }

    override fun onDestroy() {
        active = false
        handler.removeCallbacks(monitor)
        val hadRoot = app.hasRootProxy()
        if (hadRoot) {
            val cleanup = Thread({ app.closeRootProxy() }, "axiomcap-root-stop")
            cleanup.start()
            runCatching { cleanup.join(2_000L) }
        }
        worker.shutdownNow()
        if (app.running) app.shutdown()
        super.onDestroy()
    }
}
