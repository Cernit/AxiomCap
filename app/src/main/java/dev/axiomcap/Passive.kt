package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

private val levels = linkedMapOf("high" to "高", "medium" to "中", "low" to "低", "info" to "提示")
private val confidence = mapOf("certain" to "确定", "firm" to "较可信", "tentative" to "待确认")
private val locations = mapOf(
    "request.url" to "请求地址", "request.headers" to "请求头", "request.body" to "请求正文",
    "response.headers" to "响应头", "response.body" to "响应正文",
)

private fun Json.findings() = optJSONArray("Findings")?.objects().orEmpty()
private fun Json.evidenceTab() = if (str("location").startsWith("response.")) 2 else 1
private fun Json.level() = levels[str("severity")] ?: "提示"
@Composable
private fun Json.tint() = when (str("severity")) {
    "high" -> Danger
    "medium" -> Gold
    "low" -> Blue
    else -> Muted
}

internal class CheckSummary(rows: List<Json>, report: Json? = null) {
    val checked = report?.getInt("checked") ?: rows.count { it.str("Scan") == "done" }
    val pending = report?.getInt("pending") ?: rows.count { it.str("Scan") == "pending" }
    val incomplete = report?.getInt("incomplete") ?: rows.count { it.str("Scan") in incompleteStates }
    val unscanned = report?.getInt("unscanned") ?: rows.count { it.str("Scan").isEmpty() }
    val failed = report?.getInt("failed") ?: rows.count { it.str("Scan") == "failed" }
    val flagged = report?.getInt("flagged") ?: rows.count { it.findings().isNotEmpty() }
    val high = report?.getInt("high") ?: rows.count { row -> row.findings().any { it.str("severity") == "high" } }
    val limited = report?.getInt("limited") ?: rows.count { it.has("Scan") && it.optBoolean("Partial") }
    val skipped = report?.getInt("skipped") ?: rows.count { it.str("Scan") == "skipped" }
    val groups by lazy {
        if (report == null) groupedFindings(rows) else {
            val byId = rows.associateBy { it.str("ID") }
            report.optJSONArray("items")?.objects().orEmpty().map { entry ->
                FindingGroup(entry.getJSONObject("issue"), entry.str("host")).also { group ->
                    entry.getJSONArray("ids").pluginStrings().mapTo(group.records) { byId.getValue(it) }
                }
            }
        }
    }
    companion object {
        val incompleteStates = setOf("failed", "skipped", "cancelled", "partial")
    }
}

@Composable
internal fun PassiveStatus(app: CapApp, rows: List<Json>, open: () -> Unit) {
    val stats = remember(rows) { CheckSummary(rows, app.analysis(rows).checks(summaryOnly = true)) }
    if (stats.checked + stats.incomplete + stats.pending == 0 &&
        !(app.debug && app.viewedSession == app.session && app.plugins.enabled.any { "passive" in it.pkg.kinds })) return
    val color = when {
        stats.high > 0 -> Danger
        stats.incomplete > 0 || stats.flagged > 0 -> Gold
        else -> Muted
    }
    HLine(Modifier.fillMaxWidth().background(Base).clickable(onClick = open).gutter().heightIn(min = 40.dp), 8) {
        IconLine(Glyph.ShieldCheck, color, 16)
        Label("被动检查", size = 13, color = Body, bold = true)
        Label(buildList {
            if (stats.flagged > 0) add("${stats.flagged} 条有发现")
            else add("已检查 ${stats.checked} 条")
            if (stats.high > 0) add("高 ${stats.high}")
            if (stats.pending > 0) add("待查 ${stats.pending}")
            if (stats.incomplete > 0) add("未完成 ${stats.incomplete}")
        }.joinToString(" · "), Modifier.weight(1f), 13, color, lines = 2)
        IconLine(Glyph.ChevronRight, Faint, 16)
    }
}

@Composable
internal fun FindingBadge(row: Json) {
    val list = row.optJSONArray("Findings") ?: return
    val top = list.optJSONObject(0) ?: return
    HLine(Modifier.gutter().padding(bottom = 8.dp), 6) {
        IconLine(Glyph.TriangleAlert, top.tint(), 14)
        Label(top.level() + " · " + top.str("title"), Modifier.weight(1f), 13, top.tint(), lines = 1)
        if (list.length() > 1) Label("+${list.length() - 1}", color = Muted, size = 12)
    }
}

