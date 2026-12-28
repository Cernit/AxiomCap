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

enum class WorkspaceTab(val title: String, val icon: Glyph) {
    CAPTURE("抓包", Glyph.Activity),
    ANALYSIS("分析", Glyph.ChartNoAxesColumn),
    REPEATER("重发", Glyph.Repeat2),
    RULES("规则", Glyph.SlidersHorizontal),
    TOOLS("工具", Glyph.LayoutGrid),
    HISTORY("会话", Glyph.History);

    val inSession get() = this == CAPTURE || this == ANALYSIS || this == REPEATER
}

internal enum class RuleTab(val title: String) {
    BREAKPOINTS("断点"), REWRITES("改写"), INTERCEPT("本次拦截"), GUARD("日常防护"),
}

internal enum class ToolsTab(val title: String) {
    BOX("工具箱"), CATALOG("插件库"), INSTALLED("已安装"),
}

internal enum class AnalysisTab(val title: String) {
    SITES("接口"), DATA("数据"), COMPARE("对比"), OPERATIONS("操作"),
}

// The same destinations drive the toolbox, search results and shortcuts in other pages.
internal enum class Feature(
    val title: String, val icon: Glyph, val section: WorkspaceTab, private val group: String,
    val aliases: String, val tone: Tone = Tone.NEUTRAL,
) {
    HTTPS("HTTPS 解析", Glyph.LockKeyhole, WorkspaceTab.CAPTURE, "抓包设置",
        "证书 抓包证书 透传 ssl ca 证书安装 解密 zhengshu", Tone.GREEN),
    UNPIN("证书固定绕过", Glyph.ShieldCheck, WorkspaceTab.CAPTURE, "抓包设置",
        "ssl pinning 绕过证书固定 unpin zygisk magisk kernelsu", Tone.GREEN),
    SEARCH("全文搜索", Glyph.Search, WorkspaceTab.CAPTURE, "搜索记录",
        "快速搜索 查找 正文 域名 路径 状态码 搜记录 搜索请求 正则表达式"),
    SELECT("多选记录", Glyph.SquareCheckBig, WorkspaceTab.CAPTURE, "多选", "批量 标记 备注"),
    SCOPE("目标范围", Glyph.Scan, WorkspaceTab.CAPTURE, "筛选", "范围 主机 路径 域名 过滤 scope"),
    METHOD("抓包方式", Glyph.Network, WorkspaceTab.CAPTURE, "抓包设置",
        "本地 vpn 透明代理 root ebpf 旁路 ecapture 设备信息 采集方式"),
    GUIDE("抓包方式对比", Glyph.TableProperties, WorkspaceTab.CAPTURE, "抓包方式",
        "对比与建议 方式对比 怎么选 协议支持 转发范围 证书固定 HTTP/3 QUIC UDP IPv6"),
    OPTIONS("其他设置", Glyph.Settings2, WorkspaceTab.CAPTURE, "抓包设置",
        "抓包选项 悬浮控制 悬浮窗 磁贴 设置 记录存储 单次上限 大正文 速率图 紧凑列表"),
    TARGET("目标应用", Glyph.Smartphone, WorkspaceTab.CAPTURE, "开始前", "选择应用 包名 切换 目标 全部应用 指定应用 多选 排除应用 常用分组"),
    FILTER("筛选记录", Glyph.ListFilter, WorkspaceTab.CAPTURE, "筛选", "预设 保存预设 标记 备注 筛选 排序 打点"),
    NEW("新建会话", Glyph.Plus, WorkspaceTab.CAPTURE, "开始前", "新抓包 开始抓包 停止 选择目标 启动"),

    RANK("耗时排行", Glyph.ChartNoAxesGantt, WorkspaceTab.ANALYSIS, "分析工具",
        "慢请求 p50 p95 耗时分析 延迟 接口慢 耗时排名 慢接口 超时 slow manqingqiu", Tone.ORANGE),
    TIMELINE("请求时间线", Glyph.ChartGantt, WorkspaceTab.ANALYSIS, "分析工具", "时间轴 瀑布图 时间线", Tone.ORANGE),
    SITES("站点地图", Glyph.Network, WorkspaceTab.ANALYSIS, "接口", "域名 网址 接口 路径 目录 site map", Tone.BLUE),
    PRACTICE("分析练习", Glyph.BookOpen, WorkspaceTab.ANALYSIS, "", "练习 题目 内置示例 商城分析练习 商城练习 商城库存与重试 多协议与改包 NetLab", Tone.ORANGE),
    DATA("字段索引", Glyph.Braces, WorkspaceTab.ANALYSIS, "数据", "追踪 值追踪 查找参数 字段名 同值 字段检索", Tone.VIOLET),
    OPERATIONS("操作记录", Glyph.Flag, WorkspaceTab.ANALYSIS, "操作", "操作标记 操作对比 时间标记 分段查看", Tone.ORANGE),
    DIAGNOSIS("抓包诊断", Glyph.Stethoscope, WorkspaceTab.ANALYSIS, "分析工具", "没流量 抓不到 透传 失败 排查 证书 诊断", Tone.GREEN),
    MESSAGES("消息历史", Glyph.MessagesSquare, WorkspaceTab.ANALYSIS, "分析工具", "ws wss websocket mqtt", Tone.VIOLET),
    COMPARE("记录对比", Glyph.Columns2, WorkspaceTab.ANALYSIS, "对比", "报文对比 对照 比较 比对 请求差异 diff compare duibi", Tone.BLUE),

    BREAKPOINTS("断点规则", Glyph.CirclePause, WorkspaceTab.RULES, "断点",
        "等待队列 请求暂停 处理 待处理 放行 breakpoint duandian", Tone.ORANGE),
    QUICK("快速改包", Glyph.SquarePen, WorkspaceTab.RULES, "改写", "改请求 修改响应 rewrite gaibao", Tone.BLUE),
    SCRIPT("新建脚本", Glyph.FileCode2, WorkspaceTab.RULES, "改写", "js javascript 脚本 插件 jiaoben", Tone.VIOLET),
    REWRITES("改写规则", Glyph.ListFilter, WorkspaceTab.RULES, "改写", "按规则改写 替换 管理脚本 我的扩展", Tone.BLUE),
    ORDER("改写顺序", Glyph.ArrowUpDown, WorkspaceTab.RULES, "改写", "优先级 顺序 排序 冲突"),
    INTERCEPT("本次拦截", Glyph.ShieldBan, WorkspaceTab.RULES, "本次拦截", "阻断 域名 临时 屏蔽 放行 拦截规则 lanjie", Tone.ORANGE),
    GUARD("日常防护", Glyph.ShieldCheck, WorkspaceTab.RULES, "日常防护", "长期 常驻 防火墙 拦截 黑名单 保护 guard fanghu", Tone.GREEN),

    REPEATER("重发器", Glyph.Repeat2, WorkspaceTab.REPEATER, "请求调试",
        "重发 重放 独立重放 编辑请求 重试 多标签 原文 发送历史 repeater replay resend chongfa chongfang", Tone.ORANGE),
    REPLAY_HISTORY("发送历史", Glyph.History, WorkspaceTab.TOOLS, "请求调试", "独立重放 重发器 发送历史 replay chongfang", Tone.GREEN),
    WEAK("弱网模拟", Glyph.Gauge, WorkspaceTab.TOOLS, "插件快捷方式",
        "模拟弱网 慢网络 限速 抖动 丢包 延迟 ruowang slow network", Tone.ORANGE),
    MOCK("本地 Mock", Glyph.FlaskConical, WorkspaceTab.TOOLS, "插件快捷方式", "拦截 返回 本地应答 模拟响应 503", Tone.VIOLET),
    CHECKS("被动检查", Glyph.ShieldCheck, WorkspaceTab.TOOLS, "插件快捷方式", "安全 cookie 被动安全检查 漏报 风险 安全检查", Tone.GREEN),
    JSON("JSON 工具箱", Glyph.Braces, WorkspaceTab.TOOLS, "插件快捷方式", "json 数据 提取字段 格式化", Tone.VIOLET),
    DECODER("编解码", Glyph.Binary, WorkspaceTab.TOOLS, "记录与数据",
        "智能解码 base64 url gzip json 格式化 转换 编码 decode code bianjiema", Tone.BLUE),
    REMOTE("远程连接", Glyph.Network, WorkspaceTab.TOOLS, "记录与数据",
        "电脑 网页 配对 设备 远程 采集控制 待命 待机 保活 Root 电池 USB ADB 局域网 Wi-Fi HTTPS Web AI MCP", Tone.BLUE),
    PROTOBUF("Protobuf 类型库", Glyph.Database, WorkspaceTab.TOOLS, "记录与数据",
        "grpc grpc-web protobuf proto protoset schema 描述符 导入类型 服务 方法 消息 字段", Tone.BLUE),
    LIBRARY("插件库", Glyph.PackagePlus, WorkspaceTab.TOOLS, "插件库", "扩展中心 安装插件 订阅源 chajian plugin", Tone.VIOLET),
    INSTALLED("我的插件", Glyph.Puzzle, WorkspaceTab.TOOLS, "已安装", "扩展中心 管理插件 设置与范围 我的扩展", Tone.BLUE),
    IMPORT_PLUGIN("导入插件", Glyph.Package, WorkspaceTab.TOOLS, "导入插件", "axplugin 本地插件 安装包"),
    PLUGIN_TOOLS("插件工具", Glyph.LayoutGrid, WorkspaceTab.TOOLS, "工具箱", "独立工具 会话分析 会话导出"),
    OPEN_SOURCE("开源许可与致谢", Glyph.FileText, WorkspaceTab.TOOLS, "更多操作",
        "第三方开源组件 开源库 开源协议 第三方库 第三方依赖 版权 许可证 关于 open source opensource licenses notices credits"),

    IMPORT("导入记录", Glyph.FileInput, WorkspaceTab.HISTORY, "导入", "离线 har json axcap http 明文 会话 导入文件 daoru", Tone.GREEN),
    EXPORT("导出记录", Glyph.Share, WorkspaceTab.HISTORY, "会话导出", "分享 保存 导出har 导出json axcap daochu", Tone.GREEN),
    HISTORY("会话管理", Glyph.History, WorkspaceTab.HISTORY, "", "存档 自动保存 回看 本机 旧记录 历史会话 已导入");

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
        Section("请求调试")
        FeatureGrid(listOf(Feature.REPLAY_HISTORY, Feature.QUICK, Feature.SCRIPT, Feature.COMPARE), open)
        DividerLine(false)
        Section("记录与数据")
        FeatureGrid(listOf(Feature.DECODER, Feature.DIAGNOSIS, Feature.IMPORT, Feature.EXPORT), open)
        InfoRow(Feature.PROTOBUF.title, app.protoLibrary.activeName.ifEmpty { "导入类型" }, icon = Glyph.Database) {
            open(Feature.PROTOBUF)
        }
        InfoRow(Feature.REMOTE.title, app.remote.label, icon = Feature.REMOTE.icon) { open(Feature.REMOTE) }
        if (shortcuts.isNotEmpty()) {
            Section("插件快捷方式")
            FeatureGrid(shortcuts, open)
        }
        if (tools.isNotEmpty()) {
            InfoRow("插件工具", "${tools.size} 项", icon = Glyph.Puzzle) { open(Feature.PLUGIN_TOOLS) }
        }
    }
}

