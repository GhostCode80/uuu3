package com.example.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.UserManager
import com.example.diagnostics.AppEventLogger
import com.example.diagnostics.EventCategory
import com.example.torrent.TorrentCloudService
import com.example.workers.ServiceWatchdogWorker

/**
 * Automatically starts the Foreground Service, PC Remote Control server, and resumes
 * incomplete torrents/uploads whenever the device restarts (including Tecno/HiOS quick boot).
 */
class BootCompletedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in SUPPORTED_ACTIONS) return

        // On LOCKED_BOOT_COMPLETED before first unlock, credential-encrypted Room/DataStore
        // is not yet accessible; wait for BOOT_COMPLETED after unlock.
        if (action == Intent.ACTION_LOCKED_BOOT_COMPLETED && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val um = context.getSystemService(Context.USER_SERVICE) as? UserManager
            if (um != null && !um.isUserUnlocked) {
                return
            }
        }

        AppEventLogger.init(context)
        AppEventLogger.info(EventCategory.SYSTEM, "Boot receiver triggered ($action) — resuming engine")
        ServiceWatchdogWorker.schedule(context)
        TorrentCloudService.sendAction(context, TorrentCloudService.ACTION_BOOT_RESUME)
    }

    companion object {
        private val SUPPORTED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON"
        )
    }
}