@Composable
internal fun FindingDescription(issue: Json) {
    Column(Modifier.gutter().padding(vertical = 12.dp)) {
        HLine {
            Pill(issue.level(), color = issue.tint())
            Label(issue.str("title"), Modifier.weight(1f), 16, bold = true)
        }
        Gap(8)
        Label("${locations[issue.str("location")]} · 置信度 ${confidence[issue.str("confidence")]}", color = Muted, size = 13)
        Gap(10)
        Label(issue.str("evidence"), color = Body)
        Gap(8)
        Label("建议", bold = true, size = 13)
        Gap(4)
        Label(issue.str("advice"), color = Body)
        if (issue.has("plugin")) {
            Gap(8)
            Label("${issue.str("name")} v${issue.str("version")} · ${issue.str("id")}", size = 12, color = Muted)
        }
    }
    DividerLine()
}

@Composable
internal fun RecordFindings(x: Json, archived: Boolean = false, inspect: (Int) -> Unit) {
    val issues = remember(x) { x.findings() }
    if (issues.isEmpty()) {
        if (x.str("Scan") in CheckSummary.incompleteStates) Note(if (archived) "归档时插件检查未完成。" else "插件检查未完成。可在停止后重新检查。", true)
        return
    }
    var visible by remember { mutableStateOf(false) }
    val first = issues.first()
    InfoRow("被动检查 · ${issues.size} 项", first.str("title"), color = first.tint(), icon = Glyph.TriangleAlert) {
        visible = true
    }
    if (visible) Sheet("检查发现", { visible = false }) {
        Note("检查使用原始请求和上游响应，请结合实际发送内容及应用场景核对。")
        if (x.optBoolean("Partial")) Note("记录不完整，部分内容无法检查。", true)
        issues.forEach { issue ->
            FindingDescription(issue)
            InfoRow("查看证据", locations[issue.str("location")].orEmpty(), color = Active, icon = Glyph.Search) {
                visible = false
                inspect(issue.evidenceTab())
            }
        }
    }
}

internal class FindingGroup(val issue: Json, val host: String) {
    val records = mutableListOf<Json>()
    fun key() = listOf(issue.str("plugin"), issue.str("version"), issue.str("id"), host).joinToString("/")
}

private fun groupedFindings(rows: List<Json>): List<FindingGroup> {
    val groups = linkedMapOf<List<String>, FindingGroup>()
    for (r in rows) for (i in r.findings()) {
        val host = r.title()
        val key = listOf(i.str("plugin"), i.str("version"), i.str("id"), host)
        groups.getOrPut(key) { FindingGroup(i, host) }.records.add(r)
    }
    return groups.values.sortedBy { levels.keys.indexOf(it.issue.str("severity")) }
}

