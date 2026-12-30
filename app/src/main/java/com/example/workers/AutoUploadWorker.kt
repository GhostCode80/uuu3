package com.example.workers

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.AirMountApp
import com.example.R
import com.example.data.TransferEntity
import com.example.data.TransferStatus
import com.example.data.TransferType
import com.example.diagnostics.AppEventLogger
import com.example.diagnostics.EventCategory
import com.example.protocol.DriveClientFactory
import com.example.protocol.NonSeekableSafStager
import com.example.protocol.NonSeekableStagingResult
import com.example.protocol.PathUtils
import com.example.protocol.RemotePathConflictException
import com.example.protocol.SafChunkedUploadSource
import com.example.protocol.SafSourceIdentity
import com.example.protocol.SidecarCapacityExceededException
import com.example.protocol.SkipProgressGuard
import com.example.protocol.SourceDocumentModifiedException
import com.example.protocol.SourceSkipAbortedException
import com.example.protocol.StagingPreflightResult
import com.example.protocol.TeraBoxCloudProvider
import com.example.protocol.UploadCheckpointSidecarStore
import com.example.protocol.guessMimeType
import com.example.torrent.CompletionNotifier
import com.example.torrent.DataSyncComponent
import com.example.torrent.DataSyncQuotaTracker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Background Auto-Upload Folder Watcher (WorkManager).
 *
 * Hardened to match `TorrentFileUploadWorker`'s bounded, resumable execution model:
 * - Processes large SAF documents in 4 MB chunks (`TeraBoxCloudProvider.CHUNK_SIZE_BYTES`)
 *   using 64 KB streaming buffers via [SafChunkedUploadSource] (no full-file temp copy or RAM load).
 * - Supports both seekable local SAF providers and non-seekable remote/pipe SAF providers.
 * - Persists server-acknowledged chunk indices, byte offsets, chunk MD5s, session timestamps,
 *   and SAF source identity fingerprints in the existing Room `upload_checkpoints` table.
 * - Enforces single-owner execution via both [UploadScheduler] slots and Room atomic lease locks.
 * - Cooperatively yields after [ChunkYieldBudget.DEFAULT_MAX_WORKER_RUN_MS] (~8 minutes) or when
 *   WorkManager sets `isStopped`, releasing scheduler slots and locks without incrementing failure
 *   counters or consuming Android 15+ `dataSync` foreground-service quota.
 */
class AutoUploadWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo =
        createForegroundInfo("Checking cloud upload queue…")

    private fun createForegroundInfo(text: String): ForegroundInfo {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = applicationContext.getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Cloud Auto-Upload",
                NotificationManager.IMPORTANCE_LOW
            )
            nm?.createNotificationChannel(channel)
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_torrent)
            .setContentTitle("Cloud Upload & Cleanup")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIF_ID, notification)
        }
    }

    override suspend fun doWork(): Result {
        val app = applicationContext as AirMountApp
        val prefs = app.preferencesRepository.preferences.first()
        if (!prefs.autoUploadEnabled || prefs.autoUploadSourceUri.isBlank() || prefs.autoUploadTargetDriveId.isBlank()) {
            return Result.success()
        }
        // Keep AutoUploadWorker out of TorrentCloudService's Android 15+ shared dataSync FGS quota.
        val useForegroundDataSync = DataSyncQuotaTracker.shouldPromoteWorkerToDataSyncFgs(
            component = DataSyncComponent.AUTO_UPLOAD_WORKER
        )
        var promotedToDataSyncFgs = false
        if (useForegroundDataSync) {
            try {
                setForeground(createForegroundInfo("Uploading files to cloud…"))
                DataSyncQuotaTracker.onSessionStarted(DataSyncComponent.AUTO_UPLOAD_WORKER)
                promotedToDataSyncFgs = true
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Exception) {
                val reason = "${err::class.java.simpleName}: ${err.message.orEmpty()}"
                DataSyncQuotaTracker.onForegroundStartRejected(DataSyncComponent.AUTO_UPLOAD_WORKER, reason)
                AppEventLogger.info(
                    EventCategory.CLOUD,
                    "AutoUploadWorker continuing in standard WorkManager window ($reason)"
                )
            }
        }
        try {
            return executeUploadScan(app, prefs)
        } catch (ce: CancellationException) {
            val stopLabel = TorrentFileUploadWorker.describeStopReason(this)
            AppEventLogger.warn(EventCategory.CLOUD, "AutoUploadWorker stopped ($stopLabel) — checkpoints retained")
            throw ce
        } finally {
            if (promotedToDataSyncFgs) {
                DataSyncQuotaTracker.onSessionStopped(DataSyncComponent.AUTO_UPLOAD_WORKER)
            }
        }
    }

    private suspend fun executeUploadScan(
        app: AirMountApp,
        prefs: com.example.data.AppPreferences
    ): Result {
        val runStartMs = System.currentTimeMillis()
        val chunkBudget = ChunkYieldBudget(startedAtMs = runStartMs)
        var chunksCompletedThisRun = 0

        val db = app.database
        val targetDrive = db.driveDao().getById(prefs.autoUploadTargetDriveId)
            ?: return Result.failure()
        if (!targetDrive.isMounted || targetDrive.readOnly) return Result.retry()

        val treeUri = runCatching { Uri.parse(prefs.autoUploadSourceUri) }.getOrNull() ?: return Result.failure()
        val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return Result.failure()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, rootDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )

        val provider = DriveClientFactory.create(app, targetDrive)
        val remoteExistingSizes: Map<String, Long> = try {
            provider.list("/AutoCloud")
                .filter { !it.isDirectory }
                .associate { it.name.lowercase() to it.sizeBytes }
        } catch (e: IllegalStateException) {
            if (e.message?.contains("Not found", ignoreCase = true) == true || e.message?.contains("-9") == true) {
                runCatching { provider.createFolder("/", "AutoCloud") }
                emptyMap()
            } else {
                return Result.retry()
            }
        } catch (_: Exception) {
            return Result.retry()
        }

        val transferDao = db.transferDao()
        val checkpointDao = db.uploadCheckpointDao()
        val sidecarStore = UploadCheckpointSidecarStore.defaultStore(app)
        SkipProgressGuard.attachPersistenceDir(app.filesDir)
        val safStager = NonSeekableSafStager.sharedFor(
            context = app,
            configuredBudgetBytes = prefs.safStagingBudgetMb.toLong() * 1024L * 1024L
        )
        // Restart hygiene: sweep orphaned sidecars and interrupted/abandoned stage artifacts
        val activeCheckpointIds = runCatching { checkpointDao.getAllSync().map { it.fileRowId }.toSet() }
            .getOrDefault(emptySet())
        val sweptSidecars = runCatching { sidecarStore.cleanupOrphanedSidecars(activeCheckpointIds) }.getOrDefault(0)
        val sweptStages = runCatching { safStager.cleanupAbandonedStages(activeCheckpointIds) }.getOrDefault(0)
        if (sweptSidecars > 0 || sweptStages > 0) {
            AppEventLogger.info(
                EventCategory.CLOUD,
                "AutoUpload restart cleanup removed $sweptSidecars orphan sidecar(s) and $sweptStages abandoned stage file(s)"
            )
        }
        val lockOwner = "auto_wm_${id}"
        var needsRetry = false

        try {
            app.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    currentCoroutineContext().ensureActive()
                    if (isStopped) {
                        val stopLabel = TorrentFileUploadWorker.describeStopReason(this)
                        AppEventLogger.info(EventCategory.CLOUD, "AutoUploadWorker yielding between files ($stopLabel)")
                        return Result.retry()
                    }
                    if (chunkBudget.shouldYieldBeforeNextChunk(chunksCompletedThisRun)) {
                        AppEventLogger.info(
                            EventCategory.CLOUD,
                            "AutoUploadWorker yielded after $chunksCompletedThisRun chunk(s) (8-min cooperative budget)"
                        )
                        return Result.retry()
                    }

                    val docId = cursor.getString(0) ?: continue
                    val name = cursor.getString(1) ?: continue
                    val mime = cursor.getString(2) ?: guessMimeType(name)
                    val size = if (cursor.isNull(3)) -1L else cursor.getLong(3)
                    val lastModified = if (cursor.isNull(4)) -1L else cursor.getLong(4)
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue

                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    val docUriStr = docUri.toString()
                    val targetPath = PathUtils.join("/AutoCloud", name)
                    // Deterministic transfer ID prevents duplicate transfer rows across retries/restarts
                    val transferId = deterministicTransferId(targetDrive.id, docUriStr, size)
                    val cpKey = checkpointKeyForTransfer(transferId)

                    val existingTx = transferDao.getById(transferId)
                    if (existingTx?.statusEnum == TransferStatus.COMPLETED) continue
                    // Do not silently hammer a transfer paused for revoked access or repeated
                    // no-progress retries on periodic scans; wait for user Retry (which resets
                    // status to QUEUED and clears SkipProgressGuard).
                    val isExplicitRetry = inputData.getString(KEY_FORCE_RETRY_TRANSFER_ID) == transferId
                    if (!isExplicitRetry && existingTx?.statusEnum == TransferStatus.WAITING_FOR_SOURCE_ACCESS) {
                        continue
                    }

                    // Never mark an existing unverified file completed on size equality alone when a
                    // resumable upload checkpoint is actively in progress; otherwise let TeraBox's
                    // strict pre-upload verification/conflict check handle identical remote files.
                    val existingCp = checkpointDao.getById(cpKey)
                    val existingRemoteSize = remoteExistingSizes[name.lowercase()]
                    if (existingCp == null &&
                        provider !is TeraBoxCloudProvider &&
                        existingRemoteSize != null && size > 0L && existingRemoteSize == size
                    ) {
                        continue
                    }

                    // Ensure TransferEntity exists WITHOUT overwriting an active lock or fencingToken
                    if (existingTx == null) {
                        transferDao.upsert(
                            TransferEntity(
                                id = transferId,
                                fileName = name,
                                type = TransferType.UPLOAD.name,
                                status = TransferStatus.QUEUED.name,
                                sourceDriveId = "auto_upload",
                                sourceDriveLabel = "AutoCloud Watcher",
                                sourcePath = docUriStr,
                                targetDriveId = targetDrive.id,
                                targetDriveLabel = "${targetDrive.normalizedLetter} ${targetDrive.name}",
                                targetPath = targetPath,
                                totalBytes = size
                            )
                        )
                    }

                    // Single-owner execution via UploadScheduler slot + Room atomic fenced lease
                    val nowMs = System.currentTimeMillis()
                    UploadScheduler.tickRecovery(nowMs)
                    val effectiveMax = UploadScheduler.getEffectiveMaxConcurrency(nowMs)
                    if (!UploadScheduler.tryAcquire(
                            fileRowId = cpKey,
                            fileName = name,
                            maxSlotsOverride = effectiveMax,
                            nowMs = nowMs,
                            ownerId = lockOwner
                        )
                    ) {
                        needsRetry = true
                        continue
                    }

                    val fencingToken = try {
                        transferDao.claimLockWithFence(
                            id = transferId,
                            owner = lockOwner,
                            nowMs = nowMs,
                            leaseDurationMs = LEASE_DURATION_MS
                        )
                    } catch (e: Throwable) {
                        UploadScheduler.release(cpKey, ownerId = lockOwner)
                        throw e
                    }
                    if (fencingToken == null) {
                        UploadScheduler.release(cpKey, ownerId = lockOwner)
                        // Another active worker owns this logical file/session
                        continue
                    }

                    var lastProgressWriteMs = 0L
                    var lastLockRenewMs = nowMs
                    var fileYielded = false
                    var fileNeedsCleanRestart = false

                    suspend fun renewLockOrThrow(tNow: Long = System.currentTimeMillis()) {
                        val renewed = transferDao.renewLockWithFence(
                            id = transferId,
                            owner = lockOwner,
                            fencingToken = fencingToken,
                            nowMs = tNow,
                            leaseExpiresAt = tNow + LEASE_DURATION_MS
                        )
                        if (renewed == 0) {
                            throw UploadLockLostException("Lost AutoUpload lease lock for $transferId")
                        }
                        lastLockRenewMs = tNow
                    }

                    val resumeBytes = existingCp?.uploadedBytes ?: 0L
                    val fileChunksBeforeRun = chunksCompletedThisRun
                    var fileSkipStartedMs = System.currentTimeMillis()
                    var activeSafSource: SafChunkedUploadSource? = null
                    try {
                        val startUpdated = transferDao.updateProgressWithFence(
                            id = transferId,
                            owner = lockOwner,
                            fencingToken = fencingToken,
                            status = TransferStatus.RUNNING.name,
                            transferred = resumeBytes,
                            total = size,
                            speed = 0L,
                            error = ""
                        )
                        if (startUpdated == 0) {
                            throw UploadLockLostException("Fence lost starting AutoUpload $transferId")
                        }

                        val safIdentity = SafSourceIdentity(
                            docUri = docUriStr,
                            sizeBytes = size,
                            lastModifiedMs = lastModified,
                            displayName = name
                        )

                        val copied: Long = if (provider is TeraBoxCloudProvider) {
                            val safSource = SafChunkedUploadSource(
                                contentResolver = app.contentResolver,
                                uri = docUri,
                                initialIdentity = safIdentity
                            )
                            activeSafSource = safSource
                            val abortIoCheck: () -> Boolean = {
                                isStopped || chunkBudget.shouldYieldBeforeNextChunk(chunksCompletedThisRun)
                            }
                            var precomputedBlockJson: String? = null
                            var precomputedSha256s: Map<Int, String> = emptyMap()
                            if (size > TeraBoxCloudProvider.MAX_SINGLE_FILE_BYTES) {
                                val sizeGb = "%.2f GiB".format(size.toDouble() / (1024.0 * 1024.0 * 1024.0))
                                recordFailure(transferId)
                                transferDao.updateProgressWithFence(
                                    id = transferId,
                                    owner = lockOwner,
                                    fencingToken = fencingToken,
                                    status = TransferStatus.FAILED.name,
                                    transferred = 0L,
                                    total = size,
                                    speed = 0L,
                                    error = "File exceeds TeraBox 3.95 GiB single-file limit ($sizeGb)"
                                )
                                AppEventLogger.warn(
                                    EventCategory.CLOUD,
                                    "AutoUpload skipped $name before staging: exceeds 3.95 GiB TeraBox limit ($sizeGb)"
                                )
                                continue
                            }
                            sidecarStore.reconcile(
                                fileRowId = cpKey,
                                roomUploadId = existingCp?.uploadId,
                                roomNextPartSeq = existingCp?.nextPartSeq ?: 0,
                                roomUploadedBytes = existingCp?.uploadedBytes ?: 0L
                            )
                            transferDao.updateProgressWithFence(
                                id = transferId,
                                owner = lockOwner,
                                fencingToken = fencingToken,
                                status = TransferStatus.RUNNING.name,
                                transferred = resumeBytes,
                                total = size,
                                speed = 0L,
                                error = SkipProgressGuard.STATUS_PREPARING_SOURCE
                            )
                            fileSkipStartedMs = System.currentTimeMillis()
                            when (val preflight = safStager.preflightCheck(cpKey, safSource, TeraBoxCloudProvider.CHUNK_SIZE_BYTES)) {
                                is StagingPreflightResult.ExistingStageReady -> {
                                    safStager.registerActiveStage(cpKey)
                                    safSource.attachStagedFile(preflight.stagedFile, bytesWrittenThisRun = 0L)
                                    AppEventLogger.info(
                                        EventCategory.CLOUD,
                                        "AutoUpload reusing durable stage for $name (0 reread bytes)"
                                    )
                                }
                                is StagingPreflightResult.SeekableNoStagingNeeded -> {
                                    // True random access (or single-chunk file) — zero temp copy needed
                                }
                                is StagingPreflightResult.StagingCanProceed -> {
                                    transferDao.updateProgressWithFence(
                                        id = transferId,
                                        owner = lockOwner,
                                        fencingToken = fencingToken,
                                        status = TransferStatus.RUNNING.name,
                                        transferred = resumeBytes,
                                        total = size,
                                        speed = 0L,
                                        error = SkipProgressGuard.STATUS_STAGING_SOURCE
                                    )
                                    when (val staged = safStager.stageIfCapacityAvailable(
                                        key = cpKey,
                                        source = safSource,
                                        chunkSize = TeraBoxCloudProvider.CHUNK_SIZE_BYTES,
                                        shouldAbort = abortIoCheck
                                    )) {
                                        is NonSeekableStagingResult.Staged -> {
                                            safSource.attachStagedFile(staged.stagedFile, staged.stagingBytesWritten)
                                            precomputedBlockJson = staged.blockListJson
                                            precomputedSha256s = staged.chunkSha256ByIndex
                                            AppEventLogger.info(
                                                EventCategory.CLOUD,
                                                "AutoUpload staged non-seekable $name in persistent storage (${staged.totalChunks} chunks, ${staged.stagingBytesWritten}B staged, SHA-256 indexed)"
                                            )
                                        }
                                        is NonSeekableStagingResult.Skipped -> {
                                            safSource.recordStagingFallback(staged.reason)
                                            transferDao.updateProgressWithFence(
                                                id = transferId,
                                                owner = lockOwner,
                                                fencingToken = fencingToken,
                                                status = TransferStatus.WAITING_FOR_STAGING_SPACE.name,
                                                transferred = resumeBytes,
                                                total = size,
                                                speed = 0L,
                                                error = "${SkipProgressGuard.STATUS_PAUSED_STAGING} (${staged.reason})"
                                            )
                                            AppEventLogger.warn(
                                                EventCategory.CLOUD,
                                                "AutoUpload paused $name before upload session: ${staged.reason}"
                                            )
                                            continue
                                        }
                                    }
                                }
                                is StagingPreflightResult.InsufficientStagingCapacity -> {
                                    val msg = SkipProgressGuard.formatInsufficientStagingMessage(preflight)
                                    transferDao.updateProgressWithFence(
                                        id = transferId,
                                        owner = lockOwner,
                                        fencingToken = fencingToken,
                                        status = TransferStatus.WAITING_FOR_STAGING_SPACE.name,
                                        transferred = resumeBytes,
                                        total = size,
                                        speed = 0L,
                                        error = msg
                                    )
                                    AppEventLogger.warn(
                                        EventCategory.CLOUD,
                                        "AutoUpload preflight blocked $name (no upload session created): ${preflight.reason}"
                                    )
                                    continue
                                }
                                is StagingPreflightResult.SourceAccessUnavailable -> {
                                    transferDao.updateProgressWithFence(
                                        id = transferId,
                                        owner = lockOwner,
                                        fencingToken = fencingToken,
                                        status = TransferStatus.WAITING_FOR_SOURCE_ACCESS.name,
                                        transferred = resumeBytes,
                                        total = size,
                                        speed = 0L,
                                        error = "${SkipProgressGuard.STATUS_WAITING_SOURCE_ACCESS}: ${preflight.reason}"
                                    )
                                    AppEventLogger.warn(
                                        EventCategory.CLOUD,
                                        "AutoUpload waiting for source access for $name: ${preflight.reason}"
                                    )
                                    continue
                                }
                            }
                            var lastSpeedBytes = resumeBytes
                            var lastSpeedSampleMs = System.currentTimeMillis()
                            provider.uploadFromSourceResumable(
                                path = targetPath,
                                source = safSource,
                                mimeType = mime,
                                fileRowId = cpKey,
                                checkpointDao = checkpointDao,
                                onResumed = { partSeq, totalChunks ->
                                    val stats = safSource.rereadStats()
                                    val rereadNote = if (stats.rereadBytesTotal > 0L) " reread=${stats.rereadBytesTotal}B" else ""
                                    val resumeMsg = if (partSeq > 0) {
                                        SkipProgressGuard.resumingChunkStatus(partSeq, totalChunks)
                                    } else {
                                        ""
                                    }
                                    if (resumeMsg.isNotBlank()) {
                                        kotlinx.coroutines.runBlocking {
                                            transferDao.updateProgressWithFence(
                                                id = transferId,
                                                owner = lockOwner,
                                                fencingToken = fencingToken,
                                                status = TransferStatus.RUNNING.name,
                                                transferred = resumeBytes,
                                                total = size,
                                                speed = 0L,
                                                error = resumeMsg
                                            )
                                        }
                                    }
                                    AppEventLogger.info(
                                        EventCategory.CLOUD,
                                        if (partSeq > 0) "$resumeMsg for $name$rereadNote"
                                        else "AutoUpload starting $name cleanly ($totalChunks chunk(s))$rereadNote"
                                    )
                                },
                                beforeChunk = {
                                    currentCoroutineContext().ensureActive()
                                    if (isStopped) {
                                        val stopLabel = TorrentFileUploadWorker.describeStopReason(this@AutoUploadWorker)
                                        throw WorkerWindowYieldException("WorkManager stopped worker ($stopLabel)")
                                    }
                                    if (chunkBudget.shouldYieldBeforeNextChunk(chunksCompletedThisRun)) {
                                        throw WorkerWindowYieldException(
                                            "Bounded 8-min execution window reached after $chunksCompletedThisRun chunk(s)"
                                        )
                                    }
                                    chunksCompletedThisRun++
                                    renewLockOrThrow()
                                },
                                autoReplaceIncomplete = prefs.autoReplaceIncompleteUploads,
                                autoVerifyIdentical = prefs.autoVerifyIdenticalRemoteFiles,
                                sidecarStore = sidecarStore,
                                precomputedBlockJson = precomputedBlockJson,
                                precomputedChunkSha256s = precomputedSha256s,
                                shouldAbortIo = abortIoCheck,
                                onProgress = { done, tot ->
                                    val tNow = System.currentTimeMillis()
                                    val dtMs = (tNow - lastSpeedSampleMs).coerceAtLeast(1L)
                                    val speedBps = if (dtMs >= 250L && done >= lastSpeedBytes) {
                                        val s = ((done - lastSpeedBytes) * 1000L) / dtMs
                                        lastSpeedBytes = done
                                        lastSpeedSampleMs = tNow
                                        s
                                    } else 0L
                                    UploadScheduler.updateSlotProgress(cpKey, name, done, tot, speedBps)
                                    if (tNow - lastProgressWriteMs >= 1_000L || (tot > 0L && done >= tot)) {
                                        lastProgressWriteMs = tNow
                                        val renewNow = (tNow - lastLockRenewMs >= LOCK_RENEW_INTERVAL_MS)
                                        kotlinx.coroutines.runBlocking {
                                            if (renewNow) renewLockOrThrow(tNow)
                                            transferDao.updateProgressWithFence(
                                                id = transferId,
                                                owner = lockOwner,
                                                fencingToken = fencingToken,
                                                status = TransferStatus.RUNNING.name,
                                                transferred = done,
                                                total = tot,
                                                speed = speedBps
                                            )
                                        }
                                    }
                                }
                            )
                        } else {
                            app.contentResolver.openInputStream(docUri)?.use { input ->
                                provider.uploadFromStream(targetPath, input, size, mime)
                            } ?: -1L
                        }

                        // Strict completion rule: COMPLETED only when uploaded size matches expected size
                        // (for TeraBox, uploadFromSourceResumable already enforces all chunks acked +
                        // merge committed + independent /api/list verification via TeraBoxVerification).
                        if (!isRemoteCompletionVerified(expectedSize = size, confirmedSize = copied)) {
                            throw IllegalStateException("Upload verification incomplete for $name (confirmed=$copied expected=$size)")
                        }

                        val finalTotal = if (size > 0L) size else copied
                        transferDao.updateProgressWithFence(
                            id = transferId,
                            owner = lockOwner,
                            fencingToken = fencingToken,
                            status = TransferStatus.COMPLETED.name,
                            transferred = copied,
                            total = finalTotal,
                            speed = 0L,
                            error = ""
                        )
                        runCatching { checkpointDao.deleteById(cpKey) }
                        sidecarStore.delete(cpKey)
                        safStager.cleanupStage(cpKey)
                        SkipProgressGuard.clear(transferId)
                        clearDiagnosticsFor(transferId)
                        transferDao.pruneCompletedHistory(CompletionNotifier.MAX_COMPLETED_HISTORY)
                        CompletionNotifier.notifyCompleted(app, "Cloud Upload Complete", "$name → ${targetDrive.name}")

                        val canDeleteSafSource = prefs.autoUploadDeleteAfter &&
                            size > 0L &&
                            copied == size &&
                            !isLocalVaultSource(docUriStr)
                        if (canDeleteSafSource) {
                            runCatching { DocumentsContract.deleteDocument(app.contentResolver, docUri) }
                        }
                    } catch (e: WorkerWindowYieldException) {
                        fileYielded = true
                        needsRetry = true
                        recordCooperativeYield(transferId)
                        val cp = runCatching { checkpointDao.getById(cpKey) }.getOrNull()
                        runCatching {
                            transferDao.updateProgressWithFence(
                                id = transferId,
                                owner = lockOwner,
                                fencingToken = fencingToken,
                                status = TransferStatus.QUEUED.name,
                                transferred = cp?.uploadedBytes ?: 0L,
                                total = size,
                                speed = 0L,
                                error = ""
                            )
                        }
                        AppEventLogger.info(
                            EventCategory.CLOUD,
                            "AutoUpload yielded $name at chunk ${cp?.nextPartSeq ?: 0} (${e.message}) — resuming cleanly"
                        )
                    } catch (ce: CancellationException) {
                        val stopLabel = TorrentFileUploadWorker.describeStopReason(this)
                        recordCooperativeYield(transferId)
                        AppEventLogger.warn(
                            EventCategory.CLOUD,
                            "AutoUpload cancelled for $name ($stopLabel) — durable checkpoint retained"
                        )
                        throw ce
                    } catch (_: UploadLockLostException) {
                        AppEventLogger.info(EventCategory.CLOUD, "AutoUpload skipped $name: lock moved to another worker")
                    } catch (e: SourceSkipAbortedException) {
                        val cp = runCatching { checkpointDao.getById(cpKey) }.getOrNull()
                        val uploadedNewChunk = chunksCompletedThisRun > fileChunksBeforeRun
                        val skipStats = activeSafSource?.rereadStats()
                        val reportedOffset = e.offsetReachedBytes.coerceAtLeast(0L)
                        val reportedReread = e.rereadBytes.coerceAtLeast(0L)
                        val statsReread = skipStats?.rereadBytesTotal ?: 0L
                        val offsetReached = if (e.duringStaging) {
                            maxOf(cp?.uploadedBytes ?: 0L, reportedOffset)
                        } else {
                            maxOf((cp?.uploadedBytes ?: 0L) + statsReread, reportedOffset)
                        }
                        val rereadBytesRun = maxOf(statsReread, reportedReread)
                        val skipElapsedMs = if (e.elapsedMs >= 0L) {
                            maxOf(e.elapsedMs, (System.currentTimeMillis() - fileSkipStartedMs).coerceAtLeast(0L))
                        } else {
                            (System.currentTimeMillis() - fileSkipStartedMs).coerceAtLeast(0L)
                        }
                        val snap = SkipProgressGuard.recordRun(
                            transferId = transferId,
                            offsetReached = offsetReached,
                            rereadBytes = rereadBytesRun,
                            skipDurationMs = skipElapsedMs,
                            chunkUploaded = uploadedNewChunk,
                            duringStaging = e.duringStaging
                        )
                        if (SkipProgressGuard.shouldPauseForNoProgress(transferId)) {
                            val stageLabel = if (e.duringStaging) "staging" else "sequential skipping"
                            val attempts = maxOf(snap.stalledSkipRuns, snap.fullBudgetSkipRuns)
                            runCatching {
                                transferDao.updateProgressWithFence(
                                    id = transferId,
                                    owner = lockOwner,
                                    fencingToken = fencingToken,
                                    status = TransferStatus.WAITING_FOR_SOURCE_ACCESS.name,
                                    transferred = cp?.uploadedBytes ?: 0L,
                                    total = size,
                                    speed = 0L,
                                    error = "${SkipProgressGuard.STATUS_WAITING_SOURCE_ACCESS} — no forward progress during $stageLabel after $attempts retries (reread ${SkipProgressGuard.formatStorageMb(snap.totalRereadBytes)}). Free staging storage or grant seekable access, then retry."
                                )
                            }
                            AppEventLogger.warn(
                                EventCategory.CLOUD,
                                "AutoUpload paused $name in WAITING_FOR_SOURCE_ACCESS after $attempts no-progress $stageLabel retries (offset=$offsetReached, reread=$rereadBytesRun)"
                            )
                        } else {
                            fileYielded = true
                            needsRetry = true
                            recordCooperativeYield(transferId)
                            runCatching {
                                transferDao.updateProgressWithFence(
                                    id = transferId,
                                    owner = lockOwner,
                                    fencingToken = fencingToken,
                                    status = TransferStatus.QUEUED.name,
                                    transferred = cp?.uploadedBytes ?: 0L,
                                    total = size,
                                    speed = 0L,
                                    error = if (e.duringStaging) SkipProgressGuard.STATUS_STAGING_SOURCE else SkipProgressGuard.STATUS_PREPARING_SOURCE
                                )
                            }
                            AppEventLogger.info(
                                EventCategory.CLOUD,
                                "AutoUpload aborted forward skip/staging cooperatively for $name (${e.message}) — retry ${snap.stalledSkipRuns}/${SkipProgressGuard.MAX_NO_PROGRESS_SKIP_RETRIES}"
                            )
                        }
                    } catch (e: SourceDocumentModifiedException) {
                        fileNeedsCleanRestart = true
                        needsRetry = true
                        runCatching { checkpointDao.deleteById(cpKey) }
                        sidecarStore.delete(cpKey)
                        safStager.cleanupStage(cpKey)
                        SkipProgressGuard.clear(transferId)
                        runCatching {
                            transferDao.updateProgressWithFence(
                                id = transferId,
                                owner = lockOwner,
                                fencingToken = fencingToken,
                                status = TransferStatus.QUEUED.name,
                                transferred = 0L,
                                total = size,
                                speed = 0L,
                                error = "Source modified — restarting clean upload"
                            )
                        }
                        AppEventLogger.warn(
                            EventCategory.CLOUD,
                            "AutoUpload invalidated checkpoint for $name: ${e.message}"
                        )
                    } catch (e: SecurityException) {
                        runCatching {
                            transferDao.updateProgressWithFence(
                                id = transferId,
                                owner = lockOwner,
                                fencingToken = fencingToken,
                                status = TransferStatus.WAITING_FOR_SOURCE_ACCESS.name,
                                transferred = resumeBytes,
                                total = size,
                                speed = 0L,
                                error = "${SkipProgressGuard.STATUS_WAITING_SOURCE_ACCESS} — SAF permission revoked for $name"
                            )
                        }
                        AppEventLogger.warn(EventCategory.CLOUD, "AutoUpload waiting for source access (permission revoked) for $name — continuing remaining files")
                    } catch (e: SidecarCapacityExceededException) {
                        recordFailure(transferId)
                        runCatching {
                            transferDao.updateProgressWithFence(
                                id = transferId,
                                owner = lockOwner,
                                fencingToken = fencingToken,
                                status = TransferStatus.FAILED.name,
                                transferred = 0L,
                                total = size,
                                speed = 0L,
                                error = e.message ?: "File exceeds safe checkpoint integrity limit"
                            )
                        }
                        AppEventLogger.warn(EventCategory.CLOUD, "AutoUpload blocked $name: ${e.message}")
                    } catch (e: RemotePathConflictException) {
                        recordFailure(transferId)
                        runCatching {
                            transferDao.updateProgressWithFence(
                                id = transferId,
                                owner = lockOwner,
                                fencingToken = fencingToken,
                                status = TransferStatus.FAILED.name,
                                transferred = 0L,
                                total = size,
                                speed = 0L,
                                error = e.message ?: "Remote file conflict"
                            )
                        }
                        AppEventLogger.warn(EventCategory.CLOUD, "AutoUpload conflict for $name: ${e.message}")
                    } catch (err: Exception) {
                        recordFailure(transferId)
                        val cp = runCatching { checkpointDao.getById(cpKey) }.getOrNull()
                        runCatching {
                            transferDao.updateProgressWithFence(
                                id = transferId,
                                owner = lockOwner,
                                fencingToken = fencingToken,
                                status = TransferStatus.FAILED.name,
                                transferred = cp?.uploadedBytes ?: 0L,
                                total = size,
                                speed = 0L,
                                error = err.message ?: "Upload failed"
                            )
                        }
                        AppEventLogger.warn(EventCategory.CLOUD, "AutoUpload failed for $name: ${err.message} — continuing remaining files")
                    } finally {
                        safStager.unregisterActiveStage(cpKey)
                        runCatching {
                            transferDao.releaseLockWithFence(transferId, lockOwner, fencingToken)
                        }
                        UploadScheduler.release(cpKey, ownerId = lockOwner)
                    }

                    if (fileYielded) {
                        // Return retry immediately so the yielded worker frees the thread and lets
                        // WorkManager / other pending uploads proceed fairly.
                        return Result.retry()
                    }
                    if (fileNeedsCleanRestart) {
                        // Continue scanning sibling files; retry will re-upload the modified file cleanly.
                        continue
                    }
                }
            }
        } catch (_: SecurityException) {
            return Result.failure()
        }

        return if (needsRetry) Result.retry() else Result.success()
    }

    companion object {
        private const val UNIQUE_WORK = "airmount_auto_upload_watcher"
        private const val CHANNEL_ID = "airmount_auto_upload"
        private const val NOTIF_ID = 4402
        const val KEY_FORCE_RETRY_TRANSFER_ID = "force_retry_transfer_id"
        const val LEASE_DURATION_MS = 5L * 60L * 1000L
        const val LOCK_RENEW_INTERVAL_MS = 30L * 1000L
        const val CHECKPOINT_KEY_PREFIX = "auto_cp_"

        private val failureCountsByTransfer = ConcurrentHashMap<String, Int>()
        private val yieldCountsByTransfer = ConcurrentHashMap<String, Int>()

        fun checkpointKeyForTransfer(transferId: String): String = "$CHECKPOINT_KEY_PREFIX$transferId"

        fun isLocalVaultSource(sourcePath: String): Boolean {
            val lower = sourcePath.lowercase()
            return lower.contains("local_vault") ||
                lower.contains("localvault") ||
                lower.contains("/airmount/device")
        }

        fun isRemoteCompletionVerified(expectedSize: Long, confirmedSize: Long): Boolean {
            if (confirmedSize < 0L) return false
            if (expectedSize > 0L) return confirmedSize == expectedSize
            return true
        }

        fun recordFailure(transferId: String): Int =
            failureCountsByTransfer.compute(transferId) { _, prev -> (prev ?: 0) + 1 } ?: 1

        fun recordCooperativeYield(transferId: String): Int =
            yieldCountsByTransfer.compute(transferId) { _, prev -> (prev ?: 0) + 1 } ?: 1

        fun failureCountFor(transferId: String): Int = failureCountsByTransfer[transferId] ?: 0

        fun yieldCountFor(transferId: String): Int = yieldCountsByTransfer[transferId] ?: 0

        fun clearDiagnosticsFor(transferId: String) {
            failureCountsByTransfer.remove(transferId)
            yieldCountsByTransfer.remove(transferId)
        }

        fun resetDiagnosticsForTests() {
            failureCountsByTransfer.clear()
            yieldCountsByTransfer.clear()
        }

        fun schedule(context: Context, enabled: Boolean, wifiOnly: Boolean) {
            val wm = WorkManager.getInstance(context)
            if (!enabled) {
                wm.cancelUniqueWork(UNIQUE_WORK)
                return
            }
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .build()
            val req = PeriodicWorkRequestBuilder<AutoUploadWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()
            wm.enqueueUniquePeriodicWork(UNIQUE_WORK, ExistingPeriodicWorkPolicy.UPDATE, req)
        }

        fun deterministicTransferId(driveId: String, docUri: String, sizeBytes: Long): String {
            val md = MessageDigest.getInstance("SHA-256")
            val digest = md.digest("$driveId|$docUri|$sizeBytes".toByteArray())
            val hex = digest.take(8).joinToString("") { "%02x".format(it) }
            return "auto_tx_$hex"
        }

        fun runOnceNow(context: Context, wifiOnly: Boolean) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .build()
            val req = OneTimeWorkRequestBuilder<AutoUploadWorker>()
                .setConstraints(constraints)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "${UNIQUE_WORK}_once",
                ExistingWorkPolicy.KEEP,
                req
            )
        }

        fun runRetryNow(context: Context, wifiOnly: Boolean, transferId: String) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .build()
            val input = androidx.work.workDataOf(KEY_FORCE_RETRY_TRANSFER_ID to transferId)
            val req = OneTimeWorkRequestBuilder<AutoUploadWorker>()
                .setConstraints(constraints)
                .setInputData(input)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "${UNIQUE_WORK}_once",
                ExistingWorkPolicy.REPLACE,
                req
            )
        }
    }
}
