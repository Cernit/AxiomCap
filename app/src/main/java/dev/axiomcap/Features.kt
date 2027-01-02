package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

enum class WorkspaceTab(private val titleRes: Int, val icon: Glyph) {
    CAPTURE(R.string.capture, Glyph.Activity),
    ANALYSIS(R.string.analysis, Glyph.ChartNoAxesColumn),
    REPEATER(R.string.repeater, Glyph.Repeat2),
    RULES(R.string.rules, Glyph.SlidersHorizontal),
    TOOLS(R.string.tools, Glyph.LayoutGrid),
    HISTORY(R.string.sessions, Glyph.History);

    val title get() = uiText(titleRes)

    val inSession get() = this == CAPTURE || this == ANALYSIS || this == REPEATER
}

internal enum class RuleTab(private val titleRes: Int) {
    BREAKPOINTS(R.string.breakpoints), REWRITES(R.string.rewrite);

    val title get() = uiText(titleRes)
}

internal enum class ToolsTab(private val titleRes: Int) {
    BOX(R.string.toolbox), CATALOG(R.string.plugin_library), INSTALLED(R.string.installed);

    val title get() = uiText(titleRes)
}

internal enum class AnalysisTab(private val titleRes: Int) {
    SITES(R.string.endpoints), DATA(R.string.data), COMPARE(R.string.compare), OPERATIONS(R.string.actions);

    val title get() = uiText(titleRes)
}

