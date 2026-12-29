package com.example.torrent

import androidx.room.withTransaction
import com.example.data.AirMountDatabase
import com.example.data.FileLifecycleStage
import com.example.data.TorrentEntity
import com.example.data.TorrentFileEntity
import com.example.data.TorrentFilePriority
import com.example.data.TransferEntity
import com.example.data.TransferStatus
import com.example.data.TransferType
import java.io.File
import java.util.UUID

data class FileValidationDetail(
    val fileIndex: Int,
    val fileId: String,
    val fileName: String,
    val relativePath: String,
    val previousStage: FileLifecycleStage,
    val actualDiskBytes: Long,
    val expectedBytes: Long,
    val diskExists: Boolean,
    val reason: String
)

enum class TorrentCompletionStatus {
    NO_ELIGIBLE_FILES,
    INCOMPLETE_FILES,
    ALL_FILES_READY_FOR_UPLOAD,
    ALL_CLOUD_VERIFIED,
    ALL_DIRECT_COMPLETE
}

data class TorrentCompletionVerdict(
    val status: TorrentCompletionStatus,
    val eligibleCount: Int,
    val cloudVerifiedCount: Int,
    val readyOnDiskCount: Int,
    val incompleteFiles: List<FileValidationDetail>,
    val readyFiles: List<TorrentFileEntity>
) {
    val canMarkGloballyComplete: Boolean
        get() = status == TorrentCompletionStatus.ALL_CLOUD_VERIFIED ||
            status == TorrentCompletionStatus.ALL_DIRECT_COMPLETE ||
            status == TorrentCompletionStatus.NO_ELIGIBLE_FILES

    val hasIncompleteFiles: Boolean
        get() = incompleteFiles.isNotEmpty()

    fun summary(maxItems: Int = 5): String {
        if (incompleteFiles.isEmpty()) {
            return "status=$status eligible=$eligibleCount verified=$cloudVerifiedCount ready=$readyOnDiskCount"
        }
        val sample = incompleteFiles.take(maxItems).joinToString(", ") {
            "#${it.fileIndex}(${it.fileName} ${it.actualDiskBytes}/${it.expectedBytes}B ${it.previousStage.name})"
        }
        val extra = if (incompleteFiles.size > maxItems) " +${incompleteFiles.size - maxItems} more" else ""
        return "status=$status eligible=$eligibleCount incomplete=${incompleteFiles.size} [$sample$extra]"
    }
}

/**
 * Authoritative completion validator preventing libtorrent's `TorrentFinishedAlert` or
 * `snap.isFinished` (which can fire when files are temporarily `Priority.IGNORE` inside a
 * sequential download window) from prematurely completing a torrent or stranding partial files.
 */
object TorrentCompletionGuard {

    /**
     * Stages that mean completion/upload queueing was already claimed and must NOT trigger a
     * duplicate upload enqueue on repeated alerts or reconciliation sweeps.
     */
    val ALREADY_QUEUED_OR_DONE_STAGES: Set<FileLifecycleStage> = setOf(
        FileLifecycleStage.UPLOAD_QUEUED,
        FileLifecycleStage.UPLOADING,
        FileLifecycleStage.REMOTE_VERIFICATION,
        FileLifecycleStage.REMOTE_VERIFIED,
        FileLifecycleStage.LOCAL_DELETE_PENDING,
        FileLifecycleStage.COMPLETED
    )

    fun isEligibleForCompletionCheck(
        file: TorrentFileEntity,
        downloadToCloud: Boolean = true
    ): Boolean {
        if (file.isEffectivePadding) return false
        if (file.priorityEnum == TorrentFilePriority.SKIP) return false
        if (downloadToCloud && (file.cloudUploaded || file.isUploadVerifiedOrLater)) return false
        return true
    }

    fun isFilePhysicallyComplete(actualDiskBytes: Long, expectedBytes: Long, diskExists: Boolean): Boolean {
        if (!diskExists) return false
        return if (expectedBytes == 0L) actualDiskBytes == 0L else actualDiskBytes == expectedBytes
    }

