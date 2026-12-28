package com.example.ui.components

import android.os.Build
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.spring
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
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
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
 * Dual-theme Liquid Glass ambient backdrop:
 * - Deep navy + luminous cyan/indigo orbs in Dark mode.
 * - Pearl-ice + soft sky/aqua/indigo orbs in Light mode.
 * Uses hardware RenderEffect blur (Modifier.blur) on the decorative orb layer on
 * Android 12+ (API 31+) while never blurring foreground text/icons, falling back
 * to smooth translucent radial gradients on API 24–30.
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
            .blur(radius = 56.dp, edgeTreatment = BlurredEdgeTreatment.Unbounded)
    } else {
        Modifier.fillMaxSize()
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(baseBrush)
    ) {
        Box(
            modifier = orbLayerMod.drawBehind {
                val w = size.width
                val h = size.height
                val a1 = if (glass.isDark) 0.30f else 0.24f
                val a2 = if (glass.isDark) 0.24f else 0.20f
                val a3 = if (glass.isDark) 0.22f else 0.16f
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(glass.orbPrimary.copy(alpha = a1), Color.Transparent),
                        center = Offset(w * 0.15f, h * 0.10f),
                        radius = w * 0.80f
                    ),
                    center = Offset(w * 0.15f, h * 0.10f),
                    radius = w * 0.80f
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(glass.orbSecondary.copy(alpha = a2), Color.Transparent),
                        center = Offset(w * 0.90f, h * 0.32f),
                        radius = w * 0.78f
                    ),
                    center = Offset(w * 0.90f, h * 0.32f),
                    radius = w * 0.78f
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(glass.orbTertiary.copy(alpha = a3), Color.Transparent),
                        center = Offset(w * 0.32f, h * 0.86f),
                        radius = w * 0.88f
                    ),
                    center = Offset(w * 0.32f, h * 0.86f),
                    radius = w * 0.88f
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
    cornerRadius: Dp = 22.dp,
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
 * - Translucent navy (dark) or pearl-white (light) tint
 * - 1.dp luminous cyan/white specular gradient border
 * - Subtle inner top-edge sheen highlight & optional accent corner glow
 */
@Composable
fun LiquidGlassCard(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 22.dp,
    tintAlpha: Float = 0.64f,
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
 * Floating centered Liquid Glass Capsule Bottom Dock.
 * Hovers 12.dp above the navigation inset with 16.dp horizontal margin so content scrolls underneath.
 */
@Composable
fun LiquidGlassCapsuleDock(
    items: List<GlassDockItem>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val glass = LocalLiquidGlassPalette.current
    val dockShape = RoundedCornerShape(50)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.navigationBars)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .clip(dockShape)
                .background(glass.dockBackground, dockShape)
                .background(
                    Brush.verticalGradient(
                        listOf(glass.sheenTop, Color.Transparent)
                    ),
                    dockShape
                )
                .border(
                    width = 1.dp,
                    brush = Brush.linearGradient(
                        listOf(glass.borderTop, glass.borderMid, glass.borderBottom)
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
                        targetValue = if (selected) glass.accentCyan.copy(alpha = if (glass.isDark) 0.24f else 0.16f) else Color.Transparent,
                        animationSpec = spring(),
                        label = "dock_pill"
                    )
                    val tint by animateColorAsState(
                        targetValue = if (selected) (if (glass.isDark) glass.textPrimary else glass.accentCyan) else glass.textSecondary,
                        animationSpec = spring(),
                        label = "dock_tint"
                    )
                    val itemShape = RoundedCornerShape(50)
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
                                            listOf(glass.accentCyan.copy(alpha = 0.72f), glass.accentSky.copy(alpha = 0.35f))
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
                            .padding(vertical = 7.dp, horizontal = 2.dp)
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
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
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
