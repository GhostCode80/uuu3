package com.example.ui.components

import android.os.Build
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import kotlin.math.PI
import kotlin.math.sin
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.DashboardProgressSummary
import com.example.data.FileLifecycleStage
import com.example.ui.theme.LocalLiquidGlassPalette

/**
 * Live Water Drive Live ocean backdrop:
 * - Deep abyssal ocean gradient with glowing aquatic orbs (blurred on API 31+).
 * - Two calm, GPU-light animated translucent wave ribbons drifting across the viewport.
 */
@Composable
fun AmbientMeshBackground(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    val glass = LocalLiquidGlassPalette.current
    val baseBrush = remember(glass.baseBackground, glass.baseGradientBottom) {
        Brush.verticalGradient(listOf(glass.baseBackground, glass.baseGradientBottom))
    }
    val supportsBlur = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val orbLayerMod = if (supportsBlur) {
        Modifier
            .fillMaxSize()
            .blur(radius = 58.dp, edgeTreatment = BlurredEdgeTreatment.Unbounded)
    } else {
        Modifier.fillMaxSize()
    }

    val waveTransition = rememberInfiniteTransition(label = "water_live_backdrop")
    val wavePhase by waveTransition.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 14000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "wave_phase"
    )
    val causticShift by waveTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 18000, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "caustic_shift"
    )

    val wavePathPrimary = remember { Path() }
    val wavePathSecondary = remember { Path() }
    val waveCrestPath = remember { Path() }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(baseBrush)
    ) {
        // Soft bioluminescent ocean depth orbs
        Box(
            modifier = orbLayerMod.drawBehind {
                val w = size.width
                val h = size.height
                val a1 = if (glass.isDark) 0.34f else 0.26f
                val a2 = if (glass.isDark) 0.28f else 0.20f
                val a3 = if (glass.isDark) 0.26f else 0.18f
                val drift = causticShift * 0.08f
                val c1 = Offset(w * (0.14f + drift), h * (0.08f + drift * 0.5f))
                val c2 = Offset(w * (0.90f - drift), h * (0.30f + drift * 0.4f))
                val c3 = Offset(w * (0.35f + drift * 0.6f), h * 0.88f)
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(glass.orbPrimary.copy(alpha = a1), Color.Transparent),
                        center = c1,
                        radius = w * 0.84f
                    ),
                    center = c1,
                    radius = w * 0.84f
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(glass.orbSecondary.copy(alpha = a2), Color.Transparent),
                        center = c2,
                        radius = w * 0.80f
                    ),
                    center = c2,
                    radius = w * 0.80f
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(glass.orbTertiary.copy(alpha = a3), Color.Transparent),
                        center = c3,
                        radius = w * 0.92f
                    ),
                    center = c3,
                    radius = w * 0.92f
                )
            }
        )

        // Subtle live layered water-wave ribbons
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawBehind {
                    val w = size.width
                    val h = size.height
                    if (w <= 0f || h <= 0f) return@drawBehind
                    val steps = 20
                    val stepX = w / steps

                    // Upper translucent horizon swell
                    val yBase1 = h * 0.22f
                    val amp1 = h * 0.018f
                    wavePathPrimary.reset()
                    waveCrestPath.reset()
                    for (i in 0..steps) {
                        val x = i * stepX
                        val angle = (x / w) * (2.0 * PI).toFloat() + wavePhase
                        val y = yBase1 + sin(angle) * amp1 + sin(angle * 0.5f + 1.2f) * (amp1 * 0.5f)
                        if (i == 0) {
                            wavePathPrimary.moveTo(x, y)
                            waveCrestPath.moveTo(x, y)
                        } else {
                            wavePathPrimary.lineTo(x, y)
                            waveCrestPath.lineTo(x, y)
                        }
                    }
                    wavePathPrimary.lineTo(w, h)
                    wavePathPrimary.lineTo(0f, h)
                    wavePathPrimary.close()
                    drawPath(
                        path = wavePathPrimary,
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                glass.accentCyan.copy(alpha = if (glass.isDark) 0.045f else 0.055f),
                                Color.Transparent
                            ),
                            startY = yBase1 - amp1,
                            endY = yBase1 + h * 0.26f
                        )
                    )
                    drawPath(
                        path = waveCrestPath,
                        color = glass.accentCyan.copy(alpha = if (glass.isDark) 0.11f else 0.14f),
                        style = Stroke(width = 1.5f)
                    )

                    // Lower ocean current wave
                    val yBase2 = h * 0.78f
                    val amp2 = h * 0.022f
                    wavePathSecondary.reset()
                    waveCrestPath.reset()
                    for (i in 0..steps) {
                        val x = i * stepX
                        val angle = (x / w) * (2.0 * PI).toFloat() * 1.15f - wavePhase * 1.0f + 0.8f
                        val y = yBase2 + sin(angle) * amp2
                        if (i == 0) {
                            wavePathSecondary.moveTo(x, y)
                            waveCrestPath.moveTo(x, y)
                        } else {
                            wavePathSecondary.lineTo(x, y)
                            waveCrestPath.lineTo(x, y)
                        }
                    }
                    wavePathSecondary.lineTo(w, h)
                    wavePathSecondary.lineTo(0f, h)
                    wavePathSecondary.close()
                    drawPath(
                        path = wavePathSecondary,
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                glass.accentEmerald.copy(alpha = if (glass.isDark) 0.07f else 0.08f),
                                glass.accentSky.copy(alpha = if (glass.isDark) 0.04f else 0.05f)
                            ),
                            startY = yBase2 - amp2,
                            endY = h
                        )
                    )
                    drawPath(
                        path = waveCrestPath,
                        color = glass.accentSky.copy(alpha = if (glass.isDark) 0.14f else 0.16f),
                        style = Stroke(width = 1.6f)
                    )
                }
        )
        content()
    }
}

