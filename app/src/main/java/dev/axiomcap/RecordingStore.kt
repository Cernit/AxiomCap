package dev.axiomcap

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.StatFs
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun budgetLabel(mib: Int) = if (mib >= 1024) "${mib / 1024} GiB" else "$mib MiB"
internal fun bodyLabel(kib: Int) = if (kib >= 1024) "${kib / 1024} MiB" else "$kib KiB"

internal data class RecordingOptions(val budgetMiB: Int = 1024, val bodyKiB: Int = 64 * 1024) {
    val label get() = uiText(R.string.per_side, budgetLabel(budgetMiB), bodyLabel(bodyKiB))

    companion object {
        val budgets = listOf(32, 128, 256, 512, 1024, 2048, 4096)
        val bodies = listOf(64, 256, 1024, 2048, 4096, 8192, 16384, 32768, 65536)
    }
}

internal data class RecordingStatus(
    val id: String,
    val count: Int,
    val bytesWritten: Long,
    val limit: Long,
    val warning: String,
    val closing: Boolean,
    val flagged: Int,
    val high: Int,
    val unchecked: Int,
    val packets: PacketStatus? = null,
    val payloadCount: Long? = null,
    val payloadWarning: String = "",
) {
    val label get() = uiText(R.string.records, count, bytes(bytesWritten), budgetLabel((limit shr 20).toInt()))
}

internal data class PacketStatus(
    val count: Long, val flows: Int, val queue: Long, val storage: Long, val overflow: Long,
    val invalid: Long, val issue: String,
) {
    val missed get() = queue + storage + overflow + invalid
    val summary get() = uiText(R.string.connections_packets, flows, count)
}

internal fun String.validServerFirstPort() = toIntOrNull()?.takeIf { it in 1..65535 && it != 53 }

// Both entry points use the service's committed choice. Do not re-read UI
// state or silently switch targets if setup changed during preparation.
internal fun Json.applyPacketOptions(launch: Json?) {
    val recording = optJSONObject("Recording")
    recording?.remove("Packets")
    recording?.remove("ServerFirstPort")
    if (launch == null) return
    val target = launch.str("Target")
    val backend = launch.str("Backend")
    check(recording != null && target.isNotBlank() && str("Mode") == "debug" &&
        (backend == Backend.VPN.id || backend == Backend.ROOT_PROXY.id) && str("Backend") == backend &&
        !has("Apps") && str("Target") == target
    ) { uiText(R.string.packet_scope_changed_restart_capture) }
    val port = launch.optInt("ServerFirstPort")
    check(port == 0 || port in 1..65535 && port != 53) { uiText(R.string.invalid_server_first_port) }
    recording.put("Packets", true)
    if (port != 0) recording.put("ServerFirstPort", port)
}

private fun Json.packetStatus() = optJSONObject("Packets")?.let {
    PacketStatus(it.optLong("Count"), it.optInt("Flows"), it.optLong("QueueDrops"),
        it.optLong("StorageDrops"), it.optLong("FlowDrops"), it.optLong("Invalid"), it.str("Issue"))
}

private fun Json.payloadWarning() = optJSONObject("Payloads")?.let {
    val queue = it.optLong("QueueDrops")
    val storage = it.optLong("StorageDrops")
    val issue = it.str("Issue").ifBlank { null }
    val reason = when {
        queue > 0 && storage > 0 -> uiText(R.string.segments_queued_out_write_failures, queue, storage)
        queue > 0 -> uiText(R.string.recording_queue_full)
        storage > 0 -> if (issue == null) uiText(R.string.storage_limit_or_write_failure) else ""
        else -> return@let issue.orEmpty()
    }
    listOfNotNull(uiText(R.string.local_session_missed_connection_segments, queue + storage, reason), issue).joinToString(" · ")
}.orEmpty()

internal fun Json.recordingWarning() = listOfNotNull(
    str("Issue").ifEmpty { null },
    optInt("Missed").takeIf { it > 0 }?.let { uiText(R.string.record_updates_lost, it) },
    optInt("BodyMisses").takeIf { it > 0 }?.let { uiText(R.string.incomplete_body_segments, it) },
    payloadWarning().ifEmpty { null },
    packetStatus()?.let { p ->
        p.issue.ifEmpty { if (p.missed > 0) uiText(R.string.missed_packets, p.missed) else null }
    },
).joinToString(" · ")

internal fun Json.asRecordingStatus() = str("ID").takeIf { it.isNotEmpty() }?.let {
    RecordingStatus(it, optInt("Count"), optLong("Bytes"), optLong("Limit"), recordingWarning(), optBoolean("Closing"),
        optInt("Flagged"), optInt("High"), optInt("Unchecked"), packetStatus(),
        optJSONObject("Payloads")?.optLong("Count"), payloadWarning())
}

