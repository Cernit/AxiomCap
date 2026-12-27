package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONTokener

@Composable
internal fun PluginFields(fields: List<Json>, values: Json, change: (Json) -> Unit) {
    fields.forEach { field ->
        field.optJSONObject("visibleWhen")?.let { condition ->
            val source = condition.str("field")
            val selected = values.opt(source) ?: fields.firstOrNull { it.str("id") == source }?.opt("default")
            if (selected !in condition.getJSONArray("values").pluginStrings()) return@forEach
        }
        val id = field.str("id")
        val title = field.str("title")
        val value = values.opt(id) ?: field.get("default")
        fun update(v: Any) = change(values.copy().put(id, v))
        when (field.str("type")) {
            "integer" -> {
                val max = field.getInt("max")
                HLine(Modifier.fillMaxWidth().gutter().padding(vertical = 5.dp)) {
                    Column(Modifier.weight(1f)) {
                        Label(title, size = 15)
                        Label("0 至 $max", size = 13, color = Muted)
                    }
                    Entry(value.toString().takeUnless { it == "0" }.orEmpty(), Modifier.width(115.dp), "0",
                        description = title, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)) {
                        if (it.isEmpty()) update(0)
                        else it.toIntOrNull()?.takeIf { n -> n in 0..max }?.let(::update)
                    }
                }
            }
            "boolean" -> {
                HLine(Modifier.fillMaxWidth().gutter()) {
                    Label(title, Modifier.weight(1f), size = 15)
                    Toggle(value == true, title) { update(it) }
                }
                DividerLine()
            }
            "select" -> {
                var expanded by remember { mutableStateOf(false) }
                Box {
                    InfoRow(title, value.toString()) { expanded = true }
                    DropdownMenu(expanded, { expanded = false }) {
                        field.getJSONArray("options").pluginStrings().forEach { option ->
                            DropdownMenuItem(
                                text = { Label(option) },
                                onClick = {
                                    expanded = false
                                    update(option)
                                },
                            )
                        }
                    }
                }
            }
            else -> {
                val text = value.toString()
                Section(title, bytes(text.toByteArray().size.toLong()) + " / 4 KiB")
                Entry(text, Modifier.fillMaxWidth().gutter(), title, multi = field.str("type") == "multiline") {
                    if (it.toByteArray().size <= 4096) update(it)
                }
                Gap(8)
            }
        }
    }
}

@Composable
internal fun PluginTools(app: CapApp, select: (PluginAction) -> Unit) {
    val tools = app.plugins.tools
    Scroll {
        if (tools.isEmpty())
            Empty(Glyph.LayoutGrid, "还没有可用工具", "在插件库中安装并启用带有独立工具、会话分析或导出功能的插件。")
        listOf("tools", "analyzers", "exporters").forEach { kind ->
            val group = tools.filter { it.kind == kind }
            if (group.isNotEmpty()) {
                Section(pluginKinds.getValue(kind))
                group.forEach { action ->
                    InfoRow(action.title, action.plugin.pkg.name, icon = Glyph.Package) {
                        if (action.needsSession && app.viewedSession.isEmpty()) app.message = "请先打开会话，再从「分析 → 分析工具 → 插件工具」进入"
                        else select(action)
                    }
                }
            }
        }
    }
}

@Composable
internal fun PluginInspectors(app: CapApp, row: Json, actions: List<PluginAction>, close: () -> Unit) {
    var key by rememberSaveable { mutableStateOf("") }
    val chosen = actions.singleOrNull() ?: actions.find { it.key == key }
    if (chosen != null) {
        PluginActionPage(app, chosen, row) { if (actions.size == 1) close() else key = "" }
    } else {
        Page("插件分析", close) {
            Scroll {
                Note("选择插件分析原始报文。不会修改记录或发送请求。")
                actions.forEach { a ->
                    InfoRow(a.title, a.plugin.pkg.name, icon = Glyph.Package) { key = a.key }
                }
            }
        }
    }
}

