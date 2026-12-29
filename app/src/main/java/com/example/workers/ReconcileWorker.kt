package com.example.workers

import android.content.Context
import androidx.room.withTransaction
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
import com.example.data.TorrentEntity
import com.example.data.TorrentFileEntity
import com.example.data.TorrentFilePriority
import com.example.data.TorrentState
import com.example.data.TransferEntity
import com.example.data.TransferStatus
import com.example.data.TransferType
import com.example.diagnostics.AppEventLogger
import com.example.diagnostics.BlackBoxLogger
import com.example.diagnostics.EventCategory
import com.example.protocol.DriveClientFactory
import com.example.protocol.PathUtils
import com.example.protocol.TeraBoxCloudProvider
import com.example.torrent.CompletionClaimResult
import com.example.torrent.TorrentCloudService
import com.example.torrent.TorrentCompletionGuard
import com.example.torrent.TorrentCompletionStatus
import com.example.torrent.UploadCompletionDeduplicator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import java.io.File
import java.util.UUID

data class ReconcileStatus(
    val isRunning: Boolean = false,
    val activeTorrentId: String? = null,
    val lastSummary: String = "",
    val lastCompletedAtMs: Long = 0L
)

/**
 * Startup & manual "Verify & Sync Files" engine.
 *
 * For each target torrent (`infoHash`):
 *  a) Preserves existing Room `torrent_files` rows so UI never flashes 0 on restart.
 *  b) Scans `torrent_sandbox` local disk: promotes any file with `localFile.length() == expectedSize`
 *     in `DISCOVERED`/`DOWNLOADING` straight to `DOWNLOAD_COMPLETE` and enqueues its upload.
 *  c) Queries TeraBox `/api/list` recursively under `/Torrents/<TorrentName>/`: if a remote file
 *     exists at the exact relative path with `remoteSize == expectedSize`, marks DB status as
 *     `COMPLETED` (if local gone) or `REMOTE_VERIFIED` -> safe local cleanup, updates ledger,
 *     and sets `FilePriority.IGNORE` in libtorrent4j.
 */
class ReconcileWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? AirMountApp ?: return Result.failure()
        val db = app.database
        val targetTorrentId = inputData.getString(KEY_TORRENT_ID)?.takeIf { it.isNotBlank() }

        _status.value = _status.value.copy(
            isRunning = true,
            activeTorrentId = targetTorrentId,
            lastSummary = "Scanning local & cloud files…"
        )

        var promotedLocal = 0
        var enqueuedUploads = 0
        var verifiedRemote = 0
        var cleanedLocal = 0
        var restoredPartial = 0

        try {
            val prefs = app.preferencesRepository.preferences.first()
            val torrents = if (targetTorrentId != null) {
                listOfNotNull(db.torrentDao().getById(targetTorrentId))
            } else {
                db.torrentDao().getAllSync()
            }

            for (torrent in torrents) {
                val files = db.torrentFileDao().getForTorrentSync(torrent.id)
                if (files.isEmpty()) continue

                val drive = if (torrent.downloadToCloud && torrent.targetDriveId.isNotBlank()) {
                    db.driveDao().getById(torrent.targetDriveId)
                } else null
                val provider = if (drive != null && drive.isMounted) {
                    runCatching { DriveClientFactory.create(app, drive) }.getOrNull()
                } else null
                val teraBox = provider as? TeraBoxCloudProvider

                // Step (c) data fetch: list remote /Torrents/<TorrentName>/ recursively once per torrent
                val torrentRootRemote = buildTorrentRootRemotePath(torrent)
                val remoteMap = if (teraBox != null) {
                    runCatching { teraBox.listFilesRecursive(torrentRootRemote) }
                        .onFailure {
                            AppEventLogger.warn(EventCategory.CLOUD, "Reconcile remote scan skipped for ${torrent.name}: ${it.message}")
                        }
                        .getOrDefault(emptyMap())
                } else emptyMap()

                val hash = torrent.infoHash.lowercase()
                val unfinishedIndices = files
                    .filter { f ->
                        if (f.cloudUploaded || f.isUploadVerifiedOrLater || f.quarantined || f.isEffectivePadding || f.priorityEnum == TorrentFilePriority.SKIP) {
                            false
                        } else {
                            val localCheck = if (torrent.saveDir.isNotBlank()) {
                                File(torrent.saveDir, PathUtils.sanitizeRelativePath(f.relativePath.ifBlank { f.fileName }))
                            } else null
                            val exists = localCheck != null && localCheck.exists() && localCheck.isFile
                            val len = if (exists) localCheck!!.length() else -1L
                            !TorrentCompletionGuard.isFilePhysicallyComplete(len, f.sizeBytes, exists) || !f.stageEnum.isDownloadDoneOrLater
                        }
                    }
                    .map { it.fileIndex }
                    .toSet()
                var torrentHasStrandedPartial = false

                for (f in files) {
                    if (f.isEffectivePadding || f.priorityEnum == TorrentFilePriority.SKIP) continue
                    val relKey = normalizeRelativeForTorrent(torrent, f).lowercase()
                    val remoteMatch = remoteMap[relKey]
                    val localFile = if (torrent.saveDir.isNotBlank()) {
                        File(torrent.saveDir, PathUtils.sanitizeRelativePath(f.relativePath.ifBlank { f.fileName }))
                    } else null
                    val localExists = localFile != null && localFile.exists() && localFile.isFile
                    val localSizeMatch = localFile != null && localExists && localFile.length() == f.sizeBytes

                    // (c) Remote exact relative path + exact size match -> REMOTE_VERIFIED / COMPLETED + Priority.IGNORE
                    if (torrent.downloadToCloud && remoteMatch != null && !remoteMatch.isDirectory && remoteMatch.sizeBytes == f.sizeBytes) {
                        val remotePathFull = remoteMatch.path.ifBlank { PathUtils.join(torrentRootRemote, normalizeRelativeForTorrent(torrent, f)) }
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
                                remotePath = remotePathFull
                            )
                            if (hash.length == 40) {
                                db.torrentTaskLedgerDao().updateStatus(
                                    id = "${hash}::${f.fileIndex}",
                                    status = LedgerFileStatus.UPLOADED.name,
                                    remotePath = remotePathFull
                                )
                            }
                        }
                        if (hash.length == 40) {
                            TorrentCloudService.setFilePriorityIgnore(hash, f.fileIndex)
                        }
                        if (!f.isUploadVerifiedOrLater) {
                            verifiedRemote++
                            BlackBoxLogger.logFileOp("RECONCILE_REMOTE_VERIFIED", remotePathFull, "size=${f.sizeBytes}B localGone=$localGone")
                        }
                        continue
                    }

                    // (b) Local disk file already complete -> atomically claim DOWNLOAD_COMPLETE/UPLOAD_QUEUED & enqueue once
                    val actualLocalBytes = if (localExists && localFile != null) localFile.length() else -1L
                    if (localSizeMatch && localFile != null && !f.isUploadVerifiedOrLater && !f.quarantined && !f.remoteConflict) {
                        val stage = f.stageEnum
                        if (stage == FileLifecycleStage.DISCOVERED || stage == FileLifecycleStage.DOWNLOADING) {
                            promotedLocal++
                            BlackBoxLogger.logFileOp("RECONCILE_LOCAL_PROMOTE", localFile.absolutePath, "size=${f.sizeBytes}B")
                        }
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
                            when (claim) {
                                is CompletionClaimResult.ClaimedForUpload -> {
                                    TorrentCloudService.setFilePriorityIgnore(hash, f.fileIndex)
                                    UploadScheduler.onFileReadyForUpload(
                                        context = applicationContext,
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
                                    AppEventLogger.info(
                                        EventCategory.UPLOAD_SCHEDULER,
                                        "[UPLOAD_DEDUP] reconcile hash=$hash file=#${f.fileIndex}(${f.fileName}) stage=${claim.previousStage.name}->${claim.newStage.name} tx=${claim.transferId} created=${claim.transferCreated}"
                                    )
                                }
                                is CompletionClaimResult.AlreadyProcessed -> {
                                    AppEventLogger.info(
                                        EventCategory.FILE_COMPLETION,
                                        "[UPLOAD_DEDUP] reconcile hash=$hash file=#${f.fileIndex}(${f.fileName}) skipped=true stage=${claim.stage.name} reason=${claim.reason}"
                                    )
                                }
                                else -> Unit
                            }
                        } else if (!torrent.downloadToCloud && stage != FileLifecycleStage.COMPLETED) {
                            db.torrentFileDao().updateProgress(f.id, f.sizeBytes)
                            db.torrentFileDao().updateStage(f.id, FileLifecycleStage.COMPLETED.name)
                            if (hash.length == 40) TorrentCloudService.setFilePriorityIgnore(hash, f.fileIndex)
                        }
                        continue
                    }

                    // (d) Stranded partial file detection (never delete/truncate partial files; never upload incomplete)
                    if (TorrentCompletionGuard.isStrandedPartial(f, localExists, actualLocalBytes, torrent.downloadToCloud) &&
                        (torrent.stateEnum == TorrentState.COMPLETED ||
                            torrent.stateEnum == TorrentState.UPLOADING ||
                            f.stageEnum in setOf(FileLifecycleStage.DOWNLOAD_COMPLETE, FileLifecycleStage.UPLOAD_QUEUED))
                    ) {
                        torrentHasStrandedPartial = true
                        val prevStage = f.stageEnum
                        if (prevStage in setOf(FileLifecycleStage.DOWNLOAD_COMPLETE, FileLifecycleStage.UPLOAD_QUEUED)) {
                            db.torrentFileDao().updateStage(f.id, FileLifecycleStage.DOWNLOADING.name)
                        }
                        if (localExists && actualLocalBytes in 0L until f.sizeBytes) {
                            db.torrentFileDao().updateProgress(f.id, actualLocalBytes)
                        }
                        val prevPrio = if (hash.length == 40) {
                            TorrentCloudService.restoreFilePriorityAndResume(hash, f.fileIndex)
                        } else null
                        restoredPartial++
                        AppEventLogger.warn(
                            EventCategory.FILE_COMPLETION,
                            "[FILE_RECONCILIATION] hash=$hash torrent=${torrent.name} file=#${f.fileIndex}(${f.fileName}) " +
                                "disk=$actualLocalBytes/${f.sizeBytes}B stage=${prevStage.name}->DOWNLOADING " +
                                "prio=${prevPrio ?: "OFFLINE"}->DEFAULT prevState=${torrent.stateEnum.name}"
                        )
                    }
                }

                // Update torrent state using authoritative completion guard
                val refreshedAll = db.torrentFileDao().getForTorrentSync(torrent.id)
                val verdict = TorrentCompletionGuard.evaluate(
                    downloadToCloud = torrent.downloadToCloud,
                    allFiles = refreshedAll,
                    saveDir = torrent.saveDir
                )
                if (torrentHasStrandedPartial || (verdict.hasIncompleteFiles && torrent.stateEnum == TorrentState.COMPLETED)) {
                    if (torrent.stateEnum != TorrentState.PAUSED && torrent.stateEnum != TorrentState.ERROR) {
                        db.torrentDao().updateState(torrent.id, TorrentState.DOWNLOADING.name, "")
                        AppEventLogger.warn(
                            EventCategory.FILE_COMPLETION,
                            "[FILE_RECONCILIATION] hash=$hash torrent=${torrent.name} kept active in DOWNLOADING: ${verdict.summary()}"
                        )
                    }
                } else if (torrent.downloadToCloud && verdict.status == TorrentCompletionStatus.ALL_CLOUD_VERIFIED) {
                    db.torrentDao().updateState(torrent.id, TorrentState.COMPLETED.name, "")
                } else if (!torrent.downloadToCloud && verdict.status == TorrentCompletionStatus.ALL_DIRECT_COMPLETE) {
                    db.torrentDao().updateState(torrent.id, TorrentState.COMPLETED.name, "")
                }
            }

            val summary = buildString {
                append("Synced: ")
                append("$verifiedRemote cloud verified")
                if (promotedLocal > 0) append(", $promotedLocal local ready")
                if (enqueuedUploads > 0) append(", $enqueuedUploads queued")
                if (cleanedLocal > 0) append(", $cleanedLocal cleaned")
                if (restoredPartial > 0) append(", $restoredPartial partial restored")
            }
            AppEventLogger.info(EventCategory.CLOUD, "[FILE_RECONCILIATION] Reconcile finished — $summary")
            _status.value = ReconcileStatus(
                isRunning = false,
                activeTorrentId = null,
                lastSummary = summary,
                lastCompletedAtMs = System.currentTimeMillis()
            )
            return Result.success()
        } catch (e: Exception) {
            val msg = "Verify & Sync failed: ${e.message ?: e::class.java.simpleName}"
            AppEventLogger.warn(EventCategory.CLOUD, msg)
            _status.value = ReconcileStatus(
                isRunning = false,
                activeTorrentId = null,
                lastSummary = msg,
                lastCompletedAtMs = System.currentTimeMillis()
            )
            return Result.success()
        }
    }

    private suspend fun ensureQueuedTransfer(
        db: com.example.data.AirMountDatabase,
        t: TorrentEntity,
        driveId: String,
        driveLabel: String,
        f: TorrentFileEntity,
        localFile: File,
        remotePath: String
    ): String {
        val transferId = "tor_tx_${t.infoHash.lowercase()}_${f.fileIndex}"
        val existingById = db.transferDao().getById(transferId)
        val existing = existingById ?: db.transferDao().findLatestActiveOrCompletedByTarget(driveId, remotePath)?.takeIf {
            com.example.torrent.TorrentIdentityHelper.isMatchingTorrentTransfer(
                existing = it,
                expectedTransferId = transferId,
                expectedSourcePath = localFile.absolutePath,
                expectedTargetDriveId = driveId,
                expectedTargetPath = remotePath,
                expectedSizeBytes = f.sizeBytes,
                expectedFileIndex = f.fileIndex
            )
        }
        if (existing != null) return existing.id
        db.transferDao().upsert(
            TransferEntity(
                id = transferId,
                fileName = f.fileName,
                type = TransferType.UPLOAD.name,
                status = TransferStatus.QUEUED.name,
                sourceDriveId = "torrent_sandbox",
                sourceDriveLabel = "Sandbox",
                sourcePath = localFile.absolutePath,
                targetDriveId = driveId,
                targetDriveLabel = driveLabel,
                targetPath = remotePath,
                totalBytes = f.sizeBytes,
                transferredBytes = f.uploadedBytes
            )
        )
        return transferId
    }

    companion object {
        const val KEY_TORRENT_ID = "torrent_id"
        private const val WORK_NAME_PREFIX = "reconcile_files"

        private val _status = MutableStateFlow(ReconcileStatus())
        val status: StateFlow<ReconcileStatus> = _status.asStateFlow()

        private fun sanitizeFolderSegment(raw: String): String {
            return raw.replace(Regex("[\\\\/:*?\"<>|]"), "_")
                .replace(Regex("\\s+"), " ")
                .trim()
                .trim('.')
                .take(120)
                .ifBlank { "Torrent" }
        }

        fun buildTorrentRootRemotePath(t: TorrentEntity): String {
            val base = PathUtils.fixedTorrentsBasePath(t.targetCloudPath)
            val safeTorrentName = sanitizeFolderSegment(t.name)
            return PathUtils.join(base, safeTorrentName)
        }

        fun normalizeRelativeForTorrent(t: TorrentEntity, f: TorrentFileEntity): String {
            val rel = PathUtils.sanitizeRelativePath(f.relativePath.ifBlank { f.fileName }).trimStart('/')
            val safeTorrentName = sanitizeFolderSegment(t.name)
            val first = rel.substringBefore('/', "")
            return if (first.isNotBlank() && (first.equals(t.name, ignoreCase = true) || first.equals(safeTorrentName, ignoreCase = true))) {
                rel.substringAfter('/', f.fileName)
            } else {
                rel
            }
        }

        fun enqueue(context: Context, torrentId: String? = null) {
            val uniqueName = if (torrentId.isNullOrBlank()) "${WORK_NAME_PREFIX}_all" else "${WORK_NAME_PREFIX}_$torrentId"
            val req = OneTimeWorkRequestBuilder<ReconcileWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .setInputData(workDataOf(KEY_TORRENT_ID to torrentId.orEmpty()))
                .addTag(WORK_NAME_PREFIX)
                .build()
            runCatching {
                WorkManager.getInstance(context).beginUniqueWork(
                    uniqueName,
                    ExistingWorkPolicy.REPLACE,
                    req
                ).enqueue()
            }.onFailure { err ->
                AppEventLogger.warn(EventCategory.CLOUD, "Reconcile enqueue skipped safely: ${err.message}")
            }
        }
    }
}
