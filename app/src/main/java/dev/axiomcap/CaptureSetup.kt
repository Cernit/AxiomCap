package dev.axiomcap

enum class Backend(
    val id: String,
    private val labelRes: Int,
    val requiresVpn: Boolean = false,
    val controlsTraffic: Boolean = true,
    val supportsRate: Boolean = true,
) {
    VPN("vpn", R.string.local_vpn, requiresVpn = true),
    ROOT_PROXY("tproxy", R.string.root_proxy),
    ECAPTURE("ecapture", R.string.passive_ebpf, controlsTraffic = false, supportsRate = false);

    val label get() = uiText(labelRes)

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
            capabilities.controlsTraffic || managed -> uiText(R.string.all_apps_except_self)
            else -> uiText(R.string.collector_scope)
        }
}