@Composable
internal fun PluginActionPage(app: CapApp, action: PluginAction, row: Json? = null, close: () -> Unit) {
    val pkg = action.plugin.pkg
    val session = row?.str("Session") ?: app.viewedSession
    val exporting = action.kind == "exporters"
    // Never persist captured content, form input or plugin results in an Activity Bundle.
    var values by remember { mutableStateOf(json()) }
    var output by remember { mutableStateOf<Json?>(null) }
    var issue by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val coroutine = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    fun run() {
        if (busy) return
        focus.clearFocus()
        busy = true
        issue = ""
        output = null
        val input = values
        coroutine.launch {
            try {
                val result = withContext(Dispatchers.Default) {
                    action.run(session, row?.str("ID").orEmpty(), values = input)
                }
                if (input === values) output = result
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (input === values) issue = e.message ?: "插件运行失败"
            } finally {
                busy = false
            }
        }
    }
    val export = rememberPluginWriter(app, "text/plain") {
        requireNotNull(output) { "预览已失效，请重新运行" }.getString("Text").toByteArray()
    }
    if (action.fields.isEmpty()) LaunchedEffect(action.key, row, session) { run() }
    Page(
        action.title, close,
        footer = {
            if (exporting && output != null)
                Footer("保存到文件", "重新预览", ::run, !busy) {
                    export(pkg.id + "." + action.item.str("extension"))
                }
        },
    ) {
        Scroll {
            HLine(Modifier.gutter().padding(vertical = 10.dp)) {
                IconLine(Glyph.Package, Muted, 17)
                Label(pkg.name + " · v" + pkg.version, Modifier.weight(1f), color = Muted, size = 13)
                if (action.fields.isEmpty() && !exporting) Link("刷新", icon = Glyph.RotateCcw) { run() }
            }
            if (row != null) Note(app.number(row) + " · 原始报文 · " + row.title())
            if (action.needsSession) Note("当前会话内存中的记录摘要 · " + action.plugin.scope.scopeTitle())
            if (action.fields.isNotEmpty()) {
                PluginFields(action.fields, values) {
                    values = it
                    output = null
                    issue = ""
                }
                Gap(14)
                Act(if (exporting) "预览" else "运行", Modifier.fillMaxWidth().gutter(), enabled = !busy) { run() }
                Gap(10)
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (issue.isNotEmpty()) Note(issue, true)
            output?.let { result ->
                if (exporting) {
                    BodyText(result.str("Text"))
                } else {
                    val sections = result.optJSONArray("Sections")?.objects().orEmpty()
                    if (sections.isEmpty()) Note("此插件没有返回可显示的内容。")
                    key(result) { sections.forEach { PluginSection(it) } }
                }
            }
        }
    }
}

@Composable
private fun PluginSection(section: Json) {
    val title = section.str("title").ifBlank { "结果" }
    var open by remember { mutableStateOf(!section.optBoolean("collapsed")) }
    val json = section.str("json")
    val code = json.ifEmpty { section.str("code") }
    var browse by remember { mutableStateOf(false) }
    if (browse) JsonBrowser(json) { browse = false }
    DividerLine(false)
    HLine(Modifier.fillMaxWidth().clickable { open = !open }.gutter().heightIn(min = 52.dp)) {
        IconLine(if (open) Glyph.ChevronDown else Glyph.ChevronRight, Muted, 17)
        Label(title, Modifier.weight(1f), 16, bold = true)
        if (open && (json.startsWith("{") || json.startsWith("[")))
            Pill("查看结构", color = Blue) { browse = true }
        if (open && code.isNotEmpty()) CopyTextButton("复制 $title", code)
    }
    if (!open) return
    section.str("badge").takeIf { it.isNotEmpty() }?.let { Box(Modifier.gutter()) { Pill(it, color = Blue) } }
    section.str("warning").takeIf { it.isNotEmpty() }?.let { Note(it, true) }
    section.str("text").takeIf { it.isNotEmpty() }?.let {
        SelectionContainer { Label(it, Modifier.fillMaxWidth().gutter().padding(vertical = 8.dp), 15, Body) }
    }
    if (code.isNotEmpty()) BodyText(code)
    section.optJSONArray("rows")?.let { rows ->
        val count = rows.length()
        var page by remember { mutableIntStateOf(0) }
        if (count > 25) {
            HLine(Modifier.gutter()) {
                Act("上一页", Modifier.weight(1f), Style.Text, page > 0) { page-- }
                Label("${page + 1} / ${(count + 24) / 25}", color = Muted)
                Act("下一页", Modifier.weight(1f), Style.Text, (page + 1) * 25 < count) { page++ }
            }
        }
        SelectionContainer {
            Column(Modifier.horizontalScroll(rememberScrollState()).gutter()) {
                for (i in page * 25 until minOf(count, (page + 1) * 25)) {
                    val cells = rows.getJSONArray(i).pluginStrings()
                    HLine(Modifier.padding(vertical = 7.dp)) {
                        cells.forEachIndexed { j, text ->
                            Label(text, Modifier.width(if (j == 0) 148.dp else if (cells.size == 2) 180.dp else 90.dp),
                                size = 14, color = if (j == 0) Muted else Ink)
                        }
                    }
                }
            }
        }
    }
    Gap(12)
}

// Drill into one JSON level at a time. Large arrays stay lazy and the
// complete, exact representation remains available in the code view.
@Composable
private fun JsonBrowser(text: String, close: () -> Unit) {
    val root by produceState<Any?>(null, text) {
        value = withContext(Dispatchers.Default) {
            runCatching { JSONTokener(text).nextValue() }.getOrDefault(Json.NULL)
        }
    }
    var stack by remember { mutableStateOf(emptyList<Pair<String, Any>>()) }
    val node = stack.lastOrNull()?.second ?: root
    val names = remember(node) { (node as? Json)?.keys()?.asSequence()?.toList() }
    Sheet("JSON 结构", close, scrollable = false) {
        HLine(Modifier.gutter()) {
            if (stack.isNotEmpty()) Link("上一级", icon = Glyph.ArrowLeft) { stack = stack.dropLast(1) }
            Label(stack.lastOrNull()?.first ?: "根节点", Modifier.weight(1f), color = Muted, mono = true, lines = 1)
        }
        val count = names?.size ?: (node as? JSONArray)?.length() ?: 0
        when {
            node == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            node === Json.NULL -> Note("无法展开，请查看原文。")
            count == 0 -> Note("当前节点为空。")
            else -> key(node) {
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                    items(count) { index ->
                        val name = names?.get(index) ?: "[$index]"
                        val item = if (node is Json) node.get(name) else (node as JSONArray).get(index)
                        val label = when (item) {
                            is Json -> "对象 · ${item.length()} 项"
                            is JSONArray -> "数组 · ${item.length()} 项"
                            is String -> Json.quote(item)
                            else -> item.toString()
                        }
                        if (item is Json || item is JSONArray)
                            InfoRow(name.preview(100), label, true, Blue) { stack = stack + Pair(name, item) }
                        else {
                            HLine(Modifier.gutter().padding(vertical = 6.dp)) {
                                Column(Modifier.weight(1f)) {
                                    Label(name.preview(100), mono = true, color = Muted, lines = 2)
                                    Label(label.preview(512), mono = true, lines = 5)
                                }
                                CopyTextButton("复制字段值", label)
                            }
                            DividerLine()
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PluginTags(app: CapApp, row: Json) {
    val index = app.plugins.tagIndex
    if (!index.enabled) return
    key(row, index) {
        val paged = row.has("Labels")
        LaunchedEffect(row, index) { if (!paged && row.optLong("RowVersion") > 0) index.request(listOf(row)) }
        val tags = when {
            !paged -> index.results[row]?.labels.orEmpty()
            !row.isNull("Labels") -> remember(row) { row.getJSONArray("Labels").objects().map { it.pluginTag() } }
            else -> app.currentWindow?.labels?.get(row.str("ID"))
                ?.takeIf { it.version == row.optLong("RowVersion") }?.tags?.labels.orEmpty()
        }
        if (tags.isNotEmpty()) {
            HLine(Modifier.horizontalScroll(rememberScrollState()).gutter().padding(bottom = 8.dp)) {
                tags.forEach { tag ->
                    val filter = TagFilter(setOf(tag.key))
                    Box(Modifier.semantics { contentDescription = "${tag.source} · ${tag.key.text}" }) {
                        Pill(tag.key.text, color = tag.tint()) {
                            app.filter = app.filter.copy(tags = filter.takeUnless { it == app.filter.tags }, paused = false)
                        }
                    }
                }
            }
        }
    }
}
