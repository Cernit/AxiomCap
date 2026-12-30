package dev.axiomcap

import android.Manifest
import android.content.pm.PackageManager
import android.net.InetAddresses
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.runtime.*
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
    Box(Modifier.fillMaxWidth().height(6.dp).background(Hair, CircleShape)) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(seconds / 60f).background(Accent, CircleShape))
    }
}

@Composable
internal fun Rules(nav: WorkspaceNavigator, edit: (Json) -> Unit) {
    val app = nav.app
    val tabs = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    Column(Modifier.fillMaxSize()) {
        AppBar("规则") {
            Link("规则组", Active, Glyph.ListFilter) { nav.push(WorkspacePage.RULE_GROUPS) }
            TinyButton(Glyph.Bell, "断点通知") { nav.push(WorkspacePage.NOTIFICATIONS) }
            MoreButton { nav.push(WorkspacePage.MORE) }
        }
        Tabs(RuleTab.entries.map { it.title }, app.ruleTab.ordinal) { app.ruleTab = RuleTab.entries[it] }
        tabs.SaveableStateProvider(app.ruleTab.name) {
            when (app.ruleTab) {
                RuleTab.BREAKPOINTS -> Breakpoints(app, edit)
                RuleTab.REWRITES -> RewriteWorkspace(nav.extensions)
            }
        }
    }
}

@Composable
internal fun PendingLink(app: CapApp, open: (String) -> Unit) {
    val entry = app.pending.minByOrNull { it.optLong("Deadline") } ?: return
    HLine(
        Modifier.fillMaxWidth().background(Wash).clickable { open(entry.str("ID")) }
            .gutter().heightIn(min = 44.dp), 7,
    ) {
        IconLine(Glyph.CirclePause, Active, 18)
        Label("${app.pending.size} 个断点待处理", size = 13, bold = true, color = Active)
        Label("${entry.seconds(rememberNow())} s", Modifier.weight(1f), 13, Active, mono = true)
        Label("立即处理", size = 13, color = Active, bold = true)
        IconLine(Glyph.ChevronRight, Active, 16)
    }
}

@Composable
internal fun NotificationSheet(app: CapApp, close: () -> Unit) {
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        app.setAlerts(it)
        if (!it) app.message = "系统通知未授权"
    }
    val allowed = Build.VERSION.SDK_INT < 33 ||
        app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    Sheet("断点通知", close) {
        Setting("后台命中通知", Glyph.Bell, subtitle = "切到目标应用后也能收到断点提醒", trailing = {
            Toggle(app.pendingAlerts && allowed, "后台命中通知") {
                if (it && !allowed) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                else app.setAlerts(it)
            }
        })
        Notice("每条请求最多等待 60 秒，超时自动终止。关闭提醒不会改变断点规则。")
        Act("完成", Modifier.fillMaxWidth().gutter(), click = close)
    }
}

private fun CapApp.passUnmodified(entries: List<Json>) = work {
    val n = withContext(Dispatchers.Default) {
        entries.count { x ->
            runCatching { resolveReference(x, "原样放行") }.isSuccess
        }
    }
    refresh()
    message = "已放行 $n 项" + if (n < entries.size) "，其余已失效" else ""
}

