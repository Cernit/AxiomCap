package dev.axiomcap

import android.util.Base64
import androidx.compose.runtime.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray

internal val pluginKinds = linkedMapOf(
    "inspectors" to "详情分析",
    "annotations" to "流量标签",
    "decoders" to "解码",
    "encoders" to "编码",
    "tools" to "独立工具",
    "analyzers" to "会话分析",
    "exporters" to "会话导出",
    "request" to "请求改写",
    "response" to "响应改写",
    "passive" to "被动检查",
    "responders" to "本地应答",
    "networkProfiles" to "网络模拟",
)

internal val pluginPermissions = mapOf(
    "request.url.read" to "读取完整请求地址，含查询参数",
    "request.headers.read" to "读取请求头，排除保留字段",
    "response.headers.read" to "读取响应头，排除保留字段",
    "request.body.read" to "读取请求正文",
    "response.body.read" to "读取响应正文",
    "request.write" to "自动改写请求",
    "response.write" to "自动改写响应",
    "passive.run" to "抓包时自动检查匹配的 HTTP 记录并报告发现",
    "headers.metadata" to "读取敏感头是否存在和 Cookie 属性，不含原值",
    "response.provide" to "直接返回本地响应，命中后不会发送到上游",
    "network.shape" to "为匹配的 HTTP 请求增加延迟、限制传输速率或在发送前中断",
    "session.read" to "读取当前会话范围内的记录摘要",
    "storage" to "在本机保存插件私有数据",
    "session.storage" to "在本次抓包中跨请求共享数据",
)

internal fun JSONArray?.pluginStrings() = if (this == null) emptyList() else List(length()) { getString(it) }

internal class PluginPackage(data: Json) {
    private val manifest = data.getJSONObject("Manifest")
    val digest = data.str("Digest")
    val icon = data.str("Icon")
    val id = manifest.str("id")
    val name = manifest.str("name")
    val version = manifest.str("version")
    val author = manifest.str("author")
    val description = manifest.str("description")
    val permissions = manifest.optJSONArray("permissions").pluginStrings()
    val settings = manifest.optJSONArray("settings")?.objects().orEmpty()
    val initialScope = manifest.getJSONObject("scope")
    val kinds = pluginKinds.keys.filter { (manifest.getJSONObject("contributes").optJSONArray(it)?.length() ?: 0) > 0 }
    val features = kinds.joinToString(" · ") { pluginKinds.getValue(it) }
    val rewrites = "request" in kinds || "response" in kinds || "responders" in kinds
    val shapesNetwork = "networkProfiles" in kinds
    val usesRecords = kinds.any { it !in listOf("encoders", "decoders", "tools", "networkProfiles") }
    val hasScope = usesRecords || shapesNetwork
    fun entries(kind: String) = manifest.getJSONObject("contributes").optJSONArray(kind)?.objects().orEmpty()
}

internal data class PluginCandidate(val pkg: PluginPackage, val data: ByteArray, val verifiedHost: String = "")

internal class AppPlugin(data: Json) {
    val pkg = PluginPackage(data.getJSONObject("Package"))
    val enabled = data.optBoolean("Enabled")
    val previous = data.str("Previous")
    val scope = data.getJSONObject("Scope")
    val values = data.getJSONObject("Values")
    val network = data.optJSONObject("NetworkProfile")
    val effectiveScope = data.optJSONObject("NetworkScope") ?: scope
    val actions = pkg.kinds.flatMap { k -> pkg.entries(k).map { PluginAction(this, k, it) } }

    fun matches(row: Json): Boolean {
        val host = scope.str("host")
        val path = scope.str("path")
        val app = scope.str("app")
        val method = scope.str("method")
        return (app.isEmpty() || app == row.str("App")) &&
            (host.isEmpty() || host.removeSuffix(".").equals(row.str("Host").removeSuffix("."), true)) &&
            (path.isEmpty() || path == row.str("Path").substringBefore('?')) &&
            (method.isEmpty() || method.equals(row.str("Method"), true))
    }
}

internal fun Json.scopeTitle(defaultApp: String = "全部应用") = listOf(
    str("app").ifBlank { defaultApp },
    str("method").ifBlank { "所有方法" },
    str("host").ifBlank { "所有主机" } + str("path"),
).joinToString(" · ")

internal fun ByteArray.pluginData() = Base64.encodeToString(this, Base64.NO_WRAP)
internal fun Json.pluginData() = Base64.decode(str("Data"), Base64.DEFAULT)

internal fun InputStream.boundedBytes(limit: Int = 256 * 1024): ByteArray {
    val output = ByteArrayOutputStream()
    val chunk = ByteArray(8192)
    while (true) {
        val n = read(chunk)
        if (n < 0) return output.toByteArray()
        require(output.size() + n <= limit) { "文件超过 ${limit / 1024} KiB" }
        output.write(chunk, 0, n)
    }
}

internal fun inspectPlugin(data: ByteArray): PluginCandidate {
    val meta = Bridge.invoke("plugin", "Action" to "inspect", "Data" to data.pluginData())
    return PluginCandidate(PluginPackage(meta), data)
}

