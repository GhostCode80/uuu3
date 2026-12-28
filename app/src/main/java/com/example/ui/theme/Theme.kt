package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * Dual-theme Liquid Glass token palette consumed by GlassCard, GlassButton,
 * GlassSegmentedControl, GlassScaffold, LiquidGlassCapsuleDock, and all screens.
 */
@Immutable
data class LiquidGlassPalette(
    val isDark: Boolean,
    val baseBackground: Color,
    val baseGradientBottom: Color,
    val surfaceTint: Color,
    val surfaceElevated: Color,
    val surfaceAlpha: Float,
    val borderTop: Color,
    val borderMid: Color,
    val borderBottom: Color,
    val sheenTop: Color,
    val trackBg: Color,
    val trackBorder: Color,
    val dockBackground: Color,
    val railBackground: Color,
    val orbPrimary: Color,
    val orbSecondary: Color,
    val orbTertiary: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val accentCyan: Color,
    val accentSky: Color,
    val accentViolet: Color,
    val accentMagenta: Color,
    val accentEmerald: Color,
    val accentAmber: Color,
    val accentRose: Color,
    val onAccent: Color,
    val subtleFill: Color
)

val DarkLiquidGlassPalette = LiquidGlassPalette(
    isDark = true,
    baseBackground = ObsidianBase,
    baseGradientBottom = NavyDepthMid,
    surfaceTint = GlassTint,
    surfaceElevated = GlassTintElevated,
    surfaceAlpha = 0.64f,
    borderTop = GlassBorderTop,
    borderMid = Color(0x2638BDF8),
    borderBottom = GlassBorderBottom,
    sheenTop = GlassSheenTop,
    trackBg = Color(0x18FFFFFF),
    trackBorder = Color(0x267DD3FC),
    dockBackground = Color(0xD60A162B),
    railBackground = Color(0xBA091428),
    orbPrimary = OrbIndigo,
    orbSecondary = OrbMagenta,
    orbTertiary = OrbViolet,
    textPrimary = GlassTextPrimary,
    textSecondary = GlassTextSecondary,
    accentCyan = GlassCyan,
    accentSky = GlassSky,
    accentViolet = GlassViolet,
    accentMagenta = GlassMagenta,
    accentEmerald = GlassEmerald,
    accentAmber = GlassAmber,
    accentRose = GlassRose,
    onAccent = Color(0xFF031424),
    subtleFill = Color(0x14FFFFFF)
)

val LightLiquidGlassPalette = LiquidGlassPalette(
    isDark = false,
    baseBackground = LightGlassBase,
    baseGradientBottom = LightGlassBaseBottom,
    surfaceTint = LightGlassTint,
    surfaceElevated = LightGlassTintElevated,
    surfaceAlpha = 0.72f,
    borderTop = LightGlassBorderTop,
    borderMid = LightGlassBorderMid,
    borderBottom = LightGlassBorderBottom,
    sheenTop = LightGlassSheenTop,
    trackBg = Color(0x1A0284C7),
    trackBorder = Color(0x2E0284C7),
    dockBackground = Color(0xD9F4F9FF),
    railBackground = Color(0xCCF1F7FF),
    orbPrimary = LightOrbCyan,
    orbSecondary = LightOrbAqua,
    orbTertiary = LightOrbIndigo,
    textPrimary = LightGlassTextPrimary,
    textSecondary = LightGlassTextSecondary,
    accentCyan = LightGlassCyan,
    accentSky = LightGlassSky,
    accentViolet = LightGlassViolet,
    accentMagenta = LightGlassMagenta,
    accentEmerald = LightGlassEmerald,
    accentAmber = LightGlassAmber,
    accentRose = LightGlassRose,
    onAccent = Color.White,
    subtleFill = Color(0x1208142B)
)

val LocalLiquidGlassPalette = staticCompositionLocalOf { DarkLiquidGlassPalette }

val glassPalette: LiquidGlassPalette
    @Composable get() = LocalLiquidGlassPalette.current

private val LightColorScheme = lightColorScheme(
    primary = LightGlassCyan,
    onPrimary = Color.White,
    primaryContainer = AirBlueContainerLight,
    onPrimaryContainer = Color(0xFF082F49),
    secondary = LightGlassViolet,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE0E7FF),
    onSecondaryContainer = Color(0xFF1E1B4B),
    tertiary = LightGlassEmerald,
    onTertiary = Color.White,
    tertiaryContainer = AirTealContainerLight,
    onTertiaryContainer = Color(0xFF064E3B),
    error = LightGlassRose,
    onError = Color.White,
    errorContainer = AirRedContainerLight,
    onErrorContainer = Color(0xFF881337),
    background = LightGlassBase,
    onBackground = LightGlassTextPrimary,
    surface = LightGlassTintElevated,
    onSurface = LightGlassTextPrimary,
    surfaceVariant = LightSurfaceVariant,
    onSurfaceVariant = LightGlassTextSecondary,
    outline = LightOutline,
    outlineVariant = LightOutlineVariant
)

private val DarkColorScheme = darkColorScheme(
    primary = GlassCyan,
    onPrimary = Color(0xFF031424),
    primaryContainer = Color(0xFF0E2F4F),
    onPrimaryContainer = Color(0xFFBAE6FD),
    secondary = GlassViolet,
    onSecondary = Color(0xFF11123B),
    secondaryContainer = Color(0xFF1E2457),
    onSecondaryContainer = Color(0xFFE0E7FF),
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
    val systemDark = isSystemInDarkTheme()
    val darkTheme = when (themeMode.uppercase()) {
        "LIGHT" -> false
        "SYSTEM" -> systemDark
        else -> true
    }
    val colors = if (darkTheme) DarkColorScheme else LightColorScheme
    val palette = if (darkTheme) DarkLiquidGlassPalette else LightLiquidGlassPalette

    CompositionLocalProvider(LocalLiquidGlassPalette provides palette) {
        MaterialTheme(
            colorScheme = colors,
            typography = AirMountTypography,
            shapes = AirMountShapes,
            content = content
        )
    }
}
