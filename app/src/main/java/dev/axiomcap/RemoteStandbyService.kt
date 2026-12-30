package dev.axiomcap

import android.app.*
import android.content.Intent
import android.os.Build
import androidx.compose.runtime.*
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
    private val notifications = app.getSystemService(NotificationManager::class.java)
    private val manager = app.getSystemService(ActivityManager::class.java)
    private var window = ""
    private var request = ""
    private var owner by mutableStateOf<RemoteStandbyService?>(null)
    val active get() = owner != null
    // Only a user-opened listener can start standby. Respect an explicit opt-out.
    val enabled get() = app.workspace.config("standby").getBoolean("standby")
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
            issue = uiText(R.string.allow_remote_standby_notifications_in_system)
            return
        }
        app.workspace.saveDomain("standby", json("standby" to on))
    }

    fun preferenceChanged() {
        issue = ""
        if (!enabled) releaseService()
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
                if (!publish()) failed(uiText(R.string.network_changed_cant_restore_remote_standby))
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
                    NotificationChannel(CHANNEL, uiText(R.string.remote_standby), NotificationManager.IMPORTANCE_LOW))
                if (!notificationsAllowed()) {
                    failed(uiText(R.string.notifications_unavailable_regular_remote_access_only))
                    return
                }
                checkNotNull(app.startForegroundService(Intent(app, RemoteStandbyService::class.java)
                    .setAction(START).putExtra("request", token)))
                app.tasks.launch {
                    delay(10_000)
                    if (request == token && !active) failed(uiText(R.string.standby_startup_timed_out_enable_keep))
                }
            } catch (_: Exception) {
                failed(uiText(R.string.system_denied_standby_startup_enable_keep))
            }
        }
        checkHost()
    }

    fun checkHost() {
        if (window.isEmpty()) return
        if (active && !notificationsAllowed()) failed(uiText(R.string.notifications_disabled_standby_stopped))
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
        issue = uiText(R.string.system_restricts_background_starts_queries_remain)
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
            failed(uiText(R.string.standby_conditions_changed_check_notifications_and))
            return
        }
        try {
            service.promote(request)
            owner = service
            backgroundStart = canStartInBackground()
            if (!publish()) failed(uiText(R.string.remote_connection_ended))
        } catch (_: Exception) {
            failed(uiText(R.string.cant_show_a_foreground_notification_standalone))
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
        issue = uiText(R.string.standby_service_interrupted_remote_access_turned)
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
                        .setContentTitle(uiText(R.string.axiomcap_ending_standby))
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
            .setContentTitle(uiText(R.string.axiomcap_remote_standby))
            .setContentText(uiText(R.string.tap_to_manage_paired_computers_or))
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(manage)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .addAction(Notification.Action.Builder(null, uiText(R.string.turn_off_remote_access), stop).build())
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
