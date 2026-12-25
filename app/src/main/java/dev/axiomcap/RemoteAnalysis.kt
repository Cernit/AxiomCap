package dev.axiomcap

import androidx.compose.runtime.*

internal val analysisToolLabels = linkedMapOf(
    "bytes_transform" to "转换输入字节",
    "bytes_smart_decode" to "智能解码输入字节",
    "records_protobuf" to "查看生效类型并解码 Protobuf",
    "rules_preview" to "按记录预览规则",
    "scripts_check" to "检查脚本语法",
    "scripts_test" to "用原始报文试跑脚本",
    "plugin_actions" to "查看已启用插件的工具和动作",
    "plugin_tool" to "试用插件独立工具",
    "plugin_transform" to "用插件编解码输入字节",
    "plugin_inspect" to "用插件分析原始报文",
    "plugin_session" to "用插件分析会话并读取报告",
)

internal fun analysisToolGrantIssue(
    tools: Set<String>, fields: Set<String>, details: Set<String>, ids: Set<String>,
): String? = when {
    tools.any { it.startsWith("plugin_") } && "plugin_actions" !in tools -> "请先允许查看插件工具和动作。"
    ids.isEmpty() && tools.any { it in setOf("records_protobuf", "rules_preview", "scripts_test", "plugin_inspect", "plugin_session") } ->
        "所选分析工具需要在下方选择会话。"
    "records_protobuf" in tools && "bodies" !in details -> "Protobuf 解码需要在「报文读取与对比」中允许读取正文。"
    "targets" !in fields && tools.any { it in setOf("scripts_test", "plugin_inspect", "plugin_session") } ->
        "试跑脚本或用插件分析记录、会话需要在「额外查询权限」中允许匹配应用和地址。"
    "scripts_test" in tools && !details.containsAll(listOf("url", "headers", "bodies")) ->
        "试跑脚本需要在「报文读取与对比」中允许读取完整网址、头字段和正文。"
    else -> null
}

@Composable
internal fun AnalysisToolPermissions(selected: Set<String>, issue: String?, change: (Set<String>) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Setting("解码、预览与插件工具", value = if (selected.isEmpty()) "默认关闭" else "已选 ${selected.size} 项",
        subtitle = "离线分析与试跑，不会保存配置或发送报文") { open = !open }
    if (open) {
        Note("字节转换、智能解码和语法检查只处理对方提供的输入。规则按授权字段匹配。自动推断 Protobuf 方法还需允许读取完整网址。")
        for ((op, label) in analysisToolLabels) {
            if (op.startsWith("plugin_") && op != "plugin_actions" && "plugin_actions" !in selected) continue
            Setting(label, trailing = {
                Toggle(op in selected, label) { on ->
                    change(when {
                        on -> selected + op
                        op == "plugin_actions" -> selected.filterNot { it.startsWith("plugin_") }.toSet()
                        else -> selected - op
                    })
                }
            })
            if (op == "scripts_test" && op in selected)
                Note("对方的代码在独立沙箱运行。试跑结果和日志可能包含已授权的原始请求、响应、应用和主机信息。", true)
            if (op == "plugin_actions" && op in selected)
                Note("调用权限覆盖本次连接期间启用的对应插件。结果可能包含插件设置。插件只用临时存储，不会读写手机插件的私有数据或会话存储。", true)
        }
        if ("plugin_inspect" in selected) Note("详情分析可包含应用、主机和去除查询串的路径。插件声明读取的完整网址、头字段和正文需另行授权。缺少权限时无法调用。", true)
        if ("plugin_session" in selected) Note("会话报告涵盖授权会话中符合插件范围的全部摘要，包含应用、主机和路径，不套用列表筛选。", true)
    }
    if (issue != null) Note(issue, true)
}
