package dev.axiomcap

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray

private val controlPermissions = linkedMapOf(
    "capture_start" to "按已保存配置开始抓包",
    "capture_pause" to "暂停采集",
    "capture_resume" to "继续采集",
    "capture_mark" to "添加时间标记",
    "capture_stop" to "停止抓包并按需恢复防护",
)

private val queryPermissions = linkedMapOf(
    "targets" to "应用、地址、参数与响应类型",
    "annotations" to "标色与备注",
    "headers" to "请求和响应头、尾部字段",
    "bodies" to "请求和响应正文预览",
    "messages" to "消息和主题",
)

private val detailPermissions = linkedMapOf(
    "notes" to "标记颜色和备注原文",
    "url" to "完整网址和查询参数",
    "headers" to "头、尾部字段和 Cookie",
    "bodies" to "正文预览、表单和原始字节",
    "messages" to "长连接消息主题和预览",
    "checks" to "已有被动检查结果与分组",
    "tags" to "标签插件结果（运行已启用的插件）",
)

internal data class RemotePeer(
    val id: String, val client: String, val code: String, val expiresMs: Long,
    val sessions: Set<String>, val allowStatus: Boolean, val queryFields: Set<String>, val detailFields: Set<String>,
    val controls: Set<String>, val configAccess: String = "", val change: Json? = null, val configDomains: Set<String> = emptySet(),
    val mutations: Set<String> = emptySet(), val review: Json? = null, val address: String = "",
    val analysisTools: Set<String> = emptySet(),
) {
    val title get() = if (client == "web") "电脑网页" else "AI · MCP"
    val pending get() = sessions.isEmpty() && controls.isEmpty() && configAccess.isEmpty() && mutations.isEmpty() && analysisTools.isEmpty()
}

internal data class RemoteState(val port: Int = 0, val expiresMs: Long = 0, val peers: List<RemotePeer> = emptyList(),
    val window: String = "", val audit: List<Json> = emptyList(),
    val lan: String = "", val pin: String = "", val pairUntilMs: Long = 0)

// This state only drives the local controls. Neither pairing nor reading
// depends on the lifetime or refresh interval of the Activity.
internal class RemoteAccess(private val app: CapApp) {
    val standby by lazy { RemoteStandby(app) }
    val power by lazy { StandbyPowerManager(app) }
    var state by mutableStateOf(RemoteState())
        private set
    var issue by mutableStateOf("")
        private set
    var busy by mutableStateOf(false)
        private set
    val label get() = if (state.expiresMs > System.currentTimeMillis()) "已开启 · ${stamp(state.expiresMs)} 结束" else "ADB · 局域网"
    private val lock = Mutex()
    private var watch: LanWatch? = null

    suspend fun refresh() = update("remoteStatus")

    fun start() = change("remoteStart")
    fun startLan() = change("remoteStartLAN")
    fun openPairing() = change("remotePairing", state.window)

    fun permissionDenied() {
        issue = "未获得局域网访问权限，请在系统设置中允许后重试。"
    }

    private fun networkLost(window: String) {
        if (state.window != window || state.lan.isEmpty()) return
        issue = "网络、地址或局域网权限已变化，远程连接已关闭。请重新开启并配对。"
        stop(window)
    }

    // A notification can arrive during approval. Never drop a stop request or
    // let it revoke a newer window after waiting for the mutex.
    fun stop(window: String = state.window) {
        if (window.isEmpty()) return
        standby.end(window)
        app.tasks.launch { update("remoteStop", window) }
    }
    fun revoke(peer: RemotePeer) = change("remoteRevoke", peer.id)
    fun approve(peer: RemotePeer, ids: Set<String>, status: Boolean, fields: Set<String>, details: Set<String>,
        controls: Set<String>, profile: String, configAccess: String = "", configDomains: Set<String> = emptySet(),
        mutations: Set<String> = emptySet(), analysisTools: Set<String> = emptySet()) =
        change("remoteApprove", peer.id, ids, status, fields, details, controls, profile, configAccess, configDomains, mutations, analysisTools)

    private fun change(op: String, id: String = "", ids: Set<String> = emptySet(),
        status: Boolean = false, fields: Set<String> = emptySet(), details: Set<String> = emptySet(),
        controls: Set<String> = emptySet(), profile: String = "", configAccess: String = "", configDomains: Set<String> = emptySet(),
        mutations: Set<String> = emptySet(), analysisTools: Set<String> = emptySet()) {
        if (busy) return
        busy = true
        issue = ""
        app.tasks.launch {
            try {
                update(op, id, ids, status, fields, details, controls, profile, configAccess, configDomains, mutations, analysisTools)
            } finally {
                busy = false
            }
        }
    }

