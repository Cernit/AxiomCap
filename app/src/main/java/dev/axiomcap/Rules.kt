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
        AppBar(uiText(R.string.rules)) {
            Link(uiText(R.string.rule_groups), Active, Glyph.ListFilter) { nav.push(WorkspacePage.RULE_GROUPS) }
            TinyButton(Glyph.Bell, uiText(R.string.breakpoint_alerts)) { nav.push(WorkspacePage.NOTIFICATIONS) }
            MoreButton { nav.push(WorkspacePage.MORE) }
        }
        Tabs(RuleTab.entries.map { it.title }, app.ruleTab.ordinal) { app.ruleTab = RuleTab.entries[it] }
        WorkspaceTabs(target = app.ruleTab, modifier = Modifier.weight(1f)) { tab ->
            tabs.SaveableStateProvider(tab.name) {
                when (tab) {
                    RuleTab.BREAKPOINTS -> Breakpoints(app, edit)
                    RuleTab.REWRITES -> RewriteWorkspace(nav.extensions)
                }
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
        Label(uiText(R.string.rules_pending_breakpoints, app.pending.size), size = 13, bold = true, color = Active)
        Label("${entry.seconds(rememberNow())} s", Modifier.weight(1f), 13, Active, mono = true)
        Label(uiText(R.string.review_now), size = 13, color = Active, bold = true)
        IconLine(Glyph.ChevronRight, Active, 16)
    }
}

@Composable
internal fun NotificationSheet(app: CapApp, close: () -> Unit) {
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        app.setAlerts(it)
        if (!it) app.message = uiText(R.string.notifications_not_allowed)
    }
    val allowed = Build.VERSION.SDK_INT < 33 ||
        app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    Sheet(uiText(R.string.breakpoint_alerts), close, footer = {
        Footer(uiText(R.string.done), click = close)
    }) {
        GroupCard {
            Setting(uiText(R.string.background_alerts), Glyph.Bell, subtitle = uiText(R.string.receive_breakpoint_alerts_while_using_the), trailing = {
                Toggle(app.pendingAlerts && allowed, uiText(R.string.background_alerts)) {
                    if (it && !allowed) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    else app.setAlerts(it)
                }
            })
        }
        Notice(uiText(R.string.requests_time_out_after_seconds_turning))
    }
}

private fun CapApp.passUnmodified(entries: List<Json>) = work {
    val n = withContext(Dispatchers.Default) {
        entries.count { x ->
            runCatching { resolveReference(x, "原样放行") }.isSuccess
        }
    }
    refresh()
    message = uiText(R.string.allowed, n) + if (n < entries.size) uiText(R.string.others_expired) else ""
}

