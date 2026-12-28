package dev.axiomcap

internal class RootPacketPathUnavailable : IllegalStateException(
    "Root 原始包录制需要 IPv4 和 IPv6 的 TCP、UDP 均可通过 TUN 转发。请改用本地 VPN 或关闭原始包录制。"
)

internal enum class TcpPath(val label: String) {
    REDIRECT("REDIRECT"),
    TPROXY("TPROXY"),
    TUN("TUN"),
    DIRECT("直连");

    val forwarded get() = this != DIRECT
}

internal enum class UdpPath(val label: String) {
    TPROXY("TPROXY"),
    TUN("TUN"),
    DIRECT("直连");

    val forwarded get() = this != DIRECT
}

// A preview never counts as a live session. Only SETUP + COMMIT can publish
// this as the active coverage, after installing and checking the OUTPUT hooks.
internal data class RootCoverage(
    val tcp4: TcpPath,
    val tcp6: TcpPath,
    val udp4: UdpPath,
    val udp6: UdpPath,
) {
    val tcp get() = tcp4.forwarded || tcp6.forwarded
    val udp get() = udp4.forwarded || udp6.forwarded
    val usable get() = tcp || udp
    val complete get() = tcp4.forwarded && tcp6.forwarded && udp4.forwarded && udp6.forwarded
    val allTun get() = tcp4 == TcpPath.TUN && tcp6 == TcpPath.TUN && udp4 == UdpPath.TUN && udp6 == UdpPath.TUN
    val tcpLabel get() = families(tcp4.forwarded, tcp6.forwarded)
    val udpLabel get() = families(udp4.forwarded, udp6.forwarded)
    val status get() = listOfNotNull(
        when {
            !tcp -> "TCP 直连，HTTP/1.x 和 HTTP/2 不可用"
            !tcp4.forwarded -> "IPv4 TCP 直连"
            !tcp6.forwarded -> "IPv6 TCP 直连"
            else -> null
        },
        when {
            !udp -> "UDP 直连，HTTP/3 不可用"
            !udp4.forwarded -> "IPv4 UDP 直连，HTTP/3 仅 IPv6"
            !udp6.forwarded -> "IPv6 UDP 直连，HTTP/3 仅 IPv4"
            else -> null
        },
    ).joinToString(" · ")

    companion object {
        private fun families(v4: Boolean, v6: Boolean) = when {
            v4 && v6 -> "IPv4 和 IPv6"
            v4 -> "仅 IPv4"
            v6 -> "仅 IPv6"
            else -> "不可用"
        }

        fun parse(reply: String): RootCoverage {
            if (reply.startsWith("ERR ")) error(reply.removePrefix("ERR "))
            val parts = reply.split(' ')
            val invalid = "无法确认 Root 转发范围"
            check(parts.size == 5 && parts[0] == "OK") { invalid }
            fun path(s: String) = when (s) {
                "redirect" -> TcpPath.REDIRECT
                "tproxy" -> TcpPath.TPROXY
                "tun" -> TcpPath.TUN
                "direct" -> TcpPath.DIRECT
                else -> error(invalid)
            }
            fun udpPath(s: String) = when (s) {
                "tproxy" -> UdpPath.TPROXY
                "tun", "1" -> UdpPath.TUN
                "direct", "0" -> UdpPath.DIRECT
                else -> error(invalid)
            }
            return RootCoverage(path(parts[1]), path(parts[2]), udpPath(parts[3]), udpPath(parts[4]))
        }
    }
}
