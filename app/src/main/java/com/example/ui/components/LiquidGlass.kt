package com.example.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import com.example.ui.theme.GlassBorderBottom
import com.example.ui.theme.GlassBorderTop
import com.example.ui.theme.GlassCyan
import com.example.ui.theme.GlassMagenta
import com.example.ui.theme.GlassSheenTop
import com.example.ui.theme.GlassTextPrimary
import com.example.ui.theme.GlassTextSecondary
import com.example.ui.theme.GlassTint
import com.example.ui.theme.GlassViolet
import com.example.ui.theme.ObsidianBase
import com.example.ui.theme.OrbIndigo
import com.example.ui.theme.OrbMagenta
import com.example.ui.theme.OrbViolet

/**
 * Low-RAM / GPU-friendly static ambient mesh background with deep obsidian-navy base
 * and soft low-alpha radial glow orbs so frosted Liquid Glass surfaces refract rich color
 * without using expensive real-time RenderEffect blur passes.
 */
@Composable
fun AmbientMeshBackground(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(ObsidianBase)
            .drawBehind {
                val w = size.width
                val h = size.height
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(OrbViolet.copy(alpha = 0.22f), Color.Transparent),
                        center = Offset(w * 0.14f, h * 0.12f),
                        radius = w * 0.78f
                    ),
                    center = Offset(w * 0.14f, h * 0.12f),
                    radius = w * 0.78f
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(OrbIndigo.copy(alpha = 0.20f), Color.Transparent),
                        center = Offset(w * 0.88f, h * 0.34f),
                        radius = w * 0.82f
                    ),
                    center = Offset(w * 0.88f, h * 0.34f),
                    radius = w * 0.82f
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(OrbMagenta.copy(alpha = 0.18f), Color.Transparent),
                        center = Offset(w * 0.36f, h * 0.84f),
                        radius = w * 0.86f
                    ),
                    center = Offset(w * 0.36f, h * 0.84f),
                    radius = w * 0.86f
                )
            },
        content = content
    )
}

/**
 * Reusable Liquid Glass frosted container:
 * - Translucent obsidian tint (alpha ~0.62)
 * - 1.dp specular gradient border (white 28% top-left -> 5% bottom-right)
 * - Subtle inner top-edge sheen highlight
 */
