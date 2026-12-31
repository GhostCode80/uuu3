package com.example.workers

import android.content.Context
import androidx.room.withTransaction
import com.example.AirMountApp
import com.example.data.FileLifecycleStage
import com.example.data.LedgerFileStatus
import com.example.data.TorrentEntity
import com.example.data.TorrentFileEntity
import com.example.data.TorrentFilePriority
import com.example.data.TorrentState
import com.example.data.TransferStatus
import com.example.diagnostics.AppEventLogger
import com.example.diagnostics.BlackBoxLogger
import com.example.diagnostics.EventCategory
import com.example.data.RemoteFile
import com.example.protocol.DriveClientFactory
import com.example.protocol.PathUtils
import com.example.protocol.TeraBoxCloudProvider
import com.example.torrent.CompletionClaimResult
import com.example.torrent.StorageCapacityMonitor
import com.example.torrent.TorrentCloudService
import com.example.torrent.TorrentCompletionGuard
import com.example.torrent.UploadCompletionDeduplicator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File

data class AutoSyncState(
    val isRunning: Boolean = false,
    val lastSyncedAtMs: Long = 0L,
    val lastSummary: String = "Ready",
    val intervalSeconds: Int = 60,
    val backoffUntilMs: Long = 0L,
    val consecutiveFailures: Int = 0
)

data class AutoSyncResult(
    val ran: Boolean,
    val skippedReason: String = "",
    val enqueuedUploads: Int = 0,
    val verifiedRemote: Int = 0,
    val cleanedLocal: Int = 0,
    val restoredPartial: Int = 0,
    val refreshedFolders: Int = 0,
    val remoteErrors: Int = 0
) {
    fun toSummary(): String {
        if (!ran) return skippedReason.ifBlank { "Sync skipped" }
        val parts = mutableListOf<String>()
        if (enqueuedUploads > 0) parts += "queued $enqueuedUploads"
        if (verifiedRemote > 0) parts += "verified $verifiedRemote"
        if (cleanedLocal > 0) parts += "cleaned $cleanedLocal"
        if (restoredPartial > 0) parts += "resumed $restoredPartial partial"
        if (remoteErrors > 0) parts += "$remoteErrors cloud error${if (remoteErrors == 1) "" else "s"}"
        return if (parts.isEmpty()) "Everything in sync" else parts.joinToString(" • ").replaceFirstChar { it.uppercase() }
    }
}

/**
 * Automated Download-to-Cloud Sync Engine for Water Drive Live.
 *
 * Runs every configured interval (default 60s) when active torrents, pending sandbox files,
 * or queued cloud uploads exist. Guarded by [syncMutex] so periodic ticks and manual
 * [syncNow] calls never overlap or race.
 */
object AutoSyncCoordinator {
    const val DEFAULT_INTERVAL_SECONDS = 60
    const val MIN_BACKOFF_MS = 15_000L
    const val MAX_BACKOFF_MS = 10 * 60_000L
    const val CURRENT_LAUNCH_SANITIZATION_VERSION = 1

    private val syncMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var tickerJob: Job? = null
    private var appContextRef: Context? = null

    private val _state = MutableStateFlow(AutoSyncState())
    val state: StateFlow<AutoSyncState> = _state.asStateFlow()

    /** Computes capped exponential backoff for repeated remote listing failures or throttling. */
    fun computeBackoffMs(consecutiveFailures: Int): Long {
        if (consecutiveFailures <= 0) return 0L
        val shift = (consecutiveFailures - 1).coerceIn(0, 6)
        return (MIN_BACKOFF_MS * (1L shl shift)).coerceAtMost(MAX_BACKOFF_MS)
    }

    /** Formats a short human-readable status label for Downloads & Cloud headers. */
    fun formatIntervalBadge(intervalSeconds: Int): String = when {
        intervalSeconds <= 0 -> "Manual"
        intervalSeconds < 60 -> "Auto: ${intervalSeconds}s"
        else -> "Auto: ${intervalSeconds / 60}m"
    }

