package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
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
import io.github.suqi8.coui.kmp.basic.BasicComponent
import io.github.suqi8.coui.kmp.basic.Button
import io.github.suqi8.coui.kmp.basic.ButtonDefaults
import io.github.suqi8.coui.kmp.basic.ButtonMaterial
import io.github.suqi8.coui.kmp.basic.Card
import io.github.suqi8.coui.kmp.basic.CardDefaults
import io.github.suqi8.coui.kmp.basic.CardListGroup
import io.github.suqi8.coui.kmp.basic.DropdownImpl
import io.github.suqi8.coui.kmp.basic.DropdownItem
import io.github.suqi8.coui.kmp.basic.FloatingNavigationBar
import io.github.suqi8.coui.kmp.basic.FloatingNavigationBarItem
import io.github.suqi8.coui.kmp.basic.FloatingToolbar
import io.github.suqi8.coui.kmp.basic.ListPopupColumn
import io.github.suqi8.coui.kmp.basic.TagView
import io.github.suqi8.coui.kmp.basic.TagViewColors
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.basic.TopTips
import io.github.suqi8.coui.kmp.basic.TopTipsColors
import io.github.suqi8.coui.kmp.icon.COUIIcons
import io.github.suqi8.coui.kmp.icon.extended.AppRecording
import io.github.suqi8.coui.kmp.icon.extended.GridView
import io.github.suqi8.coui.kmp.icon.extended.ListView
import io.github.suqi8.coui.kmp.icon.extended.Recent
import io.github.suqi8.coui.kmp.icon.extended.Replace
import io.github.suqi8.coui.kmp.icon.extended.Tune
import io.github.suqi8.coui.kmp.preference.ArrowPreference
import io.github.suqi8.coui.kmp.utils.CouiHapticEffect
import io.github.suqi8.coui.kmp.utils.rememberCouiHaptic
import io.github.suqi8.coui.kmp.window.WindowListPopup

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

internal val LocalGroupedRows = staticCompositionLocalOf { false }

@Composable
internal fun GroupCard(
    modifier: Modifier = Modifier,
    background: Color = Paper,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        modifier = modifier.fillMaxWidth().gutter(),
        cornerRadius = 22.dp,
        colors = CardDefaults.defaultColors(color = background),
    ) {
        CompositionLocalProvider(LocalGroupedRows provides true) { content() }
    }
}

