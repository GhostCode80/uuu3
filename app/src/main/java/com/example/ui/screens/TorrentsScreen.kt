package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PauseCircleOutline
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlayCircleOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.DriveEntity
import com.example.data.FileLifecycleStage
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.WarningAmber
import com.example.data.DashboardProgressSummary
import com.example.data.DriveProtocol
import com.example.data.TorrentEntity
import com.example.data.TorrentFileEntity
import com.example.data.TorrentFilePriority
import com.example.data.TorrentProgressMetrics
import com.example.data.TorrentState
import com.example.data.LedgerFileStatus
import com.example.data.TorrentTaskLedgerEntity
import com.example.data.TorrentTrackerInfo
import com.example.diagnostics.DownloadSpeedLogger
import com.example.protocol.TeraBoxCloudProvider
import com.example.torrent.ProfileSwitchState
import com.example.torrent.TorrentCloudService
import com.example.torrent.TorrentEngineProfile
import com.example.torrent.TorrentFileStorage
import com.example.torrent.TorrentTrackers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.example.ui.components.ActiveTaskBanner
import com.example.ui.components.CategoryTagsDialog
import com.example.ui.components.EditTrackersDialog
import com.example.ui.components.EmptyStateView
import com.example.ui.components.GlassBadge
import com.example.ui.components.GlowingProgressBar
import com.example.ui.components.HelpTopic
import com.example.ui.components.InfoIconButton
import com.example.ui.components.LiquidGlassCard
import com.example.ui.components.PillBadge
import com.example.ui.components.PreviewFilesPickerDialog
import com.example.ui.components.RemoveTorrentDialog
import com.example.ui.components.RenameTorrentDialog
import com.example.ui.components.TorrentFolderTreeList
import com.example.ui.components.SectionHeader
import com.example.ui.components.SetLocationDialog
import com.example.ui.components.TORRENT_CATEGORY_PRESETS
import com.example.ui.components.TorrentActionSheet
import com.example.ui.components.TorrentOptionsDialog
import com.example.ui.components.formatBytes
import com.example.ui.components.formatSpeed
import com.example.ui.theme.AirAmber
import com.example.ui.theme.AirTeal
import com.example.ui.theme.LocalLiquidGlassPalette
import java.util.Locale

private enum class TorrentFilter(val label: String) {
    ALL("All"), ACTIVE("Active"), COMPLETED("Done"), PAUSED("Paused")
}

private fun formatEta(seconds: Long): String = when {
    seconds < 0L -> "∞"
    seconds < 60L -> "${seconds}s"
    seconds < 3600L -> "${seconds / 60}m ${seconds % 60}s"
    else -> "${seconds / 3600}h ${(seconds % 3600) / 60}m"
}

