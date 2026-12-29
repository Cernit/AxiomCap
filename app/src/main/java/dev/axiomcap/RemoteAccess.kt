package dev.axiomcap

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.util.Locale
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class RemotePeer(
    val id: String, val client: String, val address: String, val code: String, val expiresMs: Long,
) {
    val pending get() = code.isNotEmpty()
}

internal data class RemoteState(
    val port: Int = 0, val peers: List<RemotePeer> = emptyList(), val window: String = "",
    val audit: List<Json> = emptyList(), val lan: String = "", val setup: RemoteSetup? = null,
)

internal data class RemoteSetup(val url: String, val sha256: String) {
    val prompt = "访问 $url 并根据指引配对抓包程序"
}

internal class RemoteAccess(private val app: CapApp) {
    val standby by lazy { RemoteStandby(app) }
    val power by lazy { StandbyPowerManager(app) }
    var state by mutableStateOf(RemoteState())
        private set
    var issue by mutableStateOf("")
        private set
    var busy by mutableStateOf(false)
        private set
    var reconnecting by mutableStateOf(false)
        private set
    val label get() = when {
        reconnecting -> "等待局域网"
        state.port == 0 -> "局域网 · ADB"
        state.lan.isEmpty() -> "ADB 已开启"
        else -> state.lan.substringBefore('/')
    }
    private val lock = Mutex()
    private var watch: LanWatch? = null
    private var rebind: Job? = null
    private var jobs = emptyList<Json>()
    private var draining = false

    suspend fun refresh() = update("remoteStatus")
    fun start() = change("remoteStart")
    fun startLan() = change("remoteStartLAN")
    fun revoke(peer: RemotePeer) = change("remoteRevoke", peer.id)
    fun approve(peer: RemotePeer) = change("remoteApprove", peer.id)

    fun permissionDenied() {
        issue = "未获得局域网访问权限，请在系统设置中允许后重试。"
    }

    internal fun networkLost(window: String) {
        if (state.window != window || state.lan.isEmpty() || reconnecting) return
        reconnecting = true
        rebind = app.tasks.launch {
            update("remoteStop", window)
            while (reconnecting && state.port == 0 && app.lanAllowed()) {
                delay(1500)
                if (reconnecting && withContext(Dispatchers.IO) { app.lanLink() } != null)
                    update("remoteStartLAN", reconnect = true)
            }
            if (reconnecting && !app.lanAllowed()) permissionDenied()
            if (state.port == 0) standby.end()
            reconnecting = false
        }
    }

    // Closing while a rebind is in flight must also close the new socket.
    // A stale notification from an earlier listener may never do that.
    fun stop(window: String = state.window) {
        if (window != state.window) return
        val rebinding = reconnecting
        // A delayed attempt must not wake up during a later network change.
        rebind?.cancel()
        rebind = null
        reconnecting = false
        standby.end()
        app.tasks.launch { update("remoteStop", if (rebinding) "" else window) }
    }

    private fun change(op: String, id: String = "") {
        if (busy) return
        busy = true
        issue = ""
        app.tasks.launch {
            try {
                update(op, id)
            } finally {
                busy = false
            }
        }
    }

    private suspend fun update(op: String, id: String = "", reconnect: Boolean = false) = lock.withLock {
        if (reconnect && !reconnecting) return@withLock
        val opening = op == "remoteStart" || op == "remoteStartLAN"
        try {
            val link = if (op == "remoteStartLAN") {
                check(app.lanAllowed()) { "请先允许局域网访问。" }
                checkNotNull(withContext(Dispatchers.IO) { app.lanLink() }) {
                    "请连接有私有 IPv4 地址的 Wi-Fi 或有线网络。"
                }
            } else null
            val result = withContext(Dispatchers.IO) {
                Bridge.invoke(op, "LAN" to link?.cidr.orEmpty(), "Path" to app.recordings.root,
                    "APK" to if (link != null) app.applicationInfo.sourceDir else null,
                    "ID" to id, "Out" to app.noBackupFilesDir.absolutePath,
                    "Device" to if (opening) json("BackgroundStart" to standby.canStartInBackground()) else null,
                    "Data" to if (opening) RemoteIdentity.encoded else null)
            }
            val peers = result.optJSONArray("peers")?.objects().orEmpty().map {
                RemotePeer(it.getString("id"), it.getString("client"), it.str("address"), it.str("code"), it.optLong("expiresMs"))
            }
            state = RemoteState(result.getInt("port"), peers, result.str("window"),
                result.optJSONArray("audit")?.objects().orEmpty(), result.str("lan"),
                result.optJSONObject("setup")?.let { RemoteSetup(it.getString("url"), it.getString("sha256")) })
            if (opening) issue = ""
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
                    monitor.announce(state.port)
                }
            }
            standby.update(state, opening)
            jobs = result.optJSONArray("tasks")?.objects().orEmpty()
            if (!draining && jobs.isNotEmpty()) drain()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            issue = when (e.message) {
                "not_found" -> "请求已失效，请在电脑上重新连接。"
                "storage_failed" -> "无法读写配对列表。"
                else -> e.message ?: "无法更新远程状态"
            }
        }
    }

    // The native callback wakes the application even when no screen is
    // observing remote status. Never hold the status mutex over a write.
    private fun drain() {
        draining = true
        app.work {
            try {
                yield()
                while (jobs.isNotEmpty()) {
                    val batch = jobs
                    for (job in batch) {
                        try {
                            val action = job.getString("action")
                            if (action == "config_apply") {
                                app.workspace.applyRemote(job)
                                continue
                            }
                            if (action.startsWith("schema_") && app.protoLibrary.busy) continue
                            val pluginChange = action == "plugin_configure"
                            if (pluginChange && (app.plugins.busy || app.workspace.saving)) continue
                            val commit: suspend () -> Json = {
                                withContext(Dispatchers.IO) {
                                    Bridge.invoke("mutationRun", "ID" to job.getString("id"), "Token" to job.getString("token"))
                                }
                            }
                            val result = if (pluginChange) app.plugins.remoteChange(commit) else commit()
                            if (result.str("state") == "succeeded") {
                                when {
                                    action == "session_delete" -> app.forgetSession(job.getString("session"))
                                    action.startsWith("schema_") -> app.protoLibrary.update("list")
                                    action == "session_import" -> app.reloadFiles()
                                }
                            }
                            app.refresh()
                        } catch (e: IllegalStateException) {
                            // Busy jobs will be offered again. A closed or revoked
                            // pairing removes the old ticket on the next refresh.
                            if (e.message !in setOf("busy", "unauthorized", "confirmation_expired", "revision_conflict"))
                                app.message = mutationMessage(e.message.orEmpty())
                        }
                    }
                    delay(100)
                    refresh()
                }
            } finally {
                draining = false
            }
        }
    }
}

