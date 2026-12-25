package dev.axiomcap

import android.Manifest
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Process
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import java.net.Inet4Address
import kotlinx.coroutines.*

internal data class LanLink(val network: Network, val cidr: String)

internal fun CapApp.lanAllowed() = Build.VERSION.SDK_INT < 37 ||
    checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

private fun LinkProperties.privateLink(): String? {
    val link = linkAddresses.firstOrNull {
        it.address is Inet4Address && it.address.isSiteLocalAddress && it.prefixLength in 1..31
    } ?: return null
    return "${link.address.hostAddress}/${link.prefixLength}"
}

internal fun CapApp.lanLink(): LanLink? {
    if (!lanAllowed()) return null
    return try {
        val network = connectivity.activeNetwork ?: return null
        val caps = connectivity.getNetworkCapabilities(network) ?: return null
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
            !(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) return null
        LanLink(network, connectivity.getLinkProperties(network)?.privateLink() ?: return null)
    } catch (_: SecurityException) {
        null
    }
}

// Owned by the application. Switching even to a network with the same IP
// requires a new identity and fresh phone grants. Late callbacks are scoped
// to the old listener, including when the workspace has already closed.
internal class LanWatch(private val app: CapApp, private val link: LanLink, val window: String,
    private val lost: (String) -> Unit) : ConnectivityManager.NetworkCallback() {
    private var monitor: Job? = null
    // A default callback can follow our own tunnel even when this UID
    // is excluded from it. Keep observing the original physical link too.
    private val physical = object : ConnectivityManager.NetworkCallback() {
        override fun onLost(network: Network) = this@LanWatch.onLost(network)
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) =
            this@LanWatch.onLinkPropertiesChanged(network, properties)
    }

    fun start(): Boolean {
        try {
            app.connectivity.registerNetworkCallback(NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), physical)
            app.connectivity.registerDefaultNetworkCallback(this)
        } catch (_: RuntimeException) {
            close()
            return false
        }
        monitor = app.tasks.launch {
            while (isActive) {
                if (withContext(Dispatchers.IO) { app.lanLink() } != link) {
                    lost(window)
                    return@launch
                }
                // Permission changes need not generate a network callback.
                delay(5000)
            }
        }
        return true
    }

    fun close() {
        monitor?.cancel()
        runCatching { app.connectivity.unregisterNetworkCallback(physical) }
        runCatching { app.connectivity.unregisterNetworkCallback(this) }
    }

    private fun invalidate() = app.mainExecutor.execute { lost(window) }

    override fun onLost(network: Network) {
        if (network == link.network) invalidate()
    }

    // Wait for the capabilities delivered immediately after onAvailable.
    // A WIFI transport alone is insufficient: a VPN can also advertise it.
    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
        if (network == link.network) return
        if (Build.VERSION.SDK_INT >= 30 && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            caps.ownerUid == Process.myUid()) {
            app.tasks.launch {
                if (withContext(Dispatchers.IO) { app.lanLink() } != link) lost(window)
            }
        } else invalidate()
    }

    override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
        if (network == link.network && properties.privateLink() != link.cidr) invalidate()
    }
}

@Composable
internal fun StartRemoteButton(app: CapApp, lan: Boolean, modifier: Modifier) {
    val remote = app.remote
    val permit = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) remote.startLan() else remote.permissionDenied()
    }
    Act(if (lan) "开启局域网 30 分钟" else "开启 30 分钟", modifier, enabled = !remote.busy) {
        when {
            !lan -> remote.start()
            Build.VERSION.SDK_INT >= 37 && !app.lanAllowed() -> permit.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
            else -> remote.startLan()
        }
    }
}

@Composable
internal fun LanInstructions(remote: RemoteAccess) {
    val state = remote.state
    val address = "${state.lan.substringBefore('/')}:${state.port}"
    val args = "-lan $address -pin ${state.pin}"
    var open by remember(state.pairUntilMs) { mutableStateOf(state.pairUntilMs > System.currentTimeMillis()) }
    LaunchedEffect(state.pairUntilMs) {
        delay((state.pairUntilMs - System.currentTimeMillis()).coerceAtLeast(0))
        open = false
    }
    InfoRow("局域网 HTTPS", address, mono = true)
    Section("本次证书指纹", "SHA-256") { CopyTextButton("复制指纹", state.pin) }
    Label(state.pin.chunked(8).joinToString(" "), Modifier.gutter(), mono = true)
    Note("在同一子网的可信电脑上运行连接程序，使用完整指纹。网页打开程序显示的本机地址。MCP 用相同参数，去掉 -web。")
    Section("电脑网页") { CopyTextButton("复制网页命令", "axiom-mcp -web $args") }
    Label("axiom-mcp -web $args", Modifier.gutter(), 13, mono = true)
    Section("MCP 参数") { CopyTextButton("复制 MCP 参数", args) }
    if (open) Note("接受新配对至 ${stamp(state.pairUntilMs)}。更换网络或地址将关闭远程并撤销授权。")
    else {
        Note("新配对已关闭。已授权的连接可继续使用。")
        Act("再次允许配对 2 分钟", Modifier.gutter(), Style.Alt, !remote.busy) { remote.openPairing() }
    }
}
