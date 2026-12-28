package dev.axiomcap

import android.app.Application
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
        if (enabled && setup.capabilities == Backend.VPN) packetTarget = setup.target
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
        HttpsPolicy(policy.getBoolean("Bypass"), policy.getJSONArray("Only").pluginStrings(), policy.getJSONArray("Exclude").pluginStrings())
    }

    internal fun updateHttpsPolicy(next: HttpsPolicy, expected: String = workspace.revision("https")) {
        check(!busy) { "正在切换抓包方式" }
        check(workspace.saveDomain("https", json("httpsPolicy" to next.toJson()), expected)) { message }
    }

    var started by mutableLongStateOf(0L)
    var stopped by mutableLongStateOf(0L)
    var captureSetup by mutableStateOf(Setup())
    val guardTarget get() = workspace.config("guard").getString("guardTarget")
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

    val pendingAlerts get() = display.getBoolean("pendingAlerts")
    internal var ruleTab by mutableStateOf(RuleTab.BREAKPOINTS)
    internal var toolsTab by mutableStateOf(ToolsTab.BOX)
    internal var analysisTab by mutableStateOf(AnalysisTab.SITES)
    internal var timelineMode by mutableStateOf(true)
    internal var analysisSource by mutableStateOf("")
    internal var practice by mutableStateOf<PracticeSessions?>(null)
    internal var recentFeatures by mutableStateOf<List<Feature>>(emptyList())
    var guardTab by mutableIntStateOf(0)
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

    internal val personalSession
        get() = filterSession.ifBlank {
            when (tab) {
                WorkspaceTab.CAPTURE -> session
                WorkspaceTab.REPEATER -> repeater.active?.source?.session ?: repeater.workspace
                WorkspaceTab.ANALYSIS -> analysisSource.ifBlank { session }
                else -> session.ifBlank { analysisSource }
            }
        }

    val viewedSession get() = practice?.current?.id ?: personalSession
    internal val inspectionRows get() = practice?.rows ?: rows
    val viewedRows by derivedStateOf(structuralEqualityPolicy()) {
        practice?.let { return@derivedStateOf it.current.rows }
        val id = viewedSession
        rows.filter { it.str("Session") == id }
    }
    internal val inlineResults get() = recordLists.inlineResults

    internal val visibleSource by derivedStateOf(structuralEqualityPolicy()) {
        val retained = frozenIds?.takeIf { debug && filterSession.isEmpty() && viewedSession == session }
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
        selectRows(visibleSource, criteria, category, analysisSettings.scope, inlineResults?.ids.orEmpty(),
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
    internal val captureStatus get() = if (capturePaused) "抓包已暂停" else "抓包中"
    internal var frozenIds by mutableStateOf<Set<String>?>(null)
    internal var frozenThrough by mutableLongStateOf(0L)
        private set
    internal var frozenCount by mutableIntStateOf(0)
        private set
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
    internal var snapshotRevision by mutableLongStateOf(0L)
        private set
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
        workspace.load()
        plugins.initialize()
        protoLibrary.update("list")
        unpin.initialize()
        if (prefs.contains("host") || prefs.contains("https")) prefs.edit {
            remove("host")
            remove("https")
        }
        work { reloadFiles() }
    }

    fun configureGuard(target: String) {
        check(!guarding && !resumeGuard && !busy)
        CaptureApps.forTarget(target) // Never persist a malformed or self-referential guard.
        if (target != guardTarget) workspace.saveDomain("guard", json("guardTarget" to target))
    }

    internal fun guardTargetChanged() {
        rootPreviews.remove("guard")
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
        if (next.observerPort != observerPort || next.autoObserver != autoObserver) {
            if (!workspace.saveDomain("observer", json("observerPort" to next.observerPort, "autoObserver" to next.autoObserver))) return
        }
        if (!appsChanged && unpin.syncIssue.isNotBlank()) syncTarget()
    }

    internal fun backendChanged() {
        clearPacketOptions()
        rootPreviews.clear()
        if (!debug) plugins.clearNetwork()
    }

    internal fun captureTargetChanged(remote: Boolean) {
        clearPacketOptions()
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
        workspace.saveDomain("display", json("pendingAlerts" to on))
    }

    fun targetBackend(next: String): Backend =
        when {
            next == "guard" && (guarding || resumeGuard) -> Backend.from(guardBackend)
            next == "debug" && debug -> captureSetup.capabilities
            else -> setup.capabilities
        }

    fun config(next: String, capture: Setup = if (debug) captureSetup else setup): Json {
        val backend = if (next == "debug") capture.capabilities else targetBackend(next)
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

    // Only a successfully established capture replaces the session under inspection.
    fun activated(next: String, id: String, backend: String = setup.backend, applied: Setup = setup) {
        rootPreviews.remove("guard")
        rootCoverage = (rootSession as? RootProxy)?.coverage
        if (next == "debug") {
            resumeGuard = guarding
            clearPacketOptions()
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
            analysisTab = AnalysisTab.SITES
            timelineMode = true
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
        personalLists.reset(id, historyOnly = true)
        if (session.isEmpty()) analysisSource = id
        // The history screen clears its filter on Back. Keep the selected
        // session for the bottom Repeater tab even after that happens.
        repeater.openHistory(id)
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
        repeater.forget(id)
        prefs.edit { remove("sample.$id") }
        if (recordingStatus?.id == id) recordingStatus = null
        reloadFiles()
        personalLists.reset(id)
        moments.remove(id)
        if (session == id) session = ""
        if (analysisSource == id) analysisSource = ""
        if (filterSession == id) filterSession = ""
        refresh()
        if (selected.isNotEmpty() && rows.none { it.str("ID") == selected }) selected = ""
    }
}
