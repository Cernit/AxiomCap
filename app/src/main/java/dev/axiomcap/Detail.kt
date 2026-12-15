package dev.axiomcap

import android.net.InetAddresses
import android.util.Base64
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONTokener

private fun Json.body() = Base64.decode(str("Body"), Base64.DEFAULT)

private fun Json.headers(mask: Boolean = false): String {
    val h = optJSONObject("Headers") ?: return ""
    return h.keys()
        .asSequence()
        .sorted()
        .flatMap { k ->
            val values = h.getJSONArray(k)
            (0 until values.length()).map {
                val secret =
                    k.lowercase() in
                        setOf(
                            "authorization",
                            "proxy-authorization",
                            "cookie",
                            "set-cookie",
                            "x-api-key",
                        )
                k + ": " + if (mask && secret) "••••••" else values.getString(it)
            }
        }
        .joinToString("\n")
}

private fun Json.gzip() =
    optJSONObject("Headers")?.optJSONArray("Content-Encoding")?.optString(0) == "gzip"

private fun ByteArray.text(): String? =
    runCatching { decodeToString(throwOnInvalidSequence = true) }
        .getOrNull()
        ?.takeUnless { '\u0000' in it }

@Composable
fun Detail(app: CapApp, create: (Json) -> Unit) {
    val id = app.selected
    val summary = app.rows.firstOrNull { it.str("ID") == id }
    var record by remember { mutableStateOf<Json?>(null) }
    var original by remember { mutableStateOf<Json?>(null) }
    var edit by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var issue by remember { mutableStateOf("") }
    LaunchedEffect(summary?.toString()) {
        withContext(Dispatchers.Default) {
            runCatching { Bridge.invoke("detail", "ID" to id) }
                .onSuccess { x ->
                    record = x
                    if (x.str("Parent") != "")
                        original =
                            runCatching { Bridge.invoke("detail", "ID" to x.str("Parent")) }
                                .getOrNull()
                }
                .onFailure {
                    issue = it.message.orEmpty()
                    record = null
                }
        }
    }
    fun back() {
        app.selected = ""
    }
    val x = record
    if (x == null) {
        Page("流量详情", ::back) { Empty(Glyph.Info, issue.ifEmpty { "读取记录中" }, "") }
        return
    }
    fun resolve(action: String, modified: Json? = null) {
        val ticket = if (modified != null) token else x.str("Ticket")
        app.work {
            Bridge.invoke("resolve", "Token" to ticket, "Action" to action, "Edit" to modified)
            edit = ""
            app.refresh()
            app.message = action
        }
    }
    if (edit != "") {
        if (edit != "重放" && (token != x.str("Ticket") || !x.ticket())) {
            Page("断点已失效", { edit = "" }) { Empty(Glyph.Info, x.str("State"), "未提交的修改不会发送") }
        } else {
            Editor(
                edit,
                x.getJSONObject(if (edit == "响应") "Response" else "Request"),
                { edit = "" },
            ) {
                if (edit == "重放") app.replay(x, it) else resolve("修改放行", it)
            }
        }
        return
    }
    val color = if (x.str("State") == "已阻断") Danger else Pine
    val request = x.str("State") == "等待请求"
    Page(
        if (x.str("Parent") == "") "流量详情" else "重放结果",
        ::back,
        action = { if (x.optBoolean("CanReplay") && !x.ticket()) Link("独立重放") { edit = "重放" } },
    ) {
        Scroll {
            if (x.ticket())
                Panel {
                    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
                    LaunchedEffect(Unit) {
                        while (isActive) {
                            now = System.currentTimeMillis()
                            delay(500)
                        }
                    }
                    Label(
                        (if (request) "请求尚未发送" else "响应尚未交付") +
                            " · " +
                            ((x.optLong("Deadline") - now + 999) / 1000).coerceAtLeast(0) +
                            " 秒",
                        size = 17,
                        color = Gold,
                        bold = true,
                    )
                    Label(
                        if (request) "修改会影响原始请求。终止后不会发往服务端。" else "服务端可能已执行。终止交付不能撤销操作。",
                        size = 13,
                        color = Muted,
                    )
                    HLine {
                        Act("编辑放行", Modifier.weight(1f)) {
                            token = x.str("Ticket")
                            edit = if (request) "请求" else "响应"
                        }
                        Act("原样放行", bg = Mist, fg = Pine) { resolve("原样放行") }
                        Link("终止", Danger) { resolve("已终止") }
                    }
                }
            Panel {
                HLine {
                    Badge(x.str("Method").ifEmpty { x.str("Protocol") }, color)
                    Label(
                        x.title(),
                        size = 17,
                        color = Ink,
                        bold = true,
                        modifier = Modifier.weight(1f),
                    )
                    if (x.optInt("Code") > 0) Badge(x.str("Code"), Blue)
                }
                if (x.str("Path").isNotEmpty())
                    SelectionContainer { Label(x.str("Path"), size = 14, mono = true) }
                Label(
                    "${x.str("State")}  ·  ${x.str("Source")}  ·  ${x.str("Protocol")}",
                    size = 14,
                    color = color,
                    bold = true,
                )
                val endpoint =
                    x.str("IP").ifEmpty { "地址未知" } +
                        if (x.optInt("Port") > 0) " · 端口 " + x.str("Port") else ""
                Label(
                    x.str("App").ifEmpty { "归属未知" } + "  ·  " + endpoint,
                    size = 13,
                    color = Muted,
                )
                if (x.str("Connection") != "")
                    SelectionContainer {
                        Label("连接 · " + x.str("Connection").take(12), size = 13, color = Muted)
                    }
                Label(
                    stamp(x.optLong("At"), "MM-dd HH:mm:ss.SSS") +
                        "  ·  ${x.optLong("Duration")} ms  ·  " +
                        bytes(x.optLong("Size")),
                    size = 13,
                    color = Muted,
                )
                if (x.str("Note") != "") Label(x.str("Note"), size = 13, color = Gold)
                listOf("RequestAction" to "请求", "ResponseAction" to "响应").forEach { (key, label) ->
                    if (x.str(key) != "") Label("$label · " + x.str(key), size = 13, color = Pine)
                }
                if (!x.optBoolean("CanReplay") && !x.ticket())
                    Label("缺少完整可复用的请求，无法重放", size = 13, color = Muted)
            }
            if (x.str("Parent") != "") {
                if (original == null) Label("原始记录不在当前内存中", size = 13, color = Gold)
                else Comparison(original!!, x) { app.selected = x.str("Parent") }
            }
            x.hits().forEach { hit ->
                Panel {
                    Label("命中规则 · " + hit.str("Name"), size = 15, color = Ink, bold = true)
                    val rule = app.rules.find { it.str("ID") == hit.str("ID") }
                    if (rule == null) Label("规则已删除", size = 13, color = Muted)
                    else {
                        Label("当前条件 · " + rule.conditions(), size = 13, color = Muted)
                        HLine {
                            Link("查看规则") { create(rule) }
                            if (rule.optBoolean("Enabled"))
                                Link("停用规则", Danger) {
                                    app.update(rule.copy().put("Enabled", false))
                                }
                        }
                    }
                }
            }
            if (x.str("Parent") == "" && x.str("Source") != "离线明文")
                Panel {
                    Label("以当前目标创建规则", size = 14, color = Ink, bold = true)
                    fun draft(action: String): Json {
                        val host = x.str("Host")
                        val pkg = x.str("App").takeUnless { it.startsWith("UID ") }.orEmpty()
                        val ip =
                            if (host == "" || InetAddresses.isNumericAddress(host)) x.str("IP")
                            else ""
                        return json(
                            "Action" to action,
                            "Host" to if (ip == "") host else "",
                            "IP" to ip,
                            "App" to pkg,
                            "Path" to x.str("Path").substringBefore("?"),
                        )
                    }
                    HLine {
                        Link("请求断点") { create(draft("request")) }
                        Link("响应断点") { create(draft("response")) }
                        Link("阻断规则", Danger) { create(draft("block")) }
                    }
                }
            listOf(
                    "Request" to if (x.str("Parent") != "") "重放请求" else "原始请求",
                    "Sent" to "实际发送的修改版",
                    "Response" to "服务端响应",
                    "Delivered" to "实际交付的修改版",
                )
                .forEach { (k, t) -> x.optJSONObject(k)?.let { MessageBox(t, it) } }
        }
    }
}

