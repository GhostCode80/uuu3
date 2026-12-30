package com.example.ui.theme

import androidx.compose.ui.graphics.Color

// Water Drive Live — Deep Abyssal Ocean × Glacial Aqua × Bioluminescent Azure (Dark Palette)
val ObsidianBase = Color(0xFF020C18)       // Deep abyssal ocean canvas
val NavyDepthMid = Color(0xFF062038)       // Deep marine atmospheric gradient stop
val GlassTint = Color(0xFF09223A)          // Translucent ocean-sapphire glass card fill
val GlassTintElevated = Color(0xFF0E3150)  // Elevated pelagic glass
val GlassBorderTop = Color(0x6622D3EE)     // Luminous glacial aqua rim (40%)
val GlassBorderBottom = Color(0x262DD4BF)  // Soft seafoam lower rim (15%)
val GlassSheenTop = Color(0x22CCF4FF)      // Cool water-surface specular sheen (13%)

// Ambient luminous orbs (Dark) — Deep Reef Teal & Bioluminescent Cobalt
val OrbViolet = Color(0xFF075985)          // Deep reef azure orb
val OrbIndigo = Color(0xFF0E4C6C)          // Pelagic cerulean orb
val OrbMagenta = Color(0xFF0D5C63)         // Seafoam lagoon glow orb

// Luminous accents (Dark)
val GlassCyan = Color(0xFF22D3EE)          // Primary glacial aqua
val GlassSky = Color(0xFF38BDF8)           // Secondary cerulean azure
val GlassViolet = Color(0xFF60A5FA)        // Electric sky-blue energy accent
val GlassMagenta = Color(0xFF06B6D4)       // Deep lagoon cyan upload accent
val GlassEmerald = Color(0xFF2DD4BF)       // Active / Verified seafoam teal
val GlassAmber = Color(0xFFFBBF24)         // Warning / Stalled sunlit amber
val GlassRose = Color(0xFFFB7185)          // Error / Delete coral reef red
val GlassTextPrimary = Color(0xFFECF8FF)   // Crisp ice-white
val GlassTextSecondary = Color(0xFF8FB7CE) // Misty sea-slate

// Water Drive Live — Crystal Spring × Ocean Cobalt × Lagoon Teal (Light Palette)
val LightGlassBase = Color(0xFFEAF6FC)         // Crystal spring water canvas
val LightGlassBaseBottom = Color(0xFFCDEAF8)   // Soft tide-pool sky bottom stop
val LightGlassTint = Color(0xFFFFFFFF)         // Clear glass white
val LightGlassTintElevated = Color(0xFFF4FBFF)
val LightGlassBorderTop = Color(0xF5FFFFFF)    // Specular sunlit rim
val LightGlassBorderMid = Color(0x420284C7)    // Crisp cobalt glass edge
val LightGlassBorderBottom = Color(0x2E0D9488) // Soft lagoon teal lower rim
val LightGlassSheenTop = Color(0xA6FFFFFF)     // Bright water reflection sheen
val LightOrbCyan = Color(0xFF38BDF8)
val LightOrbIndigo = Color(0xFF67E8F9)
val LightOrbAqua = Color(0xFF5EEAD4)
val LightGlassCyan = Color(0xFF0284C7)         // High-contrast ocean cobalt
val LightGlassSky = Color(0xFF0369A1)          // Deep marine blue
val LightGlassViolet = Color(0xFF2563EB)       // Spring indigo accent
val LightGlassMagenta = Color(0xFF0891B2)      // Lagoon cyan accent
val LightGlassEmerald = Color(0xFF0D9488)      // Tidal teal
val LightGlassAmber = Color(0xFFB45309)
val LightGlassRose = Color(0xFFE11D48)
val LightGlassTextPrimary = Color(0xFF072138)
val LightGlassTextSecondary = Color(0xFF3B637F)

// Semantic aliases preserved for existing screens
val AirBlue = GlassCyan
val AirBlueDark = GlassCyan
val AirBlueContainerLight = Color(0xFFE0F2FE)
val AirBlueContainerDark = Color(0xFF082F49)

val AirTeal = GlassEmerald
val AirTealDark = GlassEmerald
val AirTealContainerLight = Color(0xFFCCFBF1)
val AirTealContainerDark = Color(0xFF0B3A3A)

val AirAmber = Color(0xFFD97706)
val AirAmberDark = GlassAmber
val AirAmberContainerLight = Color(0xFFFEF3C7)
val AirAmberContainerDark = Color(0xFF3E2E0C)

val AirRed = Color(0xFFE11D48)
val AirRedDark = GlassRose
val AirRedContainerLight = Color(0xFFFFE4E6)
val AirRedContainerDark = Color(0xFF431222)

// Light surfaces — Crystal Water Glass
val LightBackground = LightGlassBase
val LightSurface = Color(0xDEFFFFFF)
val LightSurfaceVariant = Color(0xFFD8EEF8)
val LightOutline = Color(0x550284C7)
val LightOutlineVariant = Color(0x2E3B637F)
val LightOnSurface = LightGlassTextPrimary
val LightOnSurfaceVariant = LightGlassTextSecondary

// Dark surfaces — Abyssal Ocean Glass
val DarkBackground = ObsidianBase
val DarkSurface = Color(0xBD09223A)
val DarkSurfaceVariant = Color(0xFF103252)
val DarkOutline = Color(0x4522D3EE)
val DarkOutlineVariant = Color(0x228FB7CE)
val DarkOnSurface = GlassTextPrimary
val DarkOnSurfaceVariant = GlassTextSecondary

// Drive Accent Palette (Water Drive Live aquatic accents)
val DriveAccents = listOf(
    GlassCyan,
    GlassSky,
    GlassEmerald,
    GlassViolet,
    GlassMagenta,
    GlassAmber
)
