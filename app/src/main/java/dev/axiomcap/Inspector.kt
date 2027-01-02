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

internal data class ParameterGroup(
    val title: String,
    val values: List<MessageField>,
    val notice: String = "",
)

internal fun Parameter.field(cookie: String? = null) =
    MessageField(cookie ?: if (form) "form" else "query", if (cookie == null) decode(name) else name,
        if (cookie == null) decode(value) else value, raw, !hasValue)

@Composable
fun InspectorPage(
    request: Json, response: Json?, decode: (ByteArray) -> Unit, initialPart: Int = 0, close: () -> Unit,
) {
    var part by remember { mutableIntStateOf(initialPart) }
    var raw by remember { mutableStateOf(false) }
    var expanded by remember(raw) { mutableStateOf<Pair<String, String>?>(null) }
    val query = remember(request) { request.str("URL").encodedQuery() }
    val state = rememberLazyListState()
    var readError by remember(request, response) { mutableStateOf<String?>(null) }
    val inspection by key(request, response) {
        produceState<MessageInspection?>(null) {
            try {
                value = withContext(Dispatchers.Default) { SnapshotMessages().inspect(request, response) }
            } catch (e: IllegalStateException) {
                readError = e.messageReadError()
            }
        }
    }
    val documents = inspection?.documents
    val groups = inspection?.groups
    val parts = listOf(0) + documents.orEmpty().keys
    val active = part.takeIf { it in parts } ?: 0
    Page(uiText(R.string.parameter_inspector), close) {
        readError?.let {
            Note(it, true)
            return@Page
        }
        if (documents == null && part != 0) {
            Note(uiText(R.string.reading_json_fields))
            return@Page
        }
        if (parts.size > 1) {
            val labels = listOf(uiText(R.string.parameters), uiText(R.string.request_json), uiText(R.string.response_json))
            Tabs(parts.map { labels[it] }, parts.indexOf(active)) { part = parts[it] }
        }
        documents?.get(active)?.let { document ->
            key(active) { JsonInspector(document, decode) }
            return@Page
        }
        Gap(8)
        Box(Modifier.gutter()) {
            Segments(listOf(uiText(R.string.decoded_value), uiText(R.string.raw_value)), if (raw) 1 else 0, 40) { raw = it == 1 }
        }
        Gap(8)
        LazyColumn(Modifier.fillMaxSize().pageEntrance(active), state = state) {
            if (groups == null) item { Note(uiText(R.string.reading_parameters)) }
            else if (groups.isNullOrEmpty())
                item { Empty(Glyph.Info, uiText(R.string.no_parameters_to_display), uiText(R.string.view_url_queries_forms_and_cookies)) }
            else {
                item {
                    Note(uiText(R.string.queries_preserve_plus_signs_forms_decode))
                }
                groups.orEmpty().forEach { group ->
                    item {
                        Section(group.title, uiText(R.string.item_count, group.values.size)) {
                            if (group.title == uiText(R.string.query_parameters))
                                Link(uiText(R.string.view_raw)) { expanded = uiText(R.string.raw_query) to query }
                        }
                        if (group.notice.isNotEmpty()) Note(group.notice)
                        DividerLine()
                    }
                    itemsIndexed(group.values) { index, p ->
                        val name = if (raw) p.raw.orEmpty().substringBefore('=') else p.name
                        val value = if (raw) p.raw.orEmpty().substringAfter('=', "") else p.value
                        HLine(Modifier.gutter().padding(vertical = 10.dp)) {
                            Label((index + 1).toString(), color = Muted, size = 12, mono = true)
                            SelectionContainer(Modifier.weight(1f)) {
                                Column {
                                    Label(name.preview(128).ifEmpty { uiText(R.string.unnamed) }, color = Blue, mono = true)
                                    Gap(4)
                                    Label(
                                        when {
                                            p.flag -> uiText(R.string.no_equals_sign)
                                            value.isEmpty() -> uiText(R.string.empty_value)
                                            else -> value.preview(400)
                                        },
                                        mono = true,
                                        color = if (value.isEmpty()) Muted else Ink,
                                    )
                                    if (name.length > 128) Link(uiText(R.string.full_name)) { expanded = uiText(R.string.parameter_name) to name }
                                    if (value.length > 400) Link(uiText(R.string.full_value)) { expanded = uiText(R.string.parameter_value) to value }
                                }
                            }
                            if (value.isNotEmpty())
                                TinyButton(Glyph.Code, uiText(R.string.convert_parameter_value, index+1), Body, 44, 20) {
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
            Section(uiText(R.string.content), bytes(text.toByteArray().size.toLong())) { CopyTextButton(uiText(R.string.copy, label), text) }
            BodyText(text)
        }
    }
}
