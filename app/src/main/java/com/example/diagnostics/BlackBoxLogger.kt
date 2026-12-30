package com.example.diagnostics

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.example.data.AirMountDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class BlackBoxCategory(val tag: String, val displayLabel: String) {
    UI_ERROR("UI_ERROR", "UI Error"),
    CRASH("CRASH", "Crash"),
    TORRENT_STATE("TORRENT_STATE", "Torrent"),
    SPEED_LOG("SPEED_LOG", "Speed"),
    CLOUD_API("CLOUD_API", "Cloud"),
    FILE_OP("FILE_OP", "Files"),
    SYSTEM("SYSTEM", "System")
}

enum class BlackBoxLevel(val tag: String) {
    DEBUG("DEBUG"),
    INFO("INFO"),
    WARN("WARN"),
    ERROR("ERROR"),
    CRASH("CRASH")
}

enum class InterruptionCategory(val label: String) {
    ACTUAL_INTERRUPTION("Actual Interruption"),
    TEMPORARY_SLOWDOWN("Temporary Slowdown"),
    SERVER_DELAY("Server Delay"),
    NETWORK_DISCONNECTION("Network Disconnection"),
    BACKGROUND_RESTRICTION("Background Restriction"),
    MEMORY_THROTTLING("Memory Throttling"),
    STORAGE_DELAY("Storage Delay"),
    SCHEDULING_DELAY("Scheduling Delay")
}

enum class DataFlowStage(val label: String) {
    TORRENT_ADDED("Torrent Added"),
    METADATA_READY("Metadata Ready"),
    PEER_DISCOVERY("Peer Discovery"),
    PIECE_DOWNLOAD("Piece Download"),
    DISK_WRITE("Disk Write"),
    PIECE_VERIFY("Piece Verify"),
    DOWNLOAD_COMPLETE("Download Complete"),
    UPLOAD_QUEUED("Upload Queued"),
    SESSION_CREATE("Session Create"),
    STORAGE_READ("Storage Read"),
    NET_TRANSMIT("Network Transmit"),
    SERVER_ACK("Server Ack"),
    MERGE_CREATE("Merge Create"),
    REMOTE_VERIFY("Remote Verify"),
    UPLOAD_COMPLETE("Upload Complete"),
    LOCAL_CLEANUP("Local Cleanup")
}

data class InterruptionRecord(
    val id: Long,
    val timestampMs: Long,
    val category: InterruptionCategory,
    val subsystem: String,
    val operationId: String,
    val fileId: String,
    val previousState: String,
    val newState: String,
    val measuredConditions: String,
    val rootCause: String,
    val isInferredCause: Boolean,
    val recoveryAction: String,
    val recoveryResult: String,
    val durationMs: Long,
    val dataAffectedBytes: Long = 0L
)

data class DataFlowSnapshot(
    val updatedAtMs: Long = System.currentTimeMillis(),
    val torrentBytesReceived: Long = 0L,
    val torrentBytesWritten: Long = 0L,
    val downloadBps: Long = 0L,
    val activePeers: Int = 0,
    val activeDownloadWorkers: Int = 0,
    val uploadBytesRead: Long = 0L,
    val uploadBytesTransmitted: Long = 0L,
    val uploadBytesAcked: Long = 0L,
    val uploadBytesConfirmed: Long = 0L,
    val retransmittedBytes: Long = 0L,
    val uploadBps: Long = 0L,
    val diskReadBps: Long = 0L,
    val diskWriteBps: Long = 0L,
    val activeUploadSlots: Int = 0,
    val pendingUploadJobs: Int = 0,
    val dnsAvgMs: Long = 0L,
    val connectAvgMs: Long = 0L,
    val serverRespAvgMs: Long = 0L,
    val chunkAvgMs: Long = 0L,
    val mergeAvgMs: Long = 0L,
    val verifyAvgMs: Long = 0L,
    val retryCount: Long = 0L,
    val errorCount: Long = 0L,
    val lastStageByOp: Map<String, String> = emptyMap(),
    val availableStorageBytes: Long = -1L
)

data class BaselineSnapshot(
    val capturedAtMs: Long,
    val downloadBps: Long,
    val uploadBps: Long,
    val dnsAvgMs: Long,
    val connectAvgMs: Long,
    val serverRespAvgMs: Long,
    val chunkAvgMs: Long,
    val mergeAvgMs: Long,
    val retryCount: Long,
    val errorCount: Long,
    val interruptionCount: Int
)

data class BlackBoxEvent(
    val id: Long,
    val timestampMs: Long,
    val level: BlackBoxLevel,
    val category: BlackBoxCategory,
    val message: String,
    val metaJson: String = "{}",
    val subsystem: String = "",
    val operationId: String = "",
    val jobId: String = "",
    val fileId: String = "",
    val state: String = "",
    val recoveryStatus: String = "",
    val monotonicMs: Long = -1L,
    // v2 structured observability fields (omitted from JSON when empty/unset)
    val schemaVersion: Int = DiagnosticSchema.EVENT_SCHEMA_VERSION,
    val eventName: String = "",
    val sequenceNumber: Long = -1L,
    val operation: String = "",
    val outcome: String = "",
    val reasonCode: String = "",
    val sessionId: String = "",
    val correlationId: String = "",
    val transferIdHash: String = "",
    val torrentIdHash: String = "",
    val durationMs: Long = -1L,
    val retryAttempt: Int = -1,
    val previousState: String = "",
    val newState: String = "",
    val errorClass: String = ""
) {
    val severity: DiagnosticSeverity
        get() = DiagnosticSeverity.fromBlackBoxLevel(level)

    fun formatTerminalLine(): String {
        val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(timestampMs))
        val sub = if (subsystem.isNotBlank()) "[$subsystem] " else ""
        val ev = if (eventName.isNotBlank()) "$eventName " else ""
        val op = if (operationId.isNotBlank()) "(op=$operationId) " else ""
        val corr = if (correlationId.isNotBlank()) "(corr=$correlationId) " else ""
        val job = if (jobId.isNotBlank()) "(job=$jobId) " else ""
        val rec = if (recoveryStatus.isNotBlank()) " [rec=$recoveryStatus]" else ""
        return "[$ts] [${severity.tag}] [${category.tag}] $sub$ev$op$corr$job$message$rec"
    }

    fun toJsonLine(): String {
        val obj = JSONObject()
        obj.put("schema_v", schemaVersion)
        obj.put("id", id)
        if (sequenceNumber >= 0L) obj.put("seq", sequenceNumber)
        obj.put("ts", timestampMs)
        if (monotonicMs >= 0L) obj.put("mono_ms", monotonicMs)
        obj.put("iso", DiagnosticCorrelation.utcIsoString(timestampMs))
        obj.put("level", level.tag)
        obj.put("sev", severity.tag)
        obj.put("cat", category.tag)
        if (eventName.isNotBlank()) obj.put("event", eventName)
        if (subsystem.isNotBlank()) obj.put("subsystem", subsystem)
        if (operation.isNotBlank()) obj.put("operation", operation)
        if (outcome.isNotBlank()) obj.put("outcome", outcome)
        if (reasonCode.isNotBlank()) obj.put("reason_code", reasonCode)
        if (sessionId.isNotBlank()) obj.put("session_id", sessionId)
        if (correlationId.isNotBlank()) obj.put("corr_id", correlationId)
        if (transferIdHash.isNotBlank()) obj.put("transfer_id_hash", transferIdHash)
        if (torrentIdHash.isNotBlank()) obj.put("torrent_id_hash", torrentIdHash)
        if (durationMs >= 0L) obj.put("duration_ms", durationMs)
        if (retryAttempt >= 0) obj.put("retry", retryAttempt)
        if (previousState.isNotBlank()) obj.put("prev_state", previousState)
        if (newState.isNotBlank()) obj.put("new_state", newState)
        if (errorClass.isNotBlank()) obj.put("error_class", errorClass)
        if (operationId.isNotBlank()) obj.put("op_id", operationId)
        if (jobId.isNotBlank()) obj.put("job_id", jobId)
        if (fileId.isNotBlank()) obj.put("file_id", fileId)
        if (state.isNotBlank()) obj.put("state", state)
        if (recoveryStatus.isNotBlank()) obj.put("recovery", recoveryStatus)
        obj.put("msg", message)
        if (metaJson.isNotBlank() && metaJson != "{}") {
            runCatching { obj.put("meta", JSONObject(metaJson)) }
        }
        return obj.toString()
    }
}

