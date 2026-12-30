package com.example.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.ui.theme.LocalLiquidGlassPalette
import com.example.workers.AutoSyncCoordinator
import com.example.workers.AutoSyncState
import kotlinx.coroutines.delay

/**
 * Prominent pill button displaying live Auto-Sync status and triggering immediate reconciliation.
 */
@Composable
fun SyncNowPillButton(
    syncState: AutoSyncState,
    onClick: () -> Unit,
    testTag: String,
    modifier: Modifier = Modifier
) {
    val glass = LocalLiquidGlassPalette.current
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(syncState.lastSyncedAtMs) {
        if (syncState.lastSyncedAtMs > 0L) {
            while (true) {
                nowMs = System.currentTimeMillis()
                delay(5_000L)
            }
        }
    }

    val rotation by if (syncState.isRunning) {
        val transition = rememberInfiniteTransition(label = "sync_now_spin")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 900, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "sync_angle"
        )
    } else {
        remember { mutableLongStateOf(0L) }.let {
            remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
        }
    }

    val subtitle = when {
        syncState.isRunning -> "Syncing…"
        syncState.lastSyncedAtMs > 0L -> {
            val sec = ((nowMs - syncState.lastSyncedAtMs) / 1000L).coerceAtLeast(0L)
            val ago = when {
                sec < 60L -> "${sec}s ago"
                sec < 3600L -> "${sec / 60L}m ago"
                else -> "${sec / 3600L}h ago"
            }
            "Synced $ago"
        }
        else -> AutoSyncCoordinator.formatIntervalBadge(syncState.intervalSeconds)
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = glass.accentCyan.copy(alpha = if (syncState.isRunning) 0.24f else 0.14f),
        border = BorderStroke(1.dp, glass.accentCyan.copy(alpha = if (syncState.isRunning) 0.65f else 0.40f)),
        modifier = modifier
            .heightIn(min = 48.dp)
            .clickable(enabled = !syncState.isRunning, onClick = onClick)
            .testTag(testTag)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.Sync,
                contentDescription = "Sync Now",
                tint = glass.accentCyan,
                modifier = Modifier
                    .size(18.dp)
                    .rotate(rotation)
            )
            Column {
                Text(
                    text = if (syncState.isRunning) "Syncing" else "Sync Now",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = glass.accentCyan,
                    maxLines = 1
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = glass.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
