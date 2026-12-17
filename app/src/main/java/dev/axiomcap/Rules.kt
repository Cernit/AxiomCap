package dev.axiomcap

import android.Manifest
import android.content.pm.PackageManager
import android.net.InetAddresses
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

@Composable
fun rememberNow(): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (isActive) {
            delay(250)
            now = System.currentTimeMillis()
        }
    }
    return now
}

fun Json.seconds(now: Long) = ((optLong("Deadline") - now + 999) / 1000).coerceIn(0, 60)

@Composable
fun Countdown(seconds: Long) {
    Box(Modifier.fillMaxWidth().height(2.dp).background(Hair)) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(seconds / 60f).background(Accent))
    }
}

@Composable
fun Rules(
    app: CapApp,
    change: (String) -> Unit,
    edit: (Json) -> Unit,
    guardPage: Boolean = false,
) {
    val bp = !guardPage
    var targetPicker by rememberSaveable { mutableStateOf(false) }
    if (guardPage) {
        BackHandler { app.panel = null }
        LaunchedEffect(Unit) { app.refresh() }
    }
    val rules = app.rules.filter { it.isBreakpoint() == bp }
    val hits =
        if (bp) app.breakpointHistory
        else app.guardHits
    val pending = app.pending.sortedBy { it.optLong("Deadline") }
    val guard = app.mode == "guard"
    val today = stamp(System.currentTimeMillis(), "yyyyMMdd")
    val recent = hits.filter { stamp(it.optLong("At"), "yyyyMMdd") == today }
    var search by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var blocksOnly by rememberSaveable { mutableStateOf(false) }
    val guardHits = !bp && app.guardTab == 1
    Column(Modifier.fillMaxSize()) {
        AppBar(
            if (bp) "断点" else "日常防护",
            if (bp) null
            else {
                { app.panel = null }
            },
        ) {
            if (guardHits) {
                TinyButton(Glyph.Search, "搜索命中") {
                    search = !search
                    query = ""
                }
                TinyButton(Glyph.ListFilter, "仅看阻断", if (blocksOnly) Active else Ink) {
                    blocksOnly = !blocksOnly
                }
            } else {
                TinyButton(Glyph.Plus, if (bp) "新建断点" else "新建防护规则") {
                    edit(json("Action" to if (bp) "request" else "block"))
                }
            }
        }
        if (bp) {
            if (!app.targetBackend("debug").controlsTraffic)
                Note("旁路观察期间断点不生效。已保存的规则可在下次使用 VPN 或透明代理时生效。")
            Tabs(listOf("待处理  ${pending.size}", "断点规则", "处理记录"), app.breakTab) { app.breakTab = it }
            if (app.breakTab == 0) {
                Queue(app, pending)
                return
            }
        } else {
            if (!guardHits) {
                HLine(Modifier.gutter().heightIn(min = 60.dp), 12) {
                    IconLine(Glyph.ShieldCheck, Ink, 21)
                    Label(
                        when {
                            guard -> "防护中"
                            app.resumeGuard -> "已暂停"
                            else -> "防护未开启"
                        },
                        Modifier.weight(1f),
                        16,
                        bold = true,
                    )
                    if (app.resumeGuard) Link("取消自动恢复") { app.resumeGuard = false }
                    else
                        Toggle(guard, "日常防护", !app.busy && !app.debug && app.targetBackend("guard").controlsTraffic) {
                            change(if (it) "guard" else "off")
                        }
                }
                Note(
                    when {
                        app.resumeGuard -> "抓包结束后按原范围自动恢复。"
                        !app.targetBackend("guard").controlsTraffic ->
                            "旁路不执行防护规则。开启前请先选择本地 VPN 或 Root 透明代理。"
                        app.debug -> "抓包中，可编辑防护规则，停止抓包后可开启。"
                        else -> "仅保留最近 500 条命中信息，不保存请求或响应正文。"
                    }
                )
                if (guard) app.rootCoverage?.status?.takeIf { it.isNotBlank() }?.let { Note(it, true) }
                InfoRow(
                    "适用应用",
                    appName(app.guardTarget),
                    click =
                        if (guard || app.resumeGuard || app.busy) null
                        else {
                            { targetPicker = true }
                        },
                )
                InfoRow("今日阻断", "${recent.count { it.str("State") == "已阻断" }} 次 · 最近 500 条内")
            }
            if (search && guardHits)
                Search(query, "搜索应用、域名或规则", Modifier.gutter().fillMaxWidth()) { query = it }
            Tabs(listOf("防护规则  ${rules.size}", "命中记录  ${hits.size}"), app.guardTab) {
                app.guardTab = it
            }
        }
        if (guardHits) {
            val filtered =
                hits.filter { x ->
                    (!blocksOnly || x.str("State") == "已阻断") &&
                        listOf("Host", "IP", "App", "RuleName").any {
                            x.str(it).contains(query, true)
                        }
                }
            var expanded by rememberSaveable { mutableStateOf("") }
            LazyColumn(Modifier.fillMaxSize()) {
                if (blocksOnly) item { Link("仅看阻断 · 清除筛选") { blocksOnly = false } }
                if (filtered.isEmpty())
                    item { Empty(Glyph.ShieldCheck, "暂无命中记录", "符合条件的记录会显示在这里。") }
                filtered
                    .groupBy { stamp(it.optLong("At"), "yyyyMMdd") }
                    .forEach { (day, rows) ->
                        item {
                            Section(
                                if (day == today) "今天"
                                else stamp(rows.first().optLong("At"), "MM 月 dd 日"),
                                "共阻断 ${rows.count{it.str("State")=="已阻断"}} 次",
                            )
                        }
                        items(rows, key = { it.str("ID") }) { x ->
                            val id = x.str("ID")
                            val hit = x.hits().first { !it.isBreakpoint() }
                            val r = rules.find { it.str("ID") == hit.str("ID") }
                            val blocked = hit.str("Action") == "block"
                            val on = expanded == id
                            HLine(
                                Modifier.fillMaxWidth()
                                    .clickable { expanded = if (on) "" else id }
                                    .gutter()
                                    .padding(vertical = 12.dp)
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Label(x.title(), size = 16, mono = true, lines = 1)
                                    Gap(5)
                                    Label(
                                        appName(x.str("App").ifBlank { "归属未知" }) +
                                            if (!on)
                                                "  ·  规则 ${app.ruleNo(hit.str("ID"))} ${actions[hit.str("Action")]}"
                                            else "",
                                        size = 13,
                                        color = Muted,
                                    )
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    Label(stamp(x.optLong("At")), size = 13, color = Muted)
                                    Gap(6)
                                    if (on)
                                        Label(
                                            if (blocked) "已阻断" else "已放行",
                                            color = if (blocked) Danger else Green,
                                        )
                                    else IconLine(Glyph.ChevronDown, Muted, 16)
                                }
                            }
                            if (on)
                                Column(Modifier.background(Base).padding(vertical = 8.dp)) {
                                    InfoRow("命中规则", hit.str("Name"))
                                    if (r != null) {
                                        InfoRow("当前条件", r.conditions())
                                        HLine(Modifier.gutter().padding(vertical = 10.dp), 12) {
                                            Act("查看规则", Modifier.weight(1f), Style.Alt) {
                                                app.verifying = r
                                            }
                                            if (r.optBoolean("Enabled"))
                                                Act("停用规则", Modifier.weight(1f), Style.DangerAlt) {
                                                    val changed = r.copy().put("Enabled", false)
                                                    app.update(changed)
                                                    app.verifying = changed
                                                }
                                        }
                                    } else Note("该规则已删除")
                                    InfoRow("协议", x.str("Protocol"))
                                    InfoRow("目标地址", x.endpoint())
                                    if (x.deliveredCode() > 0)
                                        InfoRow("本地状态码", x.deliveredCode().toString())
                                }
                            DividerLine()
                        }
                    }
            }
        } else if (bp && app.breakTab == 2) {
            LazyColumn {
                if (hits.isEmpty())
                    item { Empty(Glyph.History, "暂无处理记录", "完成断点处理后，在这里核对原始版本与实际版本。") }
                items(hits, key = { it.str("ID") }) { TrafficRow(app, it) }
            }
        } else
            LazyColumn(Modifier.fillMaxSize()) {
                if (rules.isEmpty())
                    item {
                        Empty(
                            if (bp) Glyph.Break else Glyph.ShieldCheck,
                            if (bp) "还没有断点" else "还没有防护规则",
                            "从记录详情创建，或手动填写匹配条件。",
                        ) {
                            Act(
                                if (bp) "新建断点" else "新建防护规则",
                                Modifier.widthIn(min = 164.dp),
                                Style.Alt,
                            ) {
                                edit(json("Action" to if (bp) "request" else "block"))
                            }
                        }
                    }
                items(rules, key = { it.str("ID") }) { r ->
                    val on = r.optBoolean("Enabled")
                    val suspended = !bp && r.deep() && on
                    val n = recent.count { x -> x.hits().any { it.str("ID") == r.str("ID") } }
                    Column(
                        Modifier.fillMaxWidth()
                            .clickable { edit(r) }
                            .gutter()
                            .padding(vertical = 16.dp)
                    ) {
                        HLine {
                            Column(Modifier.weight(1f)) {
                                Label(
                                    if (bp) r.str("Name")
                                    else
                                        r.str("Host").ifEmpty { r.str("IP") } +
                                            r.str("Path").ifEmpty {
                                                if (r.str("Host") == "" && r.str("IP") == "")
                                                    r.str("Name")
                                                else ""
                                            },
                                    size = 16,
                                    mono = !bp,
                                    bold = bp,
                                )
                                Gap(6)
                                Label(
                                    "${app.ruleNo(r.str("ID"))}  ·  ${appName(r.str("App"))}  ·  ${actions[r.str("Action")]}",
                                    size = 13,
                                    color = Muted,
                                )
                            }
                            if (suspended) Pill("已启用 · 暂挂", color = Gold)
                            Toggle(on, r.str("Name"), !suspended) {
                                app.update(r.copy().put("Enabled", it))
                            }
                        }
                        Gap(8)
                        if (bp) Label(r.conditions(), color = Muted)
                        if (suspended)
                            HLine {
                                IconLine(Glyph.TriangleAlert, Gold, 16)
                                Label("无法执行，日常防护看不到 HTTP 字段。", color = Gold)
                            }
                        else Label("${app.applicability(r)}，今日命中 $n 次", color = Body)
                    }
                    DividerLine()
                }
            }
    }
    if (guardPage && targetPicker)
        AppPicker(app, app.guardTarget, { targetPicker = false }, "防护范围") {
            if (!app.guarding && !app.resumeGuard && !app.busy) app.configureGuard(it)
            targetPicker = false
        }
}

