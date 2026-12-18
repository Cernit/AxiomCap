package dev.axiomcap

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

val Ink = Color(0xff191a1c)
val Body = Color(0xff3f4145)
val Muted = Color(0xff64676e)
val Faint = Color(0xff797c82)
val Dim = Color(0xffa2a4a8)
val Hair = Color(0xffe3e3e3)
val Line = Color(0xffcfcfd0)
val White = Color.White
val Base = Color(0xfff6f6f5)
val Shade = Color(0xffefefee)
val Accent = Color(0xffff5523)
val Active = Color(0xffc33d10)
val Wash = Color(0xfffff0e7)
val ColorMatch = Color(0xffffd1b8)
val Danger = Color(0xffba332a)
val Rose = Color(0xfffcece9)
val RedLine = Color(0xffe5b4b0)
val Green = Color(0xff14724f)
val Pale = Color(0xffe5f5eb)
val GreenLine = Color(0xffb4dec8)
val Blue = Color(0xff2850a4)
val Gold = Color(0xff965410)
val Amber = Color(0xfffff4df)
val AmberLine = Color(0xffead1a7)
val Soft = RoundedCornerShape(7.dp)
val Mono =
    FontFamily(
        Font(R.font.jetbrains_regular),
        Font(R.font.jetbrains_medium, FontWeight.Medium),
        Font(R.font.jetbrains_semibold, FontWeight.SemiBold),
    )
val theme =
    lightColorScheme(
        primary = Ink,
        onPrimary = White,
        surface = White,
        background = White,
        onBackground = Ink,
        onSurface = Ink,
        onSurfaceVariant = Muted,
        surfaceContainer = White,
        surfaceContainerHigh = White,
        secondaryContainer = Wash,
        onSecondaryContainer = Active,
        outline = Line,
        error = Danger,
    )

fun Modifier.gutter() = padding(horizontal = 20.dp)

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
        letterSpacing = 0.sp,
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
        7,
    ) {
        if (icon != null) IconLine(icon, color, 17)
        Label(text, size = 15, color = color, weight = FontWeight.Medium)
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
    height: Int = 50,
    size: Int = 16,
    click: () -> Unit,
) {
    val shape = RoundedCornerShape(8.dp)
    val color =
        when {
            !enabled -> Dim
            style == Style.Main -> White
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
            else -> White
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
                .background(if (!enabled) Dim else if (checked) Ink else Line, CircleShape)
                .padding(3.dp)
        ) {
            Box(
                Modifier.align(if (checked) Alignment.CenterEnd else Alignment.CenterStart)
                    .size(18.dp)
                    .background(White, CircleShape)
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
fun Search(value: String, hint: String, modifier: Modifier = Modifier, onValue: (String) -> Unit) {
    HLine(
        modifier
            .clip(Soft)
            .background(Base)
            .heightIn(min = 46.dp)
            .padding(start = 12.dp, end = 4.dp)
    ) {
        IconLine(Glyph.Search, Muted, 19)
        BasicTextField(
            value,
            onValue,
            Modifier.weight(1f).semantics { contentDescription = hint }.padding(vertical = 11.dp),
            singleLine = true,
            cursorBrush = SolidColor(Accent),
            textStyle = TextStyle(fontSize = 15.sp, color = Ink),
            decorationBox = { field ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty()) Label(hint, color = Muted, lines = 1)
                    field()
                }
            },
        )
        if (value.isNotEmpty()) TinyButton(Glyph.CircleX, "清除搜索", Muted, 40, 18) { onValue("") }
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
                    Modifier.weight(1f).fillMaxHeight().heightIn(min = 48.dp).selectable(
                        on,
                        role = Role.Tab,
                    ) {
                        select(i)
                    },
                    contentAlignment = Alignment.Center,
                ) {
                    Label(
                        name,
                        Modifier.padding(vertical = 10.dp),
                        15,
                        if (on) Ink else Muted,
                        on,
                        align = TextAlign.Center,
                    )
                    if (on)
                        Box(
                            Modifier.align(Alignment.BottomCenter)
                                .size(32.dp, 3.dp)
                                .background(Accent)
                        )
                }
            }
            action()
        }
    }
}

