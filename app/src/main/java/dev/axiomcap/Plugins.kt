package dev.axiomcap

import android.util.Base64
import androidx.compose.runtime.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.*
import org.json.JSONArray

internal val pluginKinds get() = linkedMapOf(
    "inspectors" to uiText(R.string.record_analysis),
    "annotations" to uiText(R.string.traffic_tags),
    "decoders" to uiText(R.string.decode),
    "encoders" to uiText(R.string.encode),
    "tools" to uiText(R.string.standalone_tools),
    "analyzers" to uiText(R.string.sessions_analyze_session),
    "exporters" to uiText(R.string.export_session),
    "request" to uiText(R.string.request_rewrite),
    "response" to uiText(R.string.response_rewrite),
    "passive" to uiText(R.string.passive_checks),
    "responders" to uiText(R.string.local_response),
    "networkProfiles" to uiText(R.string.plugins_network_simulation),
)

internal val pluginPermissions get() = mapOf(
    "request.url.read" to uiText(R.string.read_full_request_urls_including_query),
    "request.headers.read" to uiText(R.string.read_request_headers_except_reserved_fields),
    "response.headers.read" to uiText(R.string.read_response_headers_except_reserved_fields),
    "request.body.read" to uiText(R.string.read_request_bodies),
    "response.body.read" to uiText(R.string.read_response_bodies),
    "request.write" to uiText(R.string.automatically_rewrite_requests),
    "response.write" to uiText(R.string.automatically_rewrite_responses),
    "passive.run" to uiText(R.string.automatically_check_matching_http_records_during),
    "headers.metadata" to uiText(R.string.read_sensitive_header_presence_and_cookie),
    "response.provide" to uiText(R.string.return_a_local_response_instead_of),
    "network.shape" to uiText(R.string.delay_rate_limit_or_interrupt_matching),
    "session.read" to uiText(R.string.read_record_summaries_in_this_session),
    "storage" to uiText(R.string.store_private_plugin_data_locally),
    "session.storage" to uiText(R.string.share_data_across_requests_during_this),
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
    val displayName get() = displayText(name)
    val description get() = displayText(manifest.str("description"))
    val permissions = manifest.optJSONArray("permissions").pluginStrings()
    val settings = manifest.optJSONArray("settings")?.objects().orEmpty()
    val initialScope = manifest.getJSONObject("scope")
    val kinds = pluginKinds.keys.filter { (manifest.getJSONObject("contributes").optJSONArray(it)?.length() ?: 0) > 0 }
    val features get() = pluginKinds.let { labels -> kinds.joinToString(" · ") { labels.getValue(it) } }
    val rewrites = "request" in kinds || "response" in kinds || "responders" in kinds
    val shapesNetwork = "networkProfiles" in kinds
    val usesRecords = kinds.any { it !in listOf("encoders", "decoders", "tools", "networkProfiles") }
    val hasScope = usesRecords || shapesNetwork
    fun entries(kind: String) = manifest.getJSONObject("contributes").optJSONArray(kind)?.objects().orEmpty()
}

internal data class PluginCandidate(val pkg: PluginPackage, val data: ByteArray)

internal class AppPlugin(data: Json) {
    val pkg = PluginPackage(data.getJSONObject("Package"))
    val activation = data.str("Activation")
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

internal fun Json.scopeTitle(defaultApp: String = uiText(R.string.all_apps)) = listOf(
    str("app").ifBlank { defaultApp },
    str("method").ifBlank { uiText(R.string.all_methods) },
    str("host").ifBlank { uiText(R.string.all_hosts) } + str("path"),
).joinToString(" · ")

internal fun ByteArray.pluginData() = Base64.encodeToString(this, Base64.NO_WRAP)
internal fun Json.pluginData() = Base64.decode(str("Data"), Base64.DEFAULT)

internal fun InputStream.boundedBytes(limit: Int = 256 * 1024): ByteArray {
    val output = ByteArrayOutputStream()
    val chunk = ByteArray(8192)
    while (true) {
        val n = read(chunk)
        if (n < 0) return output.toByteArray()
        require(output.size() + n <= limit) { uiText(R.string.file_exceeds_kib, limit / 1024) }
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
    val title get() = plugin.pkg.displayText(item.str("title"))
    val fields = item.optJSONArray("fields")?.objects().orEmpty()
    val key = plugin.pkg.id + "/" + plugin.activation + "/" + kind + "/" + item.str("id")
    val needsSession = kind == "analyzers" || kind == "exporters"

    fun run(session: String = "", row: String = "", data: ByteArray? = null, values: Json? = null) =
        Bridge.forRecord(if (needsSession) session else row,
            "plugin", "Action" to "run", "ID" to plugin.pkg.id, "Session" to session, "Token" to row,
            "Data" to data?.pluginData(),
            "Plugin" to json(
                "Activation" to plugin.activation,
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
        if (!apps.appliesTo(scope.str("app"))) return uiText(R.string.outside_capture_scope)
        if (apps.single.isEmpty() && scope.str("app").isEmpty() && scope.str("host").isEmpty())
            return uiText(R.string.an_app_or_exact_host_is)
        return scope.scopeTitle(apps.summary)
    }

    private fun accept(list: Json) {
        items = list.getJSONArray("Items").objects().map(::AppPlugin)
        loaded = true
        app.syncPluginOrder()
        if (app.debug) app.book.recordRules()
        val version = list.getLong("TagVersion")
        if (version != personalTags.version) {
            personalTags.cancel()
            app.practice?.tags?.cancel()
            personalTags = PluginTagIndex(app, actions.filter { it.kind == "annotations" }, version)
            app.personalLists.invalidateTagSearches()
            app.practice?.lists?.invalidateTagSearches()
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
            catch (e: Exception) { app.message = e.message ?: uiText(R.string.plugin_load_failed) }
            finally { busy = false }
        }
    }

    suspend fun awaitReady() { opening?.join() }

    fun refresh() = accept(Bridge.invoke("plugin", "Action" to "list"))

    suspend fun remoteChange(commit: suspend () -> Json): Json {
        busy = true
        return try {
            commit().also { if (it.str("state") == "succeeded") refresh() }
        } finally {
            busy = false
        }
    }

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
        if (busy || app.workspace.saving) return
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

    var personalTags by mutableStateOf(PluginTagIndex(app, emptyList(), 0))
        private set
    val tagIndex get() = app.practice?.tags ?: personalTags
}

data class TagKey(val pluginId: String, val text: String)
data class PluginTag(val key: TagKey, val color: String, val source: String) {
    fun matches(term: String) = key.text.contains(term, true) || source.contains(term, true)
}
data class RowTags(val labels: List<PluginTag>, val failed: Boolean = false)
