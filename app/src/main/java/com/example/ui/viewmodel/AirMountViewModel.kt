package com.example.ui.viewmodel

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.StatFs
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.AirMountApp
import com.example.data.AppPreferences
import com.example.data.CacheMode
import com.example.data.ClipboardItem
import com.example.data.ConnectionLogEntity
import com.example.data.ConnectionTestResult
import com.example.data.CredentialVault
import com.example.data.DriveEntity
import com.example.data.DriveProtocol
import com.example.data.FileSortOption
import com.example.data.PinnedFileEntity
import com.example.data.RemoteFile
import com.example.data.SyncDiffItem
import com.example.data.SyncDiffStatus
import com.example.data.TransferEntity
import com.example.protocol.DriveClientFactory
import com.example.protocol.PathUtils
import com.example.protocol.TeraBoxCookieHelper
import com.example.protocol.TeraBoxSessionBundle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

import com.example.data.DashboardProgressSummary
import com.example.data.LedgerFileStatus
import com.example.data.TorrentEntity
import com.example.data.TorrentFileEntity
import com.example.data.TorrentFilePriority
import com.example.data.TorrentProgressMetrics
import com.example.data.TorrentState
import com.example.data.TorrentTaskLedgerEntity
import com.example.data.computeDashboardProgressSummary
import com.example.data.computeTorrentProgressMetrics
import com.example.diagnostics.AppEventLogger
import com.example.diagnostics.BlackBoxEvent
import com.example.diagnostics.BlackBoxLogger
import com.example.diagnostics.DiagnosticsAnalyzer
import com.example.diagnostics.DiagnosticsReport
import com.example.diagnostics.DownloadSpeedLogger
import com.example.diagnostics.EventCategory
import com.example.protocol.ConflictResolutionResult
import com.example.protocol.ConflictTaskUiState
import com.example.protocol.RemoteConflictOperations
import com.example.protocol.TeraBoxCloudProvider
import com.example.workers.RemoteConflictCoordinator
import com.example.workers.TorrentFileUploadWorker
import kotlinx.coroutines.CoroutineExceptionHandler
import com.example.torrent.LibreTorrentBridge
import com.example.torrent.ProfileSwitchState
import com.example.torrent.TorrentCloudService
import com.example.torrent.TorrentEngineProfile
import com.example.torrent.TorrentFileStorage
import com.example.workers.AutoSyncCoordinator
import com.example.workers.AutoSyncState
import com.example.workers.AutoUploadWorker
import com.example.workers.ReconcileStatus
import com.example.workers.ReconcileWorker
import com.example.workers.UploadScheduler
import com.example.workers.UploadSchedulerState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive

enum class AppTab(val label: String) {
    DOWNLOADS("Downloads"),
    CLOUD("Cloud"),
    DRIVES("Drives"),
    SETTINGS("Settings")
}

data class ExplorerUiState(
    val activeDriveId: String? = null,
    val currentPath: String = "/",
    val files: List<RemoteFile> = emptyList(),
    val isLoading: Boolean = false,
    val error: String? = null,
    val searchQuery: String = "",
    val sortOption: FileSortOption = FileSortOption.NAME_ASC,
    val isGridView: Boolean = false,
    val selectedPaths: Set<String> = emptySet(),
    val clipboard: ClipboardItem? = null
)

data class TextEditorState(
    val drive: DriveEntity,
    val file: RemoteFile,
    val content: String,
    val isSaving: Boolean = false,
    val isReadOnly: Boolean = false
)

data class ImagePreviewState(
    val drive: DriveEntity,
    val file: RemoteFile,
    val bitmap: Bitmap
)

data class SyncCompareState(
    val sourceDrive: DriveEntity? = null,
    val sourcePath: String = "/",
    val targetDrive: DriveEntity? = null,
    val targetPath: String = "/",
    val isComparing: Boolean = false,
    val diffs: List<SyncDiffItem> = emptyList(),
    val error: String? = null
)

data class CacheStats(
    val bytesUsed: Long = 0L,
    val fileCount: Int = 0
)

class AirMountViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as AirMountApp
    private val db = app.database
    private val driveDao = db.driveDao()
    private val transferDao = db.transferDao()
    private val logDao = db.connectionLogDao()
    private val pinnedDao = db.pinnedFileDao()
    private val prefsRepo = app.preferencesRepository
    private val cacheManager = app.cacheManager
    private val transferEngine = app.transferEngine

    val drives: StateFlow<List<DriveEntity>> = driveDao.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val transfers: StateFlow<List<TransferEntity>> = transferDao.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val connectionLogs: StateFlow<List<ConnectionLogEntity>> = logDao.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val pinnedFiles: StateFlow<List<PinnedFileEntity>> = pinnedDao.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val torrents: StateFlow<List<TorrentEntity>> = db.torrentDao().observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _inspectedTorrentId = MutableStateFlow<String?>(null)
    @OptIn(ExperimentalCoroutinesApi::class)
    val inspectedTorrentFiles: StateFlow<List<TorrentFileEntity>> = _inspectedTorrentId
        .flatMapLatest { id -> if (id == null) flowOf(emptyList()) else db.torrentFileDao().observeForTorrent(id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _fileSearchQuery = MutableStateFlow("")
    val fileSearchQuery: StateFlow<String> = _fileSearchQuery.asStateFlow()

    private val _fileStatusFilter = MutableStateFlow("ALL")
    val fileStatusFilter: StateFlow<String> = _fileStatusFilter.asStateFlow()

    private val _pagedFiles = MutableStateFlow<List<TorrentFileEntity>>(emptyList())
    val pagedFiles: StateFlow<List<TorrentFileEntity>> = _pagedFiles.asStateFlow()

    private val _pagedTotalCount = MutableStateFlow(0)
    val pagedTotalCount: StateFlow<Int> = _pagedTotalCount.asStateFlow()

    private val _pagedHasMore = MutableStateFlow(false)
    val pagedHasMore: StateFlow<Boolean> = _pagedHasMore.asStateFlow()

    private val _explorerOpen = MutableStateFlow(false)
    val explorerOpen: StateFlow<Boolean> = _explorerOpen.asStateFlow()

    val torrentSpeedHistory = TorrentCloudService.speedHistory
    val sandboxUsedBytes = TorrentCloudService.sandboxUsedBytes
    val serviceSandboxSnapshot = TorrentCloudService.sandboxStorageSnapshot
    val torrentServiceStatus = TorrentCloudService.serviceStatus
    val conveyorStatus = TorrentCloudService.conveyorStatus
    val trackersByTorrent = TorrentCloudService.trackersByTorrent
    val stalledTorrentIds = TorrentCloudService.stalledTorrentIds
    val stalledTransferIds = TorrentCloudService.stalledTransferIds
    val altLimitsActive = TorrentCloudService.altLimitsActive

    val uploadSchedulerState: StateFlow<UploadSchedulerState> = UploadScheduler.state
    val reconcileStatus: StateFlow<ReconcileStatus> = ReconcileWorker.status

    private val conflictCoordinator = RemoteConflictCoordinator(
        db = db,
        operationsFactory = { drive ->
            DriveClientFactory.create(app, drive) as? RemoteConflictOperations
        },
        isAutoReplaceIncompleteEnabled = {
            prefsRepo.preferences.first().autoReplaceIncompleteUploads
        },
        isWifiOnlyEnabled = {
            prefsRepo.preferences.first().wifiOnlyRemote
        },
        enqueueUpload = { req ->
            TorrentFileUploadWorker.enqueueUnique(
                context = app,
                infoHash = req.infoHash,
                fileIndex = req.fileIndex,
                torrentId = req.torrentId,
                transferId = req.transferId,
                driveId = req.driveId,
                remotePath = req.remotePath,
                localPath = req.localPath,
                requiresWifi = req.requiresWifi
            )
        },
        onTaskVerifiedExternally = { torrentId, infoHash, fileIndex ->
            TorrentCloudService.onWorkerUploadVerified(torrentId, infoHash, fileIndex, deleted = false)
            TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_WORKER_VERIFIED, torrentId)
        },
        isAutoVerifyIdenticalEnabled = {
            prefsRepo.preferences.first().autoVerifyIdenticalRemoteFiles
        },
        cleanupSandboxFile = { torrent, file, localFile, remotePath, triggerTag ->
            val liveAutoDelete = prefsRepo.preferences.first().autoUploadDeleteAfter
            TorrentFileUploadWorker.performSafeSandboxDelete(
                db = db,
                torrent = torrent,
                fileRowId = file.id,
                fileIndex = file.fileIndex,
                fileName = file.fileName,
                infoHash = torrent.infoHash.lowercase(),
                localFile = localFile,
                remotePath = remotePath,
                autoDeleteEnabled = liveAutoDelete,
                opId = "verify_${triggerTag}_${file.fileIndex}",
                jobId = "conflict_${file.fileIndex}"
            )
        },
        onQueueAdvance = { transferId, _ ->
            if (transferId.startsWith("tor_tx_")) {
                val rest = transferId.removePrefix("tor_tx_")
                val sep = rest.lastIndexOf('_')
                if (sep > 0 && sep < rest.lastIndex) {
                    val infoHash = rest.substring(0, sep).lowercase()
                    val idx = rest.substring(sep + 1).toIntOrNull()
                    if (idx != null) {
                        viewModelScope.launch {
                            val torrent = runCatching { db.torrentDao().getByHash(infoHash) }.getOrNull()
                            if (torrent != null) {
                                UploadScheduler.release("${torrent.id}::$idx")
                                TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_WORKER_VERIFIED, torrent.id)
                            }
                        }
                    }
                }
            }
        }
    )

    val conflictUiStates: StateFlow<Map<String, ConflictTaskUiState>> = conflictCoordinator.uiStates
    val isBulkVerifyingIdentical: StateFlow<Boolean> = conflictCoordinator.isBulkVerifying

    val activeTransferRows: StateFlow<List<TorrentFileEntity>> = db.torrentFileDao().observeActiveTransferRows()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _liveTorrentProgress = MutableStateFlow<Map<String, TorrentCloudService.Companion.LiveTorrentProgress>>(emptyMap())
    val liveTorrentProgress: StateFlow<Map<String, TorrentCloudService.Companion.LiveTorrentProgress>> = _liveTorrentProgress.asStateFlow()

    private val _isUiStarted = MutableStateFlow(false)

    val ledgerByHash: StateFlow<Map<String, List<TorrentTaskLedgerEntity>>> = db.torrentTaskLedgerDao().observeAll()
        .map { rows -> rows.groupBy { it.infoHash.lowercase() } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    val allTorrentFiles: StateFlow<List<TorrentFileEntity>> = db.torrentFileDao().observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val progressByTorrentId: StateFlow<Map<String, TorrentProgressMetrics>> = combine(
        torrents,
        allTorrentFiles,
        ledgerByHash,
        transfers,
        _liveTorrentProgress,
        uploadSchedulerState
    ) { arr ->
        @Suppress("UNCHECKED_CAST")
        val torList = arr[0] as List<TorrentEntity>
        @Suppress("UNCHECKED_CAST")
        val fileList = arr[1] as List<TorrentFileEntity>
        @Suppress("UNCHECKED_CAST")
        val ledgerMap = arr[2] as Map<String, List<TorrentTaskLedgerEntity>>
        @Suppress("UNCHECKED_CAST")
        val transferList = arr[3] as List<TransferEntity>
        @Suppress("UNCHECKED_CAST")
        val liveMap = arr[4] as Map<String, TorrentCloudService.Companion.LiveTorrentProgress>
        val scheduler = arr[5] as UploadSchedulerState
        val activeSlotsByRowId = scheduler.activeSlots.associateBy { it.fileRowId }
        val filesByTorrent = fileList.groupBy { it.torrentId }
        torList.associate { t ->
            val live = liveMap[t.infoHash.lowercase()]
            val rawFiles = filesByTorrent[t.id].orEmpty()
            val mergedFiles = if (live == null && activeSlotsByRowId.isEmpty()) {
                rawFiles
            } else {
                rawFiles.map { f ->
                    val slot = activeSlotsByRowId[f.id]
                    val liveDl = if (live != null && f.fileIndex in live.fileProgress.indices && !f.isDownloadDoneOrLater) {
                        maxOf(f.downloadedBytes, live.fileProgress[f.fileIndex]).coerceIn(0L, f.sizeBytes.coerceAtLeast(0L))
                    } else f.downloadedBytes
                    val liveUl = if (slot != null) {
                        maxOf(f.uploadedBytes, slot.uploadedBytes).coerceIn(0L, f.sizeBytes.coerceAtLeast(0L))
                    } else f.uploadedBytes
                    if (liveDl != f.downloadedBytes || liveUl != f.uploadedBytes) {
                        f.copy(downloadedBytes = liveDl, uploadedBytes = liveUl)
                    } else f
                }
            }
            val base = computeTorrentProgressMetrics(
                torrent = t,
                files = mergedFiles,
                ledgerRows = ledgerMap[t.infoHash.lowercase()].orEmpty(),
                transfers = transferList
            )
            val torrentActiveSlots = scheduler.activeSlots.filter { it.torrentId == t.id }
            val updated = if (torrentActiveSlots.isNotEmpty()) {
                val primary = torrentActiveSlots.first()
                base.copy(
                    liveUploadingFileName = primary.fileName,
                    liveUploadingProgress = primary.progressFraction,
                    liveUploadingCount = torrentActiveSlots.size
                )
            } else base
            t.id to updated
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    val dashboardProgress: StateFlow<DashboardProgressSummary> = combine(
        torrents,
        progressByTorrentId
    ) { torList, metrics ->
        computeDashboardProgressSummary(torList, metrics)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), DashboardProgressSummary())

    private val _freeInternalBytes = MutableStateFlow(queryFreeInternalBytes())
    val freeInternalBytes: StateFlow<Long> = _freeInternalBytes.asStateFlow()

    private val _safStagingSnapshot = MutableStateFlow(
        com.example.protocol.NonSeekableSafStager.sharedFor(app).capacitySnapshot()
    )
    val safStagingSnapshot: StateFlow<com.example.protocol.StagingCapacitySnapshot> =
        _safStagingSnapshot.asStateFlow()

    val blackBoxEvents: StateFlow<List<BlackBoxEvent>> = BlackBoxLogger.events

    private val _diagnosticsReport = MutableStateFlow<DiagnosticsReport?>(null)
    val diagnosticsReport: StateFlow<DiagnosticsReport?> = _diagnosticsReport.asStateFlow()

    private val _diagnosticsAnalyzing = MutableStateFlow(false)
    val diagnosticsAnalyzing: StateFlow<Boolean> = _diagnosticsAnalyzing.asStateFlow()

    private val _blackBoxLogsBytes = MutableStateFlow(BlackBoxLogger.getLogsFolderBytes(app))
    val blackBoxLogsBytes: StateFlow<Long> = _blackBoxLogsBytes.asStateFlow()

    private val uiErrorHandler = CoroutineExceptionHandler { _, throwable ->
        BlackBoxLogger.logUiError("ViewModel", throwable)
    }

    val preferences: StateFlow<AppPreferences> = prefsRepo.preferences
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AppPreferences())

    private val deviceProfileCached: com.example.diagnostics.DeviceProfile by lazy {
        com.example.diagnostics.DeviceProfile.detect(app)
    }

    val sandboxStorageSnapshot: StateFlow<com.example.torrent.SandboxStorageSnapshot> = combine(
        preferences,
        torrents,
        allTorrentFiles,
        sandboxUsedBytes,
        serviceSandboxSnapshot
    ) { prefs, torrentList, fileList, usedBytes, _ ->
        val stat = runCatching { StatFs(app.filesDir.absolutePath) }.getOrNull()
        val totalStorage = stat?.totalBytes ?: deviceProfileCached.totalStorageBytes
        val availStorage = stat?.availableBytes ?: 0L
        val hasLargeCloud = torrentList.any {
            it.downloadToCloud &&
                it.totalBytes > com.example.torrent.SandboxStoragePolicy.LARGE_TORRENT_THRESHOLD_BYTES &&
                it.stateEnum !in listOf(TorrentState.COMPLETED, TorrentState.ERROR, TorrentState.PAUSED)
        }
        val activeTorrentIds = torrentList.asSequence()
            .filter { it.downloadToCloud && it.stateEnum !in listOf(TorrentState.COMPLETED, TorrentState.ERROR, TorrentState.PAUSED) }
            .map { it.id }
            .toSet()
        val selectedRemaining = fileList.asSequence()
            .filter {
                it.torrentId in activeTorrentIds &&
                    !it.isEffectivePadding &&
                    it.priorityEnum != TorrentFilePriority.SKIP &&
                    !it.cloudUploaded &&
                    !it.localDeleted
            }
            .sumOf { (it.sizeBytes - it.downloadedBytes).coerceAtLeast(0L) }
        val protectedReserveBytes = com.example.torrent.SandboxStoragePolicy.resolveProtectedReserveBytes(
            configuredSafeHeadroomMb = prefs.safeHeadroomMb,
            mandatoryFloorBytes = deviceProfileCached.minFreeReserveBytes
        )
        com.example.torrent.SandboxStoragePolicy.computeSnapshot(
            mode = prefs.sandboxLimitModeEnum,
            manualLimitMb = prefs.torrentSandboxCapMb,
            totalPhoneStorageBytes = totalStorage,
            availablePhysicalStorageBytes = availStorage,
            currentSandboxUsageBytes = usedBytes,
            protectedReserveBytes = protectedReserveBytes,
            pendingPieceWriteBytes = deviceProfileCached.maxQueuedDiskBytes.toLong(),
            selectedRemainingBytes = selectedRemaining,
            hasLargeCloudTorrent = hasLargeCloud,
            mandatorySafetyFloorBytes = deviceProfileCached.minFreeReserveBytes
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = com.example.torrent.SandboxStoragePolicy.computeSnapshot(
            mode = com.example.torrent.SandboxLimitMode.MANUAL,
            manualLimitMb = 6656,
            totalPhoneStorageBytes = 0L,
            availablePhysicalStorageBytes = 0L,
            currentSandboxUsageBytes = 0L,
            protectedReserveBytes = com.example.torrent.SandboxStoragePolicy.MIN_FLOOR_BYTES,
            mandatorySafetyFloorBytes = com.example.torrent.SandboxStoragePolicy.MIN_FLOOR_BYTES
        )
    )

    private val _currentTab = MutableStateFlow(AppTab.DOWNLOADS)
    val currentTab: StateFlow<AppTab> = _currentTab.asStateFlow()

    private val _explorerState = MutableStateFlow(ExplorerUiState())
    val explorerState: StateFlow<ExplorerUiState> = _explorerState.asStateFlow()
    private var folderSizeJob: kotlinx.coroutines.Job? = null

    private val _editorState = MutableStateFlow<TextEditorState?>(null)
    val editorState: StateFlow<TextEditorState?> = _editorState.asStateFlow()

    private val _imagePreview = MutableStateFlow<ImagePreviewState?>(null)
    val imagePreview: StateFlow<ImagePreviewState?> = _imagePreview.asStateFlow()

    private val _syncState = MutableStateFlow(SyncCompareState())
    val syncState: StateFlow<SyncCompareState> = _syncState.asStateFlow()

    private val _cacheStats = MutableStateFlow(CacheStats())
    val cacheStats: StateFlow<CacheStats> = _cacheStats.asStateFlow()

    private val _snackbar = MutableSharedFlow<String>()
    val snackbar: SharedFlow<String> = _snackbar.asSharedFlow()

    private val _testingConnection = MutableStateFlow(false)
    val testingConnection: StateFlow<Boolean> = _testingConnection.asStateFlow()

    private val _testResult = MutableStateFlow<ConnectionTestResult?>(null)
    val testResult: StateFlow<ConnectionTestResult?> = _testResult.asStateFlow()

    val activeEngineProfile: StateFlow<TorrentEngineProfile> = TorrentCloudService.activeEngineProfile
    val profileSwitchState: StateFlow<ProfileSwitchState> = TorrentCloudService.profileSwitchState
    val autoSyncState: StateFlow<AutoSyncState> = AutoSyncCoordinator.state

    val pcRemoteState: StateFlow<com.example.ui.screens.PcRemoteUiState> = combine(
        TorrentCloudService.remoteServerRunning,
        TorrentCloudService.remoteServerPort,
        TorrentCloudService.remoteServerUrls,
        TorrentCloudService.remoteServerError
    ) { running, port, urls, err ->
        com.example.ui.screens.PcRemoteUiState(
            isRunning = running,
            boundPort = port,
            urls = urls,
            lastError = err
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), com.example.ui.screens.PcRemoteUiState())

    @Volatile
    private var remoteAutoStartChecked: Boolean = false
    @Volatile
    private var initialProfileSeeded: Boolean = false

    init {
        app.uiCacheTrimCallback = {
            _imagePreview.value = null
        }
        refreshCacheStats()
        AutoSyncCoordinator.start(app)
        viewModelScope.launch(Dispatchers.IO) {
            sandboxUsedBytes.collect {
                _freeInternalBytes.value = queryFreeInternalBytes()
                _safStagingSnapshot.value = com.example.protocol.NonSeekableSafStager.sharedFor(
                    app,
                    preferences.value.safStagingBudgetMb.toLong() * 1024L * 1024L
                ).capacitySnapshot()
            }
        }
        viewModelScope.launch {
            prefsRepo.preferences.collect { p ->
                TeraBoxCloudProvider.uplinkGuardEnabled = p.uplinkGuardEnabled
                UploadScheduler.setConfiguredMaxConcurrency(p.maxConcurrentUploads)
                TeraBoxCloudProvider.maxActiveTorrentUploads = p.maxConcurrentUploads
                UploadScheduler.setUploadBandwidthLimit(p.uploadBandwidthLimitKbps)
                TeraBoxCloudProvider.userUploadLimitKbps = p.uploadBandwidthLimitKbps
                AutoSyncCoordinator.updateIntervalSeconds(p.autoSyncIntervalSeconds)
                _safStagingSnapshot.value = com.example.protocol.NonSeekableSafStager.sharedFor(
                    app,
                    p.safStagingBudgetMb.toLong() * 1024L * 1024L
                ).capacitySnapshot()
                if (!initialProfileSeeded) {
                    initialProfileSeeded = true
                    TorrentCloudService.seedInitialProfile(p.torrentEngineProfileEnum)
                }
                if (!remoteAutoStartChecked) {
                    remoteAutoStartChecked = true
                    if (p.remoteServerEnabled) {
                        TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_REMOTE_START)
                    }
                }
            }
        }
        // Lightweight 1-second UI refresh ticker active only while UI is STARTED
        viewModelScope.launch(Dispatchers.IO + uiErrorHandler) {
            while (isActive) {
                delay(1_000L)
                if (!_isUiStarted.value) continue
                UploadScheduler.tickRecovery()
                val hashes = torrents.value.map { it.infoHash }.filter { it.length == 40 }
                if (hashes.isNotEmpty()) {
                    _liveTorrentProgress.value = TorrentCloudService.snapshotLiveFileProgress(hashes)
                } else if (_liveTorrentProgress.value.isNotEmpty()) {
                    _liveTorrentProgress.value = emptyMap()
                }
            }
        }
        // Automatic startup reconcile to promote finished sandbox files & verify existing TeraBox uploads
        viewModelScope.launch(Dispatchers.IO + uiErrorHandler) {
            delay(1_500L)
            ReconcileWorker.enqueue(app, null)
        }
    }

    fun setUiStarted(started: Boolean) {
        _isUiStarted.value = started
        TorrentCloudService.isUiInForeground = started
        if (started) {
            com.example.torrent.DataSyncQuotaTracker.onAppEnteredForeground()
            viewModelScope.launch {
                val syncTimeoutMsg = com.example.torrent.BootRecoveryPolicy.readPendingTimeoutMarkerSync(app)
                val prefs = runCatching { prefsRepo.preferences.first() }.getOrNull() ?: return@launch
                if (syncTimeoutMsg != null) {
                    runCatching {
                        prefsRepo.setBootRecoveryState(syncTimeoutMsg, needsUserTap = true)
                    }
                }
                val effectiveStatus = syncTimeoutMsg ?: prefs.bootRecoveryStatus
                val needsTap = syncTimeoutMsg != null || prefs.bootRecoveryNeedsUserTap
                if (prefs.autoResumeAfterReboot &&
                    needsTap &&
                    !TorrentCloudService.isServiceRunning &&
                    com.example.torrent.BootRecoveryPolicy.isDataSyncTimeoutPauseReason(effectiveStatus)
                ) {
                    resumeAfterUserTap()
                }
            }
        }
    }

    fun updateMaxConcurrentUploads(count: Int) {
        val clamped = count.coerceIn(UploadScheduler.MIN_CONCURRENCY, UploadScheduler.MAX_CONCURRENCY)
        UploadScheduler.setConfiguredMaxConcurrency(clamped)
        TeraBoxCloudProvider.maxActiveTorrentUploads = clamped
        viewModelScope.launch(uiErrorHandler) {
            prefsRepo.setMaxConcurrentUploads(clamped)
            emitMessage("Max simultaneous uploads set to $clamped")
        }
    }

    fun updateUploadBandwidthLimitKbps(kbps: Int) {
        val clamped = kbps.coerceAtLeast(0)
        UploadScheduler.setUploadBandwidthLimit(clamped)
        TeraBoxCloudProvider.userUploadLimitKbps = clamped
        viewModelScope.launch(uiErrorHandler) {
            prefsRepo.setUploadBandwidthLimitKbps(clamped)
            emitMessage(if (clamped == 0) "Upload speed limit: Unlimited" else "Upload speed limit: $clamped KB/s")
        }
    }

    fun reconcileTorrent(torrentId: String? = null) {
        ReconcileWorker.enqueue(app, torrentId)
        emitMessage(if (torrentId == null) "Verifying & syncing all torrents…" else "Verifying & syncing torrent files…")
    }

    fun triggerSyncNow(forceRemoteRefresh: Boolean = true) {
        viewModelScope.launch(Dispatchers.IO + uiErrorHandler) {
            val result = AutoSyncCoordinator.syncNow(app, forceRemoteRefresh = forceRemoteRefresh)
            emitMessage(result.toSummary())
        }
    }

    fun updateAutoSyncIntervalSeconds(seconds: Int) {
        val allowed = if (seconds in setOf(0, 30, 60, 300)) seconds else 60
        AutoSyncCoordinator.updateIntervalSeconds(allowed)
        viewModelScope.launch(uiErrorHandler) {
            prefsRepo.setAutoSyncIntervalSeconds(allowed)
            val label = when (allowed) {
                0 -> "Off (Manual Only)"
                30 -> "30 Seconds"
                60 -> "1 Minute"
                300 -> "5 Minutes"
                else -> "1 Minute"
            }
            emitMessage("Auto-Sync interval: $label")
        }
    }

    fun updateOsSafetyReserveMb(mb: Int) {
        val normalized = com.example.torrent.StorageCapacityMonitor.normalizeReserveMb(mb)
        viewModelScope.launch(Dispatchers.IO + uiErrorHandler) {
            prefsRepo.setOsSafetyReserveMb(normalized)
            val sandboxCapBytes = prefsRepo.preferences.first().torrentSandboxCapMb.toLong().coerceAtLeast(1024L) * 1024L * 1024L
            com.example.torrent.StorageCapacityMonitor.refresh(
                sandboxDir = java.io.File(app.filesDir, "torrents"),
                sandboxCapBytes = sandboxCapBytes,
                osSafetyReserveMb = normalized
            )
            emitMessage("OS Safety Reserve: ${String.format("%.1f GB", normalized / 1024.0)}")
        }
    }

    fun updateDownloadAllAtOnceDefault(enabled: Boolean) {
        viewModelScope.launch(uiErrorHandler) {
            prefsRepo.setDownloadAllAtOnceDefault(enabled)
            emitMessage(
                if (enabled) "Default mode: Download All at Once (qBittorrent Style)"
                else "Default mode: Sequential"
            )
        }
    }

    fun selectTab(tab: AppTab) {
        _explorerOpen.value = false
        _currentTab.value = tab
        if (tab == AppTab.SETTINGS || tab == AppTab.DRIVES) refreshCacheStats()
    }

    fun closeExplorer() {
        _explorerOpen.value = false
    }

    fun notifyDocumentsChanged() {
        runCatching {
            val uri = DocumentsContract.buildRootsUri("${app.packageName}.documents")
            app.contentResolver.notifyChange(uri, null)
        }
    }

    fun openDriveInExplorer(drive: DriveEntity, path: String = "/") {
        if (!drive.isMounted) {
            emitMessage("${drive.normalizedLetter} ${drive.name} is unmounted. Mount it first.")
            return
        }
        _explorerOpen.value = true
        _explorerState.update {
            it.copy(
                activeDriveId = drive.id,
                currentPath = PathUtils.normalize(path),
                selectedPaths = emptySet(),
                searchQuery = "",
                error = null
            )
        }
        refreshExplorer()
    }

    fun navigateToPath(path: String) {
        _explorerState.update {
            it.copy(currentPath = PathUtils.normalize(path), selectedPaths = emptySet(), error = null)
        }
        refreshExplorer()
    }

    fun navigateUp(): Boolean {
        val current = _explorerState.value.currentPath
        if (current == "/") return false
        navigateToPath(PathUtils.parentOf(current))
        return true
    }

    fun refreshExplorer() {
        val state = _explorerState.value
        val driveId = state.activeDriveId ?: return
        val drive = drives.value.firstOrNull { it.id == driveId } ?: return
        val requestedPath = state.currentPath
        folderSizeJob?.cancel()
        viewModelScope.launch {
            _explorerState.update { it.copy(isLoading = true, error = null) }
            runCatching {
                val client = DriveClientFactory.create(app, drive)
                val pinnedKeys = pinnedFiles.value.filter { it.driveId == drive.id }.map { it.remotePath }.toSet()
                val raw = client.list(requestedPath).map { f ->
                    f.copy(isPinnedOffline = pinnedKeys.contains(f.path))
                }
                val quota = if (requestedPath == "/") client.getStorageInfo() else null
                if (quota != null) {
                    driveDao.updateQuotaAndConnected(drive.id, quota.totalBytes, quota.usedBytes, System.currentTimeMillis())
                }
                raw to client
            }.onSuccess { (list, client) ->
                _explorerState.update { it.copy(files = list, isLoading = false, error = null) }
                val folders = list.filter { it.isDirectory }
                if (folders.isNotEmpty()) {
                    folderSizeJob = viewModelScope.launch(Dispatchers.IO) {
                        for (folder in folders) {
                            val stats = runCatching { client.calculateFolderStats(folder.path) }.getOrNull()
                                ?: continue
                            _explorerState.update { cur ->
                                if (cur.activeDriveId != drive.id || cur.currentPath != requestedPath) {
                                    cur
                                } else {
                                    cur.copy(
                                        files = cur.files.map { item ->
                                            if (item.path == folder.path && item.isDirectory) {
                                                item.copy(
                                                    sizeBytes = stats.totalBytes,
                                                    childFileCount = stats.fileCount,
                                                    folderSizeCalculated = true
                                                )
                                            } else item
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }.onFailure { e ->
                val msg = e.message ?: "Unable to read directory"
                driveDao.updateError(drive.id, msg)
                _explorerState.update { it.copy(isLoading = false, error = msg) }
            }
        }
    }

    fun setSearchQuery(query: String) {
        _explorerState.update { it.copy(searchQuery = query) }
    }

    fun setSortOption(option: FileSortOption) {
        _explorerState.update { it.copy(sortOption = option) }
    }

    fun toggleGridView() {
        _explorerState.update { it.copy(isGridView = !it.isGridView) }
    }

    fun toggleSelection(path: String) {
        _explorerState.update { s ->
            val next = if (path in s.selectedPaths) s.selectedPaths - path else s.selectedPaths + path
            s.copy(selectedPaths = next)
        }
    }

    fun clearSelection() {
        _explorerState.update { it.copy(selectedPaths = emptySet()) }
    }

    fun copyToClipboard(drive: DriveEntity, files: List<RemoteFile>, isMove: Boolean) {
        _explorerState.update {
            it.copy(
                clipboard = ClipboardItem(
                    sourceDriveId = drive.id,
                    sourceDriveLabel = "${drive.normalizedLetter} ${drive.name}",
                    files = files,
                    isMove = isMove
                ),
                selectedPaths = emptySet()
            )
        }
        emitMessage("${files.size} item(s) ready to ${if (isMove) "move" else "copy"}")
    }

    fun clearClipboard() {
        _explorerState.update { it.copy(clipboard = null) }
    }

    fun pasteClipboard(targetDrive: DriveEntity) {
        val clip = _explorerState.value.clipboard ?: return
        val srcDrive = drives.value.firstOrNull { it.id == clip.sourceDriveId } ?: run {
            emitMessage("Source drive no longer exists")
            return
        }
        if (targetDrive.readOnly || !targetDrive.protocolEnum.supportsWrite) {
            emitMessage("${targetDrive.normalizedLetter} is read-only")
            return
        }
        val targetPath = _explorerState.value.currentPath
        clip.files.forEach { file ->
            transferEngine.enqueueDriveTransfer(srcDrive, file, targetDrive, targetPath, clip.isMove)
        }
        _explorerState.update { it.copy(clipboard = null) }
        emitMessage("Queued ${clip.files.size} ${if (clip.isMove) "move" else "copy"} transfer(s)")
        viewModelScope.launch {
            kotlinx.coroutines.delay(900)
            refreshExplorer()
        }
    }

    fun createFolder(drive: DriveEntity, name: String) {
        val clean = name.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch {
            runCatching {
                DriveClientFactory.create(app, drive).createFolder(_explorerState.value.currentPath, clean)
            }.onSuccess {
                emitMessage("Created folder '$clean'")
                refreshExplorer()
                notifyDocumentsChanged()
            }.onFailure { emitMessage(it.message ?: "Failed to create folder") }
        }
    }

    fun createTextFile(drive: DriveEntity, name: String, content: String = "") {
        val clean = name.trim().ifEmpty { return }
        val targetPath = PathUtils.join(_explorerState.value.currentPath, clean)
        viewModelScope.launch {
            runCatching {
                DriveClientFactory.create(app, drive).writeBytes(targetPath, content.toByteArray(Charsets.UTF_8))
            }.onSuccess {
                emitMessage("Created '$clean'")
                refreshExplorer()
                notifyDocumentsChanged()
            }.onFailure { emitMessage(it.message ?: "Failed to create file") }
        }
    }

    fun renameItem(drive: DriveEntity, file: RemoteFile, newName: String) {
        val clean = newName.trim()
        if (clean.isEmpty() || clean == file.name) return
        viewModelScope.launch {
            runCatching {
                DriveClientFactory.create(app, drive).rename(file.path, clean)
            }.onSuccess {
                emitMessage("Renamed to '$clean'")
                refreshExplorer()
                notifyDocumentsChanged()
            }.onFailure { emitMessage(it.message ?: "Rename failed") }
        }
    }

    fun deleteItems(drive: DriveEntity, items: List<RemoteFile>) {
        viewModelScope.launch {
            var ok = 0
            var failMsg: String? = null
            val client = DriveClientFactory.create(app, drive)
            for (item in items) {
                runCatching { client.delete(item.path, item.isDirectory) }
                    .onSuccess { ok++ }
                    .onFailure { failMsg = it.message }
            }
            _explorerState.update { it.copy(selectedPaths = emptySet()) }
            emitMessage(failMsg ?: "Deleted $ok item(s)")
            refreshExplorer()
            notifyDocumentsChanged()
        }
    }

    fun importUri(drive: DriveEntity, uri: Uri, fallbackName: String = "imported_file") {
        transferEngine.enqueueImportUri(uri, drive, _explorerState.value.currentPath, fallbackName)
        emitMessage("Uploading to ${drive.normalizedLetter} ${drive.name}...")
        viewModelScope.launch {
            kotlinx.coroutines.delay(900)
            refreshExplorer()
        }
    }

    fun openFile(drive: DriveEntity, file: RemoteFile) {
        if (file.isDirectory) {
            navigateToPath(file.path)
            return
        }
        viewModelScope.launch {
            runCatching {
                val client = DriveClientFactory.create(app, drive)
                val pinned = pinnedDao.getByKey(cacheManager.cacheKey(drive.id, file.path))
                val bytes = if (pinned != null && File(pinned.localCachePath).exists()) {
                    withContext(Dispatchers.IO) {
                        val pf = File(pinned.localCachePath)
                        if (pf.length() > 6L * 1024L * 1024L) {
                            throw IllegalStateException("Pinned file exceeds 6 MB inline preview limit")
                        }
                        pf.readBytes()
                    }
                } else {
                    client.readBytes(file.path, maxBytes = 6L * 1024L * 1024L)
                }

                if (drive.cacheModeEnum != CacheMode.STREAM) {
                    withContext(Dispatchers.IO) {
                        cacheManager.getCacheFile(drive.id, file.path).writeBytes(bytes)
                        cacheManager.pruneToLimit(preferences.value.globalCacheLimitMb * 1024L * 1024L)
                    }
                    refreshCacheStats()
                }
                bytes
            }.onSuccess { bytes ->
                when {
                    file.isEditableText -> {
                        _editorState.value = TextEditorState(
                            drive = drive,
                            file = file,
                            content = String(bytes, Charsets.UTF_8),
                            isReadOnly = drive.readOnly || !drive.protocolEnum.supportsWrite
                        )
                    }
                    file.isImage -> {
                        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        if (bmp != null) {
                            _imagePreview.value = ImagePreviewState(drive, file, bmp)
                        } else {
                            shareOrOpenExternally(drive, file)
                        }
                    }
                    else -> shareOrOpenExternally(drive, file)
                }
            }.onFailure { e ->
                emitMessage(e.message ?: "Unable to open file")
            }
        }
    }

    fun saveEditorContent(newContent: String) {
        val state = _editorState.value ?: return
        if (state.isReadOnly) return
        viewModelScope.launch {
            _editorState.update { it?.copy(isSaving = true) }
            runCatching {
                val client = DriveClientFactory.create(app, state.drive)
                client.writeBytes(state.file.path, newContent.toByteArray(Charsets.UTF_8))
                if (state.drive.cacheModeEnum != CacheMode.STREAM) {
                    withContext(Dispatchers.IO) {
                        cacheManager.getCacheFile(state.drive.id, state.file.path).writeText(newContent)
                    }
                }
            }.onSuccess {
                _editorState.value = null
                emitMessage("Saved '${state.file.name}' to ${state.drive.normalizedLetter}")
                refreshExplorer()
            }.onFailure { e ->
                _editorState.update { it?.copy(isSaving = false) }
                emitMessage(e.message ?: "Save failed")
            }
        }
    }

    fun dismissEditor() {
        _editorState.value = null
    }

    fun dismissImagePreview() {
        _imagePreview.value = null
    }

    fun pinFileOffline(drive: DriveEntity, file: RemoteFile) {
        if (file.isDirectory) return
        val key = cacheManager.cacheKey(drive.id, file.path)
        viewModelScope.launch {
            val existing = pinnedDao.getByKey(key)
            if (existing != null) {
                runCatching { File(existing.localCachePath).delete() }
                pinnedDao.deleteByKey(key)
                emitMessage("Removed offline pin for '${file.name}'")
                refreshExplorer()
                refreshCacheStats()
            } else {
                transferEngine.enqueuePinOffline(drive, file) { cacheFile, size ->
                    viewModelScope.launch {
                        pinnedDao.upsert(
                            PinnedFileEntity(
                                cacheKey = key,
                                driveId = drive.id,
                                remotePath = file.path,
                                fileName = file.name,
                                sizeBytes = size,
                                localCachePath = cacheFile.absolutePath
                            )
                        )
                        refreshExplorer()
                        refreshCacheStats()
                    }
                }
                emitMessage("Pinning '${file.name}' for offline use...")
            }
        }
    }

    fun shareOrOpenExternally(drive: DriveEntity, file: RemoteFile) {
        viewModelScope.launch {
            runCatching {
                val cached = transferEngine.cacheForExternalOpen(drive, file)
                val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", cached)
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = file.mimeType.ifBlank { "*/*" }
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                app.startActivity(Intent.createChooser(intent, "Share ${file.name}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.onFailure { emitMessage(it.message ?: "Unable to share file") }
        }
    }

    // Drive CRUD & Mounting
    fun toggleMount(drive: DriveEntity) {
        viewModelScope.launch {
            val next = !drive.isMounted
            driveDao.setMounted(drive.id, next)
            if (next) {
                val res = DriveClientFactory.create(app, drive.copy(isMounted = true)).testConnection()
                logDao.insert(
                    ConnectionLogEntity(
                        driveName = "${drive.name} (${drive.normalizedLetter})",
                        protocol = drive.protocolEnum.shortCode,
                        success = res.success,
                        message = res.message,
                        latencyMs = res.latencyMs
                    )
                )
                if (res.quota != null) {
                    driveDao.updateQuotaAndConnected(drive.id, res.quota.totalBytes, res.quota.usedBytes, System.currentTimeMillis())
                }
                emitMessage(if (res.success) "Mounted ${drive.normalizedLetter} ${drive.name}" else "Mounted with warning: ${res.message}")
            } else {
                if (_explorerState.value.activeDriveId == drive.id) {
                    _explorerState.update { it.copy(activeDriveId = null, files = emptyList()) }
                }
                emitMessage("Unmounted ${drive.normalizedLetter} ${drive.name}")
            }
            notifyDocumentsChanged()
        }
    }

    fun clearTestResult() {
        _testResult.value = null
    }

    fun testDraftConnection(draft: DriveEntity, plainPassword: String) {
        viewModelScope.launch {
            _testingConnection.value = true
            _testResult.value = null
            val tempDrive = draft.copy(
                encryptedPassword = CredentialVault.encrypt(plainPassword)
            )
            val result = runCatching {
                DriveClientFactory.create(app, tempDrive).testConnection()
            }.getOrElse {
                ConnectionTestResult(false, it.message ?: "Connection failed", 0L)
            }
            _testResult.value = result
            _testingConnection.value = false
            logDao.insert(
                ConnectionLogEntity(
                    driveName = "${draft.name.ifBlank { draft.protocolEnum.displayName }} (${draft.normalizedLetter})",
                    protocol = draft.protocolEnum.shortCode,
                    success = result.success,
                    message = result.message,
                    latencyMs = result.latencyMs
                )
            )
        }
    }

    fun saveDrive(draft: DriveEntity, plainPassword: String, keepExistingPassword: Boolean) {
        viewModelScope.launch {
            val encPass = when {
                !preferences.value.saveCredentialsSecurely -> ""
                plainPassword.isNotEmpty() -> CredentialVault.encrypt(plainPassword)
                keepExistingPassword -> draft.encryptedPassword
                else -> ""
            }
            val finalDrive = draft.copy(
                id = draft.id.ifBlank { "drv_${UUID.randomUUID().toString().take(8)}" },
                driveLetter = draft.driveLetter.trim().uppercase().take(1).ifEmpty { suggestNextLetter() },
                encryptedPassword = encPass,
                readOnly = if (!draft.protocolEnum.supportsWrite) true else draft.readOnly
            )
            driveDao.upsert(finalDrive)
            if (finalDrive.protocolEnum == DriveProtocol.LOCAL) {
                DriveClientFactory.create(app, finalDrive).testConnection()
            }
            emitMessage("Saved ${finalDrive.normalizedLetter} ${finalDrive.name}")
            notifyDocumentsChanged()
        }
    }

    fun deleteDrive(drive: DriveEntity) {
        viewModelScope.launch {
            driveDao.deleteById(drive.id)
            pinnedDao.deleteForDrive(drive.id)
            cacheManager.clearDriveCache(drive.id)
            if (_explorerState.value.activeDriveId == drive.id) {
                _explorerState.update { it.copy(activeDriveId = null, files = emptyList()) }
            }
            emitMessage("Removed ${drive.normalizedLetter} ${drive.name}")
            notifyDocumentsChanged()
            refreshCacheStats()
        }
    }

    fun suggestNextLetter(): String {
        val used = drives.value.map { it.driveLetter.uppercase().take(1) }.toSet()
        val candidates = listOf("W", "F", "S", "H", "M", "N", "P", "G", "D", "K", "T", "V", "Z")
        return candidates.firstOrNull { it !in used } ?: ('A'..'Z').firstOrNull { it.toString() !in used }?.toString() ?: "Z"
    }

    // Transfer Controls
    fun cancelTransfer(id: String) = transferEngine.cancel(id)

    fun retryTransfer(t: TransferEntity) {
        if (t.sourceDriveId == "torrent_sandbox" || t.id.startsWith("tor_tx_")) {
            viewModelScope.launch {
                val res = conflictCoordinator.retryWithFreshMetadata(t.id)
                emitConflictResultMessage(res)
            }
        } else if (t.sourceDriveId == "auto_upload" || t.id.startsWith("auto_tx_")) {
            viewModelScope.launch {
                com.example.protocol.SkipProgressGuard.attachPersistenceDir(app.filesDir)
                com.example.protocol.SkipProgressGuard.clear(t.id)
                db.transferDao().updateProgress(
                    id = t.id,
                    status = com.example.data.TransferStatus.QUEUED.name,
                    transferred = t.transferredBytes,
                    total = t.totalBytes,
                    speed = 0L,
                    error = com.example.protocol.SkipProgressGuard.STATUS_PREPARING_SOURCE
                )
                val wifiOnly = prefsRepo.preferences.first().wifiOnlyRemote
                AutoUploadWorker.runRetryNow(app, wifiOnly, t.id)
                emitMessage("Retrying ${t.fileName} — checking source & staging capacity")
            }
        } else {
            transferEngine.retry(t)
        }
    }

    fun replaceConflictTransfer(t: TransferEntity) {
        viewModelScope.launch {
            val res = conflictCoordinator.replaceConflictFile(t.id)
            emitConflictResultMessage(res)
        }
    }

    fun deleteRemoteConflictTransfer(t: TransferEntity) {
        viewModelScope.launch {
            val res = conflictCoordinator.deleteRemoteOnly(t.id)
            emitConflictResultMessage(res)
        }
    }

    fun skipAndVerifyConflictTransfer(t: TransferEntity) {
        viewModelScope.launch {
            val res = conflictCoordinator.skipAndVerifyExisting(t.id)
            emitConflictResultMessage(res)
        }
    }

    fun bulkVerifyIdenticalTransfers() {
        if (isBulkVerifyingIdentical.value) return
        val uiMap = conflictUiStates.value
        val eligibleIds = transfers.value
            .filter { t ->
                com.example.protocol.RemoteConflictInfo.isEligibleForBulkIdenticalVerify(
                    status = t.statusEnum,
                    errorMessage = t.errorMessage,
                    targetPath = t.targetPath,
                    totalBytes = t.totalBytes,
                    uiConflict = uiMap[t.id]?.conflict
                )
            }
            .map { it.id }
            .distinct()
        if (eligibleIds.isEmpty()) {
            emitMessage("No authoritatively verified identical files ready for bulk verification")
            return
        }
        viewModelScope.launch {
            val summary = conflictCoordinator.bulkVerifyIdentical(eligibleIds)
            emitMessage(summary.toUserSummary())
        }
    }

    private fun emitConflictResultMessage(result: ConflictResolutionResult) {
        when (result) {
            is ConflictResolutionResult.ReplacedAndQueued -> emitMessage(result.message)
            is ConflictResolutionResult.RemoteDeleted -> emitMessage(result.message)
            is ConflictResolutionResult.SkippedAndVerified -> emitMessage(result.message)
            is ConflictResolutionResult.RetryQueued -> emitMessage(result.message)
            is ConflictResolutionResult.ConflictDetected -> emitMessage("${result.info.kind.label}: choose an action on the upload card")
            is ConflictResolutionResult.Error -> emitMessage(result.message)
        }
    }
    fun clearFinishedTransfers() {
        viewModelScope.launch {
            transferDao.clearFinished()
            com.example.torrent.CompletionNotifier.clearAll(app)
        }
    }

    fun clearCompletedHistory() {
        viewModelScope.launch {
            transferDao.clearCompletedHistory()
            com.example.torrent.CompletionNotifier.clearAll(app)
            emitMessage("Cleared completion history")
        }
    }

    // Sync / Folder Compare
    fun updateSyncSelection(source: DriveEntity?, sourcePath: String, target: DriveEntity?, targetPath: String) {
        _syncState.update {
            it.copy(sourceDrive = source, sourcePath = sourcePath, targetDrive = target, targetPath = targetPath, diffs = emptyList(), error = null)
        }
    }

    fun runFolderCompare() {
        val s = _syncState.value
        val src = s.sourceDrive ?: return
        val dst = s.targetDrive ?: return
        viewModelScope.launch {
            _syncState.update { it.copy(isComparing = true, error = null, diffs = emptyList()) }
            runCatching {
                val srcFiles = DriveClientFactory.create(app, src).list(s.sourcePath).filter { !it.isDirectory }.associateBy { it.name }
                val dstFiles = DriveClientFactory.create(app, dst).list(s.targetPath).filter { !it.isDirectory }.associateBy { it.name }
                val allNames = (srcFiles.keys + dstFiles.keys).sorted()
                allNames.map { name ->
                    val a = srcFiles[name]
                    val b = dstFiles[name]
                    val status = when {
                        a != null && b == null -> SyncDiffStatus.ONLY_IN_SOURCE
                        a == null && b != null -> SyncDiffStatus.ONLY_IN_TARGET
                        a != null && b != null && a.sizeBytes == b.sizeBytes && (a.lastModifiedMs == 0L || b.lastModifiedMs == 0L || kotlin.math.abs(a.lastModifiedMs - b.lastModifiedMs) < 2000L) ->
                            SyncDiffStatus.SAME
                        a != null && b != null && a.lastModifiedMs > b.lastModifiedMs -> SyncDiffStatus.SOURCE_NEWER
                        else -> SyncDiffStatus.TARGET_NEWER
                    }
                    SyncDiffItem(name, a, b, status)
                }
            }.onSuccess { diffs ->
                _syncState.update { it.copy(isComparing = false, diffs = diffs) }
            }.onFailure { e ->
                _syncState.update { it.copy(isComparing = false, error = e.message ?: "Compare failed") }
            }
        }
    }

    fun executeSyncMissingOrNewer() {
        val s = _syncState.value
        val src = s.sourceDrive ?: return
        val dst = s.targetDrive ?: return
        val toPush = s.diffs.filter { it.status == SyncDiffStatus.ONLY_IN_SOURCE || it.status == SyncDiffStatus.SOURCE_NEWER }
        if (toPush.isEmpty()) {
            emitMessage("Target folder is already up to date")
            return
        }
        toPush.forEach { diff ->
            diff.sourceFile?.let { file ->
                transferEngine.enqueueDriveTransfer(src, file, dst, s.targetPath, isMove = false, isSync = true)
            }
        }
        emitMessage("Queued ${toPush.size} sync transfer(s) to ${dst.normalizedLetter}")
    }

    // Settings & Cache
    fun refreshCacheStats() {
        viewModelScope.launch(Dispatchers.IO) {
            _cacheStats.value = CacheStats(
                bytesUsed = cacheManager.totalCacheBytes(),
                fileCount = cacheManager.cachedFileCount()
            )
        }
    }

    fun connectTeraBoxAccount(
        label: String,
        cookieString: String,
        hostUrl: String = "https://www.1024terabox.com",
        existingDriveId: String? = null
    ) {
        viewModelScope.launch {
            val cleanHost = TeraBoxCookieHelper.sanitizeHost(hostUrl).ifBlank { "https://www.1024terabox.com" }
            val bundle = TeraBoxCookieHelper.decodeSession(cookieString)
            val encodedPayload = bundle.copy(hostUrl = cleanHost).encode()
            val enc = CredentialVault.encrypt(encodedPayload)
            val existing = existingDriveId?.let { driveDao.getById(it) }
            val id = existing?.id ?: "terabox_${UUID.randomUUID().toString().take(8)}"
            val drive = DriveEntity(
                id = id,
                name = label.trim().ifEmpty { existing?.name ?: "My TeraBox" },
                driveLetter = existing?.driveLetter ?: "T",
                protocol = DriveProtocol.TERABOX.name,
                hostUrl = cleanHost,
                basePath = existing?.basePath ?: "/",
                username = "Google/Web Session",
                encryptedPassword = enc,
                useTls = true,
                isMounted = true,
                autoMountOnStartup = true,
                readOnly = false,
                accentIndex = existing?.accentIndex ?: 4,
                totalSpaceBytes = existing?.totalSpaceBytes ?: -1L,
                usedSpaceBytes = existing?.usedSpaceBytes ?: -1L
            )
            driveDao.upsert(drive)
            val res = DriveClientFactory.create(app, drive).testConnection()
            logDao.insert(
                ConnectionLogEntity(
                    driveName = "${drive.name} (${drive.normalizedLetter})",
                    protocol = "TBOX",
                    success = res.success,
                    message = res.message,
                    latencyMs = res.latencyMs
                )
            )
            if (res.quota != null) {
                driveDao.updateQuotaAndConnected(drive.id, res.quota.totalBytes, res.quota.usedBytes, System.currentTimeMillis())
            } else if (!res.success) {
                driveDao.updateError(drive.id, res.message)
            }
            emitMessage(if (res.success) "TeraBox ready on ${drive.normalizedLetter} — ${res.message}" else "TeraBox saved — ${res.message}")
            notifyDocumentsChanged()
        }
    }

    fun refreshTeraBoxSessionSilently(
        drive: DriveEntity,
        cookieHeader: String,
        jsToken: String,
        bdstoken: String,
        hostUrl: String
    ) {
        viewModelScope.launch {
            val cleanHost = TeraBoxCookieHelper.sanitizeHost(hostUrl).ifBlank { drive.hostUrl.ifBlank { "https://www.1024terabox.com" } }
            val current = TeraBoxCookieHelper.decodeSession(CredentialVault.decrypt(drive.encryptedPassword))
            val merged = TeraBoxCookieHelper.mergeAll(listOf(current.cookieHeader, cookieHeader))
            val updatedBundle = TeraBoxSessionBundle(
                cookieHeader = merged,
                jsToken = jsToken.ifBlank { current.jsToken },
                bdstoken = bdstoken.ifBlank { current.bdstoken },
                hostUrl = cleanHost
            )
            driveDao.upsert(
                drive.copy(
                    hostUrl = cleanHost,
                    encryptedPassword = CredentialVault.encrypt(updatedBundle.encode()),
                    lastConnectedMs = System.currentTimeMillis(),
                    lastError = ""
                )
            )
        }
    }

    fun copyDriveCookies(drive: DriveEntity, ndusOnly: Boolean) {
        viewModelScope.launch {
            val decrypted = CredentialVault.decrypt(drive.encryptedPassword)
            val bundle = TeraBoxCookieHelper.decodeSession(decrypted)
            val parsed = TeraBoxCookieHelper.parse(bundle.cookieHeader)
            if (parsed == null) {
                emitMessage("No saved TeraBox session cookie found")
                return@launch
            }
            if (ndusOnly && !parsed.hasNdus) {
                emitMessage("Saved session does not contain an ndus cookie")
                return@launch
            }
            val payload = if (ndusOnly) parsed.ndusPair else parsed.fullHeader
            val label = if (ndusOnly) "TeraBox ndus Cookie" else "TeraBox Session Cookies"
            val ok = TeraBoxCookieHelper.copySensitiveToClipboard(app, label, payload)
            emitMessage(
                when {
                    !ok -> "Unable to access clipboard"
                    ndusOnly -> "Copied ndus cookie for ${drive.name}"
                    else -> "Copied all ${parsed.keys.size} cookies for ${drive.name}"
                }
            )
        }
    }

    fun clearAllCache() {
        viewModelScope.launch(Dispatchers.IO) {
            cacheManager.clearAllCache()
            app.lruStreamingCache.clear()
            pinnedDao.clearAll()
            refreshCacheStats()
            emitMessage("Cleared LRU chunks, offline cache, and pinned copies")
        }
    }

    // Torrent-to-Cloud controls
    fun inspectTorrent(torrent: TorrentEntity?) {
        _inspectedTorrentId.value = torrent?.id
        _fileSearchQuery.value = ""
        _fileStatusFilter.value = "ALL"
        if (torrent != null) {
            reloadPagedFiles(reset = true)
        } else {
            _pagedFiles.value = emptyList()
            _pagedTotalCount.value = 0
            _pagedHasMore.value = false
        }
    }

    fun setFileQueryAndFilter(search: String, filter: String) {
        _fileSearchQuery.value = search
        _fileStatusFilter.value = filter
        reloadPagedFiles(reset = true)
    }

    fun loadNextFilePage() {
        if (!_pagedHasMore.value) return
        reloadPagedFiles(reset = false)
    }

    private fun reloadPagedFiles(reset: Boolean) {
        val torrentId = _inspectedTorrentId.value ?: return
        val search = _fileSearchQuery.value.trim()
        val filter = _fileStatusFilter.value
        val offset = if (reset) 0 else _pagedFiles.value.size
        viewModelScope.launch(Dispatchers.IO) {
            val total = db.torrentFileDao().countFilteredFiles(torrentId, search, filter)
            val page = db.torrentFileDao().queryFilesPaged(
                torrentId = torrentId,
                search = search,
                filter = filter,
                limit = FILE_PAGE_SIZE,
                offset = offset
            )
            val merged = (if (reset) page else (_pagedFiles.value + page).distinctBy { it.id })
                .sortedWith { a, b ->
                    com.example.data.naturalPathCompare(
                        a.relativePath.ifBlank { a.fileName },
                        b.relativePath.ifBlank { b.fileName }
                    )
                }
            _pagedTotalCount.value = total
            _pagedFiles.value = merged
            _pagedHasMore.value = merged.size < total
        }
    }

    private fun queryFreeInternalBytes(): Long {
        return runCatching {
            val stat = StatFs(app.filesDir.absolutePath)
            stat.availableBytes.coerceAtLeast(0L)
        }.getOrDefault(0L)
    }

    fun addTorrent(
        magnetOrUri: String,
        name: String,
        targetDrive: DriveEntity?,
        cloudPath: String,
        sequential: Boolean,
        downloadToCloud: Boolean,
        fastestFirst: Boolean = false
    ) {
        val isFileUri = magnetOrUri.startsWith("content://", true) || magnetOrUri.startsWith("file://", true)
        val isRemoteUrl = com.example.torrent.TorrentTrackers.isRemoteTorrentUrl(magnetOrUri)
        val magnetCheck = if (isFileUri || isRemoteUrl) null else com.example.torrent.TorrentIdentityHelper.inspectMagnetOrHash(magnetOrUri)
        if (magnetCheck is com.example.torrent.TorrentIdentityHelper.MagnetCheckResult.UnsupportedV2Only) {
            emitMessage("Pure BitTorrent v2 magnets (urn:btmh only) are not yet supported.")
            return
        }
        val initialHash = when (magnetCheck) {
            is com.example.torrent.TorrentIdentityHelper.MagnetCheckResult.Supported -> magnetCheck.v1InfoHash
            else -> ""
        }
        if (!isFileUri && !isRemoteUrl && initialHash.isBlank()) {
            emitMessage("Invalid magnet URI, infohash, or .torrent URL")
            return
        }
        viewModelScope.launch {
            val id = "tor_${UUID.randomUUID().toString().take(8)}"
            var storedUri = magnetOrUri
            var resolvedHash = initialHash
            var resolvedName = name
            if (isFileUri) {
                val cached = withContext(Dispatchers.IO) {
                    com.example.torrent.TorrentFileStorage.cacheTorrentUri(app, Uri.parse(magnetOrUri), preferredId = id)
                }
                if (cached == null) {
                    emitMessage("Could not read selected .torrent file. Please pick it again.")
                    return@launch
                }
                storedUri = cached.toURI().toString()
                val parseResult = runCatching {
                    val ti = withContext(Dispatchers.IO) {
                        val maxTorrentBytes = 16L * 1024L * 1024L
                        if (cached.length() !in 1L..maxTorrentBytes) {
                            throw IllegalStateException(".torrent file exceeds 16 MB safety limit")
                        }
                        org.libtorrent4j.TorrentInfo(cached.readBytes())
                    }
                    val parsedHash = com.example.torrent.TorrentIdentityHelper.extractSupportedV1Hash(ti)
                    Triple(parsedHash, ti.name(), true)
                }.getOrNull()
                if (parseResult != null && parseResult.first == null) {
                    withContext(Dispatchers.IO) { cached.delete() }
                    emitMessage("Pure BitTorrent v2 (.torrent without SHA-1 v1 hash) is not yet supported.")
                    return@launch
                }
                if (parseResult != null) {
                    val parsedHash = parseResult.first.orEmpty()
                    if (com.example.torrent.TorrentFileStorage.isRealInfoHash(parsedHash)) {
                        resolvedHash = parsedHash
                    }
                    if (resolvedName.isBlank() || resolvedName == "Torrent" || resolvedName == "Torrent File") {
                        parseResult.second.takeIf { it.isNotBlank() }?.let { resolvedName = it }
                    }
                }
            }
            if (resolvedHash.isNotBlank() && com.example.torrent.TorrentFileStorage.isRealInfoHash(resolvedHash)) {
                val existing = withContext(Dispatchers.IO) { db.torrentDao().getByHash(resolvedHash) }
                if (existing != null) {
                    val updatedTargetId = targetDrive?.id?.takeIf { it.isNotBlank() } ?: existing.targetDriveId
                    val updatedCloudPath = if (cloudPath.isNotBlank()) PathUtils.fixedTorrentsBasePath(cloudPath) else existing.targetCloudPath
                    val updated = existing.copy(
                        magnetOrUri = if (isFileUri) storedUri else existing.magnetOrUri.ifBlank { storedUri },
                        targetDriveId = updatedTargetId,
                        targetCloudPath = updatedCloudPath,
                        downloadToCloud = downloadToCloud && updatedTargetId.isNotBlank(),
                        state = if (existing.stateEnum == TorrentState.COMPLETED) existing.state else TorrentState.QUEUED.name,
                        errorMessage = ""
                    )
                    db.torrentDao().upsert(updated)
                    if (existing.stateEnum != TorrentState.COMPLETED) {
                        TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_RESUME, existing.id)
                    }
                    emitMessage("Recovered existing task '${existing.name}' (completed files preserved)")
                    return@launch
                }
            }
            if (resolvedHash.isBlank()) {
                resolvedHash = UUID.randomUUID().toString().replace("-", "").padEnd(40, '0').take(40)
            }
            db.torrentDao().upsert(
                TorrentEntity(
                    id = id,
                    infoHash = resolvedHash,
                    name = resolvedName.ifBlank { "Torrent" },
                    magnetOrUri = storedUri,
                    state = TorrentState.QUEUED.name,
                    targetDriveId = targetDrive?.id ?: "",
                    targetCloudPath = PathUtils.fixedTorrentsBasePath(cloudPath),
                    downloadToCloud = downloadToCloud && targetDrive != null,
                    sequential = sequential,
                    fastestFirst = fastestFirst
                )
            )
            TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_ADD_MAGNET, id)
            emitMessage(
                if (downloadToCloud && targetDrive != null) "Added '$resolvedName' → ${targetDrive.normalizedLetter}$cloudPath"
                else "Added '$resolvedName' → Device Storage"
            )
        }
    }

    fun pauseTorrent(t: TorrentEntity) = TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_PAUSE, t.id)
    fun resumeTorrent(t: TorrentEntity) = TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_RESUME, t.id)
    fun pauseAllTorrents() = TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_PAUSE_ALL)
    fun resumeAllTorrents() = TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_RESUME_ALL)
    fun recheckTorrent(t: TorrentEntity) = TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_RECHECK, t.id)
    fun toggleTorrentSequential(t: TorrentEntity, seq: Boolean) =
        TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_TOGGLE_SEQ, t.id, boolVal = seq)
    fun toggleTorrentFastestFirst(t: TorrentEntity, enabled: Boolean) =
        TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_TOGGLE_FASTEST_FIRST, t.id, boolVal = enabled)
    fun addTorrentTracker(t: TorrentEntity, url: String) =
        TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_ADD_TRACKER, t.id, trackerUrl = url)
    fun boostTorrentTrackers(t: TorrentEntity) {
        TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_BOOST_TRACKERS, t.id)
        emitMessage("Injected fast public trackers & re-announced '${t.name}'")
    }
    fun boostAllTorrents() {
        TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_BOOST_TRACKERS)
        emitMessage("Boosted trackers & re-announced all active torrents")
    }
    fun removeTorrent(t: TorrentEntity, deleteLocalFiles: Boolean = true) =
        TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_REMOVE, t.id, deleteLocalFiles)

    fun forceStartTorrent(t: TorrentEntity) {
        TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_FORCE_START, t.id)
        emitMessage("Force started '${t.name}'")
    }

    fun forceReannounceTorrent(t: TorrentEntity) {
        TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_FORCE_REANNOUNCE, t.id)
        emitMessage("Re-announced '${t.name}' to trackers & DHT")
    }

    fun setTorrentLocation(t: TorrentEntity, newPath: String) {
        if (newPath.isBlank()) return
        TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_SET_LOCATION, t.id, text1 = newPath.trim())
        emitMessage("Moving '${t.name}' to ${newPath.trim()}")
    }

    fun renameTorrent(t: TorrentEntity, newName: String) {
        val clean = newName.trim()
        if (clean.isEmpty()) return
        TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_RENAME_TORRENT, t.id, text1 = clean)
        emitMessage("Renamed torrent to '$clean'")
    }

    fun replaceTorrentTrackers(t: TorrentEntity, trackersText: String) {
        TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_REPLACE_TRACKERS, t.id, text1 = trackersText)
        emitMessage("Updated trackers for '${t.name}'")
    }

    fun toggleFirstLastPiecesFirst(t: TorrentEntity, enabled: Boolean) {
        TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_TOGGLE_FIRST_LAST_PIECES, t.id, boolVal = enabled)
        emitMessage(if (enabled) "Prioritizing first & last 5% pieces" else "First/last piece priority off")
    }

    fun setTorrentOptions(t: TorrentEntity, dlLimitKbps: Int, ulLimitKbps: Int, shareRatioLimit: Float) {
        TorrentCloudService.sendAction(
            app,
            TorrentCloudService.ACTION_SET_TORRENT_OPTIONS,
            t.id,
            int1 = dlLimitKbps.coerceAtLeast(0),
            int2 = ulLimitKbps.coerceAtLeast(0),
            float1 = shareRatioLimit.coerceAtLeast(0f)
        )
        emitMessage("Updated limits for '${t.name}'")
    }

    fun updateTorrentCategoryAndTags(t: TorrentEntity, category: String, tags: String, autoManage: Boolean) {
        TorrentCloudService.sendAction(
            app,
            TorrentCloudService.ACTION_UPDATE_CATEGORY_TAGS,
            t.id,
            text1 = category.trim(),
            text2 = tags.trim(),
            boolVal = autoManage
        )
        emitMessage("Updated category/tags for '${t.name}'")
    }

    fun getMagnetUriForCopy(t: TorrentEntity): String {
        return TorrentCloudService.getLiveMagnetUri(t.infoHash)?.takeIf { it.isNotBlank() }
            ?: t.magnetOrUri.takeIf { it.startsWith("magnet:", ignoreCase = true) }
            ?: if (TorrentFileStorage.isRealInfoHash(t.infoHash)) {
                LibreTorrentBridge.buildMagnetFromInfoHash(t.infoHash, t.name)
            } else t.magnetOrUri
    }

    fun copyTextToClipboard(label: String, text: String) {
        runCatching {
            val cm = app.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText(label, text))
            emitMessage("Copied $label")
        }.onFailure { emitMessage("Could not copy $label") }
    }

    fun exportTorrentToUri(t: TorrentEntity, destUri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val maxTorrentBytes = 16L * 1024L * 1024L
            val exportedBytes = TorrentCloudService.exportTorrentBytes(t.infoHash)
            if (exportedBytes != null && exportedBytes.isNotEmpty()) {
                runCatching {
                    app.contentResolver.openOutputStream(destUri)?.use { it.write(exportedBytes) }
                        ?: error("Could not open output stream")
                }.onSuccess {
                    emitMessage("Exported '${t.name}.torrent'")
                }.onFailure {
                    emitMessage("Export failed: ${it.message ?: "error"}")
                }
                return@launch
            }
            val cachedUri = t.magnetOrUri
            if (cachedUri.startsWith("file://", true) || cachedUri.startsWith("content://", true)) {
                val u = Uri.parse(cachedUri)
                var copiedBytes = 0L
                val copyRes = runCatching {
                    val input = if (u.scheme == "file") {
                        val src = File(u.path ?: "")
                        if (!src.exists() || src.length() > maxTorrentBytes) {
                            throw IllegalStateException("Torrent file missing or exceeds 16 MB limit")
                        }
                        src.inputStream()
                    } else {
                        app.contentResolver.openInputStream(u)
                    } ?: throw IllegalStateException("Metadata not available to export yet")
                    input.use { src ->
                        val output = app.contentResolver.openOutputStream(destUri)
                            ?: error("Could not open output stream")
                        output.use { dst ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val read = src.read(buf)
                                if (read <= 0) break
                                copiedBytes += read
                                if (copiedBytes > maxTorrentBytes) {
                                    throw IllegalStateException("Torrent file exceeds 16 MB limit")
                                }
                                dst.write(buf, 0, read)
                            }
                        }
                    }
                }
                copyRes.onSuccess {
                    emitMessage(if (copiedBytes > 0L) "Exported '${t.name}.torrent'" else "Metadata not available to export yet")
                }.onFailure {
                    emitMessage("Export failed: ${it.message ?: "error"}")
                }
            } else {
                emitMessage("Metadata not available to export yet")
            }
        }
    }

    fun openTorrentDestinationFolder(t: TorrentEntity) {
        val localDrive = drives.value.firstOrNull { it.protocolEnum == DriveProtocol.LOCAL && it.isMounted }
            ?: drives.value.firstOrNull { it.isMounted }
        if (localDrive == null) {
            emitMessage("Mount a local drive in Drives tab first")
            return
        }
        val relPath = if (t.autoManage && t.category.isNotBlank()) "/Torrents/${t.category}" else "/Torrents"
        selectTab(AppTab.DRIVES)
        openDriveInExplorer(localDrive, relPath)
    }

    fun toggleAltMode() {
        viewModelScope.launch {
            val next = !preferences.value.altModeEnabled
            prefsRepo.setAltModeEnabled(next)
            TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_APPLY_LIMITS)
            emitMessage(if (next) "Turtle Mode ON (Alternative Speed Limits)" else "Global Speed Limits active")
        }
    }

    fun saveSpeedSettings(
        globalDlKbps: Int,
        globalUlKbps: Int,
        altDlKbps: Int,
        altUlKbps: Int,
        scheduleEnabled: Boolean,
        fromHour: Int,
        fromMinute: Int,
        toHour: Int,
        toMinute: Int,
        scheduleDays: String,
        rateLimitUtp: Boolean,
        rateLimitIpOverhead: Boolean,
        rateLimitLan: Boolean
    ) {
        viewModelScope.launch {
            prefsRepo.saveSpeedSettings(
                globalDlKbps = globalDlKbps,
                globalUlKbps = globalUlKbps,
                altDlKbps = altDlKbps,
                altUlKbps = altUlKbps,
                scheduleEnabled = scheduleEnabled,
                fromHour = fromHour,
                fromMinute = fromMinute,
                toHour = toHour,
                toMinute = toMinute,
                scheduleDays = scheduleDays,
                rateLimitUtp = rateLimitUtp,
                rateLimitIpOverhead = rateLimitIpOverhead,
                rateLimitLan = rateLimitLan
            )
            TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_APPLY_NETWORK_SETTINGS)
            emitMessage("Speed & rate limit settings saved")
        }
    }

    fun saveConnectionSettings(
        peerProtocol: String,
        listenPort: Int,
        useUpnpNatPmp: Boolean,
        maxGlobalConnEnabled: Boolean,
        maxGlobalConn: Int,
        maxPerTorrentConnEnabled: Boolean,
        maxPerTorrentConn: Int,
        maxGlobalUlSlotsEnabled: Boolean,
        maxGlobalUlSlots: Int,
        maxPerTorrentUlSlotsEnabled: Boolean,
        maxPerTorrentUlSlots: Int,
        proxyType: String,
        proxyHost: String,
        proxyPort: Int,
        proxyHostnameLookup: Boolean,
        proxyAuthEnabled: Boolean,
        proxyUsername: String,
        proxyPlainPassword: String,
        keepExistingProxyPassword: Boolean,
        proxyForBt: Boolean,
        proxyForPeers: Boolean,
        proxyForRss: Boolean,
        proxyForGeneral: Boolean,
        ipFilterEnabled: Boolean,
        ipFilterPath: String,
        ipFilterTrackers: Boolean,
        bannedIpsText: String
    ) {
        viewModelScope.launch {
            val currentEnc = preferences.value.proxyEncryptedPassword
            val encPass = when {
                proxyPlainPassword.isNotEmpty() -> CredentialVault.encrypt(proxyPlainPassword)
                keepExistingProxyPassword -> currentEnc
                else -> ""
            }
            prefsRepo.saveConnectionSettings(
                peerProtocol = peerProtocol,
                listenPort = listenPort,
                useUpnpNatPmp = useUpnpNatPmp,
                maxGlobalConnEnabled = maxGlobalConnEnabled,
                maxGlobalConn = maxGlobalConn,
                maxPerTorrentConnEnabled = maxPerTorrentConnEnabled,
                maxPerTorrentConn = maxPerTorrentConn,
                maxGlobalUlSlotsEnabled = maxGlobalUlSlotsEnabled,
                maxGlobalUlSlots = maxGlobalUlSlots,
                maxPerTorrentUlSlotsEnabled = maxPerTorrentUlSlotsEnabled,
                maxPerTorrentUlSlots = maxPerTorrentUlSlots,
                proxyType = proxyType,
                proxyHost = proxyHost,
                proxyPort = proxyPort,
                proxyHostnameLookup = proxyHostnameLookup,
                proxyAuthEnabled = proxyAuthEnabled,
                proxyUsername = proxyUsername,
                proxyEncryptedPassword = encPass,
                proxyForBt = proxyForBt,
                proxyForPeers = proxyForPeers,
                proxyForRss = proxyForRss,
                proxyForGeneral = proxyForGeneral,
                ipFilterEnabled = ipFilterEnabled,
                ipFilterPath = ipFilterPath,
                ipFilterTrackers = ipFilterTrackers,
                bannedIpsText = bannedIpsText
            )
            TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_APPLY_NETWORK_SETTINGS)
            emitMessage("Connection & network settings applied")
        }
    }

    fun importIpFilterUri(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val dst = File(app.filesDir, "ipfilter/imported_filter.dat")
            runCatching {
                dst.parentFile?.mkdirs()
                app.contentResolver.openInputStream(uri)?.use { input ->
                    dst.outputStream().use { output -> input.copyTo(output) }
                } ?: error("Cannot read selected file")
            }.onSuccess {
                val p = preferences.value
                prefsRepo.saveConnectionSettings(
                    peerProtocol = p.peerProtocol,
                    listenPort = p.listenPort,
                    useUpnpNatPmp = p.useUpnpNatPmp,
                    maxGlobalConnEnabled = p.maxGlobalConnectionsEnabled,
                    maxGlobalConn = p.maxGlobalConnections,
                    maxPerTorrentConnEnabled = p.maxPerTorrentConnectionsEnabled,
                    maxPerTorrentConn = p.maxPerTorrentConnections,
                    maxGlobalUlSlotsEnabled = p.maxGlobalUploadSlotsEnabled,
                    maxGlobalUlSlots = p.maxGlobalUploadSlots,
                    maxPerTorrentUlSlotsEnabled = p.maxPerTorrentUploadSlotsEnabled,
                    maxPerTorrentUlSlots = p.maxPerTorrentUploadSlots,
                    proxyType = p.proxyType,
                    proxyHost = p.proxyHost,
                    proxyPort = p.proxyPort,
                    proxyHostnameLookup = p.proxyHostnameLookup,
                    proxyAuthEnabled = p.proxyAuthEnabled,
                    proxyUsername = p.proxyUsername,
                    proxyEncryptedPassword = p.proxyEncryptedPassword,
                    proxyForBt = p.proxyForBitTorrent,
                    proxyForPeers = p.proxyForPeers,
                    proxyForRss = p.proxyForRss,
                    proxyForGeneral = p.proxyForGeneral,
                    ipFilterEnabled = true,
                    ipFilterPath = dst.absolutePath,
                    ipFilterTrackers = p.ipFilterApplyToTrackers,
                    bannedIpsText = p.bannedIpsText
                )
                TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_RELOAD_IP_FILTER)
                emitMessage("IP filter imported & applied")
            }.onFailure {
                emitMessage("Failed to import IP filter: ${it.message ?: "error"}")
            }
        }
    }

    fun reloadIpFilter() {
        TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_RELOAD_IP_FILTER)
        emitMessage("Reloading IP filter rules…")
    }

    fun updateSpeedLimits(dlKbps: Int, ulKbps: Int) {
        viewModelScope.launch {
            prefsRepo.setSpeedLimits(dlKbps, ulKbps)
            TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_APPLY_LIMITS)
            emitMessage("Speed limits updated")
        }
    }

    fun openLocalTorrentFile(torrent: TorrentEntity, file: TorrentFileEntity) {
        val local = File(torrent.saveDir, file.relativePath)
        if (!local.exists()) {
            emitMessage("File not downloaded yet (or already moved to cloud)")
            return
        }
        runCatching {
            val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", local)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, com.example.protocol.guessMimeType(file.fileName))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            app.startActivity(Intent.createChooser(intent, "Open ${file.fileName}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { emitMessage(it.message ?: "No app available to open this file") }
    }

    fun changeTorrentFilePriority(file: TorrentFileEntity, priority: TorrentFilePriority) {
        viewModelScope.launch {
            db.torrentFileDao().updatePriority(file.id, priority.name)
            TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_APPLY_PRIORITIES, file.torrentId)
            reloadPagedFiles(reset = true)
        }
    }

    fun retryQuarantinedFile(torrentId: String, fileIndex: Int) {
        TorrentCloudService.sendAction(
            app,
            TorrentCloudService.ACTION_RETRY_QUARANTINED,
            torrentId = torrentId,
            fileIndex = fileIndex
        )
        emitMessage("Queued quarantined file for retry")
        viewModelScope.launch {
            kotlinx.coroutines.delay(500)
            reloadPagedFiles(reset = true)
        }
    }

    fun updateTorrentSandboxCapGb(gb: Int) = viewModelScope.launch {
        prefsRepo.setTorrentSandboxCapGb(gb)
        if (TorrentCloudService.isServiceRunning) {
            TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_APPLY_STORAGE_POLICY)
        }
    }
    fun updateTorrentSandboxCapMb(mb: Int) = viewModelScope.launch {
        prefsRepo.setTorrentSandboxCapMb(mb)
        if (TorrentCloudService.isServiceRunning) {
            TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_APPLY_STORAGE_POLICY)
        }
    }
    fun applySandboxStoragePolicy(mode: com.example.torrent.SandboxLimitMode, manualLimitMb: Int) = viewModelScope.launch {
        prefsRepo.applySandboxStoragePolicy(mode.name, manualLimitMb)
        if (TorrentCloudService.isServiceRunning) {
            TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_APPLY_STORAGE_POLICY)
        }
        val modeLabel = if (mode == com.example.torrent.SandboxLimitMode.AUTOMATIC) "Automatic" else "Manual (${String.format(java.util.Locale.US, "%.1f GB", manualLimitMb / 1024f)})"
        emitMessage("Sandbox storage policy applied: $modeLabel")
    }
    fun applySafeHeadroomMb(headroomMb: Int) = viewModelScope.launch {
        val floorBytes = deviceProfileCached.minFreeReserveBytes
        val effectiveBytes = com.example.torrent.SandboxStoragePolicy.resolveProtectedReserveBytes(
            configuredSafeHeadroomMb = headroomMb,
            mandatoryFloorBytes = floorBytes
        )
        val persistedMb = if (headroomMb <= 0) {
            0
        } else {
            (effectiveBytes / com.example.torrent.SandboxStoragePolicy.MIB).toInt()
        }
        prefsRepo.setSafeHeadroomMb(persistedMb)
        if (TorrentCloudService.isServiceRunning) {
            TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_APPLY_STORAGE_POLICY)
        }
        val label = if (persistedMb <= 0) {
            "Default (${com.example.torrent.SandboxStoragePolicy.formatGbTrim(floorBytes)})"
        } else {
            com.example.torrent.SandboxStoragePolicy.formatGbTrim(effectiveBytes)
        }
        emitMessage("Safe Headroom applied: $label")
    }
    fun updateSrtfWindowSize(size: Int) = viewModelScope.launch { prefsRepo.setSrtfWindowSize(size) }
    fun updateSkipSidecarMetadata(enabled: Boolean) = viewModelScope.launch { prefsRepo.setSkipSidecarMetadata(enabled) }
    fun updateDownloadSubtitlesLast(enabled: Boolean) = viewModelScope.launch { prefsRepo.setDownloadSubtitlesLast(enabled) }
    fun updateUplinkGuard(enabled: Boolean) = viewModelScope.launch {
        TeraBoxCloudProvider.uplinkGuardEnabled = enabled
        prefsRepo.setUplinkGuardEnabled(enabled)
        emitMessage(if (enabled) "Uplink Guard ON (caps UL while DL > 600 KB/s)" else "Uplink Guard OFF (full upload always)")
    }
    fun updateAutoReplaceIncompleteUploads(enabled: Boolean) = viewModelScope.launch {
        prefsRepo.setAutoReplaceIncompleteUploads(enabled)
        emitMessage(
            if (enabled) "Auto-replace incomplete remote uploads ON"
            else "Auto-replace incomplete remote uploads OFF — always ask first"
        )
    }
    fun updateAutoVerifyIdenticalRemoteFiles(enabled: Boolean) = viewModelScope.launch {
        prefsRepo.setAutoVerifyIdenticalRemoteFiles(enabled)
        emitMessage(
            if (enabled) "Auto-verify identical remote files ON"
            else "Auto-verify identical remote files OFF — ask before skipping"
        )
    }
    fun updateSafStagingBudgetMb(mb: Int) = viewModelScope.launch {
        val clamped = mb.coerceIn(1024, 16384)
        prefsRepo.setSafStagingBudgetMb(clamped)
        _safStagingSnapshot.value = com.example.protocol.NonSeekableSafStager.sharedFor(
            app,
            clamped.toLong() * 1024L * 1024L
        ).capacitySnapshot()
        emitMessage("SAF staging budget set to ${clamped / 1024} GiB")
    }

    fun updateDiagLoggingEnabled(enabled: Boolean) = viewModelScope.launch {
        prefsRepo.setDiagLoggingEnabled(enabled)
        com.example.diagnostics.BlackBoxLogger.applyConfig(enabled = enabled)
        emitMessage(if (enabled) "Diagnostic logging enabled" else "Diagnostic logging paused")
    }

    fun updateDiagDetailLevel(level: String) = viewModelScope.launch {
        val sev = com.example.diagnostics.DiagnosticSeverity.fromStored(level)
        prefsRepo.setDiagDetailLevel(sev.name)
        com.example.diagnostics.BlackBoxLogger.applyConfig(detailLevel = sev)
        emitMessage("Log detail level set to ${sev.name}")
    }

    fun updateDiagMaxStorageMb(mb: Int) = viewModelScope.launch {
        val clamped = com.example.diagnostics.DiagnosticSchema.ALLOWED_RETENTION_MB.minByOrNull { kotlin.math.abs(it - mb) }
            ?: com.example.diagnostics.DiagnosticSchema.DEFAULT_RETENTION_MB
        prefsRepo.setDiagMaxStorageMb(clamped)
        com.example.diagnostics.BlackBoxLogger.applyConfig(retentionMb = clamped)
        emitMessage("Log storage limit set to $clamped MB")
    }
    fun updateLastTorrentAddMode(mode: String) = viewModelScope.launch { prefsRepo.setLastTorrentAddMode(mode) }
    fun clearSandboxTemp() {
        TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_CLEAR_SANDBOX_TEMP)
        emitMessage("Clearing orphaned sandbox temp files...")
    }
    fun updateWakeLock(enabled: Boolean) = viewModelScope.launch { prefsRepo.setWakeLockEnabled(enabled) }
    fun updateAlwaysAwakeMode(enabled: Boolean) = viewModelScope.launch {
        prefsRepo.setAlwaysAwakeMode(enabled)
        if (enabled && TorrentCloudService.isUiInForeground) {
            TorrentCloudService.sendAction(getApplication(), TorrentCloudService.ACTION_BOOT_RESUME)
        }
    }
    fun updateKeepTransfersActive(enabled: Boolean) = viewModelScope.launch {
        prefsRepo.setKeepTransfersActive(enabled)
        emitMessage(
            if (enabled) "Keep Transfers Active enabled (active-only wake locks)"
            else "Keep Transfers Active disabled — locks released when idle"
        )
    }
    fun updateAutoResumeAfterReboot(enabled: Boolean) = viewModelScope.launch {
        prefsRepo.setAutoResumeAfterReboot(enabled)
        if (enabled) {
            com.example.workers.ServiceWatchdogWorker.schedule(app)
            emitMessage("Auto-Resume After Reboot enabled")
        } else {
            emitMessage("Auto-Resume After Reboot disabled")
        }
    }
    fun resumeAfterUserTap() = viewModelScope.launch {
        com.example.torrent.BootRecoveryPolicy.clearTapToResumeNotification(app)
        com.example.torrent.BootRecoveryPolicy.clearTimeoutMarkerSync(app)
        val started = TorrentCloudService.startForRecovery(app)
        if (started) {
            prefsRepo.setBootRecoveryState("Resuming active transfers…", needsUserTap = false)
            emitMessage("Resuming active transfers")
        } else {
            prefsRepo.setBootRecoveryState(
                "Could not start engine service — check battery restrictions",
                needsUserTap = true
            )
            emitMessage("Android blocked service start — check battery settings")
        }
    }

    fun updateAnimationsEnabled(enabled: Boolean) = viewModelScope.launch {
        prefsRepo.setAnimationsEnabled(enabled)
    }
    fun updateNotificationPreferences(
        downloads: Boolean,
        uploads: Boolean,
        storageWarnings: Boolean,
        recovery: Boolean
    ) = viewModelScope.launch {
        prefsRepo.setNotificationPreferences(downloads, uploads, storageWarnings, recovery)
    }

    fun updateAutoRestartStalled(enabled: Boolean) = viewModelScope.launch {
        prefsRepo.setAutoRestartStalled(enabled)
        emitMessage(
            if (enabled) "Auto-restart stalled transfers enabled (2m 30s)"
            else "Auto-restart stalled transfers paused"
        )
    }

    fun updateAutoUploadConfig(enabled: Boolean, sourceUri: String, targetDriveId: String, deleteAfter: Boolean) {
        viewModelScope.launch {
            prefsRepo.setAutoUploadConfig(enabled, sourceUri, targetDriveId, deleteAfter)
            AutoUploadWorker.schedule(app, enabled, preferences.value.wifiOnlyRemote)
            emitMessage(if (enabled) "Auto-Upload watcher enabled (15m interval)" else "Auto-Upload watcher paused")
        }
    }

    fun runAutoUploadNow() {
        AutoUploadWorker.runOnceNow(app, preferences.value.wifiOnlyRemote)
        emitMessage("Running AutoCloud folder scan...")
    }

    fun clearLogs() {
        viewModelScope.launch { logDao.clear() }
    }

    fun updateWifiOnly(v: Boolean) = viewModelScope.launch { prefsRepo.setWifiOnlyRemote(v) }
    fun updateConfirmDelete(v: Boolean) = viewModelScope.launch { prefsRepo.setConfirmBeforeDelete(v) }
    fun updateDefaultReadOnly(v: Boolean) = viewModelScope.launch { prefsRepo.setDefaultReadOnly(v) }
    fun updateAutoMount(v: Boolean) = viewModelScope.launch { prefsRepo.setAutoMountStartup(v) }
    fun updateCacheLimitMb(v: Int) = viewModelScope.launch { prefsRepo.setGlobalCacheLimitMb(v) }
    fun updateSaveCreds(v: Boolean) = viewModelScope.launch { prefsRepo.setSaveCredentialsSecurely(v) }
    fun updateThemeMode(mode: String) = viewModelScope.launch { prefsRepo.setThemeMode(mode) }

    fun updateRemoteServerEnabled(enabled: Boolean) {
        viewModelScope.launch {
            prefsRepo.setRemoteServerEnabled(enabled)
            TorrentCloudService.sendAction(
                app,
                if (enabled) TorrentCloudService.ACTION_REMOTE_START else TorrentCloudService.ACTION_REMOTE_STOP
            )
            emitMessage(if (enabled) "Starting PC Remote Control server…" else "PC Remote Control server stopped")
        }
    }

    fun setRemoteServerRunning(start: Boolean) {
        TorrentCloudService.sendAction(
            app,
            if (start) TorrentCloudService.ACTION_REMOTE_START else TorrentCloudService.ACTION_REMOTE_STOP
        )
        emitMessage(if (start) "Starting PC Remote Control server…" else "Stopping PC Remote Control server…")
    }

    fun updateRemoteServerPort(port: Int) {
        val clean = port.coerceIn(1024, 65535)
        viewModelScope.launch {
            prefsRepo.setRemoteServerPort(clean)
            if (pcRemoteState.value.isRunning) {
                TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_REMOTE_START)
            }
            emitMessage("PC Remote port set to $clean")
        }
    }

    fun setRemoteServerPin(pin: String) {
        val clean = pin.trim()
        if (clean.length < 4) {
            emitMessage("PIN/Password must be at least 4 characters")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val hashed = com.example.remote.RemoteAuthHelper.hashPin(clean)
            prefsRepo.setRemoteServerPin(hashed.hashBase64, hashed.saltBase64)
            TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_REMOTE_INVALIDATE_SESSIONS)
            emitMessage("PC Remote PIN/password updated")
        }
    }

    fun clearRemoteServerPin() {
        viewModelScope.launch {
            prefsRepo.setRemoteServerPin("", "")
            TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_REMOTE_INVALIDATE_SESSIONS)
            emitMessage("PC Remote PIN protection removed")
        }
    }

    fun openSystemFilesPicker() {
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(DocumentsContract.buildRootsUri("${app.packageName}.documents"), DocumentsContract.Root.MIME_TYPE_ITEM)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            app.startActivity(intent)
        }.onFailure {
            runCatching {
                val fallback = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                app.startActivity(fallback)
            }.onFailure { emitMessage("Open the system Files app to see Water Drive Live Storage") }
        }
    }

    // --- Dual Torrent Engine Profiles (Sequential + Traditional) ---

    fun switchTorrentEngineProfile(target: TorrentEngineProfile) {
        TorrentCloudService.sendAction(
            context = app,
            action = TorrentCloudService.ACTION_SWITCH_PROFILE,
            text1 = target.name
        )
        emitMessage("Switching to ${target.label} profile...")
    }

    fun saveTraditionalSettings(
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
        adaptiveBufferEnabled: Boolean = true,
        adaptiveLowThresholdPct: Int = 60,
        adaptiveHighThresholdPct: Int = 80,
        adaptiveLowLimit: Int = 6,
        adaptiveMidLimit: Int = 2,
        adaptiveHighLimit: Int = 1
    ) {
        viewModelScope.launch(uiErrorHandler) {
            prefsRepo.saveTraditionalSettings(
                maxActiveTorrents = maxActiveTorrents,
                maxActiveDownloads = maxActiveDownloads,
                maxPerTorrentConnections = maxPerTorrentConnections,
                maxGlobalConnections = maxGlobalConnections,
                downloadLimitKbps = downloadLimitKbps,
                uploadLimitKbps = uploadLimitKbps,
                maxSimultaneousFiles = maxSimultaneousFiles,
                pieceSelection = pieceSelection,
                seedingBehavior = seedingBehavior,
                seedRatioLimit = seedRatioLimit,
                adaptiveBufferEnabled = adaptiveBufferEnabled,
                adaptiveLowThresholdPct = adaptiveLowThresholdPct,
                adaptiveHighThresholdPct = adaptiveHighThresholdPct,
                adaptiveLowLimit = adaptiveLowLimit,
                adaptiveMidLimit = adaptiveMidLimit,
                adaptiveHighLimit = adaptiveHighLimit
            )
            if (TorrentCloudService.isServiceRunning) {
                TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_APPLY_LIMITS)
                if (activeEngineProfile.value == TorrentEngineProfile.TRADITIONAL) {
                    TorrentCloudService.sendAction(
                        app,
                        TorrentCloudService.ACTION_SWITCH_PROFILE,
                        text1 = TorrentEngineProfile.TRADITIONAL.name
                    )
                }
            }
            AppEventLogger.info(
                EventCategory.TRADITIONAL_ENGINE,
                "Saved settings: active=$maxActiveTorrents/$maxActiveDownloads, conn=$maxPerTorrentConnections/$maxGlobalConnections, files=${if (maxSimultaneousFiles == 0) "ALL" else maxSimultaneousFiles}, adaptive=${if (adaptiveBufferEnabled) "ON($adaptiveLowThresholdPct%/$adaptiveHighThresholdPct% -> $adaptiveLowLimit/$adaptiveMidLimit/$adaptiveHighLimit)" else "OFF"}, mode=$pieceSelection, seed=$seedingBehavior"
            )
            emitMessage("Traditional engine settings saved")
        }
    }

    fun saveWatchdogSettings(
        enabled: Boolean,
        minSpeedKbps: Int,
        checkIntervalSec: Int,
        pauseDurationSec: Int,
        gracePeriodSec: Int
    ) {
        viewModelScope.launch(uiErrorHandler) {
            prefsRepo.saveWatchdogSettings(enabled, minSpeedKbps, checkIntervalSec, pauseDurationSec, gracePeriodSec)
            emitMessage("Watchdog saved: ${if (enabled) "<${minSpeedKbps} KB/s every ${checkIntervalSec}s" else "Disabled"}")
        }
    }

    fun refreshBlackBoxStats() {
        viewModelScope.launch(Dispatchers.IO + uiErrorHandler) {
            _blackBoxLogsBytes.value = BlackBoxLogger.getLogsFolderBytes(app)
        }
    }

    fun runDiagnosticsAnalysis() {
        if (_diagnosticsAnalyzing.value) return
        viewModelScope.launch(uiErrorHandler) {
            _diagnosticsAnalyzing.value = true
            try {
                val report = DiagnosticsAnalyzer.analyze(app, preferences.value)
                _diagnosticsReport.value = report
                _blackBoxLogsBytes.value = report.logsFolderBytes
            } catch (e: Exception) {
                BlackBoxLogger.logUiError("DiagnosticsAnalyzer", e)
                emitMessage("Diagnostics failed: ${e.message ?: "error"}")
            } finally {
                _diagnosticsAnalyzing.value = false
            }
        }
    }

    fun clearBlackBoxLogs() {
        viewModelScope.launch(Dispatchers.IO + uiErrorHandler) {
            BlackBoxLogger.clearAllLogs(app)
            _diagnosticsReport.value = null
            _blackBoxLogsBytes.value = 0L
            emitMessage("Cleared Black-Box log files")
        }
    }

    fun exportBlackBoxReport() {
        viewModelScope.launch(uiErrorHandler) {
            try {
                val report = _diagnosticsReport.value ?: DiagnosticsAnalyzer.analyze(app, preferences.value).also {
                    _diagnosticsReport.value = it
                    _blackBoxLogsBytes.value = it.logsFolderBytes
                }
                val summaryFile = BlackBoxLogger.writeSummaryFile(app, report.summaryText)
                val shareIntent = BlackBoxLogger.exportDiagnosticReportIntent(app, summaryFile)
                if (shareIntent != null) {
                    app.startActivity(Intent.createChooser(shareIntent, "Export Diagnostic Report").apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                } else {
                    emitMessage("No log files available to export yet")
                }
            } catch (e: Exception) {
                BlackBoxLogger.logUiError("ExportReport", e)
                emitMessage("Export failed: ${e.message ?: "error"}")
            }
        }
    }

    fun emitMessage(msg: String) {
        viewModelScope.launch(uiErrorHandler) { _snackbar.emit(msg) }
    }

    companion object {
        const val FILE_PAGE_SIZE = 60
    }
}
