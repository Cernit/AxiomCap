package dev.axiomcap

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.DialogWindowProvider
import io.github.suqi8.coui.kmp.basic.BasicComponent
import io.github.suqi8.coui.kmp.basic.Button
import io.github.suqi8.coui.kmp.basic.ButtonDefaults
import io.github.suqi8.coui.kmp.basic.ButtonMaterial
import io.github.suqi8.coui.kmp.basic.Chip
import io.github.suqi8.coui.kmp.basic.ChipDefaults
import io.github.suqi8.coui.kmp.basic.EmptyState
import io.github.suqi8.coui.kmp.basic.HorizontalDivider
import io.github.suqi8.coui.kmp.basic.Icon
import io.github.suqi8.coui.kmp.basic.IconButton
import io.github.suqi8.coui.kmp.basic.LinearProgressIndicator
import io.github.suqi8.coui.kmp.basic.SegmentButton
import io.github.suqi8.coui.kmp.basic.SmallTitle
import io.github.suqi8.coui.kmp.basic.SmallTopAppBar
import io.github.suqi8.coui.kmp.basic.Switch
import io.github.suqi8.coui.kmp.basic.TabRow
import io.github.suqi8.coui.kmp.basic.TagView
import io.github.suqi8.coui.kmp.basic.TagViewColors
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.basic.TextField
import io.github.suqi8.coui.kmp.basic.TextFieldMode
import io.github.suqi8.coui.kmp.basic.TopAppBar
import io.github.suqi8.coui.kmp.icon.COUIIcons
import io.github.suqi8.coui.kmp.icon.extended.*
import io.github.suqi8.coui.kmp.layout.DialogButtonBar
import io.github.suqi8.coui.kmp.layout.DialogButtonBarAction
import io.github.suqi8.coui.kmp.squircle.SquircleShape
import io.github.suqi8.coui.kmp.theme.COUITheme
import io.github.suqi8.coui.kmp.theme.LocalContentColor
import io.github.suqi8.coui.kmp.utils.CouiHapticEffect
import io.github.suqi8.coui.kmp.utils.rememberCouiHaptic
import io.github.suqi8.coui.kmp.window.WindowBottomSheet
import io.github.suqi8.coui.kmp.window.WindowDialog
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.delay

val Soft = SquircleShape(16.dp)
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
    val vector = when (kind) {
        Glyph.ArrowLeft -> COUIIcons.Back
        Glyph.ChevronRight -> COUIIcons.ChevronForward
        Glyph.ChevronUp -> COUIIcons.ExpandLess
        Glyph.ChevronDown -> COUIIcons.ExpandMore
        Glyph.Copy -> COUIIcons.Copy
        Glyph.EllipsisVertical -> COUIIcons.More
        Glyph.LayoutGrid -> COUIIcons.GridView
        Glyph.ListFilter -> COUIIcons.Filter
        Glyph.Plus -> COUIIcons.Add
        Glyph.Search -> COUIIcons.Search
        Glyph.Upload -> COUIIcons.UploadCloud
        Glyph.Import -> COUIIcons.Import
        Glyph.History -> COUIIcons.Recent
        Glyph.Settings -> COUIIcons.Settings
        Glyph.X -> COUIIcons.Close
        Glyph.EyeOff -> COUIIcons.Hide
        Glyph.Eye -> COUIIcons.Show
        Glyph.Check -> COUIIcons.Ok
        Glyph.Pencil -> COUIIcons.Edit
        Glyph.Info -> COUIIcons.Info
        Glyph.Pause -> COUIIcons.Pause
        Glyph.Play -> COUIIcons.Play
        Glyph.Send -> COUIIcons.Send
        Glyph.Share -> COUIIcons.Share
        Glyph.SlidersHorizontal -> COUIIcons.Tune
        Glyph.LockKeyhole -> COUIIcons.Lock
        Glyph.Clock -> COUIIcons.Timer
        else -> null
    }
    if (vector != null) {
        Icon(vector, null, Modifier.size(dp.dp), color)
        return
    }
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
        LinearProgressIndicator(Modifier.fillMaxWidth(), height = 3.dp)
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
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(box.dp).semantics {
            contentDescription = desc
            role = Role.Button
            if (!enabled) disabled()
        },
        enabled = enabled,
        material = false,
        minHeight = box.dp,
        minWidth = box.dp,
        backgroundColor = Color.Transparent,
    ) {
        IconLine(icon, if (enabled) color else Dim, size, 1.9f)
    }
}

