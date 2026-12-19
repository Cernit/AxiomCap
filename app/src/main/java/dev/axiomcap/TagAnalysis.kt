package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.conflate
import kotlin.math.roundToInt

// An empty selection means any tag (or no tags when tagged is false).
// A null filter imposes no restriction.
data class TagFilter(val keys: Set<TagKey> = emptySet(), val tagged: Boolean = true) {
    val label get() = when {
        keys.size == 1 -> "标签 · " + keys.first().text
        keys.isNotEmpty() -> "任一插件标签 · ${keys.size} 项"
        tagged -> "有插件标签"
        else -> "无插件标签"
    }

    fun matches(row: RowTags?): Boolean = when {
        row == null -> false // pending is not the same as untagged
        keys.isNotEmpty() -> row.labels.any { it.key in keys }
        tagged -> row.labels.isNotEmpty()
        else -> row.labels.isEmpty() && !row.failed
    }
}

@Composable
internal fun PluginTag.tint() = when (color) {
    "red" -> Danger
    "green" -> Green
    "blue" -> Blue
    "gold" -> Gold
    "orange" -> Active
    else -> Muted
}

// Do not run plugins for offscreen rows during ordinary browsing. A search, filter
// or statistics view requests a complete scan, including rows hidden by the filter.
@Composable
internal fun sessionTags(app: CapApp, rows: List<Json>, needed: Boolean = true): Map<Json, RowTags> {
    val index = app.plugins.tagIndex
    if (!needed || !index.enabled) return emptyMap()
    val source by rememberUpdatedState(rows)
    LaunchedEffect(app.viewedSession, index) {
        snapshotFlow { source }.conflate().collect { index.scan(it) }
    }
    return index.results
}

internal data class TagCount(val tag: PluginTag, val count: Int)

internal class TagStats(rows: List<Json>, indexed: Map<Json, RowTags>) {
    val total = rows.size
    val processed = rows.mapNotNull { indexed[it] }
    val tagged = processed.count { it.labels.isNotEmpty() }
    val failed = processed.count { it.failed }
    val untagged = processed.count { it.labels.isEmpty() && !it.failed }
    val counts: List<TagCount>
    init {
        val groups = mutableMapOf<TagKey, TagCount>()
        for (row in processed) for (tag in row.labels) {
            val old = groups[tag.key]
            groups[tag.key] = if (old == null) TagCount(tag, 1) else old.copy(count = old.count + 1)
        }
        counts = groups.values.sortedWith(compareByDescending<TagCount> { it.count }
            .thenBy { it.tag.source }.thenBy { it.tag.key.text }.thenBy { it.tag.key.pluginId })
    }
}

@Composable
private fun TagCountRow(item: TagCount, total: Int, checked: Boolean? = null, click: () -> Unit) {
    val tag = item.tag
    val tenths = if (total == 0) 0 else (item.count * 1000f / total).roundToInt()
    val percent = if (tenths % 10 == 0) "${tenths / 10}%" else "${tenths / 10}.${tenths % 10}%"
    val modifier = if (checked == null) Modifier.clickable(onClick = click)
        else Modifier.toggleable(checked, role = Role.Checkbox) { click() }
    HLine(Modifier.fillMaxWidth().then(modifier).gutter().padding(vertical = 10.dp)) {
        if (checked != null) Checkbox(checked, null)
        Box(Modifier.size(9.dp).background(tag.tint(), CircleShape))
        Column(Modifier.weight(1f)) {
            Label(tag.key.text, size = 15, bold = true)
            Label(tag.source, size = 12, color = Muted, lines = 2)
        }
        Column(horizontalAlignment = Alignment.End) {
            Label("${item.count} 条", bold = true)
            Label(percent, size = 12, color = Muted)
        }
        if (checked == null) IconLine(Glyph.ChevronRight, Faint, 16)
    }
    DividerLine()
}

