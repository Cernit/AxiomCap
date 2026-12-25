package dev.axiomcap

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val mutationLabels = linkedMapOf(
    "records_annotate" to "读写工作集标记与备注",
    "session_import" to "导入会话文件",
    "session_export" to "导出并下载会话",
    "session_delete" to "删除整个会话",
    "schema_list" to "查看类型库分组",
    "schema_import" to "导入并启用类型",
    "schema_select" to "切换或停用类型",
    "schema_remove" to "移除类型分组",
    "pending_resolve" to "原样放行或终止断点",
    "records_replay" to "独立重放已有请求",
)

internal fun mutationGrantIssue(actions: Set<String>, details: Set<String>, ids: Set<String>, app: CapApp): String? = when {
    ids.isEmpty() && actions.any { !it.startsWith("schema_") && it != "session_import" } -> "请在下方选择会话。"
    "pending_resolve" in actions && (!app.debug || app.session !in ids || !app.captureSetup.capabilities.controlsTraffic) ->
        "断点处置需选中正在使用 VPN 或 Root 代理的本次抓包。"
    "session_export" in actions && !details.containsAll(listOf("url", "headers")) ->
        "导出至少需要在「报文读取与对比」中允许读取完整网址和头字段。"
    "records_replay" in actions && !details.containsAll(listOf("url", "headers", "bodies")) ->
        "独立重放需要在「报文读取与对比」中允许读取完整网址、头字段和正文。"
    else -> null
}

@Composable
internal fun MutationPermissions(selected: Set<String>, issue: String?, change: (Set<String>) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Setting("标注、文件与处置", value = if (selected.isEmpty()) "默认关闭" else "已选 ${selected.size} 项",
        subtitle = "单独授权标注、文件、类型库、删除、断点与重放") { open = !open }
    if (open) {
        Note("读写标记与备注授权后立即可用，包含已有备注原文。文件导入、导出、类型库变更、删除、断点处置和重放每次都需回到本页确认。", true)
        for ((action, label) in mutationLabels) {
            if (action.startsWith("schema_") && action != "schema_list" && "schema_list" !in selected) continue
            Setting(label, trailing = {
                Toggle(action in selected, label) { on ->
                    change(when {
                        on -> selected + action
                        action == "schema_list" -> selected.filterNot { it.startsWith("schema_") }.toSet()
                        else -> selected - action
                    })
                }
            })
        }
        if ("session_export" in selected) Note("原始头字段会随文件交付，可能包含身份凭据。包含正文时可导出存档保存的完整正文。JSON 还需授权备注原文与检查结果，含正文时另需消息权限。", true)
        if ("session_import" in selected) Note("可上传 HAR 和 AxiomCap 文件。新会话不会自动共享。")
    }
    if (issue != null) Note(issue, true)
}

private fun mutationState(state: String) = when (state) {
    "succeeded" -> "已完成"
    "executing" -> "执行中"
    "failed" -> "失败"
    "rejected" -> "已拒绝"
    "expired" -> "已过期"
    "outcome_unknown" -> "结果未知"
    else -> "待核对"
}

@Composable
internal fun MutationHistory(audit: List<Json>) {
    if (audit.isEmpty()) return
    var expanded by remember { mutableStateOf(false) }
    Setting("变更记录", value = "最近 ${audit.size} 项") { expanded = !expanded }
    if (!expanded) return
    for (item in audit.asReversed()) {
        val client = when (item.str("client")) {
            "android" -> "本机"
            "web" -> "网页"
            else -> "MCP"
        }
        val ref = listOf(item.str("sessionId"), item.str("sourceRecordId"), item.str("recordId")).filter { it.isNotBlank() }.joinToString(" / ") { it.take(8) }
        val action = item.str("action")
        val label = mutationLabels[action].orEmpty()
        val peer = item.str("peerId").take(8).let { if (it.isEmpty()) "" else " $it" }
        val count = item.optInt("count")
        val suffix = if (count > 0 && action in listOf("records_annotate", "session_export", "session_import")) " · $count 条" else ""
        Section("$client$peer · $label$suffix", mutationState(item.str("state")))
        Note(listOf(stamp(item.getLong("atMs")), ref, item.str("operationId")).filter { it.isNotEmpty() }.joinToString(" · "))
        if (item.str("state") in setOf("failed", "outcome_unknown")) Note(mutationMessage(item.str("error")), true)
    }
}

