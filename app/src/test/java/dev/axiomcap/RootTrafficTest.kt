package dev.axiomcap

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootTrafficTest {
    @Test
    fun requiresRepeatedSynAndOneMoreCheckWithoutProgress() {
        val ipv4 = RootHandshakeMonitor()
        val ipv6 = RootHandshakeMonitor()
        assertFalse(ipv6.stalled(RootTcpSample(syn = 1)))
        assertFalse(ipv6.stalled(RootTcpSample(syn = 3)))
        assertFalse(ipv4.stalled(RootTcpSample(syn = 5, accepted = 5)))
        assertTrue(ipv6.stalled(RootTcpSample(syn = 3)))
        assertFalse(ipv4.stalled(RootTcpSample(syn = 6, accepted = 6)))
        assertFalse(ipv6.stalled(RootTcpSample(syn = 4, accepted = 1)))
        assertFalse(ipv6.stalled(RootTcpSample(syn = 6, accepted = 1)))
    }

    @Test
    fun lateAcceptResetAndLongIdleClearSuspicion() {
        val monitor = RootHandshakeMonitor()
        assertFalse(monitor.stalled(RootTcpSample(syn = 3)))
        assertFalse(monitor.stalled(RootTcpSample(syn = 3, accepted = 1)))
        assertFalse(monitor.stalled(RootTcpSample(syn = 6, accepted = 1)))
        assertTrue(monitor.stalled(RootTcpSample(syn = 7, accepted = 1)))
        assertFalse(monitor.stalled(RootTcpSample(syn = 0, accepted = 1)))
        assertFalse(monitor.stalled(RootTcpSample(syn = 3, accepted = 1)))
        repeat(5) { assertTrue(monitor.stalled(RootTcpSample(syn = 3, accepted = 1))) }
        assertFalse(monitor.stalled(RootTcpSample(syn = 3, accepted = 1)))
        assertFalse(monitor.stalled(RootTcpSample(syn = 4, accepted = 1)))
    }
}
