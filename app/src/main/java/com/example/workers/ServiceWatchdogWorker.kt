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
 * Periodic 15-minute watchdog that detects if Android killed TorrentCloudService
 * (e.g. SIGNALED 9 on low-RAM Tecno/HiOS devices) and restarts it to resume active
 * downloads, pending cloud uploads, and the PC Remote Control server.
 */
class ServiceWatchdogWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? AirMountApp ?: return Result.success()
        val prefs = runCatching { app.preferencesRepository.preferences.first() }.getOrNull()
            ?: return Result.success()

        val hasIncompleteWork = runCatching {
            app.database.torrentDao().getAllSync().any {
                it.stateEnum !in listOf(TorrentState.COMPLETED, TorrentState.PAUSED)
            }
        }.getOrDefault(false)

        val shouldRun = prefs.alwaysAwakeMode || hasIncompleteWork || prefs.remoteServerEnabled
        if (shouldRun && !TorrentCloudService.isServiceRunning) {
            AppEventLogger.warn(
                EventCategory.TORRENT,
                "Watchdog detected engine service was stopped — restarting automatically"
            )
            TorrentCloudService.sendAction(applicationContext, TorrentCloudService.ACTION_BOOT_RESUME)
        }
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "uk_uploader_service_watchdog"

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
