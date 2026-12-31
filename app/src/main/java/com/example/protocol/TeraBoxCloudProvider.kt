package com.example.protocol

import com.example.data.ConnectionTestResult
import com.example.data.DriveEntity
import com.example.data.DriveProtocol
import com.example.data.FolderStats
import com.example.data.RemoteFile
import com.example.data.StorageQuota
import com.example.data.UploadCheckpointDao
import com.example.data.UploadCheckpointEntity
import com.example.diagnostics.AppEventLogger
import com.example.diagnostics.BlackBoxLogger
import com.example.diagnostics.EventCategory
import com.example.ui.components.formatBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Multi-mirror TeraBox cloud provider with:
 * - Full session bundle support (ALL cookies + ndus + jsToken + bdstoken)
 * - Automatic jsToken & bdstoken extraction/caching from /main HTML and /api/check/login
 * - Automatic failover across all TeraBox regional mirrors when one blocks or redirects to HTML
 * - TRUE resumable zero-copy 2-stream 4 MB chunked upload (precreate -> locateupload -> superfile2 -> create)
 * - Global 3s precreate pacing gate, 3.95 GB single-file guard, and strict /api/create size verification
 */
class TeraBoxCloudProvider(
    private val drive: DriveEntity,
    rawCredentialOrBundle: String
) : CloudProvider, RemoteConflictOperations {

    companion object {
        const val MAX_SINGLE_FILE_BYTES = 4_241_280_204L // 3.95 GB TeraBox single-file safety guard
        const val CHUNK_SIZE_BYTES = 4 * 1024 * 1024     // 4 MB slice size
        const val UPLINK_GUARD_DL_THRESHOLD_BPS = 600L * 1024L // 600 KB/s
        const val UPLINK_GUARD_CAP_BPS = 200L * 1024L          // 200 KB/s cap during heavy download
        private const val PRECREATE_MIN_INTERVAL_MS = 3_000L
        /**
         * Conservative default max age before discarding a persisted TeraBox uploadid session
         * and starting a fresh /api/precreate. TeraBox does not expose an authoritative TTL.
         */
        const val DEFAULT_MAX_UPLOAD_SESSION_AGE_MS = 10L * 60L * 1000L
        const val DEFAULT_MAX_PARALLEL_UPLOAD_STREAMS = 1
        const val DEFAULT_MAX_ACTIVE_TORRENT_UPLOADS = 2
        const val MAX_SESSION_31355_RETRIES = 3
        private const val STREAM_BUFFER_BYTES = 64 * 1024

        @Volatile
        var maxUploadSessionAgeMs: Long = DEFAULT_MAX_UPLOAD_SESSION_AGE_MS

        @Volatile
        var maxParallelUploadStreams: Int = DEFAULT_MAX_PARALLEL_UPLOAD_STREAMS

        @Volatile
        var maxActiveTorrentUploads: Int = DEFAULT_MAX_ACTIVE_TORRENT_UPLOADS

        /**
         * Global thread-safe token-bucket rate limiter shared across concurrent TeraBox uploads.
         * Rate = 0 means unlimited (unless uplink guard triggers).
         */
        class UploadRateLimiter {
            private val lock = Any()
            private var availableTokens: Double = 0.0
            private var lastRefillNs: Long = System.nanoTime()

            fun effectiveLimitBytesPerSec(userLimitKbps: Int, uplinkGuardActive: Boolean): Long {
                val userBps = if (userLimitKbps > 0) userLimitKbps.toLong() * 1024L else 0L
                val guardBps = if (uplinkGuardActive) UPLINK_GUARD_CAP_BPS else 0L
                return when {
                    userBps > 0L && guardBps > 0L -> minOf(userBps, guardBps)
                    userBps > 0L -> userBps
                    guardBps > 0L -> guardBps
                    else -> 0L
                }
            }

            fun acquire(bytes: Int, limitBytesPerSec: Long) {
                if (bytes <= 0 || limitBytesPerSec <= 0L) return
                val maxBurst = maxOf(limitBytesPerSec.toDouble() * 0.5, STREAM_BUFFER_BYTES.toDouble())
                var remaining = bytes.toDouble()
                while (remaining > 0.0) {
                    var sleepMs = 0L
                    synchronized(lock) {
                        val nowNs = System.nanoTime()
                        val elapsedSec = ((nowNs - lastRefillNs).coerceAtLeast(0L)) / 1_000_000_000.0
                        lastRefillNs = nowNs
                        availableTokens = (availableTokens + elapsedSec * limitBytesPerSec).coerceAtMost(maxBurst)
                        if (availableTokens >= 1.0) {
                            val take = minOf(remaining, availableTokens)
                            availableTokens -= take
                            remaining -= take
                        } else {
                            val deficit = minOf(remaining, STREAM_BUFFER_BYTES.toDouble()) - availableTokens
                            sleepMs = ((deficit / limitBytesPerSec) * 1000.0).toLong().coerceIn(5L, 250L)
                        }
                    }
                    if (sleepMs > 0L) {
                        runCatching { Thread.sleep(sleepMs) }
                    }
                }
            }

            fun reset() {
                synchronized(lock) {
                    availableTokens = 0.0
                    lastRefillNs = System.nanoTime()
                }
            }
        }

        val sharedUploadRateLimiter = UploadRateLimiter()

        @Volatile
        var userUploadLimitKbps: Int = 0

        /**
         * Pure helper determining whether a persisted upload checkpoint is safe to reuse.
         * Guards against reusing stale/expired uploadid sessions that trigger errno=31355
         * at merge time after uploading all chunks.
         */
        fun isUploadSessionReusable(
            cp: UploadCheckpointEntity,
            driveId: String,
            remotePath: String,
            fileSize: Long,
            chunkSize: Int,
            nowMs: Long = System.currentTimeMillis(),
            maxAgeMs: Long = maxUploadSessionAgeMs,
            sessionCreatedAtMs: Long? = null,
            expectedSourceFingerprint: String = "",
            sidecar: UploadCheckpointSidecar? = null
        ): Boolean {
            if (cp.driveId != driveId) return false
            if (cp.remotePath != remotePath) return false
            if (cp.totalSizeBytes != fileSize) return false
            if (cp.chunkSizeBytes != chunkSize) return false
            if (cp.uploadId.isBlank()) return false
            if (maxAgeMs <= 0L) return false
            if (expectedSourceFingerprint.isNotBlank()) {
                val persistedFp = sidecar?.sourceFingerprint?.takeIf { it.isNotBlank() }
                    ?: TeraBoxSessionTracker.decodeSourceFingerprint(cp.workingHost)
                if (persistedFp.isBlank() || !persistedFp.equals(expectedSourceFingerprint.trim(), ignoreCase = true)) {
                    return false
                }
            }
            val referenceMs = sessionCreatedAtMs
                ?: sidecar?.sessionCreatedAtMs?.takeIf { it > 0L }
                ?: TeraBoxSessionTracker.decodeSessionCreatedAtMs(cp.workingHost)
                ?: cp.updatedAtMs
            val ageMs = nowMs - referenceMs
            return ageMs in 0L..maxAgeMs
        }

        @Volatile
        var uplinkGuardEnabled: Boolean = true

        @Volatile
        private var activeBuiltInDlBps: Long = 0L

        fun updateBuiltInDownloadSpeed(bps: Long) {
            activeBuiltInDlBps = bps.coerceAtLeast(0L)
        }

        fun isUplinkGuardThrottling(): Boolean =
            uplinkGuardEnabled && activeBuiltInDlBps > UPLINK_GUARD_DL_THRESHOLD_BPS

        private val precreateMutex = Mutex()
        private val folderCacheMutex = Mutex()
        private val remotePathLocks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()
        private val verifiedFolderCache = java.util.concurrent.ConcurrentHashMap<String, String>()
        private val folderStatsCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, FolderStats>>()
        private const val FOLDER_STATS_TTL_MS = 2 * 60 * 1000L
        private const val MAX_FOLDER_STATS_API_CALLS = 60
        @Volatile
        private var lastPrecreateMs = 0L

        private fun lockForRemotePath(driveId: String, remotePath: String): Mutex {
            val key = "${driveId}|${remotePath.lowercase()}"
            return remotePathLocks.computeIfAbsent(key) { Mutex() }
        }

        /**
         * Shared exclusive lock per `(driveId, remotePath)` used by both upload workers and
         * [com.example.workers.RemoteConflictCoordinator] so two workers can never replace,
         * delete, or commit the same remote path concurrently.
         */
        suspend fun <T> withRemotePathLock(
            driveId: String,
            remotePath: String,
            block: suspend () -> T
        ): T = lockForRemotePath(driveId, remotePath).withLock { block() }

        enum class ChunkResponseVerdict {
            OK,
            SESSION_EXPIRED_31355,
            SESSION_EXPIRED_HTTP,
            AUTH_EXPIRED,
            RATE_LIMITED_429,
            SERVER_ERROR_5XX,
            NON_JSON_OR_INVALID_BODY,
            MD5_MISMATCH,
            ERRNO_ERROR
        }

        data class ChunkValidationResult(
            val verdict: ChunkResponseVerdict,
            val errno: Int = 0,
            val serverMd5: String = "",
            val detail: String = ""
        )

        /**
         * Strictly validates a TeraBox /superfile2 response.
         * Never treats HTTP 200 with HTML, empty body, non-zero errno, or mismatched chunk MD5 as success.
         */
        fun validateChunkResponse(
            httpCode: Int,
            body: String,
            expectedChunkMd5: String = ""
        ): ChunkValidationResult {
            val trimmed = body.trimStart()
            if (httpCode == 401 || httpCode == 403) {
                return ChunkValidationResult(ChunkResponseVerdict.AUTH_EXPIRED, httpCode, detail = "HTTP $httpCode auth expired")
            }
            if (httpCode == 429) {
                return ChunkValidationResult(ChunkResponseVerdict.RATE_LIMITED_429, httpCode, detail = "HTTP 429 rate limited")
            }
            if (httpCode in 500..599) {
                return ChunkValidationResult(ChunkResponseVerdict.SERVER_ERROR_5XX, httpCode, detail = "HTTP $httpCode server error")
            }
            val parsed = if (trimmed.startsWith("{")) runCatching { JSONObject(trimmed) }.getOrNull() else null
            val bodyErrno = parsed?.optInt("errno", 0) ?: 0
            val bodyErrorCode = parsed?.optInt("error_code", 0) ?: 0
            val effectiveErrno = if (bodyErrno != 0) bodyErrno else bodyErrorCode
            if (effectiveErrno == 31355) {
                return ChunkValidationResult(ChunkResponseVerdict.SESSION_EXPIRED_31355, 31355, detail = "errno 31355 session expired/invalid")
            }
            if (httpCode == 400 || httpCode == 404) {
                return ChunkValidationResult(ChunkResponseVerdict.SESSION_EXPIRED_HTTP, httpCode, detail = "HTTP $httpCode uploadid expired")
            }
            if (httpCode !in 200..299) {
                return ChunkValidationResult(ChunkResponseVerdict.ERRNO_ERROR, httpCode, detail = "HTTP $httpCode")
            }
            // HTTP 200 alone is NEVER enough: require valid JSON object without non-zero errno
            if (parsed == null) {
                return ChunkValidationResult(ChunkResponseVerdict.NON_JSON_OR_INVALID_BODY, -1, detail = "HTTP $httpCode non-JSON/empty body")
            }
            if (effectiveErrno != 0) {
                return ChunkValidationResult(ChunkResponseVerdict.ERRNO_ERROR, effectiveErrno, detail = "errno=$effectiveErrno")
            }
            val rawServerMd5 = parsed.optString("md5")
            val serverMd5 = TeraBoxVerification.sanitizeMd5Hex(rawServerMd5)
            val expectedNorm = TeraBoxVerification.sanitizeMd5Hex(expectedChunkMd5)
            if (expectedNorm.isNotEmpty() && serverMd5.isNotEmpty() && serverMd5 != expectedNorm) {
                return ChunkValidationResult(
                    verdict = ChunkResponseVerdict.MD5_MISMATCH,
                    errno = -1,
                    serverMd5 = serverMd5,
                    detail = "chunk md5 mismatch server=$serverMd5 local=$expectedNorm"
                )
            }
            val detail = if (TeraBoxVerification.isInvalidNonHexHash(rawServerMd5)) {
                "server chunk hash non-MD5 format — skipped checksum compare"
            } else ""
            return ChunkValidationResult(ChunkResponseVerdict.OK, 0, serverMd5 = serverMd5, detail = detail)
        }

        enum class MergeResponseVerdict {
            OK_NEEDS_LIST_VERIFY,
            ALREADY_EXISTS_MINUS_8,
            SESSION_EXPIRED_31355,
            TOKEN_REFRESH_RETRY,
            TRANSIENT_SERVER_RETRY,
            INVALID_RESPONSE,
            SIZE_OR_MD5_MISMATCH,
            FATAL_ERRNO
        }

        data class MergeValidationResult(
            val verdict: MergeResponseVerdict,
            val errno: Int = 0,
            val serverSize: Long = -1L,
            val serverMd5: String = "",
            val detail: String = ""
        )

        /**
         * Strictly validates a TeraBox /api/create (MERGE_CREATE) response.
         * Never treats HTTP 200 alone as success; requires valid JSON, errno == 0, matching size/md5,
         * and mandates an independent /api/list check before finalizing completion.
         */
        fun validateMergeCreateResponse(
            httpCode: Int,
            body: String,
            expectedSize: Long,
            expectedSingleChunkMd5: String = ""
        ): MergeValidationResult {
            if (httpCode == 429 || httpCode in 500..599) {
                return MergeValidationResult(MergeResponseVerdict.TRANSIENT_SERVER_RETRY, httpCode, detail = "HTTP $httpCode")
            }
            val trimmed = body.trimStart()
            if (!trimmed.startsWith("{")) {
                return MergeValidationResult(MergeResponseVerdict.INVALID_RESPONSE, -1, detail = "HTTP $httpCode non-JSON HTML body")
            }
            val json = runCatching { JSONObject(trimmed) }.getOrNull()
                ?: return MergeValidationResult(MergeResponseVerdict.INVALID_RESPONSE, -1, detail = "malformed JSON")
            if (httpCode !in 200..299) {
                return MergeValidationResult(MergeResponseVerdict.TRANSIENT_SERVER_RETRY, httpCode, detail = "HTTP $httpCode")
            }
            val errno = json.optInt("errno", -1)
            return when {
                errno == 0 -> {
                    val parsedSize = TeraBoxVerification.parseServerSize(json, "size")
                    val serverSize = parsedSize ?: -1L
                    val rawServerMd5 = if (json.has("md5") && !json.isNull("md5")) json.optString("md5") else ""
                    val serverMd5 = TeraBoxVerification.sanitizeMd5Hex(rawServerMd5)
                    val expectedMd5 = TeraBoxVerification.sanitizeMd5Hex(expectedSingleChunkMd5)
                    val sizeUnavailable = parsedSize == null || (serverSize == 0L && expectedSize > 0L)
                    when {
                        !sizeUnavailable && serverSize != expectedSize -> MergeValidationResult(
                            MergeResponseVerdict.SIZE_OR_MD5_MISMATCH,
                            0,
                            serverSize,
                            serverMd5,
                            "size mismatch server=$serverSize local=$expectedSize"
                        )
                        expectedMd5.isNotEmpty() && serverMd5.isNotEmpty() && serverMd5 != expectedMd5 -> MergeValidationResult(
                            MergeResponseVerdict.SIZE_OR_MD5_MISMATCH,
                            0,
                            serverSize,
                            serverMd5,
                            "md5 mismatch server=$serverMd5 local=$expectedMd5"
                        )
                        sizeUnavailable -> MergeValidationResult(
                            MergeResponseVerdict.OK_NEEDS_LIST_VERIFY,
                            0,
                            serverSize,
                            serverMd5,
                            "METADATA_UNAVAILABLE from merge response (size=${if (parsedSize == null) "missing" else parsedSize}) — verifying via /api/list"
                        )
                        TeraBoxVerification.isInvalidNonHexHash(rawServerMd5) -> MergeValidationResult(
                            MergeResponseVerdict.OK_NEEDS_LIST_VERIFY,
                            0,
                            serverSize,
                            "",
                            "server hash non-MD5 format — verifying via /api/list"
                        )
                        else -> MergeValidationResult(MergeResponseVerdict.OK_NEEDS_LIST_VERIFY, 0, serverSize, serverMd5)
                    }
                }
                errno == -8 -> MergeValidationResult(MergeResponseVerdict.ALREADY_EXISTS_MINUS_8, -8, detail = "path already exists")
                errno == 31355 -> MergeValidationResult(MergeResponseVerdict.SESSION_EXPIRED_31355, 31355, detail = "session expired/invalid")
                errno == 4000020 || errno == 4000023 || errno == 460030 || errno == -6 || errno == 105 ->
                    MergeValidationResult(MergeResponseVerdict.TOKEN_REFRESH_RETRY, errno, detail = "token/rate errno=$errno")
                else -> MergeValidationResult(MergeResponseVerdict.FATAL_ERRNO, errno, detail = "errno=$errno")
            }
        }

        private val activeCallsByFile = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CopyOnWriteArraySet<okhttp3.Call>>()

        @Volatile
        var tempCacheDir: java.io.File? = null

        private const val MIN_TEMP_FREE_RESERVE_BYTES = 100L * 1024L * 1024L

        fun cleanupStaleTempFiles(maxAgeMs: Long = 5 * 60 * 1000L) {
            val dir = tempCacheDir ?: return
            val cutoff = System.currentTimeMillis() - maxAgeMs
            runCatching {
                dir.listFiles()?.forEach { f ->
                    if (f.isFile && f.name.startsWith("tb_up_") && f.name.endsWith(".tmp") && f.lastModified() < cutoff) {
                        f.delete()
                    }
                }
            }
        }

        fun cancelActiveCalls(fileRowId: String) {
            activeCallsByFile[fileRowId]?.forEach { call ->
                runCatching { call.cancel() }
            }
        }

        fun cancelActiveCallsForPrefix(prefix: String) {
            activeCallsByFile.entries.forEach { (key, calls) ->
                if (key.startsWith(prefix)) {
                    calls.forEach { call -> runCatching { call.cancel() } }
                }
            }
        }

        private inline fun <T> withTrackedCall(fileRowId: String?, call: okhttp3.Call, block: (okhttp3.Call) -> T): T {
            if (fileRowId.isNullOrBlank()) return block(call)
            val set = activeCallsByFile.computeIfAbsent(fileRowId) { java.util.concurrent.CopyOnWriteArraySet() }
            set.add(call)
            return try {
                block(call)
            } finally {
                set.remove(call)
                if (set.isEmpty()) activeCallsByFile.remove(fileRowId, set)
            }
        }

        /**
         * Clears only disposable in-memory folder listing/stats caches on memory trim.
         * Never touches active OkHttp calls or persisted Room upload checkpoints.
         */
        fun clearDisposableCaches() {
            folderStatsCache.clear()
            verifiedFolderCache.clear()
        }

        /**
         * Evicts idle OkHttp sockets on memory pressure without cancelling active transfers.
         */
        fun evictIdleConnections() {
            runCatching { sharedClient.connectionPool.evictAll() }
        }

        private val telemetryEventListenerFactory = okhttp3.EventListener.Factory {
            object : okhttp3.EventListener() {
                private var dnsStartMono = -1L
                private var connectStartMono = -1L
                override fun dnsStart(call: okhttp3.Call, domainName: String) {
                    dnsStartMono = runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(-1L)
                }
                override fun dnsEnd(
                    call: okhttp3.Call,
                    domainName: String,
                    inetAddressList: List<java.net.InetAddress>
                ) {
                    if (dnsStartMono >= 0L) {
                        val ms = (runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(dnsStartMono) - dnsStartMono).coerceAtLeast(0L)
                        BlackBoxLogger.recordNetworkTiming(dnsMs = ms)
                    }
                }
                override fun connectStart(
                    call: okhttp3.Call,
                    inetSocketAddress: java.net.InetSocketAddress,
                    proxy: java.net.Proxy
                ) {
                    connectStartMono = runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(-1L)
                }
                override fun connectEnd(
                    call: okhttp3.Call,
                    inetSocketAddress: java.net.InetSocketAddress,
                    proxy: java.net.Proxy,
                    protocol: okhttp3.Protocol?
                ) {
                    if (connectStartMono >= 0L) {
                        val ms = (runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(connectStartMono) - connectStartMono).coerceAtLeast(0L)
                        BlackBoxLogger.recordNetworkTiming(connectMs = ms)
                    }
                }
                override fun connectFailed(
                    call: okhttp3.Call,
                    inetSocketAddress: java.net.InetSocketAddress,
                    proxy: java.net.Proxy,
                    protocol: okhttp3.Protocol?,
                    ioe: java.io.IOException
                ) {
                    val dur = if (connectStartMono >= 0L) {
                        (runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(connectStartMono) - connectStartMono).coerceAtLeast(0L)
                    } else 0L
                    BlackBoxLogger.recordNetworkTiming(retryDelta = 1L)
                    BlackBoxLogger.logInterruption(
                        category = com.example.diagnostics.InterruptionCategory.NETWORK_DISCONNECTION,
                        subsystem = "OKHTTP_CONNECT",
                        operationId = BlackBoxLogger.shortOpId("net", inetSocketAddress.hostString.orEmpty()),
                        previousState = "CONNECTING",
                        newState = "CONNECT_FAILED",
                        measuredConditions = "connectMs=$dur",
                        rootCause = ioe::class.java.simpleName + ": " + (ioe.message ?: "connect failed").take(120),
                        isInferredCause = false,
                        recoveryAction = "retry_or_failover_mirror",
                        recoveryResult = "pending",
                        durationMs = dur
                    )
                }
            }
        }

        private val TERABOX_HOST_SUFFIXES = listOf(
            "terabox.com",
            "1024tera.com",
            "teraboxapp.com",
            "teraboxcdn.com",
            "nephobox.com",
            "momerybox.com",
            "tibibox.com",
            "freeterabox.com",
            "mirrobox.com"
        )

        /**
         * Normalizes any TeraBox upload host or server URL to strict `https://`.
         * Prevents Android Network Security Policy `UnknownServiceException: CLEARTEXT`
         * failures on hosts such as `http://dm2-cdata.terabox.com` or `http://kul-cdata.terabox.com`.
         */
        private fun isLoopbackHost(rawUrl: String): Boolean {
            val host = runCatching { java.net.URI(rawUrl).host?.lowercase().orEmpty() }.getOrDefault("")
            return host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]"
        }

        internal fun normalizeHttpsUploadHost(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isBlank()) return ""
            return when {
                trimmed.startsWith("https://", ignoreCase = true) -> "https://" + trimmed.substring(8)
                trimmed.startsWith("http://", ignoreCase = true) -> {
                    if (isLoopbackHost(trimmed)) trimmed else "https://" + trimmed.substring(7)
                }
                trimmed.startsWith("//") -> "https:$trimmed"
                else -> "https://$trimmed"
            }
        }

        internal fun isTeraBoxDomain(host: String): Boolean {
            val h = host.lowercase()
            return TERABOX_HOST_SUFFIXES.any { h == it || h.endsWith(".$it") }
        }

        internal val httpsUpgradeInterceptor: okhttp3.Interceptor = okhttp3.Interceptor { chain ->
            val req = chain.request()
            val url = req.url
            val upgraded = if (url.scheme.equals("http", ignoreCase = true) && isTeraBoxDomain(url.host)) {
                val httpsUrl = url.newBuilder().scheme("https").port(443).build()
                req.newBuilder().url(httpsUrl).build()
            } else {
                req
            }
            chain.proceed(upgraded)
        }

        private val sharedClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .addInterceptor(httpsUpgradeInterceptor)
                .addNetworkInterceptor(httpsUpgradeInterceptor)
                .eventListenerFactory(telemetryEventListenerFactory)
                .connectionPool(okhttp3.ConnectionPool(4, 30, TimeUnit.SECONDS))
                .connectTimeout(45, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .followRedirects(true)
                .build()
        }

        /**
         * Dedicated chunk-upload client sharing [sharedClient]'s connection pool and timeouts,
         * with `retryOnConnectionFailure(false)` so OkHttp never silently retransmits an
         * ambiguous 4 MiB `superfile2` POST body before remote chunk reconciliation runs.
         */
        private val chunkUploadClient: OkHttpClient by lazy {
            sharedClient.newBuilder()
                .retryOnConnectionFailure(false)
                .build()
        }

        /** Test-only override routing API calls to an isolated localhost mock server without altering production config. */
        @Volatile
        internal var testEndpointOverrideUrl: String? = null

        /** Test-only override for /api/precreate pacing interval (default remains 3,000 ms in production). */
        @Volatile
        internal var precreateMinIntervalMsForTests: Long? = null

        private suspend fun awaitPrecreatePacing() {
            precreateMutex.withLock {
                val minInterval = if (com.example.BuildConfig.DEBUG) {
                    precreateMinIntervalMsForTests ?: PRECREATE_MIN_INTERVAL_MS
                } else {
                    PRECREATE_MIN_INTERVAL_MS
                }
                val now = System.currentTimeMillis()
                val elapsed = now - lastPrecreateMs
                if (minInterval > 0L && lastPrecreateMs > 0L && elapsed < minInterval) {
                    delay(minInterval - elapsed)
                }
                lastPrecreateMs = System.currentTimeMillis()
            }
        }
    }

    override val providerType: DriveProtocol = DriveProtocol.TERABOX
    override val displayLabel: String = "TeraBox (${drive.normalizedLetter})"
    override val supportsWrite: Boolean get() = !drive.readOnly

    private val bundle: TeraBoxSessionBundle = TeraBoxCookieHelper.decodeSession(rawCredentialOrBundle)

    @Volatile
    private var resolvedHost: String = (if (com.example.BuildConfig.DEBUG) testEndpointOverrideUrl else null)
        ?.trimEnd('/')?.takeIf { it.isNotBlank() }
        ?: TeraBoxCookieHelper.sanitizeHost(drive.hostUrl)
            .ifBlank { bundle.hostUrl }
            .ifBlank { "https://www.1024terabox.com" }

    @Volatile
    private var cachedJsToken: String = bundle.jsToken

    @Volatile
    private var cachedBdstoken: String = bundle.bdstoken

    private val mirrorCandidates: List<String>
        get() {
            if (com.example.BuildConfig.DEBUG) {
                testEndpointOverrideUrl?.trimEnd('/')?.takeIf { it.isNotBlank() }?.let { return listOf(it) }
            }
            return buildList {
                add(resolvedHost)
                listOf(
                    "https://www.1024terabox.com",
                    "https://www.terabox.com",
                    "https://www.1024tera.com",
                    "https://www.terabox.app",
                    "https://www.teraboxapp.com",
                    "https://dm.1024terabox.com",
                    "https://dm.terabox.com",
                    "https://www.freeterabox.com",
                    "https://www.nephobox.com"
                ).forEach { if (!contains(it)) add(it) }
            }
        }

    private val desktopUa =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    private val cookieHeader: String
        get() {
            val clean = bundle.cookieHeader.trim()
            return when {
                clean.isEmpty() -> ""
                clean.contains("=") -> clean
                else -> "ndus=$clean"
            }
        }

    private val client: OkHttpClient get() = sharedClient

    private fun Request.Builder.withTeraHeaders(host: String, isApi: Boolean = true): Request.Builder {
        header("User-Agent", desktopUa)
        header("Accept-Language", "en-US,en;q=0.9")
        header("Referer", "$host/main?category=all")
        header("Origin", host)
        if (isApi) {
            header("Accept", "application/json, text/plain, */*")
            header("X-Requested-With", "XMLHttpRequest")
        } else {
            header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        }
        if (cookieHeader.isNotBlank()) header("Cookie", cookieHeader)
        return this
    }

    private fun buildAuthParams(jsToken: String, bdstoken: String): String = buildString {
        append("app_id=250528&web=1&channel=dubox&clienttype=0")
        if (jsToken.isNotBlank()) append("&jsToken=").append(URLEncoder.encode(jsToken, "UTF-8"))
        if (bdstoken.isNotBlank()) append("&bdstoken=").append(URLEncoder.encode(bdstoken, "UTF-8"))
    }

    private suspend fun ensureTokens(host: String, forceRefresh: Boolean = false): Pair<String, String> = withContext(Dispatchers.IO) {
        if (!forceRefresh && cachedJsToken.isNotBlank()) {
            return@withContext cachedJsToken to cachedBdstoken
        }
        var foundJs = cachedJsToken
        var foundBds = cachedBdstoken

        runCatching {
            val req = Request.Builder().url("$host/main?category=all").withTeraHeaders(host, isApi = false).get().build()
            client.newCall(req).execute().use { resp ->
                val html = readBoundedResponseText(resp, maxBytes = 6 * 1024 * 1024)
                if (foundJs.isBlank() || forceRefresh) {
                    val m = Regex("""fn%28%22([A-Fa-f0-9]+)%22%29""").find(html)
                        ?: Regex(""""jsToken"\s*:\s*"([^"]+)"""").find(html)
                        ?: Regex("""window\.jsToken\s*=\s*['"]([^'"]+)['"]""").find(html)
                    m?.groupValues?.get(1)?.takeIf { it.isNotBlank() }?.let { foundJs = it }
                }
                if (foundBds.isBlank() || forceRefresh) {
                    val m = Regex(""""bdstoken"\s*:\s*"([^"]+)"""").find(html)
                    m?.groupValues?.get(1)?.takeIf { it.isNotBlank() }?.let { foundBds = it }
                }
            }
        }

        if (foundBds.isBlank()) {
            runCatching {
                val req = Request.Builder()
                    .url("$host/api/home/info?${buildAuthParams(foundJs, "")}")
                    .withTeraHeaders(host)
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    val body = readBoundedResponseText(resp)
                    if (body.trimStart().startsWith("{")) {
                        val json = JSONObject(body)
                        val bds = json.optJSONObject("data")?.optString("bdstoken")
                            ?: json.optString("bdstoken")
                        if (!bds.isNullOrBlank()) foundBds = bds
                    }
                }
            }
        }

        cachedJsToken = foundJs
        cachedBdstoken = foundBds
        foundJs to foundBds
    }

    private fun readBoundedResponseBody(resp: okhttp3.Response, maxBytes: Int = 4 * 1024 * 1024): String =
        readBoundedResponseText(resp, maxBytes)

    private suspend fun executeJsonAcrossMirrors(
        forceRefreshTokens: Boolean = false,
        buildRequest: (host: String, jsToken: String, bdstoken: String) -> Request
    ): Pair<String, JSONObject> = withContext(Dispatchers.IO) {
        var lastError: Exception? = null
        val mirrors = mirrorCandidates.take(5)
        for (host in mirrors) {
            try {
                val (jsToken, bdstoken) = ensureTokens(host, forceRefresh = forceRefreshTokens)
                val req = buildRequest(host, jsToken, bdstoken)
                client.newCall(req).execute().use { resp ->
                    val code = resp.code
                    val body = readBoundedResponseBody(resp)
                    if (code == 429) {
                        val retryAfterMs = resp.header("Retry-After")?.trim()?.toLongOrNull()
                            ?.let { (it * 1000L).coerceIn(1_500L, 10_000L) } ?: 2_500L
                        lastError = IllegalStateException("Mirror $host rate limited (HTTP 429)")
                        delay(retryAfterMs)
                        continue
                    }
                    if (code in 500..599) {
                        lastError = IllegalStateException("Mirror $host server error (HTTP $code)")
                        delay(1_500L)
                        continue
                    }
                    if (code == 401 || code == 403) {
                        lastError = IllegalStateException("Authentication rejected on $host (HTTP $code) — please re-login")
                        continue
                    }
                    if (!body.trimStart().startsWith("{")) {
                        lastError = IllegalStateException("Mirror $host returned HTML/challenge (HTTP $code)")
                        continue
                    }
                    val json = JSONObject(body)
                    val errno = json.optInt("errno", 0)
                    // Refresh jsToken/bdstoken once if TeraBox requests renewal or rejects CSRF (including 460030 and blank initial jsToken)
                    if (errno == 4000020 || errno == 4000023 || errno == 460030 || errno == -6 || errno == 105) {
                        val (freshJs, freshBds) = ensureTokens(host, forceRefresh = true)
                        if (freshJs != jsToken || freshBds != bdstoken) {
                            val retryReq = buildRequest(host, freshJs, freshBds)
                            client.newCall(retryReq).execute().use { retryResp ->
                                val retryBody = readBoundedResponseBody(retryResp)
                                if (retryResp.isSuccessful && retryBody.trimStart().startsWith("{")) {
                                    val retryJson = runCatching { JSONObject(retryBody) }.getOrNull()
                                    if (retryJson != null) {
                                        val retryErrno = retryJson.optInt("errno", 0)
                                        if (retryErrno != -6 && retryErrno != 105 && retryErrno != 400141 && retryErrno != 460030) {
                                            resolvedHost = host
                                            return@withContext host to retryJson
                                        }
                                        lastError = IllegalStateException(describeErrno(retryErrno, host))
                                        continue
                                    }
                                }
                            }
                        }
                    }
                    // If auth/CSRF error on first mirror, try next mirror before giving up
                    if (errno == -6 || errno == 105 || errno == 400141 || errno == 460030) {
                        lastError = IllegalStateException(describeErrno(errno, host))
                        continue
                    }
                    resolvedHost = host
                    return@withContext host to json
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw (lastError ?: IllegalStateException("Unable to reach any TeraBox mirror"))
    }

    private fun describeErrno(errno: Int, host: String): String = when (errno) {
        -6 -> "Auth rejected ($host, errno -6). Re-login or import ALL cookies including ndus + ndut_fmt + browserid."
        -7 -> "Invalid folder path or filename (errno -7)."
        -9 -> "Folder does not exist yet on TeraBox (errno -9)."
        -8 -> "File or folder already exists (errno -8)."
        105 -> "CSRF/jsToken missing or rejected (errno 105). Re-login or paste jsToken in Import tab."
        400141, 9019 -> "Verification/captcha required — open 'Browse in Web' on T: to verify your session."
        4000020, 4000023, 460030 -> "Session/jsToken expired (errno $errno) — refreshing TeraBox session tokens automatically."
        31355 -> "TeraBox merge/upload session invalidated (errno 31355) — verifying remote metadata before restarting."
        else -> "TeraBox API error ($errno) on $host."
    }

    override suspend fun list(path: String): List<RemoteFile> = withContext(Dispatchers.IO) {
        if (cookieHeader.isBlank()) throw IllegalStateException("Please log in to TeraBox or import your cookies first")
        val target = PathUtils.join(drive.basePath.ifBlank { "/" }, path)
        val encoded = URLEncoder.encode(target, "UTF-8")

        val (host, json) = executeJsonAcrossMirrors { h, js, bds ->
            val url = "$h/api/list?${buildAuthParams(js, bds)}&order=time&desc=1&showempty=0&page=1&num=1000&dir=$encoded"
            Request.Builder().url(url).withTeraHeaders(h).get().build()
        }

        val errno = json.optInt("errno", -1)
        if (errno != 0) throw IllegalStateException(describeErrno(errno, host))
        val arr = json.optJSONArray("list") ?: return@withContext emptyList()
        (0 until arr.length()).map { i ->
            val obj = arr.getJSONObject(i)
            val name = obj.optString("server_filename")
            val isDir = obj.optInt("isdir", 0) == 1
            val size = obj.optLong("size", 0L)
            val mtime = obj.optLong("server_mtime", 0L) * 1000L
            RemoteFile(
                name = name,
                path = PathUtils.join(path, name),
                isDirectory = isDir,
                sizeBytes = if (isDir) 0L else size,
                lastModifiedMs = mtime,
                mimeType = if (isDir) "vnd.android.document/directory" else guessMimeType(name)
            )
        }
    }

    override suspend fun getStorageInfo(): StorageQuota? = withContext(Dispatchers.IO) {
        if (cookieHeader.isBlank()) return@withContext null
        runCatching {
            val (_, json) = executeJsonAcrossMirrors { h, js, bds ->
                val url = "$h/api/quota?checkexpire=1&checkfree=1&${buildAuthParams(js, bds)}"
                Request.Builder().url(url).withTeraHeaders(h).get().build()
            }
            if (json.optInt("errno", -1) != 0) return@runCatching null
            val total = json.optLong("total", -1L)
            val used = json.optLong("used", -1L)
            if (total > 0L) StorageQuota(total, used.coerceAtLeast(0L)) else null
        }.getOrNull()
    }

    private fun normalizeRemoteDir(rawPath: String): String {
        val clean = rawPath.trim().replace('\\', '/')
        if (clean.isEmpty() || clean == "/") return "/"
        return "/" + clean.trim('/').split('/').filter { it.isNotEmpty() }.joinToString("/")
    }

    private fun normalizeFullRemotePath(rawOrRelativePath: String): String {
        val base = normalizeRemoteDir(drive.basePath.ifBlank { "/" })
        val clean = normalizeRemoteDir(rawOrRelativePath)
        if (base == "/") return clean
        return if (clean.equals(base, ignoreCase = true) || clean.startsWith("$base/", ignoreCase = true)) {
            clean
        } else {
            normalizeRemoteDir(PathUtils.join(base, clean))
        }
    }

    private fun invalidateStatsCacheForAncestors(fullPath: String) {
        val norm = normalizeRemoteDir(fullPath)
        var cur = norm
        while (true) {
            folderStatsCache.remove("${drive.id}|${cur.lowercase()}")
            if (cur == "/") break
            cur = PathUtils.parentOf(cur)
        }
    }

    override suspend fun invalidateCachesForFile(fullPath: String) {
        val normalizedFull = normalizeFullRemotePath(fullPath)
        val parentDir = normalizeRemoteDir(PathUtils.parentOf(normalizedFull))
        invalidateStatsCacheForAncestors(parentDir)
        var cur = normalizedFull
        while (true) {
            verifiedFolderCache.remove("${drive.id}|${cur.lowercase()}")
            if (cur == "/") break
            cur = PathUtils.parentOf(cur)
        }
    }

    override fun describeError(errno: Int): String = describeErrno(errno, resolvedHost)

    override fun isAuthErrno(errno: Int): Boolean =
        errno == -6 || errno == 105 || errno == 400141 || errno == 9019 || errno == 4000020 || errno == 4000023 || errno == 460030

    override suspend fun lookupRemoteFile(fullPath: String): Pair<Int, RemoteFile?> = withContext(Dispatchers.IO) {
        if (cookieHeader.isBlank()) return@withContext -6 to null
        val normalized = normalizeFullRemotePath(fullPath)
        val parentDir = normalizeRemoteDir(PathUtils.parentOf(normalized))
        val fileName = PathUtils.nameOf(normalized)
        if (fileName.isBlank()) return@withContext -7 to null
        findRemoteFile(parentDir, fileName)
    }

    private suspend fun listRawEntries(fullDirPath: String): Pair<Int, List<RemoteFile>> = withContext(Dispatchers.IO) {
        val target = normalizeRemoteDir(fullDirPath)
        val encoded = URLEncoder.encode(target, "UTF-8")
        val allItems = mutableListOf<RemoteFile>()
        var page = 1
        while (page <= 5) {
            val pageNum = page
            val (_, json) = executeJsonAcrossMirrors { h, js, bds ->
                val url = "$h/api/list?${buildAuthParams(js, bds)}&order=name&desc=0&showempty=0&page=$pageNum&num=1000&dir=$encoded"
                Request.Builder().url(url).withTeraHeaders(h).get().build()
            }
            val errno = json.optInt("errno", -1)
            if (errno != 0) {
                if (page == 1) return@withContext errno to emptyList()
                break
            }
            val arr = json.optJSONArray("list") ?: break
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val name = obj.optString("server_filename")
                val isDir = obj.optInt("isdir", 0) == 1
                val parsedSize = if (isDir) 0L else (TeraBoxVerification.parseServerSize(obj, "size") ?: -1L)
                val mtime = obj.optLong("server_mtime", 0L) * 1000L
                val md5 = if (isDir) "" else TeraBoxVerification.parseRemoteMd5(obj)
                allItems.add(
                    RemoteFile(
                        name = name,
                        path = PathUtils.join(target, name),
                        isDirectory = isDir,
                        sizeBytes = if (isDir) 0L else parsedSize.coerceAtLeast(0L),
                        lastModifiedMs = mtime,
                        mimeType = if (isDir) "vnd.android.document/directory" else guessMimeType(name),
                        md5 = md5
                    )
                )
            }
            if (arr.length() < 1000) break
            page++
        }
        0 to allItems
    }

    /**
     * Targeted paginated lookup for upload duplicate-detection and post-commit verification.
     * Unlike [listRawEntries] (capped at 5,000 items for fast UI folder stats), this scans up to
     * 50,000 entries and distinguishes API errors (errno != 0) from confirmed absence.
     */
    private suspend fun findRemoteFile(fullDirPath: String, fileName: String): Pair<Int, RemoteFile?> = withContext(Dispatchers.IO) {
        val target = normalizeRemoteDir(fullDirPath)
        val encoded = URLEncoder.encode(target, "UTF-8")
        var page = 1
        while (page <= 50) {
            val pageNum = page
            val (_, json) = executeJsonAcrossMirrors { h, js, bds ->
                val url = "$h/api/list?${buildAuthParams(js, bds)}&order=time&desc=1&showempty=0&page=$pageNum&num=1000&dir=$encoded"
                Request.Builder().url(url).withTeraHeaders(h).get().build()
            }
            val errno = json.optInt("errno", -1)
            if (errno != 0) return@withContext errno to null
            val arr = json.optJSONArray("list") ?: return@withContext 0 to null
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val isDir = obj.optInt("isdir", 0) == 1
                if (isDir) continue
                val name = obj.optString("server_filename")
                if (name.equals(fileName, ignoreCase = true)) {
                    val size = TeraBoxVerification.parseServerSize(obj, "size") ?: -1L
                    val mtime = obj.optLong("server_mtime", 0L) * 1000L
                    val md5 = TeraBoxVerification.parseRemoteMd5(obj)
                    return@withContext 0 to RemoteFile(
                        name = name,
                        path = PathUtils.join(target, name),
                        isDirectory = false,
                        sizeBytes = size,
                        lastModifiedMs = mtime,
                        mimeType = guessMimeType(name),
                        md5 = md5
                    )
                }
            }
            if (arr.length() < 1000) break
            page++
        }
        0 to null
    }

    /**
     * Recursively sums TeraBox file sizes & counts inside [virtualPath] using /api/list,
     * caching results for 2 minutes so the File Manager stays fast and responsive.
     */
    override suspend fun calculateFolderStats(path: String): FolderStats = withContext(Dispatchers.IO) {
        val fullTarget = normalizeRemoteDir(PathUtils.join(drive.basePath.ifBlank { "/" }, path))
        val cacheKey = "${drive.id}|${fullTarget.lowercase()}"
        val now = System.currentTimeMillis()
        folderStatsCache[cacheKey]?.let { (ts, stats) ->
            if (now - ts < FOLDER_STATS_TTL_MS) return@withContext stats
        }

        val queue = ArrayDeque<String>()
        val visited = HashSet<String>()
        queue.add(fullTarget)
        visited.add(fullTarget.lowercase())

        var totalBytes = 0L
        var fileCount = 0
        var calls = 0
        while (queue.isNotEmpty() && calls < MAX_FOLDER_STATS_API_CALLS) {
            val cur = queue.removeFirst()
            calls++
            val (errno, entries) = runCatching { listRawEntries(cur) }.getOrDefault(-1 to emptyList())
            if (errno != 0) continue
            for (item in entries) {
                if (item.isDirectory) {
                    val normChild = normalizeRemoteDir(item.path)
                    if (visited.add(normChild.lowercase())) {
                        queue.addLast(normChild)
                    }
                } else {
                    totalBytes += item.sizeBytes
                    fileCount++
                }
            }
        }
        val stats = FolderStats(totalBytes = totalBytes, fileCount = fileCount)
        folderStatsCache[cacheKey] = now to stats
        stats
    }

    /**
     * Checks TeraBox /api/list for each folder segment before creating anything, caches verified
     * paths across uploads/retries, and explicitly uses rtype=0 when creating missing folders so
     * TeraBox NEVER appends _YYYYMMDD_HHMMSS duplicate suffixes.
     */
    private suspend fun ensureFolderExists(fullDirPath: String): String = withContext(Dispatchers.IO) {
        val target = normalizeRemoteDir(fullDirPath)
        if (target == "/") return@withContext "/"
        val targetKey = "${drive.id}|${target.lowercase()}"
        verifiedFolderCache[targetKey]?.let { return@withContext it }

        folderCacheMutex.withLock {
            verifiedFolderCache[targetKey]?.let { return@withLock it }

            val segments = target.trim('/').split('/').filter { it.isNotEmpty() }
            var currentParent = "/"
            for (seg in segments) {
                val candidate = normalizeRemoteDir(PathUtils.join(currentParent, seg))
                val candidateKey = "${drive.id}|${candidate.lowercase()}"
                val cached = verifiedFolderCache[candidateKey]
                if (cached != null) {
                    currentParent = cached
                    continue
                }

                val (listErrno, existingEntries) = runCatching { listRawEntries(currentParent) }
                    .getOrDefault(-1 to emptyList())
                val matchedDir = if (listErrno == 0) {
                    existingEntries.firstOrNull { it.isDirectory && it.name.equals(seg, ignoreCase = true) }
                } else null

                if (matchedDir != null) {
                    val actualPath = normalizeRemoteDir(PathUtils.join(currentParent, matchedDir.name))
                    verifiedFolderCache[candidateKey] = actualPath
                    verifiedFolderCache["${drive.id}|${actualPath.lowercase()}"] = actualPath
                    BlackBoxLogger.logFileOp("FOLDER_REUSE", actualPath, "verified via /api/list")
                    currentParent = actualPath
                    continue
                }

                // Folder missing — create strictly with rtype=0 (never rtype=2/3 auto-rename!)
                val mkStart = System.currentTimeMillis()
                val (host, json) = executeJsonAcrossMirrors { h, js, bds ->
                    val body = FormBody.Builder()
                        .add("path", candidate)
                        .add("isdir", "1")
                        .add("block_list", "[]")
                        .add("rtype", "0")
                        .build()
                    Request.Builder()
                        .url("$h/api/create?a=commit&${buildAuthParams(js, bds)}")
                        .withTeraHeaders(h)
                        .post(body)
                        .build()
                }
                val mkLatency = System.currentTimeMillis() - mkStart
                val errno = json.optInt("errno", -1)
                BlackBoxLogger.logCloudApi(
                    operation = "MKDIR",
                    path = candidate,
                    httpStatus = 200,
                    latencyMs = mkLatency,
                    errno = errno,
                    detail = "rtype=0"
                )
                when (errno) {
                    0 -> {
                        val returnedPath = normalizeRemoteDir(json.optString("path").ifBlank { candidate })
                        verifiedFolderCache[candidateKey] = returnedPath
                        verifiedFolderCache["${drive.id}|${returnedPath.lowercase()}"] = returnedPath
                        BlackBoxLogger.logFileOp("MKDIR_REMOTE", returnedPath, "created rtype=0")
                        currentParent = returnedPath
                    }
                    -8 -> {
                        // Already exists on TeraBox — re-list once to capture exact casing & reuse
                        val (_, refreshed) = runCatching { listRawEntries(currentParent) }
                            .getOrDefault(-1 to emptyList())
                        val existing = refreshed.firstOrNull { it.isDirectory && it.name.equals(seg, ignoreCase = true) }
                        val actualPath = if (existing != null) {
                            normalizeRemoteDir(PathUtils.join(currentParent, existing.name))
                        } else {
                            candidate
                        }
                        verifiedFolderCache[candidateKey] = actualPath
                        verifiedFolderCache["${drive.id}|${actualPath.lowercase()}"] = actualPath
                        BlackBoxLogger.logFileOp("FOLDER_REUSE", actualPath, "exists errno=-8")
                        currentParent = actualPath
                    }
                    else -> throw IllegalStateException(describeErrno(errno, host))
                }
            }
            verifiedFolderCache[targetKey] = currentParent
            currentParent
        }
    }

    override suspend fun createFolder(parentPath: String, folderName: String) = withContext(Dispatchers.IO) {
        if (drive.readOnly) throw IllegalStateException("TeraBox drive is Read-Only")
        val fullPath = normalizeRemoteDir(PathUtils.join(drive.basePath.ifBlank { "/" }, PathUtils.join(parentPath, folderName)))
        ensureFolderExists(fullPath)
        Unit
    }

    /**
     * Memory-bounded streaming RequestBody reading `[offset, offset + length)` from any
     * [ChunkedUploadSource] (zero-copy `RandomAccessFile`, seekable SAF channel, or bounded
     * sequential SAF stream) using 64 KB socket buffers — never allocates a 4 MB ByteArray.
     */
    private class ChunkedSliceRequestBody(
        private val source: ChunkedUploadSource,
        private val offset: Long,
        private val length: Long,
        private val mediaType: MediaType?,
        private val shouldAbortIo: (() -> Boolean)? = null,
        private val onBytesSent: ((Long) -> Unit)? = null
    ) : RequestBody() {
        @Volatile
        var storageReadMs: Long = 0L
            private set

        @Volatile
        var writeCompletedAtMs: Long = 0L
            private set

        override fun contentType(): MediaType? = mediaType
        override fun contentLength(): Long = length
        override fun writeTo(sink: BufferedSink) {
            val buf = ByteArray(STREAM_BUFFER_BYTES)
            var totalReadNs = 0L
            val openStartNs = System.nanoTime()
            source.openSliceReaderWithControl(offset, length, shouldAbortIo).use { reader ->
                totalReadNs += (System.nanoTime() - openStartNs).coerceAtLeast(0L)
                var remaining = length
                var pendingReportBytes = 0L
                var lastReportMs = System.currentTimeMillis()
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val rStartNs = System.nanoTime()
                    val read = reader.read(buf, 0, toRead)
                    totalReadNs += (System.nanoTime() - rStartNs).coerceAtLeast(0L)
                    if (read <= 0) break
                    val limitBps = sharedUploadRateLimiter.effectiveLimitBytesPerSec(
                        userLimitKbps = userUploadLimitKbps,
                        uplinkGuardActive = isUplinkGuardThrottling()
                    )
                    if (limitBps > 0L) {
                        sharedUploadRateLimiter.acquire(read, limitBps)
                    }
                    sink.write(buf, 0, read)
                    remaining -= read
                    if (onBytesSent != null) {
                        pendingReportBytes += read
                        val nowMs = System.currentTimeMillis()
                        if (nowMs - lastReportMs >= 500L) {
                            lastReportMs = nowMs
                            onBytesSent.invoke(pendingReportBytes)
                            pendingReportBytes = 0L
                        }
                    }
                }
                if (remaining > 0L) {
                    throw SourceDocumentModifiedException(
                        "Upload source ended early while streaming ${source.displayName} (missing=${remaining}B)"
                    )
                }
                if (onBytesSent != null && pendingReportBytes > 0L) {
                    onBytesSent.invoke(pendingReportBytes)
                }
            }
            storageReadMs = totalReadNs / 1_000_000L
            writeCompletedAtMs = System.currentTimeMillis()
        }
    }

    override suspend fun uploadFromFile(
        path: String,
        file: java.io.File,
        mimeType: String,
        onProgress: (Long, Long) -> Unit
    ): Long = uploadFromFileResumable(
        path = path,
        file = file,
        mimeType = mimeType,
        fileRowId = null,
        checkpointDao = null,
        onResumed = null,
        onProgress = onProgress
    )

    suspend fun uploadFromFileResumable(
        path: String,
        file: java.io.File,
        mimeType: String,
        fileRowId: String?,
        checkpointDao: UploadCheckpointDao?,
        onResumed: ((Int, Int) -> Unit)? = null,
        onStageChanged: ((String) -> Unit)? = null,
        beforeChunk: (suspend () -> Unit)? = null,
        autoReplaceIncomplete: Boolean = false,
        autoVerifyIdentical: Boolean = false,
        onProgress: (Long, Long) -> Unit
    ): Long {
        if (!file.exists()) throw IllegalStateException("Source file missing: ${file.name}")
        return uploadFromSourceResumable(
            path = path,
            source = FileChunkedUploadSource(file, STREAM_BUFFER_BYTES),
            mimeType = mimeType,
            fileRowId = fileRowId,
            checkpointDao = checkpointDao,
            onResumed = onResumed,
            onStageChanged = onStageChanged,
            beforeChunk = beforeChunk,
            autoReplaceIncomplete = autoReplaceIncomplete,
            autoVerifyIdentical = autoVerifyIdentical,
            onProgress = onProgress
        )
    }

    suspend fun uploadFromSourceResumable(
        path: String,
        source: ChunkedUploadSource,
        mimeType: String,
        fileRowId: String?,
        checkpointDao: UploadCheckpointDao?,
        onResumed: ((Int, Int) -> Unit)? = null,
        onStageChanged: ((String) -> Unit)? = null,
        beforeChunk: (suspend () -> Unit)? = null,
        autoReplaceIncomplete: Boolean = false,
        autoVerifyIdentical: Boolean = false,
        sidecarStore: UploadCheckpointSidecarStore? = null,
        precomputedBlockJson: String? = null,
        precomputedChunkSha256s: Map<Int, String> = emptyMap(),
        shouldAbortIo: (() -> Boolean)? = null,
        onProgress: (Long, Long) -> Unit
    ): Long = withContext(Dispatchers.IO) {
        if (drive.readOnly) throw IllegalStateException("TeraBox drive is Read-Only")
        if (cookieHeader.isBlank()) throw IllegalStateException("Please log in to TeraBox first")
        if (!source.verifySourceStillValid()) {
            throw SourceDocumentModifiedException("Source file missing or changed before upload: ${source.displayName}")
        }

        val fileSize = source.sizeBytes
        if (fileSize < 0L) {
            throw IllegalStateException("Source file size unavailable: ${source.displayName}")
        }
        if (fileSize > MAX_SINGLE_FILE_BYTES) {
            throw IllegalStateException("File exceeds TeraBox 3.95 GB single-file limit (${String.format("%.2f", fileSize / (1024.0 * 1024.0 * 1024.0))} GB)")
        }

        val sourceFingerprint = source.identityToken
        val rawFullPath = PathUtils.join(drive.basePath.ifBlank { "/" }, path)
        val chunkSize = CHUNK_SIZE_BYTES
        var (activeHost, precheckJs) = resolvedHost to ensureTokens(resolvedHost).first
        var activeBds = cachedBdstoken

        // Reuse existing target folder (checked via /api/list + cache) and never auto-rename with rtype=2/3
        val targetParentRaw = PathUtils.parentOf(rawFullPath)
        val resolvedParentDir = if (targetParentRaw != "/") {
            ensureFolderExists(targetParentRaw)
        } else {
            "/"
        }
        val targetFileName = PathUtils.nameOf(rawFullPath)
        val fullPath = PathUtils.join(resolvedParentDir, targetFileName)
        val opId = BlackBoxLogger.shortOpId("up", "${drive.id}|$fullPath|$fileSize")
        val pathMutex = lockForRemotePath(drive.id, fullPath)

        // Prevent duplicate concurrent upload/merge of the exact same remote file within this process
        try {
        pathMutex.withLock {

        fun computeFileMd5IfSingleChunk(): String = source.computeFullMd5IfSingleChunk(chunkSize)

        suspend fun verifyExistingRemoteOrThrowConflict(
            existing: RemoteFile,
            reason: String
        ): Pair<RemoteConflictInfo, RemoteVerificationResult> {
            val localMd5 = computeFileMd5IfSingleChunk()
            val vr = TeraBoxVerification.evaluate(
                expectedLocalSize = fileSize,
                localMd5 = localMd5,
                serverSizePresent = existing.sizeBytes >= 0L,
                serverSize = existing.sizeBytes,
                serverMd5Raw = existing.md5,
                remoteEntryExists = true,
                listErrno = 0,
                isFreshPostUpload = false
            )
            val info = RemoteConflictInfo.classify(
                remotePath = fullPath,
                localSize = fileSize,
                remoteSize = existing.sizeBytes,
                localMd5 = localMd5,
                remoteMd5 = TeraBoxVerification.sanitizeMd5Hex(existing.md5),
                remoteConfirmedPresent = true,
                reasonOverride = "${vr.state.name}: ${vr.reason} ($reason)"
            )
            if (vr.state == RemoteVerificationState.VERIFIED_IDENTICAL || vr.state == RemoteVerificationState.SIZE_MATCH_ONLY) {
                AppEventLogger.info(
                    EventCategory.REMOTE_VERIFY,
                    "IDENTICAL_REMOTE_DETECTED path=$fullPath localSize=$fileSize remoteSize=${existing.sizeBytes} " +
                        "verificationState=${vr.state.name} detectionPoint=$reason"
                )
            }
            return info to vr
        }

        suspend fun throwConflict(
            info: RemoteConflictInfo,
            verificationState: RemoteVerificationState? = null,
            detectionPoint: String = ""
        ): Nothing {
            throw RemotePathConflictException(
                remotePath = info.remotePath,
                localSize = info.localSize,
                remoteSize = info.remoteSize,
                localMd5 = info.localMd5,
                remoteMd5 = info.remoteMd5,
                conflictInfo = info,
                message = info.toErrorMessage(),
                verificationState = verificationState,
                detectionPoint = detectionPoint
            )
        }

        // Check if exact remote path already exists BEFORE uploading
        var didAutoReplaceIncomplete = false
        val (checkErrno, existingSameFile) = runCatching { findRemoteFile(resolvedParentDir, targetFileName) }
            .getOrDefault(-1 to null)
        if (checkErrno == 0 && existingSameFile != null) {
            onStageChanged?.invoke("REMOTE_VERIFICATION")
            val (conflictInfo, preVr) = verifyExistingRemoteOrThrowConflict(existingSameFile, "pre-upload check")
            if (autoVerifyIdentical && preVr.state == RemoteVerificationState.VERIFIED_IDENTICAL) {
                // Short-circuit immediately — do NOT compute block list or create an upload session
                throwConflict(conflictInfo, preVr.state, "pre_upload")
            }
            if (conflictInfo.kind.isEligibleForAutoReplace && autoReplaceIncomplete && !didAutoReplaceIncomplete) {
                didAutoReplaceIncomplete = true
                BlackBoxLogger.logFileOp(
                    "AUTO_REPLACE_INCOMPLETE_START",
                    fullPath,
                    "remote=${conflictInfo.remoteSize}B < local=${conflictInfo.localSize}B",
                    operationId = opId
                )
                val delOutcome = deleteRemoteFileAndVerify(fullPath)
                when (delOutcome) {
                    is RemoteDeleteVerification.ConfirmedDeleted -> {
                        invalidateCachesForFile(fullPath)
                        if (fileRowId != null && checkpointDao != null) {
                            runCatching { checkpointDao.deleteById(fileRowId) }
                        }
                        onProgress(0L, fileSize)
                        BlackBoxLogger.logFileOp(
                            "AUTO_REPLACE_INCOMPLETE_OK",
                            fullPath,
                            "deleted & verified via /api/list; restarting clean upload",
                            operationId = opId
                        )
                    }
                    is RemoteDeleteVerification.StillPresent -> {
                        throwConflict(
                            conflictInfo.copy(
                                reason = "Incomplete remote file could not be confirmed deleted via /api/list — tap Replace or Retry"
                            ),
                            preVr.state,
                            "pre_upload"
                        )
                    }
                    is RemoteDeleteVerification.Failed -> {
                        throwConflict(
                            conflictInfo.copy(
                                reason = "Auto-replace delete failed: ${delOutcome.message}"
                            ),
                            preVr.state,
                            "pre_upload"
                        )
                    }
                }
            } else {
                throwConflict(conflictInfo, preVr.state, "pre_upload")
            }
        }

        // Compute chunk MD5 list + per-chunk SHA-256 fingerprints in a single bounded 64 KB pass
        var cachedBlockJson: String? = precomputedBlockJson
        var cachedTotalChunks = if (precomputedBlockJson != null) {
            runCatching { JSONArray(precomputedBlockJson).length() }.getOrDefault(0)
        } else 0
        val chunkSha256Map = linkedMapOf<Int, String>().apply {
            putAll(precomputedChunkSha256s)
        }

        suspend fun computeBlockList(): Pair<String, Int> {
            cachedBlockJson?.let { return it to cachedTotalChunks }
            val (json, shaMap) = source.computeBlockListAndChunkSha256s(chunkSize, shouldAbortIo)
            cachedBlockJson = json
            cachedTotalChunks = shaMap.size.coerceAtLeast(1)
            chunkSha256Map.clear()
            chunkSha256Map.putAll(shaMap)
            return json to cachedTotalChunks
        }


        var forceFreshSession = false
        var confirmedSize = -1L
        var lastFailedUploadId = ""
        var lastSessionCreatedAtMs: Long? = null

        if (sidecarStore != null && fileRowId != null) {
            UploadCheckpointSidecarStore.validateCheckpointCapacityOrThrow(fileSize, chunkSize)
        }

        for (sessionAttempt in 0..MAX_SESSION_31355_RETRIES) {
            try {
                // Attempt to resume from a persisted Room DB checkpoint ONLY if it matches AND the
                // underlying /api/precreate session (not just last chunk updatedAtMs!) is within max age.
                val rawCp = if (!forceFreshSession && fileRowId != null && checkpointDao != null) {
                    checkpointDao.getById(fileRowId)
                } else null
                val sidecar = if (!forceFreshSession && fileRowId != null && sidecarStore != null) {
                    sidecarStore.reconcile(
                        fileRowId = fileRowId,
                        roomUploadId = rawCp?.uploadId,
                        roomNextPartSeq = rawCp?.nextPartSeq ?: 0,
                        roomUploadedBytes = rawCp?.uploadedBytes ?: 0L
                    ).sidecar
                } else null
                val checkNowMs = System.currentTimeMillis()
                val trackedCreatedAt = rawCp?.let {
                    sidecar?.sessionCreatedAtMs?.takeIf { ts -> ts > 0L }
                        ?: TeraBoxSessionTracker.resolveCheckpointSessionCreatedAtMs(
                            workingHost = it.workingHost,
                            driveId = drive.id,
                            remotePath = fullPath,
                            uploadId = it.uploadId,
                            fallbackUpdatedAtMs = null
                        )
                }
                val existingCp = if (rawCp != null) {
                    if (isUploadSessionReusable(
                            cp = rawCp,
                            driveId = drive.id,
                            remotePath = fullPath,
                            fileSize = fileSize,
                            chunkSize = chunkSize,
                            nowMs = checkNowMs,
                            maxAgeMs = maxUploadSessionAgeMs,
                            sessionCreatedAtMs = trackedCreatedAt,
                            expectedSourceFingerprint = sourceFingerprint,
                            sidecar = sidecar
                        )
                    ) {
                        rawCp
                    } else {
                        val persistedFp = sidecar?.sourceFingerprint?.takeIf { it.isNotBlank() }
                            ?: TeraBoxSessionTracker.decodeSourceFingerprint(rawCp.workingHost)
                        val fpMismatch = sourceFingerprint.isNotBlank() &&
                            !persistedFp.equals(sourceFingerprint, ignoreCase = true)
                        val refMs = trackedCreatedAt ?: rawCp.updatedAtMs
                        val ageMs = TeraBoxSessionTracker.sessionAgeMs(refMs, checkNowMs)
                        BlackBoxLogger.logCloudApi(
                            operation = if (fpMismatch) "PRECREATE_SOURCE_CHANGED" else "PRECREATE_SESSION_EXPIRED",
                            path = fullPath,
                            httpStatus = 0,
                            latencyMs = 0L,
                            detail = if (fpMismatch) {
                                "[TERABOX_SESSION] discarding checkpoint because source identity changed prevFp=${persistedFp.take(10)} currFp=${sourceFingerprint.take(10)}"
                            } else {
                                "[TERABOX_SESSION] discarding stale checkpoint uploadId=${rawCp.uploadId.take(12)} sessionAgeMs=$ageMs maxAgeMs=$maxUploadSessionAgeMs prevPart=${rawCp.nextPartSeq} persistedCreationTs=${trackedCreatedAt != null}"
                            }
                        )
                        TeraBoxSessionTracker.removeSession(drive.id, fullPath, rawCp.uploadId)
                        if (fileRowId != null && checkpointDao != null) {
                            runCatching { checkpointDao.deleteById(fileRowId) }
                        }
                        if (fileRowId != null) sidecarStore?.delete(fileRowId)
                        null
                    }
                } else null

                var workingHost: String
                var uploadId: String
                var blockJson: String
                var totalChunks: Int
                var startPartSeq: Int
                var uploadedBytes: Long
                var sessionCreatedAtMs: Long
                var precreateInfo: PrecreateSessionInfo? = null
                val acknowledgedChunks = linkedSetOf<Int>()
                var networkBytesUploaded = sidecar?.networkBytesUploaded ?: 0L
                var remoteAcknowledgedBytes = sidecar?.remoteAcknowledgedBytes ?: 0L

                if (existingCp != null) {
                    workingHost = sidecar?.cleanWorkingHost?.takeIf { it.isNotBlank() }
                        ?: TeraBoxSessionTracker.stripSessionMetadata(existingCp.workingHost)
                    uploadId = existingCp.uploadId
                    blockJson = existingCp.blockListJson
                    totalChunks = runCatching { JSONArray(blockJson).length() }.getOrDefault(0).coerceAtLeast(1)
                    startPartSeq = existingCp.nextPartSeq.coerceIn(0, totalChunks)
                    uploadedBytes = existingCp.uploadedBytes.coerceIn(0L, fileSize)
                    acknowledgedChunks.addAll(
                        sidecar?.acknowledgedChunks?.takeIf { it.isNotEmpty() }
                            ?: TeraBoxSessionTracker.decodeAcknowledgedChunks(existingCp.workingHost)
                    )
                    for (idx in 0 until startPartSeq) {
                        acknowledgedChunks.add(idx)
                    }
                    sidecar?.chunkSha256ByIndex?.let { savedHashes ->
                        chunkSha256Map.putAll(savedHashes)
                    }
                    // Verify recorded SHA-256 fingerprints of acknowledged local chunks BEFORE trusting acks
                    if (acknowledgedChunks.isNotEmpty() && sidecar != null) {
                        verifyAcknowledgedSourceChunksOrThrow(
                            source = source,
                            acknowledgedChunks = acknowledgedChunks,
                            recordedChunkSha256s = sidecar.chunkSha256ByIndex,
                            chunkSize = chunkSize,
                            fileRowId = fileRowId,
                            checkpointDao = checkpointDao,
                            sidecarStore = sidecarStore,
                            uploadId = uploadId,
                            fullPath = fullPath,
                            shouldAbortIo = shouldAbortIo
                        )
                    }
                    sessionCreatedAtMs = trackedCreatedAt ?: existingCp.updatedAtMs
                    TeraBoxSessionTracker.recordSessionCreated(drive.id, fullPath, uploadId, sessionCreatedAtMs)
                    lastSessionCreatedAtMs = sessionCreatedAtMs
                    onResumed?.invoke(startPartSeq, totalChunks)
                    onProgress(uploadedBytes, fileSize)
                } else {
                    val (computedBlockJson, computedTotalChunks) = computeBlockList()
                    blockJson = computedBlockJson
                    totalChunks = computedTotalChunks

                    // Global 3-second pacing gate between TeraBox /api/precreate calls prevents 4000023 blocks
                    awaitPrecreatePacing()

                    val preStart = System.currentTimeMillis()
                    val (preHost, preJson) = executeJsonAcrossMirrors(forceRefreshTokens = forceFreshSession) { h, js, bds ->
                        val preBody = FormBody.Builder()
                            .add("path", fullPath)
                            .add("size", fileSize.toString())
                            .add("isdir", "0")
                            .add("autoinit", "1")
                            .add("block_list", blockJson)
                            .add("rtype", "0")
                            .build()
                        Request.Builder()
                            .url("$h/api/precreate?${buildAuthParams(js.ifBlank { precheckJs }, bds.ifBlank { activeBds })}")
                            .withTeraHeaders(h)
                            .post(preBody)
                            .build()
                    }
                    val preLatencyMs = (System.currentTimeMillis() - preStart).coerceAtLeast(0L)
                    val preErrno = preJson.optInt("errno", -1)
                    val isFreshPrecreate = true
                    com.example.workers.UploadScheduler.recordSessionCreateLatency(preLatencyMs, preErrno)
                    BlackBoxLogger.logCloudApi(
                        operation = "PRECREATE",
                        path = fullPath,
                        httpStatus = 200,
                        latencyMs = preLatencyMs,
                        errno = preErrno,
                        chunkSizeBytes = chunkSize,
                        detail = "[TERABOX_SESSION] chunks=$totalChunks fresh=$isFreshPrecreate return_type=${preJson.optInt("return_type", 1)} rtype=0 attempt=${sessionAttempt + 1}",
                        operationId = opId,
                        extraMeta = mapOf("session_create_ms" to preLatencyMs)
                    )
                    BlackBoxLogger.recordDataFlow(
                        stage = com.example.diagnostics.DataFlowStage.SESSION_CREATE,
                        subsystem = "TERABOX_UPLOAD",
                        operationId = opId,
                        detail = "precreate errno=$preErrno chunks=$totalChunks return_type=${preJson.optInt("return_type", 1)}",
                        fileId = fileRowId.orEmpty(),
                        durationMs = preLatencyMs
                    )
                    if (preErrno == -8) {
                        val (eErrno, existing) = runCatching { findRemoteFile(resolvedParentDir, targetFileName) }
                            .getOrDefault(-1 to null)
                        if (eErrno == 0 && existing != null) {
                            onStageChanged?.invoke("REMOTE_VERIFICATION")
                            val (cInfo, preVr) = verifyExistingRemoteOrThrowConflict(existing, "precreate errno=-8")
                            throwConflict(cInfo, preVr.state, "precreate_errno_8")
                        }
                        throwConflict(
                            RemoteConflictInfo.classify(
                                remotePath = fullPath,
                                localSize = fileSize,
                                remoteSize = -1L,
                                remoteConfirmedPresent = false,
                                metadataError = "TeraBox reported existing path (errno=-8) but metadata could not be verified via /api/list"
                            ),
                            verificationState = RemoteVerificationState.METADATA_UNAVAILABLE,
                            detectionPoint = "precreate_errno_8"
                        )
                    }
                    if (preErrno != 0) throw IllegalStateException(describeErrno(preErrno, preHost))

                    val parsedInfo = TeraBoxSessionTracker.parsePrecreateSessionInfo(preJson, preHost, totalChunks)
                    precreateInfo = parsedInfo

                    if (parsedInfo.isRapidUploadHit) {
                        val rapidConfirmed = verifyRemoteAfterRapidHit(
                            resolvedParentDir = resolvedParentDir,
                            targetFileName = targetFileName,
                            fullPath = fullPath,
                            fileSize = fileSize,
                            fileRowId = fileRowId,
                            checkpointDao = checkpointDao,
                            opId = opId,
                            onStageChanged = onStageChanged
                        )
                        if (rapidConfirmed != null) {
                            confirmedSize = rapidConfirmed
                            break
                        }
                    }

                    val returnedId = parsedInfo.uploadId
                    if (returnedId.isBlank()) throw IllegalStateException("TeraBox did not return an uploadid on $preHost")
                    workingHost = preHost
                    uploadId = returnedId
                    sessionCreatedAtMs = System.currentTimeMillis()
                    lastSessionCreatedAtMs = sessionCreatedAtMs
                    TeraBoxSessionTracker.recordSessionCreated(drive.id, fullPath, uploadId, sessionCreatedAtMs)

                    val missingBlocks = parsedInfo.missingBlockIndices
                    val cachedBlockCount = (totalChunks - missingBlocks.size).coerceAtLeast(0)
                    for (idx in 0 until totalChunks) {
                        if (idx !in missingBlocks) acknowledgedChunks.add(idx)
                    }
                    startPartSeq = 0
                    uploadedBytes = computeCachedUploadedBytes(totalChunks, missingBlocks, chunkSize, fileSize)

                    if (forceFreshSession) {
                        BlackBoxLogger.logCloudApi(
                            operation = "SESSION_REFRESH_OK",
                            path = fullPath,
                            httpStatus = 200,
                            latencyMs = preLatencyMs,
                            detail = "[TERABOX_SESSION] refreshed uploadId=${uploadId.take(12)} cachedChunks=$cachedBlockCount/$totalChunks missing=${missingBlocks.size} return_type=${parsedInfo.returnType}",
                            operationId = opId
                        )
                        BlackBoxLogger.logStructured(
                            eventName = com.example.diagnostics.DiagnosticEventNames.TERABOX_SESSION_REFRESH_COMPLETED,
                            severity = com.example.diagnostics.DiagnosticSeverity.INFO,
                            category = com.example.diagnostics.BlackBoxCategory.CLOUD_API,
                            component = "TERABOX_UPLOAD",
                            message = "TeraBox session refreshed (cached=$cachedBlockCount/$totalChunks)",
                            operation = "session_refresh",
                            outcome = com.example.diagnostics.DiagnosticOutcome.RECOVERED,
                            reasonCode = "fresh_session_created",
                            correlationId = opId,
                            transferIdRaw = fileRowId.orEmpty(),
                            durationMs = preLatencyMs,
                            retryAttempt = sessionAttempt,
                            meta = mapOf(
                                "cached_chunks" to cachedBlockCount,
                                "total_chunks" to totalChunks,
                                "missing_chunks" to missingBlocks.size,
                                "size_bucket" to com.example.diagnostics.DiagnosticCorrelation.fileSizeBucket(fileSize)
                            )
                        )
                        onResumed?.invoke(cachedBlockCount, totalChunks)
                        onProgress(uploadedBytes, fileSize)
                    } else {
                        BlackBoxLogger.logStructured(
                            eventName = com.example.diagnostics.DiagnosticEventNames.TERABOX_SESSION_CREATED,
                            severity = com.example.diagnostics.DiagnosticSeverity.INFO,
                            category = com.example.diagnostics.BlackBoxCategory.CLOUD_API,
                            component = "TERABOX_UPLOAD",
                            message = "TeraBox upload session created (chunks=$totalChunks, cached=$cachedBlockCount)",
                            operation = "precreate",
                            outcome = com.example.diagnostics.DiagnosticOutcome.SUCCESS,
                            reasonCode = "session_ready",
                            correlationId = opId,
                            transferIdRaw = fileRowId.orEmpty(),
                            durationMs = preLatencyMs,
                            meta = mapOf(
                                "total_chunks" to totalChunks,
                                "cached_chunks" to cachedBlockCount,
                                "size_bucket" to com.example.diagnostics.DiagnosticCorrelation.fileSizeBucket(fileSize)
                            )
                        )
                    }

                    persistUploadCheckpoint(
                        checkpointDao = checkpointDao,
                        sidecarStore = sidecarStore,
                        source = source,
                        fileRowId = fileRowId,
                        fullPath = fullPath,
                        workingHost = workingHost,
                        sessionCreatedAtMs = sessionCreatedAtMs,
                        sourceFingerprint = sourceFingerprint,
                        acknowledgedChunks = acknowledgedChunks,
                        chunkSha256ByIndex = chunkSha256Map,
                        uploadId = uploadId,
                        blockJson = blockJson,
                        fileSize = fileSize,
                        chunkSize = chunkSize,
                        nextPartSeq = 0,
                        uploadedBytes = uploadedBytes,
                        totalChunks = totalChunks,
                        networkBytesUploaded = networkBytesUploaded,
                        remoteAcknowledgedBytes = remoteAcknowledgedBytes
                    )
                }

                val (finalJs, finalBds) = ensureTokens(workingHost)

                // Locate regional upload servers dynamically (keep all returned candidates)
                val encodedPath = URLEncoder.encode(fullPath, "UTF-8")
                val uploadHosts = locateUploadHosts(workingHost, fullPath, encodedPath, uploadId, fileRowId)

                // Upload 1 sequential 4 MB slice at a time via zero-copy RandomAccessFile streaming (<1 MB heap)
                val blockMd5List = runCatching {
                    val arr = JSONArray(blockJson)
                    List(arr.length()) { i -> arr.optString(i).trim().lowercase() }
                }.getOrDefault(emptyList())
                var partSeq = startPartSeq
                var lastProgressEmit = 0L
                val mediaType = mimeType.toMediaTypeOrNull()
                val fileName = PathUtils.nameOf(path)
                val inFlightBytes = java.util.concurrent.atomic.AtomicLong(0L)

                suspend fun reconcileChunkStateViaPrecreate(seq: Int): Boolean {
                    return try {
                        val reqBody = FormBody.Builder()
                            .add("path", fullPath)
                            .add("size", fileSize.toString())
                            .add("isdir", "0")
                            .add("autoinit", "0")
                            .add("uploadid", uploadId)
                            .add("block_list", blockJson)
                            .add("rtype", "0")
                            .build()
                        val req = Request.Builder()
                            .url("$workingHost/api/precreate?${buildAuthParams(finalJs.ifBlank { precheckJs }, finalBds.ifBlank { activeBds })}")
                            .withTeraHeaders(workingHost)
                            .post(reqBody)
                            .build()
                        val recStart = System.currentTimeMillis()
                        withTrackedCall(fileRowId, client.newCall(req)) { call ->
                            call.execute().use { resp ->
                                val body = readBoundedResponseText(resp)
                                val latMs = (System.currentTimeMillis() - recStart).coerceAtLeast(0L)
                                if (resp.code !in 200..299 || !body.trimStart().startsWith("{")) {
                                    BlackBoxLogger.logCloudApi(
                                        operation = "SUPERFILE2_RECONCILE_INCONCLUSIVE",
                                        path = fullPath,
                                        httpStatus = resp.code,
                                        latencyMs = latMs,
                                        chunkIndex = seq,
                                        detail = "non-JSON/HTTP ${resp.code} — will retry chunk safely",
                                        operationId = opId
                                    )
                                    return@use false
                                }
                                val json = JSONObject(body)
                                val errno = json.optInt("errno", -1)
                                if (errno == 31355) {
                                    throw SessionExpiredRestartException(31355, describeErrno(31355, workingHost))
                                }
                                if (errno != 0) return@use false
                                val recInfo = TeraBoxSessionTracker.parsePrecreateSessionInfo(json, workingHost, totalChunks)
                                // Safety: only reuse chunk when the SAME upload session explicitly confirms it
                                // in block_list (or return_type == 2). Never assume success on a different uploadid
                                // or omitted block_list!
                                val sameSessionConfirmed = (recInfo.uploadId == uploadId || recInfo.isRapidUploadHit) &&
                                    TeraBoxSessionTracker.isChunkConfirmedOnServer(seq, recInfo)
                                BlackBoxLogger.logCloudApi(
                                    operation = if (sameSessionConfirmed) "SUPERFILE2_RECONCILED_REMOTE_ACK" else "SUPERFILE2_RECONCILE_MISSING",
                                    path = fullPath,
                                    httpStatus = resp.code,
                                    latencyMs = latMs,
                                    chunkIndex = seq,
                                    detail = if (sameSessionConfirmed) {
                                        "server explicitly confirmed chunk #$seq stored in uploadId=${uploadId.take(12)} — skipping retransmission"
                                    } else {
                                        "chunk #$seq not confirmed in same session (respUid=${recInfo.uploadId.take(12)}, explicit=${recInfo.hasExplicitBlockList}) — safely retrying"
                                    },
                                    operationId = opId
                                )
                                BlackBoxLogger.logStructured(
                                    eventName = com.example.diagnostics.DiagnosticEventNames.TERABOX_CHUNK_RECONCILIATION_RESULT,
                                    severity = if (sameSessionConfirmed) com.example.diagnostics.DiagnosticSeverity.INFO else com.example.diagnostics.DiagnosticSeverity.WARN,
                                    category = com.example.diagnostics.BlackBoxCategory.CLOUD_API,
                                    component = "TERABOX_UPLOAD",
                                    message = if (sameSessionConfirmed) "Chunk #$seq confirmed remotely — reused without retransmission" else "Chunk #$seq unconfirmed remotely — retrying safely",
                                    operation = "reconcile_chunk",
                                    outcome = if (sameSessionConfirmed) com.example.diagnostics.DiagnosticOutcome.RECOVERED else com.example.diagnostics.DiagnosticOutcome.RETRY,
                                    reasonCode = if (sameSessionConfirmed) "remote_ack_confirmed" else "remote_ack_missing",
                                    correlationId = opId,
                                    transferIdRaw = fileRowId.orEmpty(),
                                    durationMs = latMs,
                                    meta = mapOf("chunk_index" to seq, "explicit_block_list" to recInfo.hasExplicitBlockList, "http_status" to resp.code)
                                )
                                sameSessionConfirmed
                            }
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: SessionExpiredRestartException) {
                        throw e
                    } catch (_: Exception) {
                        false
                    }
                }

                suspend fun uploadSingleChunk(seq: Int): Long {
                    val offset = seq.toLong() * chunkSize.toLong()
                    val sliceLen = minOf(chunkSize.toLong(), (fileSize - offset).coerceAtLeast(0L))
                    if (sliceLen <= 0L) return 0L
                    val expectedMd5 = blockMd5List.getOrNull(seq).orEmpty()

                    var chunkOk = false
                    var lastChunkErr: Exception? = null
                    for (attempt in 0 until 3) {
                        val targetHost = uploadHosts[(seq + attempt) % uploadHosts.size]
                        var sentThisAttempt = 0L
                        val bodyWriteCompleted = java.util.concurrent.atomic.AtomicBoolean(false)
                        var sliceBodyRef: ChunkedSliceRequestBody? = null
                        var ambiguousFailure = false
                        try {
                            val upUrl = "$targetHost/rest/2.0/pcs/superfile2?method=upload&app_id=250528&channel=dubox&clienttype=0&web=1&path=$encodedPath&uploadid=$uploadId&partseq=$seq"
                            val sliceBody = ChunkedSliceRequestBody(source, offset, sliceLen, mediaType, shouldAbortIo) { delta ->
                                sentThisAttempt += delta
                                if (sentThisAttempt >= sliceLen) bodyWriteCompleted.set(true)
                                val liveTotal = (uploadedBytes + inFlightBytes.addAndGet(delta)).coerceAtMost(fileSize)
                                onProgress(liveTotal, fileSize)
                            }
                            sliceBodyRef = sliceBody
                            val multipart = MultipartBody.Builder()
                                .setType(MultipartBody.FORM)
                                .addFormDataPart("file", fileName, sliceBody)
                                .build()
                            val chunkStart = System.currentTimeMillis()
                            val upReq = Request.Builder().url(upUrl).withTeraHeaders(workingHost).post(multipart).build()
                            withTrackedCall(fileRowId, chunkUploadClient.newCall(upReq)) { call ->
                                call.execute().use { resp ->
                                    val respAt = System.currentTimeMillis()
                                    val chunkLat = (respAt - chunkStart).coerceAtLeast(0L)
                                    val storageReadMs = sliceBody.storageReadMs
                                    val serverRespMs = if (sliceBody.writeCompletedAtMs > 0L) {
                                        (respAt - sliceBody.writeCompletedAtMs).coerceAtLeast(0L)
                                    } else {
                                        (resp.receivedResponseAtMillis - resp.sentRequestAtMillis).coerceAtLeast(0L)
                                    }
                                    val netOverheadMs = (chunkLat - storageReadMs - serverRespMs).coerceAtLeast(0L)
                                    val respBody = runCatching { readBoundedResponseText(resp) }.getOrDefault("")
                                    val validation = validateChunkResponse(resp.code, respBody, expectedMd5)
                                    val logErrno = if (validation.errno != 0) validation.errno else null

                                    BlackBoxLogger.logCloudApi(
                                        operation = "SUPERFILE2",
                                        path = fullPath,
                                        httpStatus = resp.code,
                                        latencyMs = chunkLat,
                                        errno = logErrno,
                                        chunkIndex = seq,
                                        offsetBytes = offset,
                                        chunkSizeBytes = sliceLen.toInt(),
                                        detail = validation.detail,
                                        operationId = opId,
                                        retryAttempt = if (attempt > 0) attempt else null,
                                        extraMeta = mapOf(
                                            "transfer_ms" to chunkLat,
                                            "server_resp_ms" to serverRespMs,
                                            "net_ms" to netOverheadMs,
                                            "storage_read_ms" to storageReadMs,
                                            "host" to targetHost
                                        )
                                    )

                                    when (validation.verdict) {
                                        ChunkResponseVerdict.OK -> {
                                            com.example.workers.UploadScheduler.recordChunkMetrics(
                                                chunkTransferMs = chunkLat,
                                                serverResponseMs = serverRespMs,
                                                networkLatencyMs = netOverheadMs,
                                                storageReadMs = storageReadMs,
                                                isRetry = attempt > 0
                                            )
                                            BlackBoxLogger.recordNetworkTiming(chunkMs = chunkLat, retryDelta = if (attempt > 0) 1L else 0L)
                                            BlackBoxLogger.recordDataFlow(
                                                stage = com.example.diagnostics.DataFlowStage.STORAGE_READ,
                                                subsystem = "STORAGE",
                                                operationId = opId,
                                                detail = "chunk #$seq read ${sliceLen}B",
                                                fileId = fileRowId.orEmpty(),
                                                bytesDelta = sliceLen,
                                                durationMs = storageReadMs
                                            )
                                            BlackBoxLogger.recordDataFlow(
                                                stage = com.example.diagnostics.DataFlowStage.NET_TRANSMIT,
                                                subsystem = "TERABOX_UPLOAD",
                                                operationId = opId,
                                                detail = "chunk #$seq sent ${sliceLen}B",
                                                fileId = fileRowId.orEmpty(),
                                                bytesDelta = sliceLen,
                                                durationMs = chunkLat
                                            )
                                            BlackBoxLogger.recordDataFlow(
                                                stage = com.example.diagnostics.DataFlowStage.SERVER_ACK,
                                                subsystem = "TERABOX_UPLOAD",
                                                operationId = opId,
                                                detail = "chunk #$seq acked http=${resp.code}",
                                                fileId = fileRowId.orEmpty(),
                                                bytesDelta = sliceLen,
                                                durationMs = serverRespMs
                                            )
                                            if (attempt > 0) {
                                                BlackBoxLogger.recordSeparatedBytes(duplicateRetransmitted = sliceLen)
                                                BlackBoxLogger.logStructured(
                                                    eventName = com.example.diagnostics.DiagnosticEventNames.TERABOX_CHUNK_RETRANSMITTED,
                                                    severity = com.example.diagnostics.DiagnosticSeverity.WARN,
                                                    category = com.example.diagnostics.BlackBoxCategory.CLOUD_API,
                                                    component = "TERABOX_UPLOAD",
                                                    message = "Chunk #$seq retransmitted (${sliceLen}B, attempt=${attempt + 1})",
                                                    operation = "chunk_retry",
                                                    outcome = com.example.diagnostics.DiagnosticOutcome.RETRY,
                                                    reasonCode = "retransmitted_after_error",
                                                    correlationId = opId,
                                                    transferIdRaw = fileRowId.orEmpty(),
                                                    durationMs = chunkLat,
                                                    retryAttempt = attempt,
                                                    meta = mapOf("chunk_index" to seq, "bytes" to sliceLen)
                                                )
                                            }
                                        }
                                        ChunkResponseVerdict.SESSION_EXPIRED_31355 -> {
                                            com.example.workers.UploadScheduler.recordSessionError("SUPERFILE2 errno=31355 chunk=$seq")
                                            throw SessionExpiredRestartException(31355, describeErrno(31355, workingHost))
                                        }
                                        ChunkResponseVerdict.SESSION_EXPIRED_HTTP -> {
                                            if (fileRowId != null && checkpointDao != null) {
                                                runCatching { checkpointDao.deleteById(fileRowId) }
                                            }
                                            com.example.workers.UploadScheduler.recordSessionError("SUPERFILE2 HTTP ${resp.code} chunk=$seq")
                                            throw SessionExpiredRestartException(resp.code, "TeraBox chunk $seq expired (HTTP ${resp.code}) — refreshing session")
                                        }
                                        ChunkResponseVerdict.AUTH_EXPIRED -> {
                                            throw IllegalStateException("TeraBox authentication expired (HTTP ${resp.code}) — please re-login")
                                        }
                                        ChunkResponseVerdict.RATE_LIMITED_429 -> {
                                            com.example.workers.UploadScheduler.recordServerThrottle("SUPERFILE2 HTTP 429 chunk=$seq")
                                            val retryAfterMs = resp.header("Retry-After")?.trim()?.toLongOrNull()
                                                ?.let { (it * 1000L).coerceIn(2_000L, 15_000L) } ?: (3_000L * (attempt + 1))
                                            delay(retryAfterMs)
                                            throw IllegalStateException("TeraBox chunk $seq rate limited (HTTP 429)")
                                        }
                                        ChunkResponseVerdict.SERVER_ERROR_5XX -> {
                                            ambiguousFailure = bodyWriteCompleted.get() || sliceBody.writeCompletedAtMs > 0L
                                            com.example.workers.UploadScheduler.recordServerThrottle("SUPERFILE2 HTTP ${resp.code} chunk=$seq")
                                            if (!ambiguousFailure) delay(2_000L * (attempt + 1))
                                            throw IllegalStateException("TeraBox chunk $seq server error (HTTP ${resp.code})")
                                        }
                                        ChunkResponseVerdict.NON_JSON_OR_INVALID_BODY -> {
                                            ambiguousFailure = bodyWriteCompleted.get() || sliceBody.writeCompletedAtMs > 0L
                                            com.example.workers.UploadScheduler.recordRetryAttempt(isTimeout = false, detail = "SUPERFILE2 non-JSON HTTP ${resp.code}")
                                            throw IllegalStateException("TeraBox chunk $seq returned non-JSON response (HTTP ${resp.code})")
                                        }
                                        ChunkResponseVerdict.MD5_MISMATCH -> {
                                            com.example.workers.UploadScheduler.recordRetryAttempt(isTimeout = false, detail = validation.detail)
                                            throw IllegalStateException("TeraBox chunk $seq MD5 mismatch — retrying chunk")
                                        }
                                        ChunkResponseVerdict.ERRNO_ERROR -> {
                                            com.example.workers.UploadScheduler.recordRetryAttempt(isTimeout = false, detail = validation.detail)
                                            throw IllegalStateException("TeraBox chunk $seq failed (${validation.detail})")
                                        }
                                    }
                                }
                            }
                            chunkOk = true
                            break
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: SessionExpiredRestartException) {
                            throw e
                        } catch (e: Exception) {
                            if (sentThisAttempt > 0L) {
                                inFlightBytes.addAndGet(-sentThisAttempt)
                            }
                            val isTimeout = e is java.net.SocketTimeoutException || e is java.io.InterruptedIOException
                            val isDns = e is java.net.UnknownHostException
                            val isSocketClosed = e.message?.contains("Socket closed", ignoreCase = true) == true ||
                                e is java.net.SocketException
                            val errClass = when {
                                isTimeout -> "TIMEOUT"
                                isDns -> "DNS"
                                isSocketClosed -> "SOCKET"
                                else -> e::class.java.simpleName
                            }
                            if (isTimeout || isSocketClosed || isDns) {
                                com.example.workers.UploadScheduler.recordNetworkError(
                                    "$errClass: ${e.message ?: e::class.java.simpleName}"
                                )
                            } else if (attempt > 0) {
                                com.example.workers.UploadScheduler.recordRetryAttempt(isTimeout = false, detail = errClass)
                            }
                            BlackBoxLogger.logCloudApi(
                                operation = "SUPERFILE2_ERR",
                                path = fullPath,
                                httpStatus = 0,
                                latencyMs = 0L,
                                chunkIndex = seq,
                                offsetBytes = offset,
                                chunkSizeBytes = sliceLen.toInt(),
                                detail = if (isTimeout) "socket timeout attempt=${attempt + 1}" else (e.message ?: errClass),
                                operationId = opId,
                                errorClass = errClass,
                                retryAttempt = attempt + 1
                            )
                            lastChunkErr = e
                            val finishedWritingBody = bodyWriteCompleted.get() || (sliceBodyRef?.writeCompletedAtMs ?: 0L) > 0L
                            val shouldReconcile = attempt < 2 && (
                                ambiguousFailure ||
                                    (finishedWritingBody && (isTimeout || isSocketClosed || e is java.io.IOException))
                                )
                            if (shouldReconcile && reconcileChunkStateViaPrecreate(seq)) {
                                // Remote server explicitly confirmed this chunk is already stored in this session!
                                BlackBoxLogger.recordSeparatedBytes(remoteReused = sliceLen)
                                BlackBoxLogger.logStructured(
                                    eventName = com.example.diagnostics.DiagnosticEventNames.CHUNK_REMOTE_ACK_REUSED,
                                    severity = com.example.diagnostics.DiagnosticSeverity.INFO,
                                    category = com.example.diagnostics.BlackBoxCategory.CLOUD_API,
                                    component = "TERABOX_UPLOAD",
                                    message = "Reused remotely confirmed chunk #$seq (${sliceLen}B) without duplicate upload",
                                    operation = "reconcile_reuse",
                                    outcome = com.example.diagnostics.DiagnosticOutcome.RECOVERED,
                                    reasonCode = "ambiguous_ack_confirmed_remote",
                                    correlationId = opId,
                                    transferIdRaw = fileRowId.orEmpty(),
                                    meta = mapOf("chunk_index" to seq, "bytes" to sliceLen)
                                )
                                chunkOk = true
                                break
                            }
                            if (attempt < 2) delay(1500L * (attempt + 1))
                        }
                    }
                    if (!chunkOk) {
                        val err = lastChunkErr ?: IllegalStateException("TeraBox chunk $seq failed")
                        if (err is java.net.SocketTimeoutException || err is java.io.InterruptedIOException) {
                            throw SessionExpiredRestartException(-1, "TeraBox chunk $seq timed out — refreshing upload session")
                        }
                        throw err
                    }
                    return sliceLen
                }

                lastFailedUploadId = uploadId
                while (partSeq < totalChunks) {
                    // Verify worker lock ownership (if provided) before sending every chunk
                    beforeChunk?.invoke()
                    if (!TeraBoxSessionTracker.shouldUploadChunk(partSeq, precreateInfo) || partSeq in acknowledgedChunks) {
                        val skipReason = if (!TeraBoxSessionTracker.shouldUploadChunk(partSeq, precreateInfo)) {
                            "already cached per /api/precreate block_list"
                        } else {
                            "server-acknowledged in current session checkpoint"
                        }
                        BlackBoxLogger.logCloudApi(
                            operation = "SUPERFILE2_SKIP_CACHED",
                            path = fullPath,
                            httpStatus = 200,
                            latencyMs = 0L,
                            chunkIndex = partSeq,
                            detail = "[TERABOX_SESSION] skipping chunk #$partSeq ($skipReason)",
                            operationId = opId
                        )
                        acknowledgedChunks.add(partSeq)
                        partSeq += 1
                        continue
                    }
                    // Strictly 1 sequential chunk stream per file so concurrent file uploads
                    // use at most N HTTP streams total (low heap memory on Android 11).
                    inFlightBytes.set(0L)
                    val justUploadedSeq = partSeq
                    val chunkBytes = uploadSingleChunk(justUploadedSeq)
                    inFlightBytes.set(0L)
                    networkBytesUploaded += chunkBytes
                    remoteAcknowledgedBytes += chunkBytes
                    acknowledgedChunks.add(justUploadedSeq)
                    partSeq += 1
                    uploadedBytes = (uploadedBytes + chunkBytes).coerceAtMost(fileSize)

                    // Capture SHA-256 for the just-acknowledged chunk (never post-increment partSeq!)
                    if (justUploadedSeq !in chunkSha256Map && sourceFingerprint.isNotBlank()) {
                        chunkSha256Map[justUploadedSeq] = source.computeChunkSha256(justUploadedSeq, chunkSize, shouldAbortIo)
                    }
                    persistUploadCheckpoint(
                        checkpointDao = checkpointDao,
                        sidecarStore = sidecarStore,
                        source = source,
                        fileRowId = fileRowId,
                        fullPath = fullPath,
                        workingHost = workingHost,
                        sessionCreatedAtMs = sessionCreatedAtMs,
                        sourceFingerprint = sourceFingerprint,
                        acknowledgedChunks = acknowledgedChunks,
                        chunkSha256ByIndex = chunkSha256Map,
                        uploadId = uploadId,
                        blockJson = blockJson,
                        fileSize = fileSize,
                        chunkSize = chunkSize,
                        nextPartSeq = partSeq,
                        uploadedBytes = uploadedBytes,
                        totalChunks = totalChunks,
                        networkBytesUploaded = networkBytesUploaded,
                        remoteAcknowledgedBytes = remoteAcknowledgedBytes
                    )

                    val now = System.currentTimeMillis()
                    if (now - lastProgressEmit >= 350L || uploadedBytes >= fileSize) {
                        lastProgressEmit = now
                        onProgress(uploadedBytes, fileSize)
                    }
                }

                // Refuse to merge unless every required chunk is server-acknowledged and version-consistent
                if (acknowledgedChunks.size < totalChunks) {
                    throw IllegalStateException("Refusing merge: only ${acknowledgedChunks.size}/$totalChunks chunks acknowledged for ${source.displayName}")
                }
                if (sidecarStore != null && sourceFingerprint.isNotBlank()) {
                    verifyAcknowledgedSourceChunksOrThrow(
                        source = source,
                        acknowledgedChunks = acknowledgedChunks,
                        recordedChunkSha256s = chunkSha256Map,
                        chunkSize = chunkSize,
                        fileRowId = fileRowId,
                        checkpointDao = checkpointDao,
                        sidecarStore = sidecarStore,
                        uploadId = uploadId,
                        fullPath = fullPath,
                        shouldAbortIo = shouldAbortIo
                    )
                }
                if (!source.verifySourceStillValid()) {
                    if (fileRowId != null && checkpointDao != null) {
                        runCatching { checkpointDao.deleteById(fileRowId) }
                    }
                    if (fileRowId != null) sidecarStore?.delete(fileRowId)
                    TeraBoxSessionTracker.removeSession(drive.id, fullPath, uploadId)
                    throw SourceDocumentModifiedException("Source file changed before merge commit: ${source.displayName}")
                }

                // Step 4: Verify upload session age BEFORE MERGE_CREATE so >10-minute sessions
                // proactively refresh via /api/precreate instead of hitting errno=31355.
                val mergeCheckNowMs = System.currentTimeMillis()
                val currentSessionAgeMs = TeraBoxSessionTracker.sessionAgeMs(sessionCreatedAtMs, mergeCheckNowMs)
                if (!TeraBoxSessionTracker.isSessionValidForMerge(sessionCreatedAtMs, mergeCheckNowMs, maxUploadSessionAgeMs)) {
                    lastFailedUploadId = uploadId
                    BlackBoxLogger.logCloudApi(
                        operation = "MERGE_PRECHECK_EXPIRED",
                        path = fullPath,
                        httpStatus = 0,
                        latencyMs = 0L,
                        errno = 31355,
                        detail = "[TERABOX_SESSION] session expired before MERGE_CREATE ageMs=$currentSessionAgeMs maxAgeMs=$maxUploadSessionAgeMs uploadId=${uploadId.take(12)} — refreshing via /api/precreate",
                        operationId = opId
                    )
                    throw SessionExpiredRestartException(
                        31355,
                        "TeraBox upload session exceeded ${maxUploadSessionAgeMs / 60_000L}m (age=${currentSessionAgeMs / 1000L}s) — refreshing before MERGE_CREATE"
                    )
                }

                // Idempotent commit via /api/create with strict JSON + errno==0 + independent /api/list verify
                confirmedSize = commitMergeWithRetries(
                    workingHost = workingHost,
                    resolvedParentDir = resolvedParentDir,
                    targetFileName = targetFileName,
                    fullPath = fullPath,
                    fileSize = fileSize,
                    uploadId = uploadId,
                    blockJson = blockJson,
                    expectedSingleMd5 = if (totalChunks == 1) blockMd5List.firstOrNull().orEmpty() else "",
                    chunkSize = chunkSize,
                    initialJs = finalJs,
                    initialBds = finalBds,
                    fileRowId = fileRowId,
                    checkpointDao = checkpointDao,
                    sidecarStore = sidecarStore,
                    opId = opId,
                    beforeChunk = beforeChunk,
                    onStageChanged = onStageChanged,
                    verifyExistingRemoteOrThrowConflict = ::verifyExistingRemoteOrThrowConflict,
                    throwConflict = ::throwConflict
                )

                // Remove persisted checkpoint, sidecar & session tracking ONLY after verified commit
                TeraBoxSessionTracker.removeSession(drive.id, fullPath, uploadId)
                if (fileRowId != null && checkpointDao != null) {
                    runCatching { checkpointDao.deleteById(fileRowId) }
                }
                if (fileRowId != null) sidecarStore?.delete(fileRowId)
                invalidateStatsCacheForAncestors(PathUtils.parentOf(fullPath))
                break
            } catch (e: SessionExpiredRestartException) {
                val recovery = handleSessionExpired31355(
                    errno = e.errno,
                    activeHost = activeHost,
                    resolvedParentDir = resolvedParentDir,
                    targetFileName = targetFileName,
                    fullPath = fullPath,
                    fileSize = fileSize,
                    fileRowId = fileRowId,
                    checkpointDao = checkpointDao,
                    lastFailedUploadId = lastFailedUploadId,
                    lastSessionCreatedAtMs = lastSessionCreatedAtMs,
                    sessionAttempt = sessionAttempt,
                    opId = opId,
                    onStageChanged = onStageChanged,
                    verifyExisting = { existing, ctx -> verifyExistingRemoteOrThrowConflict(existing, ctx).first }
                )
                if (recovery.confirmedRemoteSize != null) {
                    confirmedSize = recovery.confirmedRemoteSize
                    break
                }
                if (recovery.refreshedTokens != null) {
                    precheckJs = recovery.refreshedTokens.first
                    activeBds = recovery.refreshedTokens.second
                    forceFreshSession = true
                    delay(1200L * (sessionAttempt + 1))
                    continue
                }
                throw e
            }
        }
        confirmedSize
        } // end pathMutex.withLock
        } finally {
            runCatching { source.close() }
        }
    }

    private class SessionExpiredRestartException(val errno: Int, message: String) : IllegalStateException(message)

    private suspend fun commitMergeWithRetries(
        workingHost: String,
        resolvedParentDir: String,
        targetFileName: String,
        fullPath: String,
        fileSize: Long,
        uploadId: String,
        blockJson: String,
        expectedSingleMd5: String,
        chunkSize: Int,
        initialJs: String,
        initialBds: String,
        fileRowId: String?,
        checkpointDao: UploadCheckpointDao?,
        sidecarStore: UploadCheckpointSidecarStore?,
        opId: String,
        beforeChunk: (suspend () -> Unit)?,
        onStageChanged: ((String) -> Unit)?,
        verifyExistingRemoteOrThrowConflict: suspend (RemoteFile, String) -> Pair<RemoteConflictInfo, RemoteVerificationResult>,
        throwConflict: suspend (RemoteConflictInfo, RemoteVerificationState?, String) -> Nothing
    ): Long {
        var confirmedSize = -1L
        var lastCommitErr: Exception? = null
        var useJs = initialJs
        var useBds = initialBds

        for (attempt in 0 until 3) {
            beforeChunk?.invoke()
            try {
                val createBody = FormBody.Builder()
                    .add("path", fullPath)
                    .add("size", fileSize.toString())
                    .add("isdir", "0")
                    .add("uploadid", uploadId)
                    .add("block_list", blockJson)
                    .add("rtype", "0")
                    .build()
                val mergeStart = System.currentTimeMillis()
                val createReq = Request.Builder()
                    .url("$workingHost/api/create?${buildAuthParams(useJs, useBds)}")
                    .withTeraHeaders(workingHost)
                    .post(createBody)
                    .build()
                withTrackedCall(fileRowId, client.newCall(createReq)) { call ->
                    call.execute().use { resp ->
                        val mergeLat = (System.currentTimeMillis() - mergeStart).coerceAtLeast(0L)
                        val body = readBoundedResponseText(resp)
                        val mergeCheck = validateMergeCreateResponse(resp.code, body, fileSize, expectedSingleMd5)
                        com.example.workers.UploadScheduler.recordMergeLatency(mergeLat, mergeCheck.errno, resp.code)

                        BlackBoxLogger.logCloudApi(
                            operation = "MERGE_CREATE",
                            path = fullPath,
                            httpStatus = resp.code,
                            latencyMs = mergeLat,
                            errno = mergeCheck.errno,
                            chunkSizeBytes = chunkSize,
                            detail = if (mergeCheck.errno == 31355) "31355 invalid/expired session — verifying remote metadata first" else mergeCheck.detail.ifBlank { "rtype=0" },
                            operationId = opId,
                            retryAttempt = if (attempt > 0) attempt else null,
                            extraMeta = mapOf("merge_ms" to mergeLat, "verdict" to mergeCheck.verdict.name)
                        )
                        BlackBoxLogger.logStructured(
                            eventName = if (mergeCheck.verdict == MergeResponseVerdict.OK_NEEDS_LIST_VERIFY) {
                                com.example.diagnostics.DiagnosticEventNames.TERABOX_MERGE_COMPLETED
                            } else {
                                com.example.diagnostics.DiagnosticEventNames.TERABOX_MERGE_FAILED
                            },
                            severity = if (mergeCheck.verdict == MergeResponseVerdict.OK_NEEDS_LIST_VERIFY) {
                                com.example.diagnostics.DiagnosticSeverity.INFO
                            } else {
                                com.example.diagnostics.DiagnosticSeverity.WARN
                            },
                            category = com.example.diagnostics.BlackBoxCategory.CLOUD_API,
                            component = "TERABOX_UPLOAD",
                            message = "TeraBox merge verdict=${mergeCheck.verdict.name} errno=${mergeCheck.errno} http=${resp.code}",
                            operation = "merge_create",
                            outcome = if (mergeCheck.verdict == MergeResponseVerdict.OK_NEEDS_LIST_VERIFY) {
                                com.example.diagnostics.DiagnosticOutcome.SUCCESS
                            } else {
                                com.example.diagnostics.DiagnosticOutcome.RETRY
                            },
                            reasonCode = mergeCheck.verdict.name,
                            correlationId = opId,
                            transferIdRaw = fileRowId.orEmpty(),
                            durationMs = mergeLat,
                            retryAttempt = attempt,
                            meta = mapOf("http_status" to resp.code, "errno" to mergeCheck.errno, "merge_ms" to mergeLat)
                        )

                        when (mergeCheck.verdict) {
                            MergeResponseVerdict.OK_NEEDS_LIST_VERIFY -> {
                                confirmedSize = verifyPostCommitListEntry(
                                    resolvedParentDir = resolvedParentDir,
                                    targetFileName = targetFileName,
                                    fullPath = fullPath,
                                    fileSize = fileSize,
                                    expectedSingleMd5 = expectedSingleMd5,
                                    fileRowId = fileRowId,
                                    opId = opId,
                                    onStageChanged = onStageChanged
                                )
                            }
                            MergeResponseVerdict.ALREADY_EXISTS_MINUS_8 -> {
                                onStageChanged?.invoke("REMOTE_VERIFICATION")
                                val (eErrno, existing) = runCatching { findRemoteFile(resolvedParentDir, targetFileName) }
                                    .getOrDefault(-1 to null)
                                if (eErrno == 0 && existing != null) {
                                    val (cInfo, commitVr) = verifyExistingRemoteOrThrowConflict(existing, "commit errno=-8")
                                    throwConflict(cInfo, commitVr.state, "commit_errno_8")
                                } else {
                                    throwConflict(
                                        RemoteConflictInfo.classify(
                                            remotePath = fullPath,
                                            localSize = fileSize,
                                            remoteSize = -1L,
                                            remoteConfirmedPresent = false,
                                            metadataError = "TeraBox commit reported existing path (errno=-8) — unable to verify metadata"
                                        ),
                                        RemoteVerificationState.METADATA_UNAVAILABLE,
                                        "commit_errno_8"
                                    )
                                }
                            }
                            MergeResponseVerdict.SESSION_EXPIRED_31355 -> {
                                com.example.workers.UploadScheduler.recordSessionError("MERGE_CREATE errno=31355")
                                throw SessionExpiredRestartException(31355, describeErrno(31355, workingHost))
                            }
                            MergeResponseVerdict.TOKEN_REFRESH_RETRY -> {
                                if (attempt < 2) {
                                    val (freshJs, freshBds) = ensureTokens(workingHost, forceRefresh = true)
                                    useJs = freshJs
                                    useBds = freshBds
                                    lastCommitErr = IllegalStateException(describeErrno(mergeCheck.errno, workingHost))
                                    delay(2_000L * (attempt + 1))
                                } else {
                                    throw IllegalStateException(describeErrno(mergeCheck.errno, workingHost))
                                }
                            }
                            MergeResponseVerdict.TRANSIENT_SERVER_RETRY,
                            MergeResponseVerdict.INVALID_RESPONSE -> {
                                val (checkE, existing) = runCatching { findRemoteFile(resolvedParentDir, targetFileName) }
                                    .getOrDefault(-1 to null)
                                if (checkE == 0 && existing != null) {
                                    onStageChanged?.invoke("REMOTE_VERIFICATION")
                                    val (postInfo, postVr) = verifyExistingRemoteOrThrowConflict(existing, "post-merge-transient check")
                                    if (postInfo.kind == RemoteConflictKind.IDENTICAL) {
                                        confirmedSize = existing.sizeBytes
                                    } else {
                                        throwConflict(postInfo, postVr.state, "post_merge_transient")
                                    }
                                } else {
                                    lastCommitErr = IllegalStateException("TeraBox commit transient failure (${mergeCheck.detail})")
                                    if (attempt < 2) delay(2_000L * (attempt + 1))
                                }
                            }
                            MergeResponseVerdict.SIZE_OR_MD5_MISMATCH -> {
                                BlackBoxLogger.logCloudApi(
                                    operation = "VERIFY_MISMATCH",
                                    path = fullPath,
                                    httpStatus = resp.code,
                                    latencyMs = mergeLat,
                                    detail = mergeCheck.detail,
                                    operationId = opId
                                )
                                throw IllegalStateException("TeraBox verification failed after commit: ${mergeCheck.detail}")
                            }
                            MergeResponseVerdict.FATAL_ERRNO -> {
                                if (mergeCheck.errno == 2 || mergeCheck.errno == -7 || mergeCheck.errno == -9) {
                                    if (fileRowId != null && checkpointDao != null) {
                                        runCatching { checkpointDao.deleteById(fileRowId) }
                                    }
                                    if (fileRowId != null) sidecarStore?.delete(fileRowId)
                                }
                                throw IllegalStateException(describeErrno(mergeCheck.errno, workingHost))
                            }
                        }
                    }
                }
                if (confirmedSize == fileSize) break
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: SessionExpiredRestartException) {
                throw e
            } catch (e: RemotePathConflictException) {
                throw e
            } catch (e: Exception) {
                lastCommitErr = e
                val isNetErr = e is java.net.SocketTimeoutException || e is java.io.InterruptedIOException || e is java.net.SocketException
                if (isNetErr) {
                    com.example.workers.UploadScheduler.recordNetworkError("MERGE: ${e.message ?: e::class.java.simpleName}")
                    val (checkE, existing) = runCatching { findRemoteFile(resolvedParentDir, targetFileName) }
                        .getOrDefault(-1 to null)
                    if (checkE == 0 && existing != null) {
                        onStageChanged?.invoke("REMOTE_VERIFICATION")
                        val (postInfo, postVr) = verifyExistingRemoteOrThrowConflict(existing, "post-merge-timeout check")
                        if (postInfo.kind == RemoteConflictKind.IDENTICAL) {
                            confirmedSize = existing.sizeBytes
                            break
                        } else {
                            throwConflict(postInfo, postVr.state, "post_merge_timeout")
                        }
                    }
                }
                if (attempt < 2) delay(1500L * (attempt + 1))
            }
        }
        if (confirmedSize != fileSize) {
            throw (lastCommitErr ?: IllegalStateException("TeraBox commit verification failed on $workingHost"))
        }
        return confirmedSize
    }

    internal suspend fun verifyAcknowledgedSourceChunksOrThrow(
        source: ChunkedUploadSource,
        acknowledgedChunks: Set<Int>,
        recordedChunkSha256s: Map<Int, String>,
        chunkSize: Int,
        fileRowId: String?,
        checkpointDao: UploadCheckpointDao?,
        sidecarStore: UploadCheckpointSidecarStore?,
        uploadId: String,
        fullPath: String,
        shouldAbortIo: (() -> Boolean)?
    ) {
        for (idx in acknowledgedChunks.sorted()) {
            val expectedHash = recordedChunkSha256s[idx].orEmpty()
            val valid = if (expectedHash.isBlank()) {
                false
            } else {
                source.verifyChunkSha256(idx, chunkSize, expectedHash, shouldAbortIo)
            }
            if (!valid) {
                if (fileRowId != null && checkpointDao != null) {
                    runCatching { checkpointDao.deleteById(fileRowId) }
                }
                if (fileRowId != null) sidecarStore?.delete(fileRowId)
                TeraBoxSessionTracker.removeSession(drive.id, fullPath, uploadId)
                throw SourceDocumentModifiedException(
                    "Source chunk #$idx SHA-256 mismatch for ${source.displayName} — invalidated checkpoint to prevent mixed-version merge"
                )
            }
        }
    }

    internal suspend fun persistUploadCheckpoint(
        checkpointDao: UploadCheckpointDao?,
        sidecarStore: UploadCheckpointSidecarStore?,
        source: ChunkedUploadSource,
        fileRowId: String?,
        fullPath: String,
        workingHost: String,
        sessionCreatedAtMs: Long,
        sourceFingerprint: String,
        acknowledgedChunks: Set<Int>,
        chunkSha256ByIndex: Map<Int, String>,
        uploadId: String,
        blockJson: String,
        fileSize: Long,
        chunkSize: Int,
        nextPartSeq: Int,
        uploadedBytes: Long,
        totalChunks: Int = 0,
        networkBytesUploaded: Long = 0L,
        remoteAcknowledgedBytes: Long = 0L
    ) {
        if (fileRowId == null || checkpointDao == null) return
        val cleanHost = TeraBoxSessionTracker.stripSessionMetadata(workingHost)
        val stats = source.rereadStats()
        if (sidecarStore != null) {
            // Two-phase crash-consistent update:
            // 1. Write generation-scoped binary segments + .pending.json manifest (committed=false)
            // 2. Durably upsert Room upload_checkpoints (clean URL workingHost, zero schema change)
            // 3. Commit pending sidecar generation (committed=true) and prune obsolete generations
            val prepared = sidecarStore.preparePendingWrite(
                UploadCheckpointSidecar(
                    fileRowId = fileRowId,
                    cleanWorkingHost = cleanHost,
                    sessionCreatedAtMs = sessionCreatedAtMs,
                    sourceFingerprint = sourceFingerprint,
                    sourceLastModifiedMs = source.lastModifiedMs,
                    acknowledgedChunks = acknowledgedChunks,
                    chunkSha256ByIndex = chunkSha256ByIndex,
                    stagedFilePath = stats.stagedFilePath,
                    rereadBytesTotal = stats.rereadBytesTotal,
                    stagingBytesWritten = stats.stagingBytesWritten,
                    networkBytesUploaded = networkBytesUploaded,
                    remoteAcknowledgedBytes = remoteAcknowledgedBytes,
                    expectedUploadId = uploadId,
                    totalChunks = totalChunks,
                    nextPartSeq = nextPartSeq,
                    uploadedBytes = uploadedBytes
                )
            )
            checkpointDao.upsert(
                UploadCheckpointEntity(
                    fileRowId = fileRowId,
                    driveId = drive.id,
                    remotePath = fullPath,
                    workingHost = cleanHost,
                    uploadId = uploadId,
                    blockListJson = blockJson,
                    totalSizeBytes = fileSize,
                    chunkSizeBytes = chunkSize,
                    nextPartSeq = nextPartSeq,
                    uploadedBytes = uploadedBytes
                )
            )
            sidecarStore.commitPendingWrite(fileRowId, prepared.generation, prepared.txId)
        } else {
            val encodedHost = TeraBoxSessionTracker.encodeWorkingHostMetadata(
                rawHost = cleanHost,
                createdAtMs = sessionCreatedAtMs,
                sourceFingerprint = sourceFingerprint,
                acknowledgedChunks = acknowledgedChunks
            )
            checkpointDao.upsert(
                UploadCheckpointEntity(
                    fileRowId = fileRowId,
                    driveId = drive.id,
                    remotePath = fullPath,
                    workingHost = encodedHost,
                    uploadId = uploadId,
                    blockListJson = blockJson,
                    totalSizeBytes = fileSize,
                    chunkSizeBytes = chunkSize,
                    nextPartSeq = nextPartSeq,
                    uploadedBytes = uploadedBytes
                )
            )
        }
    }

    private suspend fun locateUploadHosts(
        workingHost: String,
        fullPath: String,
        encodedPath: String,
        uploadId: String,
        fileRowId: String?
    ): List<String> = runCatching {
        val locReq = Request.Builder()
            .url("$workingHost/rest/2.0/pcs/file?method=locateupload&app_id=250528&path=$encodedPath&uploadid=$uploadId&upload_version=2.0")
            .withTeraHeaders(workingHost)
            .get()
            .build()
        withTrackedCall(fileRowId, client.newCall(locReq)) { call ->
            call.execute().use { resp ->
                val json = JSONObject(readBoundedResponseText(resp))
                buildList {
                    val primary = normalizeHttpsUploadHost(json.optString("host"))
                    if (primary.isNotBlank()) add(primary)
                    val servers = json.optJSONArray("servers")
                    if (servers != null) {
                        for (i in 0 until servers.length()) {
                            val srv = servers.optJSONObject(i)?.optString("server").orEmpty()
                            val normalized = normalizeHttpsUploadHost(srv)
                            if (normalized.isNotBlank() && !contains(normalized)) add(normalized)
                        }
                    }
                    if (isEmpty()) add("https://c-jp.terabox.com")
                }
            }
        }
    }.onFailure { err ->
        BlackBoxLogger.logCloudApi(
            operation = "LOCATEUPLOAD_FALLBACK",
            path = fullPath,
            httpStatus = 0,
            latencyMs = 0L,
            detail = "using fallback hosts: ${err.message ?: err::class.java.simpleName}"
        )
    }.getOrDefault(listOf("https://c-jp.terabox.com", "https://c-all.terabox.com"))

    private suspend fun verifyPostCommitListEntry(
        resolvedParentDir: String,
        targetFileName: String,
        fullPath: String,
        fileSize: Long,
        expectedSingleMd5: String,
        fileRowId: String?,
        opId: String,
        onStageChanged: ((String) -> Unit)?
    ): Long {
        onStageChanged?.invoke("REMOTE_VERIFICATION")
        val verifyStart = System.currentTimeMillis()
        val (vErrno, remoteEntry) = runCatching { findRemoteFile(resolvedParentDir, targetFileName) }
            .getOrDefault(-1 to null)
        val verifyLat = (System.currentTimeMillis() - verifyStart).coerceAtLeast(0L)
        val vr = TeraBoxVerification.evaluate(
            expectedLocalSize = fileSize,
            localMd5 = expectedSingleMd5,
            serverSizePresent = remoteEntry != null && remoteEntry.sizeBytes >= 0L,
            serverSize = remoteEntry?.sizeBytes ?: -1L,
            serverMd5Raw = remoteEntry?.md5.orEmpty(),
            remoteEntryExists = remoteEntry != null,
            listErrno = vErrno,
            isFreshPostUpload = true
        )
        return when (vr.state) {
            RemoteVerificationState.VERIFIED_IDENTICAL,
            RemoteVerificationState.VERIFIED_UPLOADED -> {
                BlackBoxLogger.logFileOp(
                    "VERIFY_LIST_OK",
                    fullPath,
                    "state=${vr.state.name} confirmed ${vr.serverSize}B via /api/list in ${verifyLat}ms (${vr.reason})",
                    operationId = opId
                )
                BlackBoxLogger.recordDataFlow(
                    stage = com.example.diagnostics.DataFlowStage.REMOTE_VERIFY,
                    subsystem = "TERABOX_VERIFY",
                    operationId = opId,
                    detail = "${vr.state.name} ${vr.serverSize}B via /api/list",
                    fileId = fileRowId.orEmpty(),
                    durationMs = verifyLat
                )
                BlackBoxLogger.recordDataFlow(
                    stage = com.example.diagnostics.DataFlowStage.UPLOAD_COMPLETE,
                    subsystem = "TERABOX_UPLOAD",
                    operationId = opId,
                    detail = "confirmed upload ${vr.serverSize}B (${vr.state.name})",
                    fileId = fileRowId.orEmpty(),
                    bytesDelta = vr.serverSize
                )
                vr.serverSize
            }
            RemoteVerificationState.CHECKSUM_MISMATCH -> {
                throw IllegalStateException("TeraBox post-commit ${vr.state.name}: ${vr.reason} — keeping local file")
            }
            RemoteVerificationState.VERIFICATION_FAILED -> {
                if (remoteEntry != null && vErrno == 0) {
                    throw RemotePathConflictException(
                        remotePath = fullPath,
                        localSize = fileSize,
                        remoteSize = remoteEntry.sizeBytes,
                        localMd5 = expectedSingleMd5,
                        remoteMd5 = remoteEntry.md5,
                        message = "TeraBox post-commit verification failed: ${vr.reason}"
                    )
                } else {
                    throw IllegalStateException("TeraBox independent /api/list verification failed: ${vr.reason} — keeping local file")
                }
            }
            RemoteVerificationState.METADATA_UNAVAILABLE,
            RemoteVerificationState.VERIFICATION_PENDING,
            RemoteVerificationState.REMOTE_NOT_FOUND,
            RemoteVerificationState.SIZE_MATCH_ONLY -> {
                throw IllegalStateException("TeraBox post-commit ${vr.state.name}: ${vr.reason} — keeping local file")
            }
        }
    }

    private data class SessionExpiredRecoveryResult(
        val confirmedRemoteSize: Long? = null,
        val refreshedTokens: Pair<String, String>? = null
    )

    private fun computeCachedUploadedBytes(
        totalChunks: Int,
        missingBlocks: Set<Int>,
        chunkSize: Int,
        fileSize: Long
    ): Long {
        val cachedBlockCount = (totalChunks - missingBlocks.size).coerceAtLeast(0)
        if (cachedBlockCount <= 0 || cachedBlockCount >= totalChunks) return 0L
        var cachedBytes = 0L
        for (idx in 0 until totalChunks) {
            if (idx !in missingBlocks) {
                val off = idx.toLong() * chunkSize.toLong()
                cachedBytes += minOf(chunkSize.toLong(), (fileSize - off).coerceAtLeast(0L))
            }
        }
        return cachedBytes.coerceIn(0L, fileSize)
    }

    private suspend fun verifyRemoteAfterRapidHit(
        resolvedParentDir: String,
        targetFileName: String,
        fullPath: String,
        fileSize: Long,
        fileRowId: String?,
        checkpointDao: UploadCheckpointDao?,
        opId: String,
        onStageChanged: ((String) -> Unit)?
    ): Long? {
        onStageChanged?.invoke("REMOTE_VERIFICATION")
        val (vErrno, remoteEntry) = runCatching { findRemoteFile(resolvedParentDir, targetFileName) }
            .getOrDefault(-1 to null)
        if (vErrno == 0 && remoteEntry != null && remoteEntry.sizeBytes == fileSize) {
            BlackBoxLogger.logFileOp(
                "TERABOX_SESSION_RAPID_HIT",
                fullPath,
                "[TERABOX_SESSION] return_type=2 verified ${remoteEntry.sizeBytes}B via /api/list",
                operationId = opId
            )
            if (fileRowId != null && checkpointDao != null) {
                runCatching { checkpointDao.deleteById(fileRowId) }
            }
            invalidateStatsCacheForAncestors(PathUtils.parentOf(fullPath))
            return remoteEntry.sizeBytes
        }
        BlackBoxLogger.logCloudApi(
            operation = "PRECREATE_RAPID_VERIFY_PENDING",
            path = fullPath,
            httpStatus = 200,
            latencyMs = 0L,
            errno = vErrno,
            detail = "[TERABOX_SESSION] return_type=2 but /api/list did not confirm exact size yet (remote=${remoteEntry?.sizeBytes ?: -1}/$fileSize)"
        )
        return null
    }

    private suspend fun handleSessionExpired31355(
        errno: Int,
        activeHost: String,
        resolvedParentDir: String,
        targetFileName: String,
        fullPath: String,
        fileSize: Long,
        fileRowId: String?,
        checkpointDao: UploadCheckpointDao?,
        lastFailedUploadId: String,
        lastSessionCreatedAtMs: Long?,
        sessionAttempt: Int,
        opId: String,
        onStageChanged: ((String) -> Unit)?,
        verifyExisting: suspend (RemoteFile, String) -> RemoteConflictInfo
    ): SessionExpiredRecoveryResult {
        val expiredAgeMs = lastSessionCreatedAtMs?.let { TeraBoxSessionTracker.sessionAgeMs(it) } ?: -1L
        val (vErrno, existingRemote) = runCatching { findRemoteFile(resolvedParentDir, targetFileName) }
            .getOrDefault(-1 to null)
        if (vErrno == 0 && existingRemote != null) {
            onStageChanged?.invoke("REMOTE_VERIFICATION")
            val postInfo = verifyExisting(existingRemote, "post-31355 remote check")
            val hasVerifiedIdentity = postInfo.kind == RemoteConflictKind.IDENTICAL &&
                postInfo.reason.contains("VERIFIED_IDENTICAL", ignoreCase = true)
            if (hasVerifiedIdentity) {
                BlackBoxLogger.logCloudApi(
                    operation = "SESSION_31355_REMOTE_CONFIRMED",
                    path = fullPath,
                    httpStatus = 200,
                    latencyMs = 0L,
                    errno = errno,
                    detail = "[TERABOX_SESSION] remote file verified identical (valid 32-hex MD5, ${existingRemote.sizeBytes}B) after errno=$errno sessionAgeMs=$expiredAgeMs",
                    operationId = opId,
                    level = com.example.diagnostics.BlackBoxLevel.INFO
                )
                if (lastFailedUploadId.isNotBlank()) {
                    TeraBoxSessionTracker.removeSession(drive.id, fullPath, lastFailedUploadId)
                }
                if (fileRowId != null && checkpointDao != null) {
                    runCatching { checkpointDao.deleteById(fileRowId) }
                }
                return SessionExpiredRecoveryResult(confirmedRemoteSize = existingRemote.sizeBytes)
            } else {
                // SIZE_MATCH_ONLY (missing/non-hex hash on multi-chunk /api/list), DIFFERENT, INCOMPLETE, or UNCERTAIN:
                // Never claim identical content solely from matching byte size; retain local file and checkpoint.
                BlackBoxLogger.logCloudApi(
                    operation = "SESSION_31355_UNVERIFIED_REMOTE",
                    path = fullPath,
                    httpStatus = 200,
                    latencyMs = 0L,
                    errno = errno,
                    detail = "[TERABOX_SESSION] remote file present after errno=$errno (${postInfo.kind.name}: ${postInfo.reason.take(120)}); retaining local file & checkpoint for user/safe review",
                    operationId = opId,
                    level = com.example.diagnostics.BlackBoxLevel.WARN
                )
                throw RemotePathConflictException(
                    remotePath = postInfo.remotePath,
                    localSize = postInfo.localSize,
                    remoteSize = postInfo.remoteSize,
                    conflictInfo = postInfo,
                    message = postInfo.toErrorMessage()
                )
            }
        }
        if (lastFailedUploadId.isNotBlank()) {
            TeraBoxSessionTracker.removeSession(drive.id, fullPath, lastFailedUploadId)
        }
        if (sessionAttempt < MAX_SESSION_31355_RETRIES) {
            val retryNum = sessionAttempt + 1
            val refreshed = ensureTokens(activeHost, forceRefresh = true)
            BlackBoxLogger.logCloudApi(
                operation = "SESSION_RESTART_FRESH",
                path = fullPath,
                httpStatus = 0,
                latencyMs = 0L,
                errno = errno,
                detail = "[TERABOX_SESSION] remote absent after errno=$errno sessionAgeMs=$expiredAgeMs; refreshed tokens & calling /api/precreate retry $retryNum/$MAX_SESSION_31355_RETRIES (preserving checkpoint until block_list checked)",
                operationId = opId,
                retryAttempt = retryNum,
                level = com.example.diagnostics.BlackBoxLevel.WARN
            )
            BlackBoxLogger.logInterruption(
                category = com.example.diagnostics.InterruptionCategory.SERVER_DELAY,
                subsystem = "TERABOX_SESSION",
                operationId = opId,
                fileId = fileRowId.orEmpty(),
                previousState = "UPLOADING_OR_MERGING",
                newState = "SESSION_REFRESH",
                measuredConditions = "errno=$errno,sessionAgeMs=$expiredAgeMs,retry=$retryNum/$MAX_SESSION_31355_RETRIES,tokens_refreshed=true",
                rootCause = "Upload session expired or rejected with errno=$errno",
                isInferredCause = false,
                recoveryAction = "list_check_then_refresh_tokens_and_precreate_inspecting_return_type_and_block_list",
                recoveryResult = "retrying_$retryNum",
                dataAffectedBytes = fileSize
            )
            return SessionExpiredRecoveryResult(refreshedTokens = refreshed)
        }
        if (fileRowId != null && checkpointDao != null) {
            runCatching { checkpointDao.deleteById(fileRowId) }
        }
        return SessionExpiredRecoveryResult()
    }

    override suspend fun uploadFromStream(
        path: String,
        input: InputStream,
        totalBytes: Long,
        mimeType: String,
        onProgress: (Long, Long) -> Unit
    ): Long = withContext(Dispatchers.IO) {
        if (totalBytes > MAX_SINGLE_FILE_BYTES) {
            throw IllegalStateException("File exceeds TeraBox 3.95 GB single-file limit")
        }
        val targetDir = tempCacheDir?.takeIf { it.exists() || it.mkdirs() }
        val freeBytes = runCatching {
            (targetDir ?: java.io.File(System.getProperty("java.io.tmpdir") ?: ".")).usableSpace
        }.getOrDefault(Long.MAX_VALUE)
        if (totalBytes > 0L && freeBytes < totalBytes + MIN_TEMP_FREE_RESERVE_BYTES) {
            throw IllegalStateException("Insufficient internal storage for temporary upload copy (${freeBytes / (1024L * 1024L)} MB free)")
        }
        val tempFile = java.io.File.createTempFile("tb_up_", ".tmp", targetDir)
        try {
            var written = 0L
            var lastSpaceCheckBytes = 0L
            java.io.FileOutputStream(tempFile).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    written += read
                    if (written > MAX_SINGLE_FILE_BYTES) {
                        throw IllegalStateException("Stream exceeded TeraBox 3.95 GB single-file limit")
                    }
                    if (written - lastSpaceCheckBytes >= 16L * 1024L * 1024L) {
                        lastSpaceCheckBytes = written
                        val remainFree = runCatching { tempFile.usableSpace }.getOrDefault(Long.MAX_VALUE)
                        if (remainFree < MIN_TEMP_FREE_RESERVE_BYTES) {
                            throw IllegalStateException("Insufficient internal storage while buffering upload (${remainFree / (1024L * 1024L)} MB free)")
                        }
                    }
                    out.write(buf, 0, read)
                }
            }
            uploadFromFile(path, tempFile, mimeType, onProgress)
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    override suspend fun writeBytes(path: String, data: ByteArray, mimeType: String) {
        uploadFromStream(path, ByteArrayInputStream(data), data.size.toLong(), mimeType)
    }

    override suspend fun readBytes(path: String, maxBytes: Long): ByteArray = withContext(Dispatchers.IO) {
        val out = ByteArrayOutputStream()
        downloadToStream(path, out) { copied, _ ->
            if (copied > maxBytes) throw IllegalStateException("File exceeds preview limit")
        }
        out.toByteArray()
    }

    override suspend fun downloadToStream(
        path: String,
        output: OutputStream,
        onProgress: (Long, Long) -> Unit
    ): Long = withContext(Dispatchers.IO) {
        val target = PathUtils.join(drive.basePath.ifBlank { "/" }, path)
        val encoded = URLEncoder.encode(JSONArray().put(target).toString(), "UTF-8")
        val (host, json) = executeJsonAcrossMirrors { h, js, bds ->
            val metaUrl = "$h/api/filemetas?dlink=1&target=$encoded&${buildAuthParams(js, bds)}"
            Request.Builder().url(metaUrl).withTeraHeaders(h).get().build()
        }
        val info = json.optJSONArray("info") ?: throw IllegalStateException("File metadata not found on $host")
        val dlink = info.getJSONObject(0).optString("dlink")
        if (dlink.isBlank()) throw IllegalStateException("TeraBox download link unavailable — try 'Browse in Web'")
        val dlReq = Request.Builder().url(dlink).withTeraHeaders(host, isApi = false).get().build()
        client.newCall(dlReq).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("TeraBox download failed (HTTP ${resp.code})")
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

    override suspend fun rename(path: String, newName: String) = withContext(Dispatchers.IO) {
        val full = PathUtils.join(drive.basePath.ifBlank { "/" }, path)
        val fileListJson = JSONArray().put(JSONObject().put("path", full).put("newname", newName)).toString()
        val (host, json) = executeJsonAcrossMirrors { h, js, bds ->
            val body = FormBody.Builder().add("filelist", fileListJson).build()
            Request.Builder()
                .url("$h/api/filemanager?opera=rename&async=2&onnest=fail&${buildAuthParams(js, bds)}")
                .withTeraHeaders(h)
                .post(body)
                .build()
        }
        val errno = json.optInt("errno", -1)
        if (errno != 0) throw IllegalStateException(describeErrno(errno, host))
        invalidateStatsCacheForAncestors(PathUtils.parentOf(full))
    }

    private suspend fun deleteFullPathRaw(fullPath: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        val normalized = normalizeFullRemotePath(fullPath)
        val fileListJson = JSONArray().put(normalized).toString()
        val (host, json) = executeJsonAcrossMirrors { h, js, bds ->
            val body = FormBody.Builder().add("filelist", fileListJson).build()
            Request.Builder()
                .url("$h/api/filemanager?opera=delete&async=2&onnest=fail&${buildAuthParams(js, bds)}")
                .withTeraHeaders(h)
                .post(body)
                .build()
        }
        val errno = json.optInt("errno", -1)
        errno to host
    }

    override suspend fun delete(path: String, isDirectory: Boolean) = withContext(Dispatchers.IO) {
        val full = normalizeFullRemotePath(path)
        val (errno, host) = deleteFullPathRaw(full)
        if (errno != 0) throw IllegalStateException(describeErrno(errno, host))
        invalidateCachesForFile(full)
    }

    /**
     * Deletes a remote file via TeraBox's existing `opera=delete&async=2` API, then polls
     * `/api/list` to confirm actual removal before invalidating caches or returning success.
     */
    override suspend fun deleteRemoteFileAndVerify(
        fullPath: String,
        maxPolls: Int,
        initialDelayMs: Long
    ): RemoteDeleteVerification = withContext(Dispatchers.IO) {
        if (drive.readOnly) {
            return@withContext RemoteDeleteVerification.Failed(
                message = "TeraBox drive is Read-Only"
            )
        }
        if (cookieHeader.isBlank()) {
            return@withContext RemoteDeleteVerification.Failed(
                errno = -6,
                message = "TeraBox authentication expired — please re-login",
                isAuthError = true
            )
        }
        val normalized = normalizeFullRemotePath(fullPath)
        val parentDir = normalizeRemoteDir(PathUtils.parentOf(normalized))
        val fileName = PathUtils.nameOf(normalized)
        if (fileName.isBlank()) {
            return@withContext RemoteDeleteVerification.Failed(
                errno = -7,
                message = "Invalid remote file path: $normalized"
            )
        }

        val (deleteErrno, deleteHost) = try {
            deleteFullPathRaw(normalized)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = e.message ?: "Network error during remote delete"
            val authErr = msg.contains("re-login", ignoreCase = true) ||
                msg.contains("cookie", ignoreCase = true) ||
                msg.contains("errno -6", ignoreCase = true) ||
                msg.contains("auth", ignoreCase = true)
            BlackBoxLogger.logFileOp("REMOTE_DELETE_FAILED", normalized, msg)
            return@withContext RemoteDeleteVerification.Failed(
                message = msg,
                isAuthError = authErr
            )
        }

        if (deleteErrno != 0) {
            val msg = describeErrno(deleteErrno, deleteHost)
            BlackBoxLogger.logFileOp("REMOTE_DELETE_ERRNO", normalized, "errno=$deleteErrno $msg")
            return@withContext RemoteDeleteVerification.Failed(
                errno = deleteErrno,
                message = msg,
                isAuthError = isAuthErrno(deleteErrno)
            )
        }

        // Because TeraBox delete uses async=2, verify actual disappearance through /api/list
        var waitMs = initialDelayMs.coerceAtLeast(50L)
        for (attempt in 0 until maxPolls.coerceAtLeast(1)) {
            if (attempt > 0) delay(waitMs)
            val (listErrno, remaining) = try {
                findRemoteFile(parentDir, fileName)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withContext RemoteDeleteVerification.Failed(
                    message = "Delete queued, but /api/list verification failed: ${e.message ?: "network error"}"
                )
            }
            if (listErrno != 0) {
                val msg = describeErrno(listErrno, resolvedHost)
                return@withContext RemoteDeleteVerification.Failed(
                    errno = listErrno,
                    message = "Delete queued, but /api/list verification failed: $msg",
                    isAuthError = isAuthErrno(listErrno)
                )
            }
            if (remaining == null) {
                invalidateCachesForFile(normalized)
                BlackBoxLogger.logFileOp("REMOTE_DELETE_VERIFIED", normalized, "confirmed absent via /api/list (poll ${attempt + 1})")
                return@withContext RemoteDeleteVerification.ConfirmedDeleted
            }
            waitMs = (waitMs * 2L).coerceAtMost(2_500L)
        }
        BlackBoxLogger.logFileOp("REMOTE_DELETE_UNCERTAIN", normalized, "still visible in /api/list after $maxPolls poll(s)")
        RemoteDeleteVerification.StillPresent
    }

    override suspend fun testConnection(): ConnectionTestResult = withContext(Dispatchers.IO) {
        if (cookieHeader.isBlank()) {
            return@withContext ConnectionTestResult(false, "Sign in to TeraBox or paste your cookies / cURL", 0L)
        }
        val start = System.currentTimeMillis()
        runCatching {
            val quota = getStorageInfo()
            val files = list("/")
            val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
            val summary = buildString {
                append("Connected on ").append(resolvedHost.removePrefix("https://www."))
                if (quota != null) append(" (${formatBytes(quota.totalBytes)} total)")
                append(" • ").append(files.size).append(" root item(s)")
            }
            ConnectionTestResult(success = true, message = summary, latencyMs = elapsed, quota = quota)
        }.getOrElse { e ->
            ConnectionTestResult(
                success = false,
                message = e.message ?: "TeraBox login required — try Re-login or Browse in Web",
                latencyMs = System.currentTimeMillis() - start
            )
        }
    }

    /**
     * Recursively lists all remote files under [rootRemoteDir] (e.g., "/Torrents/<TorrentName>")
     * via TeraBox `/api/list`. Returns a map of lowercase normalized relative path -> RemoteFile.
     * Used by the Reconcile engine to verify already-uploaded files and skip re-downloading/uploading.
     */
    suspend fun listFilesRecursive(rootRemoteDir: String, maxDirs: Int = 80): Map<String, RemoteFile> = withContext(Dispatchers.IO) {
        val rootNorm = normalizeRemoteDir(PathUtils.join(drive.basePath.ifBlank { "/" }, rootRemoteDir))
        val results = linkedMapOf<String, RemoteFile>()
        val queue = ArrayDeque<String>()
        val visited = HashSet<String>()
        queue.add(rootNorm)
        visited.add(rootNorm.lowercase())
        var dirsScanned = 0

        while (queue.isNotEmpty() && dirsScanned < maxDirs) {
            val currentDir = queue.removeFirst()
            dirsScanned++
            val (errno, entries) = runCatching { listRawEntries(currentDir) }
                .getOrDefault(-1 to emptyList())
            if (errno != 0) continue

            for (entry in entries) {
                val entryPath = entry.path.ifBlank { PathUtils.join(currentDir, entry.name) }
                if (entry.isDirectory) {
                    val normSub = normalizeRemoteDir(entryPath)
                    if (visited.add(normSub.lowercase())) {
                        queue.addLast(normSub)
                    }
                } else {
                    val rel = entryPath
                        .removePrefix(rootNorm)
                        .trimStart('/', '\\')
                        .replace('\\', '/')
                    if (rel.isNotBlank()) {
                        results[rel.lowercase()] = entry
                    }
                }
            }
        }
        results
    }
    /**
     * Lists a single remote directory (relative to [drive.basePath]) via `/api/list`.
     * Returns `(errno, files)` so [com.example.workers.AutoSyncCoordinator] can batch
     * verification per parent folder and apply exponential backoff on throttling/errors.
     */
    suspend fun listDirectoryForSync(relativeDir: String): Pair<Int, List<RemoteFile>> = withContext(Dispatchers.IO) {
        val fullDir = normalizeRemoteDir(PathUtils.join(drive.basePath.ifBlank { "/" }, relativeDir))
        listRawEntries(fullDir)
    }

    /**
     * Invalidates cached stats and verified path entries for a target remote directory
     * (e.g. "/Torrents/<TorrentName>") so UI explorers see fresh cloud state after sync.
     */
    fun invalidateFolderCache(relativeDir: String) {
        val fullDir = normalizeRemoteDir(PathUtils.join(drive.basePath.ifBlank { "/" }, relativeDir))
        invalidateStatsCacheForAncestors(fullDir)
        verifiedFolderCache.remove("${drive.id}|${fullDir.lowercase()}")
    }
}

/**
 * Thrown when the exact target remote path already exists on TeraBox with a different
 * size or MD5 checksum. Callers must NOT overwrite or silently rename the remote file;
 * instead record REMOTE_CONFLICT and retain the local file for user review.
 */
class RemotePathConflictException(
    val remotePath: String,
    val localSize: Long,
    val remoteSize: Long,
    val localMd5: String = "",
    val remoteMd5: String = "",
    val conflictInfo: RemoteConflictInfo = RemoteConflictInfo.classify(
        remotePath = remotePath,
        localSize = localSize,
        remoteSize = remoteSize,
        localMd5 = localMd5,
        remoteMd5 = remoteMd5
    ),
    message: String = conflictInfo.toErrorMessage(),
    val verificationState: RemoteVerificationState? = null,
    val detectionPoint: String = ""
) : IllegalStateException(message)

