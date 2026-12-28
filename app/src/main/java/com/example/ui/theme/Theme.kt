package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val LightColorScheme = lightColorScheme(
    primary = Color(0xFF0284C7),
    onPrimary = Color.White,
    primaryContainer = AirBlueContainerLight,
    onPrimaryContainer = Color(0xFF062E6F),
    secondary = Color(0xFF059669),
    onSecondary = Color.White,
    secondaryContainer = AirTealContainerLight,
    onSecondaryContainer = Color(0xFF003831),
    tertiary = AirAmber,
    onTertiary = Color.White,
    tertiaryContainer = AirAmberContainerLight,
    onTertiaryContainer = Color(0xFF6B3A00),
    error = AirRed,
    onError = Color.White,
    errorContainer = AirRedContainerLight,
    onErrorContainer = Color(0xFF7F1D1D),
    background = LightBackground,
    onBackground = LightOnSurface,
    surface = LightSurface,
    onSurface = LightOnSurface,
    surfaceVariant = LightSurfaceVariant,
    onSurfaceVariant = LightOnSurfaceVariant,
    outline = LightOutline,
    outlineVariant = LightOutlineVariant
)

private val DarkColorScheme = darkColorScheme(
    primary = GlassCyan,
    onPrimary = Color(0xFF041928),
    primaryContainer = Color(0xFF132D47),
    onPrimaryContainer = Color(0xFFBAE6FD),
    secondary = GlassViolet,
    onSecondary = Color(0xFF1F0936),
    secondaryContainer = Color(0xFF2D1947),
    onSecondaryContainer = Color(0xFFE9D5FF),
    tertiary = GlassEmerald,
    onTertiary = Color(0xFF03281D),
    tertiaryContainer = Color(0xFF0B3529),
    onTertiaryContainer = Color(0xFFA7F3D0),
    error = GlassRose,
    onError = Color(0xFF3A0716),
    errorContainer = AirRedContainerDark,
    onErrorContainer = Color(0xFFFECDD3),
    background = ObsidianBase,
    onBackground = GlassTextPrimary,
    surface = GlassTintElevated,
    onSurface = GlassTextPrimary,
    surfaceVariant = DarkSurfaceVariant,
    onSurfaceVariant = GlassTextSecondary,
    outline = DarkOutline,
    outlineVariant = DarkOutlineVariant
)

val AirMountShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun AirMountTheme(
    themeMode: String = "DARK",
    content: @Composable () -> Unit
) {
    val darkTheme = when (themeMode) {
        "LIGHT" -> false
        else -> true // Default Liquid Glass Dark Mode
    }
    val colors = if (darkTheme) DarkColorScheme else LightColorScheme

    MaterialTheme(
        colorScheme = colors,
        typography = AirMountTypography,
        shapes = AirMountShapes,
        content = content
    )
}
