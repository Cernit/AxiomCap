package dev.axiomcap

// Translate the bundled manifest labels only. The original names and option
// values are used for package verification, visibility checks and saved settings.
internal fun PluginPackage.displayText(text: String): String = when (id) {
    "dev.axiomcap.business" -> when (text) {
        "业务状态码" -> uiText(R.string.business_status_codes)
        "默认读取原始 JSON 响应的顶层 code。0 标为「业务成功」，其他业务码标为「业务异常」，HTTP 状态不变。启用后可在「分析 → 练习 → 分析工具」查看商城记录的标签。" -> uiText(R.string.plugin_business_description)
        "顶层状态码字段" -> uiText(R.string.top_level_status_field)
        "成功值" -> uiText(R.string.success_value)
        "标记成功响应" -> uiText(R.string.mark_successful_responses)
        "业务状态" -> uiText(R.string.business_status)
        "业务响应详情" -> uiText(R.string.business_response_details)
        else -> text
    }
    "dev.axiomcap.graphql" -> when (text) {
        "GraphQL 助手" -> uiText(R.string.graphql_helper)
        "识别 JSON 格式的 GraphQL 请求，在列表显示操作名称，在详情里展开查询、变量和错误。" -> uiText(R.string.plugin_graphql_description)
        "GraphQL 查询" -> uiText(R.string.graphql_query)
        "操作名称" -> uiText(R.string.operation_name)
        "显示变量" -> uiText(R.string.show_variables)
        "标记 GraphQL 错误" -> uiText(R.string.flag_graphql_errors)
        else -> text
    }
    "dev.axiomcap.json" -> when (text) {
        "JSON 工具箱" -> uiText(R.string.json_toolbox)
        "在编解码中解析多层转义的 JSON，或按键名排序。独立工具可以按路径提取字段，只记住上一次的路径。" -> uiText(R.string.plugin_json_tools_description)
        "缩进空格数" -> uiText(R.string.indent_spaces)
        "多层 JSON" -> uiText(R.string.nested_json)
        "按键排序" -> uiText(R.string.sort_keys)
        "提取 JSON 字段" -> uiText(R.string.extract_json_field)
        "JSON 文本" -> uiText(R.string.json_text)
        "字段路径（留空沿用上次）" -> uiText(R.string.field_path_blank_to_reuse_last)
        else -> text
    }
    "dev.axiomcap.local-mock" -> when (text) {
        "本地 Mock" -> uiText(R.string.local_mock)
        "直接在手机上返回测试响应，命中后不转发。可按查询参数选取响应，或在一次抓包内依次返回多种结果。请先设置精确主机与接口。" -> uiText(R.string.plugin_local_mock_description)
        "返回方式" -> uiText(R.string.response_mode)
        "固定响应" -> uiText(R.string.fixed_response)
        "按顺序，最后一项重复" -> uiText(R.string.sequence_repeat_last)
        "按顺序，循环" -> uiText(R.string.loop_sequence)
        "按查询参数" -> uiText(R.string.by_query_parameter)
        "状态码" -> uiText(R.string.status_code)
        "延迟毫秒（0 至 30000）" -> uiText(R.string.delay_in_ms_0_30000)
        "响应头（JSON 对象）" -> uiText(R.string.response_headers_json_object)
        "响应正文（固定或默认）" -> uiText(R.string.response_body_fixed_or_default)
        "顺序模式的响应列表（JSON 数组）" -> uiText(R.string.response_sequence_json_array)
        "查询模式的参数名" -> uiText(R.string.record_query_parameter_name)
        "参数值对应的响应（JSON 对象）" -> uiText(R.string.responses_by_parameter_value_json_object)
        "按场景返回测试响应" -> uiText(R.string.scenario_based_test_responses)
        else -> text
    }
    "dev.axiomcap.weak-network" -> when (text) {
        "弱网模拟" -> uiText(R.string.network_simulation)
        "模拟慢网、高延迟、上传受限或请求中断。可自定义延迟、抖动、上下行速率和中断概率。仅影响一次抓包，客户端可能自动重试。" -> uiText(R.string.plugin_weak_network_description)
        "模拟场景" -> uiText(R.string.scenarios)
        "弱网" -> uiText(R.string.poor_network)
        "高延迟" -> uiText(R.string.high_latency)
        "上传受限" -> uiText(R.string.limited_upload)
        "间歇中断" -> uiText(R.string.intermittent_loss)
        "等待后断开" -> uiText(R.string.delayed_disconnect)
        "自定义" -> uiText(R.string.custom)
        "请求延迟（ms）" -> uiText(R.string.request_delay_ms)
        "随机抖动 ±（ms）" -> uiText(R.string.random_jitter_ms)
        "上传（KiB/s，0 不限）" -> uiText(R.string.upload_kib_s_0_for_unlimited)
        "下载（KiB/s，0 不限）" -> uiText(R.string.download_kib_s_0_for_unlimited)
        "发送前中断概率（%）" -> uiText(R.string.drop_before_sending)
        "中断前额外等待（ms）" -> uiText(R.string.extra_wait_before_drop_ms)
        "按请求模拟网络条件" -> uiText(R.string.per_request_simulation)
        else -> text
    }
    else -> text
}