@Composable
fun TorrentsScreen(
    drives: List<DriveEntity>,
    torrents: List<TorrentEntity>,
    inspectedFiles: List<TorrentFileEntity>,
    trackersByTorrent: Map<String, List<TorrentTrackerInfo>>,
    speedHistory: List<TorrentCloudService.SpeedSample>,
    sandboxUsedBytes: Long,
    sandboxCapGb: Int,
    srtfWindowSize: Int,
    maxDownloadKbps: Int,
    maxUploadKbps: Int,
    serviceStatus: String,
    initialMagnet: String?,
    onConsumeInitialMagnet: () -> Unit,
    onAddTorrent: (magnetOrUri: String, name: String, targetDrive: DriveEntity?, cloudPath: String, sequential: Boolean, toCloud: Boolean, fastestFirst: Boolean) -> Unit,
    onPauseTorrent: (TorrentEntity) -> Unit,
    onResumeTorrent: (TorrentEntity) -> Unit,
    onPauseAll: () -> Unit,
    onResumeAll: () -> Unit,
    onRecheck: (TorrentEntity) -> Unit,
    onToggleSequential: (TorrentEntity, Boolean) -> Unit,
    onToggleFastestFirst: (TorrentEntity, Boolean) -> Unit,
    onAddTracker: (TorrentEntity, String) -> Unit,
    onBoostTrackers: (TorrentEntity) -> Unit,
    onBoostAll: () -> Unit,
    onUpdateSpeedLimits: (Int, Int) -> Unit,
    onRemoveTorrent: (TorrentEntity) -> Unit,
    onInspectTorrent: (TorrentEntity?) -> Unit,
    onChangeFilePriority: (TorrentFileEntity, TorrentFilePriority) -> Unit,
    onOpenLocalFile: (TorrentEntity, TorrentFileEntity) -> Unit,
    activeEngineProfile: TorrentEngineProfile = TorrentEngineProfile.SEQUENTIAL,
    profileSwitchState: ProfileSwitchState = ProfileSwitchState.Idle,
    onSwitchEngineProfile: (TorrentEngineProfile) -> Unit = {},
    autoUploadEnabled: Boolean = false,
    autoUploadSourceUri: String = "",
    conveyorStatus: TorrentCloudService.ConveyorStatus = TorrentCloudService.ConveyorStatus(),
    pagedFiles: List<TorrentFileEntity> = emptyList(),
    pagedTotalCount: Int = 0,
    pagedHasMore: Boolean = false,
    fileSearchQuery: String = "",
    fileStatusFilter: String = "ALL",
    onFileFilterChange: (String, String) -> Unit = { _, _ -> },
    onLoadMoreFiles: () -> Unit = {},
    onRetryQuarantined: (String, Int) -> Unit = { _, _ -> },
    lastTorrentAddMode: String = "CLOUD",
    onUpdateLastAddMode: (String) -> Unit = {},
    onOpenSystemFiles: () -> Unit = {},
    autoUploadDeleteAfter: Boolean = true,
    onConnectCloudDrive: () -> Unit = {},
    stalledTorrentIds: Set<String> = emptySet(),
    altLimitsActive: Boolean = false,
    onToggleAltMode: () -> Unit = {},
    onOpenSpeedSettings: () -> Unit = {},
    onForceStart: (TorrentEntity) -> Unit = {},
    onForceReannounce: (TorrentEntity) -> Unit = {},
    onSetLocation: (TorrentEntity, String) -> Unit = { _, _ -> },
    onRenameTorrent: (TorrentEntity, String) -> Unit = { _, _ -> },
    onReplaceTrackers: (TorrentEntity, String) -> Unit = { _, _ -> },
    onToggleFirstLastPieces: (TorrentEntity, Boolean) -> Unit = { _, _ -> },
    onSetTorrentOptions: (TorrentEntity, Int, Int, Float) -> Unit = { _, _, _, _ -> },
    onUpdateCategoryAndTags: (TorrentEntity, String, String, Boolean) -> Unit = { _, _, _, _ -> },
    onRemoveTorrentWithOption: (TorrentEntity, Boolean) -> Unit = { t, _ -> onRemoveTorrent(t) },
    onCopyText: (String, String) -> Unit = { _, _ -> },
    onGetMagnetUri: (TorrentEntity) -> String = { it.magnetOrUri },
    onExportTorrentToUri: (TorrentEntity, Uri) -> Unit = { _, _ -> },
    onOpenDestinationFolder: (TorrentEntity) -> Unit = {},
    onOpenTorrentDetails: (TorrentEntity) -> Unit = {},
    onVerifyAndSync: (TorrentEntity) -> Unit = {},
    ledgerByHash: Map<String, List<TorrentTaskLedgerEntity>> = emptyMap(),
    progressByTorrentId: Map<String, TorrentProgressMetrics> = emptyMap(),
    dashboardProgress: DashboardProgressSummary = DashboardProgressSummary(),
    hasRecoveryAlert: Boolean = false,
    onOpenNotifications: () -> Unit = {},
    autoSyncState: com.example.workers.AutoSyncState = com.example.workers.AutoSyncState(),
    onSyncNow: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val glass = LocalLiquidGlassPalette.current
    val speedLogEntries by DownloadSpeedLogger.entries.collectAsStateWithLifecycle()
    val speedSummary by DownloadSpeedLogger.summary.collectAsStateWithLifecycle()
    var showAddDialog by remember(initialMagnet) { mutableStateOf(initialMagnet != null) }
    var showLimitsDialog by remember { mutableStateOf(false) }
    var showSpeedLogDialog by remember { mutableStateOf(false) }
    var inspectedTorrent by remember { mutableStateOf<TorrentEntity?>(null) }
    var actionSheetTorrent by remember { mutableStateOf<TorrentEntity?>(null) }
    var removeDialogTorrent by remember { mutableStateOf<TorrentEntity?>(null) }
    var locationDialogTorrent by remember { mutableStateOf<TorrentEntity?>(null) }
    var renameDialogTorrent by remember { mutableStateOf<TorrentEntity?>(null) }
    var trackersDialogTorrent by remember { mutableStateOf<TorrentEntity?>(null) }
    var categoryDialogTorrent by remember { mutableStateOf<TorrentEntity?>(null) }
    var optionsDialogTorrent by remember { mutableStateOf<TorrentEntity?>(null) }
    var previewDialogTorrent by remember { mutableStateOf<TorrentEntity?>(null) }
    var exportTargetTorrent by remember { mutableStateOf<TorrentEntity?>(null) }
    var filter by remember { mutableStateOf(TorrentFilter.ALL) }
    var categoryFilter by remember { mutableStateOf("ALL") }

    val exportTorrentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/x-bittorrent")
    ) { uri ->
        val t = exportTargetTorrent
        if (uri != null && t != null) {
            onExportTorrentToUri(t, uri)
        }
        exportTargetTorrent = null
    }

    val availableCategories = remember(torrents) {
        val custom = torrents.map { it.category.trim() }.filter { it.isNotEmpty() }.distinct()
        (listOf("ALL") + (TORRENT_CATEGORY_PRESETS + custom).distinct())
    }

    val handedOffCount = remember(torrents) {
        torrents.count { it.downloadToCloud && it.stateEnum == TorrentState.UPLOADING && it.progress >= 0.999f }
    }
    val filtered = remember(torrents, filter, categoryFilter) {
        val byStatus = when (filter) {
            // Auto-hide 100%-downloaded cloud torrents that have already moved into the Uploads queue
            TorrentFilter.ALL -> torrents.filterNot {
                (it.downloadToCloud && it.stateEnum == TorrentState.UPLOADING && it.progress >= 0.999f) ||
                    (it.downloadToCloud && it.stateEnum == TorrentState.COMPLETED)
            }
            TorrentFilter.ACTIVE -> torrents.filter {
                it.stateEnum in listOf(TorrentState.DOWNLOADING, TorrentState.METADATA, TorrentState.QUEUED) ||
                    (it.stateEnum == TorrentState.UPLOADING && it.progress < 0.999f)
            }
            TorrentFilter.COMPLETED -> torrents.filter { it.stateEnum == TorrentState.COMPLETED }
            TorrentFilter.PAUSED -> torrents.filter { it.stateEnum in listOf(TorrentState.PAUSED, TorrentState.PAUSED_CAP, TorrentState.ERROR) }
        }
        if (categoryFilter == "ALL") byStatus
        else byStatus.filter { it.category.equals(categoryFilter, ignoreCase = true) }
    }

    val capBytes = conveyorStatus.sandboxCapBytes.takeIf { it > 0L } ?: (sandboxCapGb.toLong() * 1024L * 1024L * 1024L)
    val capFraction = if (capBytes > 0L) (sandboxUsedBytes.toFloat() / capBytes.toFloat()).coerceIn(0f, 1f) else 0f

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = Color.Transparent,
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { showAddDialog = true },
                icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                text = { Text("Add Torrent") },
                containerColor = glass.accentCyan,
                contentColor = glass.onAccent,
                modifier = Modifier
                    .padding(bottom = 84.dp)
                    .testTag("add_torrent_fab")
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = innerPadding.calculateBottomPadding()),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Top header bar with Notifications bell
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 720.dp)
                    .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Downloads",
                        style = MaterialTheme.typography.headlineSmall,
                        color = glass.textPrimary,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${torrents.size} torrent${if (torrents.size == 1) "" else "s"} • ${activeEngineProfile.label}",
                        style = MaterialTheme.typography.bodySmall,
                        color = glass.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    com.example.ui.components.SyncNowPillButton(
                        syncState = autoSyncState,
                        onClick = onSyncNow,
                        testTag = "downloads_sync_now_button"
                    )
                    IconButton(
                        onClick = onOpenNotifications,
                        modifier = Modifier.testTag("downloads_notifications_button")
                    ) {
                        if (hasRecoveryAlert) {
                            BadgedBox(badge = { Badge(containerColor = AirAmber) }) {
                                Icon(Icons.Filled.Notifications, contentDescription = "Notifications", tint = glass.textPrimary)
                            }
                        } else {
                            Icon(Icons.Filled.Notifications, contentDescription = "Notifications", tint = glass.textPrimary)
                        }
                    }
                }
            }
            val liveRealStorage by com.example.torrent.StorageCapacityMonitor.snapshot.collectAsStateWithLifecycle()
            if (liveRealStorage.realDeviceFreeBytes > 0L || capBytes > 0L) {
                val realFreeLabel = if (liveRealStorage.realDeviceFreeBytes > 0L) {
                    com.example.torrent.StorageCapacityMonitor.formatGb(liveRealStorage.realDeviceFreeBytes)
                } else "—"
                val effectiveLimit = liveRealStorage.effectiveSandboxLimitBytes.takeIf { it > 0L } ?: capBytes
                val limitLabel = com.example.torrent.StorageCapacityMonitor.formatGb(effectiveLimit)
                val usedLabel = com.example.torrent.StorageCapacityMonitor.formatGb(sandboxUsedBytes)
                val statusColor = when {
                    liveRealStorage.isLowRealStoragePaused -> AirAmber
                    liveRealStorage.isCappedByDeviceStorage -> AirAmber
                    else -> glass.textSecondary
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 720.dp)
                        .padding(horizontal = 16.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Phone Free: $realFreeLabel" + if (liveRealStorage.isLowRealStoragePaused) " (Paused)" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = statusColor,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Sandbox: $usedLabel / $limitLabel" + if (liveRealStorage.isCappedByDeviceStorage) " (Capped)" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (liveRealStorage.isCappedByDeviceStorage) AirAmber else glass.textSecondary,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            // Segmented Dual Engine Profile Toggle at top of Downloads
            com.example.ui.components.EngineProfileToggleBar(
                activeProfile = activeEngineProfile,
                switchState = profileSwitchState,
                onSelectProfile = onSwitchEngineProfile,
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 720.dp)
                    .padding(horizontal = 16.dp, vertical = 6.dp)
            )
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .widthIn(max = 720.dp),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 148.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Live Conveyor Status Banner
                item {
                    ConveyorStatusBanner(status = conveyorStatus)
                }

                // Persistent Active Task Banner (Room-backed)
                if (dashboardProgress.hasActiveTask) {
                    item(key = "torrents_active_task_banner") {
                        ActiveTaskBanner(
                            summary = dashboardProgress,
                            onClick = {
                                val target = torrents.firstOrNull { it.id == dashboardProgress.activeTorrentId }
                                if (target != null) {
                                    inspectedTorrent = target
                                    onInspectTorrent(target)
                                }
                            }
                        )
                    }
                }

                // Dashboard: Sandbox + Speed Graph + Global Controls (Liquid Glass)
                item {
                    LiquidGlassCard(
                        accentGlow = glass.accentCyan,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Icon(Icons.Filled.Storage, null, tint = glass.accentCyan, modifier = Modifier.size(20.dp))
                                    Text("Torrent Engine", style = MaterialTheme.typography.titleMedium, color = glass.textPrimary)
                                    InfoIconButton(topic = HelpTopic.SWARM_SPEED_TUNING)
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    TurtleModeTogglePill(
                                        active = altLimitsActive,
                                        onClick = onToggleAltMode,
                                        modifier = Modifier.testTag("torrents_turtle_toggle")
                                    )
                                    IconButton(onClick = onBoostAll, modifier = Modifier.testTag("boost_all_torrents_button")) {
                                        Icon(Icons.Filled.Bolt, contentDescription = "Boost trackers & peers", tint = glass.accentEmerald)
                                    }
                                    IconButton(onClick = onPauseAll) { Icon(Icons.Filled.PauseCircleOutline, contentDescription = "Pause all", tint = glass.textPrimary) }
                                    IconButton(onClick = onResumeAll) { Icon(Icons.Filled.PlayCircleOutline, contentDescription = "Resume all", tint = glass.textPrimary) }
                                    IconButton(onClick = onOpenSpeedSettings, modifier = Modifier.testTag("torrents_speed_settings_button")) {
                                        Icon(Icons.Filled.Tune, contentDescription = "Speed & rate limits", tint = glass.accentCyan)
                                    }
                                }
                            }
                            GlowingProgressBar(
                                progress = capFraction.coerceAtLeast(0.01f),
                                startColor = if (capFraction >= 0.92f) glass.accentRose else if (capFraction >= 0.8f) glass.accentAmber else glass.accentCyan,
                                endColor = if (capFraction >= 0.92f) glass.accentRose else glass.accentViolet
                            )
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(
                                    text = "Sandbox: ${formatBytes(sandboxUsedBytes)} / ${String.format(Locale.US, "%.1f", conveyorStatus.sandboxCapBytes / (1024f * 1024f * 1024f))} GB",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = serviceStatus,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            SpeedSparklineGraph(
                                samples = speedHistory,
                                modifier = Modifier.fillMaxWidth().height(56.dp)
                            )
                            DownloadSpeedSummaryStrip(
                                summary = speedSummary,
                                onOpenLog = { showSpeedLogDialog = true }
                            )
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "SRTF Window: top $srtfWindowSize • ↓ ${if (maxDownloadKbps == 0) "∞" else "$maxDownloadKbps KB/s"} • ↑ ${if (maxUploadKbps == 0) "∞" else "$maxUploadKbps KB/s"}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f)
                                )
                                InfoIconButton(topic = HelpTopic.SPEED_LOG_RECORDER)
                            }
                        }
                    }
                }

                // Status & Category Filter Chips
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            TorrentFilter.entries.forEach { f ->
                                FilterChip(
                                    selected = filter == f,
                                    onClick = { filter = f },
                                    label = { Text(f.label) }
                                )
                            }
                        }
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            availableCategories.forEach { cat ->
                                FilterChip(
                                    selected = categoryFilter.equals(cat, ignoreCase = true),
                                    onClick = { categoryFilter = cat },
                                    label = { Text(if (cat == "ALL") "All Categories" else "#$cat", style = MaterialTheme.typography.labelSmall) }
                                )
                            }
                        }
                    }
                }

                item {
                    SectionHeader(title = "DOWNLOAD QUEUE", trailing = "${filtered.size} ITEMS")
                }

                if (handedOffCount > 0 && (filter == TorrentFilter.ALL || filter == TorrentFilter.ACTIVE)) {
                    item(key = "handed_off_hint") {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "$handedOffCount finished download(s) moved to Transfers — local files kept until cloud upload is verified.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                            )
                        }
                    }
                }
                if (filtered.isEmpty()) {
                    item {
                        EmptyStateView(
                            icon = Icons.Filled.Download,
                            title = if (handedOffCount > 0) "Downloads Clear" else "No torrents here",
                            subtitle = if (handedOffCount > 0) {
                                "Finished downloads are now uploading in the Transfers tab."
                            } else {
                                "Add a magnet link, infohash, or .torrent file. Download straight to your phone or stream directly into a mounted cloud drive."
                            },
                            actionLabel = "Add Torrent",
                            onAction = { showAddDialog = true }
                        )
                    }
                } else {
                    items(filtered, key = { it.id }) { t ->
                        TorrentRowCard(
                            torrent = t,
                            targetLabel = if (t.downloadToCloud) {
                                drives.firstOrNull { it.id == t.targetDriveId }?.let { "${it.normalizedLetter}${t.targetCloudPath}" } ?: "Cloud"
                            } else "Device Storage",
                            ledgerEntries = ledgerByHash[t.infoHash.lowercase()].orEmpty(),
                            metrics = progressByTorrentId[t.id],
                            isStalledRecovering = t.id in stalledTorrentIds,
                            onClick = {
                                onInspectTorrent(t)
                                onOpenTorrentDetails(t)
                            },
                            onOpenMenu = { actionSheetTorrent = t },
                            onPause = { onPauseTorrent(t) },
                            onResume = { onResumeTorrent(t) },
                            onRemove = { removeDialogTorrent = t }
                        )
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        val writableCloudCandidates = drives.filter { it.isMounted && !it.readOnly && it.protocolEnum.supportsWrite }
        AddTorrentDialog(
            initialMagnet = initialMagnet.orEmpty(),
            writableDrives = writableCloudCandidates,
            autoUploadDeleteAfter = autoUploadDeleteAfter,
            activeProfile = activeEngineProfile,
            lastMode = lastTorrentAddMode,
            onModeSelected = onUpdateLastAddMode,
            onConnectCloudDrive = {
                onConsumeInitialMagnet()
                showAddDialog = false
                onConnectCloudDrive()
            },
            onAdd = { uriOrMag, name, target, path, seq, toCloud, fastest ->
                onAddTorrent(uriOrMag, name, target, path, seq, toCloud, fastest)
                onConsumeInitialMagnet()
                showAddDialog = false
            },
            onDismiss = {
                onConsumeInitialMagnet()
                showAddDialog = false
            }
        )
    }

    if (showLimitsDialog) {
        SpeedLimitsDialog(
            currentDlKbps = maxDownloadKbps,
            currentUlKbps = maxUploadKbps,
            onSave = { dl, ul -> onUpdateSpeedLimits(dl, ul); showLimitsDialog = false },
            onDismiss = { showLimitsDialog = false }
        )
    }

    if (showSpeedLogDialog) {
        FullDownloadLogDialog(
            entries = speedLogEntries,
            summary = speedSummary,
            onDismiss = { showSpeedLogDialog = false },
            onCopy = { copySpeedLogToClipboard(context) },
            onClearEntries = { DownloadSpeedLogger.clearEntries() },
            onResetAll = { DownloadSpeedLogger.resetAllRecords() }
        )
    }

    inspectedTorrent?.let { current ->
        val fresh = torrents.firstOrNull { it.id == current.id } ?: current
        val targetDrive = drives.firstOrNull { it.id == fresh.targetDriveId }
        val isTeraBoxTarget = fresh.downloadToCloud && targetDrive?.protocolEnum == DriveProtocol.TERABOX
        TorrentInspectorSheet(
            torrent = fresh,
            files = if (pagedFiles.isNotEmpty() || fileSearchQuery.isNotBlank() || fileStatusFilter != "ALL") pagedFiles else inspectedFiles,
            totalFileCount = if (pagedTotalCount > 0 || fileSearchQuery.isNotBlank() || fileStatusFilter != "ALL") pagedTotalCount else inspectedFiles.size,
            hasMoreFiles = pagedHasMore,
            fileSearchQuery = fileSearchQuery,
            fileStatusFilter = fileStatusFilter,
            isTeraBoxTarget = isTeraBoxTarget,
            srtfWindowSize = srtfWindowSize,
            trackers = trackersByTorrent[fresh.id].orEmpty(),
            speedHistory = speedHistory,
            onFileFilterChange = onFileFilterChange,
            onLoadMoreFiles = onLoadMoreFiles,
            onRetryQuarantined = { fIdx -> onRetryQuarantined(fresh.id, fIdx) },
            onChangePriority = onChangeFilePriority,
            onOpenLocalFile = { f -> onOpenLocalFile(fresh, f) },
            onPause = { onPauseTorrent(fresh) },
            onResume = { onResumeTorrent(fresh) },
            onRecheck = { onRecheck(fresh) },
            onToggleSequential = { onToggleSequential(fresh, it) },
            onToggleFastestFirst = { onToggleFastestFirst(fresh, it) },
            onAddTracker = { onAddTracker(fresh, it) },
            onBoostTrackers = { onBoostTrackers(fresh) },
            onDismiss = {
                inspectedTorrent = null
                onInspectTorrent(null)
            }
        )
    }

    actionSheetTorrent?.let { raw ->
        val fresh = torrents.firstOrNull { it.id == raw.id } ?: raw
        TorrentActionSheet(
            torrent = fresh,
            onDismiss = { actionSheetTorrent = null },
            onStart = { onResumeTorrent(fresh) },
            onStop = { onPauseTorrent(fresh) },
            onForceStart = { onForceStart(fresh) },
            onRemoveRequest = { removeDialogTorrent = fresh },
            onSetLocationRequest = { locationDialogTorrent = fresh },
            onRenameRequest = { renameDialogTorrent = fresh },
            onManageContent = {
                inspectedTorrent = fresh
                onInspectTorrent(fresh)
            },
            onOpenDestinationFolder = { onOpenDestinationFolder(fresh) },
            onEditTrackersRequest = { trackersDialogTorrent = fresh },
            onCategoryTagsRequest = { categoryDialogTorrent = fresh },
            onToggleAutoManage = { enabled -> onUpdateCategoryAndTags(fresh, fresh.category, fresh.tags, enabled) },
            onTorrentOptionsRequest = { optionsDialogTorrent = fresh },
            onPreviewFileRequest = {
                onInspectTorrent(fresh)
                previewDialogTorrent = fresh
            },
            onToggleSequential = { onToggleSequential(fresh, it) },
            onToggleFirstLastPieces = { onToggleFirstLastPieces(fresh, it) },
            onForceRecheck = { onRecheck(fresh) },
            onForceReannounce = { onForceReannounce(fresh) },
            onVerifyAndSync = { onVerifyAndSync(fresh) },
            onCopyName = { onCopyText("Torrent name", fresh.name) },
            onCopyInfoHash = { onCopyText("Info hash v1", fresh.infoHash) },
            onCopyMagnet = { onCopyText("Magnet link", onGetMagnetUri(fresh)) },
            onExportTorrent = {
                exportTargetTorrent = fresh
                val safeName = fresh.name.replace(Regex("[^a-zA-Z0-9._ -]"), "_").take(64).ifBlank { "torrent" }
                exportTorrentLauncher.launch("$safeName.torrent")
            }
        )
    }

    removeDialogTorrent?.let { t ->
        RemoveTorrentDialog(
            torrent = t,
            onConfirm = { deleteLocal -> onRemoveTorrentWithOption(t, deleteLocal) },
            onDismiss = { removeDialogTorrent = null }
        )
    }

    locationDialogTorrent?.let { t ->
        SetLocationDialog(
            torrent = t,
            onConfirm = { newPath -> onSetLocation(t, newPath) },
            onDismiss = { locationDialogTorrent = null }
        )
    }

    renameDialogTorrent?.let { t ->
        RenameTorrentDialog(
            torrent = t,
            onConfirm = { newName -> onRenameTorrent(t, newName) },
            onDismiss = { renameDialogTorrent = null }
        )
    }

    trackersDialogTorrent?.let { t ->
        val urls = trackersByTorrent[t.id].orEmpty().map { it.url }.distinct()
        EditTrackersDialog(
            torrent = t,
            initialTrackers = urls,
            onConfirm = { text -> onReplaceTrackers(t, text) },
            onDismiss = { trackersDialogTorrent = null }
        )
    }

    categoryDialogTorrent?.let { t ->
        CategoryTagsDialog(
            torrent = t,
            onConfirm = { cat, tags, auto -> onUpdateCategoryAndTags(t, cat, tags, auto) },
            onDismiss = { categoryDialogTorrent = null }
        )
    }

    optionsDialogTorrent?.let { t ->
        TorrentOptionsDialog(
            torrent = t,
            onConfirm = { dl, ul, ratio -> onSetTorrentOptions(t, dl, ul, ratio) },
            onDismiss = { optionsDialogTorrent = null }
        )
    }

    previewDialogTorrent?.let { t ->
        val files = if (inspectedFiles.isNotEmpty()) inspectedFiles else pagedFiles
        PreviewFilesPickerDialog(
            files = files,
            onPick = { f -> onOpenLocalFile(t, f) },
            onDismiss = { previewDialogTorrent = null }
        )
    }
}

