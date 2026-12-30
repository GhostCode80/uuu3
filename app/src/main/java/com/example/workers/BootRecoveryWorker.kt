package com.example.workers

import android.content.Context
import android.os.Build
import android.os.StatFs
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
import com.example.data.TorrentFilePriority
import com.example.data.TorrentState
import com.example.diagnostics.AppEventLogger
import com.example.diagnostics.EventCategory
import com.example.protocol.PathUtils
import com.example.torrent.BootRecoveryDecision
import com.example.torrent.BootRecoveryPolicy
import com.example.torrent.CompletionClaimResult
import com.example.torrent.SandboxStoragePolicy
import com.example.torrent.TorrentCloudService
import com.example.torrent.TorrentCompletionGuard
import com.example.torrent.TorrentCompletionStatus
import com.example.torrent.TorrentEngineProfile
import com.example.torrent.UploadCompletionDeduplicator
import kotlinx.coroutines.flow.first
import java.io.File

/**
 * Idempotent persistent WorkManager job responsible for safe post-reboot and watchdog recovery.
 *
 * Execution order:
 * 1. Honor `autoResumeAfterReboot` preference — exits cleanly when disabled.
 * 2. Restore the last confirmed profile (Sequential / Traditional); clears interrupted switches.
 * 3. Load Room records, reconcile ledger-uploaded files so nothing is re-downloaded.
 * 4. Re-enqueue eligible pending TeraBox uploads via `UploadScheduler` (`ExistingWorkPolicy.KEEP`).
 * 5. Evaluate storage Safe Headroom and Android 11–16 foreground-service start restrictions.
 * 6. On Android < 15 when permitted, start/resume `TorrentCloudService` cleanly.
 *    On Android 15+ (`BOOT_COMPLETED` / background `dataSync` restrictions), NEVER bypass
 *    restrictions or falsely report resumed — record honest status and post a Tap-to-Resume alert.
 */
class BootRecoveryWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? AirMountApp ?: return Result.success()
        val reason = inputData.getString(KEY_REASON).orEmpty().ifBlank { "boot_recovery" }
        val triggeredByBoot = inputData.getBoolean(KEY_TRIGGERED_BY_BOOT, true)

        return try {
            val prefs = app.preferencesRepository.preferences.first()
            // Always clean interrupted backup artifacts & keep scheduled auto-backup aligned with user prefs on boot
            runCatching {
                com.example.backup.ProfileBackupManager.cleanupInterruptedBackups(app)
                com.example.backup.BackupWorker.ensureScheduled(
                    context = app,
                    enabled = prefs.autoBackupEnabled,
                    frequency = com.example.backup.BackupFrequency.fromStored(prefs.autoBackupFrequency)
                )
            }
            if (!prefs.autoResumeAfterReboot) {
                app.preferencesRepository.setBootRecoveryState(
                    status = "Auto-resume disabled — waiting for manual start",
                    needsUserTap = false
                )
                AppEventLogger.info(EventCategory.SYSTEM, "BootRecoveryWorker ($reason): skipped (auto-resume OFF)")
                return Result.success()
            }

            // Step 1: Restore last confirmed profile; never apply an interrupted pending profile
            val (confirmedProfile, hadInterruptedSwitch) = BootRecoveryPolicy.resolveConfirmedProfile(
                storedConfirmedProfile = prefs.torrentEngineProfile,
                pendingProfile = prefs.pendingTorrentEngineProfile
            )
            if (hadInterruptedSwitch) {
                app.preferencesRepository.setPendingTorrentEngineProfile("")
                AppEventLogger.warn(
                    EventCategory.PROFILE_SWITCH,
                    "BootRecoveryWorker cleared interrupted profile switch; restored ${confirmedProfile.label}"
                )
            }
            TorrentCloudService.seedInitialProfile(confirmedProfile)

            // Step 2: Load existing Room records & reconcile ledger-verified files
            val db = app.database
            val allTorrents = db.torrentDao().getAllSync()
            val allDrives = db.driveDao().observeAll().first().associateBy { it.id }

            var recoveredUploadCount = 0
            val eligibleTorrentsToResume = mutableListOf<String>()
            var sandboxBytesEstimate = 0L

            for (t in allTorrents) {
                val hash = t.infoHash.lowercase()
                val files = db.torrentFileDao().getForTorrentSync(t.id)
                val uploadedLedger = if (hash.length == 40) {
                    db.torrentTaskLedgerDao().getUploadedIndices(hash).toSet()
                } else emptySet()

                var torrentHasStrandedPartial = false

                for (f in files) {
                    if (f.isEffectivePadding || f.priorityEnum == TorrentFilePriority.SKIP) continue
                    // Reconcile ledger -> DB so completed files are never re-downloaded
                    if (f.fileIndex in uploadedLedger && !f.cloudUploaded) {
                        db.torrentFileDao().markUploadedAndDeleted(
                            id = f.id,
                            deleted = f.localDeleted,
                            stage = if (f.localDeleted) FileLifecycleStage.COMPLETED.name else FileLifecycleStage.REMOTE_VERIFIED.name,
                            remotePath = f.remotePath
                        )
                        continue
                    }

                    val localFile = if (t.saveDir.isNotBlank()) {
                        File(t.saveDir, PathUtils.sanitizeRelativePath(f.relativePath.ifBlank { f.fileName }))
                    } else null
                    val diskExists = localFile != null && localFile.exists() && localFile.isFile
                    val actualDiskBytes = if (diskExists) localFile!!.length() else -1L
                    val physicallyComplete = TorrentCompletionGuard.isFilePhysicallyComplete(
                        actualDiskBytes = actualDiskBytes,
                        expectedBytes = f.sizeBytes,
                        diskExists = diskExists
                    )

                    // Re-enqueue eligible pending cloud uploads ONLY when physically complete on disk.
                    // Never upload partial files after reboot, and guarantee a TransferEntity exists!
                    if (t.downloadToCloud && !f.cloudUploaded && !f.isUploadVerifiedOrLater &&
                        !f.quarantined && !f.remoteConflict && hash.length == 40
                    ) {
                        val isReadyStage = f.stageEnum in setOf(
                            FileLifecycleStage.DOWNLOAD_COMPLETE,
                            FileLifecycleStage.UPLOAD_QUEUED,
                            FileLifecycleStage.UPLOADING,
                            FileLifecycleStage.REMOTE_VERIFICATION
                        ) || (f.sizeBytes > 0L && f.downloadedBytes >= f.sizeBytes)

                        if (isReadyStage && physicallyComplete && localFile != null) {
                            val drive = allDrives[t.targetDriveId]
                            if (drive != null && drive.isMounted && !drive.readOnly) {
                                val remotePath = f.remotePath.ifBlank {
                                    PathUtils.join(
                                        ReconcileWorker.buildTorrentRootRemotePath(t),
                                        ReconcileWorker.normalizeRelativeForTorrent(t, f)
                                    )
                                }
                                // Guarantee deterministic TransferEntity exists even if app died before upsert!
                                val claim = UploadCompletionDeduplicator.claimCompletionAndQueueAtomically(
                                    db = db,
                                    torrent = t,
                                    fileRowId = f.id,
                                    localFilePath = localFile.absolutePath,
                                    actualDiskBytes = actualDiskBytes,
                                    targetDriveId = drive.id,
                                    targetDriveLabel = "${drive.normalizedLetter} ${drive.name}",
                                    remotePath = remotePath,
                                    shouldQueueUpload = true
                                )
                                val transferId = when (claim) {
                                    is CompletionClaimResult.ClaimedForUpload -> claim.transferId
                                    is CompletionClaimResult.AlreadyProcessed -> {
                                        val detId = UploadCompletionDeduplicator.deterministicTransferId(hash, f.fileIndex)
                                        val existingTx = db.transferDao().getById(detId)
                                        if (existingTx != null && existingTx.status != com.example.data.TransferStatus.COMPLETED.name) {
                                            detId
                                        } else if (f.stageEnum in setOf(
                                                FileLifecycleStage.UPLOAD_QUEUED,
                                                FileLifecycleStage.UPLOADING,
                                                FileLifecycleStage.REMOTE_VERIFICATION
                                            )
                                        ) {
                                            // Repair orphaned UPLOAD_QUEUED/UPLOADING row missing its TransferEntity after crash
                                            db.transferDao().upsert(
                                                com.example.data.TransferEntity(
                                                    id = detId,
                                                    fileName = f.fileName,
                                                    type = com.example.data.TransferType.UPLOAD.name,
                                                    status = com.example.data.TransferStatus.QUEUED.name,
                                                    sourceDriveId = "torrent_sandbox",
                                                    sourceDriveLabel = "Torrent Sandbox",
                                                    sourcePath = localFile.absolutePath,
                                                    targetDriveId = drive.id,
                                                    targetDriveLabel = "${drive.normalizedLetter} ${drive.name}",
                                                    targetPath = remotePath,
                                                    totalBytes = actualDiskBytes.coerceAtLeast(f.sizeBytes)
                                                )
                                            )
                                            detId
                                        } else null
                                    }
                                    else -> null
                                }
                                if (transferId != null) {
                                    runCatching {
                                        UploadScheduler.onFileReadyForUpload(
                                            context = applicationContext,
                                            infoHash = hash,
                                            fileIndex = f.fileIndex,
                                            torrentId = t.id,
                                            transferId = transferId,
                                            driveId = drive.id,
                                            remotePath = remotePath,
                                            localPath = localFile.absolutePath,
                                            requiresWifi = prefs.wifiOnlyRemote
                                        )
                                        recoveredUploadCount++
                                    }
                                }
                            }
                        } else if (isReadyStage && !physicallyComplete &&
                            TorrentCompletionGuard.isStrandedPartial(f, diskExists, actualDiskBytes, t.downloadToCloud)
                        ) {
                            // Never upload incomplete file after reboot; restore to DOWNLOADING without deleting partial data!
                            torrentHasStrandedPartial = true
                            val prevStage = f.stageEnum
                            db.torrentFileDao().updateStage(f.id, FileLifecycleStage.DOWNLOADING.name)
                            if (diskExists && actualDiskBytes in 0L until f.sizeBytes) {
                                db.torrentFileDao().updateProgress(f.id, actualDiskBytes)
                            }
                            AppEventLogger.warn(
                                EventCategory.FILE_COMPLETION,
                                "[FILE_RECONCILIATION] boot hash=$hash torrent=${t.name} file=#${f.fileIndex}(${f.fileName}) " +
                                    "disk=$actualDiskBytes/${f.sizeBytes}B stage=${prevStage.name}->DOWNLOADING (blocked partial upload)"
                            )
                        }
                    } else if (!t.downloadToCloud &&
                        TorrentCompletionGuard.isStrandedPartial(f, diskExists, actualDiskBytes, downloadToCloud = false) &&
                        t.stateEnum == TorrentState.COMPLETED
                    ) {
                        torrentHasStrandedPartial = true
                        db.torrentFileDao().updateStage(f.id, FileLifecycleStage.DOWNLOADING.name)
                        if (diskExists && actualDiskBytes in 0L until f.sizeBytes) {
                            db.torrentFileDao().updateProgress(f.id, actualDiskBytes)
                        }
                    }
                }

                if (torrentHasStrandedPartial && t.stateEnum !in listOf(TorrentState.PAUSED, TorrentState.ERROR)) {
                    db.torrentDao().updateState(t.id, TorrentState.DOWNLOADING.name, "")
                }

                // Track eligible incomplete torrents, skipping handles already active in memory
                val isEligibleState = torrentHasStrandedPartial || t.stateEnum !in listOf(TorrentState.COMPLETED, TorrentState.PAUSED)
                val alreadyActiveHandle = hash.length == 40 && TorrentCloudService.isHandleActive(hash)
                if (isEligibleState && !alreadyActiveHandle) {
                    eligibleTorrentsToResume.add(t.id)
                }
            }

            // Step 3: Evaluate storage headroom before allowing downloads to resume
            val sandboxDir = File(applicationContext.filesDir, "torrent_sandbox")
            if (sandboxDir.exists()) {
                sandboxBytesEstimate = runCatching {
                    sandboxDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                }.getOrDefault(0L)
            }
            val freeDiskBytes = runCatching { applicationContext.filesDir.usableSpace }.getOrDefault(Long.MAX_VALUE)
            val totalPhoneBytes = runCatching {
                StatFs(applicationContext.filesDir.absolutePath).totalBytes
            }.getOrDefault(app.deviceProfile.totalStorageBytes)
            val reserveBytes = SandboxStoragePolicy.resolveProtectedReserveBytes(
                configuredSafeHeadroomMb = prefs.safeHeadroomMb,
                mandatoryFloorBytes = app.deviceProfile.minFreeReserveBytes
            )
            val storageSnapshot = SandboxStoragePolicy.computeSnapshot(
                mode = prefs.sandboxLimitModeEnum,
                manualLimitMb = prefs.torrentSandboxCapMb,
                totalPhoneStorageBytes = totalPhoneBytes,
                availablePhysicalStorageBytes = freeDiskBytes,
                currentSandboxUsageBytes = sandboxBytesEstimate,
                protectedReserveBytes = reserveBytes,
                pendingPieceWriteBytes = app.deviceProfile.maxQueuedDiskBytes.toLong(),
                mandatorySafetyFloorBytes = app.deviceProfile.minFreeReserveBytes
            )
            val storageBlocked = freeDiskBytes != Long.MAX_VALUE && freeDiskBytes < reserveBytes

            // Step 4: Evaluate compliant Android 11-16 recovery action
            val decision = BootRecoveryPolicy.evaluateRecoveryDecision(
                autoResumeEnabled = prefs.autoResumeAfterReboot,
                pendingTorrentCount = eligibleTorrentsToResume.size,
                pendingUploadCount = recoveredUploadCount,
                storageBlocked = storageBlocked,
                storageBlockReason = storageSnapshot.explanation,
                sdkInt = Build.VERSION.SDK_INT,
                isAppInForeground = TorrentCloudService.isUiInForeground,
                triggeredByBoot = triggeredByBoot
            )

            when (decision) {
                is BootRecoveryDecision.Disabled -> Unit
                is BootRecoveryDecision.NoPendingWork -> {
                    val msg = "No pending transfers to restore (${confirmedProfile.label} profile ready)"
                    app.preferencesRepository.setBootRecoveryState(msg, needsUserTap = false)
                    BootRecoveryPolicy.clearTapToResumeNotification(applicationContext)
                    AppEventLogger.info(EventCategory.SYSTEM, "BootRecoveryWorker ($reason): $msg")
                }
                is BootRecoveryDecision.BlockedByStoragePressure -> {
                    val msg = "Recovery paused — free phone storage is below Safe Headroom (${SandboxStoragePolicy.formatGbTrim(reserveBytes)})"
                    app.preferencesRepository.setBootRecoveryState(msg, needsUserTap = true)
                    BootRecoveryPolicy.postTapToResumeNotification(
                        context = applicationContext,
                        title = "Water Drive Live — Recovery paused",
                        body = "$msg. Free space and tap to review."
                    )
                    AppEventLogger.warn(EventCategory.STORAGE, "BootRecoveryWorker ($reason): $msg")
                }
                is BootRecoveryDecision.ReconcileAndNotifyTapToResume -> {
                    val uploadNote = if (decision.uploadCount > 0) {
                        " Queued ${decision.uploadCount} upload(s) via WorkManager."
                    } else ""
                    val msg = "${decision.reason}$uploadNote"
                    app.preferencesRepository.setBootRecoveryState(msg, needsUserTap = true)
                    BootRecoveryPolicy.postTapToResumeNotification(
                        context = applicationContext,
                        title = "Tap to resume ${decision.torrentCount} download(s)",
                        body = msg
                    )
                    AppEventLogger.info(EventCategory.SYSTEM, "BootRecoveryWorker ($reason): $msg")
                }
                is BootRecoveryDecision.ResumeDirectly -> {
                    if (decision.torrentCount > 0) {
                        val started = TorrentCloudService.startForRecovery(applicationContext)
                        if (started) {
                            val msg = "Resumed ${decision.torrentCount} torrent(s) & ${decision.uploadCount} upload(s) (${confirmedProfile.label})"
                            app.preferencesRepository.setBootRecoveryState(msg, needsUserTap = false)
                            BootRecoveryPolicy.clearTapToResumeNotification(applicationContext)
                            AppEventLogger.info(EventCategory.SYSTEM, "BootRecoveryWorker ($reason): $msg")
                        } else {
                            val msg = "Tap to resume ${decision.torrentCount} torrent(s) — Android restricted background start"
                            app.preferencesRepository.setBootRecoveryState(msg, needsUserTap = true)
                            BootRecoveryPolicy.postTapToResumeNotification(
                                context = applicationContext,
                                title = "Tap to resume downloads",
                                body = msg
                            )
                            AppEventLogger.warn(EventCategory.SYSTEM, "BootRecoveryWorker ($reason): $msg")
                        }
                    } else {
                        val msg = "Recovered ${decision.uploadCount} pending upload(s) via WorkManager"
                        app.preferencesRepository.setBootRecoveryState(msg, needsUserTap = false)
                        BootRecoveryPolicy.clearTapToResumeNotification(applicationContext)
                        AppEventLogger.info(EventCategory.SYSTEM, "BootRecoveryWorker ($reason): $msg")
                    }
                }
            }
            Result.success()
        } catch (e: Exception) {
            AppEventLogger.warn(EventCategory.SYSTEM, "BootRecoveryWorker error: ${e::class.java.simpleName}: ${e.message}")
            Result.success()
        }
    }

    companion object {
        const val KEY_REASON = "reason"
        const val KEY_TRIGGERED_BY_BOOT = "triggered_by_boot"
        const val UNIQUE_WORK_NAME = "galii_boot_recovery"

        fun enqueue(
            context: Context,
            reason: String,
            triggeredByBoot: Boolean = true
        ) {
            val req = OneTimeWorkRequestBuilder<BootRecoveryWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
                        .build()
                )
                .setInputData(
                    workDataOf(
                        KEY_REASON to reason,
                        KEY_TRIGGERED_BY_BOOT to triggeredByBoot
                    )
                )
                .addTag(UNIQUE_WORK_NAME)
                .build()
            runCatching {
                WorkManager.getInstance(context).enqueueUniqueWork(
                    UNIQUE_WORK_NAME,
                    ExistingWorkPolicy.KEEP,
                    req
                )
            }.onFailure { err ->
                AppEventLogger.warn(EventCategory.SYSTEM, "BootRecoveryWorker enqueue failed: ${err.message}")
            }
        }
    }
}
