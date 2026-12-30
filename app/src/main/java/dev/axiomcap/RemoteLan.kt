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
    Act(if (lan) uiText(R.string.enable_lan) else uiText(R.string.enable_adb), modifier, enabled = !remote.busy) {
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
    Section(if (adb) uiText(R.string.adb_forwarding) else uiText(R.string.lan_connection), uiText(R.string.enabled))
    val setup = state.setup
    if (setup != null) {
        val prompt = if (adb) uiText(R.string.adb_setup_prompt, setup.url)
            else uiText(R.string.visit_and_follow_the_instructions_to, setup.url)
        Section(uiText(R.string.ai_setup)) {
            CopyTextButton(uiText(R.string.copy_for_ai), prompt, showLabel = true)
        }
        ConnectionCode(prompt)
        Note(if (adb) uiText(R.string.adb_setup_note)
            else uiText(R.string.use_a_trusted_lan_only_instructions))
        HLine(Modifier.fillMaxWidth().gutter()) {
            Label(uiText(R.string.setup_page_sha_optional_verification), Modifier.weight(1f), 13, Muted)
            CopyTextButton(uiText(R.string.copy_setup_page_checksum), setup.sha256)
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
            Setting(uiText(R.string.manual_connection), value = if (manual) uiText(R.string.collapse) else uiText(R.string.expand)) { manual = !manual }
            if (!manual) return
        }
    } else Note(uiText(R.string.ai_download_service_unavailable_the_command), true)
    InfoRow(uiText(R.string.device_address), address, true)
    if (adb) {
        val forward = "adb forward --no-rebind tcp:${state.port} tcp:${state.port}"
        Section(uiText(R.string.forward_the_port_on_your_computer)) { CopyTextButton(uiText(R.string.remotelan_copy), forward) }
        ConnectionCode(forward)
    }
    Section(uiText(R.string.desktop_connection_command)) { CopyTextButton(uiText(R.string.remotelan_copy), connect) }
    ConnectionCode(connect)
    Note(uiText(R.string.after_pairing_run_axiomcap_mcp_web))
}
