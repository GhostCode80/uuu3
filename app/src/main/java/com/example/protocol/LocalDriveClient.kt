package com.example.protocol

import android.content.Context
import android.os.StatFs
import com.example.data.ConnectionTestResult
import com.example.data.DriveEntity
import com.example.data.FolderStats
import com.example.data.RemoteFile
import com.example.data.StorageQuota
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream

class LocalDriveClient(
    context: Context,
    private val drive: DriveEntity
) : DriveClient {

    override val supportsWrite: Boolean get() = !drive.readOnly

    val rootDir: File = File(context.filesDir, "mounts/${drive.id}").apply { mkdirs() }

    fun resolveSafe(virtualPath: String): File {
        val normalized = PathUtils.normalize(virtualPath)
        val relative = normalized.trimStart('/')
        val candidate = if (relative.isEmpty()) rootDir else File(rootDir, relative)
        val rootCanonical = rootDir.canonicalPath
        val candidateCanonical = candidate.canonicalPath
        if (candidateCanonical != rootCanonical && !candidateCanonical.startsWith("$rootCanonical${File.separator}")) {
            throw SecurityException("Path escapes drive root: $virtualPath")
        }
        return candidate
    }

    override suspend fun calculateFolderStats(path: String): FolderStats = withContext(Dispatchers.IO) {
        val dir = runCatching { resolveSafe(path) }.getOrNull()
            ?: return@withContext FolderStats(0L, 0)
        if (!dir.exists() || !dir.isDirectory) return@withContext FolderStats(0L, 0)
        var total = 0L
        var count = 0
        runCatching {
            dir.walkTopDown().forEach { f ->
                if (f.isFile) {
                    total += f.length()
                    count++
                }
            }
        }
        FolderStats(totalBytes = total, fileCount = count)
    }

    override suspend fun list(path: String): List<RemoteFile> = withContext(Dispatchers.IO) {
        val dir = resolveSafe(path)
        if (!dir.exists()) {
            if (PathUtils.normalize(path) == "/") dir.mkdirs() else throw IllegalStateException("Folder not found: $path")
        }
        val children = dir.listFiles().orEmpty()
        children.map { f ->
            val childPath = PathUtils.join(path, f.name)
            RemoteFile(
                name = f.name,
                path = childPath,
                isDirectory = f.isDirectory,
                sizeBytes = if (f.isDirectory) 0L else f.length(),
                lastModifiedMs = f.lastModified(),
                mimeType = if (f.isDirectory) "vnd.android.document/directory" else guessMimeType(f.name)
            )
        }
    }

    override suspend fun readBytes(path: String, maxBytes: Long): ByteArray = withContext(Dispatchers.IO) {
        val file = resolveSafe(path)
        if (!file.exists() || !file.isFile) throw IllegalStateException("File not found: $path")
        val out = ByteArrayOutputStream()
        FileInputStream(file).use { input ->
            val buf = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                total += read
                if (total > maxBytes) throw IllegalStateException("File exceeds preview limit (${maxBytes / 1024 / 1024} MB)")
                out.write(buf, 0, read)
            }
        }
        out.toByteArray()
    }

    override suspend fun writeBytes(path: String, data: ByteArray, mimeType: String) = withContext(Dispatchers.IO) {
        ensureWritable()
        val file = resolveSafe(path)
        file.parentFile?.mkdirs()
        FileOutputStream(file).use { it.write(data) }
    }

    override suspend fun downloadToStream(
        path: String,
        output: OutputStream,
        onProgress: (Long, Long) -> Unit
    ): Long = withContext(Dispatchers.IO) {
        val file = resolveSafe(path)
        val total = file.length()
        var copied = 0L
        FileInputStream(file).use { input ->
            val buf = ByteArray(32 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                output.write(buf, 0, read)
                copied += read
                onProgress(copied, total)
            }
        }
        output.flush()
        copied
    }

    override suspend fun uploadFromStream(
        path: String,
        input: InputStream,
        totalBytes: Long,
        mimeType: String,
        onProgress: (Long, Long) -> Unit
    ): Long = withContext(Dispatchers.IO) {
        ensureWritable()
        val file = resolveSafe(path)
        file.parentFile?.mkdirs()
        var copied = 0L
        FileOutputStream(file).use { output ->
            val buf = ByteArray(32 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                output.write(buf, 0, read)
                copied += read
                onProgress(copied, totalBytes)
            }
            output.flush()
        }
        copied
    }

    override suspend fun createFolder(parentPath: String, folderName: String) = withContext(Dispatchers.IO) {
        ensureWritable()
        val dir = resolveSafe(PathUtils.join(parentPath, folderName))
        if (!dir.exists() && !dir.mkdirs()) {
            throw IllegalStateException("Could not create folder '$folderName'")
        }
    }

    override suspend fun rename(path: String, newName: String) = withContext(Dispatchers.IO) {
        ensureWritable()
        val cleanName = newName.trim().replace('/', '_').replace('\\', '_')
        val src = resolveSafe(path)
        val dst = resolveSafe(PathUtils.join(PathUtils.parentOf(path), cleanName))
        if (!src.exists()) throw IllegalStateException("Item not found")
        if (dst.exists()) throw IllegalStateException("An item named '$cleanName' already exists")
        if (!src.renameTo(dst)) throw IllegalStateException("Rename failed")
    }

    override suspend fun delete(path: String, isDirectory: Boolean) = withContext(Dispatchers.IO) {
        ensureWritable()
        val target = resolveSafe(path)
        if (!target.exists()) return@withContext
        val ok = if (isDirectory) target.deleteRecursively() else target.delete()
        if (!ok) throw IllegalStateException("Could not delete '${target.name}'")
    }

    override suspend fun getStorageInfo(): StorageQuota? = withContext(Dispatchers.IO) {
        runCatching {
            val stat = StatFs(rootDir.absolutePath)
            val total = stat.totalBytes
            val free = stat.availableBytes
            StorageQuota(totalBytes = total, usedBytes = (total - free).coerceAtLeast(0L))
        }.getOrNull()
    }

    override suspend fun testConnection(): ConnectionTestResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        if (!rootDir.exists()) rootDir.mkdirs()
        val quota = getStorageInfo()
        val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
        ConnectionTestResult(
            success = rootDir.canRead(),
            message = if (rootDir.canWrite()) "Local volume ready (Read/Write)" else "Local volume ready (Read-Only)",
            latencyMs = elapsed,
            quota = quota
        )
    }

    private fun ensureWritable() {
        if (drive.readOnly) throw IllegalStateException("Drive ${drive.normalizedLetter} is mounted Read-Only")
    }
}
