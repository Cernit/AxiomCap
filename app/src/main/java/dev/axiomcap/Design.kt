package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

val Base = Color(0xfff4f6f8)
val Ink = Color(0xff142c35)
val Muted = Color(0xff60747c)
val Line = Color(0xffe3e9eb)
val Pine = Color(0xff086952)
val Mist = Color(0xffddf4ea)
val Mint = Color(0xff78ebc1)
val Danger = Color(0xffb63c3b)
val Gold = Color(0xffa96207)
val Blue = Color(0xff285eb1)
val White = Color.White
val Round = RoundedCornerShape(18.dp)
val Soft = RoundedCornerShape(12.dp)
val Gap = Arrangement.spacedBy(12.dp)
val theme =
    lightColorScheme(
        primary = Pine,
        onPrimary = White,
        surface = White,
        background = Base,
        onBackground = Ink,
        onSurface = Ink,
        onSurfaceVariant = Muted,
        surfaceContainerHigh = White,
        secondaryContainer = Mist,
        onSecondaryContainer = Pine,
        outline = Line,
        error = Danger,
    )

enum class Glyph(val d: String) {
    Traffic("M3 13H7L10 4L14 20L17 10L19 13H22"),
    Break("M12 2L21.5 12L12 22L2.5 12Z M10 10V14 M14 10V14"),
    Guard("M12 2L21 6V11Q21 18 12 22Q3 18 3 11V6Z M8 12L11 15L16 9"),
    History("M4 7V2M4 7H9M4 7A9 9 0 1 1 3 15M12 7V12L15.5 14"),
    Tune(
        "M3 7H8 M12 7H21 M3 17H13 M17 17H21 M12 7A2 2 0 1 1 8 7A2 2 0 1 1 12 7 M17 17A2 2 0 1 1 13 17A2 2 0 1 1 17 17"
    ),
    Arrow("M9 6L15 12L9 18"),
    Back("M20 12H4M11 5L4 12L11 19"),
    Close("M6 6L18 18M6 18L18 6"),
    Search("M17 10.5A6.5 6.5 0 1 1 4 10.5A6.5 6.5 0 1 1 17 10.5 M15 15L21 21"),
    Plus("M4 12H20 M12 4V20"),
    Send("M3 4L22 12L3 20L6 12Z M6 12H14"),
    Box("M3 7L12 2L21 7V17L12 22L3 17Z M3 7L12 12L21 7 M12 12V22 M7.5 4.5L16.5 9.5"),
    Target(
        "M20 12A8 8 0 1 1 4 12A8 8 0 1 1 20 12 M15 12A3 3 0 1 1 9 12A3 3 0 1 1 15 12 M12 2V5 M12 19V22 M2 12H5 M19 12H22"
    ),
    Network(
        "M15 5A3 3 0 1 1 9 5A3 3 0 1 1 15 5 M8 18A3 3 0 1 1 2 18A3 3 0 1 1 8 18 M22 18A3 3 0 1 1 16 18A3 3 0 1 1 22 18 M12 8V11M5 15V11H19V15"
    ),
    Flask("M9 3H15 M10 3V9L4 19Q3 21 6 21H18Q21 21 20 19L14 9V3 M8 14H16"),
    Check("M4 12L10 18L20 6"),
    Play("M7 4L20 12L7 20Z"),
    Stop("M6 6H18V18H6Z"),
    Info("M21 12A9 9 0 1 1 3 12A9 9 0 1 1 21 12 M12 11V16M12 7.5V8"),
}

