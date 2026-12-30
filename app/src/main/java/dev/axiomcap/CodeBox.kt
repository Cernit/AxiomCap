package dev.axiomcap

import android.util.Base64
import android.util.JsonReader
import android.util.JsonToken
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.nio.ByteBuffer
import kotlinx.coroutines.*

fun Json.body() = Base64.decode(str("Body"), Base64.DEFAULT)

private fun Json.firstHeader(name: String): String {
    val headers = optJSONObject("Headers") ?: return ""
    val key = if (headers.has(name)) name else headers.keys().asSequence().firstOrNull { it.equals(name, true) } ?: return ""
    return headers.optJSONArray(key)?.optString(0).orEmpty()
}

fun Json.type() = firstHeader("Content-Type").substringBefore(';').trim()

fun Json.headers(): String {
    val h = optJSONObject("Headers") ?: return ""
    return h.keys()
        .asSequence()
        .sorted()
        .flatMap { k ->
            val values = h.optJSONArray(k) ?: return@flatMap emptyList()
            (0 until values.length()).map { k + ": " + values.getString(it) }
        }
        .joinToString("\n")
}

fun validJson(text: String): Boolean =
    runCatching {
            JsonReader(text.reader()).use { r ->
                r.skipValue()
                r.peek() == JsonToken.END_DOCUMENT
            }
        }
        .getOrDefault(false)

private val jsonToken =
    Regex(""""(?:\\.|[^"\\])*"\s*:?|-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?|\b(?:true|false|null)\b""")

private fun highlight(colors: WorkspaceColors, text: String, original: String? = null): AnnotatedString =
    buildAnnotatedString {
        append(text)
        if (original != null && original != text) {
            val start = text.commonPrefixWith(original).length
            val end = text.length - text.drop(start).commonSuffixWith(original.drop(start)).length
            if (start < end) addStyle(SpanStyle(background = colors.colorMatch), start, end)
        }
        if (text.length < 32768 && text.trimStart().firstOrNull() in listOf('{', '[')) {
            jsonToken.findAll(text).take(2000).forEach { m ->
                val color = when {
                    m.value.endsWith(':') -> colors.blue
                    m.value.startsWith('"') -> colors.green
                    else -> colors.active
                }
                addStyle(SpanStyle(color = color), m.range.first, m.range.last + 1)
            }
        }
    }