@Composable
fun Segments(options: List<String>, index: Int, height: Int = 44, select: (Int) -> Unit) {
    HLine(
        Modifier.fillMaxWidth().height(IntrinsicSize.Min).clip(Soft).border(1.dp, Line, Soft),
        0,
    ) {
        options.forEachIndexed { i, name ->
            val selected = i == index
            if (i > 0 && !selected && index != i - 1) VerticalDivider(color = Line)
            Box(
                Modifier.weight(1f)
                    .fillMaxHeight()
                    .heightIn(min = height.dp)
                    .background(if (selected) Ink else Color.Transparent)
                    .selectable(selected, role = Role.RadioButton) { select(i) }
                    .padding(vertical = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Label(
                    name,
                    color = if (selected) White else Body,
                    weight = if (selected) FontWeight.Medium else FontWeight.Normal,
                    align = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
fun Section(title: String, sub: String = "", action: @Composable () -> Unit = {}) {
    HLine(Modifier.fillMaxWidth().gutter().heightIn(min = 52.dp)) {
        Label(title, Modifier.weight(1f), 16, bold = true)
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
    Dialog(
        onDismissRequest = close,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier.padding(horizontal = 26.dp)
                .widthIn(max = 450.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(White)
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Label(title, size = 21, bold = true)
            preview()
            Label(detail, size = 15, color = Body)
            HLine {
                Act("取消", Modifier.weight(1f), Style.Text, click = close)
                Act(yes, Modifier.weight(1.6f), size = 15) {
                    close()
                    accept()
                }
            }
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
    footer: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = close,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = White,
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        dragHandle = {
            Box(Modifier.padding(vertical = 10.dp).size(40.dp, 4.dp).background(Line, CircleShape))
        },
    ) {
        Column(modifier.fillMaxWidth()) {
            HLine(Modifier.padding(start = 20.dp, end = 8.dp)) {
                Label(title, Modifier.weight(1f), 21, bold = true)
                TinyButton(Glyph.X, "关闭", Muted, onClick = close)
            }
            if (scrollable) {
                Column(
                    Modifier.fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                        .padding(bottom = 12.dp),
                    content = content,
                )
            } else {
                Column(Modifier.fillMaxWidth().weight(1f), content = content)
            }
            footer()
        }
    }
}

@Composable
fun AppBar(
    title: String,
    back: (() -> Unit)? = null,
    action: @Composable RowScope.() -> Unit = {},
) {
    HLine(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(end = 7.dp), 0) {
        if (back != null) TinyButton(Glyph.ArrowLeft, "返回", box = 56, size = 24, onClick = back)
        Label(
            title,
            Modifier.weight(1f).padding(start = if (back == null) 20.dp else 4.dp),
            if (back == null) 24 else 20,
            bold = true,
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
    Column(Modifier.fillMaxSize().background(White)) {
        AppBar(title, back, action)
        Column(Modifier.fillMaxWidth().weight(1f), content = content)
        footer()
    }
}

@Composable
fun FooterRow(content: @Composable RowScope.() -> Unit) {
    DividerLine(false)
    HLine(Modifier.fillMaxWidth().gutter().padding(top = 15.dp, bottom = 11.dp), 10, content)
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
                if (alt == "取消") Style.Text else Style.Alt,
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
        DateTimeFormatter.ofPattern(it, Locale.CHINA)
    }
    return formatter.format(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()))
}

fun bytes(n: Long) =
    when {
        n < 0 -> "未知"
        n < 1024 -> "$n B"
        n < 1048576 -> "%.1f KiB".format(n / 1024.0)
        else -> "%.1f MiB".format(n / 1048576.0)
    }
