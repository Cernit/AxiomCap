package dev.axiomcap

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.delay

val Soft = RoundedCornerShape(11.dp)
val Mono =
    FontFamily(
        Font(R.font.jetbrains_regular),
        Font(R.font.jetbrains_medium, FontWeight.Medium),
        Font(R.font.jetbrains_semibold, FontWeight.SemiBold),
    )

fun Modifier.gutter() = padding(horizontal = 18.dp)

fun Modifier.tap(click: (() -> Unit)?) = if (click != null) clickable(onClick = click) else this

@Composable
fun IconLine(kind: Glyph, color: Color = Body, dp: Int = 22, stroke: Float = 1.85f) {
    val path = remember(kind) { PathParser().parsePathString(kind.d).toPath() }
    Canvas(Modifier.size(dp.dp)) {
        scale(size.width / 24f, pivot = Offset.Zero) {
            drawPath(
                path,
                color,
                style = Stroke(stroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }
    }
}

@Composable
fun Label(
    value: String,
    modifier: Modifier = Modifier,
    size: Int = 14,
    color: Color = Ink,
    bold: Boolean = false,
    lines: Int = Int.MAX_VALUE,
    mono: Boolean = false,
    align: TextAlign? = null,
    weight: FontWeight =
        if (bold) FontWeight.SemiBold else if (mono) FontWeight.Medium else FontWeight.Normal,
) {
    Text(
        value,
        modifier,
        color,
        fontSize = size.sp,
        fontWeight = weight,
        fontFamily = if (mono) Mono else FontFamily.SansSerif,
        lineHeight = (size + 7).sp,
        maxLines = lines,
        overflow = TextOverflow.Ellipsis,
        letterSpacing = if (mono) (-0.035).em else 0.sp,
        textAlign = align,
    )
}

@Composable
fun HLine(modifier: Modifier = Modifier, space: Int = 9, content: @Composable RowScope.() -> Unit) {
    Row(
        modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(space.dp),
        content = content,
    )
}

@Composable fun Gap(height: Int) = Spacer(Modifier.height(height.dp))

@Composable
fun DividerLine(inset: Boolean = true) =
    HorizontalDivider(if (inset) Modifier.gutter() else Modifier, color = Hair)

// Compose this only while loading. A quick read or navigation away cancels
// the delay before the bar and any placeholders take up space.
@Composable
internal fun LoadingProgress(content: @Composable () -> Unit = {}) {
    val visible by produceState(false) {
        delay(200)
        value = true
    }
    if (visible) {
        LinearProgressIndicator(Modifier.fillMaxWidth(), color = Muted, trackColor = Shade)
        content()
    }
}

@Composable
fun TinyButton(
    icon: Glyph,
    desc: String,
    color: Color = Ink,
    box: Int = 48,
    size: Int = 22,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        Modifier.size(box.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = desc },
        contentAlignment = Alignment.Center,
    ) {
        IconLine(icon, if (enabled) color else Line, size, 1.9f)
    }
}

@Composable
fun Link(text: String, color: Color = Body, icon: Glyph? = null, click: () -> Unit) {
    HLine(
        Modifier.clip(Soft)
            .clickable(role = Role.Button, onClick = click)
            .heightIn(min = 46.dp)
            .padding(horizontal = 10.dp),
        5,
    ) {
        if (icon != null) IconLine(icon, color, 17)
        Label(text, size = 14, color = color, weight = FontWeight.Medium)
    }
}

enum class Style {
    Main,
    Alt,
    DangerAlt,
    Text,
}

@Composable
fun Act(
    text: String,
    modifier: Modifier = Modifier,
    style: Style = Style.Main,
    enabled: Boolean = true,
    icon: Glyph? = null,
    height: Int = 48,
    size: Int = 15,
    click: () -> Unit,
) {
    val shape = RoundedCornerShape(when {
        height >= 52 -> 15.dp
        height >= 48 -> 13.dp
        else -> 11.dp
    })
    val color =
        when {
            !enabled -> Dim
            style == Style.Main -> Paper
            style == Style.DangerAlt -> Danger
            style == Style.Text -> Body
            else -> Ink
        }
    Row(
        modifier
            .heightIn(min = height.dp)
            .clip(shape)
            .background(
                if (style == Style.Main) (if (enabled) Ink else Shade) else Color.Transparent
            )
            .then(
                if (style == Style.Alt || style == Style.DangerAlt)
                    Modifier.border(1.dp, if (style == Style.DangerAlt) RedLine else Line, shape)
                else Modifier
            )
            .clickable(enabled = enabled, role = Role.Button, onClick = click)
            .padding(horizontal = 5.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) IconLine(icon, color, 18)
        Label(
            text,
            size = size,
            color = color,
            weight = FontWeight.Medium,
            align = TextAlign.Center,
        )
    }
}

@Composable
fun Pill(text: String, icon: Glyph? = null, color: Color = Body, click: (() -> Unit)? = null) {
    val bg =
        when (color) {
            Green -> Pale
            Gold -> Amber
            Danger -> Rose
            else -> Paper
        }
    val line =
        when (color) {
            Green -> GreenLine
            Gold -> AmberLine
            Danger -> RedLine
            else -> Line
        }
    HLine(
        Modifier.clip(Soft)
            .background(bg)
            .border(1.dp, line, Soft)
            .tap(click)
            .padding(horizontal = 7.dp, vertical = 3.dp),
        4,
    ) {
        if (icon != null) IconLine(icon, color, 14)
        Label(text, size = 12, color = color, weight = FontWeight.Medium)
    }
}

@Composable
fun Toggle(checked: Boolean, desc: String, enabled: Boolean = true, change: (Boolean) -> Unit) {
    Box(
        Modifier.size(42.dp, 48.dp)
            .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = change)
            .semantics { contentDescription = desc },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(42.dp, 24.dp)
                .background(if (!enabled) Dim else if (checked) Active else Line, CircleShape)
                .padding(3.dp)
        ) {
            Box(
                Modifier.align(if (checked) Alignment.CenterEnd else Alignment.CenterStart)
                    .size(18.dp)
                    .background(if (checked) Paper else Color.White, CircleShape)
            )
        }
    }
}

