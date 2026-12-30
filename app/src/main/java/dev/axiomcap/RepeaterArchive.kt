package dev.axiomcap

import androidx.compose.runtime.*
import kotlinx.coroutines.*
import org.json.JSONArray

internal val Json.archiveOnly get() = optBoolean("ArchiveOnly")

// Archive summaries belong to a single selected workspace. They never enter
// the engine's live snapshot, acquire a row version or become editable.
internal class RepeaterArchive(private val app: CapApp) {
    private data class Selection(val status: RecordingStatus, val originals: List<String>)
    private var selection: Selection? = null
    private var job: Job? = null
    private var archived by mutableStateOf<List<Json>>(emptyList())
    var loading by mutableStateOf(false)
        private set
    var issue by mutableStateOf("")
        private set

    val records by derivedStateOf {
        val live = app.rows
        if (archived.isEmpty()) live else {
            val session = archived.first().str("Session")
            val ids = live.asSequence().filter { it.str("Session") == session }.map { it.str("ID") }.toHashSet()
            (live + archived.filterNot { it.str("ID") in ids }).sortedByDescending { it.optLong("At") }
        }
    }

    fun load(id: String, links: List<RepeaterLink>, retry: Boolean = false) {
        val file = app.saved.find { it.session == id }
        val next = if (file == null || file.status.closing || app.debug && app.session == id) null else {
            val live = app.rows.asSequence().filter { it.str("Session") == id }.map { it.str("ID") }.toHashSet()
            if (file.count <= live.size && file.status.warning.isBlank()) null
            else Selection(file.status, links.map { it.id }.filterNot(live::contains))
        }
        if (selection == next && !retry) return
        job?.cancel()
        if (selection?.status?.id != next?.status?.id) archived = emptyList()
        selection = next
        issue = ""
        loading = next != null
        if (next == null) return
        job = app.tasks.launch {
            try {
                val (rows, partial) = withContext(Dispatchers.IO) { read(id, next.originals) }
                if (selection !== next) return@launch
                archived = rows
                if (partial) issue = uiText(R.string.some_archived_records_were_unreadable_showing)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (selection === next) issue = uiText(R.string.cant_read_this_sessions_replay_archive)
            } finally {
                if (selection === next) loading = false
            }
        }
    }

    private suspend fun read(id: String, originals: List<String>): Pair<List<Json>, Boolean> {
        val rows = linkedMapOf<String, Json>()
        var partial = false
        suspend fun page(vararg args: Pair<String, Any?>): Int {
            currentCoroutineContext().ensureActive()
            val data = app.recordings.read("recordPage", id, "Action" to "repeater", *args)
            if (data.optBoolean("Partial")) partial = true
            for (row in data.getJSONArray("Rows").objects()) {
                check(row.str("Session") == id && row.str("ID").isNotBlank())
                rows[row.str("ID")] = row.put("ArchiveOnly", true).put("IsHTTP", true)
            }
            return data.getInt("Next")
        }
        var offset = 0
        while (true) {
            val next = page("Rev" to offset)
            if (next == 0) break
            check(next > offset)
            offset = next
        }
        // A recorded send can predate the source list. Its parent stays
        // available for inspection without becoming another list entry.
        val sources = originals.toMutableSet()
        for (row in rows.values) {
            if (row.str("RepeaterID").isNotEmpty() && row.str("Parent").isNotEmpty()) sources.add(row.str("Parent"))
        }
        for (ids in sources.filterNot(rows::containsKey).chunked(80)) {
            page("Read" to json("IDs" to JSONArray(ids)))
        }
        return rows.values.toList() to partial
    }
}
