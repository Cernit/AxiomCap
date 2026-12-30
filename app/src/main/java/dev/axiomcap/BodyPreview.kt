package dev.axiomcap

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import java.nio.ByteBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val archiveImageNotice get() = uiText(R.string.image_from_the_full_archive_hex)

internal class BodyImage(
    val bitmap: Bitmap,
    val description: String,
    val archived: Boolean,
)

internal enum class BodyMode(private val titleRes: Int) {
    FORMATTED(R.string.formatted), IMAGE(R.string.image), MESSAGE(R.string.historysearch_messages), RAW(R.string.raw), HEX(R.string.hex),
    DECODED_TEXT(R.string.decoded_text), DECODED_HEX(R.string.decoded_bytes);

    val title get() = uiText(titleRes)

    val hex get() = this == HEX || this == DECODED_HEX
    val wire get() = this == RAW || this == HEX

    fun bytes(raw: ByteArray, decoded: ByteArray?) = if (wire) raw else decoded ?: raw
}

internal class BodyPreview(
    val view: Json,
    val decoded: ByteArray?,
    val rawText: String?,
    val decodedText: String?,
    private val pretty: String?,
    val image: BodyImage?,
    val imageIssue: String,
) {
    val formatted = pretty ?: if (decoded == null) rawText else decodedText

    fun modes(structured: Boolean = false, full: Boolean = false) = buildList {
        when {
            structured -> add(BodyMode.MESSAGE)
            image != null -> add(BodyMode.IMAGE)
            pretty != null -> add(BodyMode.FORMATTED)
            decodedText != null -> add(BodyMode.DECODED_TEXT)
        }
        if (rawText != null) add(BodyMode.RAW)
        add(BodyMode.HEX)
        if (full && decoded != null && BodyMode.DECODED_TEXT !in this) {
            add(if (decodedText != null) BodyMode.DECODED_TEXT else BodyMode.DECODED_HEX)
        }
    }
}

@Composable
internal fun BodyModes(modes: List<BodyMode>, mode: BodyMode, select: (BodyMode) -> Unit) {
    Box(Modifier.gutter()) {
        Segments(modes.map { it.title }, modes.indexOf(mode), 40) { select(modes[it]) }
    }
}

// Some CDNs and imported exchanges have no usable Content-Type. Only route
// familiar signatures to the native decoder. SVG stays in the XML viewer.
private fun ByteArray.imageSignature(): Boolean {
    if (size < 12) return false
    val header = String(this, 0, 12, Charsets.ISO_8859_1)
    return header.startsWith("\u0089PNG\r\n\u001a\n") || header.startsWith("\u00ff\u00d8\u00ff") ||
        header.startsWith("GIF87a") || header.startsWith("GIF89a") ||
        header.startsWith("RIFF") && header.endsWith("WEBP") ||
        header.startsWith("BM") && header[6] == '\u0000' && header[7] == '\u0000' ||
        header.startsWith("\u0000\u0000\u0001\u0000") ||
        header.substring(4, 8) == "ftyp" && header.substring(8) in listOf("avif", "avis", "heic", "heix", "mif1")
}

internal fun decodeImage(source: ImageDecoder.Source, archived: Boolean = false): BodyImage {
    var label = ""
    val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val w = info.size.width
        val h = info.size.height
        require(w > 0 && h > 0 && maxOf(w, h) <= 32768 && w.toLong() * h <= 64_000_000)
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val longest = maxOf(w, h)
        if (longest > 1600) {
            decoder.setTargetSize(maxOf(1, w * 1600 / longest), maxOf(1, h * 1600 / longest))
        }
        val format = info.mimeType.substringAfter('/').uppercase()
        label = "$format · $w × $h" + if (info.isAnimated) uiText(R.string.first_frame) else ""
    }
    return BodyImage(bitmap, label, archived)
}