// The same destinations drive the toolbox, search results and shortcuts in other pages.
internal enum class Feature(
    private val titleRes: Int, val icon: Glyph, val section: WorkspaceTab, private val groupRes: Int,
    val aliases: String, val tone: Tone = Tone.NEUTRAL,
) {
    HTTPS(R.string.https_inspection, Glyph.LockKeyhole, WorkspaceTab.CAPTURE, R.string.capture_settings,
        "证书 抓包证书 透传 ssl ca 证书安装 解密 zhengshu certificate passthrough install decrypt", Tone.GREEN),
    UNPIN(R.string.pinning_bypass, Glyph.ShieldCheck, WorkspaceTab.CAPTURE, R.string.capture_settings,
        "ssl pinning 绕过证书固定 unpin zygisk magisk kernelsu certificate", Tone.GREEN),
    SEARCH(R.string.full_text_search, Glyph.Search, WorkspaceTab.CAPTURE, R.string.find_records,
        "快速搜索 查找 正文 域名 路径 状态码 搜记录 搜索请求 正则表达式 quick search find body domain path status code regex"),
    SELECT(R.string.select_records, Glyph.SquareCheckBig, WorkspaceTab.CAPTURE, R.string.select, "批量 标记 备注 batch mark note"),
    METHOD(R.string.capture_method, Glyph.Network, WorkspaceTab.CAPTURE, R.string.capture_settings,
        "本地 vpn 透明代理 root ebpf 旁路 ecapture 设备信息 采集方式 local transparent proxy device info"),
    GUIDE(R.string.compare_capture_methods, Glyph.TableProperties, WorkspaceTab.CAPTURE, R.string.capture_method,
        "对比与建议 方式对比 怎么选 协议支持 转发范围 证书固定 HTTP/3 QUIC UDP IPv6 guide recommendations protocol support forwarding pinning"),
    OPTIONS(R.string.more_settings, Glyph.Settings2, WorkspaceTab.CAPTURE, R.string.capture_settings,
        "抓包选项 授权 权限 抓包通知 悬浮控制 悬浮窗 磁贴 设置 记录存储 单次上限 大正文 速率图 紧凑列表 options permissions notifications floating controls overlay tile storage limit body size rate chart compact list"),
    TARGET(R.string.target_apps, Glyph.Smartphone, WorkspaceTab.CAPTURE, R.string.before_capture, "选择应用 包名 切换 目标 全部应用 指定应用 多选 排除应用 常用分组 select package switch include exclude all groups"),
    FILTER(R.string.filter_records, Glyph.ListFilter, WorkspaceTab.CAPTURE, R.string.filter, "预设 保存预设 标记 备注 筛选 排序 打点 presets save mark note sort"),
    NEW(R.string.new_session, Glyph.Plus, WorkspaceTab.CAPTURE, R.string.before_capture, "新抓包 开始抓包 停止 选择目标 启动 start stop capture choose target"),

    RANK(R.string.slow_requests, Glyph.ChartNoAxesGantt, WorkspaceTab.ANALYSIS, R.string.analysis_tools,
        "慢请求 p50 p95 耗时分析 延迟 接口慢 耗时排名 慢接口 超时 slow manqingqiu duration latency timeout ranking", Tone.ORANGE),
    TIMELINE(R.string.request_timeline, Glyph.ChartGantt, WorkspaceTab.ANALYSIS, R.string.analysis_tools, "时间轴 瀑布图 时间线 waterfall", Tone.ORANGE),
    SITES(R.string.site_map, Glyph.Network, WorkspaceTab.ANALYSIS, R.string.endpoints, "域名 网址 接口 路径 目录 site map domain path directory", Tone.BLUE),
    PRACTICE(R.string.practice, Glyph.BookOpen, WorkspaceTab.ANALYSIS, 0, "练习 题目 内置示例 商城分析练习 商城练习 商城库存与重试 多协议与改包 NetLab questions samples store inventory retry protocols", Tone.ORANGE),
    DATA(R.string.field_index, Glyph.Braces, WorkspaceTab.ANALYSIS, R.string.data, "追踪 值追踪 查找参数 字段名 同值 字段检索 trace value find parameter name", Tone.VIOLET),
    OPERATIONS(R.string.action_log, Glyph.Flag, WorkspaceTab.ANALYSIS, R.string.actions, "操作标记 操作对比 时间标记 分段查看 markers compare time segments", Tone.ORANGE),
    DIAGNOSIS(R.string.capture_diagnostics, Glyph.Stethoscope, WorkspaceTab.ANALYSIS, R.string.analysis_tools, "没流量 抓不到 透传 失败 排查 证书 诊断 traffic missing passthrough failures certificate troubleshooting", Tone.GREEN),
    MESSAGES(R.string.message_history, Glyph.MessagesSquare, WorkspaceTab.ANALYSIS, R.string.analysis_tools, "ws wss websocket mqtt", Tone.VIOLET),
    COMPARE(R.string.compare_records, Glyph.Columns2, WorkspaceTab.ANALYSIS, R.string.compare, "报文对比 对照 比较 比对 请求差异 diff compare duibi requests responses differences", Tone.BLUE),

    BREAKPOINTS(R.string.breakpoint_rules, Glyph.CirclePause, WorkspaceTab.RULES, R.string.breakpoints,
        "等待队列 请求暂停 处理 待处理 放行 breakpoint duandian queue paused pending allow", Tone.ORANGE),
    QUICK(R.string.quick_edit, Glyph.SquarePen, WorkspaceTab.RULES, R.string.rewrite, "改请求 修改响应 rewrite gaibao request response", Tone.BLUE),
    SCRIPT(R.string.new_script, Glyph.FileCode2, WorkspaceTab.RULES, R.string.rewrite, "js javascript 脚本 插件 jiaoben plugin", Tone.VIOLET),
    REWRITES(R.string.rewrite_rules, Glyph.ListFilter, WorkspaceTab.RULES, R.string.rewrite, "按规则改写 替换 管理脚本 我的扩展 阻断请求 域名 屏蔽 放行 本次拦截 拦截规则 lanjie zuduan replace manage scripts extensions block domain allow rules", Tone.BLUE),
    ORDER(R.string.rewrite_order, Glyph.ArrowUpDown, WorkspaceTab.RULES, R.string.rewrite, "优先级 顺序 排序 冲突 priority conflicts"),

    REPEATER(R.string.repeater_title, Glyph.Repeat2, WorkspaceTab.REPEATER, R.string.request_tools,
        "重发 重放 独立重放 编辑请求 重试 多标签 原文 发送历史 repeater replay resend chongfa chongfang edit retry tabs raw send history", Tone.ORANGE),
    REPLAY_HISTORY(R.string.send_history, Glyph.History, WorkspaceTab.TOOLS, R.string.request_tools, "独立重放 重发器 发送历史 replay chongfang repeater", Tone.GREEN),
    WEAK(R.string.network_simulation, Glyph.Gauge, WorkspaceTab.TOOLS, R.string.plugin_shortcuts,
        "模拟弱网 慢网络 限速 抖动 丢包 延迟 ruowang slow network limit jitter loss delay", Tone.ORANGE),
    MOCK(R.string.local_mock, Glyph.FlaskConical, WorkspaceTab.TOOLS, R.string.plugin_shortcuts, "拦截 返回 本地应答 模拟响应 503 block return response", Tone.VIOLET),
    CHECKS(R.string.passive_checks, Glyph.ShieldCheck, WorkspaceTab.TOOLS, R.string.plugin_shortcuts, "安全 cookie 被动安全检查 漏报 风险 安全检查 security risk cookie", Tone.GREEN),
    JSON(R.string.json_toolbox, Glyph.Braces, WorkspaceTab.TOOLS, R.string.plugin_shortcuts, "json 数据 提取字段 格式化 extract fields format", Tone.VIOLET),
    DECODER(R.string.codec, Glyph.Binary, WorkspaceTab.TOOLS, R.string.records_and_data,
        "智能解码 base64 url gzip json 格式化 转换 编码 decode code bianjiema smart decode encode format convert", Tone.BLUE),
    REMOTE(R.string.remote_access_ai, Glyph.Network, WorkspaceTab.TOOLS, R.string.records_and_data,
        "电脑 网页 配对 设备 远程 采集控制 待命 待机 保活 环境检查 本地 VPN 授权 Root 电池 USB ADB 局域网 Wi-Fi HTTPS Web AI MCP computer browser pair device control standby battery environment checks permission", Tone.BLUE),
    PROTOBUF(R.string.protobuf_types, Glyph.Database, WorkspaceTab.TOOLS, R.string.records_and_data,
        "grpc grpc-web protobuf proto protoset schema 描述符 导入类型 服务 方法 消息 字段 descriptors import service method fields", Tone.BLUE),
    LIBRARY(R.string.plugin_library, Glyph.PackagePlus, WorkspaceTab.TOOLS, R.string.plugin_library, "扩展中心 安装插件 chajian plugin extension install", Tone.VIOLET),
    INSTALLED(R.string.my_plugins, Glyph.Puzzle, WorkspaceTab.TOOLS, R.string.installed, "扩展中心 管理插件 设置与范围 我的扩展 manage scope settings", Tone.BLUE),
    IMPORT_PLUGIN(R.string.import_plugin, Glyph.Package, WorkspaceTab.TOOLS, R.string.import_plugin, "axplugin 本地插件 安装包 local package"),
    PLUGIN_TOOLS(R.string.plugin_tools, Glyph.LayoutGrid, WorkspaceTab.TOOLS, R.string.toolbox, "独立工具 会话分析 会话导出 standalone session analysis export"),
    OPEN_SOURCE(R.string.open_source_licenses, Glyph.FileText, WorkspaceTab.TOOLS, R.string.more_options,
        "第三方开源组件 开源库 开源协议 第三方库 第三方依赖 版权 许可证 关于 open source opensource licenses notices credits libraries dependencies copyright about"),

    IMPORT(R.string.import_records, Glyph.FileInput, WorkspaceTab.HISTORY, R.string.label_import, "离线 har json axcap http 明文 会话 导入文件 daoru offline session file", Tone.GREEN),
    EXPORT(R.string.export_records, Glyph.Share, WorkspaceTab.HISTORY, R.string.export_session, "分享 保存 导出har 导出json axcap daochu share save", Tone.GREEN),
    HISTORY(R.string.history, Glyph.History, WorkspaceTab.HISTORY, 0, "存档 自动保存 回看 本机 旧记录 会话管理 已导入 archive autosave local past sessions imported");

    val title get() = uiText(titleRes)
    private val group get() = if (groupRes == 0) "" else uiText(groupRes)

    val location get() = section.title + if (group.isEmpty()) "" else " · $group"
}

