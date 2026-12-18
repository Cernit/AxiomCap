package dev.axiomcap

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

private enum class ExtensionTab(val title: String) {
    MINE("我的扩展"), ORDER("改写顺序"), LIBRARY("插件库"), TOOLS("工具")
}

@Composable
internal fun ExtensionCenter(
    app: CapApp,
    record: Json? = null,
    response: Boolean = true,
    startQuick: Boolean = false,
    startTools: Boolean = false,
    startLibrary: Boolean = false,
    close: () -> Unit,
) {
    val manager = app.plugins
    var tab by rememberSaveable { mutableStateOf(if (startLibrary) ExtensionTab.LIBRARY else if (startTools) ExtensionTab.TOOLS else ExtensionTab.MINE) }
    var stage by rememberSaveable { mutableStateOf<RewriteStage?>(null) }
    var creating by rememberSaveable { mutableStateOf(false) }
    var direct by rememberSaveable { mutableStateOf(startQuick && app.scripts.size < MAX_SCRIPTS) }
    var testing by rememberSaveable { mutableStateOf(record != null && !startQuick) }
    var focus by rememberSaveable { mutableStateOf("") }
    var selected by rememberSaveable { mutableStateOf("") }
    var sources by rememberSaveable { mutableStateOf(false) }
    var tool by rememberSaveable { mutableStateOf("") }
    var candidate by remember { mutableStateOf<PluginCandidate?>(null) }
    var enabling by remember { mutableStateOf("") }
    var importing by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            importing = true
            app.work {
                try {
                    candidate = withContext(Dispatchers.IO) {
                        val bytes = app.contentResolver.openInputStream(uri)?.use { it.boundedBytes() }
                        inspectPlugin(bytes ?: error("无法读取插件包"))
                    }
                } finally {
                    importing = false
                }
            }
        }
    }
    fun importPlugin() {
        creating = false
        if (!manager.busy && !importing) picker.launch(arrayOf("*/*"))
    }
    fun newScript(mode: String) {
        creating = false
        if (app.scripts.size >= MAX_SCRIPTS) app.message = "改包和脚本已达 $MAX_SCRIPTS 项，请先删除不需要的项目"
        else selected = mode
    }
    fun toggle(script: UserScript, on: Boolean) {
        if (!app.busy) app.updateScripts(app.scripts.map { if (it.id == script.id) it.copy(enabled = on) else it })
    }
    fun togglePlugin(plugin: AppPlugin) {
        if (plugin.enabled) manager.change(plugin.pkg, "disable") else enabling = plugin.extensionKey
    }
    fun open(key: String) {
        focus = key
        selected = key
    }
    fun showMine() {
        if (direct || selected in listOf("js", "quick", "rules")) focus = app.scripts.lastOrNull()?.extensionKey.orEmpty()
        direct = false
        testing = false
        selected = ""
        tab = ExtensionTab.MINE
    }
    fun showOrder(phase: RewriteStage, key: String) {
        selected = ""
        focus = key
        stage = phase
        tab = ExtensionTab.ORDER
    }
    val script = when (if (direct) "quick" else selected) {
        "quick" -> packetDraft(record, response)
        "rules" -> UserScript.draft(record, response).copy(source = "", changes = listOf(Rewrite()))
        "js" -> UserScript.draft(record, response)
        else -> app.scripts.find { it.extensionKey == selected }
    }
    val detail = manager.items.find { it.extensionKey == selected }
    val currentTool = manager.tools.find { it.key == tool }
    val preview = candidate
    val plan = app.rewritePlan
    when {
        currentTool != null -> PluginActionPage(app, currentTool) { tool = "" }
        preview != null -> {
            val export = if (script != null) rememberPluginWriter(app, "application/octet-stream") { preview.data } else null
            InstallPreview(manager, preview, export, { candidate = null }) {
                candidate = null
                sources = false
                showMine()
                open("plugin:${preview.pkg.id}")
            }
        }
        sources -> PluginSources(app, { sources = false }) { candidate = it }
        detail != null -> key(detail.pkg.digest) {
            PluginDetail(app, detail, { togglePlugin(detail) }, ::showOrder) { selected = "" }
        }
        script != null -> {
            fun cancel() { if (direct) close() else selected = "" }
            if (script.plugin != null) PacketEditor(app, script, record?.str("ID"), ::cancel, ::showMine)
            else ScriptEditor(app, script, record?.str("ID").orEmpty(), ::cancel, ::showMine) { candidate = it }
        }
        testing && record != null -> Page("用脚本试跑", close) {
            Scroll {
                InfoRow("试跑记录 " + app.number(record), record.title(), mono = true)
                if (app.rows.none { it.str("ID") == record.str("ID") })
                    Note("记录已移出内存，请在编辑器中重新选择试跑数据。", true)
                else Note("使用原始报文的副本试跑，不会发送请求。")
                CreateActions(::newScript)
                if (app.scripts.isNotEmpty()) Section("使用已有改写")
                app.scripts.forEach { item ->
                    InfoRow(item.name, item.phase) { open(item.extensionKey) }
                }
            }
        }
        else -> Page("扩展中心", close, action = {
            if (tab == ExtensionTab.LIBRARY) Link("导入", icon = Glyph.Import, click = ::importPlugin)
            else Link("新建", icon = Glyph.Plus) { creating = true }
        }) {
            Tabs(ExtensionTab.entries.map { it.title }, tab.ordinal) { tab = ExtensionTab.entries[it] }
            if (manager.busy || importing) LinearProgressIndicator(Modifier.fillMaxWidth())
            when (tab) {
                ExtensionTab.MINE -> MyExtensions(app, focus, ::open, ::showOrder,
                    { if (it.enabled) toggle(it, false) else enabling = it.extensionKey },
                    ::togglePlugin, ::newScript, { tab = ExtensionTab.LIBRARY })
                ExtensionTab.ORDER -> RewriteOrderView(app, stage, focus, { stage = it }, ::open)
                ExtensionTab.LIBRARY -> PluginLibrary(app, { sources = true }, if (startLibrary) "passive" else null) { candidate = it }
                ExtensionTab.TOOLS -> PluginTools(app) { tool = it.key }
            }
        }
    }
    if (creating) Sheet("新建扩展", { creating = false }) {
        CreateActions(::newScript)
        InfoRow("导入插件", ".axplugin 文件", icon = Glyph.Import, click = ::importPlugin)
    }
    app.scripts.find { it.extensionKey == enabling }?.let { item ->
        val visual = item.plugin != null || item.quick
        Confirm(
            if (visual) "启用改包？" else "启用脚本？",
            if (visual) "将自动修改匹配的 HTTP 报文。对当前及以后的可控抓包生效，直到停用。"
            else "脚本可以读取地址与正文，改写匹配的 HTTP 报文。仅使用你信任的代码。对当前及以后的可控抓包生效，直到停用。",
            "确认启用", { enabling = "" },
            preview = {
                Label(item.name, bold = true)
                Label(item.phase + " · " + item.scope, color = Body)
                if (item.plugin != null) Label(item.plugin.summary, color = Body)
                if (item.quick) Label(item.changes.joinToString(" → ") { it.kind.title }, color = Body)
                EnableWarnings(plan, item.extensionKey)
            },
        ) { toggle(item, true) }
    }
    manager.items.find { it.extensionKey == enabling }?.let { p ->
        if (p.pkg.shapesNetwork) NetworkConfirmation(app, p) { enabling = "" }
        else Confirm(
            "启用插件？", "请核对权限和范围。正文和地址可能包含敏感信息，请仅启用你信任的代码。",
            "确认启用", { enabling = "" },
            preview = {
                PluginIdentity(p.pkg, Modifier.fillMaxWidth())
                EnableWarnings(plan, p.extensionKey)
                Column { PluginGrants(p.pkg, p.scope.scopeTitle()) }
            },
        ) { manager.change(p.pkg, "enable") }
    }
}

