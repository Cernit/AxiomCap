package dev.axiomcap

import android.app.*
import android.content.Intent
import android.os.Build
import androidx.compose.runtime.*
import androidx.core.content.edit
import androidx.core.net.toUri
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val CHANNEL = "remote_standby"
private const val NOTICE = 42
private const val START = "standby"
private const val CLOSE = "closeRemote"

// All ownership changes run on the main thread. The preference alone never
// opens a listener. Each foreground start needs a fresh in-memory request.
internal class RemoteStandby(private val app: CapApp) {
    private val prefs = app.getSharedPreferences("remote", Application.MODE_PRIVATE)
    private val notifications = app.getSystemService(NotificationManager::class.java)
    private val manager = app.getSystemService(ActivityManager::class.java)
    private var window = ""
    private var request = ""
    private var owner by mutableStateOf<RemoteStandbyService?>(null)
    val active get() = owner != null
    // Only a user-opened listener can start standby. Respect an explicit opt-out.
    var enabled by mutableStateOf(prefs.getBoolean("standby", true))
        private set
    var backgroundStart by mutableStateOf(false)
        private set
    var issue by mutableStateOf("")
        private set

    fun notificationsAllowed() = notifications.areNotificationsEnabled() &&
        notifications.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE

    fun canStartInBackground() = !manager.isBackgroundRestricted

    fun configure(on: Boolean) {
        issue = ""
        if (on && !notificationsAllowed()) {
            issue = "需允许远程待命通知，请在系统设置中开启。"
            return
        }
        enabled = on
        prefs.edit { putBoolean("standby", on) }
        if (!on) releaseService()
        else update(app.remote.state, opening = true)
    }

    fun update(state: RemoteState, opening: Boolean) {
        // Keep our notification and foreground service alive while waiting
        // for Wi-Fi. Android can block starting a new service in the background.
        if (active && app.remote.reconnecting) {
            if (state.window.isEmpty()) {
                checkHost()
                return
            }
            if (opening) {
                window = state.window
                if (!publish()) failed("网络已变化，无法恢复远程待命。")
                checkHost()
                return
            }
        }
        if (window != state.window) {
            end()
            window = state.window
            backgroundStart = window.isNotEmpty() && canStartInBackground()
        }
        if (opening && enabled && request.isEmpty() && window.isNotEmpty()) {
            issue = ""
            request = UUID.randomUUID().toString()
            val token = request
            try {
                notifications.createNotificationChannel(
                    NotificationChannel(CHANNEL, "远程待命", NotificationManager.IMPORTANCE_LOW))
                if (!notificationsAllowed()) {
                    failed("通知不可用，当前仅提供普通远程连接。")
                    return
                }
                checkNotNull(app.startForegroundService(Intent(app, RemoteStandbyService::class.java)
                    .setAction(START).putExtra("request", token)))
                app.tasks.launch {
                    delay(10_000)
                    if (request == token && !active) failed("待命服务启动超时，请重新开启保活。")
                }
            } catch (_: Exception) {
                failed("系统未允许启动待命服务，请在工作区重新开启保活。")
            }
        }
        checkHost()
    }

    fun checkHost() {
        if (window.isEmpty()) return
        if (active && !notificationsAllowed()) failed("通知已关闭，待命已停止。")
        if (!canStartInBackground()) restrictStart()
    }

    fun foregrounded() {
        if (window.isNotEmpty() && !backgroundStart && canStartInBackground()) {
            backgroundStart = true
            issue = ""
            publish()
        }
    }

    fun restrictStart() {
        if (!backgroundStart) return
        backgroundStart = false
        issue = "系统限制后台启动。仍可查询，开始抓包请打开手机工作区。"
        publish()
    }

    private fun publish() = runCatching {
        Bridge.invoke("remoteStandby", "ID" to window,
            "Device" to json("Standby" to active, "BackgroundStart" to backgroundStart))
    }.isSuccess

    fun receive(service: RemoteStandbyService, intent: Intent?) {
        if (request.isEmpty() || intent?.getStringExtra("request") != request) return
        if (intent.action == CLOSE) {
            if (owner === service) app.remote.stop()
            return
        }
        if (intent.action != START || active) return
        val state = app.remote.state
        if (window != state.window || !notificationsAllowed()) {
            failed("待命条件已变化，请重新检查通知和远程连接。")
            return
        }
        try {
            service.promote(request)
            owner = service
            backgroundStart = canStartInBackground()
            if (!publish()) failed("远程连接已结束。")
        } catch (_: Exception) {
            failed("无法显示前台通知，未启用独立待命。")
        }
    }

    private fun failed(message: String) {
        issue = message
        releaseService()
    }

    fun owns(service: RemoteStandbyService) = owner === service

    fun end() {
        if (window.isEmpty()) return
        backgroundStart = false
        releaseService()
        window = ""
    }

    private fun releaseService() {
        val old = owner
        owner = null
        if (old != null) publish()
        request = ""
        old?.stopForeground(Service.STOP_FOREGROUND_REMOVE)
        old?.stopSelf()
    }

    fun destroyed(service: RemoteStandbyService) {
        if (!owns(service)) return
        owner = null
        backgroundStart = false
        publish()
        issue = "待命服务已中断，远程连接已关闭。"
        app.remote.stop()
    }
}

class RemoteStandbyService : Service() {
    companion object {
        const val MANAGE = "dev.axiomcap.MANAGE_REMOTE"
    }

    private val standby get() = (application as CapApp).remote.standby

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        standby.receive(this, intent)
        if (!standby.owns(this)) {
            // A network loss can cancel the window between startForegroundService
            // and delivery. Even an immediate stop must fulfil Android's foreground
            // start contract. Never attach a stale request to a new window.
            if (intent?.action == START) {
                try {
                    startForeground(NOTICE, Notification.Builder(this, CHANNEL)
                        .setSmallIcon(R.drawable.notify)
                        .setContentTitle("AxiomCap · 正在结束待命")
                        .build())
                } catch (_: RuntimeException) {
                    // Android may have withdrawn foreground eligibility too.
                    // The cancelled start must still stop itself below.
                }
            }
            stopSelfResult(startId)
        }
        return START_NOT_STICKY
    }

    internal fun promote(request: String) {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val manage = PendingIntent.getActivity(this, NOTICE,
            Intent(this, MainActivity::class.java).setAction(MANAGE), flags)
        val stop = PendingIntent.getService(this, NOTICE,
            Intent(this, RemoteStandbyService::class.java).setAction(CLOSE)
                .setData("axiomcap://remote/$request".toUri()).putExtra("request", request), flags)
        val notice = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.notify)
            .setContentTitle("AxiomCap · 远程待命")
            .setContentText("点按管理已配对的电脑或关闭远程")
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(manage)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .addAction(Notification.Action.Builder(null, "关闭远程", stop).build())
            .apply {
                if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            }
            .build()
        startForeground(NOTICE, notice)
    }

    override fun onDestroy() {
        standby.destroyed(this)
        super.onDestroy()
    }
}
