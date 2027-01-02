package dev.axiomcap

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.json.JSONArray

// Immutable display metadata only. A historical version must never be submitted
// as configuration, or contain executable source, message content or plugin settings.
internal fun CapApp.ruleSnapshot(): Json {
    val apps = captureSetup.apps
    val control = captureSetup.capabilities.controlsTraffic
    val enabled = buildList {
        if (control) {
            for (r in rules) {
                if (!r.optBoolean("Enabled") || !apps.appliesTo(r.str("App"))) continue
                val scope = if (r.str("Header").isEmpty()) r.conditions()
                    else r.copy().put("Header", uiText(R.string.includes_header_conditions)).conditions()
                add(json("id" to r.str("ID"), "name" to r.str("Name"), "scope" to scope,
                    "type" to if (r.str("Action") == "request") uiText(R.string.request_breakpoint) else uiText(R.string.response_breakpoint)))
            }
            for (s in enabledScripts.filter { apps.appliesTo(it.appId) }) {
                add(json("id" to s.id, "name" to s.name, "type" to s.kindTitle, "scope" to s.phase + " · " + s.scope))
            }
        }
        for (p in plugins.enabled) {
            if (!p.pkg.usesRecords && !p.pkg.shapesNetwork || !apps.appliesTo(p.effectiveScope.str("app"))) continue
            if (!control && (p.pkg.rewrites || p.pkg.shapesNetwork)) continue
            add(json("id" to p.pkg.id, "name" to p.pkg.name, "type" to uiText(R.string.rulesnapshots_plugin, p.pkg.version),
                "scope" to p.effectiveScope.scopeTitle()))
        }
    }
    return json("time" to System.currentTimeMillis(), "rules" to workspace.revision("rules"),
        "extensions" to workspace.revision("extensions"), "items" to JSONArray(enabled))
}

@Composable
internal fun RuleSnapshotSheet(app: CapApp, close: () -> Unit) {
    val view = app.book.current
    Sheet(uiText(R.string.session_rule_log), close) {
        Note(uiText(R.string.for_reference_only_open_each_record))
        if (view.snapshots.isEmpty()) Note(uiText(R.string.no_rule_versions_saved_for_this))
        for ((index, snapshot) in view.snapshots.withIndex()) {
            val title = if (index == 0) uiText(R.string.start_capture) else uiText(R.string.configuration_changes)
            Section("$title · ${stamp(snapshot.getLong("time"), "HH:mm:ss")}")
            val items = snapshot.getJSONArray("items").objects()
            if (items.isEmpty()) Note(uiText(R.string.no_enabled_rules_apply))
            else GroupCard {
                items.forEachIndexed { i, item ->
                    if (i > 0) DividerLine()
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Label(item.str("type") + " · " + item.str("name"), bold = true)
                        Label(item.str("scope"), size = 13, color = Muted)
                    }
                }
            }
            Note(uiText(R.string.rule_version_rewrite_version, snapshot.str("rules").take(8), snapshot.str("extensions").take(8)))
        }
    }
}
