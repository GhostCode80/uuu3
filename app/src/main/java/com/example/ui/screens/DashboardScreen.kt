package com.example.ui.screens

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.data.DashboardProgressSummary
import com.example.data.DriveEntity
import com.example.data.DriveProtocol
import com.example.data.FileLifecycleStage
import com.example.data.TorrentEntity
import com.example.data.TorrentProgressMetrics
import com.example.data.TorrentState
import com.example.data.TransferEntity
import com.example.data.TransferStatus
import com.example.data.deduplicateTransfers
import com.example.torrent.ProfileSwitchState
import com.example.torrent.TorrentEngineProfile
import com.example.ui.components.ActiveTaskBanner
import com.example.ui.components.EngineProfileToggleBar
import com.example.ui.components.GlassBadge
import com.example.ui.components.GlassCard
import com.example.ui.components.GlassIconSquircle
import com.example.ui.components.GlowingProgressBar
import com.example.ui.components.formatBytes
import com.example.ui.theme.LocalLiquidGlassPalette
import com.example.workers.UploadSchedulerState
import java.util.Locale

@Composable
fun DashboardScreen(
    drives: List<DriveEntity>,
    torrents: List<TorrentEntity>,
    transfers: List<TransferEntity>,
    sandboxUsedBytes: Long,
    sandboxCapGb: Int,
    altLimitsActive: Boolean,
    maxDownloadKbps: Int,
    maxUploadKbps: Int,
    altDownloadKbps: Int,
    altUploadKbps: Int,
    onToggleAltMode: () -> Unit,
    onOpenSpeedSettings: () -> Unit,
    onGoToDownloads: () -> Unit,
    onGoToUploads: () -> Unit,
    onGoToDrives: () -> Unit,
    progressSummary: DashboardProgressSummary = DashboardProgressSummary(),
    progressByTorrentId: Map<String, TorrentProgressMetrics> = emptyMap(),
    freeInternalBytes: Long = 0L,
    uploadSchedulerState: UploadSchedulerState = UploadSchedulerState(),
    activeEngineProfile: TorrentEngineProfile = TorrentEngineProfile.SEQUENTIAL,
    profileSwitchState: ProfileSwitchState = ProfileSwitchState.Idle,
    onSwitchEngineProfile: (TorrentEngineProfile) -> Unit = {},
    sandboxStorageSnapshot: com.example.torrent.SandboxStorageSnapshot? = null,
    sandboxLimitMode: com.example.torrent.SandboxLimitMode = com.example.torrent.SandboxLimitMode.MANUAL,
    sandboxManualLimitMb: Int = sandboxCapGb * 1024,
    onApplySandboxStoragePolicy: (com.example.torrent.SandboxLimitMode, Int) -> Unit = { _, _ -> },
    configuredSafeHeadroomMb: Int = 0,
    onApplySafeHeadroomMb: (Int) -> Unit = {},
    onClearSandboxTemp: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val glass = LocalLiquidGlassPalette.current
    val activeTorrents = remember(torrents) {
        torrents.filter {
            it.stateEnum !in listOf(TorrentState.COMPLETED) &&
                !(it.downloadToCloud && it.progress >= 0.999f && it.stateEnum == TorrentState.UPLOADING)
        }
    }
    val dedupedTransfers = remember(transfers) { deduplicateTransfers(transfers) }
    val activeUploads = remember(dedupedTransfers) {
        dedupedTransfers.filter { it.statusEnum == TransferStatus.RUNNING || it.statusEnum == TransferStatus.QUEUED }
    }

    val totalDlBps = remember(torrents) { torrents.sumOf { it.downloadSpeedBps } }
    val totalUlBps = remember(torrents, activeUploads, uploadSchedulerState.totalUploadSpeedBps) {
        val schedulerUl = uploadSchedulerState.totalUploadSpeedBps
        val transferUl = activeUploads.sumOf { it.speedBytesPerSec }
        torrents.sumOf { it.uploadSpeedBps } + maxOf(schedulerUl, transferUl)
    }

    val teraBoxDrive = remember(drives) {
        drives.firstOrNull { it.protocolEnum == DriveProtocol.TERABOX }
    }
    val cloudUsed = teraBoxDrive?.usedSpaceBytes?.takeIf { it >= 0L } ?: 0L
    val cloudTotal = teraBoxDrive?.totalSpaceBytes?.takeIf { it > 0L } ?: 0L
    val cloudProgress = if (cloudTotal > 0L) (cloudUsed.toFloat() / cloudTotal.toFloat()).coerceIn(0f, 1f) else 0f

    val sandboxCapBytes = remember(sandboxCapGb) { sandboxCapGb.coerceAtLeast(1) * 1024L * 1024L * 1024L }
    val localProgress = (sandboxUsedBytes.toFloat() / sandboxCapBytes.toFloat()).coerceIn(0f, 1f)

    val activeDlCap = if (altLimitsActive) altDownloadKbps else maxDownloadKbps
    val activeUlCap = if (altLimitsActive) altUploadKbps else maxUploadKbps

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 112.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Water Drive Live Hero Banner + Turtle Mode Quick Toggle
        item(key = "water_drive_hero_banner") {
            WaterDriveHeroBanner(
                altLimitsActive = altLimitsActive,
                totalDlBps = totalDlBps,
                totalUlBps = totalUlBps,
                activeTorrentsCount = activeTorrents.size,
                onToggleAltMode = onToggleAltMode
            )
        }

        // Dual Torrent Engine Profile Switcher (live, zero-interruption)
        item(key = "dashboard_engine_profile_toggle") {
            EngineProfileToggleBar(
                activeProfile = activeEngineProfile,
                switchState = profileSwitchState,
                onSelectProfile = onSwitchEngineProfile,
                showDescription = true
            )
        }

        // Active Task Banner
        if (progressSummary.hasActiveTask) {
            item(key = "active_task_banner") {
                ActiveTaskBanner(
                    summary = progressSummary,
                    onClick = onGoToDownloads
                )
            }
        }

        // Persistent Overall Pipeline Progress (backed strictly by Room records)
        if (progressSummary.totalFiles > 0) {
            item(key = "overall_pipeline_progress") {
                GlassCard(
                    accentGlow = glass.accentCyan,
                    modifier = Modifier.fillMaxWidth().testTag("dashboard_pipeline_card")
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
                            Text(
                                text = "Pipeline Progress",
                                color = glass.textPrimary,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            GlassBadge(
                                text = "${progressSummary.uploadedFiles}/${progressSummary.totalFiles} Verified",
                                accent = if (progressSummary.failedFiles + progressSummary.conflictFiles > 0) glass.accentRose else glass.accentEmerald
                            )
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(
                                    text = "Downloaded (${progressSummary.downloadedFiles}/${progressSummary.totalFiles})",
                                    color = glass.textSecondary,
                                    fontSize = 11.sp
                                )
                                Text(
                                    text = "${String.format(Locale.US, "%.1f", progressSummary.dlBytePercent)}% • ${formatBytes(progressSummary.downloadedBytes)} / ${formatBytes(progressSummary.totalBytes)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = glass.accentCyan,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            GlowingProgressBar(
                                progress = progressSummary.dlByteFraction,
                                height = 6.dp,
                                startColor = glass.accentCyan,
                                endColor = glass.accentViolet
                            )
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(
                                    text = "Uploaded & Verified (${progressSummary.uploadedFiles}/${progressSummary.totalFiles})",
                                    color = glass.textSecondary,
                                    fontSize = 11.sp
                                )
                                Text(
                                    text = "${String.format(Locale.US, "%.1f", progressSummary.ulBytePercent)}% • ${formatBytes(progressSummary.uploadedBytes)} / ${formatBytes(progressSummary.totalBytes)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = glass.accentMagenta,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            GlowingProgressBar(
                                progress = progressSummary.ulByteFraction,
                                height = 6.dp,
                                startColor = glass.accentViolet,
                                endColor = glass.accentMagenta
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            GlassBadge(
                                "Uploading ${uploadSchedulerState.activeCount} / ${uploadSchedulerState.effectiveMaxConcurrency} slots",
                                if (uploadSchedulerState.activeCount > 0) glass.accentMagenta else glass.textSecondary
                            )
                            val waiting = maxOf(uploadSchedulerState.waitingCount, progressSummary.waitingUploadCount)
                            GlassBadge("Waiting: $waiting", glass.accentAmber)
                            GlassBadge("Uploaded: ${progressSummary.uploadedFiles}", glass.accentEmerald)
                        }
                        if (progressSummary.failedFiles + progressSummary.conflictFiles > 0) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                if (progressSummary.failedFiles > 0) {
                                    GlassBadge("Failed ${progressSummary.failedFiles}", glass.accentRose)
                                }
                                if (progressSummary.conflictFiles > 0) {
                                    GlassBadge("Conflict ${progressSummary.conflictFiles}", glass.accentRose)
                                }
                            }
                        }
                        if (uploadSchedulerState.isThrottled) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(glass.accentAmber.copy(alpha = 0.14f))
                                    .border(0.7.dp, glass.accentAmber.copy(alpha = 0.40f), RoundedCornerShape(10.dp))
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.WarningAmber,
                                    contentDescription = "Adaptive throttle active",
                                    tint = glass.accentAmber,
                                    modifier = Modifier.size(15.dp)
                                )
                                Text(
                                    text = uploadSchedulerState.throttleReason.label,
                                    color = glass.accentAmber,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }

        // 2x2 Hero Metric Cards
        item {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    HeroMetricCard(
                        title = "Download Speed",
                        value = "${formatBytes(totalDlBps)}/s",
                        subtitle = if (activeDlCap > 0) "Cap: $activeDlCap KiB/s" else "Unlimited",
                        icon = Icons.Outlined.Download,
                        accent = glass.accentCyan,
                        onClick = onOpenSpeedSettings,
                        modifier = Modifier.weight(1f).testTag("hero_dl_card")
                    )
                    HeroMetricCard(
                        title = "Upload Speed",
                        value = "${formatBytes(totalUlBps)}/s",
                        subtitle = if (activeUlCap > 0) "Cap: $activeUlCap KiB/s" else "Unlimited",
                        icon = Icons.Outlined.Upload,
                        accent = glass.accentMagenta,
                        onClick = onOpenSpeedSettings,
                        modifier = Modifier.weight(1f).testTag("hero_ul_card")
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    val freeNote = if (freeInternalBytes > 0L) " • ${formatBytes(freeInternalBytes)} free" else ""
                    val configuredBytes = sandboxStorageSnapshot?.configuredLimitBytes ?: sandboxCapBytes
                    val storageSubtitle = if (sandboxStorageSnapshot != null && sandboxStorageSnapshot.cappedByPhysicalStorage) {
                        "of ${formatBytes(configuredBytes)} (safe: ${formatBytes(sandboxStorageSnapshot.effectiveLimitBytes)})"
                    } else {
                        "of ${formatBytes(configuredBytes)}$freeNote"
                    }
                    HeroMetricCard(
                        title = "Local Storage",
                        value = formatBytes(sandboxUsedBytes),
                        subtitle = storageSubtitle,
                        icon = Icons.Outlined.Storage,
                        accent = glass.accentEmerald,
                        progress = sandboxStorageSnapshot?.utilizationRatio ?: localProgress,
                        progressStart = glass.accentEmerald,
                        progressEnd = glass.accentCyan,
                        onClick = onGoToDrives,
                        modifier = Modifier.weight(1f).testTag("hero_local_card")
                    )
                    HeroMetricCard(
                        title = "TeraBox Quota",
                        value = if (cloudTotal > 0L) formatBytes(cloudUsed) else "Tap to sync",
                        subtitle = if (cloudTotal > 0L) "of ${formatBytes(cloudTotal)}" else (teraBoxDrive?.name ?: "No cloud drive"),
                        icon = Icons.Outlined.CloudUpload,
                        accent = glass.accentViolet,
                        progress = if (cloudTotal > 0L) cloudProgress else null,
                        progressStart = glass.accentCyan,
                        progressEnd = glass.accentViolet,
                        onClick = onGoToDrives,
                        modifier = Modifier.weight(1f).testTag("hero_cloud_card")
                    )
                }
            }
        }

        // Liquid Glass Sandbox Storage Controller
        if (sandboxStorageSnapshot != null) {
            item {
                com.example.ui.components.SandboxStorageControllerCard(
                    snapshot = sandboxStorageSnapshot,
                    configuredMode = sandboxLimitMode,
                    configuredManualLimitMb = sandboxManualLimitMb,
                    onApply = onApplySandboxStoragePolicy,
                    configuredSafeHeadroomMb = configuredSafeHeadroomMb,
                    onApplySafeHeadroomMb = onApplySafeHeadroomMb,
                    onClearSandboxTemp = onClearSandboxTemp,
                    tagPrefix = "dashboard_sandbox_ctrl"
                )
            }
        }

        // Active Downloads Preview
        item {
            GlassCard(
                onClick = onGoToDownloads,
                accentGlow = glass.accentCyan,
                modifier = Modifier.fillMaxWidth().testTag("dashboard_downloads_card")
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            GlassIconSquircle(Icons.Outlined.Download, glass.accentCyan, size = 36.dp, iconSize = 18.dp)
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text("Active Downloads", color = glass.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                                Text("${activeTorrents.size} in queue", color = glass.textSecondary, fontSize = 11.sp)
                            }
                        }
                        GlassBadge(if (activeTorrents.isEmpty()) "Idle" else "View All", glass.accentCyan)
                    }
                    if (activeTorrents.isEmpty()) {
                        Text(
                            "No active torrent downloads. Tap to add a magnet or .torrent file.",
                            color = glass.textSecondary,
                            fontSize = 12.sp
                        )
                    } else {
                        activeTorrents.take(3).forEach { t ->
                            val m = progressByTorrentId[t.id]
                            val dlFrac = m?.dlByteFraction ?: t.progress
                            val ulFrac = m?.ulByteFraction ?: 0f
                            val liveDlName = m?.liveDownloadingFileName.orEmpty()
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        t.name,
                                        color = glass.textPrimary,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        if (t.downloadToCloud && m != null) {
                                            "↓${(dlFrac * 100).toInt()}% ↑${(ulFrac * 100).toInt()}%"
                                        } else {
                                            "${(dlFrac * 100).toInt()}%"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = glass.accentCyan,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                                if (liveDlName.isNotBlank()) {
                                    Text(
                                        text = "Downloading: $liveDlName (${((m?.liveDownloadingProgress ?: 0f) * 100f).toInt()}%)",
                                        color = glass.textSecondary,
                                        fontSize = 10.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                GlowingProgressBar(dlFrac, height = 5.dp, startColor = glass.accentCyan, endColor = glass.accentViolet)
                                if (t.downloadToCloud) {
                                    GlowingProgressBar(ulFrac, height = 4.dp, startColor = glass.accentViolet, endColor = glass.accentMagenta)
                                }
                            }
                        }
                    }
                }
            }
        }

        // Active Cloud Uploads Preview
        item {
            val activeSlots = uploadSchedulerState.activeSlots
            val waitingSlots = maxOf(uploadSchedulerState.waitingCount, progressSummary.waitingUploadCount)
            GlassCard(
                onClick = onGoToUploads,
                accentGlow = glass.accentViolet,
                modifier = Modifier.fillMaxWidth().testTag("dashboard_uploads_card")
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            GlassIconSquircle(Icons.Outlined.SwapVert, glass.accentViolet, size = 36.dp, iconSize = 18.dp)
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text("Cloud Uploads", color = glass.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                                Text(
                                    "Uploading ${activeSlots.size} / ${uploadSchedulerState.effectiveMaxConcurrency} slots • Waiting: $waitingSlots",
                                    color = glass.textSecondary,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        GlassBadge(
                            if (activeSlots.isNotEmpty() || activeUploads.isNotEmpty()) "Uploading" else "Idle",
                            if (activeSlots.isNotEmpty() || activeUploads.isNotEmpty()) glass.accentMagenta else glass.accentEmerald
                        )
                    }
                    if (activeSlots.isNotEmpty()) {
                        activeSlots.forEach { slot ->
                            val stageLabel = when (slot.stage) {
                                FileLifecycleStage.REMOTE_VERIFICATION -> "Verifying"
                                FileLifecycleStage.UPLOADING -> "Uploading"
                                else -> "Waiting"
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = slot.fileName,
                                        color = glass.textPrimary,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = "$stageLabel • ${(slot.progressFraction * 100f).toInt()}%",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (stageLabel == "Verifying") glass.accentEmerald else glass.accentMagenta,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                                GlowingProgressBar(
                                    progress = slot.progressFraction,
                                    height = 5.dp,
                                    startColor = if (stageLabel == "Verifying") glass.accentEmerald else glass.accentViolet,
                                    endColor = if (stageLabel == "Verifying") glass.accentCyan else glass.accentMagenta
                                )
                            }
                        }
                    } else if (activeUploads.isEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.VerifiedUser, contentDescription = null, tint = glass.accentEmerald, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                if (waitingSlots > 0) "Waiting for next upload slot ($waitingSlots queued)."
                                else "All queued cloud uploads verified and complete.",
                                color = glass.textSecondary,
                                fontSize = 12.sp
                            )
                        }
                    } else {
                        activeUploads.take(3).forEach { u ->
                            val stageLabel = if (u.statusEnum == TransferStatus.RUNNING) "Uploading" else "Waiting"
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        u.fileName,
                                        color = glass.textPrimary,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        "$stageLabel • ${(u.progressFraction * 100).toInt()}%",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = glass.accentMagenta,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                                GlowingProgressBar(u.progressFraction, height = 5.dp, startColor = glass.accentViolet, endColor = glass.accentMagenta)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HeroMetricCard(
    title: String,
    value: String,
    subtitle: String,
    icon: ImageVector,
    accent: Color,
    progress: Float? = null,
    progressStart: Color = accent,
    progressEnd: Color = LocalLiquidGlassPalette.current.accentViolet,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val glass = LocalLiquidGlassPalette.current
    GlassCard(
        accentGlow = accent,
        onClick = onClick,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    title,
                    color = glass.textSecondary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(6.dp))
                GlassIconSquircle(icon, accent, size = 30.dp, iconSize = 16.dp)
            }
            Text(
                text = value,
                color = glass.textPrimary,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (progress != null) {
                GlowingProgressBar(progress, height = 5.dp, startColor = progressStart, endColor = progressEnd)
            }
            Text(
                text = subtitle,
                color = glass.textSecondary,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun WaterDriveHeroBanner(
    altLimitsActive: Boolean,
    totalDlBps: Long,
    totalUlBps: Long,
    activeTorrentsCount: Int,
    onToggleAltMode: () -> Unit
) {
    val glass = LocalLiquidGlassPalette.current
    val pulseTransition = rememberInfiniteTransition(label = "live_dot_pulse")
    val dotAlpha by pulseTransition.animateFloat(
        initialValue = 0.45f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1100),
            repeatMode = RepeatMode.Reverse
        ),
        label = "live_dot_alpha"
    )
    val bannerShape = RoundedCornerShape(26.dp)
    val scrimStart = if (glass.isDark) Color(0xEC020E1D) else Color(0xEC04203B)
    val scrimMid = if (glass.isDark) Color(0xB8041C35) else Color(0xB8062D50)
    val scrimEnd = if (glass.isDark) Color(0x45041C35) else Color(0x45062D50)
    val heroTextPrimary = Color(0xFFF0FAFF)
    val heroTextSecondary = Color(0xFFB5DCF0)
    val liveAccent = if (altLimitsActive) glass.accentAmber else Color(0xFF22D3EE)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 132.dp)
            .clip(bannerShape)
            .border(
                width = 1.dp,
                brush = Brush.linearGradient(
                    listOf(
                        Color(0x9922D3EE),
                        Color(0x4D38BDF8),
                        Color(0x552DD4BF)
                    )
                ),
                shape = bannerShape
            )
    ) {
        Image(
            painter = painterResource(id = R.drawable.water_drive_hero_1798574924977),
            contentDescription = "Water Drive Live ocean wave banner",
            contentScale = ContentScale.Crop,
            modifier = Modifier.matchParentSize()
        )
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(
                    Brush.horizontalGradient(
                        0.0f to scrimStart,
                        0.62f to scrimMid,
                        1.0f to scrimEnd
                    )
                )
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(liveAccent.copy(alpha = 0.18f))
                                .border(0.8.dp, liveAccent.copy(alpha = 0.65f), RoundedCornerShape(50))
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(liveAccent.copy(alpha = dotAlpha))
                            )
                            Text(
                                text = "LIVE",
                                color = liveAccent,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.8.sp
                            )
                        }
                        if (activeTorrentsCount > 0) {
                            Text(
                                text = "$activeTorrentsCount flowing",
                                color = Color(0xFF99F6E4),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                    Text(
                        text = "Water Drive Live",
                        style = MaterialTheme.typography.headlineSmall,
                        color = heroTextPrimary,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (altLimitsActive) "Turtle Mode • Alt Speed Caps" else "Live Hydro Engine • Cloud Sync",
                        color = if (altLimitsActive) Color(0xFFFDE68A) else heroTextSecondary,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.width(8.dp))
                TurtleModeTogglePill(
                    active = altLimitsActive,
                    onClick = onToggleAltMode,
                    modifier = Modifier.testTag("dashboard_turtle_toggle")
                )
            }

            // Compact live flow speed chips
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                HeroSpeedChip(
                    icon = Icons.Outlined.Download,
                    label = "${formatBytes(totalDlBps)}/s",
                    accent = Color(0xFF22D3EE)
                )
                HeroSpeedChip(
                    icon = Icons.Outlined.Upload,
                    label = "${formatBytes(totalUlBps)}/s",
                    accent = Color(0xFF2DD4BF)
                )
            }
        }
    }
}

@Composable
private fun HeroSpeedChip(
    icon: ImageVector,
    label: String,
    accent: Color
) {
    val shape = RoundedCornerShape(50)
    Row(
        modifier = Modifier
            .clip(shape)
            .background(Color(0x8A03182D))
            .border(0.8.dp, accent.copy(alpha = 0.45f), shape)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = accent,
            modifier = Modifier.size(14.dp)
        )
        Text(
            text = label,
            color = Color(0xFFECF8FF),
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
        )
    }
}

@Composable
fun TurtleModeTogglePill(
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val glass = LocalLiquidGlassPalette.current
    val shape = RoundedCornerShape(50)
    val accent = if (active) glass.accentAmber else Color(0xFF2DD4BF)
    Row(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .clip(shape)
            .background(
                Brush.linearGradient(
                    listOf(Color(0xAA041E36), accent.copy(alpha = 0.24f))
                ),
                shape
            )
            .border(1.dp, accent.copy(alpha = 0.60f), shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Outlined.Speed, contentDescription = "Toggle Turtle Mode", tint = accent, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(
            text = if (active) "Alt Limits" else "Global",
            color = Color(0xFFECF8FF),
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}
