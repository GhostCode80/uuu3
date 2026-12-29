package com.example.testing

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Isolated test-only TeraBox-compatible HTTP server backed by JDK 21's built-in [HttpServer].
 *
 * Strictly bound to loopback (`127.0.0.1:0`). Supports real OkHttp wire transfers, multipart
 * chunk parsing, MD5/SHA-256 checksum computation, remote directory/file listing, deterministic
 * fault injection at every upload lifecycle stage, and exact byte/retry counters.
 */
class MockTeraBoxHttpServer : Closeable {

    data class StoredRemoteFile(
        val path: String,
        val bytes: ByteArray,
        val md5: String,
        val sha256: String,
        val mtimeSec: Long = System.currentTimeMillis() / 1000L
    )

    data class UploadSession(
        val uploadId: String,
        val path: String,
        val expectedSize: Long,
        val blockList: List<String>,
        val chunks: ConcurrentHashMap<Int, ByteArray> = ConcurrentHashMap()
    )

    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 32)
    private val executor = Executors.newCachedThreadPool()

    val port: Int get() = server.address.port
    val baseUrl: String get() = "http://127.0.0.1:$port"

    val dirs: MutableSet<String> = ConcurrentHashMap.newKeySet<String>().apply { add("/") }
    val files = ConcurrentHashMap<String, StoredRemoteFile>()
    val sessions = ConcurrentHashMap<String, UploadSession>()

    // Telemetry counters
    val precreateCount = AtomicInteger(0)
    val reconcileQueryCount = AtomicInteger(0)
    val locateUploadCount = AtomicInteger(0)
    val mergeAttemptCount = AtomicInteger(0)
    val listCallCount = AtomicInteger(0)
    val chunkUploadsBySeq = ConcurrentHashMap<Int, AtomicInteger>()
    val chunkUploadsBySessionAndSeq = ConcurrentHashMap<String, AtomicInteger>()
    val totalNetworkBytesReceived = AtomicLong(0L)
    val totalAcknowledgedBytes = AtomicLong(0L)
    val duplicateChunkCount = AtomicInteger(0)

    // Fault-injection controls
    @Volatile var failChunkTransmitSeq: Int? = null
    @Volatile var failChunkTransmitRemaining = AtomicInteger(0)
    @Volatile var dropAfterAckChunkSeq: Int? = null
    @Volatile var dropAfterAckRemaining = AtomicInteger(0)
    @Volatile var failMergeRemaining = AtomicInteger(0)
    @Volatile var failMergeErrno: Int? = null
    @Volatile var failMergeHttpCode: Int = 500
    @Volatile var failPostMergeListRemaining = AtomicInteger(0)
    @Volatile var wrongPostMergeListSizeOnce = AtomicInteger(0)
    @Volatile var precreateFailRemaining = AtomicInteger(0)
    @Volatile var reconcileReturnsExpired31355 = false
    @Volatile var reconcileOmitBlockList = false
    @Volatile var reconcileReturnsNewUploadId = false
    @Volatile var onChunkAckCallback: ((uploadId: String, seq: Int, bytesLen: Int) -> Unit)? = null
    @Volatile private var hasCommittedAnyMerge = false

    init {
        server.executor = executor
        server.createContext("/main") { ex -> handleMainHtml(ex) }
        server.createContext("/api/home/info") { ex -> handleHomeInfo(ex) }
        server.createContext("/api/list") { ex -> handleList(ex) }
        server.createContext("/api/precreate") { ex -> handlePrecreate(ex) }
        server.createContext("/rest/2.0/pcs/file") { ex -> handleLocateUpload(ex) }
        server.createContext("/rest/2.0/pcs/superfile2") { ex -> handleSuperfile2(ex) }
        server.createContext("/api/create") { ex -> handleCreate(ex) }
        server.createContext("/api/quota") { ex -> handleQuota(ex) }
        server.start()
    }

    fun resetCountersAndFaults() {
        precreateCount.set(0)
        reconcileQueryCount.set(0)
        locateUploadCount.set(0)
        mergeAttemptCount.set(0)
        listCallCount.set(0)
        chunkUploadsBySeq.clear()
        chunkUploadsBySessionAndSeq.clear()
        totalNetworkBytesReceived.set(0L)
        totalAcknowledgedBytes.set(0L)
        duplicateChunkCount.set(0)
        failChunkTransmitSeq = null
        failChunkTransmitRemaining.set(0)
        dropAfterAckChunkSeq = null
        dropAfterAckRemaining.set(0)
        failMergeRemaining.set(0)
        failMergeErrno = null
        failMergeHttpCode = 500
        failPostMergeListRemaining.set(0)
        wrongPostMergeListSizeOnce.set(0)
        precreateFailRemaining.set(0)
        reconcileReturnsExpired31355 = false
        reconcileOmitBlockList = false
        reconcileReturnsNewUploadId = false
        onChunkAckCallback = null
        hasCommittedAnyMerge = false
    }

    fun hasStoredChunk(uploadId: String, seq: Int): Boolean =
        sessions[uploadId]?.chunks?.containsKey(seq) == true

    fun hasStoredChunkInAnySession(seq: Int): Boolean =
        sessions.values.any { it.chunks.containsKey(seq) }

    fun chunkAttemptCount(seq: Int): Int = chunkUploadsBySeq[seq]?.get() ?: 0

    fun totalChunkAttempts(): Int = chunkUploadsBySeq.values.sumOf { it.get() }

    private fun handleMainHtml(ex: HttpExchange) {
        val html = """<html><script>window.jsToken="ABCDEF1234567890"; var x={"bdstoken":"mockbds123"};</script></html>"""
        sendText(ex, 200, "text/html; charset=utf-8", html)
    }

    private fun handleHomeInfo(ex: HttpExchange) {
        sendJson(ex, 200, JSONObject().put("errno", 0).put("data", JSONObject().put("bdstoken", "mockbds123")))
    }

    private fun handleQuota(ex: HttpExchange) {
        sendJson(
            ex,
            200,
            JSONObject()
                .put("errno", 0)
                .put("total", 1024L * 1024L * 1024L * 1024L)
                .put("used", files.values.sumOf { it.bytes.size.toLong() })
        )
    }

    private fun handleList(ex: HttpExchange) {
        listCallCount.incrementAndGet()
        if (hasCommittedAnyMerge && failPostMergeListRemaining.get() > 0) {
            if (failPostMergeListRemaining.decrementAndGet() >= 0) {
                sendJson(ex, 500, JSONObject().put("errno", -1))
                return
            }
        }
        val query = parseQuery(ex.requestURI.rawQuery)
        val dir = normalizePath(query["dir"].orEmpty().ifBlank { "/" })
        val list = JSONArray()
        val seenDirs = hashSetOf<String>()

        for (d in dirs) {
            if (d != "/" && parentOf(d) == dir && seenDirs.add(d)) {
                list.put(
                    JSONObject()
                        .put("server_filename", nameOf(d))
                        .put("isdir", 1)
                        .put("size", 0L)
                        .put("server_mtime", System.currentTimeMillis() / 1000L)
                )
            }
        }
        for ((p, entry) in files) {
            if (parentOf(p) == dir) {
                val reportedSize = if (hasCommittedAnyMerge && wrongPostMergeListSizeOnce.get() > 0) {
                    if (wrongPostMergeListSizeOnce.decrementAndGet() >= 0) {
                        (entry.bytes.size - 1024).coerceAtLeast(1)
                    } else entry.bytes.size
                } else {
                    entry.bytes.size
                }
                list.put(
                    JSONObject()
                        .put("server_filename", nameOf(p))
                        .put("isdir", 0)
                        .put("size", reportedSize.toLong())
                        .put("md5", entry.md5)
                        .put("server_mtime", entry.mtimeSec)
                )
            }
        }
        sendJson(ex, 200, JSONObject().put("errno", 0).put("list", list))
    }

    private fun handlePrecreate(ex: HttpExchange) {
        val params = parseForm(ex.requestBody.readBytes().toString(Charsets.UTF_8))
        val autoInit = params["autoinit"] ?: "1"
        val requestedUploadId = params["uploadid"].orEmpty()
        if (autoInit == "0") {
            reconcileQueryCount.incrementAndGet()
            if (reconcileReturnsExpired31355) {
                sendJson(ex, 200, JSONObject().put("errno", 31355))
                return
            }
            val existing = sessions[requestedUploadId]
            if (existing != null) {
                val respId = if (reconcileReturnsNewUploadId) {
                    "mock_uid_new_${UUID.randomUUID().toString().replace("-", "").take(8)}"
                } else existing.uploadId
                val resp = JSONObject()
                    .put("errno", 0)
                    .put("return_type", 1)
                    .put("uploadid", respId)
                if (!reconcileOmitBlockList) {
                    val missing = JSONArray()
                    for (i in existing.blockList.indices) {
                        if (!existing.chunks.containsKey(i)) missing.put(i)
                    }
                    resp.put("block_list", missing)
                }
                sendJson(ex, 200, resp)
                return
            }
            sendJson(ex, 200, JSONObject().put("errno", 31355))
            return
        }

        precreateCount.incrementAndGet()
        if (precreateFailRemaining.get() > 0 && precreateFailRemaining.decrementAndGet() >= 0) {
            sendJson(ex, 500, JSONObject().put("errno", -1))
            return
        }
        val path = normalizePath(params["path"].orEmpty())
        val size = params["size"]?.toLongOrNull() ?: 0L
        val blockJson = params["block_list"].orEmpty().ifBlank { "[]" }
        val blockArr = runCatching { JSONArray(blockJson) }.getOrDefault(JSONArray())
        val blocks = List(blockArr.length()) { i -> blockArr.optString(i).lowercase() }
        val uploadId = "mock_uid_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        sessions[uploadId] = UploadSession(uploadId, path, size, blocks)

        val blockListIndices = JSONArray().apply {
            for (i in blocks.indices) put(i)
        }
        sendJson(
            ex,
            200,
            JSONObject()
                .put("errno", 0)
                .put("return_type", 1)
                .put("uploadid", uploadId)
                .put("block_list", blockListIndices)
        )
    }

    private fun handleLocateUpload(ex: HttpExchange) {
        locateUploadCount.incrementAndGet()
        sendJson(
            ex,
            200,
            JSONObject()
                .put("errno", 0)
                .put("servers", JSONArray().put(JSONObject().put("server", baseUrl)))
        )
    }

    private fun handleSuperfile2(ex: HttpExchange) {
        val query = parseQuery(ex.requestURI.rawQuery)
        val uploadId = query["uploadid"].orEmpty()
        val seq = query["partseq"]?.toIntOrNull() ?: -1
        val session = sessions[uploadId]
        val contentType = ex.requestHeaders.getFirst("Content-Type").orEmpty()
        val rawBody = ex.requestBody.readBytes()
        val fileBytes = extractMultipartFileBytes(contentType, rawBody)
        totalNetworkBytesReceived.addAndGet(fileBytes.size.toLong())

        val counter = chunkUploadsBySeq.computeIfAbsent(seq) { AtomicInteger(0) }
        counter.incrementAndGet()
        val sessionCounter = chunkUploadsBySessionAndSeq.computeIfAbsent("$uploadId|$seq") { AtomicInteger(0) }
        val attempt = sessionCounter.incrementAndGet()
        if (attempt > 1) {
            duplicateChunkCount.incrementAndGet()
        }

        if (session == null || seq < 0) {
            sendJson(ex, 400, JSONObject().put("errno", 31355))
            return
        }

        if (failChunkTransmitSeq == seq && failChunkTransmitRemaining.get() > 0) {
            if (failChunkTransmitRemaining.decrementAndGet() >= 0) {
                // Simulate hard socket abort mid-transmission before server ack
                ex.close()
                return
            }
        }

        // Record server acknowledgment BEFORE optional post-ack fault drop
        session.chunks[seq] = fileBytes
        totalAcknowledgedBytes.addAndGet(fileBytes.size.toLong())
        val chunkMd5 = md5Hex(fileBytes)
        onChunkAckCallback?.invoke(uploadId, seq, fileBytes.size)

        if (dropAfterAckChunkSeq == seq && dropAfterAckRemaining.get() > 0) {
            if (dropAfterAckRemaining.decrementAndGet() >= 0) {
                // Simulate response lost IMMEDIATELY AFTER remote server acknowledged chunk
                ex.close()
                return
            }
        }

        sendJson(ex, 200, JSONObject().put("errno", 0).put("md5", chunkMd5))
    }

    private fun handleCreate(ex: HttpExchange) {
        val params = parseForm(ex.requestBody.readBytes().toString(Charsets.UTF_8))
        val path = normalizePath(params["path"].orEmpty())
        val isDir = params["isdir"] == "1"
        if (isDir) {
            dirs.add(path)
            sendJson(ex, 200, JSONObject().put("errno", 0).put("path", path))
            return
        }

        mergeAttemptCount.incrementAndGet()
        if (failMergeRemaining.get() > 0) {
            if (failMergeRemaining.decrementAndGet() >= 0) {
                val err = failMergeErrno
                if (err != null) {
                    sendJson(ex, 200, JSONObject().put("errno", err))
                } else {
                    sendJson(ex, failMergeHttpCode, JSONObject().put("errno", -1))
                }
                return
            }
        }

        val uploadId = params["uploadid"].orEmpty()
        val session = sessions[uploadId]
        if (session == null) {
            sendJson(ex, 200, JSONObject().put("errno", 31355))
            return
        }
        val expectedChunks = session.blockList.size
        val assembled = ByteArrayOutputStream()
        for (i in 0 until expectedChunks) {
            val part = session.chunks[i]
            if (part == null) {
                sendJson(ex, 200, JSONObject().put("errno", 31355))
                return
            }
            assembled.write(part)
        }
        val fullBytes = assembled.toByteArray()
        val md5 = md5Hex(fullBytes)
        val sha256 = sha256Hex(fullBytes)
        dirs.add(parentOf(path))
        files[path] = StoredRemoteFile(path = path, bytes = fullBytes, md5 = md5, sha256 = sha256)
        hasCommittedAnyMerge = true
        sendJson(
            ex,
            200,
            JSONObject()
                .put("errno", 0)
                .put("path", path)
                .put("size", fullBytes.size.toLong())
                .put("md5", md5)
        )
    }

    private fun sendJson(ex: HttpExchange, status: Int, json: JSONObject) {
        sendText(ex, status, "application/json; charset=utf-8", json.toString())
    }

    private fun sendText(ex: HttpExchange, status: Int, contentType: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        ex.responseHeaders.set("Content-Type", contentType)
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun parseQuery(raw: String?): Map<String, String> = parseForm(raw.orEmpty())

    private fun parseForm(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        return raw.split('&').mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) null
            else URLDecoder.decode(pair.substring(0, idx), "UTF-8") to
                URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
        }.toMap()
    }

    private fun normalizePath(p: String): String {
        val clean = p.trim().replace('\\', '/')
        if (clean.isEmpty() || clean == "/") return "/"
        return "/" + clean.trim('/').split('/').filter { it.isNotEmpty() }.joinToString("/")
    }

    private fun parentOf(p: String): String {
        val norm = normalizePath(p)
        if (norm == "/") return "/"
        val idx = norm.lastIndexOf('/')
        return if (idx <= 0) "/" else norm.substring(0, idx)
    }

    private fun nameOf(p: String): String {
        val norm = normalizePath(p)
        return norm.substringAfterLast('/')
    }

    private fun extractMultipartFileBytes(contentType: String, rawBody: ByteArray): ByteArray {
        val boundaryToken = Regex("boundary=([^;\\s]+)").find(contentType)?.groupValues?.get(1)?.trim('"')
            ?: return rawBody
        val headerSep = "\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        val endMarker = "\r\n--$boundaryToken".toByteArray(Charsets.ISO_8859_1)
        val startIdx = indexOfBytes(rawBody, headerSep, 0)
        if (startIdx < 0) return rawBody
        val contentStart = startIdx + headerSep.size
        val contentEnd = indexOfBytes(rawBody, endMarker, contentStart)
        return if (contentEnd > contentStart) rawBody.copyOfRange(contentStart, contentEnd) else rawBody.copyOfRange(contentStart, rawBody.size)
    }

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray, from: Int): Int {
        outer@ for (i in from..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    override fun close() {
        runCatching { server.stop(0) }
        runCatching { executor.shutdownNow() }
    }

    companion object {
        fun md5Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        fun deterministicPayload(sizeBytes: Int, seed: Int = 7): ByteArray {
            val out = ByteArray(sizeBytes)
            var state = seed * 1103515245 + 12345
            var i = 0
            while (i < sizeBytes) {
                state = state * 1664525 + 1013904223
                out[i] = ((state ushr 16) and 0xFF).toByte()
                i++
            }
            return out
        }
    }
}