/**
 * Reusable Liquid Glass Scaffold wrapping [AmbientMeshBackground], a transparent
 * Material 3 [Scaffold] with safe [WindowInsets], snackbar host, FAB, and bottom bar.
 */
@Composable
fun GlassScaffold(
    modifier: Modifier = Modifier,
    topBar: @Composable () -> Unit = {},
    bottomBar: @Composable () -> Unit = {},
    snackbarHost: @Composable () -> Unit = {},
    floatingActionButton: @Composable () -> Unit = {},
    contentWindowInsets: WindowInsets = WindowInsets.statusBars,
    content: @Composable (PaddingValues) -> Unit
) {
    AmbientMeshBackground(modifier = modifier) {
        Scaffold(
            topBar = topBar,
            bottomBar = bottomBar,
            snackbarHost = snackbarHost,
            floatingActionButton = floatingActionButton,
            containerColor = Color.Transparent,
            contentWindowInsets = contentWindowInsets,
            content = content
        )
    }
}

/**
 * Primary reusable Liquid Glass frosted container (spec alias for [LiquidGlassCard]).
 */
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 24.dp,
    tintAlpha: Float? = null,
    accentGlow: Color? = null,
    onClick: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit
) {
    LiquidGlassCard(
        modifier = modifier,
        cornerRadius = cornerRadius,
        tintAlpha = tintAlpha ?: LocalLiquidGlassPalette.current.surfaceAlpha,
        accentGlow = accentGlow,
        onClick = onClick,
        content = content
    )
}

/**
 * Reusable Liquid Glass frosted container:
 * - Translucent ocean-sapphire (dark) or crystal-white (light) tint
 * - 1.dp luminous glacial aqua specular gradient border
 * - Subtle inner top-edge sheen highlight & optional accent corner glow
 */
