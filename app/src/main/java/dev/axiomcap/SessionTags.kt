package dev.axiomcap

import android.os.SystemClock
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.conflate
import org.json.JSONArray

internal data class SessionLabel(val version: Long, val tags: RowTags)

// Read by ID so updates and changes in sort order cannot mislabel a row.
// The engine may finish only a prefix if an individual plugin is slow.
private suspend fun CapApp.readLabels(
    session: String, version: Long, ids: List<String>, consume: (Map<String, SessionLabel>) -> Unit,
) {
    var start = 0
    while (start < ids.size) {
        currentCoroutineContext().ensureActive()
        val keys = ids.subList(start, minOf(start + 32, ids.size))
        val result = recordings.read("sessionTags", session,
            "Read" to json("IDs" to JSONArray(keys), "Version" to version))
        val completed = result.getInt("Processed")
        check(completed in 1..keys.size)
        val rows = result.getJSONObject("Rows")
        consume(keys.take(completed).associateWith { id ->
            val raw = rows.getJSONObject(id)
            SessionLabel(raw.getLong("Revision"), RowTags(
                raw.optJSONArray("labels")?.objects().orEmpty().map { it.pluginTag() }, raw.getBoolean("failed")))
        })
        start += completed
    }
}

@Composable
internal fun VisibleSessionTags(app: CapApp, window: SessionWindow, list: LazyListState, headers: Int) {
    val index = app.plugins.tagIndex
    LaunchedEffect(window, list, index) {
        window.labels = emptyMap()
        window.labelIssue = ""
        if (!index.enabled) return@LaunchedEffect
        snapshotFlow {
            val page = window.page
            list.layoutInfo.visibleItemsInfo.mapNotNull { page?.get(it.index - headers) }
        }.conflate().collect { rows ->
            val missing = rows.filter {
                it.optLong("RowVersion") != 0L && it.isNull("Labels") &&
                    window.labels[it.str("ID")]?.version != it.optLong("RowVersion")
            }.map { it.str("ID") }
            if (missing.isEmpty()) return@collect
            try {
                app.readLabels(window.query.session, index.version, missing) { batch ->
                    val keep = window.page?.rows?.mapTo(hashSetOf()) { it.str("ID") }.orEmpty()
                    window.labels = (window.labels + batch).filterKeys { it in keep }
                    window.labelIssue = ""
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                window.labelIssue = uiText(R.string.some_plugin_tags_were_unreadable)
            }
        }
    }
}

// The tag picker needs counts for the whole session, independently of
// which page happens to be visible. Retain aggregates and discard each batch.
@Composable
internal fun sessionTagStats(app: CapApp): Pair<TagStats, String> {
    val index = app.plugins.tagIndex
    val query = remember(app.viewedSession, app.frozenThrough, index) { app.listSnapshot(all = true) }
    var stats by remember(query, index) { mutableStateOf(TagStats(0, 0, 0, 0, 0, emptyList())) }
    var issue by remember(query, index) { mutableStateOf("") }
    LaunchedEffect(query, index) {
        if (!index.enabled) return@LaunchedEffect
        try {
            val ids = query.ids(app)
            val groups = mutableMapOf<TagKey, TagCount>()
            var tagged = 0
            var failed = 0
            var untagged = 0
            var done = 0
            var lastUpdate = 0L
            stats = stats.copy(total = ids.size)
            app.readLabels(query.session, index.version, ids) { batch ->
                for (row in batch.values) {
                    if (row.tags.failed) failed++
                    if (row.tags.labels.isNotEmpty()) tagged++ else if (!row.tags.failed) untagged++
                    for (tag in row.tags.labels) {
                        val old = groups[tag.key]
                        groups[tag.key] = TagCount(old?.tag ?: tag, (old?.count ?: 0) + 1)
                    }
                }
                done += batch.size
                val now = SystemClock.uptimeMillis()
                if (done == ids.size || now - lastUpdate >= 180) {
                    stats = TagStats(ids.size, done, tagged, failed, untagged, groups.values.sortedWith(tagCountOrder))
                    lastUpdate = now
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            issue = mutationMessage(e.message ?: uiText(R.string.tag_statistics_interrupted_reopen_to_retry))
        }
    }
    return stats to issue
}