private val fillers = Regex("我想|我要|如何|怎么|哪里|在哪|找一下|设置一下|[？?]")
private val spaces = Regex("\\s+")

internal fun findFeatures(query: String): List<Feature> {
    val words = query.lowercase().replace(fillers, "").trim().split(spaces)
    fun score(feature: Feature): Int {
        val title = feature.title.lowercase()
        val aliases = feature.aliases.lowercase()
        var total = 0
        for (word in words) total += when {
            title == word -> 20
            word in title -> 10
            word in aliases -> 4
            word in feature.location.lowercase() -> 1
            else -> return 0
        }
        return total
    }
    return Feature.entries.map { it to score(it) }.filter { it.second > 0 }
        .sortedByDescending { it.second }.map { it.first }
}

private val pluginShortcuts = listOf(Feature.WEAK, Feature.MOCK, Feature.CHECKS, Feature.JSON)

private fun PluginManager.available(feature: Feature) = when (feature) {
    Feature.WEAK -> items.any { it.pkg.id == "dev.axiomcap.weak-network" }
    Feature.MOCK -> items.any { it.pkg.id == "dev.axiomcap.local-mock" }
    Feature.JSON -> items.any { it.pkg.id == "dev.axiomcap.json" }
    Feature.CHECKS -> items.any { "passive" in it.pkg.kinds }
    Feature.PLUGIN_TOOLS -> tools.isNotEmpty()
    else -> true
}

