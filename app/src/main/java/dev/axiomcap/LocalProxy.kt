package dev.axiomcap

import android.net.NetworkCapabilities
import android.net.ProxyInfo
import android.net.Uri
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

internal data class LocalProxyEndpoint(val family: Int, val ip: String, val port: Int) {
    val authority: String
        get() = if (family == 6) "[$ip]:$port" else "$ip:$port"

    val wire: String
        get() = "$family@$ip@$port"
}

internal data class LocalProxySnapshot(
    val endpoints: List<LocalProxyEndpoint> = emptyList(),
    val hasPac: Boolean = false,
) {
    val wireArg: String
        get() = formatLocalProxiesWire(endpoints)
}

internal const val MAX_LOCAL_PROXIES = 16

internal fun formatLocalProxiesWire(endpoints: List<LocalProxyEndpoint>): String =
    if (endpoints.isEmpty()) "none"
    else endpoints.take(MAX_LOCAL_PROXIES).joinToString(",") { it.wire }

internal fun normalizeLocalProxies(endpoints: Iterable<LocalProxyEndpoint>): List<LocalProxyEndpoint> =
    endpoints
        .asSequence()
        .filter { it.port in 1..65535 && (it.family == 4 && isValidIpv4Loopback(it.ip) || it.family == 6 && it.ip == "::1") }
        .distinct()
        .sortedWith(compareBy({ it.family }, { it.ip }, { it.port }))
        .take(MAX_LOCAL_PROXIES)
        .toList()

internal fun parseLoopbackProxyHostPort(rawHost: String?, port: Int): List<LocalProxyEndpoint> {
    if (port !in 1..65535) return emptyList()
    val trimmed = rawHost?.trim().orEmpty()
    if (trimmed.isEmpty()) return emptyList()
    if (trimmed.equals("localhost", ignoreCase = true) || trimmed.equals("localhost.", ignoreCase = true)) {
        return listOf(
            LocalProxyEndpoint(4, "127.0.0.1", port),
            LocalProxyEndpoint(6, "::1", port),
        )
    }
    val host = if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
        trimmed.substring(1, trimmed.length - 1)
    } else {
        trimmed
    }
    if (isValidIpv4Loopback(host)) {
        return listOf(LocalProxyEndpoint(4, canonicalIpv4(host), port))
    }
    if (host.contains(':')) {
        val mapped = parseIpv4MappedLoopback(host)
        if (mapped != null) return listOf(LocalProxyEndpoint(4, mapped, port))
        if (isNumericIpv6(host)) {
            val addr = runCatching { InetAddress.getByName(host) }.getOrNull()
            if (addr != null && addr.isLoopbackAddress) {
                return when (addr) {
                    is Inet4Address -> addr.hostAddress?.takeIf { isValidIpv4Loopback(it) }
                        ?.let { listOf(LocalProxyEndpoint(4, it, port)) }
                        .orEmpty()
                    is Inet6Address -> listOf(LocalProxyEndpoint(6, "::1", port))
                    else -> emptyList()
                }
            }
        }
    }
    return emptyList()
}

private fun isValidIpv4Loopback(host: String): Boolean {
    val parts = host.split('.')
    if (parts.size != 4) return false
    val octets = IntArray(4)
    for (i in 0 until 4) {
        val part = parts[i]
        if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return false
        val value = part.toIntOrNull() ?: return false
        if (value !in 0..255) return false
        octets[i] = value
    }
    return octets[0] == 127
}

private fun canonicalIpv4(host: String): String =
    host.split('.').joinToString(".") { it.toInt().toString() }

private fun parseIpv4MappedLoopback(host: String): String? {
    val lower = host.lowercase()
    val prefix = "::ffff:"
    if (!lower.startsWith(prefix)) return null
    val tail = lower.removePrefix(prefix)
    return if (isValidIpv4Loopback(tail)) canonicalIpv4(tail) else null
}

private fun isNumericIpv6(host: String): Boolean =
    host.isNotEmpty() && host.length <= 45 && host.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }

internal fun extractLocalProxySnapshot(proxies: Iterable<ProxyInfo?>): LocalProxySnapshot {
    val found = mutableListOf<LocalProxyEndpoint>()
    var hasPac = false
    for (proxy in proxies) {
        if (proxy == null) continue
        val pac = proxy.pacFileUrl
        if (pac != null && pac != Uri.EMPTY) {
            hasPac = true
            continue
        }
        found += parseLoopbackProxyHostPort(proxy.host, proxy.port)
    }
    return LocalProxySnapshot(normalizeLocalProxies(found), hasPac)
}

@Suppress("DEPRECATION")
internal fun CapApp.localProxySnapshot(): LocalProxySnapshot {
    val collected = mutableListOf<ProxyInfo?>()
    runCatching { collected += connectivity.defaultProxy }
    runCatching {
        connectivity.activeNetwork?.let { net ->
            collected += connectivity.getLinkProperties(net)?.httpProxy
        }
    }
    runCatching {
        for (net in connectivity.allNetworks) {
            val caps = connectivity.getNetworkCapabilities(net)
            val isVpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            val connected = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            if (isVpn || connected) {
                collected += connectivity.getLinkProperties(net)?.httpProxy
            }
        }
    }
    return extractLocalProxySnapshot(collected)
}