@Composable
private fun Breakpoints(app: CapApp, edit: (Json) -> Unit) {
    val pending = app.pending.sortedBy { it.optLong("Deadline") }
    val history = app.breakpointHistory
    val state = rememberLazyListState()
    LaunchedEffect(pending.firstOrNull()?.str("Ticket")) {
        if (pending.isNotEmpty()) state.scrollToItem(0)
    }
    LazyColumn(Modifier.fillMaxSize(), state, contentPadding = PaddingValues(bottom = LocalWorkspaceBottom.current + 20.dp)) {
        item {
            if (!app.methodSetup.capabilities.controlsTraffic)
                Notice(uiText(R.string.breakpoints_are_inactive_in_passive_mode), Tone.GOLD)
            Section(uiText(R.string.pending)) {
                Tag(pending.size.toString(), if (pending.isEmpty()) Tone.NEUTRAL else Tone.ORANGE)
            }
            if (pending.isEmpty()) GroupCard {
                Setting(uiText(R.string.no_pending_breakpoints), Glyph.CirclePause,
                    subtitle = if (app.debug) uiText(R.string.review_hits_from_any_main_page) else uiText(R.string.applies_to_the_next_supported_capture),
                    trailing = { IconLine(Glyph.Check, Green, 19) })
            }
        }
        items(pending, key = { it.str("Ticket") }) { x ->
            GroupCard {
                Column(Modifier.fillMaxWidth().clickable { app.selected = x.str("ID") }.padding(16.dp)) {
                    val seconds = x.seconds(rememberNow())
                    HLine {
                        Tag(if (x.str("State") == "等待请求") uiText(R.string.before_sending) else uiText(R.string.before_delivery), Tone.ORANGE)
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
                    Label(x.title() + " · " + appName(x.str("App").ifBlank { uiText(R.string.unknown_app) }),
                        size = 13, color = Muted, lines = 2)
                    Gap(12)
                    HLine {
                        Act(uiText(R.string.allow_as_is), Modifier.weight(1f), Style.Alt, seconds > 0, height = 42, size = 14) {
                            app.passUnmodified(listOf(x))
                        }
                        Act(uiText(R.string.review), Modifier.weight(1f), enabled = seconds > 0,
                            icon = Glyph.ArrowRight, height = 42, size = 14) { app.selected = x.str("ID") }
                    }
                }
            }
            Gap(9)
        }
        if (pending.size > 1) item {
            Act(uiText(R.string.allow_all_as_is, pending.size), Modifier.gutter().fillMaxWidth(), Style.Alt, icon = Glyph.CheckCheck) {
                app.passUnmodified(pending)
            }
        }
        item {
            Gap(10)
            Section(uiText(R.string.breakpoint_rules)) { Link(uiText(R.string.add), Active, Glyph.Plus) { edit(json("Action" to "request")) } }
            if (app.rules.isEmpty()) Notice(uiText(R.string.set_a_breakpoint_in_request_details))
        }
        ruleRows(app, app.rules, history, edit)
        item {
            Gap(8)
            Section(uiText(R.string.decision_history))
            if (history.isEmpty()) Label(uiText(R.string.no_breakpoint_decisions_yet), Modifier.gutter(), 13, Muted)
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
                        Tag(if (r.str("Action") == "request") uiText(R.string.before_sending) else uiText(R.string.before_delivery), Tone.ORANGE)
                    }
                    Gap(3)
                    Label(r.conditions(), color = Muted, size = 12, mono = true, lines = 2)
                    if (enabled || count > 0) {
                        Label(app.applicability(r) + if (count > 0) uiText(R.string.hits_today, count) else "",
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
        .ifEmpty { uiText(R.string.all_readable_requests) }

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
        Confirm(uiText(R.string.delete_this_rule), uiText(R.string.past_records_retain_their_match_reasons), uiText(R.string.delete), { delete = false }) {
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
                host != "" && !validDomain(host) -> uiText(R.string.enter_a_full_domain_use_the)
                ip != "" && !InetAddresses.isNumericAddress(ip) -> uiText(R.string.invalid_ip_address)
                path != "" && (!path.startsWith("/") || '?' in path) -> uiText(R.string.enter_a_path_starting_with_without)
                action == "response" && status != "" && code !in 100..599 -> uiText(R.string.invalid_status_code)
                else -> ""
            }
        if (error == "") {
            if (initial.has("ID")) rule.put("ID", initial.str("ID"))
            rule.put(
                "Name",
                name.trim().ifEmpty {
                    (if (action == "request") uiText(R.string.request_breakpoint) else uiText(R.string.response_breakpoint)) +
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
            app.message = uiText(R.string.rule_saved, app.ruleNo(rule.str("ID")), app.applicability(rule))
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
            Entry(entry, Modifier.gutter().fillMaxWidth(), uiText(R.string.leave_blank_for_any), description = field) {
                entry = it
            }
            if (field == uiText(R.string.app_package))
                Link(uiText(R.string.choose_from_apps)) {
                    field = ""
                    picker = true
                }
            if (field == uiText(R.string.path)) Note(uiText(R.string.match_the_exact_path_ignoring_query))
            if (field == uiText(R.string.request_headers)) Note(uiText(R.string.enter_a_header_name_or_a))
            Gap(12)
            Footer(uiText(R.string.ok), uiText(R.string.cancel), { field = "" }) {
                val v = entry.trim()
                when (field) {
                    uiText(R.string.rule_name) -> name = v
                    uiText(R.string.repeatereditor_method) -> method = v.uppercase()
                    uiText(R.string.app_package) -> target = v
                    uiText(R.string.domain) -> host = v.lowercase()
                    uiText(R.string.ip_address) -> ip = v
                    uiText(R.string.path) -> path = v
                    uiText(R.string.response_status) -> status = v
                    uiText(R.string.request_headers) -> header = v
                }
                field = ""
            }
        }
    val editing = initial.has("ID")
    Page(
        if (editing) uiText(R.string.edit_breakpoint) else uiText(R.string.new_breakpoint),
        close,
        action = { if (editing) Link(uiText(R.string.delete), Danger) { delete = true } },
        footer = {
            if (error != "") Note(error, true)
            Footer(if (editing) uiText(R.string.save_rule) else uiText(R.string.save_and_enable), "", close, click = ::save)
        },
    ) {
        Scroll {
            Gap(4)
            Section(uiText(R.string.pause_at))
            Gap(6)
            Box(Modifier.gutter()) {
                Segments(
                    listOf(uiText(R.string.before_sending), uiText(R.string.before_delivery)),
                    types.indexOf(action),
                    46,
                ) {
                    action = types[it]
                }
            }
            Gap(12)
            Note(if (action == "response") uiText(R.string.the_server_has_responded_the_app) else uiText(R.string.the_request_hasnt_been_sent_yet))
            Gap(14)
            DividerLine(false)
            Gap(10)
            Section(uiText(R.string.conditions), uiText(R.string.match_all))
            InfoRow(uiText(R.string.apply), appName(target)) { edit(uiText(R.string.app_package), target) }
            InfoRow(uiText(R.string.repeatereditor_method), method.ifEmpty { uiText(R.string.any) }, true) { edit(uiText(R.string.repeatereditor_method), method) }
            InfoRow(uiText(R.string.domain), host.ifEmpty { uiText(R.string.any) }, true) { edit(uiText(R.string.domain), host) }
            InfoRow(uiText(R.string.path_without_query), path.ifEmpty { uiText(R.string.any) }, true) { edit(uiText(R.string.path), path) }
            if (action == "response")
                InfoRow(uiText(R.string.response_status), status.ifEmpty { uiText(R.string.any) }, true) { edit(uiText(R.string.response_status), status) }
            if (extra || ip != "") InfoRow(uiText(R.string.ip_address), ip.ifEmpty { uiText(R.string.any) }, true) { edit(uiText(R.string.ip_address), ip) }
            if (extra || header != "")
                InfoRow(uiText(R.string.request_headers), header.ifEmpty { uiText(R.string.any) }, true) { edit(uiText(R.string.request_headers), header) }
            if (extra || editing) InfoRow(uiText(R.string.rule_name), name.ifEmpty { uiText(R.string.rules_automatic) }) { edit(uiText(R.string.rule_name), name) }
            if (!extra)
                Box(Modifier.padding(horizontal = 10.dp)) {
                    Link(uiText(R.string.add_condition), icon = Glyph.Plus) { extra = true }
                }
            Gap(16)
            Note(
                if (app.methodSetup.capabilities.controlsTraffic)
                    uiText(R.string.after_saving_make_a_new_request)
                else uiText(R.string.breakpoints_can_be_saved_ahead_of)
            )
        }
    }
}
