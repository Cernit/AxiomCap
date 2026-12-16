package dev.axiomcap

import android.app.*
import android.content.Intent
import android.net.VpnService
import android.os.Handler
import android.os.Looper

class CaptureService : VpnService() {
    private val app
        get() = application as CapApp

    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val handler = Handler(Looper.getMainLooper())
    private var lastPending = -1
    private var lastWaiting = false
    private var active = false

    private fun notice(n: Int, waiting: Boolean = false): Notification {
        val jump =
            Intent(this, MainActivity::class.java)
                .putExtra("pending", n > 0)
                .putExtra("guard", app.guarding)
                .putExtra("capture", app.debug)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return Notification.Builder(this, "vpn")
            .setSmallIcon(R.drawable.notify)
            .setContentTitle(
                when {
                    n > 0 -> "$n 个断点等待处理"
                    app.debug -> "AxiomCap · 专业调试"
                    else -> "AxiomCap · 日常防护"
                }
            )
            .setContentText(
                if (n > 0) "点按处理，超时将终止"
                else if (app.guarding) app.guardTarget.ifBlank { "全部应用（不含自身）" }
                else app.captureSetup.scope
            )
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
                if (!health.optBoolean("Healthy")) {
                    app.message = "VPN 已断开，停止处理流量"
                    finishCapture()
                    return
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
        notifications.createNotificationChannel(
            NotificationChannel("vpn", "网络服务", NotificationManager.IMPORTANCE_LOW)
        )
        try {
            // Do not publish a new mode until the tunnel and engine both succeeded.
            if (!active)
                startForeground(
                    41,
                    Notification.Builder(this, "vpn")
                        .setSmallIcon(R.drawable.notify)
                        .setContentTitle("AxiomCap · 正在启动")
                        .build(),
                )
            activate(mode)
            if (mode == "guard") app.restoreFailed = false
            if (restoring) app.message = "日常防护已恢复"
        } catch (ex: Exception) {
            val reason = ex.message ?: "VPN 启动失败"
            if (wasGuard && mode == "debug" && runCatching { activate("guard") }.isSuccess) {
                app.message = "抓包启动失败，已恢复防护 · $reason"
            } else {
                app.restoreFailed = restoring || wasGuard
                app.message = if (app.restoreFailed) "日常防护未恢复 · $reason" else reason
                finishCapture()
            }
        } finally {
            app.busy = false
        }
        return START_NOT_STICKY
    }

    private fun activate(mode: String) {
        val config = app.config(mode)
        check(prepare(this) == null) { "缺少 VPN 授权" }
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
        val target = config.str("Target")
        require(target != packageName) { "不能选择 AxiomCap 自身" }
        if (target.isEmpty()) builder.addDisallowedApplication(packageName)
        else builder.addAllowedApplication(target)
        val ca =
            if (config.optBoolean("HTTPS"))
                checkNotNull(DebugCa.load()) { "请先在 HTTPS 调试中导出并安装调试证书" }.encoded
            else null
        val tun = checkNotNull(builder.establish()) { "VPN 建立失败" }
        val result =
            Bridge.invoke("switch", "Config" to config, "Data" to ca, "FD" to tun.detachFd())
        app.activated(mode, result.getString("Session"))
        startForeground(41, notice(0))
        active = true
        lastPending = 0
        lastWaiting = false
        handler.removeCallbacks(monitor)
        handler.post(monitor)
    }

    private fun finishCapture() {
        active = false
        handler.removeCallbacks(monitor)
        app.shutdown()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onRevoke() {
        handler.post {
            if (!active || !app.running) return@post
            app.message = "VPN 权限已被收回"
            finishCapture()
        }
    }

    override fun onDestroy() {
        active = false
        handler.removeCallbacks(monitor)
        if (app.running) app.shutdown()
        super.onDestroy()
    }
}
