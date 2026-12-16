package dev.axiomcap

import android.net.InetAddresses
import android.os.Process as OsProcess
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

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
    @Volatile var ipv6Active: Boolean = false
        private set

    val alive: Boolean
        get() = !closed && process.isAlive

    fun setup(myUid: Int, targetUid: Int?, port4: Int, port6: Int): Boolean {
        require(port4 in 1..65535) { "无效的 IPv4 监听端口" }
        require(port6 in 0..65535) { "无效的 IPv6 监听端口" }
        val target = targetUid?.toString() ?: "-"
        val reply = command("SETUP $myUid $target $port4 $port6", 12_000L)
        if (!reply.startsWith("OK")) {
            error(reply.removePrefix("ERR").trim().ifEmpty { "配置透明代理规则失败" })
        }
        ipv6Active = reply.contains("v6")
        return ipv6Active
    }

    fun lookupUid(localIp: String, localPort: Int, remoteIp: String, remotePort: Int): Int {
        if (!alive) return -1
        val keys = procKeys(localIp, localPort, remoteIp, remotePort) ?: return -1
        return runCatching {
            val reply =
                command(
                    "UID ${keys.v4Local} ${keys.v4Remote} ${keys.v6Local} ${keys.v6Remote} ${keys.localPortHex} ${OsProcess.myUid()}",
                    1_500L,
                )
            if (reply.startsWith("UID ")) reply.substring(4).trim().toIntOrNull() ?: -1 else -1
        }.getOrDefault(-1)
    }

    fun verifyHealthy(): Boolean {
        if (!alive) return false
        return runCatching { command("PING", 3_000L) == "PONG" }.getOrDefault(false)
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
            runCatching { reader.close() }
            if (process.isAlive) {
                runCatching {
                    if (!process.waitFor(1_500L, TimeUnit.MILLISECONDS)) {
                        process.destroyForcibly()
                    }
                }
            }
            readerPool.shutdownNow()
        }
    }

    private fun command(line: String, timeoutMs: Long): String =
        synchronized(ioLock) {
            check(!closed && process.isAlive) { "Root 会话已断开" }
            writer.write(line)
            writer.write("\n")
            writer.flush()
            readLineTimed(timeoutMs) ?: error(errorDetail("Root 会话无响应或已退出"))
        }

    private fun readLineTimed(timeoutMs: Long): String? {
        val future = readerPool.submit(Callable { reader.readLine() })
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            error("Root 命令超时")
        }
    }

    private fun errorDetail(fallback: String): String {
        val err = synchronized(stderr) { stderr.toString().trim() }
        return if (err.isEmpty()) fallback else "$fallback · ${err.lineSequence().first().take(120)}"
    }

    companion object {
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

        fun open(): RootProxy {
            val process = spawnSu()
            val stderr = StringBuilder()
            Thread({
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
            try {
                writer.write(BOOTSTRAP_SCRIPT)
                writer.flush()
                val ready = proxy.readLineTimed(15_000L)
                when {
                    ready == "READY" -> return proxy
                    ready != null && ready.startsWith("ERR") ->
                        error(ready.removePrefix("ERR").trim().ifEmpty { "未获得 Root 权限" })
                    else -> error(proxy.errorDetail("未获得 Root 权限，请在 Root 管理器中授权"))
                }
            } catch (ex: Exception) {
                proxy.close()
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
            throw IllegalStateException("未检测到 su，无法获取 Root 权限", last)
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

        private val BOOTSTRAP_SCRIPT =
            """
            PATH="/system/bin:/system/xbin:/product/bin:/vendor/bin:/sbin:${'$'}PATH"
            export PATH
            set +e
            if [ "$(id -u 2>/dev/null)" != "0" ]; then
              echo "ERR 需要 Root 权限"
              exit 1
            fi
            if ! command -v iptables >/dev/null 2>&1; then
              echo "ERR 系统缺少 iptables"
              exit 1
            fi
            CHAIN="AXIOMCAP_OUT"
            W4=""
            if iptables -w 5 -t nat -L OUTPUT >/dev/null 2>&1; then
              W4="5"
            elif iptables -w -t nat -L OUTPUT >/dev/null 2>&1; then
              W4="w"
            fi
            W6=""
            if command -v ip6tables >/dev/null 2>&1; then
              if ip6tables -w 5 -t nat -L OUTPUT >/dev/null 2>&1; then
                W6="5"
              elif ip6tables -w -t nat -L OUTPUT >/dev/null 2>&1; then
                W6="w"
              fi
            fi
            ipt4() {
              case "${'$'}W4" in
                5) iptables -w 5 "${'$'}@" ;;
                w) iptables -w "${'$'}@" ;;
                *) iptables "${'$'}@" ;;
              esac
            }
            ipt6() {
              case "${'$'}W6" in
                5) ip6tables -w 5 "${'$'}@" ;;
                w) ip6tables -w "${'$'}@" ;;
                *) ip6tables "${'$'}@" ;;
              esac
            }
            cleanup_v4() {
              while ipt4 -t nat -D OUTPUT -p tcp -j "${'$'}CHAIN" >/dev/null 2>&1; do :; done
              ipt4 -t nat -F "${'$'}CHAIN" >/dev/null 2>&1 || true
              ipt4 -t nat -X "${'$'}CHAIN" >/dev/null 2>&1 || true
            }
            cleanup_v6() {
              command -v ip6tables >/dev/null 2>&1 || return 0
              while ipt6 -t nat -D OUTPUT -p tcp -j "${'$'}CHAIN" >/dev/null 2>&1; do :; done
              ipt6 -t nat -F "${'$'}CHAIN" >/dev/null 2>&1 || true
              ipt6 -t nat -X "${'$'}CHAIN" >/dev/null 2>&1 || true
            }
            cleanup() {
              cleanup_v4
              cleanup_v6
            }
            trap cleanup EXIT INT TERM HUP
            setup_rules() {
              my_uid="${'$'}1"
              target_uid="${'$'}2"
              port4="${'$'}3"
              port6="${'$'}4"
              cleanup
              if ! ipt4 -t nat -N "${'$'}CHAIN" 2>/dev/null; then
                echo "ERR 无法创建 iptables 链，请确认内核支持 nat 表"
                return 1
              fi
              if ! ipt4 -t nat -A "${'$'}CHAIN" -m owner --uid-owner "${'$'}my_uid" -j RETURN 2>/dev/null; then
                cleanup
                echo "ERR 内核不支持 iptables owner 匹配"
                return 1
              fi
              ipt4 -t nat -A "${'$'}CHAIN" -o lo -j RETURN 2>/dev/null
              ipt4 -t nat -A "${'$'}CHAIN" -d 0.0.0.0/8 -j RETURN 2>/dev/null
              ipt4 -t nat -A "${'$'}CHAIN" -d 127.0.0.0/8 -j RETURN 2>/dev/null
              ipt4 -t nat -A "${'$'}CHAIN" -d 224.0.0.0/4 -j RETURN 2>/dev/null
              ipt4 -t nat -A "${'$'}CHAIN" -d 240.0.0.0/4 -j RETURN 2>/dev/null
              ipt4 -t nat -A "${'$'}CHAIN" -m mark --mark 0x20000/0x20000 -j RETURN 2>/dev/null || true
              if [ "${'$'}target_uid" = "-" ]; then
                if ! ipt4 -t nat -A "${'$'}CHAIN" -p tcp -j REDIRECT --to-ports "${'$'}port4" 2>/dev/null; then
                  cleanup
                  echo "ERR 内核不支持 iptables REDIRECT 转发"
                  return 1
                fi
              else
                if ! ipt4 -t nat -A "${'$'}CHAIN" -p tcp -m owner --uid-owner "${'$'}target_uid" -j REDIRECT --to-ports "${'$'}port4" 2>/dev/null; then
                  cleanup
                  echo "ERR 内核不支持按应用 UID 转发 TCP"
                  return 1
                fi
              fi
              if ! ipt4 -t nat -I OUTPUT 1 -p tcp -j "${'$'}CHAIN" 2>/dev/null; then
                cleanup
                echo "ERR 无法挂载 iptables OUTPUT 规则"
                return 1
              fi
              v6="v4only"
              if [ "${'$'}port6" -gt 0 ] 2>/dev/null && command -v ip6tables >/dev/null 2>&1; then
                if ipt6 -t nat -N "${'$'}CHAIN" 2>/dev/null \
                  && ipt6 -t nat -A "${'$'}CHAIN" -m owner --uid-owner "${'$'}my_uid" -j RETURN 2>/dev/null \
                  && ipt6 -t nat -A "${'$'}CHAIN" -o lo -j RETURN 2>/dev/null \
                  && ipt6 -t nat -A "${'$'}CHAIN" -d ::/128 -j RETURN 2>/dev/null \
                  && ipt6 -t nat -A "${'$'}CHAIN" -d ::1/128 -j RETURN 2>/dev/null \
                  && ipt6 -t nat -A "${'$'}CHAIN" -d fe80::/10 -j RETURN 2>/dev/null \
                  && ipt6 -t nat -A "${'$'}CHAIN" -d ff00::/8 -j RETURN 2>/dev/null; then
                  ipt6 -t nat -A "${'$'}CHAIN" -m mark --mark 0x20000/0x20000 -j RETURN 2>/dev/null || true
                  v6_ok=0
                  if [ "${'$'}target_uid" = "-" ]; then
                    ipt6 -t nat -A "${'$'}CHAIN" -p tcp -j REDIRECT --to-ports "${'$'}port6" 2>/dev/null \
                      && ipt6 -t nat -I OUTPUT 1 -p tcp -j "${'$'}CHAIN" 2>/dev/null && v6_ok=1
                  else
                    ipt6 -t nat -A "${'$'}CHAIN" -p tcp -m owner --uid-owner "${'$'}target_uid" -j REDIRECT --to-ports "${'$'}port6" 2>/dev/null \
                      && ipt6 -t nat -I OUTPUT 1 -p tcp -j "${'$'}CHAIN" 2>/dev/null && v6_ok=1
                  fi
                  if [ "${'$'}v6_ok" = "1" ]; then
                    v6="v6"
                  else
                    cleanup_v6
                  fi
                else
                  cleanup_v6
                fi
              fi
              echo "OK ${'$'}v6"
            }
            FOUND=""
            lookup_file() {
              f="${'$'}1"
              loc_want="${'$'}2"
              rem_want="${'$'}3"
              port_hex="${'$'}4"
              skip_uid="${'$'}5"
              fb=""
              FOUND=""
              [ -r "${'$'}f" ] || return 1
              while read -r sl loc rem st q tr rt uid rest; do
                if [ "${'$'}rem" = "${'$'}rem_want" ]; then
                  if [ "${'$'}loc" = "${'$'}loc_want" ]; then
                    FOUND="${'$'}uid"
                    return 0
                  fi
                  case "${'$'}loc" in
                    *:"${'$'}port_hex")
                      if [ "${'$'}uid" != "${'$'}skip_uid" ] && [ -z "${'$'}fb" ]; then
                        fb="${'$'}uid"
                      fi
                      ;;
                  esac
                fi
              done < "${'$'}f"
              if [ -n "${'$'}fb" ]; then
                FOUND="${'$'}fb"
                return 0
              fi
              return 1
            }
            echo "READY"
            while read -r cmd a1 a2 a3 a4 a5 a6; do
              case "${'$'}cmd" in
                SETUP)
                  setup_rules "${'$'}a1" "${'$'}a2" "${'$'}a3" "${'$'}a4"
                  ;;
                UID)
                  FOUND=""
                  if [ "${'$'}a1" != "-" ]; then
                    lookup_file /proc/net/tcp "${'$'}a1" "${'$'}a2" "${'$'}a5" "${'$'}a6" 2>/dev/null
                  fi
                  if [ -z "${'$'}FOUND" ] && [ "${'$'}a3" != "-" ]; then
                    lookup_file /proc/net/tcp6 "${'$'}a3" "${'$'}a4" "${'$'}a5" "${'$'}a6" 2>/dev/null
                  fi
                  if [ -n "${'$'}FOUND" ]; then
                    echo "UID ${'$'}FOUND"
                  else
                    echo "UID -1"
                  fi
                  ;;
                PING)
                  if ipt4 -t nat -C OUTPUT -p tcp -j "${'$'}CHAIN" >/dev/null 2>&1; then
                    echo "PONG"
                  else
                    echo "ERR 透明代理规则已被外部清除"
                  fi
                  ;;
                STOP)
                  cleanup
                  trap - EXIT INT TERM HUP
                  echo "OK"
                  exit 0
                  ;;
              esac
            done
            """
                .trimIndent() + "\n"
    }
}
