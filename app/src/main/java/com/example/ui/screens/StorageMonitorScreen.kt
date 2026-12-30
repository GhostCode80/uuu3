package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.AppPreferences
import com.example.data.TorrentEntity
import com.example.data.TorrentState
import com.example.diagnostics.AppEventLogger
import com.example.diagnostics.EventCategory
import com.example.torrent.SandboxLimitMode
import com.example.torrent.SandboxPressureLevel
import com.example.torrent.SandboxStoragePolicy
import com.example.torrent.SandboxStorageSnapshot
import com.example.torrent.TorrentEngineProfile
import com.example.ui.components.GlassIconSquircle
import com.example.ui.components.LiquidGlassCard
import com.example.ui.components.PillBadge
import com.example.ui.components.SectionHeader
import com.example.ui.components.formatRelativeDate
import com.example.ui.theme.AirAmber
import com.example.ui.theme.AirRed
import com.example.ui.theme.AirTeal
import com.example.ui.theme.LocalLiquidGlassPalette

/**
 * Dedicated live Storage monitoring tab.
 *
 * Strictly separates **read-only live monitoring** from **configuration** (which lives
 * exclusively under Settings → Storage Management to prevent duplicate or conflicting controls).
 */
@Composable
fun StorageMonitorScreen(
    prefs: AppPreferences,
    torrents: List<TorrentEntity>,
    activeEngineProfile: TorrentEngineProfile,
    snapshot: SandboxStorageSnapshot,
    freeInternalBytes: Long,
    safStagingSnapshot: com.example.protocol.StagingCapacitySnapshot = com.example.protocol.StagingCapacitySnapshot(),
    onOpenStorageSettings: () -> Unit,
    onOpenNotifications: () -> Unit,
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    if (onBack != null) {
        BackHandler(onBack = onBack)
    }
    val glass = LocalLiquidGlassPalette.current
    val events by AppEventLogger.events.collectAsStateWithLifecycle()

    val storageEvents = remember(events) {
        events.filter {
            it.category == EventCategory.STORAGE || it.category == EventCategory.SANDBOX_PRESSURE
        }.take(12)
    }

    val pausedCapTorrents = remember(torrents) {
        torrents.filter { it.stateEnum == TorrentState.PAUSED_CAP }
    }
    val hasActivePausedCap = pausedCapTorrents.isNotEmpty() || snapshot.pressureLevel == SandboxPressureLevel.CRITICAL

    val statusColor = when {
        snapshot.pressureLevel == SandboxPressureLevel.CRITICAL || !snapshot.isConfiguredLimitPhysicallySafe -> AirRed
        snapshot.pressureLevel == SandboxPressureLevel.HIGH || hasActivePausedCap -> AirAmber
        snapshot.pressureLevel == SandboxPressureLevel.ELEVATED -> AirAmber
        else -> AirTeal
    }
    val safetyBadgeText = when {
        snapshot.pressureLevel == SandboxPressureLevel.CRITICAL -> "CRITICAL"
        !snapshot.isConfiguredLimitPhysicallySafe -> "CONSTRAINED"
        else -> "PHYSICALLY SAFE"
    }

    val configuredHeadroomText = if (prefs.safeHeadroomMb <= 0) {
        "Default (${SandboxStoragePolicy.formatGbTrim(snapshot.mandatorySafetyFloorBytes)})"
    } else {
        SandboxStoragePolicy.formatGbTrim(prefs.safeHeadroomMb.toLong() * SandboxStoragePolicy.MIB)
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 112.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Top bar
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        if (onBack != null) {
                            IconButton(
                                onClick = onBack,
                                modifier = Modifier.testTag("storage_monitor_back_button")
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = "Back to Settings",
                                    tint = glass.textPrimary
                                )
                            }
                        } else {
                            GlassIconSquircle(Icons.Filled.Storage, glass.accentCyan, size = 44.dp, iconSize = 22.dp)
                        }
                        Column {
                            Text(
                                text = "Storage Monitor",
                                style = MaterialTheme.typography.headlineSmall,
                                color = glass.textPrimary,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "Live sandbox telemetry & safety status",
                                style = MaterialTheme.typography.bodySmall,
                                color = glass.textSecondary
                            )
                        }
                    }
                    IconButton(
                        onClick = onOpenNotifications,
                        modifier = Modifier.testTag("storage_notifications_button")
                    ) {
                        Icon(Icons.Filled.Notifications, contentDescription = "Notifications", tint = glass.textPrimary)
                    }
                }
            }

            // Live Sandbox Overview Card
            item {
                LiquidGlassCard(
                    accentGlow = statusColor,
                    modifier = Modifier.fillMaxWidth().testTag("storage_live_hero_card")
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column {
                                Text(
                                    text = "LIVE SANDBOX USAGE",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = glass.textSecondary
                                )
                                Text(
                                    text = "${SandboxStoragePolicy.formatGb(snapshot.currentSandboxUsageBytes)} / ${SandboxStoragePolicy.formatGb(snapshot.effectiveLimitBytes)}",
                                    style = MaterialTheme.typography.titleLarge,
                                    color = glass.textPrimary,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            PillBadge(
                                text = safetyBadgeText,
                                containerColor = statusColor.copy(alpha = 0.18f),
                                contentColor = statusColor
                            )
                        }

                        LinearProgressIndicator(
                            progress = { snapshot.utilizationRatio.coerceIn(0f, 1f) },
                            color = statusColor,
                            trackColor = glass.trackBg,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(10.dp)
                                .clip(RoundedCornerShape(8.dp))
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            MetricMini(
                                label = "Remaining Capacity",
                                value = SandboxStoragePolicy.formatGb(snapshot.remainingSandboxCapacityBytes),
                                color = glass.accentCyan
                            )
                            MetricMini(
                                label = "Phone Free",
                                value = SandboxStoragePolicy.formatGb(
                                    if (snapshot.availablePhysicalStorageBytes > 0L) snapshot.availablePhysicalStorageBytes
                                    else freeInternalBytes
                                ),
                                color = glass.textPrimary
                            )
                            MetricMini(
                                label = "Utilization",
                                value = "${(snapshot.utilizationRatio * 100f).toInt()}%",
                                color = statusColor
                            )
                        }

                        if (snapshot.explanation.isNotBlank()) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = statusColor.copy(alpha = 0.10f),
                                border = BorderStroke(1.dp, statusColor.copy(alpha = 0.30f)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = snapshot.explanation,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = glass.textPrimary,
                                    modifier = Modifier.padding(10.dp)
                                )
                            }
                        }
                    }
                }
            }

            // Configured vs Dynamically Calculated Live Values
            item {
                LiquidGlassCard(
                    accentGlow = glass.accentSky,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "Configured vs Live Values",
                            style = MaterialTheme.typography.titleMedium,
                            color = glass.textPrimary
                        )
                        ComparisonRow(
                            label = "Allocation Mode",
                            badge = "CONFIGURED",
                            value = if (prefs.sandboxLimitModeEnum == SandboxLimitMode.MANUAL) "Fixed Manual" else "Automatic"
                        )
                        ComparisonRow(
                            label = "User-Configured Allocation",
                            badge = "CONFIGURED",
                            value = SandboxStoragePolicy.formatGbTrim(snapshot.configuredLimitBytes)
                        )
                        ComparisonRow(
                            label = "Current Effective Allocation",
                            badge = "LIVE",
                            value = SandboxStoragePolicy.formatGb(snapshot.effectiveLimitBytes),
                            highlightColor = if (snapshot.cappedByPhysicalStorage) AirAmber else glass.accentCyan
                        )
                        ComparisonRow(
                            label = "Configured Safe Headroom",
                            badge = "CONFIGURED",
                            value = configuredHeadroomText
                        )
                        ComparisonRow(
                            label = "Effective Protected Reserve",
                            badge = "LIVE",
                            value = SandboxStoragePolicy.formatGb(snapshot.protectedReserveBytes),
                            highlightColor = if (snapshot.protectedReserveBytes > snapshot.mandatorySafetyFloorBytes) glass.accentCyan else glass.textPrimary
                        )
                        ComparisonRow(
                            label = "Mandatory Safety Floor",
                            badge = "SYSTEM",
                            value = SandboxStoragePolicy.formatGbTrim(snapshot.mandatorySafetyFloorBytes)
                        )
                        Button(
                            onClick = onOpenStorageSettings,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth().padding(top = 4.dp).testTag("open_storage_management_button")
                        ) {
                            Icon(Icons.Filled.Settings, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Configure in Storage Management")
                        }
                    }
                }
            }

            // Independent SAF Non-Seekable Upload Staging Card
            item {
                val stUsed = safStagingSnapshot.usageBytes
                val stBudget = safStagingSnapshot.budgetBytes.coerceAtLeast(com.example.protocol.NonSeekableSafStager.DEFAULT_MAX_TOTAL_STAGING_BYTES)
                val stRatio = ((stUsed + safStagingSnapshot.unwrittenReservedBytes).toDouble() / stBudget.toDouble()).toFloat().coerceIn(0f, 1f)
                val stColor = when {
                    stRatio >= 0.9f -> AirRed
                    stRatio >= 0.7f -> AirAmber
                    else -> glass.accentViolet
                }
                LiquidGlassCard(
                    accentGlow = stColor,
                    modifier = Modifier.fillMaxWidth().testTag("saf_staging_monitor_card")
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column {
                                Text(
                                    text = "SAF STAGING STORAGE",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = glass.textSecondary
                                )
                                Text(
                                    text = "${com.example.protocol.SkipProgressGuard.formatStorageMb(stUsed)} / ${com.example.protocol.SkipProgressGuard.formatStorageMb(stBudget)}",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = glass.textPrimary,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            PillBadge(
                                text = "SEPARATE",
                                containerColor = glass.accentViolet.copy(alpha = 0.16f),
                                contentColor = glass.accentViolet
                            )
                        }
                        LinearProgressIndicator(
                            progress = { stRatio },
                            color = stColor,
                            trackColor = glass.trackBg,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                                .clip(RoundedCornerShape(8.dp))
                        )
                        ComparisonRow(
                            label = "Active Reserved / Peak",
                            badge = "LIVE",
                            value = "${com.example.protocol.SkipProgressGuard.formatStorageMb(safStagingSnapshot.reservedBytes)} / ${com.example.protocol.SkipProgressGuard.formatStorageMb(safStagingSnapshot.peakReservedBytes)}"
                        )
                        ComparisonRow(
                            label = "Mandatory Safety Reserve",
                            badge = "SYSTEM",
                            value = com.example.protocol.SkipProgressGuard.formatStorageMb(safStagingSnapshot.reserveBytes)
                        )
                        Text(
                            text = "Persistent staging in filesDir/saf_upload_stage for non-seekable SAF files. Independent of the Torrent Sandbox limit; never uses cacheDir.",
                            style = MaterialTheme.typography.labelSmall,
                            color = glass.textSecondary
                        )
                    }
                }
            }

            // Adaptive Scheduler & PAUSED_CAP Status
            item {
                LiquidGlassCard(
                    accentGlow = if (hasActivePausedCap) AirAmber else glass.accentEmerald,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Scheduler & Cap Guard",
                                style = MaterialTheme.typography.titleMedium,
                                color = glass.textPrimary
                            )
                            PillBadge(
                                text = snapshot.pressureLevel.label.uppercase(),
                                containerColor = statusColor.copy(alpha = 0.16f),
                                contentColor = statusColor
                            )
                        }
                        ComparisonRow(
                            label = "Active Torrent Profile",
                            badge = "LIVE",
                            value = activeEngineProfile.label
                        )
                        ComparisonRow(
                            label = "Pause / Resume Threshold",
                            badge = "LIVE",
                            value = "${SandboxStoragePolicy.formatGbTrim(snapshot.pauseThresholdBytes)} / ${SandboxStoragePolicy.formatGbTrim(snapshot.resumeThresholdBytes)}"
                        )
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = (if (hasActivePausedCap) AirAmber else AirTeal).copy(alpha = 0.12f),
                            border = BorderStroke(1.dp, (if (hasActivePausedCap) AirAmber else AirTeal).copy(alpha = 0.35f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = if (hasActivePausedCap) Icons.Filled.PauseCircle else Icons.Filled.CheckCircle,
                                    contentDescription = null,
                                    tint = if (hasActivePausedCap) AirAmber else AirTeal
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = if (pausedCapTorrents.isNotEmpty()) {
                                            "PAUSED_CAP Active (${pausedCapTorrents.size} torrent(s))"
                                        } else if (snapshot.pressureLevel == SandboxPressureLevel.CRITICAL) {
                                            "PAUSED_CAP Guard Triggered"
                                        } else {
                                            "PAUSED_CAP Inactive — Healthy Headroom"
                                        },
                                        style = MaterialTheme.typography.titleSmall,
                                        color = if (hasActivePausedCap) AirAmber else AirTeal
                                    )
                                    Text(
                                        text = when {
                                            !snapshot.isConfiguredLimitPhysicallySafe -> "Phone free storage temporarily limits allocation to protect Safe Headroom."
                                            pausedCapTorrents.isNotEmpty() -> "Waiting for verified cloud uploads & safe cleanup to reclaim buffer space."
                                            else -> "Shared torrent_sandbox has headroom for active downloads and uploads."
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = glass.textSecondary
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Recent Storage Events
            item {
                SectionHeader(
                    title = "RECENT STORAGE EVENTS",
                    trailing = "${storageEvents.size} EVENTS"
                )
            }
            if (storageEvents.isEmpty()) {
                item {
                    LiquidGlassCard(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = AirTeal)
                            Text(
                                text = "No recent storage pressure or cap warnings recorded.",
                                style = MaterialTheme.typography.bodySmall,
                                color = glass.textSecondary
                            )
                        }
                    }
                }
            } else {
                items(storageEvents, key = { "st_ev_${it.id}" }) { event ->
                    LiquidGlassCard(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Filled.WarningAmber,
                                contentDescription = null,
                                tint = AirAmber,
                                modifier = Modifier.size(18.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = event.message,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = glass.textPrimary
                                )
                                Text(
                                    text = "${event.category.name} • ${formatRelativeDate(event.timestampMs)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = glass.textSecondary
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MetricMini(
    label: String,
    value: String,
    color: androidx.compose.ui.graphics.Color
) {
    val glass = LocalLiquidGlassPalette.current
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(text = label, style = MaterialTheme.typography.labelSmall, color = glass.textSecondary)
        Text(text = value, style = MaterialTheme.typography.titleSmall, color = color, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun ComparisonRow(
    label: String,
    badge: String,
    value: String,
    highlightColor: androidx.compose.ui.graphics.Color? = null
) {
    val glass = LocalLiquidGlassPalette.current
    val badgeColor = when (badge) {
        "CONFIGURED" -> glass.accentSky
        "LIVE" -> glass.accentCyan
        else -> glass.textSecondary
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.weight(1f)
        ) {
            Text(text = label, style = MaterialTheme.typography.bodySmall, color = glass.textPrimary)
            PillBadge(
                text = badge,
                containerColor = badgeColor.copy(alpha = 0.14f),
                contentColor = badgeColor
            )
        }
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            color = highlightColor ?: glass.textPrimary,
            fontWeight = FontWeight.SemiBold
        )
    }
}
