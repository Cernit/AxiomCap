package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import org.json.JSONArray

private val scopes = linkedMapOf(
    "all" to "全部",
    "request" to "请求",
    "response" to "响应",
    "headers" to "头与尾部",
    "requestBody" to "请求正文",
    "responseBody" to "响应正文",
    "messages" to "消息",
    "comment" to "备注",
    "tags" to "插件标签",
)

data class TextHit(
    val area: String,
    val before: String,
    val match: String,
    val after: String,
    val tab: Int,
    val messageIndex: Int,
    val version: String,
    val field: String,
)

data class TextQuery(
    val term: String = "",
    val scope: String = "all",
    val caseSensitive: Boolean = false,
    val regex: Boolean = false,
    val negative: Boolean = false,
) {
    suspend fun search(app: CapApp): TextResults {
        val session = app.viewedSession
        val index = app.plugins.tagIndex
        val readTags = scope == "all" || scope == "tags"
        if (scope == "tags") require(index.enabled) { "请先启用提供标签的插件" }
        val rows = if (readTags && index.enabled) app.viewedRows else null
        if (rows != null) index.scan(rows)
        val indexed = index.results
        val result = withContext(Dispatchers.Default) {
            var failures = 0
            val tags = rows?.let {
                val snapshot = json()
                for (row in it) {
                    val entry = indexed[row] ?: continue
                    if (entry.failed) {
                        failures++
                        // A failed plugin could have matched. Never report a definite non-match.
                        if (negative) continue
                    }
                    val texts = entry.labels.map { tag -> tag.key.text }
                    val sources = entry.labels.map { tag -> tag.source }
                    snapshot.put(row.str("ID"), JSONArray((texts + sources).distinct()))
                }
                snapshot
            }
            search(session, tags, failures)
        }
        check(session == app.viewedSession && (!readTags || index === app.plugins.tagIndex)) {
            "会话或插件已变更，请重新搜索"
        }
        return result
    }

    fun search(session: String) = search(session, null, 0)

    private fun search(session: String, tags: Json?, failures: Int): TextResults {
        val args = json(
            "Term" to term,
            "Scope" to scope,
            "CaseSensitive" to caseSensitive,
            "Regex" to regex,
            "Tags" to tags,
        )
        val reply = Bridge.invoke("search", "Session" to session, "Search" to args)
        val hits = reply.getJSONArray("Matches").objects().associate {
            it.str("ID") to TextHit(
                it.str("Area"), it.str("Before"), it.str("Match"), it.str("After"), it.optInt("Tab"),
                it.optInt("MessageIndex"), it.str("Version"), it.str("Field"),
            )
        }
        val ids = if (negative) reply.optJSONArray("Unmatched").strings() else hits.keys
        return TextResults(this, if (negative) emptyMap() else hits, reply.optInt("Count"), reply.optInt("Partial"),
            ids, tagFailures = failures)
    }
}

// This is a point-in-time filter, never a second copy of the captured bodies.
class TextResults(
    val query: TextQuery,
    val hits: Map<String, TextHit>,
    val scanned: Int,
    val partial: Int,
    val ids: Set<String> = hits.keys,
    val stale: Boolean = false,
    val tagFailures: Int = 0,
) {
    fun retained(ids: Set<String>): TextResults {
        if (this.ids.all { it in ids }) return this
        val remaining = hits.filterKeys { it in ids }
        return TextResults(query, remaining, scanned, partial, this.ids.intersect(ids), stale, tagFailures)
    }
}

@Composable
fun SearchExcerpt(hit: TextHit) {
    fun String.singleLine() = replace('\n', ' ').replace('\r', ' ')
    Text(
        buildAnnotatedString {
            withStyle(SpanStyle(color = Active, fontWeight = FontWeight.Medium)) {
                append(hit.area + "   ")
            }
            append(hit.before.singleLine())
            withStyle(SpanStyle(color = Ink, background = ColorMatch, fontWeight = FontWeight.SemiBold)) {
                append(hit.match.singleLine().ifEmpty { "│" })
            }
            append(hit.after.singleLine())
        },
        Modifier.gutter().fillMaxWidth().padding(bottom = 10.dp),
        color = Body,
        fontSize = 13.sp,
        lineHeight = 20.sp,
        maxLines = 3,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
fun TextSearchSheet(
    app: CapApp,
    current: TextResults?,
    close: () -> Unit,
    apply: (TextResults?) -> Unit,
) {
    var q by remember { mutableStateOf(current?.query ?: TextQuery()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember(q) { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    Sheet(
        "全文搜索",
        close,
        footer = {
            if (error.isNotEmpty()) Note(error, true)
            Footer(
                if (busy) "正在搜索…" else if (current?.query == q) "重新搜索" else "搜索并筛选",
                if (current != null) "移除条件" else "取消",
                { if (current != null) apply(null) else close() },
                !busy && q.term.isNotEmpty(),
            ) {
                val query = q
                busy = true
                scope.launch {
                    try {
                        val result = query.search(app)
                        if (query == q) apply(result)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (query == q) error = e.message ?: "搜索失败"
                    } finally {
                        busy = false
                    }
                }
            }
        },
    ) {
        Gap(12)
        Search(q.term, "输入要查找的内容", Modifier.gutter().fillMaxWidth()) {
            q = q.copy(term = it)
        }
        Section("搜索范围")
        Column(Modifier.gutter(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val showTags = app.plugins.tagIndex.enabled || q.scope == "tags"
            val choices = scopes.entries.filter { it.key != "tags" || showTags }
            choices.chunked(if (showTags) 3 else 4).forEach { group ->
                HLine(space = 7) {
                    group.forEach { (key, label) ->
                        Act(
                            label, Modifier.weight(1f),
                            if (q.scope == key) Style.Main else Style.Alt,
                            height = 42, size = 13,
                        ) { q = q.copy(scope = key) }
                    }
                }
            }
        }
        Gap(8)
        HLine(Modifier.gutter(), 10) {
            Label("区分大小写", Modifier.weight(1f))
            Toggle(q.caseSensitive, "区分大小写") { q = q.copy(caseSensitive = it) }
            Label("正则表达式", Modifier.weight(1f))
            Toggle(q.regex, "正则表达式") { q = q.copy(regex = it) }
        }
        if (q.scope == "tags") Note("搜索已启用插件生成的标签文字和来源插件名称。")
        if (q.regex) Note("使用 RE2 语法，不支持环视或反向引用。")
        Section("排除匹配记录") { Toggle(q.negative, "排除匹配记录") { q = q.copy(negative = it) } }
        if (q.negative) Note("只显示本次检索未命中的记录，也包含没有可读内容的记录。")
        if (current != null)
            Note("上次搜索了 ${current.scanned} 条记录（${current.partial} 条不完整），保留 ${current.ids.size} 条。")
        Note("搜索本会话在内存中的记录，与列表筛选叠加。每条显示第一处匹配，新增或变更后可重新搜索。")
        Note("只查找可读文本，支持解压预览。敏感头的值、二进制和未解析的 HTTP 片段会跳过。")
    }
}
