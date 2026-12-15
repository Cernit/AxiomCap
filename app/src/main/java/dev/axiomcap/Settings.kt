package dev.axiomcap

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.InetAddresses
import android.os.Build
import android.util.Patterns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

@Composable
fun Configuration(app: CapApp, close: () -> Unit) {
    var lab by rememberSaveable { mutableStateOf(app.setup.lab) }
    var target by rememberSaveable { mutableStateOf(app.setup.target) }
    var host by rememberSaveable { mutableStateOf(app.setup.host) }
    var picker by rememberSaveable { mutableStateOf(false) }
    val cert =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/x-x509-ca-cert")
        ) { uri ->
            if (uri != null)
                app.work {
                    withContext(Dispatchers.IO) {
                        val pem =
                            Bridge.invoke("cert", "Config" to json("TLSHost" to host)).str("PEM")
                        checkNotNull(app.contentResolver.openOutputStream(uri)).use {
                            it.write(pem.toByteArray())
                        }
                    }
                    app.message = "已导出公开证书，有效期 30 天"
                }
        }
    if (picker) {
        AppPicker(app, { picker = false }) {
            target = it
            picker = false
        }
        return
    }
    Page("采集设置", close) {
        Scroll {
            if (app.running) {
                Panel {
                    Label("当前会话正在运行", size = 17, color = Ink, bold = true)
                    Label("更改采集方式需要先停止，连接与等待中的断点将终止。历史记录保留原来源。", size = 14, color = Muted)
                    Act("全部停止并配置", bg = Danger) { app.stop() }
                }
            }
            if (!app.running) Tabs(listOf("本地 VPN", "本机实验"), if (lab) 1 else 0) { lab = it == 1 }
            if (lab)
                Panel {
                    Label("本机实验", size = 17, color = Ink, bold = true)
                    Label(
                        "内置客户端通过相同的 HTTP 调试引擎访问本机服务。支持断点、重放、规则和防护切换，不接管其他应用流量。",
                        size = 14,
                        color = Muted,
                    )
                    Label("dev.axiomcap.lab · lab.axiom.test", size = 13, color = Pine, mono = true)
                }
            else {
                Panel {
                    Label("目标应用", size = 16, color = Ink, bold = true)
                    HLine(
                        Modifier.fillMaxWidth()
                            .clickable(enabled = !app.running) { picker = true }
                            .padding(vertical = 6.dp)
                    ) {
                        IconLine(Glyph.Target, Pine)
                        Label(
                            target.ifEmpty { "全部应用（不含自身）" },
                            size = 14,
                            color = Pine,
                            bold = true,
                            modifier = Modifier.weight(1f),
                        )
                        IconLine(Glyph.Arrow, Muted)
                    }
                    Label(
                        "按系统提供的连接 UID 归属应用，无法确认时显示未知。VPN 会改变出站路径，可能与现有代理冲突。",
                        size = 13,
                        color = Muted,
                    )
                }
                if (Build.VERSION.SDK_INT >= 37) {
                    var allowed by remember {
                        mutableStateOf(
                            app.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) ==
                                PackageManager.PERMISSION_GRANTED
                        )
                    }
                    val permit =
                        rememberLauncherForActivityResult(
                            ActivityResultContracts.RequestPermission()
                        ) {
                            allowed = it
                        }
                    if (!allowed)
                        Panel {
                            Label("局域网访问 · 可选", size = 16, color = Ink, bold = true)
                            Label("如需转发或重放本地测试服务的请求，请为调试工具和测试应用分别授权。", size = 13, color = Muted)
                            Link("授权访问局域网") {
                                permit.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                            }
                        }
                }
                Panel {
                    Label("HTTPS 调试 · 可选", size = 16, color = Ink, bold = true)
                    Label(
                        "默认透传 TLS，仅查看可见的握手信息。只对指定测试应用与域名启用调试，需在自己的测试应用内信任导出的证书。证书不受信任可能导致连接失败。",
                        size = 13,
                        color = Muted,
                    )
                    if (!app.running) {
                        Field("测试域名，留空关闭", host, example = "api.example.test") {
                            host = it.trim().lowercase()
                        }
                        if (host.isNotBlank()) {
                            Act(
                                "导出调试证书",
                                bg = Mist,
                                fg = Pine,
                                enabled = target.isNotBlank() && validDomain(host),
                            ) {
                                cert.launch("axiom-${host}.crt")
                            }
                            if (target.isBlank()) Label("请先指定一个测试应用", size = 13, color = Gold)
                        }
                    } else Label(host.ifBlank { "未开启" }, size = 14, color = Pine)
                }
            }
            if (!app.running)
                Act(
                    "保存设置",
                    Modifier.fillMaxWidth(),
                    enabled = lab || host.isEmpty() || target.isNotBlank() && validDomain(host),
                ) {
                    app.configure(if (lab) Setup("lab") else Setup("vpn", target, host))
                    close()
                }
            Panel {
                Label("当前能力", size = 16, color = Ink, bold = true)
                Label(
                    "HTTP/1.1  ·  请求与响应断点、独立重放\nTCP / UDP  ·  连接、域名证据与规则\nHTTP/2、QUIC  ·  不解析加密正文\nRoot / eBPF  ·  当前版本未接入实时旁路",
                    size = 14,
                    color = Muted,
                )
                Label(
                    "只调试已获授权的应用。内存保留最近 500 条记录，内容预算 16 MiB，单侧正文预览 64 KiB。",
                    size = 13,
                    color = Muted,
                )
            }
        }
    }
}

