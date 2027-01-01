package dev.axiomcap

import android.app.Application
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.runtime.*
import androidx.core.content.edit
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray

internal data class PreviewRef(val id: String, val messageIndex: Int = 0, val initialTab: Int = -1)

class CapApp : Application() {
    val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    val tasks = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs by lazy { getSharedPreferences("workspace", MODE_PRIVATE) }

    private val display get() = workspace.config("display")
    internal val appearance get() = Appearance.valueOf(display.getString("appearance"))
    internal val compactRows get() = display.getBoolean("compactRows")
    internal val showRate get() = display.getBoolean("showRate")
    internal val floatingControls get() = display.getBoolean("floatingControls")
    internal var floatingControlsUnavailable by mutableStateOf(false)
    internal val shouldShowFloatingControls
        get() = debug && floatingControls && !floatingControlsUnavailable

    internal fun setAppearance(value: Appearance) {
        workspace.saveDomain("display", json("appearance" to value.name))
    }

    internal fun configureFloatingControls(enabled: Boolean) {
        workspace.saveDomain("display", json("floatingControls" to enabled))
    }

    internal fun setListDisplay(compact: Boolean = compactRows, rate: Boolean = showRate) {
        workspace.saveDomain("display", json("compactRows" to compact, "showRate" to rate))
    }

    internal val scripts by derivedStateOf {
        workspace.config("extensions").getJSONArray("scripts").objects().map(UserScript::from)
    }

    internal val plugins = PluginManager(this)
    internal val protoLibrary = ProtoLibrary(this)
    internal val enabledScripts get() = scripts.filter { it.enabled }
    private val savedOrder by derivedStateOf { workspace.config("extensions").getJSONObject("rewriteOrder").rewriteOrder() }
    internal val rewritePlan by derivedStateOf { RewritePlan(scripts, plugins.items, savedOrder) }
    var mode by mutableStateOf("off")
    private val captureBackend get() = workspace.config("backend").getString("backend")
    internal val collector by lazy { CollectorPackage(this) }
    internal val unpin by lazy { UnpinManager(this) }
    private val autoObserver get() = workspace.config("observer").getBoolean("autoObserver")
    private val observerPort get() = workspace.config("observer").getInt("observerPort")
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
    // The next local or remote start shares this one-shot choice. It never
    // moves to a different target or becomes a persistent workspace setting.
    internal var packetTarget by mutableStateOf("")
        private set
    internal var serverFirstPort by mutableStateOf("")

    internal fun setPacketRecording(enabled: Boolean) {
        if (debug || busy) return
        clearPacketOptions()
        if (enabled) packetTarget = setup.packetApp
    }

    private fun clearPacketOptions() {
        packetTarget = ""
        serverFirstPort = ""
    }

    internal fun setRecordingLimits(options: RecordingOptions, expected: String = workspace.saved.revision, done: (() -> Unit)? = null) =
        workspace.save(json("recording" to options.limits()), expected, done)

    internal var recordingStatus by mutableStateOf<RecordingStatus?>(null)

    internal val httpsPolicy by derivedStateOf {
        val policy = workspace.config("https").getJSONObject("httpsPolicy")
        HttpsPolicy(
            bypass = policy.getBoolean("Bypass"),
            only = policy.getJSONArray("Only").pluginStrings(),
            exclude = policy.getJSONArray("Exclude").pluginStrings(),
            autoBypass = policy.optBoolean("AutoBypass", true),
        )
    }

    internal fun updateHttpsPolicy(next: HttpsPolicy, expected: String = workspace.revision("https")) {
        check(!busy) { uiText(R.string.switching_capture_methods) }
        check(workspace.saveDomain("https", json("httpsPolicy" to next.toJson()), expected)) { message }
    }

    internal fun clearAutoBypass() {
        Bridge.invoke("clearAutoBypass")
    }

    var started by mutableLongStateOf(0L)
    var stopped by mutableLongStateOf(0L)
    var captureSetup by mutableStateOf(Setup())
    internal var rootCoverage by mutableStateOf<RootCoverage?>(null)
        private set
    internal var rootTraffic by mutableStateOf<RootTraffic?>(null)
    private var rootPreview by mutableStateOf<RootCheck?>(null)
    private val previewLock = Mutex()