@Composable
fun LiquidGlassCard(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 24.dp,
    tintAlpha: Float = 0.62f,
    accentGlow: Color? = null,
    onClick: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit
) {
    val glass = LocalLiquidGlassPalette.current
    val effectiveAlpha = if (!glass.isDark && tintAlpha < 0.72f) 0.74f else tintAlpha
    val shape: Shape = RoundedCornerShape(cornerRadius)
    val borderBrush = remember(glass.borderTop, glass.borderMid, glass.borderBottom) {
        Brush.linearGradient(
            colors = listOf(glass.borderTop, glass.borderMid, glass.borderBottom)
        )
    }
    val sheenBrush = remember(glass.sheenTop) {
        Brush.verticalGradient(
            colors = listOf(glass.sheenTop, Color.Transparent),
            startY = 0f,
            endY = 76f
        )
    }
    val clickMod = if (onClick != null) {
        Modifier.clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = ripple(color = glass.accentCyan),
            onClick = onClick
        )
    } else Modifier

    Box(
        modifier = modifier
            .clip(shape)
            .background(glass.surfaceTint.copy(alpha = effectiveAlpha), shape)
            .background(sheenBrush, shape)
            .then(
                if (accentGlow != null) {
                    Modifier.background(
                        Brush.radialGradient(
                            colors = listOf(
                                accentGlow.copy(alpha = if (glass.isDark) 0.16f else 0.11f),
                                Color.Transparent
                            ),
                            center = Offset(0f, 0f),
                            radius = 380f
                        ),
                        shape
                    )
                } else Modifier
            )
            .border(width = 1.dp, brush = borderBrush, shape = shape)
            .then(clickMod),
        content = content
    )
}

enum class GlassButtonStyle {
    PRIMARY,
    SECONDARY,
    TONAL
}

/**
 * Reusable Liquid Glass button with luminous cyan fill (PRIMARY), translucent frosted
 * surface (SECONDARY), or soft accent tint (TONAL). Enforces 48.dp min touch target.
 */
@Composable
fun GlassButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    style: GlassButtonStyle = GlassButtonStyle.PRIMARY,
    accent: Color = LocalLiquidGlassPalette.current.accentCyan,
    cornerRadius: Dp = 16.dp,
    contentPadding: PaddingValues = PaddingValues(horizontal = 18.dp, vertical = 12.dp),
    content: @Composable RowScope.() -> Unit
) {
    val glass = LocalLiquidGlassPalette.current
    val shape = RoundedCornerShape(cornerRadius)
    val bgBrush = when (style) {
        GlassButtonStyle.PRIMARY -> Brush.horizontalGradient(
            listOf(accent, glass.accentSky)
        )
        GlassButtonStyle.SECONDARY -> Brush.verticalGradient(
            listOf(glass.surfaceElevated.copy(alpha = if (glass.isDark) 0.72f else 0.86f), glass.surfaceTint.copy(alpha = if (glass.isDark) 0.56f else 0.72f))
        )
        GlassButtonStyle.TONAL -> Brush.horizontalGradient(
            listOf(accent.copy(alpha = if (glass.isDark) 0.24f else 0.16f), accent.copy(alpha = if (glass.isDark) 0.12f else 0.08f))
        )
    }
    val borderStroke = when (style) {
        GlassButtonStyle.PRIMARY -> BorderStroke(1.dp, Color.White.copy(alpha = 0.42f))
        GlassButtonStyle.SECONDARY -> BorderStroke(1.dp, glass.borderTop)
        GlassButtonStyle.TONAL -> BorderStroke(1.dp, accent.copy(alpha = 0.48f))
    }
    val contentColor = when (style) {
        GlassButtonStyle.PRIMARY -> glass.onAccent
        GlassButtonStyle.SECONDARY -> glass.textPrimary
        GlassButtonStyle.TONAL -> accent
    }.let { if (enabled) it else it.copy(alpha = 0.45f) }

    Box(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .heightIn(min = 48.dp)
            .clip(shape)
            .background(if (enabled) bgBrush else Brush.linearGradient(listOf(glass.subtleFill, glass.subtleFill)), shape)
            .border(if (enabled) borderStroke else BorderStroke(0.8.dp, glass.borderBottom), shape)
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(color = if (style == GlassButtonStyle.PRIMARY) Color.White else accent),
                onClick = onClick
            )
            .padding(contentPadding),
        contentAlignment = Alignment.Center
    ) {
        CompositionLocalProvider(LocalContentColor provides contentColor) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                content = content
            )
        }
    }
}