@Composable
internal fun Toolbox(app: CapApp, open: (Feature) -> Unit) {
    val shortcuts = pluginShortcuts.filter(app.plugins::available)
    val tools = app.plugins.tools
    Scroll {
        Section(uiText(R.string.request_tools))
        GroupCard {
            FeatureGrid(listOf(Feature.REPLAY_HISTORY, Feature.QUICK, Feature.SCRIPT, Feature.COMPARE), open)
        }
        Section(uiText(R.string.records_and_data))
        GroupCard {
            FeatureGrid(listOf(Feature.DECODER, Feature.DIAGNOSIS, Feature.IMPORT, Feature.EXPORT), open)
            DividerLine()
            Setting(Feature.PROTOBUF.title, Glyph.Database, app.protoLibrary.activeName.ifEmpty { uiText(R.string.import_types) }) {
                open(Feature.PROTOBUF)
            }
            DividerLine()
            Setting(Feature.REMOTE.title, Feature.REMOTE.icon, app.remote.label) { open(Feature.REMOTE) }
        }
        if (shortcuts.isNotEmpty()) {
            Section(uiText(R.string.plugin_shortcuts))
            GroupCard { FeatureGrid(shortcuts, open) }
        }
        if (tools.isNotEmpty()) {
            Gap(10)
            GroupCard {
                Setting(uiText(R.string.plugin_tools), Glyph.Puzzle, uiText(R.string.item_count, tools.size)) { open(Feature.PLUGIN_TOOLS) }
            }
        }
    }
}

@Composable
private fun FeatureGrid(items: List<Feature>, open: (Feature) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(6.dp)) {
        val columns = if (maxWidth / LocalDensity.current.fontScale < 268.dp) 2 else 4
        Column {
            items.chunked(columns).forEach { group ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    group.forEach { feature ->
                        Column(
                            Modifier.weight(1f).clip(Soft)
                                .clickable(role = Role.Button) { open(feature) }.padding(vertical = 10.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Symbol(feature.icon, feature.tone, 45)
                            Gap(7)
                            Label(
                                if (feature == Feature.JSON) uiText(R.string.json_tools) else feature.title,
                                size = 13, color = Body, align = TextAlign.Center, weight = FontWeight.Medium,
                            )
                        }
                    }
                    repeat(columns - group.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
internal fun FindFeature(app: CapApp, close: () -> Unit, open: (Feature) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val recent = app.recentFeatures.filter(app.plugins::available)
    val results = remember(query, app.plugins.items) { findFeatures(query).filter(app.plugins::available) }
    Page(uiText(R.string.find_a_feature), close) {
        Gap(12)
        Search(
            query, uiText(R.string.search_certificates_edits_replay), Modifier.fillMaxWidth().gutter().focusRequester(focus),
            description = uiText(R.string.search_features), submit = { if (query.isNotBlank()) results.firstOrNull()?.let(open) },
        ) { query = it }
        Gap(8)
        LaunchedEffect(Unit) { focus.requestFocus() }
        key(query) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
                fun LazyListScope.group(title: String, choices: List<Feature>) {
                    item { Section(title) { Tag(choices.size.toString()) } }
                    items(choices, key = { it.name }) { feature ->
                        Box(Modifier.padding(horizontal = 4.dp)) {
                            Setting(feature.title, feature.icon, subtitle = feature.location, tone = feature.tone) { open(feature) }
                        }
                        DividerLine()
                    }
                }
                when {
                    query.isBlank() -> {
                        if (recent.isNotEmpty()) item {
                            Section(uiText(R.string.recently_used))
                            GroupCard { FeatureGrid(recent, open) }
                        }
                        item {
                            Section(uiText(R.string.popular_searches))
                            HLine(Modifier.horizontalScroll(rememberScrollState()).gutter(), 8) {
                                listOf(uiText(R.string.replay), uiText(R.string.features_certificate), uiText(R.string.label_import), uiText(R.string.features_slow_requests), uiText(R.string.scripts)).forEach { term ->
                                    Act(term, Modifier.widthIn(min = if (term.length == 2) 54.dp else 67.dp),
                                        Style.Alt, height = 40, size = 13) { query = term }
                                }
                            }
                            Gap(14)
                        }
                        WorkspaceTab.entries.forEach { tab -> group(tab.title, results.filter { it.section == tab }) }
                    }
                    results.isEmpty() -> item {
                        Empty(Glyph.SearchX, uiText(R.string.no_matching_features), uiText(R.string.try_certificate_slow_requests_replay_or)) {
                            Link(uiText(R.string.view_all_features), Active) { query = "" }
                        }
                    }
                    else -> group(uiText(R.string.matches), results)
                }
            }
        }
    }
}
