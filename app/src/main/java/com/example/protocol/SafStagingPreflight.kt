package com.example.protocol

import java.io.File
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
 * Per-transfer skip progress record used to detect repeated sequential-reread executions that
 * burn the entire WorkManager budget without uploading another chunk or advancing forward.
 */
data class SkipProgressSnapshot(
    val lastOffsetReached: Long = 0L,
    val totalRereadBytes: Long = 0L,
    val lastSkipDurationMs: Long = 0L,
    val stalledSkipRuns: Int = 0,
    val totalNoProgressYields: Int = 0
)

/**
 * Progress-aware retry guard preventing infinite `Result.retry()` loops when a non-seekable
 * SAF provider repeatedly stalls at the same source offset before uploading another chunk.
 */
object SkipProgressGuard {
    const val MAX_NO_PROGRESS_SKIP_RETRIES = 2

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

    fun snapshotFor(transferId: String): SkipProgressSnapshot =
        snapshotsByTransfer[transferId] ?: SkipProgressSnapshot()

    /**
     * Records one execution's source offset progress, reread bytes, skip duration, and whether
     * at least one new chunk was uploaded and acknowledged.
     *
     * @return updated snapshot (caller should pause in `WAITING_FOR_SOURCE_ACCESS` when
     *         [shouldPauseForNoProgress] returns `true` instead of returning `Result.retry()` forever).
     */
    fun recordRun(
        transferId: String,
        offsetReached: Long,
        rereadBytes: Long,
        skipDurationMs: Long,
        chunkUploaded: Boolean
    ): SkipProgressSnapshot = snapshotsByTransfer.compute(transferId) { _, prev ->
        val p = prev ?: SkipProgressSnapshot()
        val safeOffset = offsetReached.coerceAtLeast(0L)
        val safeReread = rereadBytes.coerceAtLeast(0L)
        val safeDur = skipDurationMs.coerceAtLeast(0L)
        val madeForwardProgress = chunkUploaded || (prev != null && safeOffset > p.lastOffsetReached)
        if (madeForwardProgress) {
            SkipProgressSnapshot(
                lastOffsetReached = maxOf(p.lastOffsetReached, safeOffset),
                totalRereadBytes = p.totalRereadBytes + safeReread,
                lastSkipDurationMs = safeDur,
                stalledSkipRuns = 0,
                totalNoProgressYields = p.totalNoProgressYields
            )
        } else {
            SkipProgressSnapshot(
                lastOffsetReached = maxOf(p.lastOffsetReached, safeOffset),
                totalRereadBytes = p.totalRereadBytes + safeReread,
                lastSkipDurationMs = safeDur,
                stalledSkipRuns = p.stalledSkipRuns + 1,
                totalNoProgressYields = p.totalNoProgressYields + 1
            )
        }
    }!!

    fun shouldPauseForNoProgress(
        transferId: String,
        maxRetries: Int = MAX_NO_PROGRESS_SKIP_RETRIES
    ): Boolean = snapshotFor(transferId).stalledSkipRuns >= maxRetries.coerceAtLeast(1)

    fun clear(transferId: String) {
        snapshotsByTransfer.remove(transferId)
    }

    fun resetAllForTests() {
        snapshotsByTransfer.clear()
    }
}
