package dev.axiomcap

import android.app.Application
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.runtime.*
import androidx.core.content.edit
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

typealias Json = JSONObject

fun json(vararg fields: Pair<String, Any?>) =
    Json().apply { fields.forEach { put(it.first, it.second) } }

fun JSONArray.objects() = List(length()) { getJSONObject(it) }

fun Json.str(key: String) = if (isNull(key)) "" else optString(key)

fun Json.copy() = Json(toString())

// Present old archives with the current label without changing their stored content.
fun String.sourceLabel() = if (this == "VPN · 调试证书") "VPN · HTTPS 抓包" else this

fun Json.title() = str("Host").ifBlank { str("IP").ifBlank { "未知目标" } }

fun Json.hits() = optJSONArray("Hits")?.objects().orEmpty()

fun Json.ticket() = str("Ticket").isNotEmpty()

fun Json.deliveredCode() =
    optInt("DeliveredCode").takeIf { it > 0 } ?: optJSONObject("Delivered")?.optInt("Code") ?: 0

fun Json.clientCode() = deliveredCode().takeIf { it > 0 } ?: optInt("Code")

internal fun JSONArray?.strings(): Set<String> =
    if (this == null) emptySet() else buildSet { for (i in 0 until length()) add(optString(i)) }

fun Json.deep() =
    listOf("Method", "Path", "Header").any { str(it).isNotBlank() } ||
        optInt("Code") != 0 ||
        str("Action") in listOf("request", "response")

object Bridge {
    lateinit var app: CapApp

    init {
        System.loadLibrary("axiom")
    }

    private external fun call(data: ByteArray): ByteArray

