package com.example

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.torrent.TorrentFileStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.DriveEntity
import com.example.data.DriveProtocol
import com.example.data.TorrentState
import com.example.data.TransferStatus
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import com.example.ui.components.AmbientMeshBackground
import com.example.ui.components.GlassDockItem
import com.example.ui.components.LiquidGlassCapsuleDock
import com.example.ui.screens.AddEditDriveSheet
import com.example.ui.screens.CloudHubScreen
import com.example.ui.screens.ConnectionSettingsDialog
import com.example.ui.screens.DiagnosticsHubScreen
import com.example.ui.screens.DrivesScreen
import com.example.ui.screens.ExplorerScreen
import com.example.ui.screens.NotificationsDialog
import com.example.ui.screens.SettingsCategory
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.SpeedSettingsDialog
import com.example.ui.screens.StorageMonitorScreen
import com.example.ui.screens.TeraBoxLoginDialog
import com.example.ui.screens.TeraBoxWebBrowserDialog
import com.example.ui.screens.TorrentsScreen
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.ui.screens.TorrentDetailsScreen
import com.example.ui.theme.AirMountTheme
import com.example.ui.theme.LocalLiquidGlassPalette
import com.example.ui.viewmodel.AirMountViewModel
import com.example.ui.viewmodel.AppTab

class MainActivity : ComponentActivity() {
    private val viewModel: AirMountViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val incomingMagnet = intent?.dataString?.takeIf { it.startsWith("magnet:", ignoreCase = true) }
        val tapToResume = intent?.getBooleanExtra(com.example.torrent.BootRecoveryPolicy.EXTRA_TAP_TO_RESUME, false) == true
        if (incomingMagnet != null) {
            com.example.diagnostics.AppEventLogger.info(
                com.example.diagnostics.EventCategory.UI_ACTION,
                "App launched via incoming magnet intent"
            )
        }
        if (tapToResume) {
            com.example.diagnostics.AppEventLogger.info(
                com.example.diagnostics.EventCategory.UI_ACTION,
                "App launched via tap-to-resume intent"
            )
        }
        setContent {
            val prefs by viewModel.preferences.collectAsStateWithLifecycle()
            AirMountTheme(themeMode = prefs.themeMode) {
                AirMountRoot(viewModel = viewModel, incomingMagnet = incomingMagnet, tapToResume = tapToResume)
            }
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(com.example.torrent.BootRecoveryPolicy.EXTRA_TAP_TO_RESUME, false)) {
            viewModel.resumeAfterUserTap()
        }
    }
}