@Composable
private fun Comparison(before: Json, after: Json, open: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Panel {
        HLine {
            Label("与原记录对比", size = 16, color = Ink, bold = true, modifier = Modifier.weight(1f))
            Link("原记录", click = open)
        }
        val a = before.optJSONObject("Response")
        val b = after.optJSONObject("Response")
        Label("状态码    ${before.optInt("Code")}   →   ${after.optInt("Code")}")
        Label("耗时        ${before.optLong("Duration")} ms   →   ${after.optLong("Duration")} ms")
        if (a != null && b != null) {
            val ah = a.headers()
            val bh = b.headers()
            Label("响应头    " + if (ah == bh) "相同" else "有变化")
            Label(
                "正文        " +
                    when {
                        a.optBoolean("Partial") || b.optBoolean("Partial") -> "内容不完整"
                        a.str("Body") == b.str("Body") -> "相同"
                        else -> "有变化"
                    }
            )
            Link(if (expanded) "收起原响应" else "展开原响应") { expanded = !expanded }
        }
    }
    if (expanded) before.optJSONObject("Response")?.let { MessageBox("原记录的响应", it) }
}

@Composable
private fun MessageBox(title: String, m: Json) {
    var tab by remember { mutableIntStateOf(0) }
    var masked by remember { mutableStateOf(true) }
    val data = remember(m) { m.body() }
    val partial = m.optBoolean("Partial")
    Panel {
        HLine {
            Label(title, size = 16, color = Ink, bold = true, modifier = Modifier.weight(1f))
            Badge(if (partial) "不完整" else bytes(m.optLong("Size")), if (partial) Gold else Pine)
        }
        val meta =
            if (m.optInt("Code") != 0) "HTTP ${m.str("Code")}"
            else m.str("Method") + " " + m.str("URL")
        SelectionContainer { Label(meta, size = 13, color = Muted, mono = true) }
        if (m.headers().isNotBlank()) {
            HLine {
                Label("头部", size = 14, color = Ink, bold = true, modifier = Modifier.weight(1f))
                Link(if (masked) "显示敏感头" else "隐藏敏感头") { masked = !masked }
            }
            SelectionContainer { Label(m.headers(masked), size = 12, color = Ink, mono = true) }
        }
        HorizontalDivider(color = Line)
        if (data.isEmpty()) Label(if (partial) "未捕获正文" else "正文为空", size = 13, color = Muted)
        else {
            Tabs(listOf("原文", "格式化", "十六进制"), tab) { tab = it }
            val text by
                produceState("正在处理…", m, tab) {
                    value = withContext(Dispatchers.Default) { renderBody(data, tab, m.gzip()) }
                }
            SelectionContainer {
                Label(
                    text,
                    size = 13,
                    color = Ink,
                    modifier = Modifier.fillMaxWidth().background(Base, Soft).padding(10.dp),
                    mono = true,
                )
            }
            if (partial) Label("仅显示已采集部分", size = 13, color = Gold)
        }
    }
}

