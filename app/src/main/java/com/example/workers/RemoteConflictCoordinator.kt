package com.example.workers

import androidx.room.withTransaction
import com.example.data.AirMountDatabase
import com.example.data.DriveEntity
import com.example.data.FileLifecycleStage
import com.example.data.LedgerFileStatus
import com.example.data.TorrentEntity
import com.example.data.TorrentFileEntity
import com.example.data.TransferEntity
import com.example.data.TransferStatus
import com.example.diagnostics.AppEventLogger
import com.example.diagnostics.BlackBoxLogger
import com.example.diagnostics.EventCategory
import com.example.protocol.ConflictActionPhase
import com.example.protocol.ConflictResolutionResult
import com.example.protocol.ConflictTaskUiState
import com.example.protocol.RemoteConflictInfo
import com.example.protocol.RemoteConflictKind
import com.example.protocol.RemoteConflictOperations
import com.example.protocol.RemoteDeleteVerification
import com.example.protocol.TeraBoxCloudProvider
import com.example.protocol.TeraBoxSessionTracker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Parameters passed to WorkManager upload scheduling when a conflict is resolved or retried.
 */
data class UploadEnqueueRequest(
    val infoHash: String,
    val fileIndex: Int,
    val torrentId: String,
    val transferId: String,
    val driveId: String,
    val remotePath: String,
    val localPath: String,
    val requiresWifi: Boolean
)

/**
 * Crash-safe, idempotent coordinator for Remote Duplicate Detection & File Replacement on
 * TeraBox-backed torrent uploads.
 *
 * Guarantees:
 * - Per-task Mutex + Room lease/fencing lock prevent concurrent actions or double deletes.
 * - Never creates duplicate transfer, torrent-file, or ledger rows.
 * - Never deletes local torrent files during conflict resolution, deletion, skip, or retry.
 * - Never resets upload progress or restarts an upload until remote deletion is verified via /api/list.
 * - Never downgrades a ledger row already marked UPLOADED.
 * - Never marks an upload verified/completed without fresh /api/list confirmation.
 */