data class DiagnosticLoggerStats(
    val enabled: Boolean = true,
    val detailLevel: DiagnosticSeverity = DiagnosticSeverity.INFO,
    val retentionLimitMb: Int = DiagnosticSchema.DEFAULT_RETENTION_MB,
    val storageUsedBytes: Long = 0L,
    val totalRecorded: Long = 0L,
    val warningCount: Long = 0L,
    val errorCount: Long = 0L,
    val criticalCount: Long = 0L,
    val droppedEvents: Long = 0L,
    val droppedDebugEvents: Long = 0L,
    val corruptedLinesRecovered: Long = 0L,
    val lastEventTimestampMs: Long = 0L,
    val lastEventSummary: String = ""
)

/**
 * Persistent disk-backed Black-Box Event & Telemetry Logger for UK Uploader 2.
 *
 * - Writes structured JSON Lines to `/Torrents/.logs/uk_uploader_session_YYYYMMDD.jsonl`
 *   (inside the app's Local Vault `/Torrents/.logs/` so it survives kills/reboots and is browsable).
 * - Maintains a human-readable `/Torrents/.logs/diagnostics_summary.txt`.
 * - Buffers writes on Dispatchers.IO, flushing every 5 seconds or immediately on ERROR/CRASH.
 * - Caps the `.logs` directory strictly at 15 MB, auto-deleting the oldest log files first.
 */
object BlackBoxLogger {
    private const val DEFAULT_MAX_LOGS_DIR_BYTES = 15L * 1024L * 1024L // 15 MB default cap
    private const val FLUSH_INTERVAL_MS = 5_000L
    private const val MAX_UI_EVENTS = 400 // low-RAM safe ring buffer for live UI
    private const val MAX_INTERRUPTIONS = 100
    private const val DUPLICATE_WINDOW_MS = 1_500L
    const val SUMMARY_FILE_NAME = "diagnostics_summary.txt"

    @Volatile
    var maxLogsDirBytes: Long = DEFAULT_MAX_LOGS_DIR_BYTES
        private set

    @Volatile
    var loggingEnabled: Boolean = true

    @Volatile
    var minSeverity: DiagnosticSeverity = DiagnosticSeverity.INFO

    @Volatile
    var debugSampleEveryN: Int = 1 // 1 = keep all, e.g. 4 = keep 1 in 4 repetitive DEBUG events

    @Volatile
    var forceDiskFullSimulationForTests: Boolean = false

    fun setRetentionLimitMb(mb: Int) {
        val clamped = mb.coerceIn(5, 50)
        maxLogsDirBytes = clamped.toLong() * 1024L * 1024L
        logsDirRef?.let { enforceRotationCap(it) }
    }

