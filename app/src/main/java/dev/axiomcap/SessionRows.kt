package dev.axiomcap

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.conflate
import org.json.JSONArray

// Small and offline sessions already have a complete incremental snapshot.
// Keep it until either the row or the byte budget trims this session.
internal val CapApp.pagedSession: Boolean
    get() {
        if (practice != null) return false
        val id = viewedSession
        val status = storedStatus(id) ?: return false
        return status.count > viewedRows.size || id == session && dropped > 0
    }

// Fix the source when a multi-step operation starts. A small live list
// can grow past either memory limit before the user confirms the action.
internal val CapApp.sessionSelection: Boolean
    get() = pagedSession || practice == null && debug && viewedSession == session && storedStatus(session) != null

internal data class SessionQuery(
    val session: String, val filter: RecordFilter, val category: Int,
    val through: Long = 0,
    val picker: Boolean = false, val exclude: String = "", val within: String = "",
) {
    private val now = System.currentTimeMillis()

    fun args(focus: Int = 0, anchor: String = "", limit: Int = 0, options: Boolean = false): Json {
        check(filter.text?.stale != true) { uiText(R.string.sessionrows_plugins_changed_search_again) }
        val conditions = filter.conditions(category, now)
        if (filter.query.isNotBlank()) conditions.put("inline", true)
        filter.text?.let { conditions.put("text", it.query.condition()) }
        return json("filter" to conditions, "through" to through, "focus" to focus.coerceAtLeast(0),
            "anchor" to anchor, "limit" to limit, "picker" to picker, "exclude" to exclude, "within" to within,
            "options" to options)
    }

    suspend fun page(app: CapApp, focus: Int, anchor: String = "", limit: Int = 96,
        options: Boolean = false): SessionPage = withContext(Dispatchers.IO) {
        val reply = app.recordings.read("sessionPage", session, "Read" to args(focus, anchor, limit, options))
        SessionPage(this@SessionQuery, reply)
    }

    suspend fun ids(app: CapApp): List<String> = withContext(Dispatchers.IO) {
        val request = args()
        var reply: Json
        do {
            ensureActive()
            reply = app.recordings.read("sessionIDs", session, "Read" to request)
        } while (reply.optBoolean("More"))
        check(reply.optInt("Unreadable") == 0) { uiText(R.string.some_records_unreadable_check_the_archive) }
        val ids = reply.optJSONArray("IDs")
        List(ids?.length() ?: 0) { ids!!.getString(it) }
    }
}

internal fun CapApp.sessionQuery(
    criteria: RecordFilter = filter.effective, kind: Int = category,
    through: Long = if (debug && viewedSession == session && frozenIds != null) frozenThrough else 0,
): SessionQuery {
    val textThrough = criteria.text?.through ?: 0L
    val limit = when {
        textThrough == 0L -> through
        through == 0L -> textThrough
        else -> minOf(through, textThrough)
    }
    return SessionQuery(viewedSession, criteria, kind, limit)
}

// An explicit action (select all or export) has a fixed upper bound.
// Disk sessions can have serials from another process, so only freeze a live writer.
internal fun CapApp.listSnapshot(all: Boolean = false): SessionQuery {
    val query = if (all) sessionQuery(RecordFilter(), 0) else sessionQuery()
    return if (query.through == 0L && debug && query.session == session)
        query.copy(through = snapshotRevision) else query
}

