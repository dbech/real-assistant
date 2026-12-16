package dev.realassistant.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.realassistant.R
import dev.realassistant.runtime.ThemeMode

@OptIn(ExperimentalTextApi::class)
val FloatingInkSans: FontFamily = FontFamily(
    Font(R.font.bricolage_grotesque, FontWeight.Normal, variationSettings = FontVariation.Settings(FontVariation.weight(400))),
    Font(R.font.bricolage_grotesque, FontWeight.Medium, variationSettings = FontVariation.Settings(FontVariation.weight(500))),
    Font(R.font.bricolage_grotesque, FontWeight.SemiBold, variationSettings = FontVariation.Settings(FontVariation.weight(600))),
    Font(R.font.bricolage_grotesque, FontWeight.Bold, variationSettings = FontVariation.Settings(FontVariation.weight(700))),
)

@OptIn(ExperimentalTextApi::class)
val FloatingInkCode: FontFamily = FontFamily(
    Font(R.font.google_sans_code, FontWeight.Normal, variationSettings = FontVariation.Settings(FontVariation.weight(400))),
    Font(R.font.google_sans_code, FontWeight.Medium, variationSettings = FontVariation.Settings(FontVariation.weight(500))),
    Font(R.font.google_sans_code, FontWeight.SemiBold, variationSettings = FontVariation.Settings(FontVariation.weight(600))),
)

private val FloatingInkTypography = Typography(
    displayLarge = TextStyle(fontFamily = FloatingInkSans, fontWeight = FontWeight.Bold, fontSize = 40.sp, lineHeight = 46.sp, letterSpacing = (-1.1).sp),
    displayMedium = TextStyle(fontFamily = FloatingInkSans, fontWeight = FontWeight.Bold, fontSize = 34.sp, lineHeight = 38.sp, letterSpacing = (-1.0).sp),
    displaySmall = TextStyle(fontFamily = FloatingInkSans, fontWeight = FontWeight.Bold, fontSize = 27.sp, lineHeight = 32.sp, letterSpacing = (-0.6).sp),
    headlineLarge = TextStyle(fontFamily = FloatingInkSans, fontWeight = FontWeight.Bold, fontSize = 24.sp, lineHeight = 29.sp, letterSpacing = (-0.5).sp),
    headlineMedium = TextStyle(fontFamily = FloatingInkSans, fontWeight = FontWeight.Bold, fontSize = 21.sp, lineHeight = 26.sp, letterSpacing = (-0.42).sp),
    headlineSmall = TextStyle(fontFamily = FloatingInkSans, fontWeight = FontWeight.SemiBold, fontSize = 19.sp, lineHeight = 24.sp, letterSpacing = (-0.3).sp),
    titleLarge = TextStyle(fontFamily = FloatingInkSans, fontWeight = FontWeight.Bold, fontSize = 20.sp, lineHeight = 24.sp, letterSpacing = (-0.4).sp),
    titleMedium = TextStyle(fontFamily = FloatingInkSans, fontWeight = FontWeight.SemiBold, fontSize = 17.sp, lineHeight = 22.sp, letterSpacing = (-0.2).sp),
    titleSmall = TextStyle(fontFamily = FloatingInkSans, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, lineHeight = 20.sp, letterSpacing = (-0.12).sp),
    bodyLarge = TextStyle(fontFamily = FloatingInkSans, fontWeight = FontWeight.Normal, fontSize = 16.5.sp, lineHeight = 23.sp),
    bodyMedium = TextStyle(fontFamily = FloatingInkSans, fontWeight = FontWeight.Normal, fontSize = 14.5.sp, lineHeight = 20.5.sp),
    bodySmall = TextStyle(fontFamily = FloatingInkSans, fontWeight = FontWeight.Normal, fontSize = 13.5.sp, lineHeight = 19.sp),
    labelLarge = TextStyle(fontFamily = FloatingInkSans, fontWeight = FontWeight.SemiBold, fontSize = 15.5.sp, lineHeight = 20.sp),
    labelMedium = TextStyle(fontFamily = FloatingInkSans, fontWeight = FontWeight.Medium, fontSize = 13.sp, lineHeight = 17.sp),
    labelSmall = TextStyle(fontFamily = FloatingInkSans, fontWeight = FontWeight.Medium, fontSize = 11.5.sp, lineHeight = 15.sp),
)

@Immutable
data class FloatingInkPalette(
    val isDark: Boolean,
    val paper: Color,
    val wash: Color,
    val line: Color,
    val ink: Color,
    val onInk: Color,
    val soft: Color,
    val you: Color,
    val assistant: Color,
    val read: Color,
    val write: Color,
    val writeWash: Color,
    val writeBorder: Color,
    val writeSoft: Color,
    val fail: Color,
    val failSheet: Color,
    val failBorder: Color,
    val blotYou: Color,
    val blotAssistant: Color,
    val blotRead: Color,
    val blotWrite: Color,
    val blotFail: Color,
    val bath: Color,
    val labelBg: Color,
    val labelBorder: Color,
    val cutBg: Color,
    val inset: Color,
    val key: Color,
    val appAdded: Color,
    val lamp: Color,
)

