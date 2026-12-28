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
        if (drop > 0) add("中断 $drop%" + if (stall > 0) "（等待 $stall ms）" else "")
    }.joinToString(" · ")

internal fun Json.networkSummary() = limits(
    getInt("delayMs"), getInt("upKiB"), getInt("downKiB"), getInt("jitterMs"), getInt("dropPercent"), getInt("stallMs"),
)

// Archived exchanges retain the actual per-request result independently of the plugin.
internal fun Json.simulationLabel(): String {
    val s = optJSONObject("Simulation") ?: return ""
    if (s.optBoolean("Disconnect")) return "上游前中断 · 等待 ${s.optInt("DelayMs")} ms"
    return limits(s.optInt("DelayMs"), s.optInt("UpKiB"), s.optInt("DownKiB")).ifEmpty { "本次未中断" }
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
    Page("插件设置", close, action = {
        Link("插件详情", click = details)
    }, footer = {
        FooterRow {
            Act(if (active) "关闭模拟" else "开启模拟", Modifier.weight(1f),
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
            Setting(plugin.pkg.name, Glyph.Gauge, subtitle = plugin.network?.networkSummary() ?: "延迟、抖动与限速",
                tone = Tone.ORANGE, trailing = { Tag(if (active) "已开启" else "未开启", if (active) Tone.GREEN else Tone.NEUTRAL) })
            DividerLine(false)
            Section("模拟场景")
            mode.getJSONArray("options").pluginStrings().forEach { option ->
                val selected = option == current
                HLine(Modifier.fillMaxWidth().selectable(selected, enabled = !active && !manager.busy, role = Role.RadioButton) {
                    values = values.copy().put("mode", option)
                }.gutter().padding(vertical = 10.dp)) {
                    Column(Modifier.weight(1f)) {
                        Label(option, size = 15, bold = selected)
                        Gap(3)
                        Label(when (option) {
                            "弱网" -> "延迟 400 ± 100 ms，上传 32、下载 128 KiB/s"
                            "高延迟" -> "每个请求额外等待 1500 ± 300 ms"
                            "上传受限" -> "上传限速 16 KiB/s"
                            "间歇中断" -> "30% 的请求在连接上游前中断"
                            "等待后断开" -> "等待 15 秒后中断每个请求"
                            else -> "自行设置延迟、速率和中断概率"
                        }, size = 13, color = Muted)
                    }
                    if (selected) IconLine(Glyph.CircleCheck, Active, 21)
                    else Box(Modifier.size(19.dp).border(1.dp, Muted, CircleShape))
                }
                DividerLine()
            }
            if (current == "自定义" && !active)
                PluginFields(plugin.pkg.settings.filterNot { it === mode }, values) { values = it }
            Section("生效范围")
            InfoRow("目标应用", if (target.isEmpty()) setup.displayName() else appName(target))
            if (listOf("host", "method", "path").any { plugin.scope.str(it).isNotEmpty() })
                Note(plugin.scope.scopeTitle(setup.apps.summary))
            InfoRow("有效期", if (app.debug) "本次抓包结束前" else "下一次抓包结束前")
            when {
                !controllable -> Notice("eBPF 旁路只读。请先选择本地 VPN 或 Root 透明代理。", Tone.GOLD)
                outside -> Notice("插件范围与目标应用不符，请修改设置与范围。", Tone.GOLD, click = details)
                needsTarget -> Notice("请先选择单个应用，或在插件详情的「设置与范围」指定应用或精确主机。", Tone.GOLD, click = details)
                active -> Notice("模拟已生效。要调整场景，请先关闭模拟。")
                else -> Notice("只模拟可解析的 HTTP 请求。停止抓包或切换目标后自动关闭。")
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
            check(!app.busy) { "正在切换抓包方式" }
            preview = withContext(Dispatchers.IO) {
                plugin.pkg.call("previewNetwork", "Session" to session,
                    "Config" to setup.apps.config().put("Backend", setup.backend))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            app.message = e.message ?: "无法生成模拟参数"
            close()
        }
    }
    val grant = preview ?: return
    val whenActive = if (app.debug) "本次抓包后续请求" else "下一次抓包"
    Confirm("启用网络模拟？", "仅对${whenActive}生效。按请求分别限速，中断时客户端可能重试。模拟记录不计入耗时排行和分位数。",
        "确认启用", close, preview = {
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
    val prefix = if (app.debug) "弱网模拟" else "下次抓包模拟"
    HLine(Modifier.fillMaxWidth().background(Amber).gutter()) {
        Label("$prefix · $summary", Modifier.weight(1f).clickable(onClick = open), size = 13, color = Gold, lines = 2)
        Link("关闭模拟", Gold) { app.plugins.clearNetwork() }
    }
}
