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
    JsonToken.STRING -> "字符串"
    JsonToken.NUMBER -> "数字"
    JsonToken.BOOLEAN -> "布尔值"
    JsonToken.BEGIN_ARRAY -> "空数组"
    JsonToken.BEGIN_OBJECT -> "空对象"
    else -> "空值"
}

@Composable
internal fun JsonInspector(document: InspectedJson, decode: (ByteArray) -> Unit) {
    if (document.notice.isNotBlank()) {
        Empty(Glyph.Info, "无法显示 JSON 字段", document.notice)
        return
    }
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<JsonLeaf?>(null) }
    val fields = remember(document, query) {
        document.fields.filter { it.path.contains(query, true) || it.value.contains(query, true) }
    }
    Gap(10)
    Search(query, "搜索字段路径或值", Modifier.fillMaxWidth().gutter()) { query = it }
    Gap(4)
    Note("${fields.size} / ${document.fields.size} 个字段 · 点开可复制路径或值。#2 表示同一对象内第二个同名字段。")
    key(query) {
        LazyColumn(Modifier.fillMaxSize()) {
            if (fields.isEmpty()) item { Note("没有匹配的字段。") }
            items(fields, key = { it.path }) { leaf ->
                HLine(Modifier.fillMaxWidth().clickable { selected = leaf }.gutter().padding(vertical = 10.dp)) {
                    Column(Modifier.weight(1f)) {
                        HLine {
                            Label(leaf.path.preview(180), Modifier.weight(1f), color = Blue, mono = true, lines = 2)
                            Label(leaf.kind, color = Muted, size = 12)
                        }
                        Gap(5)
                        Label(leaf.value.preview(400).ifEmpty { "（空字符串）" }, mono = true, lines = 5)
                    }
                    if (leaf.value.isNotEmpty()) {
                        TinyButton(Glyph.Code, "转换字段 ${leaf.path.preview(120)}", Body, 44, 20) {
                            decode(leaf.value.toByteArray())
                        }
                    }
                }
                DividerLine()
            }
        }
    }
    selected?.let { field ->
        Sheet("JSON 字段", { selected = null }) {
            Section("路径") { CopyTextButton("复制字段路径", field.path) }
            BodyText(field.path)
            Section("字段值", field.kind) { CopyTextButton("复制字段值", field.value) }
            if (field.value.isEmpty()) Note("空字符串") else BodyText(field.value)
            if (field.type == JsonToken.STRING) Note("字符串按解码后的值显示，复制时不带外层引号。")
        }
    }
}
