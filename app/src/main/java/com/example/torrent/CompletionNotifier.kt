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

/**
 * Manages lightweight completion notifications in the Android system tray,
 * automatically dismissing older notifications so strictly the newest 5 remain.
 * Never touches any cloud drive or remote file.
 */
object CompletionNotifier {
    const val MAX_COMPLETED_HISTORY = 5
    private const val CHANNEL_ID = "airmount_completions"
    private const val PREFS_NAME = "completion_notif_prefs"
    private const val KEY_IDS = "active_notif_ids"
    private const val KEY_NEXT_ID = "next_notif_id"
    private const val BASE_ID = 5000
    private const val ID_RANGE = 1000

    private val lock = Any()

    private fun ensureChannel(context: Context, nm: NotificationManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    nm.createNotificationChannel(
                        NotificationChannel(
                            CHANNEL_ID,
                            "Completed Uploads & Downloads",
                            NotificationManager.IMPORTANCE_LOW
                        ).apply {
                            description = "Shows up to the 5 most recent verified transfer completions"
                        }
                    )
                }
            }
        }
    }

    fun notifyCompleted(context: Context, title: String, subtitle: String) {
        val appCtx = context.applicationContext ?: return
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        ensureChannel(appCtx, nm)

        val idsToCancel = mutableListOf<Int>()
        val notifId: Int
        synchronized(lock) {
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val existing = prefs.getString(KEY_IDS, "")
                .orEmpty()
                .split(',')
                .mapNotNull { it.toIntOrNull() }
                .toMutableList()
            val seq = prefs.getInt(KEY_NEXT_ID, 0).coerceAtLeast(0)
            notifId = BASE_ID + (seq % ID_RANGE)
            existing.add(notifId)
            while (existing.size > MAX_COMPLETED_HISTORY) {
                idsToCancel.add(existing.removeAt(0))
            }
            prefs.edit()
                .putString(KEY_IDS, existing.joinToString(","))
                .putInt(KEY_NEXT_ID, (seq + 1) % ID_RANGE)
                .apply()
        }

        for (oldId in idsToCancel) {
            runCatching { nm.cancel(oldId) }
        }

        val canPost = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(appCtx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!canPost) return

        runCatching {
            val openIntent = Intent(appCtx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val pi = PendingIntent.getActivity(
                appCtx,
                notifId,
                openIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notification = NotificationCompat.Builder(appCtx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_torrent)
                .setContentTitle(title)
                .setContentText(subtitle)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()
            nm.notify(notifId, notification)
        }
    }

    fun clearAll(context: Context) {
        val appCtx = context.applicationContext ?: return
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val existing = synchronized(lock) {
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val list = prefs.getString(KEY_IDS, "")
                .orEmpty()
                .split(',')
                .mapNotNull { it.toIntOrNull() }
            prefs.edit().putString(KEY_IDS, "").apply()
            list
        }
        for (id in existing) {
            runCatching { nm.cancel(id) }
        }
    }
}
