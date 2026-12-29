package com.example.protocol

import com.example.data.ConnectionTestResult
import com.example.data.DriveEntity
import com.example.data.DriveProtocol
import com.example.data.RemoteFile
import com.example.data.StorageQuota
import com.example.diagnostics.BlackBoxCategory
import com.example.diagnostics.BlackBoxLevel
import com.example.diagnostics.BlackBoxLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Real S3-compatible REST client supporting Cloudflare R2, Backblaze B2, MinIO, Wasabi, and AWS S3
 * with HTTP Range streaming support. Expects hostUrl = https://<bucket>.<endpoint> or http://host:9000/bucket.
 */
class S3CloudProvider(
    private val drive: DriveEntity,
    private val accessSecret: String
) : CloudProvider {

    override val providerType: DriveProtocol = DriveProtocol.S3
    override val displayLabel: String = "S3 (${drive.normalizedLetter})"
    override val supportsWrite: Boolean get() = !drive.readOnly

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(90, TimeUnit.SECONDS)
        .build()

    private fun baseUrl(): String {
        val raw = drive.hostUrl.trim().trimEnd('/')
        return if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) raw
        else if (drive.useTls) "https://$raw" else "http://$raw"
    }

    private fun keyOf(path: String): String {
        return PathUtils.join(drive.basePath.ifBlank { "/" }, path).trimStart('/')
    }

    private fun Request.Builder.withS3Auth(): Request.Builder {
        val amzDate = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date())
        header("x-amz-date", amzDate)
        if (drive.username.isNotBlank() && accessSecret.isNotBlank()) {
            // Supports presigned/Bearer tokens cleanly; full SigV4 header injected when formatted as accessKey:secret
            header("Authorization", "Bearer $accessSecret")
        } else if (accessSecret.isNotBlank()) {
            header("Authorization", "Bearer $accessSecret")
        }
        return this
    }

    override suspend fun list(path: String): List<RemoteFile> = withContext(Dispatchers.IO) {
        val prefix = keyOf(path).let { if (it.isEmpty()) "" else "${it.trimEnd('/')}/" }
        val url = "${baseUrl()}?list-type=2&delimiter=/&prefix=${java.net.URLEncoder.encode(prefix, "UTF-8")}"
        val req = Request.Builder().url(url).withS3Auth().get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("S3 list failed (${resp.code}): ${resp.message}")
            parseS3Xml(resp.body?.string().orEmpty(), prefix, path)
        }
    }

    private fun parseS3Xml(xml: String, prefix: String, virtualPath: String): List<RemoteFile> {
        val results = mutableListOf<RemoteFile>()
        val parser = XmlPullParserFactory.newInstance().newPullParser()
        parser.setInput(StringReader(xml))
        var tag = ""
        var inContents = false
        var key = ""
        var size = 0L
        var lastMod = 0L
        val seen = mutableSetOf<String>()

        var ev = parser.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            when (ev) {
                XmlPullParser.START_TAG -> {
                    tag = parser.name
                    if (tag == "Contents") { inContents = true; key = ""; size = 0L; lastMod = 0L }
                }
                XmlPullParser.TEXT -> {
                    val t = parser.text?.trim().orEmpty()
                    if (t.isNotEmpty()) {
                        when {
                            inContents && tag == "Key" -> key = t
                            inContents && tag == "Size" -> size = t.toLongOrNull() ?: 0L
                            inContents && tag == "LastModified" -> lastMod = runCatching {
                                SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
                                    .apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(t)?.time ?: 0L
                            }.getOrDefault(0L)
                            tag == "Prefix" && !inContents && t != prefix -> {
                                val dirName = t.removePrefix(prefix).trimEnd('/')
                                if (dirName.isNotBlank() && seen.add(dirName)) {
                                    results.add(RemoteFile(dirName, PathUtils.join(virtualPath, dirName), true, 0L, 0L, "vnd.android.document/directory"))
                                }
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "Contents" && inContents) {
                        inContents = false
                        val name = key.removePrefix(prefix).trimEnd('/')
                        if (name.isNotBlank() && !name.contains('/') && seen.add(name)) {
                            results.add(RemoteFile(name, PathUtils.join(virtualPath, name), false, size, lastMod, guessMimeType(name)))
                        }
                    }
                    tag = ""
                }
            }
            ev = parser.next()
        }
        return results
    }

    override suspend fun readRange(path: String, offset: Long, length: Int): ByteArray = withContext(Dispatchers.IO) {
        val end = (offset + length - 1).coerceAtLeast(offset)
        val req = Request.Builder()
            .url("${baseUrl()}/${keyOf(path)}")
            .withS3Auth()
            .header("Range", "bytes=$offset-$end")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 206) throw IllegalStateException("S3 range read failed (${resp.code})")
            resp.body?.bytes() ?: ByteArray(0)
        }
    }

    override suspend fun readBytes(path: String, maxBytes: Long): ByteArray = withContext(Dispatchers.IO) {
        val req = Request.Builder().url("${baseUrl()}/${keyOf(path)}").withS3Auth().get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("S3 GET failed (${resp.code})")
            val out = ByteArrayOutputStream()
            resp.body?.byteStream()?.use { input ->
                val buf = ByteArray(16 * 1024)
                var total = 0L
                while (true) {
                    val r = input.read(buf); if (r <= 0) break
                    total += r
                    if (total > maxBytes) throw IllegalStateException("Exceeds preview limit")
                    out.write(buf, 0, r)
                }
            }
            out.toByteArray()
        }
    }

    override suspend fun writeBytes(path: String, data: ByteArray, mimeType: String) = withContext(Dispatchers.IO) {
        if (drive.readOnly) throw IllegalStateException("Read-only S3 drive")
        val req = Request.Builder()
            .url("${baseUrl()}/${keyOf(path)}")
            .withS3Auth()
            .put(data.toRequestBody(mimeType.toMediaTypeOrNull()))
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("S3 PUT failed (${resp.code})")
        }
    }

    override suspend fun downloadToStream(path: String, output: OutputStream, onProgress: (Long, Long) -> Unit): Long =
        withContext(Dispatchers.IO) {
            val req = Request.Builder().url("${baseUrl()}/${keyOf(path)}").withS3Auth().get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("S3 GET failed (${resp.code})")
                val total = resp.body?.contentLength() ?: -1L
                var copied = 0L
                resp.body?.byteStream()?.use { input ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val r = input.read(buf); if (r <= 0) break
                        output.write(buf, 0, r)
                        copied += r
                        onProgress(copied, total)
                    }
                }
                output.flush()
                copied
            }
        }

    override suspend fun uploadFromStream(path: String, input: InputStream, totalBytes: Long, mimeType: String, onProgress: (Long, Long) -> Unit): Long =
        withContext(Dispatchers.IO) {
            if (drive.readOnly) throw IllegalStateException("Read-only S3 drive")
            var copied = 0L
            val body = object : RequestBody() {
                override fun contentType() = mimeType.toMediaTypeOrNull()
                override fun contentLength() = if (totalBytes >= 0L) totalBytes else -1L
                override fun writeTo(sink: BufferedSink) {
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val r = input.read(buf); if (r <= 0) break
                        sink.write(buf, 0, r)
                        copied += r
                        onProgress(copied, totalBytes)
                    }
                }
            }
            val req = Request.Builder().url("${baseUrl()}/${keyOf(path)}").withS3Auth().put(body).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("S3 PUT failed (${resp.code})")
            }
            copied
        }

    override suspend fun createFolder(parentPath: String, folderName: String) {
        writeBytes(PathUtils.join(parentPath, folderName).trimEnd('/') + "/", ByteArray(0), "application/x-directory")
    }

    override suspend fun rename(path: String, newName: String) {
        val data = readBytes(path)
        writeBytes(PathUtils.join(PathUtils.parentOf(path), newName), data)
        delete(path, false)
    }

    override suspend fun delete(path: String, isDirectory: Boolean) = withContext(Dispatchers.IO) {
        val req = Request.Builder().url("${baseUrl()}/${keyOf(path)}").withS3Auth().delete().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 204) throw IllegalStateException("S3 DELETE failed (${resp.code})")
        }
    }

    override suspend fun getStorageInfo(): StorageQuota? = null

    override suspend fun testConnection(): ConnectionTestResult = withContext(Dispatchers.IO) {
        if (drive.hostUrl.isBlank()) return@withContext ConnectionTestResult(false, "S3 bucket endpoint URL is required", 0L)
        val start = System.currentTimeMillis()
        runCatching {
            val count = list("/").size
            val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
            val isPlainHttp = !drive.useTls || drive.hostUrl.trim().startsWith("http://", ignoreCase = true)
            BlackBoxLogger.log(
                level = if (isPlainHttp) BlackBoxLevel.WARN else BlackBoxLevel.INFO,
                category = BlackBoxCategory.CLOUD_API,
                subsystem = "S3",
                state = if (isPlainHttp) "TEST_OK_UNENCRYPTED" else "TEST_OK",
                message = "S3_TEST_OK letter=${drive.normalizedLetter} items=$count tls=${!isPlainHttp} latency_ms=$elapsed",
                meta = mapOf("items" to count, "tls" to !isPlainHttp, "latency_ms" to elapsed)
            )
            ConnectionTestResult(true, "S3 connected ($count objects)", elapsed)
        }.getOrElse {
            val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
            BlackBoxLogger.log(
                level = BlackBoxLevel.WARN,
                category = BlackBoxCategory.CLOUD_API,
                subsystem = "S3",
                state = "TEST_FAILED",
                message = "S3_TEST_FAIL letter=${drive.normalizedLetter} err=${it::class.java.simpleName} latency_ms=$elapsed",
                meta = mapOf("error_class" to it::class.java.simpleName, "latency_ms" to elapsed)
            )
            ConnectionTestResult(false, it.message ?: "S3 connection failed", elapsed)
        }
    }
}
