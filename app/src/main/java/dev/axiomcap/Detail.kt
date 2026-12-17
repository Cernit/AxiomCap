package dev.axiomcap

import android.net.InetAddresses
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

fun statusText(code: Int): String {
    val reason =
        when (code) {
            200 -> "OK"
            201 -> "Created"
            204 -> "No Content"
            301 -> "Moved"
            302 -> "Found"
            304 -> "Not Modified"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            500 -> "Server Error"
            502 -> "Bad Gateway"
            else -> ""
        }
    return "$code $reason".trim()
}

fun Json.status(): String {
    val code = optInt("Code")
    if (code > 0) return statusText(code)
    val delivered = deliveredCode()
    if (delivered > 0) return statusText(delivered) + "（本地）"
    return str("State")
}

@Composable
fun RequestTitle(app: CapApp, x: Json) {
    Column(
        Modifier.gutter().padding(vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HLine {
            Label(
                x.str("Method").ifEmpty { x.str("Protocol") },
                size = 17,
                color = x.methodColor(),
                mono = true,
            )
            SelectionContainer(Modifier.weight(1f)) {
                Label(
                    x.str("Path").ifEmpty { x.title() },
                    size = 18,
                    mono = true,
                    bold = true,
                    lines = 3,
                )
            }
            Label(app.number(x), color = Muted, mono = true)
        }
        HLine {
            if (
                x.str("Protocol").startsWith("HTTPS") ||
                    x.optJSONObject("Request")?.str("URL")?.startsWith("https:") == true
            )
                IconLine(Glyph.LockKeyhole, Muted, 15)
            Label(if (x.http()) x.title() else x.endpoint(), Modifier.weight(1f), 14, Muted)
            Label(x.str("Source").sourceLabel(), size = 13, color = Muted)
        }
    }
}

private fun Json.draft(action: String, number: String): Json {
    val host = str("Host")
    val pkg = str("App").takeUnless { it.startsWith("UID ") || it == "AxiomCap" }.orEmpty()
    val numeric = host.isEmpty() || InetAddresses.isNumericAddress(host)
    val bp = action != "block"
    return json(
        "Action" to action,
        "From" to number,
        "App" to pkg,
        "Host" to if (numeric) "" else host,
        "IP" to if (numeric) str("IP").ifBlank { host } else "",
        "Path" to str("Path").substringBefore("?"),
        "Method" to if (bp) str("Method") else "",
        "Code" to if (action == "response") optInt("Code") else 0,
    )
}

@Composable
internal fun PreviewPage(
    app: CapApp,
    title: String,
    back: () -> Unit,
    action: @Composable RowScope.() -> Unit = {},
    footer: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    BackHandler(onBack = back)
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Box(
            Modifier.fillMaxSize()
                .background(Ink.copy(alpha = .34f))
                .clickable(interactionSource = null, indication = null) { app.selected = "" }
                .semantics { contentDescription = "返回记录列表" }
        )
        Surface(
            Modifier.widthIn(max = 760.dp).fillMaxWidth().fillMaxHeight(.8f)
                .semantics { paneTitle = title },
            color = White,
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        ) {
            Column {
                HLine(Modifier.fillMaxWidth().padding(horizontal = 6.dp).heightIn(min = 56.dp), 0) {
                    TinyButton(Glyph.X, "关闭预览") { app.selected = "" }
                    Label(title, Modifier.weight(1f), 18, bold = true, lines = 1)
                    PreviewNavigation(app)
                    action()
                }
                DividerLine(false)
                Column(Modifier.fillMaxWidth().weight(1f), content = content)
                footer()
            }
        }
    }
}

