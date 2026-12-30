package com.example.protocol

import com.example.diagnostics.BlackBoxCategory
import com.example.diagnostics.BlackBoxLevel
import com.example.diagnostics.BlackBoxLogger
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

/**
 * Result of preflighting a SAF document's random-access capability and persistent staging
 * capacity BEFORE creating a remote upload session or entering a sequential reread loop.
 */
sealed class StagingPreflightResult {
    /** Source supports true random access (O(1) seek) — no staging copy required. */
    object SeekableNoStagingNeeded : StagingPreflightResult()

    /** A verified, finalized `.stage` file already exists (never a `.stage.part`). */
    data class ExistingStageReady(val stagedFile: File) : StagingPreflightResult()

    /** Non-seekable source needs staging and storage + budget capacity are currently available. */
    data class StagingCanProceed(
        val requiredBytes: Long,
        val availableFreeBytes: Long,
        val budgetBytes: Long,
        val usedBytes: Long,
        val reservedBytes: Long
    ) : StagingPreflightResult()

    /** Non-seekable source cannot be safely staged within the configured budget or free-space reserve. */
    data class InsufficientStagingCapacity(
        val requiredBytes: Long,
        val availableFreeBytes: Long,
        val budgetBytes: Long,
        val usedBytes: Long,
        val reservedBytes: Long,
        val reason: String
    ) : StagingPreflightResult()

    /** SAF permission was revoked or document metadata could not be accessed. */
    data class SourceAccessUnavailable(val reason: String) : StagingPreflightResult()
}

/**
 * Read-only snapshot of live persistent SAF staging capacity (strictly independent of the
 * 2 GiB+ Torrent Sandbox limit).
 */
data class StagingCapacitySnapshot(
    val usageBytes: Long = 0L,
    val reservedBytes: Long = 0L,
    val unwrittenReservedBytes: Long = 0L,
    val peakReservedBytes: Long = 0L,
    val budgetBytes: Long = NonSeekableSafStager.DEFAULT_MAX_TOTAL_STAGING_BYTES,
    val availableFreeBytes: Long = 0L,
    val reserveBytes: Long = NonSeekableSafStager.MIN_STAGING_FREE_RESERVE_BYTES,
    val activeStageCount: Int = 0
)

/**
 * Per-transfer skip/staging progress record used to detect repeated sequential-reread executions
 * that burn the entire WorkManager budget without uploading another chunk or advancing forward.
 */
data class SkipProgressSnapshot(
    val lastOffsetReached: Long = 0L,
    val totalRereadBytes: Long = 0L,
    val lastSkipDurationMs: Long = 0L,
    val stalledSkipRuns: Int = 0,
    val fullBudgetSkipRuns: Int = 0,
    val totalNoProgressYields: Int = 0,
    val lastAbortDuringStaging: Boolean = false
)

/**
 * Progress-aware retry guard preventing infinite `Result.retry()` loops when a non-seekable
 * SAF provider repeatedly stalls at effectively the same source offset or burns full WorkManager
 * execution budgets without uploading another chunk.
 *
 * Optionally persists snapshots atomically to `filesDir/skip_progress_guard.json` so stall
 * detection survives Android process deaths between retries.
 */
object SkipProgressGuard {
    const val MAX_NO_PROGRESS_SKIP_RETRIES = 2

    /** Minimum forward offset advance (4 MiB = 1 chunk) required to count as meaningful progress. */
    const val MIN_MEANINGFUL_PROGRESS_BYTES = 4L * 1024L * 1024L

    /** Runs spending >= 7 min skipping/staging without uploading a chunk count as full-budget runs. */
    const val FULL_BUDGET_DURATION_MS = 7L * 60L * 1000L

    private const val PERSIST_FILE_NAME = "skip_progress_guard.json"