@Composable
private fun Breakpoints(app: CapApp, edit: (Json) -> Unit) {
    val pending = app.pending.sortedBy { it.optLong("Deadline") }
    val history = app.breakpointHistory
    val state = rememberLazyListState()
    LaunchedEffect(pending.firstOrNull()?.str("Ticket")) {
        if (pending.isNotEmpty()) state.scrollToItem(0)
    }
    LazyColumn(Modifier.fillMaxSize(), state, contentPadding = PaddingValues(bottom = 20.dp)) {
        item {
            if (!app.methodSetup.capabilities.controlsTraffic)
                Notice("旁路观察期间断点不生效。已保存的规则可在下次使用 VPN 或透明代理时生效。", Tone.GOLD)
            Section("等待处理") {
                Tag(pending.size.toString(), if (pending.isEmpty()) Tone.NEUTRAL else Tone.ORANGE)
            }
            if (pending.isEmpty()) GroupCard {
                Setting("暂无等待中的断点", Glyph.CirclePause,
                    subtitle = if (app.debug) "命中时可从任意主页进入处理" else "下一次可控抓包时生效",
                    trailing = { IconLine(Glyph.Check, Green, 19) })
            }
        }
        items(pending, key = { it.str("Ticket") }) { x ->
            GroupCard {
                Column(Modifier.fillMaxWidth().clickable { app.selected = x.str("ID") }.padding(16.dp)) {
                    val seconds = x.seconds(rememberNow())
                    HLine {
                        Tag(if (x.str("State") == "等待请求") "请求发出前" else "响应交付前", Tone.ORANGE)
                        Spacer(Modifier.weight(1f))
                        Label("$seconds s", color = Active, mono = true, bold = true)
                    }
                    Gap(12)
                    Countdown(seconds)
                    Gap(14)
                    HLine {
                        Label(x.str("Method"), color = x.methodColor(), mono = true, bold = true)
                        Endpoint(x.str("Path"), Modifier.weight(1f), lines = 2)
                    }
                    Gap(4)
                    Label(x.title() + " · " + appName(x.str("App").ifBlank { "归属未知" }),
                        size = 13, color = Muted, lines = 2)
                    Gap(12)
                    HLine {
                        Act("原样放行", Modifier.weight(1f), Style.Alt, seconds > 0, height = 42, size = 14) {
                            app.passUnmodified(listOf(x))
                        }
                        Act("查看并处理", Modifier.weight(1f), enabled = seconds > 0,
                            icon = Glyph.ArrowRight, height = 42, size = 14) { app.selected = x.str("ID") }
                    }
                }
            }
            Gap(9)
        }
        if (pending.size > 1) item {
            Act("全部原样放行 (${pending.size})", Modifier.gutter().fillMaxWidth(), Style.Alt, icon = Glyph.CheckCheck) {
                app.passUnmodified(pending)
            }
        }
        item {
            Gap(10)
            Section("断点规则") { Link("添加", Active, Glyph.Plus) { edit(json("Action" to "request")) } }
            if (app.rules.isEmpty()) Notice("从请求详情设置断点，可自动带入匹配条件。")
        }
        ruleRows(app, app.rules, history, edit)
        item {
            Gap(8)
            Section("处理记录")
            if (history.isEmpty()) Label("还没有处理过断点。", Modifier.gutter(), 13, Muted)
        }
        items(history, key = { it.str("ID") }) { TrafficRow(app, it) }
    }
}

private fun LazyListScope.ruleRows(app: CapApp, rules: List<Json>, hits: List<Json>, edit: (Json) -> Unit) {
    val today = stamp(System.currentTimeMillis(), "yyyyMMdd")
    items(rules, key = { "rule-" + it.str("ID") }) { r ->
        val enabled = r.optBoolean("Enabled")
        val count = remember(r, hits, today) {
            hits.count { x -> stamp(x.optLong("At"), "yyyyMMdd") == today &&
                x.hits().any { it.str("ID") == r.str("ID") } }
        }
        GroupCard {
            HLine(Modifier.fillMaxWidth().clickable { edit(r) }.padding(horizontal = 14.dp, vertical = 12.dp)) {
                Column(Modifier.weight(1f)) {
                    HLine(space = 6) {
                        Label(r.str("Name"), Modifier.weight(1f, false), 15, bold = true, lines = 2)
                        Tag(if (r.str("Action") == "request") "请求发出前" else "响应交付前", Tone.ORANGE)
                    }
                    Gap(3)
                    Label(r.conditions(), color = Muted, size = 12, mono = true, lines = 2)
                    if (enabled || count > 0) {
                        Label(app.applicability(r) + if (count > 0) " · 今日命中 $count 次" else "",
                            size = 12, color = Muted)
                    }
                }
                Toggle(enabled, r.str("Name"), !app.busy) {
                    app.update(r.copy().put("Enabled", it))
                }
            }
        }
        Gap(6)
    }
}