@Composable
internal fun ChecksOverview(nav: WorkspaceNavigator, rows: List<Json>) {
    val app = nav.app
    val plugins = app.plugins.items.filter { "passive" in it.pkg.kinds }
    val enabled = plugins.filter { it.enabled }
    val stats = remember(rows) { CheckSummary(rows, app.analysis(rows).checks()) }
    val groups = stats.groups
    val session = app.viewedSession
    val live = app.debug && app.session == session
    var confirm by remember { mutableStateOf(false) }
    fun configure() {
        nav.extensions.page = if (plugins.isEmpty()) ExtensionPage.LIBRARY else ExtensionPage.INSTALLED
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        item {
            Section("被动检查") { Link("检查插件", icon = Glyph.Puzzle, click = ::configure) }
            if (stats.pending > 0) Note("还有 ${stats.pending} 条正在检查…")
            if (stats.incomplete > 0 || stats.limited > 0)
                Notice("${stats.incomplete} 条未完整检查，${stats.limited} 条内容不完整。查看检查详情。", Tone.GOLD) {
                    nav.push(WorkspacePage.CHECKS)
                }
        }
        items(groups, key = { it.key() }) { group ->
            val issue = group.issue
            Setting(issue.str("title"), Glyph.ShieldAlert, subtitle = "${group.host} · ${group.records.size} 条",
                tone = Tone.GOLD, trailing = { Pill(issue.level(), color = issue.tint()) }) {
                nav.finding = group.key()
                nav.push(WorkspacePage.CHECKS)
            }
            DividerLine()
        }
        item {
            when {
                enabled.isEmpty() && groups.isEmpty() -> Empty(Glyph.ShieldCheck, "检查插件未开启", "启用后可在这里查看发现和对应的原始记录。") {
                    Act(if (plugins.isEmpty()) "选择检查插件" else "前往启用插件", icon = Glyph.Puzzle, click = ::configure)
                }
                stats.checked > 0 && groups.isEmpty() && stats.incomplete == 0 && stats.pending == 0 -> Notice("已检查 ${stats.checked} 条，目前未发现提示项。", Tone.GREEN, Glyph.ShieldCheck)
                stats.checked == 0 && stats.pending == 0 && stats.incomplete == 0 && groups.isEmpty() -> Note(
                    if (live) "等待可检查的 HTTP 请求。" else "这份会话尚未检查。原始内容只在本机用于检查。"
                )
            }
            if (!live && enabled.isNotEmpty() && rows.isNotEmpty() && stats.pending == 0) {
                Gap(10)
                Act("检查已加载的记录", Modifier.fillMaxWidth().gutter(), Style.Alt, icon = Glyph.Scan) { confirm = true }
            }
            InfoRow("检查详情", "已检查 ${stats.checked} 条 · ${stats.flagged} 条有发现", icon = Glyph.ShieldCheck) { nav.push(WorkspacePage.CHECKS) }
            Section("抓包状态")
            GroupCard {
                Setting("抓包诊断", Glyph.Stethoscope, "握手、透传与截断") { nav.push(WorkspacePage.DIAGNOSIS) }
            }
        }
    }
    if (confirm) Confirm("检查已加载的记录？",
        "已启用的检查插件将读取此会话已保留且匹配范围的原始请求和响应，替换这些记录的检查结果。不会发送请求。",
        "开始检查", { confirm = false }) { app.work { app.recheck(session) } }
}