@Composable
fun IconLine(kind: Glyph, color: Color = Ink, dp: Int = 22) {
    val path = remember(kind) { PathParser().parsePathString(kind.d).toPath() }
    Canvas(Modifier.size(dp.dp)) {
        scale(size.width / 24f, pivot = Offset.Zero) {
            drawPath(
                path,
                color,
                style =
                    if (kind == Glyph.Play || kind == Glyph.Stop) Fill
                    else Stroke(1.9f, cap = StrokeCap.Round, join = StrokeJoin.Round),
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
) {
    Text(
        value,
        modifier,
        color,
        fontSize = size.sp,
        fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal,
        fontFamily = if (mono) FontFamily.Monospace else FontFamily.SansSerif,
        lineHeight = (size + 6).sp,
        maxLines = lines,
        overflow = TextOverflow.Ellipsis,
        letterSpacing = 0.sp,
    )
}

@Composable
fun Panel(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(Round)
            .background(White)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
        content = content,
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

@Composable
fun Badge(value: String, color: Color = Pine, bg: Color = color.copy(alpha = .09f)) {
    Label(
        value,
        size = 12,
        color = color,
        bold = true,
        modifier =
            Modifier.clip(RoundedCornerShape(7.dp))
                .background(bg)
                .padding(horizontal = 8.dp, vertical = 4.dp),
        lines = 1,
    )
}

@Composable
fun TinyButton(icon: Glyph, desc: String, color: Color = Ink, onClick: () -> Unit) {
    Box(
        Modifier.size(42.dp).clip(CircleShape).clickable(onClick = onClick).semantics {
            contentDescription = desc
        },
        contentAlignment = Alignment.Center,
    ) {
        IconLine(icon, color)
    }
}

@Composable
fun Act(
    text: String,
    modifier: Modifier = Modifier,
    icon: Glyph? = null,
    bg: Color = Pine,
    fg: Color = White,
    enabled: Boolean = true,
    click: () -> Unit,
) {
    Button(
        onClick = click,
        modifier = modifier.heightIn(min = 46.dp),
        enabled = enabled,
        shape = Soft,
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        colors = ButtonDefaults.buttonColors(containerColor = bg, contentColor = fg),
    ) {
        if (icon != null) {
            IconLine(icon, if (enabled) fg else Muted, 18)
            Spacer(Modifier.width(6.dp))
        }
        Label(text, size = 14, color = if (enabled) fg else Muted, bold = true)
    }
}

@Composable
fun Link(text: String, color: Color = Pine, click: () -> Unit) {
    TextButton(click, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 3.dp)) {
        Label(text, size = 14, color = color, bold = true)
    }
}

@Composable
fun Field(
    title: String,
    value: String,
    modifier: Modifier = Modifier,
    multi: Boolean = false,
    example: String = "",
    set: (String) -> Unit,
) {
    OutlinedTextField(
        value,
        set,
        modifier.fillMaxWidth(),
        label = { Text(title) },
        shape = Soft,
        placeholder =
            if (example.isEmpty()) null
            else {
                { Text(example, color = Muted) }
            },
        singleLine = !multi,
        minLines = if (multi) 3 else 1,
        maxLines = if (multi) 9 else 1,
        textStyle = TextStyle(color = Ink, fontSize = 15.sp, lineHeight = 21.sp),
    )
}

@Composable
fun Search(value: String, hint: String, onValue: (String) -> Unit) {
    HLine(
        Modifier.fillMaxWidth()
            .clip(Soft)
            .background(White)
            .height(48.dp)
            .padding(horizontal = 12.dp)
    ) {
        IconLine(Glyph.Search, Muted, 20)
        BasicTextField(
            value,
            onValue,
            Modifier.weight(1f),
            singleLine = true,
            textStyle = TextStyle(fontSize = 14.sp, color = Ink),
            decorationBox = { field ->
                if (value.isEmpty()) Label(hint, size = 14, color = Muted, lines = 1)
                field()
            },
        )
        if (value.isNotEmpty()) TinyButton(Glyph.Close, "清除搜索") { onValue("") }
    }
}

@Composable
fun Tabs(options: List<String>, index: Int, select: (Int) -> Unit) {
    HLine(Modifier.fillMaxWidth().clip(Soft).background(Line).padding(4.dp), 3) {
        options.forEachIndexed { i, name ->
            Box(
                Modifier.weight(1f)
                    .clip(RoundedCornerShape(9.dp))
                    .background(if (index == i) White else Color.Transparent)
                    .clickable { select(i) }
                    .padding(vertical = 9.dp),
                contentAlignment = Alignment.Center,
            ) {
                Label(name, size = 13, color = if (index == i) Pine else Muted, bold = index == i)
            }
        }
    }
}

@Composable
fun Section(title: String, sub: String = "", action: @Composable () -> Unit = {}) {
    HLine(Modifier.fillMaxWidth().heightIn(min = 38.dp)) {
        Label(title, size = 17, color = Ink, bold = true)
        if (sub.isNotEmpty()) Badge(sub, Muted)
        Spacer(Modifier.weight(1f))
        action()
    }
}

@Composable
fun Empty(icon: Glyph, title: String, hint: String, action: @Composable () -> Unit = {}) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 24.dp, horizontal = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier.size(56.dp).clip(CircleShape).background(Color(0xffe4eeed)),
            contentAlignment = Alignment.Center,
        ) {
            IconLine(icon, Pine, 27)
        }
        Label(title, size = 16, color = Ink, bold = true)
        Label(hint, size = 13, color = Muted)
        action()
    }
}

@Composable
fun Confirm(title: String, detail: String, yes: String, close: () -> Unit, accept: () -> Unit) {
    AlertDialog(
        onDismissRequest = close,
        title = { Label(title, size = 19, color = Ink, bold = true) },
        text = { Label(detail, size = 15, color = Muted) },
        confirmButton = {
            Link(yes) {
                close()
                accept()
            }
        },
        dismissButton = { Link("取消", Muted, close) },
    )
}

@Composable
fun Page(
    title: String,
    back: () -> Unit,
    action: @Composable () -> Unit = {},
    content: @Composable () -> Unit,
) {
    androidx.activity.compose.BackHandler(onBack = back)
    Column(Modifier.fillMaxSize().background(Base)) {
        HLine(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp)) {
            TinyButton(Glyph.Back, "返回", onClick = back)
            Label(title, size = 19, color = Ink, bold = true, modifier = Modifier.weight(1f))
            action()
        }
        content()
    }
}

@Composable
fun Scroll(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 32.dp),
        verticalArrangement = Gap,
        content = content,
    )
}

fun stamp(time: Long, pattern: String = "HH:mm:ss") =
    SimpleDateFormat(pattern, Locale.CHINA).format(Date(time))

fun bytes(n: Long) =
    when {
        n < 0 -> "未知"
        n < 1024 -> "$n B"
        n < 1048576 -> "%.1f KiB".format(n / 1024.0)
        else -> "%.1f MiB".format(n / 1048576.0)
    }