@Composable
fun Entry(
    value: String,
    modifier: Modifier = Modifier,
    hint: String = "",
    multi: Boolean = false,
    mono: Boolean = true,
    description: String = hint,
    minRows: Int = if (multi) 4 else 1,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    set: (String) -> Unit,
) {
    var focus by remember { mutableStateOf(false) }
    BasicTextField(
        value,
        set,
        modifier
            .onFocusChanged { focus = it.isFocused }
            .semantics { contentDescription = description }
            .heightIn(min = 48.dp)
            .background(Subtle, Soft)
            .border(if (focus) 1.35.dp else 1.dp, if (focus) Ink else Line, Soft)
            .padding(horizontal = 12.dp, vertical = 11.dp),
        singleLine = !multi,
        keyboardOptions = keyboardOptions,
        minLines = minRows,
        maxLines = if (multi) 12 else 1,
        cursorBrush = SolidColor(Accent),
        textStyle =
            TextStyle(
                color = Ink,
                fontSize = 15.sp,
                fontFamily = if (mono) Mono else FontFamily.SansSerif,
                lineHeight = 23.sp,
            ),
        decorationBox = { field ->
            Box(contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) Label(hint, color = Muted, lines = 1)
                field()
            }
        },
    )
}

@Composable
fun Search(
    value: String,
    hint: String,
    modifier: Modifier = Modifier,
    description: String = hint,
    submit: (() -> Unit)? = null,
    leadingAction: (() -> Unit)? = null,
    onValue: (String) -> Unit,
) {
    HLine(
        modifier
            .clip(Soft)
            .background(Base)
            .heightIn(min = 42.dp)
            .padding(start = if (leadingAction == null) 12.dp else 0.dp, end = 4.dp),
        if (leadingAction == null) 8 else 0,
    ) {
        if (leadingAction == null) IconLine(Glyph.Search, Muted, 18)
        else TinyButton(Glyph.Search, uiText(R.string.full_text_search), Muted, 40, 18, onClick = leadingAction)
        BasicTextField(
            value,
            onValue,
            Modifier.weight(1f).semantics { contentDescription = description }.padding(vertical = 9.dp),
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { submit?.invoke() ?: defaultKeyboardAction(ImeAction.Done) }),
            cursorBrush = SolidColor(Accent),
            textStyle = TextStyle(fontSize = 14.sp, color = Ink),
            decorationBox = { field ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty()) Label(hint, color = Muted, lines = 1)
                    field()
                }
            },
        )
        if (value.isNotEmpty()) TinyButton(Glyph.X, uiText(R.string.clear_search), Muted, 40, 18) { onValue("") }
    }
}

