package dev.axiomcap

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color

internal enum class Appearance(private val labelRes: Int, val icon: Glyph) {
    SYSTEM(R.string.follow_system, Glyph.Smartphone),
    LIGHT(R.string.light, Glyph.Sun),
    DARK(R.string.dark, Glyph.Moon);

    val label get() = uiText(labelRes)
}

@Immutable
internal class WorkspaceColors(val dark: Boolean) {
    private fun tone(light: Long, night: Long) = Color(if (dark) night else light)

    val ink = tone(0xff191a1c, 0xfff5f6f8)
    val body = tone(0xff3f4145, 0xffdbdde2)
    val muted = tone(0xff666e78, 0xffaab1bc)
    val faint = tone(0xff676e78, 0xff9ca3ae)
    val dim = tone(0xffa2a4a8, 0xff686d75)
    val hair = tone(0xffe6e8eb, 0xff31343a)
    val line = tone(0xffd5d9de, 0xff43464d)
    val paper = tone(0xffffffff, 0xff151618)
    val base = tone(0xfff3f5f7, 0xff212327)
    val subtle = tone(0xfff8f9fb, 0xff1b1d20)
    val shade = tone(0xffeff1f4, 0xff272a30)
    val accent = tone(0xffff5523, 0xffff7649)
    val active = tone(0xffc33d10, 0xffff946b)
    val wash = tone(0xffffede5, 0xff462919)
    val colorMatch = tone(0xffffd1b8, 0xff754128)
    val danger = tone(0xffbf3431, 0xffff8d83)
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
    val veil = tone(0x62111821, 0x99000000)
    val scheme = (if (dark) darkColorScheme() else lightColorScheme()).copy(
        primary = ink,
        onPrimary = paper,
        surface = paper,
        background = paper,
        onBackground = ink,
        onSurface = ink,
        onSurfaceVariant = muted,
        surfaceContainer = paper,
        surfaceContainerHigh = paper,
        surfaceVariant = base,
        secondaryContainer = wash,
        onSecondaryContainer = active,
        outline = line,
        outlineVariant = hair,
        error = danger,
        onError = paper,
    )
}

private val lightPalette = WorkspaceColors(false)
private val darkPalette = WorkspaceColors(true)
internal val LocalPalette = staticCompositionLocalOf { lightPalette }

@Composable
internal fun WorkspaceTheme(appearance: Appearance, content: @Composable (Boolean) -> Unit) {
    val dark = when (appearance) {
        Appearance.SYSTEM -> isSystemInDarkTheme()
        Appearance.LIGHT -> false
        Appearance.DARK -> true
    }
    val colors = if (dark) darkPalette else lightPalette
    CompositionLocalProvider(LocalPalette provides colors) {
        MaterialTheme(colorScheme = colors.scheme) { content(dark) }
    }
}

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
