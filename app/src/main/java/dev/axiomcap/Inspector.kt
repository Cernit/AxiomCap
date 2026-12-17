package dev.axiomcap

import android.net.Uri
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val FORM_TYPE = "application/x-www-form-urlencoded"
internal const val PARAMETER_LIMIT = 512

internal fun String.encodedQuery() = substringBefore('#').substringAfter('?', "")

internal fun String.withQuery(query: String): String {
    val prefix = substringBefore('#').substringBefore('?')
    val suffix = if ('#' in this) "#" + substringAfter('#') else ""
    return prefix + (if (query.isEmpty()) "" else "?$query") + suffix
}

internal data class Parameter(val raw: String, val form: Boolean) {
    val name = raw.substringBefore('=')
    val value = raw.substringAfter('=', "")
    val hasValue = '=' in raw

    fun decode(s: String): String = Uri.decode(if (form) s.replace('+', ' ') else s)

    private fun encode(s: String): String =
        if (form) Uri.encode(s).replace("%20", "+") else Uri.encode(s)

    fun rename(next: String) = encode(next) + if (hasValue) "=$value" else ""

    fun replaceValue(next: String) = name + "=" + encode(next)
}

// Preserve ordering, duplicate keys, and the difference between "?flag"
// and "?flag=". Unedited names and values retain the exact original encoding.
internal fun parameters(encoded: String, form: Boolean = false) =
    if (encoded.isEmpty()) emptySequence()
    else encoded.splitToSequence('&').map { Parameter(it, form) }

internal fun String.parameterCount() = if (isEmpty()) 0 else count { it == '&' } + 1

internal fun String.preview(limit: Int): String {
    if (length <= limit) return this
    return take(if (this[limit].isLowSurrogate()) limit - 1 else limit) + "…"
}

private data class ParameterGroup(
    val title: String,
    val values: List<Parameter>,
    val cookie: Boolean = false,
    val notice: String = "",
)

private fun Sequence<Parameter>.group(title: String, notice: String = "", cookie: Boolean = false): ParameterGroup {
    val list = take(PARAMETER_LIMIT + 1).toList()
    if (list.size <= PARAMETER_LIMIT) return ParameterGroup(title, list, cookie, notice)
    val limited = "仅列出前 $PARAMETER_LIMIT 项，其余请查看原文。"
    return ParameterGroup(title, list.take(PARAMETER_LIMIT), cookie, notice + limited)
}

private fun Json.cookieGroup(response: Boolean, masked: Boolean): ParameterGroup? {
    val key = if (response) "Set-Cookie" else "Cookie"
    val headers = optJSONObject("Headers") ?: return null
    val lines = headers.keys().asSequence().filter { it.equals(key, true) }.flatMap { name ->
        val values = headers.getJSONArray(name)
        (0 until values.length()).asSequence().map { values.getString(it) }
    }
    if (masked) return if (lines.none()) null
        else ParameterGroup(key, emptyList(), cookie = true, notice = "已遮盖 $key 的名称和值。")
    val values = lines.flatMap { line ->
        if (response) sequenceOf(line) else line.splitToSequence(';')
    }.map { Parameter(it.trim(), false) }
    return values.group(
        key,
        cookie = true,
        notice = if (response) "每个 Set-Cookie 单独显示，属性保留在值后。" else "",
    ).takeIf { it.values.isNotEmpty() }
}

private fun inspectParameters(request: Json, response: Json?, masked: Boolean): List<ParameterGroup> = buildList {
    val query = request.str("URL").encodedQuery()
    if (query.isNotEmpty()) add(parameters(query).group("查询参数"))
    if (request.type().trim().equals(FORM_TYPE, true)) {
        val view = request.bodyPreview()
        val raw = if (view.isNull("Body")) request.body() else view.body()
        val text = raw.text()
        val issue = when {
            view.str("Notice").isNotEmpty() -> view.str("Notice")
            text == null -> "无法按 UTF-8 读取表单。"
            request.optBoolean("Partial") -> "表单不完整，最后一项可能已截断。"
            else -> ""
        }
        val values = if (view.str("Notice").isEmpty()) parameters(text.orEmpty(), true) else emptySequence()
        add(values.group("表单参数", issue))
    }
    request.cookieGroup(false, masked)?.let { add(it) }
    response?.cookieGroup(true, masked)?.let { add(it) }
}

