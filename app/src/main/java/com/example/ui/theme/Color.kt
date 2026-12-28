package com.example.ui.theme

import androidx.compose.ui.graphics.Color

// Galii Air Driw — Volcanic Obsidian × Solar Mint × Coral Amber (Dark Palette)
val ObsidianBase = Color(0xFF0B0C10)       // Deep volcanic charcoal canvas
val NavyDepthMid = Color(0xFF12151E)       // Graphite atmospheric gradient stop
val GlassTint = Color(0xFF161A24)          // Smoked graphite glass card fill
val GlassTintElevated = Color(0xFF1E2330)  // Elevated smoked glass
val GlassBorderTop = Color(0x5219E3B1)     // Luminous mint rim (32%)
val GlassBorderBottom = Color(0x1AFF8A3D)  // Subtle solar amber lower rim (10%)
val GlassSheenTop = Color(0x1AE6FFF8)      // Cool mint specular sheen (10%)

// Ambient luminous orbs (Dark) — Warm Ember & Deep Teal
val OrbViolet = Color(0xFF6B2D16)          // Warm burnt-amber ember orb
val OrbIndigo = Color(0xFF064E43)          // Deep oceanic teal orb
val OrbMagenta = Color(0xFF1A365D)         // Muted sapphire depth orb

// Luminous accents (Dark)
val GlassCyan = Color(0xFF19E3B1)          // Primary solar mint teal
val GlassSky = Color(0xFF5B9BFF)           // Secondary electric sapphire
val GlassViolet = Color(0xFFFF8A3D)        // Coral amber energy accent
val GlassMagenta = Color(0xFFFF6B8A)       // Warm rose-gold upload gradient end
val GlassEmerald = Color(0xFF2CE59B)       // Active / Verified emerald
val GlassAmber = Color(0xFFFFB84D)         // Warning / Stalled gold
val GlassRose = Color(0xFFFF5C6C)          // Error / Delete coral-red
val GlassTextPrimary = Color(0xFFF4F6F9)   // Crisp chalk white
val GlassTextSecondary = Color(0xFF9AA4B2) // Warm slate grey

// Galii Air Driw — Warm Alabaster × Emerald × Burnt Coral (Light Palette)
val LightGlassBase = Color(0xFFF6F5F1)         // Warm alabaster paper canvas
val LightGlassBaseBottom = Color(0xFFEAECE8)   // Soft sage-stone bottom stop
val LightGlassTint = Color(0xFFFFFFFF)         // Porcelain translucent white
val LightGlassTintElevated = Color(0xFFFCFBF8)
val LightGlassBorderTop = Color(0xF5FFFFFF)    // Specular white top rim
val LightGlassBorderMid = Color(0x3D059669)    // Subtle emerald glass edge
val LightGlassBorderBottom = Color(0x28D95D1E) // Soft burnt-coral bottom rim
val LightGlassSheenTop = Color(0x99FFFFFF)     // Glossy light sheen
val LightOrbCyan = Color(0xFF19E3B1)
val LightOrbIndigo = Color(0xFFFFB074)
val LightOrbAqua = Color(0xFF60A5FA)
val LightGlassCyan = Color(0xFF047857)         // High-contrast deep emerald teal
val LightGlassSky = Color(0xFF1D4ED8)
val LightGlassViolet = Color(0xFFD95D1E)       // High-contrast burnt coral amber
val LightGlassMagenta = Color(0xFFBE185D)
val LightGlassEmerald = Color(0xFF059669)
val LightGlassAmber = Color(0xFFB45309)
val LightGlassRose = Color(0xFFDC2626)
val LightGlassTextPrimary = Color(0xFF111318)
val LightGlassTextSecondary = Color(0xFF4B5563)

// Semantic aliases preserved for existing screens
val AirBlue = GlassCyan
val AirBlueDark = GlassCyan
val AirBlueContainerLight = Color(0xFFD1FAE5)
val AirBlueContainerDark = Color(0xFF0D2F28)

val AirTeal = GlassEmerald
val AirTealDark = GlassEmerald
val AirTealContainerLight = Color(0xFFDDF6EC)
val AirTealContainerDark = Color(0xFF0B3226)

val AirAmber = Color(0xFFD97706)
val AirAmberDark = GlassAmber
val AirAmberContainerLight = Color(0xFFFFEDD5)
val AirAmberContainerDark = Color(0xFF3E2610)

val AirRed = Color(0xFFDC2626)
val AirRedDark = GlassRose
val AirRedContainerLight = Color(0xFFFEE2E2)
val AirRedContainerDark = Color(0xFF42141B)

// Light surfaces — Frosted Porcelain
val LightBackground = LightGlassBase
val LightSurface = Color(0xD9FFFFFF)
val LightSurfaceVariant = Color(0xFFECEAE3)
val LightOutline = Color(0x55047857)
val LightOutlineVariant = Color(0x2E4B5563)
val LightOnSurface = LightGlassTextPrimary
val LightOnSurfaceVariant = LightGlassTextSecondary

// Dark surfaces — Smoked Volcanic Obsidian
val DarkBackground = ObsidianBase
val DarkSurface = Color(0xB8161A24)
val DarkSurfaceVariant = Color(0xFF202533)
val DarkOutline = Color(0x3D19E3B1)
val DarkOutlineVariant = Color(0x1EFFFFFF)
val DarkOnSurface = GlassTextPrimary
val DarkOnSurfaceVariant = GlassTextSecondary

// Drive Accent Palette (Galii signature accents)
val DriveAccents = listOf(
    GlassCyan,
    GlassViolet,
    GlassSky,
    GlassMagenta,
    GlassEmerald,
    GlassAmber
)
