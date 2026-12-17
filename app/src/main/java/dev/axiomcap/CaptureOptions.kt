package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

internal data class NetworkProfile(
    val appId: String = "",
    val host: String = "",
    val method: String = "",
    val path: String = "",
    val delay: Int = 0,
    val jitter: Int = 0,
    val up: Int = 0,
    val down: Int = 0,
    val drop: Int = 0,
    val stall: Int = 0,
) {
    fun toJson() = json(
        "App" to appId, "Host" to host.trim().lowercase(), "Path" to path.trim(), "Method" to method.trim().uppercase(),
        "DelayMs" to delay, "JitterMs" to jitter, "UpKiB" to up, "DownKiB" to down,
        "DropPercent" to drop, "StallMs" to if (drop > 0) stall else 0,
    )
    val summary get() = buildList {
        if (delay + jitter > 0) add("$delay" + if (jitter > 0) " ± $jitter ms" else " ms")
        if (up > 0) add("↑ $up KiB/s")
        if (down > 0) add("↓ $down KiB/s")
        if (drop > 0) add("中断 $drop%" + if (stall > 0) "（等待 $stall ms）" else "")
    }.joinToString(" · ")
    val scope get() = listOf(appId.ifBlank { "全部目标应用" }, method.ifBlank { "所有方法" }, host.ifBlank { "所有主机" } + path)
        .joinToString(" · ")
}

internal fun Json.simulationLabel(): String {
    val s = optJSONObject("Simulation") ?: return ""
    return NetworkProfile(delay = s.optInt("DelayMs"), up = s.optInt("UpKiB"), down = s.optInt("DownKiB"))
        .summary.let {
            if (s.optBoolean("Disconnect")) "上游前中断 · 等待 ${s.optInt("DelayMs")} ms" else it.ifEmpty { "本次未中断" }
        }
}

private val profiles = linkedMapOf(
    "弱网" to NetworkProfile(delay = 400, jitter = 100, up = 32, down = 128),
    "高延迟" to NetworkProfile(delay = 1500, jitter = 300),
    "上传受限" to NetworkProfile(up = 16),
    "间歇中断" to NetworkProfile(drop = 30),
    "等待后断开" to NetworkProfile(drop = 100, stall = 15000),
)

internal val CapApp.optionsLabel: String get() = buildList {
    if (recordingOptions != null) add("持续抓包")
    if (networkProfile != null) add("弱网模拟")
    if (floatingControls) add("悬浮控制")
}.joinToString(" · ").ifEmpty { "持续抓包、弱网模拟" }

@Composable
internal fun CaptureOptions(app: CapApp, close: () -> Unit) {
    var page by rememberSaveable { mutableStateOf("") }
    when (page) {
        "network" -> NetworkSettings(app, close)
        "recording" -> RecordingSettings(app, close)
        else -> Sheet("抓包选项", close) {
            RecordingOption(app) { page = "recording" }
            if (app.currentSetup.capabilities.controlsTraffic) {
                InfoRow("弱网模拟", app.networkProfile?.summary ?: "关闭", color = if (app.networkProfile == null) Muted else Gold,
                    icon = Glyph.Activity) { page = "network" }
                if (app.networkProfile != null) InfoRow("关闭模拟", "后续请求生效", color = Active) {
                    app.updateNetworkProfile(null)
                    close()
                }
            } else Note("旁路为只读抓包，无法模拟弱网。")
            ShortcutOptions(app)
        }
    }
}

@Composable
internal fun NetworkBanner(app: CapApp, open: () -> Unit) {
    val profile = app.networkProfile ?: return
    HLine(Modifier.fillMaxWidth().background(Amber).gutter()) {
        Label("弱网 · " + profile.summary, Modifier.weight(1f).clickable(onClick = open), size = 13, color = Gold, lines = 2)
        Link("关闭模拟", Gold) { if (!app.busy) app.updateNetworkProfile(null) }
    }
}

@Composable
private fun NumberSetting(label: String, value: Int, max: Int, update: (Int) -> Unit) {
    HLine(Modifier.fillMaxWidth().gutter().padding(vertical = 5.dp)) {
        Label(label, Modifier.weight(1f), size = 14)
        Entry(if (value == 0) "" else value.toString(), Modifier.width(115.dp), "0", description = label) {
            if (it.isEmpty()) update(0)
            else it.toIntOrNull()?.takeIf { n -> n in 0..max }?.let(update)
        }
    }
}

