package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.FolderSpecial
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.AppPreferences
import com.example.data.ConnectionLogEntity
import com.example.data.DriveEntity
import com.example.torrent.ProfileSwitchState
import com.example.torrent.SandboxLimitMode
import com.example.torrent.SandboxStoragePolicy
import com.example.torrent.SandboxStorageSnapshot
import com.example.torrent.TorrentEngineProfile
import com.example.ui.components.EngineProfileToggleBar
import com.example.ui.components.GlassIconSquircle
import com.example.ui.components.HelpTopic
import com.example.ui.components.InfoIconButton
import com.example.ui.components.LiquidGlassCard
import com.example.ui.components.PillBadge
import com.example.ui.components.SandboxStorageControllerCard
import com.example.ui.components.SectionHeader
import com.example.ui.components.formatBytes
import com.example.ui.components.openBatteryOptimizationPrompt
import com.example.ui.components.openOemAutoStartSettings
import com.example.ui.components.rememberIsIgnoringBatteryOptimizations
import com.example.ui.theme.AirAmber
import com.example.ui.theme.AirTeal
import com.example.ui.theme.GlassCyan
import com.example.ui.theme.LocalLiquidGlassPalette
import com.example.ui.viewmodel.CacheStats
import com.example.workers.UploadSchedulerState

enum class SettingsCategory(
    val title: String,
    val subtitle: String,
    val icon: ImageVector
) {
    STORAGE(
        title = "Storage Management",
        subtitle = "Fixed allocation, Safe Headroom, cache & mount",
        icon = Icons.Filled.Storage
    ),
    TORRENT_ENGINE(
        title = "Torrent Engine",
        subtitle = "Sequential & Traditional profiles, limits & watchdog",
        icon = Icons.Filled.Speed
    ),
    CLOUD_UPLOAD(
        title = "Cloud Upload",
        subtitle = "TeraBox, concurrency, bandwidth, watcher & safety",
        icon = Icons.Filled.CloudUpload
    ),
    BACKGROUND_RECOVERY(
        title = "Background & Recovery",
        subtitle = "Always Active, reboot auto-resume & remote control",
        icon = Icons.Filled.BatteryChargingFull
    ),
    APPEARANCE(
        title = "Appearance",
        subtitle = "Dark, Light, System Liquid Glass & animations",
        icon = Icons.Filled.Palette
    ),
    NOTIFICATIONS(
        title = "Notifications",
        subtitle = "Download, upload, storage & recovery alerts",
        icon = Icons.Filled.Notifications
    ),
    BACKUP_RESTORE(
        title = "Backup & Restore",
        subtitle = "Export, restore, encryption & scheduled backups",
        icon = Icons.Filled.Backup
    ),
    DIAGNOSTICS_LOGGING(
        title = "Diagnostics & Event Logging",
        subtitle = "Structured logs, privacy redaction, retention & ZIP export",
        icon = Icons.Filled.BugReport
    )
}

