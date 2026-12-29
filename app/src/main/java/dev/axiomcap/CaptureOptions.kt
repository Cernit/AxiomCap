package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

internal val CapApp.optionsLabel: String get() = buildList {
    add(budgetLabel(recordingOptions.budgetMiB))
    if (packetTarget.isNotEmpty()) add("原始包")
    if (floatingControls) add("悬浮控制")
}.joinToString(" · ")

@Composable
internal fun UnpinSetting(nav: WorkspaceNavigator, tall: Boolean = false) {
    val unpin = nav.app.unpin
    val (status, color) = when {
        unpin.checking -> "检测中…" to Muted
        unpin.syncIssue.isNotBlank() -> "同步失败" to Gold
        else -> when (unpin.status?.state) {
            UnpinModuleState.PROBE_FAILED -> "检测失败" to Gold
            UnpinModuleState.NOT_INSTALLED -> "未安装" to Muted
            UnpinModuleState.OUTDATED -> "需更新" to Gold
            UnpinModuleState.ZYGISK_MISSING -> "未就绪" to Muted
            UnpinModuleState.NO_ROOT -> "无 Root" to Muted
            UnpinModuleState.READY, null -> if (unpin.config.enabled) "已开启" to Green else "未开启" to Muted
        }
    }
    Setting(
        Feature.UNPIN.title, Feature.UNPIN.icon, status,
        if (tall) "需要 Root 和 Zygisk" else "", tall = tall, valueColor = color,
    ) { nav.push(WorkspacePage.UNPIN) }
}

@Composable
internal fun CaptureOptions(nav: WorkspaceNavigator, close: () -> Unit) {
    val app = nav.app
    var recording by rememberSaveable { mutableStateOf(false) }
    if (recording) RecordingSettings(app) { recording = false }
    else Sheet(Feature.OPTIONS.title, close, footer = {
        Box(Modifier.gutter().padding(vertical = 10.dp)) {
            Act("完成", Modifier.fillMaxWidth(), click = close)
        }
    }) {
        val setup = app.methodSetup
        if (nav.hasCapture) {
            Setting("抓包方式", Glyph.Network, setup.backendLabel, if (app.reviewing) "下次抓包生效" else "") {
                nav.push(WorkspacePage.METHOD)
            }
            DividerLine()
            if (setup.capabilities.controlsTraffic) {
                val https = if (setup.https && !app.httpsPolicy.bypass) "尝试解析" else "加密透传"
                Setting(Feature.HTTPS.title, Feature.HTTPS.icon, https) { nav.push(WorkspacePage.CERTIFICATE) }
                DividerLine()
                UnpinSetting(nav)
                DividerLine()
            }
        }
        Setting("记录存储", Glyph.Database, app.recordingOptions.label,
            if (app.debug) "调整后从下次抓包生效" else "自动保存到本机") { recording = true }
        if (!nav.hasCapture) {
            DividerLine()
            val eligible = app.setup.packetApp.isNotEmpty()
            val enabled = eligible && app.packetTarget == app.setup.target
            val description = "主要用于游戏抓包，可能产生大量数据"
            Setting("录制 TCP / UDP 原始包", Glyph.Activity,
                subtitle = if (eligible) description else "$description\n请选择本地 VPN 或 Root 透明代理，并指定单个应用",
                trailing = { Toggle(enabled, "录制原始包", eligible && !app.busy, app::setPacketRecording) })
            if (app.setup.capabilities.controlsTraffic) {
                Note("关闭此项仍会保存双向 TCP 字节流和 UDP 数据报，可在记录详情查看。开启后还会保存 IP 包头和分段，可导出 PCAPNG。")
            }
            if (enabled) {
                Note("仅对下次抓包生效")
                if (app.setup.capabilities == Backend.ROOT_PROXY) {
                    Note("本次 TCP 和 UDP 都将走 Root TUN。若 IPv4 或 IPv6 无法完整转发，抓包不会启动。")
                }
                LanAccessSetting(app, "访问局域网测试服")
                ServerFirstPortSetting(app)
            }
        }
        if (app.debug) app.recordingStatus?.let { status ->
            InfoRow("本次已写入", status.label)
            if (status.warning.isNotBlank()) Note(status.warning, true)
        }
        ShortcutOptions(app)
        if (setup.capabilities.supportsRate) {
            Setting("显示速率图", Glyph.Activity, trailing = {
                Toggle(app.showRate, "显示速率图") { app.setListDisplay(rate = it) }
            })
            DividerLine()
        }
        Setting("紧凑列表", Glyph.Rows3, trailing = {
            Toggle(app.compactRows, "紧凑列表") { app.setListDisplay(compact = it) }
        })
        DividerLine()
        Setting("目标范围", Glyph.Scan, "仅影响列表显示") { nav.push(WorkspacePage.SCOPE) }
        if (app.viewedSession.isNotEmpty()) {
            DividerLine()
            Setting("抓包诊断", Glyph.Stethoscope) { nav.push(WorkspacePage.DIAGNOSIS) }
        }
    }
}

