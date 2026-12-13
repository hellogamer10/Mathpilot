package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.example.data.ThemeMode

private val DarkColorScheme = darkColorScheme(
    primary = ElectricBlue,
    onPrimary = Color(0xFF061228),
    primaryContainer = Color(0xFF1A2D54),
    onPrimaryContainer = TextIce,
    secondary = SoftViolet,
    onSecondary = Color(0xFF120C2B),
    secondaryContainer = Color(0xFF28224A),
    onSecondaryContainer = TextIce,
    tertiary = AnswerEmerald,
    onTertiary = Color(0xFF032318),
    background = NavyBackground,
    onBackground = TextIce,
    surface = CharcoalSurface,
    onSurface = TextIce,
    surfaceVariant = ElevatedCardDark,
    onSurfaceVariant = TextSlateMuted,
    outline = HairlineDark,
    error = CoralError,
    onError = Color(0xFF2B0B0B)
)

private val LightColorScheme = lightColorScheme(
    primary = CobaltPrimary,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDBE7FF),
    onPrimaryContainer = Color(0xFF0C2352),
    secondary = IndigoSecondary,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFEDE7FE),
    onSecondaryContainer = Color(0xFF230F52),
    tertiary = EmeraldLight,
    onTertiary = Color.White,
    background = AlabasterBackground,
    onBackground = TextInk,
    surface = PureWhiteSurface,
    onSurface = TextInk,
    surfaceVariant = ElevatedCardLight,
    onSurfaceVariant = TextSlateDark,
    outline = HairlineLight,
    error = Color(0xFFDC2626),
    onError = Color.White
)

private val MathPilotShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp)
)

@Composable
fun MathPilotTheme(
    themeMode: ThemeMode = ThemeMode.DARK,
    content: @Composable () -> Unit
) {
    val isDark = when (themeMode) {
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    val colorScheme = if (isDark) DarkColorScheme else LightColorScheme

    MaterialTheme(
        colorScheme = colorScheme,
        typography = MathPilotTypography,
        shapes = MathPilotShapes,
        content = content
    )
}
