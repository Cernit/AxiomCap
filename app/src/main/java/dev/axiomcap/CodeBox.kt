package dev.axiomcap

import android.util.Base64
import android.util.JsonReader
import android.util.JsonToken
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.BasicTextField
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
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONTokener

fun Json.body() = Base64.decode(str("Body"), Base64.DEFAULT)

fun Json.type() =
    optJSONObject("Headers")
        ?.optJSONArray("Content-Type")
        ?.optString(0)
        ?.substringBefore(";")
        .orEmpty()

fun Json.headers(mask: Boolean = false): String {
    val h = optJSONObject("Headers") ?: return ""
    return h.keys()
        .asSequence()
        .sorted()
        .flatMap { k ->
            val values = h.getJSONArray(k)
            (0 until values.length()).map {
                k +
                    ": " +
                    if (mask && k.lowercase() in sensitiveHeaders) "••••••"
                    else values.getString(it)
            }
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

private fun highlight(text: String, original: String? = null): AnnotatedString =
    buildAnnotatedString {
        append(text)
        if (original != null && original != text) {
            val start = text.commonPrefixWith(original).length
            val end = text.length - text.drop(start).commonSuffixWith(original.drop(start)).length
            if (start < end) addStyle(SpanStyle(background = Color(0xffffd1b8)), start, end)
        }
        if (text.length < 32768 && text.trimStart().firstOrNull() in listOf('{', '[')) {
            jsonToken.findAll(text).take(2000).forEach { m ->
                if (!m.value.endsWith(':'))
                    addStyle(
                        SpanStyle(color = if (m.value.startsWith('"')) Blue else Active),
                        m.range.first,
                        m.range.last + 1,
                    )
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
    set: ((String) -> Unit)? = null,
) {
    val editable = set != null
    val style =
        TextStyle(
            color = if (dim) Muted else Ink,
            fontFamily = Mono,
            fontSize = 14.sp,
            lineHeight = 25.sp,
        )
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var selection by remember { mutableStateOf(TextRange.Zero) }
    val gutter = if (hex) 0.dp else if (editable) 32.dp else 46.dp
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
                val line = result.getLineForOffset(selection.start.coerceIn(0, text.length))
                if (editable) {
                    val y = result.getLineTop(line)
                    val h = result.getLineBottom(line) - y
                    drawRect(Wash, Offset(0f, y), Size(size.width, h))
                    drawRect(Accent, Offset(0f, y), Size(3.dp.toPx(), h))
                }
                drawLine(Hair, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
                numberPaint.textSize = 12.sp.toPx()
                var n = 0
                repeat(result.lineCount) { i ->
                    val offset = result.getLineStart(i)
                    if (offset == 0 || text.getOrNull(offset - 1) == '\n') {
                        numberPaint.color = (if (editable && i == line) Active else Faint).toArgb()
                        drawContext.canvas.nativeCanvas.drawText(
                            (++n).toString(),
                            x - 9.dp.toPx(),
                            result.getLineBaseline(i),
                            numberPaint,
                        )
                    }
                }
            }
            .padding(start = if (hex) 20.dp else gutter + 14.dp, end = 16.dp)
    Box(modifier.fillMaxWidth().then(outer)) {
        if (set != null) {
            var field by remember { mutableStateOf(TextFieldValue(text)) }
            val current = if (field.text == text) field else TextFieldValue(text)
            BasicTextField(
                current,
                {
                    field = it
                    selection = it.selection
                    set(it.text)
                },
                content.semantics { contentDescription = "编辑正文" },
                textStyle = style,
                cursorBrush = SolidColor(Accent),
                onTextLayout = { layout = it },
                visualTransformation = {
                    TransformedText(highlight(it.text, original), OffsetMapping.Identity)
                },
            )
        } else
            SelectionContainer {
                val rich =
                    remember(text, dim, hex) {
                        if (dim || hex) AnnotatedString(text) else highlight(text)
                    }
                Text(
                    rich,
                    if (hex) content.horizontalScroll(rememberScrollState()) else content,
                    style = style,
                    onTextLayout = { layout = it },
                )
            }
    }
}

@Composable
fun BodyText(text: String, hex: Boolean = false, dim: Boolean = false) {
    val lines = remember(text) { text.lines() }
    if (lines.size <= 120 && text.length <= 8192) CodeBox(text, hex = hex, dim = dim)
    else {
        val parts =
            remember(text) { lines.chunked(100).flatMap { it.joinToString("\n").chunked(8192) } }
        var page by remember(text) { mutableIntStateOf(0) }
        HLine(Modifier.gutter()) {
            Act("上一页", Modifier.weight(1f), Style.Text, page > 0) { page-- }
            Label("${page+1} / ${parts.size}", color = Muted)
            Act("下一页", Modifier.weight(1f), Style.Text, page < parts.lastIndex) { page++ }
        }
        CodeBox(parts[page], hex = hex, dim = dim)
    }
}

fun Json.encoded() =
    !optJSONObject("Headers")?.optJSONArray("Content-Encoding")?.optString(0).isNullOrBlank()

fun Json.protobuf() = when (type().trim().lowercase()) {
    "application/protobuf", "application/x-protobuf", "application/proto" -> true
    else -> false
}

// Called from a background dispatcher. The Go decoder returns a bounded view,
// leaving the bytes used by the editor, archive and replay unchanged.
fun Json.bodyPreview(): Json {
    val media = type().lowercase()
    if (!encoded() && !protobuf() && !media.startsWith("application/grpc") && !media.startsWith("application/connect+"))
        return Json()
    return runCatching { Bridge.invoke("preview", "Edit" to this) }
        .getOrElse { json("Notice" to "正文预览失败，可查看原始字节") }
}

fun Json.formattedBody(raw: ByteArray, view: Json = bodyPreview()) =
    view.str("Fields").ifEmpty { renderBody(if (view.isNull("Body")) raw else view.body(), 1) }

fun ByteArray.text(): String? =
    runCatching { decodeToString(throwOnInvalidSequence = true) }
        .getOrNull()
        ?.takeUnless { '\u0000' in it }

fun renderBody(data: ByteArray, tab: Int): String {
    if (tab == 2)
        return data
            .take(4096)
            .chunked(8)
            .mapIndexed { i, chunk ->
                "%04x  ".format(i * 8) +
                    chunk.joinToString(" ") { "%02x".format(it) }.padEnd(23) +
                    "   " +
                    chunk
                        .map { if (it.toInt() in 32..126) it.toInt().toChar() else '.' }
                        .joinToString("")
            }
            .joinToString("\n") + if (data.size > 4096) "\n仅预览前 4096 字节" else ""
    val raw = data.text() ?: return "二进制或压缩内容，可切换十六进制"
    if (tab == 0) return raw
    return runCatching {
            when (val o = JSONTokener(raw).nextValue()) {
                is Json -> o.toString(2)
                is JSONArray -> o.toString(2)
                else -> raw
            }
        }
        .getOrDefault(raw)
}

fun java.io.InputStream.readBytesLimited(limit: Int): ByteArray {
    val b = ByteArray(limit)
    var n = 0
    while (n < limit) {
        val read = read(b, n, limit - n)
        if (read < 0) break
        n += read
    }
    require(read() == -1) { "文件超过读取上限" }
    return b.copyOf(n)
}