    fun start(context: Context) {
        appContextRef = context.applicationContext
        if (tickerJob?.isActive == true) return
        tickerJob = scope.launch {
            val app = (appContextRef as? AirMountApp) ?: return@launch
            while (isActive) {
                val intervalSec = runCatching {
                    app.preferencesRepository.preferences.first().autoSyncIntervalSeconds
                }.getOrDefault(DEFAULT_INTERVAL_SECONDS)
                _state.value = _state.value.copy(intervalSeconds = intervalSec)

                if (intervalSec <= 0) {
                    delay(15_000L)
                    continue
                }
                delay(intervalSec * 1000L)
                if (!isActive) break
                val hasWork = hasPendingSyncWork(app)
                if (hasWork) {
                    runSyncInternal(app, forceRemoteRefresh = false, trigger = "AUTO_TICK")
                }
            }
        }
    }

    fun stop() {
        tickerJob?.cancel()
        tickerJob = null
    }

    fun updateIntervalSeconds(seconds: Int) {
        val allowed = if (seconds in setOf(0, 30, 60, 300)) seconds else DEFAULT_INTERVAL_SECONDS
        _state.value = _state.value.copy(intervalSeconds = allowed)
    }

    /** Non-blocking hook called when a torrent or file completes to expedite cloud handoff. */
    fun triggerSoon(context: Context) {
        val app = context.applicationContext as? AirMountApp ?: return
        appContextRef = app
        scope.launch {
            delay(2_000L)
            runSyncInternal(app, forceRemoteRefresh = false, trigger = "COMPLETION_EVENT")
        }
    }

    /** Manual or immediate sync entrypoint. Skips cleanly if another sync holds [syncMutex]. */
    suspend fun syncNow(context: Context, forceRemoteRefresh: Boolean = true): AutoSyncResult {
        val app = context.applicationContext as? AirMountApp
            ?: return AutoSyncResult(ran = false, skippedReason = "App context unavailable")
        appContextRef = app
        return runSyncInternal(app, forceRemoteRefresh = forceRemoteRefresh, trigger = "MANUAL")
    }

    /**
     * Testable concurrency helper verifying that overlapping calls never execute simultaneously.
     */
    internal suspend fun <T> runExclusive(block: suspend () -> T): T? {
        if (!syncMutex.tryLock()) return null
        return try {
            block()
        } finally {
            syncMutex.unlock()
        }
    }

