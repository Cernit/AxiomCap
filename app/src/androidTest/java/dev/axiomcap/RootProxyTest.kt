package dev.axiomcap

import android.os.ParcelFileDescriptor
import android.os.Process as OsProcess
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.File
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
        assertFalse(full.allTun)
        assertTrue(RootCoverage.parse("OK tun tun 1 1").allTun)
        assertFalse(RootCoverage.parse("OK tun tun 0 1").allTun)
        assertFalse(RootCoverage.parse("OK tun direct 1 1").allTun)
        assertTrue(full.covers(RootCoverage.parse("OK tun redirect 1 1")))
        assertEquals("IPv6 TCP 直连", RootCoverage.parse("OK redirect direct 1 1").status)
        assertTrue(RootCoverage.parse("OK direct tun 1 0").status.contains("HTTP/3 仅 IPv4"))
        assertTrue(RootCoverage.parse("OK tun tun 0 1").status.contains("HTTP/3 仅 IPv6"))
        assertFalse(RootCoverage.parse("OK redirect direct 0 0").udp)
        assertFalse(RootCoverage.parse("OK direct direct 0 0").usable)
        assertFalse(RootCoverage.parse("OK direct tun 1 1").covers(full))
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
                proxy.setup(OsProcess.myUid(), mode, uids, reply.getInt("Port4"), reply.getInt("Port6"), true)
                val coverage = checkNotNull(proxy.coverage)
                assertTrue(coverage.udp4 && coverage.udp6)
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
                            val owner = rules.single { it.contains("--uid-owner $uid ") && !it.contains("-j CONNMARK") }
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
                shutdown()
            }
        }
    }

    @Test
    fun emulatorUdp() = checkTraffic(forceTun = false)

    @Test
    fun emulatorTunOnly() = checkTraffic(forceTun = true)

    @Test
    fun emulatorTcpContinuity() {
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
            val tun = checkNotNull(proxy.openTun(app))
            val cfg = json("Mode" to "debug", "Backend" to "tproxy")
            val reply = Bridge.invoke("switch", "Config" to cfg, "FD" to tun.detachFd())
            app.attachBackend(proxy, "tproxy", "")
            proxy.setup(OsProcess.myUid(), AppMode.INCLUDE, setOf(2000), 0, 0, reply.getBoolean("TUN"))
            assertTrue(run("su 0 iptables -t mangle -S AXIOMCAP_TCP").contains("-j CONNMARK"))
            exchange("during")
            // A fresh connection to the same origin must go through the TUN.
            val next = automation.executeShellCommandRw("nc -w 4 -W 5 10.0.2.2 18881")
            ParcelFileDescriptor.AutoCloseInputStream(next[0]).bufferedReader().use { input ->
                ParcelFileDescriptor.AutoCloseOutputStream(next[1]).use { output ->
                    output.write("new-stream\n".toByteArray())
                    assertEquals("new-stream", input.readLine())
                }
            }
            val rows = Bridge.invoke("snapshot", "Rev" to 0).getJSONArray("Rows").objects()
            val stream = rows.single {
                it.str("Session") == reply.str("Session") && it.str("IP") == "10.0.2.2" && it.optInt("Port") == 18881
            }
            assertEquals("TCP", stream.str("Transport"))
            assertEquals("Root 透明代理", stream.str("Source"))
            assertTrue(stream.str("App").isNotBlank())
            assertTrue(proxy.verifyHealthy())
            run("su 0 iptables -t mangle -D OUTPUT -p tcp -j AXIOMCAP_TCP")
            assertFalse(proxy.verifyHealthy())
            proxy.close()
            exchange("after")
        } finally {
            proxy.close()
            shutdown()
            writer.close()
            reader.close()
        }
    }

    // On a dedicated phone the app owns the Root grant. The test client
    // runs as shell and only talks to documentation IPs answered locally.
    @Test
    fun deviceTraffic() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("rootTraffic") == "yes")
        if (args.getString("dummyRoute") != "yes") {
            checkTraffic(forceTun = false, device = true)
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
            checkTraffic(forceTun = false, device = true)
        } finally {
            network.outputStream.close()
            assertTrue(network.waitFor(5, TimeUnit.SECONDS))
            assertEquals(0, network.exitValue())
            assertFalse(run("ip -6 rule show").contains("9982:"))
            assertFalse(run("ip -6 route show table all").contains("actest6"))
        }
    }

    private fun checkTraffic(forceTun: Boolean, device: Boolean = false) {
        val proxy = if (device) RootProxy.open(app) else proxy(shell())
        val archive = if (device) null else File(app.cacheDir, "test-root-${System.nanoTime()}")
        try {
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
            val tun = checkNotNull(proxy.openTun(app)) { "TUN handoff failed" }
            val reply = Bridge.invoke("switch", "Config" to cfg, "FD" to tun.detachFd(), "Data" to ca)
            assertTrue(reply.optBoolean("TUN"))
            // Raw mode uses the verified exclusive UID just like CaptureService.
            // Retain the per-socket lookup test on the ordinary REDIRECT path.
            app.attachBackend(proxy, "tproxy", if (forceTun) cfg.str("Target") else "")
            proxy.setup(OsProcess.myUid(), AppMode.INCLUDE, setOf(2000),
                reply.getInt("Port4"), reply.getInt("Port6"), true, packets = forceTun)
            val coverage = checkNotNull(proxy.coverage)
            assertTrue("incomplete setup: $coverage", coverage.complete)
            if (forceTun) assertEquals(RootCoverage(TcpPath.TUN, TcpPath.TUN, true, true), coverage)
            else if (!device) assertEquals(TcpPath.REDIRECT, coverage.tcp4)
            assertTrue(proxy.verifyHealthy())
            assertTrue(Bridge.invoke("health").optBoolean("Healthy"))
            val result = if (device) run("/data/local/tmp/axiomcap-root-check-h3 $ca local")
                else run("su 2000 /data/local/tmp/axiomcap-h3 $ca")
            val rows = Bridge.invoke("snapshot", "Rev" to 0).getJSONArray("Rows").objects()
            val summary = rows.joinToString { "${it.str("IP")} ${it.str("Protocol")} ${it.str("State")}" }
            if (device && result != "OK") {
                val diag = RootProxy.spawnSu("-c",
                    "ip6tables -t mangle -nvL AXIOMCAP_UDP; ip6tables -t mangle -nvL AXIOMCAP_TCP; ip -6 rule show | grep ^9971:")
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
                assertEquals(setOf("QUIC v1", "QUIC v2"), https.filter { it.str("IP") == ip }.map { it.str("Transport") }.toSet())
            }
            if (!device) {
                assertTrue(captured.any { it.str("Protocol") == "DNS" && it.str("Host") == "blocked.axiom.test" && it.str("State") == "已阻断" })
                val echo = captured.filter { it.str("IP") == "10.0.2.2" && it.str("Source") == "Root 透明代理" }
                assertEquals(setOf(18881, 18882), echo.map { it.optInt("Port") }.toSet())
            }
            assertTrue(proxy.verifyHealthy())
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
        val echo = rows.filter { it.str("IP") == "10.0.2.2" }
        val tcp = echo.single { it.str("Transport") == "TCP" }
        for (direction in listOf("up", "down")) {
            val stream = tcp.read("payloadStream", "Action" to direction)
            assertFalse(stream.getBoolean("HasGap"))
            assertEquals("axiom-stream-2026", String(Base64.decode(stream.str("Data"), Base64.DEFAULT)))
        }
        for (port in listOf(18881, 18882)) {
            val udp = echo.single { it.str("Transport") == "UDP" && it.optInt("Port") == port }
            val page = udp.read("payloadPage")
            assertTrue(page.getBoolean("Datagram"))
            assertEquals(6, page.getInt("Count"))
            for (number in 1..6) {
                val item = udp.read("payloadItem", "Offset" to number).getJSONArray("Items").getJSONObject(0)
                assertEquals(number % 2 == 1, item.getBoolean("Up"))
                val size = listOf(17, 1350, 4096)[(number - 1) / 2]
                assertArrayEquals(ByteArray(size) { port.toByte() }, Base64.decode(item.str("Data"), Base64.DEFAULT))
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
        if (!run("su 0 cat /proc/net/ip6_tables_names").lines().contains("nat"))
            assertEquals(TcpPath.TUN, preview.tcp6)
        fun clean() {
            for (family in listOf(4, 6)) {
                val cmd = if (family == 4) "iptables" else "ip6tables"
                for (table in listOf("mangle", "nat"))
                    assertFalse(run("su 0 $cmd -t $table -S").contains("AXIOMCAP_"))
                for (table in listOf(45941, 45942)) {
                    assertFalse(run("su 0 ip -$family rule show").contains("lookup $table"))
                    assertFalse(run("su 0 ip -$family route show table $table").contains("acudp"))
                }
            }
        }
        clean()
        // A guard with a confirmed scope rejects a loss of coverage.
        proxy(shell()).use { p ->
            assertThrows(IllegalStateException::class.java) {
                p.setup(OsProcess.myUid(), AppMode.INCLUDE, setOf(2000), 38010, 0, false, preview)
            }
            assertNull(p.coverage)
            assertFalse(run("su 0 iptables -t nat -S OUTPUT").contains("AXIOMCAP_"))
        }
        clean()
        // Capture may proceed with the remaining path. Keep that result after stop.
        val original = app.setup
        val session = app.session
        try {
            app.configure(Setup("tproxy", apps))
            proxy(shell()).use { p ->
                p.setup(OsProcess.myUid(), AppMode.INCLUDE, setOf(2000), 38010, 0, false)
                app.attachBackend(p, "tproxy", apps.single)
                app.activated("debug", "root_fixture")
                val actual = RootCoverage(TcpPath.REDIRECT, TcpPath.DIRECT, false, false)
                assertEquals(actual, app.rootCoverage)
                shutdown()
                assertNull(app.rootCoverage)
                assertEquals(actual, app.rootCheckFor("debug")?.coverage)
            }
        } finally {
            if (app.running) shutdown()
            app.session = session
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
                assertEquals(RootCoverage(TcpPath.TUN, TcpPath.DIRECT, false, true), proxy.coverage)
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
                assertEquals(RootCoverage(TcpPath.REDIRECT, TcpPath.TUN, false, true), proxy.coverage)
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
