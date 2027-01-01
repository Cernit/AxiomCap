package dev.axiomcap

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray

internal fun interface ZygiskPayloadProvider {
    fun payloads(): Map<String, ByteArray>
}

internal class BundledZygiskPayloadProvider(private val context: Context) : ZygiskPayloadProvider {
    override fun payloads(): Map<String, ByteArray> {
        val entries = context.assets.list("zygisk-unpin").orEmpty()
            .filter { it in SUPPORTED_ZYGISK_FILES }
            .sorted()
        check(entries.isNotEmpty()) { uiText(R.string.zygisk_module_components_missing) }
        return linkedMapOf<String, ByteArray>().apply {
            for (name in entries) {
                put("zygisk/$name", context.assets.open("zygisk-unpin/$name").use { it.readBytes() })
            }
        }
    }

    companion object {
        private val SUPPORTED_ZYGISK_FILES = setOf("arm64-v8a.so", "x86_64.so", "armeabi-v7a.so")
    }
}

internal enum class UnpinPolicyMode(val wire: String, private val labelRes: Int) {
    CA_BOUND("ca_bound", R.string.local_capture_ca_only_recommended),
    PERMISSIVE("permissive", R.string.permissive_mode_during_capture_only);

    val label get() = uiText(labelRes)

    companion object {
        fun fromWire(value: String?) = entries.firstOrNull { it.wire == value } ?: CA_BOUND
    }
}

internal enum class UnpinJavaProviderMode(val wire: String) {
    AUTO("auto"),
    MINIMAL("minimal"),
    FULL("full");

    companion object {
        fun fromWire(value: String?) = entries.firstOrNull { it.wire == value } ?: AUTO
    }
}

internal enum class UnpinBundleTransport(val wire: String) {
    EXT("ext"),
    SHM("shm");

    companion object {
        fun fromWire(value: String?) = entries.firstOrNull { it.wire == value } ?: EXT
    }
}

internal enum class UnpinScopeState {
    ACTIVE,
    EMPTY,
    ALL_BLOCKED,
    EXCLUDE_BLOCKED,
    TOO_MANY,
}

internal enum class UnpinModuleState {
    NO_ROOT,
    PROBE_FAILED,
    NOT_INSTALLED,
    ZYGISK_MISSING,
    OUTDATED,
    READY,
}

internal data class BreakerRecord(
    val pkg: String,
    val pendingLaunches: Int,
    val lastAttemptSec: Long,
    val tripped: Boolean,
    val reason: String,
) {
    val reasonLabel: String
        get() = when (reason) {
            "init_crash" -> uiText(R.string.repeated_exits_during_initialization)
            "flutter_scan", "static_tls_scan" -> uiText(R.string.static_tls_scan_error)
            "java_init", "art_hook" -> uiText(R.string.app_layer_initialization_error)
            "ca_load" -> uiText(R.string.certificate_load_error)
            else -> reason.ifBlank { uiText(R.string.initialization_error) }
        }
}

internal data class ProcUnpinStatus(
    val pkg: String,
    val pid: Int,
    val generation: Long,
    val nativeStatus: Int,
    val javaStatus: Int,
    val flutterStatus: Int,
    val errorCode: Int,
    val nativeHits: Long,
    val flutterHits: Long,
    val javaHits: Long,
    val caMismatch: Long,
    val flutterMiss: Long,
    val lastSeenSec: Long,
)

internal enum class StaleReason {
    UNHOOKED,
    CONFIG_CHANGED,
}

