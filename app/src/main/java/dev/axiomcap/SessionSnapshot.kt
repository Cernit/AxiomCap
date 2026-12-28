package dev.axiomcap

import org.json.JSONArray

// Keep only filter criteria. Result IDs, matching excerpts and native row
// revisions must be evaluated again against the reopened recording.
internal fun RecordFilter.snapshot(category: Int) = json(
    "Name" to "current", "Category" to category, "Query" to query, "Target" to target,
    "Host" to host, "Exact" to exactHost, "Minutes" to minutes, "Protocols" to JSONArray(protocols),
    "Methods" to JSONArray(methods), "Status" to status, "Content" to content, "Breakpoint" to breakpoint,
    "Annotation" to annotation, "Mime" to mime, "Order" to order.name, "Scope" to inScope,
    "Response" to withResponse, "Parameters" to withParameters, "Static" to hideStatic,
    "Millis" to minMillis, "Bytes" to minBytes, "paused" to paused, "since" to since, "until" to until,
    "Tags" to tags?.let { t -> json("Keys" to JSONArray(t.keys.map {
        json("Plugin" to it.pluginId, "Text" to it.text)
    }), "Tagged" to t.tagged) },
    "Site" to site?.let { json("Origin" to it.origin, "Method" to it.method, "Path" to it.path) },
    "Text" to text?.query?.let { json("Term" to it.term, "Field" to it.scope, "Case" to it.caseSensitive,
        "Regex" to it.regex, "Negative" to it.negative) },
)

private fun Pair<String, String>.data() = json("a" to first, "b" to second)
private fun Json.pair() = str("a") to str("b")
private fun Json.optional(key: String) = if (isNull(key)) null else getString(key)

internal fun AnalysisView.snapshot() = json(
    "route" to route?.let { json("origin" to it.origin, "method" to it.method, "path" to it.path, "type" to it.protocol) },
    "trace" to trace?.let { json("name" to it.name, "value" to it.value?.text, "boolean" to it.value?.boolean) },
    "visiting" to visiting, "operation" to operation, "merge" to merge, "protocol" to protocol,
    "search" to search, "collapsed" to JSONArray(collapsed), "field" to fieldSearch, "value" to valueSearch,
    "expanded" to expandedOrigin, "profileStatus" to profileStatus, "profileList" to profileList,
    "positions" to JSONArray(positions.map { (page, anchor) ->
        json("page" to page, "row" to anchor.first, "offset" to anchor.second)
    }),
    "byValue" to byValue, "compare" to compareMode, "records" to records?.data(),
    "operations" to operations?.data(), "sessions" to sessions?.data(),
)

internal fun AnalysisView.restore(data: Json) {
    route = data.optJSONObject("route")?.let {
        InterfaceKey(it.str("origin"), it.str("method"), it.str("path"), it.str("type"))
    }
    trace = data.optJSONObject("trace")?.let {
        TraceSelection(it.optional("name"), it.optional("value")?.let { text -> TraceValue(text, it.optBoolean("boolean")) })
    }
    visiting = data.optional("visiting")
    operation = data.optional("operation")
    merge = data.optBoolean("merge", true)
    protocol = data.str("protocol")
    search = data.str("search")
    collapsed = data.optJSONArray("collapsed").strings()
    expandedOrigin = data.optional("expanded")
    profileStatus = data.str("profileStatus")
    profileList = data.optBoolean("profileList")
    positions.clear()
    for (item in data.optJSONArray("positions")?.objects().orEmpty()) {
        positions[item.str("page")] = item.optInt("row").coerceAtLeast(0) to item.optInt("offset").coerceAtLeast(0)
    }
    fieldSearch = data.str("field")
    valueSearch = data.str("value")
    byValue = data.optBoolean("byValue")
    compareMode = data.optInt("compare").coerceIn(0, 2)
    records = data.optJSONObject("records")?.pair()
    operations = data.optJSONObject("operations")?.pair()
    sessions = data.optJSONObject("sessions")?.pair()
}

// Only changed fields are written. Original messages and response history
// remain in the recording and are never duplicated into a workspace file.
internal fun RepeaterTab.draft() = json(
    "source" to source?.id, "group" to group, "version" to version, "name" to name,
    "runs" to JSONArray(runs), "position" to position, "response" to response,
    "dirty" to hasUnsentEdits, "part" to part.name, "scheme" to scheme, "raw" to raw,
    "method" to request.method.takeUnless { it == original.method },
    "url" to request.url.takeUnless { it == original.url },
    "headers" to request.headers.takeUnless { it == original.headers },
    "body" to request.body?.takeUnless { it == original.body },
)

internal fun Json.restoreTab(number: Int, id: String, original: RepeaterRequest): RepeaterTab {
    val edited = RepeaterRequest(optional("method") ?: original.method, optional("url") ?: original.url,
        optional("headers") ?: original.headers, optional("body") ?: original.body)
    val ref = optional("source")?.let { RepeaterSource(id, it) }
    return RepeaterTab(number, ref, getString("version"), original, edited, str("name"),
        optJSONArray("runs").strings().toList(), optBoolean("dirty"), id, getString("group"),
        archivedSource = ref != null).also {
        it.restoreDisplay(RequestPart.valueOf(getString("part")), optional("raw"), getString("scheme"),
            optInt("position", -1), optBoolean("response"))
    }
}