internal fun Json.buildPreview(raw: ByteArray, saved: SavedBody? = null): BodyPreview {
    val view = bodyPreview()
    val decoded = if (view.isNull("Body")) null else view.body()
    val data = decoded ?: raw
    val media = type().lowercase()
    val fields = view.str("Fields")
    val partial = optBoolean("Partial")
    val archive = saved?.takeIf { partial && it.size.toLong() == optLong("Size") && it.size > raw.size && !encoded() }
    var issue = ""
    if (data.isNotEmpty() && fields.isEmpty() && view.str("Notice").isEmpty() &&
        (media.startsWith("image/") && !media.endsWith("+xml") || data.imageSignature())) {
        val image = try {
            when {
                !partial -> decodeImage(ImageDecoder.createSource(ByteBuffer.wrap(data)))
                archive != null -> Bridge.app.recordings.previewImage(archive)
                else -> null
            }
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
        if (image != null) return BodyPreview(view, decoded, null, null, null, image, "")
        issue = if (partial && archive == null) uiText(R.string.incomplete_image_preview_unavailable)
            else uiText(R.string.image_damaged_too_large_or_unsupported)
    }
    val rawText = readableText(raw)
    val decodedText = decoded?.let { readableText(it) }
    val pretty = when {
        fields.isNotEmpty() -> fields
        view.str("Notice").isNotEmpty() || str("Encoding").isNotEmpty() -> null
        else -> formattedText(data, if (decoded == null) rawText else decodedText)
    }
    return BodyPreview(view, decoded, rawText, decodedText, pretty, null, issue)
}

// The detail and reader share the same decode, scoped to this message only.
internal class BodyDisplay(val raw: ByteArray, preview: State<BodyPreview?>) {
    val preview by preview
}

private val previewDispatcher = Dispatchers.IO.limitedParallelism(2)

@Composable
internal fun rememberBodyDisplay(m: Json, saved: SavedBody? = null): BodyDisplay =
    key(m, saved?.takeIf { m.optBoolean("Partial") }) {
        val raw = remember { m.body() }
        val preview = produceState<BodyPreview?>(null) {
            value = withContext(previewDispatcher) { m.buildPreview(raw, saved) }
        }
        remember { BodyDisplay(raw, preview) }
    }

@Composable
internal fun BodyPreview?.displayText(raw: ByteArray, mode: BodyMode?, hexLimit: Int = 4096): String? {
    val preview = this ?: return null
    return when (mode) {
        BodyMode.FORMATTED -> formatted
        BodyMode.RAW -> rawText
        BodyMode.DECODED_TEXT -> decodedText
        BodyMode.HEX, BodyMode.DECODED_HEX -> key(preview, mode, raw, hexLimit) {
            produceState<String?>(null) {
                value = withContext(Dispatchers.Default) {
                    renderBody(mode.bytes(raw, preview.decoded), 2, hexLimit)
                }
            }.value
        }
        else -> null
    }
}

@Composable
internal fun ImagePreview(image: BodyImage, modifier: Modifier = Modifier, zoomable: Boolean = false, open: (() -> Unit)? = null) {
    val bitmap = remember(image) { image.bitmap.asImageBitmap() }
    var scale by remember(image) { mutableFloatStateOf(1f) }
    var offset by remember(image) { mutableStateOf(Offset.Zero) }
    val controls = if (open != null) Modifier.clickable(onClickLabel = uiText(R.string.view_full_screen_image), onClick = open)
    else if (!zoomable) Modifier
    else Modifier.pointerInput(image) {
        detectTapGestures(onDoubleTap = {
            scale = if (scale > 1f) 1f else 2f
            offset = Offset.Zero
        })
    }.pointerInput(image) {
        detectTransformGestures { center, pan, zoom, _ ->
            val next = (scale * zoom).coerceIn(1f, 8f)
            val focus = center - Offset(size.width / 2f, size.height / 2f)
            val moved = focus + (offset - focus) * (next / scale) + pan
            val fit = minOf(size.width.toFloat() / bitmap.width, size.height.toFloat() / bitmap.height)
            val dx = ((bitmap.width * fit * next - size.width) / 2).coerceAtLeast(0f)
            val dy = ((bitmap.height * fit * next - size.height) / 2).coerceAtLeast(0f)
            offset = Offset(moved.x.coerceIn(-dx, dx), moved.y.coerceIn(-dy, dy))
            scale = next
        }
    }
    val tile = Hair
    Box(modifier.fillMaxWidth().clipToBounds().background(Base).drawBehind {
        val step = 12.dp.toPx()
        for (y in 0..(size.height / step).toInt()) {
            for (x in y % 2..(size.width / step).toInt() step 2) {
                drawRect(tile, Offset(x * step, y * step), Size(step, step))
            }
        }
    }.then(controls)) {
        Image(bitmap, uiText(R.string.image_preview, image.description), Modifier.fillMaxSize().graphicsLayer {
            scaleX = scale
            scaleY = scale
            translationX = offset.x
            translationY = offset.y
        })
    }
}
