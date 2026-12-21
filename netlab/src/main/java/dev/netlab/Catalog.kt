package dev.netlab

import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import okio.ByteString.Companion.decodeHex
import okio.ByteString.Companion.encodeUtf8

private val json = "application/json; charset=utf-8".toMediaType()
private val binary = "application/octet-stream".toMediaType()

// Canonical encoding of netlab.v1.Item in inventory.proto. Keep the same bytes
// across all transports, including the two UTF-8 strings and packed varints.
internal val itemBytes = (
    "089601" +                       // 1  id = 150
    "1206e99d92e69fa0" +             // 2  name = 青柠
    "1d78563412" +                   // 3  color = 0x12345678
    "210807060504030201" +           // 4  serial = 0x0102030405060708
    "2a0300ff80" +                   // 5  icon
    "3205019601ac02" +               // 6  bins = [1, 150, 300]
    "3a0a0a06e69dade5b79e1002" +     // 7  store = {city: 杭州, level: 2}
    "4005" +                         // 8  adjustment = -3 (ZigZag)
    "4a0566727569744a056c6f63616c" + // 9  tags = [fruit, local]
    "500c"                           // 10 stock = 12
).decodeHex()

private val itemFrame = Buffer().writeByte(0).writeInt(itemBytes.size).write(itemBytes).readByteString()
private const val watch = "/netlab.v1.Inventory/Watch"

private class Group(val target: Target, val scene: Scene, val output: MutableList<Sample>) {
    fun http(
        title: String, method: String, path: String, hint: String, body: RequestBody? = null,
        status: Int = 200, type: String? = null, h2c: Boolean = false,
        pinning: PinningMode = PinningMode.NONE,
        configure: Request.Builder.() -> Unit = {},
    ) {
        val request = Request.Builder().url(target.base.trimEnd('/') + path).method(method, body)
            .apply(configure).build()
        val acceptance = target == Target.Acceptance
        output.add(HttpSample(title, request, waitForBreakpoints = acceptance, scene = scene, hint = hint,
            expectedCode = status.takeIf { target.echo || acceptance },
            expectedType = type.takeIf { target.echo || acceptance }, h2c = h2c, pinning = pinning))
    }
}

fun samples(target: Target): List<Sample> = buildList {
    target.validate()
    fun group(scene: Scene, populate: Group.() -> Unit) = Group(target, scene, this).populate()

    if (target == Target.Acceptance) {
        group(Scene.Acceptance) {
            http("分页 · 断点与重放", "GET", "/items?page=1", "将 page 改为 2，oak、lime 应变为 pine、fir。")
            http("广告 · 路径拦截", "GET", "/ads", "拦截 /ads 后应收到 403，检查服务端没有新增请求。")
            http("信息流 · 对照请求", "GET", "/feed", "只拦截 /ads 时，/feed 应照常返回 200。")
            http("大响应 · 弱网与 Cookie 检查", "GET", "/large", "对照限速前后的耗时，检查 Set-Cookie 属性。")
        }
        return@buildList
    }

    if (!target.echo) group(Scene.HTTP) { basic() }
    if (target.echo) {
        group(Scene.Shop) { shop() }
        group(Scene.Plugins) { plugins() }
    }
    group(Scene.Protobuf) { protobuf() }
    if (target.echo) {
        group(Scene.RPC) { rpc() }
        group(Scene.HTTP) { basic() }
    }
    group(Scene.Parameters) { parameters() }
    group(Scene.Streams) {
        if (target.echo) http("SSE · 库存推送", "GET", "/events",
            "观察 3 次增量更新及事件 ID，流结束后再看完整正文。", type = "text/event-stream") {
            header("Accept", "text/event-stream")
        }
        http("NDJSON · 分块响应", "GET", "/stream/5", "按行接收 5 个 JSON 对象，和 SSE 的事件边界对比。")
        if (target.socket.isNotBlank()) add(HttpSample("文本与二进制回显", socketRequest(target.socket),
            socket = true, scene = Scene.Streams, expectedCode = 101,
            hint = "在消息历史筛选发送与接收方向，查看二进制和关闭码 1000。"))
    }
    if (target.localServices) {
        val host = target.base.toHttpUrl().host
        add(MqttSample(host, v5 = false))
        add(MqttSample(host, v5 = true))
    }
    group(Scene.Transfer) { transfer() }
    group(Scene.Cache) {
        if (target.echo) {
            http("缓存 · 首次获取", "GET", "/theme/app.css?rev=1", "记录 ETag，并尝试隐藏静态资源。", type = "text/css")
            http("缓存 · 条件请求", "GET", "/theme/app.css?rev=1",
                "If-None-Match 命中时返回 304，无响应正文。", status = 304) {
                header("If-None-Match", "\"mint-1\"")
            }
            http("范围下载", "GET", "/bytes/65536", "检查 206、Content-Range 和 256 字节正文。", status = 206) {
                header("Range", "bytes=256-511")
            }
        }
        http("两次重定向", "GET", "/redirect/2", "沿同一个 X-NetLab-Id 找到两次 302 和最终响应。")
        http("空响应 · 204", "GET", "/status/204", "状态正常，正文长度为 0。", status = 204)
        http("未找到 · 404", "GET", "/status/404", "在异常筛选中定位客户端错误。", status = 404)
        http("服务错误 · 500", "GET", "/status/500", "在异常筛选中定位服务端错误。", status = 500)
    }
    if (target.echo) group(Scene.DNS) { dns() }
    if (target.base.startsWith("https://")) group(Scene.Pinning) { pinning() }
}

