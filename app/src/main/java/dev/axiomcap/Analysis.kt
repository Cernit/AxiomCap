package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

enum class AnalysisTool(val fullPage: Boolean = true) {
    MENU(false),
    OPTIONS(false),
    SEARCH(false),
    SITES,
    CHECKS,
    RECORDINGS,
    DIAGNOSIS,
    SCOPE,
    MESSAGES,
    TIMELINE,
    SELECT,
    EXPORT_HAR(false),
    COMPARE,
    DRAFTS,
    DECODER,
    REWRITE,
    EXTENSIONS,
    PLUGIN_TOOLS,
}

@Composable
fun AnalysisLink(open: () -> Unit) = Link("分析", icon = Glyph.LayoutGrid, click = open)

private data class ToolEntry(val tool: AnalysisTool, val icon: Glyph, val title: String, val hint: String)

@Composable
private fun AnalysisMenu(app: CapApp, select: (AnalysisTool?) -> Unit) {
    val rules = app.analysisSettings.scope.active.size
    val drafts = app.replayDrafts.size
    val tools = listOf(
        ToolEntry(AnalysisTool.SEARCH, Glyph.Search, "全文搜索", "头部、正文和消息"),
        ToolEntry(AnalysisTool.DIAGNOSIS, Glyph.Activity, "抓包诊断", "连接、解析与缺失原因"),
        ToolEntry(AnalysisTool.CHECKS, Glyph.ShieldCheck, "被动检查", "插件发现与证据"),
        ToolEntry(AnalysisTool.SCOPE, Glyph.ListFilter, "目标范围", if (rules > 0) "已启用 $rules 条规则" else "设置主机和路径"),
        ToolEntry(AnalysisTool.SITES, Glyph.LayoutGrid, "站点地图", "站点、目录和接口"),
        ToolEntry(AnalysisTool.TIMELINE, Glyph.Activity, "请求时间线", "瀑布图和耗时排行"),
        ToolEntry(AnalysisTool.MESSAGES, Glyph.History, "消息历史", "WebSocket 和 MQTT"),
        ToolEntry(AnalysisTool.COMPARE, Glyph.Compare, "记录对比", "对照两条 HTTP 记录"),
        ToolEntry(AnalysisTool.SELECT, Glyph.CheckCheck, "多选记录", "标记、对比或导出"),
        ToolEntry(AnalysisTool.EXPORT_HAR, Glyph.Upload, "导出 HAR", "列表中的 HTTP 请求"),
        ToolEntry(AnalysisTool.DRAFTS, Glyph.Pencil, "重放草稿", "$drafts 份副本 · 发送历史"),
        ToolEntry(AnalysisTool.DECODER, Glyph.Code, "编解码", "智能解码和转换"),
        ToolEntry(AnalysisTool.REWRITE, Glyph.Settings, "快速改包", "修改请求和响应"),
        ToolEntry(AnalysisTool.EXTENSIONS, Glyph.Package, "扩展中心", "改包、脚本和插件"),
    )
    Sheet("会话分析", { select(null) }) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val cols = if (maxWidth / LocalDensity.current.fontScale >= 300.dp) 2 else 1
            Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
                tools.chunked(cols).forEachIndexed { i, row ->
                    if (i > 0) Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp).height(1.dp).background(Hair))
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                        row.forEach { entry ->
                            Column(Modifier.weight(1f).fillMaxHeight()
                                .clickable(role = Role.Button) { select(entry.tool) }
                                .padding(horizontal = 10.dp, vertical = 13.dp)) {
                                HLine(space = 8) {
                                    IconLine(entry.icon, Body, 18)
                                    Label(entry.title, size = 16, bold = true)
                                }
                                Gap(4)
                                Label(entry.hint, color = Muted, size = 13)
                            }
                        }
                    }
                }
            }
        }
        if (app.plugins.tools.isNotEmpty())
            InfoRow("插件工具", "${app.plugins.tools.size} 项", icon = Glyph.LayoutGrid) { select(AnalysisTool.PLUGIN_TOOLS) }
        Note("长按列表中的记录可添加颜色标记和备注。")
    }
}

@Composable
fun Analysis(app: CapApp, tool: AnalysisTool, select: (AnalysisTool?) -> Unit) {
    fun close() = select(null)
    when (tool) {
        AnalysisTool.MENU -> AnalysisMenu(app, select)
        AnalysisTool.OPTIONS -> CaptureOptions(app, ::close)
        AnalysisTool.SELECT -> Surface { SelectRecords(app, ::close) }
        AnalysisTool.SEARCH ->
            TextSearchSheet(app.viewedSession, app.filter.text, ::close) {
                app.filter = app.filter.copy(text = it, paused = false)
                close()
            }
        AnalysisTool.EXTENSIONS, AnalysisTool.PLUGIN_TOOLS, AnalysisTool.REWRITE ->
            Surface {
                ExtensionCenter(app, startTools = tool == AnalysisTool.PLUGIN_TOOLS,
                    startQuick = tool == AnalysisTool.REWRITE, close = ::close)
            }
        AnalysisTool.DIAGNOSIS -> Surface { DiagnosisPage(app, ::close) }
        AnalysisTool.RECORDINGS -> Surface { RecordingsPage(app, ::close) }
        AnalysisTool.CHECKS -> Surface { PassivePage(app, ::close) }
        AnalysisTool.SITES -> Surface { SiteMapPage(app, ::close) }
        AnalysisTool.MESSAGES -> Surface { MessageHistoryPage(app, ::close) }
        AnalysisTool.TIMELINE -> Surface { TimelinePage(app, ::close) }
        AnalysisTool.EXPORT_HAR -> HarExportSheet(app, app.viewedSession, ::close)
        AnalysisTool.SCOPE -> Surface {
            TargetScopePage(app, ::close) {
                app.filter = app.filter.copy(inScope = true, paused = false)
                if (app.category == 2) app.category = 0
                close()
            }
        }
        AnalysisTool.COMPARE -> Surface { RecordComparer(app, null, close = ::close) }
        AnalysisTool.DRAFTS -> Surface { ReplayDraftPage(app, ::close) }
        AnalysisTool.DECODER -> Surface { DecoderPage(null, ::close) }
    }
}
