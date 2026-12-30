package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

private val levels get() = linkedMapOf("high" to uiText(R.string.high), "medium" to uiText(R.string.medium), "low" to uiText(R.string.low), "info" to uiText(R.string.hint))
private val confidence get() = mapOf("certain" to uiText(R.string.ok), "firm" to uiText(R.string.likely), "tentative" to uiText(R.string.tentative))
private val locations get() = mapOf(
    "request.url" to uiText(R.string.request_url), "request.headers" to uiText(R.string.request_headers), "request.body" to uiText(R.string.request_body),
    "response.headers" to uiText(R.string.response_headers), "response.body" to uiText(R.string.response_body),
)

private fun Json.findings() = optJSONArray("Findings")?.objects().orEmpty()
private fun Json.evidenceTab() = if (str("location").startsWith("response.")) 2 else 1
private fun Json.level() = levels[str("severity")] ?: uiText(R.string.hint)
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
        Label(uiText(R.string.passive_checks), size = 13, color = Body, bold = true)
        Label(buildList {
            if (stats.flagged > 0) add(uiText(R.string.with_findings, stats.flagged))
            else add(uiText(R.string.checked, stats.checked))
            if (stats.high > 0) add(uiText(R.string.passive_high, stats.high))
            if (stats.pending > 0) add(uiText(R.string.passive_pending, stats.pending))
            if (stats.incomplete > 0) add(uiText(R.string.passive_incomplete, stats.incomplete))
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
        Label(uiText(R.string.confidence, locations[issue.str("location")], confidence[issue.str("confidence")]), color = Muted, size = 13)
        Gap(10)
        Label(issue.str("evidence"), color = Body)
        Gap(8)
        Label(uiText(R.string.recommendation), bold = true, size = 13)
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
        if (x.str("Scan") in CheckSummary.incompleteStates) Note(if (archived) uiText(R.string.plugin_checks_were_incomplete_when_archived) else uiText(R.string.plugin_checks_incomplete_check_again_after), true)
        return
    }
    var visible by remember { mutableStateOf(false) }
    val first = issues.first()
    InfoRow(uiText(R.string.passive_passive_checks, issues.size), first.str("title"), color = first.tint(), icon = Glyph.TriangleAlert) {
        visible = true
    }
    if (visible) Sheet(uiText(R.string.passive_findings), { visible = false }) {
        Note(uiText(R.string.checks_use_original_requests_and_upstream))
        if (x.optBoolean("Partial")) Note(uiText(R.string.record_incomplete_some_content_could_not), true)
        issues.forEach { issue ->
            FindingDescription(issue)
            InfoRow(uiText(R.string.view_evidence), locations[issue.str("location")].orEmpty(), color = Active, icon = Glyph.Search) {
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
internal fun PassivePage(app: CapApp, close: () -> Unit) {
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
    var selected by rememberSaveable { mutableStateOf("") }
    var severity by rememberSaveable { mutableStateOf("") }
    if (configure) {
        ExtensionCenter(app) { configure = false }
        return
    }
    val focus = groups.find { it.key() == selected }
    if (focus != null) {
        val refs = focus.records.map { PreviewRef(it.str("ID"), initialTab = focus.issue.evidenceTab()) }
        Page(uiText(R.string.check_results), { selected = "" }, footer = {
            val response = focus.issue.evidenceTab() == 2
            Footer(if (response) uiText(R.string.view_original_response) else uiText(R.string.view_original_request)) { app.previewInOrder(refs.first(), refs) }
        }) {
            LazyColumn {
                item {
                    FindingDescription(focus.issue)
                    Section(focus.host, uiText(R.string.requests, focus.records.size))
                    Note(uiText(R.string.tap_a_record_for_the_original))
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
    Page(uiText(R.string.passive_checks), close, action = {
        Link(uiText(R.string.passive_manage_plugins), icon = Glyph.Package) { configure = true }
    }) {
        val shown = groups.filter { severity.isEmpty() || it.issue.str("severity") == severity }
        LazyColumn {
            if (session.isNotEmpty()) item {
                Metrics(uiText(R.string.passive_checked) to stats.checked.toString(), uiText(R.string.requests_with_findings) to stats.flagged.toString(), uiText(R.string.high_risk) to stats.high.toString())
                if (stats.unscanned > 0) Note(uiText(R.string.unchecked, stats.unscanned))
                if (stats.failed > 0) Note(uiText(R.string.failed_checks, stats.failed), true)
                if (stats.incomplete > 0) Note(uiText(R.string.incomplete_checks_including_skipped_due_to, stats.incomplete, stats.skipped), true)
                if (stats.limited > 0) Note(uiText(R.string.incomplete_content_plugins_can_check_only, stats.limited))
                if (stats.pending > 0) Note(uiText(R.string.still_checking, stats.pending))
                if (disk != null && (disk.flagged > 0 || disk.unchecked > 0)) {
                    val label = uiText(R.string.with_findings_high_risk, disk.flagged, disk.high)
                    if (active || disk.closing) {
                        InfoRow(uiText(R.string.saved_locally), label, color = if (disk.high > 0) Danger else Body)
                        Note(uiText(R.string.in_the_record_list_choose_filter))
                    } else InfoRow(uiText(R.string.view_all_findings), label, color = Active) { archived = true }
                    if (disk.unchecked > 0) Note(uiText(R.string.incomplete_local_checks, disk.unchecked), true)
                }
            }
            if (plugins.isNotEmpty() && enabled.isEmpty()) item {
                Section(uiText(R.string.automatically_check_requests))
                Note(uiText(R.string.enabled_plugins_continue_checking_new_requests))
                Act(uiText(R.string.enable_plugins), Modifier.fillMaxWidth().gutter(), icon = Glyph.ShieldCheck) {
                    configure = true
                }
                Gap(12)
            } else if (enabled.isNotEmpty()) item {
                Section(uiText(R.string.automatic_checks), uiText(R.string.plugins, enabled.size))
                enabled.forEach { InfoRow(it.pkg.displayName, it.scope.scopeTitle(), icon = Glyph.ShieldCheck) { configure = true } }
                if (session.isNotEmpty() && !active && rows.isNotEmpty() && stats.pending == 0)
                    InfoRow(uiText(R.string.check_loaded_records), uiText(R.string.recheck_locally), color = Active, icon = Glyph.RotateCcw) { confirm = true }
            }
            item {
                Note(uiText(R.string.loaded_records_grouped_by_rule_and))
                if (groups.isNotEmpty()) HLine(Modifier.horizontalScroll(rememberScrollState()).gutter().padding(vertical = 10.dp), 8) {
                    for ((key, title) in mapOf("" to uiText(R.string.all)) + levels) {
                        val count = groups.count { key.isEmpty() || it.issue.str("severity") == key }
                        Pill("$title $count", color = if (severity == key) Active else Muted) { severity = key }
                    }
                }
                if (shown.isEmpty() && session.isNotEmpty()) Note(uiText(R.string.no_matching_findings))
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
                    Label(uiText(R.string.count_records, group.records.size), color = Muted, size = 13)
                    IconLine(Glyph.ChevronRight, Faint, 16)
                }
                DividerLine()
            }
        }
    }
    if (confirm) Confirm(uiText(R.string.recheck), uiText(R.string.enabled_plugins_will_read_matching_original), uiText(R.string.check), { confirm = false }) {
        app.work { app.recheck(session) }
    }
}