private fun Group.basic() {
    // Never downgrade a custom HTTPS root, even if it points at httpbin.
    if (target == Target.Public) {
        http("HTTP 明文", "GET", "/get", "无需解密即可查看本次 HTTP 请求。") {
            url("http://httpbin.org/get?plain=1")
        }
    }
    http("查询参数", "GET", "/get?q=抓包测试&tag=one&tag=two", "查看中文解码与同名 tag 的两个值。")
    http("JSON 数据", "POST", "/post", "在 JSON 检查器里查找 ids[1]。",
        """{"name":"NetLab","message":"你好","ids":[1,2,3]}""".toRequestBody(json))
    http("表单提交", "POST", "/post", "对比空格、加号、& 和等号在表单中的编码。", FormBody.Builder()
        .add("name", "NetLab").add("message", "中文 & a+b=c").build())
    http("文件上传", "POST", "/post", "查看 multipart 分隔符、文件名及中文内容。",
        MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("title", "NetLab")
            .addFormDataPart("file", "sample.txt", "Hello from NetLab!\n抓包测试".toRequestBody("text/plain".toMediaType()))
            .build())
    http("二进制上传", "PUT", "/put", "查看 4096 字节原始数据和十六进制。", ByteArray(4096) { it.toByte() }.toRequestBody(binary))
    http("局部更新", "PATCH", "/patch", "试着将 enabled 改为 false 后重放。", """{"enabled":true}""".toRequestBody(json))
    http("删除示例", "DELETE", "/delete?id=42", "验证按方法筛选和查询参数编辑。")
    http("仅响应头", "HEAD", "/get", "和 GET 的响应头及正文大小对比。")
    http("预检请求", "OPTIONS", "/anything", "查看 Origin 和预检方法。") {
        header("Origin", "https://netlab.example")
        header("Access-Control-Request-Method", "POST")
    }
    http("Cookie 与自定义头", "GET", "/cookies", "对照 Cookie 遮盖与普通请求头。") {
        header("Cookie", "theme=dark; lang=zh")
        header("X-NetLab-Example", "hello")
    }
}

private fun Group.parameters() {
    http("空值与重复参数", "GET", "/get?tag=lime&flag&empty=&tag=pear&plus=a%2Bb+c",
        "区分 flag 与 empty=，核对两个 tag 的顺序。")
    http("多层编码", "GET", "/get?state=eyJwYWdlIjoxfQ%3D%3D&next=%252Fv2%252Fitems",
        "对 state 做 Base64 解码得到 {\"page\":1}，next 解码两次得到 /v2/items。")
    http("JSON 路径与重复键", "POST", "/post", "区分带点的键、嵌套对象、重复键和数组下标。",
        """{"user.name":"one","user":{"name":"two"},"tag":"a","tag":"b","list":[null,42]}""".toRequestBody(json))
    http("XML 正文", "POST", "/post", "查看 UTF-8 文本与 XML 实体。",
        """<item id="150"><name>青柠 &amp; 梨</name></item>""".toRequestBody("application/xml; charset=utf-8".toMediaType()))
}

private fun Group.shop() {
    http("库存 · 变动前", "GET", "/v2/items?page=1&run=before", "把这条设为对比样本，items[0].stock 为 12。")
    http("慢请求 · 首次失败", "GET", "/v2/items?page=2", "约 900 ms 后收到 503，查看耗时排行与 Retry-After。", status = 503) {
        header("X-NetLab-Attempt", "1")
    }
    http("重试 · 同一地址", "GET", "/v2/items?page=2", "第二次请求标记为 2，返回 200。按路径查看两次耗时。") {
        header("X-NetLab-Attempt", "2")
    }
    http("库存 · 变动后", "GET", "/v2/items?page=1&run=after", "与第一条对比，响应正文只有库存从 12 变成 9。")
}

