package dev.axiomcap

// Independent pre-migration expectations for same-input instrumentation tests.
private val searchFields = listOf(
    "App", "Host", "IP", "Path", "Method", "Protocol", "Source", "Connection", "RuleName", "State", "Code",
    "Transport", "Application", "ALPN", "UpstreamProtocol", "StreamID", "GRPCStatus",
    "Comment", "ResponseType", "Origin",
)

internal fun RecordFilter.select(rows: List<Json>, category: Int, included: (Json) -> Boolean = { false },
    inlineHits: Set<String> = emptySet(), indexed: Map<Json, RowTags> = emptyMap(),
    nowMs: Long = System.currentTimeMillis()): List<Json> {
    if (category == 0 && this == RecordFilter()) return rows
    val selected = rows.filter { matches(it, category, included, inlineHits, indexed, nowMs) }
    return when (order) {
        RowOrder.NEWEST -> selected
        RowOrder.OLDEST -> selected.asReversed()
        RowOrder.DURATION -> selected.sortedByDescending { it.optLong("Duration") }
        RowOrder.SIZE -> selected.sortedByDescending { it.optLong("Size") }
    }
}

internal fun RecordFilter.matches(x: Json, category: Int, included: (Json) -> Boolean = { false },
    inlineHits: Set<String> = emptySet(), indexed: Map<Json, RowTags> = emptyMap(),
    nowMs: Long = System.currentTimeMillis()): Boolean {
    val term = query.trim()
    if (
        category == 1 && !x.http() ||
            category == 2 && x.http() ||
            category == 3 && !x.isFailure()
    )
        return false
    if (since > 0 && x.optLong("At") < since || until > 0 && x.optLong("At") >= until) return false
    if (tags?.matches(indexed[x]) == false) return false
    if (site?.matches(x) == false) return false
    text?.let { if (x.str("ID") !in it.ids) return false }
    if (inScope && !included(x) || withResponse && x.clientCode() <= 0 ||
        withParameters && !x.optBoolean("HasParameters")) return false
    if (minMillis > 0 && x.optLong("Duration") < minMillis ||
        minBytes > 0 && x.optLong("Size") < minBytes) return false
    if (hideStatic && x.str("Path").substringBefore('?').substringAfterLast('.', "").lowercase() in staticTypes)
        return false
    if (mime.isNotEmpty() && mime != x.str("ResponseType")) return false
    when (annotation) {
        "" -> Unit
        "any" -> if (!x.annotated()) return false
        "note" -> if (x.str("Comment").isEmpty()) return false
        "color" -> if (x.str("Highlight").isEmpty()) return false
        else -> if (annotation != x.str("Highlight")) return false
    }
    if (target != "" && target != x.str("App")) return false
    if (exactHost && host.isNotEmpty() && !host.equals(x.str("Host"), true)) return false
    if (
        !exactHost && host.isNotEmpty() &&
            !x.str("IP").contains(host, true) && !x.str("Host").contains(host, true)
    )
        return false
    if (minutes > 0 && x.optLong("At") < nowMs - minutes * 60000L)
        return false
    if (protocols.isNotEmpty() && x.protocolTags().none { it in protocols }) return false
    if (content == 3 && !x.encryptedConnection()) return false
    if (methods.isNotEmpty() && x.str("Method") !in methods) return false
    if (status > 0 && x.clientCode() / 100 != status) return false
    if (
        content == 1 && !x.optBoolean("CanReplay") ||
            content == 2 && !x.optBoolean("Partial") ||
            content == 4 && !x.modified() ||
            content == 5 && x.str("Parent") == "" ||
            content == 6 && x.str("State") != "已阻断"
    )
        return false
    if (breakpoint && x.hits().none { it.isBreakpoint() }) return false
    return term.isEmpty() || x.str("ID") in inlineHits ||
        indexed[x]?.labels?.any { it.matches(term) } == true ||
        searchFields.any { x.str(it).contains(term, true) } ||
        x.protocolTags().any { it.contains(term, true) } ||
        x.clientCode().takeIf { it > 0 }?.toString()?.contains(term) == true ||
        (term.all { it.isDigit() || it in "- :" } &&
            stamp(x.optLong("At"), "MM-dd HH:mm:ss").contains(term))
}

private val staticTypes = setOf("css", "js", "mjs", "map", "jpg", "jpeg", "png", "webp", "svg", "avif",
    "gif", "ico", "woff", "woff2", "ttf", "eot", "otf")

internal fun TagFilter.matches(row: RowTags?): Boolean = when {
    row == null -> false // pending is not the same as untagged
    keys.isNotEmpty() -> row.labels.any { it.key in keys }
    tagged -> row.labels.isNotEmpty()
    else -> row.labels.isEmpty() && !row.failed
}