    internal val rootCheck: RootCheck?
        get() = rootPreview?.takeIf { !debug && setup.capabilities == Backend.ROOT_PROXY && it.apps == setup.apps }

    internal fun checkRoot() {
        if (busy || debug || setup.capabilities != Backend.ROOT_PROXY || rootCheck?.checking == true) return
        val pending = RootCheck(setup.apps)
        if (!pending.apps.ready) return
        rootPreview = pending
        tasks.launch {
            val result = try {
                val coverage = previewLock.withLock {
                    if (rootPreview !== pending) return@launch
                    withContext(Dispatchers.IO) {
                        RootProxy.open(this@CapApp).use { it.probe(this@CapApp, pending.apps) }
                    }
                }
                rootResult(pending.apps, coverage)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                pending.copy(issue = e.message?.takeIf { it.isNotBlank() } ?: uiText(R.string.cant_confirm_root_forwarding_capability))
            }
            if (rootPreview === pending) rootPreview = result
        }
    }

    private fun rootResult(apps: CaptureApps, coverage: RootCoverage) =
        RootCheck(apps, coverage, networkNote = rootNetworkNote())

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

    internal fun checkRootProxy(): RootTraffic? =
        synchronized(rootLock) { rootSession as? RootProxy }?.checkHealth()

    internal fun updateRootLocalProxies(localProxies: List<LocalProxyEndpoint>): Boolean =
        synchronized(rootLock) { rootSession as? RootProxy }?.updateLocalProxies(localProxies) == true

    internal fun lookupRootUid(protocol: Int, local: String, lp: Int, remote: String, rp: Int): Int =
        synchronized(rootLock) { rootSession as? RootProxy }?.lookupUid(protocol, local, lp, remote, rp) ?: -1

    val reviewing
        get() = !debug && session.isNotEmpty() && rows.any { it.str("Session") == session }

    val currentSetup
        get() = if (debug || reviewing) captureSetup else setup

    val pendingAlerts get() = display.getBoolean("pendingAlerts")
    internal var ruleTab by mutableStateOf(RuleTab.BREAKPOINTS)
    internal var toolsTab by mutableStateOf(ToolsTab.BOX)
    internal val ruleGroups = RuleGroups(this)
    internal val book = SessionBook(this)
    internal var analysisTab: AnalysisTab
        get() = book.current.analysisTab
        set(value) { book.current.analysisTab = value }
    internal var timelineMode: Boolean
        get() = book.current.timeline
        set(value) { book.current.timeline = value }
    internal var practice by mutableStateOf<PracticeSessions?>(null)
    internal var recentFeatures by mutableStateOf<List<Feature>>(emptyList())
    var messageRule by mutableStateOf<String?>(null)
    internal val repeater = RepeaterState(this)
    private val personalSettings by lazy { AnalysisSettings(this) }
    internal val analysisSettings get() = practice?.settings ?: personalSettings
    internal val personalLists = RecordListState(this)
    internal var recordWindow by mutableStateOf<SessionWindow?>(null)
    internal val currentWindow get() = recordWindow?.takeIf { it.query.session == viewedSession && practice == null }
    internal val recordLists get() = practice?.lists ?: personalLists
    var filter: RecordFilter
        get() = recordLists.filter
        set(value) { recordLists.filter = value }
    var category: Int
        get() = recordLists.category
        set(value) { recordLists.category = value }

    internal val personalSession get() = book.id
    internal val browsingArchive get() = personalSession.isNotEmpty() && !book.viewingCapture

    val viewedSession get() = practice?.current?.id ?: personalSession
    internal val inspectionRows get() = practice?.rows ?: rows
    val viewedRows by derivedStateOf(structuralEqualityPolicy()) {
        practice?.let { return@derivedStateOf it.current.rows }
        val id = viewedSession
        rows.filter { it.str("Session") == id }
    }
    internal val inlineResults get() = recordLists.inlineResults

