package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.LinearProgressIndicator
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
fun BodyReader(
    title: String,
    m: Json,
    initialTab: Int,
    initialFind: String,
    caseSensitive: Boolean,
    decode: (ByteArray) -> Unit,
    close: () -> Unit,
) {
    var tab by remember { mutableIntStateOf(initialTab) }
    var term by remember { mutableStateOf(initialFind) }
    var sensitive by remember { mutableStateOf(caseSensitive) }
    var locate by remember { mutableStateOf(initialTab == 0 && initialFind.isNotEmpty()) }
    val bytes = remember(m) { m.body() }
    val preview by key(m) {
        produceState<Json?>(null) { value = withContext(Dispatchers.Default) { m.bodyPreview() } }
    }
    val decoded = remember(preview) { preview?.takeUnless { it.isNull("Body") }?.body() }
    val text by key(preview, tab) {
        produceState<String?>(null) {
            val view = preview ?: return@produceState
            value = withContext(Dispatchers.Default) {
                when (tab) {
                    0 -> m.formattedBody(bytes, view)
                    1 -> renderBody(bytes, 0)
                    3 -> renderBody(decoded ?: bytes, 0)
                    else -> renderBody(bytes, 2, bytes.size)
                }
            }
        }
    }
    // Formatting JSON can introduce whitespace inside the literal that
    // matched in the history. Only choose a different view on first open.
    LaunchedEffect(text, tab, term, sensitive) {
        val display = text ?: return@LaunchedEffect
        if (!locate) return@LaunchedEffect
        locate = false
        if (tab != 0 || term != initialFind) return@LaunchedEffect
        val useRaw = withContext(Dispatchers.Default) {
            !display.contains(term, ignoreCase = !sensitive) &&
                (decoded ?: bytes).text()?.contains(term, ignoreCase = !sensitive) == true
        }
        if (useRaw) tab = if (decoded == null) 1 else 3
    }
    Page(
        title,
        close,
        action = {
            TinyButton(Glyph.Code, "发送正文到编解码", enabled = preview != null) {
                decode(if (tab == 0 || tab == 3) decoded ?: bytes else bytes)
            }
            text?.let { CopyTextButton("复制正文", it) }
        },
    ) {
        Gap(8)
        val modes = listOf("格式化", "原始", "十六进制") + if (decoded != null) listOf("解压原文") else emptyList()
        Box(Modifier.gutter()) { Segments(modes, tab, 40) { tab = it } }
        Gap(10)
        if (m.optBoolean("Partial")) Note("正文不完整，仅查找已采集部分。", true)
        if (tab == 0) preview?.str("Notice")?.takeIf { it.isNotEmpty() }?.let { Note(it, true) }
        val body = text
        if (body == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else key(body, tab) {
            SearchableText(body, tab == 2, term, sensitive, { sensitive = it }) { term = it }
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
        Search(term, "在正文中查找", Modifier.weight(1f)) { if (it.codePointCount(0, it.length) <= 256) update(it) }
        Box(
            Modifier.size(38.dp).background(if (sensitive) Wash else Base, Soft)
                .toggleable(sensitive, role = Role.Checkbox, onValueChange = changeCase)
                .semantics { contentDescription = "区分大小写" },
            contentAlignment = Alignment.Center,
        ) { Label("Aa", color = if (sensitive) Active else Body, bold = sensitive) }
        if (term.isNotEmpty()) {
            Label(
                if (count == 0) "0 项" else "${cursor + 1} / $count" + if (matches.size > count) "+" else "",
                size = 12,
                color = Muted,
            )
            TinyButton(Glyph.ChevronUp, "上一处匹配", box = 40, enabled = count > 0) { move(-1) }
            TinyButton(Glyph.ChevronDown, "下一处匹配", box = 40, enabled = count > 0) { move(1) }
        }
    }
    if (pages.size > 1)
        HLine(Modifier.gutter()) {
            Act("上一页", Modifier.weight(1f), Style.Text, index > 0, height = 42) { index-- }
            Label("${index + 1} / ${pages.size}", color = Body, mono = true)
            Act("下一页", Modifier.weight(1f), Style.Text, index < pages.lastIndex, height = 42) { index++ }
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
