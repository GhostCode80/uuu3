package com.example.ui.screens

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.torrent.TorrentCloudService
import com.example.ui.components.HelpTopic
import com.example.ui.components.InfoIconButton
import com.example.ui.components.PillBadge
import com.example.ui.components.formatSpeed
import com.example.ui.theme.AirAmber
import com.example.ui.theme.AirTeal
import com.example.workers.UploadSchedulerState
import java.util.Locale

@Composable
fun ConveyorStatusBanner(
    status: TorrentCloudService.ConveyorStatus,
    uploadSchedulerState: UploadSchedulerState = UploadSchedulerState(),
    modifier: Modifier = Modifier
) {
    val capBytes = status.sandboxCapBytes.coerceAtLeast(1L)
    val rawRatio = (status.sandboxUsedBytes.toFloat() / capBytes.toFloat()).coerceIn(0f, 1f)
    val animatedRatio by animateFloatAsState(targetValue = rawRatio, label = "sandbox_meter")
    val meterColor = when {
        rawRatio >= 0.85f -> MaterialTheme.colorScheme.error
        rawRatio >= 0.50f -> AirAmber
        else -> AirTeal
    }
    val isWaitingForBuffer = status.modeLabel == TorrentCloudService.STATUS_WAITING_FOR_UPLOAD_BUFFER
    val modeColor = when {
        status.ramGuardActive || isWaitingForBuffer || status.modeLabel.contains("DRAIN", ignoreCase = true) -> MaterialTheme.colorScheme.error
        status.modeLabel.startsWith("1") -> AirAmber
        else -> AirTeal
    }
    val usedGb = status.sandboxUsedBytes / (1024f * 1024f * 1024f)
    val capGb = capBytes / (1024f * 1024f * 1024f)

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, modeColor.copy(alpha = 0.45f)),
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
                        fontWeight = FontWeight.SemiBold
                    )
                    InfoIconButton(topic = HelpTopic.CONVEYOR_BANNER)
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (status.uplinkGuardActive) {
                        PillBadge(
                            text = "UPLINK GUARD",
                            containerColor = AirAmber.copy(alpha = 0.16f),
                            contentColor = AirAmber
                        )
                    }
                    if (status.ramGuardActive) {
                        PillBadge(
                            text = "RAM GUARD",
                            containerColor = MaterialTheme.colorScheme.error.copy(alpha = 0.16f),
                            contentColor = MaterialTheme.colorScheme.error
                        )
                    }
                    PillBadge(
                        text = "UL ${uploadSchedulerState.activeCount}/${uploadSchedulerState.effectiveMaxConcurrency}",
                        containerColor = AirTeal.copy(alpha = 0.16f),
                        contentColor = AirTeal
                    )
                    if (uploadSchedulerState.isThrottled) {
                        PillBadge(
                            text = "THROTTLED",
                            containerColor = AirAmber.copy(alpha = 0.18f),
                            contentColor = AirAmber
                        )
                    }
                    PillBadge(
                        text = if (isWaitingForBuffer) "BUFFER WAIT" else status.modeLabel,
                        containerColor = modeColor.copy(alpha = 0.16f),
                        contentColor = modeColor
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
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = when {
                        isWaitingForBuffer -> TorrentCloudService.STATUS_WAITING_FOR_UPLOAD_BUFFER
                        status.activeDownloadName.isNotBlank() -> status.activeDownloadName
                        else -> "Idle — waiting for torrent file"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isWaitingForBuffer) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (!isWaitingForBuffer && status.activeDownloadName.isNotBlank()) {
                    Text(
                        text = "${formatSpeed(status.activeDownloadSpeedBps)} • ETA ${formatConveyorEta(status.activeDownloadEtaSeconds)}",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }

            // Row 2: Active Cloud Uploads (concurrent slots)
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
                                tint = AirTeal,
                                modifier = Modifier.size(16.dp)
                            )
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = slot.fileName,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                LinearProgressIndicator(
                                    progress = { slot.progressFraction },
                                    color = AirTeal,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(4.dp)
                                        .clip(RoundedCornerShape(99.dp))
                                )
                            }
                            Text(
                                text = "${formatSpeed(slot.speedBps)} • ${(slot.progressFraction * 100f).toInt()}%",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = AirTeal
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
                        tint = AirTeal,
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
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            if (status.activeUploadName.isNotBlank() && status.activeUploadResumed) {
                                PillBadge(
                                    text = "RESUMED",
                                    containerColor = AirAmber.copy(alpha = 0.18f),
                                    contentColor = AirAmber
                                )
                            }
                        }
                        if (status.activeUploadName.isNotBlank()) {
                            LinearProgressIndicator(
                                progress = { status.activeUploadProgress.coerceIn(0f, 1f) },
                                color = AirTeal,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(4.dp)
                                    .clip(RoundedCornerShape(99.dp))
                            )
                        }
                    }
                    if (status.activeUploadName.isNotBlank()) {
                        val pct = (status.activeUploadProgress.coerceIn(0f, 1f) * 100f).toInt()
                        Text(
                            text = "${formatSpeed(status.activeUploadSpeedBps)} • $pct%",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = AirTeal
                        )
                    }
                }
            }

            // Row 3: Sandbox Meter + Quarantined warning
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(7.dp)
                        .clip(RoundedCornerShape(99.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(animatedRatio.coerceAtLeast(0.01f))
                            .height(7.dp)
                            .clip(RoundedCornerShape(99.dp))
                            .background(meterColor)
                    )
                }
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
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(14.dp)
                            )
                            PillBadge(
                                text = "${status.quarantinedCount} QUARANTINED",
                                containerColor = MaterialTheme.colorScheme.error.copy(alpha = 0.16f),
                                contentColor = MaterialTheme.colorScheme.error
                            )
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
                                color = MaterialTheme.colorScheme.onSurfaceVariant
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
    seconds < 0L -> "∞"
    seconds < 60L -> "${seconds}s"
    seconds < 3600L -> "${seconds / 60}m ${seconds % 60}s"
    else -> "${seconds / 3600}h ${(seconds % 3600) / 60}m"
}
