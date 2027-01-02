package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.conflate

fun Json.isFailure(): Boolean {
    if (has("IsFailure")) return getBoolean("IsFailure")
    val state = str("State")
    return optInt("Code") in 400..599 ||
        (str("GRPCStatus").toIntOrNull() ?: 0) != 0 ||
        state.endsWith("失败") ||
        state in listOf("请求不完整", "响应不完整", "交付中断", "请求无效")
}

enum class RowOrder(private val labelRes: Int) {
    NEWEST(R.string.newest_first),
    OLDEST(R.string.filter_oldest_first),
    DURATION(R.string.longest_first),
    SIZE(R.string.largest_first);

    val label get() = uiText(labelRes)
}

data class RecordFilter(
    val query: String = "",
    val target: String = "",
    val host: String = "",
    val exactHost: Boolean = false,
    val minutes: Int = 0,
    val protocols: Set<String> = emptySet(),
    val methods: Set<String> = emptySet(),
    val status: Int = 0,
    val content: Int = 0,
    val breakpoint: Boolean = false,
    val annotation: String = "",
    val mime: String = "",
    val site: SiteScope? = null,
    val text: TextResults? = null,
    val order: RowOrder = RowOrder.NEWEST,
    val withResponse: Boolean = false,
    val withParameters: Boolean = false,
    val hideStatic: Boolean = false,
    val minMillis: Long = 0,
    val minBytes: Long = 0,
    val paused: Boolean = false,
    val since: Long = 0L,
    val until: Long = 0L,
    val tags: TagFilter? = null,
) {
    val usesTags get() = tags != null || query.isNotBlank()
    val effective get() = if (paused) RecordFilter(order = order) else this
    val filtersActive get() = copy(query = "", order = RowOrder.NEWEST) != RecordFilter()

    val label: String
        get() = when {
            paused -> uiText(R.string.filters_paused)
            text?.stale == true -> uiText(R.string.plugins_changed_search_again)
            tags != null -> tags.label
            since > 0 -> stamp(since) + if (until > 0) " – " + stamp(until) else uiText(R.string.onward)
            text != null -> (if (text.query.negative) uiText(R.string.exclude) else uiText(R.string.search)) + "「${text.query.term}」"
            site != null -> site.label
            host.isNotEmpty() -> host
            annotation.isNotEmpty() -> annotationChoices[annotation] ?: uiText(R.string.marked)
            mime.isNotEmpty() -> mime
            else -> uiText(R.string.filtered)
        }
}

