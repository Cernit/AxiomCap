package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONArray

private val messageProtocols = listOf("", "WebSocket", "MQTT")

internal data class MessageFilter(
    val term: String = "",
    val direction: String = "",
    val kind: String = "",
    val regex: Boolean = false,
    val sensitive: Boolean = false,
    val oldest: Boolean = false,
    val protocol: Int = 0,
) {
    val protocolName get() = messageProtocols[protocol]

    fun query(session: String, ids: Collection<String>, page: Int): Json = Bridge.forRecord(
        session, "messages", "Session" to session,
        "Messages" to json(
            "IDs" to JSONArray(ids.toList()), "Direction" to direction, "Kind" to kind,
            "Protocol" to protocolName,
            "Search" to json("Term" to term, "Regex" to regex, "CaseSensitive" to sensitive),
            "Page" to page, "Oldest" to oldest,
        ),
    )
}

@Composable
internal fun SessionSubset(app: CapApp, all: Boolean, select: (Boolean) -> Unit) {
    sessionTags(app, app.visibleSource, !all && app.filter.effective.usesTags)
    if (app.filter.effective != RecordFilter() || app.category != 0) {
        Gap(8)
        Box(Modifier.gutter()) {
            Segments(listOf(uiText(R.string.current_filter), uiText(R.string.entire_session)), if (all) 1 else 0, 40) { select(it == 1) }
        }
    }
}

