package dev.axiomcap

import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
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
    // Keep picker results in Android for the duration of one call only.
    // The engine requests the descriptor after it verifies the entire file.
    private val exports = ConcurrentHashMap<String, Uri>()

    internal fun exportDocument(operation: String, uri: Uri, root: String, scope: String, request: Json): Json {
        check(exports.putIfAbsent(operation, uri) == null) { "busy" }
        return try {
            invoke("sessionExport", "Path" to root, "Token" to operation, "Action" to scope, "Read" to request)
        } finally {
            exports.remove(operation)
        }
    }

    @JvmStatic
    private fun openExport(operation: String): Int {
        val uri = exports[operation] ?: return -1
        return app.contentResolver.openFileDescriptor(uri, "wt")?.detachFd() ?: -1
    }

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
    private fun controlReady() {
        app.mainExecutor.execute { app.capture.takeRemote() }
    }

    @JvmStatic
    private fun remoteChanged() {
        app.mainExecutor.execute { app.tasks.launch { app.remote.refresh() } }
    }

    @JvmStatic
    private fun signRemote(keyHash: ByteArray, digest: ByteArray) = RemoteIdentity.sign(keyHash, digest)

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

    internal val scripts by derivedStateOf {
        workspace.config("extensions").getJSONArray("scripts").objects().map(UserScript::from)
    }

    internal val plugins = PluginManager(this)
    internal val protoLibrary = ProtoLibrary(this)
    internal val enabledScripts get() = scripts.filter { it.enabled }
    private val savedOrder by derivedStateOf { workspace.config("extensions").getJSONObject("rewriteOrder").rewriteOrder() }
    internal val rewritePlan by derivedStateOf { RewritePlan(scripts, plugins.items, savedOrder) }
    internal val enabledExtensionCount get() = enabledScripts.size + plugins.enabled.size
    var mode by mutableStateOf("off")
    private val captureBackend get() = workspace.config("backend").getString("backend")
    internal val collector by lazy { CollectorPackage(this) }
    internal val unpin by lazy { UnpinManager(this) }
    private var autoObserver by mutableStateOf(true)
    private var observerPort by mutableIntStateOf(28257)
    internal var skippedEvents by mutableIntStateOf(0)
    internal val workspace = WorkspaceSettings(this)
    private val captureApps get() = workspace.saved.apps
    internal val appGroups get() = workspace.saved.groups

    internal fun saveAppGroups(groups: List<AppGroup>, expected: String = workspace.saved.revision, done: (() -> Unit)? = null) =
        workspace.save(json("groups" to groups.groupsJson()), expected, done)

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

    internal val capture = CaptureCoordinator(this)
    internal val remote = RemoteAccess(this)
    internal val recordings by lazy { RecordingStore(this) }
    internal val recordingOptions get() = workspace.saved.limits
    private var activeLimits = RecordingOptions()

    internal fun setRecordingLimits(options: RecordingOptions, expected: String = workspace.saved.revision, done: (() -> Unit)? = null) =
        workspace.save(json("recording" to options.limits()), expected, done)

    internal var recordingStatus by mutableStateOf<RecordingStatus?>(null)

    internal val httpsPolicy by derivedStateOf {
        val policy = workspace.config("https").getJSONObject("httpsPolicy")
        HttpsPolicy(policy.getBoolean("Bypass"), policy.getJSONArray("Only").pluginStrings(), policy.getJSONArray("Exclude").pluginStrings())
    }

    internal fun updateHttpsPolicy(next: HttpsPolicy, expected: String = workspace.revision("https")) {
        check(!busy) { "正在切换抓包方式" }
        check(workspace.saveDomain("https", json("httpsPolicy" to next.toJson()), expected)) { message }
    }

    var started by mutableLongStateOf(0L)
    var stopped by mutableLongStateOf(0L)
    var captureSetup by mutableStateOf(Setup())
    var guardTarget by mutableStateOf("")
        private set
    internal val guardTargetValid get() = guardTarget != "!"
    var guardBackend by mutableStateOf("vpn")
        private set

    internal var rootCoverage by mutableStateOf<RootCoverage?>(null)
        private set
    // Capture and protection have independent target selections and lifetimes.
    private val rootPreviews = mutableStateMapOf<String, RootCheck>()
    private val previewLock = Mutex()

    private fun rootApps(next: String) =
        if (next != "guard") setup.apps
        else if (!guardTargetValid) CaptureApps(AppMode.INCLUDE, emptySet())
        else CaptureApps.forTarget(guardTarget)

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
    internal val analysisSettings by lazy { AnalysisSettings(this) }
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
    private val selector = SnapshotSelector(displayed = true)

    internal fun analysis(source: List<Json>) = SnapshotAnalysis(rev, source)

    internal fun relations(source: Json) =
        analysis(rows.filter { it.str("Session") == source.str("Session") }).relations(source)

    // Keep frozen subsets and the published revision together during a refresh.
    internal fun selectRows(
        source: List<Json>, criteria: RecordFilter, kind: Int = 0, scope: TargetScope = analysisSettings.scope,
        inlineHits: Set<String> = emptySet(), indexed: Map<Json, RowTags> = emptyMap(),
        nowMs: Long = System.currentTimeMillis(), preserveOrder: Boolean = false,
    ): List<Json> {
        if (source.isEmpty() || criteria == RecordFilter() && kind == 0) return source
        val session = if (preserveOrder) "" else viewedSession
        val version = plugins.tagIndex.version.takeIf { criteria.usesTags && indexed.isNotEmpty() }
        fun select(rows: List<Json>, filter: RecordFilter, tagVersion: Long?) =
            selector.select(rev, session, rows, filter, kind, scope, nowMs, inlineHits, indexed,
                subset = preserveOrder || rows !== viewedRows, preserveOrder = preserveOrder, tagVersion = tagVersion)
        return try {
            select(source, criteria, version)
        } catch (e: IllegalStateException) {
            when {
                // Older scopes may contain duplicate or no-longer-valid addresses.
                // Narrow the input locally, leaving all other predicates and ordering in Go.
                e.message == "invalid_argument" && criteria.inScope ->
                    select(source.filter(scope.matcher()), criteria.copy(inScope = false), null)
                // The plugin cache can advance before the displayed labels do.
                e.message == "revision_conflict" && version != null -> select(source, criteria, null)
                else -> throw e
            }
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
    internal var openRemote = false
    internal val moments = mutableStateMapOf<String, List<CaptureMoment>>()
    internal val viewedMoments get() = moments[viewedSession].orEmpty()
    internal var capturePaused by mutableStateOf(false)
    internal val captureStatus get() = if (capturePaused) "抓包已暂停" else "抓包中"
    internal var frozenIds by mutableStateOf<Set<String>?>(null)
    internal var quickAction by mutableStateOf("")
    var confirmStop by mutableStateOf(false)
    var verifying by mutableStateOf<Json?>(null)
    var busy by mutableStateOf(false)
    val rules by derivedStateOf { workspace.config("rules").getJSONArray("rules").objects() }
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
        guardTarget = workspace.load()
        plugins.initialize()
        protoLibrary.update("list")
        unpin.initialize()
        pendingAlerts = prefs.getBoolean("pendingAlerts", true)
        autoObserver = prefs.getBoolean("autoObserver", !prefs.contains("observerPort"))
        observerPort = prefs.getInt("observerPort", 28257)
        if (prefs.contains("host") || prefs.contains("https")) prefs.edit {
            remove("host")
            remove("https")
        }
        work { reloadFiles() }
    }

    fun configureGuard(target: String) {
        check(!guarding && !resumeGuard && !busy)
        CaptureApps.forTarget(target) // Never persist a malformed or self-referential guard.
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
        if (appsChanged) {
            workspace.save(json("target" to next.apps.selection()))
            if (captureApps != next.apps) return
        }
        if (next.backend != captureBackend && !workspace.saveDomain("backend", json("backend" to next.capabilities.id))) return
        observerPort = next.observerPort
        autoObserver = next.autoObserver
        prefs.edit {
            putInt("observerPort", observerPort)
            putBoolean("autoObserver", autoObserver)
        }
        if (!appsChanged && unpin.syncIssue.isNotBlank()) syncTarget()
    }

    internal fun backendChanged() {
        rootPreviews.clear()
        if (!debug) plugins.clearNetwork()
    }

    internal fun captureTargetChanged(remote: Boolean) {
        rootPreviews.remove("debug")
        if (!debug) plugins.clearNetwork()
        if (!remote && !debug) syncTarget()
    }

    private fun syncTarget() {
        if (unpin.config.enabled && unpin.config.followCaptureApps) {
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
        val runtime = if (backend.controlsTraffic && next in listOf("guard", "debug")) {
            Bridge.invoke("workspaceRuntime", "Action" to next, "Read" to json(
                "Temporary" to JSONArray(if (next == "debug") sessionRules else emptyList())))
        } else json()
        val unpinMac = if (next == "debug" && backend.controlsTraffic && capture.https) {
            unpin.currentEngineMac()
        } else null
        return json(
            "Mode" to next,
            "Recording" to if (next == "debug") recordings.config(if (debug) activeLimits else recordingOptions) else null,
            "Backend" to backend.id,
            "ObserverPort" to capture.observerPort,
            "AutoObserver" to (next == "debug" && capture.managed),
            "Target" to if (next == "guard") guardTarget else capture.target,
            "Apps" to if (next == "debug") capture.apps.extra() else null,
            "HTTPS" to (next == "debug" && backend.controlsTraffic && capture.https),
            "UnpinMacKey" to unpinMac?.second,
            "UnpinMacGen" to unpinMac?.first,
            "TLS" to runtime.optJSONObject("TLS"),
            "Rules" to (runtime.optJSONArray("Rules") ?: JSONArray()),
            "RewriteOrder" to runtime.optJSONObject("RewriteOrder"),
            "Scripts" to (runtime.optJSONArray("Scripts") ?: JSONArray()),
        )
    }

    internal fun readScripts(): List<UserScript> = workspace.readStored().getJSONObject("Domains")
        .getJSONObject("extensions").getJSONObject("config").getJSONArray("scripts").objects().map(UserScript::from)

    internal fun readRewriteOrder() = workspace.readStored().getJSONObject("Domains")
        .getJSONObject("extensions").getJSONObject("config").getJSONObject("rewriteOrder").rewriteOrder()

    internal fun moveRewrite(stage: RewriteStage, key: String, offset: Int) {
        if (busy || plugins.busy) return
        val keys = rewritePlan.order.getValue(stage).toMutableList()
        val from = keys.indexOf(key)
        if (from < 0 || from + offset !in keys.indices) return
        keys.add(from + offset, keys.removeAt(from))
        workspace.saveDomain("extensions", json("rewriteOrder" to (rewritePlan.order + (stage to keys)).toJson()))
    }

    internal fun syncPluginOrder() {
        if (plugins.loaded && savedOrder != rewritePlan.order)
            workspace.saveDomain("extensions", json("rewriteOrder" to rewritePlan.order.toJson()))
    }

    internal fun updateScripts(next: List<UserScript>, expected: String = workspace.revision("extensions")): Boolean {
        if (busy) {
            message = "抓包方式正在切换，请稍后再试"
            return false
        }
        return workspace.saveDomain("extensions", json("scripts" to JSONArray(next.map { it.toLocalJson() })), expected)
    }

    internal fun saveRules(next: List<Json>, expected: String = workspace.revision("rules")) =
        workspace.saveDomain("rules", json("rules" to JSONArray(next)), expected)

    fun update(rule: Json, delete: Boolean = false, expected: String = workspace.revision("rules")): Boolean {
        val temporary = rule.has("CaptureSession")
        if (temporary && (!debug || !captureSetup.capabilities.controlsTraffic || rule.str("CaptureSession") != session)) {
            message = "抓包已结束，临时规则未保存"
            return false
        }
        val list = (if (temporary) sessionRules else rules).toMutableList()
        val index = list.indexOfFirst { it.str("ID") == rule.str("ID") }
        when {
            index < 0 && (delete || rule.has("ID")) -> return false
            index < 0 -> list.add(rule.put("ID", UUID.randomUUID().toString()))
            delete -> list.removeAt(index)
            else -> {
                if (temporary && rule.optBoolean("Enabled") != list[index].optBoolean("Enabled"))
                    rule.put("ChangedAt", System.currentTimeMillis())
                list[index] = rule
            }
        }
        if (!temporary) return saveRules(list, expected)
        sessionRules = list
        Bridge.invoke("rules", "Config" to config(mode))
        return true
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

    fun start(next: String) = capture.start(next)

    // Only a successfully established capture replaces the session under inspection.
    fun activated(next: String, id: String, backend: String = setup.backend, applied: Setup = setup) {
        rootPreviews.remove("guard")
        rootCoverage = (rootSession as? RootProxy)?.coverage
        if (next == "debug") {
            resumeGuard = guarding
            capturePaused = false
            activeLimits = recordingOptions
            captureSetup = applied.copy(backend = Backend.from(backend).id)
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

    internal fun markMoment(label: String = "") = capture.mark(label)

    internal fun toggleCapturePause() = capture.togglePause()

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

    fun stopCapture(confirmed: Boolean = false) {
        if (debug) capture.stop(confirmed)
    }

    fun stop() {
        if (running) capture.stop(confirmed = true)
    }

    fun shutdown() = capture.shutdown()

    internal fun deactivated() {
        rootPreviews.remove("guard")
        rootCoverage = null
        activeBackend = "vpn"
        activeTarget = ""
        if (debug) endSession()
        resumeGuard = false
        mode = "off"
        plugins.sessionChanged()
        work { refresh() }
    }

    private data class RowSnapshot(val rev: Long, val rows: List<Json>, val dropped: Int, val history: Long)

    // Only one native delta may be awaiting publication on the main thread.
    private val refreshLock = Mutex()

    suspend fun refresh() {
        val history = refreshLock.withLock { mergeRows() }
        if (history > historyRev) {
            historyRev = history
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

    private suspend fun mergeRows(): Long {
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
                replayDrafts.values.filterNot { draft -> rows.any(draft::matches) }.forEach { replayDrafts.remove(it.key) }
                val sessions = rows.mapTo(hashSetOf()) { it.str("Session") }
                // A remote note change must not leave an old search excerpt visible.
                val editedNotes by lazy {
                    val old = previous.associateBy { it.str("ID") }
                    rows.mapNotNullTo(hashSetOf()) { row ->
                        val id = row.str("ID")
                        id.takeIf { old[id]?.str("Comment").orEmpty() != row.str("Comment") }
                    }
                }
                inlineSearch?.let { (id, result) ->
                    if (id !in sessions || result.ids.any { it in editedNotes }) inlineSearch = null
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
                    } else if (result.query.scope in listOf("comment", "all") && editedNotes.isNotEmpty()) {
                        retained - editedNotes
                    } else retained
                    val live = if (key.session in sessions) result.retained(current) else null
                    if (live !== result) filters[key] = f.copy(text = live)
                }
            }
        }
        return update?.history ?: 0L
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

    internal suspend fun replay(origin: Json, review: ReviewedReplay) {
        val reply =
            withContext(Dispatchers.Default) {
                replayReference(origin, review)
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

    suspend fun markRecords(id: String, records: List<Json>, highlight: String): Int {
        val changed = annotateSelection(id, records, highlight)
        if (changed > 0) refresh()
        return changed
    }

    suspend fun annotate(row: Json, highlight: String, comment: String) {
        val id = row.str("Session")
        val record = row.str("ID")
        annotateSelection(id, listOf(row), highlight, comment)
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

    fun remove(id: String, operation: String) = work {
        try {
            recordings.read("sessionDelete", id, "Token" to operation)
        } catch (e: IllegalStateException) {
            error(mutationMessage(e.message.orEmpty()))
        }
        forgetSession(id)
    }

    internal suspend fun forgetSession(id: String) {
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
        if (selected.isNotEmpty() && rows.none { it.str("ID") == selected }) selected = ""
    }
}
