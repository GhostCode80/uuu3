package com.example.backup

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
 * Posts clean user-facing notifications when an automatic backup succeeds or fails,
 * respecting Android 13+ POST_NOTIFICATIONS permission.
 */
object BackupNotifier {
    private const val CHANNEL_ID = "galii_backup_alerts"
    private const val CHANNEL_NAME = "Automatic Backup Alerts"
    private const val NOTIF_ID_SUCCESS = 6601
    private const val NOTIF_ID_FAILURE = 6602

    fun notifySuccess(context: Context, title: String, body: String) {
        post(context, NOTIF_ID_SUCCESS, title, body, isError = false)
    }

    fun notifyFailure(context: Context, title: String, body: String) {
        post(context, NOTIF_ID_FAILURE, title, body, isError = true)
    }

    private fun post(
        context: Context,
        notifId: Int,
        title: String,
        body: String,
        isError: Boolean
    ) {
        val appCtx = context.applicationContext ?: return
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    nm.createNotificationChannel(
                        NotificationChannel(
                            CHANNEL_ID,
                            CHANNEL_NAME,
                            if (isError) NotificationManager.IMPORTANCE_DEFAULT else NotificationManager.IMPORTANCE_LOW
                        ).apply {
                            description = "Alerts when scheduled automatic profile backups succeed or fail"
                        }
                    )
                }
            }
        }
        val canPost = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(appCtx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!canPost) return

        runCatching {
            val intent = Intent(appCtx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val pi = PendingIntent.getActivity(
                appCtx,
                notifId,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notification = NotificationCompat.Builder(appCtx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_torrent)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .setContentIntent(pi)
                .setPriority(if (isError) NotificationCompat.PRIORITY_DEFAULT else NotificationCompat.PRIORITY_LOW)
                .build()
            nm.notify(notifId, notification)
        }
    }
}
