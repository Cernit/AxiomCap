package dev.axiomcap

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.suqi8.coui.kmp.basic.Text
import org.json.JSONArray

// Values such as Set-Cookie must keep their order and individual lines.
internal fun JSONArray.headerValue() = (0 until length()).joinToString("\n") { getString(it) }

@Composable
internal fun MessageFields(title: String, h: Json?, initiallyOpen: Boolean) {
    var expanded by remember { mutableStateOf(initiallyOpen) }
    val count = h?.length() ?: 0
    HLine(
        Modifier.fillMaxWidth().clickable(enabled = count > 0, role = Role.Button) { expanded = !expanded }
            .gutter().heightIn(min = 56.dp)
    ) {
        Label(title, Modifier.weight(1f), 16, Ink, bold = true)
        Label(uiText(R.string.item_count, count), Modifier.background(Base, CircleShape).padding(horizontal = 9.dp, vertical = 3.dp),
            size = 13, color = Body)
        if (count > 0) DisclosureChevron(expanded)
    }
    DividerLine()
    if (!expanded || h == null) return
    val names = remember(h) { h.keys().asSequence().sorted().toList() }
    names.forEach { name ->
        val values = h.optJSONArray(name) ?: return@forEach
        key(name) {
            HeaderField(name, remember(values) { values.headerValue() })
            DividerLine()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HeaderField(name: String, value: String) {
    var expanded by remember(value) { mutableStateOf(false) }
    var overflow by remember(value) { mutableStateOf(false) }
    val stacked = name.length + value.length > 32 || '\n' in value
    val preview = remember(value) { value.preview(192) }
    Column(Modifier.fillMaxWidth().padding(start = 18.dp, end = 7.dp)) {
        HLine(Modifier.fillMaxWidth().heightIn(min = 48.dp), 5) {
            SelectionContainer(Modifier.weight(1f)) {
                FlowRow(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Label(name, Modifier.padding(end = 8.dp), 13, Muted, mono = true)
                    if (!stacked) Label(value.ifEmpty { uiText(R.string.empty_value) }, size = 13, mono = true)
                }
            }
            if (expanded || overflow || preview != value) {
                val action = if (expanded) uiText(R.string.collapse) else uiText(R.string.expand)
                HLine(
                    Modifier.clip(CircleShape).clickable(role = Role.Button) { expanded = !expanded }
                        .semantics { contentDescription = "$action $name" }
                        .padding(vertical = 5.dp).background(Wash, CircleShape)
                        .heightIn(min = 34.dp).padding(horizontal = 10.dp), 4,
                ) {
                    Label(action, size = 13, color = Active)
                    DisclosureChevron(expanded, Active, 15)
                }
            }
            CopyTextButton(uiText(R.string.pluginviews_copy, name), value)
        }
        if (stacked) {
            // Bound layout work for very large headers, including unbroken tokens.
            Column(Modifier.fillMaxWidth().padding(end = 11.dp, bottom = 12.dp)) {
                if (expanded && (value.length > 4096 || value.count { it == '\n' } >= 80)) BodyText(value)
                else SelectionContainer {
                    Text(
                        (if (expanded) value else preview).ifEmpty { uiText(R.string.empty_value) },
                        fontFamily = Mono, fontSize = 13.sp, lineHeight = 20.sp, color = Ink,
                        maxLines = if (expanded) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis,
                        onTextLayout = { if (!expanded) overflow = it.hasVisualOverflow },
                    )
                }
            }
        }
    }
}
