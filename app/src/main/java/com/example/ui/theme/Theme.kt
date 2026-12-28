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
    borderMid = Color(0x2919E3B1),
    borderBottom = GlassBorderBottom,
    sheenTop = GlassSheenTop,
    trackBg = Color(0x1AFFFFFF),
    trackBorder = Color(0x2B19E3B1),
    dockBackground = Color(0xDE10131B),
    railBackground = Color(0xC70E1118),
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
    onAccent = Color(0xFF061612),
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
    trackBg = Color(0x18047857),
    trackBorder = Color(0x2B047857),
    dockBackground = Color(0xE0FBF9F4),
    railBackground = Color(0xD6F8F6F0),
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
    subtleFill = Color(0x10111318)
)

val LocalLiquidGlassPalette = staticCompositionLocalOf { DarkLiquidGlassPalette }

val glassPalette: LiquidGlassPalette
    @Composable get() = LocalLiquidGlassPalette.current

private val LightColorScheme = lightColorScheme(
    primary = LightGlassCyan,
    onPrimary = Color.White,
    primaryContainer = AirBlueContainerLight,
    onPrimaryContainer = Color(0xFF064E3B),
    secondary = LightGlassViolet,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFFFEDD5),
    onSecondaryContainer = Color(0xFF7C2D12),
    tertiary = LightGlassSky,
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFDBEAFE),
    onTertiaryContainer = Color(0xFF1E3A8A),
    error = LightGlassRose,
    onError = Color.White,
    errorContainer = AirRedContainerLight,
    onErrorContainer = Color(0xFF7F1D1D),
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
    onPrimary = Color(0xFF051813),
    primaryContainer = Color(0xFF0D332B),
    onPrimaryContainer = Color(0xFFA7F3D0),
    secondary = GlassViolet,
    onSecondary = Color(0xFF281203),
    secondaryContainer = Color(0xFF3F2312),
    onSecondaryContainer = Color(0xFFFFD6B3),
    tertiary = GlassSky,
    onTertiary = Color(0xFF061B38),
    tertiaryContainer = Color(0xFF132C52),
    onTertiaryContainer = Color(0xFFBFDBFE),
    error = GlassRose,
    onError = Color(0xFF38090E),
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
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(30.dp)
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
