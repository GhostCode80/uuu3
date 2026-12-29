package com.example.workers

import android.content.Context
import androidx.room.withTransaction
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.example.AirMountApp
import com.example.data.FileLifecycleStage
import com.example.data.LedgerFileStatus
import com.example.data.TorrentFilePriority
import com.example.data.TorrentState
import com.example.data.TransferStatus
import com.example.diagnostics.AppEventLogger
import com.example.diagnostics.BlackBoxLogger
import com.example.diagnostics.EventCategory
import com.example.protocol.DriveClientFactory
import com.example.protocol.RemotePathConflictException
import com.example.protocol.TeraBoxCloudProvider
import com.example.protocol.guessMimeType
import com.example.torrent.CompletionNotifier
import com.example.torrent.TorrentCloudService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Canonical WorkManager worker for uploading a single torrent file to cloud storage.
 *
 * Every torrent-file upload entry point routes through [enqueueUnique], which uses
 * `beginUniqueWork("upload_${infoHash}_${fileIndex}", ExistingWorkPolicy.KEEP, ...)`
 * combined with a Room atomic lease lock (`workerLockOwner`, `lockTimestamp`) so two
 * workers can never upload or delete the same file concurrently.
 */
class UploadLockLostException(message: String) : Exception(message)

class TorrentFileUploadWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val torrentId = inputData.getString(KEY_TORRENT_ID).orEmpty()
        val infoHash = inputData.getString(KEY_INFO_HASH).orEmpty().lowercase()
        val fileIndex = inputData.getInt(KEY_FILE_INDEX, -1)
        val transferId = inputData.getString(KEY_TRANSFER_ID).orEmpty()
        val driveId = inputData.getString(KEY_DRIVE_ID).orEmpty()
        val remotePath = inputData.getString(KEY_REMOTE_PATH).orEmpty()
        val localPath = inputData.getString(KEY_LOCAL_PATH).orEmpty()

        if (torrentId.isBlank() || infoHash.isBlank() || fileIndex < 0 || transferId.isBlank() || driveId.isBlank() || remotePath.isBlank()) {
            return Result.failure()
        }

        val app = applicationContext as? AirMountApp ?: return Result.failure()
        val db = app.database
        val fileRowId = "$torrentId::$fileIndex"
        val lockOwner = "wm_${id}"
        val nowMs = System.currentTimeMillis()

        val torrent = db.torrentDao().getById(torrentId) ?: return Result.success()
        val dbFile = db.torrentFileDao().getById(fileRowId) ?: return Result.success()

        // Never re-upload already completed or ledger-verified files
        val ledgerRow = db.torrentTaskLedgerDao().getByHashAndIndex(infoHash, fileIndex)
        if (dbFile.cloudUploaded || ledgerRow?.statusEnum == LedgerFileStatus.UPLOADED) {
            if (!dbFile.cloudUploaded) {
                db.torrentFileDao().markUploadedAndDeleted(
                    id = fileRowId,
                    deleted = !File(localPath).exists(),
                    stage = if (!File(localPath).exists()) FileLifecycleStage.COMPLETED.name else FileLifecycleStage.LOCAL_DELETE_PENDING.name,
                    remotePath = ledgerRow?.remotePath.orEmpty().ifBlank { remotePath }
                )
            }
            return Result.success()
        }

        if (dbFile.quarantined || dbFile.remoteConflict || dbFile.priorityEnum == TorrentFilePriority.SKIP) {
            return Result.success()
        }

        val localFile = File(localPath.ifBlank { File(torrent.saveDir, dbFile.relativePath).absolutePath })
        if (!localFile.exists() || (localFile.length() == 0L && dbFile.sizeBytes > 0L)) {
            AppEventLogger.warn(EventCategory.CLOUD, "Upload skipped: local file missing for ${dbFile.fileName}")
            return Result.success()
        }

        val drive = db.driveDao().getById(driveId) ?: return Result.success()
        if (!drive.isMounted || drive.readOnly) {
            return Result.retry()
        }

        // Enforce global adaptive concurrency cap (default 2, configurable 1..4; clamps to 1 under pressure).
        // Additional files stay queued in WorkManager's persistent queue and retry cleanly.
        UploadScheduler.tickRecovery(nowMs)
        val effectiveMaxSlots = UploadScheduler.getEffectiveMaxConcurrency(nowMs)
        if (!UploadScheduler.tryAcquire(
                fileRowId = fileRowId,
                torrentId = torrentId,
                infoHash = infoHash,
                fileIndex = fileIndex,
                fileName = dbFile.fileName,
                maxSlotsOverride = effectiveMaxSlots,
                nowMs = nowMs
            )
        ) {
            BlackBoxLogger.logFileOp(
                "UPLOAD_SLOT_BUSY",
                localFile.absolutePath,
                "active=${UploadScheduler.activeCount()}/$effectiveMaxSlots; deferring via WorkManager retry",
                operationId = BlackBoxLogger.shortOpId("wm", fileRowId)
            )
            return Result.retry()
        }
        val enqueuedAtMs = inputData.getLong(KEY_ENQUEUED_AT_MS, 0L)
        val opId = BlackBoxLogger.shortOpId("wm", fileRowId)
        val jobId = "wm_${id.toString().take(8)}"
        if (enqueuedAtMs > 0L) {
            val waitMs = (nowMs - enqueuedAtMs).coerceAtLeast(0L)
            BlackBoxLogger.logWorkerQueueWait(
                fileName = dbFile.fileName,
                waitMs = waitMs,
                activeSlots = UploadScheduler.activeCount(),
                effectiveMax = effectiveMaxSlots,
                operationId = opId
            )
            BlackBoxLogger.recordDataFlow(
                stage = com.example.diagnostics.DataFlowStage.UPLOAD_QUEUED,
                subsystem = "WORK_QUEUE",
                operationId = opId,
                detail = "${dbFile.fileName} started after ${waitMs}ms wait",
                jobId = jobId,
                fileId = fileRowId,
                durationMs = waitMs
            )
        }

        // Cross-worker atomic claim via Room @Transaction conditional UPDATE returning monotonic fencingToken
        val fencingToken = try {
            db.transferDao().claimLockWithFence(
                id = transferId,
                owner = lockOwner,
                nowMs = nowMs,
                leaseDurationMs = LEASE_DURATION_MS
            )
        } catch (e: Throwable) {
            UploadScheduler.release(fileRowId)
            throw e
        }
        if (fencingToken == null) {
            UploadScheduler.release(fileRowId)
            val txExists = db.transferDao().getById(transferId) != null
            if (!txExists) {
                AppEventLogger.warn(
                    EventCategory.CLOUD,
                    "[UPLOAD_DEDUP] Missing TransferEntity for transfer=$transferId file=$fileRowId — keeping file at ${dbFile.stageEnum.name} for recovery"
                )
            } else {
                BlackBoxLogger.logFileOp("UPLOAD_LOCK_HELD", localFile.absolutePath, "transfer=$transferId owner=$lockOwner skipped")
            }
            return Result.success()
        }

        val expectedBytes = localFile.length()
        val prefs = app.preferencesRepository.preferences.first()
        var lastProgressWriteMs = 0L
        var lastLockRenewMs = nowMs
        var lastSpeedBytes = 0L
        var lastSpeedSampleMs = nowMs
        var resumedFromChunk = false

        suspend fun verifyOrRenewLockOrThrow(tNow: Long = System.currentTimeMillis()) {
            val renewed = db.transferDao().renewLockWithFence(
                id = transferId,
                owner = lockOwner,
                fencingToken = fencingToken,
                nowMs = tNow,
                leaseExpiresAt = tNow + LEASE_DURATION_MS
            )
            if (renewed == 0) {
                throw UploadLockLostException("Lost upload lease/fence lock for transfer=$transferId owner=$lockOwner token=$fencingToken")
            }
            lastLockRenewMs = tNow
        }

        TorrentCloudService.markWorkerUploadStarted(fileRowId, infoHash, fileIndex, dbFile.fileName, transferId)
        try {
            // Persist UPLOADING stage & RUNNING transfer state (never downgrade ledger UPLOADED)
            db.withTransaction {
                db.torrentFileDao().updateStage(fileRowId, FileLifecycleStage.UPLOADING.name)
                db.torrentDao().updateState(torrentId, TorrentState.UPLOADING.name, "")
                val startedUpdated = db.transferDao().updateProgressWithFence(
                    id = transferId,
                    owner = lockOwner,
                    fencingToken = fencingToken,
                    status = TransferStatus.RUNNING.name,
                    transferred = dbFile.uploadedBytes,
                    total = expectedBytes,
                    speed = 0L
                )
                if (startedUpdated == 0) {
                    throw UploadLockLostException("Fence lost starting transfer=$transferId token=$fencingToken")
                }
            }

            val provider = DriveClientFactory.create(app, drive)
            val onProgress: (Long, Long) -> Unit = { done, tot ->
                val tNow = System.currentTimeMillis()
                if (resumedFromChunk && lastSpeedBytes == 0L && done > 0L) {
                    lastSpeedBytes = done
                    lastSpeedSampleMs = tNow
                }
                val dtMs = (tNow - lastSpeedSampleMs).coerceAtLeast(1L)
                val speedBps = if (dtMs >= 250L && done >= lastSpeedBytes) {
                    val s = ((done - lastSpeedBytes) * 1000L) / dtMs
                    lastSpeedBytes = done
                    lastSpeedSampleMs = tNow
                    s
                } else 0L
                TorrentCloudService.reportWorkerUploadProgress(fileRowId, dbFile.fileName, done, tot, speedBps, resumedFromChunk)
                UploadScheduler.updateSlotProgress(fileRowId, dbFile.fileName, done, tot, speedBps)

                if (tNow - lastProgressWriteMs >= 1_000L || (tot > 0L && done >= tot)) {
                    lastProgressWriteMs = tNow
                    val renewNow = (tNow - lastLockRenewMs >= LOCK_RENEW_INTERVAL_MS)
                    kotlinx.coroutines.runBlocking {
                        if (renewNow) {
                            verifyOrRenewLockOrThrow(tNow)
                        }
                        db.torrentFileDao().updateUploadedBytes(fileRowId, done.coerceIn(0L, tot.coerceAtLeast(0L)))
                        val updated = db.transferDao().updateProgressWithFence(
                            id = transferId,
                            owner = lockOwner,
                            fencingToken = fencingToken,
                            status = TransferStatus.RUNNING.name,
                            transferred = done,
                            total = tot,
                            speed = speedBps
                        )
                        if (updated == 0) {
                            throw UploadLockLostException("Transfer fence ownership lost during progress update for $transferId token=$fencingToken")
                        }
                    }
                }
            }

            val uploaded = if (provider is TeraBoxCloudProvider) {
                provider.uploadFromFileResumable(
                    path = remotePath,
                    file = localFile,
                    mimeType = guessMimeType(dbFile.fileName),
                    fileRowId = fileRowId,
                    checkpointDao = db.uploadCheckpointDao(),
                    onResumed = { partSeq, totalChunks ->
                        resumedFromChunk = partSeq > 0
                        AppEventLogger.info(
                            EventCategory.CLOUD,
                            if (partSeq == 0) "Restarted ${dbFile.fileName} cleanly from chunk 0/$totalChunks"
                            else "Resumed ${dbFile.fileName} at chunk $partSeq/$totalChunks"
                        )
                    },
                    onStageChanged = { nextStage ->
                        runCatching { FileLifecycleStage.valueOf(nextStage) }.getOrNull()?.let {
                            UploadScheduler.updateSlotStage(fileRowId, it)
                        }
                        runCatching {
                            kotlinx.coroutines.runBlocking {
                                db.torrentFileDao().updateStage(fileRowId, nextStage)
                            }
                        }
                    },
                    beforeChunk = {
                        verifyOrRenewLockOrThrow()
                    },
                    autoReplaceIncomplete = prefs.autoReplaceIncompleteUploads,
                    onProgress = onProgress
                )
            } else {
                db.torrentFileDao().updateStage(fileRowId, FileLifecycleStage.UPLOADING.name)
                val size = provider.uploadFromFile(remotePath, localFile, guessMimeType(dbFile.fileName), onProgress)
                UploadScheduler.updateSlotStage(fileRowId, FileLifecycleStage.REMOTE_VERIFICATION)
                db.torrentFileDao().updateStage(fileRowId, FileLifecycleStage.REMOTE_VERIFICATION.name)
                size
            }

            if (uploaded != expectedBytes) {
                throw IllegalStateException("Size mismatch after upload ($uploaded/$expectedBytes)")
            }

            // CRASH-SAFE ORDER:
            // 1. Persist REMOTE_VERIFIED in Room
            UploadScheduler.updateSlotStage(fileRowId, FileLifecycleStage.REMOTE_VERIFIED)
            db.torrentFileDao().updateStage(fileRowId, FileLifecycleStage.REMOTE_VERIFIED.name)

            // 2. Transactionally persist LOCAL_DELETE_PENDING + cloudUploaded=true + ledger UPLOADED BEFORE touching local disk
            db.withTransaction {
                val updated = db.transferDao().updateProgressWithFence(
                    id = transferId,
                    owner = lockOwner,
                    fencingToken = fencingToken,
                    status = TransferStatus.COMPLETED.name,
                    transferred = uploaded,
                    total = expectedBytes,
                    speed = 0L
                )
                if (updated == 0) {
                    throw UploadLockLostException("Transfer fence ownership lost before commit finalization for $transferId token=$fencingToken")
                }
                db.torrentFileDao().markUploadedAndDeleted(
                    id = fileRowId,
                    deleted = false,
                    stage = FileLifecycleStage.LOCAL_DELETE_PENDING.name,
                    remotePath = remotePath
                )
                db.torrentTaskLedgerDao().updateStatus(
                    id = "${infoHash}::$fileIndex",
                    status = LedgerFileStatus.UPLOADED.name,
                    remotePath = remotePath
                )
                db.torrentDao().addUploadedBytes(torrentId, uploaded)
                db.transferDao().deleteDuplicateFailures(drive.id, remotePath, transferId)
                db.transferDao().pruneCompletedHistory(CompletionNotifier.MAX_COMPLETED_HISTORY)
            }

            // 3. Check shared-piece safety across ALL overlapping pieces — include physically
            // incomplete sibling files even if their DB stage was prematurely marked complete.
            val allFiles = db.torrentFileDao().getForTorrentSync(torrentId)
            val unfinishedIndices = allFiles
                .filter { f ->
                    if (f.fileIndex == fileIndex || f.cloudUploaded || f.isUploadVerifiedOrLater ||
                        f.quarantined || f.isEffectivePadding || f.priorityEnum == TorrentFilePriority.SKIP
                    ) {
                        false
                    } else if (!f.stageEnum.isDownloadDoneOrLater) {
                        true
                    } else {
                        val siblingFile = if (torrent.saveDir.isNotBlank()) {
                            File(torrent.saveDir, f.relativePath.ifBlank { f.fileName })
                        } else null
                        val siblingExists = siblingFile != null && siblingFile.exists() && siblingFile.isFile
                        val siblingLen = if (siblingExists) siblingFile!!.length() else -1L
                        !com.example.torrent.TorrentCompletionGuard.isFilePhysicallyComplete(siblingLen, f.sizeBytes, siblingExists)
                    }
                }
                .map { it.fileIndex }
                .toSet()

            val canDelete = prefs.autoUploadDeleteAfter &&
                TorrentCloudService.canSafelyDeleteLocalFile(infoHash, fileIndex, unfinishedIndices)

            var confirmedGone = false
            if (canDelete) {
                TorrentCloudService.prepareHandleForLocalDelete(infoHash, fileIndex)
                val deleted = runCatching { localFile.delete() }.getOrDefault(false)
                confirmedGone = deleted || !localFile.exists()
                if (confirmedGone) {
                    if (torrent.saveDir.isNotBlank()) {
                        TorrentCloudService.pruneEmptySubfoldersStatic(localFile, File(torrent.saveDir))
                    }
                    // 4. Persist COMPLETED ONLY after confirming local file is physically gone
                    db.torrentFileDao().markUploadedAndDeleted(
                        id = fileRowId,
                        deleted = true,
                        stage = FileLifecycleStage.COMPLETED.name,
                        remotePath = remotePath
                    )
                    BlackBoxLogger.logFileOp("DELETE_VERIFIED_LOCAL", localFile.absolutePath, "cloud=$remotePath", operationId = opId)
                    BlackBoxLogger.recordDataFlow(
                        stage = com.example.diagnostics.DataFlowStage.LOCAL_CLEANUP,
                        subsystem = "STORAGE",
                        operationId = opId,
                        detail = "deleted verified local copy ${dbFile.fileName}",
                        jobId = jobId,
                        fileId = fileRowId
                    )
                }
            } else if (prefs.autoUploadDeleteAfter) {
                BlackBoxLogger.logFileOp("DEFER_DELETE_SHARED_PIECE", localFile.absolutePath, "retained in LOCAL_DELETE_PENDING", operationId = opId)
            }

            CompletionNotifier.notifyCompleted(applicationContext, "Uploaded to ${drive.name}", dbFile.fileName)
            TorrentCloudService.onWorkerUploadVerified(torrentId, infoHash, fileIndex, confirmedGone)
            TorrentCloudService.sendAction(applicationContext, TorrentCloudService.ACTION_WORKER_VERIFIED, torrentId)
            return Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: UploadLockLostException) {
            // Another worker took over this transfer — abort without modifying state or checkpoint
            BlackBoxLogger.logFileOp("UPLOAD_LOCK_LOST", localFile.absolutePath, e.message ?: "lock lost")
            AppEventLogger.warn(EventCategory.CLOUD, "Aborted stale upload worker for ${dbFile.fileName}: lock transferred to another worker")
            return Result.success()
        } catch (e: RemotePathConflictException) {
            // NEVER overwrite or rename — record REMOTE_CONFLICT and retain local file
            db.withTransaction {
                db.torrentFileDao().updateRemoteStatus(
                    id = fileRowId,
                    stage = FileLifecycleStage.REMOTE_CONFLICT.name,
                    remotePath = e.remotePath,
                    conflict = true,
                    quarantined = true
                )
                db.torrentTaskLedgerDao().updateStatus(
                    id = "${infoHash}::$fileIndex",
                    status = LedgerFileStatus.FAILED.name,
                    remotePath = e.remotePath
                )
                db.transferDao().updateProgressWithFence(
                    id = transferId,
                    owner = lockOwner,
                    fencingToken = fencingToken,
                    status = TransferStatus.FAILED.name,
                    transferred = 0L,
                    total = expectedBytes,
                    speed = 0L,
                    error = e.conflictInfo.toErrorMessage()
                )
            }
            AppEventLogger.warn(EventCategory.CLOUD, e.message ?: "Remote path conflict for ${dbFile.fileName}")
            return Result.failure()
        } catch (e: Exception) {
            val errMsg = e.message.orEmpty()
            if (errMsg.contains("Socket closed", ignoreCase = true) ||
                errMsg.contains("timeout", ignoreCase = true) ||
                errMsg.contains("timed out", ignoreCase = true)
            ) {
                UploadScheduler.recordNetworkError(errMsg)
            }
            val attempts = (db.torrentFileDao().getById(fileRowId)?.uploadFailures ?: dbFile.uploadFailures) + 1
            val quarantineNow = attempts >= MAX_UPLOAD_STRIKES
            db.torrentFileDao().recordUploadFailure(fileRowId, attempts, quarantineNow)
            if (!quarantineNow) {
                // Keep stage DOWNLOAD_COMPLETE so libtorrent NEVER re-downloads this file on upload retry
                db.torrentFileDao().updateStage(fileRowId, FileLifecycleStage.DOWNLOAD_COMPLETE.name)
            } else {
                db.torrentTaskLedgerDao().updateStatus("${infoHash}::$fileIndex", LedgerFileStatus.FAILED.name)
            }
            val msg = if (quarantineNow) {
                "Quarantined after $attempts failures: ${e.message ?: "error"}"
            } else {
                "${e.message ?: "Upload failed"} (strike $attempts/$MAX_UPLOAD_STRIKES, retrying)"
            }
            db.transferDao().updateProgressWithFence(
                id = transferId,
                owner = lockOwner,
                fencingToken = fencingToken,
                status = TransferStatus.FAILED.name,
                transferred = dbFile.uploadedBytes,
                total = expectedBytes,
                speed = 0L,
                error = msg
            )
            AppEventLogger.warn(EventCategory.CLOUD, msg)
            return if (quarantineNow) Result.failure() else Result.retry()
        } finally {
            db.transferDao().releaseLockWithFence(transferId, lockOwner, fencingToken)
            UploadScheduler.release(fileRowId)
            TorrentCloudService.markWorkerUploadFinished(fileRowId, infoHash, fileIndex)
        }
    }

    companion object {
        const val KEY_TORRENT_ID = "torrent_id"
        const val KEY_INFO_HASH = "info_hash"
        const val KEY_FILE_INDEX = "file_index"
        const val KEY_TRANSFER_ID = "transfer_id"
        const val KEY_DRIVE_ID = "drive_id"
        const val KEY_REMOTE_PATH = "remote_path"
        const val KEY_LOCAL_PATH = "local_path"
        const val KEY_ENQUEUED_AT_MS = "enqueued_at_ms"

        private const val MAX_UPLOAD_STRIKES = 3
        private const val LEASE_DURATION_MS = 5L * 60L * 1000L
        private const val LOCK_RENEW_INTERVAL_MS = 30_000L

        fun uniqueWorkName(infoHash: String, fileIndex: Int): String =
            "upload_${infoHash.lowercase()}_$fileIndex"

        fun enqueueUnique(
            context: Context,
            infoHash: String,
            fileIndex: Int,
            torrentId: String,
            transferId: String,
            driveId: String,
            remotePath: String,
            localPath: String,
            requiresWifi: Boolean = false
        ) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (requiresWifi) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .build()
            val req = OneTimeWorkRequestBuilder<TorrentFileUploadWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15L, TimeUnit.SECONDS)
                .setInputData(
                    workDataOf(
                        KEY_TORRENT_ID to torrentId,
                        KEY_INFO_HASH to infoHash.lowercase(),
                        KEY_FILE_INDEX to fileIndex,
                        KEY_TRANSFER_ID to transferId,
                        KEY_DRIVE_ID to driveId,
                        KEY_REMOTE_PATH to remotePath,
                        KEY_LOCAL_PATH to localPath,
                        KEY_ENQUEUED_AT_MS to System.currentTimeMillis()
                    )
                )
                .addTag("torrent_upload")
                .addTag("torrent_$torrentId")
                .build()
            runCatching {
                WorkManager.getInstance(context).beginUniqueWork(
                    uniqueWorkName(infoHash, fileIndex),
                    ExistingWorkPolicy.KEEP,
                    req
                ).enqueue()
            }.onFailure { err ->
                com.example.diagnostics.AppEventLogger.warn(
                    com.example.diagnostics.EventCategory.CLOUD,
                    "Upload enqueue skipped safely for ${infoHash.take(8)}#$fileIndex: ${err.message}"
                )
            }
        }

        fun cancelForTorrent(context: Context, torrentId: String) {
            runCatching {
                WorkManager.getInstance(context).cancelAllWorkByTag("torrent_$torrentId")
            }
        }
    }
}