// Both views share line metrics, even when a long value wraps onto multiple visual lines.
@Composable
fun CodeBox(
    text: String,
    modifier: Modifier = Modifier,
    hex: Boolean = false,
    dim: Boolean = false,
    original: String? = null,
    firstLine: Int = 1,
    matches: List<TextRange> = emptyList(),
    active: Int = -1,
    onLayout: ((TextLayoutResult) -> Unit)? = null,
    javascript: Boolean = false,
    scrollEditor: Boolean = javascript,
    acceptEdit: ((String) -> Boolean)? = null,
    editorDescription: String = if (javascript) uiText(R.string.script_code) else uiText(R.string.edit_body),
    set: ((String) -> Unit)? = null,
) {
    val colors = LocalPalette.current
    val editable = set != null
    val style =
        TextStyle(
            color = if (dim) Muted else Ink,
            fontFamily = Mono,
            // A byte dump must preserve one glyph per ASCII byte, even for "<=>".
            fontFeatureSettings = if (hex) "'liga' 0, 'calt' 0" else null,
            fontSize = 14.sp,
            lineHeight = 25.sp,
        )
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var field by remember { mutableStateOf<TextFieldValue?>(null) }
    val current = if (editable) field?.takeIf { it.text == text } ?: TextFieldValue(text) else null
    val editorScroll = if (scrollEditor && editable) rememberScrollState() else null
    val gutter = when {
        hex -> 0.dp
        !editable || (scrollEditor && text.count { it == '\n' } >= 999) -> 46.dp
        else -> 32.dp
    }
    val numberPaint = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            textAlign = android.graphics.Paint.Align.RIGHT
        }
    }
    val outer =
        if (editable)
            Modifier.padding(horizontal = 16.dp)
                .clip(RoundedCornerShape(8.dp))
                .border(1.35.dp, Ink, RoundedCornerShape(8.dp))
        else Modifier.background(Base)
    val content =
        Modifier.fillMaxWidth()
            .padding(vertical = 14.dp)
            .drawBehind {
                val result = layout ?: return@drawBehind
                if (hex || result.layoutInput.text.text != text) return@drawBehind
                val x = gutter.toPx()
                val line = result.getLineForOffset(current?.selection?.start ?: 0)
                if (editable) {
                    val y = result.getLineTop(line)
                    val h = result.getLineBottom(line) - y
                    drawRect(colors.wash, Offset(0f, y), Size(size.width, h))
                    drawRect(colors.accent, Offset(0f, y), Size(3.dp.toPx(), h))
                }
                drawLine(colors.hair, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
                numberPaint.textSize = 12.sp.toPx()
                // Long scripts can have thousands of logical lines. Draw only
                // the visible numbers, without numbering soft-wrapped lines.
                val top = (editorScroll?.value ?: 0) - 14.dp.toPx()
                val first = if (editorScroll == null) 0 else result.getLineForVerticalPosition(top)
                val last = if (editorScroll == null) result.lineCount - 1
                    else result.getLineForVerticalPosition(top + editorScroll.viewportSize)
                var n = firstLine
                var cursor = 0
                for (i in first..last) {
                    val offset = result.getLineStart(i)
                    while (cursor < offset) if (text[cursor++] == '\n') n++
                    if (offset == 0 || text.getOrNull(offset - 1) == '\n') {
                        numberPaint.color = (if (editable && i == line) colors.active else colors.faint).toArgb()
                        drawContext.canvas.nativeCanvas.drawText(
                            n.toString(),
                            x - 9.dp.toPx(),
                            result.getLineBaseline(i),
                            numberPaint,
                        )
                    }
                }
            }
            .padding(start = if (hex) 20.dp else gutter + 14.dp, end = 16.dp)
    // Scroll the gutter and source together, keeping the editor frame fixed.
    val viewport = if (editorScroll != null) Modifier.verticalScroll(editorScroll) else Modifier
    Box(modifier.fillMaxWidth().then(outer).then(viewport), propagateMinConstraints = editorScroll != null) {
        if (set != null && current != null) {
            BasicTextField(
                current,
                {
                    if (it.text == current.text || acceptEdit?.invoke(it.text) != false) {
                        field = it
                        if (it.text != current.text) set(it.text)
                    }
                },
                content.semantics { contentDescription = editorDescription },
                minLines = if (javascript) 6 else 1,
                // Code and request payloads must keep the user's spelling.
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                textStyle = style,
                cursorBrush = SolidColor(Accent),
                onTextLayout = { layout = it },
                visualTransformation = {
                    val rich = if (javascript) highlightScript(it.text, colors) else highlight(colors, it.text, original)
                    TransformedText(rich, OffsetMapping.Identity)
                },
            )
        } else
            SelectionContainer {
                val rich =
                    remember(text, dim, hex, javascript, matches, active, colors) {
                        if (javascript) return@remember highlightScript(text, colors)
                        val normal = if (dim || hex) AnnotatedString(text) else highlight(colors, text)
                        if (matches.isEmpty()) normal else buildAnnotatedString {
                            append(normal)
                            matches.forEach { range ->
                                val selected = range.start == active
                                addStyle(
                                    SpanStyle(
                                        color = if (selected) colors.paper else colors.ink,
                                        background = if (selected) colors.active else colors.colorMatch,
                                    ),
                                    range.start,
                                    range.end,
                                )
                            }
                        }
                    }
                Text(
                    rich,
                    if (hex) content.horizontalScroll(rememberScrollState()) else content,
                    style = style,
                    onTextLayout = {
                        layout = it
                        onLayout?.invoke(it)
                    },
                )
            }
    }
}

@Composable
fun BodyText(text: String, hex: Boolean = false, dim: Boolean = false) {
    val pages = remember(text) { textPages(text) }
    if (pages.size == 1) CodeBox(text, hex = hex, dim = dim)
    else {
        var page by remember(text) { mutableIntStateOf(0) }
        HLine(Modifier.gutter()) {
            Act(uiText(R.string.previous_page), Modifier.weight(1f), Style.Text, page > 0) { page-- }
            Label("${page+1} / ${pages.size}", color = Muted)
            Act(uiText(R.string.next_page), Modifier.weight(1f), Style.Text, page < pages.lastIndex) { page++ }
        }
        val range = pages[page]
        CodeBox(text.substring(range.start, range.end), hex = hex, dim = dim, firstLine = range.line)
    }
}

fun Json.encoded() =
    !optBoolean("Decoded") && firstHeader("Content-Encoding").isNotBlank()

fun Json.protobuf() = when (type().trim().lowercase()) {
    "application/protobuf", "application/x-protobuf", "application/proto" -> true
    else -> false
}