@Composable
fun InspectorPage(
    request: Json, response: Json?, decode: (ByteArray) -> Unit, initialPart: Int = 0, close: () -> Unit,
) {
    var part by remember { mutableIntStateOf(initialPart) }
    var raw by remember { mutableStateOf(false) }
    var masked by remember { mutableStateOf(true) }
    var expanded by remember(masked, raw) { mutableStateOf<Pair<String, String>?>(null) }
    val query = remember(request) { request.str("URL").encodedQuery() }
    val state = rememberLazyListState()
    val documents by key(request, response) {
        produceState<Map<Int, InspectedJson>?>(null) {
            value = withContext(Dispatchers.Default) {
                buildMap {
                    request.inspectJson()?.let { put(1, it) }
                    response?.inspectJson()?.let { put(2, it) }
                }
            }
        }
    }
    val parts = listOf(0) + documents.orEmpty().keys
    val active = part.takeIf { it in parts } ?: 0
    val groups by key(request, response, masked) {
        produceState<List<ParameterGroup>?>(null) {
            value = withContext(Dispatchers.Default) { inspectParameters(request, response, masked) }
        }
    }
    Page(
        "参数检查器",
        close,
        action = {
            if (active == 0 && groups?.any { it.cookie } == true)
                Link(if (masked) "显示 Cookie" else "遮盖 Cookie", icon = if (masked) Glyph.EyeOff else Glyph.Eye) {
                    masked = !masked
                }
        },
    ) {
        if (documents == null && part != 0) {
            Note("正在读取 JSON 字段…")
            return@Page
        }
        if (parts.size > 1) {
            val labels = listOf("参数", "请求 JSON", "响应 JSON")
            Tabs(parts.map { labels[it] }, parts.indexOf(active)) { part = parts[it] }
        }
        documents?.get(active)?.let { document ->
            key(active) { JsonInspector(document, decode) }
            return@Page
        }
        Gap(8)
        Box(Modifier.gutter()) {
            Segments(listOf("解码值", "原始值"), if (raw) 1 else 0, 40) { raw = it == 1 }
        }
        Gap(8)
        LazyColumn(Modifier.fillMaxSize(), state = state) {
            if (groups == null) item { Note("正在读取参数…") }
            else if (groups.isNullOrEmpty())
                item { Empty(Glyph.Info, "没有可查看的参数", "可查看 URL 查询、表单和 Cookie。") }
            else {
                item {
                    Note("查询参数保留加号，表单把加号解为空格。Cookie 按原文显示。点代码图标可继续转换当前值。")
                }
                groups.orEmpty().forEach { group ->
                    item {
                        Section(group.title, if (group.cookie && masked) "" else "${group.values.size} 项") {
                            if (group.title == "查询参数")
                                Link("查看原文") { expanded = "原始查询" to query }
                        }
                        if (group.notice.isNotEmpty()) Note(group.notice)
                        DividerLine()
                    }
                    itemsIndexed(group.values) { index, p ->
                        val decoded = !raw && !group.cookie
                        val name = if (decoded) p.decode(p.name) else p.name
                        val value = if (decoded) p.decode(p.value) else p.value
                        HLine(Modifier.gutter().padding(vertical = 10.dp)) {
                            Label((index + 1).toString(), color = Muted, size = 12, mono = true)
                            SelectionContainer(Modifier.weight(1f)) {
                                Column {
                                    Label(name.preview(128).ifEmpty { "（空名称）" }, color = Blue, mono = true)
                                    Gap(4)
                                    Label(
                                        when {
                                            !p.hasValue -> "（无等号）"
                                            value.isEmpty() -> "（空值）"
                                            else -> value.preview(400)
                                        },
                                        mono = true,
                                        color = if (value.isEmpty()) Muted else Ink,
                                    )
                                    if (name.length > 128) Link("完整名称") { expanded = "参数名" to name }
                                    if (value.length > 400) Link("完整值") { expanded = "参数值" to value }
                                }
                            }
                            if (value.isNotEmpty())
                                TinyButton(Glyph.Code, "转换参数值 ${index+1}", Body, 44, 20) {
                                    decode(value.toByteArray())
                                }
                        }
                        DividerLine()
                    }
                }
            }
        }
    }
    expanded?.let { (label, text) ->
        Sheet(label, { expanded = null }) {
            Section("内容", bytes(text.toByteArray().size.toLong())) { CopyTextButton("复制$label", text) }
            BodyText(text)
        }
    }
}
