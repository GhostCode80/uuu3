package com.example.protocol

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.example.data.DriveDao
import com.example.data.DriveEntity
import com.example.data.RemoteFile
import com.example.data.TransferDao
import com.example.data.TransferEntity
import com.example.data.TransferStatus
import com.example.data.TransferType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class TransferEngine(
    private val context: Context,
    private val driveDao: DriveDao,
    private val transferDao: TransferDao,
    private val cacheManager: OfflineCacheManager
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val activeTargets = ConcurrentHashMap.newKeySet<String>()

    fun cancel(transferId: String) {
        activeJobs.remove(transferId)?.cancel()
        scope.launch {
            val existing = transferDao.getById(transferId) ?: return@launch
            if (existing.statusEnum == TransferStatus.RUNNING || existing.statusEnum == TransferStatus.QUEUED) {
                transferDao.updateProgress(
                    id = transferId,
                    status = TransferStatus.CANCELLED.name,
                    transferred = existing.transferredBytes,
                    total = existing.totalBytes,
                    speed = 0L,
                    error = "Cancelled by user"
                )
            }
        }
    }

    fun enqueueImportUri(
        uri: Uri,
        targetDrive: DriveEntity,
        targetFolderPath: String,
        fallbackName: String = "imported_file"
    ): String {
        val (displayName, sizeBytes) = resolveUriMeta(uri, fallbackName)
        val targetPath = PathUtils.join(targetFolderPath, displayName)
        val transferId = UUID.randomUUID().toString()
        val entry = TransferEntity(
            id = transferId,
            fileName = displayName,
            type = TransferType.UPLOAD.name,
            status = TransferStatus.QUEUED.name,
            sourceDriveId = "device_picker",
            sourceDriveLabel = "Phone",
            sourcePath = uri.toString(),
            targetDriveId = targetDrive.id,
            targetDriveLabel = "${targetDrive.normalizedLetter} ${targetDrive.name}",
            targetPath = targetPath,
            totalBytes = sizeBytes
        )
        launchJob(transferId, entry) {
            transferDao.updateProgress(transferId, TransferStatus.RUNNING.name, 0L, sizeBytes, 0L)
            val client = DriveClientFactory.create(context, targetDrive)
            val startMs = System.currentTimeMillis()
            var lastEmitMs = 0L
            val mime = context.contentResolver.getType(uri) ?: guessMimeType(displayName)
            val copied = context.contentResolver.openInputStream(uri)?.use { input ->
                client.uploadFromStream(targetPath, input, sizeBytes, mime) { done, total ->
                    val now = System.currentTimeMillis()
                    if (now - lastEmitMs >= 200L) {
                        lastEmitMs = now
                        val elapsedSec = ((now - startMs) / 1000.0).coerceAtLeast(0.1)
                        scope.launch {
                            transferDao.updateProgress(
                                id = transferId,
                                status = TransferStatus.RUNNING.name,
                                transferred = done,
                                total = if (total > 0L) total else done,
                                speed = (done / elapsedSec).toLong()
                            )
                        }
                    }
                }
            } ?: throw IllegalStateException("Cannot read selected file from phone")

            transferDao.updateProgress(
                id = transferId,
                status = TransferStatus.COMPLETED.name,
                transferred = copied,
                total = if (sizeBytes > 0L) sizeBytes else copied,
                speed = 0L
            )
            transferDao.pruneCompletedHistory(com.example.torrent.CompletionNotifier.MAX_COMPLETED_HISTORY)
            com.example.torrent.CompletionNotifier.notifyCompleted(context, "Upload Complete", "$displayName → ${targetDrive.name}")
        }
        return transferId
    }

    fun enqueueDriveTransfer(
        sourceDrive: DriveEntity,
        file: RemoteFile,
        targetDrive: DriveEntity,
        targetFolderPath: String,
        isMove: Boolean,
        isSync: Boolean = false
    ): String {
        val targetPath = PathUtils.join(targetFolderPath, file.name)
        val transferId = UUID.randomUUID().toString()
        val type = when {
            isSync -> TransferType.SYNC
            isMove -> TransferType.MOVE
            else -> TransferType.COPY
        }
        val entry = TransferEntity(
            id = transferId,
            fileName = file.name,
            type = type.name,
            status = TransferStatus.QUEUED.name,
            sourceDriveId = sourceDrive.id,
            sourceDriveLabel = "${sourceDrive.normalizedLetter} ${sourceDrive.name}",
            sourcePath = file.path,
            targetDriveId = targetDrive.id,
            targetDriveLabel = "${targetDrive.normalizedLetter} ${targetDrive.name}",
            targetPath = targetPath,
            totalBytes = file.sizeBytes
        )
        launchJob(transferId, entry) {
            transferDao.updateProgress(transferId, TransferStatus.RUNNING.name, 0L, file.sizeBytes, 0L)
            val srcClient = DriveClientFactory.create(context, sourceDrive)
            val dstClient = DriveClientFactory.create(context, targetDrive)
            val total = copyRecursive(transferId, srcClient, dstClient, file, targetPath)
            if (isMove) {
                if (file.isDirectory || (file.sizeBytes > 0L && total == file.sizeBytes)) {
                    srcClient.delete(file.path, file.isDirectory)
                } else {
                    throw IllegalStateException("Move aborted before deleting source: size unverified ($total/${file.sizeBytes})")
                }
            }
            transferDao.updateProgress(
                id = transferId,
                status = TransferStatus.COMPLETED.name,
                transferred = total,
                total = if (file.sizeBytes > 0L) file.sizeBytes else total,
                speed = 0L
            )
            transferDao.pruneCompletedHistory(com.example.torrent.CompletionNotifier.MAX_COMPLETED_HISTORY)
            com.example.torrent.CompletionNotifier.notifyCompleted(context, "Transfer Complete", "${file.name} → ${targetDrive.name}")
        }
        return transferId
    }

    fun enqueuePinOffline(drive: DriveEntity, file: RemoteFile, onComplete: (File, Long) -> Unit): String {
        val transferId = UUID.randomUUID().toString()
        val destFile = cacheManager.getCacheFile(drive.id, file.path)
        val entry = TransferEntity(
            id = transferId,
            fileName = file.name,
            type = TransferType.DOWNLOAD.name,
            status = TransferStatus.QUEUED.name,
            sourceDriveId = drive.id,
            sourceDriveLabel = "${drive.normalizedLetter} ${drive.name}",
            sourcePath = file.path,
            targetDriveId = "offline_cache",
            targetDriveLabel = "Offline Cache",
            targetPath = destFile.absolutePath,
            totalBytes = file.sizeBytes
        )
        launchJob(transferId, entry) {
            transferDao.updateProgress(transferId, TransferStatus.RUNNING.name, 0L, file.sizeBytes, 0L)
            val srcClient = DriveClientFactory.create(context, drive)
            val startMs = System.currentTimeMillis()
            var lastEmit = 0L
            val copied = FileOutputStream(destFile).use { out ->
                srcClient.downloadToStream(file.path, out) { done, total ->
                    val now = System.currentTimeMillis()
                    if (now - lastEmit >= 200L) {
                        lastEmit = now
                        val sec = ((now - startMs) / 1000.0).coerceAtLeast(0.1)
                        scope.launch {
                            transferDao.updateProgress(
                                transferId,
                                TransferStatus.RUNNING.name,
                                done,
                                if (total > 0L) total else file.sizeBytes,
                                (done / sec).toLong()
                            )
                        }
                    }
                }
            }
            onComplete(destFile, copied)
            transferDao.updateProgress(
                transferId,
                TransferStatus.COMPLETED.name,
                copied,
                if (file.sizeBytes > 0L) file.sizeBytes else copied,
                0L
            )
            transferDao.pruneCompletedHistory(com.example.torrent.CompletionNotifier.MAX_COMPLETED_HISTORY)
            com.example.torrent.CompletionNotifier.notifyCompleted(context, "Download Complete", file.name)
        }
        return transferId
    }

    fun retry(transfer: TransferEntity) {
        scope.launch {
            if (transfer.sourceDriveId == "device_picker") {
                val target = driveDao.getById(transfer.targetDriveId) ?: return@launch
                enqueueImportUri(
                    uri = Uri.parse(transfer.sourcePath),
                    targetDrive = target,
                    targetFolderPath = PathUtils.parentOf(transfer.targetPath),
                    fallbackName = transfer.fileName
                )
            } else {
                val src = driveDao.getById(transfer.sourceDriveId) ?: return@launch
                val dst = driveDao.getById(transfer.targetDriveId) ?: return@launch
                val item = RemoteFile(
                    name = transfer.fileName,
                    path = transfer.sourcePath,
                    isDirectory = false,
                    sizeBytes = transfer.totalBytes,
                    mimeType = guessMimeType(transfer.fileName)
                )
                enqueueDriveTransfer(
                    sourceDrive = src,
                    file = item,
                    targetDrive = dst,
                    targetFolderPath = PathUtils.parentOf(transfer.targetPath),
                    isMove = transfer.typeEnum == TransferType.MOVE,
                    isSync = transfer.typeEnum == TransferType.SYNC
                )
            }
        }
    }

    private suspend fun copyRecursive(
        transferId: String,
        srcClient: DriveClient,
        dstClient: DriveClient,
        item: RemoteFile,
        targetPath: String
    ): Long {
        if (item.isDirectory) {
            dstClient.createFolder(PathUtils.parentOf(targetPath), item.name)
            var totalBytes = 0L
            for (child in srcClient.list(item.path)) {
                totalBytes += copyRecursive(transferId, srcClient, dstClient, child, PathUtils.join(targetPath, child.name))
            }
            return totalBytes
        }

        val startMs = System.currentTimeMillis()
        val freeBytes = runCatching { context.cacheDir.usableSpace }.getOrDefault(Long.MAX_VALUE)
        val reserveBytes = 50L * 1024L * 1024L
        if (item.sizeBytes > 0L && freeBytes < item.sizeBytes + reserveBytes) {
            throw IllegalStateException("Insufficient internal storage for transfer staging (${freeBytes / (1024L * 1024L)} MB free)")
        }
        // Use a temp staging file so remote-to-remote transfers don't deadlock or blow RAM
        val tempFile = File.createTempFile("airmount_xfer_", ".tmp", context.cacheDir)
        try {
            val downloaded = FileOutputStream(tempFile).use { out ->
                srcClient.downloadToStream(item.path, out) { done, total ->
                    val sec = ((System.currentTimeMillis() - startMs) / 1000.0).coerceAtLeast(0.1)
                    scope.launch {
                        transferDao.updateProgress(
                            id = transferId,
                            status = TransferStatus.RUNNING.name,
                            transferred = done / 2,
                            total = if (total > 0L) total else item.sizeBytes,
                            speed = (done / sec).toLong()
                        )
                    }
                }
            }
            FileInputStream(tempFile).use { input ->
                dstClient.uploadFromStream(targetPath, input, downloaded, item.mimeType) { done, total ->
                    val sec = ((System.currentTimeMillis() - startMs) / 1000.0).coerceAtLeast(0.1)
                    scope.launch {
                        transferDao.updateProgress(
                            id = transferId,
                            status = TransferStatus.RUNNING.name,
                            transferred = (downloaded / 2) + (done / 2),
                            total = if (total > 0L) total else downloaded,
                            speed = ((downloaded + done) / sec).toLong()
                        )
                    }
                }
            }
            return downloaded
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    private fun launchJob(transferId: String, entry: TransferEntity, work: suspend () -> Unit) {
        val targetKey = "${entry.targetDriveId}|${entry.targetPath.lowercase()}"
        val lockAcquired = entry.typeEnum != TransferType.DOWNLOAD && activeTargets.add(targetKey)
        if (entry.typeEnum != TransferType.DOWNLOAD && !lockAcquired) {
            scope.launch {
                transferDao.upsert(
                    entry.copy(
                        status = TransferStatus.CANCELLED.name,
                        errorMessage = "Upload already in progress for this target file"
                    )
                )
            }
            return
        }
        val job = scope.launch {
            transferDao.upsert(entry)
            try {
                work()
            } catch (_: CancellationException) {
                transferDao.updateProgress(
                    id = transferId,
                    status = TransferStatus.CANCELLED.name,
                    transferred = entry.transferredBytes,
                    total = entry.totalBytes,
                    speed = 0L,
                    error = "Cancelled"
                )
            } catch (e: Exception) {
                transferDao.updateProgress(
                    id = transferId,
                    status = TransferStatus.FAILED.name,
                    transferred = entry.transferredBytes,
                    total = entry.totalBytes,
                    speed = 0L,
                    error = e.message ?: "Transfer failed"
                )
            } finally {
                if (lockAcquired) activeTargets.remove(targetKey)
                activeJobs.remove(transferId)
            }
        }
        activeJobs[transferId] = job
    }

    private fun resolveUriMeta(uri: Uri, fallbackName: String): Pair<String, Long> {
        var name = fallbackName
        var size = -1L
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val n = c.getString(0)
                    if (!n.isNullOrBlank()) name = n
                    if (!c.isNull(1)) size = c.getLong(1)
                }
            }
        }
        return name to size
    }

    suspend fun cacheForExternalOpen(drive: DriveEntity, file: RemoteFile): File {
        val target = File(cacheManager.sharedDir, file.name.replace(Regex("[^A-Za-z0-9._-]"), "_"))
        val client = DriveClientFactory.create(context, drive)
        FileOutputStream(target).use { out ->
            client.downloadToStream(file.path, out)
        }
        return target
    }
}