@Composable
internal fun RemoteIndicator(nav: WorkspaceNavigator) {
    Notice("远程连接 · ${nav.app.remote.label}", Tone.BLUE, Glyph.Network) { nav.launch(Feature.REMOTE) }
}

@Composable
internal fun RemotePairingSheet(remote: RemoteAccess) {
    val peer = remote.state.peers.firstOrNull { it.pending } ?: return
    key(peer.id, peer.expiresMs) {
        var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
        val remaining = (peer.expiresMs - now).coerceAtLeast(0)
        val seconds = (remaining + 999) / 1000
        LaunchedEffect(Unit) {
            // Align ticks to the phone's deadline, including after a background pause.
            while (now < peer.expiresMs) {
                delay((peer.expiresMs - now - 1) % 1000 + 1)
                now = System.currentTimeMillis()
            }
            remote.refresh()
        }
        Sheet("确认电脑配对", { remote.revoke(peer) }, footer = {
            Footer("确认配对", "拒绝", { remote.revoke(peer) }, seconds > 0 && !remote.busy) { remote.approve(peer) }
        }) {
            InfoRow("电脑", peer.client)
            InfoRow("地址", peer.address, true)
            Label(peer.code.chunked(3).joinToString(" "), Modifier.fillMaxWidth().padding(top = 12.dp),
                32, Active, mono = true, align = TextAlign.Center)
            val countdown = "剩余时间 %02d:%02d".format(Locale.ROOT, seconds / 60, seconds % 60)
            Label(if (seconds > 0) countdown else "配对码已过期", Modifier.fillMaxWidth().padding(vertical = 6.dp),
                14, if (seconds <= 30) Danger else Muted, mono = true, align = TextAlign.Center)
            Note("请确认是你刚发起的连接，且电脑上的六位码完全一致。")
            Note("远程开启时，这台电脑可查询可启动的应用、在后台开始或停止抓包、查看所有抓包内容、修改配置、删除会话和重放请求，无需再次确认。", true)
            if (remote.issue.isNotBlank()) Note(remote.issue, true)
        }
    }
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
                delay(3000)
            }
        }
    }
    val active = state.port != 0 || remote.reconnecting
    var lan by remember { mutableStateOf(true) }
    Page(Feature.REMOTE.title, close, footer = {
        FooterRow {
            if (!active) StartRemoteButton(app, lan, Modifier.weight(1f))
            else Act("关闭远程", Modifier.weight(1f), Style.DangerAlt, enabled = !remote.busy) { remote.stop() }
        }
    }) {
        Scroll {
            if (remote.issue.isNotBlank()) Note(remote.issue, true)
            when {
                remote.reconnecting -> Note("等待可用的 Wi-Fi 或有线网络，恢复后会自动重新监听。")
                !active -> {
                    Section("连接方式", "已关闭")
                    Box(Modifier.gutter()) {
                        Segments(listOf("局域网", "ADB 转发"), if (lan) 0 else 1) { lan = it == 0 }
                    }
                    Note(if (lan) "请连接同一可信局域网。开启后，局域网内的电脑可下载连接程序和 AI 使用说明。访问手机数据仍需配对。"
                        else "仅监听手机回环地址。在可信电脑上使用 ADB 转发端口。")
                }
                else -> ConnectionInstructions(state)
            }
            val paired = state.peers.filterNot { it.pending }
            Section("已配对的电脑", "${paired.size} 台")
            if (paired.isEmpty()) Note("首次连接时，在手机上核对电脑显示的六位配对码。")
            for (peer in paired) {
                Section(peer.client, peer.address.ifBlank { peer.id.take(8) }) {
                    Link("解除配对", Danger) { remote.revoke(peer) }
                }
            }
            Note("已配对电脑可访问全部远程功能。关闭远程会断开连接，保留配对和当前抓包。")
            StandbySettings(app)
            MutationHistory(state.audit)
        }
    }
}
