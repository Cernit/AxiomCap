package dev.axiomcap

import androidx.compose.runtime.*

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

private fun mutationState(state: String) = when (state) {
    "succeeded" -> "已完成"
    "executing" -> "执行中"
    "failed" -> "失败"
    "expired" -> "已过期"
    "outcome_unknown" -> "结果未知"
    else -> "处理中"
}

@Composable
internal fun MutationHistory(audit: List<Json>) {
    if (audit.isEmpty()) return
    var expanded by remember { mutableStateOf(false) }
    Setting("变更记录", value = "最近 ${audit.size} 项") { expanded = !expanded }
    if (!expanded) return
    for (item in audit.asReversed()) {
        val client = item.str("client").let { if (it == "android") "本机" else it }
        val ref = listOf(item.str("sessionId"), item.str("sourceRecordId"), item.str("recordId")).filter { it.isNotBlank() }.joinToString(" / ") { it.take(8) }
        val action = item.str("action")
        val label = mutationLabels[action] ?: action
        val peer = item.str("peerId").take(8).let { if (it.isEmpty()) "" else " $it" }
        val count = item.optInt("count")
        val suffix = if (count > 0 && action in listOf("records_annotate", "session_export", "session_import")) " · $count 条" else ""
        Section("$client$peer · $label$suffix", mutationState(item.str("state")))
        Note(listOf(stamp(item.getLong("atMs")), ref, item.str("operationId")).filter { it.isNotEmpty() }.joinToString(" · "))
        if (item.str("state") in setOf("failed", "outcome_unknown")) Note(mutationMessage(item.str("error")), true)
    }
}
