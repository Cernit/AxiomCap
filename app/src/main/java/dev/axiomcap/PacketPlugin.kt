package dev.axiomcap

import org.json.JSONArray

// The script API uses lower-case names and preserves each field's value order.
internal data class HeaderLine(val name: String, val index: Int)

internal data class PacketEdits(
    val body: String? = null, // null leaves the body untouched; "" clears it.
    val headers: Map<HeaderLine, String> = emptyMap(),
    val source: String = "",
) {
    val changed get() = body != null || headers.isNotEmpty()

    fun summary(label: String) = buildList {
        if (body != null) add(if (body.isEmpty()) uiText(R.string.clear_body, label) else uiText(R.string.packetplugin_replace_entire_body, label))
        if (headers.isNotEmpty()) add(uiText(R.string.packetplugin_headers, label, headers.size))
    }.joinToString(" · ")

    fun editHeader(line: HeaderLine, value: String?) =
        copy(headers = if (value == null) headers - line else headers + (line to value))

    private fun lines() = headers.map { (line, value) ->
        json("Kind" to "headerLine", "Key" to line.name, "Index" to line.index, "Value" to value)
    }

    fun toJson() = json("Body" to body, "Headers" to JSONArray(lines()), "Source" to source)

    fun compile(stage: String): PacketEdits {
        if (!changed) return PacketEdits()
        val changes = JSONArray(lines())
        if (body != null) changes.put(json("Kind" to "body", "Value" to body))
        val result = Bridge.invoke("generateScript", "Action" to stage, "Changes" to changes)
        return copy(source = result.getString("Source"))
    }

    companion object {
        fun from(j: Json) = PacketEdits(
            body = if (j.isNull("Body")) null else j.str("Body"),
            headers = j.getJSONArray("Headers").objects().associate {
                HeaderLine(it.str("Key"), it.getInt("Index")) to it.str("Value")
            },
            source = j.str("Source"),
        )
    }
}

// One list entry, scope, order and switch. Only phases with actual edits enter
// the engine, so an untouched phase cannot shadow the next matching script.
internal data class PacketPlugin(
    val request: PacketEdits = PacketEdits(),
    val response: PacketEdits = PacketEdits(),
) {
    val changed get() = request.changed || response.changed
    val summary get() = listOf(request.summary(uiText(R.string.request)), response.summary(uiText(R.string.response)))
        .filter { it.isNotEmpty() }.joinToString(" · ")

    fun toJson() = json("Request" to request.toJson(), "Response" to response.toJson())

    fun compile() = PacketPlugin(request.compile("request"), response.compile("response"))

    companion object {
        fun from(j: Json) = PacketPlugin(
            PacketEdits.from(j.getJSONObject("Request")),
            PacketEdits.from(j.getJSONObject("Response")),
        )
    }
}

internal fun UserScript.stages(): List<UserScript> {
    if (decision != null) return emptyList()
    val edits = plugin ?: return listOf(this)
    return buildList {
        if (edits.request.changed) add(copy(response = false, source = edits.request.source, plugin = null))
        if (edits.response.changed) add(copy(response = true, source = edits.response.source, plugin = null))
    }
}

internal fun packetDraft(record: Json?, response: Boolean): UserScript {
    val scope = UserScript.draft(record, response)
    return scope.copy(
        source = "",
        method = if (record == null) "GET" else scope.method,
        path = if (record == null) "/v2/items" else scope.path,
        plugin = PacketPlugin(),
    )
}