    /**
     * One-time launch sanitization after update:
     * - Deduplicates pre-existing duplicate queued/failed upload rows using [UploadTaskKey].
     * - Clears stale false `errno -9` conflict flags so uploads can auto-create folders and proceed.
     */
    suspend fun runLaunchSanitizationIfNeeded(context: Context): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val app = context.applicationContext as? AirMountApp ?: return@withContext 0 to 0
        val prefs = runCatching { app.preferencesRepository.preferences.first() }.getOrNull()
            ?: return@withContext 0 to 0
        if (prefs.launchSanitizationDoneVersion >= CURRENT_LAUNCH_SANITIZATION_VERSION) {
            return@withContext 0 to 0
        }
        val db = app.database
        var removedDupes = 0
        var clearedConflicts = 0
        runCatching {
            val allTransfers = db.transferDao().getAllSync()
            val duplicates = UploadTaskKey.selectDuplicateRowsToRemove(allTransfers)
            for (dup in duplicates) {
                db.transferDao().delete(dup)
                removedDupes++
            }
            val remaining = allTransfers - duplicates.toSet()
            val falseMinus9FileIds = mutableSetOf<String>()
            val falseMinus9TargetPaths = mutableSetOf<String>()
            for (tx in remaining) {
                if (UploadTaskKey.isFalseErrnoMinus9Conflict(tx)) {
                    falseMinus9FileIds.add(tx.id.removePrefix("tx_").removePrefix("up_"))
                    if (tx.targetPath.isNotBlank()) {
                        falseMinus9TargetPaths.add(tx.targetPath)
                    }
                    if (tx.statusEnum == TransferStatus.FAILED) {
                        db.transferDao().upsert(
                            tx.copy(
                                status = TransferStatus.QUEUED.name,
                                errorMessage = "",
                                updatedAtMs = System.currentTimeMillis()
                            )
                        )
                        clearedConflicts++
                    }
                }
            }
            // Clear false errno -9 conflict flags on torrent_files rows matching affected transfers
            if (falseMinus9FileIds.isNotEmpty() || falseMinus9TargetPaths.isNotEmpty()) {
                val torrents = db.torrentDao().getAllSync()
                for (t in torrents) {
                    val files = db.torrentFileDao().getForTorrentSync(t.id)
                    for (f in files) {
                        val matchesId = f.id in falseMinus9FileIds
                        val matchesPath = f.remotePath.isNotBlank() && f.remotePath in falseMinus9TargetPaths
                        if (f.remoteConflict && (matchesId || matchesPath)) {
                            db.torrentFileDao().resetQuarantine(f.id)
                            clearedConflicts++
                        }
                    }
                }
            }
            app.preferencesRepository.setLaunchSanitizationDoneVersion(CURRENT_LAUNCH_SANITIZATION_VERSION)
            if (removedDupes > 0 || clearedConflicts > 0) {
                AppEventLogger.info(
                    EventCategory.UPLOAD_SCHEDULER,
                    "[LAUNCH_SANITIZE] removedDupes=$removedDupes clearedErrnoMinus9=$clearedConflicts"
                )
            }
        }
        removedDupes to clearedConflicts
    }

    /**
     * Evaluates whether a verified `LOCAL_DELETE_PENDING` sandbox file can be safely deleted now.
     * Strictly protects Local Vault files (`downloadToCloud == false`).
     */
    internal fun shouldSweepVerifiedLocalFile(
        downloadToCloud: Boolean,
        isVerifiedUploaded: Boolean,
        torrentState: TorrentState,
        adjacentUnfinishedCount: Int,
        handleAllowsDelete: Boolean
    ): Boolean {
        if (!downloadToCloud || !isVerifiedUploaded) return false
        if (torrentState == TorrentState.COMPLETED || torrentState == TorrentState.PAUSED) return true
        if (adjacentUnfinishedCount == 0) return true
        return handleAllowsDelete
    }

    private suspend fun hasPendingSyncWork(app: AirMountApp): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val db = app.database
            val torrents = db.torrentDao().getAllSync()
            val hasActiveTorrent = torrents.any { t ->
                t.stateEnum in setOf(
                    TorrentState.QUEUED,
                    TorrentState.METADATA,
                    TorrentState.DOWNLOADING,
                    TorrentState.PAUSED_CAP,
                    TorrentState.UPLOADING
                )
            }
            if (hasActiveTorrent) return@withContext true
            val transfers = db.transferDao().getAllSync()
            transfers.any { it.statusEnum in setOf(TransferStatus.QUEUED, TransferStatus.RUNNING) }
        }.getOrDefault(false)
    }

    private suspend fun runSyncInternal(
        app: AirMountApp,
        forceRemoteRefresh: Boolean,
        trigger: String
    ): AutoSyncResult = withContext(Dispatchers.IO) {
        if (!syncMutex.tryLock()) {
            return@withContext AutoSyncResult(ran = false, skippedReason = "Sync already running")
        }
        val startedMs = System.currentTimeMillis()
        _state.value = _state.value.copy(isRunning = true)

        var enqueuedUploads = 0
        var verifiedRemote = 0
        var cleanedLocal = 0
        var restoredPartial = 0
        var refreshedFolders = 0
        var remoteErrors = 0

        try {
            val db = app.database
            val prefs = app.preferencesRepository.preferences.first()
            _state.value = _state.value.copy(intervalSeconds = prefs.autoSyncIntervalSeconds)

            // Enforce real physical device storage (StatFs) with configurable OS safety reserve + 512 MB hysteresis
            val sandboxDir = File(app.filesDir, "torrents")
            val sandboxCapBytes = prefs.torrentSandboxCapMb.toLong().coerceAtLeast(1024L) * 1024L * 1024L
            val wasLowStoragePaused = StorageCapacityMonitor.isLowRealStoragePaused()
            val storageSnap = StorageCapacityMonitor.refresh(
                sandboxDir = sandboxDir,
                sandboxCapBytes = sandboxCapBytes,
                osSafetyReserveMb = prefs.osSafetyReserveMb
            )
            if (storageSnap.isLowRealStoragePaused && !wasLowStoragePaused) {
                TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_PAUSE_LOW_REAL_STORAGE)
                AppEventLogger.warn(
                    EventCategory.STORAGE,
                    "[PAUSE_LOW_REAL_STORAGE] free=${StorageCapacityMonitor.formatGb(storageSnap.realDeviceFreeBytes)} <= reserve=${StorageCapacityMonitor.formatGb(storageSnap.osSafetyReserveBytes)}"
                )
            } else if (!storageSnap.isLowRealStoragePaused && wasLowStoragePaused) {
                TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_RESUME_LOW_REAL_STORAGE)
                AppEventLogger.info(
                    EventCategory.STORAGE,
                    "[RESUME_LOW_REAL_STORAGE] free=${StorageCapacityMonitor.formatGb(storageSnap.realDeviceFreeBytes)} >= resumeThreshold=${StorageCapacityMonitor.formatGb(storageSnap.resumeThresholdBytes)}"
                )
            }

            val skipRemoteForBackoff = !forceRemoteRefresh && startedMs < _state.value.backoffUntilMs
            val torrents = db.torrentDao().getAllSync()

            // Batch remote /api/list results per (driveId, parentFolder) for this sync cycle
            val dirCache = HashMap<String, Map<String, RemoteFile>?>()
            val refreshedDriveDirs = HashSet<String>()

            for (torrent in torrents) {
                val files = db.torrentFileDao().getForTorrentSync(torrent.id)
                if (files.isEmpty()) continue

                val hash = torrent.infoHash.lowercase()
                val torrentRootRemote = buildTorrentRootRemotePath(torrent)
                val drive = if (torrent.downloadToCloud && torrent.targetDriveId.isNotBlank()) {
                    db.driveDao().getById(torrent.targetDriveId)
                } else null
                val teraBox = if (drive != null && drive.isMounted && !skipRemoteForBackoff) {
                    runCatching { DriveClientFactory.create(app, drive) as? TeraBoxCloudProvider }.getOrNull()
                } else null

                val unfinishedIndices = files
                    .filter { f ->
                        if (f.cloudUploaded || f.isUploadVerifiedOrLater || f.quarantined ||
                            f.isEffectivePadding || f.priorityEnum == TorrentFilePriority.SKIP
                        ) {
                            false
                        } else {
                            val localFile = resolveLocalFile(torrent, f)
                            val exists = localFile != null && localFile.exists() && localFile.isFile
                            val len = if (exists) localFile!!.length() else -1L
                            !TorrentCompletionGuard.isFilePhysicallyComplete(len, f.sizeBytes, exists) ||
                                !f.stageEnum.isDownloadDoneOrLater
                        }
                    }
                    .map { it.fileIndex }
                    .toSet()

                for (f in files) {
                    if (f.isEffectivePadding || f.priorityEnum == TorrentFilePriority.SKIP) continue
                    val localFile = resolveLocalFile(torrent, f)
                    val localExists = localFile != null && localFile.exists() && localFile.isFile
                    val actualLocalBytes = if (localExists && localFile != null) localFile.length() else -1L
                    val localComplete = localFile != null && localExists &&
                        TorrentCompletionGuard.isFilePhysicallyComplete(actualLocalBytes, f.sizeBytes, localExists)

                    // Deferred Cleanup Sweeper: reclaim stuck LOCAL_DELETE_PENDING verified sandbox files (never Local Vault!)
                    if (torrent.downloadToCloud && f.isUploadVerifiedOrLater && !f.localDeleted &&
                        f.stageEnum in setOf(FileLifecycleStage.LOCAL_DELETE_PENDING, FileLifecycleStage.REMOTE_VERIFIED)
                    ) {
                        val otherUnfinished = unfinishedIndices - f.fileIndex
                        val canDeleteNow = !localExists || shouldSweepVerifiedLocalFile(
                            downloadToCloud = torrent.downloadToCloud,
                            isVerifiedUploaded = f.isUploadVerifiedOrLater,
                            torrentState = torrent.stateEnum,
                            adjacentUnfinishedCount = otherUnfinished.size,
                            handleAllowsDelete = TorrentCloudService.canSafelyDeleteLocalFile(hash, f.fileIndex, otherUnfinished)
                        )
                        if (canDeleteNow && (prefs.autoUploadDeleteAfter || storageSnap.isLowRealStoragePaused)) {
                            var localGone = !localExists
                            if (!localGone && localFile != null) {
                                TorrentCloudService.prepareHandleForLocalDelete(hash, f.fileIndex)
                                val deleted = runCatching { localFile.delete() }.getOrDefault(false)
                                localGone = deleted || !localFile.exists()
                                if (localGone) {
                                    cleanedLocal++
                                    if (torrent.saveDir.isNotBlank()) {
                                        TorrentCloudService.pruneEmptySubfoldersStatic(localFile, File(torrent.saveDir))
                                    }
                                }
                            }
                            if (localGone) {
                                db.torrentFileDao().markUploadedAndDeleted(
                                    id = f.id,
                                    deleted = true,
                                    stage = FileLifecycleStage.COMPLETED.name,
                                    remotePath = f.remotePath
                                )
                                BlackBoxLogger.logFileOp(
                                    "DEFERRED_CLEANUP_SWEPT",
                                    f.relativePath,
                                    "reclaimed=${f.sizeBytes}B torrentState=${torrent.stateEnum.name}"
                                )
                                continue
                            }
                        }
                    }

                    // Step 2: Batched parent-folder remote /api/list verification + SAFE_DELETE (never Local Vault!)
                    if (torrent.downloadToCloud && teraBox != null && drive != null &&
                        !f.isUploadVerifiedOrLater && !f.quarantined
                    ) {
                        val relPath = normalizeRelativeForTorrent(torrent, f)
                        val remotePathFull = PathUtils.join(torrentRootRemote, relPath)
                        val parentDir = PathUtils.parentOf(remotePathFull)
                        val cacheKey = "${drive.id}|${parentDir.lowercase()}"

                        val listingMap: Map<String, RemoteFile>? = if (dirCache.containsKey(cacheKey)) {
                            dirCache[cacheKey]
                        } else {
                            if (forceRemoteRefresh && refreshedDriveDirs.add(cacheKey)) {
                                teraBox.invalidateFolderCache(parentDir)
                                refreshedFolders++
                            }
                            val (errno, entries) = runCatching { teraBox.listDirectoryForSync(parentDir) }
                                .getOrElse { -1 to emptyList() }
                            val mapped = when (errno) {
                                0 -> entries.associateBy { it.name.lowercase() }
                                -9 -> emptyMap() // Folder does not exist yet — normal, not an error
                                else -> {
                                    remoteErrors++
                                    AppEventLogger.warn(
                                        EventCategory.NETWORK,
                                        "[AUTO_SYNC] /api/list failed dir=$parentDir errno=$errno trigger=$trigger"
                                    )
                                    null
                                }
                            }
                            dirCache[cacheKey] = mapped
                            mapped
                        }

                        val remoteMatch = listingMap?.get(f.fileName.lowercase())
                        if (remoteMatch != null && !remoteMatch.isDirectory && remoteMatch.sizeBytes == f.sizeBytes) {
                            val verifiedRemotePath = remoteMatch.path.ifBlank { remotePathFull }
                            var localGone = !localExists
                            if (!localGone && prefs.autoUploadDeleteAfter && localFile != null &&
                                TorrentCloudService.canSafelyDeleteLocalFile(hash, f.fileIndex, unfinishedIndices - f.fileIndex)
                            ) {
                                TorrentCloudService.prepareHandleForLocalDelete(hash, f.fileIndex)
                                val deleted = runCatching { localFile.delete() }.getOrDefault(false)
                                localGone = deleted || !localFile.exists()
                                if (localGone) {
                                    cleanedLocal++
                                    if (torrent.saveDir.isNotBlank()) {
                                        TorrentCloudService.pruneEmptySubfoldersStatic(localFile, File(torrent.saveDir))
                                    }
                                }
                            }
                            val targetStage = if (localGone) FileLifecycleStage.COMPLETED.name else FileLifecycleStage.REMOTE_VERIFIED.name
                            db.withTransaction {
                                db.torrentFileDao().markUploadedAndDeleted(
                                    id = f.id,
                                    deleted = localGone,
                                    stage = targetStage,
                                    remotePath = verifiedRemotePath
                                )
                                if (hash.length == 40) {
                                    db.torrentTaskLedgerDao().updateStatus(
                                        id = "${hash}::${f.fileIndex}",
                                        status = LedgerFileStatus.UPLOADED.name,
                                        remotePath = verifiedRemotePath
                                    )
                                }
                            }
                            if (hash.length == 40) {
                                TorrentCloudService.setFilePriorityIgnore(hash, f.fileIndex)
                            }
                            verifiedRemote++
                            BlackBoxLogger.logFileOp("AUTO_SYNC_REMOTE_VERIFIED", verifiedRemotePath, "size=${f.sizeBytes}B localGone=$localGone")
                            continue
                        }
                    }

                    // Step 1: Sandbox -> Upload Queue Catch-Up (atomic dedup)
                    if (localComplete && localFile != null && !f.isUploadVerifiedOrLater && !f.quarantined && !f.remoteConflict) {
                        if (torrent.downloadToCloud && drive != null && drive.isMounted && !drive.readOnly && hash.length == 40) {
                            val remotePath = PathUtils.join(torrentRootRemote, normalizeRelativeForTorrent(torrent, f))
                            val claim = UploadCompletionDeduplicator.claimCompletionAndQueueAtomically(
                                db = db,
                                torrent = torrent,
                                fileRowId = f.id,
                                localFilePath = localFile.absolutePath,
                                actualDiskBytes = actualLocalBytes,
                                targetDriveId = drive.id,
                                targetDriveLabel = "${drive.normalizedLetter} ${drive.name}",
                                remotePath = remotePath,
                                shouldQueueUpload = true
                            )
                            if (claim is CompletionClaimResult.ClaimedForUpload) {
                                TorrentCloudService.setFilePriorityIgnore(hash, f.fileIndex)
                                UploadScheduler.onFileReadyForUpload(
                                    context = app,
                                    infoHash = hash,
                                    fileIndex = f.fileIndex,
                                    torrentId = torrent.id,
                                    transferId = claim.transferId,
                                    driveId = drive.id,
                                    remotePath = remotePath,
                                    localPath = localFile.absolutePath,
                                    requiresWifi = prefs.wifiOnlyRemote
                                )
                                enqueuedUploads++
                            }
                        } else if (!torrent.downloadToCloud && f.stageEnum != FileLifecycleStage.COMPLETED) {
                            db.torrentFileDao().updateProgress(f.id, f.sizeBytes)
                            db.torrentFileDao().updateStage(f.id, FileLifecycleStage.COMPLETED.name)
                            if (hash.length == 40) TorrentCloudService.setFilePriorityIgnore(hash, f.fileIndex)
                        }
                        continue
                    }

                    // Step 3: Stranded partial download recovery
                    if (TorrentCompletionGuard.isStrandedPartial(f, localExists, actualLocalBytes, torrent.downloadToCloud) &&
                        (torrent.stateEnum in setOf(TorrentState.COMPLETED, TorrentState.UPLOADING, TorrentState.PAUSED) ||
                            f.stageEnum in setOf(FileLifecycleStage.DOWNLOAD_COMPLETE, FileLifecycleStage.UPLOAD_QUEUED))
                    ) {
                        if (f.stageEnum in setOf(FileLifecycleStage.DOWNLOAD_COMPLETE, FileLifecycleStage.UPLOAD_QUEUED)) {
                            db.torrentFileDao().updateStage(f.id, FileLifecycleStage.DOWNLOADING.name)
                        }
                        if (localExists && actualLocalBytes in 0L until f.sizeBytes) {
                            db.torrentFileDao().updateProgress(f.id, actualLocalBytes)
                        }
                        if (hash.length == 40) {
                            TorrentCloudService.restoreFilePriorityAndResume(hash, f.fileIndex)
                        }
                        restoredPartial++
                    }
                }

                // Step 4: Ensure active torrent folder caches are refreshed when forcing sync
                if (forceRemoteRefresh && teraBox != null && drive != null) {
                    val rootKey = "${drive.id}|${torrentRootRemote.lowercase()}"
                    if (refreshedDriveDirs.add(rootKey)) {
                        teraBox.invalidateFolderCache(torrentRootRemote)
                        refreshedFolders++
                    }
                }
            }

            val failures = if (remoteErrors > 0) _state.value.consecutiveFailures + 1 else 0
            val backoffUntil = if (failures > 0) System.currentTimeMillis() + computeBackoffMs(failures) else 0L
            val result = AutoSyncResult(
                ran = true,
                enqueuedUploads = enqueuedUploads,
                verifiedRemote = verifiedRemote,
                cleanedLocal = cleanedLocal,
                restoredPartial = restoredPartial,
                refreshedFolders = refreshedFolders,
                remoteErrors = remoteErrors
            )
            _state.value = _state.value.copy(
                isRunning = false,
                lastSyncedAtMs = System.currentTimeMillis(),
                lastSummary = result.toSummary(),
                consecutiveFailures = failures,
                backoffUntilMs = backoffUntil
            )
            if (enqueuedUploads > 0 || verifiedRemote > 0 || cleanedLocal > 0 || restoredPartial > 0 || trigger == "MANUAL") {
                AppEventLogger.info(
                    EventCategory.UPLOAD_SCHEDULER,
                    "[AUTO_SYNC] trigger=$trigger ${result.toSummary()} refreshedDirs=$refreshedFolders backoffMs=${(backoffUntil - System.currentTimeMillis()).coerceAtLeast(0L)}"
                )
            }
            result
        } catch (e: kotlinx.coroutines.CancellationException) {
            _state.value = _state.value.copy(isRunning = false)
            throw e
        } catch (e: Exception) {
            val failures = _state.value.consecutiveFailures + 1
            val backoffUntil = System.currentTimeMillis() + computeBackoffMs(failures)
            AppEventLogger.warn(EventCategory.UPLOAD_SCHEDULER, "[AUTO_SYNC] Failed trigger=$trigger: ${e.message}")
            _state.value = _state.value.copy(
                isRunning = false,
                lastSummary = "Sync error: ${e.message ?: e::class.java.simpleName}",
                consecutiveFailures = failures,
                backoffUntilMs = backoffUntil
            )
            AutoSyncResult(ran = false, skippedReason = e.message ?: "Sync failed", remoteErrors = 1)
        } finally {
            syncMutex.unlock()
        }
    }

    private fun resolveLocalFile(torrent: TorrentEntity, f: TorrentFileEntity): File? {
        if (torrent.saveDir.isBlank()) return null
        val rel = PathUtils.sanitizeRelativePath(f.relativePath.ifBlank { f.fileName })
        return File(torrent.saveDir, rel)
    }

    private fun buildTorrentRootRemotePath(torrent: TorrentEntity): String =
        ReconcileWorker.buildTorrentRootRemotePath(torrent)

    private fun normalizeRelativeForTorrent(torrent: TorrentEntity, f: TorrentFileEntity): String =
        ReconcileWorker.normalizeRelativeForTorrent(torrent, f)
}
