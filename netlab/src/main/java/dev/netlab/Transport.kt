package dev.netlab

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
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

class Transport(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .callTimeout(12, TimeUnit.SECONDS)
        .connectTimeout(6, TimeUnit.SECONDS)
        .build(),
    private val probeSocketFactory: SSLSocketFactory? = null,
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

    private val observedSpkiPins = ConcurrentHashMap<String, Set<String>>()

    private fun spkiPinBase64(cert: X509Certificate): String =
        Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(cert.publicKey.encoded)
        )

    internal fun isAxiomMitmCert(cert: X509Certificate): Boolean {
        if (cert.getExtensionValue(AXIOM_SHADOW_EXT_OID) != null) return true
        val issuer = cert.issuerX500Principal?.name.orEmpty()
        val subject = cert.subjectX500Principal?.name.orEmpty()
        return AXIOM_CA_CN in issuer ||
            AXIOM_CA_CN in subject ||
            LEGACY_AXIOM_CA_CN in issuer ||
            LEGACY_AXIOM_CA_CN in subject
    }

    internal suspend fun expectedPinsFor(host: String, port: Int): Set<String> {
        val lower = host.lowercase()
        if (lower == "pin.netlab.test") {
            return setOf(REAL_TEST_SERVER_PIN, REAL_TEST_ROOT_PIN)
        }
        if (lower == "httpbin.org") {
            // Stable Let's Encrypt roots: ISRG Root X2 (sent on wire by httpbin.org, valid until 2040)
            // and ISRG Root X1 (trust anchor, valid until 2035). For deterministic 4-state acceptance,
            // prefer the offline fixture tools/pin_origin.py (pin.netlab.test).
            return setOf(ISRG_ROOT_X2_PIN, ISRG_ROOT_X1_PIN)
        }
        val key = "$lower:$port"
        observedSpkiPins[key]?.let { return it }
        val probed = withContext(Dispatchers.IO) { probeLivePins(host, port) }
        if (probed.isNotEmpty()) {
            observedSpkiPins[key] = probed
            return probed
        }
        return setOf(REAL_TEST_SERVER_PIN)
    }

    private fun probeLivePins(host: String, port: Int): Set<String> = runCatching {
        val factory = probeSocketFactory ?: (SSLSocketFactory.getDefault() as SSLSocketFactory)
        Socket().use { raw ->
            raw.connect(InetSocketAddress(host, port), 4_000)
            (factory.createSocket(raw, host, port, true) as SSLSocket).use { sock ->
                sock.soTimeout = 4_000
                sock.startHandshake()
                val certs = sock.session.peerCertificates.filterIsInstance<X509Certificate>()
                // Never cache AxiomCap MITM certificates (with or without AxiomShadowExt).
                if (certs.isEmpty() || certs.any(::isAxiomMitmCert)) {
                    emptySet()
                } else {
                    certs.map(::spkiPinBase64).toSet()
                }
            }
        }
    }.getOrDefault(emptySet())

    private fun defaultSystemTrustManager(): X509TrustManager {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(null as KeyStore?)
        return tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
    }

    private suspend fun pinningClient(base: OkHttpClient, mode: PinningMode, host: String, port: Int): OkHttpClient {
        if (mode == PinningMode.NONE || mode == PinningMode.NETWORK_SECURITY_CONFIG) return base
        val pins = expectedPinsFor(host, port)
        return when (mode) {
            PinningMode.NONE, PinningMode.NETWORK_SECURITY_CONFIG -> base
            PinningMode.CUSTOM_TRUST_MANAGER -> {
                val systemTm = defaultSystemTrustManager()
                // This sample checks the pin only after the system validates the chain.
                @Suppress("CustomX509TrustManager")
                val pinningTm = object : X509TrustManager {
                    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
                        systemTm.checkClientTrusted(chain, authType)

                    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                        systemTm.checkServerTrusted(chain, authType)
                        val matched = chain.orEmpty().any { spkiPinBase64(it) in pins }
                        if (!matched) {
                            throw CertificateException("NetLab custom X509TrustManager SPKI pin mismatch for $host")
                        }
                    }

                    override fun getAcceptedIssuers(): Array<X509Certificate> = systemTm.acceptedIssuers
                }
                val ctx = SSLContext.getInstance("TLS").apply {
                    init(null, arrayOf(pinningTm), SecureRandom())
                }
                base.newBuilder()
                    .sslSocketFactory(ctx.socketFactory, pinningTm)
                    .build()
            }
            PinningMode.OKHTTP_PINNER -> {
                val pinner = CertificatePinner.Builder().apply {
                    for (pin in pins) add(host, "sha256/$pin")
                }.build()
                base.newBuilder().certificatePinner(pinner).build()
            }
            PinningMode.CUSTOM_HOSTNAME_VERIFIER -> {
                val defaultHv = HttpsURLConnection.getDefaultHostnameVerifier()
                val hv = HostnameVerifier { hostname, session ->
                    if (!defaultHv.verify(hostname, session)) return@HostnameVerifier false
                    val peerCerts = runCatching { session.peerCertificates }.getOrNull().orEmpty()
                    peerCerts.filterIsInstance<X509Certificate>().any { spkiPinBase64(it) in pins }
                }
                base.newBuilder().hostnameVerifier(hv).build()
            }
            PinningMode.OKHTTP_INTERCEPTOR -> {
                base.newBuilder()
                    .addNetworkInterceptor { chain ->
                        val response = chain.proceed(chain.request())
                        val peerCerts = response.handshake?.peerCertificates.orEmpty()
                            .filterIsInstance<X509Certificate>()
                        val matched = peerCerts.any { spkiPinBase64(it) in pins }
                        if (!matched) {
                            response.close()
                            throw SSLPeerUnverifiedException(
                                "NetLab OkHttp Interceptor SPKI pin mismatch for $host"
                            )
                        }
                        response
                    }
                    .build()
            }
        }
    }

    companion object {
        const val REAL_TEST_SERVER_PIN = "RlyxzhkE2utulq8oH22o4drFsK/jI/PUnaCe9wGNHNE="
        const val REAL_TEST_ROOT_PIN = "iI8Uk8hkfhVX7+8UdgCUkdLMIppiTnO7tyw0O1vUq90="
        const val ISRG_ROOT_X2_PIN = "diGVwiVYbubAI3RW4hB9xU8e/CH2GnkuvVFZE8zmgzI="
        const val ISRG_ROOT_X1_PIN = "C5+lpZ7tcVwmwQIMcRtPbsQtWLABXhQzejna0wHFr8M="
        internal const val AXIOM_SHADOW_EXT_OID = "1.3.6.1.3.4158.1"
        internal const val AXIOM_CA_CN = "CN=AxiomCapCa"
        internal const val LEGACY_AXIOM_CA_CN = "CN=AxiomCap Debug CA"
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
                            http(request, pinningClient(base, sample.pinning, request.url.host, request.url.port))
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