@Composable
fun Tabs(
    options: List<String>,
    index: Int,
    action: @Composable () -> Unit = {},
    select: (Int) -> Unit,
) {
    Box {
        HorizontalDivider(Modifier.align(Alignment.BottomCenter), color = Hair)
        HLine(Modifier.fillMaxWidth().padding(horizontal = 8.dp).height(IntrinsicSize.Min), 0) {
            options.forEachIndexed { i, name ->
                val on = index == i
                Box(
                    Modifier.weight(if (options.size >= 5) name.length.coerceIn(2, 4).toFloat() + 0.8f else 1f)
                        .fillMaxHeight().heightIn(min = 48.dp)
                        .selectable(on, role = Role.Tab) { select(i) },
                    contentAlignment = Alignment.Center,
                ) {
                    Label(
                        name,
                        Modifier.padding(vertical = 10.dp),
                        14,
                        if (on) Ink else Muted,
                        on,
                        align = TextAlign.Center,
                    )
                    if (on)
                        Box(
                            Modifier.align(Alignment.BottomCenter)
                                .size(24.dp, 3.dp)
                                .background(Accent, CircleShape)
                        )
                }
            }
            action()
        }
    }
}

@Composable
fun Segments(
    options: List<String>, index: Int, height: Int = 42,
    icons: List<Glyph> = emptyList(), select: (Int) -> Unit,
) {
    HLine(
        Modifier.fillMaxWidth().height(IntrinsicSize.Min).clip(Soft).background(Base).padding(3.dp),
        2,
    ) {
        options.forEachIndexed { i, name ->
            val selected = i == index
            HLine(
                Modifier.weight(1f)
                    .fillMaxHeight()
                    .heightIn(min = (height - 6).dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(if (selected) Paper else Color.Transparent)
                    .selectable(selected, role = Role.RadioButton) { select(i) }
                    .padding(horizontal = 2.dp, vertical = 6.dp),
                5,
            ) {
                Spacer(Modifier.weight(1f))
                icons.getOrNull(i)?.let { IconLine(it, if (selected) Active else Muted, 17, if (selected) 2.3f else 1.8f) }
                Label(
                    name,
                    size = if (icons.isEmpty()) 13 else 14,
                    color = if (selected) Ink else Muted,
                    weight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    align = TextAlign.Center,
                )
                Spacer(Modifier.weight(1f))
            }
        }
    }
}

@Composable
fun Section(title: String, sub: String = "", action: @Composable () -> Unit = {}) {
    HLine(Modifier.fillMaxWidth().gutter().heightIn(min = 46.dp)) {
        Label(title, Modifier.weight(1f), 15, bold = true)
        if (sub.isNotEmpty())
            Label(sub, Modifier.widthIn(max = 158.dp), size = 13, color = Muted, lines = 2)
        action()
    }
}

@Composable
fun InfoRow(
    title: String,
    value: String,
    mono: Boolean = false,
    color: Color = Ink,
    icon: Glyph? = null,
    click: (() -> Unit)? = null,
) {
    HLine(
        Modifier.fillMaxWidth().tap(click).gutter().heightIn(min = 55.dp).padding(vertical = 8.dp)
    ) {
        if (icon != null) IconLine(icon, Body, 19)
        Label(
            title,
            Modifier.widthIn(max = 148.dp),
            size = 15,
            color = if (click != null) Body else Muted,
        )
        Label(
            value,
            Modifier.weight(1f),
            size = if (mono) 14 else 15,
            color = color,
            mono = mono,
            weight = FontWeight.Medium,
            align = TextAlign.End,
        )
        if (click != null) IconLine(Glyph.ChevronRight, Faint, 17)
    }
    DividerLine()
}

@Composable
fun Note(text: String, warning: Boolean = false) {
    Row(
        Modifier.fillMaxWidth().gutter().padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        if (warning) Box(Modifier.padding(top = 2.dp)) { IconLine(Glyph.TriangleAlert, Gold, 17) }
        Label(text, size = 14, color = if (warning) Gold else Muted)
    }
}

@Composable
fun Empty(icon: Glyph, title: String, hint: String, action: @Composable () -> Unit = {}) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 54.dp, horizontal = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        IconLine(icon, Muted, 36, 1.7f)
        Gap(26)
        Label(title, size = 18, bold = true, align = TextAlign.Center)
        Gap(14)
        Label(hint, color = Muted, align = TextAlign.Center)
        Gap(30)
        action()
    }
}

