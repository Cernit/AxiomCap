package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.*

internal enum class Tone {
    NEUTRAL, ORANGE, BLUE, GREEN, VIOLET, RED, GOLD;

    val ink @Composable get() = when (this) {
        NEUTRAL -> Body
        ORANGE -> Active
        BLUE -> Blue
        GREEN -> Green
        VIOLET -> Violet
        RED -> Danger
        GOLD -> Gold
    }

    val background @Composable get() = when (this) {
        NEUTRAL -> Base
        ORANGE -> Wash
        BLUE -> Sky
        GREEN -> Pale
        VIOLET -> Lilac
        RED -> Rose
        GOLD -> Amber
    }
}

@Composable
internal fun GroupCard(
    modifier: Modifier = Modifier,
    background: Color = Paper,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier.fillMaxWidth().gutter().clip(shape).background(background).border(1.dp, Hair, shape),
        content = content,
    )
}

@Composable
internal fun Symbol(glyph: Glyph, tone: Tone = Tone.NEUTRAL, size: Int = 35) {
    Box(
        Modifier.size(size.dp).background(tone.background, RoundedCornerShape(31)),
        contentAlignment = Alignment.Center,
    ) {
        IconLine(glyph, tone.ink, if (size >= 44) 23 else 18)
    }
}

@Composable
internal fun Setting(
    title: String,
    icon: Glyph? = null,
    value: String = "",
    subtitle: String = "",
    tone: Tone = Tone.NEUTRAL,
    valueColor: Color = Muted,
    tall: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    HLine(
        Modifier.fillMaxWidth().tap(onClick)
            .heightIn(min = if (tall) 74.dp else 57.dp)
            .padding(horizontal = 14.dp, vertical = if (trailing == null) 11.dp else 5.dp),
        11,
    ) {
        if (icon != null) Symbol(icon, tone)
        Column(Modifier.weight(1f)) {
            Label(title, size = 15, weight = FontWeight.Medium)
            if (subtitle.isNotEmpty()) {
                Gap(2)
                Label(subtitle, size = 13, color = Muted)
            }
        }
        if (trailing != null) trailing()
        else HLine(space = 4) {
            if (value.isNotEmpty())
                Label(value, Modifier.widthIn(max = 122.dp), size = 13, color = valueColor, align = TextAlign.End)
            if (onClick != null) IconLine(Glyph.ChevronRight, Faint, 16)
        }
    }
}

@Composable
internal fun Notice(
    text: String, tone: Tone = Tone.NEUTRAL, icon: Glyph = Glyph.Info, click: (() -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().gutter().padding(vertical = 9.dp)
            .clip(Soft).background(tone.background).tap(click).padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.padding(top = 2.dp)) { IconLine(icon, tone.ink, 16) }
        Label(text, Modifier.weight(1f), 13, tone.ink)
        if (click != null) IconLine(Glyph.ChevronRight, tone.ink, 16)
    }
}

@Composable
internal fun Tag(text: String, tone: Tone = Tone.NEUTRAL, code: Boolean = false) {
    Label(
        text,
        Modifier.background(tone.background, RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 1.dp),
        if (code) 13 else 12,
        tone.ink,
        bold = code,
        mono = code,
        weight = if (code) FontWeight.SemiBold else FontWeight.Medium,
    )
}

@Composable
internal fun StatusCode(code: Int) {
    Tag(code.toString(), when (code) {
        in 200..299 -> Tone.GREEN
        in 400..599 -> Tone.RED
        else -> Tone.NEUTRAL
    }, code = true)
}

