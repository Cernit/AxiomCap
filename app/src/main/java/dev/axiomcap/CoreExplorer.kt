package dev.axiomcap

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// The projection contains only displayable leaves of retained previews. Never
// reconstruct fields by parsing a summary path or a shortened UI string.
internal data class IndexedField(
    val name: String, val source: String, val kind: String, val value: String,
    val response: Boolean = false, val hidden: Boolean = false,
) {
    val title get() = name.ifEmpty { uiText(R.string.unnamed) }
    val display get() = when {
        hidden -> uiText(R.string.hidden)
        kind == "flag" -> uiText(R.string.no_value)
        value.isEmpty() -> "\"\""
        else -> value
    }

    // Match exact text across path/query/form strings and JSON numbers.
    // No coercion of 01 to 1, null to "null", or absent values to "".
    val trace get() = when {
        hidden || kind == "flag" || kind == "object" || kind == "array" || kind == "null" -> null
        else -> TraceValue(value, kind == "boolean")
    }
}

internal data class TraceValue(val text: String, val boolean: Boolean = false) {
    val display get() = if (boolean) uiText(R.string.coreexplorer_label_boolean, text) else text.ifEmpty { "\"\"" }
}

internal data class InterfaceKey(val origin: String, val method: String, val path: String, val protocol: String) {
    val host get() = origin.substringAfter("://")
    val badge get() = when (protocol) {
        "WebSocket" -> "WS"
        "gRPC" -> "RPC"
        "MQTT" -> "MQTT"
        else -> method
    }
    val type get() = if (protocol == "static") uiText(R.string.label_static) else protocol
}

internal data class AnalysisEvent(
    val id: String, val at: Long, val route: InterfaceKey, val fields: List<IndexedField>,
    val path: String = route.path, val code: Int = 0, val grpc: String = "", val partial: Boolean = false, val offset: Long = 0,
    val index: Int = 0, val kind: String = "", val outgoing: Boolean = false,
) {
    val message get() = index > 0
    val key get() = "$id:$index"
    val number get() = "#" + id.take(5) + if (message) uiText(R.string.message, index) else ""
    val status get() = when {
        message -> if (outgoing) uiText(R.string.send) else uiText(R.string.receive)
        grpc.isNotEmpty() -> "gRPC $grpc"
        code > 0 -> code.toString()
        route.protocol == "MQTT" -> uiText(R.string.connections)
        else -> uiText(R.string.no_response)
    }

    fun ref(tab: Int = -1) = PreviewRef(id, index, if (message) -1 else tab)
}

internal class Occurrence(val event: AnalysisEvent, val field: IndexedField) {
    fun ref() = event.ref(if (field.response) 2 else 1)
    val side get() = when {
        event.message -> event.status
        field.response -> uiText(R.string.response)
        else -> uiText(R.string.request)
    }
}

internal class InterfaceGroup(val route: InterfaceKey, val events: List<AnalysisEvent>, val samples: List<Occurrence>) {
    val records = events.filterNot { it.message }
    fun matches(term: String) = term.isEmpty() || route.origin.contains(term, true) ||
        route.method.contains(term, true) || route.path.contains(term, true) ||
        events.any { it.path.contains(term, true) } || samples.any { it.field.name.contains(term, true) }
}

internal class AnalysisIndex(
    val events: List<AnalysisEvent>, val total: Int, val missing: Int, val connections: Int, val limited: Boolean,
) {
    val records = events.filterNot { it.message }
    // Empty stream handshakes remain available from the interface profile.
    // They should not create a second operation step beside each message.
    private val streams = events.filter { it.message }.mapTo(mutableSetOf()) { it.id }
    val timeline = events.filter { it.message || it.id !in streams || it.fields.isNotEmpty() }
    val fields = events.flatMap { e -> e.fields.map { Occurrence(e, it) } }
    val routes = fields.groupBy { it.event.route }.let { samples ->
        events.groupBy { it.route }.mapValues { (key, rows) -> InterfaceGroup(key, rows, samples[key].orEmpty()) }
    }
    val incomplete = limited || missing > 0 || records.any { it.partial }
}

private fun Json.indexedFields() = optJSONArray("Fields")?.objects().orEmpty().map {
    IndexedField(it.str("Name"), it.str("Source"), it.str("Kind"), it.str("Value"),
        it.optBoolean("Response"), it.optBoolean("Hidden"))
}

internal suspend fun readAnalysisIndex(
    root: String, session: String, rows: List<Json>?, merge: Boolean,
): AnalysisIndex = withContext(Dispatchers.Default) {
    val request = json("sessionId" to session)
    if (rows == null) request.put("archive", true)
    else request.put("rows", Json().apply {
        rows.forEach { row -> put(row.getString("ID"), row.getLong("RowVersion")) }
    })
    val report = Bridge.forRecord(session, "snapshot_explore", "Path" to root, "Read" to request)
    val events = buildList {
        // The engine prioritizes newest records when applying its budgets.
        // Restore capture order before the stable time sort for tied timestamps.
        for (row in report.optJSONArray("Rows")?.objects().orEmpty().asReversed()) {
            val path = row.str("Path")
            val route = InterfaceKey(row.str("Origin"), row.str("Method"),
                if (merge) row.str("Pattern").ifEmpty { path } else path, row.str("Protocol"))
            val record = AnalysisEvent(row.str("ID"), row.getLong("At"), route, row.indexedFields(),
                path, row.optInt("Code"), row.str("GRPC"), row.optBoolean("Partial"), row.optLong("Offset"))
            add(record)
            for (m in row.optJSONArray("Messages")?.objects().orEmpty()) {
                add(record.copy(at = m.optLong("At").takeIf { it > 0 } ?: record.at, index = m.getInt("Index"),
                    outgoing = m.optBoolean("Outgoing"), kind = m.str("Kind"), fields = m.indexedFields()))
            }
        }
    }.sortedBy { it.at }
    AnalysisIndex(events, report.getInt("Total"), report.getInt("Missing"),
        report.getInt("Connections"), report.getBoolean("Limited"))
}