internal suspend fun CapApp.markSessionRows(session: String, selected: Set<String>, color: String): Int {
    var changed = 0
    var completed = 0
    suspend fun submit(rows: List<Json>) {
        try {
            changed += annotateSelection(session, rows, color)
            completed += rows.size
        } catch (e: IllegalStateException) {
            // Only split a rejected batch. Never resubmit an uncertain write.
            if (e.message != "annotation_batch_bytes" || rows.size < 2) throw e
            val mid = rows.size / 2
            submit(rows.subList(0, mid))
            submit(rows.subList(mid, rows.size))
        }
    }
    try {
        withContext(Dispatchers.IO) {
            for (ids in selected.asSequence().chunked(500)) {
                ensureActive()
                val rows = recordings.read("sessionTargets", session, "Read" to json("IDs" to JSONArray(ids)))
                    .getJSONArray("Rows").objects()
                submit(rows)
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val reason = mutationMessage(e.message ?: uiText(R.string.couldnt_update_marks))
        error(if (completed == 0) reason else uiText(R.string.processed_records_review_the_rest_before, completed, reason))
    } finally {
        if (changed > 0) refresh()
    }
    return changed
}

internal class SessionPage(val query: SessionQuery, raw: Json) {
    val total = raw.getInt("Total")
    val count = raw.getInt("Matched")
    val failures = raw.getInt("Failures")
    val tagFailures = raw.optInt("TagFailures")
    val unreadable = raw.optInt("Unreadable")
    val partial = raw.optInt("Partial")
    val scanned = raw.getInt("Scanned")
    val more = raw.getBoolean("More")
    val start = raw.getInt("Start")
    val focus = raw.getInt("Focus")
    val newest = raw.getInt("Newest")
    val through = raw.getLong("Through")
    val choices = raw.optJSONObject("Choices")
    val rows = raw.getJSONArray("Rows").objects()
    operator fun get(index: Int) = rows.getOrNull(index - start)
    fun indexOf(id: String) = rows.indexOfFirst { it.str("ID") == id }.let { if (it < 0) -1 else it + start }
    fun row(id: String) = rows.firstOrNull { it.str("ID") == id }
    fun nearEdge(index: Int) = index !in start until start + rows.size ||
        start > 0 && index < start + 14 || start + rows.size < count && index >= start + rows.size - 27
}

internal class SessionWindow(val query: SessionQuery) {
    var page by mutableStateOf<SessionPage?>(null)
    var issue by mutableStateOf("")
    var retry by mutableIntStateOf(0)
    var scroll: ScrollAnchor? = null
    var previewPage by mutableStateOf<SessionPage?>(null)
    var labels by mutableStateOf<Map<String, SessionLabel>>(emptyMap())
    var labelIssue by mutableStateOf("")
    val busy get() = issue.isEmpty() && page?.more != false
    fun pageFor(id: String) = page?.takeIf { it.indexOf(id) >= 0 } ?: previewPage ?: page
}

internal data class ScrollAnchor(val oldIndex: Int, val index: Int, val offset: Int)

private data class ListPosition(val index: Int, val atTop: Boolean, val revision: Long, val disk: RecordingStatus?)

// The list remains a single LazyColumn, even when the capture outgrows
// the working set. Only a moving window of native summaries crosses JNI.
// Conflate viewport changes during a fling; never cancel a running disk
// read on every incoming packet.
@Composable
internal fun rememberSessionWindow(
    app: CapApp, query: SessionQuery?, list: LazyListState, headers: Int = 1,
    initial: List<Json> = emptyList(),
): SessionWindow? {
    if (query == null) return null
    val window = remember(query) { SessionWindow(query) }
    val fallback by rememberUpdatedState(initial)
    val tags = app.plugins.tagIndex
    // A burst can move the anchor beyond the previous item count. Request
    // the new position only after composition has published the larger list.
    val showing = window.page
    SideEffect {
        val anchor = window.scroll
        if (anchor != null && window.page === showing) {
            if (!list.isScrollInProgress && list.firstVisibleItemIndex == anchor.oldIndex) {
                list.requestScrollToItem(anchor.index, anchor.offset)
            }
            window.scroll = null
        }
    }
    LaunchedEffect(window, list, tags, window.retry) {
        if (query.filter.query.isNotEmpty() || query.within.isNotEmpty()) delay(190)
        var previous: ListPosition? = null
        snapshotFlow {
            ListPosition((list.firstVisibleItemIndex - headers).coerceAtLeast(0), !list.canScrollBackward,
                app.snapshotRevision, app.storedStatus(query.session))
        }.conflate().collect { signal ->
            val last = previous
            val same = last != null && last.revision == signal.revision && last.disk == signal.disk
            if (same && window.page?.nearEdge(signal.index) == false) return@collect
            previous = signal
            var failures = 0
            var nextProgress = 0L
            do {
                val old = window.page
                val previousIndex = window.scroll?.index ?: list.firstVisibleItemIndex
                val wasAtTop = previousIndex == 0 && !list.canScrollBackward && app.selected.isEmpty()
                val index = (previousIndex - headers).coerceAtLeast(0)
                val anchor = if (wasAtTop || list.isScrollInProgress) "" else
                    (if (old != null) old[index] else fallback.getOrNull(index))?.str("ID").orEmpty()
                val next = try {
                    window.query.page(app, index, anchor)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (e.message in listOf("history_closing", "revision_conflict", "busy") && failures++ < 12) {
                        delay(90)
                        continue
                    }
                    window.issue = mutationMessage(e.message ?: uiText(R.string.cant_read_record))
                    return@collect
                }
                ensureActive()
                // A large search can advance through many batches without
                // changing a single row. Limit progress-only recompositions,
                // but always publish new matches, a moved window and the end.
                val now = android.os.SystemClock.uptimeMillis()
                if (next.more && now < nextProgress && old != null && old.count == next.count &&
                    old.start == next.start && old.through == next.through && old.focus == next.focus) {
                    yield()
                    continue
                }
                nextProgress = now + 100
                window.issue = ""
                if (anchor.isNotEmpty() && next.focus != index && !list.isScrollInProgress &&
                    (window.scroll?.index ?: list.firstVisibleItemIndex) == previousIndex &&
                    next[next.focus]?.str("ID") == anchor) {
                    // When a detail page covers the very first row, the
                    // first visible list item can still be the header.
                    val offset = window.scroll?.offset ?: list.layoutInfo.visibleItemsInfo
                        .firstOrNull { it.index == index + headers }?.offset?.unaryMinus()
                        ?: list.firstVisibleItemScrollOffset
                    window.scroll = ScrollAnchor(list.firstVisibleItemIndex, next.focus + headers, offset)
                }
                window.page = next
                if (!next.more) break
                yield()
            } while (isActive)
        }
    }
    return window
}

internal fun Json.searchExcerpt() = optJSONObject("Excerpt")?.let {
    TextHit(it.str("Area"), it.str("Before"), it.str("Match"), it.str("After"), it.optInt("Tab"),
        it.optInt("MessageIndex"), it.str("Version"), it.str("Field"))
}

internal suspend fun CapApp.readRecord(session: String, id: String): Json = withContext(Dispatchers.IO) {
    if (practice?.tokenFor(session) != null || storedStatus(session) == null) return@withContext localDetail(id)
    // Recheck in Go in case the row was just evicted. The disk lookup
    // is session-scoped, including when two archives reuse an ID.
    if (rows.any { it.str("ID") == id && it.str("Session") == session }) {
        val x = try { localDetail(id) } catch (_: IllegalStateException) { null }
        if (x?.str("Session") == session) return@withContext x
    }
    recordings.read("sessionDetail", session, "ID" to id)
}
