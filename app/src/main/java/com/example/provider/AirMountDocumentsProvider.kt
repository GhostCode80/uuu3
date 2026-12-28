package com.example.provider

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import com.example.R
import com.example.data.AirMountDatabase
import com.example.data.DriveEntity
import com.example.data.RemoteFile
import com.example.protocol.DriveClientFactory
import com.example.protocol.OfflineCacheManager
import com.example.protocol.PathUtils
import com.example.protocol.guessMimeType
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream

/**
 * Android Storage Access Framework virtual disk provider.
 * This is the mobile equivalent of Air Live Drive mounting Windows drive letters (L:, W:, F:):
 * every mounted drive appears directly as a root in the Android system Files app and file pickers.
 */
class AirMountDocumentsProvider : DocumentsProvider() {

    private val defaultRootProjection = arrayOf(
        Root.COLUMN_ROOT_ID,
        Root.COLUMN_MIME_TYPES,
        Root.COLUMN_FLAGS,
        Root.COLUMN_ICON,
        Root.COLUMN_TITLE,
        Root.COLUMN_SUMMARY,
        Root.COLUMN_DOCUMENT_ID,
        Root.COLUMN_AVAILABLE_BYTES
    )

    private val defaultDocProjection = arrayOf(
        Document.COLUMN_DOCUMENT_ID,
        Document.COLUMN_MIME_TYPE,
        Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_LAST_MODIFIED,
        Document.COLUMN_FLAGS,
        Document.COLUMN_SIZE
    )

    override fun onCreate(): Boolean = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val ctx = context ?: return MatrixCursor(projection ?: defaultRootProjection)
        val result = MatrixCursor(projection ?: defaultRootProjection)
        val drives = runCatching {
            runBlocking { AirMountDatabase.getInstance(ctx).driveDao().getMountedSync() }
        }.getOrDefault(emptyList())

        for (drive in drives) {
            val available = if (drive.totalSpaceBytes > 0L && drive.usedSpaceBytes >= 0L) {
                (drive.totalSpaceBytes - drive.usedSpaceBytes).coerceAtLeast(0L)
            } else -1L
            var flags = Root.FLAG_SUPPORTS_RECENTS
            if (!drive.readOnly && drive.protocolEnum.supportsWrite) {
                flags = flags or Root.FLAG_SUPPORTS_CREATE
            }
            if (drive.protocolEnum.name == "LOCAL" || drive.protocolEnum.name == "SAF") {
                flags = flags or Root.FLAG_LOCAL_ONLY
            }
            result.newRow().apply {
                add(Root.COLUMN_ROOT_ID, drive.id)
                add(Root.COLUMN_DOCUMENT_ID, encodeDocId(drive.id, "/"))
                add(Root.COLUMN_TITLE, "${drive.normalizedLetter} ${drive.name}")
                add(Root.COLUMN_SUMMARY, "${drive.protocolEnum.displayName} • ${if (drive.readOnly) "Read-Only" else "Read/Write"}")
                add(Root.COLUMN_FLAGS, flags)
                add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
                add(Root.COLUMN_MIME_TYPES, "*/*")
                add(Root.COLUMN_AVAILABLE_BYTES, available)
            }
        }
        return result
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val ctx = context ?: throw FileNotFoundException("Context unavailable")
        val result = MatrixCursor(projection ?: defaultDocProjection)
        val (driveId, path) = decodeDocId(documentId)
        val drive = getDriveOrThrow(driveId)

        if (path == "/") {
            addRow(
                result,
                drive,
                RemoteFile(
                    name = "${drive.normalizedLetter} ${drive.name}",
                    path = "/",
                    isDirectory = true,
                    sizeBytes = 0L,
                    lastModifiedMs = drive.lastConnectedMs,
                    mimeType = Document.MIME_TYPE_DIR
                )
            )
            return result
        }

        val parent = PathUtils.parentOf(path)
        val name = PathUtils.nameOf(path)
        val match = runBlocking {
            DriveClientFactory.create(ctx, drive).list(parent).firstOrNull { it.name == name }
        } ?: throw FileNotFoundException("Document not found: $documentId")

        addRow(result, drive, match)
        return result
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val ctx = context ?: throw FileNotFoundException("Context unavailable")
        val result = MatrixCursor(projection ?: defaultDocProjection)
        val (driveId, path) = decodeDocId(parentDocumentId)
        val drive = getDriveOrThrow(driveId)
        val items = runCatching {
            runBlocking { DriveClientFactory.create(ctx, drive).list(path) }
        }.getOrDefault(emptyList())

