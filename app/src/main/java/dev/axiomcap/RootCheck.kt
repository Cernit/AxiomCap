package dev.axiomcap

import android.net.Network
import android.net.RouteInfo
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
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
        return "无法确认当前网络的默认路由。"
    }
    return when {
        network == null -> "当前没有默认网络，只能确认本机转发能力。"
        routes == null -> "无法确认当前网络的默认路由。"
        routes.isEmpty() -> "当前网络未报告默认路由，可能只能访问部分地址。"
        routes.none { it.destination.address is Inet6Address } ->
            "当前网络未报告 IPv6 默认路由，可能没有 IPv6 流量。"
        routes.none { it.destination.address is Inet4Address } ->
            "当前网络未报告 IPv4 默认路由，IPv4 连接可能依赖地址转换。"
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
        checking -> "检测中…"
        coverage == null -> "未能确认"
        !coverage.usable -> "无可用路径"
        coverage.complete -> "双栈可转发"
        else -> "部分直连"
    }
}

@Composable
internal fun RootCheckDetails(app: CapApp, check: RootCheck?) {
    when {
        check == null || check.checking -> {
            LinearProgressIndicator(Modifier.gutter().fillMaxWidth())
            Note("正在后台检测 IPv4、IPv6 转发能力，可直接开始抓包。")
        }
        check.coverage == null -> Note("检测未完成 · ${check.issue}", true)
        else -> {
            Note("检测结果仅供参考，实际转发范围以启动时为准。")
            val note = check.networkNote ?: remember { app.rootNetworkNote() }
            if (note.isNotEmpty()) Note(note)
            RootPaths(app, check.coverage)
        }
    }
}

@Composable
internal fun RootPaths(app: CapApp, c: RootCoverage) {
    if (!c.usable) Note("没有可用的转发路径。请检查系统支持或选择本地 VPN。", true)
    else if (!c.complete) Note(c.status + "。直连流量不会经过 AxiomCap。", true)
    InfoRow("IPv4 TCP", c.tcp4.label, color = if (c.tcp4.forwarded) Ink else Gold)
    InfoRow("IPv6 TCP", c.tcp6.label, color = if (c.tcp6.forwarded) Ink else Gold)
    InfoRow("IPv4 UDP", c.udp4.label, color = if (c.udp4.forwarded) Ink else Gold)
    InfoRow("IPv6 UDP", c.udp6.label, color = if (c.udp6.forwarded) Ink else Gold)
    val https = app.methodSetup.https && !app.httpsPolicy.bypass
    InfoRow("HTTP/1.x、HTTP/2", c.tcpLabel, color = if (c.tcp4.forwarded && c.tcp6.forwarded) Ink else Gold)
    InfoRow("HTTP/3", when {
        !c.udp -> "不可用"
        !https -> "加密透传 · ${c.udpLabel}"
        else -> c.udpLabel
    }, color = if (https && c.udp4.forwarded && c.udp6.forwarded) Ink else Gold)
    if (c.udp) Note(
        if (https) "HTTP/3 支持 QUIC v1、v2。应用需信任抓包证书，新连接需提供范围内的服务器名并协商 h3。"
        else "当前 HTTPS 加密透传。HTTP/3 可查看加密数据报和可识别的握手信息。"
    )
    if (listOf(c.tcp4, c.tcp6).any { it == TcpPath.TUN || it == TcpPath.TPROXY })
        Note("TUN 和 TPROXY 不占用系统 VPN。启动抓包时，已有的 TCP 连接可能需要重连。")
    val proxySnapshot = remember(c) { app.localProxySnapshot() }
    val blockedV4Proxy = proxySnapshot.endpoints.any { it.family == 4 } && c.tcp4 != TcpPath.REDIRECT
    val blockedV6Proxy = proxySnapshot.endpoints.any { it.family == 6 } && c.tcp6 != TcpPath.REDIRECT &&
        proxySnapshot.endpoints.none { it.family == 4 && c.tcp4 == TcpPath.REDIRECT }
    if (blockedV4Proxy || blockedV6Proxy) {
        Note("检测到 VPN/系统本机 HTTP 代理，但当前系统不支持对应协议族的 nat REDIRECT，无法接管回环代理流量；请先关闭代理软件中的「系统代理」。", true)
    } else if (proxySnapshot.hasPac) {
        Note("检测到系统代理使用 PAC 脚本，若应用走本机回环代理，请关闭代理软件中的「系统代理」或改用纯 TUN 模式。")
    }
}