@Composable
internal fun MessageHistoryPage(app: CapApp, close: () -> Unit) {
    var filter by remember { mutableStateOf(MessageFilter()) }
    var options by remember { mutableStateOf(false) }
    var all by remember { mutableStateOf(false) }
    val session = app.viewedSession
    val rows = if (all) app.viewedRows else app.filteredRows
    val byID = remember(rows) {
        rows.filter { it.optInt("MessageCount") > 0 }.associateBy { it.str("ID") }
    }
    val revisions = remember(byID) { byID.mapValues { it.value.optInt("MessageCount") } }
    val currentRevisions by rememberUpdatedState(revisions)
    var page by remember(session, filter, all) { mutableIntStateOf(0) }
    var result by remember(session, filter, all, page) { mutableStateOf<Json?>(null) }
    var issue by remember(session, filter, all, page) { mutableStateOf("") }
    var kinds by remember(session, all) { mutableStateOf<Json?>(null) }
    val listState = rememberLazyListState()
    val criteria = filter
    val requestedPage = page
    LaunchedEffect(session, criteria, all, requestedPage) { listState.scrollToItem(0) }
    LaunchedEffect(session, criteria, all, requestedPage) {
        if (criteria.term.isNotEmpty()) delay(175)
        try {
            // A busy connection must not keep restarting the input debounce.
            // Finish the current query, then process the latest retained set.
            snapshotFlow { currentRevisions }.collect { snapshot ->
                val reply = withContext(Dispatchers.Default) { criteria.query(session, snapshot.keys, requestedPage) }
                page = reply.optInt("Page")
                kinds = reply.optJSONObject("Kinds")
                issue = ""
                result = reply
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            issue = e.message ?: uiText(R.string.cant_read_message)
            result = null
        }
    }
    val entries = remember(result, byID) {
        result?.optJSONArray("Items")?.objects().orEmpty().filter { it.str("ID") in byID }
    }
    val order = remember(entries) { entries.map { PreviewRef(it.str("ID"), it.optInt("Index")) } }
    val pages = result?.optInt("Pages") ?: 0
    Page(
        uiText(R.string.message_history), close,
        action = {
            Link(if (filter.oldest) uiText(R.string.filter_oldest_first) else uiText(R.string.newest_first), icon = Glyph.ArrowDownWideNarrow) {
                filter = filter.copy(oldest = !filter.oldest)
            }
        },
        footer = {
            if (pages > 1) FooterRow {
                Act(uiText(R.string.previous_page), Modifier.weight(1f), Style.Text, page > 0) { page-- }
                Label("${page + 1} / $pages", mono = true)
                Act(uiText(R.string.next_page), Modifier.weight(1f), Style.Text, page + 1 < pages) { page++ }
            }
        },
    ) {
        SessionSubset(app, all) { all = it }
        HLine(Modifier.padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 8.dp)) {
            Search(filter.term, uiText(R.string.search_message_body_or_topic), Modifier.weight(1f)) {
                if (it.codePointCount(0, it.length) <= 256) filter = filter.copy(term = it)
            }
            TinyButton(Glyph.ListFilter, uiText(R.string.filter_messages), if (filter == MessageFilter()) Body else Active) { options = true }
        }
        val directions = listOf("", "out", "in")
        Box(Modifier.gutter()) {
            Segments(listOf(uiText(R.string.both_ways), uiText(R.string.send), uiText(R.string.receive)), directions.indexOf(filter.direction), 40) {
                filter = filter.copy(direction = directions[it])
            }
        }
        val selected = listOfNotNull(
            messageProtocols[filter.protocol].ifEmpty { null },
            filter.kind.ifEmpty { null },
            if (filter.regex) uiText(R.string.regex) else null,
            if (filter.sensitive) uiText(R.string.case_sensitive) else null,
        )
        if (selected.isNotEmpty()) HLine(Modifier.gutter()) {
            Label(selected.joinToString(" · "), Modifier.weight(1f), color = Active, lines = 1)
            Link(uiText(R.string.reset)) { filter = MessageFilter() }
        }
        val current = result
        if (issue.isNotEmpty()) Note(issue, true)
        else if (current == null) {
            Gap(14)
            LoadingProgress()
        } else {
            val count = current.optInt("Count")
            val evicted = current.optInt("Total") - current.optInt("Retained")
            HLine(Modifier.gutter().heightIn(min = 48.dp)) {
                Label(uiText(R.string.messages, count), Modifier.weight(1f), bold = true)
                Label(uiText(R.string.messagehistory_connections, current.optInt("Connections")) + if (evicted > 0) uiText(R.string.messages_removed, evicted) else "",
                    color = Muted, size = 13)
            }
            DividerLine(false)
            LazyColumn(Modifier.fillMaxSize(), state = listState) {
                if (entries.isEmpty()) item {
                    Empty(Glyph.History, uiText(R.string.no_matching_messages), uiText(R.string.retained_websocket_and_mqtt_messages_from))
                }
                itemsIndexed(entries, key = { i, _ -> "${order[i].id}/${order[i].messageIndex}" }) { i, m ->
                    val row = byID.getValue(m.str("ID"))
                    Column(Modifier.fillMaxWidth().clickable { app.previewInOrder(order[i], order) }
                        .gutter().padding(vertical = 11.dp)) {
                        val outgoing = m.optBoolean("Outgoing")
                        HLine {
                            val color = if (outgoing) Blue else Green
                            IconLine(if (outgoing) Glyph.ArrowUp else Glyph.ArrowDown, color, 15)
                            Label(m.str("Kind").recordLabel(), Modifier.weight(1f), color = color, bold = true, lines = 1)
                            Label(bytes(m.optLong("Size")), mono = true, size = 12, color = Muted)
                            Label(stamp(m.optLong("At"), "HH:mm:ss.SSS"), mono = true, size = 12, color = Muted)
                        }
                        Gap(4)
                        Label(app.number(row) + " · ${m.optInt("Index")}   " + row.title() + row.str("Path").substringBefore('?'),
                            size = 12, color = Muted, mono = true, lines = 1)
                        if (m.str("Topic").isNotEmpty()) Label(m.str("Topic"), size = 13, mono = true, color = Blue, lines = 2)
                        Gap(5)
                        Label(m.str("Preview").replace('\n', ' ') + if (m.optBoolean("Partial")) " …" else "",
                            size = 14, mono = true, lines = 2)
                    }
                    DividerLine()
                }
            }
        }
    }
    if (options) {
        var draft by remember { mutableStateOf(filter) }
        val choices = kinds?.optJSONArray(messageProtocols[draft.protocol]).strings() + draft.kind
        Sheet(uiText(R.string.filter_messages), { options = false }, footer = {
            Footer(uiText(R.string.apply_filters), uiText(R.string.reset), { draft = MessageFilter() }) {
                filter = draft
                options = false
            }
        }) {
            Section(uiText(R.string.protocol))
            Box(Modifier.gutter()) {
                Segments(listOf(uiText(R.string.all), "WebSocket", "MQTT"), draft.protocol, 40) {
                    draft = draft.copy(protocol = it, kind = "")
                }
            }
            Gap(12)
            GroupCard {
                Setting(uiText(R.string.case_sensitive), trailing = {
                    Toggle(draft.sensitive, uiText(R.string.case_sensitive)) { draft = draft.copy(sensitive = it) }
                })
                DividerLine()
                Setting(uiText(R.string.regular_expression), trailing = {
                    Toggle(draft.regex, uiText(R.string.regular_expression)) { draft = draft.copy(regex = it) }
                })
            }
            Section(uiText(R.string.message_type))
            GroupCard {
                (listOf("") + choices.filter { it.isNotEmpty() }).forEach { kind ->
                    HLine(Modifier.fillMaxWidth().clickable { draft = draft.copy(kind = kind) }.gutter().heightIn(min = 46.dp)) {
                        Label(kind.recordLabel().ifEmpty { uiText(R.string.all_types) }, Modifier.weight(1f))
                        if (draft.kind == kind) IconLine(Glyph.Check, Active)
                    }
                }
            }
        }
    }
}
