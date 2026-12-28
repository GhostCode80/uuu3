package com.example.torrent

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * Persists picked .torrent documents into app-private internal storage so
 * background service restarts and Resume actions never fail with SecurityException
 * when an external DocumentProvider's temporary read grant expires.
 */
object TorrentFileStorage {
    private const val DIR_NAME = "torrent_files"
    private const val MAX_TORRENT_BYTES = 25 * 1024 * 1024L // 25 MB safety cap
    private val HEX40_REGEX = Regex("^[A-Fa-f0-9]{40}$")

    fun dir(context: Context): File =
        File(context.filesDir, DIR_NAME).apply { mkdirs() }

    fun cachedFileForTorrent(context: Context, torrentId: String): File =
        File(dir(context), "$torrentId.torrent")

    fun deleteCachedFile(context: Context, torrentId: String) {
        runCatching { cachedFileForTorrent(context, torrentId).delete() }
    }

    /**
     * Copies the bytes of a content:// or file:// .torrent URI into app-private storage.
     * Attempts to take a persistable read grant as a secondary safeguard when supported.
     */
    fun cacheTorrentUri(context: Context, uri: Uri, preferredId: String? = null): File? {
        if (uri.scheme.equals("file", ignoreCase = true)) {
            val path = uri.path ?: return null
            val src = File(path)
            if (!src.exists() || !src.canRead()) return null
            val targetDir = dir(context)
            if (src.parentFile?.canonicalPath == targetDir.canonicalPath) return src
            val dest = File(targetDir, "${preferredId ?: UUID.randomUUID().toString().take(12)}.torrent")
            return runCatching {
                src.inputStream().use { input ->
                    FileOutputStream(dest).use { output ->
                        copyBounded(input, output)
                    }
                }
                dest
            }.onFailure { dest.delete() }.getOrNull()
        }

        // Best-effort persistable read permission for providers that support it.
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }

        val dest = File(dir(context), "${preferredId ?: UUID.randomUUID().toString().take(12)}.torrent")
        return runCatching {
            val stream = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Cannot open .torrent file stream")
            stream.use { input ->
                FileOutputStream(dest).use { output ->
                    val written = copyBounded(input, output)
                    if (written <= 0L) throw IllegalStateException("Selected .torrent file is empty")
                }
            }
            dest
        }.onFailure { dest.delete() }.getOrNull()
    }

    fun writeCachedBytes(context: Context, torrentId: String, bytes: ByteArray): File? {
        if (bytes.isEmpty() || bytes.size > MAX_TORRENT_BYTES) return null
        val dest = cachedFileForTorrent(context, torrentId)
        return runCatching {
            dest.writeBytes(bytes)
            dest
        }.onFailure { dest.delete() }.getOrNull()
    }

    fun resolveDisplayName(context: Context, uri: Uri): String {
        if (uri.scheme.equals("content", ignoreCase = true)) {
            val queried = runCatching {
                context.contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            }.getOrNull()
            if (!queried.isNullOrBlank()) {
                return queried.removeSuffix(".torrent").removeSuffix(".TORRENT").trim()
            }
        }
        return uri.lastPathSegment
            ?.substringAfterLast('/')
            ?.substringAfterLast(':')
            ?.removeSuffix(".torrent")
            ?.removeSuffix(".TORRENT")
            ?.trim()
            ?.ifBlank { "Torrent File" }
            ?: "Torrent File"
    }

    /**
     * Distinguishes real 40-hex SHA-1 info hashes from the legacy UUID-padded
     * placeholder hash previously generated before metadata was parsed.
     */
    fun isRealInfoHash(hash: String): Boolean {
        val h = hash.trim().lowercase()
        return HEX40_REGEX.matches(h) && !h.endsWith("00000000")
    }

    private fun copyBounded(input: java.io.InputStream, output: java.io.OutputStream): Long {
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            total += read
            if (total > MAX_TORRENT_BYTES) {
                throw IllegalStateException("File exceeds 25 MB limit for .torrent metadata")
            }
            output.write(buffer, 0, read)
        }
        return total
    }
}