@Composable
fun Link(text: String, color: Color = Body, icon: Glyph? = null, click: () -> Unit) {
    Button(
        onClick = click,
        colors = ButtonDefaults.buttonColors(color = Color.Transparent, contentColor = color),
        minWidth = 0.dp,
        material = ButtonMaterial.None,
        minHeight = 46.dp,
        insideMargin = PaddingValues(horizontal = 10.dp),
    ) {
        if (icon != null) {
            IconLine(icon, color, 17)
            Spacer(Modifier.width(5.dp))
        }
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
    val haptic = rememberCouiHaptic()
    val colors = when (style) {
        Style.Main -> ButtonDefaults.buttonColorsPrimary()
        Style.Alt -> ButtonDefaults.buttonColors()
        Style.DangerAlt -> ButtonDefaults.buttonColors(color = Rose, contentColor = Danger)
        Style.Text -> ButtonDefaults.buttonColors(color = Color.Transparent, contentColor = Active)
    }
    Button(
        onClick = {
            if (style == Style.Main) haptic(CouiHapticEffect.KeyboardTouch)
            click()
        },
        modifier = modifier,
        enabled = enabled,
        colors = colors,
        material = if (style == Style.Text) ButtonMaterial.None else ButtonMaterial.Auto,
        minWidth = 0.dp,
        minHeight = height.dp,
        insideMargin = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
    ) {
        val color = LocalContentColor.current
        if (icon != null) {
            IconLine(icon, color, 18)
            Spacer(Modifier.width(6.dp))
        }
        Label(text, size = size, color = color, weight = FontWeight.Medium, align = TextAlign.Center)
    }
}

@Composable
fun Pill(text: String, icon: Glyph? = null, color: Color = Body, click: (() -> Unit)? = null) {
    val bg =
        when (color) {
            Green -> Pale
            Gold -> Amber
            Danger -> Rose
            else -> Base
        }
    if (click == null && icon == null) {
        TagView(
            text = text,
            modifier = Modifier,
            shape = CircleShape,
            colors = TagViewColors(bg, color, Color.Transparent),
            strokeWidth = 0.dp,
            textSize = 12.dp,
            insideMargin = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
        )
        return
    }
    Chip(
        selected = false,
        onClick = click ?: {},
        label = text,
        icon = icon?.let { { IconLine(it, color, 14) } },
        minWidth = 0.dp,
        minHeight = 28.dp,
        maxWidth = 300.dp,
        cornerRadius = 14.dp,
        colors = ChipDefaults.chipColors(containerColor = bg, contentColor = color),
        insideMargin = PaddingValues(horizontal = 10.dp),
    )
}

@Composable
fun Toggle(checked: Boolean, desc: String, enabled: Boolean = true, change: (Boolean) -> Unit) {
    Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
        Switch(checked, change, Modifier.semantics { contentDescription = desc }, enabled = enabled)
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
    TextField(
        value = value,
        onValueChange = set,
        modifier = modifier.semantics { contentDescription = description }
            .background(Base, Soft),
        backgroundMode = TextFieldMode.None,
        insideMargin = DpSize(14.dp, 11.dp),
        minHeight = 48.dp,
        label = hint,
        singleLine = !multi,
        keyboardOptions = keyboardOptions,
        minLines = minRows,
        maxLines = if (multi) 12 else 1,
        cursorBrush = SolidColor(Accent),
        textStyle = TextStyle(
            color = Ink,
            fontSize = 15.sp,
            fontFamily = if (mono) Mono else FontFamily.SansSerif,
            lineHeight = 23.sp,
        ),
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
    val focus = LocalFocusManager.current
    TextField(
        value = value,
        onValueChange = onValue,
        modifier = modifier.semantics { contentDescription = description }.background(Paper, CircleShape),
        backgroundMode = TextFieldMode.None,
        insideMargin = DpSize(8.dp, 0.dp),
        minHeight = 44.dp,
        singleLine = true,
        label = hint,
        textStyle = TextStyle(color = Ink, fontSize = 15.sp, lineHeight = 21.sp),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { submit?.invoke() ?: focus.clearFocus() }),
        leadingIcon = {
            if (leadingAction == null) IconLine(Glyph.Search, Muted, 18)
            else TinyButton(Glyph.Search, uiText(R.string.full_text_search), Muted, 40, 18, onClick = leadingAction)
        },
        trailingIcon = if (value.isEmpty()) null else ({
            TinyButton(Glyph.X, uiText(R.string.clear_search), Muted, 40, 18) { onValue("") }
        }),
    )
}

@Composable
fun Tabs(
    options: List<String>,
    index: Int,
    action: @Composable () -> Unit = {},
    select: (Int) -> Unit,
) {
    HLine(Modifier.fillMaxWidth(), 0) {
        TabRow(
            tabs = options,
            selectedTabIndex = index,
            onTabSelected = select,
            modifier = Modifier.weight(1f),
            horizontalMargin = 12.dp,
            height = 48.dp,
        )
        action()
    }
}

@Composable
fun Segments(options: List<String>, index: Int, height: Int = 42, select: (Int) -> Unit) {
    SegmentButton(options, index, select, Modifier.fillMaxWidth(), responsiveWidthEnabled = false, height = height.dp)
}

@Composable
fun Section(title: String, sub: String = "", action: @Composable () -> Unit = {}) {
    HLine(Modifier.fillMaxWidth().gutter().heightIn(min = 46.dp)) {
        SmallTitle(title, Modifier.weight(1f), textColor = Muted, insideMargin = PaddingValues(vertical = 8.dp))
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
    BasicComponent(
        modifier = Modifier.fillMaxWidth().heightIn(min = 55.dp),
        startAction = icon?.let { { IconLine(it, Body, 19) } },
        endIcon = if (click != null) ({ IconLine(Glyph.ChevronRight, Faint, 17) }) else null,
        insideMargin = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
        onClick = click,
    ) {
        HLine(Modifier.fillMaxWidth()) {
            Label(title, Modifier.widthIn(max = 148.dp), size = 15, color = if (click != null) Body else Muted)
            Label(
                value, Modifier.weight(1f), size = if (mono) 14 else 15, color = color, mono = mono,
                weight = FontWeight.Medium, align = TextAlign.End,
            )
        }
    }
    if (!LocalGroupedRows.current) DividerLine()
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
        Modifier.fillMaxWidth().pageEntrance(distance = 0.035f).padding(vertical = 34.dp, horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        EmptyState(
            title = title,
            subtitle = hint,
            modifier = Modifier.fillMaxWidth(),
            illustrationWidth = 36.dp,
            illustrationHeight = 62.dp,
            illustration = { IconLine(icon, Muted, 36, 1.7f) },
        )
        Gap(20)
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
    WindowDialog(
        show = true,
        title = title,
        summary = detail,
        onDismissRequest = close,
        customContent = preview,
    ) {
        DialogButtonBar(
            negative = DialogButtonBarAction(uiText(R.string.cancel), onClick = close),
            positive = DialogButtonBarAction(yes, recommended = true) {
                close()
                accept()
            },
        )
    }
}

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
    val blur = android.os.Build.VERSION.SDK_INT >= 31 && LocalView.current.isHardwareAccelerated &&
        LocalView.current.context.getSystemService(android.view.WindowManager::class.java).isCrossWindowBlurEnabled
    WindowBottomSheet(
        show = true,
        onDismissRequest = close,
        showDragHandle = true,
        backgroundColor = COUITheme.colorScheme.surface.copy(alpha = if (blur) 0.86f else 1f),
        materialStroke = true,
        insideMargin = DpSize.Zero,
    ) {
        if (blur && android.os.Build.VERSION.SDK_INT >= 31) {
            val view = LocalView.current
            val window = remember(view) {
                generateSequence(view.parent) { it.parent }.filterIsInstance<DialogWindowProvider>().firstOrNull()?.window
            }
            val radius = with(LocalDensity.current) { 24.dp.roundToPx() }
            if (window != null) DisposableEffect(window, radius) {
                val flags = android.view.WindowManager.LayoutParams.FLAG_BLUR_BEHIND
                window.addFlags(flags)
                window.attributes = window.attributes.apply { blurBehindRadius = radius }
                onDispose { window.clearFlags(flags) }
            }
        }
        // Keep both anchors stable while an asynchronous file preview is loading.
        // On short displays the sheet still respects the available height and scrolls.
        val frame = if (previewHeight.isSpecified) modifier.height(previewHeight) else modifier
        // A landscape IME can leave less room than the fixed title and footer.
        val inputOnly = prioritizeInput && with(LocalDensity.current) {
            val ime = WindowInsets.ime.getBottom(this)
            ime > 0 && LocalWindowInfo.current.containerSize.height - ime < 240.dp.roundToPx()
        }
        // COUI consumes the IME lift. Apply only the remaining safe space inside the panel.
        Column(
            frame.fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                .padding(bottom = if (inputOnly) 0.dp else 8.dp),
        ) {
            if (!inputOnly) HLine(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 18.dp, end = 8.dp)) {
                Label(title, Modifier.weight(1f), 18, bold = true, lines = 2)
                headerAction()
                TinyButton(Glyph.X, uiText(R.string.close), Muted, onClick = close)
            }
            if (scrollable) {
                Column(
                    Modifier.fillMaxWidth()
                        .weight(1f, fill = previewHeight.isSpecified)
                        .verticalScroll(rememberScrollState())
                        .padding(top = 4.dp, bottom = 12.dp),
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
    if (back == null) {
        TopAppBar(
            title = title, actions = action, defaultWindowInsetsPadding = false,
            showDivider = false, expandedHeight = 92.dp,
        )
        return
    }
    SmallTopAppBar(
        title = title,
        navigationIcon = { TinyButton(Glyph.ArrowLeft, uiText(R.string.back), onClick = back) },
        actions = action,
        defaultWindowInsetsPadding = false,
        showDivider = false,
    )
}

@Composable
fun Page(
    title: String,
    back: () -> Unit,
    action: @Composable RowScope.() -> Unit = {},
    footer: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    BackHandler(enabled = LocalPageActive.current, onBack = back)
    val motion = if (LocalStackTransition.current) Modifier else Modifier.pageEntrance(distance = 0.42f)
    Column(motion.fillMaxSize().background(CanvasColor).padding(bottom = LocalWorkspaceBottom.current)) {
        AppBar(title, back, action)
        CompositionLocalProvider(LocalWorkspaceBottom provides 0.dp) {
            Column(Modifier.fillMaxWidth().weight(1f), content = content)
            footer()
        }
    }
}

@Composable
fun FooterRow(content: @Composable RowScope.() -> Unit) {
    HLine(Modifier.fillMaxWidth().gutter().padding(vertical = 10.dp), 12, content)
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
                Modifier.weight(1f),
                if (alt == uiText(R.string.cancel)) Style.Text else Style.Alt,
                click = back,
            )
        Act(main, Modifier.weight(1f), enabled = enabled, click = click)
    }
}

@Composable
fun Scroll(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = LocalWorkspaceBottom.current + 16.dp),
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