private fun renderBody(data: ByteArray, tab: Int, gzip: Boolean): String {
    if (tab == 2)
        return data
            .take(4096)
            .chunked(8)
            .mapIndexed { i, chunk ->
                "%04x  ".format(i * 8) + chunk.joinToString(" ") { "%02x".format(it) }
            }
            .joinToString("\n") + if (data.size > 4096) "\n仅预览前 4096 字节" else ""
    val decoded =
        if (tab == 1 && gzip)
            runCatching {
                    GZIPInputStream(data.inputStream()).use { it.readBytesLimited(256 * 1024) }
                }
                .getOrDefault(data)
        else data
    val raw = decoded.text() ?: return "二进制或压缩内容，可切换十六进制"
    if (tab == 0) return raw
    return runCatching {
            when (val o = JSONTokener(raw).nextValue()) {
                is Json -> o.toString(2)
                is JSONArray -> o.toString(2)
                else -> raw
            }
        }
        .getOrDefault(raw)
}

fun java.io.InputStream.readBytesLimited(limit: Int): ByteArray {
    val b = ByteArray(limit)
    var n = 0
    while (n < limit) {
        val read = read(b, n, limit - n)
        if (read < 0) break
        n += read
    }
    require(read() == -1) { "文件超过读取上限" }
    return b.copyOf(n)
}