@Composable
fun SettingsScreen(
    drives: List<DriveEntity>,
    prefs: AppPreferences,
    cacheStats: CacheStats,
    logs: List<ConnectionLogEntity>,
    onOpenSystemFiles: () -> Unit,
    onClearCache: () -> Unit,
    onClearLogs: () -> Unit,
    onWifiOnlyChange: (Boolean) -> Unit,
    onConfirmDeleteChange: (Boolean) -> Unit,
    onDefaultReadOnlyChange: (Boolean) -> Unit,
    onAutoMountChange: (Boolean) -> Unit,
    onCacheLimitChange: (Int) -> Unit,
    onSandboxCapChange: (Int) -> Unit,
    onSandboxCapMbChange: (Int) -> Unit = { onSandboxCapChange((it / 1024).coerceAtLeast(1)) },
    onSrtfWindowSizeChange: (Int) -> Unit,
    onSkipSidecarChange: (Boolean) -> Unit = {},
    onDownloadSubtitlesLastChange: (Boolean) -> Unit = {},
    onClearSandboxTemp: () -> Unit = {},
    sandboxUsedBytes: Long = 0L,
    sandboxStorageSnapshot: SandboxStorageSnapshot? = null,
    onApplySandboxStoragePolicy: (SandboxLimitMode, Int) -> Unit = { _, mb ->
        onSandboxCapMbChange(mb)
    },
    onApplySafeHeadroomMb: (Int) -> Unit = {},
    onWakeLockChange: (Boolean) -> Unit,
    onAlwaysAwakeChange: (Boolean) -> Unit = {},
    onKeepTransfersActiveChange: (Boolean) -> Unit = onAlwaysAwakeChange,
    onAutoResumeAfterRebootChange: (Boolean) -> Unit = {},
    onResumeAfterUserTap: () -> Unit = {},
    onAutoRestartStalledChange: (Boolean) -> Unit = {},
    onAutoUploadChange: (Boolean, String, String, Boolean) -> Unit,
    onRunAutoUploadNow: () -> Unit,
    onSaveCredsChange: (Boolean) -> Unit,
    onThemeModeChange: (String) -> Unit,
    onUplinkGuardChange: (Boolean) -> Unit = {},
    activeEngineProfile: TorrentEngineProfile = TorrentEngineProfile.SEQUENTIAL,
    profileSwitchState: ProfileSwitchState = ProfileSwitchState.Idle,
    onSwitchEngineProfile: (TorrentEngineProfile) -> Unit = {},
    onSaveTraditionalSettings: (
        maxActiveTorrents: Int,
        maxActiveDownloads: Int,
        maxPerTorrentConnections: Int,
        maxGlobalConnections: Int,
        downloadLimitKbps: Int,
        uploadLimitKbps: Int,
        maxSimultaneousFiles: Int,
        pieceSelection: String,
        seedingBehavior: String,
        seedRatioLimit: Float,
        adaptiveBufferEnabled: Boolean,
        adaptiveLowThresholdPct: Int,
        adaptiveHighThresholdPct: Int,
        adaptiveLowLimit: Int,
        adaptiveMidLimit: Int,
        adaptiveHighLimit: Int
    ) -> Unit = { _, _, _, _, _, _, _, _, _, _, _, _, _, _, _, _ -> },
    pcRemoteState: PcRemoteUiState = PcRemoteUiState(),
    onRemoteEnabledChange: (Boolean) -> Unit = {},
    onRemoteStartStop: (Boolean) -> Unit = {},
    onRemotePortSave: (Int) -> Unit = {},
    onRemotePinSet: (String) -> Unit = {},
    onRemotePinClear: () -> Unit = {},
    altLimitsActive: Boolean = false,
    onToggleAltMode: () -> Unit = {},
    onOpenSpeedSettings: () -> Unit = {},
    onOpenConnectionSettings: () -> Unit = {},
    onOpenBlackBoxLogs: () -> Unit = {},
    onClearBlackBoxLogs: () -> Unit = {},
    onDiagLoggingEnabledChange: (Boolean) -> Unit = {},
    onDiagDetailLevelChange: (String) -> Unit = {},
    onDiagMaxStorageMbChange: (Int) -> Unit = {},
    onSaveWatchdogSettings: (enabled: Boolean, minSpeedKbps: Int, checkIntervalSec: Int, pauseDurationSec: Int, gracePeriodSec: Int) -> Unit = { _, _, _, _, _ -> },
    uploadSchedulerState: UploadSchedulerState = UploadSchedulerState(),
    onMaxConcurrentUploadsChange: (Int) -> Unit = {},
    onUploadBandwidthLimitChange: (Int) -> Unit = {},
    onAutoReplaceIncompleteChange: (Boolean) -> Unit = {},
    onAutoVerifyIdenticalChange: (Boolean) -> Unit = {},
    onSafStagingBudgetMbChange: (Int) -> Unit = {},
    safStagingSnapshot: com.example.protocol.StagingCapacitySnapshot = com.example.protocol.StagingCapacitySnapshot(),
    initialCategory: SettingsCategory? = null,
    onConsumeInitialCategory: () -> Unit = {},
    onOpenCloudDrives: () -> Unit = {},
    onOpenNotifications: () -> Unit = {},
    onOpenStorageMonitor: () -> Unit = {},
    onAutoSyncIntervalChange: (Int) -> Unit = {},
    onOsSafetyReserveMbChange: (Int) -> Unit = {},
    onDownloadAllAtOnceChange: (Boolean) -> Unit = {},
    onAnimationsEnabledChange: (Boolean) -> Unit = {},
    onNotificationPrefsChange: (downloads: Boolean, uploads: Boolean, storageWarnings: Boolean, recovery: Boolean) -> Unit = { _, _, _, _ -> },
    modifier: Modifier = Modifier
) {
    val glass = LocalLiquidGlassPalette.current
    val context = LocalContext.current
    var activeCategory by remember { mutableStateOf<SettingsCategory?>(null) }
    var showClearSandboxDialog by remember { mutableStateOf(false) }

    LaunchedEffect(initialCategory) {
        if (initialCategory != null) {
            activeCategory = initialCategory
            onConsumeInitialCategory()
        }
    }

    BackHandler(enabled = activeCategory != null) {
        activeCategory = null
    }

    val watcherPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            val defaultTarget = prefs.autoUploadTargetDriveId.ifBlank {
                drives.firstOrNull { it.isMounted && !it.readOnly }?.id ?: ""
            }
            onAutoUploadChange(prefs.autoUploadEnabled, uri.toString(), defaultTarget, prefs.autoUploadDeleteAfter)
        }
    }

    if (showClearSandboxDialog) {
        AlertDialog(
            onDismissRequest = { showClearSandboxDialog = false },
            title = { Text("Clear Sandbox Temp?") },
            text = {
                Text(
                    "Deletes orphaned temporary files in the torrent sandbox (~${formatBytes(sandboxUsedBytes)} currently tracked). Active uploads and verified cloud files are untouched."
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showClearSandboxDialog = false
                        onClearSandboxTemp()
                    },
                    modifier = Modifier.testTag("confirm_clear_sandbox_button")
                ) {
                    Text("Clear Temp")
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearSandboxDialog = false }) { Text("Cancel") }
            }
        )
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        if (activeCategory == null) {
            SettingsHubView(
                prefs = prefs,
                activeEngineProfile = activeEngineProfile,
                sandboxStorageSnapshot = sandboxStorageSnapshot,
                onSelectCategory = { activeCategory = it },
                onOpenNotifications = onOpenNotifications,
                onOpenDiagnosticsHub = onOpenBlackBoxLogs,
                onOpenStorageMonitor = onOpenStorageMonitor
            )
        } else {
            val category = activeCategory!!
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 720.dp)
            ) {
                // Detail Page Top Bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = { activeCategory = null },
                        modifier = Modifier.testTag("settings_detail_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back to Settings",
                            tint = glass.textPrimary
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = category.title,
                            style = MaterialTheme.typography.titleLarge,
                            color = glass.textPrimary,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = category.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = glass.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(
                        onClick = onOpenNotifications,
                        modifier = Modifier.testTag("settings_detail_notifications_button")
                    ) {
                        if (prefs.bootRecoveryNeedsUserTap) {
                            BadgedBox(badge = { Badge(containerColor = AirAmber) }) {
                                Icon(Icons.Filled.Notifications, contentDescription = "Notifications", tint = glass.textPrimary)
                            }
                        } else {
                            Icon(Icons.Filled.Notifications, contentDescription = "Notifications", tint = glass.textPrimary)
                        }
                    }
                }

                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 112.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    when (category) {
                        SettingsCategory.STORAGE -> storageManagementContent(
                            prefs = prefs,
                            cacheStats = cacheStats,
                            sandboxUsedBytes = sandboxUsedBytes,
                            sandboxStorageSnapshot = sandboxStorageSnapshot,
                            onCacheLimitChange = onCacheLimitChange,
                            onClearCache = onClearCache,
                            onApplySandboxStoragePolicy = onApplySandboxStoragePolicy,
                            onApplySafeHeadroomMb = onApplySafeHeadroomMb,
                            onRequestClearSandbox = { showClearSandboxDialog = true },
                            onOpenSystemFiles = onOpenSystemFiles
                        )

                        SettingsCategory.TORRENT_ENGINE -> torrentEngineContent(
                            prefs = prefs,
                            altLimitsActive = altLimitsActive,
                            activeEngineProfile = activeEngineProfile,
                            profileSwitchState = profileSwitchState,
                            onToggleAltMode = onToggleAltMode,
                            onOpenSpeedSettings = onOpenSpeedSettings,
                            onOpenConnectionSettings = onOpenConnectionSettings,
                            onSwitchEngineProfile = onSwitchEngineProfile,
                            onSaveTraditionalSettings = onSaveTraditionalSettings,
                            onDownloadSubtitlesLastChange = onDownloadSubtitlesLastChange,
                            onSkipSidecarChange = onSkipSidecarChange,
                            onSrtfWindowSizeChange = onSrtfWindowSizeChange,
                            onAutoRestartStalledChange = onAutoRestartStalledChange,
                            onSaveWatchdogSettings = onSaveWatchdogSettings
                        )

                        SettingsCategory.CLOUD_UPLOAD -> cloudUploadContent(
                            drives = drives,
                            prefs = prefs,
                            uploadSchedulerState = uploadSchedulerState,
                            onOpenCloudDrives = onOpenCloudDrives,
                            onMaxConcurrentUploadsChange = onMaxConcurrentUploadsChange,
                            onUploadBandwidthLimitChange = onUploadBandwidthLimitChange,
                            onAutoSyncIntervalChange = onAutoSyncIntervalChange,
                            onOsSafetyReserveMbChange = onOsSafetyReserveMbChange,
                            onDownloadAllAtOnceChange = onDownloadAllAtOnceChange,
                            onUplinkGuardChange = onUplinkGuardChange,
                            onAutoReplaceIncompleteChange = onAutoReplaceIncompleteChange,
                            onAutoVerifyIdenticalChange = onAutoVerifyIdenticalChange,
                            onSafStagingBudgetMbChange = onSafStagingBudgetMbChange,
                            safStagingSnapshot = safStagingSnapshot,
                            onAutoUploadChange = onAutoUploadChange,
                            onRunAutoUploadNow = onRunAutoUploadNow,
                            onPickWatcherFolder = { watcherPicker.launch(null) },
                            onWifiOnlyChange = onWifiOnlyChange,
                            onAutoMountChange = onAutoMountChange,
                            onConfirmDeleteChange = onConfirmDeleteChange,
                            onDefaultReadOnlyChange = onDefaultReadOnlyChange,
                            onSaveCredsChange = onSaveCredsChange
                        )

                        SettingsCategory.BACKGROUND_RECOVERY -> backgroundRecoveryContent(
                            prefs = prefs,
                            pcRemoteState = pcRemoteState,
                            onKeepTransfersActiveChange = onKeepTransfersActiveChange,
                            onAutoResumeAfterRebootChange = onAutoResumeAfterRebootChange,
                            onResumeAfterUserTap = onResumeAfterUserTap,
                            onAlwaysAwakeChange = onAlwaysAwakeChange,
                            onWakeLockChange = onWakeLockChange,
                            onRemoteEnabledChange = onRemoteEnabledChange,
                            onRemoteStartStop = onRemoteStartStop,
                            onRemotePortSave = onRemotePortSave,
                            onRemotePinSet = onRemotePinSet,
                            onRemotePinClear = onRemotePinClear
                        )

                        SettingsCategory.APPEARANCE -> appearanceContent(
                            prefs = prefs,
                            onThemeModeChange = onThemeModeChange,
                            onAnimationsEnabledChange = onAnimationsEnabledChange
                        )

                        SettingsCategory.NOTIFICATIONS -> notificationsContent(
                            prefs = prefs,
                            onNotificationPrefsChange = onNotificationPrefsChange,
                            onOpenNotifications = onOpenNotifications
                        )

                        SettingsCategory.BACKUP_RESTORE -> backupRestoreContent(prefs = prefs)

                        SettingsCategory.DIAGNOSTICS_LOGGING -> diagnosticsLoggingContent(
                            prefs = prefs,
                            onDiagLoggingEnabledChange = onDiagLoggingEnabledChange,
                            onDiagDetailLevelChange = onDiagDetailLevelChange,
                            onDiagMaxStorageMbChange = onDiagMaxStorageMbChange,
                            onOpenBlackBoxLogs = onOpenBlackBoxLogs,
                            onClearBlackBoxLogs = onClearBlackBoxLogs
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsHubView(
    prefs: AppPreferences,
    activeEngineProfile: TorrentEngineProfile,
    sandboxStorageSnapshot: SandboxStorageSnapshot?,
    onSelectCategory: (SettingsCategory) -> Unit,
    onOpenNotifications: () -> Unit,
    onOpenDiagnosticsHub: () -> Unit,
    onOpenStorageMonitor: () -> Unit
) {
    val glass = LocalLiquidGlassPalette.current
    val enabledNotifs = listOf(
        prefs.notifDownloadsEnabled,
        prefs.notifUploadsEnabled,
        prefs.notifStorageWarningsEnabled,
        prefs.notifRecoveryEnabled
    ).count { it }

    val allocLabel = sandboxStorageSnapshot?.let {
        "${SandboxStoragePolicy.formatGbTrim(it.configuredLimitBytes)} • ${if (prefs.sandboxLimitModeEnum == SandboxLimitMode.MANUAL) "Fixed" else "Auto"}"
    } ?: "${SandboxStoragePolicy.formatGbTrim(prefs.torrentSandboxCapMb.toLong() * SandboxStoragePolicy.MIB)} • ${if (prefs.sandboxLimitModeEnum == SandboxLimitMode.MANUAL) "Fixed" else "Auto"}"

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .widthIn(max = 720.dp),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 112.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    GlassIconSquircle(Icons.Filled.Settings, glass.accentCyan, size = 44.dp, iconSize = 22.dp)
                    Column {
                        Text(
                            text = "Settings",
                            style = MaterialTheme.typography.headlineSmall,
                            color = glass.textPrimary,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "Water Drive Live configuration & preferences",
                            style = MaterialTheme.typography.bodySmall,
                            color = glass.textSecondary
                        )
                    }
                }
                IconButton(
                    onClick = onOpenNotifications,
                    modifier = Modifier.testTag("settings_notifications_button")
                ) {
                    if (prefs.bootRecoveryNeedsUserTap) {
                        BadgedBox(badge = { Badge(containerColor = AirAmber) }) {
                            Icon(Icons.Filled.Notifications, contentDescription = "Notifications", tint = glass.textPrimary)
                        }
                    } else {
                        Icon(Icons.Filled.Notifications, contentDescription = "Notifications", tint = glass.textPrimary)
                    }
                }
            }
        }

        SettingsCategory.entries.forEach { cat ->
            val preview = when (cat) {
                SettingsCategory.STORAGE -> allocLabel
                SettingsCategory.TORRENT_ENGINE -> activeEngineProfile.label
                SettingsCategory.CLOUD_UPLOAD -> "${prefs.maxConcurrentUploads} slot${if (prefs.maxConcurrentUploads == 1) "" else "s"}"
                SettingsCategory.BACKGROUND_RECOVERY -> when {
                    prefs.bootRecoveryNeedsUserTap -> "Tap to Resume"
                    prefs.keepTransfersActive && prefs.autoResumeAfterReboot -> "Active"
                    prefs.keepTransfersActive || prefs.autoResumeAfterReboot -> "Partial"
                    else -> "Off"
                }
                SettingsCategory.APPEARANCE -> prefs.themeMode.lowercase().replaceFirstChar { it.uppercase() }
                SettingsCategory.NOTIFICATIONS -> "$enabledNotifs of 4 ON"
                SettingsCategory.BACKUP_RESTORE -> if (prefs.autoBackupEnabled) {
                    val f = com.example.backup.BackupFrequency.fromStored(prefs.autoBackupFrequency)
                    "Auto ${f.intervalHours}h"
                } else {
                    "Manual"
                }
                SettingsCategory.DIAGNOSTICS_LOGGING -> if (prefs.diagLoggingEnabled) "${prefs.diagDetailLevel} • ${prefs.diagMaxStorageMb}MB" else "Paused"
            }
            val accent = when (cat) {
                SettingsCategory.STORAGE -> glass.accentCyan
                SettingsCategory.TORRENT_ENGINE -> glass.accentSky
                SettingsCategory.CLOUD_UPLOAD -> glass.accentEmerald
                SettingsCategory.BACKGROUND_RECOVERY -> if (prefs.bootRecoveryNeedsUserTap) AirAmber else glass.accentCyan
                SettingsCategory.APPEARANCE -> glass.accentViolet
                SettingsCategory.NOTIFICATIONS -> glass.accentAmber
                SettingsCategory.BACKUP_RESTORE -> AirTeal
                SettingsCategory.DIAGNOSTICS_LOGGING -> GlassCyan
            }
            item(key = "cat_${cat.name}") {
                SettingsCategoryRow(
                    category = cat,
                    accent = accent,
                    preview = preview,
                    onClick = { onSelectCategory(cat) }
                )
            }
        }

        item(key = "diagnostics_hub_shortcut") {
            LiquidGlassCard(
                accentGlow = glass.accentViolet.copy(alpha = 0.5f),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenDiagnosticsHub)
                    .testTag("settings_diagnostics_hub_card")
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    GlassIconSquircle(Icons.Filled.Terminal, glass.accentViolet, size = 40.dp, iconSize = 20.dp)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Diagnostics & Event Logs",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = glass.textPrimary
                        )
                        Text(
                            text = "View live black-box event logs, memory/throttling status, and export logs",
                            style = MaterialTheme.typography.bodySmall,
                            color = glass.textSecondary
                        )
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = glass.textSecondary
                    )
                }
            }
        }

        item(key = "storage_monitor_shortcut") {
            LiquidGlassCard(
                accentGlow = glass.accentCyan.copy(alpha = 0.4f),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenStorageMonitor)
                    .testTag("settings_storage_monitor_card")
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    GlassIconSquircle(Icons.Filled.Storage, glass.accentCyan, size = 40.dp, iconSize = 20.dp)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Sandbox Storage Monitor",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = glass.textPrimary
                        )
                        Text(
                            text = "$allocLabel • inspect sandbox usage & staging budget",
                            style = MaterialTheme.typography.bodySmall,
                            color = glass.textSecondary
                        )
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = glass.textSecondary
                    )
                }
            }
        }

        item {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = AirTeal.copy(alpha = 0.12f),
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Filled.Security, contentDescription = null, tint = AirTeal)
                    Text(
                        text = "Direct device-to-cloud & P2P transfers. Zero relay servers, zero tracking, Keystore-encrypted tokens.",
                        style = MaterialTheme.typography.bodySmall,
                        color = glass.textPrimary
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsCategoryRow(
    category: SettingsCategory,
    accent: Color,
    preview: String,
    onClick: () -> Unit
) {
    val glass = LocalLiquidGlassPalette.current
    LiquidGlassCard(
        accentGlow = accent.copy(alpha = 0.4f),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .testTag("settings_category_${category.name.lowercase()}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            GlassIconSquircle(icon = category.icon, accent = accent, size = 44.dp, iconSize = 22.dp)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = category.title,
                    style = MaterialTheme.typography.titleMedium,
                    color = glass.textPrimary,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = category.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = glass.textSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                PillBadge(
                    text = preview,
                    containerColor = accent.copy(alpha = 0.16f),
                    contentColor = accent
                )
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = "Open ${category.title}",
                    tint = glass.textSecondary
                )
            }
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.storageManagementContent(
    prefs: AppPreferences,
    cacheStats: CacheStats,
    sandboxUsedBytes: Long,
    sandboxStorageSnapshot: SandboxStorageSnapshot?,
    onCacheLimitChange: (Int) -> Unit,
    onClearCache: () -> Unit,
    onApplySandboxStoragePolicy: (SandboxLimitMode, Int) -> Unit,
    onApplySafeHeadroomMb: (Int) -> Unit,
    onRequestClearSandbox: () -> Unit,
    onOpenSystemFiles: () -> Unit
) {
    item {
        SectionHeader(title = "SANDBOX STORAGE ALLOCATION & HEADROOM")
    }
    item {
        val fallbackReserveBytes = SandboxStoragePolicy.resolveProtectedReserveBytes(
            configuredSafeHeadroomMb = prefs.safeHeadroomMb,
            mandatoryFloorBytes = SandboxStoragePolicy.MIN_FLOOR_BYTES
        )
        val effectiveSettingsSnapshot = sandboxStorageSnapshot ?: SandboxStoragePolicy.computeSnapshot(
            mode = prefs.sandboxLimitModeEnum,
            manualLimitMb = prefs.torrentSandboxCapMb,
            totalPhoneStorageBytes = 0L,
            availablePhysicalStorageBytes = Long.MAX_VALUE,
            currentSandboxUsageBytes = sandboxUsedBytes,
            protectedReserveBytes = fallbackReserveBytes,
            mandatorySafetyFloorBytes = SandboxStoragePolicy.MIN_FLOOR_BYTES
        )
        Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Box(modifier = Modifier.padding(16.dp)) {
                SandboxStorageControllerCard(
                    snapshot = effectiveSettingsSnapshot,
                    configuredMode = prefs.sandboxLimitModeEnum,
                    configuredManualLimitMb = prefs.torrentSandboxCapMb,
                    onApply = onApplySandboxStoragePolicy,
                    configuredSafeHeadroomMb = prefs.safeHeadroomMb,
                    onApplySafeHeadroomMb = onApplySafeHeadroomMb,
                    onClearSandboxTemp = onRequestClearSandbox,
                    tagPrefix = "settings_sandbox_ctrl"
                )
            }
        }
    }
    item {
        SectionHeader(title = "LRU STREAMING CACHE", trailing = "${cacheStats.fileCount} FILES")
    }
    item {
        Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text("LRU Chunk Cache", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "${formatBytes(cacheStats.bytesUsed)} used • ${
                                if (prefs.globalCacheLimitMb < 1024) "${prefs.globalCacheLimitMb} MB"
                                else String.format("%.1f GB", prefs.globalCacheLimitMb / 1024f)
                            } cap",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    OutlinedButton(
                        onClick = onClearCache,
                        modifier = Modifier.testTag("clear_cache_button")
                    ) {
                        Icon(Icons.Filled.CleaningServices, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Clear")
                    }
                }
                Text(
                    text = "Streaming Cache Cap: ${
                        if (prefs.globalCacheLimitMb < 1024) "${prefs.globalCacheLimitMb} MB"
                        else String.format("%.1f GB", prefs.globalCacheLimitMb / 1024f)
                    } (256 MB–4 GB)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Slider(
                    value = prefs.globalCacheLimitMb.toFloat().coerceIn(256f, 4096f),
                    onValueChange = { onCacheLimitChange(it.toInt()) },
                    valueRange = 256f..4096f
                )
            }
        }
    }
    item {
        Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.size(44.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(Icons.Filled.FolderSpecial, null, tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Android System Mount", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f, fill = false))
                            InfoIconButton(topic = HelpTopic.SYSTEM_FILES_MOUNT)
                        }
                        Text(
                            "DocumentsProvider active • Streamed to Files/VLC",
                            style = MaterialTheme.typography.bodySmall,
                            color = AirTeal
                        )
                    }
                }
                Text(
                    text = "Every mounted cloud drive registers natively in Android's system Files picker with zero full-drive download.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(
                    onClick = onOpenSystemFiles,
                    modifier = Modifier.testTag("settings_open_files_button")
                ) {
                    Icon(Icons.AutoMirrored.Filled.OpenInNew, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Open in System Files")
                }
            }
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.torrentEngineContent(
    prefs: AppPreferences,
    altLimitsActive: Boolean,
    activeEngineProfile: TorrentEngineProfile,
    profileSwitchState: ProfileSwitchState,
    onToggleAltMode: () -> Unit,
    onOpenSpeedSettings: () -> Unit,
    onOpenConnectionSettings: () -> Unit,
    onSwitchEngineProfile: (TorrentEngineProfile) -> Unit,
    onSaveTraditionalSettings: (
        Int, Int, Int, Int, Int, Int, Int, String, String, Float, Boolean, Int, Int, Int, Int, Int
    ) -> Unit,
    onDownloadSubtitlesLastChange: (Boolean) -> Unit,
    onSkipSidecarChange: (Boolean) -> Unit,
    onSrtfWindowSizeChange: (Int) -> Unit,
    onAutoRestartStalledChange: (Boolean) -> Unit,
    onSaveWatchdogSettings: (Boolean, Int, Int, Int, Int) -> Unit
) {
    item {
        val glass = LocalLiquidGlassPalette.current
        LiquidGlassCard(
            accentGlow = glass.accentCyan,
            modifier = Modifier.fillMaxWidth()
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
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        GlassIconSquircle(Icons.Outlined.Speed, glass.accentCyan, size = 40.dp, iconSize = 20.dp)
                        Column {
                            Text("Speed & Connection Limits", style = MaterialTheme.typography.titleMedium, color = glass.textPrimary)
                            Text("Rate limits, schedule, proxy & IP filter", style = MaterialTheme.typography.bodySmall, color = glass.textSecondary)
                        }
                    }
                    TurtleModeTogglePill(
                        active = altLimitsActive,
                        onClick = onToggleAltMode,
                        modifier = Modifier.testTag("settings_turtle_toggle")
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = onOpenSpeedSettings,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f).testTag("open_speed_settings_button")
                    ) {
                        Icon(Icons.Outlined.Speed, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Speed Limits", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = onOpenConnectionSettings,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f).testTag("open_connection_settings_button")
                    ) {
                        Icon(Icons.Outlined.Hub, contentDescription = null, tint = glass.accentViolet, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Connection", maxLines = 1)
                    }
                }
            }
        }
    }

    item {
        Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Torrent Engine Profile",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    InfoIconButton(topic = HelpTopic.ENGINE_PROFILE_SWITCH)
                }
                EngineProfileToggleBar(
                    activeProfile = activeEngineProfile,
                    switchState = profileSwitchState,
                    onSelectProfile = onSwitchEngineProfile,
                    showDescription = true
                )
                TraditionalProfileSettingsSection(
                    prefs = prefs,
                    onSave = onSaveTraditionalSettings
                )
                HorizontalDivider()
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "Sequential Settings",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = GlassCyan
                    )
                    Text(
                        text = "SRTF & strict file order • applies only when Sequential is active",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                SettingSwitchRow(
                    title = "Download subtitles (.ass / .srt) last",
                    subtitle = "Never skipped — queued after main videos finish",
                    checked = prefs.downloadSubtitlesLast,
                    topic = HelpTopic.SUBTITLES_LAST,
                    onCheckedChange = onDownloadSubtitlesLastChange
                )
                HorizontalDivider()
                SettingSwitchRow(
                    title = "Skip .nfo / .txt sidecars",
                    subtitle = "Ignore tiny text clutter (Built-in engine only)",
                    checked = prefs.skipSidecarMetadata,
                    topic = HelpTopic.SKIP_SIDECARS,
                    onCheckedChange = onSkipSidecarChange
                )
                HorizontalDivider()
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "SRTF Active Window: ${prefs.srtfWindowSize} fastest files at once",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    InfoIconButton(topic = HelpTopic.SRTF_WINDOW_SLIDER)
                }
                Text(
                    text = "Uses up to ${prefs.srtfWindowSize} files when buffer <55% (<1 GB files), 2× at 55–79%, and 1× at ≥80%.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Slider(
                    value = prefs.srtfWindowSize.toFloat().coerceIn(1f, 8f),
                    onValueChange = { onSrtfWindowSizeChange(it.toInt()) },
                    valueRange = 1f..8f,
                    steps = 6
                )
            }
        }
    }

    item {
        SectionHeader(title = "SCHEDULING & STALL WATCHDOG")
    }
    item {
        Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SettingSwitchRow(
                    title = "Enable Low-Speed Auto-Restart",
                    subtitle = "Pauses & resumes active downloads (<100%) below min speed after grace period without losing pieces or cloud uploads",
                    checked = prefs.autoRestartStalled,
                    testTag = "auto_restart_stalled_switch",
                    onCheckedChange = { enabled ->
                        onAutoRestartStalledChange(enabled)
                        onSaveWatchdogSettings(
                            enabled,
                            prefs.stallMinSpeedKbps,
                            prefs.stallCheckIntervalSec,
                            prefs.stallPauseDurationSec,
                            prefs.stallGracePeriodSec
                        )
                    }
                )
                if (prefs.autoRestartStalled) {
                    WatchdogSlidersBlock(prefs = prefs, onSaveWatchdogSettings = onSaveWatchdogSettings)
                }
            }
        }
    }
}

