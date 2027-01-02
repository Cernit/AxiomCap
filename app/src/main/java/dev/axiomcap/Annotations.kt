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

private val markers get() = linkedMapOf(
    "orange" to uiText(R.string.orange),
    "red" to uiText(R.string.red),
    "green" to uiText(R.string.green),
    "blue" to uiText(R.string.blue),
    "purple" to uiText(R.string.purple),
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

val annotationChoices get() =
    mapOf("" to uiText(R.string.any), "any" to uiText(R.string.marked_or_annotated), "note" to uiText(R.string.with_notes), "color" to uiText(R.string.color_marked)) + markers

fun Json.annotated() = str("Highlight").isNotEmpty() || str("Comment").isNotEmpty()

@Composable
fun Modifier.recordMark(x: Json): Modifier {
    val marker = markers[x.str("Highlight")] ?: return this
    val color = markerColor(x.str("Highlight"))
    return semantics { stateDescription = uiText(R.string.colored_mark, marker) }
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
            x.str("Comment").ifEmpty { if (marker == null) uiText(R.string.mark) else uiText(R.string.colored_mark, marker) },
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
        uiText(R.string.marks_and_notes),
        close,
        footer = {
            Footer(uiText(R.string.apply_mark), uiText(R.string.cancel), close, !busy && changed && count <= 500) {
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
        Section(uiText(R.string.mark_color), markers[highlight] ?: uiText(R.string.no_color)) {
            if (highlight.isNotEmpty() || comment.isNotEmpty())
                Link(uiText(R.string.clear)) {
                    highlight = ""
                    comment = ""
                }
        }
        MarkerPicker(highlight) { highlight = it }
        Section(uiText(R.string.notes), "$count / 500")
        Entry(comment, Modifier.fillMaxWidth().gutter(), uiText(R.string.add_a_note), multi = true, mono = false) {
            comment = it
        }
        if (count > 500) Note(uiText(R.string.shorten_the_note_to_characters_or), true)
        Note(uiText(R.string.marks_and_notes_are_saved_with))
    }
}

@Composable
internal fun MarkerPicker(highlight: String?, change: (String) -> Unit) {
    GroupCard {
        HLine(Modifier.fillMaxWidth().padding(8.dp), 2) {
            (listOf("") + markers.keys).forEach { key ->
                val marker = markers[key]
                val selected = key == highlight
                Box(
                    Modifier.weight(1f).height(48.dp)
                        .selectable(selected, role = Role.RadioButton) { change(key) }
                        .semantics { contentDescription = marker ?: uiText(R.string.no_color) },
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
}
