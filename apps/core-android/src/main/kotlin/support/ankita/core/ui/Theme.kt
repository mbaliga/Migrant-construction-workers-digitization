package support.ankita.core.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import support.ankita.core.R

/** Ankita's look, as written in site/BRAND.md: the website, the web sign-in and both apps share it. */
object Tokens {
    /** The mark, buttons, links. */
    val Peacock = Color(0xFF0B5563)

    /** The ground: the strip at the top. */
    val Deep = Color(0xFF06343E)

    /** The first screen, money, the treads of steps, the beta notice. Always with ink on it. */
    val Marigold = Color(0xFFFFB71B)

    /** Accidents, warnings and the Listen button. Nothing else. */
    val Brick = Color(0xFFC4432A)
    val Mist = Color(0xFFE4F0EF)
    val Ink = Color(0xFF12272C)
    val Soft = Color(0xFF47626A)
    val Line = Color(0xFFC6DBD9)

    val Corner = RoundedCornerShape(6.dp)

    /** Minimum touch target: gloves and sunlight. */
    val Touch = 56.dp
    val BigTouch = 72.dp
}

/** One look for bright sun and cheap screens: there is no dark version, whatever the phone is set to. */
private val Colours = lightColorScheme(
    primary = Tokens.Peacock,
    onPrimary = Color.White,
    primaryContainer = Tokens.Mist,
    onPrimaryContainer = Tokens.Ink,
    secondary = Tokens.Peacock,
    onSecondary = Color.White,
    secondaryContainer = Tokens.Marigold,
    onSecondaryContainer = Tokens.Ink,
    tertiary = Tokens.Marigold,
    onTertiary = Tokens.Ink,
    background = Color.White,
    onBackground = Tokens.Ink,
    surface = Color.White,
    onSurface = Tokens.Ink,
    surfaceVariant = Tokens.Mist,
    onSurfaceVariant = Tokens.Soft,
    surfaceTint = Color.White,
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Tokens.Mist,
    surfaceContainer = Tokens.Mist,
    surfaceContainerHigh = Color.White,
    surfaceContainerHighest = Tokens.Mist,
    outline = Tokens.Peacock,
    outlineVariant = Tokens.Line,
    inverseSurface = Tokens.Deep,
    inverseOnSurface = Color.White,
    inversePrimary = Tokens.Marigold,
    error = Tokens.Brick,
    onError = Color.White,
)

// Anek holds its weights in one file per script (Android 8 and later read them); each file also has the Latin letters and digits.
@OptIn(ExperimentalTextApi::class)
private fun anek(file: Int) = FontFamily(
    listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold).map {
        Font(file, it, variationSettings = FontVariation.Settings(it, FontStyle.Normal))
    },
)

private val AnekTelugu = anek(R.font.anek_telugu)
private val AnekDevanagari = anek(R.font.anek_devanagari)

/** These come in two cuts, the same files as in the iPhone app. */
private fun twoCuts(medium: Int, bold: Int) = FontFamily(Font(medium, FontWeight.Normal), Font(medium, FontWeight.Medium), Font(bold, FontWeight.SemiBold), Font(bold, FontWeight.Bold))
private val AnekKannada = twoCuts(R.font.anek_kannada, R.font.anek_kannada_bold)
private val AnekTamil = twoCuts(R.font.anek_tamil, R.font.anek_tamil_bold)
private val AnekOdia = twoCuts(R.font.anek_odia, R.font.anek_odia_bold)

/** One cut: bold smears the joined Urdu letters. */
private val Nastaliq = FontFamily(listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold).map { Font(R.font.ankita_nastaliq, it) })

/** The type family for a language code. */
fun typeFor(language: String?): FontFamily = when (language) {
    "hi", "bho" -> AnekDevanagari
    "kn" -> AnekKannada
    "ta" -> AnekTamil
    "or" -> AnekOdia
    "ur" -> Nastaliq
    else -> AnekTelugu
}

/** Nothing under 15 sp. Lines are tall enough for the marks above and below the letters; Urdu runs downhill and needs [tall] ones. */
private fun typography(family: FontFamily, tall: Float = 1f): Typography {
    fun style(size: TextUnit, line: TextUnit, weight: FontWeight = FontWeight.Normal) = TextStyle(fontFamily = family, fontWeight = weight, fontSize = size, lineHeight = line * tall)
    return Typography(
        headlineMedium = style(28.sp, 36.sp, FontWeight.Bold),
        headlineSmall = style(24.sp, 32.sp, FontWeight.Bold),
        titleLarge = style(22.sp, 30.sp, FontWeight.Bold),
        titleMedium = style(20.sp, 27.sp, FontWeight.SemiBold),
        titleSmall = style(17.sp, 24.sp, FontWeight.SemiBold),
        bodyLarge = style(19.sp, 28.sp),
        bodyMedium = style(17.sp, 24.sp),
        bodySmall = style(15.sp, 21.sp),
        labelLarge = style(19.sp, 26.sp, FontWeight.Bold),
        labelMedium = style(15.sp, 20.sp, FontWeight.SemiBold),
        labelSmall = style(15.sp, 20.sp, FontWeight.Medium),
    )
}

private val Types = mutableMapOf<FontFamily, Typography>()
private fun typographyFor(language: String?): Typography = typeFor(language).let { f -> Types.getOrPut(f) { typography(f, if (f == Nastaliq) 1.55f else 1f) } }

private val Corners = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(6.dp),
    medium = RoundedCornerShape(10.dp),
    large = RoundedCornerShape(10.dp),
    extraLarge = RoundedCornerShape(10.dp),
)

@Composable
fun AnkitaTheme(content: @Composable () -> Unit) {
    val language = LocalConfiguration.current.locales[0].language
    MaterialTheme(colorScheme = Colours, typography = typographyFor(language), shapes = Corners, content = content)
}
