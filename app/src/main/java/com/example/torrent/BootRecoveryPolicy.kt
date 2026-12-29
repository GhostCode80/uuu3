package com.example.torrent

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R

sealed class BootRecoveryDecision {
    data object Disabled : BootRecoveryDecision()
    data object NoPendingWork : BootRecoveryDecision()
    data class BlockedByStoragePressure(val reason: String) : BootRecoveryDecision()
    data class ResumeDirectly(val torrentCount: Int, val uploadCount: Int) : BootRecoveryDecision()
    data class ReconcileAndNotifyTapToResume(
        val torrentCount: Int,
        val uploadCount: Int,
        val reason: String
    ) : BootRecoveryDecision()
}

/**
 * Pure, unit-testable policy governing Android 11–16 foreground service persistence,
 * active-only WakeLock/WifiLock management, and compliant post-reboot recovery.
 *
 * Strictly respects:
 * - Android 12+ (API 31) background foreground-service launch restrictions.
 * - Android 15+ (API 35) BOOT_COMPLETED prohibition for `dataSync` foreground services.
 * - Safe storage reserve enforcement before resuming torrent downloads.
 * - Honest user notification when a tap is required to resume instead of faking status.
 */
object BootRecoveryPolicy {
    const val EXTRA_TAP_TO_RESUME = "com.example.extra.TAP_TO_RESUME"
    const val DATA_SYNC_TIMEOUT_MARKER = "dataSync"
    const val DATA_SYNC_TIMEOUT_PAUSE_MESSAGE =
        "Paused by Android's shared 6-hour background dataSync limit — progress, priorities, trackers & cloud uploads saved. Open the app to reset the allowance and resume."
    private const val RECOVERY_CHANNEL_ID = "galii_recovery_alerts"
    private const val RECOVERY_NOTIF_ID = 6401
    private const val TIMEOUT_PREFS_NAME = "galii_timeout_marker"
    private const val KEY_TIMEOUT_PENDING = "timeout_pending"
    private const val KEY_TIMEOUT_MESSAGE = "timeout_message"
    private const val KEY_TIMEOUT_TS_MS = "timeout_ts_ms"

    /**
     * Accurately describes OS background execution limits without overclaiming
     * guaranteed unlimited background downloads on Android 11–14.
     */
    fun describeBackgroundLimits(sdkInt: Int = Build.VERSION.SDK_INT): String {
        return if (sdkInt >= 35) {
            "Android ${if (sdkInt >= 36) "16+" else "15"} enforces a shared 6-hour-per-24h background dataSync allowance across all foreground dataSync work. Opening the app resets this allowance. Doze, battery optimizations, and memory limits still apply."
        } else {
            "Android 11–14 does not enforce the Android 15 six-hour dataSync timeout, but unlimited background execution is not guaranteed: Doze, battery optimizations, OEM task killers, memory limits, and Android 12+ background start restrictions still apply."
        }
    }

    /**
     * Synchronously persists a tiny timeout recovery flag using `commit()` (~1 ms, no Room,
     * no network, no DataStore coroutine) so immediate process kill after `onTimeout()` +
     * `stopSelf()` cannot lose the recovery state.
     */
    fun persistTimeoutMarkerSync(
        context: Context,
        message: String = DATA_SYNC_TIMEOUT_PAUSE_MESSAGE,
        timestampMs: Long = System.currentTimeMillis()
    ) {
        val appCtx = context.applicationContext ?: return
        runCatching {
            appCtx.getSharedPreferences(TIMEOUT_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_TIMEOUT_PENDING, true)
                .putString(KEY_TIMEOUT_MESSAGE, message)
                .putLong(KEY_TIMEOUT_TS_MS, timestampMs)
                .commit()
        }
    }

    fun readPendingTimeoutMarkerSync(context: Context): String? {
        val appCtx = context.applicationContext ?: return null
        return runCatching {
            val sp = appCtx.getSharedPreferences(TIMEOUT_PREFS_NAME, Context.MODE_PRIVATE)
            if (sp.getBoolean(KEY_TIMEOUT_PENDING, false)) {
                sp.getString(KEY_TIMEOUT_MESSAGE, DATA_SYNC_TIMEOUT_PAUSE_MESSAGE)
                    ?.takeIf { it.isNotBlank() } ?: DATA_SYNC_TIMEOUT_PAUSE_MESSAGE
            } else {
                null
            }
        }.getOrNull()
    }

