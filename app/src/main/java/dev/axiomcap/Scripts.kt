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
) {
    val quick get() = changes.isNotEmpty()
    val phase get() = when {
        plugin == null -> if (response) "响应交付前" else "请求发送前"
        plugin.request.changed && plugin.response.changed -> "请求和响应"
        plugin.request.changed -> "请求发送前"
        else -> "响应交付前"
    }
    val scope get() = listOf(
        appId.ifEmpty { "抓包范围内的应用" },
        method.ifEmpty { "所有方法" },
        host.ifEmpty { "所有主机" } + path,
    ).joinToString("  ·  ")

    fun normalized() = copy(
        name = name.trim().ifBlank {
            if (plugin != null) "改包 · " + path.trim().ifEmpty { host.trim().ifEmpty { "HTTP" } }.preview(44)
            else (if (response) "响应" else "请求") + if (quick) " · " + changes.first().kind.title else "脚本"
        },
        method = method.trim().uppercase(),
        host = host.trim(),
        path = path.trim(),
        appId = appId.trim(),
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

    // Keep form data local. Live capture receives only the saved JS and scope.
    fun toLocalJson() = toJson().apply {
        if (quick) put("Changes", JSONArray(changes.map { it.toJson() }))
        if (plugin != null) put("PacketPlugin", plugin.toJson())
    }

    fun generated(): UserScript {
        if (!quick) return this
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
            changes = j.optJSONArray("Changes")?.objects()?.map { Rewrite.from(it) }.orEmpty(),
            plugin = j.optJSONObject("PacketPlugin")?.let { PacketPlugin.from(it) },
        )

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
        val phase = if (run.str("Action") == "response") "响应" else "请求"
        val result = run.str("Result")
        val duration = run.optLong("Duration").let { if (it > 0) " · $it ms" else "" }
        InfoRow(
            if (run.str("Action") == "responders") "本地应答" else "${phase}改写",
            "${run.str("Name")} · $result$duration",
            color = when (result) {
                "已修改" -> Active
                "无改动" -> Body
                else -> Gold
            },
        )
    }
}
