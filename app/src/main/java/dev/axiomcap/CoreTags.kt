package dev.axiomcap

import androidx.compose.runtime.*
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal fun Json.pluginTag() = PluginTag(TagKey(getString("pluginId"), getString("text")), str("color"), getString("source"))

// Views register demand only. Coalesce visible rows and whole-session
// requests in the application scope, including while the Activity is gone.
// Go owns plugin selection, execution, cancellation, caching and search.
internal class PluginTagIndex(
    private val app: CapApp,
    val actions: List<PluginAction>,
    val version: Long,
    private val practice: String? = null,
    private val invoke: (String, Json) -> Json = { token, args ->
        Bridge.invoke("snapshot_tags", "Practice" to practice, "Token" to token, "Read" to args)
    },
) {
    val enabled get() = actions.isNotEmpty()
    private val cache = mutableStateMapOf<Json, RowTags>()
    val results get() = cache.toMap()
    private val pending = linkedSetOf<Json>()
    private val batch = Mutex()
    private var worker: Job? = null
    var issue by mutableStateOf("")
        private set

    fun retain(rows: List<Json>) {
        if (cache.isEmpty() && pending.isEmpty()) return
        val alive = rows.toHashSet()
        cache.keys.retainAll(alive)
        pending.retainAll(alive)
    }

    fun cancel() {
        worker?.cancel()
        pending.clear()
        cache.clear()
    }

    fun request(rows: List<Json>) {
        if (!enabled || this !== app.plugins.tagIndex) return
        rows.filterNotTo(pending) { it in cache }
        if (pending.isEmpty() || worker?.isActive == true) return
        issue = ""
        worker = app.tasks.launch {
            try {
                while (pending.isNotEmpty()) {
                    delay(16)
                    val requested = pending.toList()
                    pending.clear()
                    scan(requested)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalStateException) {
                issue = if (e.message == "revision_conflict") uiText(R.string.plugins_changed_refresh) else uiText(R.string.tag_scan_interrupted_retry)
            }
        }
    }

    suspend fun scan(rows: List<Json>) {
        if (!enabled) return
        batch.withLock {
            val missing = rows.filterNot { it in cache }
            if (missing.isNotEmpty()) read(missing)
        }
    }

    suspend fun search(session: String, rows: List<Json>, query: TextQuery): Json =
        batch.withLock { read(rows, session, query).getJSONObject("search") }

    private suspend fun read(rows: List<Json>, session: String? = null, query: TextQuery? = null): Json {
        val token = UUID.randomUUID().toString()
        val (reply, labels) = withContext(Dispatchers.IO) {
            val ids = json()
            for (row in rows) {
                val revision = row.optLong("RowVersion")
                check(revision > 0) { uiText(R.string.records_changed_refresh_and_retry) }
                ids.put(row.getString("ID"), revision)
            }
            val args = json("rows" to ids, "version" to version, "sessionId" to session, "search" to query?.condition())
            val result = suspendCancellableCoroutine<Json> { continuation ->
                continuation.invokeOnCancellation { Bridge.bytes("cancel_tags", "Practice" to practice, "Token" to token) }
                if (continuation.isActive) continuation.resumeWith(runCatching { invoke(token, args) })
            }
            val values = result.getJSONObject("rows")
            result to buildMap {
                for (row in rows) {
                    val tags = values.optJSONObject(row.str("ID")) ?: continue
                    put(row, RowTags(tags.getJSONArray("labels").objects().map { it.pluginTag() }, tags.getBoolean("failed")))
                }
            }
        }
        check(version == app.plugins.tagIndex.version) { "revision_conflict" }
        val alive = (if (practice == null) app.rows else app.practice?.rows.orEmpty()).toHashSet()
        cache.putAll(labels.filterKeys { it in alive })
        issue = ""
        if (query != null) check(labels.size == rows.size && labels.keys.all { it in alive }) {
            uiText(R.string.records_changed_during_search_search_again)
        }
        return reply
    }
}