@Composable
private fun PreviewNavigation(app: CapApp) {
    val rows =
        if (app.filterSession.isEmpty() && app.tab == 1) app.breakpointHistory
        else app.filteredRows
    val id = app.selected
    val index = remember(rows, id) { rows.indexOfFirst { it.str("ID") == id } }
    if (index < 0 || rows.size < 2) return
    TinyButton(Glyph.ChevronUp, "上一条记录", enabled = index > 0) {
        app.selected = rows[index - 1].str("ID")
    }
    TinyButton(Glyph.ChevronDown, "下一条记录", enabled = index < rows.lastIndex) {
        app.selected = rows[index + 1].str("ID")
    }
}

@Composable
fun Detail(app: CapApp, openCertificate: () -> Unit, create: (Json) -> Unit) {
    val focus = LocalFocusManager.current
    LaunchedEffect(Unit) { focus.clearFocus() }
    // Carry only the chosen tab between records. Scroll, masking and edits are per record.
    val selectedTab = remember { mutableIntStateOf(-1) }
    key(app.selected) { RecordDetail(app, selectedTab, openCertificate, create) }
}

@Composable
private fun RecordDetail(
    app: CapApp,
    selectedTab: MutableIntState,
    openCertificate: () -> Unit,
    create: (Json) -> Unit,
) {
    val id = app.selected
    val summary by remember(id) {
        derivedStateOf { app.rows.firstOrNull { it.str("ID") == id } }
    }
    var record by remember { mutableStateOf<Json?>(null) }
    var original by remember { mutableStateOf<Json?>(null) }
    var pending by remember { mutableStateOf<Json?>(null) }
    var issue by remember { mutableStateOf("") }
    var replay by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var full by remember { mutableStateOf(false) }
    var connection by remember { mutableStateOf(false) }
    var compare by remember { mutableStateOf(true) }
    var result by remember { mutableStateOf(true) }
    fun back() {
        app.selected = ""
    }
    LaunchedEffect(summary) {
        runCatching { withContext(Dispatchers.Default) { Bridge.invoke("detail", "ID" to id) } }
            .onSuccess { x ->
                record = x
                if (x.ticket() && pending == null) pending = x
                if (x.str("Parent") != "")
                    original =
                        withContext(Dispatchers.Default) {
                            runCatching { Bridge.invoke("detail", "ID" to x.str("Parent")) }
                                .getOrNull()
                        }
            }
            .onFailure {
                issue = it.message.orEmpty()
                record = null
            }
    }
    val hold = pending
    if (hold != null) {
        ExchangeEditor(app, hold, false, summary?.str("Ticket") == hold.str("Ticket"), ::back)
        return
    }
    val x = record
    if (x == null) {
        PreviewPage(app, "记录预览", ::back) {
            if (issue.isNotEmpty()) Empty(Glyph.Info, issue, "")
            else LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        return
    }
    val request = x.optJSONObject("Request")
    val response = x.optJSONObject("Response")
    val sent = x.optJSONObject("Sent")
    val delivered = x.optJSONObject("Delivered")
    if (replay && request != null) {
        ExchangeEditor(app, x, true, true) { replay = false }
        return
    }
    val parent = original
    if (compare && x.str("Parent") != "") {
        Comparison(app, x, parent, ::back, { compare = false }) { replay = true }
        return
    }
    if (result && x.modified() && (sent != null || delivered != null)) {
        Delivery(app, x, ::back) { result = false }
        return
    }
    val http = request != null && !connection
    val observed = x.optBoolean("ReadOnly")
    val readOnly = observed || (app.debug && !app.captureSetup.capabilities.controlsTraffic)
    val socket = x.str("Application") == "WebSocket" && x.optInt("Code") == 101
    val tabs = if (socket) listOf("概览", "请求", "响应", "消息") else listOf("概览", "请求", "响应")
    val tab = selectedTab.intValue.takeIf { it in tabs.indices } ?: when {
        socket -> 3
        response != null -> 2
        delivered != null -> 0
        request != null -> 1
        else -> 0
    }
    val message = if (tab == 2) (response ?: delivered) else request
    if (full && message != null) {
        Page(
            if (tab == 2) (if (response == null) "本地响应正文" else "响应正文") else "请求正文",
            { full = false },
        ) {
            Scroll { Payload(message, tab == 2, null) }
        }
        return
    }
    PreviewPage(
        app,
        if (http) "请求预览" else "连接详情",
        if (connection) {
            { connection = false }
        } else ::back,
        action = {
            Box {
                TinyButton(Glyph.EllipsisVertical, "更多操作") { menu = true }
                DropdownMenu(menu, { menu = false }) {
                    val live = !readOnly && app.debug && x.str("Session") == app.session
                    if (x.str("Host").isNotEmpty())
                        DropdownMenuItem(
                            text = { Label("筛选同域名记录") },
                            onClick = {
                                menu = false
                                if (x.str("Session") == app.session) {
                                    app.tab = 0
                                    app.filterSession = ""
                                } else app.filterSession = x.str("Session")
                                app.category = 0
                                app.filter = RecordFilter(host = x.str("Host"), exactHost = true)
                                back()
                            },
                        )
                    DropdownMenuItem(
                        text = { Label(if (live) "创建拦截规则" else "复制规则到日常防护") },
                        onClick = {
                            menu = false
                            val draft = x.draft("block", app.number(x))
                            if (draft.str("App").isBlank()) draft.put("UnknownApp", true)
                            create(
                                if (live) draft.put("CaptureSession", app.session)
                                else draft.guardCopy("")
                            )
                        },
                    )
                    if (http && !readOnly && !socket) {
                        DropdownMenuItem(
                            text = { Label("请求断点") },
                            onClick = {
                                menu = false
                                create(x.draft("request", app.number(x)))
                            },
                        )
                        DropdownMenuItem(
                            text = { Label("响应断点") },
                            onClick = {
                                menu = false
                                create(x.draft("response", app.number(x)))
                            },
                        )
                    }
                    if (x.str("Parent") != "")
                        DropdownMenuItem(
                            text = { Label("重放对比") },
                            onClick = {
                                menu = false
                                compare = true
                            },
                        )
                    if (x.modified())
                        DropdownMenuItem(
                            text = { Label("处理结果") },
                            onClick = {
                                menu = false
                                result = true
                            },
                        )
                }
            }
        },
        footer = {
            if (!http || socket)
                if (x.canSuggestCertificate())
                    Footer(
                        "HTTPS 抓包",
                        if (connection) "返回详情" else "返回列表",
                        { if (connection) connection = false else back() },
                        click = openCertificate,
                    )
                else
                    Footer(if (connection) "返回详情" else "返回列表") {
                        if (connection) connection = false else back()
                    }
            else
                Footer(
                    "独立重放",
                    if (readOnly) "" else "设置断点",
                    { create(x.draft(if (tab == 2) "response" else "request", app.number(x))) },
                    x.optBoolean("CanReplay"),
                ) {
                    replay = true
                }
        },
    ) {
        Scroll {
            RequestTitle(app, x)
            if (!http) {
                DividerLine(false)
                Connection(app, x, create)
            } else {
                if (observed) Note("旁路只读，无法暂停或修改原始请求。")
                Tabs(tabs, tab) { selectedTab.intValue = it }
                when {
                    tab == 0 -> Overview(app, x, create) { connection = true }
                    tab == 3 -> StreamMessages(x)
                    message == null ->
                        Empty(Glyph.Info, x.str("State"), x.str("Note").ifBlank { "尚未取得响应。" })
                    tab == 2 && response == null && delivered != null -> {
                        Note(
                            if (x.str("State") == "发送失败") "未取得上游响应。以下为本地交付给客户端的响应。"
                            else "请求未发往服务端，无上游响应。以下为本地交付给客户端的响应。",
                            true,
                        )
                        key(tab) {
                            MessageContent(x, delivered, true, local = true) { full = true }
                        }
                    }
                    else -> {
                        if (tab == 2 && response != null && delivered != null && !x.modified()) {
                            Note(
                                "上游已返回 ${statusText(response.optInt("Code"))}，因「${x.str("State")}」实际向客户端本地返回了 ${statusText(delivered.optInt("Code"))}。",
                                true,
                            )
                        }
                        key(tab) { MessageContent(x, message, tab == 2) { full = true } }
                    }
                }
                if (!socket && !x.optBoolean("CanReplay")) Note("缺少可复用的完整请求，无法重放。", true)
                if (x.str("Source") == "离线明文") Note(x.str("Note"))
                if (x.str("Parent") != "" && parent == null) Note("原记录不在当前内存中。", true)
            }
        }
    }
}

@Composable
private fun HitInfo(app: CapApp, x: Json, create: (Json) -> Unit) {
    x.hits().forEach { h ->
        val rule =
            app.allRules.find {
                it.str("ID") == h.str("ID") && (it.isBreakpoint() || it.has("CaptureSession"))
            }
        InfoRow(
            "命中规则",
            h.str("Name"),
            click =
                if (rule == null) null
                else {
                    { create(rule) }
                },
        )
        if (rule == null) Note("该规则已失效或已删除")
        else if (rule.optBoolean("Enabled"))
            Link("停用规则", Danger) { app.update(rule.copy().put("Enabled", false)) }
    }
}

@Composable
private fun Connection(app: CapApp, x: Json, create: (Json) -> Unit) {
    val encrypted = x.encryptedConnection()
    Gap(18)
    Section(if (encrypted) "加密连接" else "连接信息") {
        if (encrypted) IconLine(Glyph.LockKeyhole, Body, 20)
    }
    if (encrypted) Note("只能查看连接信息。未取得请求路径、请求头和正文，无法独立重放。")
    if (x.str("Note") != "") Note(x.str("Note"))
    InfoRow("归属应用", appName(x.str("App").ifBlank { "归属未知" }))
    InfoRow("协议", x.str("Protocol"), true)
    ProtocolInfo(x)
    if (x.str("Host") != "")
        InfoRow(
            "域名依据",
            when (x.str("Protocol")) {
                "TLS" -> "TLS SNI"
                "QUIC" -> "QUIC 握手中的 TLS SNI"
                "DNS", "mDNS", "LLMNR" -> "DNS 查询"
                else -> "HTTP Host"
            },
        )
    InfoRow("连接时间", stamp(x.optLong("At"), "HH:mm:ss.SSS"), true)
    InfoRow("状态", x.str("State"))
    if (x.optInt("Code") == 0 && x.deliveredCode() > 0) {
        InfoRow("上游响应", "未发送 · 无上游响应")
        InfoRow("本地交付", statusText(x.deliveredCode()), true)
    }
    if (x.str("Connection") != "") InfoRow("连接 ID", x.str("Connection"), true)
    if (x.optLong("Size") > 0)
        InfoRow(
            if (x.has("DNS") && !x.http()) "查询大小"
            else if (x.str("Transport") == "UDP" || x.str("Protocol") == "QUIC") "首个数据报"
            else if (x.str("Protocol").startsWith("UDP") || x.str("Protocol") == "DNS") "数据报大小"
            else "已接收",
            bytes(x.optLong("Size")),
            true,
        )
    HitInfo(app, x, create)
    if (x.canSuggestCertificate())
        Note("应用信任抓包证书后，重新开始抓包可解析受支持的新 HTTPS 连接。HTTP/3 还需要当前抓包方式支持 UDP 转发。")
    if (!x.http() && x.has("Messages")) StreamMessages(x)
}

@Composable
private fun Overview(app: CapApp, x: Json, create: (Json) -> Unit, connection: () -> Unit) {
    Gap(8)
    val id = x.str("App")
    HLine(Modifier.gutter().heightIn(min = 88.dp), 14) {
        if (id.isNotEmpty() && !id.startsWith("UID ")) {
            AppIdentity(id)
            if (x.optBoolean("ReadOnly")) Label("旁路只读", size = 13, color = Muted)
            else {
                IconLine(Glyph.CircleCheck, Green, 16)
                Label("已确认", size = 13, color = Muted)
            }
        } else Label(id.ifEmpty { "归属未知" }, color = Muted)
    }
    DividerLine()
    if (x.str("Connection") != "")
        InfoRow(
            "连接",
            x.str("Connection").take(6) + "  ·  " + x.endpoint(),
            true,
            click = connection,
        )
    InfoRow("协议", x.str("Protocol"), true)
    ProtocolInfo(x)
    InfoRow(
        if (x.str("Source") == "离线明文") "导入时间" else "开始时间",
        stamp(x.optLong("At"), "HH:mm:ss.SSS"),
        true,
    )
    val code = x.optInt("Code")
    val deliveredCode = x.deliveredCode()
    when {
        code > 0 && deliveredCode > 0 -> {
            InfoRow("上游响应", statusText(code), true)
            InfoRow(if (x.modified()) "修改后交付" else "本地交付", statusText(deliveredCode), true)
        }
        code == 0 && deliveredCode > 0 -> {
            InfoRow("上游响应", if (x.str("State") == "发送失败") "未取得上游响应" else "未发送 · 无上游响应")
            InfoRow("本地交付", "${statusText(deliveredCode)} · ${x.str("State")}", true)
        }
        else -> InfoRow("响应状态", x.status(), true)
    }
    if (x.str("Source") != "离线明文" && !(x.optBoolean("ReadOnly") && code == 0)) {
        val total = x.optLong("Duration")
        val prep = x.optLong("PreparationMs")
        val upstream = x.optLong("UpstreamMs")
        Gap(14)
        Section("请求耗时", "$total ms")
        val times = listOf(prep, upstream, (total - prep - upstream).coerceAtLeast(0))
        if (total > 0L && (prep + upstream) > 0L)
            times.forEachIndexed { i, t ->
                HLine(Modifier.gutter().heightIn(min = 36.dp)) {
                    Label(listOf("准备请求", "等待上游", "传输正文")[i], size = 13, color = Muted)
                    Box(Modifier.weight(1f).height(8.dp).background(Shade)) {
                        Row(Modifier.fillMaxSize()) {
                            Spacer(Modifier.fillMaxWidth(times.take(i).sum().toFloat() / total))
                            Box(
                                Modifier.fillMaxHeight()
                                    .fillMaxWidth(
                                        t.toFloat() / (total - times.take(i).sum()).coerceAtLeast(1)
                                    )
                                    .background(if (t == times.maxOrNull()) Accent else Body)
                            )
                        }
                    }
                    Label(
                        "$t ms",
                        Modifier.widthIn(min = 53.dp),
                        13,
                        mono = true,
                        align = TextAlign.End,
                    )
                }
            }
        if (x.optLong("WaitMs") > 0) InfoRow("断点等待", "${x.optLong("WaitMs")} ms", true)
    }
    listOf("RequestAction" to "请求", "ResponseAction" to "响应").forEach { (k, label) ->
        if (x.str(k) != "") InfoRow(label, x.str(k))
    }
    HitInfo(app, x, create)
    if (x.str("Note") != "" && x.str("Source") != "离线明文") Note(x.str("Note"))
    if (!x.optBoolean("ReadOnly") && x.optInt("Code") != 101 && app.targetBackend("debug").controlsTraffic)
        Note("设置断点将作用于后续新请求。")
}

@Composable
fun Metrics(vararg items: Pair<String, String>) {
    HLine(Modifier.gutter().padding(vertical = 20.dp), 12) {
        items.forEach { (label, value) ->
            Column(Modifier.weight(1f)) {
                Label(label, size = 13, color = Muted)
                Gap(5)
                Label(value, mono = true, size = 15)
            }
        }
    }
}

@Composable
private fun MessageContent(
    x: Json,
    m: Json,
    response: Boolean,
    local: Boolean = false,
    full: () -> Unit,
) {
    if (response) {
        Metrics(
            (if (local) "本地状态码" else "状态码") to m.status(),
            "总耗时" to if (x.str("Source") == "离线明文") "未知" else "${x.optLong("Duration")} ms",
            "正文大小" to bytes(m.optLong("Size")),
        )
        DividerLine()
    } else {
        val uri = Uri.parse(m.str("URL"))
        Gap(10)
        if (uri.isHierarchical && uri.queryParameterNames.isNotEmpty()) {
            Section("查询参数", "${uri.queryParameterNames.size} 项")
            uri.queryParameterNames.forEach { k ->
                uri.getQueryParameters(k).forEach { InfoRow(k, it, true) }
            }
        } else if (m.str("URL") != "") InfoRow("请求地址", m.str("URL"), true)
    }
    MessageFields(if (response) "响应头" else "请求头", m.optJSONObject("Headers"), !response)
    m.optJSONObject("Trailers")?.let { MessageFields("尾部字段", it, true) }
    if (response && x.str("GRPCStatus").isNotEmpty())
        InfoRow("gRPC 状态", x.str("GRPCStatus"), true, if (x.isFailure()) Danger else Green)
    Gap(8)
    Payload(m, response, full)
}

@Composable
private fun MessageFields(title: String, h: Json?, initiallyOpen: Boolean) {
    var expanded by remember { mutableStateOf(initiallyOpen) }
    var masked by remember { mutableStateOf(true) }
    val count = h?.length() ?: 0
    HLine(
        Modifier.fillMaxWidth().clickable { expanded = !expanded }.gutter().heightIn(min = 56.dp)
    ) {
        Label(title, Modifier.weight(1f), 15, Body, initiallyOpen)
        if (expanded && count > 0)
            Pill(if (masked) "已遮盖" else "显示原值", if (masked) Glyph.EyeOff else Glyph.Eye) {
                masked = !masked
            }
        Label("$count 项", color = Muted)
        IconLine(if (expanded) Glyph.ChevronUp else Glyph.ChevronDown, Muted, 16)
    }
    if (expanded && h != null)
        SelectionContainer {
            Column {
                h.keys().asSequence().sorted().forEach { k ->
                    val values = h.optJSONArray(k) ?: return@forEach
                    HLine(Modifier.gutter().heightIn(min = 46.dp).padding(vertical = 8.dp)) {
                        Label(k, Modifier.weight(1f), 13, Body, mono = true)
                        Label(
                            if (masked && k.lowercase() in sensitiveHeaders) "••••••"
                            else
                                (0 until values.length()).joinToString("\n") {
                                    values.getString(it)
                                },
                            Modifier.weight(1.15f),
                            13,
                            mono = true,
                            align = TextAlign.End,
                        )
                    }
                    DividerLine()
                }
            }
        }
    else DividerLine()
}

@Composable
private fun Payload(m: Json, response: Boolean, full: (() -> Unit)?) {
    val data = remember(m) { m.body() }
    val partial = m.optBoolean("Partial")
    val title = if (response) "响应正文" else "请求正文"
    var tab by remember { mutableIntStateOf(if (data.text() == null && !m.encoded() && !m.protobuf()) 2 else 0) }
    val view by produceState<Json?>(null, m) {
        value = withContext(Dispatchers.Default) { m.bodyPreview() }
    }
    val text by produceState("正在处理…", m, view, tab) {
        val preview = view ?: return@produceState
        value = withContext(Dispatchers.Default) {
            when (tab) {
                0 -> m.formattedBody(data, preview)
                1 -> renderBody(data, 0)
                else -> renderBody(data, 2)
            }
        }
    }
    val clip = LocalClipboard.current
    val scope = rememberCoroutineScope()
    Section(title, if (data.isEmpty()) bytes(m.optLong("Size")) else m.type().take(24)) {
        if (data.isNotEmpty()) {
            TinyButton(Glyph.Copy, "复制正文", Body, 40, 18) {
                scope.launch {
                    clip.setClipEntry(ClipEntry(android.content.ClipData.newPlainText(title, text)))
                }
            }
            if (full != null) TinyButton(Glyph.Maximize2, "全屏", Body, 40, 18, onClick = full)
        }
    }
    if (partial)
        Note(
            if (data.size >= 65536) "${title}已截断，仅保留前 64 KiB。预览上限不影响正文转发。"
            else "正文不完整，已取得 ${bytes(data.size.toLong())}。",
            true,
        )
    if (data.isEmpty()) {
        if (!partial) Note("正文为空  ·  0 B")
        return
    }
    view?.let { preview ->
        if (preview.str("Notice").isNotEmpty()) Note(preview.str("Notice"), true)
        preview.optJSONArray("Frames")?.let { RpcMessages(it.objects()) }
        if (preview.str("Fields").isNotEmpty() && tab == 0)
            Note("Protobuf 按字段号显示编码值。原始类型和字段名需对照 .proto 文件。")
        if (!preview.isNull("Body") && tab == 0)
            Note("已解压 " + preview.str("Encoding") + " · 原始和十六进制保留传输内容")
    }
    Gap(4)
    Box(Modifier.gutter()) { Segments(listOf("格式化", "原始", "十六进制"), tab, 40) { tab = it } }
    Gap(18)
    BodyText(text, hex = tab == 2)
    Gap(8)
    HLine(Modifier.gutter()) {
        Label(if (partial) "正文不完整" else "正文完整", Modifier.weight(1f), color = Muted)
        Label("${data.size} / ${m.optLong("Size")} B", size = 13, color = Muted, mono = true)
    }
}

@Composable
private fun Delivery(app: CapApp, x: Json, back: () -> Unit, detail: () -> Unit) {
    val delivered = x.optJSONObject("Delivered")
    val sent = x.optJSONObject("Sent")
    PreviewPage(app, "处理结果", back, footer = { Footer("返回列表", "记录详情", detail, click = back) }) {
        Scroll {
            RequestTitle(app, x)
            DividerLine(false)
            Section(
                when {
                    x.str("State") != "已修改" -> x.str("State")
                    delivered != null -> "修改版已交付"
                    else -> "修改版已发送"
                }
            ) {
                if (x.str("State") == "已修改") IconLine(Glyph.CircleCheck, Green, 19)
            }
            DividerLine()
            Metrics(
                "状态码" to (delivered ?: x).status(),
                "传输耗时" to "${x.optLong("Duration")} ms",
                "断点等待" to "${x.optLong("WaitMs")} ms",
            )
            DividerLine(false)
            val messages = buildList {
                if (sent != null) {
                    add("原始请求" to x.getJSONObject("Request"))
                    add("修改后的请求" to sent)
                }
                if (delivered != null) {
                    x.optJSONObject("Response")?.let { add("服务端原始响应" to it) }
                    add((if (x.modified()) "修改后的响应" else "本地交付响应") to delivered)
                }
            }
            messages.forEach { (title, m) ->
                Gap(10)
                Section(title, bytes(m.optLong("Size")))
                if (m.str("URL") != "")
                    Label(m.str("Method") + " " + m.str("URL"), Modifier.gutter(), mono = true)
                var expanded by remember { mutableStateOf(false) }
                if (m.headers().isNotEmpty())
                    Link(if (expanded) "收起头部" else "查看头部") { expanded = !expanded }
                if (expanded) Label(m.headers(true), Modifier.gutter(), 13, mono = true)
                m.optJSONObject("Trailers")?.let { MessageFields("尾部字段", it, false) }
                val text by produceState("正在处理…", m) {
                    value = withContext(Dispatchers.Default) {
                        val raw = m.body()
                        if (raw.isEmpty()) "正文为空  ·  0 B" else m.formattedBody(raw)
                    }
                }
                BodyText(text)
            }
            Note("修改仅作用于这次交换。")
        }
    }
}
