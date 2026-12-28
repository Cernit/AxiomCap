package dev.axiomcap

enum class Backend(
    val id: String,
    val label: String,
    val requiresVpn: Boolean = false,
    val controlsTraffic: Boolean = true,
    val supportsRate: Boolean = true,
) {
    VPN("vpn", "本地 VPN", requiresVpn = true),
    ROOT_PROXY("tproxy", "Root 透明代理"),
    ECAPTURE("ecapture", "eBPF 旁路", controlsTraffic = false, supportsRate = false);

    companion object {
        fun from(id: String?) = entries.firstOrNull { it.id == id } ?: VPN
    }
}

data class Setup(
    val backend: String = "vpn",
    val apps: CaptureApps = CaptureApps.All,
    val https: Boolean = false,
    val observerPort: Int = 28257,
    val autoObserver: Boolean = true,
) {
    constructor(
        backend: String = "vpn", target: String, https: Boolean = false,
        observerPort: Int = 28257, autoObserver: Boolean = true,
    ) : this(backend, CaptureApps.forTarget(target), https, observerPort, autoObserver)

    // Only use a single package where the operation requires exactly one.
    val target get() = apps.single

    val capabilities get() = Backend.from(backend)

    val packetApp get() = if (backend == Backend.VPN.id || backend == Backend.ROOT_PROXY.id) target else ""

    val managed get() = capabilities == Backend.ECAPTURE && autoObserver

    val backendLabel get() = capabilities.label

    val scope
        get() = when {
            !apps.all -> apps.summary
            capabilities.controlsTraffic || managed -> "全部应用（不含自身）"
            else -> "采集器上报范围"
        }
}