internal data class Saved(
    val status: RecordingStatus,
    val time: Long,
    val endAt: Long,
    val appId: String,
    val source: String,
    val offlineTitle: String,
    val hostCount: Int,
    val replays: Int,
    val modified: Int,
    val blocked: Int,
    val hits: Int,
    val annotations: Int,
    val captureApps: CaptureApps? = null,
) {
    val session get() = status.id
    val count get() = status.count
}

// Every capture uses the app-private, backup-excluded directory. No keys or
// storage permissions are needed. Explicit exports use the system picker.
internal class RecordingStore(private val context: Context) {
    val root = File(context.noBackupFilesDir, "captures").path
    private val prefs = context.getSharedPreferences("workspace", Context.MODE_PRIVATE)

    fun config(options: RecordingOptions): Json =
        json("Dir" to root, "BudgetMiB" to options.budgetMiB, "BodyKiB" to options.bodyKiB)

    fun checkSpace() {
        check(StatFs(context.noBackupFilesDir.path).availableBytes > (16L shl 20)) {
            uiText(R.string.low_storage_delete_unneeded_sessions_in)
        }
    }

    suspend fun list(): List<Saved> = withContext(Dispatchers.IO) {
        val items = Bridge.invoke("recordList", "Path" to root).optJSONArray("Items")?.objects().orEmpty()
        items.mapNotNull { row ->
            val status = row.asRecordingStatus() ?: return@mapNotNull null
            if (row.optBoolean("Active")) return@mapNotNull null
            // Pre-metadata versions marked bundled files in preferences. Personal
            // annotations append a new frame, even when they clear a supplied note.
            val legacy = prefs.getString("sample.${status.id}", null)
            if (legacy != null && SessionSample.entries.any { it.asset == legacy } &&
                status.count > 0 && row.optInt("Frames") == status.count && row.optLong("Ended") > 0 &&
                status.warning.isEmpty()) return@mapNotNull null
            Saved(
                status, row.optLong("Started"), row.optLong("Ended"),
                row.str("Target").ifBlank { row.str("App") }, row.str("Source"), row.str("OfflineTitle"),
                row.optInt("HostCount"), row.optInt("Replays"), row.optInt("Modified"),
                row.optInt("Blocked"), row.optInt("Hits"), row.optInt("Annotations"),
                if (row.has("Apps")) runCatching { CaptureApps.from(row) }.getOrNull() else null,
            )
        }
    }

    suspend fun read(op: String, session: String = "", vararg args: Pair<String, Any?>): Json =
        withContext(Dispatchers.IO) {
            Bridge.invoke(op, "Path" to root, "Session" to session, *args)
        }

    suspend fun export(uri: Uri, session: String, index: Json, side: String): Long = withContext(Dispatchers.IO) {
        val dest = context.contentResolver.openFileDescriptor(uri, "wt") ?: error(uiText(R.string.cant_create_file))
        dest.use { writeBody(it, session, index, side) }
    }

    suspend fun exportPackets(uri: Uri, session: String, flow: Int): Long = withContext(Dispatchers.IO) {
        val dest = context.contentResolver.openFileDescriptor(uri, "wt") ?: error(uiText(R.string.cant_create_file))
        dest.use {
            Bridge.invoke("packetExport", "Path" to root, "Session" to session,
                "ID" to flow.takeIf { it > 0 }?.toString(), "FD" to it.detachFd()).getLong("Bytes")
        }
    }

    suspend fun exportStream(uri: Uri, session: String, connection: String, direction: String): Long =
        withContext(Dispatchers.IO) {
            val dest = context.contentResolver.openFileDescriptor(uri, "wt") ?: error(uiText(R.string.cant_create_file))
            dest.use {
                Bridge.invoke("payloadExport", "Path" to root, "Session" to session, "ID" to connection,
                    "Action" to direction, "FD" to it.detachFd()).getLong("Bytes")
            }
        }

    private fun writeBody(dest: ParcelFileDescriptor, session: String, index: Json, side: String): Long {
        // The native writer owns and closes the detached descriptor, including on failure.
        return Bridge.invoke("recordExport", "Path" to root, "Session" to session,
            "ID" to index.str("ID"), "Rev" to index.getLong("Offset"), "Action" to side, "FD" to dest.detachFd()).getLong("Bytes")
    }

    // Stream the verified archive chunks through a seekable descriptor. Unlink
    // before writing any bytes so even interrupted previews leave no copy.
    fun previewImage(saved: SavedBody): BodyImage {
        val file = File.createTempFile("image", null, context.cacheDir)
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE).use { fd ->
            check(file.delete())
            val written = writeBody(fd.dup(), saved.session, saved.index, saved.side)
            check(written == saved.size.toLong())
            val source = ImageDecoder.createSource { AssetFileDescriptor(fd.dup(), 0, written) }
            return decodeImage(source, archived = true)
        }
    }
}
