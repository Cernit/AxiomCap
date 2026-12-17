package dev.axiomcap

import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable

enum class AnalysisTool(val fullPage: Boolean = true) {
    MENU(false),
    SEARCH(false),
    SITES,
    COMPARE,
    DRAFTS,
    DECODER,
    REWRITE,
    SCRIPTS,
    PLUGINS,
    PLUGIN_TOOLS,
}

@Composable
fun AnalysisLink(open: () -> Unit) = Link("分析", icon = Glyph.LayoutGrid, click = open)

@Composable
fun Analysis(app: CapApp, tool: AnalysisTool, select: (AnalysisTool?) -> Unit) {
    fun close() = select(null)
    when (tool) {
        AnalysisTool.MENU ->
            Sheet("会话分析", ::close) {
                InfoRow("全文搜索", "头部、正文与消息", icon = Glyph.Search) { select(AnalysisTool.SEARCH) }
                InfoRow("站点地图", "按站点和接口汇总", icon = Glyph.LayoutGrid) { select(AnalysisTool.SITES) }
                InfoRow("记录对比", "选择两条 HTTP 记录", icon = Glyph.Compare) { select(AnalysisTool.COMPARE) }
                InfoRow("重放草稿", "${app.replayDrafts.size} 份", icon = Glyph.Pencil) { select(AnalysisTool.DRAFTS) }
                InfoRow("编解码", "文本与二进制转换", icon = Glyph.Code) { select(AnalysisTool.DECODER) }
                InfoRow("快速改包", "按条件修改请求和响应", icon = Glyph.Pencil) { select(AnalysisTool.REWRITE) }
                InfoRow("JavaScript 脚本", "编辑与离线试跑", icon = Glyph.Code) { select(AnalysisTool.SCRIPTS) }
                InfoRow("插件", "管理与安装", icon = Glyph.Package) { select(AnalysisTool.PLUGINS) }
                if (app.plugins.tools.isNotEmpty())
                    InfoRow("插件工具", "${app.plugins.tools.size} 项", icon = Glyph.LayoutGrid) { select(AnalysisTool.PLUGIN_TOOLS) }
                Gap(6)
                Note("长按列表中的记录可添加颜色标记和备注。")
            }
        AnalysisTool.SEARCH ->
            TextSearchSheet(app.viewedSession, app.filter.text, ::close) {
                app.filter = app.filter.copy(text = it)
                close()
            }
        AnalysisTool.PLUGINS, AnalysisTool.PLUGIN_TOOLS ->
            Surface { PluginsPage(app, tool == AnalysisTool.PLUGIN_TOOLS, ::close) }
        AnalysisTool.SITES -> Surface { SiteMapPage(app, ::close) }
        AnalysisTool.COMPARE -> Surface { RecordComparer(app, null, ::close) }
        AnalysisTool.DRAFTS -> Surface { ReplayDraftPage(app, ::close) }
        AnalysisTool.DECODER -> Surface { DecoderPage(null, ::close) }
        AnalysisTool.REWRITE -> Surface { ScriptPage(app, startQuick = true, close = ::close) }
        AnalysisTool.SCRIPTS -> Surface { ScriptPage(app, close = ::close) }
    }
}