private fun Group.plugins() {
    for (id in listOf(150, 404)) {
        val ok = id == 150
        http(if (ok) "GraphQL · 查询" else "GraphQL · 业务错误", "POST", "/graphql",
            if (ok) "在 GraphQL 助手查看 FindItem 和变量 id。" else "HTTP 仍为 200，查看 errors 和 GraphQL 错误标签。",
            """{"operationName":"FindItem","query":"query FindItem(${'$'}id: Int!) { item(id: ${'$'}id) { name stock } }","variables":{"id":$id}}"""
                .toRequestBody(json))
    }
    for (count in listOf(1, 20)) {
        val ok = count == 1
        http(if (ok) "下单 · 业务成功" else "下单 · 库存不足", "POST", "/v2/orders",
            if (ok) "业务状态码为 0。用断点或快速改包只替换第二个 X-Tag。"
            else "HTTP 200、code 1001。将 count 改为 1 重放，应返回 code 0。",
            """{"id":150,"count":$count}""".toRequestBody(json)) {
            addHeader("X-Tag", "shop")
            addHeader("X-Tag", "android")
        }
    }
    http("被动检查 · 模拟数据", "POST", "/checks/profile?token=fixture-only",
        "仅用虚构值触发查询参数、明文、Cookie 和共享缓存提示。",
        """{"device_id":"fixture-only","password":"not-a-real-password"}""".toRequestBody(json))
    http("被动检查 · 对照", "GET", "/checks/public", "对照无敏感字段的响应，检查 Cookie 属性和缓存策略。")
}

private fun Group.protobuf() {
    if (target == Target.Public) {
        http("Protobuf · HTTP 明文", "POST", "/post",
            "无需解密即可检查请求中的 Item。公共站点可能拒绝明文，响应不含 Protobuf。",
            itemBytes.toRequestBody("application/protobuf".toMediaType())) {
            url("http://httpbin.org/post")
        }
    }
    http("Protobuf · 商品库存", "POST", if (target.echo) "/proto/item" else "/post",
        if (target.echo) "核对 #1 为 150、#2 为青柠、#3/#4 为定长整数。#10 从 12 变为 9。"
        else "请求是 67 字节的 Item。核对 #1 为 150、#10 为 12，响应为普通回显。",
        itemBytes.toRequestBody("application/protobuf".toMediaType()), type = "application/protobuf")
    if (target.echo) {
        http("Protobuf · Gzip", "POST", "/proto/gzip",
            "解压后与上一条对比，查看 #6 打包数组、#7 嵌套消息和两个 #9。",
            itemBytes.toRequestBody("application/x-protobuf".toMediaType()), type = "application/x-protobuf")
        http("Protobuf · 残缺消息", "GET", "/proto/incomplete",
            "HTTP 正文完整，消息的长度字段与实际数据不符。检查原始字节回退。", type = "application/protobuf")
    }
}

private fun Group.rpc() {
    fun call(title: String, hint: String, media: String, text: Boolean = false, native: Boolean = false) {
        val payload = if (text) itemFrame.base64().encodeUtf8() else itemFrame
        http(title, "POST", watch, hint, payload.toRequestBody(media.toMediaType()),
            type = media, h2c = native) {
            header("Accept", media)
            when {
                media.startsWith("application/grpc-web") -> {
                    header("X-Grpc-Web", "1")
                    header("grpc-accept-encoding", "gzip")
                }
                media.startsWith("application/connect") -> header("Connect-Protocol-Version", "1")
                native -> {
                    // Only the bundled presets use the additional h2c listener.
                    url(target.base.toHttpUrl().newBuilder().port(8766).encodedPath(watch).build())
                    header("TE", "trailers")
                }
            }
        }
    }
    call("gRPC-Web · 二进制", "查看两条库存消息、Gzip 帧和 grpc-status 0 尾部字段。",
        "application/grpc-web+proto")
    call("gRPC-Web · Base64", "HTTP 200、grpc-status 7。在异常筛选中查看 RPC 错误。",
        "application/grpc-web-text+proto", text = true)
    call("Connect · 服务端流", "查看两条 Protobuf 消息和单独的 JSON 流结束帧。", "application/connect+proto")
    if (target.localServices) {
        call("gRPC · HTTP/2 明文", "使用 8766 端口。核对 h2c 流 ID、两条消息及 HTTP 尾部的 grpc-status 0。",
            "application/grpc", native = true)
    }
}

