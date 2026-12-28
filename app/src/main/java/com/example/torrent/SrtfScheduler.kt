package com.example.torrent

import com.example.data.TorrentFileEntity
import com.example.data.TorrentFilePriority
import org.libtorrent4j.Priority
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class SrtfFilePlan(
    val fileId: String,
    val fileIndex: Int,
    val downloadedBytes: Long,
    val speedBytesPerSec: Long,
    val etaSeconds: Long,
    val etaScore: Double,
    val assignedPriority: Priority,
    val isInActiveWindow: Boolean,
    val isFastestNext: Boolean,
    val isStalled: Boolean
)

data class SrtfWindowDecision(
    val effectiveWindow: Int,
    val modeLabel: String
)

data class SrtfScheduleResult(
    val plans: List<SrtfFilePlan>,
    val priorityArray: Array<Priority>,
    val windowDecision: SrtfWindowDecision,
    val activeDownloadFile: TorrentFileEntity?,
    val activeDownloadSpeedBps: Long,
    val activeDownloadEtaSeconds: Long
)

/**
 * Adaptive Shortest-Remaining-Time-First (SRTF) Conveyor-Belt Scheduler.
 *
 * Rules:
 * - Skips `.nfo` / `.txt` metadata clutter when `skipSidecarMetadata = true`.
 * - Ranks `.ass` / `.srt` subtitles LAST (never skipped) when `downloadSubtitlesLast = true`.
 * - Blocks files `> 3.95 GB` (`Priority.IGNORE`) before downloading when targeting TeraBox.
 * - Excludes quarantined files (`uploadFailures >= 3`) from jamming the active window.
 * - Adaptive window size (see [computeAdaptiveWindow]):
 *     - Sandbox < 55% + small (< 1 GB)      -> up to min(4, userWindow) (4x PARALLEL)
 *     - Sandbox < 55% + large MKV (>= 1 GB) -> up to min(2, userWindow) (2x MKV PARALLEL)
 *     - Sandbox 55%-79%                     -> up to min(2, userWindow) (2x TIGHTEN)
 *     - Sandbox 80%-91%                     -> 1x CONVEYOR
 *     - Sandbox >= 92%                      -> 1x DRAINING
 * - Anti-stall rotation penalizes files stuck at 0 B/s for 15s while peers/seeders exist.
 */
class SrtfScheduler {

    private data class ProgressSample(val timestampMs: Long, val bytes: Long)

    private class FileVelocityState {
        val samples: ArrayDeque<ProgressSample> = ArrayDeque()
        var lastNonZeroSpeedMs: Long = 0L
        var activeSinceMs: Long = 0L
        var stalledUntilMs: Long = 0L
    }

    private val states = ConcurrentHashMap<String, FileVelocityState>()
    private val lastAppliedPriorities = ConcurrentHashMap<String, IntArray>()

    fun clearTorrent(torrentId: String) {
        val prefix = "$torrentId::"
        states.keys.removeIf { it.startsWith(prefix) }
        lastAppliedPriorities.remove(torrentId)
    }

    fun shouldApplyPriorities(torrentId: String, next: Array<Priority>): Boolean {
        val nextCodes = IntArray(next.size) { next[it].swig().toInt() }
        val prev = lastAppliedPriorities[torrentId]
        if (prev != null && prev.contentEquals(nextCodes)) return false
        lastAppliedPriorities[torrentId] = nextCodes
        return true
    }

    fun invalidatePriorityCache(torrentId: String) {
        lastAppliedPriorities.remove(torrentId)
    }

    fun trimIdleStates(nowMs: Long = System.currentTimeMillis()) {
        states.entries.removeIf { (_, st) ->
            st.samples.isEmpty() || (nowMs - st.samples.last.timestampMs > 60_000L)
        }
    }

