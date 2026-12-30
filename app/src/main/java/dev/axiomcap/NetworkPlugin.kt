package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import kotlinx.coroutines.*

private fun limits(delay: Int, up: Int, down: Int, jitter: Int = 0, drop: Int = 0, stall: Int = 0) =
    buildList {
        if (delay + jitter > 0) add("$delay" + if (jitter > 0) " ± $jitter ms" else " ms")
        if (up > 0) add("↑ $up KiB/s")
        if (down > 0) add("↓ $down KiB/s")
        if (drop > 0) add(uiText(R.string.drop, drop) + if (stall > 0) uiText(R.string.wait_ms, stall) else "")
    }.joinToString(" · ")

internal fun Json.networkSummary() = limits(
    getInt("delayMs"), getInt("upKiB"), getInt("downKiB"), getInt("jitterMs"), getInt("dropPercent"), getInt("stallMs"),
)

// Archived exchanges retain the actual per-request result independently of the plugin.
internal fun Json.simulationLabel(): String {
    val s = optJSONObject("Simulation") ?: return ""
    if (s.optBoolean("Disconnect")) return uiText(R.string.dropped_before_upstream_waited_ms, s.optInt("DelayMs"))
    return limits(s.optInt("DelayMs"), s.optInt("UpKiB"), s.optInt("DownKiB")).ifEmpty { uiText(R.string.no_interruption) }
}

// Only used for the matching built-in package. The engine recalculates the
// effective profile and target for the permission prompt before enabling.
@Composable
internal fun NetworkSettings(app: CapApp, plugin: AppPlugin, details: () -> Unit, close: () -> Unit) {
    val manager = app.plugins
    val setup = manager.captureSetup
    var values by remember(plugin) { mutableStateOf(plugin.values) }
    var confirm by remember { mutableStateOf(false) }
    val mode = plugin.pkg.settings.first { it.str("id") == "mode" }
    val current = values.str("mode").ifBlank { mode.str("default") }
    val target = plugin.scope.str("app").ifBlank { setup.target }
    val needsTarget = target.isEmpty() && plugin.scope.str("host").isEmpty()
    val outside = !setup.apps.appliesTo(target)
    val controllable = app.methodSetup.capabilities.controlsTraffic
    val active = plugin.enabled
    Page(uiText(R.string.plugin_settings), close, action = {
        Link(uiText(R.string.plugin_details), click = details)
    }, footer = {
        FooterRow {
            Act(if (active) uiText(R.string.stop_simulation) else uiText(R.string.start_simulation), Modifier.weight(1f),
                enabled = !manager.busy && !app.busy && (active || controllable && !needsTarget && !outside),
                icon = Glyph.Power, height = 52) {
                when {
                    active -> manager.change(plugin.pkg, "disable")
                    values == plugin.values -> confirm = true
                    else -> manager.change(plugin.pkg, "settings", scope = plugin.scope, values = values) { confirm = true }
                }
            }
        }
    }) {
        Scroll {
            Setting(plugin.pkg.displayName, Glyph.Gauge, subtitle = plugin.network?.networkSummary() ?: uiText(R.string.delay_jitter_and_rate_limits),
                tone = Tone.ORANGE, trailing = { Tag(if (active) uiText(R.string.enabled) else uiText(R.string.disabled), if (active) Tone.GREEN else Tone.NEUTRAL) })
            DividerLine(false)
            Section(uiText(R.string.scenarios))
            mode.getJSONArray("options").pluginStrings().forEach { option ->
                val selected = option == current
                HLine(Modifier.fillMaxWidth().selectable(selected, enabled = !active && !manager.busy, role = Role.RadioButton) {
                    values = values.copy().put("mode", option)
                }.gutter().padding(vertical = 10.dp)) {
                    Column(Modifier.weight(1f)) {
                        Label(plugin.pkg.displayText(option), size = 15, bold = selected)
                        Gap(3)
                        Label(when (option) {
                            "弱网" -> uiText(R.string.delay_ms_upload_and_download_kib)
                            "高延迟" -> uiText(R.string.extra_ms_per_request)
                            "上传受限" -> uiText(R.string.upload_limited_to_kib_s)
                            "间歇中断" -> uiText(R.string.of_requests_interrupted_before_connecting_upstream)
                            "等待后断开" -> uiText(R.string.interrupt_each_request_after_seconds)
                            else -> uiText(R.string.set_delay_speed_and_drop_probability)
                        }, size = 13, color = Muted)
                    }
                    if (selected) IconLine(Glyph.CircleCheck, Active, 21)
                    else Box(Modifier.size(19.dp).border(1.dp, Muted, CircleShape))
                }
                DividerLine()
            }
            if (current == "自定义" && !active)
                PluginFields(plugin.pkg, plugin.pkg.settings.filterNot { it === mode }, values) { values = it }
            Section(uiText(R.string.applies_to))
            InfoRow(uiText(R.string.target_apps), if (target.isEmpty()) setup.displayName() else appName(target))
            if (listOf("host", "method", "path").any { plugin.scope.str(it).isNotEmpty() })
                Note(plugin.scope.scopeTitle(setup.apps.summary))
            InfoRow(uiText(R.string.networkplugin_duration), if (app.debug) uiText(R.string.until_this_capture_ends) else uiText(R.string.until_the_next_capture_ends))
            when {
                !controllable -> Notice(uiText(R.string.passive_ebpf_is_read_only_choose), Tone.GOLD)
                outside -> Notice(uiText(R.string.scope_doesnt_match_the_target_app), Tone.GOLD, click = details)
                needsTarget -> Notice(uiText(R.string.select_one_app_or_specify_an), Tone.GOLD, click = details)
                active -> Notice(uiText(R.string.simulation_active_turn_it_off_before))
                else -> Notice(uiText(R.string.applies_to_readable_http_requests_only))
            }
        }
    }
    if (confirm) NetworkConfirmation(app, plugin) { confirm = false }
}