internal data class UnpinStatus(
    val state: UnpinModuleState = UnpinModuleState.NO_ROOT,
    val installedVersion: String = "",
    val installedVersionCode: Int = 0,
    val moduleDisabled: Boolean = false,
    val unpinInstalled: Boolean = false,
    val zygiskAlive: Boolean = false,
    val zygiskHint: Boolean = false,
    val bootId: String = "",
    val statusBootId: String = "",
    val configGeneration: Long = 0,
    val configEnabled: Boolean? = null,
    val configScope: AppMode? = null,
    val configPackages: Set<String> = emptySet(),
    val configCaSha256: String = "",
    val totalNativeBypass: Long = 0,
    val totalFlutterBypass: Long = 0,
    val totalJavaBypass: Long = 0,
    val totalCaMismatch: Long = 0,
    val totalFlutterMiss: Long = 0,
    val totalReplayDelegateOk: Long = 0,
    val totalReplayDelegateRejected: Long = 0,
    val totalBundleLookupMiss: Long = 0,
    val totalJavaProviderFallback: Long = 0,
    val procs: List<ProcUnpinStatus> = emptyList(),
    val breakers: List<BreakerRecord> = emptyList(),
    val runningPids: Map<String, List<Int>> = emptyMap(),
    val error: String = "",
) {
    val trippedBreakers: List<BreakerRecord>
        get() = breakers.filter { it.tripped }

    val totalBypassHits: Long
        get() = totalNativeBypass + totalFlutterBypass + totalJavaBypass

    val degradedJavaPackages: List<String>
        get() = procs.filter { it.javaStatus == 3 }.map { it.pkg }.distinct().sorted()

    val javaDegraded: Boolean
        get() = degradedJavaPackages.isNotEmpty()

    val ipcDegradedPackages: List<String>
        get() = procs
            .filter {
                it.errorCode == ERROR_IPC_DISCONNECTED &&
                    it.pid in runningPids[it.pkg].orEmpty()
            }
            .map { it.pkg }
            .distinct()
            .sorted()

    val ipcDegraded: Boolean
        get() = ipcDegradedPackages.isNotEmpty()

    fun ipcDegradedPackages(effectiveApps: CaptureApps, enabled: Boolean): List<String> {
        if (!enabled) return emptyList()
        return ipcDegradedPackages.filter { effectiveApps.appliesTo(it) }
    }

    fun configMatchesDesired(config: UnpinConfig, effectiveApps: CaptureApps): Boolean {
        if (configGeneration <= 0L) return false
        val expectedEnabled = config.isEffectivelyEnabled(effectiveApps)
        if (configEnabled != null && configEnabled != expectedEnabled) return false
        if (configScope == null || configScope != effectiveApps.mode) return false
        if (effectiveApps.mode == AppMode.ALL) return true
        val expectedPkgs = effectiveApps.packages
            .asSequence()
            .filter { UnpinConfig.isValidPackage(it) && it !in UnpinConfig.BLOCKLIST }
            .distinct()
            .sorted()
            .take(UnpinConfig.MAX_PACKAGES)
            .toSet()
        return configPackages == expectedPkgs
    }

    fun classifyStalePackages(
        targetPackages: Set<String>,
        currentGen: Long,
        enabled: Boolean,
    ): Map<StaleReason, List<String>> {
        if (!enabled || currentGen <= 0L) return emptyMap()
        val hookedByPkg = procs.groupBy { it.pkg }
        val unhooked = mutableListOf<String>()
        val configChanged = mutableListOf<String>()
        for (pkg in targetPackages.sorted()) {
            val pids = runningPids[pkg].orEmpty()
            if (pids.isEmpty()) continue
            val pkgProcs = hookedByPkg[pkg].orEmpty()
            val freshPids = pkgProcs
                .filter { it.generation >= currentGen && it.nativeStatus != 2 && it.javaStatus != 2 }
                .mapTo(hashSetOf()) { it.pid }
            val stalePids = pids.filter { it !in freshPids }
            if (stalePids.isEmpty()) continue
            val liveHookedOldGenPids = pkgProcs
                .filter { it.nativeStatus != 2 && it.javaStatus != 2 }
                .mapTo(hashSetOf()) { it.pid }
            if (stalePids.any { it !in liveHookedOldGenPids }) {
                unhooked.add(pkg)
            } else {
                configChanged.add(pkg)
            }
        }
        return buildMap {
            if (unhooked.isNotEmpty()) put(StaleReason.UNHOOKED, unhooked)
            if (configChanged.isNotEmpty()) put(StaleReason.CONFIG_CHANGED, configChanged)
        }
    }

    fun staleRunningPackages(targetPackages: Set<String>, currentGen: Long, enabled: Boolean): List<String> {
        val grouped = classifyStalePackages(targetPackages, currentGen, enabled)
        return (grouped[StaleReason.UNHOOKED].orEmpty() + grouped[StaleReason.CONFIG_CHANGED].orEmpty())
            .distinct()
            .sorted()
    }

    companion object {
        const val ERROR_IPC_DISCONNECTED = 1001
        fun parse(rawOutput: String, expectedVersionCode: Int = UnpinManager.UNPIN_MODULE_VERSION_CODE): UnpinStatus {
            val sections = linkedMapOf<String, MutableList<String>>()
            var current: MutableList<String>? = null
            for (line in rawOutput.lineSequence()) {
                val trimmed = line.trimEnd('\r')
                if (trimmed.startsWith("BEGIN_")) {
                    val name = trimmed.removePrefix("BEGIN_")
                    current = sections.getOrPut(name) { mutableListOf() }
                    continue
                }
                if (trimmed.startsWith("END_")) {
                    current = null
                    continue
                }
                if (trimmed.isNotBlank()) current?.add(trimmed)
            }

            fun kv(section: String): Map<String, String> =
                sections[section].orEmpty()
                    .mapNotNull { line ->
                        val idx = line.indexOf('=')
                        if (idx <= 0) null else line.substring(0, idx) to line.substring(idx + 1)
                    }
                    .toMap()

            val meta = kv("META")
            val modState = kv("MODULE_STATE")
            val statusKv = kv("STATUS")
            val configMeta = kv("CONFIG_META")

            val installed = meta["module_installed"] == "1"
            val disabled = meta["module_disabled"] == "1" || meta["module_removing"] == "1"
            val unpinInstalled = installed && !disabled
            val propVersion = meta["prop_version"].orEmpty()
            val propCode = meta["prop_versionCode"]?.toIntOrNull() ?: 0
            val stateCode = if (unpinInstalled) modState["module_version_code"]?.toIntOrNull() ?: 0 else 0
            val versionCode = maxOf(propCode, stateCode)
            val hasZygiskDir = meta["has_zygisk_dir"] == "1"
            val currentBootId = meta["current_boot_id"].orEmpty()
            val statusBootId = statusKv["boot_id"].orEmpty()
            val zygiskAlive = statusKv["zygisk_alive"] == "1" &&
                (currentBootId.isEmpty() || statusBootId.isEmpty() || currentBootId == statusBootId)
            val zygiskHint = meta["zygisk_hint"] == "1"

            val procs = sections["STATUS"].orEmpty()
                .filter { it.startsWith("proc=") }
                .mapNotNull { line ->
                    val parts = line.removePrefix("proc=").split('|')
                    if (parts.size < 13) return@mapNotNull null
                    val pkg = parts[0]
                    if (!UnpinConfig.isValidPackage(pkg)) return@mapNotNull null
                    ProcUnpinStatus(
                        pkg = pkg,
                        pid = parts[1].toIntOrNull() ?: return@mapNotNull null,
                        generation = parts[2].toLongOrNull() ?: 0L,
                        nativeStatus = parts[3].toIntOrNull() ?: 0,
                        javaStatus = parts[4].toIntOrNull() ?: 0,
                        flutterStatus = parts[5].toIntOrNull() ?: 0,
                        errorCode = parts[6].toIntOrNull() ?: 0,
                        nativeHits = parts[7].toLongOrNull() ?: 0L,
                        flutterHits = parts[8].toLongOrNull() ?: 0L,
                        javaHits = parts[9].toLongOrNull() ?: 0L,
                        caMismatch = parts[10].toLongOrNull() ?: 0L,
                        flutterMiss = parts[11].toLongOrNull() ?: 0L,
                        lastSeenSec = parts[12].toLongOrNull() ?: 0L,
                    )
                }

            val breakers = sections["BREAKER"].orEmpty()
                .mapNotNull { line ->
                    val parts = line.split('|')
                    if (parts.size < 5) return@mapNotNull null
                    val pkg = parts[0]
                    if (!UnpinConfig.isValidPackage(pkg)) return@mapNotNull null
                    BreakerRecord(
                        pkg = pkg,
                        pendingLaunches = parts[1].toIntOrNull() ?: 0,
                        lastAttemptSec = parts[2].toLongOrNull() ?: 0L,
                        tripped = parts[3] == "1",
                        reason = parts[4],
                    )
                }

            val runningPids = linkedMapOf<String, List<Int>>()
            for (line in sections["PIDS"].orEmpty()) {
                val idx = line.indexOf('=')
                if (idx <= 0) continue
                val pkg = line.substring(0, idx)
                if (!UnpinConfig.isValidPackage(pkg)) continue
                val pids = line.substring(idx + 1).split(',').mapNotNull { it.toIntOrNull() }.filter { it > 0 }
                if (pids.isNotEmpty()) runningPids[pkg] = pids
            }

            val state = when {
                !unpinInstalled -> UnpinModuleState.NOT_INSTALLED
                versionCode < expectedVersionCode || !hasZygiskDir -> UnpinModuleState.OUTDATED
                zygiskAlive || zygiskHint -> UnpinModuleState.READY
                else -> UnpinModuleState.ZYGISK_MISSING
            }

            val configEnabled = when (configMeta["enabled"]) {
                "1" -> true
                "0" -> false
                else -> null
            }
            val configScope = when (configMeta["scope"]) {
                "include" -> AppMode.INCLUDE
                "exclude" -> AppMode.EXCLUDE
                "all" -> AppMode.ALL
                else -> null
            }
            val configPackages = sections["CONFIG_META"].orEmpty()
                .filter { it.startsWith("package=") }
                .map { it.removePrefix("package=") }
                .filter { UnpinConfig.isValidPackage(it) }
                .toSet()

            return UnpinStatus(
                state = state,
                installedVersion = propVersion.ifBlank { if (versionCode > 0) "v$versionCode" else "" },
                installedVersionCode = versionCode,
                moduleDisabled = disabled,
                unpinInstalled = unpinInstalled,
                zygiskAlive = zygiskAlive,
                zygiskHint = zygiskHint,
                bootId = currentBootId,
                statusBootId = statusBootId,
                configGeneration = configMeta["generation"]?.toLongOrNull()
                    ?: statusKv["config_generation"]?.toLongOrNull() ?: 0L,
                configEnabled = configEnabled,
                configScope = configScope,
                configPackages = configPackages,
                configCaSha256 = configMeta["ca_sha256"].orEmpty(),
                totalNativeBypass = statusKv["total_native_bypass"]?.toLongOrNull() ?: 0L,
                totalFlutterBypass = statusKv["total_flutter_bypass"]?.toLongOrNull() ?: 0L,
                totalJavaBypass = statusKv["total_java_bypass"]?.toLongOrNull() ?: 0L,
                totalCaMismatch = statusKv["total_ca_mismatch"]?.toLongOrNull() ?: 0L,
                totalFlutterMiss = statusKv["total_flutter_miss"]?.toLongOrNull() ?: 0L,
                totalReplayDelegateOk = statusKv["total_replay_delegate_ok"]?.toLongOrNull() ?: 0L,
                totalReplayDelegateRejected = statusKv["total_replay_delegate_rejected"]?.toLongOrNull() ?: 0L,
                totalBundleLookupMiss = statusKv["total_bundle_lookup_miss"]?.toLongOrNull() ?: 0L,
                totalJavaProviderFallback = statusKv["total_java_provider_fallback"]?.toLongOrNull() ?: 0L,
                procs = procs,
                breakers = breakers,
                runningPids = runningPids,
            )
        }
    }
}

