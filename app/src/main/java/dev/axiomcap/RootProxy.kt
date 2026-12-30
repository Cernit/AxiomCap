package dev.axiomcap

import android.content.Context
import android.net.InetAddresses
import android.net.LocalServerSocket
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process as OsProcess
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal class RootAccessDenied(cause: Throwable? = null) :
    IllegalStateException(uiText(R.string.root_access_denied_check_permissions_in), cause)

internal class RootUnavailable(cause: Throwable) :
    IllegalStateException(uiText(R.string.cant_start_su_check_the_devices), cause)

internal data class ProcLookupKeys(
    val v4Local: String,
    val v4Remote: String,
    val v6Local: String,
    val v6Remote: String,
    val localPortHex: String,
)

internal class RootProxy private constructor(
    private val process: Process,
    private val writer: BufferedWriter,
    private val reader: BufferedReader,
    private val stderr: StringBuilder,
) : AutoCloseable {
    private val ioLock = Any()
    private val readerPool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "axiomcap-root-io").apply { isDaemon = true }
    }
    @Volatile private var closed = false
    @Volatile var coverage: RootCoverage? = null
        private set

    val alive: Boolean
        get() = !closed && process.isAlive

    private val monitor4 = RootHandshakeMonitor()
    private val monitor6 = RootHandshakeMonitor()

    private data class Helper(val apk: String, val abi: String, val digest: String)

    private fun helper(context: Context, name: String): Helper {
        val apk = context.applicationInfo.sourceDir
        require(apk.matches(Regex("/[a-zA-Z0-9/._+=~-]+")))
        val abi = Build.SUPPORTED_ABIS.first { it == "arm64-v8a" || it == "x86_64" }
        val cacheKey = "$apk:$abi:$name"
        return helperCache.computeIfAbsent(cacheKey) {
            val hash = MessageDigest.getInstance("SHA-256")
            context.assets.open("root-$name/$abi").use { input ->
                val buf = ByteArray(32768)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    hash.update(buf, 0, n)
                }
            }
            Helper(apk, abi, hash.digest().joinToString("") { "%02x".format(it) })
        }
    }

    // Registration alone does not start a privileged listener. The shell
    // tries it for UDP and for TCP without REDIRECT, never for raw packets.
    fun registerRelay(context: Context, socket: String) {
        if (socket.isEmpty()) return
        require(socket.matches(Regex("axiomcap-tcp-(?:[a-f0-9]{24}|probe)")))
        val (apk, abi, digest) = runCatching { helper(context, "relay") }.getOrNull() ?: return
        check(command("RELAY $apk $abi $digest $socket", 3_000L) == "OK")
    }

    // The one-shot TUN helper exits after the descriptor handoff.
    fun openTun(context: Context): ParcelFileDescriptor? = runCatching {
        val (apk, abi, digest) = helper(context, "tun")
        val token = UUID.randomUUID().toString().replace("-", "")
        val socket = "axiomcap-$token"
        val iface = "acudp${token.take(8)}"
        LocalServerSocket(socket).use { server ->
            val reply = command("TUN ${OsProcess.myUid()} $apk $abi $socket $iface $digest", 8_000L)
            check(reply == "TUN")
            val poll = StructPollfd().apply {
                fd = server.fileDescriptor
                events = OsConstants.POLLIN.toShort()
            }
            check(Os.poll(arrayOf(poll), 1500) == 1 && (poll.revents.toInt() and OsConstants.POLLIN) != 0)
            server.accept().use { sender ->
                check(sender.peerCredentials.uid == 0)
                sender.soTimeout = 1500
                val marker = sender.inputStream.read()
                val fds = sender.ancillaryFileDescriptors.orEmpty()
                try {
                    check(marker == 'T'.code && fds.size == 1)
                    ParcelFileDescriptor.dup(fds.single())
                } finally {
                    fds.forEach { Os.close(it) }
                }
            }
        }
    }.getOrNull()

    fun probe(context: Context, apps: CaptureApps): RootCoverage {
        val uids = context.targetUids(apps).values.toSet()
        val ports = Bridge.invoke("rootPorts")
        registerRelay(context, "axiomcap-tcp-probe")
        return openTun(context).use { tun ->
            prepare("PROBE", OsProcess.myUid(), apps.mode, uids, ports.getInt("Port4"), ports.getInt("Port6"), tun != null)
        }
    }

    private fun prepare(
        commandName: String,
        myUid: Int,
        mode: AppMode,
        uids: Set<Int>,
        port4: Int,
        port6: Int,
        tunReady: Boolean,
        packets: Boolean = false,
        localProxies: List<LocalProxyEndpoint> = emptyList(),
    ): RootCoverage {
        require(myUid > 0 && uids.all { it >= 0 && it != myUid }) { uiText(R.string.rootproxy_invalid_target_uid) }
        require((mode == AppMode.ALL) == uids.isEmpty()) { uiText(R.string.select_target_apps_again) }
        require(port4 in 0..65535 && port6 in 0..65535) { uiText(R.string.invalid_listening_port) }
        val target = if (uids.isEmpty()) "all" else mode.name.lowercase() + ":" + uids.sorted().joinToString(",")
        val modeArg = if (packets) "packets" else "default"
        val proxies = if (packets) "none" else formatLocalProxiesWire(normalizeLocalProxies(localProxies))
        val line = "$commandName $myUid $target $port4 $port6 ${if (tunReady) 1 else 0} $modeArg $proxies"
        return RootCoverage.parse(command(line, 32_000L + 200L * uids.size))
    }

    fun prepareSetup(
        myUid: Int,
        mode: AppMode,
        uids: Set<Int>,
        port4: Int,
        port6: Int,
        tunReady: Boolean,
        packets: Boolean = false,
        localProxies: List<LocalProxyEndpoint> = emptyList(),
    ): RootCoverage {
        if (packets) require(mode == AppMode.INCLUDE && uids.size == 1) { uiText(R.string.raw_packets_require_one_app_with) }
        if (packets && (!tunReady || port4 != 0 || port6 != 0)) throw RootPacketPathUnavailable()
        val actual = prepare("SETUP", myUid, mode, uids, port4, port6, tunReady, packets, localProxies)
        // SETUP has not linked OUTPUT yet. Never commit a partial packet recording.
        if (packets && !actual.allTun) throw RootPacketPathUnavailable()
        return actual
    }

    fun resetPrepared() {
        check(command("RESET", 8_000L) == "OK") { uiText(R.string.root_forwarding_reset_failed) }
    }

    fun commitSetup(actual: RootCoverage) {
        check(actual.usable) { uiText(R.string.no_tcp_or_udp_forwarding_available) }
        check(command("COMMIT", 8_000L) == "OK") { uiText(R.string.root_forwarding_rules_inactive_check_again) }
        coverage = actual
    }

    fun setup(
        myUid: Int,
        mode: AppMode,
        uids: Set<Int>,
        port4: Int,
        port6: Int,
        tunReady: Boolean,
        packets: Boolean = false,
        localProxies: List<LocalProxyEndpoint> = emptyList(),
    ) {
        val actual = prepareSetup(myUid, mode, uids, port4, port6, tunReady, packets, localProxies)
        commitSetup(actual)
    }

    fun updateLocalProxies(localProxies: List<LocalProxyEndpoint>): Boolean {
        if (!alive) return false
        val wire = formatLocalProxiesWire(normalizeLocalProxies(localProxies))
        return runCatching { command("PROXIES $wire", 6_000L) == "OK" }.getOrDefault(false)
    }

    fun lookupUid(protocol: Int, localIp: String, localPort: Int, remoteIp: String, remotePort: Int): Int {
        if (!alive || protocol != 6 && protocol != 17) return -1
        val keys = procKeys(localIp, localPort, remoteIp, remotePort) ?: return -1
        return runCatching {
            val reply =
                command(
                    "UID ${keys.v4Local} ${keys.v4Remote} ${keys.v6Local} ${keys.v6Remote} ${keys.localPortHex} $protocol",
                    1_500L,
                )
            if (reply.startsWith("UID ")) reply.substring(4).trim().toIntOrNull() ?: -1 else -1
        }.getOrDefault(-1)
    }

    fun verifyHealthy() = checkHealth() != null

    fun checkHealth(): RootTraffic? {
        if (!alive) return null
        return runCatching {
            val fields = command("PING", 4_000L).split(' ')
            check(fields.size == 3 && fields[0] == "PONG")
            val stats = Bridge.invoke("rootTraffic")
            fun sample(key: String, syn: String): RootTcpSample {
                val item = stats.optJSONObject(key)
                return RootTcpSample(syn.takeUnless { it == "-" }?.toLong(), item?.optLong("Accepted") ?: 0,
                    item?.optLong("Read") ?: 0, item?.optLong("Written") ?: 0)
            }
            val v4 = sample("IPv4", fields[1])
            val v6 = sample("IPv6", fields[2])
            val stalled = listOfNotNull(
                "IPv4".takeIf { monitor4.stalled(v4) },
                "IPv6".takeIf { monitor6.stalled(v6) },
            )
            val warning = if (stalled.isEmpty()) "" else
                stalled.joinToString(uiText(R.string.list_separator)) + uiText(R.string.tcp_handshakes_repeated_without_new_connections)
            fun udp(key: String): RootUdpSample {
                val item = stats.optJSONObject(key)
                return RootUdpSample(item?.optLong("Read") ?: 0, item?.optLong("Written") ?: 0)
            }
            RootTraffic(v4, v6, udp("UDP4"), udp("UDP6"), warning)
        }.getOrNull()
    }

    override fun close() {
        if (closed) return
        closed = true
        synchronized(ioLock) {
            runCatching {
                if (process.isAlive) {
                    writer.write("STOP\n")
                    writer.flush()
                    readLineTimed(2_500L)
                }
            }
            runCatching { writer.close() }
            // A timed-out read can hold the BufferedReader lock until the shell exits.
            if (process.isAlive) {
                runCatching {
                    if (!process.waitFor(1_500L, TimeUnit.MILLISECONDS)) {
                        process.destroyForcibly()
                    }
                }
            }
            runCatching { reader.close() }
            readerPool.shutdownNow()
        }
    }

    private fun command(line: String, timeoutMs: Long): String =
        synchronized(ioLock) {
            check(!closed && process.isAlive) { uiText(R.string.root_session_disconnected) }
            writer.write(line)
            writer.write("\n")
            writer.flush()
            readLineTimed(timeoutMs) ?: error(errorDetail(uiText(R.string.root_session_unresponsive_or_closed)))
        }

    private fun readLineTimed(timeoutMs: Long): String? {
        val future = readerPool.submit(Callable { reader.readLine() })
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            error(uiText(R.string.root_command_timed_out))
        }
    }

    private fun errorDetail(fallback: String): String {
        val err = synchronized(stderr) { stderr.toString().trim() }
        return if (err.isEmpty()) fallback else "$fallback · ${err.lineSequence().first().take(120)}"
    }

    companion object {
        private val helperCache = java.util.concurrent.ConcurrentHashMap<String, Helper>()
        @Volatile private var cachedScript: String? = null
        private val SU_PATHS =
            listOf(
                "su",
                "/system/bin/su",
                "/system/xbin/su",
                "/sbin/su",
                "/su/bin/su",
                "/vendor/bin/su",
                "/data/adb/ksu/bin/su",
                "/data/adb/ap/bin/su",
            )

        fun hasSuBinary(): Boolean {
            val envDirs =
                (System.getenv("PATH") ?: "")
                    .split(':')
                    .filter { it.isNotBlank() }
                    .map { "$it/su" }
            return (SU_PATHS.drop(1) + envDirs).any { path ->
                runCatching { File(path).exists() }.getOrDefault(false)
            }
        }

        fun open(context: Context): RootProxy {
            val script = cachedScript ?: context.assets.open("root_proxy.sh").bufferedReader().use { it.readText() }
                .also { cachedScript = it }
            return start(spawnSu(), script)
        }

        // An explicit refusal from su may appear before our script can
        // print its own reply. Never infer a denial from EOF/exit code alone.
        private val denial = Regex(
            """(?:(?:\S*/)?su:\s*)?(?:permission denied|access denied|request (?:rejected|denied)|not allowed|unauthorized|拒绝授权|权限被拒绝)\.?""",
            RegexOption.IGNORE_CASE,
        )

        internal fun start(process: Process, script: String): RootProxy {
            val stderr = StringBuilder()
            val errors = Thread({
                    runCatching {
                        BufferedReader(InputStreamReader(process.errorStream, Charsets.UTF_8)).use {
                            val buf = CharArray(512)
                            while (true) {
                                val n = it.read(buf)
                                if (n < 0) break
                                synchronized(stderr) {
                                    if (stderr.length < 4096) stderr.append(buf, 0, n)
                                }
                            }
                        }
                    }
                }, "axiomcap-root-stderr")
                .apply {
                    isDaemon = true
                    start()
                }
            val writer = BufferedWriter(OutputStreamWriter(process.outputStream, Charsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))
            val proxy = RootProxy(process, writer, reader, stderr)
            var reply: String? = null
            try {
                writer.write(script.trimEnd() + "\n")
                writer.flush()
                reply = proxy.readLineTimed(15_000L)
                when {
                    reply == "READY" -> return proxy
                    reply == "ERR ROOT_REQUIRED" -> throw RootAccessDenied()
                    reply != null && reply.startsWith("ERR") ->
                        error(reply.removePrefix("ERR").trim().ifEmpty { uiText(R.string.root_service_failed_to_start) })
                    else -> error(proxy.errorDetail(uiText(R.string.root_service_not_ready)))
                }
            } catch (ex: Exception) {
                proxy.close()
                if (reply == null || denial.matches(reply.trim())) {
                    // su can close stdin early (broken pipe) and write the
                    // denial to stderr just before exiting.
                    errors.join(200)
                    val message = synchronized(stderr) { stderr.toString() }
                    if (reply != null || message.lineSequence().any { denial.matches(it.trim()) }) {
                        throw RootAccessDenied(ex)
                    }
                }
                throw ex
            }
        }

        internal fun spawnSu(vararg args: String): Process {
            var last: Exception? = null
            for (candidate in SU_PATHS) {
                if (candidate != "su" && !runCatching { File(candidate).exists() }.getOrDefault(false)) {
                    continue
                }
                try {
                    return ProcessBuilder(candidate, *args).start()
                } catch (ex: IOException) {
                    last = ex
                }
            }
            throw RootUnavailable(checkNotNull(last))
        }

        internal fun procKeys(
            localIp: String,
            localPort: Int,
            remoteIp: String,
            remotePort: Int,
        ): ProcLookupKeys? {
            if (localPort !in 1..65535 || remotePort !in 1..65535) return null
            val loc = runCatching { InetAddresses.parseNumericAddress(localIp).address }.getOrNull() ?: return null
            val rem = runCatching { InetAddresses.parseNumericAddress(remoteIp).address }.getOrNull() ?: return null
            val lpHex = "%04X".format(Locale.ROOT, localPort)
            val rpHex = "%04X".format(Locale.ROOT, remotePort)
            return if (loc.size == 4 && rem.size == 4) {
                val loc4 = formatWord(loc, 0)
                val rem4 = formatWord(rem, 0)
                val loc6 = formatV4MappedV6(loc)
                val rem6 = formatV4MappedV6(rem)
                ProcLookupKeys("$loc4:$lpHex", "$rem4:$rpHex", "$loc6:$lpHex", "$rem6:$rpHex", lpHex)
            } else if (loc.size == 16 && rem.size == 16) {
                val loc6 = formatV6(loc)
                val rem6 = formatV6(rem)
                ProcLookupKeys("-", "-", "$loc6:$lpHex", "$rem6:$rpHex", lpHex)
            } else {
                null
            }
        }

        private fun formatWord(bytes: ByteArray, offset: Int): String {
            val word = ByteBuffer.wrap(bytes, offset, 4).order(ByteOrder.nativeOrder()).int
            return "%08X".format(Locale.ROOT, word)
        }

        private fun formatV6(bytes: ByteArray): String =
            formatWord(bytes, 0) +
                formatWord(bytes, 4) +
                formatWord(bytes, 8) +
                formatWord(bytes, 12)

        private fun formatV4MappedV6(v4: ByteArray): String {
            val mapped = ByteArray(16)
            mapped[10] = 0xFF.toByte()
            mapped[11] = 0xFF.toByte()
            System.arraycopy(v4, 0, mapped, 12, 4)
            return formatV6(mapped)
        }
    }
}
