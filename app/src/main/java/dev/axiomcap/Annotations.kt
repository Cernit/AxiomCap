package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp

private val markers = linkedMapOf(
    "orange" to "橙色",
    "red" to "红色",
    "green" to "绿色",
    "blue" to "蓝色",
    "purple" to "紫色",
)

@Composable
private fun markerColor(id: String) = when (id) {
    "orange" -> Accent
    "red" -> Danger
    "green" -> Green
    "blue" -> Blue
    "purple" -> Violet
    else -> Shade
}

val annotationChoices =
    mapOf("" to "不限", "any" to "有标记或备注", "note" to "有备注", "color" to "有颜色标记") + markers

fun Json.annotated() = str("Highlight").isNotEmpty() || str("Comment").isNotEmpty()

@Composable
fun Modifier.recordMark(x: Json): Modifier {
    val marker = markers[x.str("Highlight")] ?: return this
    val color = markerColor(x.str("Highlight"))
    return semantics { stateDescription = marker + "标记" }
        .drawBehind {
            val xPos = 7.dp.toPx()
            drawLine(
                color,
                Offset(xPos, 12.dp.toPx()),
                Offset(xPos, size.height - 12.dp.toPx()),
                4.dp.toPx(),
                StrokeCap.Round,
            )
        }
}

@Composable
fun AnnotationSummary(x: Json, click: () -> Unit) {
    val marker = markers[x.str("Highlight")]
    HLine(Modifier.fillMaxWidth().clickable(onClick = click).gutter().padding(bottom = 12.dp)) {
        if (marker != null) Box(Modifier.size(10.dp).background(markerColor(x.str("Highlight")), CircleShape))
        Label(
            x.str("Comment").ifEmpty { marker.orEmpty() + "标记" },
            Modifier.weight(1f),
            14,
            Body,
            lines = 3,
        )
        IconLine(Glyph.Pencil, Muted, 16)
    }
}

@Composable
fun AnnotationSheet(app: CapApp, x: Json, close: () -> Unit) {
    val original = remember(x.str("ID")) { x }
    var highlight by remember { mutableStateOf(original.str("Highlight")) }
    var comment by remember { mutableStateOf(x.str("Comment")) }
    var busy by remember { mutableStateOf(false) }
    val count = comment.codePointCount(0, comment.length)
    val changed = highlight != original.str("Highlight") || comment.trim() != original.str("Comment")
    Sheet(
        "标记与备注",
        close,
        footer = {
            Footer("应用标记", "取消", close, !busy && changed && count <= 500) {
                busy = true
                app.work {
                    try {
                        app.annotate(original, highlight, comment)
                        close()
                    } finally {
                        busy = false
                    }
                }
            }
        },
    ) {
        Label(
            app.number(x) + "  " + x.str("Path").ifEmpty { x.title() },
            Modifier.gutter().padding(vertical = 8.dp),
            color = Muted,
            mono = true,
            lines = 2,
        )
        Section("标记颜色", markers[highlight] ?: "无颜色") {
            if (highlight.isNotEmpty() || comment.isNotEmpty())
                Link("清空") {
                    highlight = ""
                    comment = ""
                }
        }
        MarkerPicker(highlight) { highlight = it }
        Section("备注", "$count / 500")
        Entry(comment, Modifier.fillMaxWidth().gutter(), "填写备注", multi = true, mono = false) {
            comment = it
        }
        if (count > 500) Note("备注超过 500 个字符，请精简后再保存。", true)
        Note("标记和备注随会话保存，导出时默认包含备注。返回列表后可按颜色或备注筛选。")
    }
}

@Composable
internal fun MarkerPicker(highlight: String?, change: (String) -> Unit) {
    HLine(Modifier.fillMaxWidth().gutter(), 2) {
        (listOf("") + markers.keys).forEach { key ->
            val marker = markers[key]
            val selected = key == highlight
            Box(
                Modifier.weight(1f).height(48.dp)
                    .selectable(selected, role = Role.RadioButton) { change(key) }
                    .semantics { contentDescription = marker ?: "无颜色" },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(38.dp)
                        .then(if (selected) Modifier.border(1.5.dp, Ink, CircleShape) else Modifier)
                        .padding(5.dp)
                        .background(markerColor(key), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    if (marker == null) IconLine(Glyph.Ban, Muted, 18)
                    else if (selected) IconLine(Glyph.Check, Paper, 17, 2.5f)
                }
            }
        }
    }
}