@Composable
internal fun ReviewMutation(app: CapApp, peer: RemotePeer, review: Json, back: () -> Unit) {
    val action = review.str("action")
    val preview = review.getJSONObject("preview")
    val detail = review.getJSONObject("detail")
    val session = review.str("sessionId")
    val canDecide = action in mutationLabels && (!action.startsWith("schema_") || !app.protoLibrary.busy)
    var submitting by remember { mutableStateOf(false) }
    fun decide(allow: Boolean) {
        if (submitting) return
        submitting = true
        app.work {
            try {
                val result = withContext(Dispatchers.IO) {
                    Bridge.invoke("mutationDecide", "ID" to peer.id, "Token" to review.getString("confirmationId"), "Confirmed" to allow)
                }
                val state = result.str("state")
                if (state == "succeeded") {
                    when {
                        action == "session_delete" -> app.forgetSession(session)
                        action.startsWith("schema_") -> app.protoLibrary.update("list")
                        action == "session_import" -> app.reloadFiles()
                    }
                }
                app.refresh()
                app.message = if (state in setOf("failed", "outcome_unknown")) mutationMessage(result.str("error"))
                    else mutationLabels[action].orEmpty() + " · " + mutationState(state)
            } catch (e: IllegalStateException) {
                app.message = mutationMessage(e.message.orEmpty())
            } finally {
                app.remote.refresh()
                submitting = false
            }
        }
    }
    val dangerous = action in setOf("session_delete", "schema_remove", "records_replay", "pending_resolve", "session_export")
    val approve = when (action) {
        "session_delete" -> "确认删除"
        "schema_remove" -> "确认移除"
        "records_replay" -> "发送一次"
        "pending_resolve" -> if (preview.str("decision") == "pass") "原样放行" else "终止本次"
        "session_export" -> "允许下载"
        "session_import", "schema_import" -> "确认导入"
        else -> "确认变更"
    }
    Page("核对变更申请", back, footer = {
        FooterRow {
            Act("拒绝", Modifier.weight(1f), Style.Alt, !submitting) { decide(false) }
            Act(approve, Modifier.weight(2f), if (dangerous) Style.DangerAlt else Style.Main,
                !submitting && canDecide) { decide(true) }
        }
    }) {
        Scroll {
            Section(peer.title, stamp(review.getLong("expiresMs")) + " 前确认")
            Note(mutationLabels[action].orEmpty(), dangerous)
            if (session.isNotBlank()) {
                Note(app.sessions().find { it.id == session }?.displayTitle(app::label).orEmpty())
                InfoRow("会话", session, true)
            }
            if (review.str("recordId").isNotBlank()) InfoRow("记录", review.str("recordId"), true)
            if (preview.str("format").isNotBlank()) {
                InfoRow("格式", preview.str("format").uppercase())
                InfoRow("记录数", review.optInt("count").toString())
                InfoRow("文件大小", bytes(preview.optLong("bytes")))
                if (preview.optInt("skipped") > 0 || preview.optInt("partial") > 0)
                    Note("跳过 ${preview.optInt("skipped")} 条，部分内容 ${preview.optInt("partial")} 条。", true)
            }
            val victims = detail.optJSONArray("evictedSessions").strings()
            if (victims.isNotEmpty()) {
                Note("将从工作集移出 ${preview.optInt("evictions")} 条记录。涉及的会话如下。", true)
                victims.forEach { Note(it) }
            }
            when (action) {
                "session_delete" -> {
                    InfoRow("工作集", "${detail.optInt("workingSetCount")} 条")
                    InfoRow("存档", "${detail.optInt("historyCount")} 条")
                    if (detail.optBoolean("damaged")) Note("存档可能损坏或未完成，显示的数量可能不准确。", true)
                    Note("将删除这个会话的所有记录、正文、标记及本机草稿，无法撤销。", true)
                }
                "session_import" -> {
                    InfoRow("文件", detail.str("name"))
                    Note("内容摘要 SHA-256\n" + detail.str("sha256"))
                    Note("导入后需另行授权，新会话才会与申请方共享。")
                }
                "session_export" -> {
                    InfoRow("来源", if (preview.str("source") == "workingSet") "工作集" else "已关闭存档")
                    InfoRow("报文版本", when (preview.str("variant")) {
                        "actual" -> "实际发出与交付"
                        "original" -> "原始请求与上游响应"
                        else -> "全部版本"
                    })
                    val include = listOf("includeBodies" to "正文", "includeQuery" to "查询参数", "includeComments" to "备注")
                    for ((key, label) in include) InfoRow(label, if (detail.optBoolean(key)) "包含" else "不包含")
                    Note("文件会包含原始头字段，可能包含身份凭据。发送给申请方后无法收回。", true)
                    if (detail.optBoolean("wholeSource")) Note("导出该来源的全部记录，忽略列表筛选。", true)
                    else {
                        Section("所选记录 ID")
                        detail.optJSONArray("recordIds").strings().chunked(12).forEach { Note(it.joinToString("\n")) }
                    }
                }
                "schema_import", "schema_select", "schema_remove" -> {
                    val target = detail.getJSONObject("target")
                    InfoRow("类型分组", target.str("name").ifEmpty { "停用" })
                    if (target.str("groupId").isNotEmpty()) {
                        InfoRow("消息类型", target.optInt("messages").toString())
                        InfoRow("方法", target.optInt("methods").toString())
                        Note(target.str("groupId"))
                    }
                    InfoRow("当前启用", detail.str("active").take(12).ifEmpty { "无" })
                    InfoRow("变更后启用", detail.str("next").take(12).ifEmpty { "无" })
                    Note("影响此设备上的 Protobuf 解码，不改动已保存的会话。")
                }
                "pending_resolve", "records_replay" -> {
                    InfoRow("方法", detail.str("method"))
                    Section("请求目标")
                    detail.str("url").chunked(2048).forEach { Label(it, Modifier.gutter(), 13, mono = true) }
                    InfoRow("请求正文大小", bytes(detail.optLong("bodyBytes")))
                    if (action == "pending_resolve") {
                        InfoRow("断点阶段", if (detail.str("stage") == "request") "请求" else "响应")
                        Note("处置会立即影响等待中的连接。拒绝本次申请不会改变原有期限。", true)
                    } else {
                        InfoRow("重放版本", if (preview.str("variant") == "sent") "实际发出" else "原始请求")
                        Note("将向上述目标再次发送原有头字段和正文，可能重复提交数据。无法撤回。", true)
                    }
                }
            }
            InfoRow("操作 ID", review.str("operationId"), true)
        }
    }
}
