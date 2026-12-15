package dev.axiomcap

import android.app.Application
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.AtomicFile
import androidx.compose.runtime.*
import androidx.core.content.edit
import java.io.File
import java.net.InetSocketAddress
import java.util.UUID
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

typealias Json = JSONObject

fun json(vararg fields: Pair<String, Any?>) =
    Json().apply { fields.forEach { put(it.first, it.second) } }

fun JSONArray.objects() = List(length()) { getJSONObject(it) }

fun Json.str(key: String) = if (isNull(key)) "" else optString(key)

fun Json.copy() = Json(toString())

fun Json.title() = str("Host").ifBlank { str("IP").ifBlank { "未知目标" } }

fun Json.hits() = optJSONArray("Hits")?.objects().orEmpty()

fun Json.ticket() = str("Ticket").isNotEmpty()

fun Json.deep() =
    listOf("Method", "Path", "Header").any { str(it).isNotBlank() } ||
        optInt("Code") != 0 ||
        str("Action") in listOf("request", "response")

const val LAB = "dev.axiomcap.lab"

object Bridge {
    lateinit var app: CapApp

    init {
        System.loadLibrary("axiom")
    }

    private external fun call(data: ByteArray): ByteArray

    @JvmStatic
    fun owner(protocol: Int, local: String, lp: Int, remote: String, rp: Int): String {
        return runCatching {
                val uid =
                    app.connectivity.getConnectionOwnerUid(
                        protocol,
                        InetSocketAddress(local, lp),
                        InetSocketAddress(remote, rp),
                    )
                if (uid < 0) ""
                else app.packageManager.getPackagesForUid(uid)?.singleOrNull() ?: "UID $uid"
            }
            .getOrDefault("")
    }

    fun bytes(op: String, vararg args: Pair<String, Any?>) =
        call(json("Op" to op, "Dir" to app.noBackupFilesDir.path, *args).toString().toByteArray())

    fun invoke(op: String, vararg args: Pair<String, Any?>): Json {
        val data = bytes(op, *args)
        if (data.isEmpty()) return Json()
        val reply = Json(String(data))
        if (reply.has("Error")) error(reply.str("Error"))
        return reply
    }
}

data class Setup(
    val backend: String = "vpn",
    val target: String = "",
    val host: String = "",
    val protect: Boolean = true,
) {
    val lab
        get() = backend == "lab"

    val title
        get() = if (lab) "本机实验" else if (host.isNotEmpty()) "VPN + HTTPS 调试" else "本地 VPN"

    val scope
        get() = if (lab) "内置测试客户端" else target.ifBlank { "全部应用（不含自身）" }
}

data class Saved(val session: String, val time: Long, val count: Int, val file: File)

class CapApp : Application() {
    val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    val tasks = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs by lazy { getSharedPreferences("workspace", MODE_PRIVATE) }
    var mode by mutableStateOf("off")
    var setup by mutableStateOf(Setup())
    var started by mutableLongStateOf(0L)
    var pendingAlerts by mutableStateOf(true)
    var breakTab by mutableIntStateOf(0)
    var guardTab by mutableIntStateOf(0)
    var messageRule by mutableStateOf<String?>(null)
    var replayDraft by mutableStateOf<Pair<String, Json>?>(null)
    var filter by mutableStateOf(RecordFilter())
    var category by mutableIntStateOf(0)
    var openQueue by mutableIntStateOf(0)
    var verifying by mutableStateOf<Json?>(null)
    var busy by mutableStateOf(false)
    var rules by mutableStateOf<List<Json>>(emptyList())
    var rows by mutableStateOf<List<Json>>(emptyList())
    var session by mutableStateOf("")
    var dropped by mutableIntStateOf(0)
    var tab by mutableIntStateOf(0)
    var message by mutableStateOf("")
    var receipt by mutableStateOf("")
    var selected by mutableStateOf("")
    var filterSession by mutableStateOf("")
    var saved by mutableStateOf<List<Saved>>(emptyList())
    private var rev = 0L
    val running
        get() = mode != "off"

    val debug
        get() = mode == "debug"

    val pending
        get() = rows.filter { it.ticket() }

    // The active network alone misses VPNs restricted to other applications.
    @Suppress("DEPRECATION")
    val hasVpn
        get() =
            connectivity.allNetworks.any {
                connectivity
                    .getNetworkCapabilities(it)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }

    override fun onCreate() {
        super.onCreate()
        Bridge.app = this
        rules = JSONArray(prefs.getString("rules", "[]")).objects()
        pendingAlerts = prefs.getBoolean("pendingAlerts", true)
        setup =
            Setup(
                prefs.getString("backend", "vpn")!!,
                prefs.getString("target", "")!!,
                prefs.getString("host", "")!!,
                prefs.getBoolean("protect", true),
            )
        reloadFiles()
    }

    fun configure(next: Setup) {
        setup = next
        prefs.edit {
            putString("backend", next.backend)
            putString("target", next.target)
            putString("host", next.host)
            putBoolean("protect", next.protect)
        }
    }

    fun setAlerts(on: Boolean) {
        pendingAlerts = on
        prefs.edit { putBoolean("pendingAlerts", on) }
    }

    fun config(next: String) =
        json(
            "Mode" to next,
            "Backend" to setup.backend,
            "Target" to setup.target,
            "TLSHost" to setup.host,
            "Rules" to
                JSONArray(
                    if (next == "debug" && !setup.protect) rules.filter { it.isBreakpoint() }
                    else rules
                ),
        )