    fun clearTimeoutMarkerSync(context: Context) {
        val appCtx = context.applicationContext ?: return
        runCatching {
            appCtx.getSharedPreferences(TIMEOUT_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit()
        }
    }

    /**
     * Returns true when a stored recovery status indicates a clean pause triggered by
     * Android 15+ `dataSync` foreground-service timeout (safe to auto-resume once the
     * user brings the app back into the foreground). Never matches storage-pressure pauses.
     */
    fun isDataSyncTimeoutPauseReason(status: String): Boolean {
        if (status.isBlank()) return false
        if (status.contains("Safe Headroom", ignoreCase = true) ||
            status.contains("storage", ignoreCase = true) && status.contains("low", ignoreCase = true)
        ) {
            return false
        }
        return status.contains(DATA_SYNC_TIMEOUT_MARKER, ignoreCase = true) ||
            status.contains("6-hour background", ignoreCase = true)
    }

    /**
     * Android 15 (API 35) prohibits starting a `dataSync` foreground service from BOOT_COMPLETED.
     */
    fun canStartDataSyncFgsFromBoot(sdkInt: Int = Build.VERSION.SDK_INT): Boolean = sdkInt < 35

    /**
     * Android 12+ (API 31) restricts starting foreground services from the background unless the
     * app is visible/foreground or holds a temporary system exemption.
     */
    fun canStartDataSyncFgsFromBackground(
        sdkInt: Int = Build.VERSION.SDK_INT,
        isAppInForeground: Boolean
    ): Boolean = isAppInForeground || sdkInt < 31

    /**
     * Holds WakeLock / WifiLock ONLY while legitimately transferring (or when the user
     * explicitly enabled the LAN PC Remote Control server). Never holds a permanent lock
     * while completely idle.
     */
    fun shouldAcquireTransferLocks(
        keepTransfersActive: Boolean,
        legacyWakeLockEnabled: Boolean,
        hasActiveWork: Boolean,
        remoteServerRunning: Boolean
    ): Boolean {
        val activeWorkExists = hasActiveWork || remoteServerRunning
        return activeWorkExists && (keepTransfersActive || legacyWakeLockEnabled)
    }

    /**
     * Returns the confirmed engine profile while ignoring any interrupted/unconfirmed switch.
     */
    fun resolveConfirmedProfile(
        storedConfirmedProfile: String,
        pendingProfile: String
    ): Pair<TorrentEngineProfile, Boolean> {
        val confirmed = TorrentEngineProfile.fromStored(storedConfirmedProfile)
        val hadInterruptedSwitch = pendingProfile.isNotBlank()
        return confirmed to hadInterruptedSwitch
    }

    /**
     * Classifies whether a startForegroundService failure represents an Android background/boot
     * restriction where we must reconcile safely and ask the user to tap instead of retrying blindly.
     */
    fun isForegroundServiceRestrictionError(err: Throwable): Boolean {
        val name = err::class.java.simpleName
        return name == "ForegroundServiceStartNotAllowedException" ||
            err is SecurityException ||
            (err is IllegalStateException && (
                err.message?.contains("Not allowed to start service", ignoreCase = true) == true ||
                    err.message?.contains("background", ignoreCase = true) == true ||
                    err.message?.contains("dataSync", ignoreCase = true) == true
                ))
    }

    /**
     * Evaluates the compliant post-reboot / watchdog recovery action without attempting
     * to bypass Android 12–16 restrictions.
     */
    fun evaluateRecoveryDecision(
        autoResumeEnabled: Boolean,
        pendingTorrentCount: Int,
        pendingUploadCount: Int,
        storageBlocked: Boolean,
        storageBlockReason: String = "",
        sdkInt: Int = Build.VERSION.SDK_INT,
        isAppInForeground: Boolean = false,
        triggeredByBoot: Boolean = true
    ): BootRecoveryDecision {
        if (!autoResumeEnabled) return BootRecoveryDecision.Disabled
        if (pendingTorrentCount <= 0 && pendingUploadCount <= 0) {
            return BootRecoveryDecision.NoPendingWork
        }
        // Only downloads need local disk reserve; if only cloud uploads remain, they can proceed safely
        if (storageBlocked && pendingTorrentCount > 0) {
            return BootRecoveryDecision.BlockedByStoragePressure(
                storageBlockReason.ifBlank { "Free phone storage is below Safe Headroom" }
            )
        }
        if (pendingTorrentCount <= 0) {
            // Uploads are recovered via WorkManager without needing a boot dataSync FGS launch
            return BootRecoveryDecision.ResumeDirectly(torrentCount = 0, uploadCount = pendingUploadCount)
        }
        val canStartFgs = if (triggeredByBoot) {
            canStartDataSyncFgsFromBoot(sdkInt) && canStartDataSyncFgsFromBackground(sdkInt, isAppInForeground)
        } else {
            canStartDataSyncFgsFromBackground(sdkInt, isAppInForeground)
        }
        return if (canStartFgs) {
            BootRecoveryDecision.ResumeDirectly(
                torrentCount = pendingTorrentCount,
                uploadCount = pendingUploadCount
            )
        } else {
            val reason = if (sdkInt >= 35) {
                "Android ${if (sdkInt >= 36) "16+" else "15"} limits automatic background start after reboot — tap to resume $pendingTorrentCount torrent(s)."
            } else {
                "Android restricted automatic background start — tap to resume $pendingTorrentCount torrent(s)."
            }
            BootRecoveryDecision.ReconcileAndNotifyTapToResume(
                torrentCount = pendingTorrentCount,
                uploadCount = pendingUploadCount,
                reason = reason
            )
        }
    }

    /**
     * Posts a clear, honest actionable notification asking the user to tap to resume
     * when Android restricts automatic foreground service startup or stops it on timeout.
     */
    fun postTapToResumeNotification(
        context: Context,
        title: String,
        body: String
    ) {
        val appCtx = context.applicationContext ?: return
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                if (nm.getNotificationChannel(RECOVERY_CHANNEL_ID) == null) {
                    nm.createNotificationChannel(
                        NotificationChannel(
                            RECOVERY_CHANNEL_ID,
                            "Transfer Recovery Alerts",
                            NotificationManager.IMPORTANCE_DEFAULT
                        ).apply {
                            description = "Alerts when a tap is needed to resume downloads after reboot or Android time limits"
                        }
                    )
                }
            }
        }
        val canPost = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(appCtx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!canPost) return

        runCatching {
            val openIntent = Intent(appCtx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(EXTRA_TAP_TO_RESUME, true)
            }
            val pi = PendingIntent.getActivity(
                appCtx,
                RECOVERY_NOTIF_ID,
                openIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notification = NotificationCompat.Builder(appCtx, RECOVERY_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_torrent)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .setContentIntent(pi)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .build()
            nm.notify(RECOVERY_NOTIF_ID, notification)
        }
    }

    fun clearTapToResumeNotification(context: Context) {
        val appCtx = context.applicationContext ?: return
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { nm.cancel(RECOVERY_NOTIF_ID) }
    }
}