fun validDomain(s: String) =
    Patterns.DOMAIN_NAME.matcher(s).matches() && !InetAddresses.isNumericAddress(s)

@Composable
private fun AppPicker(app: CapApp, close: () -> Unit, pick: (String) -> Unit) {
    var search by rememberSaveable { mutableStateOf("") }
    val choices by
        produceState<List<Pair<String, String>>>(emptyList()) {
            value =
                withContext(Dispatchers.IO) {
                    val pm = app.packageManager
                    pm.queryIntentActivities(
                            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
                            0,
                        )
                        .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
                        .filter { it.second != app.packageName }
                        .distinctBy { it.second }
                        .sortedBy { it.first.lowercase() }
                }
        }
    Page("选择应用", close) {
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Gap,
        ) {
            item { Search(search, "搜索应用名或包名") { search = it } }
            item {
                Panel(onClick = { pick("") }) {
                    Label("全部应用（不含自身）", size = 15, color = Pine, bold = true)
                }
            }
            items(
                choices.filter {
                    it.first.contains(search, true) || it.second.contains(search, true)
                }
            ) { (name, id) ->
                Panel(onClick = { pick(id) }) {
                    Label(name, size = 16, color = Ink, bold = true)
                    Label(id, size = 13, color = Muted)
                }
            }
        }
    }
}

val actions =
    linkedMapOf("request" to "请求断点", "response" to "响应断点", "block" to "阻断", "allow" to "放行")

fun Json.isBreakpoint() = str("Action") in listOf("request", "response")

fun Json.conditions() =
    listOf("App", "Host", "IP", "Method", "Path", "Header", "Code")
        .map { str(it) }
        .filter { it != "" && it != "0" }
        .joinToString("  ·  ")
        .ifEmpty { "全部可解析请求" }

@Composable
fun Rules(app: CapApp, change: (String) -> Unit, edit: (Json) -> Unit) {
    val bp = app.tab == 1
    val rules = app.rules.filter { it.isBreakpoint() == bp }
    val hits =
        app.rows.filter { x ->
            x.hits().any { (it.str("Action") in listOf("request", "response")) == bp }
        }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Gap,
    ) {
        if (bp) {
            if (app.pending.isNotEmpty()) {
                item { Section("等待处理", app.pending.size.toString()) }
                items(app.pending) { TrafficRow(app, it) }
            }
            item {
                Panel {
                    HLine {
                        IconLine(Glyph.Break, Gold)
                        Label("断点会暂停原始交换", size = 16, color = Ink, bold = true)
                    }
                    Label(
                        "仅适用于调试中的完整 HTTP/1.1 内容。每项独立等待 60 秒，超时终止。已提交到服务器的操作无法撤销。",
                        size = 13,
                        color = Muted,
                    )
                }
            }
        } else
            item {
                Panel {
                    HLine {
                        IconLine(Glyph.Guard, Pine)
                        Label(
                            if (app.running) "防护规则已加载" else "防护未启动",
                            size = 17,
                            color = Ink,
                            bold = true,
                        )
                    }
                    Label("阻断优先，其次放行。字段不足时不扩大匹配范围。日常防护不执行路径、方法或请求头规则。", size = 13, color = Muted)
                    if (!app.running)
                        Act("开启日常防护", Modifier.fillMaxWidth(), enabled = !app.busy) {
                            change("guard")
                        }
                    else Link("全部停止", Danger) { change("off") }
                }
            }
        item {
            Section(if (bp) "断点规则" else "联网规则", rules.size.toString()) {
                Link("新建规则") { edit(json("Action" to if (bp) "request" else "block")) }
            }
        }
        if (rules.isEmpty())
            item { Empty(if (bp) Glyph.Break else Glyph.Guard, "还没有规则", "可从流量详情创建，或手动填写匹配条件") }
        items(rules, key = { it.str("ID") }) { r ->
            Panel(onClick = { edit(r) }) {
                HLine {
                    Badge(
                        actions.getValue(r.str("Action")),
                        if (r.str("Action") == "block") Danger else Pine,
                    )
                    Label(
                        r.str("Name"),
                        size = 15,
                        color = Ink,
                        bold = true,
                        modifier = Modifier.weight(1f),
                        lines = 2,
                    )
                    Switch(r.optBoolean("Enabled"), { app.update(r.copy().put("Enabled", it)) })
                }
                Label(r.conditions(), size = 13, color = Muted)
                Label(
                    app.applicability(r),
                    size = 13,
                    color =
                        if (r.optBoolean("Enabled") && app.running && (app.debug || !r.deep())) Pine
                        else Gold,
                    bold = true,
                )
            }
        }
        if (hits.isNotEmpty()) item { Section("最近命中", hits.size.toString()) }
        items(hits.take(50)) { TrafficRow(app, it) }
    }
}

