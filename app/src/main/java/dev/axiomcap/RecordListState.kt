package dev.axiomcap

import androidx.compose.runtime.*

// Capture and History can display independent views of the same session.
// Store each filter with its category so resetting a view clears both.
internal class RecordListState(private val app: CapApp) {
    private data class Key(val session: String, val history: Boolean)
    private data class View(val filter: RecordFilter = RecordFilter(), val category: Int = 0)

    private val views = mutableStateMapOf<Key, View>()
    private val default = View()
    private val current get() = Key(app.viewedSession, app.filterSession.isNotEmpty())

    var filter: RecordFilter
        get() = (views[current] ?: default).filter
        set(value) {
            val key = current
            views[key] = (views[key] ?: default).copy(filter = value)
        }

    var category: Int
        get() = (views[current] ?: default).category
        set(value) {
            val key = current
            views[key] = (views[key] ?: default).copy(category = value)
        }

    private var inlineSearch by mutableStateOf<Pair<String, TextResults>?>(null)
    val inlineResults get() = inlineSearch?.takeIf { (id, results) ->
        id == app.viewedSession && results.query.term == filter.effective.query.trim()
    }?.second

    // An off-thread body search can finish after the visible list changes.
    fun publishSearch(id: String, observed: List<Json>, result: TextResults) {
        if (id != app.viewedSession || result.query.term != filter.effective.query.trim()) return
        inlineSearch = id to result.retained(Changes(observed, app.viewedRows).sameNotes)
    }

    fun clearInlineSearch(id: String) {
        if (inlineSearch?.first == id) inlineSearch = null
    }

    fun reset(id: String, historyOnly: Boolean = false) {
        views.remove(Key(id, history = true))
        if (!historyOnly) views.remove(Key(id, history = false))
        clearInlineSearch(id)
    }

    fun clearCapture(id: String) {
        val key = Key(id, history = false)
        val view = views[key] ?: default
        views[key] = view.copy(filter = view.filter.copy(since = System.currentTimeMillis(), until = 0, paused = false))
    }

    private inline fun updateSearches(change: (String, TextResults) -> TextResults?) {
        for ((key, view) in views.toMap()) {
            val old = view.filter.text ?: continue
            val next = change(key.session, old)
            if (old !== next) views[key] = view.copy(filter = view.filter.copy(text = next))
        }
    }

    private val TextResults.dependsOnTags get() = query.scope == "tags" ||
        query.scope == "all" && (query.negative || hits.values.any { it.field == "tags" })

    // Retain the criterion so an expired search cannot widen an export.
    fun invalidateTagSearches() = updateSearches { _, result ->
        if (result.dependsOnTags) TextResults(result.query, emptyMap(), 0, 0, stale = true) else result
    }

    // Drop drafts and excerpts when their source records disappear or change.
    // Unmodified rows retain their object identity across native deltas.
    fun retain(previous: List<Json>, rows: List<Json>) {
        val searches = inlineSearch != null || views.values.any { it.filter.text != null }
        if (!searches && app.replayDrafts.isEmpty() && app.moments.isEmpty()) return
        val sessions = rows.mapTo(hashSetOf()) { it.str("Session") }
        app.moments.keys.toList().filterNot { it == app.session || it in sessions }.forEach { app.moments.remove(it) }
        if (!searches && app.replayDrafts.isEmpty()) return

        val changes = Changes(previous, rows)
        app.replayDrafts.values.filterNot { changes.current[it.id]?.str("Session") == it.session }
            .forEach { app.replayDrafts.remove(it.key) }
        if (!searches) return

        inlineSearch?.let { (id, result) ->
            if (id !in sessions) inlineSearch = null
            else inlineSearch = id to result.retained(changes.sameNotes)
        }
        updateSearches { id, result ->
            when {
                id !in sessions -> null
                result.dependsOnTags -> result.retained(changes.unchanged)
                result.query.scope in listOf("comment", "all") -> result.retained(changes.sameNotes)
                else -> result.retained(changes.current.keys)
            }
        }
    }

    private class Changes(previous: List<Json>, rows: List<Json>) {
        val current = rows.associateBy { it.str("ID") }
        private val old by lazy { previous.associateBy { it.str("ID") } }
        val unchanged by lazy { current.keys.filterTo(hashSetOf()) { old[it] === current[it] } }
        val sameNotes by lazy {
            if (previous === rows) current.keys else current.keys.filterTo(hashSetOf()) { id ->
                val row = current.getValue(id)
                val before = old[id]
                before != null && before.str("Session") == row.str("Session") && before.str("Comment") == row.str("Comment")
            }
        }
    }
}
