package dev.axiomcap

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Process
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray

internal fun Context.launcherApps() =
    packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        .asSequence()
        .filter { it.activityInfo.applicationInfo.uid != Process.myUid() }
        .filter { CaptureApps.validPackage(it.activityInfo.packageName) }
        .distinctBy { it.activityInfo.packageName }

// loadLabel can map another APK's resources into this process. Match package
// names first and only scan localized labels on a miss or an explicit request.
internal suspend fun Context.captureMatches(query: String, byLabel: Boolean): Json {
    val context = currentCoroutineContext()
    val apps = launcherApps().filter { it.activityInfo.packageName.length <= 255 }
    val packages = if (byLabel) emptyList() else apps.filter {
        it.activityInfo.packageName.contains(query, ignoreCase = true)
    }.take(21).toList()
    val labels = packages.isEmpty()
    val items = JSONArray()
    var truncated = false
    for (info in if (labels) apps else packages.asSequence()) {
        context.ensureActive()
        val id = info.activityInfo.packageName
        val label = runCatching { info.loadLabel(packageManager).toString().trim().take(128) }
            .getOrDefault(id).ifEmpty { id }
        if (labels && !label.contains(query, ignoreCase = true)) continue
        if (items.length() == 20) {
            truncated = true
            break
        }
        items.put(json("packageName" to id, "label" to label))
    }
    return json("items" to items, "truncated" to truncated, "matchedBy" to if (labels) "label" else "packageName")
}

enum class AppMode(val label: String) {
    INCLUDE("指定应用"),
    EXCLUDE("排除应用"),
    ALL("全部应用"),
}

private fun Json.packageSet(): Set<String> {
    val items = getJSONArray("Packages")
    return buildSet {
        for (i in 0 until items.length()) require(add(items.get(i) as String))
    }
}

// Keep the kind of selection explicit. An empty draft or a damaged preference
// must never become permission to capture every application.
data class CaptureApps(val mode: AppMode, val packages: Set<String>) {
    init {
        require(mode != AppMode.ALL || packages.isEmpty())
        require(packages.all(::validPackage))
    }

    val all get() = mode == AppMode.ALL
    val ready get() = all || packages.isNotEmpty()
    val single get() = if (mode == AppMode.INCLUDE) packages.singleOrNull().orEmpty() else ""
    val extended get() = !all && single.isEmpty()

    val summary get() = when {
        !ready -> "请重新选择应用"
        all -> "全部应用"
        mode == AppMode.EXCLUDE -> "排除 ${packages.size} 个应用"
        single.isNotEmpty() -> single
        else -> "指定 ${packages.size} 个应用"
    }

    // An empty rule condition matches every application within the capture.
    fun appliesTo(id: String) = ready && id != "dev.axiomcap" &&
        (id.isEmpty() || all || (id in packages) == (mode == AppMode.INCLUDE))

    // Preserve the single-package wire format for existing captures and guard.
    internal fun extra() = if (extended) json(
        "Mode" to mode.name.lowercase(), "Packages" to JSONArray(packages.sorted()),
    ) else null

    fun config() = json("Target" to single, "Apps" to extra())

    internal fun save(editor: SharedPreferences.Editor) {
        editor.putString("target", single)
        editor.putString("captureApps", extra()?.toString())
    }

    companion object {
        private val packageName = Regex("android|[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+")
        internal fun validPackage(id: String) = id != "dev.axiomcap" && packageName.matches(id)
        val All = CaptureApps(AppMode.ALL, emptySet())

        fun forTarget(id: String) = if (id.isEmpty()) All else CaptureApps(AppMode.INCLUDE, setOf(id))

        fun from(config: Json): CaptureApps {
            if (!config.has("Apps")) return forTarget(config.str("Target"))
            require(config.str("Target").isEmpty())
            val apps = config.getJSONObject("Apps")
            val mode = when (apps.getString("Mode")) {
                "include" -> AppMode.INCLUDE
                "exclude" -> AppMode.EXCLUDE
                else -> error("无效的应用范围")
            }
            return CaptureApps(mode, apps.packageSet())
        }

        internal fun read(prefs: SharedPreferences) =
            prefs.readWorkspace().getJSONObject("Config").getJSONObject("target").selection()
    }
}

// Groups store package identities only. The picker decides whether to include
// or exclude them, and a running or saved session always owns its own snapshot.
internal data class AppGroup(val name: String, val packages: Set<String>) {
    init {
        require(name.isNotBlank() && name == name.trim() && name.length <= 32)
        require(CaptureApps(AppMode.INCLUDE, packages).ready)
    }

    companion object {
        fun read(prefs: SharedPreferences) =
            prefs.readWorkspace().getJSONObject("Config").getJSONArray("groups").groups()
    }
}