private val FloatingInkLight = FloatingInkPalette(
    isDark = false,
    paper = Color(0xFFFFFFFF),
    wash = Color(0xFFF0F2F8),
    line = Color(0xFFE2E5EF),
    ink = Color(0xFF141B34),
    onInk = Color(0xFFFFFFFF),
    soft = Color(0xFF59617A),
    you = Color(0xFFA4174E),
    assistant = Color(0xFF153A83),
    read = Color(0xFF17695E),
    write = Color(0xFF7D4B00),
    writeWash = Color(0xFFFFEFC6),
    writeBorder = Color(0xFFE5C46D),
    writeSoft = Color(0xFF6B5320),
    fail = Color(0xFFB02A0C),
    failSheet = Color(0xFFFFFFFF),
    failBorder = Color(0xFFD9A79B),
    blotYou = Color(0xFFCC2966),
    blotAssistant = Color(0xFF1C4DA8),
    blotRead = Color(0xFF21907F),
    blotWrite = Color(0xFFEDA21C),
    blotFail = Color(0xFF141B34),
    bath = Color(0xFFF5F5F4),
    labelBg = Color(0xFFFFFFFF),
    labelBorder = Color(0xFF141B34),
    cutBg = Color(0xFFFDE3EC),
    inset = Color(0xFFFFFFFF),
    key = Color(0xFF1F4FB0),
    appAdded = Color(0x99141B34),
    lamp = Color(0xFF21907F),
)

private val FloatingInkDark = FloatingInkPalette(
    isDark = true,
    paper = Color(0xFF0A0C12),
    wash = Color(0xFF171B27),
    line = Color(0xFF232838),
    ink = Color(0xFFF3EFE6),
    onInk = Color(0xFF10131D),
    soft = Color(0xFF9FA7BB),
    you = Color(0xFFFF8DB0),
    assistant = Color(0xFF8DB9FF),
    read = Color(0xFF6FDCC0),
    write = Color(0xFFFFC65A),
    writeWash = Color(0xFF38270A),
    writeBorder = Color(0x59FFC65A),
    writeSoft = Color(0xFFD3B680),
    fail = Color(0xFFFF9277),
    failSheet = Color(0xFF1C1210),
    failBorder = Color(0xFF7D4033),
    blotYou = Color(0xFFF0417F),
    blotAssistant = Color(0xFF3F7DF2),
    blotRead = Color(0xFF35BFA0),
    blotWrite = Color(0xFFFFB52E),
    blotFail = Color(0xFFF3EFE6),
    bath = Color(0xFF0A0C14),
    labelBg = Color(0xFF0D1019),
    labelBorder = Color(0xFFF3EFE6),
    cutBg = Color(0xFF43142A),
    inset = Color(0xFF181206),
    key = Color(0xFF8DB9FF),
    appAdded = Color(0x99F3EFE6),
    lamp = Color(0xFF4AD0B0),
)

private val LightColors = lightColorScheme(
    background = FloatingInkLight.paper,
    onBackground = FloatingInkLight.ink,
    surface = FloatingInkLight.wash,
    onSurface = FloatingInkLight.ink,
    surfaceVariant = Color(0xFFE8ECF6),
    onSurfaceVariant = FloatingInkLight.soft,
    surfaceContainerHigh = FloatingInkLight.wash,
    primary = FloatingInkLight.ink,
    onPrimary = FloatingInkLight.onInk,
    primaryContainer = FloatingInkLight.cutBg,
    onPrimaryContainer = FloatingInkLight.you,
    secondary = FloatingInkLight.assistant,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE3ECFC),
    onSecondaryContainer = FloatingInkLight.assistant,
    tertiary = FloatingInkLight.read,
    outline = Color(0xFFB5BCD0),
    outlineVariant = FloatingInkLight.line,
    error = FloatingInkLight.fail,
)

private val DarkColors = darkColorScheme(
    background = FloatingInkDark.paper,
    onBackground = FloatingInkDark.ink,
    surface = FloatingInkDark.wash,
    onSurface = FloatingInkDark.ink,
    surfaceVariant = Color(0xFF1F2433),
    onSurfaceVariant = FloatingInkDark.soft,
    surfaceContainerHigh = Color(0xFF1E2333),
    primary = FloatingInkDark.ink,
    onPrimary = FloatingInkDark.onInk,
    primaryContainer = FloatingInkDark.cutBg,
    onPrimaryContainer = FloatingInkDark.you,
    secondary = FloatingInkDark.assistant,
    onSecondary = FloatingInkDark.onInk,
    secondaryContainer = Color(0xFF192846),
    onSecondaryContainer = FloatingInkDark.assistant,
    tertiary = FloatingInkDark.read,
    outline = Color(0xFF47506A),
    outlineVariant = FloatingInkDark.line,
    error = FloatingInkDark.fail,
)

val LocalFloatingInk = staticCompositionLocalOf { FloatingInkLight }

@Composable
fun resolveDarkTheme(themeMode: ThemeMode): Boolean = when (themeMode) {
    ThemeMode.SYSTEM -> isSystemInDarkTheme()
    ThemeMode.LIGHT -> false
    ThemeMode.DARK -> true
}

@Composable
fun AssistantTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    content: @Composable () -> Unit,
) {
    val dark = resolveDarkTheme(themeMode)
    val palette = if (dark) FloatingInkDark else FloatingInkLight
    val scheme = if (dark) DarkColors else LightColors
    CompositionLocalProvider(LocalFloatingInk provides palette) {
        MaterialTheme(colorScheme = scheme, typography = FloatingInkTypography, content = content)
    }
}

internal fun Modifier.assistantContent() =
    widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 16.dp)
