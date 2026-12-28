package com.example.protocol

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.example.data.ConnectionTestResult
import com.example.data.DriveEntity
import com.example.data.RemoteFile
import com.example.data.StorageQuota
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * Real Android Storage Access Framework (SAF) drive client using DocumentsContract.
 * Allows mounting any device folder (Downloads, SD card, USB OTG, or other apps' cloud providers)
 * with zero broad storage permissions.
 */
class SafDriveClient(
    private val context: Context,
    private val drive: DriveEntity
) : DriveClient {

    override val supportsWrite: Boolean get() = !drive.readOnly

    private val treeUri: Uri
        get() = Uri.parse(drive.safTreeUri)

    private val rootDocId: String
        get() = DocumentsContract.getTreeDocumentId(treeUri)

    private fun findChildDocId(parentDocId: String, childName: String): Pair<String, String>? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0) ?: continue
                val name = cursor.getString(1) ?: continue
                val mime = cursor.getString(2) ?: ""
                if (name == childName) return id to mime
            }
        }
        return null
    }

    private fun resolveDocId(path: String): Pair<String, String> {
        val normalized = PathUtils.normalize(path)
        if (normalized == "/") return rootDocId to DocumentsContract.Document.MIME_TYPE_DIR
        val segments = normalized.trim('/').split('/').filter { it.isNotEmpty() }
        var currentId = rootDocId
        var currentMime = DocumentsContract.Document.MIME_TYPE_DIR
        for (segment in segments) {
            val found = findChildDocId(currentId, segment)
                ?: throw IllegalStateException("Not found on Android folder: $path")
            currentId = found.first
            currentMime = found.second
        }
        return currentId to currentMime
    }

    private fun ensureFolderDocId(path: String): String {
        val normalized = PathUtils.normalize(path)
        if (normalized == "/") return rootDocId
        val segments = normalized.trim('/').split('/').filter { it.isNotEmpty() }
        var currentId = rootDocId
        for (segment in segments) {
            val found = findChildDocId(currentId, segment)
            currentId = if (found != null) {
                found.first
            } else {
                val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, currentId)
                val created = DocumentsContract.createDocument(
                    context.contentResolver,
                    parentUri,
                    DocumentsContract.Document.MIME_TYPE_DIR,
                    segment
                ) ?: throw IllegalStateException("Could not create folder '$segment' on ${drive.normalizedLetter}")
                DocumentsContract.getDocumentId(created)
            }
        }
        return currentId
    }

    private inline fun <T> withSafPermissionGuard(block: () -> T): T {
        return try {
            block()
        } catch (_: SecurityException) {
            throw IllegalStateException(
                "Folder permission expired on ${drive.normalizedLetter} (${drive.name}) — open Drives, edit it, and re-select the folder."
            )
        }
    }

    override suspend fun list(path: String): List<RemoteFile> = withContext(Dispatchers.IO) {
        if (drive.safTreeUri.isBlank()) throw IllegalStateException("No Android folder selected")
        val (dirId, _) = resolveDocId(path)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dirId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        val results = mutableListOf<RemoteFile>()
        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(1) ?: continue
                val mime = cursor.getString(2) ?: guessMimeType(name)
                val size = if (cursor.isNull(3)) 0L else cursor.getLong(3)
                val modified = if (cursor.isNull(4)) 0L else cursor.getLong(4)
                val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                results.add(
                    RemoteFile(
                        name = name,
                        path = PathUtils.join(path, name),
                        isDirectory = isDir,
                        sizeBytes = if (isDir) 0L else size,
                        lastModifiedMs = modified,
                        mimeType = mime
                    )
                )
            }
        }
        results
    }

    override suspend fun readBytes(path: String, maxBytes: Long): ByteArray = withContext(Dispatchers.IO) {
        val (docId, _) = resolveDocId(path)
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        val out = ByteArrayOutputStream()
        context.contentResolver.openInputStream(docUri)?.use { input ->
            val buf = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                total += read
                if (total > maxBytes) throw IllegalStateException("File exceeds preview limit")
                out.write(buf, 0, read)
            }
        } ?: throw IllegalStateException("Cannot open stream for $path")
        out.toByteArray()
    }

    override suspend fun writeBytes(path: String, data: ByteArray, mimeType: String) = withContext(Dispatchers.IO) {
        ensureWritable()
        withSafPermissionGuard {
            val parentPath = PathUtils.parentOf(path)
            val fileName = PathUtils.nameOf(path)
            val parentId = ensureFolderDocId(parentPath)
            val existing = findChildDocId(parentId, fileName)
            val targetDocUri = if (existing != null) {
                DocumentsContract.buildDocumentUriUsingTree(treeUri, existing.first)
            } else {
                val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentId)
                DocumentsContract.createDocument(context.contentResolver, parentUri, mimeType, fileName)
                    ?: throw IllegalStateException("Failed to create '$fileName'")
            }
            context.contentResolver.openOutputStream(targetDocUri, "wt")?.use { out ->
                out.write(data)
                out.flush()
            } ?: throw IllegalStateException("Failed to open output stream for '$fileName'")
        }
    }

    override suspend fun downloadToStream(
        path: String,
        output: OutputStream,
        onProgress: (Long, Long) -> Unit
    ): Long = withContext(Dispatchers.IO) {
        withSafPermissionGuard {
            val (docId, _) = resolveDocId(path)
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            var copied = 0L
            context.contentResolver.openInputStream(docUri)?.use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    output.write(buf, 0, read)
                    copied += read
                    onProgress(copied, -1L)
                }
            } ?: throw IllegalStateException("Cannot read '$path'")
            output.flush()
            copied
        }
    }

    override suspend fun uploadFromStream(
        path: String,
        input: InputStream,
        totalBytes: Long,
        mimeType: String,
        onProgress: (Long, Long) -> Unit
    ): Long = withContext(Dispatchers.IO) {
        ensureWritable()
        withSafPermissionGuard {
            val parentPath = PathUtils.parentOf(path)
            val fileName = PathUtils.nameOf(path)
            val parentId = ensureFolderDocId(parentPath)
            val existing = findChildDocId(parentId, fileName)
            val targetUri = if (existing != null) {
                DocumentsContract.buildDocumentUriUsingTree(treeUri, existing.first)
            } else {
                val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentId)
                DocumentsContract.createDocument(context.contentResolver, parentUri, mimeType, fileName)
                    ?: throw IllegalStateException("Could not create '$fileName'")
            }
            var copied = 0L
            context.contentResolver.openOutputStream(targetUri, "wt")?.use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    out.write(buf, 0, read)
                    copied += read
                    onProgress(copied, totalBytes)
                }
                out.flush()
            } ?: throw IllegalStateException("Cannot write '$fileName'")
            copied
        }
    }

    override suspend fun createFolder(parentPath: String, folderName: String) = withContext(Dispatchers.IO) {
        ensureWritable()
        val (parentId, _) = resolveDocId(parentPath)
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentId)
        DocumentsContract.createDocument(
            context.contentResolver,
            parentUri,
            DocumentsContract.Document.MIME_TYPE_DIR,
            folderName.trim()
        ) ?: throw IllegalStateException("Could not create folder '$folderName'")
        Unit
    }

    override suspend fun rename(path: String, newName: String) = withContext(Dispatchers.IO) {
        ensureWritable()
        val (docId, _) = resolveDocId(path)
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        DocumentsContract.renameDocument(context.contentResolver, docUri, newName.trim())
            ?: throw IllegalStateException("Could not rename item")
        Unit
    }

    override suspend fun delete(path: String, isDirectory: Boolean) = withContext(Dispatchers.IO) {
        ensureWritable()
        val (docId, _) = resolveDocId(path)
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        if (!DocumentsContract.deleteDocument(context.contentResolver, docUri)) {
            throw IllegalStateException("Could not delete item")
        }
    }

    override suspend fun getStorageInfo(): StorageQuota? = null

    override suspend fun testConnection(): ConnectionTestResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        runCatching {
            val items = list("/")
            val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
            ConnectionTestResult(
                success = true,
                message = "Android folder accessible (${items.size} items)",
                latencyMs = elapsed
            )
        }.getOrElse { e ->
            ConnectionTestResult(
                success = false,
                message = e.message ?: "Permission lost — re-pick the folder",
                latencyMs = System.currentTimeMillis() - start
            )
        }
    }

    private fun ensureWritable() {
        if (drive.readOnly) throw IllegalStateException("Drive ${drive.normalizedLetter} is mounted Read-Only")
    }
}
