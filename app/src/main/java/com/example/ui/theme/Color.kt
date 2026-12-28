package com.example.ui.theme

import androidx.compose.ui.graphics.Color

// Liquid Glass (Frosted Glassmorphism) Obsidian Palette
val ObsidianBase = Color(0xFF090B10)
val GlassTint = Color(0xFF131722)
val GlassTintElevated = Color(0xFF181D2B)
val GlassBorderTop = Color(0x47FFFFFF)     // White 28%
val GlassBorderBottom = Color(0x0DFFFFFF)  // White 5%
val GlassSheenTop = Color(0x14FFFFFF)      // White 8%

// Static low-alpha ambient mesh glow orbs (12–18% opacity)
val OrbViolet = Color(0xFF3B1D6E)
val OrbIndigo = Color(0xFF1E3A8A)
val OrbMagenta = Color(0xFF6B2150)

// Neon-pastel accents
val GlassCyan = Color(0xFF38BDF8)         // Downloads
val GlassViolet = Color(0xFFA855F7)       // Cloud Uploads
val GlassMagenta = Color(0xFFF472B6)      // Cloud Upload gradient end
val GlassEmerald = Color(0xFF34D399)      // Active / Verified
val GlassAmber = Color(0xFFFBBF24)        // Warning / Stalled
val GlassRose = Color(0xFFFB7185)         // Error / Delete
val GlassTextPrimary = Color(0xFFF8FAFC)  // Crisp White
val GlassTextSecondary = Color(0xFF94A3B8)// Cool Silver-Gray

// Semantic aliases preserved for existing screens
val AirBlue = GlassCyan
val AirBlueDark = GlassCyan
val AirBlueContainerLight = Color(0xFFE5F0FF)
val AirBlueContainerDark = Color(0xFF122C4A)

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

// Light surfaces — Kept clean if user switches theme
val LightBackground = Color(0xFFF3F6FB)
val LightSurface = Color(0xFFFFFFFF)
val LightSurfaceVariant = Color(0xFFE9EFF7)
val LightOutline = Color(0xFFCBD5E1)
val LightOutlineVariant = Color(0xFFE2E8F0)
val LightOnSurface = Color(0xFF0F172A)
val LightOnSurfaceVariant = Color(0xFF475569)

// Dark surfaces — Deep Obsidian Liquid Glass
val DarkBackground = ObsidianBase
val DarkSurface = Color(0x9E131722) // 62% frosted tint
val DarkSurfaceVariant = Color(0xFF1B2130)
val DarkOutline = Color(0x2EFFFFFF)
val DarkOutlineVariant = Color(0x18FFFFFF)
val DarkOnSurface = GlassTextPrimary
val DarkOnSurfaceVariant = GlassTextSecondary

// Drive Accent Palette (neon-pastel liquid glass badges)
val DriveAccents = listOf(
    GlassCyan,
    GlassViolet,
    GlassEmerald,
    GlassMagenta,
    GlassAmber,
    Color(0xFF60A5FA)
)