@Composable
private fun FeatureGrid(items: List<Feature>, open: (Feature) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
        val columns = if (maxWidth / LocalDensity.current.fontScale < 268.dp) 2 else 4
        Column {
            items.chunked(columns).forEach { group ->
                HLine(Modifier.fillMaxWidth().padding(top = 9.dp, bottom = 20.dp), 4) {
                    group.forEach { feature ->
                        Column(
                            Modifier.weight(1f).clip(Soft)
                                .clickable(role = Role.Button) { open(feature) }.padding(vertical = 3.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Symbol(feature.icon, feature.tone, 45)
                            Gap(7)
                            Label(
                                if (feature == Feature.JSON) "JSON 工具" else feature.title,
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
    Page("找功能", close) {
        Gap(12)
        Search(
            query, "搜索证书、改包、重放等功能", Modifier.fillMaxWidth().gutter().focusRequester(focus),
            description = "搜索功能", submit = { if (query.isNotBlank()) results.firstOrNull()?.let(open) },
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
                            Section("最近使用")
                            FeatureGrid(recent, open)
                        }
                        item {
                            Section("常用搜索")
                            HLine(Modifier.horizontalScroll(rememberScrollState()).gutter(), 8) {
                                listOf("重放", "证书", "导入", "慢请求", "脚本").forEach { term ->
                                    Act(term, Modifier.widthIn(min = if (term.length == 2) 54.dp else 67.dp),
                                        Style.Alt, height = 40, size = 13) { query = term }
                                }
                            }
                            Gap(14)
                        }
                        WorkspaceTab.entries.forEach { tab -> group(tab.title, results.filter { it.section == tab }) }
                    }
                    results.isEmpty() -> item {
                        Empty(Glyph.SearchX, "未找到相关功能", "可以搜“证书”“慢请求”“重放”或“脚本”。") {
                            Link("查看全部功能", Active) { query = "" }
                        }
                    }
                    else -> group("匹配功能", results)
                }
            }
        }
    }
}