@Composable
private fun CreateActions(create: (String) -> Unit) {
    InfoRow("快速改包", "直接编辑请求和响应", icon = Glyph.Pencil) { create("quick") }
    InfoRow("按规则改写", "替换文本、改 JSON", icon = Glyph.ListFilter) { create("rules") }
    InfoRow("新建脚本", "编写或导入 JavaScript", icon = Glyph.Code) { create("js") }
}

@Composable
private fun EnableWarnings(plan: RewritePlan, key: String) {
    for (stage in RewriteStage.entries) plan.warning(stage, key, enabling = true)?.let {
        Label("$it。可在「改写顺序」调整。", color = Gold)
    }
}

@Composable
private fun MyExtensions(
    app: CapApp, focus: String, select: (String) -> Unit, order: (RewriteStage, String) -> Unit,
    toggle: (UserScript) -> Unit, togglePlugin: (AppPlugin) -> Unit,
    create: (String) -> Unit, library: () -> Unit,
) {
    val plugins = app.plugins.items
    val count = app.scripts.size + plugins.size
    val controls = app.targetBackend("debug").controlsTraffic
    val plan = app.rewritePlan
    Scroll {
        if (count == 0) {
            Section("还没有扩展")
            CreateActions(create)
            InfoRow("浏览插件库", "安装现成的工具", icon = Glyph.Package, click = library)
            Note("新建或安装后默认关闭，你可以先试跑或查看源码。")
            return@Scroll
        }
        Section("全部", "已启用 ${app.enabledExtensionCount} / $count")
        if (app.scripts.size >= MAX_SCRIPTS) Note("改包和脚本已达 $MAX_SCRIPTS 项，删除后可继续新建。", true)
        if (!controls && plan.stages.values.any { it.isNotEmpty() })
            Note("eBPF 旁路只读，自动改写仅在本地 VPN 或 Root 透明代理抓包时生效。", true)
        app.scripts.forEach { item ->
            ExtensionRow(item.extensionKey, item.name, item.enabled, !app.busy, plan, focus, select, order, { toggle(item) }) {
                HLine(space = 12) {
                    Box(Modifier.size(42.dp).clip(Soft).background(if (item.enabled) Wash else Base), Alignment.Center) {
                        IconLine(when {
                            item.plugin != null -> Glyph.Pencil
                            item.quick -> Glyph.ListFilter
                            else -> Glyph.Code
                        }, if (item.enabled) Active else Body)
                    }
                    Column(Modifier.weight(1f)) {
                        Label(item.name, size = 16, bold = true, lines = 2)
                        Gap(4)
                        Label("${item.kindTitle} · ${item.phase}", size = 13, color = if (item.enabled) Active else Muted)
                    }
                }
            }
        }
        plugins.forEach { item ->
            ExtensionRow(item.extensionKey, item.pkg.name, item.enabled, !app.plugins.busy, plan, focus, select, order,
                { togglePlugin(item) }) {
                PluginIdentity(item.pkg, Modifier.fillMaxWidth(), item.enabled)
            }
        }
    }
}

