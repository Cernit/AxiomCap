package dev.axiomcap

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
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

internal data class RemoteSetup(val url: String, val sha256: String)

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
        reconnecting -> uiText(R.string.waiting_for_lan)
        state.port == 0 -> uiText(R.string.lan_adb)
        state.lan.isEmpty() -> uiText(R.string.adb_enabled)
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
        issue = uiText(R.string.local_network_permission_missing_grant_it)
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
                check(app.lanAllowed()) { uiText(R.string.allow_local_network_access_first) }
                checkNotNull(withContext(Dispatchers.IO) { app.lanLink() }) {
                    uiText(R.string.connect_to_wi_fi_or_ethernet)
                }
            } else null
            val result = withContext(Dispatchers.IO) {
                Bridge.invoke(op, "LAN" to link?.cidr.orEmpty(), "Path" to app.recordings.root,
                    "APK" to if (opening) app.applicationInfo.sourceDir else null,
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
                        issue = uiText(R.string.cant_track_network_changes_lan_access)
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
                "not_found" -> uiText(R.string.request_expired_reconnect_from_the_computer)
                "storage_failed" -> uiText(R.string.cant_read_or_write_paired_devices)
                else -> e.message ?: uiText(R.string.cant_update_remote_status)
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
    Notice("${Feature.REMOTE.title} · ${nav.app.remote.label}", Tone.BLUE, Glyph.Network) { nav.launch(Feature.REMOTE) }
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
        Sheet(uiText(R.string.confirm_computer_pairing), { remote.revoke(peer) }, footer = {
            Footer(uiText(R.string.pair), uiText(R.string.reject), { remote.revoke(peer) }, seconds > 0 && !remote.busy) { remote.approve(peer) }
        }) {
            InfoRow(uiText(R.string.computer), peer.client)
            InfoRow(uiText(R.string.address), peer.address, true)
            Label(peer.code.chunked(3).joinToString(" "), Modifier.fillMaxWidth().padding(top = 12.dp),
                32, Active, mono = true, align = TextAlign.Center)
            val countdown = uiText(R.string.pairing_time_left, seconds / 60, seconds % 60)
            Label(if (seconds > 0) countdown else uiText(R.string.pairing_code_expired), Modifier.fillMaxWidth().padding(vertical = 6.dp),
                14, if (seconds <= 30) Danger else Muted, mono = true, align = TextAlign.Center)
            Note(uiText(R.string.make_sure_you_initiated_the_connection))
            Note(uiText(R.string.while_remote_access_is_on_this), true)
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
            else Act(uiText(R.string.turn_off_remote_access), Modifier.weight(1f), Style.DangerAlt, enabled = !remote.busy) { remote.stop() }
        }
    }) {
        Scroll {
            if (remote.issue.isNotBlank()) Note(remote.issue, true)
            when {
                remote.reconnecting -> Note(uiText(R.string.waiting_for_wi_fi_or_ethernet))
                !active -> {
                    Section(uiText(R.string.connection_method), uiText(R.string.off))
                    Box(Modifier.gutter()) {
                        Segments(listOf(uiText(R.string.lan), uiText(R.string.adb_forwarding)), if (lan) 0 else 1) { lan = it == 0 }
                    }
                    Note(if (lan) uiText(R.string.connect_to_the_same_trusted_lan)
                        else uiText(R.string.adb_connection_note))
                }
                else -> ConnectionInstructions(state)
            }
            val paired = state.peers.filterNot { it.pending }
            Section(uiText(R.string.paired_computers), uiText(R.string.devices, paired.size))
            if (paired.isEmpty()) Note(uiText(R.string.on_first_connection_verify_the_computers))
            for (peer in paired) {
                Section(peer.client, peer.address.ifBlank { peer.id.take(8) }) {
                    Link(uiText(R.string.unpair), Danger) { remote.revoke(peer) }
                }
            }
            Note(uiText(R.string.paired_computers_have_full_remote_access))
            StandbySettings(app)
            MutationHistory(state.audit)
        }
    }
}
