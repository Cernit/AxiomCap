package dev.axiomcap

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import org.json.JSONArray
import androidx.compose.ui.Modifier

internal val configLabels = linkedMapOf(
    "backend" to "采集后端", "https" to "HTTPS 解析范围", "rules" to "断点与日常防护规则",
    "analysis" to "分析范围与筛选预设", "extensions" to "脚本、改包表单与改写顺序", "sources" to "插件订阅地址与公钥",
)

private val configFields = mapOf(
    "backend" to "采集后端", "httpsPolicy" to "HTTPS 策略", "rules" to "持久规则",
    "scope" to "目标范围", "presets" to "筛选预设", "scripts" to "改写脚本",
    "rewriteOrder" to "改写顺序", "sources" to "插件订阅源",
)

private fun CaptureApps.description() = if (all) "全部应用（不含自身）"
    else if (!ready) "范围无效" else mode.label + "\n" + packages.joinToString("\n")

private fun List<AppGroup>.description() = joinToString("\n\n") {
    "「${it.name}」\n" + it.packages.joinToString("\n")
}.ifEmpty { "无常用分组" }

@Composable
internal fun ReviewWorkspaceChange(app: CapApp, peer: RemotePeer, change: Json, back: () -> Unit) {
    val patch = change.getJSONObject("patch")
    val saved = app.workspace.saved
    val domain = change.str("domain")
    val ready = !app.workspace.saving && !app.busy && app.workspace.revision(domain) == change.str("expectedRevision") &&
        (domain != "extensions" || !app.plugins.busy)
    Page("核对设置变更", back, footer = {
        FooterRow {
            Act("拒绝", Modifier.weight(1f), Style.Alt, ready) { app.workspace.decide(peer, change, false) }
            Act(if (domain.isEmpty()) "保存到下次抓包" else "确认保存", Modifier.weight(2f), enabled = ready) { app.workspace.decide(peer, change, true) }
        }
    }) {
        Scroll {
            Section(peer.title, "${stamp(change.getLong("expiresMs"))} 前确认")
            if (domain.isEmpty()) Note("请逐项核对申请。保存不会启动抓包，不会修改当前采集或日常防护。目标和配额变更后，原有的远程启动授权可能需要重新申请。")
            else {
                Section(configLabels.getValue(domain))
                Note(when (domain) {
                    "backend" -> "下次启动生效。不会切换当前连接、申请系统权限或开启 Root。"
                    "https" -> "影响 VPN 和 Root 代理的后续连接。请核对透传和解析名单。"
                    "rules" -> "替换全部持久规则。当前防护的放行与阻断、抓包的断点可能立即变化。临时规则不变。"
                    "extensions" -> "脚本可读取和修改流量。核对代码、启用状态与顺序，保存后影响后续匹配。"
                    "analysis" -> "替换列出的分析条件。应用预设时会重新搜索。"
                    else -> "将联网校验新增或刷新的目录。请从可信渠道核对地址和公钥。不会安装插件或修改授权。"
                }, true)
                val old = app.workspace.config(domain)
                for (field in patch.keys()) {
                    Section(configFields.getValue(field))
                    Note("当前值")
                    ReviewValue(app, field, old, old)
                    Note("保存后", true)
                    ReviewValue(app, field, patch, old)
                }
            }
            patch.optJSONObject("target")?.let {
                val next = it.selection()
                Section("抓包目标")
                Note("当前设置\n" + saved.apps.description())
                Note("申请改为\n" + next.description(), next.mode != AppMode.INCLUDE)
            }
            patch.optJSONArray("groups")?.let {
                Section("替换常用分组")
                Note("当前分组\n" + saved.groups.description())
                Note("保存后仅保留以下分组\n" + it.groups().description(), true)
            }
            patch.optJSONObject("recording")?.let {
                Section("记录配额")
                InfoRow("当前设置", saved.limits.label)
                InfoRow("申请改为", it.limits().label)
            }
        }
    }
}

@Composable
private fun ReviewValue(app: CapApp, field: String, data: Json, old: Json) {
    val value = data.get(field)
    when (field) {
        "backend" -> Note(Backend.from(value as String).label)
        "httpsPolicy" -> {
            val policy = value as Json
            Note(if (policy.getBoolean("Bypass")) "全部透传" else "按域名尝试解析")
            Note("仅解析\n" + policy.getJSONArray("Only").pluginStrings().joinToString("\n").ifEmpty { "不限" })
            Note("始终透传\n" + policy.getJSONArray("Exclude").pluginStrings().joinToString("\n").ifEmpty { "无" })
        }
        "rewriteOrder" -> {
            val names = (data.optJSONArray("scripts") ?: old.getJSONArray("scripts")).objects()
                .associate { "script:" + it.str("ID") to it.str("Name") } +
                app.plugins.items.associate { it.extensionKey to it.pkg.name }
            (value as Json).rewriteOrder().forEach { (stage, ids) ->
                Note(stage.title + "优先级\n" + ids.mapIndexed { i, id ->
                    "${i + 1}. ${names[id] ?: id}\n$id"
                }.joinToString("\n").ifEmpty { "无" })
            }
        }
        else -> {
            val items = (value as JSONArray).objects()
            if (items.isEmpty()) Note("空列表")
            for (item in items) {
                // Keep the full form and code visible without a single oversized Text layout.
                val text = remember(item) { item.toString(2) }
                text.chunked(2048).forEach { Label(it, Modifier.gutter(), 13, mono = true) }
            }
        }
    }
}
