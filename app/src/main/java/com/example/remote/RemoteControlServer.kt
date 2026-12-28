package com.example.remote

import com.example.AirMountApp
import com.example.data.DriveEntity
import com.example.data.DriveProtocol
import com.example.data.TorrentEntity
import com.example.data.TorrentFilePriority
import com.example.data.TorrentState
import com.example.data.deduplicateTransfers
import com.example.data.TransferStatus
import com.example.diagnostics.AppEventLogger
import com.example.diagnostics.EventCategory
import com.example.torrent.TorrentCloudService
import com.example.torrent.TorrentFileStorage
import com.example.torrent.TorrentTrackers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import org.libtorrent4j.TorrentInfo
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Lightweight zero-dependency embedded HTTP/1.1 server for PC Remote Control.
 * Runs inside [TorrentCloudService] alongside the foreground service so the PC web dashboard
 * stays connected on LAN / Tailscale / ZeroTier even while the phone screen is off.
 */
class RemoteControlServer(
    private val app: AirMountApp,
    private val statusProvider: () -> String,
    private val sandboxUsedProvider: () -> Long,
    private val sandboxCapProvider: () -> Long
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connSemaphore = Semaphore(MAX_CONCURRENT_CONNECTIONS)
    private val sessions = ConcurrentHashMap<String, Long>() // token -> expiresAtMs
    private val failedAuthByIp = ConcurrentHashMap<String, MutableList<Long>>()

    @Volatile
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _boundPort = MutableStateFlow(8080)
    val boundPort: StateFlow<Int> = _boundPort.asStateFlow()

    private val _localUrls = MutableStateFlow<List<String>>(emptyList())
    val localUrls: StateFlow<List<String>> = _localUrls.asStateFlow()

    private val _lastError = MutableStateFlow("")
    val lastError: StateFlow<String> = _lastError.asStateFlow()

    @Synchronized
    fun start(port: Int) {
        val cleanPort = port.coerceIn(1024, 65535)
        if (_isRunning.value && _boundPort.value == cleanPort && serverSocket?.isClosed == false) {
            refreshUrls()
            return
        }
        stop()
        try {
            val socket = ServerSocket(cleanPort, 32, InetAddress.getByName("0.0.0.0")).apply {
                reuseAddress = true
            }
            serverSocket = socket
            _boundPort.value = socket.localPort
            _lastError.value = ""
            _isRunning.value = true
            refreshUrls()
            AppEventLogger.info(EventCategory.SYSTEM, "PC Remote Control started on ${_localUrls.value.firstOrNull() ?: "port $cleanPort"}")

            acceptJob = scope.launch {
                while (isActive && !socket.isClosed) {
                    val client = try {
                        socket.accept()
                    } catch (_: Exception) {
                        if (socket.isClosed) break
                        continue
                    }
                    launch {
                        connSemaphore.withPermit {
                            handleClient(client)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            val msg = e.message ?: "Failed to bind port $cleanPort"
            _lastError.value = msg
            _isRunning.value = false
            AppEventLogger.error(EventCategory.SYSTEM, "PC Remote Control failed on port $cleanPort: $msg")
        }
    }

    @Synchronized
    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        sessions.clear()
        _isRunning.value = false
        _localUrls.value = emptyList()
    }

    fun invalidateSessions() {
        sessions.clear()
    }

    fun refreshUrls() {
        if (_isRunning.value) {
            _localUrls.value = RemoteAuthHelper.formatUrls(_boundPort.value)
        }
    }

    private suspend fun handleClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = SOCKET_TIMEOUT_MS
            val remoteIp = sock.inetAddress?.hostAddress ?: "unknown"
            val input = BufferedInputStream(sock.getInputStream())
            val output = sock.getOutputStream()
            try {
                val req = readHttpRequest(input) ?: return
                routeRequest(req, remoteIp, output)
            } catch (e: PayloadTooLargeException) {
                sendJsonError(output, 413, e.message ?: "Payload too large")
            } catch (_: SocketTimeoutException) {
                // Idle keep-alive/slow client closed quietly
            } catch (e: Exception) {
                runCatching { sendJsonError(output, 500, e.message ?: "Internal server error") }
            }
        }
    }

    private data class HttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: ByteArray
    )

    private class PayloadTooLargeException(message: String) : Exception(message)

    private fun readHttpRequest(input: BufferedInputStream): HttpRequest? {
        val headerBytes = ByteArrayOutputStream()
        var state = 0
        while (headerBytes.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b == -1) return null
            headerBytes.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
            if (state == 4) break
        }
        if (state != 4) throw PayloadTooLargeException("HTTP headers too large")

        val headerText = headerBytes.toString(Charsets.ISO_8859_1.name())
        val lines = headerText.split("\r\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null
        val reqParts = lines[0].split(" ")
        if (reqParts.size < 2) return null
        val method = reqParts[0].uppercase()
        val rawPath = reqParts[1].substringBefore('?')

        val headers = HashMap<String, String>()
        for (i in 1 until lines.size) {
            val idx = lines[i].indexOf(':')
            if (idx > 0) {
                headers[lines[i].substring(0, idx).trim().lowercase()] = lines[i].substring(idx + 1).trim()
            }
        }

        val contentLength = headers["content-length"]?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val maxBody = if (rawPath == "/api/torrents/upload") MAX_UPLOAD_BODY_BYTES else MAX_JSON_BODY_BYTES
        if (contentLength > maxBody) {
            throw PayloadTooLargeException("Request exceeds ${maxBody / (1024L * 1024L)} MB limit")
        }

        val body = if (contentLength > 0L) {
            val buf = ByteArray(contentLength.toInt())
            var readTotal = 0
            while (readTotal < buf.size) {
                val n = input.read(buf, readTotal, buf.size - readTotal)
                if (n <= 0) break
                readTotal += n
            }
            if (readTotal == buf.size) buf else buf.copyOf(readTotal)
        } else ByteArray(0)

        return HttpRequest(method, rawPath, headers, body)
    }

    private suspend fun routeRequest(req: HttpRequest, remoteIp: String, output: OutputStream) {
        val prefs = app.preferencesRepository.preferences.first()
        val authRequired = prefs.hasRemoteServerPin

        // Static single-page PC Dashboard
        if (req.method == "GET" && (req.path == "/" || req.path == "/index.html")) {
            sendResponse(
                output = output,
                statusCode = 200,
                statusText = "OK",
                contentType = "text/html; charset=utf-8",
                body = RemoteControlWebUi.HTML.toByteArray(Charsets.UTF_8),
                extraHeaders = mapOf(
                    "Content-Security-Policy" to "default-src 'self'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; img-src 'self' data:; frame-ancestors 'none'"
                )
            )
            return
        }

        if (req.method == "GET" && req.path == "/api/auth/status") {
            val ok = !authRequired || isAuthorized(req, prefs.remoteServerPinHash, prefs.remoteServerPinSalt)
            sendJson(output, 200, JSONObject().put("authRequired", authRequired).put("authenticated", ok))
            return
        }

        if (req.method == "POST" && req.path == "/api/login") {
            if (!passesSameOriginCheck(req)) {
                sendJsonError(output, 403, "Forbidden origin")
                return
            }
            if (!authRequired) {
                sendJson(output, 200, JSONObject().put("token", ""))
                return
            }
            if (isRateLimited(remoteIp)) {
                sendJsonError(output, 429, "Too many failed attempts. Wait 60 seconds.")
                return
            }
            val json = parseJsonBody(req.body) ?: run {
                sendJsonError(output, 400, "Invalid JSON")
                return
            }
            val pin = json.optString("pin", "")
            if (!RemoteAuthHelper.verifyPin(pin, prefs.remoteServerPinHash, prefs.remoteServerPinSalt)) {
                recordAuthFailure(remoteIp)
                sendJsonError(output, 401, "Invalid PIN/password")
                return
            }
            clearAuthFailures(remoteIp)
            pruneExpiredSessions()
            if (sessions.size >= MAX_SESSIONS) sessions.clear()
            val token = RemoteAuthHelper.generateSessionToken()
            sessions[token] = System.currentTimeMillis() + SESSION_TTL_MS
            sendJson(output, 200, JSONObject().put("token", token))
            return
        }

        if (req.method == "POST" && req.path == "/api/logout") {
            extractBearerToken(req)?.let { sessions.remove(it) }
            sendJson(output, 200, JSONObject().put("ok", true))
            return
        }

        if (!req.path.startsWith("/api/")) {
            sendJsonError(output, 404, "Not found")
            return
        }

        // Enforce auth & CSRF header on API routes
        if (authRequired && !isAuthorized(req, prefs.remoteServerPinHash, prefs.remoteServerPinSalt)) {
            sendJsonError(output, 401, "Authentication required")
            return
        }
        if (req.method != "GET" && !passesSameOriginCheck(req)) {
            sendJsonError(output, 403, "Cross-site request blocked")
            return
        }

        when {
            req.method == "GET" && req.path == "/api/status" -> handleStatus(output, prefs)
            req.method == "POST" && req.path == "/api/watchdog" -> handleUpdateWatchdog(req, output, prefs)
            req.method == "POST" && req.path == "/api/torrents/add" -> handleAddTorrent(req, output)
            req.method == "POST" && req.path == "/api/torrents/upload" -> handleUploadTorrentFile(req, output)
            req.method == "POST" && req.path == "/api/torrents/action" -> handleTorrentAction(req, output)
            req.method == "POST" && req.path == "/api/transfers/action" -> handleTransferAction(req, output)
            else -> sendJsonError(output, 404, "Endpoint not found")
        }
    }

    private suspend fun handleUpdateWatchdog(
        req: HttpRequest,
        output: OutputStream,
        prefs: com.example.data.AppPreferences
    ) {
        val json = parseJsonBody(req.body) ?: run {
            sendJsonError(output, 400, "Invalid JSON payload")
            return
        }
        val enabled = json.optBoolean("enabled", prefs.autoRestartStalled)
        val minSpeedKbps = json.optInt("minSpeedKbps", prefs.stallMinSpeedKbps).coerceIn(10, 500)
        val checkIntervalSec = json.optInt("checkIntervalSec", prefs.stallCheckIntervalSec).coerceIn(10, 300)
        app.preferencesRepository.saveWatchdogSettings(
            enabled = enabled,
            minSpeedKbps = minSpeedKbps,
            checkIntervalSec = checkIntervalSec,
            pauseDurationSec = prefs.stallPauseDurationSec,
            gracePeriodSec = prefs.stallGracePeriodSec
        )
        AppEventLogger.info(
            EventCategory.SYSTEM,
            "PC Remote updated Smart Speed Watchdog: ${if (enabled) "ON (<${minSpeedKbps} KB/s, ${checkIntervalSec}s cooldown)" else "OFF"}"
        )
        sendJson(
            output,
            200,
            JSONObject()
                .put("message", if (enabled) "Watchdog active (<$minSpeedKbps KB/s, ${checkIntervalSec}s)" else "Watchdog disabled")
                .put("enabled", enabled)
                .put("minSpeedKbps", minSpeedKbps)
                .put("checkIntervalSec", checkIntervalSec)
        )
    }

    private suspend fun handleStatus(output: OutputStream, prefs: com.example.data.AppPreferences) {
        val autoUploadDeleteAfter = prefs.autoUploadDeleteAfter
        val stalledIds = TorrentCloudService.stalledTorrentIds.value
        val drives = app.database.driveDao().getMountedSync()
            .filter { !it.readOnly && it.protocolEnum.supportsWrite && it.protocolEnum != DriveProtocol.LOCAL }
        val primaryDrive = pickPrimaryCloudDrive(drives)
        val driveMap = app.database.driveDao().observeAll().first().associateBy { it.id }

        val torrents = app.database.torrentDao().getAllSync().sortedByDescending { it.createdAtMs }
        val transfers = deduplicateTransfers(app.database.transferDao().observeAll().first())

        var totalDl = 0L
        var totalUl = 0L
        var totalPeers = 0
        val torrentArr = JSONArray()
        for (t in torrents) {
            totalDl += t.downloadSpeedBps
            totalUl += t.uploadSpeedBps
            totalPeers += (t.peers + t.seeds)
            val isStalled = t.id in stalledIds
            val files = app.database.torrentFileDao().getForTorrentSync(t.id)
            val quarantinedCount = files.count { it.quarantined && it.priorityEnum != TorrentFilePriority.SKIP }
            val badge = if (t.stateEnum == TorrentState.COMPLETED && !t.downloadToCloud) "DONE" else t.stateEnum.label.uppercase()
            val targetLabel = if (t.downloadToCloud) {
                driveMap[t.targetDriveId]?.let { "${it.normalizedLetter}${t.targetCloudPath}" } ?: "Cloud"
            } else "Device Storage"
            torrentArr.put(
                JSONObject()
                    .put("id", t.id)
                    .put("name", t.name)
                    .put("state", t.stateEnum.name)
                    .put("badge", badge)
                    .put("targetLabel", targetLabel)
                    .put("downloadToCloud", t.downloadToCloud)
                    .put("fastestFirst", t.fastestFirst)
                    .put("progress", t.progress.coerceIn(0f, 1f).toDouble())
                    .put("downloadedBytes", t.downloadedBytes)
                    .put("totalBytes", t.totalBytes)
                    .put("downloadSpeedBps", t.downloadSpeedBps)
                    .put("uploadSpeedBps", t.uploadSpeedBps)
                    .put("seeds", t.seeds)
                    .put("peers", t.peers)
                    .put("isStalled", isStalled)
                    .put("quarantinedCount", quarantinedCount)
                    .put("errorMessage", t.errorMessage)
            )
        }

        val transferArr = JSONArray()
        for (tr in transfers.take(100)) {
            transferArr.put(
                JSONObject()
                    .put("id", tr.id)
                    .put("fileName", tr.fileName)
                    .put("status", tr.statusEnum.name)
                    .put("sourceLabel", tr.sourceDriveLabel)
                    .put("targetLabel", tr.targetDriveLabel)
                    .put("targetPath", tr.targetPath)
                    .put("transferredBytes", tr.transferredBytes)
                    .put("totalBytes", tr.totalBytes)
                    .put("speedBytesPerSec", tr.speedBytesPerSec)
                    .put("progress", tr.progressFraction.toDouble())
                    .put("errorMessage", tr.errorMessage)
            )
        }

        val driveArr = JSONArray()
        for (d in drives) {
            driveArr.put(
                JSONObject()
                    .put("id", d.id)
                    .put("label", "${d.normalizedLetter} ${d.name}")
                    .put("protocol", d.protocolEnum.displayName)
            )
        }

        val stalledArr = JSONArray()
        stalledIds.forEach { stalledArr.put(it) }
        val watchdogObj = JSONObject()
            .put("enabled", prefs.autoRestartStalled)
            .put("minSpeedKbps", prefs.stallMinSpeedKbps.coerceIn(10, 500))
            .put("checkIntervalSec", prefs.stallCheckIntervalSec.coerceIn(10, 300))
            .put("pauseDurationSec", prefs.stallPauseDurationSec)
            .put("gracePeriodSec", prefs.stallGracePeriodSec)
            .put("stalledIds", stalledArr)

        val freeDisk = runCatching { app.filesDir.usableSpace }.getOrDefault(0L)
        sendJson(
            output,
            200,
            JSONObject()
                .put("serviceStatus", statusProvider())
                .put("totalDownloadBps", totalDl)
                .put("totalUploadBps", totalUl)
                .put("totalPeers", totalPeers)
                .put("sandboxUsedBytes", sandboxUsedProvider())
                .put("sandboxCapBytes", sandboxCapProvider())
                .put("freeDiskBytes", freeDisk)
                .put("autoUploadDeleteAfter", autoUploadDeleteAfter)
                .put("defaultDriveId", primaryDrive?.id ?: "")
                .put("watchdog", watchdogObj)
                .put("drives", driveArr)
                .put("torrents", torrentArr)
                .put("transfers", transferArr)
        )
    }

    private suspend fun handleAddTorrent(req: HttpRequest, output: OutputStream) {
        val json = parseJsonBody(req.body) ?: run {
            sendJsonError(output, 400, "Invalid JSON payload")
            return
        }
        val rawInput = json.optString("magnet", "").trim()
        val labelOverride = json.optString("name", "").trim()
        val requestedDriveId = json.optString("targetDriveId", "").trim()
        val cloudPath = sanitizeCloudPath(json.optString("cloudPath", "/Torrents"))
        val sequential = json.optBoolean("sequential", false)
        val fastestFirst = json.optBoolean("fastestFirst", true)

        val hash = TorrentCloudService.extractInfoHash(rawInput)
        val isRemoteUrl = TorrentTrackers.isRemoteTorrentUrl(rawInput)
        if (hash.isBlank() && !isRemoteUrl) {
            sendJsonError(output, 400, "Provide a valid magnet link, 40-char infohash, or http(s) .torrent URL")
            return
        }
        if (isRemoteUrl && !isSafeRemoteTorrentUrl(rawInput)) {
            sendJsonError(output, 400, "Remote .torrent URL must be a public http(s) address")
            return
        }

        val targetDrive = resolveTargetCloudDrive(requestedDriveId)
        val id = "tor_${UUID.randomUUID().toString().take(8)}"
        val resolvedHash = hash.ifBlank { UUID.randomUUID().toString().replace("-", "").padEnd(40, '0').take(40) }
        val resolvedName = labelOverride.ifBlank {
            when {
                hash.isNotBlank() -> "Torrent ${hash.take(8)}"
                isRemoteUrl -> rawInput.substringAfterLast('/').substringBefore('?').removeSuffix(".torrent").ifBlank { "Remote Torrent" }
                else -> "Torrent"
            }
        }

        app.database.torrentDao().upsert(
            TorrentEntity(
                id = id,
                infoHash = resolvedHash,
                name = resolvedName,
                magnetOrUri = rawInput,
                state = TorrentState.QUEUED.name,
                targetDriveId = targetDrive?.id ?: "",
                targetCloudPath = cloudPath,
                downloadToCloud = targetDrive != null,
                sequential = sequential,
                fastestFirst = fastestFirst
            )
        )
        TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_ADD_MAGNET, id)
        val destText = targetDrive?.let { "${it.normalizedLetter}$cloudPath" } ?: "Device Storage"
        AppEventLogger.info(EventCategory.TORRENT, "PC Remote added '$resolvedName' → $destText")
        sendJson(output, 200, JSONObject().put("id", id).put("message", "Added '$resolvedName' → $destText"))
    }

    private suspend fun handleUploadTorrentFile(req: HttpRequest, output: OutputStream) {
        val contentType = req.headers["content-type"].orEmpty()
        val boundary = extractMultipartBoundary(contentType) ?: run {
            sendJsonError(output, 400, "Expected multipart/form-data with boundary")
            return
        }
        val parts = parseMultipart(req.body, boundary)
        val fileBytes = parts["file"]?.data
        if (fileBytes == null || fileBytes.isEmpty()) {
            sendJsonError(output, 400, "No .torrent file received")
            return
        }
        if (fileBytes.size.toLong() > MAX_UPLOAD_BODY_BYTES) {
            sendJsonError(output, 413, ".torrent file exceeds 16 MB limit")
            return
        }

        val ti = runCatching { TorrentInfo(fileBytes) }.getOrNull() ?: run {
            sendJsonError(output, 400, "Uploaded file is not a valid .torrent metadata file")
            return
        }
        val hash = com.example.torrent.TorrentIdentityHelper.extractSupportedV1Hash(ti) ?: run {
            sendJsonError(output, 400, "Pure BitTorrent v2 (.torrent without SHA-1 v1 hash) is not yet supported")
            return
        }

        val id = "tor_${UUID.randomUUID().toString().take(8)}"
        val stored = TorrentFileStorage.writeCachedBytes(app, id, fileBytes) ?: run {
            sendJsonError(output, 500, "Failed to store .torrent file")
            return
        }

        val labelOverride = parts["name"]?.textValue()?.trim().orEmpty()
        val requestedDriveId = parts["targetDriveId"]?.textValue()?.trim().orEmpty()
        val cloudPath = sanitizeCloudPath(parts["cloudPath"]?.textValue().orEmpty())
        val targetDrive = resolveTargetCloudDrive(requestedDriveId)
        val resolvedName = labelOverride.ifBlank { ti.name().ifBlank { "Torrent File" } }

        app.database.torrentDao().upsert(
            TorrentEntity(
                id = id,
                infoHash = hash,
                name = resolvedName,
                magnetOrUri = stored.toURI().toString(),
                state = TorrentState.QUEUED.name,
                targetDriveId = targetDrive?.id ?: "",
                targetCloudPath = cloudPath,
                downloadToCloud = targetDrive != null,
                sequential = false,
                fastestFirst = true
            )
        )
        TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_ADD_MAGNET, id)
        val destText = targetDrive?.let { "${it.normalizedLetter}$cloudPath" } ?: "Device Storage"
        AppEventLogger.info(EventCategory.TORRENT, "PC Remote uploaded '$resolvedName' → $destText")
        sendJson(output, 200, JSONObject().put("id", id).put("message", "Uploaded '$resolvedName' → $destText"))
    }

    private suspend fun handleTorrentAction(req: HttpRequest, output: OutputStream) {
        val json = parseJsonBody(req.body) ?: run {
            sendJsonError(output, 400, "Invalid JSON")
            return
        }
        val id = json.optString("id", "").trim()
        val action = json.optString("action", "").trim().lowercase()
        if (id.isEmpty() || app.database.torrentDao().getById(id) == null) {
            sendJsonError(output, 404, "Torrent not found")
            return
        }
        when (action) {
            "pause" -> {
                TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_PAUSE, id)
                sendJson(output, 200, JSONObject().put("message", "Torrent paused"))
            }
            "resume" -> {
                TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_RESUME, id)
                sendJson(output, 200, JSONObject().put("message", "Torrent resumed"))
            }
            "restart" -> {
                TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_PAUSE, id)
                scope.launch {
                    delay(2_000L)
                    TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_RESUME, id)
                }
                sendJson(output, 200, JSONObject().put("message", "Restarting torrent (stop & start)…"))
            }
            "retry_upload" -> {
                TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_RETRY_TORRENT_UPLOADS, id)
                sendJson(output, 200, JSONObject().put("message", "Queued cloud upload retry"))
            }
            "delete" -> {
                TorrentCloudService.sendAction(app, TorrentCloudService.ACTION_REMOVE, id, deleteTemp = true)
                sendJson(output, 200, JSONObject().put("message", "Deleted from device & queue"))
            }
            else -> sendJsonError(output, 400, "Unknown action")
        }
    }

    private suspend fun handleTransferAction(req: HttpRequest, output: OutputStream) {
        val json = parseJsonBody(req.body) ?: run {
            sendJsonError(output, 400, "Invalid JSON")
            return
        }
        val action = json.optString("action", "").trim().lowercase()
        if (action == "clear_finished") {
            app.database.transferDao().clearFinished()
            sendJson(output, 200, JSONObject().put("message", "Cleared finished transfers"))
            return
        }
        val id = json.optString("id", "").trim()
        val transfer = app.database.transferDao().getById(id) ?: run {
            sendJsonError(output, 404, "Transfer not found")
            return
        }
        when (action) {
            "delete" -> {
                app.transferEngine.cancel(id)
                app.database.transferDao().delete(transfer)
                sendJson(output, 200, JSONObject().put("message", "Transfer removed"))
            }
            "retry" -> {
                if (transfer.sourceDriveId == "torrent_sandbox") {
                    val matched = findTorrentForTransfer(transfer.fileName, transfer.sourcePath)
                    if (matched != null) {
                        TorrentCloudService.sendAction(
                            app,
                            TorrentCloudService.ACTION_RETRY_QUARANTINED,
                            torrentId = matched.first,
                            fileIndex = matched.second
                        )
                        app.database.transferDao().updateProgress(
                            id = transfer.id,
                            status = TransferStatus.QUEUED.name,
                            transferred = 0L,
                            total = transfer.totalBytes,
                            speed = 0L,
                            error = ""
                        )
                        sendJson(output, 200, JSONObject().put("message", "Retrying cloud upload for ${transfer.fileName}"))
                    } else {
                        sendJsonError(output, 404, "Source torrent file is no longer on device")
                    }
                } else {
                    val targetDrive = app.database.driveDao().getById(transfer.targetDriveId)
                    if (targetDrive != null && transfer.sourcePath.startsWith("content://")) {
                        val parent = transfer.targetPath.substringBeforeLast('/', "/").ifBlank { "/" }
                        app.transferEngine.enqueueImportUri(
                            uri = android.net.Uri.parse(transfer.sourcePath),
                            targetDrive = targetDrive,
                            targetFolderPath = parent,
                            fallbackName = transfer.fileName
                        )
                        sendJson(output, 200, JSONObject().put("message", "Re-queued transfer"))
                    } else {
                        sendJsonError(output, 400, "Retry not available for this transfer type")
                    }
                }
            }
            else -> sendJsonError(output, 400, "Unknown transfer action")
        }
    }

    private suspend fun findTorrentForTransfer(fileName: String, sourcePath: String): Pair<String, Int>? {
        val torrents = app.database.torrentDao().getAllSync()
        for (t in torrents) {
            if (t.saveDir.isNotBlank() && sourcePath.startsWith(t.saveDir)) {
                val files = app.database.torrentFileDao().getForTorrentSync(t.id)
                val match = files.firstOrNull { it.fileName == fileName }
                if (match != null) return t.id to match.fileIndex
            }
        }
        return null
    }

    private suspend fun resolveTargetCloudDrive(requestedDriveId: String): DriveEntity? {
        val writable = app.database.driveDao().getMountedSync()
            .filter { !it.readOnly && it.protocolEnum.supportsWrite && it.protocolEnum != DriveProtocol.LOCAL }
        if (requestedDriveId.isNotBlank()) {
            writable.firstOrNull { it.id == requestedDriveId }?.let { return it }
        }
        return pickPrimaryCloudDrive(writable)
    }

    private fun pickPrimaryCloudDrive(writable: List<DriveEntity>): DriveEntity? {
        val remoteCloud = writable.filter {
            it.protocolEnum.isBridgeCloud || it.protocolEnum in setOf(
                DriveProtocol.S3,
                DriveProtocol.WEBDAV,
                DriveProtocol.FTP,
                DriveProtocol.POOLED
            )
        }
        return remoteCloud.firstOrNull { it.protocolEnum == DriveProtocol.TERABOX }
            ?: remoteCloud.firstOrNull()
            ?: writable.firstOrNull()
    }

    private fun sanitizeCloudPath(raw: String): String {
        return com.example.protocol.PathUtils.fixedTorrentsBasePath(raw)
    }

    private fun isSafeRemoteTorrentUrl(raw: String): Boolean {
        return runCatching {
            val url = URL(raw)
            val scheme = url.protocol.lowercase()
            if (scheme != "http" && scheme != "https") return false
            val host = url.host.lowercase()
            if (host.isBlank() || host == "localhost" || host == "127.0.0.1" || host == "::1" || host.startsWith("169.254.")) {
                return false
            }
            val addr = InetAddress.getByName(host)
            !(addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isAnyLocalAddress || addr.isSiteLocalAddress)
        }.getOrDefault(false)
    }

    private fun isAuthorized(req: HttpRequest, pinHash: String, pinSalt: String): Boolean {
        pruneExpiredSessions()
        extractBearerToken(req)?.let { token ->
            val exp = sessions[token]
            if (exp != null && exp > System.currentTimeMillis()) return true
        }
        val directPin = req.headers["x-auth-pin"]
        if (!directPin.isNullOrEmpty() && RemoteAuthHelper.verifyPin(directPin, pinHash, pinSalt)) {
            return true
        }
        return false
    }

    private fun passesSameOriginCheck(req: HttpRequest): Boolean {
        if (req.headers["x-requested-with"] == "AirMountRemote") return true
        val origin = req.headers["origin"] ?: return false
        val host = req.headers["host"] ?: return false
        val originHost = runCatching { URL(origin).let { if (it.port > 0) "${it.host}:${it.port}" else it.host } }.getOrNull()
        return originHost != null && originHost.equals(host, ignoreCase = true)
    }

    private fun extractBearerToken(req: HttpRequest): String? {
        val auth = req.headers["authorization"] ?: return null
        return if (auth.startsWith("Bearer ", ignoreCase = true)) auth.substring(7).trim() else null
    }

    private fun pruneExpiredSessions() {
        val now = System.currentTimeMillis()
        sessions.entries.removeIf { it.value <= now }
    }

    private fun isRateLimited(ip: String): Boolean {
        val now = System.currentTimeMillis()
        val list = failedAuthByIp[ip] ?: return false
        synchronized(list) {
            list.removeIf { now - it > AUTH_WINDOW_MS }
            return list.size >= MAX_AUTH_FAILURES
        }
    }

    private fun recordAuthFailure(ip: String) {
        val now = System.currentTimeMillis()
        val list = failedAuthByIp.getOrPut(ip) { mutableListOf() }
        synchronized(list) {
            list.removeIf { now - it > AUTH_WINDOW_MS }
            list.add(now)
        }
    }

    private fun clearAuthFailures(ip: String) {
        failedAuthByIp.remove(ip)
    }

    private fun parseJsonBody(body: ByteArray): JSONObject? =
        runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()

    private class MultipartPart(val data: ByteArray) {
        fun textValue(): String = String(data, Charsets.UTF_8)
    }

    private fun extractMultipartBoundary(contentType: String): String? {
        if (!contentType.contains("multipart/form-data", ignoreCase = true)) return null
        val m = Regex("""boundary=(?:"([^"]+)"|([^\s;]+))""", RegexOption.IGNORE_CASE).find(contentType)
        return m?.groupValues?.get(1)?.takeIf { it.isNotEmpty() } ?: m?.groupValues?.get(2)?.takeIf { it.isNotEmpty() }
    }

    private fun parseMultipart(body: ByteArray, boundary: String): Map<String, MultipartPart> {
        val delim = "--$boundary".toByteArray(Charsets.ISO_8859_1)
        val result = mutableMapOf<String, MultipartPart>()
        var pos = indexOfBytes(body, delim, 0)
        while (pos >= 0) {
            val partStart = pos + delim.size
            if (partStart + 2 <= body.size && body[partStart] == '-'.code.toByte() && body[partStart + 1] == '-'.code.toByte()) {
                break
            }
            val contentStart = if (partStart + 2 <= body.size && body[partStart] == '\r'.code.toByte() && body[partStart + 1] == '\n'.code.toByte()) {
                partStart + 2
            } else partStart
            val nextBoundary = indexOfBytes(body, delim, contentStart)
            if (nextBoundary < 0) break

            val headerEnd = indexOfBytes(body, HEADER_SEP, contentStart)
            if (headerEnd in contentStart until nextBoundary) {
                val headersText = String(body, contentStart, headerEnd - contentStart, Charsets.ISO_8859_1)
                val nameMatch = Regex("""name="([^"]+)"""").find(headersText)
                val fieldName = nameMatch?.groupValues?.get(1)
                var dataEnd = nextBoundary
                if (dataEnd >= 2 && body[dataEnd - 2] == '\r'.code.toByte() && body[dataEnd - 1] == '\n'.code.toByte()) {
                    dataEnd -= 2
                }
                val dataStart = headerEnd + HEADER_SEP.size
                if (!fieldName.isNullOrBlank() && dataEnd >= dataStart) {
                    result[fieldName] = MultipartPart(body.copyOfRange(dataStart, dataEnd))
                }
            }
            pos = nextBoundary
        }
        return result
    }

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray, fromIndex: Int): Int {
        if (needle.isEmpty()) return fromIndex
        val max = haystack.size - needle.size
        var i = fromIndex.coerceAtLeast(0)
        while (i <= max) {
            var j = 0
            while (j < needle.size && haystack[i + j] == needle[j]) j++
            if (j == needle.size) return i
            i++
        }
        return -1
    }

    private fun sendJsonError(output: OutputStream, code: Int, message: String) {
        sendJson(output, code, JSONObject().put("error", message))
    }

    private fun sendJson(output: OutputStream, code: Int, json: JSONObject) {
        val statusText = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            413 -> "Payload Too Large"
            429 -> "Too Many Requests"
            else -> "Internal Server Error"
        }
        sendResponse(
            output = output,
            statusCode = code,
            statusText = statusText,
            contentType = "application/json; charset=utf-8",
            body = json.toString().toByteArray(Charsets.UTF_8),
            extraHeaders = mapOf("Cache-Control" to "no-store")
        )
    }

    private fun sendResponse(
        output: OutputStream,
        statusCode: Int,
        statusText: String,
        contentType: String,
        body: ByteArray,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(statusCode).append(' ').append(statusText).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(body.size).append("\r\n")
        sb.append("Connection: close\r\n")
        sb.append("X-Content-Type-Options: nosniff\r\n")
        sb.append("Referrer-Policy: no-referrer\r\n")
        extraHeaders.forEach { (k, v) -> sb.append(k).append(": ").append(v).append("\r\n") }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        output.write(body)
        output.flush()
    }

    companion object {
        private const val SOCKET_TIMEOUT_MS = 15_000
        private const val MAX_CONCURRENT_CONNECTIONS = 16
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val MAX_JSON_BODY_BYTES = 256L * 1024L
        private const val MAX_UPLOAD_BODY_BYTES = 16L * 1024L * 1024L
        private const val SESSION_TTL_MS = 12L * 60L * 60L * 1000L
        private const val MAX_SESSIONS = 32
        private const val AUTH_WINDOW_MS = 60_000L
        private const val MAX_AUTH_FAILURES = 10
        private val HEADER_SEP = "\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
    }
}
