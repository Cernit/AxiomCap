package dev.axiomcap

import android.util.JsonToken

// The four preferences are resolved together by Go on the detail read.
// Keep the old selector for a retained detail without a version map.
internal fun localDetail(id: String) = Bridge.forRecord(id, "detail", "ID" to id, "Action" to "view")

internal fun Json.viewedMessage(response: Boolean, actual: Boolean): Json? {
    val versions = optJSONObject("Versions") ?: return comparisonMessage(response, actual)
    val side = if (response) {
        if (actual) "delivered" else "response"
    } else if (actual) "sent" else "request"
    return versions.str(side).takeIf { it.isNotEmpty() }?.let(::optJSONObject)
}

internal data class MessageField(
    val kind: String, val name: String, val value: String, val raw: String?, val flag: Boolean,
    val truncated: Boolean = false,
)

internal fun Json.messageFields() = optJSONArray("fields")?.objects().orEmpty().map {
    MessageField(it.getString("kind"), it.getString("name"), it.getString("value"),
        if (it.isNull("raw")) null else it.getString("raw"), it.optBoolean("flag"), it.optBoolean("truncated"))
}

internal data class QueryPreview(val count: Int, val fields: List<MessageField>)

internal fun Json.queryPreview(message: Json): QueryPreview {
    val key = if (message === optJSONObject("Sent")) "SentQuery" else "RequestQuery"
    optJSONObject(key)?.let { return QueryPreview(it.getInt("count"), it.messageFields()) }
    val raw = message.str("URL").encodedQuery()
    return QueryPreview(raw.parameterCount(), parameters(raw).take(6).map { it.field() }.toList())
}

internal fun Json.differences(): Differences {
    val changes = if (isNull("byteChanges")) null else getInt("byteChanges")
    val fields = optJSONArray("fields")?.objects().orEmpty().map {
        FieldDiff(it.getString("name"), if (it.isNull("a")) null else it.getString("a"),
            if (it.isNull("b")) null else it.getString("b"), changes != null, it.getBoolean("changed"), it.optBoolean("truncated"))
    }
    return Differences(fields, optJSONArray("notices").strings().toList(), changes)
}

internal data class MessageInspection(
    val groups: List<ParameterGroup>, val documents: Map<Int, InspectedJson>,
)

private fun Json.document() = InspectedJson(messageFields().map { field ->
    val type = when (field.kind) {
        "string" -> JsonToken.STRING
        "number" -> JsonToken.NUMBER
        "boolean" -> JsonToken.BOOLEAN
        "object" -> JsonToken.BEGIN_OBJECT
        "array" -> JsonToken.BEGIN_ARRAY
        "null" -> JsonToken.NULL
        else -> error(uiText(R.string.unknown_json_field_type))
    }
    JsonLeaf(field.name, field.value, type)
}, str("notice"))

// Always use the frozen messages the user has on screen, even if the
// working set changes. One background JNI call for the whole operation.
// A rejected or timed-out read must not start a second, unbounded comparison.
internal class SnapshotMessages(
    private val invoke: (String, Json) -> Json = { op, args -> Bridge.invoke(op, "Read" to args) },
) {
    fun inspect(request: Json, response: Json?): MessageInspection {
        val reply = invoke("snapshot_inspect", json("request" to request, "response" to response))
        val groups = reply.optJSONArray("groups")?.objects().orEmpty().map {
            val kind = it.getString("kind")
            val title = when (kind) {
                "query" -> uiText(R.string.query_parameters)
                "form" -> uiText(R.string.form_parameters)
                "cookie" -> "Cookie"
                "setCookie" -> "Set-Cookie"
                else -> error(uiText(R.string.unknown_parameter_type))
            }
            ParameterGroup(title, it.messageFields(), it.str("notice"))
        }
        return MessageInspection(groups, buildMap {
            reply.optJSONObject("request")?.let { put(1, it.document()) }
            reply.optJSONObject("response")?.let { put(2, it.document()) }
        })
    }

    fun compare(a: Json?, b: Json?, part: ComparePart, responseRows: Pair<Json?, Json>? = null): Differences {
        val args = json("a" to a, "b" to b, "part" to part.name.lowercase())
        fun timing(row: Json?) = row?.takeIf { it.hasTiming() }?.optLong("Duration")?.takeIf { it >= 0 }
        val left = timing(responseRows?.first)
        val right = timing(responseRows?.second)
        if (responseRows != null) args.put("times", json("a" to left, "b" to right))
        val reply = invoke("snapshot_compare", args)
        val result = reply.differences()
        if (responseRows == null) return result
        val summary = reply.getJSONObject("summary").differences().fields
        val delta = if (reply.isNull("durationDeltaMs")) null else reply.getLong("durationDeltaMs")
        return result.copy(summary = summary, durationDeltaMs = delta)
    }
}

internal fun IllegalStateException.messageReadError() = when (message) {
    "timeout" -> uiText(R.string.analysis_timed_out_retry_or_view)
    "invalid_argument" -> uiText(R.string.cant_parse_this_preview_view_the)
    else -> throw this
}
