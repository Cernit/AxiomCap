package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp

internal data class TraceSelection(val name: String?, val value: TraceValue?)

private class IndexLine(val selection: TraceSelection, val samples: List<Occurrence>) {
    val routes = samples.map { it.event.route }.distinct().size
    val request = samples.any { !it.field.response }
    val response = samples.any { it.field.response }
    val byValue get() = selection.name == null
    val title = if (byValue) selection.value!!.display else samples.first().field.title
    val examples = samples.snippets(byValue)

    fun matches(term: String) = term.isEmpty() || title.contains(term, true) ||
        !byValue && samples.any { !it.field.hidden && it.field.value.contains(term, true) }
}

@Composable
internal fun DataIndex(index: AnalysisIndex, view: AnalysisView) {
    val byValue = view.byValue
    val query = if (byValue) view.valueSearch else view.fieldSearch
    val lines = remember(index, byValue) {
        val groups = if (byValue) {
            index.fields.filter { it.field.trace != null }.groupBy { it.field.trace }.map { (value, samples) ->
                IndexLine(TraceSelection(null, value), samples)
            }
        } else index.fields.groupBy { it.field.name }.map { (name, samples) ->
            IndexLine(TraceSelection(name, samples.firstNotNullOfOrNull { it.field.trace }), samples)
        }
        groups.sortedWith(compareByDescending<IndexLine> { it.routes }
            .thenByDescending { it.request && it.response }.thenByDescending { it.samples.size })
    }
    val shown = remember(lines, query) { lines.filter { it.matches(query.trim()) } }
    val list = rememberLazyListState()
    fun search(text: String) {
        if (byValue) view.valueSearch = text else view.fieldSearch = text
        list.requestScrollToItem(0)
    }
    Column(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.gutter().padding(top = 13.dp)) {
            val modes: @Composable () -> Unit = {
                Segments(listOf("字段索引", "值追踪"), if (byValue) 1 else 0) {
                    view.byValue = it == 1
                    list.requestScrollToItem(0)
                }
            }
            val input: @Composable () -> Unit = {
                Search(query, if (byValue) "搜索值" else "搜索字段名或值", Modifier.fillMaxWidth(), onValue = ::search)
            }
            if (maxWidth / LocalDensity.current.fontScale >= 500.dp) HLine {
                Box(Modifier.weight(1f)) { modes() }
                Box(Modifier.weight(1.2f)) { input() }
            } else Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                modes()
                input()
            }
        }
        LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 20.dp)) {
            val title = if (byValue) "值" else "字段"
            item {
                Section("$title · ${shown.size}", "按当前会话统计")
                if (index.incomplete) IndexCoverage(index)
            }
            if (shown.isEmpty()) item {
                if (query.isNotEmpty()) Empty(Glyph.SearchX, "没有匹配的$title", "可换个关键词试试。") {
                    Link("清空搜索", Active) { search("") }
                } else Empty(Glyph.Braces, "暂无可索引的$title", "完整的查询参数、表单、JSON 和已解码消息会出现在这里。")
            }
            items(shown) { group ->
                val icon = when {
                    byValue -> Glyph.Network
                    group.request && group.response -> Glyph.ArrowUpDown
                    group.response -> Glyph.ArrowDown
                    else -> Glyph.ArrowUp
                }
                val tone = when {
                    group.request && group.response -> Tone.VIOLET
                    group.response -> Tone.GREEN
                    else -> Tone.BLUE
                }
                HLine(Modifier.fillMaxWidth().clickable {
                    val match = if (!byValue && query.isNotBlank()) group.samples.firstOrNull {
                        it.field.trace != null && it.field.value.contains(query.trim(), true)
                    } else null
                    view.trace = if (match == null) group.selection else group.selection.copy(value = match.field.trace)
                }.gutter().padding(vertical = 12.dp), 9) {
                    Symbol(icon, tone, 34)
                    Column(Modifier.weight(1f)) {
                        Label(group.title, mono = true, bold = true, lines = 2)
                        Gap(3)
                        Label(group.examples, size = 13, color = Muted, lines = 2)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Label("${group.samples.size} 处", size = 13, color = Body)
                        Label("${group.routes} 个接口", size = 12, color = Muted)
                    }
                    IconLine(Glyph.ChevronRight, Faint, 16)
                }
                DividerLine()
            }
            if (lines.isNotEmpty()) item {
                Note("按已加载记录的预览统计。隐藏值和不完整的正文不参与值追踪。")
            }
        }
    }
}

@Composable
internal fun TracePage(
    nav: WorkspaceNavigator, index: AnalysisIndex, selection: TraceSelection, select: (TraceSelection?) -> Unit,
) {
    val app = nav.app
    val name = selection.name
    val values = remember(index, name) {
        if (name == null) emptyList() else index.fields.asSequence().filter { it.field.name == name }
            .mapNotNull { it.field.trace }.distinct().toList()
    }
    // Keep the current choice with the session while the index reloads after rotation.
    val value = selection.value
    var same by rememberSaveable { mutableStateOf(name != null) }
    val matches = remember(index, name, value) {
        // If no traceable sample exists, show occurrences by name only.
        index.fields.filter { if (value == null) it.field.name == name else it.field.trace == value }
    }
    val different = name != null && matches.any { it.field.name != name }
    val shown = remember(matches, name, same) { if (same) matches.filter { it.field.name == name } else matches }
    val refs = remember(shown) { shown.map { it.ref() }.distinct() }
    val count = remember(shown) { shown.distinctBy { it.event.key }.size }
    Page(name?.ifEmpty { "（空名称）" } ?: "值追踪", { select(null) }, action = { QuestionLink(nav) }) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 18.dp)) {
            item {
                if (name != null && values.isNotEmpty()) {
                    Section("会话中出现的值", "${values.size} 种")
                    val choices = rememberLazyListState(initialFirstVisibleItemIndex = values.indexOf(value).coerceAtLeast(0))
                    LazyRow(state = choices, contentPadding = PaddingValues(horizontal = 18.dp),
                        horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        items(values) { candidate ->
                            AnalysisChoice(candidate.display, value == candidate) { select(selection.copy(value = candidate)) }
                        }
                    }
                }
                if (name == null || (value?.text?.length ?: 0) > 24) HLine(Modifier.gutter().padding(top = 14.dp)) {
                    Symbol(Glyph.Network, Tone.VIOLET, 32)
                    Label(value?.display.orEmpty(), Modifier.weight(1f), 15, bold = true, mono = true)
                }
                if (different) HLine(Modifier.gutter()) {
                    Label("仅看同名字段", Modifier.weight(1f))
                    Toggle(same, "仅看同名字段") { same = it }
                }
                Section("出现顺序", "$count 条记录 · ${shown.size} 处")
                if (value != null) Note("按相同值匹配，先后顺序不代表因果关系。")
                else Note("此字段没有可追踪的值，以下仅按字段名列出位置。")
                if (shown.isEmpty()) Note("相关记录已移出或更新。")
            }
            items(shown) { sample ->
                val field = sample.field
                val detail = "${sample.side} · ${field.source} · ${field.title} = ${field.display}"
                EvidenceRow(sample.event, detail) { app.previewInOrder(sample.ref(), refs) }
            }
        }
    }
}