    fun rankAndPlan(
        torrentId: String,
        files: List<TorrentFileEntity>,
        fileProgress: LongArray?,
        totalDownloadSpeedBps: Long,
        seeds: Int,
        peers: Int,
        windowSize: Int,
        fastestFirstEnabled: Boolean,
        sandboxFillRatio: Float = 0f,
        isTeraBoxTarget: Boolean = false,
        skipSidecarMetadata: Boolean = true,
        downloadSubtitlesLast: Boolean = true,
        nowMs: Long = System.currentTimeMillis()
    ): SrtfScheduleResult {
        val maxFileIndex = files.maxOfOrNull { it.fileIndex }?.coerceIn(0, MAX_SAFE_PRIORITY_INDEX) ?: -1
        val prioritySize = (maxFileIndex + 1).coerceAtLeast(files.size).coerceAtMost(MAX_SAFE_PRIORITY_INDEX + 1)
        val priorityArray = Array(prioritySize) { Priority.IGNORE }
        val hasSwarm = seeds > 0 || peers > 0

        val unfinishedCount = files.count { f ->
            val downloaded = resolveDownloadedBytes(f, fileProgress)
            val blocked = isBlocked(f, isTeraBoxTarget, skipSidecarMetadata)
            val done = f.isDownloadDoneOrLater || (f.sizeBytes > 0L && downloaded >= f.sizeBytes)
            !blocked && !f.quarantined && !done
        }.coerceAtLeast(1)

        val swarmBaselineSpeed = (totalDownloadSpeedBps.toDouble() / unfinishedCount.toDouble())
            .coerceAtLeast(MIN_BASELINE_BPS)

        data class EvaluatedFile(
            val file: TorrentFileEntity,
            val downloaded: Long,
            val remaining: Long,
            val speedBps: Long,
            val etaSeconds: Long,
            val etaScore: Double,
            val isDone: Boolean,
            val isBlockedOrSkipped: Boolean,
            val isSubtitle: Boolean,
            val isStalled: Boolean
        )

        val evaluated = files.map { f ->
            val downloaded = resolveDownloadedBytes(f, fileProgress)
            val remaining = (f.sizeBytes - downloaded).coerceAtLeast(0L)
            val isDone = f.isDownloadDoneOrLater || (f.sizeBytes > 0L && downloaded >= f.sizeBytes)
            val blocked = isBlocked(f, isTeraBoxTarget, skipSidecarMetadata) || f.quarantined || f.remoteConflict
            val isSub = isSubtitleFile(f.fileName)

            if (isDone || blocked) {
                states.remove(f.id)
                return@map EvaluatedFile(
                    file = f,
                    downloaded = downloaded,
                    remaining = remaining,
                    speedBps = 0L,
                    etaSeconds = if (isDone) 0L else -1L,
                    etaScore = if (isDone) 0.0 else Double.MAX_VALUE,
                    isDone = isDone,
                    isBlockedOrSkipped = blocked,
                    isSubtitle = isSub,
                    isStalled = false
                )
            }

            val st = states.computeIfAbsent(f.id) {
                FileVelocityState().apply {
                    activeSinceMs = nowMs
                    lastNonZeroSpeedMs = nowMs
                }
            }

            st.samples.addLast(ProgressSample(nowMs, downloaded))
            while (st.samples.size > 2 && nowMs - st.samples.first.timestampMs > SPEED_WINDOW_MS) {
                st.samples.removeFirst()
            }

            val rollingSpeed = computeRollingSpeed(st.samples)
            if (rollingSpeed > 0L) {
                st.lastNonZeroSpeedMs = nowMs
                if (nowMs >= st.stalledUntilMs) st.stalledUntilMs = 0L
            }

            val wasInActiveWindow = f.isInActiveWindow && !isDone && !blocked
            if (wasInActiveWindow) {
                if (st.activeSinceMs == 0L) st.activeSinceMs = nowMs
            } else if (rollingSpeed == 0L) {
                st.activeSinceMs = 0L
            }

            val idleMs = when {
                !wasInActiveWindow -> 0L
                st.lastNonZeroSpeedMs > 0L -> (nowMs - maxOf(st.lastNonZeroSpeedMs, st.activeSinceMs)).coerceAtLeast(0L)
                else -> (nowMs - st.activeSinceMs).coerceAtLeast(0L)
            }

            val shouldPenalize = fastestFirstEnabled &&
                hasSwarm &&
                unfinishedCount > 1 &&
                wasInActiveWindow &&
                rollingSpeed == 0L &&
                idleMs >= STALL_TIMEOUT_MS

            if (shouldPenalize) {
                st.stalledUntilMs = nowMs + STALL_PENALTY_DURATION_MS
            }
            val isStalled = nowMs < st.stalledUntilMs && rollingSpeed == 0L

            val effectiveSpeed = maxOf(rollingSpeed.toDouble(), swarmBaselineSpeed)
            val baseEta = if (remaining > 0L) remaining.toDouble() / effectiveSpeed else 0.0
            val swarmFactor = when {
                rollingSpeed > 0L -> (1.0 / (1.0 + (peers.coerceAtLeast(1) * 0.12))).coerceIn(0.45, 0.90)
                seeds > 0 -> 1.10
                peers > 0 -> 1.25
                else -> 1.75
            }
            val stallMultiplier = if (isStalled) STALL_SCORE_MULTIPLIER else 1.0
            val score = baseEta * swarmFactor * stallMultiplier

            val displayEta = when {
                rollingSpeed > 0L -> (remaining / rollingSpeed).coerceAtLeast(1L)
                swarmBaselineSpeed > 0.0 && hasSwarm && !isStalled -> (remaining / effectiveSpeed).toLong().coerceAtLeast(1L)
                else -> -1L
            }

            EvaluatedFile(
                file = f,
                downloaded = downloaded,
                remaining = remaining,
                speedBps = rollingSpeed,
                etaSeconds = displayEta,
                etaScore = score,
                isDone = false,
                isBlockedOrSkipped = false,
                isSubtitle = isSub,
                isStalled = isStalled
            )
        }

        // Strict sequential mode: order eligible incomplete files by fileIndex ASC and select EXACTLY ONE.
        // Fastest-First mode (when explicitly opted in): sort by user priority -> subtitles last -> ETA -> fileIndex ASC.
        val pendingSorted = evaluated
            .filter { !it.isDone && !it.isBlockedOrSkipped }
            .sortedWith(
                if (!fastestFirstEnabled) {
                    compareBy<EvaluatedFile> { it.file.fileIndex }
                } else {
                    compareByDescending<EvaluatedFile> { userPriorityRank(it.file.priorityEnum) }
                        .thenBy { if (downloadSubtitlesLast && it.isSubtitle) 1 else 0 }
                        .thenBy { it.etaScore }
                        .thenBy { it.remaining }
                        .thenBy { it.file.fileIndex }
                }
            )

        val topSizeBytes = pendingSorted.firstOrNull()?.file?.sizeBytes ?: 0L
        val decision = if (!fastestFirstEnabled) {
            SrtfWindowDecision(effectiveWindow = 1, modeLabel = "1× SEQUENTIAL")
        } else {
            computeAdaptiveWindow(
                sandboxFillRatio = sandboxFillRatio,
                topCandidateSizeBytes = topSizeBytes,
                userWindow = windowSize
            )
        }
        val safeWindow = decision.effectiveWindow

        val windowIndexById = HashMap<String, Int>(pendingSorted.size)
        pendingSorted.forEachIndexed { rank, item ->
            windowIndexById[item.file.id] = rank
        }

        var topActiveFile: TorrentFileEntity? = null
        var topActiveSpeed = 0L
        var topActiveEta = -1L

        val plans = evaluated.map { item ->
            val rank = windowIndexById[item.file.id]
            val assigned: Priority
            val inWindow: Boolean
            val isFastest: Boolean

            when {
                item.isBlockedOrSkipped -> {
                    assigned = Priority.IGNORE
                    inWindow = false
                    isFastest = false
                }
                item.isDone -> {
                    // Never re-download completed, uploaded, or pending-cleanup files.
                    assigned = Priority.IGNORE
                    inWindow = false
                    isFastest = false
                }
                !fastestFirstEnabled -> {
                    // Strict sequential: EXACTLY ONE earliest incomplete file (rank == 0) gets active priority;
                    // every other file is locked to Priority.IGNORE until the active file reaches DOWNLOAD_COMPLETE.
                    if (rank == 0) {
                        assigned = when (item.file.priorityEnum) {
                            TorrentFilePriority.SKIP -> Priority.IGNORE
                            TorrentFilePriority.NORMAL -> Priority.DEFAULT
                            TorrentFilePriority.HIGH -> Priority.SIX
                            TorrentFilePriority.MAX -> Priority.TOP_PRIORITY
                        }
                        inWindow = true
                        isFastest = true
                    } else {
                        assigned = Priority.IGNORE
                        inWindow = false
                        isFastest = false
                    }
                }
                rank != null && rank < safeWindow -> {
                    assigned = when {
                        rank == 0 -> Priority.TOP_PRIORITY
                        rank in 1..2 -> Priority.SIX
                        else -> Priority.DEFAULT
                    }
                    inWindow = true
                    isFastest = (rank == 0)
                }
                else -> {
                    assigned = Priority.IGNORE
                    inWindow = false
                    isFastest = false
                }
            }

            if (isFastest) {
                topActiveFile = item.file.copy(downloadedBytes = item.downloaded)
                topActiveSpeed = item.speedBps.takeIf { it > 0L } ?: totalDownloadSpeedBps
                topActiveEta = if (item.etaSeconds > 0L) {
                    item.etaSeconds
                } else if (topActiveSpeed > 0L && item.remaining > 0L) {
                    (item.remaining / topActiveSpeed).coerceAtLeast(1L)
                } else -1L
            }

            if (item.file.fileIndex in priorityArray.indices) {
                priorityArray[item.file.fileIndex] = assigned
            }

            SrtfFilePlan(
                fileId = item.file.id,
                fileIndex = item.file.fileIndex,
                downloadedBytes = item.downloaded,
                speedBytesPerSec = item.speedBps,
                etaSeconds = item.etaSeconds,
                etaScore = if (item.etaScore.isFinite()) item.etaScore else Double.MAX_VALUE / 2,
                assignedPriority = assigned,
                isInActiveWindow = inWindow,
                isFastestNext = isFastest,
                isStalled = item.isStalled
            )
        }

        return SrtfScheduleResult(
            plans = plans,
            priorityArray = priorityArray,
            windowDecision = decision,
            activeDownloadFile = topActiveFile,
            activeDownloadSpeedBps = topActiveSpeed,
            activeDownloadEtaSeconds = topActiveEta
        )
    }

