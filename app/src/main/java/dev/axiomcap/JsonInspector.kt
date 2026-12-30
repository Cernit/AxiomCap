package dev.axiomcap

import android.util.JsonToken
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp

internal data class InspectedJson(val fields: List<JsonLeaf> = emptyList(), val notice: String = "")

private val JsonLeaf.kind: String get() = when (type) {
    JsonToken.STRING -> uiText(R.string.string)
    JsonToken.NUMBER -> uiText(R.string.number)
    JsonToken.BOOLEAN -> uiText(R.string.label_boolean)
    JsonToken.BEGIN_ARRAY -> uiText(R.string.empty_array)
    JsonToken.BEGIN_OBJECT -> uiText(R.string.empty_object)
    else -> uiText(R.string.label_null)
}

@Composable
internal fun JsonInspector(document: InspectedJson, decode: (ByteArray) -> Unit) {
    if (document.notice.isNotBlank()) {
        Empty(Glyph.Info, uiText(R.string.cant_display_json_fields), document.notice)
        return
    }
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<JsonLeaf?>(null) }
    val fields = remember(document, query) {
        document.fields.filter { it.path.contains(query, true) || it.value.contains(query, true) }
    }
    Gap(10)
    Search(query, uiText(R.string.search_field_path_or_value), Modifier.fillMaxWidth().gutter()) { query = it }
    Gap(4)
    Note(uiText(R.string.fields_tap_to_copy_a_path, fields.size, document.fields.size))
    key(query) {
        LazyColumn(Modifier.fillMaxSize()) {
            if (fields.isEmpty()) item { Note(uiText(R.string.no_matching_fields)) }
            items(fields, key = { it.path }) { leaf ->
                HLine(Modifier.fillMaxWidth().clickable { selected = leaf }.gutter().padding(vertical = 10.dp)) {
                    Column(Modifier.weight(1f)) {
                        HLine {
                            Label(leaf.path.preview(180), Modifier.weight(1f), color = Blue, mono = true, lines = 2)
                            Label(leaf.kind, color = Muted, size = 12)
                        }
                        Gap(5)
                        Label(leaf.value.preview(400).ifEmpty { uiText(R.string.empty_string) }, mono = true, lines = 5)
                    }
                    if (leaf.value.isNotEmpty()) {
                        TinyButton(Glyph.Code, uiText(R.string.convert_field, leaf.path.preview(120)), Body, 44, 20) {
                            decode(leaf.value.toByteArray())
                        }
                    }
                }
                DividerLine()
            }
        }
    }
    selected?.let { field ->
        Sheet(uiText(R.string.json_fields), { selected = null }) {
            Section(uiText(R.string.path)) { CopyTextButton(uiText(R.string.copy_field_path), field.path) }
            BodyText(field.path)
            Section(uiText(R.string.field_value), field.kind) { CopyTextButton(uiText(R.string.copy_field_value), field.value) }
            if (field.value.isEmpty()) Note(uiText(R.string.jsoninspector_empty_string)) else BodyText(field.value)
            if (field.type == JsonToken.STRING) Note(uiText(R.string.strings_show_decoded_values_and_copy))
        }
    }
}