@Composable
internal fun PassivePage(app: CapApp, close: () -> Unit, initial: String = "") {
    val rows = app.viewedRows
    val session = app.viewedSession
    val plugins = app.plugins.items.filter { "passive" in it.pkg.kinds }
    val enabled = plugins.filter { it.enabled }
    val active = app.debug && session == app.session
    val stats = remember(rows) { CheckSummary(rows, app.analysis(rows).checks()) }
    val disk = app.storedStatus(session)
    var archived by rememberSaveable(session) { mutableStateOf(false) }
    if (archived && disk != null) {
        RecordingRows(app, session, "issues") { archived = false }
        return
    }
    val groups = stats.groups
    var configure by rememberSaveable { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf(initial) }
    var severity by rememberSaveable { mutableStateOf("") }
    if (configure) {
        ExtensionCenter(app, startLibrary = plugins.isEmpty()) { configure = false }
        return
    }
    val focus = groups.find { it.key() == selected }
    if (focus != null) {
        val refs = focus.records.map { PreviewRef(it.str("ID"), initialTab = focus.issue.evidenceTab()) }
        Page("检查结果", { if (initial.isNotBlank()) close() else selected = "" }, footer = {
            val response = focus.issue.evidenceTab() == 2
            Footer(if (response) "查看原始响应" else "查看原始请求") { app.previewInOrder(refs.first(), refs) }
        }) {
            LazyColumn {
                item {
                    FindingDescription(focus.issue)
                    Section(focus.host, "${focus.records.size} 条请求")
                    Note("点记录查看对应原始报文。只显示路径，不显示查询参数。")
                }
                itemsIndexed(focus.records, key = { _, x -> x.str("ID") }) { n, row ->
                    Column(Modifier.fillMaxWidth().clickable { app.previewInOrder(refs[n], refs) }.gutter().padding(vertical = 12.dp)) {
                        Label(row.str("Method") + "  " + row.str("Path").substringBefore('?'), mono = true, lines = 2)
                        Gap(5)
                        Label(stamp(row.optLong("At"), "HH:mm:ss.SSS") + " · " + row.str("App") + " · " + app.number(row), color = Muted, size = 13)
                    }
                    DividerLine()
                }
            }
        }
        return
    }
    Page("被动检查", close, action = {
        Link("管理插件", icon = Glyph.Package) { configure = true }
    }) {
        val shown = groups.filter { severity.isEmpty() || it.issue.str("severity") == severity }
        LazyColumn {
            if (session.isNotEmpty()) item {
                Metrics("已检查" to stats.checked.toString(), "有发现的请求" to stats.flagged.toString(), "含高风险" to stats.high.toString())
                if (stats.unscanned > 0) Note("${stats.unscanned} 条未检查。")
                if (stats.failed > 0) Note("${stats.failed} 条检查失败。", true)
                if (stats.incomplete > 0) Note("${stats.incomplete} 条未完整检查，其中队列满跳过 ${stats.skipped} 条。请核对插件运行记录。", true)
                if (stats.limited > 0) Note("${stats.limited} 条内容不完整，插件只能检查可读部分。")
                if (stats.pending > 0) Note("还有 ${stats.pending} 条正在检查…")
                if (disk != null && (disk.flagged > 0 || disk.unchecked > 0)) {
                    val label = "${disk.flagged} 条有发现 · 高风险 ${disk.high} 条"
                    if (active || disk.closing) {
                        InfoRow("已保存到本机", label, color = if (disk.high > 0) Danger else Body)
                        Note("这里包括已移出实时列表的记录。停止后可在「全部记录」查看。")
                    } else InfoRow("查看全部发现", label, color = Active) { archived = true }
                    if (disk.unchecked > 0) Note("本机记录中有 ${disk.unchecked} 条未完成检查。", true)
                }
            }
            if (enabled.isEmpty()) item {
                Section("自动检查抓到的请求")
                Note("启用插件后，离开抓包页也会继续检查新请求。插件按授权读取原始 HTTP 记录，无需逐条打开。")
                Act(if (plugins.isEmpty()) "选择检查插件" else "前往启用插件", Modifier.fillMaxWidth().gutter(), icon = Glyph.ShieldCheck) {
                    configure = true
                }
                Gap(12)
            } else item {
                Section("自动检查", "${enabled.size} 个插件")
                enabled.forEach { InfoRow(it.pkg.name, it.scope.scopeTitle(), icon = Glyph.ShieldCheck) { configure = true } }
                if (session.isNotEmpty() && !active && rows.isNotEmpty() && stats.pending == 0)
                    InfoRow("检查已加载的记录", "在本机重新检查", color = Active, icon = Glyph.RotateCcw) { confirm = true }
            }
            item {
                Note("按插件规则与主机汇总当前加载的记录。发现需要核实，未命中也不能排除风险。")
                if (groups.isNotEmpty()) HLine(Modifier.horizontalScroll(rememberScrollState()).gutter().padding(vertical = 10.dp), 8) {
                    for ((key, title) in mapOf("" to "全部") + levels) {
                        val count = groups.count { key.isEmpty() || it.issue.str("severity") == key }
                        Pill("$title $count", color = if (severity == key) Active else Muted) { severity = key }
                    }
                }
                if (shown.isEmpty() && session.isNotEmpty()) Note("当前没有匹配的发现。")
            }
            items(shown, key = { it.key() }) { group ->
                val issue = group.issue
                HLine(Modifier.fillMaxWidth().clickable { selected = group.key() }.gutter().padding(vertical = 14.dp)) {
                    Pill(issue.level(), color = issue.tint())
                    Column(Modifier.weight(1f)) {
                        Label(issue.str("title"), size = 15, bold = true)
                        Gap(4)
                        Label(group.host + " · " + confidence[issue.str("confidence")], color = Muted, size = 13, lines = 2)
                    }
                    Label("${group.records.size} 条", color = Muted, size = 13)
                    IconLine(Glyph.ChevronRight, Faint, 16)
                }
                DividerLine()
            }
        }
    }
    if (confirm) Confirm("重新检查？", "已启用的检查插件将读取本会话已加载且符合范围的原始 HTTP 记录，替换这些记录的检查结果。不会发送请求。", "检查", { confirm = false }) {
        app.work { app.recheck(session) }
    }
}