@Composable
private fun TagProgress(stats: TagStats) {
    if (stats.processed.size < stats.total) {
        Note("正在读取插件标签 · ${stats.processed.size} / ${stats.total}")
        LinearProgressIndicator(Modifier.fillMaxWidth())
    }
    if (stats.failed > 0) Note("${stats.failed} 条记录的标签计算未全部成功，统计可能不完整。可在插件运行记录中检查。", true)
}

@Composable
internal fun TagOverview(nav: WorkspaceNavigator, rows: List<Json>) {
    val indexed = sessionTags(nav.app, rows)
    val stats = remember(rows, indexed) { TagStats(rows, indexed) }
    Section("插件标签", "${stats.tagged} / ${stats.total} 条") {
        Link("标签统计", icon = Glyph.ChevronRight) { nav.push(WorkspacePage.TAGS) }
    }
    TagProgress(stats)
    if (stats.counts.isEmpty() && stats.processed.size == stats.total) Note("当前会话还没有插件标签。")
    stats.counts.take(3).forEach { item ->
        TagCountRow(item, stats.total) { nav.list(RecordFilter(tags = TagFilter(setOf(item.tag.key)))) }
    }
}

@Composable
internal fun TagPage(
    app: CapApp, rows: List<Json>, initial: TagFilter?, close: () -> Unit,
    statistics: Boolean = false, apply: (TagFilter?) -> Unit,
) {
    val indexed = sessionTags(app, rows)
    val stats = remember(rows, indexed) { TagStats(rows, indexed) }
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf(initial) }
    val keys = selected?.keys.orEmpty()
    val options = remember(stats, query, keys) {
        val extra = if (keys.isEmpty()) emptyList() else {
            val missing = keys - stats.counts.mapTo(hashSetOf()) { it.tag.key }
            missing.map { TagCount(PluginTag(it, "", it.pluginId), 0) }
        }
        val term = query.trim()
        (extra + stats.counts).filter { it.tag.matches(term) }
    }
    Page(if (statistics) "标签统计" else "插件标签", close, action = {
        if (!statistics) Link("清空") { selected = null }
    }, footer = {
        if (!statistics) Footer(if (keys.isEmpty()) "应用标签筛选" else "应用 ${keys.size} 个标签", "取消", close) {
            apply(selected)
        }
    }) {
        Gap(10)
        Search(query, "搜索标签或来源插件", Modifier.fillMaxWidth().gutter()) { query = it }
        Gap(10)
        LazyColumn(Modifier.fillMaxSize()) {
            item {
                if (!app.plugins.tagIndex.enabled) Note("没有已启用的标签插件。", true)
                else TagProgress(stats)
                if (query.isBlank() && app.plugins.tagIndex.enabled) {
                    listOf(true, false).forEach { tagged ->
                        val filter = TagFilter(tagged = tagged)
                        val n = if (tagged) stats.tagged else stats.untagged
                        InfoRow(filter.label, "$n 条", icon = if (selected == filter) Glyph.Check else null) {
                            if (statistics) apply(filter)
                            else selected = filter.takeUnless { it == selected }
                        }
                    }
                }
                Section("标签明细", "共 ${stats.total} 条记录")
                Note(if (statistics) "按记录数排序，占比以整个会话已加载的记录为准。一条记录可有多个标签。点标签查看记录。"
                    else "可多选，匹配任一选中标签即可。数量按当前列表筛选前的记录计算。")
            }
            items(options, key = { it.tag.key.pluginId + "/" + it.tag.key.text }) { item ->
                val key = item.tag.key
                TagCountRow(item, stats.total, if (statistics) null else key in keys) {
                    if (statistics) apply(TagFilter(setOf(key)))
                    else {
                        val next = if (key in keys) keys - key else keys + key
                        selected = if (next.isEmpty()) null else TagFilter(next)
                    }
                }
            }
            if (options.isEmpty() && stats.processed.size == stats.total) item {
                Note(if (query.isBlank()) "当前会话还没有插件标签。" else "没有匹配的标签。")
            }
        }
    }
}
