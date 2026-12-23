package dev.axiomcap

import org.json.JSONArray

internal data class Percentiles(val count: Int, val p50: Long?, val p95: Long?, val longest: Long?) {
    constructor(old: Latencies) : this(old.count, old.percentile(50), old.percentile(95), old.percentile(100))
}

internal fun Json.percentiles() = Percentiles(getInt("count"),
    if (isNull("p50Ms")) null else getLong("p50Ms"),
    if (isNull("p95Ms")) null else getLong("p95Ms"),
    if (isNull("longestMs")) null else getLong("longestMs"))

internal data class RowAnalysis(
    val rows: List<Json>, val ranked: List<Json>, val failures: Int, val messages: Int, val findings: Int,
    val start: Long, val span: Long, val latency: Percentiles,
    val routes: List<Pair<Route, Percentiles>> = emptyList(),
)

internal data class RowRelations(
    val sameRoute: List<Json>, val laterSameTarget: List<Json>, val replays: List<Json>,
)

// Bind the result to the actual objects in this composition. A concurrent
// incremental refresh must never replace a displayed row during drill-down.
internal class SnapshotAnalysis(
    private val revision: Long, private val rows: List<Json>,
    private val invoke: (Json) -> Json = { Bridge.invoke("snapshot_analyze", "Read" to it) },
) {
    private val byId = rows.associateBy { it.getString("ID") }

    private fun read(kind: String, vararg fields: Pair<String, Any?>): Json? {
        val session = rows.firstOrNull()?.str("Session") ?: return null
        val args = json("revision" to revision, "sessionId" to session, "ids" to JSONArray(byId.keys), "kind" to kind, *fields)
        return try {
            invoke(args).also { check(it.getLong("revision") == revision) }
        } catch (e: IllegalStateException) {
            if (e.message != "revision_conflict") throw e
            null
        }
    }

    fun checks(summaryOnly: Boolean = false) = read(if (summaryOnly) "checkCounts" else "checks")?.getJSONObject("checks")

    fun tags(version: Long) = read("tags", "tagVersion" to version)?.getJSONObject("tags")

    private fun JSONArray?.records() = if (this == null) emptyList() else List(length()) { byId.getValue(getString(it)) }

    private fun Json.route(): Route {
        val scope = getJSONObject("scope")
        val codes = getJSONArray("codes")
        return Route(SiteScope(scope.getString("origin"), scope.getString("method"), scope.str("path")),
            getJSONArray("ids").records(), getInt("failures"), getLong("slowestMs"), List(codes.length()) { codes.getInt(it) })
    }

    fun sites(term: String = "", errorsFirst: Boolean = false): List<Site> {
        val result = read("sites", "term" to term, "errorsFirst" to errorsFirst)
            ?: return observedSites(rows, term, errorsFirst)
        return result.optJSONArray("sites")?.objects().orEmpty().map { site ->
            val routes = site.getJSONArray("routes").objects().map { it.route() }
            Site(routes.first().scope.origin, routes, site.getInt("count"), site.getInt("failures"))
        }
    }

    fun summary(waterfall: Boolean = false): RowAnalysis {
        val result = read(if (waterfall) "timeline" else "overview") ?: return legacyAnalysis(rows, waterfall)
        val overview = result.getJSONObject("overview")
        return RowAnalysis(overview.optJSONArray("timeline").records(),
            overview.getJSONArray("ranked").objects().map { byId.getValue(it.getString("id")) },
            overview.getInt("failures"), overview.getInt("messages"), overview.getInt("findings"),
            overview.getLong("startMs"), overview.getLong("spanMs"), overview.getJSONObject("latency").percentiles(),
            result.optJSONArray("routes")?.objects().orEmpty().map { it.route() to it.getJSONObject("latency").percentiles() })
    }

    fun diagnosis(): Map<String, List<Json>> {
        val result = read("diagnosis") ?: return legacyDiagnosis(rows)
        val groups = result.optJSONObject("diagnosis") ?: return emptyMap()
        return groups.keys().asSequence().associateWith { groups.getJSONObject(it).getJSONArray("ids").records() }
    }

    fun relations(source: Json): RowRelations {
        val id = source.str("ID")
        val result = if (id in byId) read("relations", "recordId" to id) else null
        if (result == null) {
            val same = relatedRequests(source, rows)
            return RowRelations(same, same.filter {
                it.str("Path") == source.str("Path") && it.optLong("At") > source.optLong("At")
            }.sortedBy { it.optLong("At") }, replayFamily(rows, source))
        }
        val links = result.getJSONObject("relations")
        fun group(name: String) = links.getJSONObject(name).getJSONArray("ids").records()
        return RowRelations(group("sameRoute"), group("laterSameTarget"), group("replays"))
    }
}

// Compatibility path for a replaced snapshot. Keep the old predicates
// independent of the native results for same-revision instrumentation tests.
internal fun legacyAnalysis(rows: List<Json>, waterfall: Boolean): RowAnalysis {
    val timeline = if (waterfall) RequestTimeline(rows) else null
    val http = timeline?.rows ?: rows.filter { it.http() }.sortedBy { it.optLong("At") }
    val ranked = (timeline?.rows ?: rows.filter { it.http() }).filter { it.measuredResponse() }
        .sortedByDescending { it.optLong("Duration") }
    val start = http.firstOrNull()?.optLong("At") ?: 0L
    val source = timeline?.rows ?: rows
    return RowAnalysis(http, ranked, source.count(Json::isFailure), source.sumOf { it.optInt("MessageCount") },
        source.sumOf { it.optJSONArray("Findings")?.length() ?: 0 }, start,
        http.maxOfOrNull { it.optLong("At") - start + it.elapsedMillis() } ?: 0L,
        Percentiles(timeline?.latency ?: Latencies(ranked)),
        timeline?.routes.orEmpty().map { it.first to Percentiles(it.second) })
}