    // User-facing status strings for SAF staging & progress protection
    const val STATUS_PREPARING_SOURCE = "Preparing resumable source"
    const val STATUS_STAGING_SOURCE = "Staging non-seekable SAF file"
    const val STATUS_WAITING_STAGING = "Waiting for staging storage"
    const val STATUS_WAITING_SOURCE_ACCESS = "Waiting for source access"
    const val STATUS_PAUSED_STAGING = "Upload paused — insufficient staging storage"

    fun resumingChunkStatus(partSeq: Int, totalChunks: Int): String =
        "Resuming from verified chunk $partSeq/$totalChunks"

    fun formatStorageMb(bytes: Long): String {
        val clamped = bytes.coerceAtLeast(0L)
        return if (clamped >= 1024L * 1024L * 1024L) {
            "%.2f GiB".format(clamped.toDouble() / (1024.0 * 1024.0 * 1024.0))
        } else {
            "${clamped / (1024L * 1024L)} MiB"
        }
    }

    fun formatInsufficientStagingMessage(res: StagingPreflightResult.InsufficientStagingCapacity): String =
        "$STATUS_PAUSED_STAGING (need ${formatStorageMb(res.requiredBytes)}, " +
            "free ${formatStorageMb(res.availableFreeBytes)}, " +
            "budget ${formatStorageMb(res.budgetBytes)}, " +
            "used ${formatStorageMb(res.usedBytes)}, " +
            "reserved ${formatStorageMb(res.reservedBytes)})"

    private val snapshotsByTransfer = ConcurrentHashMap<String, SkipProgressSnapshot>()
    private val persistLock = Any()

    @Volatile
    private var persistFile: File? = null

    /**
     * Attaches a persistent directory (e.g. `context.filesDir`) and loads any prior stall
     * telemetry so process kills between WorkManager retries cannot reset no-progress counters.
     */
    fun attachPersistenceDir(dir: File) {
        synchronized(persistLock) {
            val target = File(dir, PERSIST_FILE_NAME)
            val isNewTarget = persistFile?.absolutePath != target.absolutePath
            persistFile = target
            if (isNewTarget) {
                loadFromDiskLocked(target)
            }
        }
    }

    fun snapshotFor(transferId: String): SkipProgressSnapshot =
        snapshotsByTransfer[transferId] ?: SkipProgressSnapshot()