    private suspend fun update(op: String, id: String = "", ids: Set<String> = emptySet(),
        status: Boolean = false, fields: Set<String> = emptySet(), details: Set<String> = emptySet(),
        controls: Set<String> = emptySet(), profile: String = "", configAccess: String = "", configDomains: Set<String> = emptySet(),
        mutations: Set<String> = emptySet(), analysisTools: Set<String> = emptySet()) =
        lock.withLock {
            try {
                val link = if (op == "remoteStartLAN") {
                    check(app.lanAllowed()) { "请先允许局域网访问。" }
                    checkNotNull(withContext(Dispatchers.IO) { app.lanLink() }) {
                        "请连接有私有 IPv4 地址的 Wi-Fi 或有线网络，并检查默认网络。"
                    }
                } else null
                state = withContext(Dispatchers.IO) {
                    val result = Bridge.invoke(op, "LAN" to link?.cidr.orEmpty(), "Path" to app.recordings.root, "ID" to id, "IDs" to JSONArray(ids),
                        "Action" to if (status) "capture_status" else "", "QueryFields" to JSONArray(fields),
                        "DetailFields" to JSONArray(details), "Controls" to JSONArray(controls), "Profile" to profile,
                        "ConfigAccess" to configAccess, "ConfigDomains" to JSONArray(configDomains),
                        "AnalysisTools" to JSONArray(analysisTools),
                        "Out" to app.noBackupFilesDir.absolutePath, "Mutations" to JSONArray(mutations))
                    val peers = result.optJSONArray("peers")?.objects().orEmpty().map {
                        RemotePeer(it.getString("id"), it.getString("client"), it.getString("code"),
                            it.getLong("expiresMs"), it.optJSONArray("sessions").strings(), it.getBoolean("allowStatus"),
                            it.optJSONArray("queryFields").strings(), it.optJSONArray("detailFields").strings(),
                            it.optJSONArray("controls").strings(), it.str("configAccess"), it.optJSONObject("change"),
                            it.optJSONArray("configDomains").strings(), it.optJSONArray("mutations").strings(), it.optJSONObject("review"), it.str("address"),
                            it.optJSONArray("analysisTools").strings())
                    }
                    RemoteState(result.getInt("port"), result.getLong("expiresMs"), peers, result.str("window"),
                        result.optJSONArray("audit")?.objects().orEmpty(), result.str("lan"), result.str("pin"),
                        result.optLong("pairUntilMs"))
                }
                if (watch?.window != state.window) {
                    watch?.close()
                    watch = null
                    if (state.lan.isNotEmpty()) {
                        if (link == null || link.cidr != state.lan) {
                            networkLost(state.window)
                            return@withLock
                        }
                        val monitor = LanWatch(app, link, state.window, ::networkLost)
                        if (!monitor.start()) {
                            issue = "无法跟踪当前网络，已关闭局域网连接。"
                            stop(state.window)
                            return@withLock
                        }
                        watch = monitor
                    }
                }
                standby.update(state, opening = op == "remoteStart" || op == "remoteStartLAN")
            } catch (e: IllegalStateException) {
                issue = when (e.message) {
                    "not_found" -> "配对请求已失效，请在电脑上重新发起。"
                    "invalid_argument" -> "请重新选择要共享的会话。"
                    else -> e.message ?: "无法更新远程状态"
                }
            }
        }
}

@Composable
internal fun RemoteIndicator(nav: WorkspaceNavigator) {
    val remote = nav.app.remote
    val end = remote.state.expiresMs
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner, end) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            delay((end - System.currentTimeMillis()).coerceAtLeast(0))
            remote.refresh()
        }
    }
    Notice("远程连接已开启 · ${stamp(end)} 自动关闭", Tone.BLUE, Glyph.Network) { nav.launch(Feature.REMOTE) }
}

