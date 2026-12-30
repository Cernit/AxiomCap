package dev.axiomcap

// SYN counters include retransmissions. A burst of cancelled connections
// is possible, so report sustained lack of progress without resetting flows.
internal data class RootTcpSample(
    val syn: Long? = null,
    val accepted: Long = 0,
    val read: Long = 0,
    val written: Long = 0,
) {
    val summary get() = listOfNotNull(
        syn?.let { "SYN $it" }, uiText(R.string.established, accepted), uiText(R.string.received_data, read), uiText(R.string.returned_data, written),
    ).joinToString(" · ")
}

internal data class RootUdpSample(val read: Long = 0, val written: Long = 0) {
    val summary get() = uiText(R.string.datagrams_received_returned, read, written)
}

internal data class RootTraffic(
    val ipv4: RootTcpSample,
    val ipv6: RootTcpSample,
    val udp4: RootUdpSample,
    val udp6: RootUdpSample,
    val warning: String,
)

internal class RootHandshakeMonitor {
    private var last = RootTcpSample()
    private var startSyn = 0L
    private var pending = false
    private var idle = 0

    fun stalled(now: RootTcpSample): Boolean {
        val syn = now.syn ?: return false
        // PING runs about every five seconds. Do not accumulate unrelated
        // cancellations forever or keep a stale warning after traffic stops.
        idle = if (syn == last.syn) idle + 1 else 0
        if (now.accepted != last.accepted || syn < (last.syn ?: 0) || idle >= 6) {
            pending = false
            startSyn = syn
        }
        last = now
        val repeated = pending
        pending = syn - startSyn >= 3
        return repeated && pending
    }
}