    fun evaluate(
        downloadToCloud: Boolean,
        allFiles: List<TorrentFileEntity>,
        saveDir: String,
        diskProbe: (TorrentFileEntity) -> Pair<Boolean, Long> = { f ->
            if (saveDir.isBlank()) {
                false to -1L
            } else {
                val local = File(saveDir, f.relativePath.ifBlank { f.fileName })
                if (local.exists() && local.isFile) true to local.length() else false to -1L
            }
        }
    ): TorrentCompletionVerdict {
        val nonPadding = allFiles.filter { !it.isEffectivePadding }
        val cloudVerifiedCount = if (downloadToCloud) {
            nonPadding.count { it.cloudUploaded || it.isUploadVerifiedOrLater }
        } else 0
        val wantedNonPadding = nonPadding.filter { it.priorityEnum != TorrentFilePriority.SKIP }
        if (wantedNonPadding.isEmpty() && cloudVerifiedCount == 0) {
            return TorrentCompletionVerdict(
                status = TorrentCompletionStatus.NO_ELIGIBLE_FILES,
                eligibleCount = 0,
                cloudVerifiedCount = 0,
                readyOnDiskCount = 0,
                incompleteFiles = emptyList(),
                readyFiles = emptyList()
            )
        }

        val eligible = wantedNonPadding.filter { isEligibleForCompletionCheck(it, downloadToCloud) }

        if (eligible.isEmpty()) {
            return TorrentCompletionVerdict(
                status = if (downloadToCloud) TorrentCompletionStatus.ALL_CLOUD_VERIFIED else TorrentCompletionStatus.ALL_DIRECT_COMPLETE,
                eligibleCount = 0,
                cloudVerifiedCount = cloudVerifiedCount,
                readyOnDiskCount = 0,
                incompleteFiles = emptyList(),
                readyFiles = emptyList()
            )
        }

        val incomplete = mutableListOf<FileValidationDetail>()
        val ready = mutableListOf<TorrentFileEntity>()

        for (f in eligible) {
            val (exists, actualBytes) = diskProbe(f)
            val diskOk = isFilePhysicallyComplete(actualBytes, f.sizeBytes, exists)
            val dbStageOk = f.stageEnum.isDownloadDoneOrLater
            if (diskOk && dbStageOk) {
                ready.add(f)
            } else {
                val reason = when {
                    !exists -> "missing_on_disk"
                    actualBytes != f.sizeBytes -> "disk_size_mismatch"
                    !dbStageOk -> "stage_not_download_complete"
                    else -> "incomplete"
                }
                incomplete.add(
                    FileValidationDetail(
                        fileIndex = f.fileIndex,
                        fileId = f.id,
                        fileName = f.fileName,
                        relativePath = f.relativePath,
                        previousStage = f.stageEnum,
                        actualDiskBytes = actualBytes,
                        expectedBytes = f.sizeBytes,
                        diskExists = exists,
                        reason = reason
                    )
                )
            }
        }

        val status = when {
            incomplete.isNotEmpty() -> TorrentCompletionStatus.INCOMPLETE_FILES
            downloadToCloud -> TorrentCompletionStatus.ALL_FILES_READY_FOR_UPLOAD
            else -> TorrentCompletionStatus.ALL_DIRECT_COMPLETE
        }

        return TorrentCompletionVerdict(
            status = status,
            eligibleCount = eligible.size,
            cloudVerifiedCount = cloudVerifiedCount,
            readyOnDiskCount = ready.size,
            incompleteFiles = incomplete,
            readyFiles = ready
        )
    }

    /**
     * Checks whether a single file is stranded partial (eligible, not quarantined/conflict,
     * physically missing or smaller than expected on disk). Never includes cloud-verified files.
     */
    fun isStrandedPartial(
        file: TorrentFileEntity,
        diskExists: Boolean,
        actualDiskBytes: Long,
        downloadToCloud: Boolean = true
    ): Boolean {
        if (!isEligibleForCompletionCheck(file, downloadToCloud)) return false
        if (file.quarantined || file.remoteConflict) return false
        return !isFilePhysicallyComplete(actualDiskBytes, file.sizeBytes, diskExists)
    }
}

sealed interface CompletionClaimResult {
    data class ClaimedForUpload(
        val transferId: String,
        val previousStage: FileLifecycleStage,
        val newStage: FileLifecycleStage,
        val transferCreated: Boolean
    ) : CompletionClaimResult

    data class ClaimedDirectComplete(
        val previousStage: FileLifecycleStage
    ) : CompletionClaimResult

    data class AlreadyProcessed(
        val stage: FileLifecycleStage,
        val cloudUploaded: Boolean,
        val reason: String
    ) : CompletionClaimResult

    data object NotFound : CompletionClaimResult
}

/**
 * Database-level atomic deduplicator for file completion & upload task creation.
 * Ensures simultaneous `FileCompletedAlert`, `TorrentFinishedAlert`, periodic sweeps, and
 * manual reconciliations produce at most ONE upload transfer row per file completion.
 */
object UploadCompletionDeduplicator {

    fun deterministicTransferId(infoHash: String, fileIndex: Int): String {
        val lower = infoHash.trim().lowercase()
        return if (lower.length == 40) "tor_tx_${lower}_$fileIndex" else UUID.randomUUID().toString()
    }