internal data class UnpinConfig(
    val enabled: Boolean = false,
    val followCaptureApps: Boolean = true,
    val customApps: CaptureApps = CaptureApps(AppMode.INCLUDE, emptySet()),
    val mode: UnpinPolicyMode = UnpinPolicyMode.CA_BOUND,
    val enableNative: Boolean = true,
    val enableJava: Boolean = true,
    val enableFlutter: Boolean = true,
    val replayDelegateFallback: Boolean = false,
    val javaProviderMode: UnpinJavaProviderMode = UnpinJavaProviderMode.AUTO,
    val bundleTransport: UnpinBundleTransport = UnpinBundleTransport.EXT,
    val generation: Long = 0L,
) {
    fun effectiveApps(captureApps: CaptureApps): CaptureApps =
        if (followCaptureApps) captureApps else customApps

    fun validTargetPackages(effectiveApps: CaptureApps): List<String> {
        if (effectiveApps.mode != AppMode.INCLUDE) return emptyList()
        return effectiveApps.packages
            .asSequence()
            .filter { isValidPackage(it) && it !in BLOCKLIST }
            .distinct()
            .sorted()
            .toList()
    }

    fun scopeState(effectiveApps: CaptureApps): UnpinScopeState = when (effectiveApps.mode) {
        AppMode.ALL -> UnpinScopeState.ALL_BLOCKED
        AppMode.EXCLUDE -> UnpinScopeState.EXCLUDE_BLOCKED
        AppMode.INCLUDE -> {
            val count = validTargetPackages(effectiveApps).size
            when {
                count == 0 -> UnpinScopeState.EMPTY
                count > MAX_ACTIVE_APPS -> UnpinScopeState.TOO_MANY
                else -> UnpinScopeState.ACTIVE
            }
        }
    }

    fun isScopeAllowed(effectiveApps: CaptureApps): Boolean =
        scopeState(effectiveApps) == UnpinScopeState.ACTIVE

    fun isEffectivelyEnabled(effectiveApps: CaptureApps): Boolean =
        enabled && isScopeAllowed(effectiveApps)

    fun serialize(
        effectiveApps: CaptureApps,
        caSha256: String?,
        caSubjectHash: String?,
        captureActive: Boolean,
        captureExpiresAtSec: Long,
        sessionId: String,
        sessionMacGen: Long = 0L,
        sessionMacKeyHex: String? = null,
        targetModuleVersionCode: Int = UnpinManager.UNPIN_MODULE_VERSION_CODE,
        bundleDir: String? = null,
    ): String {
        val safeSession = sessionId.filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }.take(64)
        val scopeWire = when (effectiveApps.mode) {
            AppMode.INCLUDE -> "include"
            AppMode.EXCLUDE -> "exclude"
            AppMode.ALL -> "all"
        }
        val filteredPackages = if (effectiveApps.mode == AppMode.ALL) {
            emptyList()
        } else {
            effectiveApps.packages
                .asSequence()
                .filter { isValidPackage(it) && it !in BLOCKLIST }
                .distinct()
                .sorted()
                .take(MAX_PACKAGES)
                .toList()
        }

        if (!caSha256.isNullOrEmpty()) {
            require(caSha256.matches(SHA256_REGEX)) { uiText(R.string.invalid_ca_fingerprint) }
        }
        if (!caSubjectHash.isNullOrEmpty()) {
            require(caSubjectHash.matches(SUBJECT_HASH_REGEX)) { uiText(R.string.invalid_ca_subject_hash) }
        }
        if (!sessionMacKeyHex.isNullOrEmpty()) {
            require(sessionMacKeyHex.matches(SHA256_REGEX)) { uiText(R.string.invalid_session_mac_key) }
        }
        if (enabled && mode == UnpinPolicyMode.CA_BOUND) {
            require(!caSha256.isNullOrEmpty()) {
                uiText(R.string.generate_and_export_the_axiomcapca_capture)
            }
        }

        val effectiveEnabled = isEffectivelyEnabled(effectiveApps)
        val effectiveMacKey = if (effectiveEnabled && captureActive && !sessionMacKeyHex.isNullOrEmpty()) sessionMacKeyHex else ""
        val text = buildString {
            appendLine("version=1")
            appendLine("generation=${generation.coerceAtLeast(1L)}")
            appendLine("enabled=${if (effectiveEnabled) 1 else 0}")
            appendLine("capture_active=${if (effectiveEnabled && captureActive) 1 else 0}")
            appendLine("capture_expires_at=${if (effectiveEnabled && captureActive) captureExpiresAtSec.coerceAtLeast(0L) else 0L}")
            if (safeSession.isNotEmpty()) appendLine("session_id=$safeSession")
            appendLine("session_mac_gen=${sessionMacGen.coerceAtLeast(0L)}")
            appendLine("session_mac_key=$effectiveMacKey")
            appendLine("mode=${mode.wire}")
            appendLine("enable_native=${if (enableNative) 1 else 0}")
            appendLine("enable_java=${if (enableJava) 1 else 0}")
            appendLine("enable_static_tls=${if (enableFlutter) 1 else 0}")
            if (targetModuleVersionCode >= UnpinManager.HARDENING_CONFIG_MIN_VERSION_CODE) {
                appendLine("replay_delegate_fallback=${if (replayDelegateFallback) 1 else 0}")
                appendLine("java_provider_mode=${javaProviderMode.wire}")
                appendLine("bundle_transport=${bundleTransport.wire}")
                if (bundleTransport == UnpinBundleTransport.SHM && !bundleDir.isNullOrEmpty()) {
                    require(isValidBundleDir(bundleDir)) { uiText(R.string.invalid_bundle_directory) }
                    appendLine("bundle_dir=$bundleDir")
                }
            }
            if (!caSha256.isNullOrEmpty()) {
                appendLine("ca_sha256=$caSha256")
            }
            if (!caSubjectHash.isNullOrEmpty()) {
                appendLine("ca_subject_hash=$caSubjectHash")
            }
            appendLine("scope=$scopeWire")
            for (pkg in filteredPackages) {
                appendLine("package=$pkg")
            }
        }
        require(text.toByteArray(Charsets.UTF_8).size <= MAX_CONFIG_BYTES) { uiText(R.string.pinning_configuration_exceeds_kib) }
        return text
    }

    fun save(prefs: SharedPreferences) {
        prefs.edit {
            putBoolean("unpin_enabled", enabled)
            putBoolean("unpin_follow", followCaptureApps)
            putString("unpin_mode", mode.wire)
            putBoolean("unpin_native", enableNative)
            putBoolean("unpin_java", enableJava)
            putBoolean("unpin_flutter", enableFlutter)
            putBoolean("unpin_replay_delegate_fallback", replayDelegateFallback)
            putString("unpin_java_provider_mode", javaProviderMode.wire)
            putString("unpin_bundle_transport", bundleTransport.wire)
            putLong("unpin_generation", generation)
            putString("unpin_custom_mode", customApps.mode.name.lowercase())
            putString("unpin_custom_pkgs", JSONArray(customApps.packages.sorted()).toString())
        }
    }

    companion object {
        const val MAX_CONFIG_BYTES = 32768
        const val MAX_PACKAGES = 64
        const val MAX_ACTIVE_APPS = 3
        const val LEASE_SECONDS = 120L
        private val PACKAGE_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")
        private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")
        private val SUBJECT_HASH_REGEX = Regex("^[0-9a-f]{8}$")
        private val BUNDLE_DIR_REGEX = Regex("^(/data/user/0/dev\\.axiomcap/|/data/data/dev\\.axiomcap/)[a-zA-Z0-9/._-]+$")

        fun isValidBundleDir(path: String): Boolean =
            path.length <= 256 &&
                BUNDLE_DIR_REGEX.matches(path) &&
                !path.split('/').any { it == ".." } &&
                !path.contains("//")

        val BLOCKLIST = setOf(
            "dev.axiomcap",
            "com.android.systemui",
            "com.android.keychain",
            "com.android.settings",
            "com.topjohnwu.magisk",
            "me.weishu.kernelsu",
            "me.bmax.apatch",
            "org.lsposed.manager",
            "com.android.launcher",
            "com.android.launcher3",
            "com.google.android.apps.nexuslauncher",
            "com.miui.home",
            "com.sec.android.app.launcher",
            "com.oppo.launcher",
            "com.bbk.launcher2",
            "com.huawei.android.launcher",
            "com.hihonor.android.launcher",
            "com.oneplus.launcher",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.android.webview",
            "com.google.android.webview",
        )

        fun isValidPackage(pkg: String): Boolean = pkg.length <= 128 && PACKAGE_REGEX.matches(pkg)

        fun isAllowedRestartTarget(pkg: String): Boolean = isValidPackage(pkg) && pkg !in BLOCKLIST

        fun read(prefs: SharedPreferences): UnpinConfig {
            val customMode = when (prefs.getString("unpin_custom_mode", "include")) {
                "exclude" -> AppMode.EXCLUDE
                "all" -> AppMode.ALL
                else -> AppMode.INCLUDE
            }
            val customPkgs = runCatching {
                val arr = JSONArray(prefs.getString("unpin_custom_pkgs", "[]"))
                buildSet {
                    for (i in 0 until arr.length()) {
                        val pkg = arr.optString(i)
                        if (isValidPackage(pkg) && pkg !in BLOCKLIST) add(pkg)
                    }
                }
            }.getOrDefault(emptySet())
            val customApps = runCatching {
                CaptureApps(customMode, if (customMode == AppMode.ALL) emptySet() else customPkgs)
            }.getOrElse { CaptureApps(AppMode.INCLUDE, emptySet()) }
            return UnpinConfig(
                enabled = prefs.getBoolean("unpin_enabled", false),
                followCaptureApps = prefs.getBoolean("unpin_follow", true),
                customApps = customApps,
                mode = UnpinPolicyMode.fromWire(prefs.getString("unpin_mode", UnpinPolicyMode.CA_BOUND.wire)),
                enableNative = prefs.getBoolean("unpin_native", true),
                enableJava = prefs.getBoolean("unpin_java", true),
                enableFlutter = prefs.getBoolean("unpin_flutter", true),
                replayDelegateFallback = prefs.getBoolean("unpin_replay_delegate_fallback", false),
                javaProviderMode = UnpinJavaProviderMode.fromWire(
                    prefs.getString("unpin_java_provider_mode", UnpinJavaProviderMode.AUTO.wire),
                ),
                bundleTransport = UnpinBundleTransport.fromWire(
                    prefs.getString("unpin_bundle_transport", UnpinBundleTransport.EXT.wire),
                ),
                generation = prefs.getLong("unpin_generation", 0L),
            )
        }
    }
}