// A saved item or a conflicting rule can be well below the fold.
@Composable
private fun Modifier.rowAnchor(target: Boolean): Modifier {
    if (!target) return this
    val anchor = remember { BringIntoViewRequester() }
    LaunchedEffect(anchor) {
        withFrameNanos { }
        anchor.bringIntoView()
    }
    return bringIntoViewRequester(anchor)
}

@Composable
private fun ExtensionRow(
    key: String, name: String, enabled: Boolean, available: Boolean, plan: RewritePlan,
    focus: String, select: (String) -> Unit, order: (RewriteStage, String) -> Unit, toggle: () -> Unit, identity: @Composable () -> Unit,
) {
    HLine(Modifier.rowAnchor(key == focus).fillMaxWidth().clickable { select(key) }.gutter().padding(vertical = 12.dp)) {
        Column(Modifier.weight(1f)) {
            identity()
            val entry = plan.stages.values.firstNotNullOfOrNull { rows -> rows.find { it.key == key } }
            if (entry != null) Label(entry.scope.title, Modifier.padding(start = 54.dp, top = 4.dp), 13, Muted, lines = 3)
        }
        Toggle(enabled, "启用 $name", available) { toggle() }
    }
    RewriteWarnings(plan, key, order)
    DividerLine()
}

@Composable
internal fun RewriteWarnings(plan: RewritePlan, key: String, order: (RewriteStage, String) -> Unit) {
    for (stage in RewriteStage.entries) plan.warning(stage, key)?.let { text ->
        HLine(Modifier.fillMaxWidth().background(Amber).clickable { order(stage, key) }.gutter().heightIn(min = 48.dp)
            .padding(vertical = 8.dp)) {
            IconLine(Glyph.TriangleAlert, Gold, 17)
            Label(text, Modifier.weight(1f), 13, Gold)
            Label("调整", size = 14, color = Gold, bold = true)
            IconLine(Glyph.ChevronRight, Gold, 16)
        }
    }
}