data class GlassSegmentOption<T>(
    val value: T,
    val label: String,
    val icon: ImageVector? = null,
    val accent: Color? = null,
    val testTag: String? = null
)

/**
 * Reusable frosted glass segmented switcher with animated luminous cyan pill indicator.
 */
@Composable
fun <T> GlassSegmentedControl(
    options: List<GlassSegmentOption<T>>,
    selectedValue: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    cornerRadius: Dp = 16.dp
) {
    val glass = LocalLiquidGlassPalette.current
    val outerShape = RoundedCornerShape(cornerRadius)
    val itemShape = RoundedCornerShape((cornerRadius - 4.dp).coerceAtLeast(8.dp))

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(outerShape)
            .background(glass.surfaceTint.copy(alpha = if (glass.isDark) 0.56f else 0.72f), outerShape)
            .border(
                width = 1.dp,
                brush = Brush.linearGradient(listOf(glass.borderTop, glass.borderMid, glass.borderBottom)),
                shape = outerShape
            )
            .padding(4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            options.forEach { option ->
                val selected = option.value == selectedValue
                val accent = option.accent ?: glass.accentCyan
                val bgColor by animateColorAsState(
                    targetValue = if (selected) accent.copy(alpha = if (glass.isDark) 0.24f else 0.16f) else Color.Transparent,
                    animationSpec = spring(),
                    label = "seg_bg"
                )
                val fgColor by animateColorAsState(
                    targetValue = if (selected) accent else glass.textSecondary,
                    animationSpec = spring(),
                    label = "seg_fg"
                )
                val tagMod = if (option.testTag != null) Modifier.testTag(option.testTag) else Modifier
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .heightIn(min = 44.dp)
                        .clip(itemShape)
                        .background(bgColor, itemShape)
                        .then(
                            if (selected) {
                                Modifier.border(
                                    1.dp,
                                    Brush.linearGradient(
                                        listOf(accent.copy(alpha = 0.78f), glass.accentSky.copy(alpha = 0.35f))
                                    ),
                                    itemShape
                                )
                            } else Modifier
                        )
                        .clickable(
                            enabled = enabled && !selected,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = ripple(color = accent, bounded = true),
                            onClick = { onSelect(option.value) }
                        )
                        .padding(horizontal = 10.dp, vertical = 10.dp)
                        .then(tagMod),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    if (option.icon != null) {
                        Icon(
                            imageVector = option.icon,
                            contentDescription = null,
                            tint = fgColor,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(
                        text = option.label,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        color = fgColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/**
 * Glowing cyan-to-violet capsule progress bar for torrent downloads and cloud uploads.
 */
@Composable
fun GlowingProgressBar(
    progress: Float,
    modifier: Modifier = Modifier,
    height: Dp = 7.dp,
    startColor: Color = LocalLiquidGlassPalette.current.accentCyan,
    endColor: Color = LocalLiquidGlassPalette.current.accentViolet
) {
    val glass = LocalLiquidGlassPalette.current
    val clamped = progress.coerceIn(0f, 1f)
    val trackShape = RoundedCornerShape(50)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(trackShape)
            .background(glass.trackBg)
            .border(0.5.dp, glass.trackBorder, trackShape)
    ) {
        if (clamped > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(clamped)
                    .fillMaxHeight()
                    .clip(trackShape)
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(startColor, endColor)
                        )
                    )
            )
        }
    }
}

/**
 * Compact pill badge styled with translucent glass tint & specular hairline.
 */
@Composable
fun GlassBadge(
    text: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    val glass = LocalLiquidGlassPalette.current
    val shape = RoundedCornerShape(50)
    Box(
        modifier = modifier
            .clip(shape)
            .background(accent.copy(alpha = if (glass.isDark) 0.18f else 0.12f), shape)
            .border(0.8.dp, accent.copy(alpha = if (glass.isDark) 0.44f else 0.36f), shape)
            .padding(horizontal = 9.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = accent,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

data class GlassDockItem(
    val id: String,
    val label: String,
    val icon: ImageVector,
    val badgeCount: Int = 0,
    val testTag: String
)

/**
 * Floating Water Drive Live Wave Bar bottom dock.
 * Distinct rounded-rectangle glass tray with aqua hairline border and glowing active dot.
 */
@Composable
fun LiquidGlassCapsuleDock(
    items: List<GlassDockItem>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val glass = LocalLiquidGlassPalette.current
    val dockShape = RoundedCornerShape(26.dp)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.navigationBars)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .widthIn(max = 580.dp)
                .fillMaxWidth()
                .clip(dockShape)
                .background(glass.dockBackground, dockShape)
                .background(
                    Brush.verticalGradient(
                        listOf(glass.sheenTop.copy(alpha = if (glass.isDark) 0.16f else 0.55f), Color.Transparent)
                    ),
                    dockShape
                )
                .border(
                    width = 1.dp,
                    brush = Brush.horizontalGradient(
                        listOf(glass.borderTop, glass.accentEmerald.copy(alpha = 0.45f), glass.borderMid)
                    ),
                    shape = dockShape
                )
                .padding(horizontal = 6.dp, vertical = 6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                items.forEachIndexed { idx, item ->
                    val selected = idx == selectedIndex
                    val pillColor by animateColorAsState(
                        targetValue = if (selected) glass.accentCyan.copy(alpha = if (glass.isDark) 0.20f else 0.14f) else Color.Transparent,
                        animationSpec = spring(),
                        label = "dock_pill"
                    )
                    val tint by animateColorAsState(
                        targetValue = if (selected) glass.accentCyan else glass.textSecondary,
                        animationSpec = spring(),
                        label = "dock_tint"
                    )
                    val itemShape = RoundedCornerShape(20.dp)
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .minimumInteractiveComponentSize()
                            .clip(itemShape)
                            .background(pillColor, itemShape)
                            .then(
                                if (selected) {
                                    Modifier.border(
                                        0.9.dp,
                                        Brush.linearGradient(
                                            listOf(glass.accentCyan.copy(alpha = 0.72f), glass.accentEmerald.copy(alpha = 0.36f))
                                        ),
                                        itemShape
                                    )
                                } else Modifier
                            )
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = ripple(color = glass.accentCyan, bounded = true),
                                onClick = { onSelect(idx) }
                            )
                            .padding(vertical = 6.dp, horizontal = 2.dp)
                            .testTag(item.testTag),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        if (item.badgeCount > 0) {
                            BadgedBox(
                                badge = {
                                    Badge(
                                        containerColor = glass.accentMagenta,
                                        contentColor = Color.White,
                                        modifier = Modifier.size(16.dp)
                                    ) {
                                        Text(
                                            text = if (item.badgeCount > 9) "9+" else item.badgeCount.toString(),
                                            fontSize = 9.sp
                                        )
                                    }
                                }
                            ) {
                                Icon(
                                    imageVector = item.icon,
                                    contentDescription = item.label,
                                    tint = tint,
                                    modifier = Modifier.size(21.dp)
                                )
                            }
                        } else {
                            Icon(
                                imageVector = item.icon,
                                contentDescription = item.label,
                                tint = tint,
                                modifier = Modifier.size(21.dp)
                            )
                        }
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = item.label,
                            color = tint,
                            fontSize = 10.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(Modifier.height(2.dp))
                        Box(
                            modifier = Modifier
                                .size(width = if (selected) 16.dp else 0.dp, height = 2.5.dp)
                                .clip(CircleShape)
                                .background(
                                    if (selected) Brush.horizontalGradient(listOf(glass.accentCyan, glass.accentEmerald))
                                    else Brush.horizontalGradient(listOf(Color.Transparent, Color.Transparent))
                                )
                        )
                    }
                }
            }
        }
    }
}

