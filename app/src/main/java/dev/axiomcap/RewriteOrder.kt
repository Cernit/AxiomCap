package dev.axiomcap

import org.json.JSONArray

internal enum class RewriteStage(val key: String, val title: String) {
    REQUEST("request", "请求"),
    RESPONSE("response", "响应"),
}

internal val UserScript.extensionKey get() = "script:$id"
internal val AppPlugin.extensionKey get() = "plugin:${pkg.id}"
internal val UserScript.kindTitle get() = when {
    plugin != null -> "快速改包"
    quick -> "按规则改写"
    else -> "JavaScript"
}

// The same four exact conditions as Rule.matches. A blank field is unrestricted.
internal data class RewriteScope(val app: String, val host: String, val method: String, val path: String) {
    private val fields = listOf(app, host.trim().removeSuffix(".").lowercase(), method.uppercase(), path)

    fun covers(other: RewriteScope) = fields.indices.all { fields[it].isEmpty() || fields[it] == other.fields[it] }
    fun overlaps(other: RewriteScope) = fields.indices.all {
        fields[it].isEmpty() || other.fields[it].isEmpty() || fields[it] == other.fields[it]
    }

    val title get() = listOf(app.ifBlank { "全部应用" }, method.ifBlank { "所有方法" },
        host.ifBlank { "所有主机" } + path).joinToString(" · ")
}

internal data class RewriteEntry(
    val key: String, val name: String, val kind: String, val enabled: Boolean, val scope: RewriteScope,
)

internal typealias RewriteOrder = Map<RewriteStage, List<String>>

internal fun RewriteOrder.toJson() = Json().apply {
    for ((stage, keys) in this@toJson) put(stage.key, JSONArray(keys))
}

internal fun Json.rewriteOrder(): RewriteOrder =
    RewriteStage.entries.associateWith { optJSONArray(it.key).pluginStrings() }

// Old installations start with their original list order. Keep disabled entries
// in place, drop removed stages and append new ones without changing priority.
internal class RewritePlan(scripts: List<UserScript>, plugins: List<AppPlugin>, saved: RewriteOrder) {
    val stages = RewriteStage.entries.associateWith { stage ->
        val entries = buildList {
            for (script in scripts) {
                if (script.stages().none { it.response == (stage == RewriteStage.RESPONSE) }) continue
                add(RewriteEntry(script.extensionKey, script.name, script.kindTitle, script.enabled,
                    RewriteScope(script.appId, script.host, script.method, script.path)))
            }
            for (plugin in plugins) {
                if (stage.key !in plugin.pkg.kinds) continue
                val scope = plugin.scope
                add(RewriteEntry(plugin.extensionKey, plugin.pkg.name, "插件", plugin.enabled,
                    RewriteScope(scope.str("app"), scope.str("host"), scope.str("method"), scope.str("path"))))
            }
        }
        val order = saved[stage].orEmpty()
        entries.sortedBy { item -> order.indexOf(item.key).takeIf { it >= 0 } ?: Int.MAX_VALUE }
    }

    val order = stages.mapValues { (_, entries) -> entries.map { it.key } }

    fun warning(stage: RewriteStage, key: String, enabling: Boolean = false): String? {
        val items = stages.getValue(stage)
        val index = items.indexOfFirst { it.key == key }
        if (index < 0) return null
        val item = items[index]
        if (!item.enabled && !enabling) return null
        val earlier = items.take(index).filter { it.enabled && it.scope.overlaps(item.scope) }
        val blocker = earlier.find { it.scope.covers(item.scope) }
        if (blocker != null) return "${stage.title}改写不会执行，已由「${blocker.name}」覆盖"
        if (earlier.isNotEmpty()) return "${stage.title}范围部分重叠，重叠时优先执行「${earlier.first().name}」"
        if (enabling) {
            val next = items.drop(index + 1).firstOrNull { it.enabled && it.scope.overlaps(item.scope) }
            if (next != null) return "${stage.title}范围与「${next.name}」重叠，启用后本项优先"
        }
        return null
    }
}