        for (item in items) {
            addRow(result, drive, item)
        }
        return result
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?
    ): ParcelFileDescriptor {
        val ctx = context ?: throw FileNotFoundException("Context unavailable")
        val (driveId, path) = decodeDocId(documentId)
        val drive = getDriveOrThrow(driveId)

        // Direct POSIX descriptor for local drives
        if (drive.protocolEnum.name == "LOCAL") {
            val file = File(ctx.filesDir, "mounts/${drive.id}/${path.trimStart('/')}")
            val pfdMode = ParcelFileDescriptor.parseMode(mode)
            return ParcelFileDescriptor.open(file, pfdMode)
        }

        // Cached proxy descriptor for remote/SAF drives
        val cacheManager = OfflineCacheManager(ctx)
        val cacheFile = cacheManager.getCacheFile(drive.id, path)
        if (!cacheFile.exists() || !mode.contains("w")) {
            runBlocking {
                val client = DriveClientFactory.create(ctx, drive)
                FileOutputStream(cacheFile).use { out -> client.downloadToStream(path, out) }
            }
        }
        val pfdMode = ParcelFileDescriptor.parseMode(mode)
        return ParcelFileDescriptor.open(cacheFile, pfdMode)
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val ctx = context ?: throw FileNotFoundException("Context unavailable")
        val (driveId, parentPath) = decodeDocId(parentDocumentId)
        val drive = getDriveOrThrow(driveId)
        val client = DriveClientFactory.create(ctx, drive)
        runBlocking {
            if (mimeType == Document.MIME_TYPE_DIR) {
                client.createFolder(parentPath, displayName)
            } else {
                client.writeBytes(PathUtils.join(parentPath, displayName), ByteArray(0), mimeType)
            }
        }
        return encodeDocId(driveId, PathUtils.join(parentPath, displayName))
    }

    override fun deleteDocument(documentId: String) {
        val ctx = context ?: throw FileNotFoundException("Context unavailable")
        val (driveId, path) = decodeDocId(documentId)
        val drive = getDriveOrThrow(driveId)
        val parent = PathUtils.parentOf(path)
        val name = PathUtils.nameOf(path)
        runBlocking {
            val client = DriveClientFactory.create(ctx, drive)
            val entry = client.list(parent).firstOrNull { it.name == name }
            client.delete(path, entry?.isDirectory ?: false)
        }
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        val ctx = context ?: throw FileNotFoundException("Context unavailable")
        val (driveId, path) = decodeDocId(documentId)
        val drive = getDriveOrThrow(driveId)
        runBlocking { DriveClientFactory.create(ctx, drive).rename(path, displayName) }
        return encodeDocId(driveId, PathUtils.join(PathUtils.parentOf(path), displayName))
    }

    private fun addRow(cursor: MatrixCursor, drive: DriveEntity, file: RemoteFile) {
        var flags = 0
        if (!drive.readOnly && drive.protocolEnum.supportsWrite) {
            flags = flags or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME
            flags = if (file.isDirectory) {
                flags or Document.FLAG_DIR_SUPPORTS_CREATE
            } else {
                flags or Document.FLAG_SUPPORTS_WRITE
            }
        }
        cursor.newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, encodeDocId(drive.id, file.path))
            add(Document.COLUMN_DISPLAY_NAME, file.name)
            add(Document.COLUMN_MIME_TYPE, if (file.isDirectory) Document.MIME_TYPE_DIR else file.mimeType.ifBlank { guessMimeType(file.name) })
            add(Document.COLUMN_SIZE, if (file.isDirectory) 0L else file.sizeBytes)
            add(Document.COLUMN_LAST_MODIFIED, if (file.lastModifiedMs > 0L) file.lastModifiedMs else null)
            add(Document.COLUMN_FLAGS, flags)
        }
    }

    private fun getDriveOrThrow(driveId: String): DriveEntity {
        val ctx = context ?: throw FileNotFoundException("Context unavailable")
        return runBlocking { AirMountDatabase.getInstance(ctx).driveDao().getById(driveId) }
            ?: throw FileNotFoundException("Drive not found: $driveId")
    }

    private fun encodeDocId(driveId: String, path: String): String = "$driveId::${PathUtils.normalize(path)}"

    private fun decodeDocId(docId: String): Pair<String, String> {
        val sep = docId.indexOf("::")
        if (sep < 0) return docId to "/"
        return docId.substring(0, sep) to PathUtils.normalize(docId.substring(sep + 2))
    }
}