@Composable
private fun ServerFirstPortSetting(app: CapApp) {
    var expanded by rememberSaveable(app.packetTarget) { mutableStateOf(false) }
    val port = app.serverFirstPort
    val invalid = port.isNotEmpty() && port.validServerFirstPort() == null
    HLine(Modifier.fillMaxWidth().clickable(
        role = Role.Button, onClickLabel = if (expanded) "收起" else "展开",
    ) { expanded = !expanded }.gutter().heightIn(min = 56.dp)) {
        Column(Modifier.weight(1f)) {
            Label("服务端先发的 TCP 端口", size = 15)
            Gap(2)
            Label("可选，不确定请留空", size = 13, color = Muted)
        }
        if (!expanded && port.isNotEmpty()) {
            if (invalid) Label("端口无效", color = Gold)
            else Label(port, color = Active, mono = true)
        }
        IconLine(if (expanded) Glyph.ChevronUp else Glyph.ChevronDown, Muted, 16)
    }
    if (expanded) {
        Note("有些客户端要等服务器先发来欢迎包、协议版本或随机挑战值等数据，才会继续通信。仅在这种情况下填写服务器的 TCP 端口，可缩短首包等待时间。")
        Entry(port, Modifier.fillMaxWidth().gutter(), "服务器 TCP 端口", mono = false,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)) {
            if (it.length <= 5 && it.all { c -> c in '0'..'9' }) app.serverFirstPort = it
        }
        if (invalid) Note("该端口无效，将按常规方式探测。支持 1–65535，保留 DNS 端口 53。", true)
        else if (port.isNotEmpty()) Note("HTTPS 解析、规则、脚本或流量插件需要探测协议时，仍按常规方式处理。")
    }
}

@Composable
internal fun RecordingBanner(nav: WorkspaceNavigator) {
    val app = nav.app
    val id = app.viewedSession
    val status = app.storedStatus(id) ?: return
    status.packets?.let { p ->
        HLine(Modifier.fillMaxWidth().background(Wash).gutter().heightIn(min = 44.dp)) {
            IconLine(Glyph.Activity, Active, 17)
            Label(p.summary, Modifier.weight(1f), 13, Body)
            Link("原始包", Active, Glyph.ChevronRight) {
                nav.recording = id
                nav.push(WorkspacePage.PACKETS)
            }
        }
    }
    val live = app.debug && id == app.session
    val warning = status.warning.isNotBlank()
    if (!warning && !status.closing) return
    HLine(Modifier.fillMaxWidth().background(if (warning) Amber else Wash).gutter().heightIn(min = 42.dp)) {
        val label = if (warning) status.warning else "正在写入 · " + status.label
        Label(label, Modifier.weight(1f), color = if (warning) Gold else Body, size = 13)
        if (live) Link("存储详情", Active) { nav.push(WorkspacePage.OPTIONS) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LimitChoices(options: List<Int>, selected: Int, label: (Int) -> String, select: (Int) -> Unit) {
    FlowRow(Modifier.fillMaxWidth().gutter(), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { value ->
            val checked = value == selected
            HLine(Modifier.clip(Soft).background(if (checked) Wash else Base)
                .border(1.dp, if (checked) Active else Hair, Soft)
                .selectable(checked, role = Role.RadioButton) { select(value) }
                .heightIn(min = 42.dp).padding(horizontal = 12.dp), 5) {
                if (checked) IconLine(Glyph.Check, Active, 15)
                Label(label(value), size = 14, color = if (checked) Active else Body, bold = checked)
            }
        }
    }
}

@Composable
private fun RecordingSettings(app: CapApp, close: () -> Unit) {
    val initial = app.recordingOptions
    val revision = rememberSaveable { app.workspace.saved.revision }
    var budget by rememberSaveable { mutableIntStateOf(initial.budgetMiB) }
    var body by rememberSaveable { mutableIntStateOf(initial.bodyKiB) }
    Sheet("记录存储", close, footer = {
        Footer("应用", "取消", close, !app.busy && !app.workspace.saving) {
            app.setRecordingLimits(RecordingOptions(budget, body), revision, close)
        }
    }) {
        Note("抓包时自动保存到应用私有目录。停止后可在「历史会话」查看或删除。")
        Note("本地 VPN 和 Root 透明代理会保存应用侧双向 TCP 字节流和 UDP 数据报，共用单次存储上限。下方的 HTTP 正文上限只影响 HTTP 记录。")
        Section("单次抓包上限") {
            Link("恢复默认", Active) {
                val defaults = RecordingOptions()
                budget = defaults.budgetMiB
                body = defaults.bodyKiB
            }
        }
        LimitChoices(RecordingOptions.budgets, budget, ::budgetLabel) { budget = it }
        Gap(8)
        Note("按实际写入量占用空间。达到上限后，抓包继续，后续记录只在实时列表中显示。")
        Section("单侧 HTTP 正文上限")
        LimitChoices(RecordingOptions.bodies, body, ::bodyLabel) { body = it }
        Gap(8)
        Note("原始请求和上游响应分别计量，停止后可分段查看或导出。旁路以采集器提供的内容为准，改写版本只保留预览。")
        if (app.debug) Note("当前抓包的上限不变，新设置从下次抓包开始生效。")
        Note("记录以明文保存在本机，不随系统备份。")
    }
}
