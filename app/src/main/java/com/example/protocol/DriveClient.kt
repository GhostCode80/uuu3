package com.example.protocol

import android.webkit.MimeTypeMap
import com.example.data.ConnectionTestResult
import com.example.data.FolderStats
import com.example.data.RemoteFile
import com.example.data.StorageQuota
import java.io.InputStream
import java.io.OutputStream

internal fun readBoundedResponseText(resp: okhttp3.Response, maxBytes: Int = 4 * 1024 * 1024): String {
    val body = resp.body ?: return ""
    val declared = body.contentLength()
    if (declared > maxBytes.toLong()) {
        throw IllegalStateException("Response exceeded ${maxBytes / (1024 * 1024)} MB safety limit (HTTP ${resp.code})")
    }
    val out = java.io.ByteArrayOutputStream(minOf(declared.toInt().coerceAtLeast(1024), 64 * 1024))
    val buf = ByteArray(16 * 1024)
    var remaining = maxBytes
    body.byteStream().use { input ->
        while (remaining > 0) {
            val read = input.read(buf, 0, minOf(buf.size, remaining))
            if (read <= 0) break
            out.write(buf, 0, read)
            remaining -= read
        }
        if (input.read() != -1) {
            throw IllegalStateException("Response exceeded ${maxBytes / (1024 * 1024)} MB safety limit (HTTP ${resp.code})")
        }
    }
    return out.toByteArray().decodeToString()
}

interface DriveClient {
    val supportsWrite: Boolean

    suspend fun list(path: String): List<RemoteFile>
    suspend fun readBytes(path: String, maxBytes: Long = 5L * 1024L * 1024L): ByteArray
    suspend fun writeBytes(path: String, data: ByteArray, mimeType: String = guessMimeType(path))
    suspend fun downloadToStream(
        path: String,
        output: OutputStream,
        onProgress: (bytesCopied: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): Long

    suspend fun uploadFromStream(
        path: String,
        input: InputStream,
        totalBytes: Long = -1L,
        mimeType: String = guessMimeType(path),
        onProgress: (bytesCopied: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): Long

    suspend fun createFolder(parentPath: String, folderName: String)
    suspend fun rename(path: String, newName: String)
    suspend fun delete(path: String, isDirectory: Boolean)
    suspend fun getStorageInfo(): StorageQuota?
    suspend fun testConnection(): ConnectionTestResult
    suspend fun calculateFolderStats(path: String): FolderStats? = null
}

object PathUtils {
    fun normalize(path: String): String {
        val raw = path.replace('\\', '/').trim()
        if (raw.isEmpty() || raw == "/") return "/"
        val parts = raw.split('/').filter { it.isNotEmpty() && it != "." }
        val resolved = ArrayDeque<String>()
        for (part in parts) {
            if (part == "..") {
                if (resolved.isNotEmpty()) resolved.removeLast()
            } else {
                resolved.addLast(part)
            }
        }
        return if (resolved.isEmpty()) "/" else "/" + resolved.joinToString("/")
    }

    fun join(parent: String, child: String): String {
        val p = normalize(parent).trimEnd('/')
        val c = child.trim().trim('/').replace('\\', '/')
        return if (c.isEmpty()) normalize(parent) else normalize("$p/$c")
    }

    fun parentOf(path: String): String {
        val n = normalize(path)
        if (n == "/") return "/"
        val idx = n.lastIndexOf('/')
        return if (idx <= 0) "/" else n.substring(0, idx)
    }

    fun nameOf(path: String): String {
        val n = normalize(path)
        if (n == "/") return "/"
        return n.substringAfterLast('/')
    }

    fun breadcrumbs(path: String): List<Pair<String, String>> {
        val n = normalize(path)
        if (n == "/") return listOf("/" to "/")
        val result = mutableListOf("/" to "/")
        val acc = StringBuilder()
        for (part in n.trim('/').split('/')) {
            if (part.isEmpty()) continue
            acc.append('/').append(part)
            result.add(part to acc.toString())
        }
        return result
    }

    /**
     * Sanitizes a torrent relative path while preserving exact nested folder hierarchy
     * (e.g. "Show/Season 1/Episode 01.mkv"), stripping any ".." traversal segments.
     */
    fun sanitizeRelativePath(raw: String): String {
        val parts = raw.replace('\\', '/')
            .split('/')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "." && it != ".." }
        return parts.joinToString("/")
    }

    /**
     * Always enforces "/Torrents" as the fixed root base directory (stripping any
     * accidental timestamped suffix like "Torrents_20261228_001936").
     */
    fun fixedTorrentsBasePath(raw: String): String {
        val parts = sanitizeRelativePath(raw)
            .split('/')
            .filter { it.isNotEmpty() }
            .toMutableList()
        if (parts.isEmpty()) return "/Torrents"
        val first = parts[0]
        if (first.matches(Regex("^Torrents_\\d{8}_\\d{6}$", RegexOption.IGNORE_CASE))) {
            parts[0] = "Torrents"
        }
        return "/" + parts.joinToString("/")
    }
}

fun guessMimeType(nameOrPath: String): String {
    val ext = nameOrPath.substringAfterLast('.', "").lowercase()
    if (ext.isEmpty()) return "application/octet-stream"
    return when (ext) {
        "md", "markdown" -> "text/markdown"
        "json" -> "application/json"
        "xml" -> "application/xml"
        "csv" -> "text/csv"
        "txt", "log", "ini", "conf", "cfg", "properties", "env", "yaml", "yml" -> "text/plain"
        "kt", "java", "py", "js", "ts", "sh", "sql", "gradle" -> "text/plain"
        "html", "htm" -> "text/html"
        "css" -> "text/css"
        "pdf" -> "application/pdf"
        "zip" -> "application/zip"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "mp4" -> "video/mp4"
        "mp3" -> "audio/mpeg"
        else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }
}