@Composable
fun FilterPage(app: CapApp, close: () -> Unit) {
    var f by remember { mutableStateOf(app.filter.copy(paused = false)) }
    var category by remember { mutableIntStateOf(app.category) }
    val rows = app.visibleSource
    val inline = app.inlineResults?.takeIf { it.query.term == f.query.trim() }
    val query = if (app.pagedSession) app.sessionQuery(f, category) else null
    val indexed = sessionTags(app, rows, query == null && f.usesTags)
    var preview by remember(query) { mutableStateOf<SessionPage?>(null) }
    var choices by remember(app.viewedSession) { mutableStateOf<Json?>(null) }
    var issue by remember(query) { mutableStateOf("") }
    LaunchedEffect(query, app.plugins.tagIndex) {
        if (query == null) return@LaunchedEffect
        if (query.filter.query.isNotBlank()) delay(190)
        snapshotFlow { app.snapshotRevision }.conflate().collect {
            try {
                do {
                    val page = query.page(app, 0, limit = 0, options = true)
                    preview = page
                    if (page.choices != null && (!page.more || choices == null)) choices = page.choices
                    issue = ""
                    if (!page.more) break
                    yield()
                } while (isActive)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                issue = mutationMessage(e.message.orEmpty())
            }
        }
    }
    val count = if (query != null) preview?.takeUnless { it.more }?.count else
        remember(rows, category, f, inline, indexed) {
            app.selectRows(rows, f, category, inline?.ids.orEmpty(), indexed).size
        }
    fun options(name: String) = choices?.optJSONArray(name).strings()
    var open by remember { mutableStateOf("") }
    if (open == uiText(R.string.plugin_tags)) {
        TagPage(app, rows, f.tags, { open = "" }) {
            f = f.copy(tags = it)
            open = ""
        }
        return
    }
    val times = mapOf(0 to uiText(R.string.any), 5 to uiText(R.string.last_5_min), 15 to uiText(R.string.last_15_min), 60 to uiText(R.string.last_hour))
    val statuses = mapOf(0 to uiText(R.string.any), 1 to "1xx", 2 to "2xx", 3 to "3xx", 4 to "4xx", 5 to "5xx")
    val contents = listOf(uiText(R.string.any), uiText(R.string.replayable), uiText(R.string.incomplete_content), uiText(R.string.encrypted_connection), uiText(R.string.modified), uiText(R.string.capturemethodguide_replay), uiText(R.string.blocked), uiText(R.string.large_body), uiText(R.string.findings))
    Page(
        uiText(R.string.filter_records),
        close,
        action = {
            Link(uiText(R.string.presets), Active) { open = uiText(R.string.presets) }
            Link(uiText(R.string.reset)) {
                f = RecordFilter(order = f.order)
                category = 0
            }
        },
        footer = {
            val loading = query == null && f.usesTags && app.plugins.tagIndex.enabled && rows.any { it !in indexed }
            if (loading) TagLoading(app, rows) { Note(uiText(R.string.reading_plugin_tags)) }
            if (issue.isNotEmpty()) Note(issue, true)
            else if (count == null) LoadingProgress()
            Footer(if (count == null) uiText(R.string.view_matches) else uiText(R.string.filter_view_matches, count), uiText(R.string.cancel), close) {
                app.filter = f
                app.category = category
                close()
            }
        },
    ) {
        Scroll {
            Gap(10)
            Search(f.query, uiText(R.string.search_domain_path_app_tag_or), Modifier.fillMaxWidth().gutter()) {
                f = f.copy(query = it)
            }
            Gap(14)
            Box(Modifier.gutter()) {
                Segments(listOf(uiText(R.string.all), "HTTP", uiText(R.string.connections), uiText(R.string.errors)), category, 40) { category = it }
            }
            Gap(12)
            GroupCard {
                InfoRow(uiText(R.string.full_text_search), f.text?.query?.term ?: uiText(R.string.any), icon = Glyph.Search) { open = uiText(R.string.full_text_search) }
                DividerLine()
                f.site?.let { site ->
                    HLine(Modifier.gutter().heightIn(min = 55.dp)) {
                        Label(uiText(R.string.site_map), color = Muted)
                        Label(site.label, Modifier.weight(1f), mono = true, lines = 2)
                        TinyButton(Glyph.X, uiText(R.string.remove_site_filter)) { f = f.copy(site = null) }
                    }
                    DividerLine()
                }
                if (app.plugins.tagIndex.enabled || f.tags != null) {
                    InfoRow(uiText(R.string.plugin_tags), f.tags?.label ?: uiText(R.string.any), icon = Glyph.Puzzle) { open = uiText(R.string.plugin_tags) }
                    DividerLine()
                }
                InfoRow(uiText(R.string.marks_and_notes), annotationChoices.getValue(f.annotation)) { open = uiText(R.string.marks_and_notes) }
                DividerLine()
                InfoRow(uiText(R.string.sort), f.order.label) { open = uiText(R.string.sort) }
            }
            Gap(12)
            GroupCard {
                InfoRow(uiText(R.string.target_apps), appName(f.target)) { open = uiText(R.string.target_apps) }
                DividerLine()
                InfoRow(uiText(R.string.domain_or_ip), f.host.ifBlank { uiText(R.string.any) }, mono = f.host != "") { open = uiText(R.string.domain_or_ip) }
                DividerLine()
                InfoRow(uiText(R.string.time_range), times.getValue(f.minutes)) { open = uiText(R.string.time_range) }
            }
            Gap(6)
            Chips(
                uiText(R.string.protocol),
                (listOf("HTTP", "HTTP/2", "HTTP/3", "QUIC", "TLS", "DNS") +
                    rows.flatMap { it.protocolTags() } + options("protocols") + f.protocols).distinct(),
                f.protocols,
            ) {
                f = f.copy(protocols = it)
            }
            Gap(6)
            Chips(
                uiText(R.string.request_method),
                (listOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS") +
                        rows.map { it.str("Method") }.filter { it.isNotEmpty() } + options("methods") + f.methods)
                    .distinct(),
                f.methods,
            ) {
                f = f.copy(methods = it)
            }
            Gap(16)
            GroupCard {
                InfoRow(uiText(R.string.response_status), statuses.getValue(f.status)) { open = uiText(R.string.response_status) }
                DividerLine()
                InfoRow(uiText(R.string.response_type), f.mime.ifBlank { uiText(R.string.any) }) { open = uiText(R.string.response_type) }
                DividerLine()
                InfoRow(uiText(R.string.content_status), contents[f.content]) { open = uiText(R.string.content_status) }
                DividerLine()
                InfoRow(uiText(R.string.duration_and_size), listOfNotNull(
                    f.minMillis.takeIf { it > 0 }?.let { "≥ $it ms" },
                    f.minBytes.takeIf { it > 0 }?.let { "≥ $it B" }
                ).joinToString(" · ").ifEmpty { uiText(R.string.any) }) { open = uiText(R.string.duration_and_size) }
            }
            Gap(12)
            GroupCard {
                Setting(uiText(R.string.requests_with_responses_only), trailing = {
                    Toggle(f.withResponse, uiText(R.string.requests_with_responses_only)) { f = f.copy(withResponse = it) }
                })
                DividerLine()
                Setting(uiText(R.string.with_query_or_form_parameters), trailing = {
                    Toggle(f.withParameters, uiText(R.string.with_query_or_form_parameters)) { f = f.copy(withParameters = it) }
                })
                DividerLine()
                Setting(uiText(R.string.hide_static_assets), trailing = {
                    Toggle(f.hideStatic, uiText(R.string.hide_static_assets)) { f = f.copy(hideStatic = it) }
                })
                if (f.hideStatic) Note(uiText(R.string.hide_common_images_fonts_js_css))
                DividerLine()
                Setting(uiText(R.string.breakpoint_hits_only), trailing = {
                    Toggle(f.breakpoint, uiText(R.string.breakpoint_hits_only)) { f = f.copy(breakpoint = it) }
                })
            }
        }
    }
    if (open == uiText(R.string.presets))
        PresetSheet(app, f, category, { open = "" }) { next, tab ->
            f = next
            category = tab
            open = ""
        }
    else if (open == uiText(R.string.duration_and_size)) {
        var duration by remember { mutableStateOf(f.minMillis.takeIf { it > 0 }?.toString().orEmpty()) }
        var size by remember { mutableStateOf(f.minBytes.takeIf { it > 0 }?.toString().orEmpty()) }
        Sheet(open, { open = "" }, footer = {
            Footer(uiText(R.string.apply_limits), uiText(R.string.cancel), { open = "" }) {
                f = f.copy(minMillis = duration.toLongOrNull() ?: 0, minBytes = size.toLongOrNull() ?: 0)
                open = ""
            }
        }) {
            Section(uiText(R.string.minimum_duration), uiText(R.string.ms))
            Entry(duration, Modifier.fillMaxWidth().gutter(), uiText(R.string.minimum_duration_ms)) {
                if (it.length <= 12 && it.all { c -> c in '0'..'9' }) duration = it
            }
            Section(uiText(R.string.minimum_size), uiText(R.string.filter_bytes))
            Entry(size, Modifier.fillMaxWidth().gutter(), uiText(R.string.minimum_size_b)) {
                if (it.length <= 12 && it.all { c -> c in '0'..'9' }) size = it
            }
            Note(uiText(R.string.leave_blank_or_enter_for_no))
        }
    }
    else if (open == uiText(R.string.sort))
        RecordSortSheet(f.order, { open = "" }) {
            f = f.copy(order = it)
            open = ""
        }
    else if (open == uiText(R.string.full_text_search))
        TextSearchSheet(app, f.text, { open = "" }) {
            f = f.copy(text = it)
            open = ""
        }
    else if (open != "")
        Sheet(open, { open = "" }) {
            if (open == uiText(R.string.domain_or_ip)) {
                Gap(8)
                Entry(f.host, Modifier.fillMaxWidth().gutter(), open) {
                    f = f.copy(host = it.trim(), exactHost = false)
                }
                Gap(14)
                Act(uiText(R.string.ok), Modifier.fillMaxWidth().gutter()) { open = "" }
            } else {
                if (open == uiText(R.string.content_status)) Note(uiText(R.string.large_bodies_exceed_kib_for_either))
                if (open == uiText(R.string.response_status)) Note(uiText(R.string.filter_by_the_status_received_by))
                if (open == uiText(R.string.response_type)) Note(uiText(R.string.filter_by_delivered_content_type_ignoring))
                val options =
                    when (open) {
                        uiText(R.string.marks_and_notes) -> annotationChoices
                        uiText(R.string.response_type) -> mapOf("" to uiText(R.string.any)) +
                            (rows.map { it.str("ResponseType") } + options("mime") + f.mime)
                                .filter { it.isNotEmpty() }.distinct().sorted().associateWith { it }
                        uiText(R.string.target_apps) ->
                            (listOf("") + rows.map { it.str("App") } + options("apps") + f.target).distinct().associateWith {
                                it
                            }
                        uiText(R.string.time_range) -> times.mapKeys { it.key.toString() }
                        uiText(R.string.response_status) -> statuses.mapKeys { it.key.toString() }
                        else -> contents.indices.associate { it.toString() to contents[it] }
                    }
                GroupCard {
                    options.entries.forEachIndexed { index, (key, value) ->
                        if (index > 0) DividerLine()
                        Setting(if (open == uiText(R.string.target_apps)) appName(key) else value) {
                            f =
                                when (open) {
                                    uiText(R.string.marks_and_notes) -> f.copy(annotation = key)
                                    uiText(R.string.response_type) -> f.copy(mime = key)
                                    uiText(R.string.target_apps) -> f.copy(target = key)
                                    uiText(R.string.time_range) -> f.copy(minutes = key.toInt())
                                    uiText(R.string.response_status) -> f.copy(status = key.toInt())
                                    else -> f.copy(content = key.toInt())
                                }
                            open = ""
                        }
                    }
                }
            }
        }
}

@Composable
private fun Chips(
    title: String,
    options: List<String>,
    values: Set<String>,
    change: (Set<String>) -> Unit,
) {
    var more by remember { mutableStateOf(false) }
    Section(title, uiText(R.string.select_multiple))
    val choices = if (more || options.size <= 3) options else options.take(2)
    val all =
        listOf(uiText(R.string.all)) + choices + if (choices.size == options.size) emptyList() else listOf(uiText(R.string.more))
    Column(Modifier.gutter(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        all.chunked(4).forEach { row ->
            HLine(space = 8) {
                row.forEach { name ->
                    val on =
                        name in values ||
                            name == uiText(R.string.all) && values.isEmpty() ||
                            name == uiText(R.string.more) && values.any { it !in choices }
                    Act(
                        if (name == "WebSocket") "WS" else name,
                        Modifier.weight(1f),
                        if (on) Style.Main else Style.Alt,
                        height = 40,
                        size = if (name.length > 6) 12 else 14,
                    ) {
                        when (name) {
                            uiText(R.string.all) -> change(emptySet())
                            uiText(R.string.more) -> more = true
                            else -> change(if (on) values - name else values + name)
                        }
                    }
                }
                repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}
