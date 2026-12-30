package dev.axiomcap

import android.app.NotificationManager
import android.net.NetworkCapabilities
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class NetworkLossTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as CapApp

    // Only the disposable emulator case changes network settings itself.
    @Test fun disconnectWifi() = checkLoss("disconnect")

    @Test fun addressCallback() = checkLoss("callback")

    // Wait for the test operator to reconnect, switch Wi-Fi or renew DHCP.
    // Require evidence from the actual link before counting a transition.
    @Test fun observeLinkChange() = checkLoss("observe")

    private fun checkLoss(mode: String) = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val emulator = Build.HARDWARE in setOf("ranchu", "goldfish")
        check(app.packageName == "dev.axiomcap.devicetest" && !app.running && !app.hasVpn)
        check(if (emulator) args.getString("isolatedWifi") == "true"
            else mode != "disconnect" && args.getString("isolatedDevice") == "true")
        val change = args.getString("linkChange")
        if (mode == "observe") assumeTrue(change in setOf("reconnect", "dhcp"))
        val log = File(app.cacheDir, "link-loss")
        log.writeText("")
        val link = checkNotNull(app.lanLink())
        fun wifi(l: LanLink) = app.connectivity.getNetworkCapabilities(l.network)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        check(wifi(link))
        val remote = app.remote
        val pc = RemoteComputer(link.cidr.substringBefore('/'))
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
            check(first.lan == link.cidr && app.lanLink() == link)
            pc.pair(first.port)
            withContext(Dispatchers.Main) { activity.finish() }
            withTimeout(8000) { while (!activity.isDestroyed) delay(50) }
            check(pc.post(first.port, "capture_status").getBoolean("standby"))
            log.appendText("ready $mode\n")
            try {
                if (mode == "disconnect") {
                    shell("svc wifi disable")
                } else if (mode == "callback") {
                    // Inject only the framework event. Keep the original address
                    // reachable, so transport loss cannot mask a stale listener.
                    val watch = LanWatch(app, link, first.window, remote::networkLost)
                    val same = checkNotNull(app.connectivity.getLinkProperties(link.network))
                    watch.onLinkPropertiesChanged(link.network, same)
                    withContext(Dispatchers.Main) { check(remote.state.window == first.window && remote.standby.active) }
                    val old = if (link.cidr.startsWith("192.168.")) "10.0.0.8/24" else "192.168.0.8/24"
                    val changed = LanWatch(app, link.copy(cidr = old), first.window, remote::networkLost)
                    changed.onLinkPropertiesChanged(link.network, same)
                }
                withTimeout(if (mode == "observe") 120_000L else 30_000L) {
                    while (remote.state.window == first.window) delay(100)
                }
                check(remote.standby.active && manager.activeNotifications.any { it.id == 42 })
                if (mode == "disconnect") check(remote.state.port == 0 && remote.reconnecting)
                log.appendText("old listener closed, standby retained\n")
            } finally {
                if (mode == "disconnect") shell("svc wifi enable")
            }
            val restored = withTimeout(60_000) {
                var current: LanLink?
                do {
                    delay(250)
                    current = app.lanLink()
                } while (current == null || !wifi(current) || mode == "observe" && current == link)
                current
            }
            val networkChanged = restored.network != link.network
            val ipChanged = restored.cidr.substringBefore('/') != link.cidr.substringBefore('/')
            val dhcp = Build.VERSION.SDK_INT >= 30 &&
                app.connectivity.getLinkProperties(restored.network)?.dhcpServerAddress != null
            log.appendText("restored networkChanged=$networkChanged ipChanged=$ipChanged dhcp=$dhcp\n")
            withTimeout(12_000) { while (remote.reconnecting || remote.state.port == 0) delay(50) }
            val next = remote.state
            check(next.lan == restored.cidr && next.window != first.window && next.peers.any { it.id == pc.id })
            pc.host = next.lan.substringBefore('/')
            check(pc.post(next.port, "capture_status").getBoolean("standby"))
            withContext(Dispatchers.Main) { remote.stop(first.window) }
            check(remote.state.window == next.window && remote.standby.active)
            log.appendText("automatically rebound and paired key accepted\n")
            if (mode == "observe") {
                if (change == "dhcp") check(!networkChanged && ipChanged && dhcp)
                else check(networkChanged)
            }
        } finally {
            pc.revoke()
            withContext(Dispatchers.Main) { remote.stop(); activity.finish() }
            withTimeout(8000) { while (remote.state.port != 0 || remote.standby.active) delay(50) }
        }
        Unit
    }
}
