package dev.axiomcap

import android.content.SharedPreferences
import androidx.compose.runtime.*
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray

internal fun CaptureApps.selection() = json("mode" to mode.name.lowercase(), "packages" to JSONArray(packages.sorted()))
internal fun RecordingOptions.limits() = json("budgetMiB" to budgetMiB, "bodyKiB" to bodyKiB)
internal fun List<AppGroup>.groupsJson() = JSONArray(map { json("name" to it.name, "packages" to JSONArray(it.packages)) })

internal fun Json.selection() = CaptureApps(AppMode.valueOf(getString("mode").uppercase()), getJSONArray("packages").strings())
internal fun Json.limits() = RecordingOptions(getInt("budgetMiB"), getInt("bodyKiB"))
internal fun JSONArray.groups() = objects().map { AppGroup(it.getString("name"), it.getJSONArray("packages").strings()) }

internal data class SavedWorkspace(val apps: CaptureApps, val groups: List<AppGroup>, val limits: RecordingOptions, val revision: String) {
    constructor(config: Json, revision: String) : this(config.getJSONObject("target").selection(),
        config.getJSONArray("groups").groups(), config.getJSONObject("recording").limits(), revision)
}

// Preserve absent vs damaged values. Only these keys leave SharedPreferences,
// and only through the local JNI adapter. The old on-disk format stays readable.
internal fun SharedPreferences.readWorkspace(load: Boolean = false, extra: Json = json(), revisions: Json = json()): Json {
    val values = all
    fun string(key: String) = if (key !in values) null else values[key] as? String ?: "!"
    return Bridge.invoke(if (load) "workspaceLoad" else "workspaceDecode", "Read" to json(
        "Values" to extra, "Revisions" to revisions,
        "Target" to string("target"), "CaptureApps" to string("captureApps"), "AppGroups" to string("appGroups"),
        "GuardTarget" to string("guardTarget"), "Revision" to string("workspaceRevision"),
        "BudgetMiB" to (values["captureBudgetMiB"] as? Int), "BodyKiB" to (values["captureBodyKiB"] as? Int)))
}

internal class WorkspaceSettings(private val app: CapApp) {
    private val prefs by lazy { app.getSharedPreferences("workspace", 0) }
    var saved by mutableStateOf(SavedWorkspace(CaptureApps.All, emptyList(), RecordingOptions(), ""))
        private set
    var saving by mutableStateOf(false)
        private set

    private val documents = mutableStateMapOf<String, Json>()
    var catalogs by mutableStateOf<List<Json>>(emptyList())
        private set
    private fun storage(domain: String) = when (domain) {
        "analysis" -> app.getSharedPreferences("analysis", 0)
        "extensions" -> app.getSharedPreferences("javascript", 0)
        "sources" -> app.getSharedPreferences("pluginCatalogs", 0)
        else -> prefs
    }
    private val keys = mapOf(
        "backend" to listOf("backend"), "https" to listOf("httpsPolicy"), "rules" to listOf("rules"),
        "analysis" to listOf("scope", "presets"), "extensions" to listOf("scripts", "rewriteOrder"),
        "sources" to listOf("sources"),
    )

    fun revision(domain: String) = if (domain.isEmpty()) saved.revision else documents.getValue(domain).getString("savedRevision")
    fun config(domain: String) = documents.getValue(domain).getJSONObject("config")

    fun readStored(load: Boolean = false): Json {
        val extra = json()
        val versions = json()
        keys.forEach { (domain, names) ->
            val values = storage(domain).all
            for (key in names) if (key in values) extra.put(key, values[key] as? String ?: "!")
            versions.put(domain, values[domain + "Revision"] as? String)
        }
        return prefs.readWorkspace(load, extra, versions)
    }

    fun load(): String {
        val data = readStored(load = true)
        val domains = data.getJSONObject("Domains")
        for (domain in keys.keys) {
            documents[domain] = domains.getJSONObject(domain)
            val file = storage(domain)
            val key = domain + "Revision"
            if (file.all[key] != revision(domain)) file.edit { putString(key, revision(domain)) }
        }
        catalogs = data.getJSONArray("Catalogs").objects()
        saved = SavedWorkspace(data.getJSONObject("Config"), data.getString("Revision"))
        val guard = data.getString("GuardTarget")
        // Freeze the legacy shared target before any capture-only change.
        if (!prefs.contains("guardTarget") || prefs.all["workspaceRevision"] != saved.revision) {
            prefs.edit {
                if (!prefs.contains("guardTarget")) {
                    putString("guardTarget", guard)
                    remove("protect")
                }
                putString("workspaceRevision", saved.revision)
            }
        }
        return guard
    }

    fun save(patch: Json, expected: String = saved.revision, done: (() -> Unit)? = null) {
        saveDomain("", patch, expected, done)
    }

    fun saveDomain(domain: String, patch: Json, expected: String = revision(domain), done: (() -> Unit)? = null): Boolean {
        val plan = runCatching {
            Bridge.invoke("workspacePrepare", "Read" to json("domain" to domain, "expectedRevision" to expected, "patch" to patch))
        }.getOrElse {
            app.message = configIssue(it)
            return false
        }
        return commit(plan, done)
    }

