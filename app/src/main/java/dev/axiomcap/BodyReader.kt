package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class TextPage(val start: Int, val end: Int, val line: Int)

// Keep layout work bounded without dropping line breaks or splitting a
// surrogate pair. Offsets stay relative to the complete displayed text.
internal fun textPages(text: String): List<TextPage> = buildList {
    var start = 0
    var line = 1
    do {
        var end = start
        var breaks = 0
        var lastBreak = start
        while (end < text.length && end - start < 4096 && breaks < 80) {
            if (text[end++] == '\n') {
                breaks++
                lastBreak = end
            }
        }
        if (end < text.length) {
            if (lastBreak > start) end = lastBreak
            else if (text[end].isLowSurrogate() && text[end - 1].isHighSurrogate()) end--
        }
        add(TextPage(start, end, line))
        line += breaks
        start = end
    } while (start < text.length)
}

internal fun textMatches(text: String, term: String, caseSensitive: Boolean = false): List<Int> = buildList {
    if (term.isEmpty()) return@buildList
    var i = 0
    while (i < text.length && size < 10001) {
        val found = text.indexOf(term, startIndex = i, ignoreCase = !caseSensitive)
        if (found < 0) break
        add(found)
        i = found + term.length
    }
}

@Composable
internal fun BodyReader(
    title: String,
    m: Json,
    initialMode: BodyMode?,
    initialFind: String,
    caseSensitive: Boolean,
    decode: (ByteArray) -> Unit,
    display: BodyDisplay = rememberBodyDisplay(m),
    close: () -> Unit,
) {
    var selected by remember(m) { mutableStateOf(initialMode) }
    var term by remember { mutableStateOf(initialFind) }
    var sensitive by remember { mutableStateOf(caseSensitive) }
    var locate by remember { mutableStateOf(initialMode == BodyMode.FORMATTED && initialFind.isNotEmpty()) }
    val bytes = display.raw
    val preview = display.preview
    val decoded = preview?.decoded
    val image = preview?.image
    val modes = remember(preview) { preview?.modes(full = true).orEmpty() }
    val mode = selected?.takeIf { it in modes } ?: modes.firstOrNull()
    val text = preview.displayText(bytes, mode, Int.MAX_VALUE)
    // Formatting can change a literal or hide markup matched in history.
    // Only choose a different view on first open.
    LaunchedEffect(text, mode, term, sensitive) {
        if (text == null || !locate) return@LaunchedEffect
        locate = false
        if (mode != BodyMode.FORMATTED || term != initialFind) return@LaunchedEffect
        val raw = if (decoded == null) preview?.rawText else preview?.decodedText
        val useRaw = raw != null && withContext(Dispatchers.Default) {
            !text.contains(term, ignoreCase = !sensitive) && raw.contains(term, ignoreCase = !sensitive)
        }
        if (useRaw) selected = if (decoded == null) BodyMode.RAW else BodyMode.DECODED_TEXT
    }
    Page(
        title,
        close,
        action = {
            TinyButton(Glyph.Code, uiText(R.string.send_body_to_codec), enabled = mode != null) {
                if (mode != null) decode(mode.bytes(bytes, decoded))
            }
            text?.let { CopyTextButton(uiText(R.string.copy_body), it) }
        },
    ) {
        Gap(8)
        if (preview == null || mode == null) {
            LoadingProgress()
            return@Page
        }
        if (modes.size > 1) BodyModes(modes, mode) { selected = it }
        else Label(mode.title, Modifier.gutter(), size = 13, color = Muted)
        Gap(10)
        if (mode == BodyMode.IMAGE && image?.archived == true) Note(archiveImageNotice)
        else if (m.optBoolean("Partial")) Note(uiText(R.string.incomplete_body_searching_captured_data_only), true)
        preview.view.str("Notice").takeIf { it.isNotEmpty() }?.let { Note(it, true) }
        if (preview.imageIssue.isNotEmpty()) Note(preview.imageIssue, true)
        when {
            mode == BodyMode.IMAGE && image != null -> {
                ImagePreview(image, Modifier.weight(1f), zoomable = true)
                HLine(Modifier.gutter().padding(vertical = 12.dp)) {
                    Label(image.description, Modifier.weight(1f), size = 13, color = Muted, mono = true)
                    Label(uiText(R.string.double_tap_or_pinch_to_zoom), size = 13, color = Muted)
                }
            }
            text == null -> LoadingProgress()
            else -> key(text, mode) {
                SearchableText(text, mode.hex, term, sensitive, { sensitive = it }) { term = it }
            }
        }
    }
}

