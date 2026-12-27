package dev.axiomcap

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val RecordingStore.core get() = CoreReader(this)

// The caller supplies a session and a source on every read. Nothing here
// consults the workspace selection, frozen list or incremental snapshot.
internal class CoreReader(private val store: RecordingStore) {
    enum class Source(val wire: String) {
        WORKING_SET("workingSet"), CLOSED_HISTORY("closedHistory"), LIVE_HISTORY("liveHistory");

        companion object { val archived = listOf(WORKING_SET, CLOSED_HISTORY) }
    }

    data class Capabilities(
        val instanceId: String, val operations: Set<String>, val sources: Set<String>,
        val maxPageSize: Int, val workingSetRowLimit: Int, val workingSetWeightBytes: Int, val queryFields: Set<String>,
        val detailFields: Set<String>,
    )

    data class Capture(
        val mode: String, val sessionId: String?, val capturePaused: Boolean, val running: Boolean,
        val switching: Boolean, val resumeGuard: Boolean, val restoreFailed: Boolean,
        val controlsTraffic: Boolean, val workspaceVisible: Boolean,
        val standby: Boolean, val startRequiresWorkspace: Boolean,
    )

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

    enum class Direction { REQUEST, RESPONSE }
    enum class Part { SUMMARY, QUERY, FORM, HEADERS, BODY, BYTES }
    data class SelectedMessage(
        val summary: Summary, val message: String, val code: Int?, val size: Long?, val retainedBytes: Int,
        val messagePartial: Boolean, val decoded: Boolean, val decompressed: Boolean, val waitMs: Long, val simulated: Boolean,
    )
    data class MessagePage(
        val source: Source, val version: String, val direction: Direction, val part: Part, val kind: String,
        val total: Int, val nextCursor: String?, val incomplete: Boolean, val truncated: Boolean,
    )
    data class Inspection(
        val page: MessagePage, val record: SelectedMessage, val fields: List<MessageField>, val notice: String,
    )
    data class Comparison(
        val page: MessagePage, val left: SelectedMessage, val right: SelectedMessage,
        val durationDeltaMs: Long?, val changed: Int, val differences: Differences,
    )

    data class Sessions(val items: List<Session>, val version: String, val nextCursor: String?, val total: Int)

    data class Records(
        val items: List<Summary>, val source: Source, val version: String, val nextCursor: String?, val total: Int,
        val matched: Int, val scanned: Int, val scanComplete: Boolean,
        val evicted: Int?, val recordingMissed: Int?, val bodyMisses: Int?,
        val incomplete: Boolean, val unreadable: Int, val unknownFailures: Int, val partialRecords: Int,
    )

    data class Examples(val count: Int, val refs: List<Ref>)
    data class SiteStats(val ref: Ref, val count: Int, val failures: Int, val routes: Int)
    data class RouteStats(val ref: Ref, val origin: Ref, val count: Int, val failures: Int, val latency: Percentiles)
    data class Relations(val sameRoute: Examples, val laterSameTarget: Examples, val replays: Examples)
    data class Report(
        val http: Int, val failures: Int, val messages: Int, val findings: Int,
        val startMs: Long, val spanMs: Long, val latency: Percentiles, val ranked: List<Pair<Ref, Long>>,
        val origins: Int, val routes: Int, val topSites: List<SiteStats>, val topRoutes: List<RouteStats>,
        val diagnosis: Map<String, Examples>, val relations: Relations?,
    )
    data class Analysis(
        val source: Source, val version: String, val nextCursor: String?, val total: Int,
        val matched: Int, val scanned: Int, val scanComplete: Boolean, val incomplete: Boolean,
        val evicted: Int?, val recordingMissed: Int?, val bodyMisses: Int?,
        val unreadable: Int, val unknownFailures: Int, val partialRecords: Int, val report: Report?,
    )

    suspend fun capabilities() = read("capabilities") {
        Capabilities(it.getString("instanceId"), it.getJSONArray("operations").strings(), it.getJSONArray("sources").strings(),
            it.getInt("maxPageSize"), it.getInt("workingSetRowLimit"), it.getInt("workingSetWeightBytes"),
            it.getJSONArray("queryFields").strings(), it.getJSONArray("detailFields").strings())
    }

