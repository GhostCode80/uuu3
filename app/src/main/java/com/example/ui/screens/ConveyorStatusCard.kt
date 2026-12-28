package com.example.ui.screens

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.torrent.TorrentCloudService
import com.example.ui.components.GlassBadge
import com.example.ui.components.GlassCard
import com.example.ui.components.GlowingProgressBar
import com.example.ui.components.HelpTopic
import com.example.ui.components.InfoIconButton
import com.example.ui.components.formatSpeed
import com.example.ui.theme.LocalLiquidGlassPalette
import com.example.workers.UploadSchedulerState
import java.util.Locale

@Composable
fun ConveyorStatusBanner(
    status: TorrentCloudService.ConveyorStatus,
    uploadSchedulerState: UploadSchedulerState = UploadSchedulerState(),
    modifier: Modifier = Modifier
) {
    val glass = LocalLiquidGlassPalette.current
    val capBytes = status.sandboxCapBytes.coerceAtLeast(1L)
    val rawRatio = (status.sandboxUsedBytes.toFloat() / capBytes.toFloat()).coerceIn(0f, 1f)
    val animatedRatio by animateFloatAsState(targetValue = rawRatio, label = "sandbox_meter")
    val meterColor = when {
        rawRatio >= 0.85f -> glass.accentRose
        rawRatio >= 0.50f -> glass.accentAmber
        else -> glass.accentEmerald
    }
    val isWaitingForBuffer = status.modeLabel == TorrentCloudService.STATUS_WAITING_FOR_UPLOAD_BUFFER
    val modeColor = when {
        status.ramGuardActive || isWaitingForBuffer || status.modeLabel.contains("DRAIN", ignoreCase = true) -> glass.accentRose
        status.modeLabel.startsWith("1") -> glass.accentAmber
        else -> glass.accentEmerald
    }
    val usedGb = status.sandboxUsedBytes / (1024f * 1024f * 1024f)
    val capGb = capBytes / (1024f * 1024f * 1024f)

    GlassCard(
        cornerRadius = 20.dp,
        accentGlow = modeColor,
        modifier = modifier
            .fillMaxWidth()
            .testTag("conveyor_status_banner")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "Conveyor Status",
                        style = MaterialTheme.typography.titleSmall,
                        color = glass.textPrimary,
                        fontWeight = FontWeight.SemiBold
                    )
                    InfoIconButton(topic = HelpTopic.CONVEYOR_BANNER)
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (status.uplinkGuardActive) {
                        GlassBadge("UPLINK GUARD", glass.accentAmber)
                    }
                    if (status.ramGuardActive) {
                        GlassBadge("RAM GUARD", glass.accentRose)
                    }
                    GlassBadge("UL ${uploadSchedulerState.activeCount}/${uploadSchedulerState.effectiveMaxConcurrency}", glass.accentEmerald)
                    if (uploadSchedulerState.isThrottled) {
                        GlassBadge("THROTTLED", glass.accentAmber)
                    }
                    GlassBadge(
                        if (isWaitingForBuffer) "BUFFER WAIT" else status.modeLabel,
                        modeColor
                    )
                }
            }

            // Row 1: Active Download
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Download,
                    contentDescription = "Active download",
                    tint = glass.accentCyan,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = when {
                        isWaitingForBuffer -> TorrentCloudService.STATUS_WAITING_FOR_UPLOAD_BUFFER
                        status.activeDownloadName.isNotBlank() -> status.activeDownloadName
                        else -> "Idle — waiting for torrent file"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isWaitingForBuffer) glass.accentRose else glass.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (!isWaitingForBuffer && status.activeDownloadName.isNotBlank()) {
                    Text(
                        text = "${formatSpeed(status.activeDownloadSpeedBps)} • ETA ${formatConveyorEta(status.activeDownloadEtaSeconds)}",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = glass.accentCyan
                    )
                }
            }

            // Row 2: Active Cloud Uploads
            if (uploadSchedulerState.activeSlots.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    uploadSchedulerState.activeSlots.forEach { slot ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.CloudUpload,
                                contentDescription = "Active cloud upload slot",
                                tint = glass.accentMagenta,
                                modifier = Modifier.size(16.dp)
                            )
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = slot.fileName,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = glass.textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                GlowingProgressBar(
                                    progress = slot.progressFraction,
                                    height = 4.dp,
                                    startColor = glass.accentViolet,
                                    endColor = glass.accentMagenta
                                )
                            }
                            Text(
                                text = "${formatSpeed(slot.speedBps)} • ${(slot.progressFraction * 100f).toInt()}%",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = glass.accentMagenta
                            )
                        }
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.CloudUpload,
                        contentDescription = "Active cloud upload",
                        tint = glass.accentEmerald,
                        modifier = Modifier.size(18.dp)
                    )
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = if (status.activeUploadName.isNotBlank()) status.activeUploadName else "Cloud uploader idle",
                                style = MaterialTheme.typography.bodySmall,
                                color = glass.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            if (status.activeUploadName.isNotBlank() && status.activeUploadResumed) {
                                GlassBadge("RESUMED", glass.accentAmber)
                            }
                        }
                        if (status.activeUploadName.isNotBlank()) {
                            GlowingProgressBar(
                                progress = status.activeUploadProgress.coerceIn(0f, 1f),
                                height = 4.dp,
                                startColor = glass.accentViolet,
                                endColor = glass.accentMagenta
                            )
                        }
                    }
                    if (status.activeUploadName.isNotBlank()) {
                        val pct = (status.activeUploadProgress.coerceIn(0f, 1f) * 100f).toInt()
                        Text(
                            text = "${formatSpeed(status.activeUploadSpeedBps)} • $pct%",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = glass.accentEmerald
                        )
                    }
                }
            }

            // Row 3: Sandbox Meter + Quarantined warning
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                GlowingProgressBar(
                    progress = animatedRatio.coerceAtLeast(0.01f),
                    height = 7.dp,
                    startColor = meterColor,
                    endColor = if (rawRatio >= 0.85f) glass.accentRose else glass.accentCyan
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Memory,
                            contentDescription = null,
                            tint = meterColor,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = String.format(
                                Locale.US,
                                "Sandbox %.2f / %.1f GB (%d%%)",
                                usedGb,
                                capGb,
                                (rawRatio * 100f).toInt()
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = meterColor,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    if (status.quarantinedCount > 0) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Filled.WarningAmber,
                                contentDescription = "Quarantined uploads",
                                tint = glass.accentRose,
                                modifier = Modifier.size(14.dp)
                            )
                            GlassBadge("${status.quarantinedCount} QUARANTINED", glass.accentRose)
                        }
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            val thresholdText = if (status.sandboxCapBytes == TorrentCloudService.LARGE_TORRENT_MAX_BUFFER_BYTES) {
                                "2 GB batch cap • Resume <1.6 GB"
                            } else {
                                "Pause 92% • Resume <80%"
                            }
                            Text(
                                text = thresholdText,
                                style = MaterialTheme.typography.labelSmall,
                                color = glass.textSecondary
                            )
                            InfoIconButton(topic = HelpTopic.UPLINK_GUARD)
                        }
                    }
                }
            }
        }
    }
}

private fun formatConveyorEta(seconds: Long): String = when {
    seconds < 0L -> "--"
    seconds < 60L -> "${seconds}s"
    seconds < 3600L -> "${seconds / 60}m ${seconds % 60}s"
    else -> "${seconds / 3600}h ${(seconds % 3600) / 60}m"
}