@Composable
internal fun RemotePage(app: CapApp, close: () -> Unit) {
    val remote = app.remote
    val state = remote.state
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner, remote) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                remote.refresh()
                delay(1000)
            }
        }
    }
    val sessions = if (state.peers.isEmpty()) emptyList() else app.sessions()
    val options = buildMap<String, String> {
        if (app.debug && app.session.isNotBlank()) put(app.session, "本次抓包 · ${app.session.take(8)}")
        for (s in sessions) if (s.id !in this) {
            put(s.id, "${s.displayTitle(app::label)} · ${stamp(s.at, "MM-dd HH:mm")} · ${s.id.take(8)}")
        }
    }
    var choosing by remember { mutableStateOf("") }
    val request = state.peers.find { it.id == choosing && it.pending }
    if (request != null) {
        key(request.id) { ApproveRemote(app, request, options) { choosing = "" } }
        return
    }
    var confirming by remember { mutableStateOf("") }
    val applicant = state.peers.find { it.review?.str("confirmationId") == confirming }
    if (applicant != null) {
        key(confirming) { ReviewMutation(app, applicant, requireNotNull(applicant.review)) { confirming = "" } }
        return
    }
    var reviewing by remember { mutableStateOf("") }
    val editor = state.peers.find { it.change?.str("confirmationId") == reviewing && it.change.str("state") == "pending" }
    if (editor != null) {
        ReviewWorkspaceChange(app, editor, requireNotNull(editor.change)) { reviewing = "" }
        return
    }
    val port = state.port
    var lan by remember { mutableStateOf(false) }
    Page(Feature.REMOTE.title, close, footer = {
        FooterRow {
            if (port == 0) StartRemoteButton(app, lan, Modifier.weight(1f))
            else Act("关闭远程并撤销全部授权", Modifier.weight(1f), Style.DangerAlt, enabled = !remote.busy) { remote.stop() }
        }
    }) {
        Scroll {
            if (remote.issue.isNotBlank()) Note(remote.issue, true)
            if (port == 0) {
                Section("连接方式", "已关闭")
                Box(Modifier.gutter()) {
                    Segments(listOf("ADB 测试", "局域网 HTTPS"), if (lan) 1 else 0) { lan = it == 1 }
                }
                if (lan) Note("仅在可信 Wi-Fi 或有线网络上开启。电脑需使用 axiom-mcp 核对手机证书。仅同一 IPv4 子网可申请配对，申请窗口 2 分钟。")
                else Note("仅监听本机回环地址。请在可信电脑上使用 ADB 转发。")
                Note("电脑网页和 AI 分别在手机核对授权。采集控制、配置和变更默认关闭。停止抓包不会撤销授权，关闭远程也不会停止抓包。")
                StandbySettings(app)
                Note("保活关闭时，退出工作区后仅在进程存活期间可连接，开始抓包需回到工作区。")
            } else {
                Section("连接电脑", "${stamp(state.expiresMs)} 自动关闭")
                if (state.lan.isNotEmpty()) LanInstructions(remote)
                else {
                    Note("在可信电脑上通过 ADB 转发同一端口，再打开网页或启动 MCP。")
                    Label("adb forward --no-rebind tcp:$port tcp:$port", Modifier.gutter(), mono = true)
                    InfoRow("电脑网页", "http://127.0.0.1:$port", true)
                    InfoRow("MCP 参数", "-port $port", true)
                }
                Section("客户端", "${state.peers.count { !it.pending }} 个已授权")
                if (state.peers.isEmpty()) Note("等待电脑申请配对。只批准你主动发起且核对码一致的请求。")
                for (p in state.peers) {
                    if (p.pending) {
                        Setting(p.title, value = "核对 ${p.code}", subtitle = (if (p.address.isBlank()) "" else "${p.address} · ") + "${stamp(p.expiresMs)} 前确认", valueColor = Active) {
                            choosing = p.id
                        }
                        Act("拒绝${p.title}请求", Modifier.gutter(), Style.Text, !remote.busy) { remote.revoke(p) }
                    } else {
                        Section(p.title, if (p.mutations.isNotEmpty()) "含变更权限" else if (p.controls.isNotEmpty()) "可控制采集" else if (p.allowStatus) "含采集状态" else if (p.configAccess.isNotEmpty()) "含抓包设置" else if (p.analysisTools.isNotEmpty()) "含分析工具" else "只读记录") {
                            Link("撤销", Danger) { remote.revoke(p) }
                        }
                        if (p.address.isNotEmpty()) InfoRow("电脑地址", p.address, mono = true)
                        if (p.mutations.isNotEmpty()) {
                            Note(p.mutations.mapNotNull { mutationLabels[it] }.joinToString("、"), true)
                            p.review?.let { review ->
                                Setting("核对变更申请", value = stamp(review.getLong("expiresMs")) + " 前确认",
                                    subtitle = mutationLabels[review.str("action")].orEmpty(), valueColor = Active) {
                                    confirming = review.getString("confirmationId")
                                }
                            }
                        }
                        if (p.configAccess.isNotEmpty()) {
                            Note(if (p.configAccess == "edit") "可查看下次抓包设置并申请修改，每次保存须在手机确认。" else "可查看下次抓包设置。")
                            if (p.configDomains.isNotEmpty()) Note(p.configDomains.mapNotNull { configLabels[it] }.joinToString("、"))
                            val change = p.change
                            if (change?.str("state") == "pending") {
                                Setting("核对设置变更", value = "${stamp(change.getLong("expiresMs"))} 前确认", valueColor = Active) {
                                    reviewing = change.getString("confirmationId")
                                }
                            }
                        }
                        if (p.controls.isNotEmpty())
                            Note("允许" + p.controls.mapNotNull { controlPermissions[it] }.joinToString("、"), true)
                        if (p.queryFields.isNotEmpty())
                            Note("允许匹配" + p.queryFields.mapNotNull { queryPermissions[it] }.joinToString("、"))
                        if (p.detailFields.isNotEmpty())
                            Note("允许读取" + p.detailFields.mapNotNull { detailPermissions[it] }.joinToString("、"), true)
                        if (p.analysisTools.isNotEmpty())
                            Note("允许" + p.analysisTools.mapNotNull { analysisToolLabels[it] }.joinToString("、"), true)
                        for (id in p.sessions) Note(options[id] ?: id)
                    }
                    DividerLine()
                }
                Note("若网页刷新或 MCP 重启，请先撤销原授权再配对。退出本页不会关闭远程。")
                StandbySettings(app)
            }
            MutationHistory(state.audit)
        }
    }
}