@Composable
private fun Queue(app: CapApp, pending: List<Json>) {
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            app.setAlerts(it)
            if (!it) app.message = "系统通知未授权"
        }
    val allowed =
        Build.VERSION.SDK_INT < 33 ||
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
    HLine(Modifier.fillMaxWidth().background(Base).gutter().heightIn(min = 52.dp)) {
        IconLine(Glyph.Bell, Body, 18)
        Label("后台命中通知", Modifier.weight(1f), 15, bold = true)
        Toggle(app.pendingAlerts && allowed, "后台命中通知") {
            if (it && !allowed) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
            else app.setAlerts(it)
        }
    }
    DividerLine(false)
    LazyColumn(Modifier.fillMaxSize()) {
        if (pending.isEmpty())
            item {
                Empty(Glyph.Break, "暂无等待中的断点", "切换应用后，可从后台通知直接返回这里。\n命中后最多等待 60 秒，超时自动终止。") {
                    Act("查看断点规则", Modifier.widthIn(min = 160.dp), Style.Alt) { app.breakTab = 1 }
                }
            }
        else {
            item { Section("等待处理", "按剩余时间排序") { IconLine(Glyph.ArrowDownWideNarrow, Muted, 17) } }
            items(pending, key = { it.str("Ticket") }) { x ->
                val request = x.str("State") == "等待请求"
                val seconds = x.seconds(rememberNow())
                Column(
                    Modifier.fillMaxWidth()
                        .clickable { app.selected = x.str("ID") }
                        .gutter()
                        .padding(vertical = 16.dp)
                ) {
                    HLine {
                        Label(if (request) "请求断点" else "响应断点", bold = true)
                        Label(app.number(x), Modifier.weight(1f), color = Muted, mono = true)
                        Label("剩余 $seconds 秒", color = Active, bold = true)
                    }
                    Gap(10)
                    Countdown(seconds)
                    Gap(14)
                    HLine {
                        Label(x.str("Method"), size = 17, color = x.methodColor(), mono = true)
                        Label(x.str("Path"), Modifier.weight(1f), 17, mono = true, lines = 1)
                        IconLine(Glyph.ChevronRight, Faint, 17)
                    }
                    Gap(6)
                    Label(x.title(), color = Muted)
                    Gap(6)
                    HLine {
                        Label(
                            if (request) "请求还未发往服务端。" else "服务端已返回，应用还没有收到。",
                            Modifier.weight(1f),
                            color = Body,
                        )
                        Label(
                            appName(x.str("App").ifBlank { "归属未知" }),
                            Modifier.widthIn(max = 108.dp),
                            13,
                            Muted,
                            lines = 1,
                        )
                    }
                }
                DividerLine()
            }
            item {
                Gap(24)
                Act(
                    "全部原样放行 (${pending.size})",
                    Modifier.gutter().fillMaxWidth(),
                    Style.Alt,
                    icon = Glyph.CheckCheck,
                ) {
                    app.work {
                        val n =
                            pending.count { x ->
                                runCatching {
                                        Bridge.invoke(
                                            "resolve",
                                            "Token" to x.str("Ticket"),
                                            "Action" to "原样放行",
                                        )
                                    }
                                    .isSuccess
                            }
                        app.refresh()
                        app.message = "已放行 $n 项" + if (n < pending.size) "，其余已失效" else ""
                    }
                }
                Gap(20)
                Note("切换应用后，可从后台通知直接返回这里。每条请求最多等待 60 秒，超时自动终止。")
            }
        }
    }
}

