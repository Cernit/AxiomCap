package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.LinearProgressIndicator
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
            Segments(listOf("当前筛选", "整个会话"), if (all) 1 else 0, 40) { select(it == 1) }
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
            issue = e.message ?: "无法读取消息"
            result = null
        }
    }
    val entries = remember(result, byID) {
        result?.optJSONArray("Items")?.objects().orEmpty().filter { it.str("ID") in byID }
    }
    val order = remember(entries) { entries.map { PreviewRef(it.str("ID"), it.optInt("Index")) } }
    val pages = result?.optInt("Pages") ?: 0
    Page(
        "消息历史", close,
        action = {
            Link(if (filter.oldest) "最早在前" else "最新在前", icon = Glyph.ArrowDownWideNarrow) {
                filter = filter.copy(oldest = !filter.oldest)
            }
        },
        footer = {
            if (pages > 1) FooterRow {
                Act("上一页", Modifier.weight(1f), Style.Text, page > 0) { page-- }
                Label("${page + 1} / $pages", mono = true)
                Act("下一页", Modifier.weight(1f), Style.Text, page + 1 < pages) { page++ }
            }
        },
    ) {
        SessionSubset(app, all) { all = it }
        HLine(Modifier.padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 8.dp)) {
            Search(filter.term, "搜索消息正文或主题", Modifier.weight(1f)) {
                if (it.codePointCount(0, it.length) <= 256) filter = filter.copy(term = it)
            }
            TinyButton(Glyph.ListFilter, "筛选消息", if (filter == MessageFilter()) Body else Active) { options = true }
        }
        val directions = listOf("", "out", "in")
        Box(Modifier.gutter()) {
            Segments(listOf("双向", "发送", "接收"), directions.indexOf(filter.direction), 40) {
                filter = filter.copy(direction = directions[it])
            }
        }
        val selected = listOfNotNull(
            messageProtocols[filter.protocol].ifEmpty { null },
            filter.kind.ifEmpty { null },
            if (filter.regex) "正则" else null,
            if (filter.sensitive) "区分大小写" else null,
        )
        if (selected.isNotEmpty()) HLine(Modifier.gutter()) {
            Label(selected.joinToString(" · "), Modifier.weight(1f), color = Active, lines = 1)
            Link("重置") { filter = MessageFilter() }
        }
        val current = result
        if (issue.isNotEmpty()) Note(issue, true)
        else if (current == null) {
            Gap(14)
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else {
            val count = current.optInt("Count")
            val evicted = current.optInt("Total") - current.optInt("Retained")
            HLine(Modifier.gutter().heightIn(min = 48.dp)) {
                Label("$count 条消息", Modifier.weight(1f), bold = true)
                Label("${current.optInt("Connections")} 条连接" + if (evicted > 0) " · 已移出 $evicted 条消息" else "",
                    color = Muted, size = 13)
            }
            DividerLine(false)
            LazyColumn(Modifier.fillMaxSize(), state = listState) {
                if (entries.isEmpty()) item {
                    Empty(Glyph.History, "暂无匹配消息", "显示当前会话中保留的 WebSocket 和 MQTT 消息。搜索只检查可读文本和主题。")
                }
                itemsIndexed(entries, key = { i, _ -> "${order[i].id}/${order[i].messageIndex}" }) { i, m ->
                    val row = byID.getValue(m.str("ID"))
                    Column(Modifier.fillMaxWidth().clickable { app.previewInOrder(order[i], order) }
                        .gutter().padding(vertical = 11.dp)) {
                        val outgoing = m.optBoolean("Outgoing")
                        HLine {
                            val color = if (outgoing) Blue else Green
                            IconLine(if (outgoing) Glyph.ArrowUp else Glyph.ArrowDown, color, 15)
                            Label(m.str("Kind"), Modifier.weight(1f), color = color, bold = true, lines = 1)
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
        Sheet("筛选消息", { options = false }, footer = {
            Footer("应用筛选", "重置", { draft = MessageFilter() }) {
                filter = draft
                options = false
            }
        }) {
            Section("协议")
            Box(Modifier.gutter()) {
                Segments(listOf("全部", "WebSocket", "MQTT"), draft.protocol, 40) {
                    draft = draft.copy(protocol = it, kind = "")
                }
            }
            Section("区分大小写") { Toggle(draft.sensitive, "区分大小写") { draft = draft.copy(sensitive = it) } }
            Section("正则表达式") { Toggle(draft.regex, "正则表达式") { draft = draft.copy(regex = it) } }
            Section("消息类型")
            (listOf("") + choices.filter { it.isNotEmpty() }).forEach { kind ->
                HLine(Modifier.fillMaxWidth().clickable { draft = draft.copy(kind = kind) }.gutter().heightIn(min = 46.dp)) {
                    Label(kind.ifEmpty { "全部类型" }, Modifier.weight(1f))
                    if (draft.kind == kind) IconLine(Glyph.Check, Active)
                }
            }
        }
    }
}
