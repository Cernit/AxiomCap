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
            for (r in allRules) {
                if (!r.isBreakpoint() && !r.has("CaptureSession")) continue
                if (!r.optBoolean("Enabled") || !apps.appliesTo(r.str("App"))) continue
                val scope = if (r.str("Header").isEmpty()) r.conditions()
                    else r.copy().put("Header", "含头部条件").conditions()
                add(json("id" to r.str("ID"), "name" to r.str("Name"), "scope" to scope,
                    "type" to when (r.str("Action")) {
                        "request" -> "请求断点"
                        "response" -> "响应断点"
                        "allow" -> "本次放行"
                        else -> "本次拦截"
                    }))
            }
            for (s in enabledScripts.filter { apps.appliesTo(it.appId) }) {
                add(json("id" to s.id, "name" to s.name, "type" to s.kindTitle, "scope" to s.phase + " · " + s.scope))
            }
        }
        for (p in plugins.enabled) {
            if (!p.pkg.usesRecords && !p.pkg.shapesNetwork || !apps.appliesTo(p.effectiveScope.str("app"))) continue
            if (!control && (p.pkg.rewrites || p.pkg.shapesNetwork)) continue
            add(json("id" to p.pkg.id, "name" to p.pkg.name, "type" to "插件 · ${p.pkg.version}",
                "scope" to p.effectiveScope.scopeTitle()))
        }
    }
    return json("time" to System.currentTimeMillis(), "rules" to workspace.revision("rules"),
        "extensions" to workspace.revision("extensions"), "items" to JSONArray(enabled))
}

@Composable
internal fun RuleSnapshotSheet(app: CapApp, close: () -> Unit) {
    val view = app.book.current
    Sheet("本轮规则记录", close) {
        Note("下列配置仅供回看。实际命中以每条记录的详情为准。")
        if (view.snapshots.isEmpty()) Note("本轮没有保存规则版本。")
        for ((index, snapshot) in view.snapshots.withIndex()) {
            val title = if (index == 0) "开始抓包" else "配置变更"
            Section("$title · ${stamp(snapshot.getLong("time"), "HH:mm:ss")}")
            val items = snapshot.getJSONArray("items").objects()
            if (items.isEmpty()) Note("没有适用的已启用规则。")
            else GroupCard {
                items.forEachIndexed { i, item ->
                    if (i > 0) DividerLine()
                    Column(Modifier.fillMaxWidth().padding(14.dp)) {
                        Label(item.str("type") + " · " + item.str("name"), bold = true)
                        Label(item.str("scope"), size = 13, color = Muted)
                    }
                }
            }
            Note("规则版本 ${snapshot.str("rules").take(8)} · 改写版本 ${snapshot.str("extensions").take(8)}")
        }
    }
}