internal class UnpinManager(private val context: Context) {
    private val prefs by lazy { context.getSharedPreferences("unpin", Context.MODE_PRIVATE) }
    private val ioMutex = Mutex()
    private val scriptLock = Any()

    var config by mutableStateOf(UnpinConfig())
        private set
    var status by mutableStateOf<UnpinStatus?>(null)
        private set
    var checking by mutableStateOf(false)
        private set
    var syncIssue by mutableStateOf("")
        private set

    @Volatile private var previewLocked = false
    private val macLock = Any()
    @Volatile private var activeMacKey: ByteArray? = null
    @Volatile private var activeMacGen: Long = 0L
    @Volatile private var lastLeaseElapsedMs: Long = 0L

    private fun nowElapsedMs(): Long =
        runCatching { android.os.SystemClock.elapsedRealtime() }
            .getOrElse { System.nanoTime() / 1_000_000L }

    fun needsHeartbeat(intervalMs: Long = 30_000L): Boolean {
        val last = lastLeaseElapsedMs
        return last == 0L || nowElapsedMs() - last >= intervalMs
    }

    fun initialize() {
        config = UnpinConfig.read(prefs)
        activeMacGen = prefs.getLong("unpin_mac_gen", 0L)
    }

    // Generates a fresh 256-bit CSPRNG session MAC key and bumps session_mac_gen for a new capture.
    fun rotateSessionMacKey(): Pair<Long, String> = synchronized(macLock) {
        val bytes = ByteArray(32)
        val rng = SecureRandom()
        do {
            rng.nextBytes(bytes)
        } while (bytes.all { it == 0.toByte() })
        val nextGen = activeMacGen + 1L
        activeMacGen = nextGen
        activeMacKey = bytes
        prefs.edit { putLong("unpin_mac_gen", nextGen) }
        nextGen to Base64.getEncoder().encodeToString(bytes)
    }