private fun Group.transfer() {
    http("Gzip 压缩", "GET", "/gzip", "对照线上的压缩大小和解压后的 JSON。")
    if (target.echo) {
        for (encoding in listOf("deflate", "br", "zstd")) {
            val name = when (encoding) { "br" -> "Brotli"; "zstd" -> "Zstandard"; else -> "Deflate" }
            http("$name 压缩", "GET", "/encoding/$encoding", "切换原始字节与格式化预览，搜寻压缩正文中的 Lime。") {
                header("Accept-Encoding", encoding)
            }
        }
        http("大文件上传", "POST", "/upload", "上传 256 KiB，观察上行限速、服务端字节数和 SHA-256。",
            ByteArray(256 * 1024) { it.toByte() }.toRequestBody(binary))
        http("大正文下载", "GET", "/large", "下载 512 KiB，观察限速与持续抓包的分段查看。")
    }
    http("二进制下载", "GET", "/bytes/65536", "检查 64 KiB 的正文边界。")
    http("延迟 2 秒", "GET", "/delay/2", "观察请求时间线，尝试在等待中停止发送。")
}

private fun Group.dns() {
    // Only sent to the chosen echo server. Never consult the system resolver.
    val query = "123401000001000000000000046c696d6504746573740000010001".decodeHex()
    val media = "application/dns-message"
    http("DoH 报文 · POST", "POST", "/dns-query", "本地模拟 lime.test 的 A 记录，核对 192.0.2.42 和 TTL 60。",
        query.toRequestBody(media.toMediaType()), type = media) { header("Accept", media) }
    http("DoH 报文 · GET", "GET", "/dns-query?dns=${query.base64Url().trimEnd('=')}",
        "对照 Base64URL 查询参数和二进制应答。服务端不会发起外部解析。", type = media) {
        header("Accept", media)
    }
}

private fun Group.pinning() {
    val nscHint = if (target == Target.Public) {
        "network_security_config.xml 的 <pin-set> 仅绑定 pin.netlab.test；当前公共目标（httpbin.org）不会触发 NSC 固定，测试 NSC 固定请切至离线夹具 https://pin.netlab.test:<port>（tools/pin_origin.py）。"
    } else {
        "使用 network_security_config.xml 的真实 <pin-set>（host: pin.netlab.test），直连与开启绕过后均应返回 200（推荐配合 tools/pin_origin.py 验收）。"
    }
    http(
        "NSC <pin-set> · 系统证书固定",
        "GET",
        "/get?pin=nsc",
        nscHint,
        pinning = PinningMode.NETWORK_SECURITY_CONFIG,
    ) {
        if (target != Target.Public) {
            url(target.base.toHttpUrl().newBuilder().host("pin.netlab.test").encodedPath("/get")
                .addQueryParameter("pin", "nsc").build())
        }
    }
    http(
        "自定义 X509TrustManager · 真实 SPKI 固定",
        "GET",
        "/get?pin=trustmanager",
        "自定义 X509TrustManager 校验真实目标 SPKI 哈希；仅代理时拒绝，开启绕过后经上游链回放/Provider 返回 200（推荐使用 tools/pin_origin.py 离线夹具做四态验收）。",
        pinning = PinningMode.CUSTOM_TRUST_MANAGER,
    )
    http(
        "OkHttp CertificatePinner · 真实 SPKI 固定",
        "GET",
        "/get?pin=okhttp",
        "OkHttp CertificatePinner 固定真实目标 SPKI；开启绕过后经 Conscrypt 上游证书链回放返回 200。",
        pinning = PinningMode.OKHTTP_PINNER,
    )
    http(
        "自定义 HostnameVerifier · 握手后校验",
        "GET",
        "/get?pin=hostname",
        "自定义 HostnameVerifier 读取 SSLSession.peerCertificates 校验真实 SPKI；经上游链回放返回 200。",
        pinning = PinningMode.CUSTOM_HOSTNAME_VERIFIER,
    )
    http(
        "OkHttp Interceptor · 响应后 SPKI 校验",
        "GET",
        "/get?pin=interceptor",
        "模拟混淆/自研应用层固定：在 OkHttp Interceptor 中校验 response.handshake.peerCertificates 的真实 SPKI。",
        pinning = PinningMode.OKHTTP_INTERCEPTOR,
    )
}