    suspend fun captureStatus() = read("capture_status") {
        Capture(it.getString("mode"), it.str("sessionId").ifEmpty { null }, it.getBoolean("capturePaused"), it.getBoolean("running"),
            it.getBoolean("switching"), it.getBoolean("resumeGuard"), it.getBoolean("restoreFailed"),
            it.getBoolean("controlsTraffic"), it.getBoolean("workspaceVisible"),
            it.getBoolean("standby"), it.getBoolean("startRequiresWorkspace"))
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
        return page(sessionId, source, conditions(criteria, category, scope, nowMs, text, inline), limit, cursor)
    }

    private fun conditions(criteria: RecordFilter, category: Int, scope: TargetScope, nowMs: Long,
        text: TextQuery?, inline: Boolean): Json {
        require(criteria.text == null && criteria.tags == null && !criteria.paused)
        require(criteria.minutes == 0 || nowMs > 0)
        return criteria.conditions(category, scope, nowMs)
            .put("text", text?.condition()).put("inline", inline)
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

    suspend fun analyze(
        sessionId: String, source: Source, criteria: RecordFilter = RecordFilter(), category: Int = 0,
        scope: TargetScope = TargetScope(), nowMs: Long = 0L, text: TextQuery? = null, inline: Boolean = false,
        ref: Ref? = null, version: String? = null, limit: Int = 0, cursor: String? = null,
    ): Analysis {
        val query = json("sessionId" to sessionId, "source" to source.wire, "ref" to ref?.wire(),
            "filter" to conditions(criteria, category, scope, nowMs, text, inline),
            "version" to version, "limit" to limit, "cursor" to cursor)
        return read("records_analyze", query) { page ->
            check(page.getString("source") == source.wire && page.getString("sessionId") == sessionId)
            Analysis(source, page.getString("version"), page.str("nextCursor").ifEmpty { null }, page.getInt("total"),
                page.getInt("matched"), page.getInt("scanned"), page.getBoolean("scanComplete"),
                page.getBoolean("incomplete"), page.intOrNull("evicted"), page.intOrNull("recordingMissed"),
                page.intOrNull("bodyMisses"), page.getInt("unreadable"), page.getInt("unknownFailures"),
                page.getInt("partialRecords"), page.optJSONObject("report")?.report(page.getString("instanceId"), sessionId))
        }
    }

    private fun Json.report(instance: String, session: String): Report {
        fun ref(id: String) = Ref(instance, session, id)
        fun examples(obj: Json): Examples {
            val ids = obj.getJSONArray("ids")
            return Examples(obj.getInt("count"), List(ids.length()) { ref(ids.getString(it)) })
        }
        val sites = getJSONObject("sites")
        val groups = getJSONObject("diagnosis")
        return Report(getInt("http"), getInt("failures"), getInt("messages"), getInt("findings"),
            getLong("startMs"), getLong("spanMs"), getJSONObject("latency").percentiles(),
            getJSONArray("ranked").objects().map { ref(it.getString("id")) to it.getLong("durationMs") },
            sites.getInt("origins"), sites.getInt("routes"),
            sites.getJSONArray("topSites").objects().map {
                SiteStats(ref(it.getString("id")), it.getInt("count"), it.getInt("failures"), it.getInt("routes"))
            },
            sites.getJSONArray("topRoutes").objects().map {
                RouteStats(ref(it.getString("id")), ref(it.getString("originId")), it.getInt("count"),
                    it.getInt("failures"), it.getJSONObject("latency").percentiles())
            },
            groups.keys().asSequence().associateWith { examples(groups.getJSONObject(it)) },
            optJSONObject("relations")?.let { Relations(examples(it.getJSONObject("sameRoute")),
                examples(it.getJSONObject("laterSameTarget")), examples(it.getJSONObject("replays"))) })
    }

    data class ExtensionPage<T>(
        val total: Int, val scanned: Int, val matched: Int, val scanComplete: Boolean, val incomplete: Boolean,
        val nextCursor: String?, val report: T?, val unreadable: Int, val partialRecords: Int, val truncated: Boolean,
    )
    data class StreamItem(
        val ref: Ref, val index: Int, val atMs: Long, val size: Long, val kind: String, val protocol: String,
        val topic: String, val preview: String, val outgoing: Boolean, val partial: Boolean,
    )
    data class Streams(val connections: Int, val total: Int, val retained: Int, val count: Int, val items: List<StreamItem>)
    data class CheckGroup(val issue: Json, val examples: Examples)
    data class Checks(
        val checked: Int, val clean: Int, val failed: Int, val pending: Int, val unscanned: Int, val incomplete: Int,
        val flagged: Int, val high: Int, val findings: Int, val limited: Int, val skipped: Int, val groups: List<CheckGroup>,
    )
    data class Tags(
        val tagged: Examples, val untagged: Examples, val failed: Examples, val unscanned: Examples,
        val selected: Examples, val counts: List<Pair<PluginTag, Examples>>,
    )

    // Caller supplies the exact list query and source version. Keep a missing
    // report distinct from an empty final page during a multi-step scan.
    data class ExtensionRequest(
        val sessionId: String, val source: Source, val version: String, val criteria: RecordFilter = RecordFilter(),
        val category: Int = 0, val scope: TargetScope = TargetScope(), val nowMs: Long = 0L,
        val text: TextQuery? = null, val inline: Boolean = false, val limit: Int = 0, val cursor: String? = null,
    )

    private suspend fun <T> extension(
        q: ExtensionRequest, kind: String, args: Json, decode: (Json, (String) -> Ref) -> T,
    ): ExtensionPage<T> {
        args.put("sessionId", q.sessionId).put("source", q.source.wire).put("version", q.version)
            .put("limit", q.limit).put("cursor", q.cursor)
            .put("filter", conditions(q.criteria, q.category, q.scope, q.nowMs, q.text, q.inline))
        return read("records_$kind", args) { page ->
            check(page.getString("sessionId") == q.sessionId && page.getString("version") == q.version &&
                page.getString("source") == q.source.wire)
            val instance = page.getString("instanceId")
            ExtensionPage(page.getInt("total"), page.getInt("scanned"), page.getInt("matched"),
                page.getBoolean("scanComplete"), page.getBoolean("incomplete"), page.str("nextCursor").ifEmpty { null },
                page.optJSONObject(kind)?.let { result -> decode(result) { Ref(instance, q.sessionId, it) } },
                page.getInt("unreadable"), page.getInt("partialRecords"), page.optJSONObject(kind)?.optBoolean("truncated") == true)
        }
    }

    suspend fun messages(q: ExtensionRequest, filter: MessageFilter = MessageFilter()) =
        extension(q, "messages", json("term" to filter.term, "protocol" to filter.protocolName, "kind" to filter.kind,
            "direction" to filter.direction, "regex" to filter.regex, "caseSensitive" to filter.sensitive,
            "oldest" to filter.oldest)) { r, ref ->
            Streams(r.getInt("connections"), r.getInt("total"), r.getInt("retained"), r.getInt("count"),
                r.getJSONArray("items").objects().map {
                    StreamItem(ref(it.getString("id")), it.getInt("index"), it.getLong("atMs"), it.getLong("size"),
                        it.getString("kind"), it.getString("protocol"), it.str("topic"), it.getString("preview"),
                        it.getBoolean("outgoing"), it.getBoolean("partial"))
                })
        }

    private fun Json.examples(ref: (String) -> Ref) = Examples(getInt("count"), optJSONArray("ids").pluginStrings().map(ref))

    suspend fun checks(q: ExtensionRequest) = extension(q, "checks", json()) { r, ref ->
        Checks(r.getInt("checked"), r.getInt("clean"), r.getInt("failed"), r.getInt("pending"),
            r.getInt("unscanned"), r.getInt("incomplete"), r.getInt("flagged"), r.getInt("high"), r.getInt("findings"),
            r.getInt("limited"), r.getInt("skipped"),
            r.getJSONArray("items").objects().map { CheckGroup(it.getJSONObject("issue"), it.examples(ref)) })
    }

    suspend fun tags(q: ExtensionRequest, filter: TagFilter? = null, search: TextQuery? = null): ExtensionPage<Tags> {
        require(search == null || search.scope == "tags")
        val args = json("term" to search?.term, "regex" to search?.regex, "caseSensitive" to search?.caseSensitive,
            "negative" to search?.negative, "tags" to filter?.let {
                json("tagged" to it.tagged, "keys" to org.json.JSONArray(it.keys.map { key -> key.condition() }))
            })
        return extension(q, "tags", args) { r, ref ->
            fun group(key: String) = r.getJSONObject(key).examples(ref)
            Tags(group("tagged"), group("untagged"), group("failed"), group("unscanned"), group("selected"),
                r.getJSONArray("counts").objects().map { it.pluginTag() to it.examples(ref) })
        }
    }

    private fun Ref.wire() = json("instanceId" to instanceId, "sessionId" to sessionId, "recordId" to recordId)

    suspend fun record(ref: Ref, source: Source, version: String? = null): Detail {
        val id = ref.wire()
        return read("records_get", json("ref" to id, "source" to source.wire, "version" to version)) {
            check(it.getString("source") == source.wire)
            Detail(it.summary(), source, it.getString("version"), it.getLong("waitMs"), it.getBoolean("simulated"),
                it.getBoolean("hasRequest"), it.getBoolean("hasResponse"), it.getBoolean("hasSent"), it.getBoolean("hasDelivered"))
        }
    }

    suspend fun inspect(
        ref: Ref, source: Source, version: String, direction: Direction, part: Part,
        actual: Boolean = false, limit: Int = 0, cursor: String? = null,
    ): Inspection {
        val query = json("ref" to ref.wire(), "source" to source.wire, "version" to version,
            "direction" to direction.name.lowercase(), "part" to part.name.lowercase(), "actual" to actual,
            "limit" to limit, "cursor" to cursor)
        return read("records_inspect", query) {
            Inspection(it.messagePage(source, version, direction, part), it.getJSONObject("record").selectedMessage(ref),
                it.messageFields(), it.str("notice"))
        }
    }

    suspend fun compare(
        left: Ref, right: Ref, source: Source, version: String, direction: Direction, part: Part,
        leftActual: Boolean = false, rightActual: Boolean = false, onlyChanged: Boolean = false,
        limit: Int = 0, cursor: String? = null,
    ): Comparison {
        val query = json("left" to left.wire(), "right" to right.wire(), "source" to source.wire, "version" to version,
            "direction" to direction.name.lowercase(), "part" to part.name.lowercase(), "leftActual" to leftActual,
            "rightActual" to rightActual, "onlyChanged" to onlyChanged, "limit" to limit, "cursor" to cursor)
        return read("records_compare", query) {
            Comparison(it.messagePage(source, version, direction, part), it.getJSONObject("left").selectedMessage(left),
                it.getJSONObject("right").selectedMessage(right), if (it.isNull("durationDeltaMs")) null else it.getLong("durationDeltaMs"),
                it.getInt("changed"), it.differences())
        }
    }

    private fun Json.messagePage(source: Source, version: String, direction: Direction, part: Part): MessagePage {
        check(getString("source") == source.wire && getString("version") == version &&
            getString("direction") == direction.name.lowercase() && getString("part") == part.name.lowercase())
        return MessagePage(source, version, direction, part, getString("kind"), getInt("total"),
            str("nextCursor").ifEmpty { null }, getBoolean("incomplete"), getBoolean("truncated"))
    }

    private fun Json.selectedMessage(ref: Ref) = SelectedMessage(
        summary().also { check(it.ref == ref) }, getString("message"), intOrNull("code"),
        if (isNull("size")) null else getLong("size"), getInt("retainedBytes"), getBoolean("messagePartial"),
        getBoolean("decoded"), getBoolean("decompressed"), getLong("waitMs"), getBoolean("simulated"),
    )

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
