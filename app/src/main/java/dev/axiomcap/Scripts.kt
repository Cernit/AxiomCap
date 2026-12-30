package dev.axiomcap

import androidx.compose.runtime.Composable
import org.json.JSONArray

internal const val MAX_SCRIPTS = 16

internal fun scriptExample(response: Boolean): String =
    if (response)
        """
        console.log(request.url, response.status)
        response.headers["x-debug"] = "AxiomCap"
        """.trimIndent()
    else
        """
        console.log(request.method, request.url)
        request.headers["x-debug"] = "AxiomCap"
        """.trimIndent()

internal data class UserScript(
    val id: String = "",
    val name: String = "",
    val response: Boolean = true,
    val source: String = scriptExample(response),
    val enabled: Boolean = false,
    val host: String = "",
    val path: String = "",
    val method: String = "",
    val appId: String = "",
    val changes: List<Rewrite> = emptyList(),
    val plugin: PacketPlugin? = null,
    val ip: String = "",
    val header: String = "",
) {
    val decision = changes.singleOrNull()?.kind?.takeIf { it.decision }
    val hasScope get() = listOf(appId, host, ip, method, path, header).any { it.isNotBlank() }
    val quick get() = changes.isNotEmpty()
    val phase get() = when {
        decision != null -> decision.title
        plugin == null -> if (response) uiText(R.string.before_delivery) else uiText(R.string.before_request)
        plugin.request.changed && plugin.response.changed -> uiText(R.string.request_and_response)
        plugin.request.changed -> uiText(R.string.before_request)
        else -> uiText(R.string.before_delivery)
    }
    val scope get() = if (decision != null) decisionRule().apply {
        if (header.isNotEmpty()) put("Header", uiText(R.string.has_request_header_condition))
    }.conditions() else listOf(
        appId.ifEmpty { uiText(R.string.apps_in_scope) },
        method.ifEmpty { uiText(R.string.all_methods) },
        host.ifEmpty { uiText(R.string.all_hosts) } + path,
    ).joinToString("  ·  ")

    fun normalized() = copy(
        name = name.trim().ifBlank {
            if (decision != null) decision.title + " · " + (host.ifBlank { ip } + path).ifBlank { scope }.preview(42)
            else if (plugin != null) uiText(R.string.scripts_edit) + path.trim().ifEmpty { host.trim().ifEmpty { "HTTP" } }.preview(44)
            else {
                val stage = if (response) uiText(R.string.response) else uiText(R.string.request)
                if (quick) stage + " · " + changes.first().kind.title else uiText(R.string.default_script_name, stage)
            }
        },
        method = method.trim().uppercase(),
        host = host.trim(),
        path = path.trim(),
        appId = appId.trim(),
        ip = ip.trim(),
        header = header.trim(),
    )

    fun toJson() = json(
        "ID" to id,
        "Name" to name,
        "Action" to if (response) "response" else "request",
        "Source" to source,
        "Enabled" to enabled,
        "Host" to host,
        "Path" to path,
        "Method" to method,
        "App" to appId,
    )

    fun decisionRule() = toJson().apply {
        remove("Source")
        put("Action", requireNotNull(decision).id)
        put("IP", ip)
        put("Header", header)
    }

    fun toLocalJson() = toJson().apply {
        if (ip.isNotEmpty()) put("IP", ip)
        if (header.isNotEmpty()) put("Header", header)
        if (quick) put("Changes", JSONArray(changes.map { it.toJson() }))
        if (plugin != null) put("PacketPlugin", plugin.toJson())
    }

    fun generated(): UserScript {
        if (!quick || decision != null) return this
        val result = Bridge.invoke(
            "generateScript",
            "Action" to if (response) "response" else "request",
            "Changes" to JSONArray(changes.map { it.toJson() }),
        )
        return copy(source = result.getString("Source"))
    }

    companion object {
        fun from(j: Json) = UserScript(
            id = j.str("ID"),
            name = j.str("Name"),
            response = j.str("Action") == "response",
            source = j.str("Source"),
            enabled = j.optBoolean("Enabled"),
            host = j.str("Host"),
            path = j.str("Path"),
            method = j.str("Method"),
            appId = j.str("App"),
            ip = j.str("IP"),
            header = j.str("Header"),
            changes = j.optJSONArray("Changes")?.objects()?.map { Rewrite.from(it) }.orEmpty(),
            plugin = j.optJSONObject("PacketPlugin")?.let { PacketPlugin.from(it) },
        )

        fun blockDraft(x: Json): UserScript {
            val draft = draft(x, false)
            val numeric = draft.host.isBlank() || android.net.InetAddresses.isNumericAddress(draft.host)
            return draft.copy(source = "", changes = listOf(Rewrite(RewriteKind.BLOCK)), method = "",
                host = if (numeric) "" else draft.host,
                ip = if (numeric) x.str("IP").ifBlank { draft.host } else "")
        }

        fun draft(x: Json?, response: Boolean) = UserScript(
            response = response,
            host = x?.str("Host") ?: "shop.example.test",
            path = x?.str("Path")?.substringBefore('?')?.takeIf { it.startsWith('/') }.orEmpty(),
            method = x?.str("Method").orEmpty(),
            appId = x?.str("App")?.takeUnless { it.startsWith("UID ") || it == "AxiomCap" }.orEmpty(),
        )
    }
}

@Composable
internal fun ScriptRuns(x: Json) {
    x.optJSONArray("ScriptRuns")?.objects()?.forEach { run ->
        val phase = if (run.str("Action") == "response") uiText(R.string.response) else uiText(R.string.request)
        val result = run.str("Result")
        val duration = run.optLong("Duration").let { if (it > 0) " · $it ms" else "" }
        InfoRow(
            if (run.str("Action") == "responders") uiText(R.string.local_response) else uiText(R.string.scripts_rewrite, phase),
            "${run.str("Name")} · ${result.recordLabel()}$duration",
            color = when (result) {
                "已修改" -> Active
                "无改动" -> Body
                else -> Gold
            },
        )
    }
}
