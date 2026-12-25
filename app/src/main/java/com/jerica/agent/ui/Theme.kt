package com.jerica.agent.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** Brand palette shared by Compose screens and documentation. */
object JericaColors {
    val Bg = Color(0xFF0B0F14)
    val Surface = Color(0xFF121820)
    val SurfaceVariant = Color(0xFF1A222D)
    val SurfaceHigh = Color(0xFF212C39)
    val Primary = Color(0xFF7CE3C4)
    val OnPrimary = Color(0xFF052B22)
    val Accent = Color(0xFFFFD166)
    val Danger = Color(0xFFFF6B6B)
    val Text = Color(0xFFE8EEF5)
    val TextSoft = Color(0xFFC9D5E2)
    val Muted = Color(0xFF8FA1B3)
    val Outline = Color(0xFF263241)
    val OutlineSoft = Color(0xFF1B2532)
}

private val JericaScheme = darkColorScheme(
    primary = JericaColors.Primary,
    onPrimary = JericaColors.OnPrimary,
    primaryContainer = Color(0xFF1B3A35),
    onPrimaryContainer = Color(0xFFC8F7E8),
    secondary = JericaColors.Accent,
    onSecondary = Color(0xFF2A1F00),
    secondaryContainer = Color(0xFF3A3016),
    onSecondaryContainer = Color(0xFFFFE8B0),
    tertiary = Color(0xFF8FB8FF),
    background = JericaColors.Bg,
    onBackground = JericaColors.Text,
    surface = JericaColors.Surface,
    onSurface = JericaColors.Text,
    surfaceVariant = JericaColors.SurfaceVariant,
    onSurfaceVariant = Color(0xFFB8C6D6),
    outline = JericaColors.Outline,
    outlineVariant = JericaColors.OutlineSoft,
    error = JericaColors.Danger,
    onError = Color(0xFF2A0707),
    surfaceContainer = JericaColors.Surface,
    surfaceContainerLow = JericaColors.Surface,
    surfaceContainerHigh = JericaColors.SurfaceVariant,
    surfaceContainerHighest = JericaColors.SurfaceHigh,
)

private val JericaTypography = Typography(
    headlineSmall = TextStyle(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold),
    titleLarge = TextStyle(fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.Bold),
    titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
    titleSmall = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 22.sp),
    bodyMedium = TextStyle(fontSize = 13.5.sp, lineHeight = 19.sp),
    bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 17.sp),
    labelLarge = TextStyle(fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold),
    labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium),
    labelSmall = TextStyle(fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.Medium),
)

@Composable
fun JericaTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = JericaScheme,
        typography = JericaTypography,
        content = content,
    )
}
