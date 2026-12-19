package dev.axiomcap

import android.app.Application
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.runtime.*
import androidx.core.content.edit
import java.io.File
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

    @JvmStatic private fun signCertificate(digest: ByteArray) = DebugCa.signDigest(digest)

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
    val target: String = "",
    val https: Boolean = false,
    val observerPort: Int = 28257,
    val autoObserver: Boolean = true,
) {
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
        get() = target.ifBlank {
            if (capabilities.controlsTraffic || managed) "全部应用（不含自身）" else "采集器上报范围"
        }
}

data class SavedMeta(
    val startAt: Long = 0L,
    val endAt: Long = 0L,
    val count: Int = 0,
    val appId: String = "",
    val source: String = "",
    val offlineTitle: String = "",
    val apps: Set<String> = emptySet(),
    val primaryApps: Set<String> = emptySet(),
    val hosts: Set<String> = emptySet(),
    val ips: Set<String> = emptySet(),
    val replays: Int = 0,
    val modified: Int = 0,
    val blocked: Int = 0,
    val hits: Int = 0,
    val annotations: Int = 0,
) {
    fun toJson(fileSize: Long, lastModified: Long) =
        json(
            "FileSize" to fileSize,
            "LastModified" to lastModified,
            "StartAt" to startAt,
            "EndAt" to endAt,
            "Count" to count,
            "App" to appId,
            "Source" to source,
            "OfflineTitle" to offlineTitle,
            "Apps" to JSONArray(apps.toList()),
            "PrimaryApps" to JSONArray(primaryApps.toList()),
            "Hosts" to JSONArray(hosts.toList()),
            "IPs" to JSONArray(ips.toList()),
            "Replays" to replays,
            "Modified" to modified,
            "Blocked" to blocked,
            "Hits" to hits,
            "Annotations" to annotations,
        )

    companion object {
        fun fromJson(j: Json) =
            SavedMeta(
                startAt = j.optLong("StartAt"),
                endAt = j.optLong("EndAt"),
                count = j.optInt("Count"),
                appId = j.str("App"),
                source = j.str("Source"),
                offlineTitle = j.str("OfflineTitle"),
                apps = j.optJSONArray("Apps").strings(),
                primaryApps = j.optJSONArray("PrimaryApps").strings(),
                hosts = j.optJSONArray("Hosts").strings(),
                ips = j.optJSONArray("IPs").strings(),
                replays = j.optInt("Replays"),
                modified = j.optInt("Modified"),
                blocked = j.optInt("Blocked"),
                hits = j.optInt("Hits"),
                annotations = j.optInt("Annotations"),
            )
    }
}

