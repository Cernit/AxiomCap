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
    private var active = false

    private fun notice(n: Int): Notification {
        val jump = Intent(this, MainActivity::class.java).putExtra("pending", n > 0)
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
            .setContentText(if (n > 0) "点按处理，超时将终止" else app.setup.scope)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(this, 1, jump, flags))
            .addAction(
                Notification.Action.Builder(
                        null,
                        "全部停止",
                        PendingIntent.getService(
                            this,
                            2,
                            Intent(this, CaptureService::class.java).setAction("off"),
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
                if (!active) return
                val health = Bridge.invoke("health")
                if (!health.optBoolean("Healthy")) {
                    app.message = "VPN 已断开，停止处理流量"
                    finishCapture()
                    return
                }
                val n = if (app.pendingAlerts) health.optInt("Pending") else 0
                if (n != lastPending) {
                    notifications.notify(41, notice(n))
                    lastPending = n
                }
                handler.postDelayed(this, if (app.debug) 650L else 15000L)
            }
        }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val mode = intent?.action
        if (mode !in listOf("debug", "guard")) {
            finishCapture()
            return START_NOT_STICKY
        }
        notifications.createNotificationChannel(
            NotificationChannel("vpn", "抓包与防护", NotificationManager.IMPORTANCE_LOW)
        )
        try {
            app.mode = mode!!
            startForeground(41, notice(0))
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
            val target = app.setup.target
            require(target != packageName) { "不能选择 AxiomCap 自身" }
            if (target.isEmpty()) builder.addDisallowedApplication(packageName)
            else builder.addAllowedApplication(target)
            val tun = checkNotNull(builder.establish()) { "VPN 建立失败" }
            Bridge.invoke("switch", "Config" to app.config(mode), "FD" to tun.detachFd())
            active = true
            lastPending = 0
            handler.removeCallbacks(monitor)
            handler.post(monitor)
        } catch (ex: Exception) {
            app.message = ex.message ?: "VPN 启动失败"
            finishCapture()
        } finally {
            app.busy = false
        }
        return START_NOT_STICKY
    }

    private fun finishCapture() {
        active = false
        handler.removeCallbacks(monitor)
        if (!app.setup.lab) app.shutdown()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onRevoke() {
        handler.post {
            app.message = "VPN 权限已被收回"
            finishCapture()
        }
    }

    override fun onDestroy() {
        active = false
        handler.removeCallbacks(monitor)
        if (app.running && !app.setup.lab) app.shutdown()
        super.onDestroy()
    }
}
