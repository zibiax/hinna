package se.martin.hinna.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import se.martin.hinna.R

/*
 * Hinna's look comes from Nordic platform departure boards: dark steel-blue sign panels,
 * amber LED numerals, square line badges, highway-sign lettering.
 *
 * One family: Overpass (derived from US highway signage lettering), bundled in res/font so no
 * Google font provider is involved. Tabular figures everywhere so countdowns never jitter.
 *
 * Amber is reserved for time-to-departure. Nothing else uses it.
 */

@OptIn(ExperimentalTextApi::class)
private fun overpass(weight: Int) = Font(
    R.font.overpass_variable, FontWeight(weight),
    variationSettings = FontVariation.Settings(FontVariation.weight(weight)),
)

@OptIn(ExperimentalTextApi::class)
val Overpass = FontFamily(overpass(400), overpass(500), overpass(600), overpass(700), overpass(800), overpass(900))

private const val TNUM = "tnum"

private fun style(size: Int, weight: Int, line: Double, tracking: Double = 0.0) = TextStyle(
    fontFamily = Overpass, fontWeight = FontWeight(weight), fontSize = size.sp,
    lineHeight = (size * line).sp, letterSpacing = tracking.em, fontFeatureSettings = TNUM,
)

// Scale: 12 · 14 · 16 · 20 · 24 · 32 (major-third-ish), body at 16 for outdoor reading
val HinnaType = Typography(
    displaySmall = style(32, 800, 1.1, -0.01),
    headlineSmall = style(24, 700, 1.2, -0.005),
    titleLarge = style(24, 700, 1.2, -0.005),
    titleMedium = style(20, 700, 1.25),
    titleSmall = style(16, 700, 1.3),
    bodyLarge = style(16, 400, 1.4),
    bodyMedium = style(16, 400, 1.4),
    bodySmall = style(14, 400, 1.35),
    labelLarge = style(16, 600, 1.2),
    labelMedium = style(14, 600, 1.2),
    labelSmall = style(12, 600, 1.2, 0.01),
)

/** Extra tokens Material doesn't have. */
@Immutable
data class Board(
    val minutes: Color,        // the countdown numerals
    val minutesNow: Color,     // "leaving now"
    val sign: Color,           // stop header band
    val onSign: Color,
    val quiet: Color,          // secondary text
    val rule: Color,           // the thin separators inside a sign
    val late: Color,
)

private val Night = Color(0xFF0F1C2B)
private val Panel = Color(0xFF172A3D)
private val PanelHigh = Color(0xFF1F3550)
private val Frost = Color(0xFFE6EDF3)
private val Slate = Color(0xFF8DA2B5)
private val Amber = Color(0xFFFFB61E)

private val Concrete = Color(0xFFE8ECEF)
private val Paper = Color(0xFFF7F9FA)
private val Ink = Color(0xFF12202E)
private val InkSoft = Color(0xFF52657A)
private val AmberDeep = Color(0xFF9C5A00)

val DarkBoard = Board(Amber, Color(0xFFFFD166), Panel, Frost, Slate, Color(0x1FE6EDF3), Color(0xFFFF8A65))
val LightBoard = Board(Ink, AmberDeep, Color(0xFFDDE3E8), Ink, InkSoft, Color(0x1F12202E), Color(0xFFC0392B))

// Interactive colour is a cool signal blue, so amber stays reserved for departure times
private val Signal = Color(0xFF8EC1F0)

private val DarkScheme = darkColorScheme(
    primary = Signal, onPrimary = Night,
    primaryContainer = PanelHigh, onPrimaryContainer = Frost,
    secondary = Slate, onSecondary = Night,
    secondaryContainer = PanelHigh, onSecondaryContainer = Frost,
    background = Night, onBackground = Frost,
    surface = Night, onSurface = Frost,
    surfaceVariant = Panel, onSurfaceVariant = Slate,
    surfaceContainer = Panel, surfaceContainerHigh = PanelHigh, surfaceContainerLow = Panel,
    surfaceContainerHighest = PanelHigh, surfaceContainerLowest = Night,
    outline = Color(0xFF3A536D), outlineVariant = Color(0xFF263D55),
    error = Color(0xFFFF8A65), onError = Night, errorContainer = Color(0xFF4A2218), onErrorContainer = Color(0xFFFFD3C4),
)

private val LightScheme = lightColorScheme(
    primary = Ink, onPrimary = Paper,
    primaryContainer = Color(0xFFD3DCE4), onPrimaryContainer = Ink,
    secondary = InkSoft, onSecondary = Paper,
    secondaryContainer = Color(0xFFDDE3E8), onSecondaryContainer = Ink,
    background = Concrete, onBackground = Ink,
    surface = Concrete, onSurface = Ink,
    surfaceVariant = Paper, onSurfaceVariant = InkSoft,
    surfaceContainer = Paper, surfaceContainerHigh = Color(0xFFDDE3E8), surfaceContainerLow = Paper,
    surfaceContainerHighest = Color(0xFFD3DCE4), surfaceContainerLowest = Paper,
    outline = Color(0xFF8C9BAA), outlineVariant = Color(0xFFC5CFD8),
    error = Color(0xFFC0392B), onError = Paper, errorContainer = Color(0xFFF6D5D0), onErrorContainer = Color(0xFF5C1A12),
)

val LocalBoard = staticCompositionLocalOf { DarkBoard }

object HinnaTheme {
    val board: Board @Composable get() = LocalBoard.current
}

@Composable
fun HinnaTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    CompositionLocalProvider(LocalBoard provides if (dark) DarkBoard else LightBoard) {
        MaterialTheme(colorScheme = if (dark) DarkScheme else LightScheme, typography = HinnaType, content = content)
    }
}
