package dev.axiomcap

import android.os.ParcelFileDescriptor
import android.os.Process as OsProcess
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RootProxyTest {
    @Test
    fun coverageAndFallback() {
        assertEquals("", RootCoverage.parse("OK 1 1 1").status)
        assertEquals("IPv6 TCP 直连", RootCoverage.parse("OK 0 1 1").status)
        assertEquals("IPv6 UDP 直连", RootCoverage.parse("OK 1 1 0").status)
        assertEquals("IPv4 UDP 直连", RootCoverage.parse("OK 1 0 1").status)
        assertFalse(RootCoverage.parse("OK 0 0 0").udp)
        assertThrows(IllegalStateException::class.java) { RootCoverage.parse("OK 1 1") }
        assertThrows(IllegalStateException::class.java) { RootCoverage.parse("ERR failed") }
    }

    // Explicit opt-in only, on an isolated AOSP userdebug emulator. The
    // production app uses its su process; tests use the emulator's shell.
    private val automation get() = InstrumentationRegistry.getInstrumentation().uiAutomation
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as CapApp

    private fun shell(): Process {
        assumeTrue(InstrumentationRegistry.getArguments().getString("rootUdp") == "yes")
        val io = automation.executeShellCommandRw("su 0 sh")
        return object : Process() {
            private val reader = ParcelFileDescriptor.AutoCloseInputStream(io[0])
            private val writer = ParcelFileDescriptor.AutoCloseOutputStream(io[1])
            override fun getInputStream() = reader
            override fun getOutputStream() = writer
            override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
            override fun waitFor() = 0
            override fun waitFor(timeout: Long, unit: TimeUnit) = true
            override fun exitValue(): Int = throw IllegalThreadStateException()
            override fun destroy() { writer.close() }
        }
    }

    private fun run(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
            .bufferedReader().use { it.readText().trim() }

    private fun proxy(process: Process) =
        RootProxy.start(process, app.assets.open("root_proxy.sh").bufferedReader().use { it.readText() })

    @Test
    fun emulatorAppScopes() {
        val uids = setOf(2000, 2001)
        for (mode in listOf(AppMode.INCLUDE, AppMode.EXCLUDE)) {
            val proxy = proxy(shell())
            try {
                val tun = checkNotNull(proxy.openUdp(app))
                val cfg = json("Mode" to "debug", "Backend" to "tproxy")
                val reply = Bridge.invoke("switch", "Config" to cfg, "FD" to tun.detachFd())
                app.attachBackend(proxy, "tproxy", "")
                proxy.setup(OsProcess.myUid(), mode, uids, reply.getInt("Port4"), reply.getInt("Port6"), true)
                val coverage = checkNotNull(proxy.coverage)
                assertTrue(coverage.udp4 && coverage.udp6)
                assertTrue(proxy.verifyHealthy())
                for (cmd in listOf("iptables", "ip6tables")) {
                    for ((chain, action) in listOf("nat -S AXIOMCAP_OUT" to "REDIRECT", "mangle -S AXIOMCAP_UDP" to "MARK")) {
                        // Some AOSP kernels support IPv6 mangle but have no IPv6 NAT table.
                        if (cmd == "ip6tables" && action == "REDIRECT" && !coverage.tcp6) continue
                        val rules = run("su 0 $cmd -t $chain").lines().filter { it.startsWith("-A ") }
                        assertTrue(rules.first().contains("--uid-owner ${OsProcess.myUid()} -j RETURN"))
                        for (uid in uids) {
                            val owner = rules.single { it.contains("--uid-owner $uid ") }
                            val jump = if (mode == AppMode.INCLUDE) action else "RETURN"
                            assertTrue(owner, owner.contains("-j $jump"))
                        }
                        val routed = rules.filter { it.contains("-j $action") }
                        assertEquals(if (mode == AppMode.INCLUDE) uids.size else 1, routed.size)
                        assertEquals(routed.last(), rules.last())
                        if (mode == AppMode.EXCLUDE) assertFalse(routed.single().contains("--uid-owner"))
                    }
                }
                // Dropping just one selected UID must invalidate the session.
                if (mode == AppMode.INCLUDE) {
                    val count = run("su 0 iptables -t nat -S AXIOMCAP_OUT").lines().count { it.startsWith("-A ") }
                    run("su 0 iptables -t nat -D AXIOMCAP_OUT $count")
                    assertFalse(proxy.verifyHealthy())
                }
            } finally {
                proxy.close()
                app.shutdown()
            }
        }
    }

    @Test
    fun emulatorUdp() {
        val proxy = proxy(shell())
        try {
            val ca = AxiomCapCa.export { it.encoded }
            val cfg = json("Backend" to "tproxy", "Mode" to "debug", "HTTPS" to true,
                "Rules" to JSONArray()
                    .put(json("Enabled" to true, "Action" to "block", "Path" to "/local"))
                    .put(json("Enabled" to true, "Action" to "block", "Host" to "blocked.axiom.test")))
            val tun = checkNotNull(proxy.openUdp(app)) { "TUN handoff failed" }
            val reply = Bridge.invoke("switch", "Config" to cfg, "FD" to tun.detachFd(), "Data" to ca)
            assertTrue(reply.optBoolean("UDP"))
            app.attachBackend(proxy, "tproxy", "")
            proxy.setup(OsProcess.myUid(), AppMode.INCLUDE, setOf(2000), reply.getInt("Port4"), reply.getInt("Port6"), true)
            assertTrue("UDP setup failed: ${proxy.coverage}", proxy.coverage?.let { it.udp4 && it.udp6 } == true)
            assertTrue(proxy.verifyHealthy())
            assertTrue(Bridge.invoke("health").optBoolean("Healthy"))
            val result = run("su 2000 /data/local/tmp/axiomcap-h3 $ca")
            val rows = Bridge.invoke("snapshot", "Rev" to 0).getJSONArray("Rows").objects()
            assertEquals("rows=$rows", "OK", result)
            val captured = rows.filter { it.str("Session") == reply.str("Session") }
            assertTrue(captured.toString(), captured.all { it.str("App").isNotBlank() })
            assertTrue(captured.any {
                it.str("Protocol") == "HTTPS/2" && it.str("ALPN") == "h2" && it.optInt("DeliveredCode") == 403
            })
            val https = captured.filter {
                it.str("Protocol") == "HTTPS/3" && it.str("Source") == "Root 透明代理 · HTTPS 抓包" &&
                    it.optInt("DeliveredCode") == 403 && it.str("ALPN") == "h3"
            }
            for (ip in listOf("192.0.2.7", "2001:db8::7")) {
                assertEquals(setOf("QUIC v1", "QUIC v2"), https.filter { it.str("IP") == ip }.map { it.str("Transport") }.toSet())
            }
            assertTrue(captured.any { it.str("Protocol") == "DNS" && it.str("Host") == "blocked.axiom.test" && it.str("State") == "已阻断" })
            val echo = captured.filter { it.str("IP") == "10.0.2.2" && it.str("Source") == "Root 透明代理" }
            assertEquals(setOf(18881, 18882), echo.map { it.optInt("Port") }.toSet())
            assertTrue(proxy.verifyHealthy())
            val traffic = Bridge.invoke("traffic")
            assertTrue(traffic.optLong("Up") > 0 && traffic.optLong("Down") > 0)
        } finally {
            proxy.close()
            app.shutdown()
        }
    }

    @Test
    fun emulatorFallbackAndCleanup() {
        val process = shell()
        val proxy = proxy(process)
        val conflict = "pref 9971 from 192.0.2.33/32 lookup 45943"
        try {
            // No matching source on this emulator. Only the priority collides.
            run("su 0 ip -4 rule add $conflict")
            assertTrue(run("su 0 ip -4 rule show").contains("lookup 45943"))
            checkNotNull(proxy.openUdp(app)).use {
                proxy.setup(OsProcess.myUid(), AppMode.INCLUDE, setOf(2000), 38010, 0, true)
                assertEquals(RootCoverage(false, false, true), proxy.coverage)
                assertTrue(proxy.verifyHealthy())
                // Losing an active policy must not be reported as healthy.
                run("su 0 ip -6 rule del pref 9971 iif lo fwmark 0xaca00000/0xffe00000 lookup 45942")
                assertFalse(proxy.verifyHealthy())
                // Simulate an app exit without a STOP command.
                process.outputStream.close()
                val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (System.nanoTime() < end &&
                    (run("su 0 iptables -t nat -S").contains("AXIOMCAP_OUT") ||
                        run("su 0 ip -6 route show table 45942").contains("acudp"))
                ) Thread.sleep(40)
                assertFalse(run("su 0 iptables -t nat -S").contains("AXIOMCAP_OUT"))
                assertFalse(run("su 0 ip6tables -t mangle -S").contains("AXIOMCAP_UDP"))
                assertFalse(run("su 0 ip -6 route show table 45942").contains("acudp"))
                assertTrue(run("su 0 ip -4 rule show").contains("lookup 45943"))
            }
        } finally {
            proxy.close()
            run("su 0 ip -4 rule del $conflict")
        }
        proxy(shell()).use { tcp ->
            tcp.setup(OsProcess.myUid(), AppMode.INCLUDE, setOf(2000), 38010, 0, false)
            assertFalse(checkNotNull(tcp.coverage).udp)
            assertTrue(tcp.verifyHealthy())
        }
    }
}
