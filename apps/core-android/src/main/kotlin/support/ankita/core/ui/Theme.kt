package support.ankita.core.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Hyle-style tokens, inline until the hyle-design-system submodule is added (see DECISIONS.md):
 * accent #7A6BFF, ink-filled primary, capsule shapes, light and dark; provenance colours always paired with a word
 * (radium = on this phone, cyan = cloud); state shown as glyph + word, never colour alone.
 * Font: Inter in Hyle; the system sans-serif stands in until the font files ship with the design system.
 */
object Tokens {
    val Accent = Color(0xFF7A6BFF)
    val AccentDark = Color(0xFF9C90FF)
    val Ink = Color(0xFF17161D)
    val Paper = Color(0xFFFAFAFC)
    val Night = Color(0xFF111118)
    val NightSurface = Color(0xFF1C1B24)
    val RadiumLight = Color(0xFF138A4B)
    val RadiumDark = Color(0xFF52F59A)
    val CyanLight = Color(0xFF007C99)
    val CyanDark = Color(0xFF5CE1FF)
    val AlertLight = Color(0xFFB3261E)
    val AlertDark = Color(0xFFFFB4AB)
    val WarnLight = Color(0xFF8A5A00)
    val WarnDark = Color(0xFFFFCF70)

    /** Minimum touch target: gloves and sunlight. */
    val Touch = 56.dp
    val BigTouch = 72.dp
}

@Immutable
data class ExtraColors(val radium: Color, val cyan: Color, val alert: Color, val warn: Color, val accent: Color)

val LocalExtraColors = staticCompositionLocalOf { ExtraColors(Tokens.RadiumLight, Tokens.CyanLight, Tokens.AlertLight, Tokens.WarnLight, Tokens.Accent) }

private val Light = lightColorScheme(
    primary = Tokens.Ink,
    onPrimary = Tokens.Paper,
    secondary = Tokens.Accent,
    onSecondary = Color.White,
    tertiary = Tokens.Accent,
    background = Tokens.Paper,
    onBackground = Tokens.Ink,
    surface = Color.White,
    onSurface = Tokens.Ink,
    surfaceVariant = Color(0xFFEDEBF7),
    onSurfaceVariant = Color(0xFF45434F),
    error = Tokens.AlertLight,
)

private val Dark = darkColorScheme(
    primary = Tokens.Paper,
    onPrimary = Tokens.Ink,
    secondary = Tokens.AccentDark,
    onSecondary = Tokens.Ink,
    tertiary = Tokens.AccentDark,
    background = Tokens.Night,
    onBackground = Tokens.Paper,
    surface = Tokens.NightSurface,
    onSurface = Tokens.Paper,
    surfaceVariant = Color(0xFF2A2934),
    onSurfaceVariant = Color(0xFFCAC7D6),
    error = Tokens.AlertDark,
)

private val Sans = FontFamily.SansSerif

private val Type = Typography(
    headlineMedium = TextStyle(fontFamily = Sans, fontWeight = FontWeight.SemiBold, fontSize = 28.sp, lineHeight = 34.sp),
    titleLarge = TextStyle(fontFamily = Sans, fontWeight = FontWeight.SemiBold, fontSize = 22.sp, lineHeight = 28.sp),
    titleMedium = TextStyle(fontFamily = Sans, fontWeight = FontWeight.Medium, fontSize = 18.sp, lineHeight = 24.sp),
    bodyLarge = TextStyle(fontFamily = Sans, fontSize = 18.sp, lineHeight = 26.sp),
    bodyMedium = TextStyle(fontFamily = Sans, fontSize = 16.sp, lineHeight = 22.sp),
    labelLarge = TextStyle(fontFamily = Sans, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, lineHeight = 22.sp),
)

private val CapsuleShapes = Shapes(
    small = RoundedCornerShape(50),
    medium = RoundedCornerShape(20.dp),
    large = RoundedCornerShape(28.dp),
)

@Composable
fun AnkitaTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val extra = if (dark) {
        ExtraColors(Tokens.RadiumDark, Tokens.CyanDark, Tokens.AlertDark, Tokens.WarnDark, Tokens.AccentDark)
    } else {
        ExtraColors(Tokens.RadiumLight, Tokens.CyanLight, Tokens.AlertLight, Tokens.WarnLight, Tokens.Accent)
    }
    CompositionLocalProvider(LocalExtraColors provides extra) {
        MaterialTheme(colorScheme = if (dark) Dark else Light, typography = Type, shapes = CapsuleShapes, content = content)
    }
}