    fun decide(peer: RemotePeer, change: Json, approve: Boolean) {
        if (saving || app.busy) return
        try {
            val plan = Bridge.invoke("workspaceDecide", "ID" to peer.id,
                "Token" to change.getString("confirmationId"), "Confirmed" to approve)
            if (approve) {
                commit(plan, { app.message = "设置已保存" }, remote = true)
                return
            }
        } catch (e: Exception) {
            app.message = configIssue(e)
        }
        app.work { app.remote.refresh() }
    }

    // Build and check every Android projection before committing the file.
    // A failed write must leave both the UI and live engine on the old revision.
    private fun persistDomain(domain: String, revision: String, patch: Json, config: Json): () -> Unit {
        val file = storage(domain)
        val values = mutableMapOf(domain + "Revision" to revision)
        val nextCatalogs = if (domain == "sources") {
            verifiedCatalogs(patch.getJSONArray("sources"), catalogs)
        } else emptyList()
        when (domain) {
            "analysis" -> {
                config.getJSONArray("scope").objects().forEach { ScopeRule.from(it) }
                config.getJSONArray("presets").objects().forEach { FilterPreset.from(it) }
            }
            "extensions" -> config.getJSONArray("scripts").objects().forEach { UserScript.from(it) }
        }
        for (key in keys.getValue(domain)) if (patch.has(key)) {
            values[key] = if (key == "sources") JSONArray(nextCatalogs).toString() else config.get(key).toString()
        }
        check(writeDocument(file, values)) { "保存配置失败，仍使用原设置。" }
        return {
            documents[domain] = json("savedRevision" to revision, "config" to config)
            when (domain) {
                "backend" -> app.backendChanged()
                "sources" -> catalogs = nextCatalogs
            }
        }
    }

    private fun commit(plan: Json, done: (() -> Unit)?, remote: Boolean = false): Boolean {
        val revision = plan.getString("revision")
        val patch = plan.getJSONObject("patch")
        val config = plan.getJSONObject("config")
        val domain = plan.str("domain")
        val previous = saved
        saving = true
        fun persist(): () -> Unit {
            if (domain.isNotEmpty()) return persistDomain(domain, revision, patch, config)
            val next = SavedWorkspace(config, revision)
            if (remote && patch.has("target")) app.targetUids(next.apps)
            check(writeWorkspace(prefs, next, patch)) { "保存配置失败，仍使用原设置。" }
            return {
                saved = next
                if (previous.apps != next.apps) app.captureTargetChanged(remote)
            }
        }
        fun finish(result: Result<() -> Unit>): Boolean {
            Bridge.invoke("workspaceFinish", "ID" to revision, "Confirmed" to result.isSuccess)
            saving = false
            val publish = result.getOrElse {
                app.message = it.message ?: "保存配置失败"
                return false
            }
            publish()
            done?.invoke()
            return true
        }
        if (done == null) return finish(runCatching { persist() })
        app.work {
            finish(withContext(Dispatchers.IO) { runCatching { persist() } })
            if (remote) app.remote.refresh()
        }
        return true
    }

    private fun configIssue(e: Throwable) = when (e.message) {
        "revision_conflict" -> "设置已被修改，请重新打开后核对。"
        "busy" -> "正在保存设置，请稍后重试。"
        "invalid_argument" -> "设置无效，请检查输入内容。"
        else -> "申请已失效，请重新预览。"
    }
}

// SharedPreferences.commit can fail after changing its in-memory map.
// Restore only the affected keys, leaving unrelated preferences untouched.
internal fun writeWorkspace(prefs: SharedPreferences, next: SavedWorkspace, patch: Json): Boolean {
    val old = prefs.all
    val edit = prefs.edit().putString("workspaceRevision", next.revision)
    val keys = mutableListOf("workspaceRevision")
    if (patch.has("target")) {
        keys += listOf("target", "captureApps")
        next.apps.save(edit)
    }
    if (patch.has("groups")) {
        keys += "appGroups"
        edit.putString("appGroups", JSONArray(next.groups.map {
            json("Name" to it.name, "Packages" to JSONArray(it.packages))
        }).toString())
    }
    if (patch.has("recording")) {
        keys += listOf("captureBudgetMiB", "captureBodyKiB")
        edit.putInt("captureBudgetMiB", next.limits.budgetMiB).putInt("captureBodyKiB", next.limits.bodyKiB)
    }
    return commitPreferences(prefs, old, keys, edit)
}

internal fun writeDocument(prefs: SharedPreferences, values: Map<String, String>): Boolean {
    val old = prefs.all
    val edit = prefs.edit()
    values.forEach { (key, value) -> edit.putString(key, value) }
    return commitPreferences(prefs, old, values.keys, edit)
}

private fun commitPreferences(
    prefs: SharedPreferences, old: Map<String, *>, keys: Collection<String>, edit: SharedPreferences.Editor,
): Boolean {
    if (runCatching { edit.commit() }.getOrDefault(false)) return true
    val rollback = prefs.edit()
    for (key in keys) when (val value = old[key]) {
        null -> rollback.remove(key)
        is Int -> rollback.putInt(key, value)
        is String -> rollback.putString(key, value)
        is Boolean -> rollback.putBoolean(key, value)
        is Float -> rollback.putFloat(key, value)
        is Long -> rollback.putLong(key, value)
        is Set<*> -> rollback.putStringSet(key, value.filterIsInstance<String>().toSet())
    }
    check(rollback.commit()) { "配置写入失败，无法确认原设置已恢复。请检查存储空间并重启核对。" }
    return false
}