@Composable
fun RuleEditor(app: CapApp, initial: Json, close: () -> Unit) {
    val bp = initial.isBreakpoint()
    val types = actions.keys.filter { (it in listOf("request", "response")) == bp }
    var action by remember { mutableStateOf(initial.str("Action")) }
    var name by remember { mutableStateOf(initial.str("Name")) }
    var target by remember { mutableStateOf(initial.str("App")) }
    var host by remember { mutableStateOf(initial.str("Host")) }
    var ip by remember { mutableStateOf(initial.str("IP")) }
    var method by remember { mutableStateOf(initial.str("Method")) }
    var path by remember { mutableStateOf(initial.str("Path")) }
    var header by remember { mutableStateOf(initial.str("Header")) }
    var status by remember {
        mutableStateOf(initial.str("Code").takeUnless { it == "0" }.orEmpty())
    }
    var picker by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var delete by remember { mutableStateOf(false) }
    if (picker) {
        AppPicker(app, { picker = false }) {
            target = it
            picker = false
        }
        return
    }
    if (delete)
        Confirm("删除这条规则", "历史记录仍保留当时的命中原因。", "删除", { delete = false }) {
            app.update(initial, true)
            close()
        }
    Page(
        if (initial.has("ID")) "编辑规则" else "新建规则",
        close,
        action = { if (initial.has("ID")) Link("删除", Danger) { delete = true } },
    ) {
        Scroll {
            Tabs(types.map { actions.getValue(it) }, types.indexOf(action)) { action = types[it] }
            Panel {
                Label("所有已填条件须同时满足", size = 15, color = Ink, bold = true)
                Field("规则名（可选）", name) { name = it }
                HLine {
                    Field("应用包名", target, Modifier.weight(1f)) { target = it.trim() }
                    Link("选择") { picker = true }
                }
                Field("完整域名", host, example = "lab.axiom.test") { host = it.trim().lowercase() }
                Field("IP 地址", ip) { ip = it.trim() }
                if (app.setup.lab)
                    Link("填入本机实验目标") {
                        host = "lab.axiom.test"
                        target = LAB
                        ip = ""
                    }
            }
            Panel {
                Label("HTTP 条件", size = 15, color = Ink, bold = true)
                Label("精确匹配路径，忽略查询参数。填写此区域后，规则只在可解析 HTTP 的调试路径生效。", size = 13, color = Muted)
                Field("方法", method, example = "GET") { method = it.trim().uppercase() }
                Field("路径", path, example = "/items") { path = it.trim() }
                Field("请求头名称或名称与值", header, example = "Accept: application/json") { header = it }
                if (action == "response")
                    Field("响应状态", status, example = "200") { status = it.trim() }
            }
            if (error != "") Label(error, size = 14, color = Danger)
            val code = if (action == "response") status.toIntOrNull() ?: 0 else 0
            val rule =
                json(
                    "App" to target,
                    "Host" to host,
                    "IP" to ip,
                    "Method" to method,
                    "Path" to path,
                    "Header" to header.trim(),
                    "Action" to action,
                    "Enabled" to initial.optBoolean("Enabled", true),
                    "Code" to code,
                )
            Label("范围 · " + rule.conditions(), size = 14, color = Muted)
            if (!bp && !rule.deep())
                Label("未指定 HTTP 条件，所有符合范围的连接都会受影响，包括其他路径。", size = 13, color = Gold)
            Act("保存规则", Modifier.fillMaxWidth()) {
                error =
                    when {
                        host != "" && !validDomain(host) -> "请填写完整域名，IP 请填入地址栏"
                        ip != "" && !InetAddresses.isNumericAddress(ip) -> "IP 地址无效"
                        path != "" && (!path.startsWith("/") || '?' in path) ->
                            "请填写以 / 开头且不含查询参数的路径"
                        !bp && rule.conditions() == "全部可解析请求" -> "请至少指定一项条件"
                        action == "response" && status != "" && code !in 100..599 -> "状态码无效"
                        else -> ""
                    }
                if (error == "") {
                    if (initial.has("ID")) rule.put("ID", initial.str("ID"))
                    rule.put(
                        "Name",
                        name.trim().ifEmpty {
                            actions.getValue(action) +
                                " · " +
                                listOf(host.ifEmpty { ip }, path)
                                    .joinToString("")
                                    .ifEmpty { rule.conditions() }
                                    .take(60)
                        },
                    )
                    app.update(rule)
                    close()
                }
            }
        }
    }
}