    private fun isBlocked(
        file: TorrentFileEntity,
        isTeraBoxTarget: Boolean,
        skipSidecarMetadata: Boolean
    ): Boolean {
        if (file.isEffectivePadding) return true
        if (file.priorityEnum == TorrentFilePriority.SKIP) return true
        if (isTeraBoxTarget && file.sizeBytes > TERABOX_MAX_FILE_BYTES) return true
        if (skipSidecarMetadata && isSidecarMetadataFile(file.fileName)) return true
        return false
    }

    private fun resolveDownloadedBytes(file: TorrentFileEntity, fileProgress: LongArray?): Long {
        val raw = if (fileProgress != null && file.fileIndex in fileProgress.indices) {
            fileProgress[file.fileIndex]
        } else {
            file.downloadedBytes
        }
        return raw.coerceIn(0L, file.sizeBytes.coerceAtLeast(0L))
    }

    private fun computeRollingSpeed(samples: ArrayDeque<ProgressSample>): Long {
        if (samples.size < 2) return 0L
        val first = samples.first
        val last = samples.last
        val dtMs = (last.timestampMs - first.timestampMs).coerceAtLeast(1L)
        val deltaBytes = (last.bytes - first.bytes).coerceAtLeast(0L)
        if (deltaBytes == 0L) return 0L
        return if (deltaBytes > Long.MAX_VALUE / 1000L) {
            (deltaBytes / dtMs) * 1000L
        } else {
            (deltaBytes * 1000L) / dtMs
        }
    }