    fun update(rule: Json, delete: Boolean = false) {
        val list = rules.toMutableList()
        val index = list.indexOfFirst { it.str("ID") == rule.str("ID") }
        if (index < 0) list.add(rule.put("ID", UUID.randomUUID().toString()))
        else if (delete) list.removeAt(index) else list[index] = rule
        if (
            !delete &&
                index >= 0 &&
                rule.optBoolean("Enabled") != rules[index].optBoolean("Enabled")
        )
            rule.put("ChangedAt", System.currentTimeMillis())
        rules = list
        prefs.edit { putString("rules", JSONArray(rules).toString()) }
        Bridge.invoke("rules", "Config" to config(mode))
    }

    fun applicability(r: Json): String =
        when {
            !r.optBoolean("Enabled") -> "已停用"
            !running -> "等待启动"
            debug && !setup.protect && !r.isBreakpoint() -> "抓包期间未开启防护"
            setup.lab && r.str("App") !in listOf("", LAB) -> "不在实验范围"
            !setup.lab &&
                (r.str("App") == LAB ||
                    setup.target.isNotEmpty() && r.str("App") !in listOf("", setup.target)) ->
                "不在采集范围"
            r.deep() && !debug -> "防护不可见 HTTP 字段"
            r.deep() &&
                !setup.lab &&
                (setup.host.isBlank() || r.str("Host") !in listOf("", setup.host)) -> "仅明文 HTTP/1.1"
            r.deep() -> "仅可解析的 HTTP/1.1"
            r.str("Host").isNotEmpty() -> "仅已知域名"
            else -> "生效中"
        }

    fun start(next: String) {
        started = System.currentTimeMillis()
        category = 0
        filter = RecordFilter()
        filterSession = ""
        receipt = ""
        if (setup.lab) {
            runCatching {
                    Bridge.invoke("switch", "Config" to config(next))
                    mode = next
                }
                .onFailure { message = it.message.orEmpty() }
        } else {
            busy = true
            runCatching {
                    startForegroundService(Intent(this, CaptureService::class.java).setAction(next))
                }
                .onFailure {
                    busy = false
                    message = it.message.orEmpty()
                }
        }
    }

    fun stop() {
        if (!setup.lab && running) stopService(Intent(this, CaptureService::class.java))
        shutdown()
    }

    fun shutdown() {
        Bridge.invoke("switch", "Config" to config("off"))
        mode = "off"
        busy = false
    }

    suspend fun refresh() {
        val snapshot = withContext(Dispatchers.Default) { Bridge.invoke("snapshot", "Rev" to rev) }
        if (snapshot.has("Rev") && snapshot.getLong("Rev") > rev) {
            rows = snapshot.getJSONArray("Rows").objects().sortedByDescending { it.optLong("At") }
            rev = snapshot.getLong("Rev")
            session = snapshot.str("Session")
            dropped = snapshot.optInt("Dropped")
        }
    }

    fun work(job: suspend () -> Unit) {
        tasks.launch {
            try {
                job()
            } catch (ex: Exception) {
                message = ex.message ?: "操作失败"
            }
        }
    }

    fun sample(path: String) {
        receipt = "测试客户端等待中…"
        work {
            receipt =
                withContext(Dispatchers.IO) {
                    runCatching { Bridge.invoke("sample", "Path" to path).str("Result") }
                        .getOrElse { "客户端已断开" }
                }
            refresh()
        }
    }

    suspend fun replay(origin: Json, edit: Json) {
        val reply =
            withContext(Dispatchers.Default) {
                Bridge.invoke("replay", "Original" to origin, "Edit" to edit)
            }
        refresh()
        selected = reply.str("ID")
    }

    private fun reloadFiles() {
        saved =
            filesDir
                .listFiles()
                .orEmpty()
                .mapNotNull {
                    if (it.extension != "json") return@mapNotNull null
                    val p = it.nameWithoutExtension.split("_")
                    if (p.size != 3) null else Saved(p[0], p[1].toLong(), p[2].toInt(), it)
                }
                .sortedByDescending { it.time }
    }

    suspend fun archive(id: String): ByteArray =
        withContext(Dispatchers.IO) {
            val data = Bridge.bytes("archive", "Session" to id)
            if (data.size < 512) {
                val obj = Json(String(data))
                if (obj.has("Error")) error(obj.str("Error"))
                check(obj.getJSONArray("Rows").length() > 0) { "没有可保存的记录" }
            }
            data
        }

    suspend fun save(id: String) {
        val group = rows.filter { it.str("Session") == id }
        check(group.isNotEmpty()) { "没有可保存的记录" }
        val previous = saved.firstOrNull { it.session == id }
        check(previous == null || group.size >= previous.count) { "内存中仅有部分记录，请先打开存档再更新" }
        val data = archive(id)
        val file = File(filesDir, "${id}_${group.last().optLong("At")}_${group.size}.json")
        withContext(Dispatchers.IO) {
            val atomic = AtomicFile(file)
            val stream = atomic.startWrite()
            try {
                stream.write(data)
                atomic.finishWrite(stream)
            } catch (e: Exception) {
                atomic.failWrite(stream)
                throw e
            }
            saved.firstOrNull { it.session == id && it.file != file }?.file?.delete()
        }
        reloadFiles()
        message = "已保存到应用私有目录"
    }

    fun open(id: String) = work {
        saved
            .firstOrNull { it.session == id }
            ?.let {
                withContext(Dispatchers.IO) { Bridge.invoke("open", "Path" to it.file.path) }
                refresh()
            }
        filterSession = id
        category = 0
        filter = RecordFilter()
    }

    fun remove(id: String) = work {
        Bridge.invoke("delete", "Session" to id)
        if (rows.any { it.str("Session") == id && it.str("ID") == replayDraft?.first })
            replayDraft = null
        saved.firstOrNull { it.session == id }?.let { check(it.file.delete()) { "文件删除失败" } }
        reloadFiles()
        if (filterSession == id) filterSession = ""
        refresh()
    }
}
