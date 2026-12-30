package dev.axiomcap

import android.Manifest
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Process
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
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

// Rebind only after invalidating the previous interface. Late callbacks
// belong to the old listener and cannot close its successor.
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

    // Discovery is a hint, never proof of identity. Publish a rotating
    // instance name, no public-key fingerprint or personal device name.
    private val nsd = app.getSystemService(NsdManager::class.java)
    private val registration = object : NsdManager.RegistrationListener {
        override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) = Unit
        override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) = Unit
        override fun onServiceRegistered(info: NsdServiceInfo) = Unit
        override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
    }

    fun announce(port: Int) {
        runCatching {
            val service = NsdServiceInfo().apply {
                serviceName = "AxiomCap-" + window.take(8)
                serviceType = "_axiomcap._tcp"
                this.port = port
                if (Build.VERSION.SDK_INT >= 33) network = link.network
            }
            nsd.registerService(service, NsdManager.PROTOCOL_DNS_SD, registration)
        }
    }

    fun close() {
        runCatching { nsd.unregisterService(registration) }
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
    fun open() {
        if (!lan) remote.start()
        else if (app.lanAllowed()) remote.startLan() else remote.permissionDenied()
    }
    val permit = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { open() }
    Act(if (lan) "开启局域网连接" else "开启 ADB 连接", modifier, enabled = !remote.busy) {
        val permissions = buildList {
            if (Build.VERSION.SDK_INT >= 37 && lan && !app.lanAllowed()) add(Manifest.permission.ACCESS_LOCAL_NETWORK)
            if (Build.VERSION.SDK_INT >= 33 && remote.standby.enabled &&
                app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (permissions.isEmpty()) open() else permit.launch(permissions.toTypedArray())
    }
}

@Composable
private fun ConnectionCode(value: String) {
    // Wrap between arguments while keeping one complete line for accessibility.
    FlowRow(
        Modifier.fillMaxWidth().gutter()
            .background(Base, Soft)
            .border(1.dp, Hair, Soft)
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .clearAndSetSemantics { text = AnnotatedString(value) },
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        for (part in value.split(' ')) Label(part, size = 13, mono = true)
    }
}

@Composable
internal fun ConnectionInstructions(state: RemoteState) {
    val adb = state.lan.isEmpty()
    val host = if (adb) "127.0.0.1" else state.lan.substringBefore('/')
    val address = "$host:${state.port}"
    val connect = "axiomcap-mcp connect " + if (state.port == 9527) host else address
    Section(if (adb) "ADB 转发" else "局域网连接", "已开启")
    val setup = state.setup
    if (setup != null) {
        val prompt = if (adb) "请通过 ADB 端口转发访问 ${setup.url} 并按指引连接 AxiomCap"
            else "访问 ${setup.url} 并根据指引配对抓包程序"
        Section("AI 自动配置") {
            CopyTextButton("复制给 AI", prompt, showLabel = true)
        }
        ConnectionCode(prompt)
        Note(if (adb) "把这句话发给能在电脑上运行 ADB 的 AI，它会自动转发端口并完成配置。"
            else "请在可信局域网内使用。仅查看指引和下载文件使用 HTTP，配对及后续连接均使用 HTTPS（自签名证书）。")
        HLine(Modifier.fillMaxWidth().gutter()) {
            Label("引导页 SHA-256（可选核对）", Modifier.weight(1f), 13, Muted)
            CopyTextButton("复制引导页校验值", setup.sha256)
        }
        FlowRow(
            Modifier.fillMaxWidth().gutter().padding(bottom = 12.dp)
                .clearAndSetSemantics { text = AnnotatedString(setup.sha256) },
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            maxItemsInEachRow = 4,
        ) {
            for (group in setup.sha256.chunked(8)) Label(group, size = 13, color = Muted, mono = true)
        }
        DividerLine()
        if (adb) {
            var manual by remember(state.window) { mutableStateOf(false) }
            Setting("手动连接", value = if (manual) "收起" else "展开") { manual = !manual }
            if (!manual) return
        }
    } else Note("AI 下载服务暂不可用，仍可使用下方命令连接。", true)
    InfoRow("设备地址", address, true)
    if (adb) {
        val forward = "adb forward --no-rebind tcp:${state.port} tcp:${state.port}"
        Section("电脑上先转发端口") { CopyTextButton("复制", forward) }
        ConnectionCode(forward)
    }
    Section("电脑连接命令") { CopyTextButton("复制", connect) }
    ConnectionCode(connect)
    Note("配对后运行 axiomcap-mcp web 打开网页。AI 客户端只需配置一次 axiomcap-mcp serve。")
}