@Composable
private fun AirMountRoot(
    viewModel: AirMountViewModel,
    incomingMagnet: String? = null,
    tapToResume: Boolean = false
) {
    val drives by viewModel.drives.collectAsStateWithLifecycle()
    val transfers by viewModel.transfers.collectAsStateWithLifecycle()
    val torrents by viewModel.torrents.collectAsStateWithLifecycle()
    val inspectedFiles by viewModel.inspectedTorrentFiles.collectAsStateWithLifecycle()
    val trackersByTorrent by viewModel.trackersByTorrent.collectAsStateWithLifecycle()
    val speedHistory by viewModel.torrentSpeedHistory.collectAsStateWithLifecycle()
    val sandboxUsedBytes by viewModel.sandboxUsedBytes.collectAsStateWithLifecycle()
    val sandboxStorageSnapshot by viewModel.sandboxStorageSnapshot.collectAsStateWithLifecycle()
    val serviceStatus by viewModel.torrentServiceStatus.collectAsStateWithLifecycle()
    val conveyorStatus by viewModel.conveyorStatus.collectAsStateWithLifecycle()
    val pagedFiles by viewModel.pagedFiles.collectAsStateWithLifecycle()
    val pagedTotalCount by viewModel.pagedTotalCount.collectAsStateWithLifecycle()
    val pagedHasMore by viewModel.pagedHasMore.collectAsStateWithLifecycle()
    val fileSearchQuery by viewModel.fileSearchQuery.collectAsStateWithLifecycle()
    val fileStatusFilter by viewModel.fileStatusFilter.collectAsStateWithLifecycle()
    val logs by viewModel.connectionLogs.collectAsStateWithLifecycle()
    val prefs by viewModel.preferences.collectAsStateWithLifecycle()
    val currentTab by viewModel.currentTab.collectAsStateWithLifecycle()
    val explorerOpen by viewModel.explorerOpen.collectAsStateWithLifecycle()
    val explorerState by viewModel.explorerState.collectAsStateWithLifecycle()
    val editorState by viewModel.editorState.collectAsStateWithLifecycle()
    val imagePreview by viewModel.imagePreview.collectAsStateWithLifecycle()
    val syncState by viewModel.syncState.collectAsStateWithLifecycle()
    val cacheStats by viewModel.cacheStats.collectAsStateWithLifecycle()
    val testingConnection by viewModel.testingConnection.collectAsStateWithLifecycle()
    val testResult by viewModel.testResult.collectAsStateWithLifecycle()
    val activeEngineProfile by viewModel.activeEngineProfile.collectAsStateWithLifecycle()
    val profileSwitchState by viewModel.profileSwitchState.collectAsStateWithLifecycle()
    val pcRemoteState by viewModel.pcRemoteState.collectAsStateWithLifecycle()
    val stalledTorrentIds by viewModel.stalledTorrentIds.collectAsStateWithLifecycle()
    val stalledTransferIds by viewModel.stalledTransferIds.collectAsStateWithLifecycle()
    val conflictUiStates by viewModel.conflictUiStates.collectAsStateWithLifecycle()
    val isBulkVerifyingIdentical by viewModel.isBulkVerifyingIdentical.collectAsStateWithLifecycle()
    val altLimitsActive by viewModel.altLimitsActive.collectAsStateWithLifecycle()
    val ledgerByHash by viewModel.ledgerByHash.collectAsStateWithLifecycle()
    val progressByTorrentId by viewModel.progressByTorrentId.collectAsStateWithLifecycle()
    val dashboardProgress by viewModel.dashboardProgress.collectAsStateWithLifecycle()
    val freeInternalBytes by viewModel.freeInternalBytes.collectAsStateWithLifecycle()
    val safStagingSnapshot by viewModel.safStagingSnapshot.collectAsStateWithLifecycle()
    val blackBoxEvents by viewModel.blackBoxEvents.collectAsStateWithLifecycle()
    val diagnosticsReport by viewModel.diagnosticsReport.collectAsStateWithLifecycle()
    val diagnosticsAnalyzing by viewModel.diagnosticsAnalyzing.collectAsStateWithLifecycle()
    val blackBoxLogsBytes by viewModel.blackBoxLogsBytes.collectAsStateWithLifecycle()
    val uploadSchedulerState by viewModel.uploadSchedulerState.collectAsStateWithLifecycle()
    val reconcileStatus by viewModel.reconcileStatus.collectAsStateWithLifecycle()
    val autoSyncState by viewModel.autoSyncState.collectAsStateWithLifecycle()
    val allTorrentFiles by viewModel.allTorrentFiles.collectAsStateWithLifecycle()
    val liveTorrentProgress by viewModel.liveTorrentProgress.collectAsStateWithLifecycle()

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> viewModel.setUiStarted(true)
                Lifecycle.Event.ON_STOP -> viewModel.setUiStarted(false)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.setUiStarted(false)
        }
    }

    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        com.example.diagnostics.AppEventLogger.info(
            com.example.diagnostics.EventCategory.UI_ACTION,
            "POST_NOTIFICATIONS permission result: granted=$granted"
        )
    }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(Unit) {
        viewModel.snackbar.collect { msg -> snackbarHostState.showSnackbar(msg) }
    }

    var sheetOpen by remember { mutableStateOf(false) }
    var teraBoxLoginOpen by remember { mutableStateOf(false) }
    var reLoginTeraBoxDrive by remember { mutableStateOf<DriveEntity?>(null) }
    var webBrowserTeraBoxDrive by remember { mutableStateOf<DriveEntity?>(null) }
    var editingDrive by remember { mutableStateOf<DriveEntity?>(null) }
    var initialProtocol by remember { mutableStateOf<DriveProtocol?>(null) }
    var pendingMagnet by remember(incomingMagnet) { mutableStateOf(incomingMagnet) }
    var showSpeedSettingsDialog by remember { mutableStateOf(false) }
    var showConnectionSettingsDialog by remember { mutableStateOf(false) }
    var showNotificationsDialog by remember { mutableStateOf(false) }
    var settingsInitialCategory by remember { mutableStateOf<SettingsCategory?>(null) }
    var showDiagnosticsOverlay by remember { mutableStateOf(false) }
    var showStorageMonitorOverlay by remember { mutableStateOf(false) }
    var detailsTorrentId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(incomingMagnet) {
        if (incomingMagnet != null) viewModel.selectTab(AppTab.DOWNLOADS)
    }
    LaunchedEffect(tapToResume) {
        if (tapToResume) {
            viewModel.resumeAfterUserTap()
            viewModel.selectTab(AppTab.DOWNLOADS)
        }
    }

    val rootContext = LocalContext.current
    val rootScope = rememberCoroutineScope()
    val quickTorrentFilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            rootScope.launch {
                val cached = withContext(Dispatchers.IO) {
                    TorrentFileStorage.cacheTorrentUri(rootContext, uri)
                }
                pendingMagnet = cached?.toURI()?.toString() ?: uri.toString()
                viewModel.selectTab(AppTab.DOWNLOADS)
            }
        }
    }

    val activeTransferCount = remember(transfers) {
        transfers.count { it.statusEnum == TransferStatus.RUNNING || it.statusEnum == TransferStatus.QUEUED }
    }
    val activeTorrentCount = remember(torrents) {
        torrents.count { it.stateEnum in listOf(TorrentState.DOWNLOADING, TorrentState.UPLOADING, TorrentState.METADATA) }
    }

    val mountedDriveCount = remember(drives) {
        drives.count { it.isMounted }
    }

    BackHandler(enabled = (detailsTorrentId != null || showDiagnosticsOverlay || showStorageMonitorOverlay || explorerOpen || currentTab != AppTab.DOWNLOADS) && !sheetOpen && editorState == null && imagePreview == null && !showNotificationsDialog) {
        when {
            detailsTorrentId != null -> detailsTorrentId = null
            showDiagnosticsOverlay -> showDiagnosticsOverlay = false
            showStorageMonitorOverlay -> showStorageMonitorOverlay = false
            explorerOpen -> viewModel.closeExplorer()
            else -> viewModel.selectTab(AppTab.DOWNLOADS)
        }
    }

    detailsTorrentId?.let { tid ->
        val targetTorrent = torrents.firstOrNull { it.id == tid }
        if (targetTorrent != null) {
            val detailFiles = remember(allTorrentFiles, tid) {
                allTorrentFiles.filter { it.torrentId == tid }
            }
            AmbientMeshBackground {
                Scaffold(
                    snackbarHost = { SnackbarHost(snackbarHostState) },
                    containerColor = Color.Transparent,
                    contentWindowInsets = WindowInsets.statusBars
                ) { innerPadding ->
                    TorrentDetailsScreen(
                        torrent = targetTorrent,
                        files = detailFiles,
                        metrics = progressByTorrentId[tid],
                        liveProgress = liveTorrentProgress[targetTorrent.infoHash.lowercase()],
                        activeUploadSlots = uploadSchedulerState.activeSlots,
                        reconcileStatus = reconcileStatus,
                        onBack = { detailsTorrentId = null },
                        onVerifyAndSync = { viewModel.reconcileTorrent(targetTorrent.id) },
                        onChangePriority = { f, pr -> viewModel.changeTorrentFilePriority(f, pr) },
                        onRetryFile = { fIdx -> viewModel.retryQuarantinedFile(targetTorrent.id, fIdx) },
                        onOpenLocalFile = { f -> viewModel.openLocalTorrentFile(targetTorrent, f) },
                        modifier = Modifier.padding(innerPadding)
                    )
                }
            }
            return
        } else {
            detailsTorrentId = null
        }
    }

    AmbientMeshBackground {
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isExpanded = maxWidth >= 700.dp

        val mainContent: @Composable (Modifier) -> Unit = { mod ->
            if (showDiagnosticsOverlay) {
                DiagnosticsHubScreen(
                    prefs = prefs,
                    blackBoxEvents = blackBoxEvents,
                    report = diagnosticsReport,
                    isAnalyzing = diagnosticsAnalyzing,
                    logsFolderBytes = blackBoxLogsBytes,
                    connectionLogs = logs,
                    onRunAnalysis = { viewModel.runDiagnosticsAnalysis() },
                    onExportReport = { viewModel.exportBlackBoxReport() },
                    onClearBlackBoxLogs = { viewModel.clearBlackBoxLogs() },
                    onClearConnectionLogs = { viewModel.clearLogs() },
                    onOpenNotifications = { showNotificationsDialog = true },
                    onBack = { showDiagnosticsOverlay = false },
                    modifier = mod
                )
            } else if (showStorageMonitorOverlay) {
                val fallbackReserveBytes = com.example.torrent.SandboxStoragePolicy.resolveProtectedReserveBytes(
                    configuredSafeHeadroomMb = prefs.safeHeadroomMb,
                    mandatoryFloorBytes = com.example.torrent.SandboxStoragePolicy.MIN_FLOOR_BYTES
                )
                val liveSnapshot = sandboxStorageSnapshot ?: com.example.torrent.SandboxStoragePolicy.computeSnapshot(
                    mode = prefs.sandboxLimitModeEnum,
                    manualLimitMb = prefs.torrentSandboxCapMb,
                    totalPhoneStorageBytes = 0L,
                    availablePhysicalStorageBytes = if (freeInternalBytes > 0L) freeInternalBytes else Long.MAX_VALUE,
                    currentSandboxUsageBytes = sandboxUsedBytes,
                    protectedReserveBytes = fallbackReserveBytes,
                    mandatorySafetyFloorBytes = com.example.torrent.SandboxStoragePolicy.MIN_FLOOR_BYTES
                )
                StorageMonitorScreen(
                    prefs = prefs,
                    torrents = torrents,
                    activeEngineProfile = activeEngineProfile,
                    snapshot = liveSnapshot,
                    freeInternalBytes = freeInternalBytes,
                    safStagingSnapshot = safStagingSnapshot,
                    onOpenStorageSettings = {
                        showStorageMonitorOverlay = false
                        settingsInitialCategory = SettingsCategory.STORAGE
                        viewModel.selectTab(AppTab.SETTINGS)
                    },
                    onOpenNotifications = { showNotificationsDialog = true },
                    onBack = { showStorageMonitorOverlay = false },
                    modifier = mod
                )
            } else if (explorerOpen) {
                ExplorerScreen(
                    drives = drives,
                    state = explorerState,
                    editorState = editorState,
                    imagePreview = imagePreview,
                    confirmBeforeDelete = prefs.confirmBeforeDelete,
                    onSelectDrive = { viewModel.openDriveInExplorer(it) },
                    onNavigatePath = { viewModel.navigateToPath(it) },
                    onNavigateUp = {
                        if (!viewModel.navigateUp()) viewModel.closeExplorer()
                        true
                    },
                    onRefresh = { viewModel.refreshExplorer() },
                    onSearchChange = { viewModel.setSearchQuery(it) },
                    onSortChange = { viewModel.setSortOption(it) },
                    onToggleGrid = { viewModel.toggleGridView() },
                    onToggleSelect = { viewModel.toggleSelection(it) },
                    onClearSelection = { viewModel.clearSelection() },
                    onOpenFile = { d, f -> viewModel.openFile(d, f) },
                    onCreateFolder = { d, n -> viewModel.createFolder(d, n) },
                    onCreateTextFile = { d, n, c -> viewModel.createTextFile(d, n, c) },
                    onRename = { d, f, n -> viewModel.renameItem(d, f, n) },
                    onDelete = { d, list -> viewModel.deleteItems(d, list) },
                    onCopyOrMove = { d, list, move -> viewModel.copyToClipboard(d, list, move) },
                    onPaste = { viewModel.pasteClipboard(it) },
                    onClearClipboard = { viewModel.clearClipboard() },
                    onImportUri = { d, uri -> viewModel.importUri(d, uri) },
                    onPinOffline = { d, f -> viewModel.pinFileOffline(d, f) },
                    onShare = { d, f -> viewModel.shareOrOpenExternally(d, f) },
                    onSaveEditor = { viewModel.saveEditorContent(it) },
                    onDismissEditor = { viewModel.dismissEditor() },
                    onDismissImage = { viewModel.dismissImagePreview() },
                    onGoToDrives = { viewModel.closeExplorer() },
                    modifier = mod
                )
            } else {
                when (currentTab) {
                    AppTab.DOWNLOADS -> TorrentsScreen(
                        drives = drives,
                        torrents = torrents,
                        inspectedFiles = inspectedFiles,
                        trackersByTorrent = trackersByTorrent,
                        speedHistory = speedHistory,
                        sandboxUsedBytes = sandboxUsedBytes,
                        sandboxCapGb = prefs.torrentSandboxCapGb,
                        srtfWindowSize = prefs.srtfWindowSize,
                        maxDownloadKbps = prefs.maxDownloadKbps,
                        maxUploadKbps = prefs.maxUploadKbps,
                        serviceStatus = serviceStatus,
                        initialMagnet = pendingMagnet,
                        onConsumeInitialMagnet = { pendingMagnet = null },
                        onAddTorrent = { m, n, d, p, s, toCloud, fastest -> viewModel.addTorrent(m, n, d, p, s, toCloud, fastest) },
                        onPauseTorrent = { viewModel.pauseTorrent(it) },
                        onResumeTorrent = { viewModel.resumeTorrent(it) },
                        onPauseAll = { viewModel.pauseAllTorrents() },
                        onResumeAll = { viewModel.resumeAllTorrents() },
                        onRecheck = { viewModel.recheckTorrent(it) },
                        onToggleSequential = { t, seq -> viewModel.toggleTorrentSequential(t, seq) },
                        onToggleFastestFirst = { t, enabled -> viewModel.toggleTorrentFastestFirst(t, enabled) },
                        onAddTracker = { t, url -> viewModel.addTorrentTracker(t, url) },
                        onBoostTrackers = { t -> viewModel.boostTorrentTrackers(t) },
                        onBoostAll = { viewModel.boostAllTorrents() },
                        onUpdateSpeedLimits = { dl, ul -> viewModel.updateSpeedLimits(dl, ul) },
                        onRemoveTorrent = { viewModel.removeTorrent(it) },
                        onInspectTorrent = { viewModel.inspectTorrent(it) },
                        onChangeFilePriority = { f, pr -> viewModel.changeTorrentFilePriority(f, pr) },
                        onOpenLocalFile = { t, f -> viewModel.openLocalTorrentFile(t, f) },
                        activeEngineProfile = activeEngineProfile,
                        profileSwitchState = profileSwitchState,
                        onSwitchEngineProfile = { viewModel.switchTorrentEngineProfile(it) },
                        autoUploadEnabled = prefs.autoUploadEnabled,
                        autoUploadSourceUri = prefs.autoUploadSourceUri,
                        conveyorStatus = conveyorStatus,
                        pagedFiles = pagedFiles,
                        pagedTotalCount = pagedTotalCount,
                        pagedHasMore = pagedHasMore,
                        fileSearchQuery = fileSearchQuery,
                        fileStatusFilter = fileStatusFilter,
                        onFileFilterChange = { q, f -> viewModel.setFileQueryAndFilter(q, f) },
                        onLoadMoreFiles = { viewModel.loadNextFilePage() },
                        onRetryQuarantined = { tId, fIdx -> viewModel.retryQuarantinedFile(tId, fIdx) },
                        lastTorrentAddMode = prefs.lastTorrentAddMode,
                        onUpdateLastAddMode = { viewModel.updateLastTorrentAddMode(it) },
                        onOpenSystemFiles = { viewModel.openSystemFilesPicker() },
                        autoUploadDeleteAfter = prefs.autoUploadDeleteAfter,
                        onConnectCloudDrive = {
                            viewModel.selectTab(AppTab.DRIVES)
                        },
                        stalledTorrentIds = stalledTorrentIds,
                        altLimitsActive = altLimitsActive,
                        onToggleAltMode = { viewModel.toggleAltMode() },
                        onOpenSpeedSettings = { showSpeedSettingsDialog = true },
                        onForceStart = { viewModel.forceStartTorrent(it) },
                        onForceReannounce = { viewModel.forceReannounceTorrent(it) },
                        onSetLocation = { t, path -> viewModel.setTorrentLocation(t, path) },
                        onRenameTorrent = { t, name -> viewModel.renameTorrent(t, name) },
                        onReplaceTrackers = { t, text -> viewModel.replaceTorrentTrackers(t, text) },
                        onToggleFirstLastPieces = { t, en -> viewModel.toggleFirstLastPiecesFirst(t, en) },
                        onSetTorrentOptions = { t, dl, ul, ratio -> viewModel.setTorrentOptions(t, dl, ul, ratio) },
                        onUpdateCategoryAndTags = { t, cat, tags, auto -> viewModel.updateTorrentCategoryAndTags(t, cat, tags, auto) },
                        onRemoveTorrentWithOption = { t, delLocal -> viewModel.removeTorrent(t, delLocal) },
                        onCopyText = { label, text -> viewModel.copyTextToClipboard(label, text) },
                        ledgerByHash = ledgerByHash,
                        progressByTorrentId = progressByTorrentId,
                        dashboardProgress = dashboardProgress,
                        onGetMagnetUri = { viewModel.getMagnetUriForCopy(it) },
                        onExportTorrentToUri = { t, uri -> viewModel.exportTorrentToUri(t, uri) },
                        onOpenDestinationFolder = { viewModel.openTorrentDestinationFolder(it) },
                        onOpenTorrentDetails = { detailsTorrentId = it.id },
                        onVerifyAndSync = { viewModel.reconcileTorrent(it.id) },
                        hasRecoveryAlert = prefs.bootRecoveryNeedsUserTap,
                        onOpenNotifications = { showNotificationsDialog = true },
                        autoSyncState = autoSyncState,
                        onSyncNow = { viewModel.triggerSyncNow(forceRemoteRefresh = true) },
                        modifier = mod
                    )
                    AppTab.CLOUD -> CloudHubScreen(
                        activeTransferCount = activeTransferCount,
                        hasRecoveryAlert = prefs.bootRecoveryNeedsUserTap,
                        onOpenNotifications = { showNotificationsDialog = true },
                        drives = drives,
                        transfers = transfers,
                        syncState = syncState,
                        autoSyncState = autoSyncState,
                        onSyncNow = { viewModel.triggerSyncNow(forceRemoteRefresh = true) },
                        onCancelTransfer = { viewModel.cancelTransfer(it) },
                        onRetryTransfer = { viewModel.retryTransfer(it) },
                        onReplaceConflict = { viewModel.replaceConflictTransfer(it) },
                        onDeleteRemoteConflict = { viewModel.deleteRemoteConflictTransfer(it) },
                        onSkipAndVerifyConflict = { viewModel.skipAndVerifyConflictTransfer(it) },
                        conflictUiStates = conflictUiStates,
                        isBulkVerifyingIdentical = isBulkVerifyingIdentical,
                        onBulkVerifyIdentical = { viewModel.bulkVerifyIdenticalTransfers() },
                        onClearFinished = { viewModel.clearFinishedTransfers() },
                        onClearHistory = { viewModel.clearCompletedHistory() },
                        onUpdateSyncSelection = { s, sp, t, tp -> viewModel.updateSyncSelection(s, sp, t, tp) },
                        onRunCompare = { viewModel.runFolderCompare() },
                        onExecuteSync = { viewModel.executeSyncMissingOrNewer() },
                        stalledTransferIds = stalledTransferIds,
                        modifier = mod
                    )
                    AppTab.DRIVES -> DrivesScreen(
                        drives = drives,
                        cacheBytes = cacheStats.bytesUsed,
                        activeTransferCount = activeTransferCount,
                        onOpenDrive = { viewModel.openDriveInExplorer(it) },
                        onToggleMount = { viewModel.toggleMount(it) },
                        onAddDrive = { proto ->
                            if (proto == DriveProtocol.TERABOX) {
                                teraBoxLoginOpen = true
                            } else {
                                editingDrive = null
                                initialProtocol = proto
                                sheetOpen = true
                            }
                        },
                        onTeraBoxLogin = { teraBoxLoginOpen = true },
                        onQuickAddMagnet = {
                            pendingMagnet = ""
                            viewModel.selectTab(AppTab.DOWNLOADS)
                        },
                        onQuickPickTorrentFile = {
                            quickTorrentFilePicker.launch(arrayOf("application/x-bittorrent", "*/*"))
                        },
                        onEditDrive = { drive ->
                            editingDrive = drive
                            initialProtocol = drive.protocolEnum
                            sheetOpen = true
                        },
                        onDeleteDrive = { viewModel.deleteDrive(it) },
                        onCopyDriveCookie = { drive, ndusOnly -> viewModel.copyDriveCookies(drive, ndusOnly) },
                        onReLoginTeraBox = { drive ->
                            reLoginTeraBoxDrive = drive
                            teraBoxLoginOpen = true
                        },
                        onOpenTeraBoxWeb = { drive -> webBrowserTeraBoxDrive = drive },
                        onOpenSystemFiles = { viewModel.openSystemFilesPicker() },
                        modifier = mod
                    )
                    AppTab.SETTINGS -> SettingsScreen(
                        drives = drives,
                        prefs = prefs,
                        cacheStats = cacheStats,
                        logs = logs,
                        onOpenSystemFiles = { viewModel.openSystemFilesPicker() },
                        onClearCache = { viewModel.clearAllCache() },
                        onClearLogs = { viewModel.clearLogs() },
                        onWifiOnlyChange = { viewModel.updateWifiOnly(it) },
                        onConfirmDeleteChange = { viewModel.updateConfirmDelete(it) },
                        onDefaultReadOnlyChange = { viewModel.updateDefaultReadOnly(it) },
                        onAutoMountChange = { viewModel.updateAutoMount(it) },
                        onCacheLimitChange = { viewModel.updateCacheLimitMb(it) },
                        onSandboxCapChange = { viewModel.updateTorrentSandboxCapGb(it) },
                        onSandboxCapMbChange = { viewModel.updateTorrentSandboxCapMb(it) },
                        onSrtfWindowSizeChange = { viewModel.updateSrtfWindowSize(it) },
                        onSkipSidecarChange = { viewModel.updateSkipSidecarMetadata(it) },
                        onDownloadSubtitlesLastChange = { viewModel.updateDownloadSubtitlesLast(it) },
                        onClearSandboxTemp = { viewModel.clearSandboxTemp() },
                        sandboxUsedBytes = sandboxUsedBytes,
                        sandboxStorageSnapshot = sandboxStorageSnapshot,
                        onApplySandboxStoragePolicy = { mode, mb -> viewModel.applySandboxStoragePolicy(mode, mb) },
                        onApplySafeHeadroomMb = { viewModel.applySafeHeadroomMb(it) },
                        onWakeLockChange = { viewModel.updateWakeLock(it) },
                        onAlwaysAwakeChange = { viewModel.updateAlwaysAwakeMode(it) },
                        onKeepTransfersActiveChange = { viewModel.updateKeepTransfersActive(it) },
                        onAutoResumeAfterRebootChange = { viewModel.updateAutoResumeAfterReboot(it) },
                        onResumeAfterUserTap = { viewModel.resumeAfterUserTap() },
                        onAutoRestartStalledChange = { viewModel.updateAutoRestartStalled(it) },
                        onAutoUploadChange = { en, src, dst, del -> viewModel.updateAutoUploadConfig(en, src, dst, del) },
                        onRunAutoUploadNow = { viewModel.runAutoUploadNow() },
                        onSaveCredsChange = { viewModel.updateSaveCreds(it) },
                        onThemeModeChange = { viewModel.updateThemeMode(it) },
                        onUplinkGuardChange = { viewModel.updateUplinkGuard(it) },
                        activeEngineProfile = activeEngineProfile,
                        profileSwitchState = profileSwitchState,
                        onSwitchEngineProfile = { viewModel.switchTorrentEngineProfile(it) },
                        onSaveTraditionalSettings = { maxActiveT, maxActiveD, maxPerConn, maxGlobConn, dlKbps, ulKbps, maxSimFiles, pieceSel, seedBeh, seedRatio, adaptiveEn, adaptLowPct, adaptHighPct, adaptLowLim, adaptMidLim, adaptHighLim ->
                            viewModel.saveTraditionalSettings(
                                maxActiveT,
                                maxActiveD,
                                maxPerConn,
                                maxGlobConn,
                                dlKbps,
                                ulKbps,
                                maxSimFiles,
                                pieceSel,
                                seedBeh,
                                seedRatio,
                                adaptiveEn,
                                adaptLowPct,
                                adaptHighPct,
                                adaptLowLim,
                                adaptMidLim,
                                adaptHighLim
                            )
                        },
                        pcRemoteState = pcRemoteState,
                        onRemoteEnabledChange = { viewModel.updateRemoteServerEnabled(it) },
                        onRemoteStartStop = { viewModel.setRemoteServerRunning(it) },
                        onRemotePortSave = { viewModel.updateRemoteServerPort(it) },
                        onRemotePinSet = { viewModel.setRemoteServerPin(it) },
                        onRemotePinClear = { viewModel.clearRemoteServerPin() },
                        altLimitsActive = altLimitsActive,
                        onToggleAltMode = { viewModel.toggleAltMode() },
                        onOpenSpeedSettings = { showSpeedSettingsDialog = true },
                        onOpenConnectionSettings = { showConnectionSettingsDialog = true },
                        onOpenBlackBoxLogs = {
                            viewModel.refreshBlackBoxStats()
                            showDiagnosticsOverlay = true
                        },
                        onClearBlackBoxLogs = { viewModel.clearBlackBoxLogs() },
                        onDiagLoggingEnabledChange = { viewModel.updateDiagLoggingEnabled(it) },
                        onDiagDetailLevelChange = { viewModel.updateDiagDetailLevel(it) },
                        onDiagMaxStorageMbChange = { viewModel.updateDiagMaxStorageMb(it) },
                        onSaveWatchdogSettings = { en, minKb, checkS, pauseS, graceS ->
                            viewModel.saveWatchdogSettings(en, minKb, checkS, pauseS, graceS)
                        },
                        uploadSchedulerState = uploadSchedulerState,
                        onMaxConcurrentUploadsChange = { viewModel.updateMaxConcurrentUploads(it) },
                        onUploadBandwidthLimitChange = { viewModel.updateUploadBandwidthLimitKbps(it) },
                        onAutoReplaceIncompleteChange = { viewModel.updateAutoReplaceIncompleteUploads(it) },
                        onAutoVerifyIdenticalChange = { viewModel.updateAutoVerifyIdenticalRemoteFiles(it) },
                        onSafStagingBudgetMbChange = { viewModel.updateSafStagingBudgetMb(it) },
                        safStagingSnapshot = safStagingSnapshot,
                        initialCategory = settingsInitialCategory,
                        onConsumeInitialCategory = { settingsInitialCategory = null },
                        onOpenCloudDrives = {
                            viewModel.selectTab(AppTab.DRIVES)
                        },
                        onOpenNotifications = { showNotificationsDialog = true },
                        onOpenStorageMonitor = {
                            viewModel.refreshCacheStats()
                            showStorageMonitorOverlay = true
                        },
                        onAutoSyncIntervalChange = { viewModel.updateAutoSyncIntervalSeconds(it) },
                        onOsSafetyReserveMbChange = { viewModel.updateOsSafetyReserveMb(it) },
                        onDownloadAllAtOnceChange = { viewModel.updateDownloadAllAtOnceDefault(it) },
                        onAnimationsEnabledChange = { viewModel.updateAnimationsEnabled(it) },
                        onNotificationPrefsChange = { dl, ul, st, rec ->
                            viewModel.updateNotificationPreferences(dl, ul, st, rec)
                        },
                        modifier = mod
                    )
                }
            }
        }

        if (isExpanded) {
            Scaffold(
                snackbarHost = { SnackbarHost(snackbarHostState) },
                containerColor = Color.Transparent,
                contentWindowInsets = WindowInsets.statusBars
            ) { innerPadding ->
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .windowInsetsPadding(WindowInsets.navigationBars)
                ) {
                    NavigationRail(
                        containerColor = LocalLiquidGlassPalette.current.railBackground,
                        contentColor = LocalLiquidGlassPalette.current.textPrimary
                    ) {
                        AppTab.entries.forEach { tab ->
                            val selected = !showDiagnosticsOverlay && !showStorageMonitorOverlay && !explorerOpen && currentTab == tab
                            NavigationRailItem(
                                selected = selected,
                                onClick = {
                                    showDiagnosticsOverlay = false
                                    showStorageMonitorOverlay = false
                                    viewModel.selectTab(tab)
                                },
                                icon = { TabIcon(tab, selected, activeTransferCount, activeTorrentCount, mountedDriveCount) },
                                label = { Text(tab.label) },
                                modifier = Modifier.testTag("nav_${tab.name.lowercase()}")
                            )
                        }
                    }
                    Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                        mainContent(Modifier.fillMaxSize())
                    }
                }
            }
        } else {
            val dockItems = remember(activeTransferCount, activeTorrentCount, mountedDriveCount, currentTab, explorerOpen, showDiagnosticsOverlay, showStorageMonitorOverlay) {
                AppTab.entries.map { tab ->
                    val selected = !showDiagnosticsOverlay && !showStorageMonitorOverlay && !explorerOpen && currentTab == tab
                    val icon = when (tab) {
                        AppTab.DOWNLOADS -> if (selected) Icons.Filled.Download else Icons.Outlined.Download
                        AppTab.CLOUD -> if (selected) Icons.Filled.Cloud else Icons.Outlined.Cloud
                        AppTab.DRIVES -> if (selected) Icons.Filled.Storage else Icons.Outlined.Storage
                        AppTab.SETTINGS -> if (selected) Icons.Filled.Settings else Icons.Outlined.Settings
                    }
                    val badge = when (tab) {
                        AppTab.DOWNLOADS -> activeTorrentCount
                        AppTab.CLOUD -> activeTransferCount
                        AppTab.DRIVES -> mountedDriveCount
                        AppTab.SETTINGS -> 0
                    }
                    GlassDockItem(
                        id = tab.name,
                        label = tab.label,
                        icon = icon,
                        badgeCount = badge,
                        testTag = "nav_${tab.name.lowercase()}"
                    )
                }
            }
            Scaffold(
                snackbarHost = {
                    SnackbarHost(
                        hostState = snackbarHostState,
                        modifier = Modifier.padding(bottom = 86.dp)
                    )
                },
                containerColor = Color.Transparent,
                contentWindowInsets = WindowInsets.statusBars
            ) { innerPadding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                ) {
                    mainContent(Modifier.fillMaxSize())
                    LiquidGlassCapsuleDock(
                        items = dockItems,
                        selectedIndex = when {
                            showDiagnosticsOverlay || showStorageMonitorOverlay -> AppTab.SETTINGS.ordinal
                            explorerOpen -> AppTab.DRIVES.ordinal
                            else -> currentTab.ordinal
                        },
                        onSelect = { idx ->
                            showDiagnosticsOverlay = false
                            showStorageMonitorOverlay = false
                            viewModel.selectTab(AppTab.entries[idx])
                        },
                        modifier = Modifier.align(Alignment.BottomCenter)
                    )
                }
            }
        }
    }
    }

    if (teraBoxLoginOpen) {
        TeraBoxLoginDialog(
            existingDrive = reLoginTeraBoxDrive,
            onAuthenticated = { label, cookieBundle, hostUrl ->
                viewModel.connectTeraBoxAccount(label, cookieBundle, hostUrl, reLoginTeraBoxDrive?.id)
                reLoginTeraBoxDrive = null
                teraBoxLoginOpen = false
            },
            onDismiss = {
                reLoginTeraBoxDrive = null
                teraBoxLoginOpen = false
            }
        )
    }

    webBrowserTeraBoxDrive?.let { drive ->
        TeraBoxWebBrowserDialog(
            drive = drive,
            onSessionRefreshed = { cookie, js, bds, host ->
                viewModel.refreshTeraBoxSessionSilently(drive, cookie, js, bds, host)
            },
            onDismiss = { webBrowserTeraBoxDrive = null }
        )
    }

    if (sheetOpen) {
        AddEditDriveSheet(
            existingDrive = editingDrive,
            initialProtocol = initialProtocol,
            suggestedLetter = viewModel.suggestNextLetter(),
            defaultReadOnly = prefs.defaultReadOnly,
            testingConnection = testingConnection,
            testResult = testResult,
            onClearTestResult = { viewModel.clearTestResult() },
            onTestConnection = { draft, pwd -> viewModel.testDraftConnection(draft, pwd) },
            onSave = { draft, pwd, keepExisting -> viewModel.saveDrive(draft, pwd, keepExisting) },
            onDismiss = { sheetOpen = false }
        )
    }
    if (showSpeedSettingsDialog) {
        SpeedSettingsDialog(
            prefs = prefs,
            altLimitsActive = altLimitsActive,
            onToggleAltMode = { viewModel.toggleAltMode() },
            onSave = { gDl, gUl, aDl, aUl, schedEn, fh, fm, th, tm, days, utp, over, lan ->
                viewModel.saveSpeedSettings(gDl, gUl, aDl, aUl, schedEn, fh, fm, th, tm, days, utp, over, lan)
            },
            onDismiss = { showSpeedSettingsDialog = false }
        )
    }

    if (showConnectionSettingsDialog) {
        ConnectionSettingsDialog(
            prefs = prefs,
            onSave = { proto, port, upnp, gConnEn, gConn, pConnEn, pConn, gUlEn, gUl, pUlEn, pUl,
                       pType, pHost, pPort, pDns, pAuth, pUser, pPass, keepPass, pBt, pPeers, pRss, pGen,
                       ipEn, ipPath, ipTrackers, banned ->
                viewModel.saveConnectionSettings(
                    proto, port, upnp, gConnEn, gConn, pConnEn, pConn, gUlEn, gUl, pUlEn, pUl,
                    pType, pHost, pPort, pDns, pAuth, pUser, pPass, keepPass, pBt, pPeers, pRss, pGen,
                    ipEn, ipPath, ipTrackers, banned
                )
            },
            onImportIpFilterUri = { viewModel.importIpFilterUri(it) },
            onReloadIpFilter = { viewModel.reloadIpFilter() },
            onDismiss = { showConnectionSettingsDialog = false }
        )
    }

    if (showNotificationsDialog) {
        NotificationsDialog(
            prefs = prefs,
            onResumeAfterUserTap = { viewModel.resumeAfterUserTap() },
            onOpenNotificationSettings = {
                settingsInitialCategory = SettingsCategory.NOTIFICATIONS
                viewModel.selectTab(AppTab.SETTINGS)
            },
            onDismiss = { showNotificationsDialog = false }
        )
    }
}

@Composable
private fun TabIcon(tab: AppTab, selected: Boolean, activeTransfers: Int, activeTorrents: Int, mountedDrives: Int) {
    val icon = when (tab) {
        AppTab.DOWNLOADS -> if (selected) Icons.Filled.Download else Icons.Outlined.Download
        AppTab.CLOUD -> if (selected) Icons.Filled.Cloud else Icons.Outlined.Cloud
        AppTab.DRIVES -> if (selected) Icons.Filled.Storage else Icons.Outlined.Storage
        AppTab.SETTINGS -> if (selected) Icons.Filled.Settings else Icons.Outlined.Settings
    }
    val count = when (tab) {
        AppTab.DOWNLOADS -> activeTorrents
        AppTab.CLOUD -> activeTransfers
        AppTab.DRIVES -> mountedDrives
        AppTab.SETTINGS -> 0
    }
    if (count > 0) {
        BadgedBox(badge = { Badge { Text(count.toString()) } }) {
            Icon(icon, contentDescription = tab.label)
        }
    } else {
        Icon(icon, contentDescription = tab.label)
    }
}
