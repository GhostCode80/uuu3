package com.example.ui.theme

import androidx.compose.ui.graphics.Color

// Liquid Glass (Deep Navy Luminous Cyan) — Dark Palette
val ObsidianBase = Color(0xFF050B18)       // Deep midnight navy canvas
val NavyDepthMid = Color(0xFF09142A)       // Atmospheric navy gradient stop
val GlassTint = Color(0xFF0D1B33)          // Frosted navy glass card fill
val GlassTintElevated = Color(0xFF132645)  // Elevated frosted navy glass
val GlassBorderTop = Color(0x577DD3FC)     // Luminous cyan-white rim (34%)
val GlassBorderBottom = Color(0x1438BDF8)  // Subtle cyan lower rim (8%)
val GlassSheenTop = Color(0x1CE0F2FE)      // Top glass specular sheen (11%)

// Ambient luminous orbs (Dark)
val OrbViolet = Color(0xFF2E1A72)
val OrbIndigo = Color(0xFF0C4A6E)
val OrbMagenta = Color(0xFF0891B2)

// Luminous accents (Dark)
val GlassCyan = Color(0xFF22D3EE)          // Primary electric cyan
val GlassSky = Color(0xFF38BDF8)           // Secondary sky-cyan
val GlassViolet = Color(0xFF818CF8)        // Indigo-violet harmony
val GlassMagenta = Color(0xFFF472B6)       // Cloud upload gradient end
val GlassEmerald = Color(0xFF34D399)       // Active / Verified
val GlassAmber = Color(0xFFFBBF24)         // Warning / Stalled
val GlassRose = Color(0xFFFB7185)          // Error / Delete
val GlassTextPrimary = Color(0xFFF0F9FF)   // Crisp ice white
val GlassTextSecondary = Color(0xFF94ADC8) // Cool slate-cyan

// Liquid Glass (Pearl Ice Luminous Cyan) — Light Palette
val LightGlassBase = Color(0xFFEAF2FC)         // Pearl ice canvas
val LightGlassBaseBottom = Color(0xFFDCEAFB)   // Cool sky bottom stop
val LightGlassTint = Color(0xFFFFFFFF)         // Translucent frosted white
val LightGlassTintElevated = Color(0xFFF5F9FF)
val LightGlassBorderTop = Color(0xF0FFFFFF)    // Bright specular white rim
val LightGlassBorderMid = Color(0x470284C7)    // Subtle cyan glass edge
val LightGlassBorderBottom = Color(0x2B0EA5E9) // Soft sky bottom rim
val LightGlassSheenTop = Color(0x88FFFFFF)     // Glossy light sheen
val LightOrbCyan = Color(0xFF38BDF8)
val LightOrbIndigo = Color(0xFF818CF8)
val LightOrbAqua = Color(0xFF2DD4BF)
val LightGlassCyan = Color(0xFF0284C7)         // High-contrast cyan on light
val LightGlassSky = Color(0xFF0369A1)
val LightGlassViolet = Color(0xFF4F46E5)
val LightGlassMagenta = Color(0xFFDB2777)
val LightGlassEmerald = Color(0xFF059669)
val LightGlassAmber = Color(0xFFB45309)
val LightGlassRose = Color(0xFFE11D48)
val LightGlassTextPrimary = Color(0xFF08142B)
val LightGlassTextSecondary = Color(0xFF425B7C)

// Semantic aliases preserved for existing screens
val AirBlue = GlassCyan
val AirBlueDark = GlassCyan
val AirBlueContainerLight = Color(0xFFE0F2FE)
val AirBlueContainerDark = Color(0xFF0F2D4A)

val AirTeal = GlassEmerald
val AirTealDark = GlassEmerald
val AirTealContainerLight = Color(0xFFDDF6F2)
val AirTealContainerDark = Color(0xFF0A332A)

val AirAmber = Color(0xFFD97706)
val AirAmberDark = GlassAmber
val AirAmberContainerLight = Color(0xFFFEF3C7)
val AirAmberContainerDark = Color(0xFF3D2A07)

val AirRed = Color(0xFFDC2626)
val AirRedDark = GlassRose
val AirRedContainerLight = Color(0xFFFEE2E2)
val AirRedContainerDark = Color(0xFF45121F)

// Light surfaces — Frosted Pearl-Ice Liquid Glass
val LightBackground = LightGlassBase
val LightSurface = Color(0xC7FFFFFF) // 78% frosted white
val LightSurfaceVariant = Color(0xFFDFEBFA)
val LightOutline = Color(0x660284C7)
val LightOutlineVariant = Color(0x3364748B)
val LightOnSurface = LightGlassTextPrimary
val LightOnSurfaceVariant = LightGlassTextSecondary

// Dark surfaces — Deep Navy Liquid Glass
val DarkBackground = ObsidianBase
val DarkSurface = Color(0xAD0D1B33) // 68% frosted navy tint
val DarkSurfaceVariant = Color(0xFF14243E)
val DarkOutline = Color(0x3D7DD3FC)
val DarkOutlineVariant = Color(0x1EFFFFFF)
val DarkOnSurface = GlassTextPrimary
val DarkOnSurfaceVariant = GlassTextSecondary

// Drive Accent Palette (luminous liquid glass badges)
val DriveAccents = listOf(
    GlassCyan,
    GlassViolet,
    GlassEmerald,
    GlassMagenta,
    GlassAmber,
    GlassSky
)