@Composable
private fun SpeedSparklineGraph(
    samples: List<TorrentCloudService.SpeedSample>,
    modifier: Modifier = Modifier
) {
    val dlColor = MaterialTheme.colorScheme.primary
    val ulColor = AirTeal
    val gridColor = MaterialTheme.colorScheme.outlineVariant

    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        drawLine(gridColor, Offset(0f, h * 0.5f), Offset(w, h * 0.5f), strokeWidth = 1f)
        drawLine(gridColor, Offset(0f, h - 1f), Offset(w, h - 1f), strokeWidth = 1f)
        if (samples.size < 2) return@Canvas
        val maxVal = (samples.maxOfOrNull { maxOf(it.dlBps, it.ulBps) } ?: 1L).coerceAtLeast(1024L).toFloat()
        val step = w / (samples.size - 1).coerceAtLeast(1)
        val dlPath = Path()
        val ulPath = Path()
        samples.forEachIndexed { idx, s ->
            val x = idx * step
            val dy = h - (s.dlBps / maxVal) * (h - 6f) - 3f
            val uy = h - (s.ulBps / maxVal) * (h - 6f) - 3f
            if (idx == 0) { dlPath.moveTo(x, dy); ulPath.moveTo(x, uy) }
            else { dlPath.lineTo(x, dy); ulPath.lineTo(x, uy) }
        }
        drawPath(dlPath, color = dlColor, style = Stroke(width = 3f))
        drawPath(ulPath, color = ulColor, style = Stroke(width = 2.2f))
        val fillPath = Path().apply { addPath(dlPath); lineTo(w, h); lineTo(0f, h); close() }
        drawPath(fillPath, brush = Brush.verticalGradient(listOf(dlColor.copy(alpha = 0.25f), Color.Transparent)))
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TorrentRowCard(
    torrent: TorrentEntity,
    targetLabel: String,
    ledgerEntries: List<TorrentTaskLedgerEntity> = emptyList(),
    metrics: TorrentProgressMetrics? = null,
    isStalledRecovering: Boolean = false,
    onClick: () -> Unit,
    onOpenMenu: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onRemove: () -> Unit
) {
    val glass = LocalLiquidGlassPalette.current
    val state = torrent.stateEnum
    val badgeColor = when (state) {
        TorrentState.COMPLETED -> glass.accentEmerald
        TorrentState.DOWNLOADING -> glass.accentCyan
        TorrentState.UPLOADING -> glass.accentMagenta
        TorrentState.PAUSED_CAP, TorrentState.ERROR -> glass.accentRose
        else -> glass.accentAmber
    }
    val hasLedger = ledgerEntries.isNotEmpty()
    val ledgerTotalCount = ledgerEntries.size
    val ledgerUploadedCount = if (hasLedger) ledgerEntries.count { it.statusEnum == LedgerFileStatus.UPLOADED } else 0
    val ledgerTotalBytes = if (hasLedger) ledgerEntries.sumOf { it.sizeBytes.coerceAtLeast(0L) } else torrent.totalBytes
    val ledgerUploadedBytes = if (hasLedger) ledgerEntries.filter { it.statusEnum == LedgerFileStatus.UPLOADED }.sumOf { it.sizeBytes.coerceAtLeast(0L) } else torrent.downloadedBytes

    val dlFraction = metrics?.dlByteFraction ?: torrent.progress.coerceIn(0f, 1f)
    val ulFraction = metrics?.ulByteFraction ?: if (hasLedger && torrent.downloadToCloud) {
        if (ledgerTotalBytes > 0L) (ledgerUploadedBytes.toFloat() / ledgerTotalBytes.toFloat()).coerceIn(0f, 1f)
        else (ledgerUploadedCount.toFloat() / ledgerTotalCount.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
    } else 0f

    LiquidGlassCard(
        cornerRadius = 20.dp,
        accentGlow = badgeColor,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .combinedClickable(
                onClick = onClick,
                onLongClick = onOpenMenu
            )
            .testTag("torrent_card_${torrent.id}")
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(torrent.name, style = MaterialTheme.typography.titleSmall, color = glass.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        text = "$targetLabel • ETA ${formatEta(torrent.etaSeconds)} • R ${String.format(Locale.US, "%.2f", torrent.shareRatio)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = glass.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (torrent.category.isNotBlank()) {
                        GlassBadge("#${torrent.category}", glass.accentMagenta)
                    } else if (torrent.engineProfileEnum == TorrentEngineProfile.TRADITIONAL) {
                        GlassBadge("TRAD", glass.accentViolet)
                    } else if (torrent.fastestFirst) {
                        GlassBadge("SRTF", glass.accentEmerald)
                    } else {
                        GlassBadge("1× SEQ", glass.accentCyan)
                    }
                    val badgeLabel = if (state == TorrentState.COMPLETED && !torrent.downloadToCloud) {
                        "DONE"
                    } else {
                        state.label.uppercase()
                    }
                    GlassBadge(badgeLabel, badgeColor)
                    IconButton(onClick = onOpenMenu, modifier = Modifier.testTag("torrent_menu_${torrent.id}")) {
                        Icon(Icons.Filled.MoreVert, contentDescription = "Torrent actions", tint = glass.textSecondary)
                    }
                }
            }
            if (isStalledRecovering) {
                GlassBadge("Stalled — Auto-restarting...", glass.accentAmber)
            }
            // Dual persistent progress bars (DL + UL)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    val dlCountLabel = if (metrics != null && metrics.totalEligibleFiles > 0) {
                        "DL ${metrics.downloadedFiles}/${metrics.totalEligibleFiles}"
                    } else "DL"
                    Text(dlCountLabel, style = MaterialTheme.typography.labelSmall, color = glass.textSecondary)
                    Text(
                        text = "${String.format(Locale.US, "%.1f", dlFraction * 100f)}% • ${formatBytes(metrics?.downloadedBytes ?: torrent.downloadedBytes)} / ${formatBytes(metrics?.totalEligibleBytes ?: torrent.totalBytes)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = glass.accentCyan
                    )
                }
                GlowingProgressBar(
                    progress = dlFraction,
                    height = 6.dp,
                    startColor = glass.accentCyan,
                    endColor = glass.accentEmerald
                )
            }
            if (torrent.downloadToCloud) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        val ulCountLabel = if (metrics != null && metrics.totalEligibleFiles > 0) {
                            "UL ${metrics.uploadedFiles}/${metrics.totalEligibleFiles} verified"
                        } else if (hasLedger) {
                            "UL $ledgerUploadedCount/$ledgerTotalCount verified"
                        } else "UL"
                        Text(ulCountLabel, style = MaterialTheme.typography.labelSmall, color = glass.textSecondary)
                        Text(
                            text = "${String.format(Locale.US, "%.1f", ulFraction * 100f)}% • ${formatBytes(metrics?.uploadedBytes ?: ledgerUploadedBytes)} / ${formatBytes(metrics?.totalEligibleBytes ?: ledgerTotalBytes)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = glass.accentMagenta
                        )
                    }
                    GlowingProgressBar(
                        progress = ulFraction,
                        height = 6.dp,
                        startColor = glass.accentViolet,
                        endColor = glass.accentMagenta
                    )
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                val waitingBufferMsg = if (state == TorrentState.PAUSED_CAP) {
                    torrent.errorMessage.ifBlank { com.example.torrent.TorrentCloudService.STATUS_WAITING_FOR_UPLOAD_BUFFER }
                } else ""
                val activeInfo = when {
                    state == TorrentState.PAUSED_CAP -> waitingBufferMsg
                    metrics != null && metrics.liveUploadingFileName.isNotBlank() &&
                        (metrics.activeStage == FileLifecycleStage.UPLOADING || metrics.activeStage == FileLifecycleStage.REMOTE_VERIFICATION || metrics.liveUploadingCount > 0) -> {
                        val suffix = if (metrics.liveUploadingCount > 1) " (+${metrics.liveUploadingCount - 1})" else ""
                        "${metrics.activeStage.label}: ${metrics.liveUploadingFileName}$suffix"
                    }
                    metrics != null && metrics.liveDownloadingFileName.isNotBlank() -> {
                        "Downloading: ${metrics.liveDownloadingFileName}"
                    }
                    metrics != null && metrics.waitingUploadCount > 0 -> {
                        "Idle • Waiting for next slot"
                    }
                    torrent.downloadToCloud && metrics != null && metrics.totalEligibleFiles > 0 && metrics.uploadedFiles >= metrics.totalEligibleFiles -> {
                        "All ${metrics.totalEligibleFiles} files verified on cloud"
                    }
                    else -> "S:${torrent.seeds} P:${torrent.peers}"
                }
                Text(
                    text = activeInfo,
                    style = MaterialTheme.typography.labelSmall,
                    color = glass.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (torrent.downloadSpeedBps > 0L) {
                        Text("↓ ${formatSpeed(torrent.downloadSpeedBps)}", style = MaterialTheme.typography.labelSmall, color = glass.accentCyan, modifier = Modifier.padding(end = 4.dp))
                    }
                    if (state in listOf(TorrentState.PAUSED, TorrentState.PAUSED_CAP, TorrentState.ERROR)) {
                        IconButton(onClick = onResume) { Icon(Icons.Filled.PlayArrow, contentDescription = "Resume", tint = glass.accentEmerald) }
                    } else if (state != TorrentState.COMPLETED) {
                        IconButton(onClick = onPause) { Icon(Icons.Filled.Pause, contentDescription = "Pause", tint = glass.accentAmber) }
                    }
                    IconButton(onClick = onRemove) { Icon(Icons.Filled.DeleteOutline, contentDescription = "Remove", tint = glass.accentRose) }
                }
            }
            if (torrent.errorMessage.isNotBlank() && state != TorrentState.PAUSED_CAP) {
                Text(torrent.errorMessage, style = MaterialTheme.typography.bodySmall, color = glass.accentRose)
            }
        }
    }
}