    internal val visibleSource by derivedStateOf(structuralEqualityPolicy()) {
        val retained = frozenIds?.takeIf { debug && viewedSession == session }
        if (retained == null) viewedRows else viewedRows.filter { it.str("ID") in retained }
    }
    internal fun analysis(source: List<Json>): SnapshotAnalysis {
        val id = source.firstOrNull()?.str("Session").orEmpty()
        val visit = practice?.takeIf { it.tokenFor(id) != null }
        return SnapshotAnalysis(visit?.revision ?: snapshotRevision, source)
    }

    internal fun relations(source: Json) =
        analysis(inspectionRows.filter { it.str("Session") == source.str("Session") }).relations(source)

    val filteredRows by derivedStateOf(structuralEqualityPolicy()) {
        val criteria = filter.effective
        selectRows(visibleSource, criteria, category, inlineResults?.ids.orEmpty(),
            if (criteria.usesTags) plugins.tagIndex.results else emptyMap())
    }

    val breakpointHistory by derivedStateOf(structuralEqualityPolicy()) {
        rows.filter { x -> x.str("Source") != JSON_SOURCE && !x.ticket() && x.hits().any { it.isBreakpoint() } }
    }

    var openQueue by mutableIntStateOf(0)
    internal var openRemote = false
    internal var openChecks = false
    internal val moments = mutableStateMapOf<String, List<CaptureMoment>>()
    internal val viewedMoments get() = practice?.moments ?: moments[viewedSession].orEmpty()
    internal var capturePaused by mutableStateOf(false)
    internal val captureStatus get() = if (capturePaused) uiText(R.string.capture_paused) else uiText(R.string.sessions_capturing)
    internal var frozenIds by mutableStateOf<Set<String>?>(null)
    internal var frozenThrough by mutableLongStateOf(0L)
        private set
    internal var frozenCount by mutableIntStateOf(0)
        private set
    internal var quickAction by mutableStateOf("")
    var confirmStop by mutableStateOf(false)
    var busy by mutableStateOf(false)
    val rules by derivedStateOf { workspace.config("rules").getJSONArray("rules").objects() }
    var rows by mutableStateOf<List<Json>>(emptyList())
    var session by mutableStateOf("")
    var dropped by mutableIntStateOf(0)
    private var selectedTab by mutableStateOf(WorkspaceTab.CAPTURE)
    var tab: WorkspaceTab
        get() = selectedTab
        set(value) {
            selectedTab = value
            if (value.inSession) book.current.page = value
        }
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
    internal var saved by mutableStateOf<List<Saved>>(emptyList())
        private set
    private val historyLock = Mutex()
    private var historyRev = 0L
    internal var historyError by mutableStateOf("")
        private set
    private val appLabels = ConcurrentHashMap<String, String>()
    internal var snapshotRevision by mutableLongStateOf(0L)
        private set
    val running
        get() = debug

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

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateLanguageResources(this)
    }

    override fun onCreate() {
        super.onCreate()
        updateLanguageResources(this)
        Bridge.app = this
        workspace.load()
        plugins.initialize()
        protoLibrary.update("list")
        unpin.initialize()
        if (prefs.contains("host") || prefs.contains("https")) prefs.edit {
            remove("host")
            remove("https")
        }
        work { reloadFiles(); book.restoreLast() }
    }

    fun cachedLabel(id: String) = appLabels[id]

    fun label(id: String): String =
        when (id) {
            "" -> uiText(R.string.all_apps)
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
        if (next.observerPort != observerPort || next.autoObserver != autoObserver) {
            if (!workspace.saveDomain("observer", json("observerPort" to next.observerPort, "autoObserver" to next.autoObserver))) return
        }
        if (!appsChanged && unpin.syncIssue.isNotBlank()) syncTarget()
    }

    internal fun backendChanged() {
        clearPacketOptions()
        rootPreview = null
        if (!debug) plugins.clearNetwork()
    }

    internal fun captureTargetChanged(remote: Boolean) {
        clearPacketOptions()
        rootPreview = null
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

    suspend fun refreshCertificate(syncUnpin: Boolean = true) {
        val status = certificateLock.withLock {
            val read = withContext(Dispatchers.IO) { CertificateStatus.read() }
            certificate = read
            read
        }
        if (syncUnpin && unpin.config.enabled && status.ca != null) {
            unpin.syncRenewedCaIfNeeded(
                ca = status.ca,
                captureApps = if (debug) captureSetup.apps else setup.apps,
                captureActive = debug && captureSetup.capabilities.controlsTraffic,
                sessionId = session,
            )
        }
    }

    fun setAlerts(on: Boolean) {
        workspace.saveDomain("display", json("pendingAlerts" to on))
    }

    fun config(next: String, capture: Setup = methodSetup): Json {
        require(next == "debug" || next == "off")
        val backend = capture.capabilities
        val runtime = if (backend.controlsTraffic && next == "debug") {
            Bridge.invoke("workspaceRuntime", "Action" to next)
        } else json()
        val unpinMac = if (next == "debug" && backend.controlsTraffic && capture.https) {
            unpin.currentEngineMac(capture.apps)
        } else null
        val useBundleShm = unpinMac != null &&
            unpin.config.bundleTransport == UnpinBundleTransport.SHM &&
            (unpin.status?.installedVersionCode ?: 0) >= UnpinManager.HARDENING_CONFIG_MIN_VERSION_CODE
        return json(
            "Mode" to next,
            "Recording" to if (next == "debug") recordings.config(if (debug) activeLimits else recordingOptions) else null,
            "Backend" to backend.id,
            "ObserverPort" to capture.observerPort,
            "AutoObserver" to (next == "debug" && capture.managed),
            "Target" to capture.target,
            "Apps" to if (next == "debug") capture.apps.extra() else null,
            "HTTPS" to (next == "debug" && backend.controlsTraffic && capture.https),
            "UnpinMacKey" to unpinMac?.second,
            "UnpinMacGen" to unpinMac?.first,
            "UpstreamPreconnect" to if (unpinMac != null) true else null,
            "UpstreamMirror" to if (unpinMac != null) true else null,
            "PreconnectIdleMs" to if (unpinMac != null) 30_000 else null,
            "BundleTransport" to if (useBundleShm) "shm" else if (unpinMac != null) "ext" else null,
            "BundleDir" to if (useBundleShm) unpin.bundleDirPath() else null,
            "TLS" to runtime.optJSONObject("TLS"),
            "Rules" to (runtime.optJSONArray("Rules") ?: JSONArray()),
            "RewriteOrder" to runtime.optJSONObject("RewriteOrder"),
            "Scripts" to (runtime.optJSONArray("Scripts") ?: JSONArray()),
        )
    }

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
            message = uiText(R.string.switching_capture_methods_try_again_shortly)
            return false
        }
        return workspace.saveDomain("extensions", json("scripts" to JSONArray(next.map { it.toLocalJson() })), expected)
    }

    internal fun saveRewrite(
        initial: UserScript, next: UserScript?, expected: String = workspace.revision("extensions"),
    ): Boolean {
        val entries = scripts.toMutableList()
        if (initial.id.isEmpty() && next != null) {
            if (entries.size >= MAX_SCRIPTS) {
                message = uiText(R.string.delete_rewrite_first, MAX_SCRIPTS)
                return false
            }
            entries.add(next)
        } else {
            val index = entries.indexOf(initial)
            if (index < 0) {
                message = uiText(R.string.rewrite_changed)
                return false
            }
            if (next == null) entries.removeAt(index) else entries[index] = next
        }
        return updateScripts(entries, expected)
    }

    internal fun saveRules(next: List<Json>, expected: String = workspace.revision("rules")) =
        workspace.saveDomain("rules", json("rules" to JSONArray(next)), expected)

    fun update(rule: Json, delete: Boolean = false, expected: String = workspace.revision("rules")): Boolean {
        val list = rules.toMutableList()
        val index = list.indexOfFirst { it.str("ID") == rule.str("ID") }
        when {
            index < 0 && (delete || rule.has("ID")) -> return false
            index < 0 -> list.add(rule.put("ID", UUID.randomUUID().toString()))
            delete -> list.removeAt(index)
            else -> list[index] = rule
        }
        return saveRules(list, expected)
    }

    fun applicability(r: Json): String {
        val id = r.str("App")
        return when {
            !r.optBoolean("Enabled") -> uiText(R.string.rulegroups_disabled)
            !methodSetup.capabilities.controlsTraffic -> uiText(R.string.passive_rules_unavailable)
            !methodSetup.apps.appliesTo(id) -> uiText(R.string.outside_app_scope)
            !debug -> uiText(R.string.waiting_for_capture)
            r.deep() && rootCoverage?.tcp == false ->
                if (captureSetup.https && !httpsPolicy.bypass) uiText(R.string.readable_http_only) else uiText(R.string.direct_tcp_encrypted_https_passthrough)
            r.deep() && (!captureSetup.https || httpsPolicy.bypass) -> uiText(R.string.plain_http_x_and_h2c)
            r.deep() && (captureSetup.capabilities == Backend.VPN || rootCoverage?.udp == true) -> uiText(R.string.readable_http_x_and)
            r.deep() -> uiText(R.string.readable_http_x_and_http)
            r.str("Host").isNotEmpty() -> uiText(R.string.known_domains_only)
            else -> uiText(R.string.store_active)
        }
    }

    internal suspend fun updateUnpinConfig(next: UnpinConfig, captureApps: CaptureApps): Result<Unit> {
        if (next.enabled && certificate?.ca == null) refreshCertificate()
        val captureActive = debug && captureSetup.capabilities.controlsTraffic
        val wasEffective = unpin.config.isEffectivelyEnabled(unpin.config.effectiveApps(captureApps))
        val nextEffective = next.isEffectivelyEnabled(next.effectiveApps(captureApps))
        val needNewMac = captureActive && nextEffective && (!wasEffective || unpin.currentEngineMac(captureApps) == null)
        val disabling = captureActive && !nextEffective && wasEffective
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
                val mac = unpin.currentEngineMac(captureApps)
                if (captureSetup.https && mac != null) {
                    val useBundleShm = next.bundleTransport == UnpinBundleTransport.SHM &&
                        (unpin.status?.installedVersionCode ?: 0) >= UnpinManager.HARDENING_CONFIG_MIN_VERSION_CODE
                    withContext(Dispatchers.Default) {
                        Bridge.invoke(
                            "unpinMac",
                            "Config" to json(
                                "UnpinMacKey" to mac.second,
                                "UnpinMacGen" to mac.first,
                                "BundleTransport" to if (useBundleShm) "shm" else "ext",
                                "BundleDir" to if (useBundleShm) unpin.bundleDirPath() else null,
                            ),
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
            } else if (captureSetup.https) {
                withContext(Dispatchers.Default) {
                    Bridge.invoke("clearAutoBypass")
                }
            }
        } else if (!nextEffective) {
            unpin.clearSessionMacKey()
        }
        return res
    }

    // Only a successfully established capture replaces the session under inspection.
    fun activated(id: String, backend: String = setup.backend, applied: Setup = setup,
        remoteStart: Boolean = false, unpinSynced: Boolean = false) {
        rootTraffic = null
        rootCoverage = (rootSession as? RootProxy)?.coverage
        clearPacketOptions()
        capturePaused = false
        activeLimits = recordingOptions
        captureSetup = applied.copy(backend = Backend.from(backend).id)
        // The committed paths supersede any in-flight probe and remain useful after stop.
        rootCoverage?.let { rootPreview = rootResult(captureSetup.apps, it) }
        skippedEvents = 0
        started = System.currentTimeMillis()
        stopped = 0L
        session = id
        recordingStatus = Bridge.invoke("recordStatus").asRecordingStatus()?.takeIf { it.id == id }
        book.started(id, remoteStart)
        dropped = 0
        if (!unpinSynced && captureSetup.capabilities.controlsTraffic && unpin.config.enabled) {
            work {
                unpin.syncCaptureState(
                    ca = certificate?.ca,
                    captureApps = captureSetup.apps,
                    captureActive = true,
                    sessionId = id,
                )
            }
        }
        mode = "debug"
        plugins.sessionChanged()
        work { refresh() }
    }

    private fun endSession() {
        confirmStop = false
        stopped = System.currentTimeMillis()
        capturePaused = false
        frozenIds = null
        floatingControlsUnavailable = false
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

    internal fun freezeList() {
        if (!debug || busy) return
        val snapshot = if (frozenIds == null) Bridge.invoke("captureView", "Session" to session) else null
        frozenThrough = snapshot?.optLong("Through") ?: 0L
        frozenCount = snapshot?.optInt("Count") ?: 0
        frozenIds = snapshot?.optJSONArray("IDs")?.strings()
    }

    internal fun clearView() {
        if (!debug || busy) return
        frozenIds = null
        personalLists.clearCapture(session)
    }

    fun stopCapture(confirmed: Boolean = false) {
        if (debug) capture.stop(confirmed)
    }

    fun stop() {
        if (running) capture.stop(confirmed = true)
    }

    internal fun deactivated() {
        rootTraffic = null
        rootCoverage = null
        activeBackend = "vpn"
        activeTarget = ""
        if (debug) endSession()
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
    }

    private suspend fun mergeRows(): Long {
        // Pair the revision with its immutable row references before leaving the main thread.
        val since = snapshotRevision
        val previous = rows
        val tags = plugins.personalTags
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
        if (tags === plugins.personalTags && tags.version != tagVersion && plugins.loaded) plugins.refresh()
        if (update != null && update.rev > snapshotRevision) {
            snapshotRevision = update.rev
            rows = update.rows
            plugins.personalTags.retain(rows)
            dropped = update.dropped
            personalLists.retain(previous, rows)
            repeater.retain(rows)
            book.bindTemporary()
        }
        return update?.history ?: 0L
    }

    fun work(job: suspend () -> Unit) {
        tasks.launch {
            try {
                job()
            } catch (ex: Exception) {
                message = ex.message ?: uiText(R.string.action_failed)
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
        if (viewedSession == id) selected = reply.str("ID")
    }

    internal suspend fun recheck(id: String) {
        val count = withContext(Dispatchers.Default) {
            Bridge.invoke("recheck", "Session" to id).getInt("Count")
        }
        refresh()
        message = uiText(R.string.requests_submitted, count)
    }

    suspend fun markRecords(id: String, records: List<Json>, highlight: String): Int {
        val visit = practice?.takeIf { it.tokenFor(id) != null }
        val changed = annotateSelection(id, records, highlight)
        if (changed > 0) {
            if (visit != null) visit.refresh() else refresh()
        }
        return changed
    }

    suspend fun annotate(row: Json, highlight: String, comment: String) {
        val id = row.str("Session")
        val visit = practice?.takeIf { it.tokenFor(id) != null }
        annotateSelection(id, listOf(row), highlight, comment)
        (visit?.lists ?: personalLists).clearInlineSearch(id)
        // Local and remote note edits share the same snapshot invalidation.
        if (visit != null) visit.refresh() else refresh()
    }

    internal suspend fun reloadFiles() = historyLock.withLock {
        try {
            saved = recordings.list()
            historyError = ""
            if (!debug) saved.find { it.session == recordingStatus?.id }?.let { recordingStatus = it.status }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            historyError = e.message ?: uiText(R.string.cant_read_history)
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
        if (opened.optBoolean("Partial")) message = uiText(R.string.damaged_records_skipped_showing_readable_content)
        refresh()
    }

    fun open(id: String) = work { book.open(id) }

    internal fun imported(id: String, marks: List<CaptureMoment> = emptyList()) {
        if (marks.isNotEmpty()) moments[id] = marks
        selected = ""
        book.select(id, WorkspaceTab.CAPTURE)
        book.watch(id)
    }

    internal fun showRecords(id: String, criteria: RecordFilter, kind: Int = 0) {
        fun applyFilter() {
            filter = criteria
            category = kind
        }
        if (id != personalSession) work { book.open(id, WorkspaceTab.CAPTURE, ::applyFilter) }
        else {
            tab = WorkspaceTab.CAPTURE
            applyFilter()
        }
    }

    internal fun newCapture() {
        if (debug || busy) return
        session = ""
        book.select("", WorkspaceTab.CAPTURE)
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
        repeater.forget(id)
        prefs.edit { remove("sample.$id") }
        if (recordingStatus?.id == id) recordingStatus = null
        reloadFiles()
        personalLists.reset(id)
        moments.remove(id)
        book.forget(id)
        if (session == id) session = ""
        refresh()
        if (selected.isNotEmpty() && rows.none { it.str("ID") == selected }) selected = ""
    }
}
