package dev.axiomcap

import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.system.Os
import androidx.compose.runtime.*
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.URI
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import kotlinx.coroutines.*

// Installation is unprivileged. Only the release selected by the native ABI
// is available, and the APK contains neither a probe nor a decoder.
internal class CollectorPackage(private val app: CapApp) {
    private val pkg = Bridge.invoke("observerPackage")
    val version = pkg.getString("Version")
    val arch = pkg.getString("Arch")
    val digest = pkg.getString("Digest")
    val file = File(app.noBackupFilesDir, "ecapture-$version-android-$arch")
    var installed by mutableStateOf(file.isFile)
        private set
    var installing by mutableStateOf(false)
        private set
    var issue by mutableStateOf("")
        private set

    private fun downloadProxy(): String? {
        val proxy = ProxySelector.getDefault()?.select(URI("https://github.com/gojue/ecapture/"))?.firstOrNull()
        if (proxy?.type() != Proxy.Type.HTTP) return null
        val address = proxy.address() as? InetSocketAddress ?: return null
        val host = address.hostString.removeSurrounding("[", "]")
        return if (':' in host) "[$host]:${address.port}" else "$host:${address.port}"
    }

    fun install(source: Uri? = null) {
        if (app.debug || app.busy || installing) return
        installing = true
        issue = ""
        app.tasks.launch {
            try {
                withContext(Dispatchers.IO) {
                    val dir = "Path" to app.noBackupFilesDir.path
                    if (source == null) {
                        Bridge.invoke("observerInstall", dir, "Proxy" to downloadProxy())
                    } else {
                        val archive = checkNotNull(app.contentResolver.openFileDescriptor(source, "r"))
                        Bridge.invoke("observerImport", dir, "FD" to archive.detachFd())
                    }
                }
            } catch (ex: Exception) {
                issue = ex.message ?: "下载失败，请重试"
            } finally {
                installed = file.isFile
                installing = false
            }
        }
    }

    fun remove() {
        if (app.debug || app.busy || installing) return
        file.delete()
        installed = file.isFile
        issue = if (installed) "无法移除 eCapture" else ""
    }
}

internal class ManagedObserver private constructor(private val process: Process) : AutoCloseable {
    // EOF also reaches the parent shell if the app is killed. Only that shell
    // owns the child PID, and it waits for the child before removing its files.
    override fun close() {
        runCatching {
            process.outputStream.use { it.write("STOP\n".toByteArray()) }
        }
        runCatching {
            if (!process.waitFor(4, TimeUnit.SECONDS)) process.destroy()
        }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
    }

    companion object {
        internal fun boringSslVersion(app: CapApp): String {
            val apexApi =
                listOf("com.google.android.conscrypt", "com.android.conscrypt").firstNotNullOfOrNull { name ->
                    runCatching {
                        val info = app.packageManager.getPackageInfo(name, PackageManager.MATCH_APEX)
                        val major = (info.longVersionCode / 10_000_000L).toInt()
                        major.takeIf { it in 30..45 }
                    }.getOrNull()
                }
            val api = maxOf(Build.VERSION.SDK_INT, apexApi ?: 0)
            return when {
                api >= 37 -> "boringssl_a_17"
                api >= 33 -> "boringssl_a_${api - 20}"
                else -> ""
            }
        }

        internal fun activeInterface(app: CapApp): String =
            runCatching {
                app.connectivity.getLinkProperties(app.connectivity.activeNetwork)
                    ?.interfaceName
                    ?.takeIf { it.matches(Regex("[A-Za-z0-9._-]{1,32}")) && it != "lo" }
                    .orEmpty()
            }.getOrDefault("")

        fun start(app: CapApp, uid: Int, exclusiveUid: Boolean, config: Json): ManagedObserver {
            val pkg = app.collector
            check(pkg.file.isFile) { "请在抓包方式中安装 eCapture" }
            require(uid >= 0) { "目标应用 UID 无效" }
            val kernel = Os.uname().release.split('.', '-')
            val major = kernel.getOrNull(0)?.toIntOrNull() ?: 0
            val minor = kernel.getOrNull(1)?.toIntOrNull() ?: 0
            val (minMajor, minMinor) = when {
                pkg.arch == "arm64" -> 5 to 5
                uid > 0 -> 5 to 2
                else -> 4 to 18
            }
            check(major > minMajor || major == minMajor && minor >= minMinor) {
                "eCapture 需要内核 $minMajor.$minMinor 或更高版本"
            }
            val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
            val token = UUID.randomUUID().toString().replace("-", "")
            config.put("ObserverPort", port).put("ObserverToken", token).put("UIDFiltered", exclusiveUid)
            val path = pkg.file.absolutePath
            require(path.matches(Regex("/[A-Za-z0-9_./-]+")) && pkg.digest.matches(Regex("[0-9a-f]{64}")))
            val sslVersion = boringSslVersion(app).ifEmpty { "-" }
            val ifname = activeInterface(app).ifEmpty { "-" }
            require(sslVersion == "-" || sslVersion.matches(Regex("boringssl_a_1[3-7]")))
            require(ifname == "-" || ifname.matches(Regex("[A-Za-z0-9._-]{1,32}")))
            // No package names, saved endpoints or UI strings enter the shell.
            val script = app.assets.open("ecapture.sh").bufferedReader().use { it.readText() }
            return awaitReady(
                RootProxy.spawnSu("-c", "set -- '$path' ${pkg.digest} $uid $port $token $sslVersion $ifname\n$script")
            )
        }

        internal fun awaitReady(process: Process): ManagedObserver {
            val session = ManagedObserver(process)
            try {
                val status = CompletableFuture<String>()
                thread(name = "axiomcap-collector", isDaemon = true) {
                    status.complete(runCatching { process.inputStream.bufferedReader().readLine() }.getOrNull())
                }
                when (status.get(25, TimeUnit.SECONDS)) {
                    "READY" -> return session
                    "DIGEST" -> error("eCapture 文件校验失败，请移除后重新安装")
                    "STAGE" -> error("无法准备 eCapture，请检查 Root 权限和存储空间")
                    "EXIT" -> error("eCapture 探针启动失败，请检查设备内核、网络接口和 TLS 支持")
                    else -> error("未获得 Root 权限，请在 Root 管理器中授权")
                }
            } catch (ex: Exception) {
                session.close()
                if (ex is TimeoutException) error("等待 Root 授权或 eCapture 启动超时")
                throw ex
            }
        }
    }
}