    fun clearSessionMacKey() = synchronized(macLock) {
        activeMacKey?.fill(0)
        activeMacKey = null
        lastLeaseElapsedMs = 0L
    }

    fun bundleDirPath(): String =
        File(context.noBackupFilesDir, "unpin/bundles").apply { mkdirs() }.absolutePath

    fun currentEngineMac(captureApps: CaptureApps? = null): Pair<Long, String>? = synchronized(macLock) {
        if (!config.enabled) return@synchronized null
        if (captureApps != null && !config.isScopeAllowed(config.effectiveApps(captureApps))) {
            return@synchronized null
        }
        val key = activeMacKey ?: return@synchronized null
        activeMacGen to Base64.getEncoder().encodeToString(key)
    }

    private fun currentMacHex(): Pair<Long, String?> = synchronized(macLock) {
        val key = activeMacKey
        activeMacGen to key?.joinToString("") { "%02x".format(it) }
    }

    // Allows tests to inject synthetic states without touching su.
    internal fun setPreviewState(previewStatus: UnpinStatus, previewConfig: UnpinConfig = config) {
        previewLocked = true
        status = previewStatus
        config = previewConfig
    }

    internal fun clearPreviewState() {
        previewLocked = false
        status = null
        config = UnpinConfig.read(prefs)
    }

