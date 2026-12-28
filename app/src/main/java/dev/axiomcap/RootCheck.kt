package dev.axiomcap

import android.net.Network
import android.net.RouteInfo
import android.os.SystemClock
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import java.net.Inet4Address
import java.net.Inet6Address

// A local route to our TUN says nothing about the network the app can use
// to reach the origin. Keep this advisory separate from interception support.
internal data class RootNetwork(val network: Network?, val note: String)

internal fun CapApp.rootNetwork(): RootNetwork {
    val network: Network?
    val routes: List<RouteInfo>?
    try {
        network = connectivity.activeNetwork
        routes = network?.let { connectivity.getLinkProperties(it) }?.routes?.filter { it.isDefaultRoute }
    } catch (_: SecurityException) {
        return RootNetwork(null, "无法确认当前网络的默认路由。")
    }
    val note = when {
        network == null -> "当前没有默认网络，只能确认本机转发能力。"
        routes == null -> "无法确认当前网络的默认路由。"
        routes.isEmpty() -> "当前网络未报告默认路由，可能只能访问部分地址。"
        routes.none { it.destination.address is Inet6Address } ->
            "当前网络未报告 IPv6 默认路由，可能没有 IPv6 流量。"
        routes.none { it.destination.address is Inet4Address } ->
            "当前网络未报告 IPv4 默认路由，IPv4 连接可能依赖地址转换。"
        else -> ""
    }
    return RootNetwork(network, note)
}

internal data class RootCheck(
    val apps: CaptureApps,
    val coverage: RootCoverage? = null,
    val issue: String = "",
    val fromGuard: Boolean = false,
    val network: RootNetwork? = null,
    val checkedAt: Long = 0L,
) {
    val checking get() = coverage == null && issue.isEmpty()
    val summary get() = when {
        checking -> "检测中…"
        coverage == null -> "未能确认"
        !coverage.usable -> "无可用路径"
        coverage.complete -> "双栈可转发"
        else -> "部分直连"
    }

    fun fresh(app: CapApp) = coverage != null && !fromGuard &&
        SystemClock.elapsedRealtime() - checkedAt < 60_000 && network == app.rootNetwork()
}

@Composable
internal fun RootGuardSheet(app: CapApp, close: () -> Unit, start: () -> Unit) {
    val check = app.rootCheckFor("guard")
    val ready = check?.coverage?.usable == true
    Sheet("防护前检测", close, footer = {
        Footer(
            when {
                check?.checking == true -> "正在检测…"
                !ready -> "重新检测"
                else -> "开启防护"
            },
            "取消", close, enabled = !app.busy && check?.checking != true,
        ) {
            if (ready) {
                close()
                start()
            } else app.checkRoot("guard")
        }
    }) {
        Section("Root 透明代理", check?.apps?.summary.orEmpty())
        RootCheckDetails(app, check, guard = true)
    }
}

@Composable
internal fun RootCheckDetails(app: CapApp, check: RootCheck?, guard: Boolean = false) {
    when {
        check == null || check.checking -> {
            LinearProgressIndicator(Modifier.gutter().fillMaxWidth())
            Note(
                if (guard) "正在检查 Root 授权和 IPv4、IPv6 转发能力，尚未接管应用流量。"
                else "正在后台检测 IPv4、IPv6 转发能力，可直接开始抓包。"
            )
        }
        check.coverage == null -> Note("检测未完成 · ${check.issue}", true)
        else -> {
            if (guard) Note("预检仅验证转发路径，实际联网还取决于设备和当前网络。")
            else if (check.fromGuard) Note("根据当前防护的转发范围预估。开始抓包时会按所选应用重新验证。")
            else Note("检测结果仅供参考，实际转发范围以启动时为准。")
            val network = check.network ?: remember { app.rootNetwork() }
            if (network.note.isNotEmpty()) Note(network.note)
            RootPaths(app, check.coverage, guard)
        }
    }
}

@Composable
internal fun RootPaths(app: CapApp, c: RootCoverage, guard: Boolean = false) {
    if (!c.usable) Note("没有可用的转发路径。请检查系统支持或选择本地 VPN。", true)
    else if (!c.complete) Note(c.status + "。直连流量不会经过 AxiomCap。", true)
    InfoRow("IPv4 TCP", c.tcp4.label, color = if (c.tcp4.forwarded) Ink else Gold)
    InfoRow("IPv6 TCP", c.tcp6.label, color = if (c.tcp6.forwarded) Ink else Gold)
    InfoRow("UDP", c.udpLabel, color = if (c.udp4 && c.udp6) Ink else Gold)
    if (!guard) {
        val https = app.methodSetup.https && !app.httpsPolicy.bypass
        InfoRow("HTTP/1.x、HTTP/2", c.tcpLabel, color = if (c.tcp4.forwarded && c.tcp6.forwarded) Ink else Gold)
        InfoRow("HTTP/3", when {
            !c.udp -> "不可用"
            !https -> "加密透传 · ${c.udpLabel}"
            else -> c.udpLabel
        }, color = if (https && c.udp4 && c.udp6) Ink else Gold)
        if (c.udp) Note(
            if (https) "HTTP/3 支持 QUIC v1、v2。应用需信任抓包证书，新连接需提供范围内的服务器名并协商 h3。"
            else "当前 HTTPS 加密透传。HTTP/3 可查看加密数据报和可识别的握手信息。"
        )
    }
    if (c.tcp4 == TcpPath.TUN || c.tcp6 == TcpPath.TUN)
        Note("TUN 不占用系统 VPN。部分设备上的已有 TCP 连接可能需要重连。")
}