    @JvmStatic
    fun owner(protocol: Int, local: String, lp: Int, remote: String, rp: Int): String {
        return runCatching {
                if (app.activeBackend == "tproxy") {
                    val target = app.activeTarget
                    if (target.isNotEmpty()) return@runCatching target
                    val uid = app.lookupRootUid(protocol, local, lp, remote, rp)
                    return@runCatching if (uid < 0) ""
                    else app.packageManager.getPackagesForUid(uid)?.singleOrNull() ?: "UID $uid"
                }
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

    @JvmStatic
    private fun signCertificate(keyHash: ByteArray, digest: ByteArray) =
        AxiomCapCa.signDigest(keyHash, digest)

    fun bytes(op: String, vararg args: Pair<String, Any?>) =
        call(json("Op" to op, *args).toString().toByteArray())

    fun invoke(op: String, vararg args: Pair<String, Any?>): Json {
        val data = bytes(op, *args)
        if (data.isEmpty()) return Json()
        val reply = Json(String(data))
        if (reply.has("Error")) error(reply.str("Error"))
        return reply
    }
}

enum class Backend(
    val id: String,
    val label: String,
    val requiresVpn: Boolean = false,
    val controlsTraffic: Boolean = true,
    val supportsRate: Boolean = true,
) {
    VPN("vpn", "本地 VPN", requiresVpn = true),
    ROOT_PROXY("tproxy", "Root 透明代理"),
    ECAPTURE("ecapture", "eBPF 旁路", controlsTraffic = false, supportsRate = false);

    companion object {
        fun from(id: String?) = entries.firstOrNull { it.id == id } ?: VPN
    }
}

data class Setup(
    val backend: String = "vpn",
    val apps: CaptureApps = CaptureApps.All,
    val https: Boolean = false,
    val observerPort: Int = 28257,
    val autoObserver: Boolean = true,
) {
    constructor(
        backend: String = "vpn", target: String, https: Boolean = false,
        observerPort: Int = 28257, autoObserver: Boolean = true,
    ) : this(backend, CaptureApps.forTarget(target), https, observerPort, autoObserver)

    // Only use a single package where the operation requires exactly one.
    val target get() = apps.single

    val capabilities get() = Backend.from(backend)

    val managed get() = capabilities == Backend.ECAPTURE && autoObserver

    val backendLabel get() = capabilities.label

    val title
        get() = "$backendLabel  ·  " + when {
            managed -> "eCapture 只读"
            !capabilities.controlsTraffic -> "手动订阅"
            https -> "HTTPS 抓包"
            else -> "HTTPS 加密透传"
        }

    val scope
        get() = when {
            !apps.all -> apps.summary
            capabilities.controlsTraffic || managed -> "全部应用（不含自身）"
            else -> "采集器上报范围"
        }
}

internal data class PreviewRef(val id: String, val messageIndex: Int = 0, val initialTab: Int = -1)

class CapApp : Application() {
    val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    val tasks = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs by lazy { getSharedPreferences("workspace", MODE_PRIVATE) }
    internal var appearance by mutableStateOf(Appearance.SYSTEM)
        private set
    internal var compactRows by mutableStateOf(false)
        private set
    internal var showRate by mutableStateOf(true)
        private set
    internal var floatingControls by mutableStateOf(false)
        private set
    internal var floatingControlsUnavailable by mutableStateOf(false)
    internal val shouldShowFloatingControls
        get() = debug && floatingControls && !floatingControlsUnavailable

    internal fun setAppearance(value: Appearance) {
        appearance = value
        prefs.edit { putString("appearance", value.name) }
    }

    internal fun configureFloatingControls(enabled: Boolean) {
        floatingControls = enabled
        floatingControlsUnavailable = false
        prefs.edit { putBoolean("floatingControls", enabled) }
    }

    internal fun setListDisplay(compact: Boolean = compactRows, rate: Boolean = showRate) {
        compactRows = compact
        showRate = rate
        prefs.edit {
            putBoolean("compactRows", compact)
            putBoolean("showRate", rate)
        }
    }

    private val scriptPrefs by lazy { getSharedPreferences("javascript", MODE_PRIVATE) }
    internal var scripts by mutableStateOf<List<UserScript>>(emptyList())
        private set

    internal val plugins = PluginManager(this)
    internal val protoLibrary = ProtoLibrary(this)
    internal val enabledScripts get() = scripts.filter { it.enabled }
    private var savedOrder by mutableStateOf<RewriteOrder>(emptyMap())
    internal val rewritePlan by derivedStateOf { RewritePlan(scripts, plugins.items, savedOrder) }
    internal val enabledExtensionCount get() = enabledScripts.size + plugins.enabled.size
    var mode by mutableStateOf("off")
    private var captureBackend by mutableStateOf("vpn")
    internal val collector by lazy { CollectorPackage(this) }
    internal val unpin by lazy { UnpinManager(this) }
    private var autoObserver by mutableStateOf(true)
    private var observerPort by mutableIntStateOf(28257)
    internal var skippedEvents by mutableIntStateOf(0)
    private var captureApps by mutableStateOf(CaptureApps.All)
    internal var appGroups by mutableStateOf<List<AppGroup>>(emptyList())
        private set

    internal fun saveAppGroups(groups: List<AppGroup>) {
        AppGroup.save(prefs, groups)
        appGroups = groups
    }
    private val certificateLock = Mutex()
    internal var certificate by mutableStateOf<CertificateStatus?>(null)
        private set

    val setup
        get() =
            Setup(
                backend = captureBackend,
                apps = captureApps,
                https = Backend.from(captureBackend).controlsTraffic && certificate?.usable() == true,
                observerPort = observerPort,
                autoObserver = autoObserver,
            )

    internal val remote = RemoteAccess(this)
    internal val recordings by lazy { RecordingStore(this) }
    internal var recordingOptions by mutableStateOf(RecordingOptions())
        private set

    internal fun setRecordingLimits(options: RecordingOptions) {
        require(options.budgetMiB in RecordingOptions.budgets && options.bodyKiB in RecordingOptions.bodies)
        recordingOptions = options
        prefs.edit {
            putInt("captureBudgetMiB", options.budgetMiB)
            putInt("captureBodyKiB", options.bodyKiB)
        }
    }

    internal var recordingStatus by mutableStateOf<RecordingStatus?>(null)

    internal var httpsPolicy by mutableStateOf(HttpsPolicy())
        private set

    internal fun updateHttpsPolicy(next: HttpsPolicy) {
        check(!busy) { "正在切换抓包方式" }
        val value = next.toJson()
        Bridge.invoke("validateTLS", "Config" to json("TLS" to value))
        httpsPolicy = next
        prefs.edit { putString("httpsPolicy", value.toString()) }
        if (debug && captureSetup.capabilities.controlsTraffic) Bridge.invoke("rules", "Config" to config(mode))
    }

    var started by mutableLongStateOf(0L)
    var stopped by mutableLongStateOf(0L)
    var captureSetup by mutableStateOf(Setup())
    var guardTarget by mutableStateOf("")
        private set
    var guardBackend by mutableStateOf("vpn")
        private set

    internal var rootCoverage by mutableStateOf<RootCoverage?>(null)
        private set
    // Capture and protection have independent target selections and lifetimes.
    private val rootPreviews = mutableStateMapOf<String, RootCheck>()
    private val previewLock = Mutex()

    private fun rootApps(next: String) =
        if (next == "guard") CaptureApps.forTarget(guardTarget) else setup.apps

    internal fun rootCheckFor(next: String): RootCheck? {
        if (targetBackend(next) != Backend.ROOT_PROXY || debug) return null
        val apps = rootApps(next)
        // A running guard owns the policy and chains. Do not probe against
        // them or tear them down until the user commits to switching.
        if (guarding && activeBackend == "tproxy") {
            return rootCoverage?.let { RootCheck(apps, coverage = it, fromGuard = true) }
        }
        return rootPreviews[next]?.takeIf { it.apps == apps }
    }

    internal fun checkRoot(next: String) {
        if (busy || debug || targetBackend(next) != Backend.ROOT_PROXY) return
        if (guarding && activeBackend == "tproxy") return
        if (rootCheckFor(next)?.checking == true) return
        val pending = RootCheck(rootApps(next))
        if (!pending.apps.ready) return
        rootPreviews[next] = pending
        tasks.launch {
            val result = try {
                val coverage = previewLock.withLock {
                    if (rootPreviews[next] !== pending) return@launch
                    withContext(Dispatchers.IO) {
                        RootProxy.open(this@CapApp).use { it.probe(this@CapApp, pending.apps) }
                    }
                }
                rootResult(pending.apps, coverage)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                pending.copy(issue = e.message?.takeIf { it.isNotBlank() } ?: "未能确认 Root 转发能力")
            }
            if (rootPreviews[next] === pending) rootPreviews[next] = result
        }
    }

    private fun rootResult(apps: CaptureApps, coverage: RootCoverage) =
        RootCheck(apps, coverage, network = rootNetwork(), checkedAt = android.os.SystemClock.elapsedRealtime())

    private val rootLock = Any()
    @Volatile internal var activeBackend: String = "vpn"
        private set
    @Volatile internal var activeTarget: String = ""
        private set
    @Volatile private var rootSession: AutoCloseable? = null

    internal fun attachBackend(session: AutoCloseable?, backend: String, target: String) {
        val old =
            synchronized(rootLock) {
                val prev = rootSession
                rootSession = session
                activeBackend = Backend.from(backend).id
                activeTarget = target
                if (prev !== session) prev else null
            }
        old?.close()
    }

    internal fun closeRootSession() {
        val prev =
            synchronized(rootLock) {
                val p = rootSession
                rootSession = null
                p
            }
        prev?.close()
    }

    internal fun hasRootSession(): Boolean = synchronized(rootLock) { rootSession != null }

    internal fun rootProxyAlive(): Boolean = synchronized(rootLock) { (rootSession as? RootProxy)?.alive == true }

    internal fun verifyRootProxy(): Boolean =
        synchronized(rootLock) { rootSession as? RootProxy }?.verifyHealthy() == true

    internal fun lookupRootUid(protocol: Int, local: String, lp: Int, remote: String, rp: Int): Int =
        synchronized(rootLock) { rootSession as? RootProxy }?.lookupUid(protocol, local, lp, remote, rp) ?: -1

    var resumeGuard by mutableStateOf(false)
    var restoreFailed by mutableStateOf(false)
    var sessionRules by mutableStateOf<List<Json>>(emptyList())
        private set

    var guardHits by mutableStateOf<List<Json>>(emptyList())
        private set

    private var guardRev = 0L
    val allRules
        get() = rules + sessionRules

    val guarding
        get() = mode == "guard"

    val reviewing
        get() = !debug && session.isNotEmpty() && rows.any { it.str("Session") == session }

    val currentSetup
        get() = if (debug || reviewing) captureSetup else setup

    var pendingAlerts by mutableStateOf(true)
    internal var ruleTab by mutableStateOf(RuleTab.BREAKPOINTS)
    internal var toolsTab by mutableStateOf(ToolsTab.BOX)
    internal var analysisTab by mutableStateOf(AnalysisTab.OVERVIEW)
    internal var timelineMode by mutableStateOf(false)
    internal var analysisSource by mutableStateOf("")
    internal var recentFeatures by mutableStateOf<List<Feature>>(emptyList())
    var guardTab by mutableIntStateOf(0)
    var messageRule by mutableStateOf<String?>(null)
    val replayDrafts = mutableStateMapOf<String, ReplayDraft>()
    internal val analysisSettings by lazy { AnalysisSettings(getSharedPreferences("analysis", MODE_PRIVATE)) }
    // The same session can be open in Capture and History at the same time.
    private data class ListKey(val session: String, val history: Boolean = false)
    private val listKey get() = ListKey(viewedSession, filterSession.isNotEmpty())
    private val filters = mutableStateMapOf<ListKey, RecordFilter>()
    private val categories = mutableStateMapOf<ListKey, Int>()
    val viewedSession
        get() = filterSession.ifBlank {
            when (tab) {
                WorkspaceTab.CAPTURE -> session
                WorkspaceTab.ANALYSIS -> analysisSource.ifBlank { session }
                else -> session.ifBlank { analysisSource }
            }
        }

    var filter: RecordFilter
        get() = filters[listKey] ?: RecordFilter()
        set(value) {
            filters[listKey] = value
        }

    var category: Int
        get() = categories[listKey] ?: 0
        set(value) {
            categories[listKey] = value
        }

    val viewedRows by derivedStateOf(structuralEqualityPolicy()) {
        val id = viewedSession
        rows.filter { it.str("Session") == id }
    }
    // Inline search augments summary matches. The advanced search remains an independent snapshot filter.
    internal var inlineSearch by mutableStateOf<Pair<String, TextResults>?>(null)
    internal val inlineResults get() = inlineSearch?.takeIf { (id, results) ->
        id == viewedSession && results.query.term == filter.effective.query.trim()
    }?.second

    internal val visibleSource by derivedStateOf(structuralEqualityPolicy()) {
        val retained = frozenIds?.takeIf { debug && filterSession.isEmpty() && viewedSession == session }
        if (retained == null) viewedRows else viewedRows.filter { it.str("ID") in retained }
    }
    private val selector = SnapshotSelector()

    internal fun analysis(source: List<Json>) = SnapshotAnalysis(rev, source)

    internal fun relations(source: Json) =
        analysis(rows.filter { it.str("Session") == source.str("Session") }).relations(source)

    // Use the exact summary revision the user can see, including a frozen
    // subset. A concurrent refresh may replace the native view before this
    // composition ends. Use the same rows for a stale revision or a legacy
    // local condition the native validator cannot represent.
    internal fun selectRows(
        source: List<Json>, criteria: RecordFilter, kind: Int = 0, scope: TargetScope = analysisSettings.scope,
        inlineHits: Set<String> = emptySet(), indexed: Map<Json, RowTags> = emptyMap(),
        nowMs: Long = System.currentTimeMillis(), preserveOrder: Boolean = false,
    ): List<Json> {
        if (source.isEmpty() || criteria == RecordFilter() && kind == 0) return source
        val session = if (preserveOrder) "" else viewedSession
        return try {
            selector.select(rev, session, source, criteria, kind, scope, nowMs, inlineHits, indexed,
                subset = preserveOrder || source !== viewedRows, preserveOrder = preserveOrder,
                tagVersion = plugins.tagIndex.version.takeIf { criteria.usesTags && indexed.isNotEmpty() })
        } catch (e: IllegalStateException) {
            if (e.message != "revision_conflict" && e.message != "invalid_argument") throw e
            criteria.select(source, kind, scope.matcher(), inlineHits, indexed, nowMs)
        }
    }

    val filteredRows by derivedStateOf(structuralEqualityPolicy()) {
        val criteria = filter.effective
        selectRows(visibleSource, criteria, category, analysisSettings.scope, inlineResults?.ids.orEmpty(),
            if (criteria.usesTags) plugins.tagIndex.results else emptyMap())
    }
    internal fun invalidateTagSearches() {
        filters.toMap().forEach { (key, filter) ->
            val text = filter.text ?: return@forEach
            if (text.query.scope == "tags" || text.hits.values.any { it.field == "tags" } ||
                text.query.scope == "all" && text.query.negative) {
                // Keep the criterion without widening a filtered export or retaining revoked text.
                filters[key] = filter.copy(text = TextResults(text.query, emptyMap(), 0, 0, stale = true))
            }
        }
    }

    val breakpointHistory by derivedStateOf(structuralEqualityPolicy()) {
        rows.filter { x -> x.str("Source") != JSON_SOURCE && !x.ticket() && x.hits().any { it.isBreakpoint() } }
    }

    var openQueue by mutableIntStateOf(0)
    internal val moments = mutableStateMapOf<String, List<CaptureMoment>>()
    internal val viewedMoments get() = moments[viewedSession].orEmpty()
    internal var capturePaused by mutableStateOf(false)
        private set
    internal val captureStatus get() = if (capturePaused) "抓包已暂停" else "抓包中"
    internal var frozenIds by mutableStateOf<Set<String>?>(null)
    internal var quickAction by mutableStateOf("")
    var confirmStop by mutableStateOf(false)
    var verifying by mutableStateOf<Json?>(null)
    var busy by mutableStateOf(false)
    var rules by mutableStateOf<List<Json>>(emptyList())
    var rows by mutableStateOf<List<Json>>(emptyList())
    var session by mutableStateOf("")
    var dropped by mutableIntStateOf(0)
    var tab by mutableStateOf(WorkspaceTab.CAPTURE)
    var message by mutableStateOf("")
    internal var preview by mutableStateOf(PreviewRef(""))
        private set
    internal var previewOrder by mutableStateOf<List<PreviewRef>>(emptyList())
        private set
    var selected: String
        get() = preview.id
        set(value) {
            previewOrder = emptyList()
            preview = PreviewRef(value)
        }

    internal fun previewInOrder(item: PreviewRef, order: List<PreviewRef>) {
        previewOrder = order
        preview = item
    }
    var filterSession by mutableStateOf("")
    internal var saved by mutableStateOf<List<Saved>>(emptyList())
        private set
    private val historyLock = Mutex()
    private var historyRev = 0L
    internal var historyError by mutableStateOf("")
        private set
    private val appLabels = ConcurrentHashMap<String, String>()
    private var rev = 0L
    val running
        get() = mode != "off"

    val debug
        get() = mode == "debug"

    val pending by derivedStateOf(structuralEqualityPolicy()) { rows.filter { it.ticket() } }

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
        appearance = Appearance.entries.find { it.name == prefs.getString("appearance", null) } ?: Appearance.SYSTEM
        compactRows = prefs.getBoolean("compactRows", false)
        showRate = prefs.getBoolean("showRate", true)
        floatingControls = prefs.getBoolean("floatingControls", false)
        val defaults = RecordingOptions()
        recordingOptions = RecordingOptions(
            prefs.getInt("captureBudgetMiB", defaults.budgetMiB).takeIf { it in RecordingOptions.budgets } ?: defaults.budgetMiB,
            prefs.getInt("captureBodyKiB", defaults.bodyKiB).takeIf { it in RecordingOptions.bodies } ?: defaults.bodyKiB,
        )
        rules = JSONArray(prefs.getString("rules", "[]")).objects()
        scripts = readScripts()
        savedOrder = readRewriteOrder()
        plugins.initialize()
        protoLibrary.update("list")
        unpin.initialize()
        pendingAlerts = prefs.getBoolean("pendingAlerts", true)
        captureApps = CaptureApps.read(prefs)
        appGroups = AppGroup.read(prefs)
        httpsPolicy = HttpsPolicy.read(prefs.getString("httpsPolicy", null))
        val savedBackend = Backend.from(prefs.getString("backend", "vpn")).id
        autoObserver = prefs.getBoolean("autoObserver", !prefs.contains("observerPort"))
        observerPort = prefs.getInt("observerPort", 28257)
        captureBackend = savedBackend
        if (
            prefs.contains("host") ||
                prefs.contains("https") ||
                prefs.getString("backend", "vpn") != savedBackend
        )
            prefs.edit {
                remove("host")
                remove("https")
                putString("backend", savedBackend)
            }
        // Freeze the old shared scope once. Changing the capture target must never widen guard.
        guardTarget = prefs.getString("guardTarget", prefs.getString("target", ""))!!
        if (!prefs.contains("guardTarget"))
            prefs.edit {
                putString("guardTarget", guardTarget)
                remove("protect")
            }
        work { reloadFiles() }
    }

    fun configureGuard(target: String) {
        check(!guarding && !resumeGuard && !busy)
        if (target != guardTarget) rootPreviews.remove("guard")
        guardTarget = target
        prefs.edit { putString("guardTarget", target) }
    }

    fun cachedLabel(id: String) = appLabels[id]

    fun label(id: String): String =
        when (id) {
            "" -> "全部应用"
            else ->
                appLabels.computeIfAbsent(id) {
                    runCatching {
                            packageManager
                                .getApplicationLabel(packageManager.getApplicationInfo(id, 0))
                                .toString()
                        }
                        .getOrDefault(id)
                }
        }

    fun configure(next: Setup) {
        val appsChanged = next.apps != captureApps
        if (next.backend != captureBackend || appsChanged) {
            if (next.backend != captureBackend) rootPreviews.clear() else rootPreviews.remove("debug")
            plugins.clearNetwork()
        }
        val backend = next.capabilities.id
        captureBackend = backend
        captureApps = next.apps
        observerPort = next.observerPort
        autoObserver = next.autoObserver
        prefs.edit {
            putString("backend", backend)
            next.apps.save(this)
            putInt("observerPort", observerPort)
            putBoolean("autoObserver", autoObserver)
        }
        if (unpin.config.enabled && unpin.config.followCaptureApps && (appsChanged || unpin.syncIssue.isNotBlank())) {
            work {
                if (certificate?.ca == null) refreshCertificate()
                val res = unpin.syncCaptureState(
                    ca = certificate?.ca,
                    captureApps = captureApps,
                    captureActive = debug && captureSetup.capabilities.controlsTraffic,
                    sessionId = session,
                )
                if (res.isSuccess) {
                    unpin.probeStatus(unpin.config.effectiveApps(captureApps).packages)
                }
            }
        }
    }

    internal suspend fun refreshUnpinStatus(captureAppsOverride: CaptureApps? = null) {
        val targetApps = captureAppsOverride ?: if (debug) captureSetup.apps else methodSetup.apps
        val effective = unpin.config.effectiveApps(targetApps)
        val probed = unpin.probeStatus(effective.packages)
        if (!unpin.config.enabled || probed.state != UnpinModuleState.READY) return
        if (!probed.configMatchesDesired(unpin.config, effective) || unpin.syncIssue.isNotBlank()) {
            if (certificate?.ca == null) refreshCertificate()
            val res = unpin.syncCaptureState(
                ca = certificate?.ca,
                captureApps = targetApps,
                captureActive = debug && captureSetup.capabilities.controlsTraffic,
                sessionId = session,
            )
            if (res.isSuccess) {
                unpin.probeStatus(effective.packages)
            }
        }
    }

    suspend fun refreshCertificate() {
        val status = certificateLock.withLock {
            val read = withContext(Dispatchers.IO) { CertificateStatus.read() }
            certificate = read
            read
        }
        if (unpin.config.enabled && status.ca != null) {
            unpin.syncRenewedCaIfNeeded(
                ca = status.ca,
                captureApps = if (debug) captureSetup.apps else setup.apps,
                captureActive = debug && captureSetup.capabilities.controlsTraffic,
                sessionId = session,
            )
        }
    }

    fun setAlerts(on: Boolean) {
        pendingAlerts = on
        prefs.edit { putBoolean("pendingAlerts", on) }
    }

    fun targetBackend(next: String): Backend =
        when {
            next == "guard" && (guarding || resumeGuard) -> Backend.from(guardBackend)
            next == "debug" && debug -> captureSetup.capabilities
            else -> setup.capabilities
        }

    fun config(next: String): Json {
        val capture = if (debug) captureSetup else setup
        val backend = targetBackend(next)
        val activeRules =
            when {
                !backend.controlsTraffic -> emptyList()
                next == "debug" -> rules.filter { it.isBreakpoint() } + sessionRules
                next == "guard" ->
                    rules.filter { it.str("Action") in listOf("allow", "block") && !it.deep() }
                else -> emptyList()
            }
        val unpinMac = if (next == "debug" && backend.controlsTraffic && capture.https) {
            unpin.currentEngineMac()
        } else null
        return json(
            "Mode" to next,
            "Recording" to if (next == "debug") recordings.config(recordingOptions) else null,
            "Backend" to backend.id,
            "ObserverPort" to capture.observerPort,
            "AutoObserver" to (next == "debug" && capture.managed),
            "Target" to if (next == "guard") guardTarget else capture.target,
            "Apps" to if (next == "debug") capture.apps.extra() else null,
            "HTTPS" to (next == "debug" && backend.controlsTraffic && capture.https),
            "UnpinMacKey" to unpinMac?.second,
            "UnpinMacGen" to unpinMac?.first,
            "TLS" to if (next == "debug" && backend.controlsTraffic) httpsPolicy.toJson() else null,
            "Rules" to JSONArray(activeRules),
            "RewriteOrder" to if (next == "debug" && backend.controlsTraffic) rewritePlan.order.toJson() else null,
            "Scripts" to JSONArray(
                if (next == "debug" && backend.controlsTraffic) enabledScripts.flatMap { it.stages() }.map { it.toJson() }
                else emptyList<Json>()
            ),
        )
    }

    internal fun readScripts(): List<UserScript> =
        JSONArray(scriptPrefs.getString("scripts", "[]")).objects().map { UserScript.from(it) }

    internal fun readRewriteOrder() = Json(scriptPrefs.getString("rewriteOrder", "{}")!!).rewriteOrder()

    internal fun moveRewrite(stage: RewriteStage, key: String, offset: Int) {
        if (busy || plugins.busy) return
        val keys = rewritePlan.order.getValue(stage).toMutableList()
        val from = keys.indexOf(key)
        if (from < 0 || from + offset !in keys.indices) return
        keys.add(from + offset, keys.removeAt(from))
        saveExtensions(rewritePlan.order + (stage to keys))
    }

    internal fun syncPluginOrder() {
        if (savedOrder != rewritePlan.order) saveExtensions(rewritePlan.order)
    }

    private fun saveExtensions(order: RewriteOrder, saveScripts: Boolean = false) {
        savedOrder = order
        scriptPrefs.edit {
            putString("rewriteOrder", order.toJson().toString())
            if (saveScripts) putString("scripts", JSONArray(scripts.map { it.toLocalJson() }).toString())
        }
        if (debug && captureSetup.capabilities.controlsTraffic)
            Bridge.invoke("rules", "Config" to config(mode))
    }

    internal fun updateScripts(next: List<UserScript>) {
        check(!busy) { "抓包方式正在切换，请稍后再试" }
        require(next.size <= MAX_SCRIPTS) { "改包和脚本合计最多保存 $MAX_SCRIPTS 项" }
        scripts = next
        // Never prune plugin positions while the on-disk catalog is still loading.
        saveExtensions(if (plugins.loaded) rewritePlan.order else savedOrder, saveScripts = true)
    }

    fun update(rule: Json, delete: Boolean = false) {
        val temporary = rule.has("CaptureSession")
        if (temporary && (!debug || !captureSetup.capabilities.controlsTraffic || rule.str("CaptureSession") != session)) {
            message = "抓包已结束，临时规则未保存"
            return
        }
        val list = (if (temporary) sessionRules else rules).toMutableList()
        val index = list.indexOfFirst { it.str("ID") == rule.str("ID") }
        when {
            index < 0 && (delete || rule.has("ID")) -> return
            index < 0 -> list.add(rule.put("ID", UUID.randomUUID().toString()))
            delete -> list.removeAt(index)
            else -> {
                if (rule.optBoolean("Enabled") != list[index].optBoolean("Enabled"))
                    rule.put("ChangedAt", System.currentTimeMillis())
                list[index] = rule
            }
        }
        if (temporary) sessionRules = list
        else {
            rules = list
            prefs.edit { putString("rules", JSONArray(rules).toString()) }
        }
        // Editing an unrelated collection must not reconfigure the running tunnel.
        if (running && debug == (temporary || rule.isBreakpoint()))
            Bridge.invoke("rules", "Config" to config(mode))
    }

    fun applicability(r: Json): String {
        val forCapture = r.isBreakpoint() || r.has("CaptureSession")
        val id = r.str("App")
        return when {
            !r.optBoolean("Enabled") -> "已停用"
            !forCapture && r.deep() -> "防护不可见 HTTP 字段"
            forCapture && !targetBackend("debug").controlsTraffic -> "旁路只读，断点不生效"
            forCapture && !methodSetup.apps.appliesTo(id) -> "不在应用范围"
            !forCapture && guardTarget.isNotEmpty() && id !in listOf("", guardTarget) -> "不在应用范围"
            forCapture && !debug -> "等待抓包"
            !forCapture && !guarding -> if (resumeGuard) "已暂停" else "等待开启防护"
            r.deep() && rootCoverage?.tcp == false ->
                if (captureSetup.https && !httpsPolicy.bypass) "仅可解析的 HTTP/3" else "TCP 直连，HTTPS 加密透传"
            r.deep() && (!captureSetup.https || httpsPolicy.bypass) -> "明文 HTTP/1.x 和 h2c"
            r.deep() && (captureSetup.capabilities == Backend.VPN || rootCoverage?.udp == true) -> "可解析的 HTTP/1.x、2、3"
            r.deep() -> "可解析的 HTTP/1.x 和 HTTP/2"
            r.str("Host").isNotEmpty() -> "仅已知域名"
            else -> "生效中"
        }
    }

    internal suspend fun updateUnpinConfig(next: UnpinConfig, captureApps: CaptureApps): Result<Unit> {
        if (next.enabled && certificate?.ca == null) refreshCertificate()
        val captureActive = debug && captureSetup.capabilities.controlsTraffic
        val wasEnabled = unpin.config.enabled
        val needNewMac = captureActive && next.enabled && (!wasEnabled || unpin.currentEngineMac() == null)
        val disabling = captureActive && !next.enabled && wasEnabled
        val layersChanged = next.enableNative != unpin.config.enableNative ||
            next.enableJava != unpin.config.enableJava ||
            next.enableFlutter != unpin.config.enableFlutter

        if (needNewMac) {
            unpin.rotateSessionMacKey()
        }

        val res = unpin.updateAndSync(
            next = next,
            ca = certificate?.ca,
            captureApps = captureApps,
            captureActive = captureActive,
            sessionId = session,
            bumpGeneration = layersChanged,
        )
        if (res.isFailure) {
            if (needNewMac) unpin.clearSessionMacKey()
            return res
        }

        if (captureActive) {
            if (needNewMac) {
                val mac = unpin.currentEngineMac()
                if (captureSetup.https && mac != null) {
                    withContext(Dispatchers.Default) {
                        Bridge.invoke(
                            "unpinMac",
                            "Config" to json("UnpinMacKey" to mac.second, "UnpinMacGen" to mac.first),
                        )
                    }
                }
            } else if (disabling) {
                unpin.clearSessionMacKey()
                if (captureSetup.https) {
                    withContext(Dispatchers.Default) {
                        Bridge.invoke("unpinMac", "Config" to json())
                    }
                }
            }
        } else if (!next.enabled) {
            unpin.clearSessionMacKey()
        }
        return res
    }

    fun start(next: String) {
        if (busy || next == mode) return
        busy = true
        tasks.launch {
            var preSyncedUnpin = false
            try {
                if (next == "debug") plugins.awaitReady()
                if (next == "debug" && setup.capabilities.controlsTraffic) {
                    refreshCertificate()
                    if (unpin.config.enabled) {
                        unpin.rotateSessionMacKey()
                        preSyncedUnpin = true
                        unpin.syncCaptureState(
                            ca = certificate?.ca,
                            captureApps = setup.apps,
                            captureActive = true,
                            sessionId = "",
                        )
                    }
                }
                startForegroundService(Intent(this@CapApp, CaptureService::class.java).setAction(next))
            } catch (ex: Exception) {
                if (preSyncedUnpin) {
                    runCatching { unpin.sendHeartbeat(active = false) }
                }
                busy = false
                message = ex.message ?: "启动失败"
            }
        }
    }

    // Only a successfully established capture replaces the session under inspection.
    fun activated(next: String, id: String, backend: String = setup.backend) {
        rootPreviews.remove("guard")
        rootCoverage = (rootSession as? RootProxy)?.coverage
        if (next == "debug") {
            resumeGuard = guarding
            capturePaused = false
            captureSetup = setup.copy(backend = Backend.from(backend).id)
            // The committed paths supersede any in-flight probe and remain useful after stop.
            rootCoverage?.let { rootPreviews["debug"] = rootResult(captureSetup.apps, it) }
            skippedEvents = 0
            started = System.currentTimeMillis()
            stopped = 0L
            session = id
            analysisSource = ""
            analysisTab = AnalysisTab.OVERVIEW
            timelineMode = false
            recordingStatus = Bridge.invoke("recordStatus").asRecordingStatus()?.takeIf { it.id == id }
            filterSession = ""
            dropped = 0
            if (captureSetup.capabilities.controlsTraffic && unpin.config.enabled) {
                work {
                    unpin.syncCaptureState(
                        ca = certificate?.ca,
                        captureApps = captureSetup.apps,
                        captureActive = true,
                        sessionId = id,
                    )
                }
            }
        } else {
            if (debug) endSession()
            guardBackend = Backend.from(backend).id
            resumeGuard = false
        }
        mode = next
        plugins.sessionChanged()
        work { refresh() }
    }

    private fun endSession() {
        confirmStop = false
        stopped = System.currentTimeMillis()
        capturePaused = false
        frozenIds = null
        floatingControlsUnavailable = false
        sessionRules = emptyList()
        if (unpin.config.enabled) {
            unpin.clearSessionMacKey()
            work { unpin.sendHeartbeat(active = false) }
        }
        val writing = recordingStatus?.id
        if (writing != null) work {
            do {
                val s = Bridge.invoke("recordStatus").asRecordingStatus() ?: return@work
                if (s.id != writing || recordingStatus?.id != writing) return@work
                recordingStatus = s
                if (!s.closing) break
                delay(250)
            } while (recordingStatus?.id == writing)
            reloadFiles()
        }
    }

    internal fun markMoment(label: String = ""): CaptureMoment? {
        if (!debug || busy) return null
        return runCatching {
            val m = Bridge.invoke("markMoment", "Session" to session, "Comment" to label).asMoment()
            moments[session] = moments[session].orEmpty() + m
            m
        }.onFailure { message = it.message.orEmpty() }.getOrNull()
    }

    internal fun toggleCapturePause(): Boolean {
        if (!debug || busy) return false
        val op = if (capturePaused) "resumeCapture" else "pauseCapture"
        return runCatching {
            capturePaused = Bridge.invoke(op, "Session" to session).getBoolean("CapturePaused")
        }.onFailure { message = it.message ?: "无法切换抓包状态" }.isSuccess
    }

    internal fun freezeList() {
        if (!debug || busy) return
        frozenIds = if (frozenIds != null) null else Bridge.invoke("captureView", "Session" to session).optJSONArray("IDs").strings()
    }

    internal fun clearView() {
        if (!debug || busy) return
        frozenIds = null
        val key = ListKey(session)
        filters[key] = (filters[key] ?: RecordFilter()).copy(since = System.currentTimeMillis(), until = 0, paused = false)
    }

    fun stopCapture() {
        if (!debug || busy) return
        if (resumeGuard) start("guard") else stop()
    }

    fun stop() {
        if (hasRootSession()) {
            busy = true
            tasks.launch {
                withContext(Dispatchers.IO) { closeRootSession() }
                if (running) stopService(Intent(this@CapApp, CaptureService::class.java))
                shutdown()
            }
            return
        }
        if (running) stopService(Intent(this, CaptureService::class.java))
        shutdown()
    }

    fun shutdown() {
        if (hasRootSession()) closeRootSession()
        rootPreviews.remove("guard")
        rootCoverage = null
        activeBackend = "vpn"
        activeTarget = ""
        Bridge.invoke("switch", "Config" to config("off"))
        if (debug) endSession()
        resumeGuard = false
        mode = "off"
        plugins.sessionChanged()
        busy = false
        work { refresh() }
    }

    private data class RowSnapshot(val rev: Long, val rows: List<Json>, val dropped: Int, val history: Long)

    suspend fun refresh() {
        // Pair the revision with its immutable row references before leaving the main thread.
        val since = rev
        val previous = rows
        val tags = plugins.tagIndex
        var tagVersion = tags.version
        val update = withContext(Dispatchers.Default) {
            val snapshot = Bridge.invoke("snapshot", "Rev" to since, "Action" to "query", "Since" to tags.version)
            tagVersion = snapshot.optLong("TagVersion", tags.version)
            if (!snapshot.has("Rev")) return@withContext null
            val byId = previous.associateByTo(HashMap()) { it.str("ID") }
            snapshot.getJSONArray("Rows").objects().forEach { byId[it.str("ID")] = it }
            val order = snapshot.getJSONArray("Order")
            val sorted = List(order.length()) { byId.getValue(order.getString(it)) }
            RowSnapshot(snapshot.getLong("Rev"), sorted, snapshot.optInt("CaptureDropped"), snapshot.optLong("HistoryRev"))
        }
        // Plugin storage may change without any traffic delta.
        if (tags === plugins.tagIndex && tags.version != tagVersion && plugins.loaded) plugins.refresh()
        if (update != null && update.rev > rev) {
            rev = update.rev
            rows = update.rows
            plugins.tagIndex.retain(rows)
            if (moments.isNotEmpty()) {
                val alive = rows.mapTo(hashSetOf(session)) { it.str("Session") }
                moments.keys.toList().filterNot { it in alive }.forEach { moments.remove(it) }
            }
            dropped = update.dropped
            // Don't retain drafts or search excerpts beyond their source records.
            if (replayDrafts.isNotEmpty() || filters.values.any { it.text != null } || inlineSearch != null) {
                val retained = rows.mapTo(hashSetOf()) { it.str("ID") }
                replayDrafts.values.filterNot { it.id in retained }.forEach { replayDrafts.remove(it.key) }
                val sessions = rows.mapTo(hashSetOf()) { it.str("Session") }
                inlineSearch?.let { (id, result) ->
                    if (id !in sessions) inlineSearch = null
                    else if (result.ids.any { it !in retained }) inlineSearch = id to result.retained(retained)
                }
                val unchanged by lazy {
                    val original = previous.toHashSet()
                    rows.asSequence().filter { it in original }.mapTo(hashSetOf()) { it.str("ID") }
                }
                filters.toMap().forEach { (key, f) ->
                    val result = f.text ?: return@forEach
                    val current = if (result.query.scope == "tags" || result.query.scope == "all" &&
                        (result.query.negative || result.hits.values.any { it.field == "tags" })) {
                        // A result is evidence about this version of the row only.
                        unchanged
                    } else retained
                    val live = if (key.session in sessions) result.retained(current) else null
                    if (live !== result) filters[key] = f.copy(text = live)
                }
            }
        }
        if (update != null && update.history > historyRev) {
            historyRev = update.history
            reloadFiles()
        }
        if (tab == WorkspaceTab.RULES && ruleTab == RuleTab.GUARD) {
            val log =
                withContext(Dispatchers.Default) { Bridge.invoke("guardHits", "Rev" to guardRev) }
            if (log.optLong("Rev") > guardRev) {
                guardRev = log.getLong("Rev")
                guardHits = log.getJSONArray("Hits").objects()
            }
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

    suspend fun replay(origin: Json, edit: Json) {
        val reply =
            withContext(Dispatchers.Default) {
                Bridge.invoke("replay", "Original" to origin, "Edit" to edit)
            }
        refresh()
        val id = origin.str("Session")
        if (viewedSession != id) filterSession = id
        selected = reply.str("ID")
    }

    internal suspend fun recheck(id: String) {
        val count = withContext(Dispatchers.Default) {
            Bridge.invoke("recheck", "Session" to id).getInt("Count")
        }
        refresh()
        message = "已提交 $count 条请求"
    }

    suspend fun markRecords(id: String, records: List<String>, highlight: String): Int {
        val changed = withContext(Dispatchers.Default) {
            Bridge.invoke("markRecords", "Session" to id, "IDs" to JSONArray(records),
                "Highlight" to highlight).getInt("Changed")
        }
        if (changed > 0) refresh()
        return changed
    }

    suspend fun annotate(row: Json, highlight: String, comment: String) {
        val id = row.str("Session")
        val record = row.str("ID")
        withContext(Dispatchers.IO) {
            Bridge.invoke("annotate", "Session" to id, "ID" to record,
                "Highlight" to highlight, "Comment" to comment)
        }
        if (inlineSearch?.first == id) inlineSearch = null
        if (row.str("Comment") != comment.trim()) {
            // Don't leave a deleted note visible in either list's search excerpts.
            for (key in listOf(ListKey(id), ListKey(id, history = true))) {
                val f = filters[key] ?: continue
                val result = f.text ?: continue
                if (result.hits[record]?.field == "comment")
                    filters[key] = f.copy(text = result.retained(result.hits.keys - record))
            }
        }
        refresh()
    }

    internal suspend fun reloadFiles() = historyLock.withLock {
        try {
            saved = recordings.list()
            historyError = ""
            if (!debug) saved.find { it.session == recordingStatus?.id }?.let { recordingStatus = it.status }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            historyError = e.message ?: "无法读取历史记录"
        }
    }

    internal fun storedStatus(id: String): RecordingStatus? =
        recordingStatus?.takeIf { it.id == id } ?: saved.find { it.session == id }?.status

    internal suspend fun loadSession(id: String) {
        if (debug && session == id || storedStatus(id)?.closing == true) return
        val file = saved.firstOrNull { it.session == id } ?: return
        if (file.count > 0 && rows.count { it.str("Session") == id } >= file.count) return
        val opened = recordings.read("recordOpen", id)
        val stored = opened.moments()
        if (stored.isNotEmpty()) moments[id] = stored
        if (opened.optBoolean("Partial")) message = "部分记录损坏，已打开可读取的内容"
        refresh()
    }

    fun open(id: String) = work {
        loadSession(id)
        openHistory(id)
    }

    private fun openHistory(id: String) {
        filterSession = id
        filters.remove(listKey)
        categories.remove(listKey)
        if (inlineSearch?.first == id) inlineSearch = null
        if (session.isEmpty()) analysisSource = id
    }

    internal fun imported(id: String, marks: List<CaptureMoment> = emptyList()) {
        if (marks.isNotEmpty()) moments[id] = marks
        tab = WorkspaceTab.HISTORY
        openHistory(id)
        selected = ""
    }

    internal fun showRecords(id: String, criteria: RecordFilter, kind: Int = 0) {
        if (id == session && filterSession != id) {
            filterSession = ""
            tab = WorkspaceTab.CAPTURE
        } else filterSession = id
        filter = criteria
        category = kind
    }

    internal fun newCapture() {
        if (debug || busy) return
        session = ""
        filterSession = ""
        analysisSource = ""
        tab = WorkspaceTab.CAPTURE
    }

    fun remove(id: String) = work {
        check(!(debug && session == id) && storedStatus(id)?.closing != true) { "请等待抓包和写入结束" }
        recordings.read("recordDelete", id)
        if (recordingStatus?.id == id) recordingStatus = null
        replayDrafts.values.filter { it.session == id }.forEach { replayDrafts.remove(it.key) }
        reloadFiles()
        for (key in listOf(ListKey(id), ListKey(id, history = true))) {
            filters.remove(key)
            categories.remove(key)
        }
        if (inlineSearch?.first == id) inlineSearch = null
        moments.remove(id)
        if (session == id) session = ""
        if (analysisSource == id) analysisSource = ""
        if (filterSession == id) filterSession = ""
        refresh()
    }
}