@Composable
private fun ApproveRemote(app: CapApp, peer: RemotePeer, options: Map<String, String>, back: () -> Unit) {
    val remote = app.remote
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var status by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    var fields by remember { mutableStateOf(emptySet<String>()) }
    var content by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf(emptySet<String>()) }
    var configAccess by remember { mutableStateOf("") }
    var configDomains by remember { mutableStateOf(emptySet<String>()) }
    var mutations by remember { mutableStateOf(emptySet<String>()) }
    var analysisTools by remember { mutableStateOf(emptySet<String>()) }
    var controlOpen by remember { mutableStateOf(false) }
    var controls by remember { mutableStateOf(emptySet<String>()) }
    val profile = if (status && controlOpen || "capture_start" in controls) app.capture.savedProfile() else ""
    var approvedProfile by remember { mutableStateOf("") }
    val ids = selected.intersect(options.keys)
    val starting = "capture_start" in controls
    val mutationIssue = mutationGrantIssue(mutations, details, ids, app)
    val toolIssue = analysisToolGrantIssue(analysisTools, fields, details, ids)
    val valid = mutationIssue == null && toolIssue == null && when {
        starting -> profile.isNotBlank() && profile == approvedProfile
        controls.isEmpty() -> ids.isNotEmpty() || configAccess.isNotEmpty() || mutations.isNotEmpty() || analysisTools.isNotEmpty()
        else -> app.debug && app.session in ids
    }
    Page(peer.title, back, footer = {
        FooterRow {
            Act("拒绝", Modifier.weight(1f), Style.Alt, !remote.busy) { remote.revoke(peer) }
            Act(if (configAccess.isNotEmpty() || mutations.isNotEmpty() || analysisTools.isNotEmpty()) "确认所选授权" else if (controls.isEmpty()) "授权 ${ids.size} 个会话" else "授权 ${controls.size} 项控制",
                Modifier.weight(2f), enabled = !remote.busy && valid) {
                remote.approve(peer, ids, status, fields, details, controls, if (starting) approvedProfile else "", configAccess, configDomains, mutations, analysisTools)
            }
        }
    }) {
        LazyColumn {
            item {
                InfoRow("核对码", peer.code, mono = true, color = Active)
                if (peer.address.isNotEmpty()) InfoRow("电脑地址", peer.address, mono = true)
                Note("请确认电脑显示相同的核对码。共享所选会话已有和后续的记录 ID、时间、方法、状态、耗时及报文大小。允许对比摘要、筛选和查看统计。")
                if (peer.client == "mcp") Note("使用云端模型时，读取结果可能发给模型提供方。", true)
                Setting("允许读取采集状态", subtitle = "包括模式、是否运行和暂停", trailing = {
                    Toggle(status, "允许读取采集状态") {
                        status = it
                        if (!it) {
                            controls = emptySet()
                            controlOpen = false
                        }
                    }
                })
                if (status) {
                    Setting("采集控制", value = if (controls.isEmpty()) "默认关闭" else "已选 ${controls.size} 项",
                        subtitle = "单独授权启停、暂停、继续和打点") { controlOpen = !controlOpen }
                    if (controlOpen) {
                        Note("控制仅适用于下方选中的当前抓包，或本客户端启动的抓包。停采会断开采集中的连接，保留远程授权。有等待断点时须在手机处理。", true)
                        if (profile.isEmpty()) Note("开始抓包须在空闲时授权。仅支持已授权的本地 VPN 或手动旁路订阅。")
                        else Note("允许启动后，客户端可重复使用此配置。开启待命保活后也可在工作区关闭时启动。配置变更须重新授权。新会话的记录需另行授权。\n${app.setup.title} · ${app.setup.scope}")
                        for ((op, label) in controlPermissions) {
                            Setting(label, trailing = {
                                Toggle(op in controls, label, op != "capture_start" || profile.isNotEmpty() || starting) { on ->
                                    if (op == "capture_start") approvedProfile = if (on) profile else ""
                                    controls = if (on) controls + op else controls - op
                                }
                            })
                        }
                    }
                    if (controls.isNotEmpty() && !valid)
                        Note(if (starting) "配置已变化，请重新勾选开始抓包。" else "请在下方选中本次抓包。", true)
                }
                Setting("查看下次抓包设置", subtitle = "包括目标包名、常用分组和记录配额，可单独授权", trailing = {
                    Toggle(configAccess.isNotEmpty(), "查看下次抓包设置") {
                        configAccess = if (it) "read" else ""
                        if (!it) configDomains = emptySet()
                    }
                })
                if (configAccess.isNotEmpty()) {
                    Note("以下配置分别授权，可能包含请求头、搜索词、脚本和正文。只勾选允许对方读取的内容。", true)
                    configLabels.forEach { (domain, label) ->
                        Setting(label, trailing = {
                            Toggle(domain in configDomains, label) { on ->
                                configDomains = if (on) configDomains + domain else configDomains - domain
                            }
                        })
                    }
                    Setting("申请修改抓包设置", subtitle = "可申请修改上面已授权的配置。每次保存都要在手机核对。", trailing = {
                        Toggle(configAccess == "edit", "申请修改抓包设置") { configAccess = if (it) "edit" else "read" }
                    })
                }
                Setting("额外查询权限", value = if (fields.isEmpty()) "默认关闭" else "已选 ${fields.size} 项",
                    subtitle = "只用于筛选和关联") { expanded = !expanded }
                if (expanded) {
                    Note("即使不返回原文，客户端也可能通过匹配结果和数量推断内容。只勾选本次需要的字段。", true)
                    Note("允许地址后可按站点和接口分组、查找同目标请求和重放关系。允许消息后可统计消息数量。")
                    Note("同时允许地址和备注后，摘要关键词还能匹配规则名和连接信息。全部允许后，全文搜索也会检查 DNS 信息。")
                    queryPermissions.forEach { (field, label) ->
                        Setting(label, trailing = {
                            Toggle(field in fields, "允许匹配$label") {
                                fields = if (it) fields + field else fields - field
                            }
                        })
                    }
                }
                Setting("报文读取与对比", value = if (details.isEmpty()) "默认关闭" else "已选 ${details.size} 项",
                    subtitle = "客户端可读取所选内容的原文") { content = !content }
                if (content) {
                    Note("网址、Cookie、身份凭据和正文中可能含有敏感信息。勾选的内容及差异将发往客户端，撤销后无法收回。", true)
                    Note("消息可能包含业务数据。检查结果按主机分组，不会触发重新检查。授权读取标签会运行已启用的标签插件，结果可能包含插件可读取的网址、头字段或正文片段。")
                    detailPermissions.forEach { (field, label) ->
                        Setting(label, trailing = {
                            Toggle(field in details, "允许读取$label") {
                                details = if (it) details + field else details - field
                            }
                        })
                    }
                }
                MutationPermissions(mutations, mutationIssue) { mutations = it }
                AnalysisToolPermissions(analysisTools, toolIssue) { analysisTools = it }
                Section("选择会话", "最多 16 个")
                if (options.isEmpty()) Note("暂无可读会话。设置、开始抓包、导入、类型库和不读取记录的分析工具可单独授权。")
                if (remote.issue.isNotEmpty()) Note(remote.issue, true)
            }
            items(options.keys.toList(), key = { it }) { id ->
                val label = options.getValue(id)
                Setting(label, trailing = {
                    Toggle(id in ids, label, id in ids || ids.size < 16) {
                        selected = if (it) ids + id else ids - id
                    }
                })
            }
        }
    }
}