@Composable
private fun WatchdogSlidersBlock(
    prefs: AppPreferences,
    onSaveWatchdogSettings: (Boolean, Int, Int, Int, Int) -> Unit
) {
    var minSpeed by remember(prefs.stallMinSpeedKbps) { mutableStateOf(prefs.stallMinSpeedKbps.coerceIn(10, 500).toFloat()) }
    var minSpeedText by remember(prefs.stallMinSpeedKbps) { mutableStateOf(prefs.stallMinSpeedKbps.coerceIn(10, 500).toString()) }
    var durationSec by remember(prefs.stallCheckIntervalSec) { mutableStateOf(prefs.stallCheckIntervalSec.coerceIn(5, 300).toFloat()) }
    var durationText by remember(prefs.stallCheckIntervalSec) { mutableStateOf(prefs.stallCheckIntervalSec.coerceIn(5, 300).toString()) }
    var pauseSec by remember(prefs.stallPauseDurationSec) { mutableStateOf(prefs.stallPauseDurationSec.coerceIn(1, 60).toFloat()) }
    var pauseText by remember(prefs.stallPauseDurationSec) { mutableStateOf(prefs.stallPauseDurationSec.coerceIn(1, 60).toString()) }
    var graceSec by remember(prefs.stallGracePeriodSec) { mutableStateOf(prefs.stallGracePeriodSec.coerceIn(5, 300).toFloat()) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "Minimum Download Speed Threshold (KB/s)",
                style = MaterialTheme.typography.labelMedium,
                color = LocalLiquidGlassPalette.current.textPrimary,
                modifier = Modifier.weight(1f).padding(end = 8.dp)
            )
            OutlinedTextField(
                value = minSpeedText,
                onValueChange = { raw ->
                    val digits = raw.filter { it.isDigit() }.take(3)
                    minSpeedText = digits
                    digits.toIntOrNull()?.let { parsed ->
                        val clamped = parsed.coerceIn(10, 500)
                        minSpeed = clamped.toFloat()
                        onSaveWatchdogSettings(true, clamped, durationSec.toInt(), pauseSec.toInt(), graceSec.toInt())
                    }
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                suffix = { Text("KB/s", style = MaterialTheme.typography.labelSmall) },
                modifier = Modifier.width(108.dp).testTag("watchdog_min_speed_input")
            )
        }
        Slider(
            value = minSpeed.coerceIn(10f, 500f),
            onValueChange = {
                val v = it.toInt().coerceIn(10, 500)
                minSpeed = v.toFloat()
                minSpeedText = v.toString()
            },
            valueRange = 10f..500f,
            onValueChangeFinished = {
                onSaveWatchdogSettings(true, minSpeed.toInt().coerceIn(10, 500), durationSec.toInt(), pauseSec.toInt(), graceSec.toInt())
            },
            modifier = Modifier.testTag("watchdog_min_speed_slider")
        )
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "Low-Speed Duration Before Restart (seconds)",
                style = MaterialTheme.typography.labelMedium,
                color = LocalLiquidGlassPalette.current.textPrimary,
                modifier = Modifier.weight(1f).padding(end = 8.dp)
            )
            OutlinedTextField(
                value = durationText,
                onValueChange = { raw ->
                    val digits = raw.filter { it.isDigit() }.take(3)
                    durationText = digits
                    digits.toIntOrNull()?.let { parsed ->
                        val clamped = parsed.coerceIn(5, 300)
                        durationSec = clamped.toFloat()
                        onSaveWatchdogSettings(true, minSpeed.toInt(), clamped, pauseSec.toInt(), graceSec.toInt())
                    }
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                suffix = { Text("s", style = MaterialTheme.typography.labelSmall) },
                modifier = Modifier.width(96.dp).testTag("watchdog_duration_input")
            )
        }
        Slider(
            value = durationSec.coerceIn(5f, 300f),
            onValueChange = {
                val v = it.toInt().coerceIn(5, 300)
                durationSec = v.toFloat()
                durationText = v.toString()
            },
            valueRange = 5f..300f,
            onValueChangeFinished = {
                onSaveWatchdogSettings(true, minSpeed.toInt(), durationSec.toInt().coerceIn(5, 300), pauseSec.toInt(), graceSec.toInt())
            },
            modifier = Modifier.testTag("watchdog_check_interval_slider")
        )
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "Pause Cooldown (seconds)",
                style = MaterialTheme.typography.labelMedium,
                color = LocalLiquidGlassPalette.current.textPrimary,
                modifier = Modifier.weight(1f).padding(end = 8.dp)
            )
            OutlinedTextField(
                value = pauseText,
                onValueChange = { raw ->
                    val digits = raw.filter { it.isDigit() }.take(2)
                    pauseText = digits
                    digits.toIntOrNull()?.let { parsed ->
                        val clamped = parsed.coerceIn(1, 60)
                        pauseSec = clamped.toFloat()
                        onSaveWatchdogSettings(true, minSpeed.toInt(), durationSec.toInt(), clamped, graceSec.toInt())
                    }
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                suffix = { Text("s", style = MaterialTheme.typography.labelSmall) },
                modifier = Modifier.width(96.dp).testTag("watchdog_pause_cooldown_input")
            )
        }
        Slider(
            value = pauseSec.coerceIn(1f, 60f),
            onValueChange = {
                val v = it.toInt().coerceIn(1, 60)
                pauseSec = v.toFloat()
                pauseText = v.toString()
            },
            valueRange = 1f..60f,
            onValueChangeFinished = {
                onSaveWatchdogSettings(true, minSpeed.toInt(), durationSec.toInt(), pauseSec.toInt().coerceIn(1, 60), graceSec.toInt())
            },
            modifier = Modifier.testTag("watchdog_pause_duration_slider")
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Initial Grace Period", style = MaterialTheme.typography.labelMedium, color = LocalLiquidGlassPalette.current.textPrimary)
            Text("${graceSec.toInt()}s", style = MaterialTheme.typography.labelMedium, color = LocalLiquidGlassPalette.current.accentCyan)
        }
        Slider(
            value = graceSec.coerceIn(5f, 300f),
            onValueChange = { graceSec = it },
            valueRange = 5f..300f,
            onValueChangeFinished = {
                onSaveWatchdogSettings(true, minSpeed.toInt(), durationSec.toInt(), pauseSec.toInt(), graceSec.toInt().coerceIn(5, 300))
            },
            modifier = Modifier.testTag("watchdog_grace_period_slider")
        )
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.cloudUploadContent(
    drives: List<DriveEntity>,
    prefs: AppPreferences,
    uploadSchedulerState: UploadSchedulerState,
    onOpenCloudDrives: () -> Unit,
    onMaxConcurrentUploadsChange: (Int) -> Unit,
    onUploadBandwidthLimitChange: (Int) -> Unit,
    onAutoSyncIntervalChange: (Int) -> Unit,
    onOsSafetyReserveMbChange: (Int) -> Unit,
    onDownloadAllAtOnceChange: (Boolean) -> Unit,
    onUplinkGuardChange: (Boolean) -> Unit,
    onAutoReplaceIncompleteChange: (Boolean) -> Unit,
    onAutoVerifyIdenticalChange: (Boolean) -> Unit,
    onSafStagingBudgetMbChange: (Int) -> Unit,
    safStagingSnapshot: com.example.protocol.StagingCapacitySnapshot,
    onAutoUploadChange: (Boolean, String, String, Boolean) -> Unit,
    onRunAutoUploadNow: () -> Unit,
    onPickWatcherFolder: () -> Unit,
    onWifiOnlyChange: (Boolean) -> Unit,
    onAutoMountChange: (Boolean) -> Unit,
    onConfirmDeleteChange: (Boolean) -> Unit,
    onDefaultReadOnlyChange: (Boolean) -> Unit,
    onSaveCredsChange: (Boolean) -> Unit
) {
    item {
        val glass = LocalLiquidGlassPalette.current
        LiquidGlassCard(accentGlow = glass.accentSky, modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    GlassIconSquircle(Icons.Filled.Cloud, glass.accentSky, size = 40.dp, iconSize = 20.dp)
                    Column {
                        Text("TeraBox & Cloud Accounts", style = MaterialTheme.typography.titleSmall, color = glass.textPrimary)
                        Text("${drives.count { it.isMounted }} mounted • manage logins & drives", style = MaterialTheme.typography.bodySmall, color = glass.textSecondary)
                    }
                }
                OutlinedButton(
                    onClick = onOpenCloudDrives,
                    modifier = Modifier.testTag("open_cloud_drives_shortcut")
                ) {
                    Text("Open")
                }
            }
        }
    }

    item(key = "auto_sync_interval_card") {
        Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Auto-Sync Interval", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                Text(
                    text = "Automatically catch up completed downloads, verify remote files, recover stranded partials, and refresh cloud folders.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(
                        0 to "Off (Manual)",
                        30 to "30s",
                        60 to "1 min",
                        300 to "5 min"
                    ).forEach { (sec, label) ->
                        FilterChip(
                            selected = prefs.autoSyncIntervalSeconds == sec,
                            onClick = { onAutoSyncIntervalChange(sec) },
                            label = { Text(label) },
                            modifier = Modifier.testTag("auto_sync_chip_$sec")
                        )
                    }
                }
            }
        }
    }

    item {
        Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Max Simultaneous Uploads", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        PillBadge(
                            text = "${uploadSchedulerState.activeCount}/${uploadSchedulerState.effectiveMaxConcurrency} active",
                            containerColor = AirTeal.copy(alpha = 0.16f),
                            contentColor = AirTeal
                        )
                    }
                    Text(
                        text = "Concurrent TeraBox files (1 sequential HTTP chunk per file).",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(1, 2, 3, 4).forEach { count ->
                            FilterChip(
                                selected = prefs.maxConcurrentUploads == count,
                                onClick = { onMaxConcurrentUploadsChange(count) },
                                label = { Text(if (count == 2) "2 (Default)" else "$count") },
                                modifier = Modifier.testTag("max_uploads_chip_$count")
                            )
                        }
                    }
                    if (uploadSchedulerState.isThrottled) {
                        PillBadge(
                            text = uploadSchedulerState.throttleReason.label,
                            containerColor = AirAmber.copy(alpha = 0.18f),
                            contentColor = AirAmber
                        )
                    }
                }
                HorizontalDivider()
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val ulLabel = if (prefs.uploadBandwidthLimitKbps <= 0) "Unlimited" else "${prefs.uploadBandwidthLimitKbps} KB/s"
                    Text("Upload Speed Limit: $ulLabel", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(0 to "Unlimited", 256 to "256 KB/s", 512 to "512 KB/s", 1024 to "1 MB/s", 2048 to "2 MB/s").forEach { (kbps, label) ->
                            FilterChip(
                                selected = prefs.uploadBandwidthLimitKbps == kbps,
                                onClick = { onUploadBandwidthLimitChange(kbps) },
                                label = { Text(label) },
                                modifier = Modifier.testTag("upload_limit_chip_$kbps")
                            )
                        }
                    }
                }
                HorizontalDivider()
                SettingSwitchRow(
                    title = "Asymmetric Uplink Guard",
                    subtitle = "Caps TeraBox upload to 1 stream / 200 KB/s while DL > 600 KB/s",
                    checked = prefs.uplinkGuardEnabled,
                    topic = HelpTopic.UPLINK_GUARD,
                    onCheckedChange = onUplinkGuardChange
                )
                HorizontalDivider()
                SettingSwitchRow(
                    title = "Automatically replace incomplete remote uploads",
                    subtitle = "Deletes confirmed smaller/incomplete files on TeraBox after verifying metadata via /api/list. Identical, larger, or uncertain files always ask first.",
                    checked = prefs.autoReplaceIncompleteUploads,
                    testTag = "auto_replace_incomplete_switch",
                    onCheckedChange = onAutoReplaceIncompleteChange
                )
                HorizontalDivider()
                SettingSwitchRow(
                    title = "Auto-verify identical remote files",
                    subtitle = "Automatically verify and skip files already present identically in your cloud drive.",
                    checked = prefs.autoVerifyIdenticalRemoteFiles,
                    testTag = "auto_verify_identical_switch",
                    onCheckedChange = onAutoVerifyIdenticalChange
                )
                HorizontalDivider()
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val budgetGb = prefs.safStagingBudgetMb / 1024
                    val budgetBytes = prefs.safStagingBudgetMb.toLong() * 1024L * 1024L
                    val freeBytes = safStagingSnapshot.availableFreeBytes
                    val exceedsFree = freeBytes > 0L && (budgetBytes + safStagingSnapshot.reserveBytes) > freeBytes
                    Text(
                        text = "SAF Staging Budget: ${budgetGb} GiB",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = "Used: ${com.example.protocol.SkipProgressGuard.formatStorageMb(safStagingSnapshot.usageBytes)} • Reserved: ${com.example.protocol.SkipProgressGuard.formatStorageMb(safStagingSnapshot.reservedBytes)} • Free: ${if (freeBytes > 0L) com.example.protocol.SkipProgressGuard.formatStorageMb(freeBytes) else "—"} (32 MiB safety reserve always kept; separate from 2 GiB Torrent Sandbox).",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (exceedsFree) {
                        Text(
                            text = "Note: Selected budget exceeds currently available persistent storage. Uploads will still never exceed free space minus the 32 MiB safety reserve.",
                            style = MaterialTheme.typography.labelSmall,
                            color = AirAmber
                        )
                    }
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(
                            1024 to "1 GiB (Default)",
                            2048 to "2 GiB",
                            4096 to "4 GiB",
                            6144 to "6 GiB",
                            8192 to "8 GiB"
                        ).forEach { (mb, label) ->
                            FilterChip(
                                selected = prefs.safStagingBudgetMb == mb,
                                onClick = { onSafStagingBudgetMbChange(mb) },
                                label = { Text(label) },
                                modifier = Modifier.testTag("saf_staging_budget_chip_$mb")
                            )
                        }
                    }
                }
            }
        }
    }

    item(key = "os_safety_reserve_and_dl_mode_card") {
        Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "OS Safety Reserve (Real Device Free Space)",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = "Downloads pause automatically if actual phone storage hits this reserve, and resume after freeing 512 MB above it.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        com.example.torrent.StorageCapacityMonitor.OS_SAFETY_RESERVE_PRESETS_MB.forEach { mb ->
                            val label = String.format("%.1f GB", mb / 1024.0)
                            FilterChip(
                                selected = prefs.osSafetyReserveMb == mb,
                                onClick = { onOsSafetyReserveMbChange(mb) },
                                label = { Text(label, maxLines = 1, softWrap = false) },
                                modifier = Modifier.testTag("os_reserve_chip_$mb")
                            )
                        }
                    }
                }
                HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(
                            "Download All at Once (qBittorrent Style)",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = "OFF keeps Sequential as default. Bounded automatically by real usable phone storage.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = prefs.downloadAllAtOnceDefault,
                        onCheckedChange = onDownloadAllAtOnceChange,
                        modifier = Modifier.testTag("download_all_at_once_switch")
                    )
                }
            }
        }
    }

    item {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            SectionHeader(title = "AUTO-UPLOAD WATCHER (WORKMANAGER)", modifier = Modifier.weight(1f))
            InfoIconButton(topic = HelpTopic.AUTO_UPLOAD_WATCHER)
        }
    }
    item {
        val writableDrives = drives.filter { it.isMounted && !it.readOnly && it.protocolEnum.supportsWrite }
        Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SettingSwitchRow(
                    title = "Monitor local folder",
                    subtitle = "Periodic upload every 15m via WorkManager",
                    checked = prefs.autoUploadEnabled,
                    onCheckedChange = { en ->
                        onAutoUploadChange(en, prefs.autoUploadSourceUri, prefs.autoUploadTargetDriveId, prefs.autoUploadDeleteAfter)
                    }
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onPickWatcherFolder, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Filled.FolderOpen, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (prefs.autoUploadSourceUri.isBlank()) "Pick Folder" else "Change Folder")
                    }
                    Button(
                        onClick = onRunAutoUploadNow,
                        enabled = prefs.autoUploadSourceUri.isNotBlank() && prefs.autoUploadTargetDriveId.isNotBlank(),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Filled.CloudUpload, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Scan Now")
                    }
                }
                if (writableDrives.isNotEmpty()) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        writableDrives.forEach { d ->
                            FilterChip(
                                selected = prefs.autoUploadTargetDriveId == d.id,
                                onClick = {
                                    onAutoUploadChange(prefs.autoUploadEnabled, prefs.autoUploadSourceUri, d.id, prefs.autoUploadDeleteAfter)
                                },
                                label = { Text("${d.normalizedLetter} ${d.name}") }
                            )
                        }
                    }
                }
                SettingSwitchRow(
                    title = "Auto-Delete Local File After Upload",
                    subtitle = "On by default — deletes local copy from Device Storage once cloud upload is verified",
                    checked = prefs.autoUploadDeleteAfter,
                    onCheckedChange = { del ->
                        onAutoUploadChange(prefs.autoUploadEnabled, prefs.autoUploadSourceUri, prefs.autoUploadTargetDriveId, del)
                    }
                )
            }
        }
    }

    item {
        SectionHeader(title = "NETWORK, MOUNT & CREDENTIALS")
    }
    item {
        Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SettingSwitchRow(
                    title = "Wi-Fi only remote transfers",
                    subtitle = "Avoid mobile data for large cloud/torrent syncs",
                    checked = prefs.wifiOnlyRemote,
                    topic = HelpTopic.WIFI_ONLY,
                    onCheckedChange = onWifiOnlyChange
                )
                HorizontalDivider()
                SettingSwitchRow(
                    title = "Auto-mount on startup",
                    subtitle = "Reconnect saved drives when Water Drive Live opens",
                    checked = prefs.autoMountOnStartup,
                    topic = HelpTopic.AUTO_MOUNT,
                    onCheckedChange = onAutoMountChange
                )
                HorizontalDivider()
                SettingSwitchRow(
                    title = "Confirm before delete",
                    subtitle = "Prompt before deleting files or folders",
                    checked = prefs.confirmBeforeDelete,
                    topic = HelpTopic.CONFIRM_DELETE,
                    onCheckedChange = onConfirmDeleteChange
                )
                HorizontalDivider()
                SettingSwitchRow(
                    title = "Default Read-Only mode",
                    subtitle = "Protect newly added drives from edits",
                    checked = prefs.defaultReadOnly,
                    topic = HelpTopic.DEFAULT_READ_ONLY,
                    onCheckedChange = onDefaultReadOnlyChange
                )
                HorizontalDivider()
                SettingSwitchRow(
                    title = "Save credentials securely",
                    subtitle = "AES-256-GCM encrypted via Android Keystore",
                    checked = prefs.saveCredentialsSecurely,
                    topic = HelpTopic.SAVE_CREDS_SECURELY,
                    onCheckedChange = onSaveCredsChange
                )
            }
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.backgroundRecoveryContent(
    prefs: AppPreferences,
    pcRemoteState: PcRemoteUiState,
    onKeepTransfersActiveChange: (Boolean) -> Unit,
    onAutoResumeAfterRebootChange: (Boolean) -> Unit,
    onResumeAfterUserTap: () -> Unit,
    onAlwaysAwakeChange: (Boolean) -> Unit,
    onWakeLockChange: (Boolean) -> Unit,
    onRemoteEnabledChange: (Boolean) -> Unit,
    onRemoteStartStop: (Boolean) -> Unit,
    onRemotePortSave: (Int) -> Unit,
    onRemotePinSet: (String) -> Unit,
    onRemotePinClear: () -> Unit
) {
    item {
        val glass = LocalLiquidGlassPalette.current
        val needsTap = prefs.bootRecoveryNeedsUserTap
        LiquidGlassCard(
            accentGlow = if (needsTap) AirAmber else glass.accentCyan,
            modifier = Modifier.fillMaxWidth().testTag("always_active_card")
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
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Always Active & Auto-Resume",
                            style = MaterialTheme.typography.titleMedium,
                            color = glass.textPrimary
                        )
                        Text(
                            text = "Android 11–16 compliant persistence & reboot recovery",
                            style = MaterialTheme.typography.bodySmall,
                            color = glass.textSecondary
                        )
                    }
                    PillBadge(
                        text = when {
                            needsTap -> "TAP TO RESUME"
                            prefs.keepTransfersActive && prefs.autoResumeAfterReboot -> "ACTIVE"
                            prefs.keepTransfersActive || prefs.autoResumeAfterReboot -> "PARTIAL"
                            else -> "OFF"
                        },
                        containerColor = when {
                            needsTap -> AirAmber.copy(alpha = 0.20f)
                            prefs.keepTransfersActive || prefs.autoResumeAfterReboot -> AirTeal.copy(alpha = 0.16f)
                            else -> MaterialTheme.colorScheme.surfaceVariant
                        },
                        contentColor = when {
                            needsTap -> AirAmber
                            prefs.keepTransfersActive || prefs.autoResumeAfterReboot -> AirTeal
                            else -> glass.textSecondary
                        }
                    )
                }
                SettingSwitchRow(
                    title = "Keep Transfers Active",
                    subtitle = "Uses the foreground service and active-only wake locks (released when idle). Android 11–14 has no 6-hour timeout, though Doze and OEM limits still apply; Android 15+ enforces a shared 6-hour background dataSync allowance reset by opening the app.",
                    checked = prefs.keepTransfersActive,
                    testTag = "keep_transfers_active_switch",
                    onCheckedChange = onKeepTransfersActiveChange
                )
                HorizontalDivider()
                SettingSwitchRow(
                    title = "Auto-Resume After Reboot",
                    subtitle = "After device restart, restores last confirmed profile, Room progress, resume data & pending uploads without duplicate jobs. On Android 15+, posts a Tap-to-Resume alert when OS restricts boot start.",
                    checked = prefs.autoResumeAfterReboot,
                    testTag = "auto_resume_reboot_switch",
                    onCheckedChange = onAutoResumeAfterRebootChange
                )
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                    modifier = Modifier.fillMaxWidth().testTag("background_limits_info_card")
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = com.example.torrent.BootRecoveryPolicy.describeBackgroundLimits(),
                            style = MaterialTheme.typography.bodySmall,
                            color = glass.textSecondary
                        )
                        if (android.os.Build.VERSION.SDK_INT >= 35) {
                            val quotaSnap = com.example.torrent.DataSyncQuotaTracker.snapshot()
                            val usedLabel = com.example.torrent.DataSyncQuotaTracker.formatDurationCompact(quotaSnap.usedSharedMs)
                            val limitLabel = com.example.torrent.DataSyncQuotaTracker.formatDurationCompact(quotaSnap.budgetLimitMs)
                            val timeoutNote = if (quotaSnap.osTimeoutObserved) " • OS timeout observed" else ""
                            Text(
                                text = "Estimated background dataSync usage (diagnostic only — Android enforces the real limit): $usedLabel / $limitLabel$timeoutNote",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (quotaSnap.osTimeoutObserved || quotaSnap.isApproachingLimit) AirAmber else glass.textSecondary,
                                modifier = Modifier.testTag("datasync_estimated_usage_text")
                            )
                        }
                    }
                }
                if (prefs.bootRecoveryStatus.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (needsTap) AirAmber.copy(alpha = 0.12f) else AirTeal.copy(alpha = 0.10f),
                        border = BorderStroke(
                            1.dp,
                            if (needsTap) AirAmber.copy(alpha = 0.4f) else AirTeal.copy(alpha = 0.3f)
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = prefs.bootRecoveryStatus,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (needsTap) AirAmber else glass.textPrimary,
                            modifier = Modifier.padding(12.dp).testTag("boot_recovery_status_text")
                        )
                    }
                }
                if (needsTap) {
                    Button(
                        onClick = onResumeAfterUserTap,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth().testTag("tap_to_resume_button")
                    ) {
                        Icon(Icons.Filled.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Resume Active Transfers")
                    }
                }
            }
        }
    }

    item {
        val context = LocalContext.current
        val ignoringBattery = rememberIsIgnoringBatteryOptimizations()
        Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(
                1.dp,
                if (ignoringBattery) AirTeal.copy(alpha = 0.45f) else AirAmber.copy(alpha = 0.6f)
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (ignoringBattery) AirTeal.copy(alpha = 0.14f) else AirAmber.copy(alpha = 0.16f),
                        modifier = Modifier.size(44.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = if (ignoringBattery) Icons.Filled.CheckCircle else Icons.Filled.Security,
                                contentDescription = null,
                                tint = if (ignoringBattery) AirTeal else AirAmber
                            )
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Background Protection", style = MaterialTheme.typography.titleMedium)
                        Text(
                            if (ignoringBattery) "Unrestricted • Protected from Doze kills"
                            else "Battery optimization active • Uploads may be killed",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (ignoringBattery) AirTeal else AirAmber
                        )
                    }
                    PillBadge(
                        text = if (ignoringBattery) "UNRESTRICTED" else "OPTIMIZED",
                        containerColor = if (ignoringBattery) AirTeal.copy(alpha = 0.16f) else AirAmber.copy(alpha = 0.18f),
                        contentColor = if (ignoringBattery) AirTeal else AirAmber
                    )
                }
                Text(
                    text = "Adjusting Android battery settings and Auto-Start can reduce background interruptions for downloads, TeraBox uploads, and PC Remote Control. Android Doze, system quotas, and OEM task killers may still apply; WorkManager and .fastresume handle recovery.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                HorizontalDivider()
                SettingSwitchRow(
                    title = "24/7 Always Awake Mode",
                    subtitle = "Hold CPU + high-perf Wi-Fi lock while active, run 15-min watchdog & auto-start on reboot",
                    checked = prefs.alwaysAwakeMode,
                    topic = HelpTopic.WAKE_LOCK,
                    onCheckedChange = onAlwaysAwakeChange
                )
                HorizontalDivider()
                SettingSwitchRow(
                    title = "Battery Wake-Lock (Keep Awake)",
                    subtitle = "Always held during active transfers; toggle keeps wake lock ready for idle recovery",
                    checked = prefs.wakeLockEnabled,
                    topic = HelpTopic.WAKE_LOCK,
                    onCheckedChange = onWakeLockChange
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (ignoringBattery) {
                        OutlinedButton(
                            onClick = { openBatteryOptimizationPrompt(context) },
                            modifier = Modifier.weight(1f).testTag("battery_optimization_button")
                        ) {
                            Text("Battery OK", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    } else {
                        Button(
                            onClick = { openBatteryOptimizationPrompt(context) },
                            modifier = Modifier.weight(1f).testTag("battery_optimization_button")
                        ) {
                            Text("Unrestricted Battery", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    OutlinedButton(
                        onClick = { openOemAutoStartSettings(context) },
                        modifier = Modifier.weight(1f).testTag("oem_autostart_button")
                    ) {
                        Text("Auto-Start Settings", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }

    item {
        SectionHeader(title = "PC REMOTE CONTROL (WEB UI)")
    }
    item {
        PcRemoteControlCard(
            prefs = prefs,
            remoteState = pcRemoteState,
            onToggleEnabled = onRemoteEnabledChange,
            onStartStopServer = onRemoteStartStop,
            onSavePort = onRemotePortSave,
            onSetPin = onRemotePinSet,
            onClearPin = onRemotePinClear
        )
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.appearanceContent(
    prefs: AppPreferences,
    onThemeModeChange: (String) -> Unit,
    onAnimationsEnabledChange: (Boolean) -> Unit
) {
    item {
        val glass = LocalLiquidGlassPalette.current
        LiquidGlassCard(accentGlow = glass.accentViolet, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Liquid Glass Theme", style = MaterialTheme.typography.titleMedium, color = glass.textPrimary)
                    InfoIconButton(topic = HelpTopic.THEME_MODE)
                }
                Text(
                    text = "Choose dark Volcanic Obsidian, bright warm Light Glass, or follow your Android system setting.",
                    style = MaterialTheme.typography.bodySmall,
                    color = glass.textSecondary
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("DARK" to "Dark", "LIGHT" to "Light", "SYSTEM" to "System").forEach { (key, label) ->
                        FilterChip(
                            selected = prefs.themeMode == key,
                            onClick = { onThemeModeChange(key) },
                            label = { Text(label) },
                            modifier = Modifier.testTag("theme_chip_${key.lowercase()}")
                        )
                    }
                }
                HorizontalDivider()
                SettingSwitchRow(
                    title = "Smooth Animations",
                    subtitle = "Enable fluid transitions and subtle glass motion across screens",
                    checked = prefs.animationsEnabled,
                    testTag = "animations_enabled_switch",
                    onCheckedChange = onAnimationsEnabledChange
                )
            }
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.notificationsContent(
    prefs: AppPreferences,
    onNotificationPrefsChange: (Boolean, Boolean, Boolean, Boolean) -> Unit,
    onOpenNotifications: () -> Unit
) {
    item {
        val glass = LocalLiquidGlassPalette.current
        LiquidGlassCard(accentGlow = glass.accentAmber, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SettingSwitchRow(
                    title = "Download Notifications",
                    subtitle = "Ongoing download progress, completion & pause alerts",
                    checked = prefs.notifDownloadsEnabled,
                    testTag = "notif_downloads_switch",
                    onCheckedChange = {
                        onNotificationPrefsChange(
                            it,
                            prefs.notifUploadsEnabled,
                            prefs.notifStorageWarningsEnabled,
                            prefs.notifRecoveryEnabled
                        )
                    }
                )
                HorizontalDivider()
                SettingSwitchRow(
                    title = "Upload Notifications",
                    subtitle = "TeraBox queue progress, retries & remote verification alerts",
                    checked = prefs.notifUploadsEnabled,
                    testTag = "notif_uploads_switch",
                    onCheckedChange = {
                        onNotificationPrefsChange(
                            prefs.notifDownloadsEnabled,
                            it,
                            prefs.notifStorageWarningsEnabled,
                            prefs.notifRecoveryEnabled
                        )
                    }
                )
                HorizontalDivider()
                SettingSwitchRow(
                    title = "Storage Warnings",
                    subtitle = "Alerts when sandbox nears cap, Safe Headroom shrinks, or PAUSED_CAP triggers",
                    checked = prefs.notifStorageWarningsEnabled,
                    testTag = "notif_storage_switch",
                    onCheckedChange = {
                        onNotificationPrefsChange(
                            prefs.notifDownloadsEnabled,
                            prefs.notifUploadsEnabled,
                            it,
                            prefs.notifRecoveryEnabled
                        )
                    }
                )
                HorizontalDivider()
                SettingSwitchRow(
                    title = "Error & Recovery Notifications",
                    subtitle = "Reboot recovery status, Android 15+ Tap-to-Resume & foreground-service timeout alerts",
                    checked = prefs.notifRecoveryEnabled,
                    testTag = "notif_recovery_switch",
                    onCheckedChange = {
                        onNotificationPrefsChange(
                            prefs.notifDownloadsEnabled,
                            prefs.notifUploadsEnabled,
                            prefs.notifStorageWarningsEnabled,
                            it
                        )
                    }
                )
                HorizontalDivider()
                OutlinedButton(
                    onClick = onOpenNotifications,
                    modifier = Modifier.fillMaxWidth().testTag("open_alerts_center_button")
                ) {
                    Icon(Icons.Filled.Notifications, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("View Active Alerts & History")
                }
            }
        }
    }
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    topic: HelpTopic? = null,
    testTag: String? = null,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f, fill = false))
                if (topic != null) InfoIconButton(topic = topic)
            }
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = if (testTag != null) Modifier.testTag(testTag) else Modifier
        )
    }
}