    suspend fun claimCompletionAndQueueAtomically(
        db: AirMountDatabase,
        torrent: TorrentEntity,
        fileRowId: String,
        localFilePath: String,
        actualDiskBytes: Long,
        targetDriveId: String?,
        targetDriveLabel: String?,
        remotePath: String?,
        shouldQueueUpload: Boolean,
        allowRequeueFailed: Boolean = false
    ): CompletionClaimResult {
        return db.withTransaction {
            val fresh = db.torrentFileDao().getById(fileRowId) ?: return@withTransaction CompletionClaimResult.NotFound
            val prevStage = fresh.stageEnum

            if (fresh.isEffectivePadding || fresh.priorityEnum == TorrentFilePriority.SKIP) {
                return@withTransaction CompletionClaimResult.AlreadyProcessed(
                    stage = prevStage,
                    cloudUploaded = fresh.cloudUploaded,
                    reason = "padding_or_skip"
                )
            }
            if (fresh.cloudUploaded || fresh.isUploadVerifiedOrLater) {
                return@withTransaction CompletionClaimResult.AlreadyProcessed(
                    stage = prevStage,
                    cloudUploaded = fresh.cloudUploaded,
                    reason = "already_cloud_verified"
                )
            }
            if (fresh.quarantined || fresh.remoteConflict) {
                return@withTransaction CompletionClaimResult.AlreadyProcessed(
                    stage = prevStage,
                    cloudUploaded = fresh.cloudUploaded,
                    reason = "quarantined_or_conflict"
                )
            }

            // Direct-to-device mode: atomically promote once to COMPLETED
            if (!torrent.downloadToCloud) {
                if (prevStage == FileLifecycleStage.COMPLETED) {
                    return@withTransaction CompletionClaimResult.AlreadyProcessed(
                        stage = prevStage,
                        cloudUploaded = false,
                        reason = "direct_already_completed"
                    )
                }
                db.torrentFileDao().updateProgress(fileRowId, fresh.sizeBytes)
                db.torrentFileDao().updateStage(fileRowId, FileLifecycleStage.COMPLETED.name)
                return@withTransaction CompletionClaimResult.ClaimedDirectComplete(prevStage)
            }

            // Cloud mode: check if already processed/queued/uploading/verified
            if (prevStage in TorrentCompletionGuard.ALREADY_QUEUED_OR_DONE_STAGES) {
                return@withTransaction CompletionClaimResult.AlreadyProcessed(
                    stage = prevStage,
                    cloudUploaded = fresh.cloudUploaded,
                    reason = "stage_${prevStage.name.lowercase()}"
                )
            }
            if (prevStage == FileLifecycleStage.FAILED && !allowRequeueFailed) {
                return@withTransaction CompletionClaimResult.AlreadyProcessed(
                    stage = prevStage,
                    cloudUploaded = fresh.cloudUploaded,
                    reason = "stage_failed_requires_explicit_retry"
                )
            }

            // Commit exact downloaded bytes and DOWNLOAD_COMPLETE inside the transaction
            val verifiedSize = fresh.sizeBytes.takeIf { it > 0L } ?: actualDiskBytes.coerceAtLeast(0L)
            db.torrentFileDao().updateProgress(fileRowId, verifiedSize)
            if (prevStage != FileLifecycleStage.DOWNLOAD_COMPLETE) {
                db.torrentFileDao().updateStage(fileRowId, FileLifecycleStage.DOWNLOAD_COMPLETE.name)
            }

            if (!shouldQueueUpload || targetDriveId.isNullOrBlank() || targetDriveLabel.isNullOrBlank() || remotePath.isNullOrBlank()) {
                return@withTransaction CompletionClaimResult.AlreadyProcessed(
                    stage = FileLifecycleStage.DOWNLOAD_COMPLETE,
                    cloudUploaded = false,
                    reason = "drive_unavailable_saved_download_complete"
                )
            }

            val txId = deterministicTransferId(torrent.infoHash, fresh.fileIndex)
            val existingById = db.transferDao().getById(txId)
            val existingLegacy = existingById ?: db.transferDao().findLatestActiveOrCompletedByTarget(targetDriveId, remotePath)?.takeIf {
                TorrentIdentityHelper.isMatchingTorrentTransfer(
                    existing = it,
                    expectedTransferId = txId,
                    expectedSourcePath = localFilePath,
                    expectedTargetDriveId = targetDriveId,
                    expectedTargetPath = remotePath,
                    expectedSizeBytes = actualDiskBytes.coerceAtLeast(fresh.sizeBytes),
                    expectedFileIndex = fresh.fileIndex
                )
            }

            var created = false
            val finalTxId = if (existingLegacy != null) {
                // If an existing deterministic transfer row already exists and is active/completed,
                // keep it and avoid duplicating.
                existingLegacy.id
            } else {
                db.transferDao().upsert(
                    TransferEntity(
                        id = txId,
                        fileName = fresh.fileName,
                        type = TransferType.UPLOAD.name,
                        status = TransferStatus.QUEUED.name,
                        sourceDriveId = "torrent_sandbox",
                        sourceDriveLabel = "Torrent Sandbox",
                        sourcePath = localFilePath,
                        targetDriveId = targetDriveId,
                        targetDriveLabel = targetDriveLabel,
                        targetPath = remotePath,
                        totalBytes = actualDiskBytes.coerceAtLeast(fresh.sizeBytes)
                    )
                )
                db.transferDao().deleteDuplicateFailures(targetDriveId, remotePath, txId)
                created = true
                txId
            }

            // Transition atomically to UPLOAD_QUEUED so concurrent callbacks see UPLOAD_QUEUED immediately
            db.torrentFileDao().updateStage(fileRowId, FileLifecycleStage.UPLOAD_QUEUED.name)
            CompletionClaimResult.ClaimedForUpload(
                transferId = finalTxId,
                previousStage = prevStage,
                newStage = FileLifecycleStage.UPLOAD_QUEUED,
                transferCreated = created
            )
        }
    }
}
