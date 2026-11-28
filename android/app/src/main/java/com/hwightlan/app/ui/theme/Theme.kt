package com.hwightlan.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object HwightColors {
    val BgCanvas = Color(0xFF0B0F17)
    val SurfaceCard = Color(0xFF131B2B)
    val SurfaceElevated = Color(0xFF1B263B)
    val BorderSubtle = Color(0xFF263550)

    val AccentEmerald = Color(0xFF00E5A3)
    val AccentCyan = Color(0xFF38BDF8)
    val AccentAmber = Color(0xFFFFB020)
    val AccentRose = Color(0xFFFF4D6A)

    val TextPrimary = Color(0xFFF1F5F9)
    val TextSecondary = Color(0xFF94A3B8)
}

private val HwightDarkScheme = darkColorScheme(
    primary = HwightColors.AccentEmerald,
    onPrimary = Color(0xFF041C14),
    secondary = HwightColors.AccentCyan,
    onSecondary = Color(0xFF041724),
    tertiary = HwightColors.AccentAmber,
    background = HwightColors.BgCanvas,
    onBackground = HwightColors.TextPrimary,
    surface = HwightColors.SurfaceCard,
    onSurface = HwightColors.TextPrimary,
    surfaceVariant = HwightColors.SurfaceElevated,
    onSurfaceVariant = HwightColors.TextSecondary,
    error = HwightColors.AccentRose,
    outline = HwightColors.BorderSubtle
)

private val HwightTypography = Typography(
    headlineSmall = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 22.sp,
        letterSpacing = (-0.3).sp
    ),
    titleMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp
    ),
    bodyMedium = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp
    )
)

@Composable
fun HwightLanTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = HwightDarkScheme,
        typography = HwightTypography,
        content = content
    )
}
