package dev.netlab

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent

// Only in the isolated NetLab debug APK. The sender and the VPN are separate
// UIDs. Foreground the scheduled transfer without changing AxiomCap's policy.
class TrafficService : Service() {
    companion object {
        @Volatile var active = false
            private set
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        check(packageName == "dev.netlab.devicetest")
        val channel = "test-traffic"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channel, "NetLab 测试流量", NotificationManager.IMPORTANCE_LOW))
        startForeground(7, Notification.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_netlab)
            .setContentTitle("NetLab 正在发送测试请求")
            .setOngoing(true)
            .build())
        active = true
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        active = false
        super.onDestroy()
    }
}