private enum class AddTargetEngine(val label: String) {
    CLOUD("Cloud Drive"),
    PHONE("Phone Only"),
    BUILTIN_LOCAL("Local Sandbox")
}

private fun selectPrimaryCloudDrive(writableDrives: List<DriveEntity>): DriveEntity? {
    val remoteCloud = writableDrives.filter {
        it.protocolEnum.isBridgeCloud || it.protocolEnum in setOf(
            DriveProtocol.S3,
            DriveProtocol.WEBDAV,
            DriveProtocol.FTP,
            DriveProtocol.POOLED
        )
    }
    return remoteCloud.firstOrNull { it.protocolEnum == DriveProtocol.TERABOX }
        ?: remoteCloud.firstOrNull()
        ?: writableDrives.firstOrNull { it.protocolEnum != DriveProtocol.LOCAL }
}

@Composable
private fun AddTorrentDialog(
    initialMagnet: String,
    writableDrives: List<DriveEntity>,
    autoUploadDeleteAfter: Boolean,
    activeProfile: TorrentEngineProfile,
    lastMode: String,
    onModeSelected: (String) -> Unit,
    onConnectCloudDrive: () -> Unit,
    onAdd: (String, String, DriveEntity?, String, Boolean, Boolean, Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val cloudDrives = remember(writableDrives) {
        writableDrives.filter { it.protocolEnum != DriveProtocol.LOCAL }
    }
    val primaryCloudDrive = remember(writableDrives) {
        selectPrimaryCloudDrive(writableDrives)
    }
    var inputUri by remember { mutableStateOf(initialMagnet) }
    var name by remember { mutableStateOf("") }
    var cloudPath by remember { mutableStateOf("/Torrents") }
    var sequential by remember { mutableStateOf(activeProfile == TorrentEngineProfile.SEQUENTIAL) }
    var fastestFirst by remember { mutableStateOf(false) }
    var targetEngine by remember {
        mutableStateOf(
            when (lastMode) {
                "PHONE" -> AddTargetEngine.PHONE
                "BUILTIN_LOCAL" -> AddTargetEngine.BUILTIN_LOCAL
                else -> AddTargetEngine.CLOUD
            }
        )
    }
    var selectedDrive by remember(primaryCloudDrive, writableDrives) {
        mutableStateOf(primaryCloudDrive)
    }

    val context = LocalContext.current
    val dialogScope = rememberCoroutineScope()
    var copyingFile by remember { mutableStateOf(false) }

    val torrentFilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            copyingFile = true
            dialogScope.launch {
                val displayName = withContext(Dispatchers.IO) {
                    TorrentFileStorage.resolveDisplayName(context, uri)
                }
                val cached = withContext(Dispatchers.IO) {
                    TorrentFileStorage.cacheTorrentUri(context, uri)
                }
                inputUri = cached?.toURI()?.toString() ?: uri.toString()
                if (name.isBlank()) name = displayName
                copyingFile = false
            }
        }
    }

    val cleanupNote = if (autoUploadDeleteAfter) "Auto-Delete Local ON" else "Keep Local Copy"
    val flowPreview = when (targetEngine) {
        AddTargetEngine.CLOUD ->
            if (selectedDrive != null) "${activeProfile.label} profile → ${selectedDrive?.normalizedLetter}$cloudPath → $cleanupNote"
            else "Connect a Cloud Drive in Drives tab for automatic upload & cleanup"
        AddTargetEngine.PHONE -> "${activeProfile.label} profile → Local Phone Storage"
        AddTargetEngine.BUILTIN_LOCAL -> "${activeProfile.label} profile → Device Sandbox Only"
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Text("One-Tap Add Torrent")
                InfoIconButton(topic = HelpTopic.ONE_TAP_ADD)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AddTargetEngine.entries.forEach { mode ->
                        FilterChip(
                            selected = targetEngine == mode,
                            onClick = {
                                targetEngine = mode
                                onModeSelected(mode.name)
                            },
                            label = { Text(mode.label, style = MaterialTheme.typography.labelSmall) },
                            modifier = Modifier.testTag("add_mode_${mode.name.lowercase()}")
                        )
                    }
                }
                val bannerColor = if (targetEngine == AddTargetEngine.CLOUD && selectedDrive == null) AirAmber else AirTeal
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = bannerColor.copy(alpha = 0.11f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = flowPreview,
                        style = MaterialTheme.typography.labelSmall,
                        color = bannerColor,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                    )
                }
                OutlinedTextField(
                    value = inputUri,
                    onValueChange = { inputUri = it },
                    label = { Text("Magnet, Infohash, or .torrent URL/File") },
                    placeholder = { Text("magnet:?xt=urn:btih:... or https://.../file.torrent") },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth().testTag("torrent_magnet_input")
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            val text = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
                            if (text.isNotBlank()) inputUri = text
                        },
                        modifier = Modifier.weight(1f).testTag("add_torrent_paste_button")
                    ) {
                        Icon(Icons.Filled.ContentCopy, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Paste")
                    }
                    OutlinedButton(
                        onClick = { torrentFilePicker.launch(arrayOf("application/x-bittorrent", "*/*")) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Filled.FileOpen, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(".torrent")
                    }
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Label (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (targetEngine == AddTargetEngine.CLOUD) {
                    if (cloudDrives.isEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = AirAmber.copy(alpha = 0.12f),
                            border = BorderStroke(1.dp, AirAmber.copy(alpha = 0.35f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = "No cloud drive connected",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = AirAmber
                                )
                                Text(
                                    text = "Connect a Cloud Drive in the Drives tab so completed downloads auto-upload and free phone storage.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Button(
                                    onClick = onConnectCloudDrive,
                                    modifier = Modifier.fillMaxWidth().testTag("connect_cloud_drive_prompt_button")
                                ) {
                                    Text("Connect Cloud Drive")
                                }
                            }
                        }
                    } else {
                        Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            cloudDrives.forEach { d ->
                                FilterChip(
                                    selected = selectedDrive?.id == d.id,
                                    onClick = { selectedDrive = d },
                                    label = { Text("${d.normalizedLetter} ${d.name}") }
                                )
                            }
                        }
                        OutlinedTextField(
                            value = cloudPath,
                            onValueChange = { cloudPath = it },
                            label = { Text("Cloud Folder") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
                if (activeProfile == TorrentEngineProfile.SEQUENTIAL) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            Column(modifier = Modifier.weight(1f, fill = false)) {
                                Text("Fastest-First (SRTF)", style = MaterialTheme.typography.bodyMedium)
                                Text("4-episode window (<55%) • finishes fastest first", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            InfoIconButton(topic = HelpTopic.FASTEST_FIRST_SRTF)
                        }
                        Switch(checked = fastestFirst, onCheckedChange = { fastestFirst = it }, modifier = Modifier.testTag("add_torrent_fastest_switch"))
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            Text("Sequential order (OFF = Rarest-First)", style = MaterialTheme.typography.bodySmall)
                            InfoIconButton(topic = HelpTopic.SEQUENTIAL_MODE)
                        }
                        Switch(checked = sequential, onCheckedChange = { sequential = it })
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text("Download All at Once (qBittorrent Style)", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                            Text("Opt-in • bounded by real phone free storage", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(
                            checked = !sequential,
                            onCheckedChange = { allAtOnce ->
                                sequential = !allAtOnce
                                if (allAtOnce) fastestFirst = false
                            },
                            modifier = Modifier.testTag("add_torrent_all_at_once_switch")
                        )
                    }
                }
            }
        },
        confirmButton = {
            val isFile = inputUri.startsWith("content://", true) || inputUri.startsWith("file://", true)
            val isRemoteUrl = TorrentTrackers.isRemoteTorrentUrl(inputUri)
            val hash = TorrentCloudService.extractInfoHash(inputUri)
            val toCloud = targetEngine == AddTargetEngine.CLOUD
            Button(
                onClick = {
                    val label = name.trim().ifEmpty {
                        when {
                            hash.isNotBlank() -> "Torrent ${hash.take(8)}"
                            isRemoteUrl -> inputUri.substringAfterLast('/').substringBefore('?').removeSuffix(".torrent").ifBlank { "Remote Torrent" }
                            else -> "Torrent"
                        }
                    }
                    onModeSelected(targetEngine.name)
                    onAdd(
                        inputUri.trim(),
                        label,
                        if (toCloud) selectedDrive else null,
                        cloudPath.trim().ifEmpty { "/Torrents" },
                        sequential,
                        toCloud,
                        fastestFirst
                    )
                },
                enabled = !copyingFile && (isFile || isRemoteUrl || hash.isNotBlank()) && (!toCloud || selectedDrive != null),
                modifier = Modifier.testTag("add_torrent_confirm_button")
            ) {
                Text(if (copyingFile) "Loading..." else "Start")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun SpeedLimitsDialog(
    currentDlKbps: Int,
    currentUlKbps: Int,
    onSave: (Int, Int) -> Unit,
    onDismiss: () -> Unit
) {
    var dl by remember { mutableIntStateOf(currentDlKbps) }
    var ul by remember { mutableIntStateOf(currentUlKbps) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Text("Global Speed Limits")
                InfoIconButton(topic = HelpTopic.SPEED_LIMITS)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Max Download: ${if (dl == 0) "Unlimited" else "$dl KB/s"}", style = MaterialTheme.typography.bodyMedium)
                Slider(value = dl.toFloat(), onValueChange = { dl = (it.toInt() / 128) * 128 }, valueRange = 0f..20480f)
                Text("Max Upload: ${if (ul == 0) "Unlimited" else "$ul KB/s"}", style = MaterialTheme.typography.bodyMedium)
                Slider(value = ul.toFloat(), onValueChange = { ul = (it.toInt() / 64) * 64 }, valueRange = 0f..10240f)
            }
        },
        confirmButton = { Button(onClick = { onSave(dl, ul) }) { Text("Apply") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TorrentInspectorSheet(
    torrent: TorrentEntity,
    files: List<TorrentFileEntity>,
    totalFileCount: Int,
    hasMoreFiles: Boolean,
    fileSearchQuery: String,
    fileStatusFilter: String,
    isTeraBoxTarget: Boolean,
    srtfWindowSize: Int,
    trackers: List<TorrentTrackerInfo>,
    speedHistory: List<TorrentCloudService.SpeedSample>,
    onFileFilterChange: (String, String) -> Unit,
    onLoadMoreFiles: () -> Unit,
    onRetryQuarantined: (Int) -> Unit,
    onChangePriority: (TorrentFileEntity, TorrentFilePriority) -> Unit,
    onOpenLocalFile: (TorrentFileEntity) -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onRecheck: () -> Unit,
    onToggleSequential: (Boolean) -> Unit,
    onToggleFastestFirst: (Boolean) -> Unit,
    onAddTracker: (String) -> Unit,
    onBoostTrackers: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var tabIndex by remember { mutableIntStateOf(0) }
    var newTrackerUrl by remember { mutableStateOf("") }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(torrent.name, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            PrimaryTabRow(selectedTabIndex = tabIndex) {
                Tab(selected = tabIndex == 0, onClick = { tabIndex = 0 }, text = { Text("Overview") })
                Tab(selected = tabIndex == 1, onClick = { tabIndex = 1 }, text = { Text("Files ($totalFileCount)") })
                Tab(selected = tabIndex == 2, onClick = { tabIndex = 2 }, text = { Text("Trackers (${trackers.size})") })
            }

            when (tabIndex) {
                0 -> {
                    SpeedSparklineGraph(speedHistory, Modifier.fillMaxWidth().height(64.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Filled.Speed, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                        Text(
                            "↓ ${formatSpeed(torrent.downloadSpeedBps)} • ↑ ${formatSpeed(torrent.uploadSpeedBps)} • ETA ${formatEta(torrent.etaSeconds)}",
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                    Text(
                        "Downloaded: ${formatBytes(torrent.downloadedBytes)} / ${formatBytes(torrent.totalBytes)} • Uploaded: ${formatBytes(torrent.uploadedBytes)} (Ratio ${String.format(Locale.US, "%.2f", torrent.shareRatio)})",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        "Swarm: ${torrent.seeds} seeds, ${torrent.peers} peers • Mode: ${if (torrent.downloadToCloud) "Cloud Stream" else "Device Storage"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = AirTeal
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Text("Hash: ${torrent.infoHash.take(18)}…", style = MaterialTheme.typography.labelSmall)
                        IconButton(onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("InfoHash", torrent.infoHash))
                        }) { Icon(Icons.Filled.ContentCopy, contentDescription = "Copy hash") }
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Icon(Icons.Filled.Bolt, null, tint = AirTeal, modifier = Modifier.size(16.dp))
                                Text("Fastest-First (Min-Time)", style = MaterialTheme.typography.bodyMedium)
                                InfoIconButton(topic = HelpTopic.FASTEST_FIRST_SRTF)
                            }
                            Text(
                                "SRTF • Top $srtfWindowSize files active • 2s re-rank",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = torrent.fastestFirst,
                            onCheckedChange = onToggleFastestFirst,
                            modifier = Modifier.testTag("inspector_fastest_first_switch")
                        )
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            Text("Sequential download", style = MaterialTheme.typography.bodyMedium)
                            InfoIconButton(topic = HelpTopic.SEQUENTIAL_MODE)
                        }
                        Switch(checked = torrent.sequential, onCheckedChange = onToggleSequential)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(onClick = onRecheck, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Filled.Refresh, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Recheck")
                        }
                        Button(
                            onClick = if (torrent.stateEnum == TorrentState.PAUSED) onResume else onPause,
                            modifier = Modifier.weight(1f)
                        ) { Text(if (torrent.stateEnum == TorrentState.PAUSED) "Resume" else "Pause") }
                    }
                }
                1 -> {
                    // Quick toggle bar right above the file list as well
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilterChip(
                            selected = torrent.fastestFirst,
                            onClick = { onToggleFastestFirst(!torrent.fastestFirst) },
                            leadingIcon = { Icon(Icons.Filled.Bolt, null, Modifier.size(16.dp)) },
                            label = { Text("Fastest-First (Min-Time)", style = MaterialTheme.typography.labelSmall) },
                            modifier = Modifier.testTag("files_fastest_first_chip")
                        )
                        FilterChip(
                            selected = torrent.sequential,
                            onClick = { onToggleSequential(!torrent.sequential) },
                            label = { Text("Sequential", style = MaterialTheme.typography.labelSmall) },
                            modifier = Modifier.testTag("files_sequential_chip")
                        )
                    }
                    OutlinedTextField(
                        value = fileSearchQuery,
                        onValueChange = { onFileFilterChange(it, fileStatusFilter) },
                        placeholder = { Text("Search files in torrent...") },
                        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = "Search files") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("inspector_file_search_input")
                    )
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(
                            "ALL" to "All",
                            "QUEUED" to "Queued",
                            "DOWNLOADING" to "Downloading",
                            "UPLOADING" to "Uploading",
                            "DONE" to "Done",
                            "SKIPPED" to "Skipped"
                        ).forEach { (key, label) ->
                            FilterChip(
                                selected = fileStatusFilter == key,
                                onClick = { onFileFilterChange(fileSearchQuery, key) },
                                label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                                modifier = Modifier.testTag("inspector_filter_${key.lowercase()}")
                            )
                        }
                    }
                    if (files.isEmpty()) {
                        Text(
                            if (totalFileCount == 0 && fileSearchQuery.isBlank() && fileStatusFilter == "ALL")
                                "Waiting for torrent metadata from DHT/peers…"
                            else "No files match your filter.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        TorrentFolderTreeList(
                            torrent = torrent,
                            files = files,
                            totalFileCount = totalFileCount,
                            hasMoreFiles = hasMoreFiles,
                            isTeraBoxTarget = isTeraBoxTarget,
                            onLoadMoreFiles = onLoadMoreFiles,
                            onRetryQuarantined = onRetryQuarantined,
                            onChangePriority = onChangePriority,
                            onOpenLocalFile = onOpenLocalFile,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
                2 -> {
                    OutlinedButton(
                        onClick = onBoostTrackers,
                        modifier = Modifier.fillMaxWidth().testTag("boost_trackers_button")
                    ) {
                        Icon(Icons.Filled.Bolt, contentDescription = null, tint = AirTeal, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Boost Fast Public Trackers & Re-announce")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = newTrackerUrl,
                            onValueChange = { newTrackerUrl = it },
                            placeholder = { Text("udp://tracker.opentrackr.org:1337/announce") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(onClick = {
                            if (newTrackerUrl.isNotBlank()) {
                                onAddTracker(newTrackerUrl)
                                newTrackerUrl = ""
                            }
                        }) { Text("Add") }
                    }
                    HorizontalDivider()
                    if (trackers.isEmpty()) {
                        Text("Using DHT/PEX/LSD peer discovery (no trackers reported yet).", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        LazyColumn(modifier = Modifier.height(220.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            itemsIndexed(trackers, key = { idx, tr -> "${idx}_${tr.tier}_${tr.url}" }) { _, tr ->
                                Surface(color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f), shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
                                    Text("T${tr.tier}  ${tr.url}", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(10.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