@Composable
private fun Editor(kind: String, m: Json, close: () -> Unit, submit: (Json) -> Unit) {
    val replay = kind == "重放"
    val request = kind != "响应"
    var method by remember { mutableStateOf(m.str("Method")) }
    var url by remember { mutableStateOf(m.str("URL")) }
    var code by remember { mutableStateOf(m.str("Code")) }
    var headers by remember { mutableStateOf(m.headers()) }
    val raw = remember { m.body().text() }
    var body by remember { mutableStateOf(raw.orEmpty()) }
    var issue by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf(false) }
    fun send() {
        val h = Json()
        for (line in headers.lines().filter { it.isNotBlank() }) {
            val k = line.substringBefore(':').trim()
            if (k.isEmpty() || ':' !in line) {
                issue = "请按每行一个名称与值填写头部"
                return
            }
            val key =
                k.lowercase().split("-").joinToString("-") { it.replaceFirstChar(Char::uppercase) }
            if (key in listOf("Content-Length", "Host", "Transfer-Encoding", "Connection")) continue
            val list = h.optJSONArray(key) ?: JSONArray()
            h.put(key, list.put(line.substringAfter(':').trim()))
        }
        if (body.toByteArray().size > 65536) {
            issue = "正文超过 64 KiB"
            return
        }
        val payload =
            if (raw != null) Base64.encodeToString(body.toByteArray(), Base64.NO_WRAP)
            else m.str("Body")
        submit(
            json(
                "Method" to method,
                "URL" to url,
                "Code" to (code.toIntOrNull() ?: 0),
                "Headers" to h,
                "Body" to payload,
            )
        )
    }
    if (confirm)
        Confirm(
            "发送新的请求",
            "将独立发送 $method，可能重复提交数据。身份、签名和网络出口可能与原请求不同。",
            "确认发送",
            { confirm = false },
            ::send,
        )
    Page(if (replay) "独立重放" else "编辑原始$kind", close) {
        Scroll {
            Label(
                when {
                    replay -> "仅发送副本，响应返回此处。原应用不会收到重放结果。"
                    request -> "放行后将发送修改版本，原始请求仍保留。"
                    else -> "服务端已处理，修改后的响应将交付原应用。"
                },
                size = 14,
                color = Muted,
            )
            Panel {
                if (request) {
                    Field("方法", method) { method = it.uppercase().trim() }
                    Field("目标地址与参数", url) { url = it.trim() }
                } else Field("响应状态", code) { code = it }
                Field("头部（每行一项）", headers, multi = true) { headers = it }
                Label("Host 与长度自动计算。编辑器显示真实字段，请留意认证信息。", size = 13, color = Muted)
                if (raw != null) Field("正文", body, multi = true) { body = it }
                else Label("保留原二进制正文，不支持文本改写", size = 13, color = Gold)
                if (issue != "") Label(issue, size = 13, color = Danger)
            }
            Act(if (replay) "发送副本" else "确认修改并放行", Modifier.fillMaxWidth(), Glyph.Send) {
                if (replay) confirm = true else send()
            }
        }
    }
}