    /**
     * Records one execution's source offset progress, reread bytes, skip duration, and whether
     * at least one new chunk was uploaded and acknowledged.
     *
     * Forward progress requires EITHER a newly uploaded chunk OR advancing past the previous
     * offset by at least [minProgressDeltaBytes] (preventing 64 KB timer jitter from resetting
     * the no-progress retry guard forever).
     *
     * @return updated snapshot (caller should pause in `WAITING_FOR_SOURCE_ACCESS` when
     *         [shouldPauseForNoProgress] returns `true` instead of returning `Result.retry()` forever).
     */
    fun recordRun(
        transferId: String,
        offsetReached: Long,
        rereadBytes: Long,
        skipDurationMs: Long,
        chunkUploaded: Boolean,
        minProgressDeltaBytes: Long = MIN_MEANINGFUL_PROGRESS_BYTES,
        fullBudgetThresholdMs: Long = FULL_BUDGET_DURATION_MS,
        duringStaging: Boolean = false
    ): SkipProgressSnapshot {
        val updated = snapshotsByTransfer.compute(transferId) { _, prev ->
            val p = prev ?: SkipProgressSnapshot()
            val safeOffset = offsetReached.coerceAtLeast(0L)
            val safeReread = rereadBytes.coerceAtLeast(0L)
            val safeDur = skipDurationMs.coerceAtLeast(0L)
            val safeDelta = minProgressDeltaBytes.coerceAtLeast(1L)
            val isFullBudgetRun = !chunkUploaded && safeDur >= fullBudgetThresholdMs.coerceAtLeast(1L)
            val nextFullBudgetRuns = if (chunkUploaded) 0 else if (isFullBudgetRun) p.fullBudgetSkipRuns + 1 else p.fullBudgetSkipRuns
            val meaningfulOffsetAdvance = prev != null && (safeOffset - p.lastOffsetReached) >= safeDelta
            val madeForwardProgress = chunkUploaded || (meaningfulOffsetAdvance && !isFullBudgetRun)
            if (madeForwardProgress) {
                SkipProgressSnapshot(
                    lastOffsetReached = maxOf(p.lastOffsetReached, safeOffset),
                    totalRereadBytes = p.totalRereadBytes + safeReread,
                    lastSkipDurationMs = safeDur,
                    stalledSkipRuns = 0,
                    fullBudgetSkipRuns = nextFullBudgetRuns,
                    totalNoProgressYields = p.totalNoProgressYields,
                    lastAbortDuringStaging = duringStaging
                )
            } else {
                SkipProgressSnapshot(
                    lastOffsetReached = maxOf(p.lastOffsetReached, safeOffset),
                    totalRereadBytes = p.totalRereadBytes + safeReread,
                    lastSkipDurationMs = safeDur,
                    stalledSkipRuns = p.stalledSkipRuns + 1,
                    fullBudgetSkipRuns = nextFullBudgetRuns,
                    totalNoProgressYields = p.totalNoProgressYields + 1,
                    lastAbortDuringStaging = duringStaging
                )
            }
        }!!
        persistQuietly()
        val totalReread = rereadBytes.coerceAtLeast(0L)
        if (totalReread > 0L) {
            BlackBoxLogger.recordSeparatedBytes(sourceReread = totalReread)
        }
        if (!chunkUploaded || updated.stalledSkipRuns > 0 || updated.fullBudgetSkipRuns > 0) {
            val shouldPause = updated.stalledSkipRuns >= MAX_NO_PROGRESS_SKIP_RETRIES ||
                updated.fullBudgetSkipRuns >= MAX_NO_PROGRESS_SKIP_RETRIES
            BlackBoxLogger.logStructured(
                eventName = if (shouldPause) {
                    com.example.diagnostics.DiagnosticEventNames.SKIP_PROGRESS_GUARD_TRIGGERED
                } else if (updated.stalledSkipRuns > 0) {
                    com.example.diagnostics.DiagnosticEventNames.SKIP_PROGRESS_NO_ADVANCE
                } else {
                    com.example.diagnostics.DiagnosticEventNames.SKIP_PROGRESS_ADVANCED
                },
                severity = if (shouldPause) {
                    com.example.diagnostics.DiagnosticSeverity.WARN
                } else {
                    com.example.diagnostics.DiagnosticSeverity.INFO
                },
                category = BlackBoxCategory.FILE_OP,
                component = "SKIP_GUARD",
                message = "Skip progress offset=${updated.lastOffsetReached} reread=${updated.totalRereadBytes} stalled=${updated.stalledSkipRuns} fullBudget=${updated.fullBudgetSkipRuns} staging=$duringStaging",
                operation = "record_run",
                outcome = if (shouldPause) {
                    com.example.diagnostics.DiagnosticOutcome.BLOCKED
                } else if (chunkUploaded) {
                    com.example.diagnostics.DiagnosticOutcome.SUCCESS
                } else {
                    com.example.diagnostics.DiagnosticOutcome.UPDATED
                },
                reasonCode = if (shouldPause) {
                    if (duringStaging) "no_progress_staging" else "no_progress_skip"
                } else {
                    if (chunkUploaded) "chunk_uploaded" else "skip_run"
                },
                transferIdRaw = transferId,
                durationMs = updated.lastSkipDurationMs,
                retryAttempt = updated.stalledSkipRuns,
                newState = if (shouldPause) "NO_PROGRESS_PAUSE" else if (chunkUploaded) "PROGRESS" else "SKIP_RETRY",
                meta = mapOf(
                    "offset_bytes" to updated.lastOffsetReached,
                    "reread_bytes" to updated.totalRereadBytes,
                    "duration_ms" to updated.lastSkipDurationMs,
                    "stalled_runs" to updated.stalledSkipRuns,
                    "full_budget_runs" to updated.fullBudgetSkipRuns,
                    "during_staging" to duringStaging,
                    "chunk_uploaded" to chunkUploaded
                )
            )
        }
        return updated
    }

