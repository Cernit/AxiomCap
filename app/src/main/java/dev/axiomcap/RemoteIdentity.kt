package dev.axiomcap

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec

// Independent of the capture CA. Only SPKI and signatures cross JNI.
internal object RemoteIdentity {
    private const val alias = "dev.axiomcap.remote.v1"
    private const val provider = "AndroidKeyStore"

    private val keys by lazy {
        val store = KeyStore.getInstance(provider).apply { load(null) }
        if (!store.containsAlias(alias)) {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, provider).apply {
                initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                    .build())
                generateKeyPair()
            }
        }
        store.getEntry(alias, null) as KeyStore.PrivateKeyEntry
    }
    private val publicKey by lazy { keys.certificate.publicKey.encoded }
    val encoded: String get() = Base64.encodeToString(publicKey, Base64.NO_WRAP)

    fun sign(hash: ByteArray, digest: ByteArray): ByteArray {
        require(digest.size == 32 && MessageDigest.getInstance("SHA-256").digest(publicKey).contentEquals(hash))
        return Signature.getInstance("NONEwithECDSA").run {
            initSign(keys.privateKey)
            update(digest)
            sign()
        }
    }
}
