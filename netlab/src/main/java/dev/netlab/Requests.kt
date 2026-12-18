package dev.netlab

import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody

data class Target(val base: String, val socket: String) {
    companion object {
        val Public = Target("https://httpbin.org", "wss://ws.postman-echo.com/raw")
        val Emulator = Target("http://10.0.2.2:8765", "ws://10.0.2.2:8765/ws")
        val Usb = Target("http://127.0.0.1:8765", "ws://127.0.0.1:8765/ws")
        val Acceptance = Target("http://10.0.2.2:8888", "")
    }

    fun validate() {
        val url = base.toHttpUrlOrNull()
        require(url != null && url.query == null && url.fragment == null &&
            url.username.isEmpty() && url.password.isEmpty()) {
            "请填写 HTTP(S) 根地址，可以带路径，不含账号、查询参数和片段"
        }
        if (socket.isNotBlank()) socketRequest(socket)
    }
}

private fun socketRequest(url: String): Request {
    require(url.startsWith("ws://") || url.startsWith("wss://")) { "回显地址应以 ws:// 或 wss:// 开头" }
    return Request.Builder().url(url).build()
}

data class Sample(
    val title: String,
    val request: Request,
    val socket: Boolean = false,
    val waitForBreakpoints: Boolean = false
) {
    val method get() = if (socket) "WS" else request.method
    val url get() = request.url.toString().let { if (socket) it.replaceFirst("http", "ws") else it }
}

private val json = "application/json; charset=utf-8".toMediaType()
private val binary = "application/octet-stream".toMediaType()

fun samples(target: Target): List<Sample> = buildList {
    target.validate()
    val base = target.base.trimEnd('/')
    fun addHttp(
        title: String, method: String, path: String, body: RequestBody? = null,
        configure: Request.Builder.() -> Unit = {}
    ) {
        val request = Request.Builder().url(base + path).method(method, body).apply(configure).build()
        add(Sample(title, request, waitForBreakpoints = target == Target.Acceptance))
    }

    if (target == Target.Acceptance) {
        addHttp("分页 · 断点与重放", "GET", "/items?page=1")
        addHttp("广告 · 路径拦截", "GET", "/ads")
        addHttp("信息流 · 对照请求", "GET", "/feed")
        addHttp("大响应 · 弱网与 Cookie 检查", "GET", "/large")
        return@buildList
    }

    addHttp("查询参数", "GET", "/get?q=抓包测试&tag=one&tag=two")
    addHttp("JSON 数据", "POST", "/post", """{"name":"NetLab","message":"你好","ids":[1,2,3]}""".toRequestBody(json))
    addHttp("表单提交", "POST", "/post", FormBody.Builder()
        .add("name", "NetLab").add("message", "中文 & a+b=c").build())
    addHttp("文件上传", "POST", "/post", MultipartBody.Builder().setType(MultipartBody.FORM)
        .addFormDataPart("title", "NetLab")
        .addFormDataPart("file", "sample.txt", "Hello from NetLab!\n抓包测试".toRequestBody("text/plain".toMediaType()))
        .build())
    addHttp("二进制上传", "PUT", "/put", ByteArray(4096) { it.toByte() }.toRequestBody(binary))
    addHttp("局部更新", "PATCH", "/patch", """{"enabled":true}""".toRequestBody(json))
    addHttp("删除示例", "DELETE", "/delete?id=42")
    addHttp("仅响应头", "HEAD", "/get")
    addHttp("预检请求", "OPTIONS", "/anything") {
        header("Origin", "https://netlab.example")
        header("Access-Control-Request-Method", "POST")
    }
    addHttp("Cookie 与自定义头", "GET", "/cookies") {
        header("Cookie", "theme=dark; lang=zh")
        header("X-NetLab-Example", "hello")
    }
    // A custom HTTPS target must never be silently downgraded to HTTP.
    if (base == Target.Public.base) {
        addHttp("HTTP 明文", "GET", "/get") { url("http://httpbin.org/get?plain=1") }
    }
    addHttp("两次重定向", "GET", "/redirect/2")
    addHttp("Gzip 压缩", "GET", "/gzip")
    addHttp("流式响应", "GET", "/stream/5")
    addHttp("二进制下载", "GET", "/bytes/65536")
    addHttp("延迟 2 秒", "GET", "/delay/2")
    addHttp("未找到 · 404", "GET", "/status/404")
    addHttp("服务错误 · 500", "GET", "/status/500")
    if (target.socket.isNotBlank()) add(Sample("文本与二进制回显", socketRequest(target.socket), socket = true))
}

val methods = listOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")

data class Draft(
    val method: String = "GET",
    val url: String,
    val headers: String = "",
    val body: String = ""
) {
    val allowsBody get() = method != "GET" && method != "HEAD"

    fun sample(): Sample {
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
            body.toRequestBody(if (hasContentType) null else "text/plain".toMediaType())
        } else null
        return Sample("自定义请求", builder.method(method, content).build())
    }
}
