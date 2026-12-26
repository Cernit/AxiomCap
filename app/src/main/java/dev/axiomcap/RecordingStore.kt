package dev.axiomcap

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.util.Base64
import androidx.core.content.edit
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun budgetLabel(mib: Int) = if (mib >= 1024) "${mib / 1024} GiB" else "$mib MiB"
internal fun bodyLabel(kib: Int) = if (kib >= 1024) "${kib / 1024} MiB" else "$kib KiB"

internal data class RecordingOptions(val budgetMiB: Int = 1024, val bodyKiB: Int = 8192) {
    val label get() = "${budgetLabel(budgetMiB)} · 单侧 ${bodyLabel(bodyKiB)}"

    companion object {
        val budgets = listOf(32, 128, 256, 512, 1024, 2048, 4096)
        val bodies = listOf(64, 256, 1024, 2048, 4096, 8192)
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
) {
    val label get() = "$count 条 · ${bytes(bytesWritten)} / ${budgetLabel((limit shr 20).toInt())}"
}

internal fun Json.recordingWarning() = listOfNotNull(
    str("Issue").ifEmpty { null },
    optInt("Missed").takeIf { it > 0 }?.let { "$it 次记录更新未写入" },
    optInt("BodyMisses").takeIf { it > 0 }?.let { "$it 段正文未能完整保留" },
).joinToString(" · ")

internal fun Json.asRecordingStatus() = str("ID").takeIf { it.isNotEmpty() }?.let {
    RecordingStatus(it, optInt("Count"), optLong("Bytes"), optLong("Limit"), recordingWarning(), optBoolean("Closing"),
        optInt("Flagged"), optInt("High"), optInt("Unchecked"))
}

internal enum class SessionSample(val asset: String, val format: SessionFormat, val title: String) {
    SHOP("shop-actions.axcap", SessionFormat.JSON, "商城分析练习（示例）"),
    STOCK("shop.har", SessionFormat.HAR, "商城库存与重试（示例）"),
    NETLAB("netlab.axcap", SessionFormat.JSON, "多协议与改包（示例）"),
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
    val sample: SessionSample? = null,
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
            "可用空间不足，请在「历史」删除不需要的会话或清理手机存储"
        }
    }

    suspend fun list(): List<Saved> = withContext(Dispatchers.IO) {
        val items = Bridge.invoke("recordList", "Path" to root).optJSONArray("Items")?.objects().orEmpty()
        items.mapNotNull { row ->
            val status = row.asRecordingStatus() ?: return@mapNotNull null
            if (row.optBoolean("Active")) return@mapNotNull null
            // Older releases kept provenance for the two shop assets in preferences.
            // A user-selected document never gets this marker, even with identical bytes.
            val asset = row.str("Sample").ifEmpty { prefs.getString("sample.${status.id}", null) }
            Saved(
                status, row.optLong("Started"), row.optLong("Ended"),
                row.str("Target").ifBlank { row.str("App") }, row.str("Source"), row.str("OfflineTitle"),
                row.optInt("HostCount"), row.optInt("Replays"), row.optInt("Modified"),
                row.optInt("Blocked"), row.optInt("Hits"), row.optInt("Annotations"),
                if (row.has("Apps")) runCatching { CaptureApps.from(row) }.getOrNull() else null,
                SessionSample.entries.find { it.asset == asset },
            )
        }
    }

    // Called under CapApp's history lock. The archive carries its own identity
    // across interrupted installs. The separate flag survives a deliberate deletion.
    suspend fun installSamples(files: List<Saved>, restore: Set<SessionSample>): Boolean = withContext(Dispatchers.IO) {
        var changed = false
        for (sample in SessionSample.entries) {
            val key = "sampleInstalled.${sample.asset}"
            if (sample !in restore && prefs.getBoolean(key, false)) continue
            if (files.none { it.sample == sample }) {
                checkSpace()
                val data = context.assets.open("samples/${sample.asset}").use { it.readBytes() }
                Bridge.invoke("recordSample", "Path" to root, "ID" to sample.asset,
                    "Action" to sample.format.name.lowercase(), "Data" to Base64.encodeToString(data, Base64.NO_WRAP))
                changed = true
            }
            prefs.edit(commit = true) { putBoolean(key, true) }
        }
        changed
    }

    suspend fun read(op: String, session: String = "", vararg args: Pair<String, Any?>): Json =
        withContext(Dispatchers.IO) {
            Bridge.invoke(op, "Path" to root, "Session" to session, *args)
        }

    suspend fun export(uri: Uri, session: String, index: Json, side: String): Long = withContext(Dispatchers.IO) {
        val dest = context.contentResolver.openFileDescriptor(uri, "wt") ?: error("无法创建文件")
        dest.use { writeBody(it, session, index, side) }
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
