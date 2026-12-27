package dev.axiomcap

import java.time.ZoneId
import org.json.JSONArray

// UI indices and labels stay local. The engine, web and MCP use named values.
private val categories = listOf("all", "http", "connections", "failures")
private val contents = listOf("", "replayable", "partial", "encrypted", "modified", "replay", "blocked", "large", "findings")

internal fun ScopeRule.condition() = json("address" to address, "excluded" to excluded,
    "subdomains" to subdomains, "exact" to exact, "enabled" to enabled)

internal fun TagKey.condition() = json("pluginId" to pluginId, "text" to text)

internal fun TextQuery.condition() = json("term" to term, "scope" to scope, "caseSensitive" to caseSensitive,
    "regex" to regex, "negative" to negative)

internal fun RecordFilter.conditions(category: Int, scope: TargetScope, nowMs: Long): Json = json(
    "category" to categories[category], "order" to order.name.lowercase(), "query" to query,
    "target" to target, "host" to host, "exactHost" to exactHost,
    "sinceMs" to since, "untilMs" to until, "minutes" to minutes, "nowMs" to nowMs.takeIf { minutes > 0 },
    "timeZone" to ZoneId.systemDefault().id.takeIf { query.isNotBlank() },
    "methods" to JSONArray(methods.sorted()), "protocols" to JSONArray(protocols.sorted()),
    "status" to status, "content" to contents[content], "breakpoint" to breakpoint,
    "annotation" to annotation, "mime" to mime,
    "site" to site?.let { json("origin" to it.origin, "method" to it.method, "path" to it.path) },
    "scope" to if (inScope) JSONArray(scope.rules.map { it.condition() }) else null,
    "withResponse" to withResponse, "withParameters" to withParameters, "hideStatic" to hideStatic,
    "minMillis" to minMillis, "minBytes" to minBytes,
    "tags" to tags?.let { json("keys" to JSONArray(it.keys.map { key -> key.condition() }), "tagged" to it.tagged) },
)

// The selection is one JNI call for the whole revision. Never send summaries,
// request bodies or excerpts back to Go. A missing ID set and [] are distinct.
internal class SnapshotSelector(
    private val displayed: Boolean = false,
    private val invoke: (Json) -> Json = { Bridge.invoke("snapshot_select", "Read" to it) },
) {
    fun select(
        revision: Long, session: String, rows: List<Json>, criteria: RecordFilter, category: Int,
        scope: TargetScope, nowMs: Long, inlineHits: Set<String> = emptySet(),
        indexed: Map<Json, RowTags> = emptyMap(), subset: Boolean = false, preserveOrder: Boolean = false,
        tagVersion: Long? = null,
    ): List<Json> {
        val byId = rows.associateBy { it.getString("ID") }
        val labels = if (tagVersion == null && criteria.usesTags && indexed.isNotEmpty()) json().also { tags ->
            for ((id, row) in byId) {
                val entry = indexed[row] ?: continue
                tags.put(id, json("failed" to entry.failed, "labels" to JSONArray(entry.labels.map {
                    it.key.condition().put("source", it.source)
                })))
            }
        } else null
        val results = json(
            "withinIds" to if (subset) JSONArray(byId.keys) else null,
            "textIds" to criteria.text?.let { JSONArray(it.ids) },
            "inlineIds" to inlineHits.takeIf { it.isNotEmpty() }?.let { JSONArray(it) },
            "tags" to labels,
        )
        val reply = invoke(json("displayed" to displayed, "revision" to revision, "sessionId" to session,
            "filter" to criteria.conditions(category, scope, nowMs), "results" to results,
            "tagVersion" to tagVersion, "tagIds" to tagVersion?.let {
                JSONArray(rows.filter { it in indexed }.map { it.str("ID") })
            }))
        val ids = reply.getJSONArray("ids")
        check(reply.getLong("revision") == revision && ids.length() == reply.getInt("matched"))
        if (preserveOrder) {
            val accepted = ids.strings()
            return rows.filter { it.str("ID") in accepted }
        }
        return List(ids.length()) { byId.getValue(ids.getString(it)) }
    }
}

private val displayedSelector = SnapshotSelector(displayed = true)

// Keep frozen subsets and the published revision together during a refresh.
internal fun CapApp.selectRows(
    source: List<Json>, criteria: RecordFilter, kind: Int = 0, scope: TargetScope = analysisSettings.scope,
    inlineHits: Set<String> = emptySet(), indexed: Map<Json, RowTags> = emptyMap(),
    nowMs: Long = System.currentTimeMillis(), preserveOrder: Boolean = false,
): List<Json> {
    if (source.isEmpty() || criteria == RecordFilter() && kind == 0) return source
    val id = source.first().str("Session")
    val visit = practice?.takeIf { it.tokenFor(id) != null }
    val selector = if (visit == null) displayedSelector else SnapshotSelector(displayed = true) {
        Bridge.forRecord(id, "snapshot_select", "Read" to it)
    }
    val session = if (preserveOrder) "" else viewedSession
    val version = plugins.tagIndex.version.takeIf { criteria.usesTags && indexed.isNotEmpty() }
    fun select(rows: List<Json>, filter: RecordFilter, tagVersion: Long?) =
        selector.select(visit?.revision ?: snapshotRevision, session, rows, filter, kind, scope, nowMs, inlineHits, indexed,
            subset = preserveOrder || rows !== viewedRows, preserveOrder = preserveOrder, tagVersion = tagVersion)
    return try {
        select(source, criteria, version)
    } catch (e: IllegalStateException) {
        when {
            // Older scopes may contain duplicate or no-longer-valid addresses.
            // Narrow the input locally, leaving all other predicates and ordering in Go.
            e.message == "invalid_argument" && criteria.inScope ->
                select(source.filter(scope.matcher()), criteria.copy(inScope = false), null)
            // The plugin cache can advance before the displayed labels do.
            e.message == "revision_conflict" && version != null -> select(source, criteria, null)
            else -> throw e
        }
    }
}