/**
 * Tinted glass squircle container for file/folder/metric icons.
 */
@Composable
fun GlassIconSquircle(
    icon: ImageVector,
    accent: Color,
    modifier: Modifier = Modifier,
    size: Dp = 42.dp,
    iconSize: Dp = 20.dp
) {
    val glass = LocalLiquidGlassPalette.current
    val shape = RoundedCornerShape(14.dp)
    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .background(
                Brush.linearGradient(
                    listOf(
                        accent.copy(alpha = if (glass.isDark) 0.28f else 0.18f),
                        accent.copy(alpha = if (glass.isDark) 0.08f else 0.06f)
                    )
                ),
                shape
            )
            .border(0.8.dp, accent.copy(alpha = if (glass.isDark) 0.45f else 0.35f), shape),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = accent,
            modifier = Modifier.size(iconSize)
        )
    }
}

/**
 * Theme-aware mapping of Room FileLifecycleStage values to luminous Liquid Glass accents.
 */
@Composable
fun stageAccentColor(stage: FileLifecycleStage): Color {
    val glass = LocalLiquidGlassPalette.current
    return when (stage) {
        FileLifecycleStage.DOWNLOADING -> glass.accentCyan
        FileLifecycleStage.DOWNLOAD_COMPLETE -> glass.accentEmerald
        FileLifecycleStage.UPLOAD_QUEUED -> glass.accentAmber
        FileLifecycleStage.UPLOADING -> glass.accentMagenta
        FileLifecycleStage.REMOTE_VERIFICATION -> glass.accentViolet
        FileLifecycleStage.REMOTE_VERIFIED,
        FileLifecycleStage.COMPLETED -> glass.accentEmerald
        FileLifecycleStage.LOCAL_DELETE_PENDING -> glass.accentAmber
        FileLifecycleStage.FAILED,
        FileLifecycleStage.REMOTE_CONFLICT -> glass.accentRose
        FileLifecycleStage.DISCOVERED -> glass.textSecondary
    }
}

