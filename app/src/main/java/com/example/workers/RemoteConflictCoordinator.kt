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
import com.example.protocol.BulkVerifySummary
import com.example.protocol.ConflictActionPhase
import com.example.protocol.ConflictResolutionResult
import com.example.protocol.ConflictTaskUiState
import com.example.protocol.IdenticalResolveTrigger
import com.example.protocol.IdenticalSourceType
import com.example.protocol.RemoteConflictInfo
import com.example.protocol.RemoteConflictKind
import com.example.protocol.RemoteConflictOperations
import com.example.protocol.RemoteDeleteVerification
import com.example.protocol.RemoteVerificationState
import com.example.protocol.SandboxCleanupOutcome
import com.example.protocol.TeraBoxCloudProvider
import com.example.protocol.TeraBoxSessionTracker
import com.example.protocol.TeraBoxVerification
import com.example.torrent.CompletionNotifier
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
import java.util.concurrent.atomic.AtomicBoolean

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
 * Crash-safe, idempotent coordinator for Remote Duplicate Detection, Automatic Identical
 * Verification, Bulk Resolution & File Replacement on cloud uploads.
 *
 * Guarantees:
 * - Per-task Mutex + Room lease/fencing lock prevent concurrent actions or double deletes.
 * - Never creates duplicate transfer, torrent-file, or ledger rows.
 * - Never deletes Local Vault source files or local files without authoritative verification.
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
    private val singleChunkBytes: Int = 4 * 1024 * 1024,
    private val isAutoVerifyIdenticalEnabled: suspend () -> Boolean = { false },
    private val cleanupSandboxFile: suspend (
        torrent: TorrentEntity,
        file: TorrentFileEntity,
        localFile: File,
        remotePath: String,
        triggerTag: String
    ) -> SandboxCleanupOutcome = { _, _, _, _, _ -> SandboxCleanupOutcome.Deferred },
    private val onSandboxSpaceReclaimed: (Long) -> Unit = {},
    private val onQueueAdvance: (transferId: String, sourceDriveId: String) -> Unit = { _, _ -> }
) {
    private val taskMutexes = ConcurrentHashMap<String, Mutex>()
    private val _uiStates = MutableStateFlow<Map<String, ConflictTaskUiState>>(emptyMap())
    val uiStates: StateFlow<Map<String, ConflictTaskUiState>> = _uiStates.asStateFlow()

    private val bulkRunningFlag = AtomicBoolean(false)
    private val _isBulkVerifying = MutableStateFlow(false)
    val isBulkVerifying: StateFlow<Boolean> = _isBulkVerifying.asStateFlow()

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
        val torrent: TorrentEntity?,
        val file: TorrentFileEntity?,
        val sourceType: IdenticalSourceType,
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

    private fun isLocalVaultTransfer(transfer: TransferEntity): Boolean {
        return transfer.sourceDriveId == AirMountDatabase.DEFAULT_LOCAL_DRIVE_ID ||
            transfer.sourceDriveLabel.contains("Local Vault", ignoreCase = true)
    }

    private suspend fun resolveTaskContext(
        transferId: String,
        sourceOverride: IdenticalSourceType? = null
    ): Result<ResolvedTaskContext> {
        val transfer = db.transferDao().getById(transferId)
            ?: return Result.failure(IllegalStateException("Upload task no longer exists"))
        val drive = db.driveDao().getById(transfer.targetDriveId)
            ?: return Result.failure(IllegalStateException("Target cloud drive not found"))

        val parsed = parseDeterministicTransferId(transfer.id)
        val isExplicitNonTorrent = isLocalVaultTransfer(transfer) ||
            (transfer.sourceDriveId != "torrent_sandbox" && parsed == null)

        val torrent = if (parsed != null) {
            db.torrentDao().getByHash(parsed.first)
        } else if (!isLocalVaultTransfer(transfer)) {
            db.torrentDao().getAllSync().firstOrNull { t ->
                transfer.sourcePath.isNotBlank() &&
                    t.saveDir.isNotBlank() &&
                    transfer.sourcePath.startsWith(t.saveDir)
            }
        } else {
            null
        }

        val file = if (torrent != null) {
            if (parsed != null) {
                db.torrentFileDao().getById("${torrent.id}::${parsed.second}")
            } else {
                db.torrentFileDao().getForTorrentSync(torrent.id).firstOrNull { f ->
                    (transfer.targetPath.isNotBlank() && f.remotePath.equals(transfer.targetPath, ignoreCase = true)) ||
                        File(torrent.saveDir, f.relativePath).absolutePath == transfer.sourcePath
                }
            }
        } else {
            null
        }

        val sourceType = sourceOverride ?: when {
            torrent != null && file != null -> IdenticalSourceType.TORRENT_SANDBOX
            isLocalVaultTransfer(transfer) -> IdenticalSourceType.LOCAL_VAULT
            isExplicitNonTorrent -> IdenticalSourceType.OTHER_SOURCE
            else -> IdenticalSourceType.OTHER_SOURCE
        }

        if (sourceType == IdenticalSourceType.TORRENT_SANDBOX && (torrent == null || file == null)) {
            return Result.failure(
                IllegalStateException(
                    if (torrent == null) "Associated torrent record not found"
                    else "Associated torrent file record not found"
                )
            )
        }

        val localFile = File(
            transfer.sourcePath.ifBlank {
                if (torrent != null && file != null) File(torrent.saveDir, file.relativePath).absolutePath else ""
            }
        )
        val remotePath = transfer.targetPath.ifBlank { file?.remotePath.orEmpty() }
        if (remotePath.isBlank()) {
            return Result.failure(IllegalStateException("Remote target path is empty"))
        }
        val expectedLocalSize = when {
            localFile.path.isNotBlank() && localFile.exists() -> localFile.length()
            file != null -> file.sizeBytes.coerceAtLeast(transfer.totalBytes)
            else -> transfer.totalBytes.coerceAtLeast(0L)
        }
        return Result.success(
            ResolvedTaskContext(
                transfer = transfer,
                drive = drive,
                torrent = torrent,
                file = file,
                sourceType = sourceType,
                localFile = localFile,
                remotePath = remotePath,
                expectedLocalSize = expectedLocalSize
            )
        )
    }

    private fun computeMd5IfSingleChunk(file: File, size: Long): String {
        if (file.path.isBlank() || !file.exists() || !file.isFile || size > singleChunkBytes) return ""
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
        sourceOverride: IdenticalSourceType? = null,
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
            val ctxResult = resolveTaskContext(transferId, sourceOverride)
            val ctx = ctxResult.getOrElse { err ->
                val msg = err.message ?: "Unable to resolve upload task"
                setUiState(transferId, ConflictActionPhase.IDLE, feedback = msg, feedbackIsError = true)
                return@withContext ConflictResolutionResult.Error(msg)
            }

            if (ctx.file?.cloudUploaded == true || ctx.transfer.statusEnum == TransferStatus.COMPLETED) {
                val msg = "File is already verified on cloud storage"
                setUiState(transferId, ConflictActionPhase.IDLE, conflict = null, feedback = msg, feedbackIsError = false)
                return@withContext ConflictResolutionResult.SkippedAndVerified(
                    message = msg,
                    sourceType = ctx.sourceType.tag,
                    alreadyCompleted = true
                )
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
            setUiState(
                transferId,
                phase,
                conflict = _uiStates.value[transferId]?.conflict
                    ?: RemoteConflictInfo.parseFromErrorMessage(ctx.transfer.errorMessage, ctx.remotePath, ctx.expectedLocalSize)
            )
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
            val file = ctx.file
            val hasLocalFile = ctx.localFile.path.isNotBlank() && ctx.localFile.exists()
            if (file != null && (!hasLocalFile || (ctx.localFile.length() == 0L && file.sizeBytes > 0L))) {
                val msg = "Cannot replace: local file is missing or empty (${file.fileName})"
                setUiState(transferId, ConflictActionPhase.IDLE, feedback = msg, feedbackIsError = true)
                return@withTaskLock ConflictResolutionResult.Error(msg)
            }
            val ops = operationsFactory(ctx.drive)
                ?: return@withTaskLock failWithoutReset(
                    transferId,
                    "Cloud provider does not support remote conflict replacement"
                )

            TeraBoxCloudProvider.withRemotePathLock(ctx.drive.id, ctx.remotePath) {
                ops.invalidateCachesForFile(ctx.remotePath)
                val (lookupErrno, existing) = runCatching { ops.lookupRemoteFile(ctx.remotePath) }
                    .getOrElse { e ->
                        return@withRemotePathLock failWithoutReset(
                            transferId,
                            "Failed to verify remote file before replacement: ${e.message ?: "network error"}"
                        )
                    }
                if (lookupErrno != 0 && lookupErrno != -9) {
                    val isAuth = ops.isAuthErrno(lookupErrno)
                    val msg = ops.describeError(lookupErrno)
                    return@withRemotePathLock failWithoutReset(transferId, msg, isAuth)
                }

                if (lookupErrno == 0 && existing != null) {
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

                TeraBoxSessionTracker.invalidatePath(ctx.drive.id, ctx.remotePath)
                ops.invalidateCachesForFile(ctx.remotePath)
                if (ctx.torrent != null && file != null) {
                    val req = resetExistingTaskAndPrepareEnqueue(owner, token, ctx)
                    if (req == null) {
                        return@withRemotePathLock failWithoutReset(
                            transferId,
                            "Upload lock was taken over by another worker — please retry"
                        )
                    }
                    enqueueAfterUnlock = req
                } else {
                    val updated = db.transferDao().updateProgressWithFence(
                        id = ctx.transfer.id,
                        owner = owner,
                        fencingToken = token,
                        status = TransferStatus.QUEUED.name,
                        transferred = 0L,
                        total = ctx.expectedLocalSize,
                        speed = 0L,
                        error = ""
                    )
                    if (updated == 0) {
                        return@withRemotePathLock failWithoutReset(
                            transferId,
                            "Upload lock was taken over by another worker — please retry"
                        )
                    }
                }
                val msg = if (existing != null && lookupErrno == 0) {
                    "Remote file deleted & verified. Restarting upload..."
                } else {
                    "Remote file/folder absent — queued cleanly for upload."
                }
                AppEventLogger.info(EventCategory.CLOUD, "$msg (${file?.fileName ?: ctx.transfer.fileName})")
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
            val torrent = ctx.torrent
            val file = ctx.file
            val ops = operationsFactory(ctx.drive)
                ?: return@withTaskLock failWithoutReset(
                    transferId,
                    "Cloud provider does not support remote deletion"
                )

            TeraBoxCloudProvider.withRemotePathLock(ctx.drive.id, ctx.remotePath) {
                ops.invalidateCachesForFile(ctx.remotePath)
                val (lookupErrno, existing) = runCatching { ops.lookupRemoteFile(ctx.remotePath) }
                    .getOrDefault(0 to null)
                if ((lookupErrno == 0 && existing == null) || lookupErrno == -9) {
                    TeraBoxSessionTracker.invalidatePath(ctx.drive.id, ctx.remotePath)
                    val deletedMsg = "Remote file/folder already absent. Local file kept — tap Retry to upload."
                    db.withTransaction {
                        if (torrent != null && file != null) {
                            db.uploadCheckpointDao().deleteById(file.id)
                            db.torrentFileDao().resetQuarantine(file.id)
                            db.torrentFileDao().updateUploadedBytes(file.id, 0L)
                            db.torrentTaskLedgerDao().updateStatus(
                                id = "${torrent.infoHash.lowercase()}::${file.fileIndex}",
                                status = LedgerFileStatus.PENDING.name
                            )
                        }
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
                            if (torrent != null && file != null) {
                                db.uploadCheckpointDao().deleteById(file.id)
                                db.torrentFileDao().resetQuarantine(file.id)
                                db.torrentFileDao().updateUploadedBytes(file.id, 0L)
                                db.torrentTaskLedgerDao().updateStatus(
                                    id = "${torrent.infoHash.lowercase()}::${file.fileIndex}",
                                    status = LedgerFileStatus.PENDING.name
                                )
                            }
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
                        AppEventLogger.info(EventCategory.CLOUD, "Deleted remote copy of ${file?.fileName ?: ctx.transfer.fileName}; local file retained for retry")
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
     * - Authoritatively verified identical + auto-verify enabled: invokes canonical [resolveIdenticalRemote].
     * - Identical (toggle OFF / SIZE_MATCH_ONLY) / Different / Uncertain: updates conflict badge and stops safely.
     */
    suspend fun retryWithFreshMetadata(transferId: String): ConflictResolutionResult {
        var enqueueAfterUnlock: UploadEnqueueRequest? = null
        val result = withTaskLock(transferId, ConflictActionPhase.RETRYING) { owner, token, ctx ->
            val file = ctx.file
                ?: return@withTaskLock failWithoutReset(
                    transferId,
                    "Metadata retry is only supported for torrent sandbox upload tasks"
                )
            if (!ctx.localFile.exists() || (ctx.localFile.length() == 0L && file.sizeBytes > 0L)) {
                val msg = "Cannot retry: local file is missing or empty (${file.fileName})"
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

            if (lookupErrno != 0 && lookupErrno != -9) {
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

            if (lookupErrno == -9 || existing == null) {
                val req = resetExistingTaskAndPrepareEnqueue(owner, token, ctx, clearCheckpoint = false)
                if (req == null) {
                    return@withTaskLock failWithoutReset(transferId, "Upload lock was taken over — please retry")
                }
                enqueueAfterUnlock = req
                val msg = "Metadata refreshed — upload queued"
                AppEventLogger.info(EventCategory.CLOUD, "Retrying ${file.fileName} after fresh /api/list check (remote clear)")
                setUiState(transferId, ConflictActionPhase.IDLE, conflict = null, feedback = msg, feedbackIsError = false)
                return@withTaskLock ConflictResolutionResult.RetryQueued(msg)
            }

            val localMd5 = computeMd5IfSingleChunk(ctx.localFile, ctx.expectedLocalSize)
            val info = RemoteConflictInfo.classify(
                remotePath = ctx.remotePath,
                localSize = ctx.expectedLocalSize,
                remoteSize = existing.sizeBytes,
                localMd5 = localMd5,
                remoteMd5 = existing.md5,
                remoteConfirmedPresent = true
            )

            // Auto-resolve ONLY when authoritatively verified identical AND auto-verify toggle is ON
            if (info.isAuthoritativelyVerifiedIdentical && isAutoVerifyIdenticalEnabled()) {
                return@withTaskLock resolveIdenticalRemote(
                    transferId = transferId,
                    source = ctx.sourceType,
                    trigger = IdenticalResolveTrigger.AUTO_RETRY,
                    preVerifiedInfo = info,
                    alreadyHeldLockOwner = owner,
                    alreadyHeldFencingToken = token
                )
            }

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
                            AppEventLogger.info(EventCategory.CLOUD, "$msg (${file.fileName})")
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
     * Canonical resolution path for IDENTICAL_REMOTE files used by:
     * - Pre-upload automatic verification ([IdenticalResolveTrigger.AUTO_PRE_UPLOAD])
     * - Commit-time errno=-8 automatic verification ([IdenticalResolveTrigger.AUTO_COMMIT_CONFLICT])
     * - Retry metadata refresh automatic verification ([IdenticalResolveTrigger.AUTO_RETRY])
     * - Manual Skip & Verify button ([IdenticalResolveTrigger.MANUAL])
     * - Bulk Verify All Identical button ([IdenticalResolveTrigger.BULK])
     *
     * Handles both Torrent Sandbox tasks (transactional Room ledger update + safe sandbox cleanup)
     * and Local Vault / non-torrent tasks (completes transfer record WITHOUT deleting source files).
     */
    suspend fun resolveIdenticalRemote(
        transferId: String,
        source: IdenticalSourceType? = null,
        trigger: IdenticalResolveTrigger = IdenticalResolveTrigger.MANUAL,
        preVerifiedInfo: RemoteConflictInfo? = null,
        alreadyHeldLockOwner: String? = null,
        alreadyHeldFencingToken: Long? = null
    ): ConflictResolutionResult {
        val execute: suspend (String, Long, ResolvedTaskContext) -> ConflictResolutionResult =
            execute@{ owner, token, ctx ->
                val isAutoOrBulk = trigger != IdenticalResolveTrigger.MANUAL
                val startEvent = if (isAutoOrBulk) "IDENTICAL_REMOTE_AUTO_VERIFY_STARTED" else "IDENTICAL_REMOTE_MANUAL_VERIFY"
                AppEventLogger.info(
                    EventCategory.REMOTE_VERIFY,
                    "$startEvent taskId=$transferId source=${ctx.sourceType.tag} trigger=${trigger.tag} path=${ctx.remotePath}"
                )

                val ops = operationsFactory(ctx.drive)
                    ?: return@execute failWithoutReset(transferId, "Cloud provider unavailable for verification")

                TeraBoxCloudProvider.withRemotePathLock(ctx.drive.id, ctx.remotePath) {
                    // Re-check task eligibility right before verification and finalization
                    val freshTransfer = db.transferDao().getById(transferId)
                    val freshFile = ctx.file?.let { db.torrentFileDao().getById(it.id) }
                    if (freshTransfer?.statusEnum == TransferStatus.COMPLETED || freshFile?.cloudUploaded == true) {
                        val msg = "File is already verified on cloud storage"
                        setUiState(transferId, ConflictActionPhase.IDLE, conflict = null, feedback = msg, feedbackIsError = false)
                        return@withRemotePathLock ConflictResolutionResult.SkippedAndVerified(
                            message = msg,
                            sourceType = ctx.sourceType.tag,
                            verificationState = RemoteVerificationState.VERIFIED_IDENTICAL.name,
                            alreadyCompleted = true
                        )
                    }

                    ops.invalidateCachesForFile(ctx.remotePath)
                    val (lookupErrno, existing) = runCatching { ops.lookupRemoteFile(ctx.remotePath) }
                        .getOrElse { e ->
                            val msg = "Verification failed: ${e.message ?: "network error"}"
                            AppEventLogger.warn(
                                EventCategory.REMOTE_VERIFY,
                                "IDENTICAL_REMOTE_VERIFICATION_REJECTED taskId=$transferId source=${ctx.sourceType.tag} trigger=${trigger.tag} reason=lookup_exception detail=$msg"
                            )
                            return@withRemotePathLock failWithoutReset(transferId, msg)
                        }

                    if (lookupErrno == -9) {
                        val msg = "Parent folder does not exist yet on TeraBox (safe to upload) — tap Retry to create folder and upload."
                        AppEventLogger.info(
                            EventCategory.REMOTE_VERIFY,
                            "IDENTICAL_REMOTE_FOLDER_MISSING taskId=$transferId source=${ctx.sourceType.tag} trigger=${trigger.tag} errno=-9"
                        )
                        return@withRemotePathLock failWithoutReset(transferId, msg)
                    }
                    if (lookupErrno != 0) {
                        val msg = ops.describeError(lookupErrno)
                        AppEventLogger.warn(
                            EventCategory.REMOTE_VERIFY,
                            "IDENTICAL_REMOTE_VERIFICATION_REJECTED taskId=$transferId source=${ctx.sourceType.tag} trigger=${trigger.tag} reason=lookup_errno_$lookupErrno"
                        )
                        return@withRemotePathLock failWithoutReset(
                            transferId,
                            msg,
                            isAuthError = ops.isAuthErrno(lookupErrno)
                        )
                    }
                    if (existing == null) {
                        AppEventLogger.warn(
                            EventCategory.REMOTE_VERIFY,
                            "IDENTICAL_REMOTE_VERIFICATION_REJECTED taskId=$transferId source=${ctx.sourceType.tag} trigger=${trigger.tag} reason=remote_missing"
                        )
                        return@withRemotePathLock failWithoutReset(
                            transferId,
                            "Remote file is no longer present in /api/list — tap Retry to upload it"
                        )
                    }

                    val localMd5 = computeMd5IfSingleChunk(ctx.localFile, ctx.expectedLocalSize)
                        .ifBlank { preVerifiedInfo?.localMd5.orEmpty() }
                    val vr = TeraBoxVerification.evaluate(
                        expectedLocalSize = ctx.expectedLocalSize,
                        localMd5 = localMd5,
                        serverSizePresent = existing.sizeBytes >= 0L,
                        serverSize = existing.sizeBytes,
                        serverMd5Raw = existing.md5,
                        remoteEntryExists = true,
                        listErrno = 0,
                        isFreshPostUpload = false
                    )
                    val classified = RemoteConflictInfo.classify(
                        remotePath = ctx.remotePath,
                        localSize = ctx.expectedLocalSize,
                        remoteSize = existing.sizeBytes,
                        localMd5 = localMd5,
                        remoteMd5 = existing.md5,
                        remoteConfirmedPresent = true
                    )

                    val checksumCmp = when {
                        vr.state == RemoteVerificationState.VERIFIED_IDENTICAL -> "MATCH"
                        vr.state == RemoteVerificationState.CHECKSUM_MISMATCH -> "MISMATCH"
                        TeraBoxVerification.isInvalidNonHexHash(existing.md5) -> "INVALID_REMOTE_HASH"
                        TeraBoxVerification.sanitizeMd5Hex(localMd5).isEmpty() -> "LOCAL_MD5_UNAVAILABLE"
                        else -> "REMOTE_MD5_UNAVAILABLE"
                    }

                    // Strict integrity gate:
                    // - Auto / Bulk triggers require authoritative VERIFIED_IDENTICAL (exact size + valid matching 32-hex MD5).
                    // - Manual Skip & Verify permits VERIFIED_IDENTICAL or SIZE_MATCH_ONLY (never deletes local for SIZE_MATCH_ONLY).
                    val allowed = if (isAutoOrBulk) {
                        vr.state == RemoteVerificationState.VERIFIED_IDENTICAL &&
                            classified.isAuthoritativelyVerifiedIdentical
                    } else {
                        classified.kind == RemoteConflictKind.IDENTICAL &&
                            (vr.state == RemoteVerificationState.VERIFIED_IDENTICAL ||
                                vr.state == RemoteVerificationState.SIZE_MATCH_ONLY)
                    }

                    if (!allowed) {
                        persistConflictState(owner, token, ctx, classified)
                        AppEventLogger.warn(
                            EventCategory.REMOTE_VERIFY,
                            "IDENTICAL_REMOTE_VERIFICATION_REJECTED taskId=$transferId source=${ctx.sourceType.tag} " +
                                "path=${ctx.remotePath} localSize=${ctx.expectedLocalSize} remoteSize=${existing.sizeBytes} " +
                                "verificationState=${vr.state.name} checksum=$checksumCmp trigger=${trigger.tag}"
                        )
                        val msg = if (isAutoOrBulk && vr.state == RemoteVerificationState.SIZE_MATCH_ONLY) {
                            "Manual verification required: matching size only (checksum unavailable or invalid)"
                        } else {
                            "Cannot skip: remote file is ${classified.kind.label.lowercase()}, not an identical match"
                        }
                        setUiState(transferId, ConflictActionPhase.IDLE, conflict = classified, feedback = msg, feedbackIsError = true)
                        return@withRemotePathLock ConflictResolutionResult.ConflictDetected(classified)
                    }

                    // Transactional Room ledger update — NEVER adds to uploadedBytes
                    val updated = db.withTransaction {
                        if (ctx.torrent != null && ctx.file != null) {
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
                            db.transferDao().pruneCompletedHistory(CompletionNotifier.MAX_COMPLETED_HISTORY)
                            rows
                        } else {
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
                            db.transferDao().deleteDuplicateFailures(ctx.drive.id, ctx.remotePath, ctx.transfer.id)
                            db.transferDao().pruneCompletedHistory(CompletionNotifier.MAX_COMPLETED_HISTORY)
                            rows
                        }
                    }
                    if (updated == 0) {
                        return@withRemotePathLock failWithoutReset(transferId, "Upload lock was taken over — please retry")
                    }

                    // Cleanup policy:
                    // - TORRENT_SANDBOX + VERIFIED_IDENTICAL -> delegate to existing safe sandbox cleanup callback
                    // - SIZE_MATCH_ONLY -> retain local file untouched
                    // - LOCAL_VAULT / OTHER_SOURCE -> NEVER delete source file
                    var freedBytes = 0L
                    var cleanupFailed = false
                    val cleanupLabel: String

                    if (ctx.sourceType == IdenticalSourceType.TORRENT_SANDBOX && ctx.torrent != null && ctx.file != null) {
                        if (vr.state == RemoteVerificationState.VERIFIED_IDENTICAL) {
                            AppEventLogger.info(
                                EventCategory.SAFE_DELETE,
                                "IDENTICAL_REMOTE_SANDBOX_DELETE_STARTED taskId=$transferId path=${ctx.localFile.absolutePath} remote=${ctx.remotePath} trigger=${trigger.tag}"
                            )
                            val outcome = runCatching {
                                cleanupSandboxFile(ctx.torrent, ctx.file, ctx.localFile, ctx.remotePath, trigger.tag)
                            }.getOrElse { e ->
                                SandboxCleanupOutcome.Failed(e.message ?: "cleanup exception")
                            }
                            when (outcome) {
                                is SandboxCleanupOutcome.Deleted -> {
                                    freedBytes = outcome.freedBytes.coerceAtLeast(0L)
                                    cleanupLabel = "DELETED"
                                    onSandboxSpaceReclaimed(freedBytes)
                                    BlackBoxLogger.recordSeparatedBytes(sandboxDeleted = freedBytes)
                                    BlackBoxLogger.logStructured(
                                        eventName = com.example.diagnostics.DiagnosticEventNames.SAFE_DELETE_COMPLETED,
                                        severity = com.example.diagnostics.DiagnosticSeverity.INFO,
                                        category = com.example.diagnostics.BlackBoxCategory.FILE_OP,
                                        component = "CONFLICT_COORD",
                                        message = "Sandbox file safely deleted after remote verification (freed=${freedBytes}B)",
                                        operation = "safe_delete_sandbox",
                                        outcome = com.example.diagnostics.DiagnosticOutcome.SUCCESS,
                                        reasonCode = trigger.tag,
                                        transferIdRaw = transferId,
                                        meta = mapOf("freed_bytes" to freedBytes, "trigger" to trigger.tag)
                                    )
                                    AppEventLogger.info(
                                        EventCategory.SAFE_DELETE,
                                        "IDENTICAL_REMOTE_SANDBOX_DELETE_COMPLETED taskId=$transferId freedBytes=$freedBytes trigger=${trigger.tag}"
                                    )
                                }
                                is SandboxCleanupOutcome.Deferred -> {
                                    cleanupLabel = "DEFERRED_LOCAL_RETAINED"
                                }
                                is SandboxCleanupOutcome.NotApplicable -> {
                                    cleanupLabel = "NOT_APPLICABLE"
                                }
                                is SandboxCleanupOutcome.Failed -> {
                                    cleanupFailed = true
                                    cleanupLabel = "FAILED"
                                    BlackBoxLogger.logStructured(
                                        eventName = com.example.diagnostics.DiagnosticEventNames.SAFE_DELETE_FAILED,
                                        severity = com.example.diagnostics.DiagnosticSeverity.WARN,
                                        category = com.example.diagnostics.BlackBoxCategory.FILE_OP,
                                        component = "CONFLICT_COORD",
                                        message = "Sandbox safe delete failed: ${com.example.diagnostics.DiagnosticRedactor.redact(outcome.reason)}",
                                        operation = "safe_delete_sandbox",
                                        outcome = com.example.diagnostics.DiagnosticOutcome.FAILURE,
                                        reasonCode = "cleanup_failed",
                                        transferIdRaw = transferId,
                                        meta = mapOf("trigger" to trigger.tag)
                                    )
                                    AppEventLogger.warn(
                                        EventCategory.SAFE_DELETE,
                                        "IDENTICAL_REMOTE_SANDBOX_DELETE_FAILED taskId=$transferId reason=${outcome.reason} trigger=${trigger.tag}"
                                    )
                                }
                            }
                        } else {
                            cleanupLabel = "RETAINED_SIZE_MATCH_ONLY"
                        }
                        onTaskVerifiedExternally(ctx.torrent.id, ctx.torrent.infoHash.lowercase(), ctx.file.fileIndex)
                    } else {
                        cleanupLabel = "LOCAL_VAULT_PRESERVED"
                        BlackBoxLogger.logStructured(
                            eventName = com.example.diagnostics.DiagnosticEventNames.LOCAL_VAULT_PROTECTED,
                            severity = com.example.diagnostics.DiagnosticSeverity.INFO,
                            category = com.example.diagnostics.BlackBoxCategory.FILE_OP,
                            component = "CONFLICT_COORD",
                            message = "Local Vault / non-sandbox source preserved untouched",
                            operation = "protect_source",
                            outcome = com.example.diagnostics.DiagnosticOutcome.SKIPPED,
                            reasonCode = ctx.sourceType.tag,
                            transferIdRaw = transferId,
                            meta = mapOf("source_type" to ctx.sourceType.tag, "trigger" to trigger.tag)
                        )
                        AppEventLogger.info(
                            EventCategory.REMOTE_VERIFY,
                            "IDENTICAL_REMOTE_LOCAL_VAULT_COMPLETED taskId=$transferId source=${ctx.sourceType.tag} path=${ctx.remotePath} trigger=${trigger.tag}"
                        )
                    }

                    val queueAdvanceResult = runCatching {
                        onQueueAdvance(transferId, ctx.transfer.sourceDriveId)
                        "ADVANCED"
                    }.getOrElse { "ADVANCE_ERROR" }

                    val displayName = ctx.file?.fileName ?: ctx.transfer.fileName
                    val isContentVerified = vr.state == RemoteVerificationState.VERIFIED_IDENTICAL
                    val msg = when {
                        ctx.sourceType != IdenticalSourceType.TORRENT_SANDBOX ->
                            "Verified identical remote file (source copy preserved)"
                        isContentVerified && freedBytes > 0L ->
                            "Verified identical remote file & freed ${formatBytesCompact(freedBytes)} of sandbox space"
                        isContentVerified && cleanupFailed ->
                            "Verified identical remote file (local cleanup failed — kept safely in pending cleanup)"
                        isContentVerified ->
                            "Verified identical remote file (checksum & size match via /api/list; local copy retained)"
                        else ->
                            "Skipped based on matching file size only (SIZE_MATCH_ONLY — checksum unavailable from /api/list; local copy retained)"
                    }

                    BlackBoxLogger.logFileOp(
                        "SKIPPED_IDENTICAL",
                        ctx.remotePath,
                        "source=${ctx.sourceType.tag} size=${existing.sizeBytes}B state=${vr.state.name} trigger=${trigger.tag} cleanup=$cleanupLabel freed=$freedBytes"
                    )
                    AppEventLogger.info(
                        EventCategory.REMOTE_VERIFY,
                        "IDENTICAL_REMOTE_VERIFIED taskId=$transferId sourceType=${ctx.sourceType.tag} " +
                            "remotePath=${ctx.remotePath} localSize=${ctx.expectedLocalSize} remoteSize=${existing.sizeBytes} " +
                            "verificationState=${vr.state.name} checksumComparisonResult=$checksumCmp " +
                            "trigger=${trigger.tag} cleanupResult=$cleanupLabel freedBytes=$freedBytes " +
                            "queueAdvanceResult=$queueAdvanceResult"
                    )
                    AppEventLogger.info(EventCategory.CLOUD, "$displayName: $msg")
                    setUiState(transferId, ConflictActionPhase.IDLE, conflict = null, feedback = msg, feedbackIsError = cleanupFailed)
                    ConflictResolutionResult.SkippedAndVerified(
                        message = msg,
                        freedBytes = freedBytes,
                        sourceType = ctx.sourceType.tag,
                        verificationState = vr.state.name,
                        cleanupResult = cleanupLabel,
                        cleanupFailed = cleanupFailed,
                        alreadyCompleted = false
                    )
                }
            }

        return if (alreadyHeldLockOwner != null && alreadyHeldFencingToken != null) {
            withContext(Dispatchers.IO) {
                val ctx = resolveTaskContext(transferId, source).getOrElse { err ->
                    val msg = err.message ?: "Unable to resolve upload task"
                    setUiState(transferId, ConflictActionPhase.IDLE, feedback = msg, feedbackIsError = true)
                    return@withContext ConflictResolutionResult.Error(msg)
                }
                setUiState(transferId, ConflictActionPhase.SKIPPING_VERIFY)
                execute(alreadyHeldLockOwner, alreadyHeldFencingToken, ctx)
            }
        } else {
            withTaskLock(transferId, ConflictActionPhase.SKIPPING_VERIFY, sourceOverride = source) { owner, token, ctx ->
                execute(owner, token, ctx)
            }
        }
    }

    /**
     * Manual Skip & Verify entry point — delegates directly to the canonical [resolveIdenticalRemote].
     */
    suspend fun skipAndVerifyExisting(transferId: String): ConflictResolutionResult {
        return resolveIdenticalRemote(
            transferId = transferId,
            trigger = IdenticalResolveTrigger.MANUAL
        )
    }

    /**
     * Bulk resolves all eligible authoritatively verified IDENTICAL_REMOTE upload tasks sequentially
     * using the canonical [resolveIdenticalRemote] path. Never stops the batch on a single failure.
     */
    suspend fun bulkVerifyIdentical(transferIds: List<String>): BulkVerifySummary {
        if (!bulkRunningFlag.compareAndSet(false, true)) {
            return BulkVerifySummary(0, 0, 0, 0L, 0, 0)
        }
        _isBulkVerifying.value = true
        val distinctIds = transferIds.distinct()
        AppEventLogger.info(
            EventCategory.REMOTE_VERIFY,
            "IDENTICAL_REMOTE_BULK_VERIFY_STARTED count=${distinctIds.size}"
        )
        var verifiedCount = 0
        var manualRequiredCount = 0
        var cleanupFailedCount = 0
        var freedSandboxBytes = 0L
        var localVaultCompletedCount = 0
        var failedCount = 0

        try {
            for (id in distinctIds) {
                val res = runCatching {
                    resolveIdenticalRemote(
                        transferId = id,
                        trigger = IdenticalResolveTrigger.BULK
                    )
                }.getOrElse { e ->
                    ConflictResolutionResult.Error(e.message ?: "Unexpected error")
                }

                when (res) {
                    is ConflictResolutionResult.SkippedAndVerified -> {
                        if (!res.alreadyCompleted) {
                            verifiedCount++
                            freedSandboxBytes += res.freedBytes.coerceAtLeast(0L)
                            if (res.cleanupFailed) cleanupFailedCount++
                            if (res.sourceType == IdenticalSourceType.LOCAL_VAULT.tag ||
                                res.sourceType == IdenticalSourceType.OTHER_SOURCE.tag
                            ) {
                                localVaultCompletedCount++
                            }
                        }
                    }
                    is ConflictResolutionResult.ConflictDetected -> {
                        manualRequiredCount++
                    }
                    is ConflictResolutionResult.Error -> {
                        failedCount++
                    }
                    else -> Unit
                }
            }
        } finally {
            _isBulkVerifying.value = false
            bulkRunningFlag.set(false)
            AppEventLogger.info(
                EventCategory.REMOTE_VERIFY,
                "IDENTICAL_REMOTE_BULK_VERIFY_COMPLETED verified=$verifiedCount manualRequired=$manualRequiredCount " +
                    "cleanupFailed=$cleanupFailedCount freedBytes=$freedSandboxBytes localVault=$localVaultCompletedCount failed=$failedCount"
            )
        }

        return BulkVerifySummary(
            verifiedCount = verifiedCount,
            manualRequiredCount = manualRequiredCount,
            cleanupFailedCount = cleanupFailedCount,
            freedSandboxBytes = freedSandboxBytes,
            localVaultCompletedCount = localVaultCompletedCount,
            failedCount = failedCount
        )
    }

    private suspend fun persistConflictState(
        owner: String,
        token: Long,
        ctx: ResolvedTaskContext,
        info: RemoteConflictInfo
    ) {
        db.withTransaction {
            if (ctx.torrent != null && ctx.file != null) {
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
            }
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
        val torrent = ctx.torrent ?: return null
        val file = ctx.file ?: return null
        val wifiOnly = isWifiOnlyEnabled()
        val updated = db.withTransaction {
            if (clearCheckpoint) {
                db.uploadCheckpointDao().deleteById(file.id)
            }
            db.torrentFileDao().resetQuarantine(file.id)
            if (clearCheckpoint) {
                db.torrentFileDao().updateUploadedBytes(file.id, 0L)
            }
            db.torrentTaskLedgerDao().updateStatus(
                id = "${torrent.infoHash.lowercase()}::${file.fileIndex}",
                status = LedgerFileStatus.PENDING.name,
                remotePath = ctx.remotePath
            )
            db.transferDao().updateProgressWithFence(
                id = ctx.transfer.id,
                owner = owner,
                fencingToken = token,
                status = TransferStatus.QUEUED.name,
                transferred = if (clearCheckpoint) 0L else file.uploadedBytes,
                total = ctx.expectedLocalSize,
                speed = 0L,
                error = ""
            )
        }
        if (updated == 0) return null
        return UploadEnqueueRequest(
            infoHash = torrent.infoHash.lowercase(),
            fileIndex = file.fileIndex,
            torrentId = torrent.id,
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

    private fun formatBytesCompact(bytes: Long): String {
        val mb = bytes / (1024L * 1024L)
        return if (mb > 0L) "$mb MB" else "$bytes B"
    }
}
