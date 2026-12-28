package com.example.workers

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.AirMountApp
import com.example.data.TorrentState
import com.example.diagnostics.AppEventLogger
import com.example.diagnostics.EventCategory
import com.example.torrent.TorrentCloudService
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

/**
 * Periodic 15-minute watchdog that detects if Android killed TorrentCloudService while
 * eligible work remains and delegates compliant recovery to [BootRecoveryWorker] instead of
 * forcing prohibited background `startForegroundService()` calls on Android 12–16+.
 */
class ServiceWatchdogWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? AirMountApp ?: return Result.success()
        val prefs = runCatching { app.preferencesRepository.preferences.first() }.getOrNull()
            ?: return Result.success()

        if (!prefs.keepTransfersActive && !prefs.autoResumeAfterReboot && !prefs.remoteServerEnabled) {
            return Result.success()
        }

        val hasIncompleteWork = runCatching {
            app.database.torrentDao().getAllSync().any {
                it.stateEnum !in listOf(TorrentState.COMPLETED, TorrentState.PAUSED)
            }
        }.getOrDefault(false)

        val shouldRecover = (hasIncompleteWork && (prefs.keepTransfersActive || prefs.autoResumeAfterReboot)) ||
            prefs.remoteServerEnabled
        if (shouldRecover && !TorrentCloudService.isServiceRunning) {
            AppEventLogger.info(
                EventCategory.TORRENT,
                "Watchdog detected engine stopped with active work — scheduling compliant recovery"
            )
            BootRecoveryWorker.enqueue(
                context = applicationContext,
                reason = "periodic_watchdog",
                triggeredByBoot = false
            )
        }
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "galii_service_watchdog"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<ServiceWatchdogWorker>(15, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
                        .build()
                )
                .build()
            runCatching {
                WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request
                )
            }
        }
    }
}
