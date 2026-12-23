package dev.axiomcap

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

private fun CaptureApps.description() = if (all) "全部应用（不含自身）"
    else if (!ready) "范围无效" else mode.label + "\n" + packages.joinToString("\n")

private fun List<AppGroup>.description() = joinToString("\n\n") {
    "「${it.name}」\n" + it.packages.joinToString("\n")
}.ifEmpty { "无常用分组" }

@Composable
internal fun ReviewWorkspaceChange(app: CapApp, peer: RemotePeer, change: Json, back: () -> Unit) {
    val patch = change.getJSONObject("patch")
    val saved = app.workspace.saved
    val ready = !app.workspace.saving && !app.busy && saved.revision == change.str("expectedRevision")
    Page("核对设置变更", back, footer = {
        FooterRow {
            Act("拒绝", Modifier.weight(1f), Style.Alt, ready) { app.workspace.decide(peer, change, false) }
            Act("保存到下次抓包", Modifier.weight(2f), enabled = ready) { app.workspace.decide(peer, change, true) }
        }
    }) {
        Scroll {
            Section(peer.title, "${stamp(change.getLong("expiresMs"))} 前确认")
            Note("请逐项核对申请。保存不会启动抓包，不会修改当前采集或日常防护。目标和配额变更后，原有的远程启动授权可能需要重新申请。")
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