data class Saved(
    val session: String,
    val time: Long,
    val count: Int,
    val file: File,
    val meta: SavedMeta? = null,
)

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
    internal val enabledScripts get() = scripts.filter { it.enabled }
    private var savedOrder by mutableStateOf<RewriteOrder>(emptyMap())
    internal val rewritePlan by derivedStateOf { RewritePlan(scripts, plugins.items, savedOrder) }
    internal val enabledExtensionCount get() = enabledScripts.size + plugins.enabled.size
    var mode by mutableStateOf("off")
    private var captureBackend by mutableStateOf("vpn")
    internal val collector by lazy { CollectorPackage(this) }
    private var autoObserver by mutableStateOf(true)
    private var observerPort by mutableIntStateOf(28257)
    internal var skippedEvents by mutableIntStateOf(0)
    private var captureTarget by mutableStateOf("")
    private val certificateLock = Mutex()
    internal var certificate by mutableStateOf<CertificateStatus?>(null)
        private set

    val setup
        get() =
            Setup(
                backend = captureBackend,
                target = captureTarget,
                https = Backend.from(captureBackend).controlsTraffic && certificate?.usable() == true,
                observerPort = observerPort,
                autoObserver = autoObserver,
            )

    internal val recordings by lazy { RecordingStore(this) }
    internal var recordingOptions by mutableStateOf<RecordingOptions?>(null)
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

    val dirtySessions = mutableStateListOf<String>()
    private val changes = mutableMapOf<String, Long>()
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
    private val filters = mutableStateMapOf<String, RecordFilter>()
    private val categories = mutableStateMapOf<String, Int>()
    val viewedSession
        get() = filterSession.ifBlank {
            when (tab) {
                WorkspaceTab.CAPTURE -> session
                WorkspaceTab.ANALYSIS -> analysisSource.ifBlank { session }
                else -> session.ifBlank { analysisSource }
            }
        }

    var filter: RecordFilter
        get() = filters[viewedSession] ?: RecordFilter()
        set(value) {
            filters[viewedSession] = value
        }

    var category: Int
        get() = categories[viewedSession] ?: 0
        set(value) {
            categories[viewedSession] = value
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
        val retained = frozenIds?.takeIf { debug && viewedSession == session }
        if (retained == null) viewedRows else viewedRows.filter { it.str("ID") in retained }
    }
    val filteredRows by derivedStateOf(structuralEqualityPolicy()) {
        val criteria = filter.effective
        criteria.select(visibleSource, category, analysisSettings.scope.matcher(), inlineResults?.ids.orEmpty(),
            if (criteria.usesTags) plugins.tagIndex.results else emptyMap())
    }
    internal fun invalidateTagSearches() {
        filters.toMap().forEach { (id, filter) ->
            val text = filter.text ?: return@forEach
            if (text.query.scope == "tags" || text.hits.values.any { it.field == "tags" } ||
                text.query.scope == "all" && text.query.negative) {
                // Keep the criterion without widening a filtered export or retaining revoked text.
                filters[id] = filter.copy(text = TextResults(text.query, emptyMap(), 0, 0, stale = true))
            }
        }
    }

    val breakpointHistory by derivedStateOf(structuralEqualityPolicy()) {
        rows.filter { x -> !x.ticket() && x.hits().any { it.isBreakpoint() } }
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
    var saved by mutableStateOf<List<Saved>>(emptyList())
    private val indexLock = Any()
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
        rules = JSONArray(prefs.getString("rules", "[]")).objects()
        scripts = readScripts()
        savedOrder = readRewriteOrder()
        plugins.initialize()
        pendingAlerts = prefs.getBoolean("pendingAlerts", true)
        captureTarget = prefs.getString("target", "")!!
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
        guardTarget = prefs.getString("guardTarget", captureTarget)!!
        if (!prefs.contains("guardTarget"))
            prefs.edit {
                putString("guardTarget", guardTarget)
                remove("protect")
            }
        reloadFiles()
    }

    fun configureGuard(target: String) {
        check(!guarding && !resumeGuard && !busy)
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
        if (next.backend != captureBackend || next.target != captureTarget) {
            plugins.clearNetwork()
            if (!debug) recordingOptions = null
        }
        val backend = next.capabilities.id
        captureBackend = backend
        captureTarget = next.target
        observerPort = next.observerPort
        autoObserver = next.autoObserver
        prefs.edit {
            putString("backend", backend)
            putString("target", next.target)
            putInt("observerPort", observerPort)
            putBoolean("autoObserver", autoObserver)
        }
    }

    suspend fun refreshCertificate() {
        certificateLock.withLock {
            certificate = withContext(Dispatchers.IO) { CertificateStatus.read() }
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
        return json(
            "Mode" to next,
            "Backend" to backend.id,
            "ObserverPort" to capture.observerPort,
            "AutoObserver" to (next == "debug" && capture.managed),
            "Target" to if (next == "guard") guardTarget else capture.target,
            "HTTPS" to (next == "debug" && backend.controlsTraffic && capture.https),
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
        val target = if (forCapture) setup.target else guardTarget
        return when {
            !r.optBoolean("Enabled") -> "已停用"
            !forCapture && r.deep() -> "防护不可见 HTTP 字段"
            forCapture && !targetBackend("debug").controlsTraffic -> "旁路只读，断点不生效"
            target.isNotEmpty() && r.str("App") !in listOf("", target) -> "不在应用范围"
            forCapture && !debug -> "等待抓包"
            !forCapture && !guarding -> if (resumeGuard) "已暂停" else "等待开启防护"
            r.deep() && !captureSetup.https -> "明文 HTTP/1.x 和 h2c"
            r.deep() && (captureSetup.capabilities == Backend.VPN || rootCoverage?.udp == true) -> "可解析的 HTTP/1.x、2、3"
            r.deep() -> "可解析的 HTTP/1.x 和 HTTP/2"
            r.str("Host").isNotEmpty() -> "仅已知域名"
            else -> "生效中"
        }
    }

    fun start(next: String) {
        if (busy || next == mode) return
        busy = true
        tasks.launch {
            try {
                if (next == "debug") plugins.awaitReady()
                if (next == "debug" && setup.capabilities.controlsTraffic) refreshCertificate()
                startForegroundService(Intent(this@CapApp, CaptureService::class.java).setAction(next))
            } catch (ex: Exception) {
                busy = false
                message = ex.message ?: "启动失败"
            }
        }
    }

    // Only a successfully established capture replaces the session under inspection.
    fun activated(next: String, id: String, backend: String = setup.backend) {
        rootCoverage = (rootSession as? RootProxy)?.coverage
        if (next == "debug") {
            resumeGuard = guarding
            capturePaused = false
            captureSetup = setup.copy(backend = Backend.from(backend).id)
            skippedEvents = 0
            started = System.currentTimeMillis()
            stopped = 0L
            session = id
            analysisSource = ""
            analysisTab = AnalysisTab.OVERVIEW
            timelineMode = false
            recordingStatus = if (recordingOptions == null) null else Bridge.invoke("recordStatus").asRecordingStatus()
            recordingOptions = null
            filterSession = ""
            dropped = 0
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
        val writing = recordingStatus?.id
        if (writing != null) work {
            do {
                val s = Bridge.invoke("recordStatus").asRecordingStatus() ?: return@work
                if (s.id != writing || recordingStatus?.id != writing) return@work
                recordingStatus = s
                if (!s.closing) break
                delay(250)
            } while (recordingStatus?.id == writing)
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
        filters[session] = (filters[session] ?: RecordFilter()).copy(since = System.currentTimeMillis(), until = 0, paused = false)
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

    private data class RowSnapshot(val rev: Long, val rows: List<Json>, val dropped: Int)

    suspend fun refresh() {
        // Pair the revision with its immutable row references before leaving the main thread.
        val since = rev
        val previous = rows
        val update = withContext(Dispatchers.Default) {
            val snapshot = Bridge.invoke("snapshot", "Rev" to since)
            if (!snapshot.has("Rev")) return@withContext null
            val byId = previous.associateByTo(HashMap()) { it.str("ID") }
            snapshot.getJSONArray("Rows").objects().forEach { byId[it.str("ID")] = it }
            val order = snapshot.getJSONArray("Order")
            val sorted = List(order.length()) { byId.getValue(order.getString(it)) }
                .sortedByDescending { it.optLong("At") }
            RowSnapshot(snapshot.getLong("Rev"), sorted, snapshot.optInt("CaptureDropped"))
        }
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
                filters.toMap().forEach { (id, f) ->
                    val result = f.text ?: return@forEach
                    val live = if (id in sessions) result.retained(retained) else null
                    if (live !== result) filters[id] = f.copy(text = live)
                }
            }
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
        markChanged(id)
        if (viewedSession != id) filterSession = id
        selected = reply.str("ID")
    }

    private fun markChanged(id: String) {
        changes[id] = (changes[id] ?: 0L) + 1
        if (id !in dirtySessions) dirtySessions.add(id)
    }

    internal suspend fun recheck(id: String) {
        val count = withContext(Dispatchers.Default) {
            Bridge.invoke("recheck", "Session" to id).getInt("Count")
        }
        markChanged(id)
        refresh()
        message = "已提交 $count 条请求"
    }

    suspend fun markRecords(id: String, records: List<String>, highlight: String): Int {
        val changed = withContext(Dispatchers.Default) {
            Bridge.invoke("markRecords", "Session" to id, "IDs" to JSONArray(records),
                "Highlight" to highlight).getInt("Changed")
        }
        if (changed > 0) {
            markChanged(id)
            refresh()
        }
        return changed
    }

    suspend fun annotate(row: Json, highlight: String, comment: String) {
        val id = row.str("Session")
        val record = row.str("ID")
        Bridge.invoke(
            "annotate",
            "Session" to id,
            "ID" to record,
            "Highlight" to highlight,
            "Comment" to comment,
        )
        if (inlineSearch?.first == id) inlineSearch = null
        val f = filters[id]
        val result = f?.text
        if (result?.hits?.get(record)?.field == "comment" && row.str("Comment") != comment.trim()) {
            // Don't leave a deleted note visible in a point-in-time search excerpt.
            filters[id] = f.copy(text = result.retained(result.hits.keys - record))
        }
        markChanged(id)
        refresh()
    }

    private fun readIndex(): Json =
        runCatching { Json(prefs.getString("saved_index", "{}") ?: "{}") }.getOrElse { Json() }

    private fun writeIndex(index: Json, sync: Boolean = false) {
        prefs.edit(commit = sync) { putString("saved_index", index.toString()) }
    }

    fun reloadFiles() {
        val index = synchronized(indexLock) { readIndex() }
        val existing = mutableSetOf<String>()
        val missing = mutableListOf<File>()
        val list =
            filesDir
                .listFiles()
                .orEmpty()
                .mapNotNull {
                    if (it.extension != "json") return@mapNotNull null
                    val p = it.nameWithoutExtension.split("_")
                    val time = p.getOrNull(1)?.toLongOrNull()
                    val count = p.getOrNull(2)?.toIntOrNull()
                    if (p.size != 3 || time == null || count == null) return@mapNotNull null
                    existing.add(it.name)
                    val cached =
                        index
                            .optJSONObject(it.name)
                            ?.takeIf { e ->
                                e.optLong("FileSize") == it.length() &&
                                    e.optLong("LastModified") == it.lastModified()
                            }
                            ?.let { e -> SavedMeta.fromJson(e) }
                    if (cached == null) missing.add(it)
                    Saved(p[0], time, count, it, cached)
                }
                .sortedByDescending { it.time }
        saved = list
        synchronized(indexLock) {
            val stale = index.keys().asSequence().filter { it !in existing }.toList()
            if (stale.isNotEmpty()) {
                stale.forEach { index.remove(it) }
                writeIndex(index)
            }
        }
        if (missing.isNotEmpty()) {
            tasks.launch {
                val loaded =
                    withContext(Dispatchers.IO) {
                        val scanned = mutableMapOf<String, SavedMeta>()
                        for (file in missing) {
                            if (!file.exists()) continue
                            val size = file.length()
                            val mtime = file.lastModified()
                            runCatching { Bridge.invoke("meta", "Path" to file.path) }
                                .onSuccess { reply ->
                                    val meta = SavedMeta.fromJson(reply)
                                    scanned[file.name] = meta
                                    synchronized(indexLock) {
                                        val next = readIndex()
                                        next.put(file.name, meta.toJson(size, mtime))
                                        writeIndex(next, sync = true)
                                    }
                                }
                        }
                        scanned
                    }
                if (loaded.isNotEmpty()) {
                    saved =
                        saved.map { item ->
                            val meta = loaded[item.file.name]
                            if (meta != null && item.meta == null) item.copy(meta = meta) else item
                        }
                }
            }
        }
    }

    suspend fun archive(id: String): ByteArray =
        withContext(Dispatchers.IO) {
            val data = Bridge.bytes("archive", "Session" to id)
            if (data.size < 512) {
                val obj = Json(String(data))
                if (obj.has("Error")) error(obj.str("Error"))
                check(obj.getJSONArray("Rows").length() > 0) { "没有可保存的记录" }
            }
            data
        }

    suspend fun save(id: String) {
        val group = rows.filter { it.str("Session") == id }
        check(group.isNotEmpty()) { "没有可保存的记录" }
        val version = changes[id]
        val previous = saved.firstOrNull { it.session == id }
        withContext(Dispatchers.IO) {
            val tmp = File(filesDir, ".tmp_${id}_${UUID.randomUUID()}")
            try {
                val reply =
                    Bridge.invoke(
                        "archive",
                        "Session" to id,
                        "Path" to (previous?.file?.path ?: ""),
                        "Out" to tmp.path,
                    )
                val meta = SavedMeta.fromJson(reply)
                val file = File(filesDir, "${id}_${meta.startAt}_${meta.count}.json")
                check(tmp.renameTo(file)) { "保存存档失败" }
                if (previous != null && previous.file != file) previous.file.delete()
                synchronized(indexLock) {
                    val index = readIndex()
                    if (previous != null && previous.file != file) index.remove(previous.file.name)
                    index.put(file.name, meta.toJson(file.length(), file.lastModified()))
                    writeIndex(index, sync = true)
                }
            } catch (e: Exception) {
                tmp.delete()
                throw e
            }
        }
        reloadFiles()
        if (changes[id] == version) dirtySessions.remove(id)
        message = "已保存到应用私有目录"
    }

    internal suspend fun loadSession(id: String) {
        saved
            .firstOrNull { it.session == id }
            ?.let {
                val stored = withContext(Dispatchers.IO) { Bridge.invoke("open", "Path" to it.file.path).moments() }
                if (stored.isNotEmpty() && id !in moments) moments[id] = stored
                refresh()
            }
    }

    fun open(id: String) = work {
        loadSession(id)
        filterSession = id
        if (session.isEmpty()) analysisSource = id
    }

    internal fun imported(id: String, record: String = "") {
        tab = WorkspaceTab.HISTORY
        filterSession = id
        if (session.isEmpty()) analysisSource = id
        filter = RecordFilter()
        category = 0
        selected = record
    }

    internal fun showRecords(id: String, criteria: RecordFilter, kind: Int = 0) {
        if (id == session) {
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
        Bridge.invoke("delete", "Session" to id)
        replayDrafts.values.filter { it.session == id }.forEach { replayDrafts.remove(it.key) }
        saved.firstOrNull { it.session == id }?.let { check(it.file.delete()) { "文件删除失败" } }
        reloadFiles()
        filters.remove(id)
        if (inlineSearch?.first == id) inlineSearch = null
        moments.remove(id)
        categories.remove(id)
        changes.remove(id)
        dirtySessions.remove(id)
        if (session == id) session = ""
        if (analysisSource == id) analysisSource = ""
        if (filterSession == id) filterSession = ""
        refresh()
    }
}
