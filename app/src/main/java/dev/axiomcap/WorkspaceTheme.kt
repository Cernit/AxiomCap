package dev.axiomcap

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import io.github.suqi8.coui.kmp.effect.LocalCOUIMaterialEffectEnabled
import io.github.suqi8.coui.kmp.squircle.LocalSquircleEnabled
import io.github.suqi8.coui.kmp.theme.COUITheme
import io.github.suqi8.coui.kmp.theme.ColorSchemeMode
import io.github.suqi8.coui.kmp.theme.Colors
import io.github.suqi8.coui.kmp.theme.ThemeController
import io.github.suqi8.coui.kmp.theme.darkColorScheme
import io.github.suqi8.coui.kmp.theme.lightColorScheme

internal enum class Appearance(private val labelRes: Int) {
    SYSTEM(R.string.follow_system),
    LIGHT(R.string.light),
    DARK(R.string.dark);

    val label get() = uiText(labelRes)
}

@Immutable
internal class WorkspaceColors(
    val dark: Boolean,
    val scheme: Colors = if (dark) darkColorScheme() else lightColorScheme(),
) {
    private fun tone(light: Long, night: Long) = Color(if (dark) night else light)

    val canvas = scheme.backgroundWithCard
    val paper = scheme.cardBackground.compositeOver(canvas)
    val ink = scheme.labelPrimary.compositeOver(paper)
    val body = tone(0xff363639, 0xffdddddf)
    val muted = scheme.labelSecondary.compositeOver(paper)
    val faint = tone(0xff76767a, 0xff98989e)
    val dim = scheme.labelTertiary.compositeOver(paper)
    val hair = scheme.divider
    val line = scheme.outline.compositeOver(paper)
    val base = tone(0xffe9ebee, 0xff2c2c2e)
    val subtle = tone(0xfff5f6f7, 0xff252527)
    val shade = scheme.secondaryButton
    val accent = scheme.primary
    val active = scheme.primaryText
    val wash = accent.copy(alpha = 0.12f).compositeOver(paper)
    val colorMatch = accent.copy(alpha = 0.28f).compositeOver(paper)
    val danger = scheme.error
    val rose = tone(0xffffebe9, 0xff492628)
    val redLine = tone(0xffe5b4b0, 0xff814541)
    val green = tone(0xff087657, 0xff69ddbc)
    val pale = tone(0xffe4f5ee, 0xff163c33)
    val greenLine = tone(0xffb4dec8, 0xff2a6758)
    val blue = tone(0xff345fbd, 0xff93baff)
    val sky = tone(0xffeaf1ff, 0xff223557)
    val gold = tone(0xff905012, 0xffffc269)
    val amber = tone(0xfffff3de, 0xff402e18)
    val amberLine = tone(0xffead1a7, 0xff82582c)
    val violet = tone(0xff7852bc, 0xffc5a8fc)
    val lilac = tone(0xfff0ebfd, 0xff3d2c58)
}

private val lightPalette = WorkspaceColors(false)
internal val LocalPalette = staticCompositionLocalOf { lightPalette }

@Composable
internal fun WorkspaceTheme(appearance: Appearance, content: @Composable (Boolean) -> Unit) {
    val dark = when (appearance) {
        Appearance.SYSTEM -> isSystemInDarkTheme()
        Appearance.LIGHT -> false
        Appearance.DARK -> true
    }
    val controller = remember(dark) {
        val mode = when {
            Build.VERSION.SDK_INT < 31 -> ColorSchemeMode.System
            dark -> ColorSchemeMode.MonetDark
            else -> ColorSchemeMode.MonetLight
        }
        ThemeController(colorSchemeMode = mode, isDark = dark)
    }
    COUITheme(controller = controller) {
        val scheme = COUITheme.colorScheme
        val colors by remember(dark, scheme) { derivedStateOf { WorkspaceColors(dark, scheme) } }
        CompositionLocalProvider(
            LocalPalette provides colors,
            LocalSquircleEnabled provides true,
            LocalCOUIMaterialEffectEnabled provides true,
        ) { content(dark) }
    }
}

val CanvasColor @Composable @ReadOnlyComposable get() = LocalPalette.current.canvas
val Ink @Composable @ReadOnlyComposable get() = LocalPalette.current.ink
val Body @Composable @ReadOnlyComposable get() = LocalPalette.current.body
val Muted @Composable @ReadOnlyComposable get() = LocalPalette.current.muted
val Faint @Composable @ReadOnlyComposable get() = LocalPalette.current.faint
val Dim @Composable @ReadOnlyComposable get() = LocalPalette.current.dim
val Hair @Composable @ReadOnlyComposable get() = LocalPalette.current.hair
val Line @Composable @ReadOnlyComposable get() = LocalPalette.current.line
val Paper @Composable @ReadOnlyComposable get() = LocalPalette.current.paper
val Base @Composable @ReadOnlyComposable get() = LocalPalette.current.base
val Subtle @Composable @ReadOnlyComposable get() = LocalPalette.current.subtle
val Shade @Composable @ReadOnlyComposable get() = LocalPalette.current.shade
val Accent @Composable @ReadOnlyComposable get() = LocalPalette.current.accent
val Active @Composable @ReadOnlyComposable get() = LocalPalette.current.active
val Wash @Composable @ReadOnlyComposable get() = LocalPalette.current.wash
val ColorMatch @Composable @ReadOnlyComposable get() = LocalPalette.current.colorMatch
val Danger @Composable @ReadOnlyComposable get() = LocalPalette.current.danger
val Rose @Composable @ReadOnlyComposable get() = LocalPalette.current.rose
val RedLine @Composable @ReadOnlyComposable get() = LocalPalette.current.redLine
val Green @Composable @ReadOnlyComposable get() = LocalPalette.current.green
val Pale @Composable @ReadOnlyComposable get() = LocalPalette.current.pale
val GreenLine @Composable @ReadOnlyComposable get() = LocalPalette.current.greenLine
val Blue @Composable @ReadOnlyComposable get() = LocalPalette.current.blue
val Sky @Composable @ReadOnlyComposable get() = LocalPalette.current.sky
val Gold @Composable @ReadOnlyComposable get() = LocalPalette.current.gold
val Amber @Composable @ReadOnlyComposable get() = LocalPalette.current.amber
val AmberLine @Composable @ReadOnlyComposable get() = LocalPalette.current.amberLine
val Violet @Composable @ReadOnlyComposable get() = LocalPalette.current.violet
val Lilac @Composable @ReadOnlyComposable get() = LocalPalette.current.lilac
