package dev.axiomcap

import android.app.NotificationManager
import android.net.NetworkCapabilities
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Test

class NetworkLossTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as CapApp

    // Destructive network changes are confined to a disposable emulator.
    @Test fun disconnectWifi() = checkLoss(disconnect = true)

    @Test fun addressCallback() = checkLoss(disconnect = false)

    private fun checkLoss(disconnect: Boolean) = runBlocking {
        check(app.packageName == "dev.axiomcap.phase7" && Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(InstrumentationRegistry.getArguments().getString("isolatedWifi") == "true")
        val link = checkNotNull(app.lanLink())
        check(app.connectivity.getNetworkCapabilities(link.network)!!.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
        val remote = app.remote
        val activity = workspace(app)
        val manager = app.getSystemService(NotificationManager::class.java)
        suspend fun open(): RemoteState {
            withContext(Dispatchers.Main) { remote.startLan() }
            withTimeout(15000) { while (remote.busy || !remote.standby.active) delay(50) }
            return remote.state
        }
        try {
            withContext(Dispatchers.Main) { remote.standby.configure(true) }
            val first = open()
            val pending = postLan(first)
            withContext(Dispatchers.Main) {
                remote.refresh()
                val peer = remote.state.peers.single { it.code == pending.getString("code") }
                remote.approve(peer, emptySet(), true, emptySet(), emptySet(), emptySet(), "", configAccess = "read")
                activity.finish()
            }
            withTimeout(8000) { while (remote.busy || !activity.isDestroyed) delay(50) }
            val token = pending.getString("token")
            check(postLan(first, token, "capture_status").getBoolean("standby"))
            try {
                if (disconnect) {
                    shell("svc wifi disable")
                } else {
                    // Inject only the framework event. Keep the original address
                    // reachable, so transport loss cannot mask a stale listener.
                    val watch = LanWatch(app, link, first.window, remote::stop)
                    val same = checkNotNull(app.connectivity.getLinkProperties(link.network))
                    watch.onLinkPropertiesChanged(link.network, same)
                    withContext(Dispatchers.Main) { check(remote.state.window == first.window && remote.standby.active) }
                    val old = if (link.cidr.startsWith("192.168.")) "10.0.0.8/24" else "192.168.0.8/24"
                    val changed = LanWatch(app, link.copy(cidr = old), first.window, remote::stop)
                    changed.onLinkPropertiesChanged(link.network, same)
                }
                withTimeout(30_000) {
                    while (remote.state.port != 0 || remote.standby.active || manager.activeNotifications.any { it.id == 42 }) delay(100)
                }
                check(Bridge.invoke("remoteStatus").getInt("port") == 0)
            } finally {
                if (disconnect) shell("svc wifi enable")
            }
            withTimeout(60_000) { while (app.lanLink() == null) delay(250) }
            check(Bridge.invoke("remoteStatus").getInt("port") == 0)
            val next = open()
            check(next.pin != first.pin && next.peers.isEmpty())
            check(postLan(next, token).str("error") == "unauthorized")
        } finally {
            withContext(Dispatchers.Main) { remote.stop() }
            withTimeout(8000) { while (remote.state.port != 0) delay(50) }
        }
        Unit
    }
}
