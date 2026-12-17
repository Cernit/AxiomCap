package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp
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
internal fun ScriptPage(
    app: CapApp,
    record: Json? = null,
    response: Boolean = true,
    startQuick: Boolean = false,
    close: () -> Unit,
) {
    val entries = app.scripts
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var direct by rememberSaveable { mutableStateOf(startQuick && entries.size < MAX_SCRIPTS) }
    var enable by remember { mutableStateOf<UserScript?>(null) }
    val current = (if (direct) "quick" else editing)?.let { id ->
        when (id) {
            "quick" -> packetDraft(record, response)
            "rules" -> UserScript.draft(record, response).copy(source = "", changes = listOf(Rewrite()))
            "" -> UserScript.draft(record, response)
            else -> entries.find { it.id == id }
        }
    }
    if (current != null) {
        fun showList() {
            direct = false
            editing = null
        }
        if (current.plugin != null)
            PacketEditor(app, current, record?.str("ID"), if (direct) close else ::showList, ::showList)
        else ScriptEditor(app, current, record?.str("ID").orEmpty(), ::showList, ::showList)
        return
    }
    fun newScript(mode: String = "") {
        if (entries.size >= MAX_SCRIPTS) app.message = "最多保存 $MAX_SCRIPTS 个脚本，请先删除不需要的脚本"
        else editing = mode
    }
    fun toggle(item: UserScript, on: Boolean) {
        if (app.busy) return
        app.updateScripts(entries.map { if (it.id == item.id) it.copy(enabled = on) else it })
    }
    val controls = app.targetBackend("debug").controlsTraffic
    Page(
        "JavaScript 脚本",
        close,
        action = { if (entries.isNotEmpty()) Link("新建", icon = Glyph.Plus) { newScript() } },
    ) {
        LazyColumn(Modifier.fillMaxSize()) {
            if (record != null) item {
                InfoRow("试跑记录 " + app.number(record), record.title(), mono = true)
                if (app.rows.none { it.str("ID") == record.str("ID") })
                    Note("记录已移出内存，请在编辑器中重新选择试跑数据。", true)
                else Note("打开已有脚本或新建脚本，使用这条记录的原始报文试跑。不会发送请求。")
            }
            if (entries.isEmpty()) {
                item {
                    Empty(
                        Glyph.Code,
                        "用脚本调试 HTTP",
                        "先在样本上试跑，再按应用、主机或路径自动修改请求和响应。",
                    ) {
                        Act("快速改包", Modifier.fillMaxWidth(), icon = Glyph.Pencil) { newScript("quick") }
                        Gap(10)
                        Act("新建脚本", Modifier.fillMaxWidth(), Style.Alt, icon = Glyph.Plus) { newScript() }
                    }
                }
            } else {
                item {
                    InfoRow("快速改包", "编辑报文并保存为插件", icon = Glyph.Pencil) { newScript("quick") }
                    Section("我的脚本", "已启用 ${app.enabledScripts.size} / ${entries.size}")
                    if (entries.size >= MAX_SCRIPTS) Note("最多保存 $MAX_SCRIPTS 个脚本，请先删除不需要的脚本。", true)
                    if (!controls) Note("eBPF 旁路只读，启用的脚本将在使用本地 VPN 或 Root 透明代理抓包时生效。", true)
                }
                itemsIndexed(entries, key = { _, script -> script.id }) { index, script ->
                    HLine(
                        Modifier.fillMaxWidth().clickable { editing = script.id }.gutter()
                            .padding(vertical = 12.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Label(script.name, size = 16, bold = true, lines = 2)
                            Gap(5)
                            val type = when {
                                script.plugin != null -> "  ·  改包插件"
                                script.quick -> "  ·  按规则改写 ${script.changes.size} 项"
                                else -> ""
                            }
                            Label(script.phase + type, size = 13, color = if (script.enabled && controls) Active else Muted)
                            Gap(4)
                            Label(script.scope, size = 13, color = Muted, lines = 3)
                        }
                        if (index > 0) TinyButton(Glyph.ArrowUp, "上移 ${script.name}", Muted, 40, 18, !app.busy) {
                            val moved = entries.toMutableList()
                            moved.add(index - 1, moved.removeAt(index))
                            app.updateScripts(moved)
                        }
                        Toggle(script.enabled, "启用 ${script.name}", !app.busy) { on ->
                            if (on) enable = script else toggle(script, false)
                        }
                    }
                    DividerLine()
                }
            }
            item {
                InfoRow("按规则改写", "查找替换、JSON 字段等", icon = Glyph.ListFilter) { newScript("rules") }
                Note("请求和响应各执行第一个匹配的脚本。同阶段有手动断点时，优先处理断点。")
                Note("只在本机保存脚本。日常防护、旁路观察和独立重放不会自动执行脚本。")
            }
        }
    }
    enable?.let { script ->
        Confirm(
            if (script.plugin != null) "启用改包插件？" else "启用脚本？",
            if (script.plugin != null || script.quick) "将自动修改匹配的 HTTP 报文。对当前及以后的可控抓包生效，直到停用。"
            else "它可以读取地址与正文，改写匹配的 HTTP 报文。仅使用你信任的代码。对当前及以后的可控抓包生效，直到停用。",
            "确认启用",
            { enable = null },
            preview = {
                Label(script.name, bold = true)
                Label(script.phase + "  ·  " + script.scope, color = Body)
                if (script.plugin != null) Label(script.plugin.summary, color = Body)
                if (script.quick) Label(script.changes.joinToString(" → ") { it.kind.title }, color = Body)
            },
        ) { toggle(script, true) }
    }
}

@Composable
internal fun ScriptRuns(x: Json) {
    x.optJSONArray("ScriptRuns")?.objects()?.forEach { run ->
        val phase = if (run.str("Action") == "response") "响应" else "请求"
        val result = run.str("Result")
        val duration = run.optLong("Duration").let { if (it > 0) " · $it ms" else "" }
        InfoRow(
            if (run.has("PluginID")) "${phase}插件" else "${phase}脚本",
            "${run.str("Name")} · $result$duration",
            color = when (result) {
                "已修改" -> Active
                "无改动" -> Body
                else -> Gold
            },
        )
    }
}