@Composable
internal fun NetworkConfirmation(app: CapApp, plugin: AppPlugin, close: () -> Unit) {
    val session = if (app.debug) app.session else ""
    val setup = app.plugins.captureSetup
    var preview by remember(plugin, session, setup) { mutableStateOf<Json?>(null) }
    LaunchedEffect(plugin, session, setup) {
        try {
            check(!app.busy) { uiText(R.string.switching_capture_methods) }
            preview = withContext(Dispatchers.IO) {
                plugin.pkg.call("previewNetwork", "Session" to session,
                    "Config" to setup.apps.config().put("Backend", setup.backend))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            app.message = e.message ?: uiText(R.string.cant_generate_simulation_parameters)
            close()
        }
    }
    val grant = preview ?: return
    val whenActive = if (app.debug) uiText(R.string.new_requests_in_this_capture) else uiText(R.string.the_next_capture)
    Confirm(uiText(R.string.enable_network_simulation), uiText(R.string.applies_only_to_rate_limits_apply, whenActive),
        uiText(R.string.confirm_activation), close, preview = {
            PluginIdentity(plugin.pkg, Modifier.fillMaxWidth())
            Label(grant.getJSONObject("Profile").networkSummary(), bold = true, color = Gold)
            Column { PluginGrants(plugin.pkg, grant.getJSONObject("Scope").scopeTitle(setup.apps.summary)) }
        }) {
        app.plugins.change(plugin.pkg, "enable", token = grant.getString("Token"))
    }
}

@Composable
internal fun NetworkBanner(app: CapApp, open: () -> Unit) {
    val plugin = app.plugins.network ?: return
    val summary = plugin.network?.networkSummary() ?: return
    val prefix = if (app.debug) uiText(R.string.network_simulation) else uiText(R.string.next_capture_simulation)
    HLine(Modifier.fillMaxWidth().background(Amber).gutter()) {
        Label("$prefix · $summary", Modifier.weight(1f).clickable(onClick = open), size = 13, color = Gold, lines = 2)
        Link(uiText(R.string.stop_simulation), Gold) { app.plugins.clearNetwork() }
    }
}
