package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.suqi8.coui.kmp.basic.Text
import kotlinx.coroutines.*

private val scopes get() = linkedMapOf(
    "all" to uiText(R.string.all),
    "request" to uiText(R.string.request),
    "response" to uiText(R.string.response),
    "headers" to uiText(R.string.headers_and_trailers),
    "requestBody" to uiText(R.string.request_body),
    "responseBody" to uiText(R.string.response_body),
    "messages" to uiText(R.string.historysearch_messages),
    "comment" to uiText(R.string.notes),
    "tags" to uiText(R.string.plugin_tags),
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
        val through = if (app.debug && session == app.session && app.practice == null)
            app.frozenThrough.takeIf { app.frozenIds != null } ?: app.snapshotRevision else 0L
        val readTags = scope == "all" || scope == "tags"
        if (scope == "tags") require(index.enabled) { uiText(R.string.historysearch_enable_the_plugin_that_provides_the) }
        if (app.pagedSession) {
            // Validate with the same RE2 compiler. The paged query evaluates
            // the predicate on each record and returns only visible excerpts.
            val result = TextResults(this, emptyMap(), 0, 0, through = through)
            app.sessionQuery(RecordFilter(text = result), 0).page(app, 0, limit = 0)
            check(session == app.viewedSession) { uiText(R.string.session_changed_search_again) }
            return result
        }
        val rows = if (readTags && index.enabled) app.viewedRows else null
        val result = if (rows != null) {
            decode(index.search(session, rows, this))
        } else withContext(Dispatchers.Default) { search(session) }
        check(session == app.viewedSession && (!readTags || index === app.plugins.tagIndex)) {
            uiText(R.string.session_or_plugins_changed_search_again)
        }
        return if (through == 0L) result else TextResults(this, result.hits, result.scanned, result.partial,
            result.ids, result.stale, result.tagFailures, through)
    }

    fun search(session: String): TextResults {
        val args = json("Term" to term, "Scope" to scope, "CaseSensitive" to caseSensitive, "Regex" to regex)
        return decode(Bridge.forRecord(session, "search", "Session" to session, "Search" to args))
    }

    private fun decode(reply: Json): TextResults {
        val hits = reply.getJSONArray("Matches").objects().associate {
            it.str("ID") to TextHit(
                it.str("Area"), it.str("Before"), it.str("Match"), it.str("After"), it.optInt("Tab"),
                it.optInt("MessageIndex"), it.str("Version"), it.str("Field"),
            )
        }
        val ids = if (negative) reply.optJSONArray("Unmatched").strings() else hits.keys
        return TextResults(this, if (negative) emptyMap() else hits, reply.optInt("Count"), reply.optInt("Partial"),
            ids, tagFailures = reply.optInt("TagFailures"))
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
    val through: Long = 0L,
) {
    fun retained(ids: Set<String>): TextResults {
        if (this.ids.all { it in ids }) return this
        val remaining = hits.filterKeys { it in ids }
        return TextResults(query, remaining, scanned, partial, this.ids.intersect(ids), stale, tagFailures, through)
    }
}

@Composable
fun SearchExcerpt(hit: TextHit) {
    fun String.singleLine() = replace('\n', ' ').replace('\r', ' ')
    Text(
        buildAnnotatedString {
            withStyle(SpanStyle(color = Active, fontWeight = FontWeight.Medium)) {
                append(hit.area.recordLabel() + "   ")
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
        uiText(R.string.full_text_search),
        close,
        footer = {
            if (error.isNotEmpty()) Note(error, true)
            Footer(
                if (busy) uiText(R.string.searching) else if (current?.query == q) uiText(R.string.search_again) else uiText(R.string.search_and_filter),
                if (current != null) uiText(R.string.remove_filter) else uiText(R.string.cancel),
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
                        if (query == q) error = e.message ?: uiText(R.string.search_failed)
                    } finally {
                        busy = false
                    }
                }
            }
        },
    ) {
        Gap(12)
        Search(q.term, uiText(R.string.enter_search_text), Modifier.gutter().fillMaxWidth()) {
            q = q.copy(term = it)
        }
        Section(uiText(R.string.search_scope))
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
        Gap(12)
        GroupCard {
            HLine(Modifier.fillMaxWidth().padding(horizontal = 16.dp).heightIn(min = 56.dp), 8) {
                Label(uiText(R.string.case_sensitive), Modifier.weight(1f))
                Toggle(q.caseSensitive, uiText(R.string.case_sensitive)) { q = q.copy(caseSensitive = it) }
                Label(uiText(R.string.regular_expression), Modifier.weight(1f))
                Toggle(q.regex, uiText(R.string.regular_expression)) { q = q.copy(regex = it) }
            }
            if (q.scope == "tags") Note(uiText(R.string.search_tag_text_and_source_plugin))
            if (q.regex) Note(uiText(R.string.uses_re2_syntax_without_lookaround_or))
            DividerLine()
            Setting(uiText(R.string.exclude_matches), trailing = {
                Toggle(q.negative, uiText(R.string.exclude_matches)) { q = q.copy(negative = it) }
            })
            if (q.negative) Note(uiText(R.string.show_only_unmatched_records_including_records))
        }
        if (current != null && !app.pagedSession)
            Note(uiText(R.string.last_search_covered_records_incomplete_and, current.scanned, current.partial, current.ids.size))
        Note(uiText(R.string.search_the_current_session_alongside_list))
        Note(uiText(R.string.find_readable_text_in_headers_trailers))
    }
}
