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
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.StringReader
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/**
 * Real WebDAV client compatible with Nextcloud, ownCloud, Koofr, Synology NAS, Box WebDAV,
 * Apache mod_dav, rclone serve webdav, and any RFC-4918 endpoint.
 */
class WebDavDriveClient(
    private val drive: DriveEntity,
    private val password: String
) : DriveClient {

    override val supportsWrite: Boolean get() = !drive.readOnly

    internal val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private fun buildEndpointUrl(virtualPath: String, isDirHint: Boolean = false): String {
        val rawHost = drive.hostUrl.trim().trimEnd('/')
        val withScheme = when {
            rawHost.startsWith("http://", ignoreCase = true) ||
                rawHost.startsWith("https://", ignoreCase = true) -> rawHost
            drive.useTls -> "https://$rawHost"
            else -> "http://$rawHost"
        }
        val baseUrl = if (drive.port > 0 && !rawHost.substringAfter("://", rawHost).contains(':')) {
            val scheme = withScheme.substringBefore("://")
            val rest = withScheme.substringAfter("://")
            val hostOnly = rest.substringBefore('/')
            val pathAfter = rest.substringAfter('/', "")
            val suffix = if (pathAfter.isNotEmpty()) "/$pathAfter" else ""
            "$scheme://$hostOnly:${drive.port}$suffix"
        } else {
            withScheme
        }
        val combined = PathUtils.join(drive.basePath.ifBlank { "/" }, virtualPath)
        val encodedSegments = combined.trim('/').split('/')
            .filter { it.isNotEmpty() }
            .joinToString("/") { segment ->
                URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
            }
        val suffix = if (encodedSegments.isEmpty()) "/" else "/$encodedSegments" + if (isDirHint) "/" else ""
        return baseUrl.trimEnd('/') + suffix
    }

    private fun Request.Builder.withAuth(): Request.Builder {
        if (drive.username.isNotBlank()) {
            header("Authorization", Credentials.basic(drive.username, password))
        }
        return this
    }

    override suspend fun list(path: String): List<RemoteFile> = withContext(Dispatchers.IO) {
        val targetUrl = buildEndpointUrl(path, isDirHint = true)
        val propfindBody = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:propfind xmlns:d="DAV:">
              <d:prop>
                <d:displayname/>
                <d:resourcetype/>
                <d:getcontentlength/>
                <d:getlastmodified/>
                <d:getcontenttype/>
              </d:prop>
            </d:propfind>
        """.trimIndent().toRequestBody("application/xml; charset=utf-8".toMediaTypeOrNull())

        val req = Request.Builder()
            .url(targetUrl)
            .withAuth()
            .header("Depth", "1")
            .method("PROPFIND", propfindBody)
            .build()

        client.newCall(req).execute().use { resp ->
            if (resp.code !in listOf(200, 207)) {
                throw IllegalStateException("WebDAV error ${resp.code}: ${resp.message}")
            }
            val xml = readBoundedResponseText(resp)
            parseMultiStatus(xml, path).first
        }
    }

    override suspend fun getStorageInfo(): StorageQuota? = withContext(Dispatchers.IO) {
        runCatching {
            val targetUrl = buildEndpointUrl("/", isDirHint = true)
            val body = """
                <?xml version="1.0" encoding="utf-8"?>
                <d:propfind xmlns:d="DAV:">
                  <d:prop>
                    <d:quota-available-bytes/>
                    <d:quota-used-bytes/>
                  </d:prop>
                </d:propfind>
            """.trimIndent().toRequestBody("application/xml; charset=utf-8".toMediaTypeOrNull())
            val req = Request.Builder()
                .url(targetUrl)
                .withAuth()
                .header("Depth", "0")
                .method("PROPFIND", body)
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.code !in listOf(200, 207)) return@runCatching null
                parseMultiStatus(readBoundedResponseText(resp), "/").second
            }
        }.getOrNull()
    }

    override suspend fun readBytes(path: String, maxBytes: Long): ByteArray = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(buildEndpointUrl(path))
            .withAuth()
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Download failed (${resp.code}): ${resp.message}")
            val out = ByteArrayOutputStream()
            resp.body?.byteStream()?.use { input ->
                val buf = ByteArray(16 * 1024)
                var total = 0L
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    total += read
                    if (total > maxBytes) throw IllegalStateException("File exceeds preview limit")
                    out.write(buf, 0, read)
                }
            }
            out.toByteArray()
        }
    }

    override suspend fun writeBytes(path: String, data: ByteArray, mimeType: String) = withContext(Dispatchers.IO) {
        ensureWritable()
        val req = Request.Builder()
            .url(buildEndpointUrl(path))
            .withAuth()
            .put(data.toRequestBody(mimeType.toMediaTypeOrNull()))
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Save failed (${resp.code}): ${resp.message}")
        }
    }

    override suspend fun downloadToStream(
        path: String,
        output: OutputStream,
        onProgress: (Long, Long) -> Unit
    ): Long = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(buildEndpointUrl(path))
            .withAuth()
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Download failed (${resp.code}): ${resp.message}")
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
    ): Long = withContext(Dispatchers.IO) {
        ensureWritable()
        var copied = 0L
        val body = object : RequestBody() {
            override fun contentType() = mimeType.toMediaTypeOrNull()
            override fun contentLength(): Long = if (totalBytes >= 0L) totalBytes else -1L
            override fun writeTo(sink: BufferedSink) {
                val buf = ByteArray(32 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    sink.write(buf, 0, read)
                    copied += read
                    onProgress(copied, totalBytes)
                }
            }
        }
        val req = Request.Builder()
            .url(buildEndpointUrl(path))
            .withAuth()
            .put(body)
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Upload failed (${resp.code}): ${resp.message}")
        }
        copied
    }

    override suspend fun createFolder(parentPath: String, folderName: String) = withContext(Dispatchers.IO) {
        ensureWritable()
        val url = buildEndpointUrl(PathUtils.join(parentPath, folderName), isDirHint = true)
        val req = Request.Builder()
            .url(url)
            .withAuth()
            .method("MKCOL", ByteArray(0).toRequestBody(null))
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 201) {
                throw IllegalStateException("MKCOL failed (${resp.code}): ${resp.message}")
            }
        }
    }

    override suspend fun rename(path: String, newName: String) = withContext(Dispatchers.IO) {
        ensureWritable()
        val destPath = PathUtils.join(PathUtils.parentOf(path), newName.trim())
        val req = Request.Builder()
            .url(buildEndpointUrl(path))
            .withAuth()
            .header("Destination", buildEndpointUrl(destPath))
            .header("Overwrite", "F")
            .method("MOVE", ByteArray(0).toRequestBody(null))
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("MOVE failed (${resp.code}): ${resp.message}")
        }
    }

    override suspend fun delete(path: String, isDirectory: Boolean) = withContext(Dispatchers.IO) {
        ensureWritable()
        val req = Request.Builder()
            .url(buildEndpointUrl(path, isDirHint = isDirectory))
            .withAuth()
            .delete()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 204 && resp.code != 404) {
                throw IllegalStateException("DELETE failed (${resp.code}): ${resp.message}")
            }
        }
    }

    override suspend fun testConnection(): ConnectionTestResult = withContext(Dispatchers.IO) {
        if (drive.hostUrl.isBlank()) {
            return@withContext ConnectionTestResult(false, "Server URL is required", 0L)
        }
        val start = System.currentTimeMillis()
        runCatching {
            val items = list("/")
            val quota = getStorageInfo()
            val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
            val isPlainHttp = !drive.useTls || drive.hostUrl.trim().startsWith("http://", ignoreCase = true)
            BlackBoxLogger.log(
                level = if (isPlainHttp) BlackBoxLevel.WARN else BlackBoxLevel.INFO,
                category = BlackBoxCategory.CLOUD_API,
                subsystem = "WEBDAV",
                state = if (isPlainHttp) "TEST_OK_UNENCRYPTED" else "TEST_OK",
                message = "WEBDAV_TEST_OK letter=${drive.normalizedLetter} items=${items.size} tls=${!isPlainHttp} latency_ms=$elapsed",
                meta = mapOf("items" to items.size, "tls" to !isPlainHttp, "latency_ms" to elapsed)
            )
            ConnectionTestResult(
                success = true,
                message = "WebDAV connected (${items.size} root items)",
                latencyMs = elapsed,
                quota = quota
            )
        }.getOrElse { e ->
            val msg = if (e is SSLException) {
                "TLS verification failed — ensure the server uses a valid trusted certificate matching its hostname."
            } else {
                e.message ?: "Unable to connect to WebDAV server"
            }
            val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
            BlackBoxLogger.log(
                level = BlackBoxLevel.WARN,
                category = BlackBoxCategory.CLOUD_API,
                subsystem = "WEBDAV",
                state = "TEST_FAILED",
                message = "WEBDAV_TEST_FAIL letter=${drive.normalizedLetter} err=${e::class.java.simpleName} latency_ms=$elapsed",
                meta = mapOf("error_class" to e::class.java.simpleName, "latency_ms" to elapsed)
            )
            ConnectionTestResult(
                success = false,
                message = msg,
                latencyMs = elapsed
            )
        }
    }

    private fun parseMultiStatus(xml: String, requestPath: String): Pair<List<RemoteFile>, StorageQuota?> {
        val items = mutableListOf<RemoteFile>()
        var quotaAvail = -1L
        var quotaUsed = -1L
        val normalizedReq = PathUtils.normalize(requestPath).trimEnd('/')

        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }
        val parser = factory.newPullParser()
        parser.setInput(StringReader(xml))

        var inResponse = false
        var currentTag = ""
        var href = ""
        var displayName = ""
        var isCollection = false
        var contentLength = 0L
        var lastMod = 0L
        var contentType = ""
        var responseIndex = 0

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val local = parser.name.lowercase(Locale.ROOT)
                    currentTag = local
                    when (local) {
                        "response" -> {
                            inResponse = true
                            href = ""
                            displayName = ""
                            isCollection = false
                            contentLength = 0L
                            lastMod = 0L
                            contentType = ""
                        }
                        "collection" -> if (inResponse) isCollection = true
                    }
                }
                XmlPullParser.TEXT -> {
                    val text = parser.text?.trim().orEmpty()
                    if (inResponse && text.isNotEmpty()) {
                        when (currentTag) {
                            "href" -> href += text
                            "displayname" -> displayName = text
                            "getcontentlength" -> contentLength = text.toLongOrNull() ?: 0L
                            "getlastmodified" -> lastMod = parseHttpDate(text)
                            "getcontenttype" -> contentType = text
                            "quota-available-bytes" -> quotaAvail = text.toLongOrNull() ?: -1L
                            "quota-used-bytes" -> quotaUsed = text.toLongOrNull() ?: -1L
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    val local = parser.name.lowercase(Locale.ROOT)
                    if (local == "response" && inResponse) {
                        inResponse = false
                        val decodedHref = runCatching { URLDecoder.decode(href, "UTF-8") }.getOrDefault(href)
                        val cleanName = displayName.ifBlank {
                            decodedHref.trimEnd('/').substringAfterLast('/')
                        }
                        // Skip the first response entry which represents the queried directory itself
                        if (responseIndex > 0 && cleanName.isNotBlank()) {
                            val childPath = PathUtils.join(normalizedReq.ifEmpty { "/" }, cleanName)
                            items.add(
                                RemoteFile(
                                    name = cleanName,
                                    path = childPath,
                                    isDirectory = isCollection,
                                    sizeBytes = if (isCollection) 0L else contentLength,
                                    lastModifiedMs = lastMod,
                                    mimeType = when {
                                        isCollection -> "vnd.android.document/directory"
                                        contentType.isNotBlank() -> contentType
                                        else -> guessMimeType(cleanName)
                                    }
                                )
                            )
                        }
                        responseIndex++
                    }
                    currentTag = ""
                }
            }
            event = parser.next()
        }

        val quota = if (quotaUsed >= 0L && quotaAvail >= 0L) {
            StorageQuota(totalBytes = quotaUsed + quotaAvail, usedBytes = quotaUsed)
        } else null

        return items to quota
    }

    private fun parseHttpDate(value: String): Long {
        val formats = listOf(
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "yyyy-MM-dd'T'HH:mm:ss'Z'"
        )
        for (pattern in formats) {
            val sdf = SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("GMT") }
            val parsed = runCatching { sdf.parse(value)?.time }.getOrNull()
            if (parsed != null) return parsed
        }
        return 0L
    }

    private fun ensureWritable() {
        if (drive.readOnly) throw IllegalStateException("Drive ${drive.normalizedLetter} is mounted Read-Only")
    }
}
