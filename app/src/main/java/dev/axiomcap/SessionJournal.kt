package dev.axiomcap

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

// Editor drafts and search terms must never enter SharedPreferences, exported
// captures or the activity Bundle. Only the local UI can read this sidecar.
internal class SessionJournal(context: Context) {
    private val root = File(context.noBackupFilesDir, "session-views")
    private companion object {
        val lock = Mutex()
    }
    private val key: SecretKey by lazy {
        val alias = "axiom.session.views.v1"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
            generateKey()
        }
    }

    private fun file(id: String): AtomicFile {
        require(id.isNotEmpty())
        return AtomicFile(File(root, UUID.nameUUIDFromBytes(id.toByteArray()).toString()))
    }

    suspend fun read(id: String): Json? = withContext(Dispatchers.IO) {
        lock.withLock {
            val target = file(id)
            val data = try {
                target.openRead().use { it.readBytes() }
            } catch (e: FileNotFoundException) {
                if (target.baseFile.exists()) throw e
                return@withLock null
            }
            require(data.size >= 28)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, 0, 12))
            cipher.updateAAD(id.toByteArray())
            Json(cipher.doFinal(data, 12, data.size - 12).decodeToString()).also {
                require(it.getInt("version") == 1)
            }
        }
    }

    suspend fun write(id: String, text: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(id.toByteArray())
            val encrypted = cipher.doFinal(text.toByteArray())
            check(cipher.iv.size == 12)
            val target = file(id)
            val out = target.startWrite()
            try {
                out.write(cipher.iv)
                out.write(encrypted)
                target.finishWrite(out)
            } catch (e: Exception) {
                target.failWrite(out)
                throw e
            }
        }
    }

    suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        lock.withLock { file(id).delete() }
    }
}
