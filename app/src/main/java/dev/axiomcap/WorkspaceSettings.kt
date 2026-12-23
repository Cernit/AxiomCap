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
internal fun SharedPreferences.readWorkspace(load: Boolean = false): Json {
    val values = all
    fun string(key: String) = if (key !in values) null else values[key] as? String ?: "!"
    return Bridge.invoke(if (load) "workspaceLoad" else "workspaceDecode", "Read" to json(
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

    fun load(): String {
        val data = prefs.readWorkspace(load = true)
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
        val plan = runCatching {
            Bridge.invoke("workspacePrepare", "Read" to json("expectedRevision" to expected, "patch" to patch))
        }.getOrElse {
            app.message = configIssue(it)
            return
        }
        commit(plan, done)
    }

    fun decide(peer: RemotePeer, change: Json, approve: Boolean) {
        if (saving || app.busy) return
        try {
            val plan = Bridge.invoke("workspaceDecide", "ID" to peer.id,
                "Token" to change.getString("confirmationId"), "Confirmed" to approve)
            if (approve) {
                commit(plan, { app.message = "已保存，下次抓包生效" }, remote = true)
                return
            }
        } catch (e: Exception) {
            app.message = configIssue(e)
        }
        app.work { app.remote.refresh() }
    }

    // UI saves finish asynchronously. Synchronous callers that configure and
    // immediately launch a capture must see either the entire update or none.
    private fun commit(plan: Json, done: (() -> Unit)?, remote: Boolean = false) {
        val revision = plan.getString("revision")
        val patch = plan.getJSONObject("patch")
        val previous = saved
        saving = true
        fun persist(): SavedWorkspace {
            val next = SavedWorkspace(plan.getJSONObject("config"), revision)
            if (remote && patch.has("target")) app.targetUids(next.apps)
            check(writeWorkspace(prefs, next, patch)) { "保存配置失败，仍使用原设置。" }
            return next
        }
        fun finish(result: Result<SavedWorkspace>) {
            Bridge.invoke("workspaceFinish", "ID" to revision, "Confirmed" to result.isSuccess)
            saving = false
            val next = result.getOrElse {
                app.message = it.message ?: "保存配置失败"
                return
            }
            saved = next
            if (previous.apps != next.apps) app.captureTargetChanged(remote)
            done?.invoke()
        }
        if (done == null) finish(runCatching { persist() })
        else app.work {
            finish(withContext(Dispatchers.IO) { runCatching { persist() } })
            if (remote) app.remote.refresh()
        }
    }

    private fun configIssue(e: Throwable) = when (e.message) {
        "revision_conflict" -> "设置已被修改，请重新打开后核对。"
        "busy" -> "正在保存设置，请稍后重试。"
        "invalid_argument" -> "请检查目标、分组和记录配额。"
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
