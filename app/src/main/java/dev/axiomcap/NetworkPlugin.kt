package dev.axiomcap

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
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
                    "Config" to json("Backend" to setup.backend, "Target" to setup.target))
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
            Column { PluginGrants(plugin.pkg, grant.getJSONObject("Scope").scopeTitle()) }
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