fun Json.isBreakpoint() = str("Action") in listOf("request", "response")

fun Json.conditions() =
    listOf("App", "Host", "IP", "Method", "Path", "Header", "Code")
        .map { str(it) }
        .filter { it != "" && it != "0" }
        .joinToString("  ·  ")
        .ifEmpty { "全部可解析请求" }

@Composable
fun RuleEditor(app: CapApp, initial: Json, close: () -> Unit) {
    val revision = remember { app.workspace.revision("rules") }
    val types = listOf("request", "response")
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
            if (app.update(initial, true, revision)) close()
        }
    val code = if (action == "response") status.toIntOrNull() ?: 0 else 0
    val rule = json(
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
    fun save() {
        error =
            when {
                host != "" && !validDomain(host) -> "请填写完整域名，IP 请填入地址栏"
                ip != "" && !InetAddresses.isNumericAddress(ip) -> "IP 地址无效"
                path != "" && (!path.startsWith("/") || '?' in path) -> "请填写以 / 开头且不含查询参数的路径"
                action == "response" && status != "" && code !in 100..599 -> "状态码无效"
                else -> ""
            }
        if (error == "") {
            if (initial.has("ID")) rule.put("ID", initial.str("ID"))
            rule.put(
                "Name",
                name.trim().ifEmpty {
                    (if (action == "request") "请求断点" else "响应断点") +
                        " · " +
                        listOf(host.ifEmpty { ip }, path)
                            .joinToString("")
                            .ifEmpty { rule.conditions() }
                            .take(60)
                },
            )
            if (!app.update(rule, expected = revision)) {
                error = app.message
                return
            }
            app.messageRule = rule.str("ID")
            app.message = "规则 ${app.ruleNo(rule.str("ID"))} 已保存 · ${app.applicability(rule)}"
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
        if (editing) "编辑断点" else "新建断点",
        close,
        action = { if (editing) Link("删除", Danger) { delete = true } },
        footer = {
            if (error != "") Note(error, true)
            Footer(if (editing) "保存规则" else "保存并启用", "", close, click = ::save)
        },
    ) {
        Scroll {
            Gap(4)
            Section("暂停阶段")
            Gap(6)
            Box(Modifier.gutter()) {
                Segments(
                    listOf("请求发出前", "响应交付前"),
                    types.indexOf(action),
                    46,
                ) {
                    action = types[it]
                }
            }
            Gap(12)
            Note(if (action == "response") "服务端已返回响应，应用还没有收到。" else "请求尚未发往服务端，修改将影响这次请求。")
            Gap(14)
            DividerLine(false)
            Gap(10)
            Section("匹配条件", "需全部满足")
            InfoRow("应用", appName(target)) { edit("应用包名", target) }
            InfoRow("方法", method.ifEmpty { "不限" }, true) { edit("方法", method) }
            InfoRow("域名", host.ifEmpty { "不限" }, true) { edit("域名", host) }
            InfoRow("路径（忽略参数）", path.ifEmpty { "不限" }, true) { edit("路径", path) }
            if (action == "response")
                InfoRow("响应状态", status.ifEmpty { "不限" }, true) { edit("响应状态", status) }
            if (extra || ip != "") InfoRow("IP 地址", ip.ifEmpty { "不限" }, true) { edit("IP 地址", ip) }
            if (extra || header != "")
                InfoRow("请求头", header.ifEmpty { "不限" }, true) { edit("请求头", header) }
            if (extra || editing) InfoRow("规则名", name.ifEmpty { "自动生成" }) { edit("规则名", name) }
            if (!extra)
                Box(Modifier.padding(horizontal = 10.dp)) {
                    Link("添加条件", icon = Glyph.Plus) { extra = true }
                }
            Gap(16)
            Note(
                if (app.methodSetup.capabilities.controlsTraffic)
                    "保存后，请在目标应用中重新发起请求。可暂停已完整取得的 HTTP/1.x、HTTP/2 和 HTTP/3 请求或响应。长连接消息仅供查看。"
                else "可预先保存断点，旁路观察期间不生效。"
            )
        }
    }
}
