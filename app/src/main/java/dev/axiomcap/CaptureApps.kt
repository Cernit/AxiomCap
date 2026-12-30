package dev.axiomcap

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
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

internal data class CaptureMatch(val id: String, val label: String, val installed: Boolean?, val launchable: Boolean)

// Try a visible exact package even without a launcher. Keep saved IDs ahead
// of other substring matches, including when Android hides the package.
internal fun searchCaptureApps(
    query: String,
    byLabel: Boolean,
    configured: Set<String>,
    launchers: Set<String>,
    resolve: (String) -> CaptureMatch?,
): Pair<String, List<CaptureMatch>> {
    val known = (configured + launchers).filter { it.length <= 255 }
    if (!byLabel) {
        val exact = listOf(query).filter(CaptureApps::validPackage) + known.filter { it.equals(query, ignoreCase = true) }
        val packages = (exact.asSequence() + known.asSequence().filter { it.contains(query, ignoreCase = true) })
            .distinct().mapNotNull(resolve).take(21).toList()
        if (packages.isNotEmpty()) return "packageName" to packages
    }
    // Loading localized labels can map resources from another APK.
    val labels = known.asSequence().mapNotNull(resolve)
        .filter { it.label.contains(query, ignoreCase = true) }.take(21).toList()
    return "label" to labels
}

internal suspend fun Context.captureMatches(query: String, byLabel: Boolean, configured: Set<String>): Json {
    val context = currentCoroutineContext()
    val launchers = launcherApps().associateBy { it.activityInfo.packageName }
    val (matchedBy, matches) = searchCaptureApps(query, byLabel, configured, launchers.keys) { id ->
        context.ensureActive()
        val launcher = launchers[id]
        val info = launcher?.activityInfo?.applicationInfo ?: runCatching {
            packageManager.getApplicationInfo(id, PackageManager.MATCH_UNINSTALLED_PACKAGES)
        }.getOrNull()
        if (info == null) {
            // NameNotFound also covers packages invisible to this user/profile.
            if (id in configured) CaptureMatch(id, id, null, false) else null
        } else if (info.uid == Process.myUid()) {
            null
        } else {
            val label = runCatching {
                (launcher?.loadLabel(packageManager) ?: info.loadLabel(packageManager)).toString().trim().take(128)
            }.getOrDefault(id).ifEmpty { id }
            CaptureMatch(id, label, launcher != null || (info.flags and ApplicationInfo.FLAG_INSTALLED) != 0, launcher != null)
        }
    }
    val items = JSONArray()
    for (item in matches.take(20)) {
        items.put(json("packageName" to item.id, "label" to item.label,
            "installed" to item.installed, "launchable" to item.launchable))
    }
    return json("items" to items, "truncated" to (matches.size > 20), "matchedBy" to matchedBy)
}

enum class AppMode(private val labelRes: Int) {
    INCLUDE(R.string.include_apps),
    EXCLUDE(R.string.exclude_apps),
    ALL(R.string.all_apps);

    val label get() = uiText(labelRes)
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
        !ready -> uiText(R.string.select_apps_again)
        all -> uiText(R.string.all_apps)
        mode == AppMode.EXCLUDE -> uiText(R.string.excluded_apps, packages.size)
        single.isNotEmpty() -> single
        else -> uiText(R.string.selected_apps, packages.size)
    }

    // An empty rule condition matches every application within the capture.
    fun appliesTo(id: String) = ready && id != "dev.axiomcap" &&
        (id.isEmpty() || all || (id in packages) == (mode == AppMode.INCLUDE))

    // Preserve the single-package wire format for existing captures.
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
                else -> error(uiText(R.string.invalid_app_selection))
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
