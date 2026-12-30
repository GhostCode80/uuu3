package com.example.protocol

import com.example.data.ConnectionTestResult
import com.example.data.DriveEntity
import com.example.data.RemoteFile
import com.example.data.StorageQuota
import com.example.diagnostics.BlackBoxCategory
import com.example.diagnostics.BlackBoxLevel
import com.example.diagnostics.BlackBoxLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Read-only HTTP auto-index drive client (works with nginx, Apache, Caddy, Python http.server).
 */
class HttpIndexDriveClient(
    private val drive: DriveEntity
) : DriveClient {

    override val supportsWrite: Boolean = false

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private fun buildUrl(virtualPath: String, isDirHint: Boolean = false): String {
        val raw = drive.hostUrl.trim().trimEnd('/')
        val withScheme = when {
            raw.startsWith("http://", ignoreCase = true) ||
                raw.startsWith("https://", ignoreCase = true) -> raw
            drive.useTls -> "https://$raw"
            else -> "http://$raw"
        }
        val combined = PathUtils.join(drive.basePath.ifBlank { "/" }, virtualPath)
        val encoded = combined.trim('/').split('/')
            .filter { it.isNotEmpty() }
            .joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
        return if (encoded.isEmpty()) "$withScheme/" else "$withScheme/$encoded" + if (isDirHint) "/" else ""
    }

    override suspend fun list(path: String): List<RemoteFile> = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(buildUrl(path, isDirHint = true)).get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}: ${resp.message}")
            val html = readBoundedResponseText(resp)
            parseHtmlDirectory(html, path)
        }
    }

    private fun parseHtmlDirectory(html: String, basePath: String): List<RemoteFile> {
        val hrefRegex = Regex("""href\s*=\s*["']([^"'#?]+)["']""", RegexOption.IGNORE_CASE)
        val seen = mutableSetOf<String>()
        val results = mutableListOf<RemoteFile>()
        for (match in hrefRegex.findAll(html)) {
            val rawHref = match.groupValues[1].trim()
            if (rawHref.isEmpty() || rawHref.startsWith("http://", true) || rawHref.startsWith("https://", true)) continue
            if (rawHref == "/" || rawHref == "../" || rawHref == "..") continue
            val isDir = rawHref.endsWith("/")
            val decoded = runCatching { URLDecoder.decode(rawHref.trimEnd('/').substringAfterLast('/'), "UTF-8") }
                .getOrDefault(rawHref.trimEnd('/').substringAfterLast('/'))
            if (decoded.isBlank() || decoded == "." || decoded == ".." || !seen.add(decoded)) continue
            results.add(
                RemoteFile(
                    name = decoded,
                    path = PathUtils.join(basePath, decoded),
                    isDirectory = isDir,
                    sizeBytes = 0L,
                    lastModifiedMs = 0L,
                    mimeType = if (isDir) "vnd.android.document/directory" else guessMimeType(decoded)
                )
            )
        }
        return results
    }

    override suspend fun readBytes(path: String, maxBytes: Long): ByteArray = withContext(Dispatchers.IO) {
        val out = ByteArrayOutputStream()
        downloadToStream(path, out) { copied, _ ->
            if (copied > maxBytes) throw IllegalStateException("File exceeds preview limit")
        }
        out.toByteArray()
    }

    override suspend fun writeBytes(path: String, data: ByteArray, mimeType: String) {
        throw IllegalStateException("HTTP Directory drives are read-only")
    }

    override suspend fun downloadToStream(
        path: String,
        output: OutputStream,
        onProgress: (Long, Long) -> Unit
    ): Long = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(buildUrl(path)).get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}: ${resp.message}")
            val total = resp.body?.contentLength() ?: -1L
            var copied = 0L
            resp.body?.byteStream()?.use { input ->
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
    }

    override suspend fun uploadFromStream(
        path: String,
        input: InputStream,
        totalBytes: Long,
        mimeType: String,
        onProgress: (Long, Long) -> Unit
    ): Long = throw IllegalStateException("HTTP Directory drives are read-only")

    override suspend fun createFolder(parentPath: String, folderName: String) {
        throw IllegalStateException("HTTP Directory drives are read-only")
    }

    override suspend fun rename(path: String, newName: String) {
        throw IllegalStateException("HTTP Directory drives are read-only")
    }

    override suspend fun delete(path: String, isDirectory: Boolean) {
        throw IllegalStateException("HTTP Directory drives are read-only")
    }

    override suspend fun getStorageInfo(): StorageQuota? = null

    override suspend fun testConnection(): ConnectionTestResult = withContext(Dispatchers.IO) {
        if (drive.hostUrl.isBlank()) return@withContext ConnectionTestResult(false, "URL is required", 0L)
        val start = System.currentTimeMillis()
        runCatching {
            val items = list("/")
            val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
            val isHttps = drive.hostUrl.trim().startsWith("https://", ignoreCase = true)
            BlackBoxLogger.log(
                level = if (isHttps) BlackBoxLevel.INFO else BlackBoxLevel.WARN,
                category = BlackBoxCategory.CLOUD_API,
                subsystem = "HTTP_INDEX",
                state = if (isHttps) "TEST_OK" else "TEST_OK_UNENCRYPTED",
                message = "HTTP_INDEX_TEST_OK letter=${drive.normalizedLetter} items=${items.size} tls=$isHttps latency_ms=$elapsed",
                meta = mapOf("items" to items.size, "tls" to isHttps, "latency_ms" to elapsed)
            )
            ConnectionTestResult(true, "HTTP index ready (${items.size} entries)", elapsed)
        }.getOrElse { e ->
            val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
            BlackBoxLogger.log(
                level = BlackBoxLevel.WARN,
                category = BlackBoxCategory.CLOUD_API,
                subsystem = "HTTP_INDEX",
                state = "TEST_FAILED",
                message = "HTTP_INDEX_TEST_FAIL letter=${drive.normalizedLetter} err=${e::class.java.simpleName} latency_ms=$elapsed",
                meta = mapOf("error_class" to e::class.java.simpleName, "latency_ms" to elapsed)
            )
            ConnectionTestResult(false, e.message ?: "Unable to reach HTTP index", elapsed)
        }
    }
}