@Composable
private fun NetworkSettings(app: CapApp, close: () -> Unit) {
    val target = if (app.debug) app.captureSetup.target else app.setup.target
    var p by remember { mutableStateOf(app.networkProfile ?: profiles.getValue("弱网").copy(appId = target)) }
    var confirm by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(p) { error = "" }
    Sheet("弱网模拟", close, footer = {
        if (error.isNotEmpty()) Note(error, true)
        Footer(if (app.debug) "本次应用" else "下次抓包应用", "取消", close, !app.busy) {
            runCatching { Bridge.invoke("validateNetwork", "Config" to json("Network" to p.toJson())) }
                .onSuccess { confirm = true }
                .onFailure { error = it.message.orEmpty() }
        }
    }) {
        Section("预设")
        HLine(Modifier.horizontalScroll(rememberScrollState()).gutter(), 8) {
            profiles.forEach { (label, profile) ->
                Pill(label, color = if (profile.summary == p.summary) Active else Muted) {
                    p = profile.copy(appId = target, host = p.host, path = p.path, method = p.method)
                    error = ""
                }
            }
        }
        Section("目标范围", target.ifBlank { "必须指定主机" })
        Entry(p.host, Modifier.gutter().fillMaxWidth(), "精确主机名或 IP") { if (it.length <= 255) p = p.copy(host = it) }
        Gap(8)
        HLine(Modifier.gutter()) {
            Entry(p.method, Modifier.weight(1f), "方法") { if (it.length <= 32) p = p.copy(method = it.uppercase()) }
            Entry(p.path, Modifier.weight(2.1f), "精确路径，如 /items") { if (it.length <= 2048) p = p.copy(path = it) }
        }
        Note("仅限已解析的 HTTP。留空不限，路径忽略查询参数。切换目标或停止抓包后关闭。")
        Section("延迟与带宽", "0 表示不限")
        NumberSetting("请求延迟（ms）", p.delay, 30000) { p = p.copy(delay = it) }
        NumberSetting("随机抖动 ±（ms）", p.jitter, 10000) { p = p.copy(jitter = it) }
        NumberSetting("上传（KiB/s）", p.up, 65536) { p = p.copy(up = it) }
        NumberSetting("下载（KiB/s）", p.down, 65536) { p = p.copy(down = it) }
        Section("发送前中断", "0 表示不中断")
        NumberSetting("每次请求中断概率（%）", p.drop, 100) { p = p.copy(drop = it) }
        if (p.drop > 0) NumberSetting("中断前额外等待（ms）", p.stall, 60000) { p = p.copy(stall = it) }
        Note("按请求分别限速。模拟中断会让请求在到达上游前断开，客户端可能自动重试。模拟记录不计入耗时排行和分位数。")
    }
    if (confirm) Confirm("启用弱网模拟？", "仅影响${if (app.debug) "本次抓包的后续" else "下一次抓包的"}匹配请求。修改前已开始的请求继续原来的模拟。", "确认启用", { confirm = false }, preview = {
        Label(p.scope)
        Label(p.summary, color = Gold)
    }) {
        app.work {
            app.updateNetworkProfile(p)
            close()
        }
    }
}

@Composable
private fun RecordingOption(app: CapApp, configure: () -> Unit) {
    val s = app.recordingStatus
    if (app.debug) {
        InfoRow("持续抓包", s?.label ?: "未启用", color = if (s != null) Active else Muted, icon = Glyph.History)
        if (s != null) {
            if (s.warning.isNotEmpty()) Note(s.warning, true)
            Note("已加密写入本机。停止后可从会话历史打开。")
        } else Note("需要在开始抓包前启用。")
    } else {
        InfoRow("持续抓包", app.recordingOptions?.label ?: "仅内存", color = if (app.recordingOptions != null) Active else Muted,
            icon = Glyph.History, click = configure)
        if (app.recordingOptions != null) InfoRow("关闭持续抓包", "恢复仅内存", color = Active) {
            if (!app.busy) app.recordingOptions = null
        }
    }
}

@Composable
internal fun RecordingBanner(app: CapApp, open: () -> Unit) {
    val s = app.recordingStatus?.takeIf { it.id == app.viewedSession } ?: return
    val warning = s.warning.isNotEmpty()
    HLine(Modifier.fillMaxWidth().background(if (warning) Amber else Wash).clickable(onClick = open).gutter()) {
        val label = when {
            warning -> s.warning
            s.closing -> "正在写入 · " + s.label
            app.debug -> "持续抓包 · " + s.label
            else -> "已加密保存 · " + s.label
        }
        Label(label, Modifier.weight(1f), color = if (warning) Gold else Body, size = 13, lines = 2)
        Link(if (app.debug) "详情" else "查看存档", Active, click = open)
    }
}

@Composable
private fun RecordingSettings(app: CapApp, close: () -> Unit) {
    val defaults = app.recordingOptions ?: RecordingOptions()
    var budget by rememberSaveable { mutableIntStateOf(defaults.budgetMiB) }
    var body by rememberSaveable { mutableIntStateOf(defaults.bodyKiB) }
    Sheet("持续抓包", close, footer = {
        Footer("下一次抓包启用", "取消", close, !app.debug && !app.busy) {
            app.recordingOptions = RecordingOptions(budget, body)
            close()
        }
    }) {
        Section("本次文件上限")
        HLine(Modifier.horizontalScroll(rememberScrollState()).gutter(), 8) {
            listOf(32, 128, 256, 512, 1024, 2048, 4096).forEach { n ->
                Pill(if (n >= 1024) "${n / 1024} GiB" else "$n MiB", color = if (budget == n) Active else Muted) { budget = n }
            }
        }
        Section("单侧正文上限")
        HLine(Modifier.horizontalScroll(rememberScrollState()).gutter(), 8) {
            listOf(64, 256, 1024, 2048, 4096, 8192).forEach { n ->
                Pill(if (n >= 1024) "${n / 1024} MiB" else "$n KiB", color = if (body == n) Active else Muted) { body = n }
            }
        }
        Note("内存列表仍保留最近的记录。可解析的代理 HTTP 请求和上游响应可额外留存大正文。其他协议、旁路和改写版本按原预览上限保存。")
        Note("原始地址、头部和正文可能包含凭据与个人信息。文件加密保存在本机，不随系统备份。停止后在「会话历史 → 持续抓包」查看或删除。", true)
        Note("达到上限后仅保留内存记录。写入跟不上时会提示缺失。仅下一次生效，切换目标会关闭。")
    }
}
