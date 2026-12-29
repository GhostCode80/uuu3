package com.example.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.UserManager
import com.example.diagnostics.AppEventLogger
import com.example.diagnostics.EventCategory
import com.example.workers.BootRecoveryWorker
import com.example.workers.ServiceWatchdogWorker

/**
 * Handles device reboot, user unlock, and app update events safely across Android 11–16.
 *
 * Instead of blindly starting a `dataSync` foreground service from `BOOT_COMPLETED` (prohibited
 * on Android 15+ / API 35+), schedules persistent idempotent WorkManager recovery work via
 * [BootRecoveryWorker] so credential-encrypted storage, resume data, confirmed profiles, and
 * pending TeraBox uploads are restored safely without violating OS restrictions.
 */
class BootCompletedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in SUPPORTED_ACTIONS) return

        // Before first unlock (LOCKED_BOOT_COMPLETED), credential-encrypted Room/DataStore
        // is inaccessible. Wait for ACTION_USER_UNLOCKED / ACTION_BOOT_COMPLETED.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val um = context.getSystemService(Context.USER_SERVICE) as? UserManager
            if (um != null && !um.isUserUnlocked) {
                return
            }
        }

        AppEventLogger.init(context)
        AppEventLogger.info(
            EventCategory.SYSTEM,
            "Boot receiver triggered ($action) — scheduling idempotent recovery worker"
        )
        ServiceWatchdogWorker.schedule(context)
        runCatching {
            com.example.backup.ProfileBackupManager.cleanupInterruptedBackups(context)
        }
        BootRecoveryWorker.enqueue(
            context = context,
            reason = action,
            triggeredByBoot = action != Intent.ACTION_MY_PACKAGE_REPLACED
        )
    }

    companion object {
        val SUPPORTED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_USER_UNLOCKED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON"
        )
    }
}