internal fun PluginPackage.call(action: String, vararg args: Pair<String, Any?>) =
    Bridge.invoke("plugin", "Action" to action, "ID" to id, "Plugin" to json("Digest" to digest), *args)

internal class PluginAction(val plugin: AppPlugin, val kind: String, val item: Json) {
    val title = item.str("title")
    val fields = item.optJSONArray("fields")?.objects().orEmpty()
    val key = plugin.pkg.id + "/" + kind + "/" + item.str("id")
    val needsSession = kind == "analyzers" || kind == "exporters"

    fun run(session: String = "", row: String = "", data: ByteArray? = null, values: Json? = null) =
        Bridge.invoke(
            "plugin", "Action" to "run", "ID" to plugin.pkg.id, "Session" to session, "Token" to row,
            "Data" to data?.pluginData(),
            "Plugin" to json(
                "Digest" to plugin.pkg.digest, "Kind" to kind, "Key" to item.str("id"), "Values" to values,
            ),
        )
}

internal class PluginManager(private val app: CapApp) {
    var items by mutableStateOf<List<AppPlugin>>(emptyList())
        private set
    var busy by mutableStateOf(false)
        private set
    var loaded = false
        private set
    val enabled get() = items.filter { it.enabled }
    val network get() = items.firstOrNull { it.network != null }
    val actions get() = enabled.flatMap { it.actions }
    val tools get() = actions.filter { it.kind == "tools" || it.needsSession }
    val captureSetup get() = if (app.debug) app.captureSetup else app.setup

    fun scopeLabel(pkg: PluginPackage, scope: Json): String {
        if (!pkg.shapesNetwork) return scope.scopeTitle()
        val target = captureSetup.target
        if (target.isEmpty() && scope.str("app").isEmpty() && scope.str("host").isEmpty())
            return "需指定应用或精确主机"
        return scope.scopeTitle(target.ifBlank { "全部应用" })
    }

    private fun accept(list: Json) {
        items = list.getJSONArray("Items").objects().map(::AppPlugin)
        loaded = true
        app.syncPluginOrder()
        tags.evictAll()
    }

    private var opening: Job? = null

    fun initialize() {
        busy = true
        opening = app.tasks.launch {
            try {
                val list = withContext(Dispatchers.IO) {
                    Bridge.invoke("plugin", "Action" to "open", "Path" to File(app.filesDir, "plugins").path)
                }
                accept(list)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { app.message = e.message ?: "插件加载失败" }
            finally { busy = false }
        }
    }

    suspend fun awaitReady() { opening?.join() }

    fun refresh() = accept(Bridge.invoke("plugin", "Action" to "list"))

    // Capture changes can invalidate an in-flight command's snapshot.
    private var generation = 0

    fun sessionChanged() {
        generation++
        if (network != null) refresh()
    }

    fun clearNetwork() {
        generation++
        if (items.any { it.pkg.shapesNetwork })
            accept(Bridge.invoke("plugin", "Action" to "clearNetwork"))
    }

    fun change(
        pkg: PluginPackage,
        action: String,
        data: ByteArray? = null,
        scope: Json? = null,
        values: Json? = null,
        token: String? = null,
        done: () -> Unit = {},
    ) {
        if (busy) return
        busy = true
        val before = generation
        app.work {
            try {
                val list = withContext(Dispatchers.IO) {
                    Bridge.invoke(
                        "plugin", "Action" to action, "ID" to pkg.id, "Data" to data?.pluginData(), "Token" to token,
                        "Plugin" to json("Digest" to pkg.digest, "Scope" to scope, "Values" to values),
                    )
                }
                if (generation == before) accept(list) else refresh()
                done()
            } finally {
                busy = false
            }
        }
    }

    // Only visible rows request tags. Limit background work even when a
    // fling composes many rows. Never save tags into the user's annotations.
    private val queue = Semaphore(1)
    private val tags = android.util.LruCache<Json, List<PluginTag>>(256)
    fun retainTags(rows: List<Json>) {
        if (tags.size() == 0) return
        val kept = rows.toHashSet()
        tags.snapshot().keys.filterNot { it in kept }.forEach { tags.remove(it) }
    }

    suspend fun tags(row: Json, extensions: List<PluginAction>): List<PluginTag> {
        val generation = items
        tags.get(row)?.let { return it }
        val result = queue.withPermit {
            withContext(Dispatchers.Default) {
                extensions.mapNotNull { action ->
                    ensureActive()
                    try {
                        val t = action.run(row.str("Session"), row.str("ID"))
                        if (t.str("Text").isEmpty()) null else PluginTag(t.str("Text"), t.str("Color"), action.plugin.pkg.name)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null // Failures appear in the plugin's own bounded run history.
                    }
                }
            }
        }
        if (generation === items && row in app.rows) tags.put(row, result)
        return result
    }
}

internal data class PluginTag(val text: String, val color: String, val source: String)