@Composable
internal fun Symbol(glyph: Glyph, tone: Tone = Tone.NEUTRAL, size: Int = 35) {
    Box(
        Modifier.size(size.dp).background(tone.background, CircleShape),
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
    val row = Modifier.fillMaxWidth().heightIn(min = if (tall) 74.dp else 56.dp)
    val start: (@Composable () -> Unit)? = icon?.let { glyph -> { Symbol(glyph, tone) } }
    val end: @Composable RowScope.() -> Unit = {
        if (trailing != null) trailing()
        else if (value.isNotEmpty()) {
            Label(value, Modifier.widthIn(max = 122.dp), size = 14, color = valueColor, align = TextAlign.End)
        }
    }
    val summary = subtitle.ifEmpty { null }
    if (onClick != null && trailing == null) {
        ArrowPreference(
            title = title, modifier = row, summary = summary,
            startAction = start, endActions = end, onClick = onClick,
        )
        return
    }
    BasicComponent(
        modifier = row, title = title, summary = summary,
        startAction = start, endActions = end, onClick = onClick,
    )
}

@Composable
internal fun Notice(
    text: String, tone: Tone = Tone.NEUTRAL, icon: Glyph = Glyph.Info, click: (() -> Unit)? = null,
) {
    TopTips(
        text = text,
        modifier = Modifier.fillMaxWidth().gutter().tap(click),
        startIcon = { IconLine(icon, tone.ink, 16) },
        colors = TopTipsColors(
            containerColor = tone.background,
            titleColor = tone.ink,
            contentColor = tone.ink,
            actionColor = Color.Transparent,
            actionContentColor = tone.ink,
            closeButtonColor = Color.Transparent,
            closeIconColor = tone.ink,
        ),
    )
}

@Composable
internal fun Tag(text: String, tone: Tone = Tone.NEUTRAL, code: Boolean = false) {
    TagView(
        text = text,
        shape = CircleShape,
        colors = TagViewColors(tone.background, tone.ink, Color.Transparent),
        strokeWidth = 0.dp,
        textSize = if (code) 13.dp else 12.dp,
        insideMargin = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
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
    FloatingToolbar(
        modifier = Modifier.fillMaxWidth(),
        color = Paper,
        outSidePadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        shadowElevation = 0.dp,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            content = content,
        )
    }
}

@Composable
internal fun DockAction(
    title: String, icon: Glyph?, modifier: Modifier = Modifier, color: Color = Ink, enabled: Boolean = true,
    click: () -> Unit,
) {
    Button(
        modifier = modifier, onClick = click, enabled = enabled,
        minHeight = 44.dp, minWidth = 0.dp, insideMargin = PaddingValues(horizontal = 3.dp),
        colors = ButtonDefaults.buttonColors(color = Color.Transparent, contentColor = color),
        material = ButtonMaterial.None,
    ) {
        if (icon != null) {
            IconLine(icon, if (enabled) color else Dim, 17)
            Spacer(Modifier.width(5.dp))
        }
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
            WindowListPopup(show = expanded, onDismissRequest = { expanded = false }) {
                ListPopupColumn { this@OverflowMenu.items() }
            }
        }
    }

    @Composable
    fun Item(title: String, icon: Glyph, destructive: Boolean = false, onClick: () -> Unit) {
        DropdownImpl(
            item = DropdownItem(title, alert = destructive, leadingContent = {
                IconLine(icon, if (destructive) Danger else Body, 20)
            }),
            optionSize = 1, isSelected = false, index = 0,
        ) {
            expanded = false
            onClick()
        }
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
        GroupCard {
            CardListGroup {
                if (app.tab == WorkspaceTab.CAPTURE && app.book.viewingCapture && (app.debug || app.reviewing)) {
                    if (app.debug && setup.apps.mode == AppMode.INCLUDE) item {
                        Setting(uiText(R.string.open_target_app), Glyph.Smartphone, setup.displayName()) {
                            if (setup.apps.extended) showApps = true
                            else {
                                close()
                                app.launchTarget(setup.target)
                            }
                        }
                    }
                    item {
                        Setting(uiText(R.string.capture_method), Glyph.Network, app.methodSetup.backendLabel) { open(Feature.METHOD) }
                    }
                }
                if (app.tab != WorkspaceTab.HISTORY) item {
                    Setting(Feature.HISTORY.title, Feature.HISTORY.icon) { open(Feature.HISTORY) }
                }
                item { Setting(uiText(R.string.find_a_feature), Glyph.Search, onClick = find) }
                item { Setting(Feature.OPEN_SOURCE.title, Feature.OPEN_SOURCE.icon) { open(Feature.OPEN_SOURCE) } }
            }
        }
        Section(uiText(R.string.language))
        Box(Modifier.gutter().testTag("language")) {
            Segments(AppLanguage.entries.map { it.label }, activity.appLanguage.ordinal, height = 48) {
                activity.setAppLanguage(AppLanguage.entries[it])
            }
        }
        Section(uiText(R.string.theme))
        Box(Modifier.gutter().testTag("theme")) {
            Segments(Appearance.entries.map { it.label }, app.appearance.ordinal, height = 48) {
                app.setAppearance(Appearance.entries[it])
            }
        }
    }
}

@Composable
internal fun WorkspaceNavigation(app: CapApp, select: (WorkspaceTab) -> Unit) {
    val haptic = rememberCouiHaptic()
    FloatingNavigationBar(defaultWindowInsetsPadding = false, showDivider = false, color = Paper) {
        WorkspaceTab.entries.filterNot { it == WorkspaceTab.HISTORY }.forEach { page ->
            val selected = app.tab == page
            val pending = if (page == WorkspaceTab.RULES) app.pending.size else 0
            val running = !selected && when (page) {
                WorkspaceTab.CAPTURE -> app.debug
                WorkspaceTab.REPEATER -> app.repeater.tabs.any { it.sending }
                else -> false
            }
            FloatingNavigationBarItem(
                selected = selected,
                onClick = {
                    if (!selected) haptic(CouiHapticEffect.Switch)
                    select(page)
                },
                icon = when (page) {
                    WorkspaceTab.CAPTURE -> COUIIcons.AppRecording
                    WorkspaceTab.ANALYSIS -> COUIIcons.ListView
                    WorkspaceTab.REPEATER -> COUIIcons.Replace
                    WorkspaceTab.RULES -> COUIIcons.Tune
                    WorkspaceTab.TOOLS -> COUIIcons.GridView
                    WorkspaceTab.HISTORY -> COUIIcons.Recent
                },
                label = page.title,
                badge = when {
                    pending > 0 -> pending
                    running -> 0
                    else -> null
                },
                modifier = Modifier.semantics {
                    if (running) stateDescription = if (page == WorkspaceTab.REPEATER) uiText(R.string.sending_request) else uiText(R.string.capturing)
                    if (pending > 0) stateDescription = uiText(R.string.pending_breakpoints, pending)
                },
            )
        }
    }
}
