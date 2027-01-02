package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.basic.Checkbox
import kotlin.math.roundToInt

// An empty selection means any tag (or no tags when tagged is false).
// A null filter imposes no restriction.
data class TagFilter(val keys: Set<TagKey> = emptySet(), val tagged: Boolean = true) {
    val label get() = when {
        keys.size == 1 -> uiText(R.string.tag) + keys.first().text
        keys.isNotEmpty() -> uiText(R.string.any_plugin_tag_selected, keys.size)
        tagged -> uiText(R.string.with_plugin_tags)
        else -> uiText(R.string.without_plugin_tags)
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
    LaunchedEffect(rows, index) { index.request(rows) }
    return index.results
}

internal data class TagCount(val tag: PluginTag, val count: Int)

internal val tagCountOrder = compareByDescending<TagCount> { it.count }
    .thenBy { it.tag.source }.thenBy { it.tag.key.text }.thenBy { it.tag.key.pluginId }

internal data class TagStats(
    val total: Int, val processed: Int, val tagged: Int, val failed: Int, val untagged: Int, val counts: List<TagCount>,
)

// Retain the old aggregation for frozen views and parity tests.
internal fun TagStats(rows: List<Json>, indexed: Map<Json, RowTags>): TagStats {
    val processed = rows.mapNotNull { indexed[it] }
    val groups = mutableMapOf<TagKey, TagCount>()
    for (row in processed) for (tag in row.labels) {
        val old = groups[tag.key]
        groups[tag.key] = if (old == null) TagCount(tag, 1) else old.copy(count = old.count + 1)
    }
    return TagStats(rows.size, processed.size, processed.count { it.labels.isNotEmpty() },
        processed.count { it.failed }, processed.count { it.labels.isEmpty() && !it.failed },
        groups.values.sortedWith(tagCountOrder))
}

internal fun CapApp.tagStats(rows: List<Json>, indexed: Map<Json, RowTags>): TagStats {
    if (rows.any { it !in indexed }) return TagStats(rows, indexed)
    val result = analysis(rows).tags(plugins.tagIndex.version) ?: return TagStats(rows, indexed)
    fun count(key: String) = result.getJSONObject(key).getInt("count")
    val processed = rows.size - count("unscanned")
    if (processed != rows.size) return TagStats(rows, indexed)
    return TagStats(rows.size, processed, count("tagged"), count("failed"), count("untagged"),
        result.optJSONArray("counts")?.objects().orEmpty().map { TagCount(it.pluginTag(), it.getInt("count")) })
}

@Composable
private fun TagCountRow(item: TagCount, total: Int, checked: Boolean? = null, click: () -> Unit) {
    val tag = item.tag
    val tenths = if (total == 0) 0 else (item.count * 1000f / total).roundToInt()
    val percent = if (tenths % 10 == 0) "${tenths / 10}%" else "${tenths / 10}.${tenths % 10}%"
    val modifier = if (checked == null) Modifier.clickable(onClick = click)
        else Modifier.toggleable(checked, role = Role.Checkbox) { click() }
    HLine(Modifier.fillMaxWidth().background(if (checked == true) Wash else Paper)
        .then(modifier).gutter().heightIn(min = 66.dp).padding(vertical = 11.dp), 8) {
        if (checked != null) Checkbox(ToggleableState(checked), null)
        Box(Modifier.size(9.dp).background(tag.tint(), CircleShape))
        Column(Modifier.weight(1f)) {
            Label(tag.key.text, size = 15, bold = true)
            Gap(2)
            Label(tag.source, size = 12, color = Muted, lines = 2)
        }
        Column(Modifier.widthIn(max = 104.dp), horizontalAlignment = Alignment.End) {
            Label(uiText(R.string.count_records, item.count), bold = true, align = TextAlign.End)
            Label(percent, size = 12, color = Muted)
        }
        if (checked == null) IconLine(Glyph.ChevronRight, Faint, 16)
    }
}

@Composable
internal fun TagLoading(app: CapApp, rows: List<Json>, progress: @Composable () -> Unit) {
    val index = app.plugins.tagIndex
    if (index.issue.isEmpty()) progress() else {
        Note(index.issue, true)
        Link(uiText(R.string.retry)) { index.request(rows) }
    }
}

@Composable
private fun TagProgress(app: CapApp, rows: List<Json>, stats: TagStats) {
    if (stats.processed < stats.total) TagLoading(app, rows) {
        LoadingProgress { Note(uiText(R.string.taganalysis_reading_plugin_tags, stats.processed, stats.total)) }
    }
    if (stats.failed > 0) Note(uiText(R.string.some_tags_failed_for_records_statistics, stats.failed), true)
}

@Composable
internal fun TagOverview(nav: WorkspaceNavigator, rows: List<Json>, close: () -> Unit) {
    val indexed = sessionTags(nav.app, rows)
    val stats = remember(rows, indexed) { nav.app.tagStats(rows, indexed) }
    Section(uiText(R.string.plugin_tags), uiText(R.string.taganalysis_records, stats.tagged, stats.total)) {
        Link(uiText(R.string.tag_statistics), icon = Glyph.ChevronRight) { close(); nav.push(WorkspacePage.TAGS) }
    }
    TagProgress(nav.app, rows, stats)
    if (stats.counts.isEmpty() && stats.failed == 0 && stats.processed == stats.total) Note(uiText(R.string.no_plugin_tags_in_this_session))
    if (stats.counts.isNotEmpty()) GroupCard {
        stats.counts.take(3).forEachIndexed { i, item ->
            if (i > 0) DividerLine()
            TagCountRow(item, stats.total) { close(); nav.list(RecordFilter(tags = TagFilter(setOf(item.tag.key)))) }
        }
    }
}

@Composable
internal fun TagPage(
    app: CapApp, rows: List<Json>, initial: TagFilter?, close: () -> Unit,
    statistics: Boolean = false, apply: (TagFilter?) -> Unit,
) {
    val complete = if (app.pagedSession) sessionTagStats(app) else null
    val indexed = sessionTags(app, rows, complete == null)
    val stats = complete?.first ?: remember(rows, indexed) { app.tagStats(rows, indexed) }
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
    Page(if (statistics) uiText(R.string.tag_statistics) else uiText(R.string.plugin_tags), close, action = {
        if (!statistics) Link(uiText(R.string.clear)) { selected = null }
    }, footer = {
        if (!statistics) Footer(if (keys.isEmpty()) uiText(R.string.apply_tag_filter) else uiText(R.string.apply_tags, keys.size), uiText(R.string.cancel), close) {
            apply(selected)
        }
    }) {
        Gap(10)
        Search(query, uiText(R.string.search_tag_or_source_plugin), Modifier.fillMaxWidth().gutter()) { query = it }
        Gap(10)
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 18.dp)) {
            item {
                if (!app.plugins.tagIndex.enabled) Note(uiText(R.string.no_tag_plugins_enabled), true)
                else if (complete == null) TagProgress(app, rows, stats)
                else if (complete.second.isNotEmpty()) Note(complete.second, true)
                else {
                    if (stats.processed < stats.total) LoadingProgress {
                        Note(uiText(R.string.taganalysis_reading_plugin_tags, stats.processed, stats.total))
                    }
                    if (stats.failed > 0) Note(uiText(R.string.couldnt_read_tags_for_records_statistics, stats.failed), true)
                }
                if (query.isBlank() && app.plugins.tagIndex.enabled) {
                    GroupCard(Modifier.padding(top = 6.dp)) {
                        listOf(true, false).forEach { tagged ->
                            if (!tagged) DividerLine()
                            val filter = TagFilter(tagged = tagged)
                            val n = if (tagged) stats.tagged else stats.untagged
                            Setting(filter.label, if (selected == filter) Glyph.Check else null, uiText(R.string.count_records, n)) {
                                if (statistics) apply(filter)
                                else selected = filter.takeUnless { it == selected }
                            }
                        }
                    }
                }
                Section(uiText(R.string.tag_details), uiText(R.string.taganalysis_total_records, stats.total))
                Note(if (statistics) uiText(R.string.sorted_by_record_count_percentages_use)
                    else uiText(R.string.any_selected_tag_matches_counts_are))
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
                DividerLine()
            }
            if (options.isEmpty() && stats.failed == 0 && stats.processed == stats.total) item {
                Note(if (query.isBlank()) uiText(R.string.no_plugin_tags_in_this_session) else uiText(R.string.no_matching_tags))
            }
        }
    }
}
