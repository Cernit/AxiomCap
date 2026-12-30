package dev.axiomcap

internal class RootPacketPathUnavailable : IllegalStateException(
    uiText(R.string.root_packet_recording_requires_dual_stack)
)

internal enum class TcpPath {
    REDIRECT,
    TPROXY,
    TUN,
    DIRECT;

    val label get() = if (this == DIRECT) uiText(R.string.direct) else name
    val forwarded get() = this != DIRECT
}

internal enum class UdpPath {
    TPROXY,
    TUN,
    DIRECT;

    val label get() = if (this == DIRECT) uiText(R.string.direct) else name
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
            !tcp -> uiText(R.string.direct_tcp_http_x_and_http)
            !tcp4.forwarded -> uiText(R.string.direct_ipv4_tcp)
            !tcp6.forwarded -> uiText(R.string.direct_ipv6_tcp)
            else -> null
        },
        when {
            !udp -> uiText(R.string.direct_udp_http_unavailable)
            !udp4.forwarded -> uiText(R.string.direct_ipv4_udp_http_over_ipv6)
            !udp6.forwarded -> uiText(R.string.direct_ipv6_udp_http_over_ipv4)
            else -> null
        },
    ).joinToString(" · ")

    companion object {
        private fun families(v4: Boolean, v6: Boolean) = when {
            v4 && v6 -> uiText(R.string.ipv4_and_ipv6)
            v4 -> uiText(R.string.ipv4_only)
            v6 -> uiText(R.string.ipv6_only)
            else -> uiText(R.string.unavailable)
        }

        fun parse(reply: String): RootCoverage {
            if (reply.startsWith("ERR ")) error(reply.removePrefix("ERR "))
            val parts = reply.split(' ')
            val invalid = uiText(R.string.cant_confirm_root_forwarding_scope)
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