    suspend fun probeStatus(targetPackages: Set<String> = emptySet()): UnpinStatus =
        ioMutex.withLock {
            if (previewLocked) return status ?: UnpinStatus()
            checking = true
            try {
                if (!RootProxy.hasSuBinary()) {
                    val noRoot = UnpinStatus(state = UnpinModuleState.NO_ROOT)
                    status = noRoot
                    return noRoot
                }
                val safePkgs = targetPackages
                    .filter { UnpinConfig.isValidPackage(it) && it !in UnpinConfig.BLOCKLIST }
                    .sorted()
                    .take(UnpinConfig.MAX_PACKAGES)
                val result = withContext(Dispatchers.IO) {
                    runCtl(listOf("status") + safePkgs)
                }
                val parsed = result.fold(
                    onSuccess = { out ->
                        syncIssue = ""
                        UnpinStatus.parse(out)
                    },
                    onFailure = { ex ->
                        UnpinStatus(
                            state = UnpinModuleState.PROBE_FAILED,
                            error = ex.message.orEmpty().ifBlank { uiText(R.string.root_unavailable_or_operation_failed) },
                        )
                    },
                )
                status = parsed
                parsed
            } finally {
                checking = false
            }
        }

    suspend fun updateAndSync(
        next: UnpinConfig,
        ca: AxiomCapCa?,
        captureApps: CaptureApps,
        captureActive: Boolean,
        sessionId: String,
        bumpGeneration: Boolean = false,
    ): Result<Unit> = ioMutex.withLock {
        val baseGen = maxOf(config.generation, status?.configGeneration ?: 0L)
        val nextGen = if (bumpGeneration || baseGen <= 0L) baseGen + 1L else baseGen
        val updated = next.copy(generation = nextGen)
        val effective = updated.effectiveApps(captureApps)
        val payload = runCatching {
            val expires = if (captureActive) (System.currentTimeMillis() / 1000L) + UnpinConfig.LEASE_SECONDS else 0L
            val (macGen, macHex) = currentMacHex()
            val targetVersion = status?.installedVersionCode ?: 0
            val bundleDir = if (updated.bundleTransport == UnpinBundleTransport.SHM &&
                targetVersion >= HARDENING_CONFIG_MIN_VERSION_CODE
            ) {
                bundleDirPath()
            } else {
                null
            }
            updated.serialize(
                effectiveApps = effective,
                caSha256 = ca?.fingerprint,
                caSubjectHash = ca?.subjectHash,
                captureActive = captureActive,
                captureExpiresAtSec = expires,
                sessionId = sessionId,
                sessionMacGen = macGen,
                sessionMacKeyHex = if (captureActive) macHex else null,
                targetModuleVersionCode = targetVersion,
                bundleDir = bundleDir,
            )
        }.getOrElse { ex ->
            syncIssue = ex.message ?: uiText(R.string.invalid_pinning_configuration)
            return Result.failure(ex)
        }

        if (!RootProxy.hasSuBinary()) {
            config = updated
            updated.save(prefs)
            syncIssue = uiText(R.string.root_unavailable_module_configuration_not_written)
            return Result.failure(IllegalStateException(syncIssue))
        }

        val writeResult = withContext(Dispatchers.IO) {
            runCtl(listOf("write-config"), stdinPayload = payload)
        }
        return writeResult.fold(
            onSuccess = {
                config = updated
                updated.save(prefs)
                syncIssue = ""
                lastLeaseElapsedMs = if (captureActive && updated.isEffectivelyEnabled(effective)) nowElapsedMs() else 0L
                Result.success(Unit)
            },
            onFailure = { ex ->
                syncIssue = ex.message ?: uiText(R.string.couldnt_sync_pinning_settings)
                Result.failure(ex)
            },
        )
    }

