package dev.netlab

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.IOException
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class Exchange(
    val code: Int,
    val protocol: String,
    val bytes: Long,
    val headers: String,
    val preview: String,
    val truncated: Boolean = false,
    val mediaType: String? = null,
    val bodyChanged: Boolean = false,
)

data class Record(
    val sample: Sample,
    val id: String,
    val time: String,
    val elapsedMs: Long,
    val sent: String,
    val response: Exchange?,
    val error: String?,
    val batchId: String? = null,
) {
    // Intentional 4xx/5xx responses are useful samples. A difference can also
    // be the expected result of a breakpoint, mock or rewrite in AxiomCap.
    val difference: String? get() {
        val reply = response ?: return null
        return when {
            sample.expectedCode != null && sample.expectedCode != reply.code -> "原始状态应为 ${sample.expectedCode}"
            sample.expectedType != null && sample.expectedType != reply.mediaType -> "原始类型应为 ${sample.expectedType}"
            reply.bodyChanged -> "正文与回显服务的 SHA-256 不符"
            else -> null
        }
    }
}

private const val MAX_READ = 1024L * 1024
private const val PREVIEW = 2048L
private const val WS_TEXT = "NetLab · 你好"
private val wsBytes = byteArrayOf(0, 1, 2, 3, 127, -1).toByteString()

internal fun MediaType.isText() = type == "text" || type == "multipart" ||
    listOf("json", "xml", "form", "javascript", "grpc-web-text").any { it in subtype }

private fun Buffer.preview(type: MediaType?): String {
    val length = minOf(size, PREVIEW)
    val more = size > length
    val value = if (type?.isText() == true) readString(length, type.charset(Charsets.UTF_8) ?: Charsets.UTF_8)
        else readByteString(minOf(length, 128L)).hex()
    return value + if (more || !exhausted()) "…" else ""
}

private fun Request.describe(socket: Boolean): String = buildString {
    append(headers)
    if (socket) {
        append("\n文本  $WS_TEXT\n二进制  ${wsBytes.hex()}")
    } else if (body != null) {
        val payload = checkNotNull(body)
        val type = payload.contentType() ?: header("Content-Type")?.toMediaTypeOrNull()
        if (payload.contentType() != null) appendLine("Content-Type: $type")
        val buffer = Buffer()
        payload.writeTo(buffer)
        appendLine("请求体  ${buffer.size} B")
        val previewType = if (header("Content-Encoding") == null) type ?: "text/plain".toMediaType() else null
        append("\n" + buffer.preview(previewType))
    }
}

private fun Response.exchange(): Exchange {
    val buffer = Buffer()
    body?.source()?.let { source ->
        while (buffer.size <= MAX_READ) {
            if (source.read(buffer, minOf(8192L, MAX_READ + 1 - buffer.size)) == -1L) break
        }
    }
    val size = buffer.size
    val summary = generateSequence(this) { it.priorResponse }.toList().asReversed().joinToString("\n") {
        "${it.code}  ${it.request.url}\n${it.networkResponse?.headers ?: it.headers}"
    }
    val trailers = if (networkResponse != null && size <= MAX_READ) trailers().toString() else ""
    val headers = if (trailers.isBlank()) summary else summary + "\n尾部字段\n" + trailers
    val connection = listOfNotNull(protocol.toString(), handshake?.tlsVersion?.javaName).joinToString(" · ")
    val type = body?.contentType()
    // OkHttp removes Content-Encoding after transparent gzip decoding. Keep
    // other encodings as wire bytes rather than interpreting them as UTF-8.
    val previewType = type.takeIf { header("Content-Encoding") == null }
    val original = header("X-NetLab-Body-SHA256")
    val changed = original != null && request.method != "HEAD" && size <= MAX_READ &&
        original.matches(Regex("[0-9a-fA-F]{64}")) && !buffer.sha256().hex().equals(original, ignoreCase = true)
    return Exchange(code, connection, minOf(size, MAX_READ), headers, buffer.preview(previewType),
        size > MAX_READ, type?.let { "${it.type}/${it.subtype}" }, changed)
}