    fun applyConfig(
        enabled: Boolean = loggingEnabled,
        detailLevel: DiagnosticSeverity = minSeverity,
        retentionMb: Int = (maxLogsDirBytes / (1024L * 1024L)).toInt().coerceIn(5, 50)
    ) {
        loggingEnabled = enabled
        minSeverity = detailLevel
        setRetentionLimitMb(retentionMb)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeChannel = Channel<BlackBoxEvent>(capacity = 2048)
    private val idCounter = AtomicLong(1L)
    private val interruptionIdCounter = AtomicLong(1L)
    private val totalRecordedCounter = AtomicLong(0L)
    private val warningCounter = AtomicLong(0L)
    private val errorCounter = AtomicLong(0L)
    private val criticalCounter = AtomicLong(0L)
    private val droppedEventsCounter = AtomicLong(0L)
    private val droppedDebugCounter = AtomicLong(0L)
    private val debugSampleCounter = AtomicLong(0L)
    private val corruptedLinesCounter = AtomicLong(0L)
    private val initialized = AtomicBoolean(false)
    private val fileLock = Any()
    private val dedupLock = Any()
    private val recentDedupKeys = HashMap<String, Long>(64)

    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var logsDirRef: File? = null

    private val _events = MutableStateFlow<List<BlackBoxEvent>>(emptyList())
    val events: StateFlow<List<BlackBoxEvent>> = _events.asStateFlow()

    private val _logsFolderBytes = MutableStateFlow(0L)
    val logsFolderBytes: StateFlow<Long> = _logsFolderBytes.asStateFlow()

    private val _interruptions = MutableStateFlow<List<InterruptionRecord>>(emptyList())
    val interruptions: StateFlow<List<InterruptionRecord>> = _interruptions.asStateFlow()

    private val _liveDataFlow = MutableStateFlow(DataFlowSnapshot())
    val liveDataFlow: StateFlow<DataFlowSnapshot> = _liveDataFlow.asStateFlow()

    private val _separatedMetrics = MutableStateFlow(SeparatedTransferMetrics())
    val separatedMetrics: StateFlow<SeparatedTransferMetrics> = _separatedMetrics.asStateFlow()

    private val _baseline = MutableStateFlow<BaselineSnapshot?>(null)
    val baseline: StateFlow<BaselineSnapshot?> = _baseline.asStateFlow()

    private val flowLock = Any()
    private var flowState = DataFlowSnapshot()
    private var separatedState = SeparatedTransferMetrics()
    private val stageByOp = linkedMapOf<String, String>()
    private var dnsSumMs = 0L; private var dnsCount = 0L
    private var connSumMs = 0L; private var connCount = 0L
    private var srvSumMs = 0L; private var srvCount = 0L
    private var chunkSumMs = 0L; private var chunkCount = 0L
    private var mergeSumMs = 0L; private var mergeCount = 0L
    private var verifySumMs = 0L; private var verifyCount = 0L

    @Volatile
    var activeTorrentsSnapshotProvider: (() -> List<String>)? = null
    @Volatile
    var activeUploadsSnapshotProvider: (() -> List<String>)? = null

    fun statsSnapshot(context: Context? = appContext): DiagnosticLoggerStats {
        val newest = _events.value.firstOrNull()
        val usedBytes = context?.let { getLogsFolderBytes(it) } ?: _logsFolderBytes.value
        _logsFolderBytes.value = usedBytes
        return DiagnosticLoggerStats(
            enabled = loggingEnabled,
            detailLevel = minSeverity,
            retentionLimitMb = (maxLogsDirBytes / (1024L * 1024L)).toInt().coerceAtLeast(1),
            storageUsedBytes = usedBytes,
            totalRecorded = totalRecordedCounter.get(),
            warningCount = warningCounter.get(),
            errorCount = errorCounter.get(),
            criticalCount = criticalCounter.get(),
            droppedEvents = droppedEventsCounter.get(),
            droppedDebugEvents = droppedDebugCounter.get(),
            corruptedLinesRecovered = corruptedLinesCounter.get(),
            lastEventTimestampMs = newest?.timestampMs ?: 0L,
            lastEventSummary = newest?.let { "${it.eventName.ifBlank { it.category.tag }}: ${it.message}".take(120) }.orEmpty()
        )
    }

    fun recordSeparatedBytes(
        sourceRead: Long = 0L,
        stagingWritten: Long = 0L,
        networkTransmitted: Long = 0L,
        remoteAcked: Long = 0L,
        remoteReused: Long = 0L,
        duplicateRetransmitted: Long = 0L,
        sandboxDeleted: Long = 0L,
        sourceReread: Long = 0L
    ) {
        synchronized(flowLock) {
            separatedState = separatedState.copy(
                sourceBytesRead = separatedState.sourceBytesRead + sourceRead.coerceAtLeast(0L),
                stagingBytesWritten = separatedState.stagingBytesWritten + stagingWritten.coerceAtLeast(0L),
                networkBytesTransmitted = separatedState.networkBytesTransmitted + networkTransmitted.coerceAtLeast(0L),
                remoteBytesAcked = separatedState.remoteBytesAcked + remoteAcked.coerceAtLeast(0L),
                remoteBytesReused = separatedState.remoteBytesReused + remoteReused.coerceAtLeast(0L),
                duplicateBytesRetransmitted = separatedState.duplicateBytesRetransmitted + duplicateRetransmitted.coerceAtLeast(0L),
                sandboxBytesDeleted = separatedState.sandboxBytesDeleted + sandboxDeleted.coerceAtLeast(0L),
                sourceRereadBytes = separatedState.sourceRereadBytes + sourceReread.coerceAtLeast(0L)
            )
            _separatedMetrics.value = separatedState
        }
    }

    fun getLogsDirectory(context: Context): File {
        logsDirRef?.let {
            if (it.exists() || it.mkdirs()) return it
        }
        val dir = File(
            context.applicationContext.filesDir,
            "mounts/${AirMountDatabase.DEFAULT_LOCAL_DRIVE_ID}/Torrents/.logs"
        )
        runCatching { dir.mkdirs() }
        logsDirRef = dir
        return dir
    }

    fun getTodaySessionFile(context: Context): File {
        val day = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
        return File(getLogsDirectory(context), "uk_uploader_session_$day.jsonl")
    }

    fun getSummaryFile(context: Context): File = File(getLogsDirectory(context), SUMMARY_FILE_NAME)

    fun init(context: Context) {
        val appCtx = context.applicationContext
        appContext = appCtx
        DiagnosticCorrelation.initSalt(appCtx)
        if (!initialized.compareAndSet(false, true)) return

        val dir = getLogsDirectory(appCtx)
        scope.launch {
            loadRecentEventsIntoMemory(appCtx)
            enforceRotationCap(dir)
            startBackgroundWriter(appCtx)
        }
    }

    private fun startBackgroundWriter(context: Context) {
        val pending = ArrayList<BlackBoxEvent>(64)
        scope.launch {
            var lastFlushMs = System.currentTimeMillis()
            while (true) {
                val next = writeChannel.tryReceive().getOrNull()
                if (next != null) {
                    pending.add(next)
                    val urgent = next.level == BlackBoxLevel.ERROR || next.level == BlackBoxLevel.CRASH
                    val now = System.currentTimeMillis()
                    if (urgent || pending.size >= 40 || now - lastFlushMs >= FLUSH_INTERVAL_MS) {
                        flushBatch(context, pending)
                        lastFlushMs = now
                    }
                } else {
                    val now = System.currentTimeMillis()
                    if (pending.isNotEmpty() && now - lastFlushMs >= FLUSH_INTERVAL_MS) {
                        flushBatch(context, pending)
                        lastFlushMs = now
                    }
                    delay(400L)
                }
            }
        }
    }

    private fun flushBatch(context: Context, batch: MutableList<BlackBoxEvent>) {
        if (batch.isEmpty()) return
        val copy = batch.toList()
        batch.clear()
        val hasCritical = copy.any { it.level == BlackBoxLevel.CRASH }
        synchronized(fileLock) {
            if (forceDiskFullSimulationForTests) {
                val dropped = copy.count { it.level != BlackBoxLevel.ERROR && it.level != BlackBoxLevel.CRASH }
                droppedEventsCounter.addAndGet(copy.size.toLong())
                if (dropped > 0) droppedDebugCounter.addAndGet(copy.count { it.level == BlackBoxLevel.DEBUG }.toLong())
                return
            }
            val result = runCatching {
                val dir = getLogsDirectory(context)
                dir.mkdirs()
                val sessionFile = rotateIfSingleFileTooLarge(dir, getTodaySessionFile(context))
                java.io.FileOutputStream(sessionFile, true).use { fos ->
                    val sb = StringBuilder(copy.size * 192)
                    for (ev in copy) {
                        sb.append(ev.toJsonLine()).append('\n')
                    }
                    fos.write(sb.toString().toByteArray(Charsets.UTF_8))
                    fos.flush()
                    if (hasCritical) {
                        runCatching { fos.fd.sync() }
                    }
                }
                enforceRotationCap(dir)
                _logsFolderBytes.value = dir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
            }
            if (result.isFailure) {
                droppedEventsCounter.addAndGet(copy.size.toLong())
            }
        }
    }

    internal fun rotateIfSingleFileTooLarge(dir: File, activeFile: File, maxFileBytes: Long = DiagnosticSchema.MAX_SINGLE_LOG_FILE_BYTES): File {
        if (!activeFile.exists() || activeFile.length() < maxFileBytes) return activeFile
        val base = activeFile.name.removeSuffix(".jsonl")
        var idx = 1
        while (idx <= 50) {
            val rotated = File(dir, "${base}_part${idx}.jsonl")
            if (!rotated.exists()) {
                if (activeFile.renameTo(rotated)) {
                    return activeFile
                }
                break
            }
            idx++
        }
        return activeFile
    }

    internal fun enforceRotationCap(dir: File, capBytesOverride: Long = maxLogsDirBytes) {
        runCatching {
            val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".jsonl") }
                ?.sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
                ?: return
            var totalBytes = files.sumOf { it.length() }
            if (totalBytes <= capBytesOverride) {
                _logsFolderBytes.value = totalBytes
                return
            }
            for (old in files) {
                if (totalBytes <= capBytesOverride) break
                val sz = old.length()
                if (old.delete()) {
                    totalBytes -= sz
                }
            }
            _logsFolderBytes.value = totalBytes.coerceAtLeast(0L)
        }
    }

    /**
     * Parses valid JSONL records from [file], skipping any incomplete/corrupted lines
     * (e.g., a truncated final line caused by sudden process termination).
     */
    internal fun loadEventsFromJsonlFile(file: File, maxEvents: Int = MAX_UI_EVENTS): Pair<List<BlackBoxEvent>, Int> {
        if (!file.exists()) return emptyList<BlackBoxEvent>() to 0
        var corrupted = 0
        val parsed = ArrayList<BlackBoxEvent>()
        runCatching {
            val tail = file.readLines().takeLast(maxEvents)
            for (line in tail) {
                if (line.isBlank()) continue
                val obj = runCatching { JSONObject(line) }.getOrNull()
                if (obj == null) {
                    corrupted++
                    continue
                }
                val id = obj.optLong("id", idCounter.getAndIncrement())
                val ts = obj.optLong("ts", System.currentTimeMillis())
                val lvl = runCatching { BlackBoxLevel.valueOf(obj.optString("level", "INFO")) }.getOrDefault(BlackBoxLevel.INFO)
                val cat = runCatching { BlackBoxCategory.valueOf(obj.optString("cat", "SYSTEM")) }.getOrDefault(BlackBoxCategory.SYSTEM)
                val msg = redactSecrets(obj.optString("msg", ""))
                val meta = obj.optJSONObject("meta")?.toString() ?: "{}"
                val subsystem = obj.optString("subsystem", "")
                val opId = obj.optString("op_id", "")
                val jobId = obj.optString("job_id", "")
                val fileId = obj.optString("file_id", "")
                val state = obj.optString("state", "")
                val recovery = obj.optString("recovery", "")
                val mono = obj.optLong("mono_ms", -1L)
                parsed.add(
                    BlackBoxEvent(
                        id = id,
                        timestampMs = ts,
                        level = lvl,
                        category = cat,
                        message = msg,
                        metaJson = meta,
                        subsystem = subsystem,
                        operationId = opId,
                        jobId = jobId,
                        fileId = fileId,
                        state = state,
                        recoveryStatus = recovery,
                        monotonicMs = mono,
                        schemaVersion = obj.optInt("schema_v", 1),
                        eventName = obj.optString("event", ""),
                        sequenceNumber = obj.optLong("seq", -1L),
                        operation = obj.optString("operation", ""),
                        outcome = obj.optString("outcome", ""),
                        reasonCode = obj.optString("reason_code", ""),
                        sessionId = obj.optString("session_id", ""),
                        correlationId = obj.optString("corr_id", ""),
                        transferIdHash = obj.optString("transfer_id_hash", ""),
                        torrentIdHash = obj.optString("torrent_id_hash", ""),
                        durationMs = obj.optLong("duration_ms", -1L),
                        retryAttempt = obj.optInt("retry", -1),
                        previousState = obj.optString("prev_state", ""),
                        newState = obj.optString("new_state", ""),
                        errorClass = obj.optString("error_class", "")
                    )
                )
            }
        }
        return parsed to corrupted
    }

    private fun loadRecentEventsIntoMemory(context: Context) {
        val file = getTodaySessionFile(context)
        val (parsed, corrupted) = loadEventsFromJsonlFile(file, MAX_UI_EVENTS)
        if (corrupted > 0) corruptedLinesCounter.addAndGet(corrupted.toLong())
        val maxId = parsed.maxOfOrNull { it.id } ?: 0L
        if (maxId >= idCounter.get()) idCounter.set(maxId + 1L)
        if (parsed.isNotEmpty()) {
            _events.value = parsed.asReversed()
        }
    }

    /**
     * Strips passwords, auth tokens, cookies, ndus/BDUSS/stoken/jsToken/bdstoken, Bearer/Basic headers,
     * URL query strings, content:// document URIs, local filesystem paths, peer IPs, full SHA-256 hashes,
     * magnet tokens, JSON secret fields, and raw uploadid/signature values.
     */
    fun redactSecrets(raw: String): String = DiagnosticRedactor.redact(raw)

    fun shortOpId(prefix: String, key: String): String {
        val hash = Integer.toHexString(key.hashCode()).padStart(8, '0').takeLast(6)
        return "${prefix}_$hash"
    }

    private fun safeMonotonicMs(): Long = DiagnosticCorrelation.safeElapsedRealtimeMs()

    fun flushNowForTests(context: Context) {
        val batch = ArrayList<BlackBoxEvent>()
        while (true) {
            val ev = writeChannel.tryReceive().getOrNull() ?: break
            batch.add(ev)
        }
        flushBatch(context, batch)
    }

    fun writeEventDirectSync(context: Context, event: BlackBoxEvent) {
        flushBatch(context, mutableListOf(event))
    }

    /**
     * Structured v2 event logger supporting correlation IDs, salted hashed identifiers,
     * outcomes, reason codes, state transitions, duration, retry counts, and allowlisted metadata.
     */
    fun logStructured(
        eventName: String,
        severity: DiagnosticSeverity,
        category: BlackBoxCategory,
        component: String,
        message: String,
        operation: String = "",
        outcome: DiagnosticOutcome? = null,
        reasonCode: String = "",
        correlationId: String = "",
        transferIdRaw: String = "",
        torrentIdRaw: String = "",
        durationMs: Long = -1L,
        retryAttempt: Int = -1,
        previousState: String = "",
        newState: String = "",
        errorClass: String = "",
        meta: Map<String, Any?> = emptyMap(),
        operationId: String = "",
        jobId: String = "",
        fileId: String = "",
        recoveryStatus: String = ""
    ) {
        logInternal(
            level = severity.toBlackBoxLevel(),
            category = category,
            message = message,
            meta = meta,
            subsystem = component,
            operationId = operationId.ifBlank { correlationId },
            jobId = jobId,
            fileId = fileId,
            state = newState.ifBlank { "" },
            recoveryStatus = recoveryStatus,
            eventName = eventName,
            operation = operation,
            outcome = outcome?.tag.orEmpty(),
            reasonCode = reasonCode,
            correlationId = correlationId,
            transferIdHash = if (transferIdRaw.isNotBlank()) DiagnosticCorrelation.hashId("tr", transferIdRaw) else "",
            torrentIdHash = if (torrentIdRaw.isNotBlank()) DiagnosticCorrelation.hashId("tor", torrentIdRaw) else "",
            durationMs = durationMs,
            retryAttempt = retryAttempt,
            previousState = previousState,
            newState = newState,
            errorClass = errorClass
        )
    }

    /**
     * Records a state transition ONLY if [previousState] != [newState].
     */
    fun recordStateTransition(
        eventName: String,
        category: BlackBoxCategory,
        component: String,
        previousState: String,
        newState: String,
        reasonCode: String = "",
        correlationId: String = "",
        transferIdRaw: String = "",
        torrentIdRaw: String = "",
        severity: DiagnosticSeverity = DiagnosticSeverity.INFO,
        meta: Map<String, Any?> = emptyMap()
    ): Boolean {
        if (previousState == newState) return false
        logStructured(
            eventName = eventName,
            severity = severity,
            category = category,
            component = component,
            message = "$previousState -> $newState" + if (reasonCode.isNotBlank()) " ($reasonCode)" else "",
            outcome = DiagnosticOutcome.UPDATED,
            reasonCode = reasonCode,
            correlationId = correlationId,
            transferIdRaw = transferIdRaw,
            torrentIdRaw = torrentIdRaw,
            previousState = previousState,
            newState = newState,
            meta = meta
        )
        return true
    }

    fun log(
        level: BlackBoxLevel,
        category: BlackBoxCategory,
        message: String,
        meta: Map<String, Any?> = emptyMap(),
        subsystem: String = "",
        operationId: String = "",
        jobId: String = "",
        fileId: String = "",
        state: String = "",
        recoveryStatus: String = ""
    ) {
        logInternal(
            level = level,
            category = category,
            message = message,
            meta = meta,
            subsystem = subsystem,
            operationId = operationId,
            jobId = jobId,
            fileId = fileId,
            state = state,
            recoveryStatus = recoveryStatus
        )
    }

    private fun logInternal(
        level: BlackBoxLevel,
        category: BlackBoxCategory,
        message: String,
        meta: Map<String, Any?>,
        subsystem: String,
        operationId: String,
        jobId: String,
        fileId: String,
        state: String,
        recoveryStatus: String,
        eventName: String = "",
        operation: String = "",
        outcome: String = "",
        reasonCode: String = "",
        correlationId: String = "",
        transferIdHash: String = "",
        torrentIdHash: String = "",
        durationMs: Long = -1L,
        retryAttempt: Int = -1,
        previousState: String = "",
        newState: String = "",
        errorClass: String = ""
    ) {
        val sev = DiagnosticSeverity.fromBlackBoxLevel(level)
        // Always retain CRITICAL/CRASH even if user lowers detail level; respect enabled flag otherwise
        if (!loggingEnabled && sev != DiagnosticSeverity.CRITICAL) return
        if (sev.priority < minSeverity.priority && sev != DiagnosticSeverity.CRITICAL) return

        // Configurable DEBUG sampling to prevent repetitive noise on constrained devices
        if (sev == DiagnosticSeverity.DEBUG && debugSampleEveryN > 1) {
            val n = debugSampleCounter.getAndIncrement()
            if (n % debugSampleEveryN.toLong() != 0L) {
                droppedDebugCounter.incrementAndGet()
                droppedEventsCounter.incrementAndGet()
                return
            }
        }

        val cleanMsg = redactSecrets(message.replace('\r', ' ').replace('\n', ' ').trim()).take(480)
        if (cleanMsg.isEmpty()) return

        val resolvedSub = subsystem.ifBlank { category.tag }
        val nowWall = System.currentTimeMillis()
        val nowMono = safeMonotonicMs()

        // Duplicate suppression for rapid identical INFO/DEBUG events (never drops WARN/ERROR/CRITICAL or state transitions)
        if ((level == BlackBoxLevel.INFO || level == BlackBoxLevel.DEBUG) && state.isBlank() && previousState.isBlank()) {
            val dedupKey = "${category.tag}|$resolvedSub|$eventName|$operationId|$cleanMsg"
            synchronized(dedupLock) {
                val lastTs = recentDedupKeys[dedupKey]
                if (lastTs != null && (nowWall - lastTs) in 0L..DUPLICATE_WINDOW_MS) {
                    return
                }
                if (recentDedupKeys.size > 128) {
                    recentDedupKeys.entries.removeAll { (nowWall - it.value) > DUPLICATE_WINDOW_MS * 2L }
                }
                recentDedupKeys[dedupKey] = nowWall
            }
        }

        val metaJson = if (meta.isEmpty()) "{}" else runCatching {
            DiagnosticRedactor.sanitizeMetadata(meta).toString()
        }.getOrDefault("{}")

        val ev = BlackBoxEvent(
            id = idCounter.getAndIncrement(),
            timestampMs = nowWall,
            level = level,
            category = category,
            message = cleanMsg,
            metaJson = metaJson,
            subsystem = resolvedSub,
            operationId = operationId,
            jobId = jobId,
            fileId = fileId,
            state = state,
            recoveryStatus = recoveryStatus,
            monotonicMs = nowMono,
            schemaVersion = DiagnosticSchema.EVENT_SCHEMA_VERSION,
            eventName = eventName.ifBlank { meta["op"]?.toString().orEmpty() },
            sequenceNumber = DiagnosticCorrelation.nextSequenceNumber(),
            operation = operation,
            outcome = outcome,
            reasonCode = reasonCode,
            sessionId = DiagnosticCorrelation.processSessionId,
            correlationId = correlationId,
            transferIdHash = transferIdHash,
            torrentIdHash = torrentIdHash,
            durationMs = durationMs,
            retryAttempt = retryAttempt,
            previousState = previousState,
            newState = newState,
            errorClass = errorClass
        )

        totalRecordedCounter.incrementAndGet()
        when (sev) {
            DiagnosticSeverity.WARN -> warningCounter.incrementAndGet()
            DiagnosticSeverity.ERROR -> errorCounter.incrementAndGet()
            DiagnosticSeverity.CRITICAL -> criticalCounter.incrementAndGet()
            else -> {}
        }

        synchronized(this) {
            val cur = _events.value
            val next = ArrayList<BlackBoxEvent>(minOf(cur.size + 1, MAX_UI_EVENTS))
            next.add(ev)
            val keep = minOf(cur.size, MAX_UI_EVENTS - 1)
            for (i in 0 until keep) next.add(cur[i])
            _events.value = next
        }

        if (level == BlackBoxLevel.ERROR || level == BlackBoxLevel.CRASH) {
            synchronized(flowLock) {
                flowState = flowState.copy(errorCount = flowState.errorCount + 1L, updatedAtMs = nowWall)
                _liveDataFlow.value = flowState
            }
        }

        val sent = writeChannel.trySend(ev)
        if (sent.isFailure) {
            if (sev == DiagnosticSeverity.CRITICAL) {
                appContext?.let { ctx -> writeEventDirectSync(ctx, ev) }
            } else {
                droppedEventsCounter.incrementAndGet()
                if (sev == DiagnosticSeverity.DEBUG) droppedDebugCounter.incrementAndGet()
            }
        }
    }

    fun recordDataFlow(
        stage: DataFlowStage,
        subsystem: String,
        operationId: String,
        detail: String,
        jobId: String = "",
        fileId: String = "",
        bytesDelta: Long = 0L,
        durationMs: Long = -1L,
        recoveryStatus: String = ""
    ) {
        synchronized(flowLock) {
            val opKey = operationId.ifBlank { fileId.ifBlank { subsystem } }
            stageByOp[opKey] = stage.label
            while (stageByOp.size > 32) {
                val first = stageByOp.keys.firstOrNull() ?: break
                stageByOp.remove(first)
            }
            var s = flowState.copy(
                updatedAtMs = System.currentTimeMillis(),
                lastStageByOp = HashMap(stageByOp)
            )
            when (stage) {
                DataFlowStage.PIECE_DOWNLOAD -> if (bytesDelta > 0L) s = s.copy(torrentBytesReceived = s.torrentBytesReceived + bytesDelta)
                DataFlowStage.DISK_WRITE -> if (bytesDelta > 0L) s = s.copy(torrentBytesWritten = s.torrentBytesWritten + bytesDelta)
                DataFlowStage.STORAGE_READ -> if (bytesDelta > 0L) {
                    s = s.copy(uploadBytesRead = s.uploadBytesRead + bytesDelta)
                    separatedState = separatedState.copy(sourceBytesRead = separatedState.sourceBytesRead + bytesDelta)
                }
                DataFlowStage.NET_TRANSMIT -> if (bytesDelta > 0L) {
                    s = s.copy(uploadBytesTransmitted = s.uploadBytesTransmitted + bytesDelta)
                    separatedState = separatedState.copy(networkBytesTransmitted = separatedState.networkBytesTransmitted + bytesDelta)
                }
                DataFlowStage.SERVER_ACK -> {
                    if (bytesDelta > 0L) {
                        s = s.copy(uploadBytesAcked = s.uploadBytesAcked + bytesDelta)
                        separatedState = separatedState.copy(remoteBytesAcked = separatedState.remoteBytesAcked + bytesDelta)
                    }
                    if (durationMs >= 0L) {
                        srvSumMs += durationMs; srvCount++
                        s = s.copy(serverRespAvgMs = srvSumMs / srvCount)
                    }
                }
                DataFlowStage.LOCAL_CLEANUP -> if (bytesDelta > 0L) {
                    separatedState = separatedState.copy(sandboxBytesDeleted = separatedState.sandboxBytesDeleted + bytesDelta)
                }
                DataFlowStage.MERGE_CREATE -> if (durationMs >= 0L) {
                    mergeSumMs += durationMs; mergeCount++
                    s = s.copy(mergeAvgMs = mergeSumMs / mergeCount)
                }
                DataFlowStage.REMOTE_VERIFY -> if (durationMs >= 0L) {
                    verifySumMs += durationMs; verifyCount++
                    s = s.copy(verifyAvgMs = verifySumMs / verifyCount)
                }
                DataFlowStage.UPLOAD_COMPLETE -> {
                    // Only server-verified bytes ever increment uploadBytesConfirmed!
                    if (bytesDelta > 0L) s = s.copy(uploadBytesConfirmed = s.uploadBytesConfirmed + bytesDelta)
                }
                else -> {}
            }
            flowState = s
            _liveDataFlow.value = s
            _separatedMetrics.value = separatedState
        }
        val meta = HashMap<String, Any?>(5)
        meta["op"] = "DATA_FLOW_${stage.name}"
        meta["stage"] = stage.name
        if (bytesDelta > 0L) meta["bytes"] = bytesDelta
        if (durationMs >= 0L) meta["duration_ms"] = durationMs
        val cat = when (stage) {
            DataFlowStage.TORRENT_ADDED, DataFlowStage.METADATA_READY, DataFlowStage.PEER_DISCOVERY,
            DataFlowStage.PIECE_DOWNLOAD, DataFlowStage.DOWNLOAD_COMPLETE -> BlackBoxCategory.TORRENT_STATE
            DataFlowStage.DISK_WRITE, DataFlowStage.PIECE_VERIFY, DataFlowStage.STORAGE_READ,
            DataFlowStage.LOCAL_CLEANUP, DataFlowStage.UPLOAD_QUEUED -> BlackBoxCategory.FILE_OP
            else -> BlackBoxCategory.CLOUD_API
        }
        log(
            level = BlackBoxLevel.INFO,
            category = cat,
            message = "${stage.label}: $detail",
            meta = meta,
            subsystem = subsystem,
            operationId = operationId,
            jobId = jobId,
            fileId = fileId,
            state = stage.name,
            recoveryStatus = recoveryStatus
        )
    }

    fun recordNetworkTiming(dnsMs: Long = -1L, connectMs: Long = -1L, chunkMs: Long = -1L, retryDelta: Long = 0L, retransmitBytes: Long = 0L) {
        synchronized(flowLock) {
            var s = flowState.copy(updatedAtMs = System.currentTimeMillis())
            if (dnsMs >= 0L) { dnsSumMs += dnsMs; dnsCount++; s = s.copy(dnsAvgMs = dnsSumMs / dnsCount) }
            if (connectMs >= 0L) { connSumMs += connectMs; connCount++; s = s.copy(connectAvgMs = connSumMs / connCount) }
            if (chunkMs >= 0L) { chunkSumMs += chunkMs; chunkCount++; s = s.copy(chunkAvgMs = chunkSumMs / chunkCount) }
            if (retryDelta > 0L) s = s.copy(retryCount = s.retryCount + retryDelta)
            if (retransmitBytes > 0L) {
                s = s.copy(retransmittedBytes = s.retransmittedBytes + retransmitBytes)
                separatedState = separatedState.copy(
                    duplicateBytesRetransmitted = separatedState.duplicateBytesRetransmitted + retransmitBytes
                )
                _separatedMetrics.value = separatedState
            }
            flowState = s
            _liveDataFlow.value = s
        }
    }

    fun updateLiveFlowRates(
        downloadBps: Long = -1L,
        uploadBps: Long = -1L,
        activePeers: Int = -1,
        activeDownloadWorkers: Int = -1,
        activeUploadSlots: Int = -1,
        pendingUploadJobs: Int = -1,
        diskReadBps: Long = -1L,
        diskWriteBps: Long = -1L,
        availableStorageBytes: Long = -1L
    ) {
        synchronized(flowLock) {
            var s = flowState.copy(updatedAtMs = System.currentTimeMillis())
            if (downloadBps >= 0L) s = s.copy(downloadBps = downloadBps)
            if (uploadBps >= 0L) s = s.copy(uploadBps = uploadBps)
            if (activePeers >= 0) s = s.copy(activePeers = activePeers)
            if (activeDownloadWorkers >= 0) s = s.copy(activeDownloadWorkers = activeDownloadWorkers)
            if (activeUploadSlots >= 0) s = s.copy(activeUploadSlots = activeUploadSlots)
            if (pendingUploadJobs >= 0) s = s.copy(pendingUploadJobs = pendingUploadJobs)
            if (diskReadBps >= 0L) s = s.copy(diskReadBps = diskReadBps)
            if (diskWriteBps >= 0L) s = s.copy(diskWriteBps = diskWriteBps)
            if (availableStorageBytes >= 0L) s = s.copy(availableStorageBytes = availableStorageBytes)
            flowState = s
            _liveDataFlow.value = s
        }
    }

    fun logInterruption(
        category: InterruptionCategory,
        subsystem: String,
        operationId: String,
        fileId: String = "",
        previousState: String = "",
        newState: String = "",
        measuredConditions: String = "",
        rootCause: String = "",
        isInferredCause: Boolean = false,
        recoveryAction: String = "",
        recoveryResult: String = "",
        durationMs: Long = 0L,
        dataAffectedBytes: Long = 0L
    ) {
        val now = System.currentTimeMillis()
        val rec = InterruptionRecord(
            id = interruptionIdCounter.getAndIncrement(),
            timestampMs = now,
            category = category,
            subsystem = subsystem,
            operationId = operationId,
            fileId = fileId,
            previousState = previousState,
            newState = newState,
            measuredConditions = redactSecrets(measuredConditions),
            rootCause = redactSecrets(rootCause),
            isInferredCause = isInferredCause,
            recoveryAction = recoveryAction,
            recoveryResult = recoveryResult,
            durationMs = durationMs.coerceAtLeast(0L),
            dataAffectedBytes = dataAffectedBytes.coerceAtLeast(0L)
        )
        val cur = _interruptions.value
        val next = ArrayList<InterruptionRecord>(minOf(cur.size + 1, MAX_INTERRUPTIONS))
        next.add(rec)
        val keep = minOf(cur.size, MAX_INTERRUPTIONS - 1)
        for (i in 0 until keep) next.add(cur[i])
        _interruptions.value = next

        val lvl = when (category) {
            InterruptionCategory.ACTUAL_INTERRUPTION,
            InterruptionCategory.NETWORK_DISCONNECTION,
            InterruptionCategory.BACKGROUND_RESTRICTION -> BlackBoxLevel.ERROR
            else -> BlackBoxLevel.WARN
        }
        val tag = if (isInferredCause) "inferred" else "measured"
        log(
            level = lvl,
            category = BlackBoxCategory.SYSTEM,
            message = "[${category.label}] $previousState->$newState cause($tag)=${rec.rootCause} dur=${rec.durationMs}ms action=$recoveryAction result=$recoveryResult",
            meta = mapOf(
                "op" to "INTERRUPTION",
                "interruption_cat" to category.name,
                "prev_state" to previousState,
                "new_state" to newState,
                "conditions" to rec.measuredConditions,
                "root_cause" to rec.rootCause,
                "cause_inferred" to isInferredCause,
                "recovery_action" to recoveryAction,
                "recovery_result" to recoveryResult,
                "duration_ms" to rec.durationMs,
                "affected_bytes" to rec.dataAffectedBytes
            ),
            subsystem = "INTERRUPTION/$subsystem",
            operationId = operationId,
            fileId = fileId,
            state = newState,
            recoveryStatus = recoveryResult
        )
    }

    fun saveBaselineSnapshot() {
        val snap = _liveDataFlow.value
        _baseline.value = BaselineSnapshot(
            capturedAtMs = System.currentTimeMillis(),
            downloadBps = snap.downloadBps,
            uploadBps = snap.uploadBps,
            dnsAvgMs = snap.dnsAvgMs,
            connectAvgMs = snap.connectAvgMs,
            serverRespAvgMs = snap.serverRespAvgMs,
            chunkAvgMs = snap.chunkAvgMs,
            mergeAvgMs = snap.mergeAvgMs,
            retryCount = snap.retryCount,
            errorCount = snap.errorCount,
            interruptionCount = _interruptions.value.size
        )
    }

    fun resetDataFlowForTest() {
        synchronized(flowLock) {
            flowState = DataFlowSnapshot()
            separatedState = SeparatedTransferMetrics()
            stageByOp.clear()
            dnsSumMs = 0L; dnsCount = 0L
            connSumMs = 0L; connCount = 0L
            srvSumMs = 0L; srvCount = 0L
            chunkSumMs = 0L; chunkCount = 0L
            mergeSumMs = 0L; mergeCount = 0L
            verifySumMs = 0L; verifyCount = 0L
            _liveDataFlow.value = flowState
            _separatedMetrics.value = separatedState
        }
        synchronized(dedupLock) { recentDedupKeys.clear() }
        loggingEnabled = true
        minSeverity = DiagnosticSeverity.DEBUG
        debugSampleEveryN = 1
        forceDiskFullSimulationForTests = false
        totalRecordedCounter.set(0L)
        warningCounter.set(0L)
        errorCounter.set(0L)
        criticalCounter.set(0L)
        droppedEventsCounter.set(0L)
        droppedDebugCounter.set(0L)
        corruptedLinesCounter.set(0L)
        _events.value = emptyList()
        _interruptions.value = emptyList()
        _baseline.value = null
    }

    fun logTorrentState(torrentName: String, state: String, detail: String = "", meta: Map<String, Any?> = emptyMap()) {
        val m = HashMap<String, Any?>(meta)
        m["torrent"] = torrentName
        m["state"] = state
        val msg = if (detail.isNotBlank()) "[$state] $torrentName — $detail" else "[$state] $torrentName"
        val lvl = if (state.contains("STALL", true) || state.contains("DROP", true)) BlackBoxLevel.WARN
        else if (state.contains("ERROR", true)) BlackBoxLevel.ERROR else BlackBoxLevel.INFO
        log(lvl, BlackBoxCategory.TORRENT_STATE, msg, m)
    }

    fun logSpeedSample(
        dlBps: Long,
        ulBps: Long,
        activePeers: Int,
        connectedSeeds: Int,
        dhtNodes: Int,
        queuePos: Int,
        torrentName: String = "",
        overheadBps: Long = 0L
    ) {
        val dlKb = String.format(Locale.US, "%.1f", dlBps / 1024.0)
        val ulKb = String.format(Locale.US, "%.1f", ulBps / 1024.0)
        val msg = "DL=${dlKb} KB/s UL=${ulKb} KB/s peers=$activePeers seeds=$connectedSeeds dht=$dhtNodes q=$queuePos" +
            if (torrentName.isNotBlank()) " | $torrentName" else ""
        log(
            BlackBoxLevel.INFO,
            BlackBoxCategory.SPEED_LOG,
            msg,
            mapOf(
                "dl_bps" to dlBps,
                "ul_bps" to ulBps,
                "overhead_bps" to overheadBps,
                "peers" to activePeers,
                "seeds" to connectedSeeds,
                "dht" to dhtNodes,
                "queue" to queuePos,
                "torrent" to torrentName
            )
        )
    }

    fun logCloudApi(
        operation: String,
        path: String,
        httpStatus: Int,
        latencyMs: Long,
        errno: Int? = null,
        chunkIndex: Int? = null,
        offsetBytes: Long? = null,
        chunkSizeBytes: Int? = null,
        detail: String = "",
        operationId: String = "",
        errorClass: String = "",
        retryAttempt: Int? = null,
        extraMeta: Map<String, Any?> = emptyMap(),
        level: BlackBoxLevel? = null
    ) {
        val isErr = (errno != null && errno != 0) || httpStatus >= 400 ||
            detail.contains("timeout", true) || detail.contains("stall", true) || errorClass.isNotBlank()
        val lvl = level ?: when {
            httpStatus >= 500 || detail.contains("timeout", true) -> BlackBoxLevel.ERROR
            errno == 31355 -> BlackBoxLevel.WARN
            isErr -> BlackBoxLevel.WARN
            else -> BlackBoxLevel.INFO
        }
        val msg = buildString {
            append(operation)
            if (chunkIndex != null) append(" chunk=#").append(chunkIndex)
            if (offsetBytes != null) append(" off=").append(offsetBytes)
            append(" http=").append(httpStatus)
            append(" lat=").append(latencyMs).append("ms")
            if (errno != null) append(" errno=").append(errno)
            if (retryAttempt != null) append(" retry=").append(retryAttempt)
            if (errorClass.isNotBlank()) append(" err=").append(errorClass)
            if (detail.isNotBlank()) append(" | ").append(detail)
            if (path.isNotBlank()) append(" -> ").append(path.takeLast(80))
        }
        val meta = HashMap<String, Any?>(extraMeta.size + 12)
        meta["op"] = operation
        meta["path"] = path
        meta["http"] = httpStatus
        meta["latency_ms"] = latencyMs
        meta["errno"] = errno
        meta["chunk_index"] = chunkIndex
        meta["offset"] = offsetBytes
        meta["chunk_bytes"] = chunkSizeBytes
        meta["detail"] = detail
        if (errorClass.isNotBlank()) meta["error_class"] = errorClass
        if (retryAttempt != null) meta["retry"] = retryAttempt
        extraMeta.forEach { (k, v) -> if (v != null) meta[k] = v }

        log(
            level = lvl,
            category = BlackBoxCategory.CLOUD_API,
            message = msg,
            meta = meta,
            subsystem = "TERABOX_UPLOAD",
            operationId = operationId
        )
    }

    fun logConcurrencyChange(
        previousEffective: Int,
        newEffective: Int,
        configuredMax: Int,
        reason: String,
        detail: String = "",
        extraMeta: Map<String, Any?> = emptyMap()
    ) {
        val lvl = if (newEffective < previousEffective) BlackBoxLevel.WARN else BlackBoxLevel.INFO
        val meta = HashMap<String, Any?>(extraMeta.size + 6)
        meta["op"] = "CONCURRENCY_CHANGE"
        meta["prev_eff"] = previousEffective
        meta["new_eff"] = newEffective
        meta["configured_max"] = configuredMax
        meta["throttle_reason"] = reason
        if (detail.isNotBlank()) meta["detail"] = detail
        extraMeta.forEach { (k, v) -> if (v != null) meta[k] = v }
        log(
            level = lvl,
            category = BlackBoxCategory.SYSTEM,
            message = "Upload concurrency $previousEffective -> $newEffective (cfg=$configuredMax) reason=$reason" +
                if (detail.isNotBlank()) " | $detail" else "",
            meta = meta,
            subsystem = "UPLOAD_SCHEDULER"
        )
    }

    fun logWorkerQueueWait(
        fileName: String,
        waitMs: Long,
        activeSlots: Int,
        effectiveMax: Int,
        operationId: String = ""
    ) {
        val clampedWait = waitMs.coerceAtLeast(0L)
        log(
            level = if (clampedWait >= 30_000L) BlackBoxLevel.WARN else BlackBoxLevel.INFO,
            category = BlackBoxCategory.FILE_OP,
            message = "Worker started $fileName after queueWait=${clampedWait}ms slots=$activeSlots/$effectiveMax",
            meta = mapOf(
                "op" to "WORKER_QUEUE_WAIT",
                "queue_wait_ms" to clampedWait,
                "active_slots" to activeSlots,
                "effective_max" to effectiveMax
            ),
            subsystem = "WORK_QUEUE",
            operationId = operationId
        )
    }

    fun logProcessRestart(reason: String, description: String = "", importance: Int = -1, pssKb: Long = -1L) {
        log(
            level = if (reason.contains("LOW_MEMORY", true) || reason.contains("CRASH", true) || reason.contains("ANR", true)) BlackBoxLevel.WARN else BlackBoxLevel.INFO,
            category = BlackBoxCategory.SYSTEM,
            message = "Previous process exit: $reason" + if (description.isNotBlank()) " | $description" else "",
            meta = mapOf(
                "op" to "PROCESS_EXIT_REASON",
                "exit_reason" to reason,
                "detail" to description,
                "importance" to importance,
                "pss_mb" to if (pssKb > 0L) pssKb / 1024L else -1L
            ),
            subsystem = "PROCESS_LIFECYCLE"
        )
    }

    fun logFileOp(operation: String, path: String, detail: String = "", warn: Boolean = false, operationId: String = "") {
        log(
            level = if (warn) BlackBoxLevel.WARN else BlackBoxLevel.INFO,
            category = BlackBoxCategory.FILE_OP,
            message = "$operation: $path" + if (detail.isNotBlank()) " ($detail)" else "",
            meta = mapOf("op" to operation, "path" to path, "detail" to detail),
            subsystem = "STORAGE",
            operationId = operationId
        )
    }

    fun logSystemHealth(
        message: String,
        availRamMb: Long,
        heapUsedMb: Long,
        batteryPct: Int = -1,
        charging: Boolean = false,
        thermalStatus: Int = -1,
        trimLevel: Int = -1,
        networkState: String = "",
        powerSave: Boolean = false,
        dozeIdle: Boolean = false,
        level: BlackBoxLevel = BlackBoxLevel.INFO,
        extraMeta: Map<String, Any?> = emptyMap()
    ) {
        val meta = HashMap<String, Any?>(extraMeta.size + 10)
        meta["avail_ram_mb"] = availRamMb
        meta["heap_mb"] = heapUsedMb
        meta["battery_pct"] = batteryPct
        meta["charging"] = charging
        meta["thermal"] = thermalStatus
        meta["trim_level"] = trimLevel
        meta["network"] = networkState
        meta["power_save"] = powerSave
        meta["doze_idle"] = dozeIdle
        extraMeta.forEach { (k, v) -> if (v != null) meta[k] = v }
        log(
            level = level,
            category = BlackBoxCategory.SYSTEM,
            message = message,
            meta = meta,
            subsystem = "TELEMETRY"
        )
    }

    fun logUiError(source: String, throwable: Throwable, extra: String = "") {
        val msg = "$source: ${throwable::class.java.simpleName}: ${throwable.message ?: "no message"}" +
            if (extra.isNotBlank()) " | $extra" else ""
        log(
            BlackBoxLevel.ERROR,
            BlackBoxCategory.UI_ERROR,
            msg,
            mapOf(
                "source" to source,
                "exception" to throwable::class.java.name,
                "stack" to stackTraceOf(throwable, 1500)
            )
        )
    }

    /**
     * Synchronous crash writer called from Thread.setDefaultUncaughtExceptionHandler
     * right before the process terminates.
     */
    fun logCrashSync(context: Context, threadName: String, throwable: Throwable) {
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mi)
            val freeRamMb = mi.availMem / (1024L * 1024L)
            val activeTorrents = runCatching { activeTorrentsSnapshotProvider?.invoke() }.getOrNull().orEmpty()
            val activeUploads = runCatching { activeUploadsSnapshotProvider?.invoke() }.getOrNull().orEmpty()
            val stack = stackTraceOf(throwable, 6000)

            val ev = BlackBoxEvent(
                id = idCounter.getAndIncrement(),
                timestampMs = System.currentTimeMillis(),
                level = BlackBoxLevel.CRASH,
                category = BlackBoxCategory.CRASH,
                message = redactSecrets("UNCAUGHT [$threadName] ${throwable::class.java.simpleName}: ${throwable.message ?: "no message"} | freeRAM=${freeRamMb}MB"),
                metaJson = JSONObject().apply {
                    put("thread", threadName)
                    put("free_ram_mb", freeRamMb)
                    put("active_torrents", redactSecrets(activeTorrents.joinToString("; ")))
                    put("active_uploads", redactSecrets(activeUploads.joinToString("; ")))
                    put("stack", redactSecrets(stack))
                }.toString()
            )
            synchronized(fileLock) {
                val file = getTodaySessionFile(context)
                file.parentFile?.mkdirs()
                BufferedWriter(FileWriter(file, true)).use { w ->
                    w.write(ev.toJsonLine())
                    w.newLine()
                    w.flush()
                }
            }
        }
    }

    fun getLogsFolderBytes(context: Context): Long {
        val dir = getLogsDirectory(context)
        return dir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
    }

    fun getAllSessionFiles(context: Context): List<File> {
        return getLogsDirectory(context)
            .listFiles { f -> f.isFile && f.name.endsWith(".jsonl") }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }

    fun clearAllLogs(context: Context) {
        synchronized(fileLock) {
            _events.value = emptyList()
            totalRecordedCounter.set(0L)
            warningCounter.set(0L)
            errorCounter.set(0L)
            criticalCounter.set(0L)
            droppedEventsCounter.set(0L)
            droppedDebugCounter.set(0L)
            corruptedLinesCounter.set(0L)
            runCatching {
                getLogsDirectory(context).listFiles()?.forEach { it.delete() }
            }
            _logsFolderBytes.value = 0L
        }
    }

    fun writeSummaryFile(context: Context, summaryText: String): File {
        val f = getSummaryFile(context)
        val safeText = redactSecrets(summaryText)
        synchronized(fileLock) {
            runCatching {
                f.parentFile?.mkdirs()
                f.writeText(safeText)
            }
        }
        return f
    }

    fun exportDiagnosticReportIntent(context: Context, summaryFile: File): Intent? {
        return runCatching {
            val uris = ArrayList<android.net.Uri>()
            if (summaryFile.exists()) {
                uris.add(FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", summaryFile))
            }
            val session = getTodaySessionFile(context)
            if (session.exists()) {
                uris.add(FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", session))
            }
            if (uris.isEmpty()) return null
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "text/plain"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                putExtra(Intent.EXTRA_SUBJECT, "Water Drive Live — Full Diagnostic Report")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }.getOrNull()
    }

    private fun stackTraceOf(t: Throwable, maxChars: Int): String {
        val sw = StringWriter()
        t.printStackTrace(PrintWriter(sw))
        return sw.toString().take(maxChars)
    }
}