    fun shouldPauseForNoProgress(
        transferId: String,
        maxRetries: Int = MAX_NO_PROGRESS_SKIP_RETRIES
    ): Boolean {
        val snap = snapshotFor(transferId)
        val threshold = maxRetries.coerceAtLeast(1)
        return snap.stalledSkipRuns >= threshold || snap.fullBudgetSkipRuns >= threshold
    }

    fun clear(transferId: String) {
        snapshotsByTransfer.remove(transferId)
        persistQuietly()
    }

    internal fun clearMemoryOnlyForTests() {
        synchronized(persistLock) {
            snapshotsByTransfer.clear()
            persistFile = null
        }
    }

    fun resetAllForTests() {
        synchronized(persistLock) {
            snapshotsByTransfer.clear()
            persistFile?.let { runCatching { it.delete() } }
            persistFile = null
        }
    }

    private fun loadFromDiskLocked(file: File) {
        if (!file.exists() || !file.isFile || file.length() <= 0L) return
        runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val keys = root.keys()
            while (keys.hasNext()) {
                val txId = keys.next()
                val obj = root.optJSONObject(txId) ?: continue
                snapshotsByTransfer[txId] = SkipProgressSnapshot(
                    lastOffsetReached = obj.optLong("lastOffsetReached", 0L).coerceAtLeast(0L),
                    totalRereadBytes = obj.optLong("totalRereadBytes", 0L).coerceAtLeast(0L),
                    lastSkipDurationMs = obj.optLong("lastSkipDurationMs", 0L).coerceAtLeast(0L),
                    stalledSkipRuns = obj.optInt("stalledSkipRuns", 0).coerceAtLeast(0),
                    fullBudgetSkipRuns = obj.optInt("fullBudgetSkipRuns", 0).coerceAtLeast(0),
                    totalNoProgressYields = obj.optInt("totalNoProgressYields", 0).coerceAtLeast(0),
                    lastAbortDuringStaging = obj.optBoolean("lastAbortDuringStaging", false)
                )
            }
        }
    }

    private fun persistQuietly() {
        val target = persistFile ?: return
        synchronized(persistLock) {
            if (persistFile == null) return
            runCatching {
                target.parentFile?.mkdirs()
                val root = JSONObject()
                for ((txId, snap) in snapshotsByTransfer) {
                    root.put(txId, JSONObject().apply {
                        put("lastOffsetReached", snap.lastOffsetReached)
                        put("totalRereadBytes", snap.totalRereadBytes)
                        put("lastSkipDurationMs", snap.lastSkipDurationMs)
                        put("stalledSkipRuns", snap.stalledSkipRuns)
                        put("fullBudgetSkipRuns", snap.fullBudgetSkipRuns)
                        put("totalNoProgressYields", snap.totalNoProgressYields)
                        put("lastAbortDuringStaging", snap.lastAbortDuringStaging)
                    })
                }
                val bytes = root.toString().toByteArray(Charsets.UTF_8)
                val tmp = File(target.parentFile, "${target.name}.tmp")
                FileOutputStream(tmp).use { fos ->
                    fos.write(bytes)
                    fos.flush()
                    runCatching { fos.fd.sync() }
                }
                try {
                    Files.move(
                        tmp.toPath(),
                        target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    if (!tmp.renameTo(target)) {
                        tmp.copyTo(target, overwrite = true)
                        runCatching { tmp.delete() }
                    }
                }
            }
        }
    }
}