@Composable
private fun RuleStatus(app: CapApp, r: Json) {
    val changed = r.optLong("ChangedAt")
    val id = r.str("ID")
    val hits = app.guardHits.filter { x -> x.hits().any { it.str("ID") == id } }
    if (!r.optBoolean("Enabled")) Note("规则已停用，请在目标应用中确认访问是否恢复。")
    Gap(12)
    Section("最近活动")
    if (changed > 0) InfoRow(stamp(changed), if (r.optBoolean("Enabled")) "规则已启用" else "规则已停用")
    hits.take(20).forEach { x ->
        InfoRow(stamp(x.optLong("At")), x.title() + " · " + x.str("State"))
    }
}

@Composable
fun RuleDetail(app: CapApp, edit: (Json) -> Unit, back: () -> Unit) {
    val id = app.verifying!!.str("ID")
    val r = app.rules.find { it.str("ID") == id }
    if (r == null) {
        LaunchedEffect(Unit) { back() }
        return
    }
    val enabled = r.optBoolean("Enabled")
    fun toggle() {
        app.update(r.copy().put("Enabled", !enabled))
    }
    Page(
        "规则详情",
        back,
        action = { TinyButton(Glyph.Pencil, "编辑规则") { edit(r) } },
        footer = { Footer("返回命中记录", if (enabled) "停用规则" else "重新启用", ::toggle, click = back) },
    ) {
        Scroll {
            Section("规则 ${app.ruleNo(id)}  " + if (enabled) "已启用" else "已停用") {
                Toggle(enabled, "规则状态") { toggle() }
            }
            Gap(18)
            Label(r.str("Name"), Modifier.gutter(), 20, bold = true)
            Note(r.conditions())
            Gap(18)
            DividerLine(false)
            RuleStatus(app, r)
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
fun RuleEditor(app: CapApp, initial: Json, copyToGuard: (Json) -> Unit, close: () -> Unit) {
    val temporary = initial.has("CaptureSession")
    val copying = initial.optBoolean("GuardCopy")
    val expired = temporary && (!app.debug || app.session != initial.str("CaptureSession"))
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
    if (picker)
        AppPicker(app, target, { picker = false }) {
            target = it
            picker = false
        }
    if (delete)
        Confirm("删除这条规则", "历史记录仍保留当时的命中原因。", "删除", { delete = false }) {
            app.update(initial, true)
            close()
        }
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
            .apply { if (temporary) put("CaptureSession", initial.str("CaptureSession")) }
    fun save() {
        error =
            when {
                host != "" && !validDomain(host) -> "请填写完整域名，IP 请填入地址栏"
                ip != "" && !InetAddresses.isNumericAddress(ip) -> "IP 地址无效"
                path != "" && (!path.startsWith("/") || '?' in path) -> "请填写以 / 开头且不含查询参数的路径"
                initial.optBoolean("UnknownApp") && target.isBlank() -> "未确认来源，请先指定一个应用"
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
            app.messageRule = rule.str("ID")
            app.message =
                when {
                    copying -> "已复制到日常防护，默认停用"
                    temporary -> "本次拦截 · ${app.applicability(rule)}"
                    else -> "规则 ${app.ruleNo(rule.str("ID"))} 已保存 · ${app.applicability(rule)}"
                }
            close()
        }
    }
    var field by remember { mutableStateOf("") }
    var extra by remember { mutableStateOf(false) }
    var entry by remember { mutableStateOf("") }
    fun edit(label: String, value: String) {
        entry = value
        field = label
    }
    if (field != "")
        Sheet(field, { field = "" }) {
            Entry(entry, Modifier.gutter().fillMaxWidth(), "留空表示不限", description = field) {
                entry = it
            }
            if (field == "应用包名")
                Link("从应用列表选择") {
                    field = ""
                    picker = true
                }
            if (field == "路径") Note("精确匹配路径，忽略查询参数。")
            if (field == "请求头") Note("填写头名称，或名称与值，如 Accept: application/json 或 Host: api.test。")
            Gap(12)
            Footer("确定", "取消", { field = "" }) {
                val v = entry.trim()
                when (field) {
                    "规则名" -> name = v
                    "方法" -> method = v.uppercase()
                    "应用包名" -> target = v
                    "域名" -> host = v.lowercase()
                    "IP 地址" -> ip = v
                    "路径" -> path = v
                    "响应状态" -> status = v
                    "请求头" -> header = v
                }
                field = ""
            }
        }
    val editing = initial.has("ID")
    Page(
        when {
            copying -> "复制到日常防护"
            temporary -> if (editing) "编辑本次拦截" else "创建拦截规则"
            else -> (if (editing) "编辑" else "新建") + if (bp) "断点" else "防护规则"
        },
        close,
        action = { if (editing) Link("删除", Danger) { delete = true } },
        footer = {
            if (error != "") Note(error, true)
            if (expired) Note("抓包已结束，临时规则已失效。", true)
            val submit =
                when {
                    copying -> "保存为停用规则"
                    editing -> "保存规则"
                    temporary -> "仅本次抓包启用"
                    else -> "保存并启用"
                }
            Footer(
                submit,
                if (bp) "" else "取消",
                close,
                enabled = !expired && !(copying && rule.deep()),
                click = ::save,
            )
        },
    ) {
        Scroll {
            Gap(4)
            Section(if (bp) "暂停阶段" else "执行动作")
            Gap(6)
            Box(Modifier.gutter()) {
                Segments(
                    if (bp) listOf("请求发出前", "响应交付前") else listOf("阻断", "放行"),
                    types.indexOf(action),
                    46,
                ) {
                    action = types[it]
                }
            }
            Gap(12)
            if (bp) {
                Note(if (action == "response") "服务端已返回响应，应用还没有收到。" else "请求尚未发往服务端，修改将影响这次请求。")
                Gap(14)
                DividerLine(false)
            }
            Gap(10)
            Section(
                if (bp) "匹配条件" else "作用范围",
                if (!bp && initial.has("From")) "来自记录 " + initial.str("From") else "需全部满足",
            )
            InfoRow(
                "应用",
                if (initial.optBoolean("UnknownApp") && target.isBlank()) "请指定应用"
                else appName(target),
            ) {
                edit("应用包名", target)
            }
            if (bp || temporary && extra || method != "")
                InfoRow("方法", method.ifEmpty { "不限" }, true) { edit("方法", method) }
            InfoRow("域名", host.ifEmpty { "不限" }, true) { edit("域名", host) }
            if (bp || temporary && extra || path != "")
                InfoRow("路径（忽略参数）", path.ifEmpty { "不限" }, true) { edit("路径", path) }
            if (action == "response")
                InfoRow("响应状态", status.ifEmpty { "不限" }, true) { edit("响应状态", status) }
            if (extra || ip != "") InfoRow("IP 地址", ip.ifEmpty { "不限" }, true) { edit("IP 地址", ip) }
            if ((bp || temporary) && extra || header != "")
                InfoRow("请求头", header.ifEmpty { "不限" }, true) { edit("请求头", header) }
            if (extra || editing) InfoRow("规则名", name.ifEmpty { "自动生成" }) { edit("规则名", name) }
            if (!extra)
                Box(Modifier.padding(horizontal = 10.dp)) {
                    Link("添加条件", icon = Glyph.Plus) { extra = true }
                }
            Gap(16)
            if (bp) Note(
                if (app.targetBackend("debug").controlsTraffic)
                    "保存后，请在目标应用中重新发起请求。可暂停已完整取得的 HTTP/1.x、HTTP/2 和 HTTP/3 请求或响应。长连接消息仅供查看。"
                else "可预先保存断点，旁路观察期间不生效。"
            )
            else {
                if (temporary) {
                    Section("范围预览", "仅本次抓包")
                    ScopePreview(app, rule)
                    Note("只影响后续匹配，停止抓包后自动失效。")
                    if (!expired)
                        HLine(Modifier.gutter()) {
                            Link("复制到日常防护", icon = Glyph.Copy) {
                                if (initial.optBoolean("UnknownApp") && target.isBlank())
                                    error = "请先指定一个应用"
                                else copyToGuard(rule.guardCopy(app.captureSetup.target))
                            }
                        }
                } else {
                    if (copying) {
                        Note("副本默认关闭，之后的修改互不影响。")
                        ScopePreview(app, rule)
                    }
                    if (rule.deep()) {
                        Note("日常防护无法识别 HTTP 路径、方法或请求头，不能按这些条件执行。", true)
                        if (
                            (host.isNotBlank() || ip.isNotBlank()) &&
                                path.isNotBlank() &&
                                method.isEmpty() &&
                                header.isEmpty()
                        )
                            HLine(Modifier.gutter()) {
                                Link(
                                    when {
                                        ip.isEmpty() -> "改为整个域名"
                                        host.isEmpty() -> "改为整个 IP 地址"
                                        else -> "移除路径限制"
                                    },
                                    Danger,
                                ) {
                                    path = ""
                                }
                            }
                    } else if (ip.isNotEmpty()) Note("所有匹配此 IP 地址的连接都会受影响，可能涉及多个域名。", true)
                    else if (host.isNotEmpty()) Note("此域名的所有路径都会受影响。", true)
                }
            }
        }
    }
}

@Composable
private fun ScopePreview(app: CapApp, rule: Json) {
    val candidates =
        app.rows
            .filter {
                it.str("Session") == app.viewedSession &&
                    it.str("Parent") == "" &&
                    it.str("Source") != "离线明文" &&
                    it.str("Path") != ""
            }
            .distinctBy {
                listOf(
                    it.str("App"),
                    it.title(),
                    it.str("Path").substringBefore("?"),
                    it.str("Method"),
                )
            }
    val matched =
        candidates.groupBy { x ->
            listOf("App", "Host", "Method", "IP", "Path").all { k ->
                rule.str(k).isBlank() || rule.str(k) == x.str(k).substringBefore('?')
            }
        }
    if (candidates.isEmpty() || rule.str("Header").isNotEmpty() || rule.conditions() == "全部可解析请求") {
        Label(rule.conditions(), Modifier.gutter(), 14, mono = true)
        return
    }
    val block = rule.str("Action") == "block"
    val samples = matched[true].orEmpty().take(2) + matched[false].orEmpty().take(1)
    samples.forEach { x ->
        val applies = matched[true]?.contains(x) == true
        val color = if (!applies) Muted else if (block) Danger else Green
        HLine(Modifier.gutter().heightIn(min = 42.dp)) {
            if (applies) IconLine(if (block) Glyph.Ban else Glyph.CircleCheck, color, 16)
            else Label("—", color = Muted)
            Label(
                x.title() + x.str("Path").substringBefore("?"),
                Modifier.weight(1f),
                13,
                Body,
                mono = true,
            )
            Label(if (!applies) "不匹配" else if (block) "阻断" else "放行", size = 13, color = color)
        }
    }
    Note("以上按已捕获请求预览本条规则，实际执行还取决于抓包方式及其他规则。")
}

fun Json.independentRule(scope: String): Json =
    copy().apply {
        listOf("ID", "ChangedAt", "Name", "CaptureSession", "GuardCopy").forEach { remove(it) }
        if (str("App").isBlank() && scope.isNotBlank()) put("App", scope)
    }

fun Json.guardCopy(scope: String) =
    independentRule(scope).put("GuardCopy", true).put("Enabled", false)

@Composable
fun SessionRules(app: CapApp, edit: (Json) -> Unit) {
    var importing by remember { mutableStateOf(false) }
    Page(
        "本次拦截",
        { app.panel = null },
        action = {
            TinyButton(Glyph.Plus, "新建临时规则") {
                edit(
                    json(
                        "Action" to "block",
                        "CaptureSession" to app.session,
                        "App" to app.captureSetup.target,
                    )
                )
            }
        },
    ) {
        Note("仅影响本次抓包的后续流量。停止后规则失效，命中原因随记录保留。")
        HLine(Modifier.gutter()) { Link("从防护规则复制", icon = Glyph.Copy) { importing = true } }
        DividerLine(false)
        LazyColumn(Modifier.fillMaxSize()) {
            if (app.sessionRules.isEmpty())
                item { Empty(Glyph.Ban, "未启用本次拦截", "从记录详情创建规则，或点右上角添加。") }
            items(app.sessionRules, key = { it.str("ID") }) { r ->
                HLine(
                    Modifier.fillMaxWidth().clickable { edit(r) }.gutter().padding(vertical = 12.dp)
                ) {
                    Column(Modifier.weight(1f)) {
                        Label(r.str("Name"), size = 16, bold = true)
                        Label(r.conditions(), size = 13, color = Body)
                        Label(app.applicability(r), size = 13, color = Muted)
                    }
                    Toggle(r.optBoolean("Enabled"), r.str("Name")) {
                        app.update(r.copy().put("Enabled", it))
                    }
                }
                DividerLine()
            }
        }
    }
    if (importing)
        Sheet("从防护规则复制", { importing = false }) {
            val available = app.rules.filterNot { it.isBreakpoint() }
            if (available.isEmpty()) Note("暂无可复制的防护规则。")
            for (r in available) InfoRow(r.str("Name"), r.conditions()) {
                importing = false
                edit(
                    r.independentRule(app.guardTarget)
                        .put("CaptureSession", app.session)
                        .put("Enabled", true)
                )
            }
        }
}
