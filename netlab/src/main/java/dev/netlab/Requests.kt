package dev.netlab

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.decodeHex

private const val EMULATOR = "http://10.0.2.2:8765"
private const val USB = "http://127.0.0.1:8765"

data class Target(
    val base: String,
    val socket: String,
    // Custom httpbin-compatible servers must opt in to the NetLab-specific routes.
    val echo: Boolean = base == EMULATOR || base == USB,
    val lanHost: String? = null,
) {
    companion object {
        val Public = Target("https://httpbin.org", "wss://ws.postman-echo.com/raw")
        val Emulator = Target(EMULATOR, "ws://10.0.2.2:8765/ws")
        val Usb = Target(USB, "ws://127.0.0.1:8765/ws")
        val Acceptance = Target("http://10.0.2.2:8888", "")

        fun lan(host: String): Target {
            val parts = host.split('.').map { it.toIntOrNull() }
            require(parts.size == 4 && parts.all { it != null && it in 0..255 } &&
                parts.joinToString(".") == host && (parts[0] == 10 ||
                parts[0] == 172 && parts[1] in 16..31 || parts[0] == 192 && parts[1] == 168)) {
                "请填写电脑的局域网 IPv4 地址，如 192.168.1.10"
            }
            return Target("http://$host:8765", "ws://$host:8765/ws", echo = true, lanHost = host)
        }
    }

    // Additional TCP listeners are only on loopback on the developer's PC.
    val localServices get() = echo && lanHost == null && (base == EMULATOR || base == USB)

    fun validate() {
        val url = base.toHttpUrlOrNull()
        require(url != null && url.query == null && url.fragment == null &&
            url.username.isEmpty() && url.password.isEmpty()) {
            "请填写 HTTP(S) 根地址，可以带路径，不含账号、查询参数和片段"
        }
        require(!echo || url.host != "httpbin.org" && base != Acceptance.base) {
            "公共和验收目标不提供 NetLab 回显服务"
        }
        if (socket.isNotBlank()) socketRequest(socket)
    }
}

internal fun socketRequest(url: String): Request {
    require(url.startsWith("ws://") || url.startsWith("wss://")) { "回显地址应以 ws:// 或 wss:// 开头" }
    val request = Request.Builder().url(url).build()
    require(request.url.username.isEmpty() && request.url.password.isEmpty() && request.url.fragment == null) {
        "WebSocket 地址不能含账号或片段"
    }
    return request
}

enum class Scene(val title: String) {
    HTTP("HTTP 基础"),
    Parameters("参数与编解码"),
    Shop("商城 · 库存与重试"),
    Plugins("插件与改写"),
    Protobuf("Protobuf"),
    RPC("RPC 消息"),
    Streams("流与长连接"),
    Transfer("压缩与弱网"),
    Cache("缓存与异常"),
    DNS("DNS 报文"),
    Pinning("证书固定"),
    Acceptance("抓包验收"),
    Custom("自定义"),
}

enum class PinningMode {
    NONE,
    NETWORK_SECURITY_CONFIG,
    CUSTOM_TRUST_MANAGER,
    OKHTTP_PINNER,
    CUSTOM_HOSTNAME_VERIFIER,
    OKHTTP_INTERCEPTOR,
}

sealed interface Sample {
    val title: String
    val scene: Scene
    val hint: String
    val method: String
    val url: String
    val path: String
    val expectedCode: Int? get() = null
    val expectedType: String? get() = null
    val editable: Boolean get() = false
    fun toDraft(): Draft? = null

    fun matches(query: String): Boolean {
        val text = query.trim()
        if (text.isEmpty()) return true
        if (text.uppercase() in methods || text.equals("WS", true) || text.equals("MQTT", true)) {
            return method.equals(text, true)
        }
        return listOf(scene.title, title, path, method, hint, expectedType.orEmpty()).any {
            it.contains(text, ignoreCase = true)
        }
    }
}

