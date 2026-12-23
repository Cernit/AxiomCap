package dev.axiomcap

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// The caller supplies a session and a source on every read. Nothing here
// consults the workspace selection, frozen list or incremental snapshot.
internal class CoreReader(private val store: RecordingStore) {
    enum class Source(val wire: String) { WORKING_SET("workingSet"), CLOSED_HISTORY("closedHistory") }

    data class Capabilities(
        val instanceId: String, val operations: Set<String>, val sources: Set<String>,
        val maxPageSize: Int, val workingSetRowLimit: Int, val workingSetWeightBytes: Int, val queryFields: Set<String>,
    )

    data class Capture(val mode: String, val sessionId: String?, val capturePaused: Boolean, val running: Boolean)

    data class Session(
        val sessionId: String, val startedMs: Long, val workingSetCount: Int,
        val historyStatus: String, val historyCount: Int?,
    )

    data class Ref(val instanceId: String, val sessionId: String, val recordId: String)

    data class Filter(
        val upstreamCode: Int? = null, val clientCode: Int? = null,
        val grpcStatus: Int? = null, val isFailure: Boolean? = null,
        val sinceMs: Long? = null, val untilMs: Long? = null,
    )

    data class Summary(
        val ref: Ref, val atMs: Long, val method: String,
        val upstreamCode: Int?, val clientCode: Int?, val grpcStatus: Int?, val isFailure: Boolean?,
        val durationMs: Long?, val partial: Boolean,
    )

    data class Detail(
        val summary: Summary, val source: Source, val version: String, val waitMs: Long, val simulated: Boolean,
        val hasRequest: Boolean, val hasResponse: Boolean, val hasSent: Boolean, val hasDelivered: Boolean,
    )

    data class Sessions(val items: List<Session>, val version: String, val nextCursor: String?, val total: Int)

    data class Records(
        val items: List<Summary>, val source: Source, val version: String, val nextCursor: String?, val total: Int,
        val matched: Int, val scanned: Int, val scanComplete: Boolean,
        val evicted: Int?, val recordingMissed: Int?, val bodyMisses: Int?,
        val incomplete: Boolean, val unreadable: Int, val unknownFailures: Int, val partialRecords: Int,
    )

    suspend fun capabilities() = read("capabilities") {
        Capabilities(it.getString("instanceId"), it.getJSONArray("operations").strings(), it.getJSONArray("sources").strings(),
            it.getInt("maxPageSize"), it.getInt("workingSetRowLimit"), it.getInt("workingSetWeightBytes"),
            it.getJSONArray("queryFields").strings())
    }

    suspend fun captureStatus() = read("capture_status") {
        Capture(it.getString("mode"), it.str("sessionId").ifEmpty { null }, it.getBoolean("capturePaused"), it.getBoolean("running"))
    }

    suspend fun sessions(limit: Int = 0, cursor: String? = null) =
        read("sessions_list", json("limit" to limit, "cursor" to cursor)) { page ->
            val items = page.getJSONArray("items").objects().map {
                Session(it.getString("sessionId"), it.getLong("startedMs"), it.getInt("workingSetCount"),
                    it.getString("historyStatus"), it.intOrNull("historyCount"))
            }
            Sessions(items, page.getString("version"), page.str("nextCursor").ifEmpty { null }, page.getInt("total"))
        }

    suspend fun records(
        sessionId: String, source: Source, filter: Filter = Filter(), limit: Int = 0, cursor: String? = null,
    ): Records {
        val conditions = json("upstreamCode" to filter.upstreamCode, "clientCode" to filter.clientCode,
            "grpcStatus" to filter.grpcStatus, "isFailure" to filter.isFailure,
            "sinceMs" to filter.sinceMs, "untilMs" to filter.untilMs)
        return page(sessionId, source, conditions, limit, cursor)
    }

    // Explicit live query for either source. Fixed text IDs and pending plugin
    // results are meaningful only to the local snapshot which produced them.
    suspend fun records(
        sessionId: String, source: Source, criteria: RecordFilter, category: Int = 0,
        scope: TargetScope = TargetScope(), nowMs: Long = 0L, text: TextQuery? = null,
        inline: Boolean = false, limit: Int = 0, cursor: String? = null,
    ): Records {
        require(criteria.text == null && criteria.tags == null && !criteria.paused)
        require(criteria.minutes == 0 || nowMs > 0)
        val conditions = criteria.conditions(category, scope, nowMs)
            .put("text", text?.condition()).put("inline", inline)
        return page(sessionId, source, conditions, limit, cursor)
    }

    private suspend fun page(sessionId: String, source: Source, conditions: Json, limit: Int, cursor: String?): Records {
        val query = json("sessionId" to sessionId, "source" to source.wire, "filter" to conditions,
            "limit" to limit, "cursor" to cursor)
        return read("records_list", query) { page ->
            check(page.getString("source") == source.wire)
            Records(page.getJSONArray("items").objects().map { it.summary() }, source, page.getString("version"),
                page.str("nextCursor").ifEmpty { null }, page.getInt("total"), page.getInt("matched"),
                page.getInt("scanned"), page.getBoolean("scanComplete"), page.intOrNull("evicted"),
                page.intOrNull("recordingMissed"), page.intOrNull("bodyMisses"),
                page.getBoolean("incomplete"), page.getInt("unreadable"), page.getInt("unknownFailures"), page.getInt("partialRecords"))
        }
    }

    suspend fun record(ref: Ref, source: Source, version: String? = null): Detail {
        val id = json("instanceId" to ref.instanceId, "sessionId" to ref.sessionId, "recordId" to ref.recordId)
        return read("records_get", json("ref" to id, "source" to source.wire, "version" to version)) {
            check(it.getString("source") == source.wire)
            Detail(it.summary(), source, it.getString("version"), it.getLong("waitMs"), it.getBoolean("simulated"),
                it.getBoolean("hasRequest"), it.getBoolean("hasResponse"), it.getBoolean("hasSent"), it.getBoolean("hasDelivered"))
        }
    }

    private fun Json.intOrNull(key: String) = if (isNull(key)) null else getInt(key)

    private fun Json.summary(): Summary {
        val ref = getJSONObject("ref")
        return Summary(Ref(ref.getString("instanceId"), ref.getString("sessionId"), ref.getString("recordId")),
            getLong("atMs"), str("method"), intOrNull("upstreamCode"), intOrNull("clientCode"), intOrNull("grpcStatus"),
            if (isNull("isFailure")) null else getBoolean("isFailure"),
            if (isNull("durationMs")) null else getLong("durationMs"), getBoolean("partial"))
    }

    private suspend fun <T> read(op: String, args: Json = json(), decode: (Json) -> T) =
        withContext(Dispatchers.IO) { decode(Bridge.invoke(op, "Path" to store.root, "Read" to args)) }
}
