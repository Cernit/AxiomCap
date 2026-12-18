package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

internal val CapApp.optionsLabel: String get() = buildList {
    if (recordingOptions != null) add("持续抓包")
    if (floatingControls) add("悬浮控制")
}.joinToString(" · ").ifEmpty { "持续抓包、悬浮控制" }

@Composable
internal fun CaptureOptions(app: CapApp, close: () -> Unit) {
    var recording by rememberSaveable { mutableStateOf(false) }
    if (recording) RecordingSettings(app, close)
    else Sheet("抓包选项", close) {
        RecordingOption(app) { recording = true }
        ShortcutOptions(app)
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