@Composable
internal fun Endpoint(path: String, modifier: Modifier = Modifier, size: Int = 14, lines: Int = 1) {
    Text(
        buildAnnotatedString {
            val split = path.indexOf('?')
            if (split < 0) append(path)
            else {
                append(path.substring(0, split))
                withStyle(SpanStyle(color = Muted, fontWeight = FontWeight.Normal)) { append(path.substring(split)) }
            }
        },
        modifier,
        color = Ink,
        fontWeight = FontWeight.SemiBold,
        fontFamily = Mono,
        letterSpacing = (-0.035).em,
        fontSize = size.sp,
        lineHeight = (size + 6).sp,
        maxLines = lines,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
internal fun Dock(content: @Composable RowScope.() -> Unit) {
    androidx.compose.material3.HorizontalDivider(color = Hair)
    HLine(Modifier.fillMaxWidth().padding(horizontal = 11.dp, vertical = 6.dp), 3, content)
}

@Composable
internal fun DockAction(
    title: String, icon: Glyph?, modifier: Modifier = Modifier, color: Color = Ink, enabled: Boolean = true,
    click: () -> Unit,
) {
    Row(
        modifier.clip(Soft).clickable(enabled = enabled, role = Role.Button, onClick = click)
            .heightIn(min = 44.dp).padding(horizontal = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
    ) {
        if (icon != null) IconLine(icon, if (enabled) color else Dim, 17)
        Label(title, size = 13, color = if (enabled) color else Dim, weight = FontWeight.Medium, align = TextAlign.Center)
    }
}

@Composable
internal fun BrandIcon() {
    val logo = remember {
        PathParser().parsePathString("M4 32 16.9 8h6.2L36 32h-7.4L20 15.3 11.4 32Z").toPath()
    }
    val colors = LocalPalette.current
    Canvas(Modifier.size(29.dp)) {
        scale(size.width / 40f, pivot = Offset.Zero) {
            drawPath(logo, colors.ink)
            drawCircle(colors.accent, 3.6f, Offset(20f, 28.6f))
        }
    }
}

@Composable
internal fun MoreButton(open: () -> Unit) = TinyButton(Glyph.EllipsisVertical, uiText(R.string.more_options), onClick = open)

// Long presses and the icon open the same menu. Dismiss it before any
// action navigates away or presents another sheet.
internal class OverflowMenu {
    private var expanded by mutableStateOf(false)

    fun open() { expanded = true }

    @Composable
    fun Button(
        title: String = uiText(R.string.more_options), color: Color = Ink, size: Int = 20,
        items: @Composable OverflowMenu.() -> Unit,
    ) {
        Box {
            TinyButton(Glyph.EllipsisVertical, title, color, 40, size, onClick = ::open)
            DropdownMenu(expanded, { expanded = false }) { this@OverflowMenu.items() }
        }
    }

    @Composable
    fun Item(title: String, icon: Glyph, destructive: Boolean = false, onClick: () -> Unit) {
        DropdownMenuItem(
            text = { Label(title, color = if (destructive) Danger else Ink) },
            leadingIcon = { IconLine(icon, if (destructive) Danger else Body, 20) },
            onClick = {
                expanded = false
                onClick()
            },
        )
    }
}

@Composable
internal fun MoreSheet(
    app: CapApp, close: () -> Unit, open: (Feature) -> Unit, find: () -> Unit,
) {
    val setup = app.captureSetup
    var showApps by remember { mutableStateOf(false) }
    if (showApps && app.debug) {
        SessionAppsSheet(app, setup.apps, live = true, close = close)
        return
    }
    val activity = LocalContext.current.requireActivity()
    Sheet(uiText(R.string.more), close) {
        Column(Modifier.padding(horizontal = 4.dp)) {
            if (app.tab == WorkspaceTab.CAPTURE && app.book.viewingCapture && (app.debug || app.reviewing)) {
                if (app.debug && setup.apps.mode == AppMode.INCLUDE) {
                    Setting(uiText(R.string.open_target_app), Glyph.Smartphone, setup.displayName()) {
                        if (setup.apps.extended) showApps = true
                        else {
                            close()
                            app.launchTarget(setup.target)
                        }
                    }
                    DividerLine()
                }
                Setting(uiText(R.string.capture_method), Glyph.Network, app.methodSetup.backendLabel) { open(Feature.METHOD) }
                DividerLine()
            }
            if (app.tab != WorkspaceTab.HISTORY) {
                Setting(Feature.HISTORY.title, Feature.HISTORY.icon) { open(Feature.HISTORY) }
                DividerLine()
            }
            Setting(uiText(R.string.find_a_feature), Glyph.Search, onClick = find)
            DividerLine()
            Setting(Feature.OPEN_SOURCE.title, Feature.OPEN_SOURCE.icon) { open(Feature.OPEN_SOURCE) }
        }
        Gap(6)
        DividerLine()
        Column(Modifier.gutter().padding(vertical = 14.dp)) {
            Label(uiText(R.string.language), bold = true)
            Gap(10)
            Box(Modifier.testTag("language")) {
                Segments(AppLanguage.entries.map { it.label }, activity.appLanguage.ordinal, height = 48) {
                    activity.setAppLanguage(AppLanguage.entries[it])
                }
            }
            Gap(18)
            Label(uiText(R.string.theme), bold = true)
            Gap(10)
            Box(Modifier.testTag("theme")) {
                Segments(
                    Appearance.entries.map { it.label }, app.appearance.ordinal,
                    height = 52, icons = Appearance.entries.map { it.icon },
                ) { app.setAppearance(Appearance.entries[it]) }
            }
        }
    }
}

@Composable
internal fun WorkspaceNavigation(app: CapApp, select: (WorkspaceTab) -> Unit) {
    DividerLine(false)
    HLine(Modifier.fillMaxWidth().padding(horizontal = 5.dp, vertical = 3.dp), 0) {
        WorkspaceTab.entries.filterNot { it == WorkspaceTab.HISTORY }.forEach { page ->
            if (page == WorkspaceTab.RULES) Box(Modifier.width(1.dp).height(25.dp).background(Hair))
            val selected = app.tab == page
            val color = if (selected) Active else Muted
            val pending = if (page == WorkspaceTab.RULES) app.pending.size else 0
            val running = !selected && when (page) {
                WorkspaceTab.CAPTURE -> app.debug
                WorkspaceTab.REPEATER -> app.repeater.tabs.any { it.sending }
                else -> false
            }
            Column(
                Modifier.weight(1f).selectable(selected, role = Role.Tab) { select(page) }
                    .semantics {
                        if (running) stateDescription = if (page == WorkspaceTab.REPEATER) uiText(R.string.sending_request) else uiText(R.string.capturing)
                        if (pending > 0) stateDescription = uiText(R.string.pending_breakpoints, pending)
                    }
                    .heightIn(min = 57.dp).padding(top = 4.dp, bottom = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    Modifier.size(49.dp, 28.dp).background(if (selected) Wash else Paper, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    IconLine(page.icon, color, 22, if (selected) 2.2f else 1.85f)
                    if (pending > 0) Label(
                        pending.toString(),
                        Modifier.align(Alignment.TopEnd).offset(1.dp, (-3).dp).background(Danger, CircleShape)
                            .widthIn(min = 16.dp).padding(horizontal = 3.dp),
                        11, Paper, bold = true, align = TextAlign.Center,
                    )
                    if (running) Box(
                        Modifier.align(Alignment.TopEnd).offset((-4).dp, 2.dp).size(7.dp).background(Accent, CircleShape)
                    )
                }
                Gap(2)
                Label(page.title, size = 12, color = color, bold = selected)
            }
        }
    }
}
