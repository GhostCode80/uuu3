package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.FolderSpecial
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.AppPreferences
import com.example.data.ConnectionLogEntity
import com.example.data.DriveEntity
import com.example.diagnostics.AppEventLogger
import com.example.diagnostics.DownloadSpeedLogger
import com.example.ui.components.HelpTopic
import com.example.ui.components.InfoIconButton
import com.example.ui.components.PillBadge
import com.example.ui.components.SectionHeader
import com.example.ui.components.formatBytes
import com.example.ui.components.formatRelativeDate
import com.example.ui.components.openBatteryOptimizationPrompt
import com.example.ui.components.openOemAutoStartSettings
import com.example.ui.components.rememberIsIgnoringBatteryOptimizations
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.Slider
import com.example.ui.components.GlassIconSquircle
import com.example.ui.components.LiquidGlassCard
import com.example.ui.theme.AirAmber
import com.example.ui.theme.AirTeal
import com.example.ui.theme.GlassCyan
import com.example.ui.theme.GlassTextPrimary
import com.example.ui.theme.GlassTextSecondary
import com.example.ui.theme.GlassViolet
import com.example.ui.viewmodel.CacheStats
import com.example.workers.UploadSchedulerState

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
    onWakeLockChange: (Boolean) -> Unit,
    onAlwaysAwakeChange: (Boolean) -> Unit = {},
    onAutoRestartStalledChange: (Boolean) -> Unit = {},
    onAutoUploadChange: (Boolean, String, String, Boolean) -> Unit,
    onRunAutoUploadNow: () -> Unit,
    onSaveCredsChange: (Boolean) -> Unit,
    onThemeModeChange: (String) -> Unit,
    onUplinkGuardChange: (Boolean) -> Unit = {},
    activeEngineProfile: com.example.torrent.TorrentEngineProfile = com.example.torrent.TorrentEngineProfile.SEQUENTIAL,
    profileSwitchState: com.example.torrent.ProfileSwitchState = com.example.torrent.ProfileSwitchState.Idle,
    onSwitchEngineProfile: (com.example.torrent.TorrentEngineProfile) -> Unit = {},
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
        seedRatioLimit: Float
    ) -> Unit = { _, _, _, _, _, _, _, _, _, _ -> },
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
    onSaveWatchdogSettings: (enabled: Boolean, minSpeedKbps: Int, checkIntervalSec: Int, pauseDurationSec: Int, gracePeriodSec: Int) -> Unit = { _, _, _, _, _ -> },
    uploadSchedulerState: UploadSchedulerState = UploadSchedulerState(),
    onMaxConcurrentUploadsChange: (Int) -> Unit = {},
    onUploadBandwidthLimitChange: (Int) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val appEvents by AppEventLogger.events.collectAsStateWithLifecycle()
    val speedLogEntries by DownloadSpeedLogger.entries.collectAsStateWithLifecycle()
    val speedSummary by DownloadSpeedLogger.summary.collectAsStateWithLifecycle()
    var eventFilterIndex by remember { mutableStateOf(0) }
    var showAllEventsDialog by remember { mutableStateOf(false) }
    var showAllSpeedLogsDialog by remember { mutableStateOf(false) }
    var showClearSandboxDialog by remember { mutableStateOf(false) }
    val filteredAppEvents = remember(appEvents, eventFilterIndex) {
        filterAppEvents(appEvents, eventFilterIndex)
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

    if (showAllEventsDialog) {
        FullEventLogDialog(
            events = appEvents,
            onDismiss = { showAllEventsDialog = false },
            onCopyAll = { copyEventLogToClipboard(context) },
            onClear = { AppEventLogger.clear() }
        )
    }

    if (showAllSpeedLogsDialog) {
        FullDownloadLogDialog(
            entries = speedLogEntries,
            summary = speedSummary,
            onDismiss = { showAllSpeedLogsDialog = false },
            onCopy = { copySpeedLogToClipboard(context) },
            onClearEntries = { DownloadSpeedLogger.clearEntries() },
            onResetAll = { DownloadSpeedLogger.resetAllRecords() }
        )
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
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 112.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // qBittorrent Engine Settings (Speed & Rate Limits, Connection & Network)
            item {
                LiquidGlassCard(
                    accentGlow = GlassCyan,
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
                                GlassIconSquircle(Icons.Outlined.Speed, GlassCyan, size = 40.dp, iconSize = 20.dp)
                                Column {
                                    Text("Engine Speed & Network", style = MaterialTheme.typography.titleMedium, color = GlassTextPrimary)
                                    Text("qBittorrent-style limits, schedule, proxy & IP filter", style = MaterialTheme.typography.bodySmall, color = GlassTextSecondary)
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
                                Icon(Icons.Outlined.Hub, contentDescription = null, tint = GlassViolet, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Connection", maxLines = 1)
                            }
                        }
                        OutlinedButton(
                            onClick = onOpenBlackBoxLogs,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth().testTag("open_blackbox_logs_button")
                        ) {
                            Icon(Icons.Outlined.Terminal, contentDescription = null, tint = GlassCyan, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Event Log & Diagnostics (Black-Box)", maxLines = 1)
                        }
                    }
                }
            }

            // Device Profile & Live Stability Card
            item { DeviceHealthCard() }

            // Battery Optimization Exemption (prevents background kills on low-RAM devices)
            item {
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
                            text = "Exempting UK Uploader 2 from Android battery optimization and enabling Auto-Start prevents Tecno/HiOS Phone Master from killing active downloads, TeraBox uploads, and PC Remote Control after 24+ hours or a phone restart.",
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
                            var minSpeed by remember(prefs.stallMinSpeedKbps) { mutableStateOf(prefs.stallMinSpeedKbps.coerceIn(10, 500).toFloat()) }
                            var minSpeedText by remember(prefs.stallMinSpeedKbps) { mutableStateOf(prefs.stallMinSpeedKbps.coerceIn(10, 500).toString()) }
                            var durationSec by remember(prefs.stallCheckIntervalSec) { mutableStateOf(prefs.stallCheckIntervalSec.coerceIn(5, 300).toFloat()) }
                            var durationText by remember(prefs.stallCheckIntervalSec) { mutableStateOf(prefs.stallCheckIntervalSec.coerceIn(5, 300).toString()) }
                            var pauseSec by remember(prefs.stallPauseDurationSec) { mutableStateOf(prefs.stallPauseDurationSec.coerceIn(1, 60).toFloat()) }
                            var pauseText by remember(prefs.stallPauseDurationSec) { mutableStateOf(prefs.stallPauseDurationSec.coerceIn(1, 60).toString()) }
                            var graceSec by remember(prefs.stallGracePeriodSec) { mutableStateOf(prefs.stallGracePeriodSec.coerceIn(5, 300).toFloat()) }

                            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                // Minimum Download Speed Threshold (10–500 KB/s, default 30)
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        "Minimum Download Speed Threshold (KB/s)",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = GlassTextPrimary,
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
                                        modifier = Modifier
                                            .width(108.dp)
                                            .testTag("watchdog_min_speed_input")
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

                                // Low-Speed Duration Before Restart (seconds, default 20s)
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        "Low-Speed Duration Before Restart (seconds)",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = GlassTextPrimary,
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
                                        modifier = Modifier
                                            .width(96.dp)
                                            .testTag("watchdog_duration_input")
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

                                // Pause Cooldown (seconds, default 3s)
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        "Pause Cooldown (seconds)",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = GlassTextPrimary,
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
                                        modifier = Modifier
                                            .width(96.dp)
                                            .testTag("watchdog_pause_cooldown_input")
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

                                // Initial Grace Period (default 15s)
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("Initial Grace Period", style = MaterialTheme.typography.labelMedium, color = GlassTextPrimary)
                                    Text("${graceSec.toInt()}s", style = MaterialTheme.typography.labelMedium, color = GlassCyan)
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
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (ignoringBattery) {
                                OutlinedButton(
                                    onClick = { openBatteryOptimizationPrompt(context) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("battery_optimization_button")
                                ) {
                                    Text("Battery OK", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            } else {
                                Button(
                                    onClick = { openBatteryOptimizationPrompt(context) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("battery_optimization_button")
                                ) {
                                    Text("Unrestricted Battery", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            OutlinedButton(
                                onClick = { openOemAutoStartSettings(context) },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("oem_autostart_button")
                            ) {
                                Text("Auto-Start Settings", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }

            // Android System Mount card (DocumentsProvider)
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

            // LRU Streaming Cache & Torrent Sandbox Cap
            item { SectionHeader(title = "LRU STREAMING CACHE & SANDBOX", trailing = "${cacheStats.fileCount} FILES") }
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
                        HorizontalDivider()
                        val capLabel = String.format(java.util.Locale.US, "%.1f GB", prefs.effectiveSandboxCapGbFloat)
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "Torrent Sandbox Cap: $capLabel (DRAINING at 92%, resumes <80%)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f)
                            )
                            InfoIconButton(topic = HelpTopic.SANDBOX_CAP_SLIDER)
                        }
                        Slider(
                            value = prefs.torrentSandboxCapMb.toFloat().coerceIn(1024f, 20480f),
                            onValueChange = { raw ->
                                val snapped = ((raw / 512f).toInt() * 512).coerceIn(1024, 20480)
                                onSandboxCapMbChange(snapped)
                            },
                            valueRange = 1024f..20480f,
                            steps = 37,
                            modifier = Modifier.testTag("sandbox_cap_slider")
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Current sandbox: ${formatBytes(sandboxUsedBytes)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                OutlinedButton(
                                    onClick = { showClearSandboxDialog = true },
                                    modifier = Modifier.testTag("clear_sandbox_temp_button")
                                ) {
                                    Icon(Icons.Filled.CleaningServices, null, Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Clear Sandbox Temp")
                                }
                                InfoIconButton(topic = HelpTopic.CLEAR_SANDBOX_TEMP)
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
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Max Simultaneous Uploads",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium
                                )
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
                            Text(
                                text = "Upload Speed Limit: $ulLabel",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium
                            )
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
                        // Dual Torrent Engine Profile Switch + Separate Traditional Settings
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
                        com.example.ui.components.EngineProfileToggleBar(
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
                                color = com.example.ui.theme.GlassCyan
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

            // Auto-Upload Watcher (WorkManager)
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
                            OutlinedButton(onClick = { watcherPicker.launch(null) }, modifier = Modifier.weight(1f)) {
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

            // PC Remote Control (Embedded Local Web Server)
            item { SectionHeader(title = "PC REMOTE CONTROL (WEB UI)") }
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

            // Preferences
            item { SectionHeader(title = "POWER, MOUNT & SECURITY") }
            item {
                Card(
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SettingSwitchRow(
                            title = "Battery Wake-Lock (Keep Awake)",
                            subtitle = "Always held during active downloads/uploads; toggle keeps CPU awake when idle",
                            checked = prefs.wakeLockEnabled,
                            topic = HelpTopic.WAKE_LOCK,
                            onCheckedChange = onWakeLockChange
                        )
                        HorizontalDivider()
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
                            subtitle = "Reconnect saved drives when UK Uploader 2 opens",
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
                        HorizontalDivider()
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Appearance", style = MaterialTheme.typography.titleSmall)
                                InfoIconButton(topic = HelpTopic.THEME_MODE)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf("DARK" to "Dark", "LIGHT" to "Light", "SYSTEM" to "System").forEach { (key, label) ->
                                    FilterChip(
                                        selected = prefs.themeMode == key,
                                        onClick = { onThemeModeChange(key) },
                                        label = { Text(label) }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            item {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = AirTeal.copy(alpha = 0.12f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Filled.Security, null, tint = AirTeal)
                        Text(
                            text = "Direct device-to-cloud & P2P transfers. Zero relay servers, zero tracking, Keystore-encrypted tokens.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            // Download & Speed Log Recorder
            item {
                DownloadSpeedLogCard(
                    entries = speedLogEntries,
                    summary = speedSummary,
                    onCopy = { copySpeedLogToClipboard(context) },
                    onViewAll = { showAllSpeedLogsDialog = true },
                    onClear = { DownloadSpeedLogger.clearEntries() }
                )
            }

            // In-App Event Log (Crashes, Android 11 Exit Reasons, Memory, Storage, Torrent & Cloud)
            item {
                EventLogHeaderRow(
                    eventCount = appEvents.size,
                    onCopyAll = { copyEventLogToClipboard(context) },
                    onViewAll = { showAllEventsDialog = true },
                    onClear = { AppEventLogger.clear() }
                )
            }
            item {
                EventFilterBar(
                    selectedIndex = eventFilterIndex,
                    onSelect = { eventFilterIndex = it }
                )
            }
            if (filteredAppEvents.isEmpty()) {
                item {
                    Text(
                        text = "No matching events recorded yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                }
            } else {
                items(filteredAppEvents.take(10), key = { "ev_${it.id}" }) { event ->
                    AppEventRow(event)
                }
            }

            // Diagnostics Connection Logs
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SectionHeader(title = "CONNECTION LOGS", modifier = Modifier.weight(1f))
                    InfoIconButton(topic = HelpTopic.CONNECTION_LOGS)
                    if (logs.isNotEmpty()) {
                        TextButton(onClick = onClearLogs) { Text("Clear") }
                    }
                }
            }
            if (logs.isEmpty()) {
                item {
                    Text(
                        text = "No connection events recorded yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                }
            } else {
                items(logs.take(12), key = { it.id }) { log ->
                    Card(
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                if (log.success) Icons.Filled.CheckCircle else Icons.Filled.ErrorOutline,
                                contentDescription = null,
                                tint = if (log.success) AirTeal else MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(18.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(log.driveName, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    PillBadge(log.protocol, MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Text(
                                    "${log.message} • ${formatRelativeDate(log.timestampMs)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (log.latencyMs > 0L) {
                                Text("${log.latencyMs}ms", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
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
