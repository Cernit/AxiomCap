package dev.axiomcap

import android.os.ParcelFileDescriptor
import android.os.Process as OsProcess
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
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
        val full = RootCoverage.parse("OK redirect tun 1 1")
        assertEquals("", full.status)
        assertTrue(full.complete)
        val native = RootCoverage.parse("OK redirect tproxy 1 1")
        assertTrue(native.complete)
        assertFalse(native.allTun)
        assertEquals(TcpPath.TPROXY, native.tcp6)
        assertTrue(RootCoverage.parse("OK tproxy tproxy 0 0").tcp)
        assertTrue(RootCoverage.parse("OK tun tun tun tun").allTun)
        assertFalse(RootCoverage.parse("OK tun tun tun tproxy").allTun)
        assertTrue(RootCoverage.parse("OK direct direct direct tproxy").usable)
        assertThrows(IllegalStateException::class.java) { RootCoverage.parse("OK tun tun redirect tun") }
        assertFalse(full.allTun)
        assertTrue(RootCoverage.parse("OK tun tun 1 1").allTun)
        assertFalse(RootCoverage.parse("OK tun tun 0 1").allTun)
        assertFalse(RootCoverage.parse("OK tun direct 1 1").allTun)
        assertEquals("IPv6 TCP 直连", RootCoverage.parse("OK redirect direct 1 1").status)
        assertTrue(RootCoverage.parse("OK direct tun 1 0").status.contains("HTTP/3 仅 IPv4"))
        assertTrue(RootCoverage.parse("OK tun tun 0 1").status.contains("HTTP/3 仅 IPv6"))
        assertFalse(RootCoverage.parse("OK redirect direct 0 0").udp)
        assertFalse(RootCoverage.parse("OK direct direct 0 0").usable)
        assertThrows(IllegalStateException::class.java) { RootCoverage.parse("OK tun unknown 0 1") }
        assertThrows(IllegalStateException::class.java) { RootCoverage.parse("OK tun tun 0 2") }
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

    // The emulator Process adapter has no real waitFor. The shell closes
    // stdout after its EXIT trap, once both families have been cleaned up.
    // Polling iptables during cleanup can lose the xtables lock and return
    // empty output while the chains still exist.
    private fun disconnectAndAwaitCleanup(process: Process) {
        process.outputStream.close()
        val output = process.inputStream as FileInputStream
        val poll = StructPollfd().apply {
            fd = output.fd
            events = OsConstants.POLLIN.toShort()
        }
        assertEquals("Root shell did not exit", 1, Os.poll(arrayOf(poll), 5_000))
        assertEquals("unexpected Root shell output", -1, output.read())
    }

    private fun proxy(process: Process) =
        RootProxy.start(process, app.assets.open("root_proxy.sh").bufferedReader().use { it.readText() })

    // The coordinator detaches the Root session on a worker. Do not read
    // final coverage or start the next capture while teardown is pending.
    private fun shutdown() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync { app.capture.shutdown() }
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (app.busy && System.nanoTime() < end) Thread.sleep(20)
        assertFalse("capture did not stop", app.busy || app.running)
    }

    // A device's Root manager may authorize the application but not adb shell.
    // This opt-in probe runs under the app's own UID and never enables OUTPUT.
    @Test
    fun devicePreflight() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("rootProbe") == "yes")
        val preview = RootProxy.open(app).use { root ->
            root.probe(app, CaptureApps.forTarget("com.android.shell")).also { assertNull(root.coverage) }
        }
        android.util.Log.i("AxiomRootTest", "Device preview $preview")
        assertTrue(preview.toString(), preview.usable)
    }

    @Test
    fun emulatorAppScopes() {
        val uids = setOf(2000, 2001)
        for (mode in listOf(AppMode.INCLUDE, AppMode.EXCLUDE)) {
            val proxy = proxy(shell())
            try {
                val tun = checkNotNull(proxy.openTun(app))
                val cfg = json("Mode" to "debug", "Backend" to "tproxy")
                val reply = Bridge.invoke("switch", "Config" to cfg, "FD" to tun.detachFd())
                app.attachBackend(proxy, "tproxy", "")
                proxy.registerRelay(app, reply.str("Relay"))
                proxy.setup(OsProcess.myUid(), mode, uids, reply.getInt("Port4"), reply.getInt("Port6"), true)
                val coverage = checkNotNull(proxy.coverage)
                assertTrue(coverage.udp4.forwarded && coverage.udp6.forwarded)
                assertTrue(proxy.verifyHealthy())
                for (cmd in listOf("iptables", "ip6tables")) {
                    val tcp = if (cmd == "ip6tables") coverage.tcp6 else coverage.tcp4
                    assertTrue(tcp.forwarded)
                    val tcpRule = if (tcp == TcpPath.REDIRECT) "nat -S AXIOMCAP_OUT" to "REDIRECT"
                        else "mangle -S AXIOMCAP_TCP" to "MARK"
                    for ((chain, action) in listOf(tcpRule, "mangle -S AXIOMCAP_UDP" to "MARK")) {
                        val rules = run("su 0 $cmd -t $chain").lines().filter { it.startsWith("-A ") }
                        assertTrue(rules.first().contains("--uid-owner ${OsProcess.myUid()} -j RETURN"))
                        for (uid in uids) {
                            val owner = rules.single { it.contains("--uid-owner $uid ") }
                            val jump = if (mode == AppMode.INCLUDE) action else "RETURN"
                            assertTrue(owner, owner.contains("-j $jump"))
                        }
                        val routed = rules.filter { it.contains("-j $action") }
                        assertEquals(if (mode == AppMode.INCLUDE) uids.size else 1, routed.size)
                        if (chain == "mangle -S AXIOMCAP_TCP") {
                            assertFalse(rules.any { it.contains("connmark", ignoreCase = true) })
                            assertTrue(routed.all { !it.contains("--syn") && !it.contains("--tcp-flags") })
                            assertTrue(rules.last().contains("-j RETURN"))
                        } else assertEquals(routed.last(), rules.last())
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
                shutdown()
            }
        }
    }

    private enum class PathTest { AUTO, RAW, TUN, NATIVE, FAILED_HANDOFF, MARK_CONFLICT }

    @Test
    fun emulatorUdp() = checkTraffic()

    @Test
    fun emulatorTunOnly() = checkTraffic(PathTest.RAW)

    @Test
    fun emulatorNativeBothFamilies() = checkTraffic(PathTest.NATIVE)

    @Test
    fun emulatorFailedNativeHandoff() = checkTraffic(PathTest.FAILED_HANDOFF)

    @Test
    fun emulatorHalfHandshakeWarning() = checkTraffic(PathTest.TUN, tcpOnly = true) { proxy ->
        // Recreate the original symptom without leaking ACK or payload to
        // the uplink. Leave all production chains, policies and counters intact.
        val ipt = "su 0 ip6tables -t mangle"
        val loss = "OUTPUT -p tcp ! --syn -d 2001:db8::7/128 --dport 8443 -m owner --uid-owner 2000 -j DROP"
        assertEquals("", run("$ipt -A $loss"))
        try {
            repeat(3) { run("nc -6 -q 1 -w 2 -W 1 2001:db8::7 8443") }
            val drops = run("$ipt -nvxL OUTPUT").lines().single { it.contains("DROP") && it.contains("2001:db8::7") }
            assertTrue(drops, drops.trim().substringBefore(' ').toInt() >= 3)
            val first = checkNotNull(proxy.checkHealth())
            assertTrue(first.toString(), (first.ipv6.syn ?: 0) >= 3)
            assertEquals(0L, first.ipv6.accepted)
            assertEquals("", first.warning)
            val next = checkNotNull(proxy.checkHealth())
            assertTrue(next.toString(), next.warning.contains("IPv6") && !next.warning.contains("IPv4"))
        } finally {
            run("$ipt -D $loss")
        }
        // checkTraffic now retries both families, verifies records and
        // checks that a successful connection clears the warning.
    }

    @Test
    fun emulatorNativeMarkConflict() {
        // A more specific selector that shares just one bit with the native
        // mark must disable that path only. The OEM field must not affect TUN.
        val conflict = "pref 9984 from 2001:db8::33/128 fwmark 0x2000000/0x2000000 lookup 45947"
        val oem = "pref 9985 from 2001:db8::33/128 fwmark 0xca00000/0xce00000 lookup 45947"
        assumeTrue(InstrumentationRegistry.getArguments().getString("rootUdp") == "yes")
        assertFalse(run("su 0 ip -6 rule show").contains("lookup 45947"))
        try {
            for (rule in listOf(conflict, oem)) assertEquals("", run("su 0 ip -6 rule add $rule"))
            checkTraffic(PathTest.MARK_CONFLICT)
            assertEquals(2, run("su 0 ip -6 rule show").lines().count { it.contains("lookup 45947") })
        } finally {
            for (rule in listOf(conflict, oem)) run("su 0 ip -6 rule del $rule")
        }
    }

    private fun expectRecordedEcho(reply: Json, host: String) {
        val next = automation.executeShellCommandRw("nc -w 4 -W 5 $host 18881")
        ParcelFileDescriptor.AutoCloseInputStream(next[0]).bufferedReader().use { input ->
            ParcelFileDescriptor.AutoCloseOutputStream(next[1]).use { output ->
                output.write("new-stream\n".toByteArray())
                assertEquals("new-stream", input.readLine())
            }
        }
        val rows = Bridge.invoke("snapshot", "Rev" to 0).getJSONArray("Rows").objects()
        val stream = rows.single {
            it.str("Session") == reply.str("Session") && it.str("IP") == host && it.optInt("Port") == 18881
        }
        assertEquals("TCP", stream.str("Transport"))
        assertEquals("Root 透明代理", stream.str("Source"))
        assertTrue(stream.str("App").isNotBlank())
    }

    @Test
    fun emulatorNativeWithoutTun() {
        val process = shell()
        // Terminate only this test session's own IPv6 listener on PING.
        val script = app.assets.open("root_proxy.sh").bufferedReader().use { it.readText() }
            .replace("PING)", "PING)\n            stop_relay \"\$native6\"")
        val proxy = RootProxy.start(process, script)
        try {
            val reply = Bridge.invoke("switch", "Config" to json("Mode" to "debug", "Backend" to "tproxy"))
            app.attachBackend(proxy, "tproxy", "")
            assertFalse(reply.optBoolean("TUN"))
            proxy.registerRelay(app, reply.str("Relay"))
            proxy.setup(OsProcess.myUid(), AppMode.INCLUDE, setOf(2000), 0, 0, false)
            assertEquals(RootCoverage(TcpPath.TPROXY, TcpPath.TPROXY, UdpPath.TPROXY, UdpPath.TPROXY), proxy.coverage)
            expectRecordedEcho(reply, "fec0::2")
            assertEquals("OK", run("su 2000 /data/local/tmp/axiomcap-h3 echo"))
            assertFalse("dead listener reported healthy", proxy.verifyHealthy())
            disconnectAndAwaitCleanup(process)
            for (family in listOf(4, 6)) assertNoNative(family)
        } finally {
            proxy.close()
            shutdown()
        }
    }

    private fun assertNoNative(family: Int) {
        val cmd = if (family == 4) "iptables" else "ip6tables"
        val rules = run("su 0 $cmd -w 5 -t mangle -S")
        assertTrue(rules, rules.contains("-P OUTPUT"))
        assertFalse(rules, rules.contains("AXIOMCAP_TPROXY"))
        assertFalse(run("su 0 ip -$family rule show").contains("lookup 45946"))
        assertFalse(run("su 0 ip -$family route show table 45946").contains("dev lo"))
    }

    @Test
    fun emulatorUdpIndependentFallback() {
        // Fail the IPv6 UDP self-check after both native hooks are installed.
        // TCP must retain its shared local route. Then kill only UDP4 to
        // verify that the health check tracks this helper independently.
        val script = app.assets.open("root_proxy.sh").bufferedReader().use { it.readText() }
            .replace("pending_steps=3", "pending_steps=3\n        if [ \"\$1:\$2\" = 6:udp ]; then return 1; fi")
            .replace("PING)", "PING)\n            if [ -n \"\$checked\" ]; then stop_relay \"\$udp_native4\"; fi; checked=1")
        val proxy = RootProxy.start(shell(), script)
        try {
            val tun = checkNotNull(proxy.openTun(app))
            val reply = Bridge.invoke("switch", "Config" to json("Mode" to "debug", "Backend" to "tproxy"), "FD" to tun.detachFd())
            app.attachBackend(proxy, "tproxy", "")
            proxy.registerRelay(app, reply.str("Relay"))
            proxy.setup(OsProcess.myUid(), AppMode.INCLUDE, setOf(2000), 0, 0, true)
            assertEquals(RootCoverage(TcpPath.TPROXY, TcpPath.TPROXY, UdpPath.TPROXY, UdpPath.TUN), proxy.coverage)
            assertFalse(run("su 0 ip6tables -t mangle -S").contains("AXIOMCAP_TPROXY_UDP"))
            expectRecordedEcho(reply, "fec0::2")
            assertEquals("OK", run("su 2000 /data/local/tmp/axiomcap-h3 echo"))
            val report = checkNotNull(proxy.checkHealth())
            assertTrue(report.udp4.read > 0 && report.udp4.written > 0)
            assertTrue(report.udp6.read > 0 && report.udp6.written > 0)
            assertFalse("dead UDP listener reported healthy", proxy.verifyHealthy())
        } finally {
            proxy.close()
            shutdown()
        }
        for (family in listOf(4, 6)) assertNoNative(family)
    }

    @Test
    fun emulatorRedirectContinuity() {
        val proxy = proxy(shell())
        val client = automation.executeShellCommandRw("nc -w 4 -W 10 10.0.2.2 18881")
        val reader = ParcelFileDescriptor.AutoCloseInputStream(client[0]).bufferedReader()
        val writer = ParcelFileDescriptor.AutoCloseOutputStream(client[1]).bufferedWriter()
        fun exchange(message: String) {
            writer.write("$message\n")
            writer.flush()
            assertEquals(message, reader.readLine())
        }
        try {
            exchange("before")
            val reply = Bridge.invoke("switch", "Config" to json("Mode" to "debug", "Backend" to "tproxy"))
            app.attachBackend(proxy, "tproxy", "")
            proxy.setup(OsProcess.myUid(), AppMode.INCLUDE, setOf(2000), reply.getInt("Port4"), 0, false)
            assertEquals(TcpPath.REDIRECT, proxy.coverage?.tcp4)
            exchange("during")
            proxy.close()
            exchange("after")
        } finally {
            proxy.close()
            shutdown()
            writer.close()
            reader.close()
        }
    }

    @Test
    fun emulatorTunNewConnections() {
        // A build without the optional TCP flag matcher can still mark every packet.
        val script = app.assets.open("root_proxy.sh").bufferedReader().use { it.readText() }
            .replace("-p tcp --syn ", "-p tcp --unsupported-syn-option ")
        val proxy = RootProxy.start(shell(), script)
        try {
            val tun = checkNotNull(proxy.openTun(app))
            val cfg = json("Mode" to "debug", "Backend" to "tproxy")
            val reply = Bridge.invoke("switch", "Config" to cfg, "FD" to tun.detachFd())
            app.attachBackend(proxy, "tproxy", "")
            proxy.setup(OsProcess.myUid(), AppMode.INCLUDE, setOf(2000), 0, 0, reply.getBoolean("TUN"))
            for (bin in listOf("iptables", "ip6tables")) {
                val rules = run("su 0 $bin -t mangle -S AXIOMCAP_TCP")
                assertFalse(rules, rules.contains("connmark", ignoreCase = true))
                val mark = rules.lines().single { it.contains("-j MARK ") }
                assertTrue(mark, mark.contains("0x11000000/0x13000000"))
                assertFalse(mark, mark.contains("--syn") || mark.contains("--tcp-flags"))
            }
            // A fresh connection must go through the TUN independently of conntrack.
            expectRecordedEcho(reply, "10.0.2.2")
            val stats = checkNotNull(proxy.checkHealth())
            assertNull(stats.ipv4.syn)
            assertTrue(stats.ipv4.accepted > 0)
            run("su 0 iptables -t mangle -D OUTPUT -p tcp -j AXIOMCAP_TCP")
            assertFalse(proxy.verifyHealthy())
        } finally {
            proxy.close()
            shutdown()
        }
    }

    // On a dedicated phone the app owns the Root grant. The test client
    // runs as shell and only talks to documentation IPs answered locally.
    @Test
    fun deviceTraffic() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("rootTraffic") == "yes")
        if (args.getString("dummyRoute") != "yes") {
            checkTraffic(device = true)
            return
        }
        // An IPv4-only Wi-Fi network cannot originate a TCP SYN for an
        // IPv6 target. Only give the shell UID a route to the test /128.
        val script = """
            set -e
            ! ip -6 rule show | grep -Eq '^9982:|lookup 45944( |$)' || exit 1
            [ -z "$(ip -6 route show table 45944)" ] || exit 1
            ip link add dev actest6 type dummy
            trap 'ip link del dev actest6' EXIT
            ip link set dev actest6 up
            ip -6 addr add 2001:db8::2/128 dev actest6 nodad
            ip -6 route add 2001:db8::7/128 dev actest6 src 2001:db8::2 table 45944
            rule="pref 9982 iif lo to 2001:db8::7/128 uidrange 2000-2000 lookup 45944"
            ip -6 rule add ${'$'}rule
            trap 'ip -6 rule del ${'$'}rule; ip link del dev actest6' EXIT
            echo READY
            read done || true
        """.trimIndent()
        val network = RootProxy.spawnSu("-c", script)
        try {
            val ready = network.inputStream.bufferedReader().readLine()
            check(ready == "READY") { network.errorStream.bufferedReader().readText() }
            assertTrue(run("ip -6 route get 2001:db8::7").contains("dev actest6"))
            checkTraffic(device = true)
        } finally {
            network.outputStream.close()
            assertTrue(network.waitFor(5, TimeUnit.SECONDS))
            assertEquals(0, network.exitValue())
            assertFalse(run("ip -6 rule show").contains("9982:"))
            assertFalse(run("ip -6 route show table all").contains("actest6"))
        }
    }

    // This test cannot silently use the dummy route fixture. Specify the
    // expected uplink on a dedicated dual-stack device, e.g. wlan0.
    @Test
    fun deviceDualStackTcp() {
        val args = InstrumentationRegistry.getArguments()
        val iface = args.getString("rootDualStack").orEmpty()
        assumeTrue(iface.isNotEmpty())
        require(args.getString("dummyRoute") != "yes")
        require(iface.matches(Regex("(wlan|eth|rmnet_data|rmnet)[0-9]+")))
        val useAppSu = args.getString("rootUdp") != "yes"
        for (mode in listOf(PathTest.AUTO, PathTest.TUN)) {
            assertDualStack(iface)
            checkTraffic(mode, device = useAppSu, tcpOnly = true)
        }
    }

    private fun assertDualStack(expected: String? = null) {
        val devices = listOf(4 to "192.0.2.7", 6 to "2001:db8::7").map { (family, ip) ->
            val route = run("ip -$family route get $ip")
            assertTrue(route, route.contains(" src "))
            val dev = checkNotNull(Regex(" dev ([^ ]+)").find(route)) { route }.groupValues[1]
            assertFalse(route, dev == "lo" || listOf("actest", "acudp", "dummy", "tun").any { dev.startsWith(it) })
            if (expected != null) assertEquals(route, expected, dev)
            dev
        }
        assertEquals(devices.first(), devices.last())
    }

    // On the disposable emulator, reproduce an OEM clearing ct->mark and
    // writing its own skb mark before every packet of this one test flow.
    // Count non-SYNs only if the path and OEM fields both survive OUTPUT.
    private fun withVendorMarks(tcp6: TcpPath, send: () -> String): String {
        val ipt = "su 0 ip6tables -t mangle"
        val scope = "-p tcp -d 2001:db8::7/128 --dport 8443 -m owner --uid-owner 2000"
        val wanted = if (tcp6 == TcpPath.TPROXY) "0x1ea00000" else "0x1da00000"
        val added = mutableListOf<String>()
        fun install(action: String, rule: String) {
            val spec = "$scope $rule"
            assertEquals("", run("$ipt $action $spec"))
            added += spec
        }
        try {
            install("-I OUTPUT 1", "-j MARK --set-xmark 0xca00000/0xce00000")
            if (run("su 0 cat /proc/net/ip6_tables_targets").lines().contains("CONNMARK"))
                install("-I OUTPUT 1", "-j CONNMARK --set-xmark 0/0xffe00000")
            install("-A OUTPUT", "! --syn -m mark --mark $wanted/0x1fe00000")
            val result = send()
            val list = run("$ipt -nvxL OUTPUT")
            val line = list.lines().singleOrNull { it.contains("$wanted/0x1fe00000") }
            assertTrue(list, (line?.trim()?.substringBefore(' ')?.toLongOrNull() ?: 0) >= 3)
            return result
        } finally {
            for (spec in added.asReversed()) run("$ipt -D OUTPUT $spec")
        }
    }

    private fun checkTraffic(
        mode: PathTest = PathTest.AUTO, device: Boolean = false, tcpOnly: Boolean = false,
        beforeClient: (RootProxy) -> Unit = {},
    ) {
        val forceTun = mode == PathTest.RAW
        val proxy = if (device) RootProxy.open(app) else proxy(shell())
        val archive = if (device || tcpOnly) null else File(app.cacheDir, "test-root-${System.nanoTime()}")
        try {
            if (!device) assertDualStack()
            if (!device && !tcpOnly) {
                val host = run("ip -6 route get fec0::2")
                assertTrue(host, host.contains(" dev ") && !host.contains(" via "))
            }
            val ca = AxiomCapCa.export { it.encoded }
            val cfg = json("Backend" to "tproxy", "Mode" to "debug", "HTTPS" to true,
                "Rules" to JSONArray()
                    .put(json("Enabled" to true, "Action" to "block", "Path" to "/local"))
                    .put(json("Enabled" to true, "Action" to "block", "Host" to "blocked.axiom.test")))
            if (archive != null) {
                cfg.put("Target", "com.android.shell")
                val apps = CaptureApps.forTarget(cfg.str("Target"))
                val uids = app.targetUids(apps)
                assertEquals(mapOf("com.android.shell" to 2000), uids)
                if (forceTun) assertTrue(app.exclusiveTarget(apps, uids))
                cfg.put("Recording", app.recordings.config(RecordingOptions(32, 64))
                    .put("Dir", archive.path).put("Packets", forceTun))
            }
            val reply = proxy.openTun(app).use { tun ->
                Bridge.invoke("switch", "Config" to cfg, "FD" to (tun?.detachFd() ?: 0), "Data" to ca)
            }
            val tunReady = reply.optBoolean("TUN")
            if (!tcpOnly || mode == PathTest.TUN) assertTrue("TUN handoff failed", tunReady)
            // Raw mode uses the verified exclusive UID just like CaptureService.
            // Retain the per-socket lookup test on the ordinary REDIRECT path.
            app.attachBackend(proxy, "tproxy", if (forceTun) cfg.str("Target") else "")
            when (mode) {
                PathTest.RAW -> assertEquals("", reply.str("Relay"))
                PathTest.TUN -> Unit
                PathTest.FAILED_HANDOFF -> proxy.registerRelay(app, "axiomcap-tcp-" + "0".repeat(24))
                else -> proxy.registerRelay(app, reply.str("Relay"))
            }
            val skipNat = mode == PathTest.NATIVE || mode == PathTest.TUN
            val skipNat6 = skipNat || mode == PathTest.FAILED_HANDOFF || mode == PathTest.MARK_CONFLICT
            proxy.setup(OsProcess.myUid(), AppMode.INCLUDE, setOf(2000),
                if (skipNat) 0 else reply.getInt("Port4"), if (skipNat6) 0 else reply.getInt("Port6"),
                tunReady, packets = forceTun)
            val coverage = checkNotNull(proxy.coverage)
            if (tcpOnly) assertTrue(coverage.toString(), coverage.tcp4.forwarded && coverage.tcp6.forwarded)
            else assertTrue("incomplete setup: $coverage", coverage.complete)
            when (mode) {
                PathTest.RAW -> assertTrue(coverage.allTun)
                PathTest.TUN -> assertTrue(coverage.tcp4 == TcpPath.TUN && coverage.tcp6 == TcpPath.TUN)
                PathTest.NATIVE -> assertEquals(RootCoverage(TcpPath.TPROXY, TcpPath.TPROXY, UdpPath.TPROXY, UdpPath.TPROXY), coverage)
                PathTest.FAILED_HANDOFF, PathTest.MARK_CONFLICT -> {
                    val udp4 = if (mode == PathTest.MARK_CONFLICT) UdpPath.TPROXY else UdpPath.TUN
                    assertEquals(RootCoverage(TcpPath.REDIRECT, TcpPath.TUN, udp4, UdpPath.TUN), coverage)
                    assertNoNative(6)
                }
                PathTest.AUTO -> if (!device) {
                    assertEquals(TcpPath.REDIRECT, coverage.tcp4)
                    val nat6 = run("su 0 cat /proc/net/ip6_tables_names").lines().contains("nat")
                    assertEquals("IPv6 path: $coverage", if (nat6) TcpPath.REDIRECT else TcpPath.TPROXY, coverage.tcp6)
                }
            }
            val before = checkNotNull(proxy.checkHealth())
            assertEquals("", before.warning)
            assertEquals(RootUdpSample(), before.udp4)
            assertEquals(RootUdpSample(), before.udp6)
            for (sample in listOf(before.ipv4, before.ipv6)) {
                assertEquals(RootTcpSample(), sample.copy(syn = null))
                assertEquals(0L, sample.syn ?: 0L)
            }
            assertTrue(Bridge.invoke("health").optBoolean("Healthy"))
            beforeClient(proxy)
            val binary = if (device) "/data/local/tmp/axiomcap-root-check-h3" else "su 2000 /data/local/tmp/axiomcap-h3"
            val option = if (tcpOnly) " tcp" else if (device) " local" else ""
            fun client() = run("$binary $ca$option")
            val result = if (!device && (mode == PathTest.NATIVE || mode == PathTest.FAILED_HANDOFF))
                withVendorMarks(coverage.tcp6, ::client) else client()
            val rows = Bridge.invoke("snapshot", "Rev" to 0).getJSONArray("Rows").objects()
            val summary = rows.joinToString { "${it.str("IP")} ${it.str("Protocol")} ${it.str("State")}" }
            if (device && result != "OK") {
                val diag = RootProxy.spawnSu("-c",
                    "ip6tables -t mangle -nvL AXIOMCAP_TCP; ip6tables -t mangle -nvL AXIOMCAP_TPROXY; " +
                        "ip6tables -t mangle -nvL AXIOMCAP_UDP; ip -6 rule show | grep -E '^997[13]:'")
                android.util.Log.i("AxiomRootTest", diag.inputStream.bufferedReader().readText())
                diag.waitFor()
            }
            assertEquals("rows=$summary", "OK", result)
            val captured = rows.filter { it.str("Session") == reply.str("Session") }
            val unknown = captured.filter { it.str("App").isBlank() }
            assertTrue(unknown.toString(), unknown.isEmpty())
            val h2 = captured.filter {
                it.str("Protocol") == "HTTPS/2" && it.str("ALPN") == "h2" && it.optInt("DeliveredCode") == 403 &&
                    it.str("Source") == "Root 透明代理 · HTTPS 抓包"
            }
            assertEquals(setOf("192.0.2.7", "2001:db8::7"), h2.map { it.str("IP") }.toSet())
            val https = captured.filter {
                it.str("Protocol") == "HTTPS/3" && it.str("Source") == "Root 透明代理 · HTTPS 抓包" &&
                    it.optInt("DeliveredCode") == 403 && it.str("ALPN") == "h3"
            }
            for (ip in listOf("192.0.2.7", "2001:db8::7")) {
                val reused = h2.filter { it.str("IP") == ip }
                assertEquals(summary, 3, reused.size)
                assertEquals(summary, 1, reused.map { it.str("Connection") }.distinct().size)
                if (!tcpOnly) assertEquals(setOf("QUIC v1", "QUIC v2"), https.filter { it.str("IP") == ip }.map { it.str("Transport") }.toSet())
            }
            if (tcpOnly) assertTrue(https.isEmpty())
            if (!device && !tcpOnly) {
                assertTrue(captured.any { it.str("Protocol") == "DNS" && it.str("Host") == "blocked.axiom.test" && it.str("State") == "已阻断" })
                val echo = captured.filter { it.str("IP") == "10.0.2.2" && it.str("Source") == "Root 透明代理" }
                assertEquals(setOf(18881, 18882), echo.map { it.optInt("Port") }.toSet())
            }
            val root = checkNotNull(proxy.checkHealth())
            assertEquals("", root.warning)
            if (!tcpOnly) for (udp in listOf(root.udp4, root.udp6)) {
                assertTrue(root.toString(), udp.read > 0 && udp.written > 0)
            }
            for (tcp in listOf(root.ipv4, root.ipv6)) {
                assertTrue(root.toString(), tcp.accepted > 0 && tcp.read > 0 && tcp.written > 0)
            }
            if (coverage.tcp4 != TcpPath.REDIRECT) assertTrue(root.toString(), (root.ipv4.syn ?: 0) > 0)
            if (coverage.tcp6 != TcpPath.REDIRECT) assertTrue(root.toString(), (root.ipv6.syn ?: 0) > 0)
            if (mode == PathTest.NATIVE) {
                // Shadow only the documentation address. The original rule,
                // route, hook, listener and all chain texts are still present.
                val lookup = run("ip -6 route get 2001:db8::7")
                val table = checkNotNull(Regex(" table ([0-9]+)").find(lookup)) { lookup }.groupValues[1]
                val shadow = "pref 9969 to 2001:db8::7/128 lookup $table"
                assertFalse(run("su 0 ip -6 rule show").contains("9969:"))
                assertEquals("", run("su 0 ip -6 rule add $shadow"))
                try {
                    assertFalse("shadowed native policy reported healthy", proxy.verifyHealthy())
                } finally {
                    run("su 0 ip -6 rule del $shadow")
                }
                assertTrue(proxy.verifyHealthy())
                run("su 0 ip6tables -t mangle -F AXIOMCAP_TPROXY")
                assertFalse("changed PREROUTING target reported healthy", proxy.verifyHealthy())
            }
            val traffic = Bridge.invoke("traffic")
            assertTrue(traffic.optLong("Up") > 0 && traffic.optLong("Down") > 0)
            if (archive != null) {
                proxy.close()
                Bridge.invoke("switch", "Config" to json("Mode" to "off"))
                val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (Bridge.invoke("recordStatus").optBoolean("Closing") && System.nanoTime() < end) Thread.sleep(20)
                val status = checkNotNull(Bridge.invoke("recordStatus").asRecordingStatus())
                assertFalse(status.closing)
                assertEquals(reply.str("Session"), status.id)
                assertEquals("", status.warning)
                assertEquals(forceTun, status.packets != null)
                if (forceTun) {
                    val recorded = Bridge.invoke("packetFlows", "Path" to archive.path, "Session" to status.id,
                        "Action" to "10.0.2.2:18881")
                    val flows = recorded.getJSONArray("Items").objects()
                    assertEquals(setOf("TCP", "UDP"), flows.map { it.str("Transport") }.toSet())
                    assertTrue(flows.all { it.optInt("Up") > 0 && it.optInt("Down") > 0 })
                    assertEquals(status.packets!!.count, recorded.getLong("Packets"))
                    val pcap = File(archive, "test.pcapng")
                    val fd = ParcelFileDescriptor.open(pcap, ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_WRITE_ONLY)
                    val saved = Bridge.invoke("packetExport", "Path" to archive.path, "Session" to status.id, "FD" to fd.detachFd())
                    assertEquals(pcap.length(), saved.getLong("Bytes"))
                    assertTrue(pcap.length() > 48)
                    val header = ByteArray(4)
                    pcap.inputStream().use { assertEquals(4, it.read(header)) }
                    assertArrayEquals(byteArrayOf(10, 13, 13, 10), header)
                }
                checkEchoContent(archive, captured)
            }
        } finally {
            proxy.close()
            shutdown()
            archive?.deleteRecursively()
        }
    }

    private fun checkEchoContent(archive: File, rows: List<Json>) {
        fun Json.read(op: String, vararg args: Pair<String, Any?>) =
            Bridge.invoke(op, "Path" to archive.path, "Session" to str("Session"), "ID" to str("Connection"), *args)
        for (host in listOf("10.0.2.2", "fec0::2")) {
            val tcp = rows.single { it.str("IP") == host && it.str("Transport") == "TCP" }
            assertEquals(18881, tcp.optInt("Port"))
            assertEquals("Root 透明代理", tcp.str("Source"))
            val expected = "axiom-stream-2026" + if (host == "fec0::2") "6".repeat(8192) else ""
            for (direction in listOf("up", "down")) {
                val stream = tcp.read("payloadStream", "Action" to direction)
                assertFalse(stream.getBoolean("HasGap"))
                assertArrayEquals("$host $direction", expected.toByteArray(), Base64.decode(stream.str("Data"), Base64.DEFAULT))
            }
            val sizes = if (host == "fec0::2") listOf(17, 1200, 1350) else listOf(17, 1350, 4096)
            for (port in listOf(18881, 18882)) {
                val udp = rows.single { it.str("IP") == host && it.str("Transport") == "UDP" && it.optInt("Port") == port }
                val page = udp.read("payloadPage")
                assertTrue(page.getBoolean("Datagram"))
                assertEquals(6, page.getInt("Count"))
                for (number in 1..6) {
                    val item = udp.read("payloadItem", "Offset" to number).getJSONArray("Items").getJSONObject(0)
                    assertEquals(number % 2 == 1, item.getBoolean("Up"))
                    val size = sizes[(number - 1) / 2]
                    assertArrayEquals(ByteArray(size) { port.toByte() }, Base64.decode(item.str("Data"), Base64.DEFAULT))
                }
            }
        }
    }

    @Test
    fun emulatorProbeAndRevalidation() {
        val apps = CaptureApps.forTarget("com.android.shell")
        val preview = proxy(shell()).use { p ->
            p.probe(app, apps).also {
                assertNull(p.coverage)
                assertFalse(p.verifyHealthy())
            }
        }
        assertTrue(preview.toString(), preview.complete)
        assertEquals(TcpPath.REDIRECT, preview.tcp4)
        assertEquals(UdpPath.TPROXY, preview.udp4)
        assertEquals(UdpPath.TPROXY, preview.udp6)
        if (!run("su 0 cat /proc/net/ip6_tables_names").lines().contains("nat"))
            assertEquals(TcpPath.TPROXY, preview.tcp6)
        fun clean() {
            for (family in listOf(4, 6)) {
                val cmd = if (family == 4) "iptables" else "ip6tables"
                for (table in listOf("mangle", "nat"))
                    assertFalse(run("su 0 $cmd -t $table -S").contains("AXIOMCAP_"))
                for (table in listOf(45941, 45942, 45945, 45946)) {
                    assertFalse(run("su 0 ip -$family rule show").contains("lookup $table"))
                    assertFalse(run("su 0 ip -$family route show table $table").contains("dev "))
                }
            }
        }
        clean()
        // Capture may proceed with the remaining path. Keep that result after stop.
        val original = app.setup
        val session = app.session
        val selected = app.personalSession
        val tab = app.tab
        try {
            app.configure(Setup("tproxy", apps))
            proxy(shell()).use { p ->
                p.setup(OsProcess.myUid(), AppMode.INCLUDE, setOf(2000), 38010, 0, false)
                app.attachBackend(p, "tproxy", apps.single)
                app.activated("root_fixture")
                val actual = RootCoverage(TcpPath.REDIRECT, TcpPath.DIRECT, UdpPath.DIRECT, UdpPath.DIRECT)
                assertEquals(actual, app.rootCoverage)
                shutdown()
                assertNull(app.rootCoverage)
                assertEquals(actual, app.rootCheck?.coverage)
            }
        } finally {
            if (app.running) shutdown()
            app.session = session
            if (selected == session) app.book.followCapture() else app.book.select(selected)
            app.tab = tab
            app.configure(original)
        }
        clean()
        proxy(shell()).use { p ->
            assertThrows(IllegalStateException::class.java) {
                p.setup(OsProcess.myUid(), AppMode.INCLUDE, setOf(2000), 0, 0, false)
            }
            assertNull(p.coverage)
        }
        clean()
    }

    @Test
    fun emulatorCaptureCanStartBeforeProbeCleanup() {
        // Defer the probe's cleanup until STOP so the two sets of rules overlap deterministically.
        val script = app.assets.open("root_proxy.sh").bufferedReader().use { it.readText() }
            .replace("cleanup() {", "cleanup() {\n    if [ \"\$cmd\" = PROBE ]; then return; fi")
        proxy(shell()).use { live ->
            RootProxy.start(shell(), script).use { probe ->
                assertTrue(probe.probe(app, CaptureApps.forTarget("com.android.shell")).complete)
                assertTrue(run("su 0 iptables -t nat -S").contains("AXIOMCAP_OUT_PROBE"))
                assertFalse(run("su 0 iptables -t nat -S OUTPUT").contains("AXIOMCAP_"))
                checkNotNull(live.openTun(app)).use {
                    live.setup(OsProcess.myUid(), AppMode.INCLUDE, setOf(2000), 38010, 0, true)
                    assertTrue(checkNotNull(live.coverage).complete)
                    probe.close()
                    assertFalse(run("su 0 iptables -t nat -S").contains("AXIOMCAP_OUT_PROBE"))
                    assertTrue(live.verifyHealthy())
                }
            }
        }
    }

    @Test
    fun emulatorIndependentPathsAndOwnership() {
        val root = shell()
        val proxy = proxy(root)
        val occupied = listOf("iptables" to "AXIOMCAP_UDP", "ip6tables" to "AXIOMCAP_TCP")
        val installed = mutableListOf<Pair<String, String>>()
        try {
            for ((bin, chain) in occupied) {
                assertFalse(run("su 0 $bin -t mangle -S").contains(chain))
                run("su 0 $bin -t mangle -N $chain")
                installed += bin to chain
                run("su 0 $bin -t mangle -A $chain -j RETURN")
            }
            // A partial setup must not link OUTPUT when packet recording is requested.
            proxy(shell()).use { raw ->
                checkNotNull(raw.openTun(app)).use {
                    assertThrows(RootPacketPathUnavailable::class.java) {
                        raw.setup(OsProcess.myUid(), AppMode.INCLUDE, setOf(2000), 0, 0, true, packets = true)
                    }
                    assertNull(raw.coverage)
                    assertFalse(run("su 0 iptables -t mangle -S OUTPUT").contains("AXIOMCAP_"))
                    assertFalse(run("su 0 ip6tables -t mangle -S OUTPUT").contains("AXIOMCAP_"))
                }
            }
            checkNotNull(proxy.openTun(app)).use {
                proxy.setup(OsProcess.myUid(), AppMode.INCLUDE, setOf(2001), 0, 0, true)
                assertEquals(RootCoverage(TcpPath.TUN, TcpPath.DIRECT, UdpPath.DIRECT, UdpPath.TUN), proxy.coverage)
                assertTrue(proxy.verifyHealthy())
                // The second shell must not erase the live rules during a probe.
                proxy(shell()).use { it.probe(app, CaptureApps.forTarget("com.android.shell")) }
                assertTrue(proxy.verifyHealthy())
                proxy.close()
            }
            for ((bin, chain) in occupied) {
                assertTrue(run("su 0 $bin -t mangle -S $chain").contains("-A $chain -j RETURN"))
            }
        } finally {
            proxy.close()
            for ((bin, chain) in installed) {
                run("su 0 $bin -t mangle -D $chain -j RETURN")
                run("su 0 $bin -t mangle -X $chain")
            }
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
            checkNotNull(proxy.openTun(app)).use {
                proxy.setup(OsProcess.myUid(), AppMode.INCLUDE, setOf(2000), 38010, 0, true)
                assertEquals(RootCoverage(TcpPath.REDIRECT, TcpPath.TUN, UdpPath.DIRECT, UdpPath.TUN), proxy.coverage)
                assertTrue(proxy.verifyHealthy())
                // Losing an active policy must not be reported as healthy.
                run("su 0 ip -6 rule del pref 9971 iif lo fwmark 0x11000000/0x13000000 lookup 45942")
                assertFalse(proxy.verifyHealthy())
                // Simulate an app exit without a STOP command.
                disconnectAndAwaitCleanup(process)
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

    @Test
    fun emulatorLocalLoopbackProxyRulesAndLiveUpdates() {
        val proxy = proxy(shell())
        try {
            val initial = listOf(LocalProxyEndpoint(4, "127.0.0.1", 7890))
            proxy.setup(OsProcess.myUid(), AppMode.INCLUDE, setOf(2000), 38010, 0, false, localProxies = initial)
            assertTrue(proxy.verifyHealthy())
            val outChain = run("su 0 iptables -t nat -S AXIOMCAP_OUT")
            assertTrue(outChain, outChain.contains("-o lo -p tcp -j AXIOMCAP_PROXY"))
            val proxyChain = run("su 0 iptables -t nat -S AXIOMCAP_PROXY")
            assertTrue(proxyChain, proxyChain.contains("-d 127.0.0.1/32") && proxyChain.contains("--dport 7890") && proxyChain.contains("--to-ports 38010"))

            assertTrue(proxy.updateLocalProxies(listOf(LocalProxyEndpoint(4, "127.0.0.1", 10809))))
            assertTrue(proxy.verifyHealthy())
            val updated = run("su 0 iptables -t nat -S AXIOMCAP_PROXY")
            assertFalse(updated, updated.contains("--dport 7890"))
            assertTrue(updated, updated.contains("--dport 10809"))

            // Clearing proxies empties AXIOMCAP_PROXY while leaving AXIOMCAP_OUT healthy.
            assertTrue(proxy.updateLocalProxies(emptyList()))
            assertTrue(proxy.verifyHealthy())
            assertFalse(run("su 0 iptables -t nat -S AXIOMCAP_PROXY").contains("-A AXIOMCAP_PROXY"))

            // Tampering with AXIOMCAP_PROXY must fail health checks.
            assertTrue(proxy.updateLocalProxies(initial))
            run("su 0 iptables -t nat -F AXIOMCAP_PROXY")
            assertFalse(proxy.verifyHealthy())
        } finally {
            proxy.close()
        }
        assertFalse(run("su 0 iptables -t nat -S").contains("AXIOMCAP_PROXY"))
    }
}
