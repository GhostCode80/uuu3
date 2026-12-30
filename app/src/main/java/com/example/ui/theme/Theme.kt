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
    surfaceAlpha = 0.62f,
    borderTop = GlassBorderTop,
    borderMid = Color(0x3338BDF8),
    borderBottom = GlassBorderBottom,
    sheenTop = GlassSheenTop,
    trackBg = Color(0x1F67E8F9),
    trackBorder = Color(0x3822D3EE),
    dockBackground = Color(0xE0051A2E),
    railBackground = Color(0xCE041729),
    orbPrimary = OrbIndigo,
    orbSecondary = OrbViolet,
    orbTertiary = OrbMagenta,
    textPrimary = GlassTextPrimary,
    textSecondary = GlassTextSecondary,
    accentCyan = GlassCyan,
    accentSky = GlassSky,
    accentViolet = GlassViolet,
    accentMagenta = GlassMagenta,
    accentEmerald = GlassEmerald,
    accentAmber = GlassAmber,
    accentRose = GlassRose,
    onAccent = Color(0xFF021626),
    subtleFill = Color(0x1767E8F9)
)

val LightLiquidGlassPalette = LiquidGlassPalette(
    isDark = false,
    baseBackground = LightGlassBase,
    baseGradientBottom = LightGlassBaseBottom,
    surfaceTint = LightGlassTint,
    surfaceElevated = LightGlassTintElevated,
    surfaceAlpha = 0.74f,
    borderTop = LightGlassBorderTop,
    borderMid = LightGlassBorderMid,
    borderBottom = LightGlassBorderBottom,
    sheenTop = LightGlassSheenTop,
    trackBg = Color(0x1C0284C7),
    trackBorder = Color(0x330284C7),
    dockBackground = Color(0xE8F1FAFE),
    railBackground = Color(0xDCF0F9FE),
    orbPrimary = LightOrbCyan,
    orbSecondary = LightOrbIndigo,
    orbTertiary = LightOrbAqua,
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
    subtleFill = Color(0x120284C7)
)

val LocalLiquidGlassPalette = staticCompositionLocalOf { DarkLiquidGlassPalette }

val glassPalette: LiquidGlassPalette
    @Composable get() = LocalLiquidGlassPalette.current

private val LightColorScheme = lightColorScheme(
    primary = LightGlassCyan,
    onPrimary = Color.White,
    primaryContainer = AirBlueContainerLight,
    onPrimaryContainer = Color(0xFF0C4A6E),
    secondary = LightGlassViolet,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFDBEAFE),
    onSecondaryContainer = Color(0xFF1E3A8A),
    tertiary = LightGlassEmerald,
    onTertiary = Color.White,
    tertiaryContainer = AirTealContainerLight,
    onTertiaryContainer = Color(0xFF115E59),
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
    onPrimary = Color(0xFF021A2B),
    primaryContainer = Color(0xFF0A3856),
    onPrimaryContainer = Color(0xFFBAE6FD),
    secondary = GlassSky,
    onSecondary = Color(0xFF031D35),
    secondaryContainer = Color(0xFF10365D),
    onSecondaryContainer = Color(0xFFCCE7FF),
    tertiary = GlassEmerald,
    onTertiary = Color(0xFF032322),
    tertiaryContainer = Color(0xFF0C4140),
    onTertiaryContainer = Color(0xFF99F6E4),
    error = GlassRose,
    onError = Color(0xFF3A0817),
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
    extraSmall = RoundedCornerShape(10.dp),
    small = RoundedCornerShape(14.dp),
    medium = RoundedCornerShape(20.dp),
    large = RoundedCornerShape(26.dp),
    extraLarge = RoundedCornerShape(32.dp)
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
