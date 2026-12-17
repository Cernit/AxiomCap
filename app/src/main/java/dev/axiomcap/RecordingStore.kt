package dev.axiomcap

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class RecordingOptions(val budgetMiB: Int = 256, val bodyKiB: Int = 1024) {
    val label get() = "$budgetMiB MiB · 单侧 " + if (bodyKiB < 1024) "$bodyKiB KiB" else "${bodyKiB / 1024} MiB"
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
    val label get() = "$count 条 · ${bytes(bytesWritten)} / ${bytes(limit)}"
}

internal fun Json.recordingWarning() = listOfNotNull(
    str("Issue").ifEmpty { null },
    optInt("Missed").takeIf { it > 0 }?.let { "$it 次记录更新未写入" },
    optInt("BodyMisses").takeIf { it > 0 }?.let { "$it 段正文未能完整留存" },
).joinToString(" · ")

internal fun Json.asRecordingStatus() = str("ID").takeIf { it.isNotEmpty() }?.let {
    RecordingStatus(it, optInt("Count"), optLong("Bytes"), optLong("Limit"), recordingWarning(), optBoolean("Closing"),
        optInt("Flagged"), optInt("High"), optInt("Unchecked"))
}

// The AndroidKeyStore key never leaves the provider. The wrapped master and
// recording folders are excluded from backup. Only explicit debug starts
// receive key material, never saved preferences, plugin payloads or guard.
internal class RecordingStore(private val context: Context) {
    private val alias = "dev.axiomcap.recording.v1"
    private val dir get() = File(context.noBackupFilesDir, "recordings")
    private val envelope get() = AtomicFile(File(context.noBackupFilesDir, "recording.key"))

    @Synchronized
    private fun master(create: Boolean): String {
        val keyFile = envelope
        val exists = keyFile.baseFile.isFile || File(keyFile.baseFile.path + ".bak").isFile
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val wrappingKey = store.getKey(alias, null) as? SecretKey ?: run {
            check(!exists && create) { "无法使用持续抓包密钥" }
            val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(spec) }.generateKey()
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val raw = if (exists) {
            val blob = keyFile.readFully()
            check(blob.size == 60) { "持续抓包密钥文件已损坏" }
            cipher.init(Cipher.DECRYPT_MODE, wrappingKey, GCMParameterSpec(128, blob, 0, 12))
            cipher.doFinal(blob, 12, blob.size - 12)
        } else {
            check(create && dir.listFiles().isNullOrEmpty()) { "持续抓包密钥已丢失，无法解密旧记录" }
            cipher.init(Cipher.ENCRYPT_MODE, wrappingKey)
            val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }
            try {
                val block = cipher.iv + cipher.doFinal(secret)
                check(block.size == 60)
                val stream = keyFile.startWrite()
                try {
                    stream.write(block)
                    keyFile.finishWrite(stream)
                } catch (e: Exception) {
                    keyFile.failWrite(stream)
                    throw e
                }
            } catch (e: Exception) {
                secret.fill(0)
                throw e
            }
            secret
        }
        return try {
            Base64.encodeToString(raw, Base64.NO_WRAP)
        } finally {
            raw.fill(0)
        }
    }

    // Called only by the service worker during setup.
    fun config(options: RecordingOptions): Json {
        check(StatFs(context.noBackupFilesDir.path).availableBytes > (16L shl 20)) { "设备可用空间不足，请清理空间或关闭持续抓包" }
        return json("Dir" to dir.path, "Key" to master(true), "BudgetMiB" to options.budgetMiB, "BodyKiB" to options.bodyKiB)
    }

    suspend fun read(op: String, session: String = "", vararg args: Pair<String, Any?>): Json =
        withContext(Dispatchers.IO) {
            if (op == "recordList" && dir.listFiles().isNullOrEmpty()) return@withContext Json()
            val key = when (op) {
                "recordList" -> runCatching { master(false) }.getOrNull() // still allow deletion if a key was lost
                "recordDelete" -> null
                "recordPage", "recordDetail", "recordSlice" -> master(false)
                else -> error("未知的持续抓包操作")
            }
            Bridge.invoke(op, "Path" to dir.path, "Data" to key, "Session" to session, *args)
        }

    suspend fun export(uri: Uri, session: String, index: Json, side: String): Long = withContext(Dispatchers.IO) {
        val key = master(false)
        val dest = context.contentResolver.openFileDescriptor(uri, "wt") ?: error("无法创建文件")
        dest.use {
            // The native writer owns and closes the detached descriptor, including on failure.
            Bridge.invoke("recordExport", "Path" to dir.path, "Data" to key, "Session" to session,
                "ID" to index.str("ID"), "Rev" to index.getLong("Offset"), "Action" to side, "FD" to it.detachFd()).getLong("Bytes")
        }
    }
}
