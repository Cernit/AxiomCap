package dev.axiomcap

import android.util.Base64
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Retain the frame and manual type when comparing a message to its bytes.
// A type selection belongs to one schema and one side of the exchange.
internal class ProtoSelection {
    var frame by mutableIntStateOf(-1)
    var manual by mutableStateOf<Pair<String, String>?>(null)
}

@Composable
internal fun ProtoMessage(
    data: ByteArray,
    target: String,
    response: Boolean,
    selection: ProtoSelection,
    frame: Boolean = false,
) {
    val library = Bridge.app.protoLibrary
    val override = selection.manual?.takeIf { it.first == library.active }?.second.orEmpty()
    var manage by rememberSaveable { mutableStateOf(false) }
    var choosing by rememberSaveable { mutableStateOf(false) }
    if (manage) ProtoLibrarySheet(library) { manage = false }
    if (choosing) ProtoTypeSheet(library, override, { choosing = false }) {
        selection.manual = library.active to it
        choosing = false
    }
    val result = key(data, target, response, library.catalog, override) {
        produceState<Json?>(null) {
            value = withContext(Dispatchers.Default) {
                runCatching {
                    Bridge.invoke("protoDecode", "Data" to Base64.encodeToString(data, Base64.NO_WRAP),
                        "Path" to target, "Action" to if (response) "response" else "request", "ProtoType" to override)
                }.getOrElse { json("Notice" to "无法解析消息，请查看原始内容。") }
            }
        }.value
    }
    HLine(Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp), 0) {
        Label("Protobuf", Modifier.weight(1f), 14, bold = true)
        if (library.active.isNotEmpty()) Link("选类型", Active) { choosing = true }
        Link("类型库", Active, Glyph.Database) { manage = true }
    }
    if (result == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    val type = result.str("Type")
    val notice = result.str("Notice")
    val fields = remember(result) { result.optJSONArray("Fields")?.objects().orEmpty() }
    if (type.isNotEmpty()) {
        val method = result.str("Method")
        Column(Modifier.gutter().padding(bottom = 10.dp)) {
            if (method.isNotEmpty()) {
                Label(method + " · " + result.str("Stream"), color = Muted, size = 13)
                Gap(3)
            }
            SelectionContainer { Label(type, color = Blue, mono = true) }
        }
    } else if (fields.isNotEmpty() && notice.isEmpty()) {
        Note("按字段编号显示。标有「推测」的字节串可能是嵌套消息。")
    }
    if (notice.isNotEmpty()) Note(notice, fields.isEmpty() && data.isNotEmpty())
    if (result.optBoolean("Unknown")) Note("未定义的字段按编号保留在树中，JSON 只含已知字段。")
    if (result.optBoolean("Truncated")) Note("字段较多或嵌套过深，仅展示部分字段。", true)
    val pretty = result.str("JSON")
    val modes = buildList {
        if (fields.isNotEmpty() || type.isNotEmpty()) add("字段树") else add("原始")
        if (pretty.isNotEmpty()) add("JSON")
        if (frame && data.isNotEmpty()) add("十六进制")
    }
    var mode by remember(result) { mutableIntStateOf(0) }
    if (modes.size > 1) {
        Box(Modifier.gutter()) { Segments(modes, mode, 38) { mode = it } }
        Gap(6)
    }
    key(result) {
        when (modes[mode]) {
            "字段树" -> {
                if (fields.isEmpty()) Note(if (data.isEmpty()) "空消息" else "没有显式设置的字段。")
                else ProtoBranch(fields, 0)
            }
            "JSON" -> {
                Section("消息 JSON") { CopyTextButton("复制消息 JSON", pretty) }
                BodyText(pretty)
            }
            else -> ProtoRaw(data, modes[mode] == "十六进制")
        }
    }
}

@Composable
internal fun ProtoRaw(data: ByteArray, hex: Boolean = false) {
    if (data.isEmpty()) {
        Note("空消息")
        return
    }
    val rendered by produceState<Pair<String, Boolean>?>(null, data, hex) {
        value = withContext(Dispatchers.Default) {
            val binary = hex || data.text()?.any { it.isISOControl() && it !in "\n\t\r" } != false
            renderBody(data, if (binary) 2 else 1, data.size) to binary
        }
    }
    rendered?.let { (text, binary) -> BodyText(text, hex = binary) }
}

@Composable
private fun ProtoBranch(fields: List<Json>, depth: Int) {
    var limit by remember { mutableIntStateOf(24) }
    fields.take(limit).forEach { field ->
        key(field) {
            val children = remember(field) { field.optJSONArray("Children")?.objects().orEmpty() }
            val name = field.str("Name")
            val number = field.optInt("Number")
            val value = field.str("Value")
            val guess = field.optBoolean("Guess")
            val canOpen = children.isNotEmpty()
            var open by remember { mutableStateOf(false) }
            val indent = (18 + minOf(depth, 6) * 12).dp
            val label = when {
                number == 0 -> name
                name.isEmpty() -> "#$number"
                else -> "#$number  $name"
            }
            Column(
                Modifier.fillMaxWidth()
                    .then(if (canOpen) Modifier.clickable(role = Role.Button) { open = !open } else Modifier)
                    .padding(start = indent, end = 18.dp, top = 8.dp, bottom = 8.dp)
            ) {
                HLine(Modifier.fillMaxWidth().heightIn(min = if (canOpen) 30.dp else 20.dp), 6) {
                    Label(label, Modifier.weight(1f), 14, Blue, mono = true)
                    Label(field.str("Type"), Modifier.widthIn(max = 138.dp), 12, Muted, mono = true, lines = 3)
                    if (guess) Tag("推测", Tone.ORANGE)
                    if (canOpen) IconLine(if (open) Glyph.ChevronUp else Glyph.ChevronDown, Muted, 16)
                }
                if (value.isNotEmpty()) {
                    Gap(3)
                    SelectionContainer { Label(value, size = 14, mono = true) }
                }
            }
            DividerLine()
            if (open) ProtoBranch(children, depth + 1)
        }
    }
    if (fields.size > limit) Box(Modifier.gutter()) {
        Link("继续显示（剩余 ${fields.size - limit} 项）", Active) { limit += 24 }
    }
}