class Transport(private val client: OkHttpClient = OkHttpClient.Builder()
    .callTimeout(12, TimeUnit.SECONDS)
    .connectTimeout(6, TimeUnit.SECONDS)
    .build()
) {
    // Request and response breakpoints can each wait for 60 seconds.
    private val breakpointClient = client.newBuilder()
        .callTimeout(135, TimeUnit.SECONDS)
        .readTimeout(135, TimeUnit.SECONDS)
        .writeTimeout(135, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private fun OkHttpClient.grpc() = newBuilder().protocols(listOf(Protocol.H2_PRIOR_KNOWLEDGE))
        .followRedirects(false).build()
    private val grpcClient = client.grpc()
    private val breakpointGrpcClient = breakpointClient.grpc()

    private fun pinningClient(base: OkHttpClient, mode: PinningMode, host: String): OkHttpClient =
        when (mode) {
            PinningMode.NONE, PinningMode.NETWORK_SECURITY_CONFIG -> base
            PinningMode.CUSTOM_TRUST_MANAGER -> {
                val rejectingTm = object : X509TrustManager {
                    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                        throw CertificateException("NetLab custom X509TrustManager pin mismatch")
                    }
                    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                }
                val ctx = SSLContext.getInstance("TLS").apply {
                    init(null, arrayOf(rejectingTm), SecureRandom())
                }
                base.newBuilder()
                    .sslSocketFactory(ctx.socketFactory, rejectingTm)
                    .build()
            }
            PinningMode.OKHTTP_PINNER -> {
                val pinner = CertificatePinner.Builder()
                    .add(host, "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")
                    .build()
                base.newBuilder().certificatePinner(pinner).build()
            }
        }

    suspend fun send(sample: Sample, batchId: String? = null): Record {
        val id = UUID.randomUUID().toString().take(8)
        val time = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))
        val start = System.nanoTime()
        var response: Exchange? = null
        var sent = ""
        var error: String? = null
        try {
            response = when (sample) {
                is MqttSample -> {
                    sent = sample.describe(id)
                    sample.send(id, client.dispatcher.executorService)
                }
                is HttpSample -> {
                    val request = sample.request.newBuilder().header("X-NetLab-Id", id).apply {
                        if (sample.request.header("User-Agent") == null) header("User-Agent", "NetLab/1.0")
                        if (batchId != null) header("X-NetLab-Run", batchId)
                        if (sample.waitForBreakpoints && !sample.h2c && !sample.socket) header("Connection", "close")
                    }.build()
                    sent = request.describe(sample.socket)
                    when {
                        sample.socket -> websocket(request)
                        sample.h2c -> http(request, if (sample.waitForBreakpoints) breakpointGrpcClient else grpcClient)
                        sample.pinning != PinningMode.NONE -> {
                            val base = if (sample.waitForBreakpoints) breakpointClient else client
                            http(request, pinningClient(base, sample.pinning, request.url.host))
                        }
                        sample.waitForBreakpoints -> http(request, breakpointClient)
                        else -> http(request, client)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = "${e.javaClass.simpleName}  ${e.message.orEmpty()}"
        }
        return Record(sample, id, time, (System.nanoTime() - start) / 1_000_000, sent, response, error, batchId)
    }

    private suspend fun http(request: Request, httpClient: OkHttpClient) = suspendCancellableCoroutine { continuation ->
        val call = httpClient.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)
            override fun onResponse(call: Call, response: Response) {
                continuation.resumeWith(runCatching { response.use { it.exchange() } })
            }
        })
    }

    private suspend fun websocket(request: Request): Exchange = withTimeoutOrNull(12_000) {
        suspendCancellableCoroutine { continuation ->
            val socket = client.newWebSocket(request, object : WebSocketListener() {
                lateinit var handshake: Response
                var gotText = false
                var binary = false

                override fun onOpen(webSocket: WebSocket, response: Response) {
                    handshake = response
                    webSocket.send(WS_TEXT)
                    webSocket.send(wsBytes)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (text == WS_TEXT) gotText = true
                    if (gotText && binary) webSocket.close(1000, "done")
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    if (bytes == wsBytes) binary = true
                    if (gotText && binary) webSocket.close(1000, "done")
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (!gotText || !binary) {
                        continuation.resumeWithException(IOException("缺少回显，连接已关闭 ($code)"))
                        return
                    }
                    continuation.resume(Exchange(handshake.code, "WebSocket",
                        WS_TEXT.toByteArray().size.toLong() + wsBytes.size, handshake.headers.toString(),
                        "文本  $WS_TEXT\n二进制  ${wsBytes.hex()}\n关闭码  $code"))
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    continuation.resumeWithException(t)
                }
            })
            continuation.invokeOnCancellation { socket.cancel() }
        }
    } ?: throw IOException("等待 WebSocket 回显超时")
}
