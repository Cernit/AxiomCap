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
        val apps = captureSetup.apps
        if (!apps.appliesTo(scope.str("app"))) return "不在抓包应用范围内"
        if (apps.single.isEmpty() && scope.str("app").isEmpty() && scope.str("host").isEmpty())
            return "需指定应用或精确主机"
        return scope.scopeTitle(apps.summary)
    }

    private fun accept(list: Json) {
        items = list.getJSONArray("Items").objects().map(::AppPlugin)
        loaded = true
        app.syncPluginOrder()
        val annotations = actions.filter { it.kind == "annotations" }
        if (annotations.signature() != tagIndex.actions.signature()) {
            tagIndex = PluginTagIndex(app, annotations, tagQueue)
            app.invalidateTagSearches()
        }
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

    private val tagQueue = Semaphore(1)
    var tagIndex by mutableStateOf(PluginTagIndex(app, emptyList(), tagQueue))
        private set

    private fun List<PluginAction>.signature() = map {
        listOf(it.key, it.plugin.pkg.digest, it.plugin.scope.toString(), it.plugin.values.toString())
    }
}

data class TagKey(val pluginId: String, val text: String)
data class PluginTag(val key: TagKey, val color: String, val source: String) {
    fun matches(term: String) = key.text.contains(term, true) || source.contains(term, true)
}
data class RowTags(val labels: List<PluginTag>, val failed: Boolean = false)

// Indexed by immutable summary identity, not just ID: a completed response replaces its
// pending row. The cache is bounded by the engine's retained rows and never serialized.
internal class PluginTagIndex(
    private val app: CapApp,
    val actions: List<PluginAction>,
    private val queue: Semaphore,
) {
    private val cache = mutableStateMapOf<Json, RowTags>()
    val results get() = cache.toMap()
    val enabled get() = actions.isNotEmpty()

    fun retain(rows: List<Json>) {
        if (cache.isNotEmpty()) cache.keys.retainAll(rows.toHashSet())
    }

    suspend fun get(row: Json): RowTags? {
        cache[row]?.let { return it }
        scan(listOf(row))
        return cache[row]
    }

    // Share one queue with visible rows. Publish small batches so a full scan doesn't
    // require a round trip through the Compose dispatcher for every record.
    suspend fun scan(rows: List<Json>) {
        if (!enabled) return
        val pending = rows.filterNot { it in cache }.iterator()
        while (pending.hasNext()) {
            queue.withPermit {
                if (app.plugins.tagIndex !== this) return
                val indexed = results
                val retained = app.rows
                val batch = withContext(Dispatchers.Default) {
                    val collected = mutableMapOf<Json, RowTags>()
                    val deadline = android.os.SystemClock.elapsedRealtime() + 32
                    while (pending.hasNext()) {
                        val row = pending.next()
                        if (row in indexed || row !in retained) continue
                        collected[row] = evaluate(row)
                        if (collected.size >= 12 || android.os.SystemClock.elapsedRealtime() >= deadline) break
                    }
                    collected
                }
                if (app.plugins.tagIndex !== this) return
                cache.putAll(batch.filterKeys { it in app.rows })
            }
        }
    }

    private suspend fun evaluate(row: Json): RowTags {
        var failed = false
        val labels = actions.mapNotNull { action ->
            currentCoroutineContext().ensureActive()
            if (!action.plugin.matches(row)) return@mapNotNull null
            try {
                val t = action.run(row.str("Session"), row.str("ID"))
                val pkg = action.plugin.pkg
                val text = t.str("Text")
                if (text.isEmpty()) null else PluginTag(TagKey(pkg.id, text), t.str("Color"), pkg.name)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
                null
            }
        }
        return RowTags(labels.distinctBy { it.key }, failed)
    }
}