/**
 * Compact lightweight Liquid Glass Active Task Banner.
 * Shows active torrent, active filename, real lifecycle stage, current file progress, and overall torrent progress.
 */
@Composable
fun ActiveTaskBanner(
    summary: DashboardProgressSummary,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (!summary.hasActiveTask) return
    val glass = LocalLiquidGlassPalette.current
    val stageColor = stageAccentColor(summary.activeStage)
    val filePct = (summary.activeFileProgress.coerceIn(0f, 1f) * 100f).toInt()
    val overallPct = (summary.activeTorrentOverallProgress.coerceIn(0f, 1f) * 100f).toInt()
    LiquidGlassCard(
        cornerRadius = 18.dp,
        tintAlpha = if (glass.isDark) 0.68f else 0.78f,
        accentGlow = stageColor,
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .testTag("active_task_banner")
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = summary.activeTorrentName.ifBlank { "Active Task" },
                    color = glass.textPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.size(8.dp))
                GlassBadge(summary.activeStage.label, stageColor)
            }
            if (summary.activeFileName.isNotBlank()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = summary.activeFileName,
                        color = glass.textSecondary,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.size(8.dp))
                    Text(
                        text = "$filePct% • Total $overallPct%",
                        color = stageColor,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
            GlowingProgressBar(
                progress = summary.activeFileProgress,
                height = 5.dp,
                startColor = stageColor,
                endColor = glass.accentViolet
            )
        }
    }
}
