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
import com.example.protocol.ConflictResolutionResult
import com.example.protocol.DriveClientFactory
import com.example.protocol.IdenticalResolveTrigger
import com.example.protocol.IdenticalSourceType
import com.example.protocol.RemoteConflictOperations
import com.example.protocol.RemotePathConflictException
import com.example.protocol.RemoteVerificationState
import com.example.protocol.SandboxCleanupOutcome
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

/**
 * Thrown cooperatively between verified chunks when a worker approaches WorkManager's
 * normal execution window limit (or `isStopped` flips true). Triggers a clean
 * `Result.retry()` without incrementing failure strikes, losing progress, or consuming
 * Android 15+ `dataSync` foreground-service quota.
 */
class WorkerWindowYieldException(message: String) : Exception(message)

/**
 * Pure, unit-testable per-run execution budget so large multi-chunk uploads yield
 * cleanly before WorkManager's 10-minute normal execution ceiling and give queued
 * sibling uploads fair scheduling turns.
 */
class ChunkYieldBudget(
    private val maxRunMs: Long = DEFAULT_MAX_WORKER_RUN_MS,
    private val startedAtMs: Long = System.currentTimeMillis()
) {
    fun shouldYieldBeforeNextChunk(
        chunksCompletedThisRun: Int,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (chunksCompletedThisRun <= 0) return false
        return (nowMs - startedAtMs) >= maxRunMs
    }

    companion object {
        const val DEFAULT_MAX_WORKER_RUN_MS: Long = 8L * 60L * 1000L // 8 min inside 10 min WM window
    }
}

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
                nowMs = nowMs,
                ownerId = lockOwner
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
            UploadScheduler.release(fileRowId, ownerId = lockOwner)
            throw e
        }
        if (fencingToken == null) {
            UploadScheduler.release(fileRowId, ownerId = lockOwner)
            val tx = db.transferDao().getById(transferId)
            if (tx == null) {
                AppEventLogger.warn(
                    EventCategory.CLOUD,
                    "[UPLOAD_DEDUP] Missing TransferEntity for transfer=$transferId file=$fileRowId — keeping file at ${dbFile.stageEnum.name} for recovery"
                )
                return Result.retry()
            }
            if (tx.statusEnum == TransferStatus.COMPLETED || dbFile.cloudUploaded || dbFile.isUploadVerifiedOrLater) {
                return Result.success()
            }
            BlackBoxLogger.logFileOp("UPLOAD_LOCK_HELD", localFile.absolutePath, "transfer=$transferId owner=$lockOwner retrying")
            return Result.retry()
        }

        val expectedBytes = localFile.length()
        val prefs = app.preferencesRepository.preferences.first()
        val chunkBudget = ChunkYieldBudget(startedAtMs = nowMs)
        var chunksCompletedThisRun = 0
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
                        if (isStopped) {
                            throw WorkerWindowYieldException("WorkManager stopped worker (${describeStopReason(this@TorrentFileUploadWorker)})")
                        }
                        if (chunkBudget.shouldYieldBeforeNextChunk(chunksCompletedThisRun)) {
                            throw WorkerWindowYieldException("Bounded execution window reached after $chunksCompletedThisRun chunk(s) — yielding for fair queue rotation")
                        }
                        chunksCompletedThisRun++
                        verifyOrRenewLockOrThrow()
                    },
                    autoReplaceIncomplete = prefs.autoReplaceIncompleteUploads,
                    autoVerifyIdentical = prefs.autoVerifyIdenticalRemoteFiles,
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

            // 3. Reuse canonical safe sandbox cleanup (shared-piece check + prepareHandleForLocalDelete + pruneEmptySubfoldersStatic)
            val cleanupOutcome = performSafeSandboxDelete(
                db = db,
                torrent = torrent,
                fileRowId = fileRowId,
                fileIndex = fileIndex,
                fileName = dbFile.fileName,
                infoHash = infoHash,
                localFile = localFile,
                remotePath = remotePath,
                autoDeleteEnabled = prefs.autoUploadDeleteAfter,
                opId = opId,
                jobId = jobId
            )
            val confirmedGone = cleanupOutcome is SandboxCleanupOutcome.Deleted

            CompletionNotifier.notifyCompleted(applicationContext, "Uploaded to ${drive.name}", dbFile.fileName)
            TorrentCloudService.onWorkerUploadVerified(torrentId, infoHash, fileIndex, confirmedGone)
            TorrentCloudService.sendAction(applicationContext, TorrentCloudService.ACTION_WORKER_VERIFIED, torrentId)
            return Result.success()
        } catch (e: WorkerWindowYieldException) {
            // Cooperative yield between durably checkpointed chunks: do NOT add failure strike,
            // keep stage DOWNLOAD_COMPLETE and checkpoint intact, and release slot for fair rotation.
            val cp = runCatching { db.uploadCheckpointDao().getById(fileRowId) }.getOrNull()
            runCatching {
                db.transferDao().updateProgressWithFence(
                    id = transferId,
                    owner = lockOwner,
                    fencingToken = fencingToken,
                    status = TransferStatus.QUEUED.name,
                    transferred = cp?.uploadedBytes ?: dbFile.uploadedBytes,
                    total = expectedBytes,
                    speed = 0L,
                    error = ""
                )
            }
            AppEventLogger.info(
                EventCategory.CLOUD,
                "Yielded ${dbFile.fileName} at chunk ${cp?.nextPartSeq ?: 0} (${e.message}) — resuming cleanly"
            )
            return Result.retry()
        } catch (e: CancellationException) {
            val stopLabel = describeStopReason(this)
            AppEventLogger.warn(
                EventCategory.CLOUD,
                "Upload worker cancelled for ${dbFile.fileName} ($stopLabel) — durable checkpoint retained"
            )
            throw e
        } catch (e: UploadLockLostException) {
            // Another worker took over this transfer — abort without modifying state or checkpoint
            BlackBoxLogger.logFileOp("UPLOAD_LOCK_LOST", localFile.absolutePath, e.message ?: "lock lost")
            AppEventLogger.warn(EventCategory.CLOUD, "Aborted stale upload worker for ${dbFile.fileName}: lock transferred to another worker")
            return Result.success()
        } catch (e: RemotePathConflictException) {
            // Re-read live preference so toggling Settings takes effect without restart
            val livePrefs = app.preferencesRepository.preferences.first()
            val isAuthoritativeIdentical =
                e.verificationState == RemoteVerificationState.VERIFIED_IDENTICAL &&
                    e.conflictInfo.isAuthoritativelyVerifiedIdentical

            if (livePrefs.autoVerifyIdenticalRemoteFiles && isAuthoritativeIdentical) {
                val trigger = if (e.detectionPoint == "pre_upload") {
                    IdenticalResolveTrigger.AUTO_PRE_UPLOAD
                } else {
                    IdenticalResolveTrigger.AUTO_COMMIT_CONFLICT
                }
                val conflictOps = runCatching { DriveClientFactory.create(app, drive) as? RemoteConflictOperations }
                    .getOrNull()
                if (conflictOps != null) {
                    val coordinator = RemoteConflictCoordinator(
                        db = db,
                        operationsFactory = { conflictOps },
                        isAutoReplaceIncompleteEnabled = { livePrefs.autoReplaceIncompleteUploads },
                        isWifiOnlyEnabled = { livePrefs.wifiOnlyRemote },
                        enqueueUpload = { req ->
                            enqueueUnique(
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
                        onTaskVerifiedExternally = { tId, hash, idx ->
                            TorrentCloudService.onWorkerUploadVerified(tId, hash, idx, deleted = false)
                            TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_WORKER_VERIFIED, tId)
                        },
                        isAutoVerifyIdenticalEnabled = { livePrefs.autoVerifyIdenticalRemoteFiles },
                        cleanupSandboxFile = { t, f, lf, rPath, _ ->
                            performSafeSandboxDelete(
                                db = db,
                                torrent = t,
                                fileRowId = f.id,
                                fileIndex = f.fileIndex,
                                fileName = f.fileName,
                                infoHash = t.infoHash.lowercase(),
                                localFile = lf,
                                remotePath = rPath,
                                autoDeleteEnabled = livePrefs.autoUploadDeleteAfter,
                                opId = opId,
                                jobId = jobId
                            )
                        },
                        onQueueAdvance = { _, _ ->
                            UploadScheduler.release(fileRowId, ownerId = lockOwner)
                            TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_WORKER_VERIFIED, torrentId)
                        }
                    )
                    val resolved = coordinator.resolveIdenticalRemote(
                        transferId = transferId,
                        source = IdenticalSourceType.TORRENT_SANDBOX,
                        trigger = trigger,
                        preVerifiedInfo = e.conflictInfo,
                        alreadyHeldLockOwner = lockOwner,
                        alreadyHeldFencingToken = fencingToken
                    )
                    if (resolved is ConflictResolutionResult.SkippedAndVerified) {
                        CompletionNotifier.notifyCompleted(
                            applicationContext,
                            "Verified identical on ${drive.name}",
                            dbFile.fileName
                        )
                        return Result.success()
                    }
                }
            }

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
            UploadScheduler.release(fileRowId, ownerId = lockOwner)
            TorrentCloudService.markWorkerUploadFinished(fileRowId, infoHash, fileIndex)
        }
    }

    companion object {
        fun describeStopReason(worker: androidx.work.ListenableWorker): String {
            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) {
                return "stopped_pre_api31"
            }
            return when (val code = worker.stopReason) {
                androidx.work.WorkInfo.STOP_REASON_NOT_STOPPED -> "not_stopped"
                androidx.work.WorkInfo.STOP_REASON_CANCELLED_BY_APP -> "cancelled_by_app"
                androidx.work.WorkInfo.STOP_REASON_PREEMPT -> "preempted"
                androidx.work.WorkInfo.STOP_REASON_TIMEOUT -> "workmanager_timeout"
                androidx.work.WorkInfo.STOP_REASON_DEVICE_STATE -> "device_state"
                androidx.work.WorkInfo.STOP_REASON_CONSTRAINT_BATTERY_NOT_LOW -> "battery_low"
                androidx.work.WorkInfo.STOP_REASON_CONSTRAINT_CHARGING -> "charging_constraint"
                androidx.work.WorkInfo.STOP_REASON_CONSTRAINT_CONNECTIVITY -> "connectivity_lost"
                androidx.work.WorkInfo.STOP_REASON_CONSTRAINT_DEVICE_IDLE -> "device_idle"
                androidx.work.WorkInfo.STOP_REASON_CONSTRAINT_STORAGE_NOT_LOW -> "storage_low"
                androidx.work.WorkInfo.STOP_REASON_QUOTA -> "workmanager_quota"
                androidx.work.WorkInfo.STOP_REASON_BACKGROUND_RESTRICTION -> "background_restriction"
                androidx.work.WorkInfo.STOP_REASON_APP_STANDBY -> "app_standby"
                androidx.work.WorkInfo.STOP_REASON_USER -> "stopped_by_user"
                androidx.work.WorkInfo.STOP_REASON_SYSTEM_PROCESSING -> "system_processing"
                androidx.work.WorkInfo.STOP_REASON_ESTIMATED_APP_LAUNCH_TIME_CHANGED -> "launch_time_changed"
                else -> "stop_reason_$code"
            }
        }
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

        /**
         * Canonical SAFE_DELETE / SANDBOX_PRESSURE cleanup helper shared by normal upload
         * completion and canonical IDENTICAL_REMOTE resolution.
         * Never deletes if sibling files sharing overlapping pieces are incomplete.
         * Releases sandbox storage accounting only after confirmed physical deletion.
         */
        suspend fun performSafeSandboxDelete(
            db: com.example.data.AirMountDatabase,
            torrent: com.example.data.TorrentEntity,
            fileRowId: String,
            fileIndex: Int,
            fileName: String,
            infoHash: String,
            localFile: File,
            remotePath: String,
            autoDeleteEnabled: Boolean,
            opId: String,
            jobId: String
        ): SandboxCleanupOutcome {
            if (!autoDeleteEnabled) {
                return SandboxCleanupOutcome.Deferred
            }
            if (!localFile.exists()) {
                db.torrentFileDao().markUploadedAndDeleted(
                    id = fileRowId,
                    deleted = true,
                    stage = FileLifecycleStage.COMPLETED.name,
                    remotePath = remotePath
                )
                return SandboxCleanupOutcome.Deleted(0L)
            }
            val sizeBeforeDelete = localFile.length().coerceAtLeast(0L)
            val allFiles = db.torrentFileDao().getForTorrentSync(torrent.id)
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

            val canDelete = TorrentCloudService.canSafelyDeleteLocalFile(infoHash, fileIndex, unfinishedIndices)
            if (!canDelete) {
                BlackBoxLogger.logFileOp(
                    "DEFER_DELETE_SHARED_PIECE",
                    localFile.absolutePath,
                    "retained in LOCAL_DELETE_PENDING",
                    operationId = opId
                )
                return SandboxCleanupOutcome.Deferred
            }

            TorrentCloudService.prepareHandleForLocalDelete(infoHash, fileIndex)
            val deleted = runCatching { localFile.delete() }.getOrDefault(false)
            val confirmedGone = deleted || !localFile.exists()
            if (!confirmedGone) {
                return SandboxCleanupOutcome.Failed("Local file delete returned false for $fileName")
            }

            if (torrent.saveDir.isNotBlank()) {
                TorrentCloudService.pruneEmptySubfoldersStatic(localFile, File(torrent.saveDir))
            }
            // Persist COMPLETED ONLY after confirming local file is physically gone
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
                detail = "deleted verified local copy $fileName",
                jobId = jobId,
                fileId = fileRowId
            )
            return SandboxCleanupOutcome.Deleted(sizeBeforeDelete)
        }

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