@Composable
fun Confirm(
    title: String,
    detail: String,
    yes: String,
    close: () -> Unit,
    preview: @Composable () -> Unit = {},
    accept: () -> Unit,
) {
    Sheet(title, close, footer = {
        Footer(yes, uiText(R.string.cancel), close) {
            close()
            accept()
        }
    }) {
        Column(Modifier.gutter().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Label(detail, size = 15, color = Body)
            preview()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Sheet(
    title: String,
    close: () -> Unit,
    modifier: Modifier = Modifier,
    scrollable: Boolean = true,
    previewHeight: Dp = Dp.Unspecified,
    prioritizeInput: Boolean = false,
    headerAction: @Composable RowScope.() -> Unit = {},
    footer: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = close,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Paper,
        scrimColor = LocalPalette.current.veil,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        dragHandle = {
            Box(Modifier.padding(top = 9.dp, bottom = 3.dp).size(34.dp, 4.dp).background(Line, CircleShape))
        },
    ) {
        // Keep both anchors stable while an asynchronous file preview is loading.
        // On short displays the sheet still respects the available height and scrolls.
        val frame = if (previewHeight.isSpecified) modifier.height(previewHeight) else modifier
        // A landscape IME can leave less room than the fixed title and footer.
        val inputOnly = prioritizeInput && with(LocalDensity.current) {
            val ime = WindowInsets.ime.getBottom(this)
            ime > 0 && LocalWindowInfo.current.containerSize.height - ime < 240.dp.roundToPx()
        }
        Column(frame.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
            if (!inputOnly) HLine(Modifier.padding(start = 18.dp, end = 8.dp)) {
                Label(title, Modifier.weight(1f), 18, bold = true, lines = 2)
                headerAction()
                TinyButton(Glyph.X, uiText(R.string.close), Muted, onClick = close)
            }
            if (scrollable) {
                Column(
                    Modifier.fillMaxWidth()
                        .weight(1f, fill = previewHeight.isSpecified)
                        .verticalScroll(rememberScrollState())
                        .padding(bottom = 12.dp),
                    content = content,
                )
            } else {
                Column(Modifier.fillMaxWidth().weight(1f), content = content)
            }
            if (!inputOnly) footer()
        }
    }
}

@Composable
fun AppBar(
    title: String,
    back: (() -> Unit)? = null,
    action: @Composable RowScope.() -> Unit = {},
) {
    HLine(Modifier.fillMaxWidth().heightIn(min = if (back == null) 60.dp else 56.dp).padding(end = 7.dp), 0) {
        if (back != null) TinyButton(Glyph.ArrowLeft, uiText(R.string.back), box = 56, size = 24, onClick = back)
        Label(
            title,
            Modifier.weight(1f).padding(start = if (back == null) 18.dp else 4.dp),
            if (back == null) 24 else 18,
            bold = true, lines = 2,
        )
        action()
    }
}

@Composable
fun Page(
    title: String,
    back: () -> Unit,
    action: @Composable RowScope.() -> Unit = {},
    footer: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    BackHandler(onBack = back)
    Column(Modifier.fillMaxSize().background(Paper)) {
        AppBar(title, back, action)
        DividerLine(false)
        Column(Modifier.fillMaxWidth().weight(1f), content = content)
        footer()
    }
}

@Composable
fun FooterRow(content: @Composable RowScope.() -> Unit) {
    DividerLine(false)
    HLine(Modifier.fillMaxWidth().gutter().padding(vertical = 10.dp), 10, content)
}

@Composable
fun Footer(
    main: String,
    alt: String = "",
    back: () -> Unit = {},
    enabled: Boolean = true,
    click: () -> Unit,
) {
    FooterRow {
        if (alt.isNotEmpty())
            Act(
                alt,
                Modifier.weight(133f),
                if (alt == uiText(R.string.cancel)) Style.Text else Style.Alt,
                click = back,
            )
        Act(main, Modifier.weight(227f), enabled = enabled, click = click)
    }
}

@Composable
fun Scroll(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 16.dp),
        content = content,
    )
}

private val timestampFormats = ConcurrentHashMap<String, DateTimeFormatter>()

fun stamp(time: Long, pattern: String = "HH:mm:ss"): String {
    val formatter = timestampFormats.computeIfAbsent(pattern) {
        DateTimeFormatter.ofPattern(it, Locale.ENGLISH)
    }
    return formatter.format(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()))
}

fun bytes(n: Long) =
    when {
        n < 0 -> uiText(R.string.unknown)
        n < 1024 -> "$n B"
        n < 1048576 -> "%.1f KiB".format(n / 1024.0)
        n < 1073741824 -> "%.1f MiB".format(n / 1048576.0)
        else -> "%.2f GiB".format(n / 1073741824.0)
    }