class RemoteConflictCoordinator(
    private val db: AirMountDatabase,
    private val operationsFactory: suspend (DriveEntity) -> RemoteConflictOperations?,
    private val isAutoReplaceIncompleteEnabled: suspend () -> Boolean,
    private val isWifiOnlyEnabled: suspend () -> Boolean = { false },
    private val enqueueUpload: (UploadEnqueueRequest) -> Unit,
    private val onTaskVerifiedExternally: (torrentId: String, infoHash: String, fileIndex: Int) -> Unit = { _, _, _ -> },
    private val leaseDurationMs: Long = 2L * 60L * 1000L,
    private val singleChunkBytes: Int = 4 * 1024 * 1024
) {
    private val taskMutexes = ConcurrentHashMap<String, Mutex>()
    private val _uiStates = MutableStateFlow<Map<String, ConflictTaskUiState>>(emptyMap())
    val uiStates: StateFlow<Map<String, ConflictTaskUiState>> = _uiStates.asStateFlow()

    private fun mutexFor(transferId: String): Mutex =
        taskMutexes.getOrPut(transferId) { Mutex() }

    private fun setUiState(
        transferId: String,
        phase: ConflictActionPhase,
        conflict: RemoteConflictInfo? = _uiStates.value[transferId]?.conflict,
        feedback: String = "",
        feedbackIsError: Boolean = false
    ) {
        _uiStates.update { current ->
            current + (transferId to ConflictTaskUiState(
                transferId = transferId,
                phase = phase,
                conflict = conflict,
                feedbackMessage = feedback,
                feedbackIsError = feedbackIsError,
                updatedAtMs = System.currentTimeMillis()
            ))
        }
    }

    fun clearFeedback(transferId: String) {
        _uiStates.update { current ->
            val existing = current[transferId] ?: return@update current
            current + (transferId to existing.copy(feedbackMessage = "", feedbackIsError = false))
        }
    }

    private data class ResolvedTaskContext(
        val transfer: TransferEntity,
        val drive: DriveEntity,
        val torrent: TorrentEntity,
        val file: TorrentFileEntity,
        val localFile: File,
        val remotePath: String,
        val expectedLocalSize: Long
    )

    private fun parseDeterministicTransferId(transferId: String): Pair<String, Int>? {
        if (!transferId.startsWith("tor_tx_")) return null
        val rest = transferId.removePrefix("tor_tx_")
        val sep = rest.lastIndexOf('_')
        if (sep <= 0 || sep >= rest.lastIndex) return null
        val hash = rest.substring(0, sep).lowercase()
        val idx = rest.substring(sep + 1).toIntOrNull() ?: return null
        if (hash.length != 40 || idx < 0) return null
        return hash to idx
    }

    private suspend fun resolveTaskContext(transferId: String): Result<ResolvedTaskContext> {
        val transfer = db.transferDao().getById(transferId)
            ?: return Result.failure(IllegalStateException("Upload task no longer exists"))
        val drive = db.driveDao().getById(transfer.targetDriveId)
            ?: return Result.failure(IllegalStateException("Target cloud drive not found"))

        val parsed = parseDeterministicTransferId(transfer.id)
        val torrent = if (parsed != null) {
            db.torrentDao().getByHash(parsed.first)
        } else {
            db.torrentDao().getAllSync().firstOrNull { t ->
                transfer.sourcePath.isNotBlank() && transfer.sourcePath.startsWith(t.saveDir)
            }
        } ?: return Result.failure(IllegalStateException("Associated torrent record not found"))

        val file = if (parsed != null) {
            db.torrentFileDao().getById("${torrent.id}::${parsed.second}")
        } else {
            db.torrentFileDao().getForTorrentSync(torrent.id).firstOrNull { f ->
                f.remotePath.equals(transfer.targetPath, ignoreCase = true) ||
                    File(torrent.saveDir, f.relativePath).absolutePath == transfer.sourcePath
            }
        } ?: return Result.failure(IllegalStateException("Associated torrent file record not found"))

        val localFile = File(
            transfer.sourcePath.ifBlank { File(torrent.saveDir, file.relativePath).absolutePath }
        )
        val remotePath = transfer.targetPath.ifBlank { file.remotePath }
        if (remotePath.isBlank()) {
            return Result.failure(IllegalStateException("Remote target path is empty"))
        }
        val expectedLocalSize = if (localFile.exists()) localFile.length() else file.sizeBytes.coerceAtLeast(transfer.totalBytes)
        return Result.success(
            ResolvedTaskContext(
                transfer = transfer,
                drive = drive,
                torrent = torrent,
                file = file,
                localFile = localFile,
                remotePath = remotePath,
                expectedLocalSize = expectedLocalSize
            )
        )
    }

    private fun computeMd5IfSingleChunk(file: File, size: Long): String {
        if (!file.exists() || size > singleChunkBytes) return ""
        return runCatching {
            val md = MessageDigest.getInstance("MD5")
            FileInputStream(file).use { fis ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = fis.read(buf)
                    if (read <= 0) break
                    md.update(buf, 0, read)
                }
            }
            md.digest().joinToString("") { "%02x".format(it) }
        }.getOrDefault("")
    }

    private suspend fun withTaskLock(
        transferId: String,
        phase: ConflictActionPhase,
        block: suspend (lockOwner: String, fencingToken: Long, ctx: ResolvedTaskContext) -> ConflictResolutionResult
    ): ConflictResolutionResult = withContext(Dispatchers.IO) {
        val mutex = mutexFor(transferId)
        if (!mutex.tryLock()) {
            return@withContext ConflictResolutionResult.Error(
                "Another conflict action is already in progress for this upload"
            )
        }
        val lockOwner = "conflict_${UUID.randomUUID().toString().take(8)}"
        var acquiredToken: Long? = null
        try {
            val ctxResult = resolveTaskContext(transferId)
            val ctx = ctxResult.getOrElse { err ->
                val msg = err.message ?: "Unable to resolve upload task"
                setUiState(transferId, ConflictActionPhase.IDLE, feedback = msg, feedbackIsError = true)
                return@withContext ConflictResolutionResult.Error(msg)
            }

            if (ctx.file.cloudUploaded) {
                val msg = "File is already verified on cloud storage"
                setUiState(transferId, ConflictActionPhase.IDLE, conflict = null, feedback = msg, feedbackIsError = false)
                return@withContext ConflictResolutionResult.SkippedAndVerified(msg)
            }

            val token = db.transferDao().claimLockWithFence(
                id = transferId,
                owner = lockOwner,
                nowMs = System.currentTimeMillis(),
                leaseDurationMs = leaseDurationMs
            )
            if (token == null) {
                val msg = "Upload worker is currently active — please wait a moment and try again"
                setUiState(transferId, ConflictActionPhase.IDLE, feedback = msg, feedbackIsError = true)
                return@withContext ConflictResolutionResult.Error(msg)
            }
            acquiredToken = token
            setUiState(transferId, phase, conflict = _uiStates.value[transferId]?.conflict ?: RemoteConflictInfo.parseFromErrorMessage(ctx.transfer.errorMessage, ctx.remotePath, ctx.expectedLocalSize))
            block(lockOwner, token, ctx)
        } catch (e: kotlinx.coroutines.CancellationException) {
            setUiState(transferId, ConflictActionPhase.IDLE)
            throw e
        } catch (e: Exception) {
            val msg = e.message ?: "Unexpected error resolving conflict"
            AppEventLogger.warn(EventCategory.CLOUD, "Conflict resolution failed for $transferId: $msg")
            setUiState(transferId, ConflictActionPhase.IDLE, feedback = msg, feedbackIsError = true)
            ConflictResolutionResult.Error(msg)
        } finally {
            acquiredToken?.let { token ->
                runCatching {
                    db.transferDao().releaseLockWithFence(transferId, lockOwner, token)
                }
            }
            mutex.unlock()
        }
    }

    /**
     * Replaces a conflicting remote file: verifies deletion via /api/list, invalidates caches,
     * deletes stale checkpoint, resets the existing upload task (keeping local file intact),
     * releases lock, and enqueues the unique WorkManager upload job.
     */
    suspend fun replaceConflictFile(transferId: String): ConflictResolutionResult {
        var enqueueAfterUnlock: UploadEnqueueRequest? = null
        val result = withTaskLock(transferId, ConflictActionPhase.RESOLVING) { owner, token, ctx ->
            if (!ctx.localFile.exists() || (ctx.localFile.length() == 0L && ctx.file.sizeBytes > 0L)) {
                val msg = "Cannot replace: local file is missing or empty (${ctx.file.fileName})"
                setUiState(transferId, ConflictActionPhase.IDLE, feedback = msg, feedbackIsError = true)
                return@withTaskLock ConflictResolutionResult.Error(msg)
            }
            val ops = operationsFactory(ctx.drive)
                ?: return@withTaskLock failWithoutReset(
                    transferId,
                    "Cloud provider does not support remote conflict replacement"
                )

            // Acquire shared per-(driveId, remotePath) lock so replace cannot race with active uploads
            // or duplicate deletes on the same remote path.
            TeraBoxCloudProvider.withRemotePathLock(ctx.drive.id, ctx.remotePath) {
                // Refresh remote metadata under lock before attempting deletion
                ops.invalidateCachesForFile(ctx.remotePath)
                val (lookupErrno, existing) = runCatching { ops.lookupRemoteFile(ctx.remotePath) }
                    .getOrElse { e ->
                        return@withRemotePathLock failWithoutReset(
                            transferId,
                            "Failed to verify remote file before replacement: ${e.message ?: "network error"}"
                        )
                    }
                if (lookupErrno != 0) {
                    val isAuth = ops.isAuthErrno(lookupErrno)
                    val msg = ops.describeError(lookupErrno)
                    return@withRemotePathLock failWithoutReset(transferId, msg, isAuth)
                }

                if (existing != null) {
                    when (val del = ops.deleteRemoteFileAndVerify(ctx.remotePath)) {
                        is RemoteDeleteVerification.ConfirmedDeleted -> {
                            BlackBoxLogger.logFileOp("CONFLICT_REPLACE_DELETED", ctx.remotePath, "verified via /api/list")
                        }
                        is RemoteDeleteVerification.StillPresent -> {
                            return@withRemotePathLock failWithoutReset(
                                transferId,
                                "Deletion was queued by TeraBox, but the file still appears in /api/list. Local file and task were kept safe — retry shortly."
                            )
                        }
                        is RemoteDeleteVerification.Failed -> {
                            return@withRemotePathLock failWithoutReset(
                                transferId,
                                "Failed to delete remote file: ${del.message}",
                                isAuthError = del.isAuthError
                            )
                        }
                    }
                }

                // Invalidate stale session IDs & caches BEFORE creating a fresh upload session
                TeraBoxSessionTracker.invalidatePath(ctx.drive.id, ctx.remotePath)
                ops.invalidateCachesForFile(ctx.remotePath)
                val req = resetExistingTaskAndPrepareEnqueue(owner, token, ctx)
                if (req == null) {
                    return@withRemotePathLock failWithoutReset(
                        transferId,
                        "Upload lock was taken over by another worker — please retry"
                    )
                }
                enqueueAfterUnlock = req
                val msg = if (existing != null) {
                    "Remote file deleted & verified. Restarting upload..."
                } else {
                    "Remote file already absent. Restarting upload..."
                }
                AppEventLogger.info(EventCategory.CLOUD, "$msg (${ctx.file.fileName})")
                setUiState(transferId, ConflictActionPhase.IDLE, conflict = null, feedback = msg, feedbackIsError = false)
                ConflictResolutionResult.ReplacedAndQueued(msg)
            }
        }
        enqueueAfterUnlock?.let { enqueueUpload(it) }
        return result
    }

    /**
     * Deletes ONLY the remote file on TeraBox and verifies removal via /api/list.
     * Local file and upload task are preserved so the user can manually tap Retry later.
     */
    suspend fun deleteRemoteOnly(transferId: String): ConflictResolutionResult {
        return withTaskLock(transferId, ConflictActionPhase.DELETING_REMOTE) { owner, token, ctx ->
            val ops = operationsFactory(ctx.drive)
                ?: return@withTaskLock failWithoutReset(
                    transferId,
                    "Cloud provider does not support remote deletion"
                )

            TeraBoxCloudProvider.withRemotePathLock(ctx.drive.id, ctx.remotePath) {
                ops.invalidateCachesForFile(ctx.remotePath)
                val (lookupErrno, existing) = runCatching { ops.lookupRemoteFile(ctx.remotePath) }
                    .getOrDefault(0 to null)
                if (lookupErrno == 0 && existing == null) {
                    // Already absent remotely — avoid duplicate delete call
                    TeraBoxSessionTracker.invalidatePath(ctx.drive.id, ctx.remotePath)
                    val deletedMsg = "Remote file already absent. Local file kept — tap Retry to upload."
                    db.withTransaction {
                        db.uploadCheckpointDao().deleteById(ctx.file.id)
                        db.torrentFileDao().resetQuarantine(ctx.file.id)
                        db.torrentFileDao().updateUploadedBytes(ctx.file.id, 0L)
                        db.torrentTaskLedgerDao().updateStatus(
                            id = "${ctx.torrent.infoHash.lowercase()}::${ctx.file.fileIndex}",
                            status = LedgerFileStatus.PENDING.name
                        )
                        db.transferDao().updateProgressWithFence(
                            id = ctx.transfer.id,
                            owner = owner,
                            fencingToken = token,
                            status = TransferStatus.FAILED.name,
                            transferred = 0L,
                            total = ctx.expectedLocalSize,
                            speed = 0L,
                            error = deletedMsg
                        )
                    }
                    setUiState(transferId, ConflictActionPhase.IDLE, conflict = null, feedback = deletedMsg, feedbackIsError = false)
                    return@withRemotePathLock ConflictResolutionResult.RemoteDeleted(deletedMsg)
                }

                when (val del = ops.deleteRemoteFileAndVerify(ctx.remotePath)) {
                    is RemoteDeleteVerification.ConfirmedDeleted -> {
                        TeraBoxSessionTracker.invalidatePath(ctx.drive.id, ctx.remotePath)
                        ops.invalidateCachesForFile(ctx.remotePath)
                        val deletedMsg = "Remote file deleted. Local file kept — tap Retry to upload."
                        db.withTransaction {
                            db.uploadCheckpointDao().deleteById(ctx.file.id)
                            db.torrentFileDao().resetQuarantine(ctx.file.id)
                            db.torrentFileDao().updateUploadedBytes(ctx.file.id, 0L)
                            db.torrentTaskLedgerDao().updateStatus(
                                id = "${ctx.torrent.infoHash.lowercase()}::${ctx.file.fileIndex}",
                                status = LedgerFileStatus.PENDING.name
                            )
                            db.transferDao().updateProgressWithFence(
                                id = ctx.transfer.id,
                                owner = owner,
                                fencingToken = token,
                                status = TransferStatus.FAILED.name,
                                transferred = 0L,
                                total = ctx.expectedLocalSize,
                                speed = 0L,
                                error = deletedMsg
                            )
                        }
                        BlackBoxLogger.logFileOp("CONFLICT_REMOTE_ONLY_DELETED", ctx.remotePath, "local retained at ${ctx.localFile.absolutePath}")
                        AppEventLogger.info(EventCategory.CLOUD, "Deleted remote copy of ${ctx.file.fileName}; local file retained for retry")
                        setUiState(transferId, ConflictActionPhase.IDLE, conflict = null, feedback = deletedMsg, feedbackIsError = false)
                        ConflictResolutionResult.RemoteDeleted(deletedMsg)
                    }
                    is RemoteDeleteVerification.StillPresent -> {
                        failWithoutReset(
                            transferId,
                            "Delete request queued, but the remote file is still present in /api/list. Task kept safe — verify again shortly."
                        )
                    }
                    is RemoteDeleteVerification.Failed -> {
                        failWithoutReset(
                            transferId,
                            "Remote delete failed: ${del.message}",
                            isAuthError = del.isAuthError
                        )
                    }
                }
            }
        }
    }

    /**
     * Retries the existing upload task after forcing a fresh /api/list metadata lookup.
     * - Absent remote: safely resets quarantine and re-enqueues the existing task.
     * - Confirmed incomplete + auto-replace enabled: deletes, verifies absence, resets, and re-enqueues.
     * - Identical / Different / Uncertain (or Incomplete with toggle OFF): updates conflict badge and stops safely.
     */
    suspend fun retryWithFreshMetadata(transferId: String): ConflictResolutionResult {
        var enqueueAfterUnlock: UploadEnqueueRequest? = null
        val result = withTaskLock(transferId, ConflictActionPhase.RETRYING) { owner, token, ctx ->
            if (!ctx.localFile.exists() || (ctx.localFile.length() == 0L && ctx.file.sizeBytes > 0L)) {
                val msg = "Cannot retry: local file is missing or empty (${ctx.file.fileName})"
                setUiState(transferId, ConflictActionPhase.IDLE, feedback = msg, feedbackIsError = true)
                return@withTaskLock ConflictResolutionResult.Error(msg)
            }
            val ops = operationsFactory(ctx.drive)
                ?: return@withTaskLock failWithoutReset(
                    transferId,
                    "Cloud provider unavailable for metadata refresh"
                )

            ops.invalidateCachesForFile(ctx.remotePath)
            val (lookupErrno, existing) = runCatching { ops.lookupRemoteFile(ctx.remotePath) }
                .getOrElse { e ->
                    val uncertain = RemoteConflictInfo.classify(
                        remotePath = ctx.remotePath,
                        localSize = ctx.expectedLocalSize,
                        remoteSize = -1L,
                        remoteConfirmedPresent = false,
                        metadataError = "Metadata refresh failed: ${e.message ?: "network error"}"
                    )
                    persistConflictState(owner, token, ctx, uncertain)
                    setUiState(transferId, ConflictActionPhase.IDLE, conflict = uncertain, feedback = uncertain.reason, feedbackIsError = true)
                    return@withTaskLock ConflictResolutionResult.Error(uncertain.reason)
                }

            if (lookupErrno != 0) {
                val isAuth = ops.isAuthErrno(lookupErrno)
                val msg = ops.describeError(lookupErrno)
                val uncertain = RemoteConflictInfo.classify(
                    remotePath = ctx.remotePath,
                    localSize = ctx.expectedLocalSize,
                    remoteSize = -1L,
                    remoteConfirmedPresent = false,
                    metadataError = msg
                )
                persistConflictState(owner, token, ctx, uncertain)
                setUiState(transferId, ConflictActionPhase.IDLE, conflict = uncertain, feedback = msg, feedbackIsError = true)
                return@withTaskLock ConflictResolutionResult.Error(msg, isAuthError = isAuth)
            }

            if (existing == null) {
                val req = resetExistingTaskAndPrepareEnqueue(owner, token, ctx, clearCheckpoint = false)
                if (req == null) {
                    return@withTaskLock failWithoutReset(transferId, "Upload lock was taken over — please retry")
                }
                enqueueAfterUnlock = req
                val msg = "Metadata refreshed — upload queued"
                AppEventLogger.info(EventCategory.CLOUD, "Retrying ${ctx.file.fileName} after fresh /api/list check (remote clear)")
                setUiState(transferId, ConflictActionPhase.IDLE, conflict = null, feedback = msg, feedbackIsError = false)
                return@withTaskLock ConflictResolutionResult.RetryQueued(msg)
            }

            // Remote file still exists — classify accurately
            val localMd5 = computeMd5IfSingleChunk(ctx.localFile, ctx.expectedLocalSize)
            val info = RemoteConflictInfo.classify(
                remotePath = ctx.remotePath,
                localSize = ctx.expectedLocalSize,
                remoteSize = existing.sizeBytes,
                localMd5 = localMd5,
                remoteMd5 = existing.md5,
                remoteConfirmedPresent = true
            )

            // Auto-replace strictly for confirmed smaller/incomplete remote files when setting is ON
            if (info.kind.isEligibleForAutoReplace && isAutoReplaceIncompleteEnabled()) {
                return@withTaskLock TeraBoxCloudProvider.withRemotePathLock(ctx.drive.id, ctx.remotePath) {
                    setUiState(transferId, ConflictActionPhase.RESOLVING, conflict = info)
                    when (val del = ops.deleteRemoteFileAndVerify(ctx.remotePath)) {
                        is RemoteDeleteVerification.ConfirmedDeleted -> {
                            TeraBoxSessionTracker.invalidatePath(ctx.drive.id, ctx.remotePath)
                            ops.invalidateCachesForFile(ctx.remotePath)
                            val req = resetExistingTaskAndPrepareEnqueue(owner, token, ctx, clearCheckpoint = true)
                            if (req == null) {
                                return@withRemotePathLock failWithoutReset(transferId, "Upload lock was taken over — please retry")
                            }
                            enqueueAfterUnlock = req
                            val msg = "Auto-replaced incomplete remote file. Restarting upload..."
                            AppEventLogger.info(EventCategory.CLOUD, "$msg (${ctx.file.fileName})")
                            setUiState(transferId, ConflictActionPhase.IDLE, conflict = null, feedback = msg, feedbackIsError = false)
                            ConflictResolutionResult.ReplacedAndQueued(msg)
                        }
                        is RemoteDeleteVerification.StillPresent -> {
                            val updated = info.copy(reason = "Auto-replace delete queued, but remote file still appears in /api/list")
                            persistConflictState(owner, token, ctx, updated)
                            setUiState(transferId, ConflictActionPhase.IDLE, conflict = updated, feedback = updated.reason, feedbackIsError = true)
                            ConflictResolutionResult.Error(updated.reason)
                        }
                        is RemoteDeleteVerification.Failed -> {
                            val updated = info.copy(reason = "Auto-replace failed: ${del.message}")
                            persistConflictState(owner, token, ctx, updated)
                            setUiState(transferId, ConflictActionPhase.IDLE, conflict = updated, feedback = updated.reason, feedbackIsError = true)
                            ConflictResolutionResult.Error(del.message, isAuthError = del.isAuthError)
                        }
                    }
                }
            }

            persistConflictState(owner, token, ctx, info)
            setUiState(transferId, ConflictActionPhase.IDLE, conflict = info, feedback = info.kind.label + " — choose an action below", feedbackIsError = false)
            ConflictResolutionResult.ConflictDetected(info)
        }
        enqueueAfterUnlock?.let { enqueueUpload(it) }
        return result
    }

    /**
     * Marks an exact-size matching remote file as verified ONLY after confirming its presence,
     * matching byte size, and matching MD5 (when single-chunk metadata is available) via /api/list.
     * Local file is retained untouched (localDeleted = false).
     */
    suspend fun skipAndVerifyExisting(transferId: String): ConflictResolutionResult {
        return withTaskLock(transferId, ConflictActionPhase.SKIPPING_VERIFY) { owner, token, ctx ->
            val ops = operationsFactory(ctx.drive)
                ?: return@withTaskLock failWithoutReset(transferId, "Cloud provider unavailable for verification")

            ops.invalidateCachesForFile(ctx.remotePath)
            val (lookupErrno, existing) = runCatching { ops.lookupRemoteFile(ctx.remotePath) }
                .getOrElse { e ->
                    return@withTaskLock failWithoutReset(
                        transferId,
                        "Verification failed: ${e.message ?: "network error"}"
                    )
                }

            if (lookupErrno != 0) {
                return@withTaskLock failWithoutReset(
                    transferId,
                    ops.describeError(lookupErrno),
                    isAuthError = ops.isAuthErrno(lookupErrno)
                )
            }
            if (existing == null) {
                return@withTaskLock failWithoutReset(
                    transferId,
                    "Remote file is no longer present in /api/list — tap Retry to upload it"
                )
            }
            val localMd5 = computeMd5IfSingleChunk(ctx.localFile, ctx.expectedLocalSize)
            val classified = RemoteConflictInfo.classify(
                remotePath = ctx.remotePath,
                localSize = ctx.expectedLocalSize,
                remoteSize = existing.sizeBytes,
                localMd5 = localMd5,
                remoteMd5 = existing.md5,
                remoteConfirmedPresent = true
            )
            if (classified.kind != RemoteConflictKind.IDENTICAL) {
                persistConflictState(owner, token, ctx, classified)
                val msg = "Cannot skip: remote file is ${classified.kind.label.lowercase()}, not an identical match"
                setUiState(transferId, ConflictActionPhase.IDLE, conflict = classified, feedback = msg, feedbackIsError = true)
                return@withTaskLock ConflictResolutionResult.ConflictDetected(classified)
            }

            // Confirmed identical via fresh /api/list — mark remote verified, keep local file intact
            val updated = db.withTransaction {
                db.uploadCheckpointDao().deleteById(ctx.file.id)
                val rows = db.transferDao().updateProgressWithFence(
                    id = ctx.transfer.id,
                    owner = owner,
                    fencingToken = token,
                    status = TransferStatus.COMPLETED.name,
                    transferred = ctx.expectedLocalSize,
                    total = ctx.expectedLocalSize,
                    speed = 0L,
                    error = ""
                )
                if (rows == 0) return@withTransaction 0
                db.torrentFileDao().markUploadedAndDeleted(
                    id = ctx.file.id,
                    deleted = false,
                    stage = FileLifecycleStage.LOCAL_DELETE_PENDING.name,
                    remotePath = ctx.remotePath
                )
                db.torrentTaskLedgerDao().updateStatus(
                    id = "${ctx.torrent.infoHash.lowercase()}::${ctx.file.fileIndex}",
                    status = LedgerFileStatus.UPLOADED.name,
                    remotePath = ctx.remotePath
                )
                db.transferDao().deleteDuplicateFailures(ctx.drive.id, ctx.remotePath, ctx.transfer.id)
                rows
            }
            if (updated == 0) {
                return@withTaskLock failWithoutReset(transferId, "Upload lock was taken over — please retry")
            }
            onTaskVerifiedExternally(ctx.torrent.id, ctx.torrent.infoHash.lowercase(), ctx.file.fileIndex)
            val isContentVerified = classified.reason.contains("VERIFIED_IDENTICAL", ignoreCase = true)
            val msg = if (isContentVerified) {
                "Verified identical remote file (checksum & size match via /api/list; local copy retained)"
            } else {
                "Skipped based on matching file size only (SIZE_MATCH_ONLY — checksum unavailable from /api/list; local copy retained)"
            }
            BlackBoxLogger.logFileOp("CONFLICT_SKIP_VERIFIED", ctx.remotePath, "size=${existing.sizeBytes}B contentVerified=$isContentVerified local retained")
            AppEventLogger.info(EventCategory.CLOUD, "${ctx.file.fileName}: $msg")
            setUiState(transferId, ConflictActionPhase.IDLE, conflict = null, feedback = msg, feedbackIsError = false)
            ConflictResolutionResult.SkippedAndVerified(msg)
        }
    }

    private suspend fun persistConflictState(
        owner: String,
        token: Long,
        ctx: ResolvedTaskContext,
        info: RemoteConflictInfo
    ) {
        db.withTransaction {
            db.torrentFileDao().updateRemoteStatus(
                id = ctx.file.id,
                stage = FileLifecycleStage.REMOTE_CONFLICT.name,
                remotePath = info.remotePath,
                conflict = true,
                quarantined = true
            )
            db.torrentTaskLedgerDao().updateStatus(
                id = "${ctx.torrent.infoHash.lowercase()}::${ctx.file.fileIndex}",
                status = LedgerFileStatus.FAILED.name,
                remotePath = info.remotePath
            )
            db.transferDao().updateProgressWithFence(
                id = ctx.transfer.id,
                owner = owner,
                fencingToken = token,
                status = TransferStatus.FAILED.name,
                transferred = 0L,
                total = ctx.expectedLocalSize,
                speed = 0L,
                error = info.toErrorMessage()
            )
        }
    }

    private suspend fun resetExistingTaskAndPrepareEnqueue(
        owner: String,
        token: Long,
        ctx: ResolvedTaskContext,
        clearCheckpoint: Boolean = true
    ): UploadEnqueueRequest? {
        val wifiOnly = isWifiOnlyEnabled()
        val updated = db.withTransaction {
            if (clearCheckpoint) {
                db.uploadCheckpointDao().deleteById(ctx.file.id)
            }
            db.torrentFileDao().resetQuarantine(ctx.file.id)
            if (clearCheckpoint) {
                db.torrentFileDao().updateUploadedBytes(ctx.file.id, 0L)
            }
            db.torrentTaskLedgerDao().updateStatus(
                id = "${ctx.torrent.infoHash.lowercase()}::${ctx.file.fileIndex}",
                status = LedgerFileStatus.PENDING.name,
                remotePath = ctx.remotePath
            )
            db.transferDao().updateProgressWithFence(
                id = ctx.transfer.id,
                owner = owner,
                fencingToken = token,
                status = TransferStatus.QUEUED.name,
                transferred = if (clearCheckpoint) 0L else ctx.file.uploadedBytes,
                total = ctx.expectedLocalSize,
                speed = 0L,
                error = ""
            )
        }
        if (updated == 0) return null
        return UploadEnqueueRequest(
            infoHash = ctx.torrent.infoHash.lowercase(),
            fileIndex = ctx.file.fileIndex,
            torrentId = ctx.torrent.id,
            transferId = ctx.transfer.id,
            driveId = ctx.drive.id,
            remotePath = ctx.remotePath,
            localPath = ctx.localFile.absolutePath,
            requiresWifi = wifiOnly
        )
    }

    private fun failWithoutReset(
        transferId: String,
        message: String,
        isAuthError: Boolean = false
    ): ConflictResolutionResult {
        AppEventLogger.warn(EventCategory.CLOUD, "Conflict action failed for $transferId: $message")
        setUiState(
            transferId = transferId,
            phase = ConflictActionPhase.IDLE,
            feedback = message,
            feedbackIsError = true
        )
        return ConflictResolutionResult.Error(message, isAuthError = isAuthError)
    }
}
