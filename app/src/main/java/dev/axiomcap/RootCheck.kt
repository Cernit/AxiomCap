package dev.axiomcap

import android.net.Network
import android.net.RouteInfo
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import io.github.suqi8.coui.kmp.basic.LinearProgressIndicator
import java.net.Inet4Address
import java.net.Inet6Address

// A local route to our TUN says nothing about the network the app can use
// to reach the origin. Keep this advisory separate from interception support.
internal fun CapApp.rootNetworkNote(): String {
    val network: Network?
    val routes: List<RouteInfo>?
    try {
        network = connectivity.activeNetwork
        routes = network?.let { connectivity.getLinkProperties(it) }?.routes?.filter { it.isDefaultRoute }
    } catch (_: SecurityException) {
        return uiText(R.string.cant_confirm_default_route_for_current)
    }
    return when {
        network == null -> uiText(R.string.no_default_network_only_local_forwarding)
        routes == null -> uiText(R.string.cant_confirm_default_route_for_current)
        routes.isEmpty() -> uiText(R.string.no_default_route_reported_some_destinations)
        routes.none { it.destination.address is Inet6Address } ->
            uiText(R.string.no_ipv6_default_route_reported_ipv6)
        routes.none { it.destination.address is Inet4Address } ->
            uiText(R.string.no_ipv4_default_route_reported_ipv4)
        else -> ""
    }
}

internal data class RootCheck(
    val apps: CaptureApps,
    val coverage: RootCoverage? = null,
    val issue: String = "",
    val networkNote: String? = null,
) {
    val checking get() = coverage == null && issue.isEmpty()
    val summary get() = when {
        checking -> uiText(R.string.checking)
        coverage == null -> uiText(R.string.unconfirmed)
        !coverage.usable -> uiText(R.string.no_available_route)
        coverage.complete -> uiText(R.string.dual_stack_available)
        else -> uiText(R.string.partly_direct)
    }
}

@Composable
internal fun RootCheckDetails(app: CapApp, check: RootCheck?) {
    when {
        check == null || check.checking -> {
            LinearProgressIndicator(Modifier.gutter().fillMaxWidth())
            Note(uiText(R.string.checking_ipv4_and_ipv6_forwarding_in))
        }
        check.coverage == null -> Note(uiText(R.string.check_incomplete, check.issue), true)
        else -> {
            Note(uiText(R.string.results_are_estimates_actual_forwarding_is))
            val note = check.networkNote ?: remember { app.rootNetworkNote() }
            if (note.isNotEmpty()) Note(note)
            RootPaths(app, check.coverage)
        }
    }
}

@Composable
internal fun RootPaths(app: CapApp, c: RootCoverage) {
    if (!c.usable) Note(uiText(R.string.no_forwarding_path_available_check_system), true)
    else if (!c.complete) Note(c.status + uiText(R.string.direct_traffic_does_not_pass_through), true)
    InfoRow("IPv4 TCP", c.tcp4.label, color = if (c.tcp4.forwarded) Ink else Gold)
    InfoRow("IPv6 TCP", c.tcp6.label, color = if (c.tcp6.forwarded) Ink else Gold)
    InfoRow("IPv4 UDP", c.udp4.label, color = if (c.udp4.forwarded) Ink else Gold)
    InfoRow("IPv6 UDP", c.udp6.label, color = if (c.udp6.forwarded) Ink else Gold)
    val https = app.methodSetup.https && !app.httpsPolicy.bypass
    InfoRow("HTTP/1.x、HTTP/2", c.tcpLabel, color = if (c.tcp4.forwarded && c.tcp6.forwarded) Ink else Gold)
    InfoRow("HTTP/3", when {
        !c.udp -> uiText(R.string.unavailable)
        !https -> uiText(R.string.rootcheck_encrypted_passthrough, c.udpLabel)
        else -> c.udpLabel
    }, color = if (https && c.udp4.forwarded && c.udp6.forwarded) Ink else Gold)
    if (c.udp) Note(
        if (https) uiText(R.string.http_supports_quic_v1_and_v2)
        else uiText(R.string.https_passthrough_active_http_shows_encrypted)
    )
    if (listOf(c.tcp4, c.tcp6).any { it == TcpPath.TUN || it == TcpPath.TPROXY })
        Note(uiText(R.string.tun_and_tproxy_leave_the_system))
    val proxySnapshot = remember(c) { app.localProxySnapshot() }
    val blockedV4Proxy = proxySnapshot.endpoints.any { it.family == 4 } && c.tcp4 != TcpPath.REDIRECT
    val blockedV6Proxy = proxySnapshot.endpoints.any { it.family == 6 } && c.tcp6 != TcpPath.REDIRECT &&
        proxySnapshot.endpoints.none { it.family == 4 && c.tcp4 == TcpPath.REDIRECT }
    if (blockedV4Proxy || blockedV6Proxy) {
        Note(uiText(R.string.a_local_vpn_or_system_http), true)
    } else if (proxySnapshot.hasPac) {
        Note(uiText(R.string.system_proxy_uses_a_pac_script))
    }
}