// Called from a background dispatcher. The Go decoder returns a bounded view,
// leaving the bytes used by the editor, archive and replay unchanged.
fun Json.bodyPreview(): Json {
    val media = type().lowercase()
    if (!encoded() && !protobuf() && !media.startsWith("application/grpc") && !media.startsWith("application/connect+") &&
        isNull("Trailers") && firstHeader("Grpc-Status").isEmpty() && firstHeader("Grpc-Message").isEmpty())
        return Json()
    return runCatching { Bridge.invoke("preview", "Edit" to this) }
        .getOrElse { json("Notice" to uiText(R.string.body_preview_failed_view_raw_bytes)) }
}

internal val binaryHint get() = uiText(R.string.binary_or_compressed_data_switch_to)

private val lineJsonTypes = setOf("application/x-ndjson", "application/ndjson", "application/jsonl", "application/jsonlines")
internal fun Json.lineJson() = type().lowercase() in lineJsonTypes

// Only use a declared legacy charset for display. Raw and hex modes always
// read from the captured bytes, as do comparison, replay and export.
private fun Json.declaredText(data: ByteArray): String? {
    val name = firstHeader("Content-Type").splitToSequence(';').drop(1)
        .firstOrNull { it.substringBefore('=').trim().equals("charset", true) }
        ?.substringAfter('=')?.trim()?.trim('"') ?: return null
    return runCatching { charset(name).newDecoder().decode(ByteBuffer.wrap(data)).toString() }
        .getOrNull()?.takeUnless { '\u0000' in it }
}

internal fun Json.readableText(data: ByteArray): String? =
    (data.text() ?: declaredText(data))?.takeUnless { text ->
        text.any { it.isISOControl() && it !in "\n\r\t" }
    }

// A failed or inapplicable transform must not create a second raw-text tab.
internal fun Json.formattedText(data: ByteArray, text: String?): String? {
    val media = type().lowercase()
    if (data.size >= 4 && data[0] == 0x50.toByte() && data[1] == 0x4b.toByte() &&
        (data[2] == 3.toByte() && data[3] == 4.toByte() || data[2] == 5.toByte() && data[3] == 6.toByte())) {
        return runCatching { transformBytes("zip.list", data).decodeToString() }.getOrNull()
    }
    val raw = text?.removePrefix("\uFEFF") ?: return null
    val start = raw.trimStart()
    val action = when {
        media == FORM_TYPE -> "form.pretty"
        media in lineJsonTypes -> "ndjson.pretty"
        media == "text/html" || media == "application/xhtml+xml" ||
            start.startsWith("<!doctype html", true) || start.startsWith("<html", true) -> "html.text"
        media.endsWith("+xml") || media == "text/xml" || media == "application/xml" ||
            start.startsWith("<?xml") || start.startsWith("<svg") -> "xml.pretty"
        start.startsWith('{') || start.startsWith('[') -> "json.pretty"
        else -> return null
    }
    return runCatching { transformBytes(action, raw.toByteArray()).decodeToString() }.getOrNull()
}

fun ByteArray.text(): String? =
    runCatching { decodeToString(throwOnInvalidSequence = true) }
        .getOrNull()
        ?.takeUnless { '\u0000' in it }

private val displayHex = HexFormat { bytes { byteSeparator = " " } }

fun renderBody(data: ByteArray, tab: Int, hexLimit: Int = 4096): String {
    if (tab == 2) return buildString {
        val limit = minOf(data.size, hexLimit)
        for (start in 0 until limit step 8) {
            if (start > 0) append('\n')
            val end = minOf(start + 8, limit)
            append(start.toString(16).padStart(4, '0')).append("  ")
            append(data.toHexString(start, end, displayHex).padEnd(23)).append("   ")
            for (i in start until end) {
                val code = data[i].toInt()
                append(if (code in 32..126) code.toChar() else '.')
            }
        }
        if (data.size > limit) append(uiText(R.string.npreview_limited_to_the_first_bytes, limit))
    }
    val raw = data.text() ?: return binaryHint
    if (tab == 0 || raw.firstOrNull { !it.isWhitespace() } !in listOf('{', '[')) return raw
    return runCatching { transformBytes("json.pretty", data).decodeToString() }.getOrDefault(raw)
}

fun java.io.InputStream.readBytesLimited(limit: Int): ByteArray {
    val b = ByteArray(limit)
    var n = 0
    while (n < limit) {
        val read = read(b, n, limit - n)
        if (read < 0) break
        n += read
    }
    require(read() == -1) { uiText(R.string.file_exceeds_read_limit) }
    return b.copyOf(n)
}