@Composable
private fun ColumnScope.SearchableText(
    text: String,
    hex: Boolean,
    term: String,
    sensitive: Boolean,
    changeCase: (Boolean) -> Unit,
    update: (String) -> Unit,
) {
    val focus = LocalFocusManager.current
    val pages = remember(text) { textPages(text) }
    val matches by key(term, text, sensitive) {
        produceState(emptyList<Int>()) {
            value = withContext(Dispatchers.Default) { textMatches(text, term, sensitive) }
        }
    }
    var cursor by remember(term, sensitive) { mutableIntStateOf(0) }
    var index by remember { mutableIntStateOf(0) }
    val count = matches.size.coerceAtMost(10000)
    val active = matches.getOrNull(cursor) ?: -1
    fun pageFor(offset: Int) = pages.indexOfLast { it.start <= offset }.coerceAtLeast(0)
    LaunchedEffect(active, term, matches) {
        if (active >= 0) index = pageFor(active)
    }
    fun move(amount: Int) {
        if (count == 0) return
        focus.clearFocus()
        cursor = (cursor + amount + count) % count
        index = pageFor(matches[cursor])
    }
    HLine(Modifier.padding(start = 20.dp, end = 8.dp), 3) {
        Search(term, uiText(R.string.find_in_body), Modifier.weight(1f)) { if (it.codePointCount(0, it.length) <= 256) update(it) }
        Box(
            Modifier.size(38.dp).background(if (sensitive) Wash else Base, Soft)
                .toggleable(sensitive, role = Role.Checkbox, onValueChange = changeCase)
                .semantics { contentDescription = uiText(R.string.case_sensitive) },
            contentAlignment = Alignment.Center,
        ) { Label("Aa", color = if (sensitive) Active else Body, bold = sensitive) }
        if (term.isNotEmpty()) {
            Label(
                if (count == 0) uiText(R.string.bodyreader_matches) else "${cursor + 1} / $count" + if (matches.size > count) "+" else "",
                size = 12,
                color = Muted,
            )
            TinyButton(Glyph.ChevronUp, uiText(R.string.previous_match), box = 40, enabled = count > 0) { move(-1) }
            TinyButton(Glyph.ChevronDown, uiText(R.string.next_match), box = 40, enabled = count > 0) { move(1) }
        }
    }
    if (pages.size > 1)
        HLine(Modifier.gutter()) {
            Act(uiText(R.string.previous_page), Modifier.weight(1f), Style.Text, index > 0, height = 42) { index-- }
            Label("${index + 1} / ${pages.size}", color = Body, mono = true)
            Act(uiText(R.string.next_page), Modifier.weight(1f), Style.Text, index < pages.lastIndex, height = 42) { index++ }
        }
    else Gap(12)
    val page = pages[index]
    val onPage = active in page.start until page.end
    val end = if (onPage) maxOf(page.end, active + term.length) else page.end
    val part = remember(text, page, end) { text.substring(page.start, end) }
    val ranges = remember(matches, term, page, end) {
        matches.asSequence().dropWhile { it < page.start }.takeWhile { it < end }.map {
            TextRange(it - page.start, minOf(it + term.length, end) - page.start)
        }.toList()
    }
    val scroll = rememberScrollState()
    var layout by remember(part) { mutableStateOf<TextLayoutResult?>(null) }
    LaunchedEffect(index, active, layout, scroll.viewportSize) {
        val measured = layout ?: return@LaunchedEffect
        if (measured.layoutInput.text.text != part) return@LaunchedEffect
        val y = if (onPage) {
            val line = measured.getLineForOffset(active - page.start)
            measured.getLineTop(line).toInt() - scroll.viewportSize / 4
        } else 0
        scroll.scrollTo(y.coerceAtLeast(0))
    }
    Column(Modifier.fillMaxWidth().weight(1f).background(Base).verticalScroll(scroll)) {
        CodeBox(
            part, hex = hex, firstLine = page.line, matches = ranges, active = active - page.start,
            onLayout = { layout = it },
        )
    }
}