    private fun userPriorityRank(priority: TorrentFilePriority): Int = when (priority) {
        TorrentFilePriority.MAX -> 3
        TorrentFilePriority.HIGH -> 2
        TorrentFilePriority.NORMAL -> 1
        TorrentFilePriority.SKIP -> 0
    }

    companion object {
        const val SPEED_WINDOW_MS = 5_000L
        const val STALL_TIMEOUT_MS = 15_000L
        const val STALL_PENALTY_DURATION_MS = 20_000L
        const val STALL_SCORE_MULTIPLIER = 1000.0
        const val MIN_BASELINE_BPS = 4 * 1024.0
        const val DEFAULT_WINDOW_SIZE = 4
        const val MAX_SAFE_PRIORITY_INDEX = 100_000
        const val LARGE_MKV_THRESHOLD_BYTES = 1L * 1024L * 1024L * 1024L // 1.0 GB
        const val TERABOX_MAX_FILE_BYTES = 4_241_280_204L // 3.95 GB

        private val SUBTITLE_EXTS = setOf("ass", "srt")
        private val SIDECAR_META_EXTS = setOf("nfo", "txt")

        fun isSubtitleFile(fileName: String): Boolean =
            fileName.substringAfterLast('.', "").lowercase(Locale.US) in SUBTITLE_EXTS

        fun isSidecarMetadataFile(fileName: String): Boolean =
            fileName.substringAfterLast('.', "").lowercase(Locale.US) in SIDECAR_META_EXTS

        /**
         * High-speed adaptive window tuned for multi-episode torrents (150 MB–380 MB episodes, up to 1.7 GB):
         * - Sandbox >= 92%                           -> 1 (DRAINING)
         * - Sandbox >= 80%                           -> 1 (1× CONVEYOR)
         * - Sandbox 55%–79%                          -> 2 (2× TIGHTEN)
         * - Sandbox < 55% and top file >= 1.0 GB     -> 2 (2× MKV PARALLEL)
         * - Sandbox < 55% and top file <  1.0 GB     -> up to min(4, userWindow) (4× EPISODE PARALLEL)
         */
        fun computeAdaptiveWindow(
            sandboxFillRatio: Float,
            topCandidateSizeBytes: Long,
            userWindow: Int
        ): SrtfWindowDecision {
            // Treat NaN / non-finite ratios conservatively as full (1.0f) so downloads never fan out blindly.
            val safeFill = if (sandboxFillRatio.isFinite()) sandboxFillRatio.coerceIn(0f, 1f) else 1f
            val isLargeFile = topCandidateSizeBytes >= LARGE_MKV_THRESHOLD_BYTES
            val capped = userWindow.coerceIn(1, 4)
            return when {
                safeFill >= 0.92f -> SrtfWindowDecision(1, "DRAINING")
                safeFill >= 0.80f -> SrtfWindowDecision(1, "1× CONVEYOR")
                safeFill >= 0.55f -> SrtfWindowDecision(minOf(2, capped), "${minOf(2, capped)}× TIGHTEN")
                isLargeFile -> SrtfWindowDecision(minOf(2, capped), "${minOf(2, capped)}× MKV PARALLEL")
                else -> SrtfWindowDecision(capped, "${capped}× PARALLEL")
            }
        }
    }
}
