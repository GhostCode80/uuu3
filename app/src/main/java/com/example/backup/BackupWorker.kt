package com.example.backup

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.AirMountApp
import com.example.R
import com.example.diagnostics.AppEventLogger
import com.example.diagnostics.BlackBoxCategory
import com.example.diagnostics.BlackBoxLogger
import com.example.diagnostics.DiagnosticEventNames
import com.example.diagnostics.DiagnosticOutcome
import com.example.diagnostics.DiagnosticSeverity
import com.example.diagnostics.EventCategory
import com.example.ui.components.formatBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

/**
 * Persistent periodic WorkManager worker for automatic complete profile backups
 * (default: every 6 hours, configurable in Settings).
 *
 * Guarantees:
 * - Uses unique periodic work (`airdrive_auto_backup_periodic`) so duplicate workers cannot exist.
 * - Survives app closure and device reboot (re-registered safely in `AirMountApp` and `BootCompletedReceiver`).
 * - Never overlaps with manual or another automatic backup (`ProfileBackupManager` mutex + lock file).
 * - Uses foreground `dataSync` notification when permitted by Android OS for large backups.
 * - Validates manifest + SHA-256 checksums BEFORE reporting success or pruning old backups.
 * - Never overwrites `lastBackupTimestampMs` or `lastBackupSizeBytes` on failure/interruption.
 * - Explicitly detects revoked/unavailable SAF folder permissions (never silently falls back to cacheDir).
 * - Notifies the user on automatic backup success or failure.
 */
class BackupWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo =
        createForegroundInfo("Creating scheduled profile backup…", indeterminate = true)

    private fun createForegroundInfo(text: String, indeterminate: Boolean = true, progressPct: Int = 0): ForegroundInfo {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                val nm = applicationContext.getSystemService(NotificationManager::class.java)
                if (nm?.getNotificationChannel(PROGRESS_CHANNEL_ID) == null) {
                    nm?.createNotificationChannel(
                        NotificationChannel(
                            PROGRESS_CHANNEL_ID,
                            "Backup Progress",
                            NotificationManager.IMPORTANCE_LOW
                        ).apply {
                            description = "Shows progress while creating a profile backup archive"
                        }
                    )
                }
            }
        }
        val notification = NotificationCompat.Builder(applicationContext, PROGRESS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_torrent)
            .setContentTitle("Water Drive Live — Automatic Backup")
            .setContentText(text)
            .setProgress(100, progressPct.coerceIn(0, 100), indeterminate)
            .setOngoing(true)
            .setSilent(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(PROGRESS_NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(PROGRESS_NOTIF_ID, notification)
        }
    }

    override suspend fun doWork(): Result {
        val app = applicationContext as? AirMountApp ?: return Result.failure()
        val prefs = runCatching { app.preferencesRepository.preferences.first() }.getOrNull()
            ?: return Result.retry()

        val freq = BackupFrequency.fromStored(prefs.autoBackupFrequency)
        if (!prefs.autoBackupEnabled) {
            return Result.success()
        }

        // Update estimated next scheduled run right away
        val nowMs = System.currentTimeMillis()
        runCatching {
            app.preferencesRepository.setNextBackupTimestampMs(computeNextEstimateMs(nowMs, freq))
        }

        // Prevent overlap cleanly if a manual backup or another worker run is already active
        if (ProfileBackupManager.isBackupRunning()) {
            AppEventLogger.info(EventCategory.SYSTEM, "Auto-backup deferred: another backup is currently running")
            return Result.retry()
        }
        BlackBoxLogger.logStructured(
            eventName = DiagnosticEventNames.BACKUP_WORKER_STARTED,
            severity = DiagnosticSeverity.INFO,
            category = BlackBoxCategory.SYSTEM,
            component = "BACKUP_WORKER",
            operation = "auto_backup",
            outcome = DiagnosticOutcome.STARTED,
            retryAttempt = runAttemptCount,
            message = "Auto-backup worker started attempt=${runAttemptCount + 1} freq=${freq.name}",
            meta = mapOf("freq" to freq.name, "attempt" to (runAttemptCount + 1), "max_retained" to prefs.autoBackupMaxRetained)
        )

        if (isStopped) return Result.retry()

        // On Android 15/16 (API 35+), `dataSync` shares a 6-hour-per-24h FGS budget across
        // TorrentCloudService, AutoUploadWorker, and BackupWorker. Profile backups are short
        // and fit within WorkManager's standard 10-minute window, so promote to foreground
        // only when permitted and not contending with an active torrent `dataSync` FGS.
        val shouldTryForeground = com.example.torrent.DataSyncQuotaTracker.shouldPromoteWorkerToDataSyncFgs(
            component = com.example.torrent.DataSyncComponent.BACKUP_WORKER
        )
        var promotedToDataSyncFgs = false
        if (shouldTryForeground) {
            try {
                setForeground(createForegroundInfo("Snapshotting database & metadata…", indeterminate = true))
                com.example.torrent.DataSyncQuotaTracker.onSessionStarted(com.example.torrent.DataSyncComponent.BACKUP_WORKER)
                promotedToDataSyncFgs = true
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Exception) {
                val reason = "${err::class.java.simpleName}: ${err.message.orEmpty()}"
                com.example.torrent.DataSyncQuotaTracker.onForegroundStartRejected(
                    com.example.torrent.DataSyncComponent.BACKUP_WORKER,
                    reason
                )
                AppEventLogger.info(
                    EventCategory.SYSTEM,
                    "Auto-backup running in standard WorkManager window ($reason)"
                )
            }
        }

        // Clean up any leftover staging/temp artifacts from an earlier interrupted run
        ProfileBackupManager.cleanupInterruptedBackups(app)

        return try {
            if (isStopped) return Result.retry()
            // Automatic unattended backups never embed a plaintext password; credentials are only
            // encrypted when the user initiates a manual export with their password.
            val exportRes = ProfileBackupManager.exportToInternalBackup(
                context = app,
                db = app.database,
                prefsRepo = app.preferencesRepository,
                options = BackupExportOptions(
                    includeDiagnostics = prefs.autoBackupIncludeDiagnostics,
                    encryptCredentials = false,
                    trigger = BackupTrigger.AUTO,
                    allowOverwrite = false
                ),
                maxRetained = prefs.autoBackupMaxRetained
            )

            val backup = exportRes.getOrElse { err ->
                if (err is ProfileBackupManager.BackupAlreadyRunningException) {
                    return Result.retry()
                }
                val reason = err.message ?: "Unknown backup error"
                AppEventLogger.warn(EventCategory.SYSTEM, "Auto-backup failed (attempt ${runAttemptCount + 1}): $reason")
                if (runAttemptCount >= MAX_RETRY_ATTEMPTS - 1) {
                    BackupNotifier.notifyFailure(
                        app,
                        "Automatic Backup Failed",
                        "Could not create profile backup: $reason. Previous valid backups were preserved."
                    )
                    return Result.failure()
                }
                return Result.retry()
            }

            // Optional secondary SAF mirror folder — verify persisted permissions & read-back SHA-256!
            val warnings = mutableListOf<String>()
            val destUriStr = prefs.autoBackupDestinationUri
            if (destUriStr.isNotBlank()) {
                val mirrorRes = ProfileBackupManager.mirrorToSafFolder(
                    context = app,
                    sourceFile = backup.file,
                    treeUriStr = destUriStr,
                    enforcePersistedPermission = true
                )
                mirrorRes.onSuccess {
                    BlackBoxLogger.logStructured(
                        eventName = DiagnosticEventNames.BACKUP_SAF_MIRROR_COMPLETED,
                        severity = DiagnosticSeverity.INFO,
                        category = BlackBoxCategory.SYSTEM,
                        component = "BACKUP_WORKER",
                        operation = "saf_mirror",
                        outcome = DiagnosticOutcome.SUCCESS,
                        message = "SAF backup mirror verified bytes=${backup.sizeBytes}",
                        meta = mapOf("bytes" to backup.sizeBytes, "verified" to true)
                    )
                    runCatching {
                        app.preferencesRepository.setLastSafBackupInfo(
                            timestampMs = backup.manifest.createdAtMs,
                            sizeBytes = backup.sizeBytes,
                            fileName = backup.file.name,
                            status = "Verified • SHA-256 OK",
                            verified = true
                        )
                    }
                    BackupHistoryStore.append(
                        app,
                        BackupHistoryEntry(
                            id = java.util.UUID.randomUUID().toString(),
                            timestampMs = System.currentTimeMillis(),
                            trigger = BackupTrigger.AUTO,
                            status = BackupHistoryStatus.SUCCESS,
                            fileName = backup.file.name,
                            sizeBytes = backup.sizeBytes,
                            destination = "External SAF Folder",
                            verified = true,
                            message = "Mirrored & SHA-256 verified"
                        )
                    )
                }.onFailure { err ->
                    val msg = "SAF mirror failed: ${err.message}"
                    warnings.add(msg)
                    BlackBoxLogger.logStructured(
                        eventName = DiagnosticEventNames.BACKUP_SAF_MIRROR_FAILED,
                        severity = DiagnosticSeverity.WARN,
                        category = BlackBoxCategory.SYSTEM,
                        component = "BACKUP_WORKER",
                        operation = "saf_mirror",
                        outcome = DiagnosticOutcome.FAILURE,
                        errorClass = err::class.java.simpleName,
                        message = "SAF backup mirror failed: ${err::class.java.simpleName}"
                    )
                    runCatching { app.preferencesRepository.recordSafBackupFailure("FAILED: ${err.message}") }
                    AppEventLogger.warn(EventCategory.SYSTEM, "Auto-backup $msg")
                    BackupHistoryStore.append(
                        app,
                        BackupHistoryEntry(
                            id = java.util.UUID.randomUUID().toString(),
                            timestampMs = System.currentTimeMillis(),
                            trigger = BackupTrigger.AUTO,
                            status = BackupHistoryStatus.FAILED,
                            fileName = backup.file.name,
                            sizeBytes = backup.sizeBytes,
                            destination = "External SAF Folder",
                            verified = false,
                            message = msg
                        )
                    )
                }
            }

            // Optional secondary Cloud Drive mirror (using existing DriveClientFactory/CloudProvider)
            val cloudDriveId = prefs.autoBackupCloudDriveId
            if (cloudDriveId.isNotBlank()) {
                val cloudRes = ProfileBackupManager.mirrorToCloudDrive(
                    context = app,
                    db = app.database,
                    sourceFile = backup.file,
                    driveId = cloudDriveId,
                    remoteFolderPath = prefs.autoBackupCloudFolderPath
                )
                cloudRes.onSuccess {
                    BlackBoxLogger.logStructured(
                        eventName = DiagnosticEventNames.BACKUP_CLOUD_MIRROR_RESULT,
                        severity = DiagnosticSeverity.INFO,
                        category = BlackBoxCategory.SYSTEM,
                        component = "BACKUP_WORKER",
                        operation = "cloud_mirror",
                        outcome = DiagnosticOutcome.SUCCESS,
                        message = "Cloud backup mirror completed bytes=${backup.sizeBytes}",
                        meta = mapOf("bytes" to backup.sizeBytes)
                    )
                }.onFailure { err ->
                    val msg = "Cloud mirror failed: ${err.message}"
                    warnings.add(msg)
                    BlackBoxLogger.logStructured(
                        eventName = DiagnosticEventNames.BACKUP_CLOUD_MIRROR_RESULT,
                        severity = DiagnosticSeverity.WARN,
                        category = BlackBoxCategory.SYSTEM,
                        component = "BACKUP_WORKER",
                        operation = "cloud_mirror",
                        outcome = DiagnosticOutcome.FAILURE,
                        errorClass = err::class.java.simpleName,
                        message = "Cloud backup mirror failed: ${err::class.java.simpleName}"
                    )
                    AppEventLogger.warn(EventCategory.SYSTEM, "Auto-backup $msg")
                    BackupHistoryStore.append(
                        app,
                        BackupHistoryEntry(
                            id = java.util.UUID.randomUUID().toString(),
                            timestampMs = System.currentTimeMillis(),
                            trigger = BackupTrigger.AUTO,
                            status = BackupHistoryStatus.FAILED,
                            fileName = backup.file.name,
                            sizeBytes = backup.sizeBytes,
                            destination = "Cloud Drive",
                            verified = false,
                            message = msg
                        )
                    )
                }
            }

            val finishNow = System.currentTimeMillis()
            runCatching {
                app.preferencesRepository.setNextBackupTimestampMs(computeNextEstimateMs(finishNow, freq))
            }

            if (warnings.isEmpty()) {
                BackupNotifier.notifySuccess(
                    app,
                    "Automatic Backup Verified",
                    "Saved ${backup.file.name} (${formatBytes(backup.sizeBytes)}). ${backup.manifest.torrentCount} torrent(s), ${backup.manifest.driveCount} drive(s)."
                )
            } else {
                BackupNotifier.notifyFailure(
                    app,
                    "Backup Saved Locally (Mirror Warning)",
                    "Local backup verified (${formatBytes(backup.sizeBytes)}), but: ${warnings.joinToString("; ")}"
                )
            }
            Result.success()
        } catch (ce: CancellationException) {
            // Worker interrupted by OS (Doze, process kill, battery saver) — staging already cleaned
            BlackBoxLogger.logStructured(
                eventName = DiagnosticEventNames.BACKUP_INTERRUPTED,
                severity = DiagnosticSeverity.INFO,
                category = BlackBoxCategory.SYSTEM,
                component = "BACKUP_WORKER",
                operation = "auto_backup",
                outcome = DiagnosticOutcome.CANCELLED,
                reasonCode = "cancellation_exception",
                message = "Auto-backup worker interrupted safely"
            )
            AppEventLogger.warn(EventCategory.SYSTEM, "Auto-backup worker interrupted — safe to retry")
            throw ce
        } finally {
            if (promotedToDataSyncFgs) {
                com.example.torrent.DataSyncQuotaTracker.onSessionStopped(com.example.torrent.DataSyncComponent.BACKUP_WORKER)
            }
        }
    }

    data class ScheduledWorkSnapshot(
        val isScheduled: Boolean,
        val stateLabel: String,
        val intervalHours: Long,
        val nextRunEstimateMs: Long
    )

    companion object {
        const val UNIQUE_WORK_NAME = "airdrive_auto_backup_periodic"
        const val WORK_TAG = "auto_backup"
        const val DEFAULT_INTERVAL_HOURS = 6L
        const val MAX_RETRY_ATTEMPTS = 3
        private const val PROGRESS_CHANNEL_ID = "galii_backup_progress"
        private const val PROGRESS_NOTIF_ID = 6600

        fun computeNextEstimateMs(nowMs: Long, frequency: BackupFrequency): Long =
            nowMs + frequency.intervalHours * 3_600_000L

        fun buildPeriodicRequest(frequency: BackupFrequency): PeriodicWorkRequest =
            PeriodicWorkRequestBuilder<BackupWorker>(
                frequency.intervalHours,
                TimeUnit.HOURS
            )
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
                        .build()
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                .addTag(WORK_TAG)
                .build()

        /**
         * Updates or cancels the unique periodic backup schedule (use when user toggles ON/OFF
         * or changes the interval in Settings).
         */
        fun schedule(
            context: Context,
            enabled: Boolean,
            frequency: BackupFrequency,
            updateExisting: Boolean = true
        ) {
            val wm = runCatching { WorkManager.getInstance(context) }.getOrNull() ?: return
            if (!enabled) {
                wm.cancelUniqueWork(UNIQUE_WORK_NAME)
                return
            }
            val policy = if (updateExisting) {
                ExistingPeriodicWorkPolicy.UPDATE
            } else {
                ExistingPeriodicWorkPolicy.KEEP
            }
            wm.enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                policy,
                buildPeriodicRequest(frequency)
            )
        }

        /**
         * Idempotently ensures the periodic backup worker is registered on app start or reboot
         * WITHOUT resetting the existing 6-hour timer if already scheduled.
         */
        fun ensureScheduled(
            context: Context,
            enabled: Boolean,
            frequency: BackupFrequency
        ) {
            schedule(context, enabled, frequency, updateExisting = false)
        }

        /**
         * Queries the real WorkManager state for [UNIQUE_WORK_NAME] safely.
         */
        fun queryWorkSnapshot(
            context: Context,
            frequency: BackupFrequency,
            fallbackNextMs: Long
        ): ScheduledWorkSnapshot {
            return runCatching {
                val wm = WorkManager.getInstance(context)
                val infos = wm.getWorkInfosForUniqueWork(UNIQUE_WORK_NAME).get(2, TimeUnit.SECONDS)
                val active = infos.firstOrNull {
                    it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING
                }
                if (active != null) {
                    val nextEstimate = if (active.nextScheduleTimeMillis > 0L && active.nextScheduleTimeMillis < Long.MAX_VALUE / 2) {
                        active.nextScheduleTimeMillis
                    } else {
                        fallbackNextMs
                    }
                    ScheduledWorkSnapshot(
                        isScheduled = true,
                        stateLabel = active.state.name,
                        intervalHours = frequency.intervalHours,
                        nextRunEstimateMs = nextEstimate
                    )
                } else {
                    ScheduledWorkSnapshot(
                        isScheduled = false,
                        stateLabel = infos.firstOrNull()?.state?.name ?: "NOT_SCHEDULED",
                        intervalHours = frequency.intervalHours,
                        nextRunEstimateMs = 0L
                    )
                }
            }.getOrDefault(
                ScheduledWorkSnapshot(
                    isScheduled = false,
                    stateLabel = "UNAVAILABLE",
                    intervalHours = frequency.intervalHours,
                    nextRunEstimateMs = fallbackNextMs
                )
            )
        }
    }
}