data class HttpSample(
    override val title: String,
    val request: Request,
    val socket: Boolean = false,
    val waitForBreakpoints: Boolean = false,
    override val scene: Scene = Scene.Custom,
    override val hint: String = "",
    override val expectedCode: Int? = null,
    override val expectedType: String? = null,
    val h2c: Boolean = false,
    val pinning: PinningMode = PinningMode.NONE,
) : Sample {
    override val method get() = if (socket) "WS" else request.method
    override val url get() = request.url.toString().let { if (socket) it.replaceFirst("http", "ws") else it }
    override val path get() = if (socket || url.startsWith("http://httpbin.org/")) url else
        request.url.encodedPath + (request.url.query?.let { "?$it" } ?: "")
    override val editable: Boolean get() {
        if (socket || h2c || pinning != PinningMode.NONE || method !in methods) return false
        val body = request.body ?: return true
        return body.contentType()?.type != "multipart" && body.contentLength() in 0L..16384L
    }

    // Copy the original template, never the generated IDs or transport headers.
    override fun toDraft(): Draft? {
        if (!editable) return null
        val body = request.body
        val type = body?.contentType()
        val bytes = Buffer().also { body?.writeTo(it) }.readByteString()
        val declared = type ?: request.header("Content-Type")?.toMediaTypeOrNull()
        val text = declared?.isText() != false && request.header("Content-Encoding") == null &&
            (declared?.charset(Charsets.UTF_8) ?: Charsets.UTF_8) == Charsets.UTF_8 &&
            bytes.utf8().toByteArray().contentEquals(bytes.toByteArray())
        val headers = buildList {
            request.headers.forEach { (name, value) -> add("$name: $value") }
            if (type != null) add("Content-Type: $type")
        }
        return Draft(method, url, headers.joinToString("\n"), if (text) bytes.utf8() else bytes.hex(),
            if (text) BodyFormat.Text else BodyFormat.Hex)
    }
}

val methods = listOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")
enum class BodyFormat(val label: String) { Text("UTF-8"), Hex("Hex"), Base64("Base64") }

data class Draft(
    val method: String = "GET",
    val url: String,
    val headers: String = "",
    val body: String = "",
    val format: BodyFormat = BodyFormat.Text,
) {
    val allowsBody get() = method != "GET" && method != "HEAD"

    fun sample(): HttpSample {
        require(method in methods)
        val endpoint = url.trim().toHttpUrlOrNull() ?: error("请填写完整的 HTTP(S) 地址")
        val builder = Request.Builder().url(endpoint)
        var hasContentType = false
        headers.lineSequence().forEachIndexed { index, line ->
            if (line.isBlank()) return@forEachIndexed
            val name = line.substringBefore(':').trim()
            require(':' in line && name.isNotEmpty()) { "第 ${index + 1} 行应为 Name: Value" }
            if (name.equals("Content-Type", ignoreCase = true)) hasContentType = true
            builder.addHeader(name, line.substringAfter(':').trim())
        }
        val needsBody = method in listOf("POST", "PUT", "PATCH")
        val content = if (needsBody || allowsBody && body.isNotEmpty()) {
            val type = when {
                hasContentType -> null
                format == BodyFormat.Text -> "text/plain".toMediaType()
                else -> "application/octet-stream".toMediaType()
            }
            when (format) {
                BodyFormat.Text -> body.toRequestBody(type)
                BodyFormat.Hex -> {
                    val hex = body.filterNot { it.isWhitespace() }
                    require(hex.length % 2 == 0 && hex.all { it in "0123456789abcdefABCDEF" }) {
                        "Hex 应为成对的十六进制字符，可用空格或换行分隔"
                    }
                    hex.decodeHex().toRequestBody(type)
                }
                BodyFormat.Base64 -> requireNotNull(body.decodeBase64()) { "请检查 Base64 内容" }.toRequestBody(type)
            }
        } else null
        return HttpSample("自定义请求", builder.method(method, content).build())
    }
}
