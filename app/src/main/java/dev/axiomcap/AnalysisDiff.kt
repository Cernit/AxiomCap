package dev.axiomcap

// A repeated request with a different response is usually a better
// starting point than two identical handshakes. Keep ties chronological.
internal fun suggestedPair(rows: List<AnalysisEvent>): Pair<String, String>? {
    val candidates = rows.filter { !it.message && it.route.protocol != "MQTT" }
    if (candidates.size < 2) return null
    val targets = mutableMapOf<Triple<InterfaceKey, String, List<IndexedField>>, AnalysisEvent>()
    val routes = mutableMapOf<InterfaceKey, AnalysisEvent>()
    var best = candidates[0].id to candidates[1].id
    var priority = 0
    for (event in candidates) {
        val request = event.fields.filterNot { it.response }
        val same = if (event.partial || request.any { it.hidden }) null else
            targets.put(Triple(event.route, event.path, request), event)
        val previous = routes.put(event.route, event)
        val other = same ?: previous ?: continue
        val content = event.fields != other.fields || event.status != other.status
        val rank = when {
            event.route.protocol == "WebSocket" -> 1
            event.route.protocol == "static" -> 2
            same != null && content -> 6
            same != null -> 5
            content -> 4
            else -> 3
        }
        if (rank > priority) {
            priority = rank
            best = other.id to event.id
        }
    }
    return best
}

internal class AlignedEvents(
    val pairs: List<Pair<AnalysisEvent, AnalysisEvent>>,
    val left: List<AnalysisEvent>, val right: List<AnalysisEvent>,
)

private data class AlignmentKey(
    val route: InterfaceKey, val path: String, val direction: Boolean?, val kind: String, val ids: List<IndexedField>,
    val query: List<IndexedField>,
)

private fun AnalysisEvent.alignmentKey(exact: Boolean): AlignmentKey {
    val ids = fields.filter {
        val key = it.name.substringAfterLast('.')
        !it.hidden && (key == "id" || key.endsWith("Id") || key.endsWith("_id") || key.endsWith("ID"))
    }
    return AlignmentKey(route, path, if (message) outgoing else null, kind, ids,
        if (exact) fields.filter { it.source == "Query" && !it.hidden } else emptyList())
}

internal fun alignOperations(a: List<AnalysisEvent>, b: List<AnalysisEvent>): AlignedEvents {
    val matches = mutableMapOf<String, AnalysisEvent>()
    val used = mutableSetOf<String>()
    // Reserve all exact matches before the positional pass. A different
    // query early in A must not steal a later record's matching sample.
    for (exact in listOf(true, false)) {
        val available = mutableMapOf<AlignmentKey, ArrayDeque<AnalysisEvent>>()
        for (row in b) if (row.key !in used) {
            available.getOrPut(row.alignmentKey(exact)) { ArrayDeque() }.addLast(row)
        }
        for (row in a) if (row.key !in matches) {
            val other = available[row.alignmentKey(exact)]?.removeFirstOrNull() ?: continue
            matches[row.key] = other
            used.add(other.key)
        }
    }
    return AlignedEvents(a.mapNotNull { row -> matches[row.key]?.let { row to it } },
        a.filter { it.key !in matches }, b.filter { it.key !in used })
}

internal data class SampleChange(val label: String, val a: String, val b: String)
private data class FieldPosition(val source: String, val name: String, val side: String)

private fun sampledValues(events: List<AnalysisEvent>): Map<FieldPosition, List<IndexedField>> = events
    .flatMap { event ->
        event.fields.filterNot { it.hidden }.map { field ->
            FieldPosition(field.source, field.title, Occurrence(event, field).side) to field
        }
    }.groupBy({ it.first }, { it.second })

internal fun sampleChanges(
    a: List<AnalysisEvent>, b: List<AnalysisEvent>, aggregate: Boolean = false,
): List<SampleChange> = buildList {
    val before = sampledValues(a)
    val after = sampledValues(b)
    fun statuses(rows: List<AnalysisEvent>) = rows.groupingBy { it.status }.eachCount()
    fun format(values: Map<String, Int>) = values.entries.joinToString(" · ", limit = 4) {
        if (it.value > 1) "${it.key} × ${it.value}" else it.key
    }
    val sa = statuses(a)
    val sb = statuses(b)
    val statusChange = if (sa == sb) null else SampleChange(uiText(R.string.status), format(sa), format(sb))
    if (!aggregate && statusChange != null) add(statusChange)
    for (position in before.keys + after.keys) {
        val left = before[position].orEmpty()
        val right = after[position].orEmpty()
        val equal = if (aggregate) left.toSet() == right.toSet() else left == right
        if (equal) continue
        fun display(fields: List<IndexedField>) = (if (aggregate) fields.distinct() else fields)
            .joinToString(" · ", limit = 4) {
                if (it.kind == "string" && it.value.isNotEmpty()) "\"${it.value}\"" else it.display
            }.ifEmpty { "—" }
        // Put newly seen or missing values first. Otherwise a long shared
        // prefix could hide the actual difference in the four-value preview.
        fun prioritize(source: List<IndexedField>, other: List<IndexedField>): List<IndexedField> {
            if (!aggregate || source.size <= 4) return source
            val common = other.toSet()
            return source.sortedBy { it in common }
        }
        add(SampleChange("${position.side} · ${position.source} · ${position.name}",
            display(prioritize(left, right)), display(prioritize(right, left))))
    }
    if (aggregate && statusChange != null) add(statusChange)
}

internal data class RouteDelta(
    val route: InterfaceKey, val a: InterfaceGroup?, val b: InterfaceGroup?, val changes: List<SampleChange>,
)

internal fun sessionChanges(a: AnalysisIndex, b: AnalysisIndex) = (b.routes.keys + a.routes.keys).mapNotNull { key ->
    val before = a.routes[key]
    val after = b.routes[key]
    val changes = if (before == null || after == null) emptyList()
        else sampleChanges(before.events, after.events, aggregate = true)
    if (changes.isEmpty() && before?.records?.size == after?.records?.size) null
    else RouteDelta(key, before, after, changes)
}