    suspend fun syncCaptureState(
        ca: AxiomCapCa?,
        captureApps: CaptureApps,
        captureActive: Boolean,
        sessionId: String,
    ): Result<Unit> {
        if (!config.enabled || !RootProxy.hasSuBinary()) return Result.success(Unit)
        return updateAndSync(config, ca, captureApps, captureActive, sessionId, bumpGeneration = false)
    }

    suspend fun sendHeartbeat(active: Boolean) {
        if (!active) clearSessionMacKey()
        ioMutex.withLock {
            if (!config.enabled || !RootProxy.hasSuBinary()) return
            // Avoid renewing an expired/stopped capture after clearSessionMacKey() already ran.
            if (active && currentMacHex().second == null) return
            val expires = if (active) (System.currentTimeMillis() / 1000L) + UnpinConfig.LEASE_SECONDS else 0L
            val res = withContext(Dispatchers.IO) {
                runCtl(listOf("heartbeat", if (active) "1" else "0", expires.toString()), timeoutMs = 4_000L)
            }
            if (res.isSuccess) {
                lastLeaseElapsedMs = if (active) nowElapsedMs() else 0L
            }
        }
    }

    // Serialized blocking heartbeat invoked from CaptureService worker/teardown threads (never throws).
    fun sendHeartbeatBlocking(active: Boolean) {
        if (!active) clearSessionMacKey()
        if (!config.enabled || !RootProxy.hasSuBinary()) return
        runCatching {
            runBlocking(Dispatchers.IO) {
                sendHeartbeat(active)
            }
        }
    }

    suspend fun syncRenewedCaIfNeeded(
        ca: AxiomCapCa?,
        captureApps: CaptureApps,
        captureActive: Boolean,
        sessionId: String,
    ) {
        if (!config.enabled || ca == null || !RootProxy.hasSuBinary()) return
        val currentSha = status?.configCaSha256.orEmpty()
        if (currentSha.isNotEmpty() && currentSha == ca.fingerprint) return
        updateAndSync(config, ca, captureApps, captureActive, sessionId, bumpGeneration = false)
    }

    suspend fun resetBreaker(target: String): Result<Unit> = ioMutex.withLock {
        if (target != "ALL" && !UnpinConfig.isValidPackage(target)) {
            return Result.failure(IllegalArgumentException(uiText(R.string.invalid_package_name)))
        }
        if (!RootProxy.hasSuBinary()) {
            return Result.failure(IllegalStateException(uiText(R.string.root_permission_missing)))
        }
        val res = withContext(Dispatchers.IO) { runCtl(listOf("reset-breaker", target)) }
        res.map { }
    }

    suspend fun restartApp(pkg: String): Result<Unit> = ioMutex.withLock {
        if (!UnpinConfig.isAllowedRestartTarget(pkg)) {
            return Result.failure(IllegalArgumentException(uiText(R.string.restart_not_permitted_for_this_app)))
        }
        if (!RootProxy.hasSuBinary()) {
            return Result.failure(IllegalStateException(uiText(R.string.root_permission_missing)))
        }
        val res = withContext(Dispatchers.IO) { runCtl(listOf("restart-app", pkg)) }
        res.map { }
    }

    private fun materializeScript(): String = synchronized(scriptLock) {
        val dir = File(context.noBackupFilesDir, "unpin").apply { mkdirs() }
        val scriptFile = File(dir, "unpin_ctl.sh")
        val bytes = context.assets.open("unpin_ctl.sh").use { it.readBytes() }
        val unchanged = scriptFile.isFile && runCatching { scriptFile.readBytes().contentEquals(bytes) }.getOrDefault(false)
        if (!unchanged) {
            val tmp = File.createTempFile(".unpin_ctl.", ".tmp", dir)
            try {
                tmp.writeBytes(bytes)
                tmp.setReadable(true, true)
                tmp.setWritable(true, true)
                tmp.setExecutable(false, false)
                check(tmp.renameTo(scriptFile)) { uiText(R.string.cant_prepare_control_script) }
            } catch (ex: Throwable) {
                runCatching { tmp.delete() }
                throw ex
            }
        }
        scriptFile.setReadable(true, true)
        scriptFile.setWritable(true, true)
        scriptFile.setExecutable(false, false)
        val path = scriptFile.absolutePath
        require(SAFE_PATH_REGEX.matches(path)) { uiText(R.string.invalid_control_script_path) }
        path
    }

