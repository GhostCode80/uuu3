package com.example.workers

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.AirMountApp
import com.example.R
import com.example.data.TransferEntity
import com.example.data.TransferStatus
import com.example.data.TransferType
import com.example.protocol.DriveClientFactory
import com.example.protocol.PathUtils
import com.example.protocol.guessMimeType
import kotlinx.coroutines.flow.first
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Background Auto-Upload Folder Watcher (WorkManager).
 * Monitors a user-selected Android SAF folder (e.g., AutoCloud / Camera Roll folder),
 * uploads new files straight to the chosen mounted cloud drive, verifies byte size,
 * and optionally deletes the local source file to keep phone storage empty.
 */
class AutoUploadWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo =
        createForegroundInfo("Checking cloud upload queue…")

    private fun createForegroundInfo(text: String): ForegroundInfo {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = applicationContext.getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Cloud Auto-Upload",
                NotificationManager.IMPORTANCE_LOW
            )
            nm?.createNotificationChannel(channel)
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_torrent)
            .setContentTitle("Cloud Upload & Cleanup")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIF_ID, notification)
        }
    }

    override suspend fun doWork(): Result {
        val app = applicationContext as AirMountApp
        val prefs = app.preferencesRepository.preferences.first()
        if (!prefs.autoUploadEnabled || prefs.autoUploadSourceUri.isBlank() || prefs.autoUploadTargetDriveId.isBlank()) {
            return Result.success()
        }
        runCatching { setForeground(createForegroundInfo("Uploading files to cloud…")) }

        val targetDrive = app.database.driveDao().getById(prefs.autoUploadTargetDriveId)
            ?: return Result.failure()
        if (!targetDrive.isMounted || targetDrive.readOnly) return Result.retry()

        val treeUri = runCatching { Uri.parse(prefs.autoUploadSourceUri) }.getOrNull() ?: return Result.failure()
        val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return Result.failure()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, rootDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE
        )

        val provider = DriveClientFactory.create(app, targetDrive)
        val remoteExistingSizes: Map<String, Long> = try {
            provider.list("/AutoCloud")
                .filter { !it.isDirectory }
                .associate { it.name.lowercase() to it.sizeBytes }
        } catch (e: IllegalStateException) {
            if (e.message?.contains("Not found", ignoreCase = true) == true || e.message?.contains("-9") == true) {
                runCatching { provider.createFolder("/", "AutoCloud") }
                emptyMap()
            } else {
                return Result.retry()
            }
        } catch (_: Exception) {
            return Result.retry()
        }

        val transferDao = app.database.transferDao()
        var uploadedCount = 0

        try {
            app.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val docId = cursor.getString(0) ?: continue
                    val name = cursor.getString(1) ?: continue
                    val mime = cursor.getString(2) ?: guessMimeType(name)
                    val size = if (cursor.isNull(3)) -1L else cursor.getLong(3)
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
                    val existingRemoteSize = remoteExistingSizes[name.lowercase()]
                    if (existingRemoteSize != null && size > 0L && existingRemoteSize == size) continue

                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    val targetPath = PathUtils.join("/AutoCloud", name)
                    val transferId = UUID.randomUUID().toString()
                    runCatching { setForeground(createForegroundInfo("Uploading $name…")) }
                    transferDao.upsert(
                        TransferEntity(
                            id = transferId,
                            fileName = name,
                            type = TransferType.UPLOAD.name,
                            status = TransferStatus.RUNNING.name,
                            sourceDriveId = "auto_upload",
                            sourceDriveLabel = "AutoCloud Watcher",
                            sourcePath = docUri.toString(),
                            targetDriveId = targetDrive.id,
                            targetDriveLabel = "${targetDrive.normalizedLetter} ${targetDrive.name}",
                            targetPath = targetPath,
                            totalBytes = size
                        )
                    )

                    val copied = runCatching {
                        app.contentResolver.openInputStream(docUri)?.use { input ->
                            provider.uploadFromStream(targetPath, input, size, mime)
                        } ?: 0L
                    }.getOrElse { err ->
                        transferDao.updateProgress(transferId, TransferStatus.FAILED.name, 0L, size, 0L, err.message ?: "Upload failed")
                        -1L
                    }

                    if (copied >= 0L) {
                        // Never delete a source document if its byte size is unknown (<= 0) or mismatched
                        val verified = size > 0L && copied == size
                        transferDao.updateProgress(
                            transferId,
                            TransferStatus.COMPLETED.name,
                            copied,
                            if (size > 0L) size else copied,
                            0L
                        )
                        transferDao.pruneCompletedHistory(com.example.torrent.CompletionNotifier.MAX_COMPLETED_HISTORY)
                        com.example.torrent.CompletionNotifier.notifyCompleted(app, "Cloud Upload Complete", "$name → ${targetDrive.name}")
                        if (verified && prefs.autoUploadDeleteAfter) {
                            runCatching { DocumentsContract.deleteDocument(app.contentResolver, docUri) }
                        }
                        uploadedCount++
                    }
                }
            }
        } catch (_: SecurityException) {
            return Result.failure()
        }

        return Result.success()
    }

    companion object {
        private const val UNIQUE_WORK = "airmount_auto_upload_watcher"
        private const val CHANNEL_ID = "airmount_auto_upload"
        private const val NOTIF_ID = 4402

        fun schedule(context: Context, enabled: Boolean, wifiOnly: Boolean) {
            val wm = WorkManager.getInstance(context)
            if (!enabled) {
                wm.cancelUniqueWork(UNIQUE_WORK)
                return
            }
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .build()
            val req = PeriodicWorkRequestBuilder<AutoUploadWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()
            wm.enqueueUniquePeriodicWork(UNIQUE_WORK, ExistingPeriodicWorkPolicy.UPDATE, req)
        }

        fun runOnceNow(context: Context, wifiOnly: Boolean) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .build()
            val req = OneTimeWorkRequestBuilder<AutoUploadWorker>()
                .setConstraints(constraints)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "${UNIQUE_WORK}_once",
                ExistingWorkPolicy.KEEP,
                req
            )
        }
    }
}