@Composable
fun LiquidGlassCard(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 22.dp,
    tintAlpha: Float = 0.62f,
    accentGlow: Color? = null,
    onClick: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit
) {
    val shape: Shape = RoundedCornerShape(cornerRadius)
    val borderBrush = remember {
        Brush.linearGradient(
            colors = listOf(GlassBorderTop, Color.White.copy(alpha = 0.10f), GlassBorderBottom)
        )
    }
    val sheenBrush = remember {
        Brush.verticalGradient(
            colors = listOf(GlassSheenTop, Color.Transparent),
            startY = 0f,
            endY = 72f
        )
    }
    val clickMod = if (onClick != null) {
        Modifier.clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = ripple(color = GlassCyan),
            onClick = onClick
        )
    } else Modifier

    Box(
        modifier = modifier
            .clip(shape)
            .background(GlassTint.copy(alpha = tintAlpha), shape)
            .background(sheenBrush, shape)
            .then(
                if (accentGlow != null) {
                    Modifier.background(
                        Brush.radialGradient(
                            colors = listOf(accentGlow.copy(alpha = 0.16f), Color.Transparent),
                            center = Offset(0f, 0f),
                            radius = 360f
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

/**
 * Glowing cyan-to-violet capsule progress bar for torrent downloads and cloud uploads.
 */
@Composable
fun GlowingProgressBar(
    progress: Float,
    modifier: Modifier = Modifier,
    height: Dp = 7.dp,
    startColor: Color = GlassCyan,
    endColor: Color = GlassViolet
) {
    val clamped = progress.coerceIn(0f, 1f)
    val trackShape = RoundedCornerShape(50)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(trackShape)
            .background(Color.White.copy(alpha = 0.08f))
            .border(0.5.dp, Color.White.copy(alpha = 0.12f), trackShape)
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
    val shape = RoundedCornerShape(50)
    Box(
        modifier = modifier
            .clip(shape)
            .background(accent.copy(alpha = 0.18f), shape)
            .border(0.8.dp, accent.copy(alpha = 0.40f), shape)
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
                .background(Color(0xD4111520), dockShape)
                .background(
                    Brush.verticalGradient(
                        listOf(Color.White.copy(alpha = 0.12f), Color.Transparent)
                    ),
                    dockShape
                )
                .border(
                    width = 1.dp,
                    brush = Brush.linearGradient(
                        listOf(GlassBorderTop, Color.White.copy(alpha = 0.12f), GlassBorderBottom)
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
                        targetValue = if (selected) GlassCyan.copy(alpha = 0.22f) else Color.Transparent,
                        animationSpec = spring(),
                        label = "dock_pill"
                    )
                    val tint by animateColorAsState(
                        targetValue = if (selected) GlassTextPrimary else GlassTextSecondary,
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
                                        0.8.dp,
                                        Brush.linearGradient(
                                            listOf(GlassCyan.copy(alpha = 0.65f), GlassMagenta.copy(alpha = 0.35f))
                                        ),
                                        itemShape
                                    )
                                } else Modifier
                            )
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = ripple(color = GlassCyan, bounded = true),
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
                                        containerColor = GlassMagenta,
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
    val shape = RoundedCornerShape(14.dp)
    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .background(
                Brush.linearGradient(
                    listOf(accent.copy(alpha = 0.28f), accent.copy(alpha = 0.08f))
                ),
                shape
            )
            .border(0.8.dp, accent.copy(alpha = 0.42f), shape),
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
 * Maps explicit Room FileLifecycleStage values to high-contrast neon-pastel Liquid Glass accents.
 */
fun stageAccentColor(stage: com.example.data.FileLifecycleStage): Color = when (stage) {
    com.example.data.FileLifecycleStage.DOWNLOADING -> GlassCyan
    com.example.data.FileLifecycleStage.DOWNLOAD_COMPLETE -> com.example.ui.theme.GlassEmerald
    com.example.data.FileLifecycleStage.UPLOAD_QUEUED -> com.example.ui.theme.GlassAmber
    com.example.data.FileLifecycleStage.UPLOADING -> GlassMagenta
    com.example.data.FileLifecycleStage.REMOTE_VERIFICATION -> GlassViolet
    com.example.data.FileLifecycleStage.REMOTE_VERIFIED,
    com.example.data.FileLifecycleStage.COMPLETED -> com.example.ui.theme.GlassEmerald
    com.example.data.FileLifecycleStage.LOCAL_DELETE_PENDING -> com.example.ui.theme.GlassAmber
    com.example.data.FileLifecycleStage.FAILED,
    com.example.data.FileLifecycleStage.REMOTE_CONFLICT -> com.example.ui.theme.GlassRose
    com.example.data.FileLifecycleStage.DISCOVERED -> GlassTextSecondary
}

/**
 * Compact lightweight Liquid Glass Active Task Banner (Android 11 safe — no RenderEffect blur).
 * Shows active torrent, active filename, real lifecycle stage, current file progress, and overall torrent progress.
 */
@Composable
fun ActiveTaskBanner(
    summary: com.example.data.DashboardProgressSummary,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (!summary.hasActiveTask) return
    val stageColor = stageAccentColor(summary.activeStage)
    val filePct = (summary.activeFileProgress.coerceIn(0f, 1f) * 100f).toInt()
    val overallPct = (summary.activeTorrentOverallProgress.coerceIn(0f, 1f) * 100f).toInt()
    LiquidGlassCard(
        cornerRadius = 18.dp,
        tintAlpha = 0.68f,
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
                    color = GlassTextPrimary,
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
                        color = GlassTextSecondary,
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
                endColor = GlassViolet
            )
        }
    }
}