    private fun runCtl(
        args: List<String>,
        stdinPayload: String? = null,
        timeoutMs: Long = 10_000L,
    ): Result<String> = runCatching {
        require(args.isNotEmpty() && args.first() in ALLOWED_SUBCOMMANDS) { uiText(R.string.control_command_not_allowed) }
        for (arg in args) {
            require(SAFE_ARG_REGEX.matches(arg)) { uiText(R.string.invalid_argument_characters) }
        }
        val scriptPath = materializeScript()
        val commandLine = (listOf("sh", scriptPath) + args).joinToString(" ")
        val process = RootProxy.spawnSu("-c", commandLine)
        try {
            process.outputStream.use { out ->
                if (stdinPayload != null) {
                    out.write(stdinPayload.toByteArray(Charsets.UTF_8))
                    out.flush()
                }
            }
            val stdoutBuf = StringBuilder()
            val stderrBuf = StringBuilder()
            val outThread = Thread({
                runCatching {
                    process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                        val buf = CharArray(1024)
                        while (true) {
                            val n = reader.read(buf)
                            if (n < 0) break
                            if (stdoutBuf.length < 65536) stdoutBuf.append(buf, 0, n)
                        }
                    }
                }
            }, "axiomcap-unpin-out").apply { isDaemon = true; start() }
            val errThread = Thread({
                runCatching {
                    process.errorStream.bufferedReader(Charsets.UTF_8).use { reader ->
                        val buf = CharArray(512)
                        while (true) {
                            val n = reader.read(buf)
                            if (n < 0) break
                            if (stderrBuf.length < 4096) stderrBuf.append(buf, 0, n)
                        }
                    }
                }
            }, "axiomcap-unpin-err").apply { isDaemon = true; start() }

            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                error(uiText(R.string.root_control_command_timed_out))
            }
            outThread.join(1_000L)
            errThread.join(1_000L)
            val output = stdoutBuf.toString()
            val errLine = output.lineSequence().firstOrNull { it.startsWith("ERR ") }?.removePrefix("ERR ")?.trim()
                ?: stderrBuf.toString().trim().lineSequence().firstOrNull().orEmpty()
            check(process.exitValue() == 0 && output.lineSequence().any { it.trim() == "OK" }) {
                errLine.ifBlank { uiText(R.string.root_unavailable_or_operation_failed) }
            }
            output
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    companion object {
        const val UNPIN_MODULE_ID = "axiomcap_unpin"
        const val UNPIN_MODULE_VERSION = "3.0.5"
        const val UNPIN_MODULE_VERSION_CODE = 305
        const val HARDENING_CONFIG_MIN_VERSION_CODE = 304
        private val ALLOWED_MODULE_BIN_REGEX = Regex("^zygisk/[a-z0-9_-]+\\.so$")
        private val ALLOWED_SUBCOMMANDS = setOf("status", "write-config", "heartbeat", "reset-breaker", "restart-app")
        private val SAFE_PATH_REGEX = Regex("^/[a-zA-Z0-9/._+=~-]+$")
        private val SAFE_ARG_REGEX = Regex("^[a-zA-Z0-9._:-]{1,128}$")

        // Builds the standalone, device-agnostic SSL Unpinning Zygisk module ZIP (no CA cert bundled).
        fun buildModule(
            context: Context,
            provider: ZygiskPayloadProvider = BundledZygiskPayloadProvider(context),
        ): ByteArray {
            val description =
                uiText(R.string.unpin_module_description)
                    .replace(Regex("[\\r\\n]+"), " ")
                    .trim()
            val props =
                """
                id=$UNPIN_MODULE_ID
                name=AxiomCap SSL Unpinning
                version=$UNPIN_MODULE_VERSION
                versionCode=$UNPIN_MODULE_VERSION_CODE
                author=AxiomCap
                description=$description
            """
                    .trimIndent() + "\n"
            val initScript = context.assets.open("unpin/init-unpin.sh").use { it.readBytes() }
            val uninstallScript = context.assets.open("unpin/uninstall-unpin.sh").use { it.readBytes() }
            val zygiskPayloads = provider.payloads()
            check(zygiskPayloads.isNotEmpty()) { uiText(R.string.zygisk_module_components_missing) }
            val output = ByteArrayOutputStream()
            ZipOutputStream(output).use { zip ->
                fun add(name: String, bytes: ByteArray) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(bytes)
                    zip.closeEntry()
                }
                add("module.prop", props.toByteArray(Charsets.UTF_8))
                add("post-fs-data.sh", initScript)
                add("service.sh", initScript)
                add("uninstall.sh", uninstallScript)
                for ((file, bytes) in zygiskPayloads.toSortedMap()) {
                    val entryPath = if ('/' in file) file else "zygisk/$file"
                    require(entryPath.matches(ALLOWED_MODULE_BIN_REGEX)) { uiText(R.string.invalid_module_component_name, file) }
                    add(entryPath, bytes)
                }
            }
            return output.toByteArray()
        }
    }
}