@Composable
private fun RewriteOrderView(
    app: CapApp, selected: RewriteStage?, focus: String, choose: (RewriteStage) -> Unit, open: (String) -> Unit,
) {
    val plan = app.rewritePlan
    val stage = selected ?: plan.stages.maxBy { it.value.size }.key
    val items = plan.stages.getValue(stage)
    val canMove = !app.busy && !app.plugins.busy
    Box(Modifier.gutter().padding(top = 16.dp, bottom = 6.dp)) {
        Segments(RewriteStage.entries.map { "${it.title}  ${plan.stages.getValue(it).size}" }, stage.ordinal) {
            choose(RewriteStage.entries[it])
        }
    }
    val scroll = rememberScrollState()
    LaunchedEffect(stage) { scroll.scrollTo(0) }
    Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(bottom = 16.dp)) {
        Note("从上到下，只执行第一条已启用且匹配的改写。手动断点优先。")
        if (items.isEmpty()) Note("还没有${stage.title}改写。新建改包、脚本或安装改写插件后会显示在这里。")
        items.forEachIndexed { index, item ->
            HLine(Modifier.rowAnchor(item.key == focus).fillMaxWidth().clickable { open(item.key) }.padding(start = 20.dp, end = 8.dp)
                .padding(vertical = 12.dp), 2) {
                Label("${index + 1}", Modifier.width(30.dp), 15, if (item.enabled) Active else Muted, bold = true)
                Column(Modifier.weight(1f)) {
                    Label(item.name, size = 16, bold = true, lines = 2)
                    Gap(3)
                    Label(item.kind + if (item.enabled) " · 已启用" else " · 已停用",
                        size = 13, color = if (item.enabled) Active else Muted)
                    Label(item.scope.title, size = 13, color = Muted)
                    plan.warning(stage, item.key)?.let { Label(it, size = 13, color = Gold) }
                }
                if (items.size > 1) {
                    TinyButton(Glyph.ArrowUp, "上移 ${item.name}", Body, 44, 19, canMove && index > 0) {
                        app.moveRewrite(stage, item.key, -1)
                    }
                    TinyButton(Glyph.ArrowDown, "下移 ${item.name}", Body, 44, 19, canMove && index < items.lastIndex) {
                        app.moveRewrite(stage, item.key, 1)
                    }
                }
            }
            DividerLine()
        }
        if (items.size > 1) Note("顺序调整后立即生效。即使首项未修改报文或执行失败，也不会继续尝试下一项。")
    }
}
