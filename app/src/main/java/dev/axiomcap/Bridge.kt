package dev.axiomcap

import android.net.Uri
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

typealias Json = JSONObject

fun json(vararg fields: Pair<String, Any?>) =
    Json().apply { fields.forEach { put(it.first, it.second) } }

fun JSONArray.objects() = List(length()) { getJSONObject(it) }

fun Json.str(key: String) = if (isNull(key)) "" else optString(key)

fun Json.copy() = Json(toString())

// Present old archives with the current label without changing their stored content.
fun String.sourceLabel() = (if (this == "VPN · 调试证书") "VPN · HTTPS 抓包" else this).recordLabel()

fun Json.title() = str("Host").ifBlank { str("IP").ifBlank { uiText(R.string.unknown_target) } }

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
    // Keep picker results in Android for the duration of one call only.
    // The engine requests the descriptor after it verifies the entire file.
    private val exports = ConcurrentHashMap<String, Uri>()

    internal fun exportDocument(operation: String, uri: Uri, root: String, scope: String, request: Json): Json {
        check(exports.putIfAbsent(operation, uri) == null) { "busy" }
        return try {
            forRecord(request.str("sessionId"), "sessionExport", "Path" to root,
                "Token" to operation, "Action" to scope, "Read" to request)
        } finally {
            exports.remove(operation)
        }
    }

    @JvmStatic
    private fun openExport(operation: String): Int {
        val uri = exports[operation] ?: return -1
        return app.contentResolver.openFileDescriptor(uri, "wt")?.detachFd() ?: -1
    }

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

    @JvmStatic
    private fun controlReady() {
        app.mainExecutor.execute { app.capture.takeRemote() }
    }

    @JvmStatic
    private fun remoteChanged() {
        app.mainExecutor.execute { app.tasks.launch { app.remote.refresh() } }
    }

    @JvmStatic
    private fun signRemote(keyHash: ByteArray, digest: ByteArray) = RemoteIdentity.sign(keyHash, digest)

    @JvmStatic
    private fun signCertificate(keyHash: ByteArray, digest: ByteArray) =
        AxiomCapCa.signDigest(keyHash, digest)

    fun bytes(op: String, vararg args: Pair<String, Any?>) =
        call(json("Op" to op, *args).toString().toByteArray())

    fun invoke(op: String, vararg args: Pair<String, Any?>): Json {
        val data = bytes(op, *args)
        if (data.isEmpty()) return Json()
        val reply = Json(String(data))
        if (reply.has("Error")) error(reply.str("Error"))
        return reply
    }

    // Scope only a referenced session or record. Capture refresh, imports and
    // remote requests continue to use the ordinary engine during practice.
    internal fun forRecord(id: String, op: String, vararg args: Pair<String, Any?>): Json =
        invoke(op, "Practice" to app.practice?.tokenFor(id), *args)
}
