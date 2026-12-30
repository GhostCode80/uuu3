package com.example.workers

import android.content.ComponentCallbacks2
import android.content.Context
import com.example.data.FileLifecycleStage
import com.example.diagnostics.AppEventLogger
import com.example.diagnostics.BlackBoxCategory
import com.example.diagnostics.BlackBoxLogger
import com.example.diagnostics.DiagnosticEventNames
import com.example.diagnostics.DiagnosticOutcome
import com.example.diagnostics.DiagnosticSeverity
import com.example.diagnostics.EventCategory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.ArrayDeque

data class ActiveUploadSlot(
    val fileRowId: String,
    val torrentId: String,
    val infoHash: String,
    val fileIndex: Int,
    val fileName: String,
    val uploadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBps: Long = 0L,
    val stage: FileLifecycleStage = FileLifecycleStage.UPLOADING,
    val startedAtMs: Long = System.currentTimeMillis(),
    val ownerId: String = ""
) {
    val progressFraction: Float
        get() = if (totalBytes > 0L) (uploadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

enum class UploadThrottleReason(val label: String) {
    NONE(""),
    HIGH_LATENCY("Network congestion • stepped down"),
    SERVER_THROTTLING("TeraBox server throttling • holding slots"),
    SESSION_ERROR("Upload session refresh • retrying"),
    STORAGE_SLOW("Slow local storage reads • stepped down"),
    NETWORK_ERRORS("Timeouts/socket resets • stepped down"),
    LOW_MEMORY("Low RAM • stepped down")
}

data class LatencyStats(
    val count: Int = 0,
    val avgMs: Long = 0L,
    val p50Ms: Long = 0L,
    val p95Ms: Long = 0L
)

data class UploadThrottleTelemetry(
    val chunkTransfer: LatencyStats = LatencyStats(),
    val serverResponse: LatencyStats = LatencyStats(),
    val networkLatency: LatencyStats = LatencyStats(),
    val sessionCreate: LatencyStats = LatencyStats(),
    val mergeLatency: LatencyStats = LatencyStats(),
    val storageRead: LatencyStats = LatencyStats(),
    val timeoutRate: Float = 0f,
    val retryRate: Float = 0f,
    val serverThrottleEvents: Int = 0,
    val sessionErrorEvents: Int = 0,
    val trimCallbackEvents: Int = 0,
    val dominantBottleneck: String = "NONE",
    val serverThrottleHoldActive: Boolean = false
)

data class UploadSchedulerState(
    val configuredMaxConcurrency: Int = UploadScheduler.DEFAULT_MAX_CONCURRENCY,
    val effectiveMaxConcurrency: Int = UploadScheduler.DEFAULT_MAX_CONCURRENCY,
    val activeSlots: List<ActiveUploadSlot> = emptyList(),
    val waitingCount: Int = 0,
    val totalUploadSpeedBps: Long = 0L,
    val throttleReason: UploadThrottleReason = UploadThrottleReason.NONE,
    val avgChunkLatencyMs: Long = 0L,
    val telemetry: UploadThrottleTelemetry = UploadThrottleTelemetry()
) {
    val activeCount: Int get() = activeSlots.size
    val isThrottled: Boolean get() = throttleReason != UploadThrottleReason.NONE && effectiveMaxConcurrency < configuredMaxConcurrency
}

/**
 * Global singleton upload scheduler managing a bounded pool of concurrent TeraBox file uploads
 * (1, 2, 3, or 4; default 2), completely decoupled from sequential torrent downloading.
 *
 * Uses a multi-signal adaptive controller measuring separately:
 * - chunk transfer duration
 * - server response latency (TTFB / commit / API wait)
 * - network latency (connect / DNS / transport RTT)
 * - session creation latency (PRECREATE)
 * - merge latency (MERGE_CREATE)
 * - local storage read latency
 * - rolling timeout and retry rates
 *
 * Applies p50/p95 percentiles, hysteresis (no single-spike reaction), gradual -1/+1 slot stepping,
 * and refuses to raise concurrency while TeraBox server-side throttling signals persist.
 */
object UploadScheduler {
    const val DEFAULT_MAX_CONCURRENCY = 2
    const val MIN_CONCURRENCY = 1
    const val MAX_CONCURRENCY = 4

    // Thresholds tuned for 4 MB chunks on mobile/home Wi-Fi + low-RAM Android 11
    const val HIGH_LATENCY_THRESHOLD_MS = 5_000L
    const val SERVER_RESPONSE_WARN_MS = 3_500L
    const val STORAGE_READ_WARN_MS = 1_500L
    const val MERGE_LATENCY_WARN_MS = 8_000L
    const val TIMEOUT_RATE_STEP_DOWN = 0.20f
    const val RETRY_RATE_STEP_DOWN = 0.30f

    private const val MIN_SAMPLES_FOR_LATENCY_DECISION = 4
    private const val HYSTERESIS_ELEVATED_STREAK = 2
    private const val RECOVERY_HEALTHY_CHUNKS = 6
    private const val MAX_LATENCY_SAMPLES = 16
    private const val MAX_OUTCOME_SAMPLES = 20
    private const val ERROR_COOLDOWN_MS = 45_000L
    private const val SERVER_THROTTLE_HOLD_MS = 90_000L
    private const val MEMORY_COOLDOWN_MS = 60_000L
    private const val RECOVERY_STEP_COOLDOWN_MS = 20_000L

    private class OutcomeSample(
        val isTimeout: Boolean,
        val isRetry: Boolean,
        val isServerThrottle: Boolean
    )

    @Volatile
    private var configuredMax: Int = DEFAULT_MAX_CONCURRENCY

    @Volatile
    private var adaptiveCap: Int = DEFAULT_MAX_CONCURRENCY

    @Volatile
    var uploadBandwidthLimitKbps: Int = 0
        private set

    private val activeSlotMap = linkedMapOf<String, ActiveUploadSlot>()

    // Separate bounded metric windows
    private val chunkTransferWindow = ArrayDeque<Long>(MAX_LATENCY_SAMPLES)
    private val serverResponseWindow = ArrayDeque<Long>(MAX_LATENCY_SAMPLES)
    private val networkLatencyWindow = ArrayDeque<Long>(MAX_LATENCY_SAMPLES)
    private val sessionCreateWindow = ArrayDeque<Long>(MAX_LATENCY_SAMPLES)
    private val mergeLatencyWindow = ArrayDeque<Long>(MAX_LATENCY_SAMPLES)
    private val storageReadWindow = ArrayDeque<Long>(MAX_LATENCY_SAMPLES)
    private val outcomeWindow = ArrayDeque<OutcomeSample>(MAX_OUTCOME_SAMPLES)

    private var elevatedStreak = 0
    private var healthyChunkStreak = 0
    private var consecutiveErrors = 0
    private var trimStreakOnHealthyRam = 0
    private var lastStepChangeMs = 0L
    private var networkThrottleUntilMs = 0L
    private var serverThrottleUntilMs = 0L
    private var memoryThrottleUntilMs = 0L
    private var memoryHardClampToOne = false
    private var activeThrottleReason = UploadThrottleReason.NONE
    private var serverThrottleCount = 0
    private var sessionErrorCount = 0
    private var trimCallbackCount = 0
    private var waitingCount = 0
    private val queuedSinceByFile = linkedMapOf<String, Long>()

    private val _state = MutableStateFlow(UploadSchedulerState())
    val state: StateFlow<UploadSchedulerState> = _state.asStateFlow()

    @Synchronized
    fun setConfiguredMaxConcurrency(max: Int) {
        val clamped = max.coerceIn(MIN_CONCURRENCY, MAX_CONCURRENCY)
        val prevEff = computeEffectiveConcurrencyLocked(System.currentTimeMillis())
        configuredMax = clamped
        if (adaptiveCap > configuredMax) {
            adaptiveCap = configuredMax
        } else if (activeThrottleReason == UploadThrottleReason.NONE) {
            adaptiveCap = configuredMax
        }
        val newEff = computeEffectiveConcurrencyLocked(System.currentTimeMillis())
        if (prevEff != newEff) {
            logTransition(prevEff, newEff, activeThrottleReason.name, "user config updated")
        }
        publishStateLocked()
    }

    @Synchronized
    fun getConfiguredMaxConcurrency(): Int = configuredMax

    fun setUploadBandwidthLimit(kbps: Int) {
        uploadBandwidthLimitKbps = kbps.coerceAtLeast(0)
    }

    @Synchronized
    fun getEffectiveMaxConcurrency(nowMs: Long = System.currentTimeMillis()): Int {
        return computeEffectiveConcurrencyLocked(nowMs)
    }

    @Synchronized
    fun tryAcquire(
        fileRowId: String,
        torrentId: String = "",
        infoHash: String = "",
        fileIndex: Int = -1,
        fileName: String = "",
        maxSlotsOverride: Int? = null,
        nowMs: Long = System.currentTimeMillis(),
        ownerId: String = ""
    ): Boolean {
        val existingSlot = activeSlotMap[fileRowId]
        if (existingSlot != null) {
            if (ownerId.isNotEmpty() && existingSlot.ownerId.isNotEmpty() && existingSlot.ownerId != ownerId) {
                return false
            }
            return true
        }
        // Expire stale waiters (e.g. WorkManager delayed/cancelled jobs) so they can never starve the queue
        val staleCutoff = nowMs - MAX_WAITER_AGE_MS
        queuedSinceByFile.entries.removeAll { it.value < staleCutoff }
        val cap = (maxSlotsOverride ?: computeEffectiveConcurrencyLocked(nowMs)).coerceIn(MIN_CONCURRENCY, MAX_CONCURRENCY)
        if (activeSlotMap.size >= cap) {
            queuedSinceByFile.putIfAbsent(fileRowId, nowMs)
            BlackBoxLogger.logStructured(
                eventName = DiagnosticEventNames.UPLOAD_SLOT_DENIED,
                severity = DiagnosticSeverity.DEBUG,
                category = BlackBoxCategory.FILE_OP,
                component = "UPLOAD_SCHEDULER",
                operation = "try_acquire",
                outcome = DiagnosticOutcome.BLOCKED,
                reasonCode = "pool_full",
                transferIdRaw = fileRowId,
                torrentIdRaw = infoHash,
                message = "Upload slot denied active=${activeSlotMap.size}/$cap waiters=${queuedSinceByFile.size}",
                meta = mapOf("active" to activeSlotMap.size, "cap" to cap, "waiters" to queuedSinceByFile.size)
            )
            return false
        }
        // Queue fairness: if another active waiter has waited > 60s and we have only 1 free slot left,
        // prioritize the oldest waiting file unless this caller IS the oldest waiter.
        val oldestWaiter = queuedSinceByFile.entries.minByOrNull { it.value }
        if (oldestWaiter != null && oldestWaiter.key != fileRowId &&
            (nowMs - oldestWaiter.value) >= 60_000L &&
            activeSlotMap.size + 1 >= cap
        ) {
            queuedSinceByFile.putIfAbsent(fileRowId, nowMs)
            BlackBoxLogger.logStructured(
                eventName = DiagnosticEventNames.UPLOAD_FAIRNESS_ADJUSTMENT,
                severity = DiagnosticSeverity.INFO,
                category = BlackBoxCategory.FILE_OP,
                component = "UPLOAD_SCHEDULER",
                operation = "try_acquire",
                outcome = DiagnosticOutcome.SKIPPED,
                reasonCode = "fairness_oldest_waiter",
                transferIdRaw = fileRowId,
                torrentIdRaw = infoHash,
                message = "Deferred slot for older waiter age=${(nowMs - oldestWaiter.value) / 1000L}s",
                meta = mapOf("oldest_wait_ms" to (nowMs - oldestWaiter.value), "active" to activeSlotMap.size, "cap" to cap)
            )
            return false
        }
        val queuedSince = queuedSinceByFile.remove(fileRowId)
        val waitMs = if (queuedSince != null) (nowMs - queuedSince).coerceAtLeast(0L) else 0L
        activeSlotMap[fileRowId] = ActiveUploadSlot(
            fileRowId = fileRowId,
            torrentId = torrentId,
            infoHash = infoHash,
            fileIndex = fileIndex,
            fileName = fileName,
            startedAtMs = nowMs,
            ownerId = ownerId
        )
        BlackBoxLogger.logStructured(
            eventName = if (waitMs > 0L) DiagnosticEventNames.UPLOAD_QUEUE_WAIT_COMPLETED else DiagnosticEventNames.UPLOAD_SLOT_GRANTED,
            severity = if (waitMs >= 30_000L) DiagnosticSeverity.WARN else DiagnosticSeverity.DEBUG,
            category = BlackBoxCategory.FILE_OP,
            component = "UPLOAD_SCHEDULER",
            operation = "try_acquire",
            outcome = DiagnosticOutcome.SUCCESS,
            transferIdRaw = fileRowId,
            torrentIdRaw = infoHash,
            durationMs = waitMs,
            message = "Upload slot granted active=${activeSlotMap.size}/$cap wait=${waitMs}ms",
            meta = mapOf("active" to activeSlotMap.size, "cap" to cap, "wait_ms" to waitMs)
        )
        publishStateLocked(nowMs)
        return true
    }

    @Synchronized
    fun oldestWaiterMs(nowMs: Long = System.currentTimeMillis()): Long {
        val oldest = queuedSinceByFile.values.minOrNull() ?: return 0L
        return (nowMs - oldest).coerceAtLeast(0L)
    }

    @Synchronized
    fun release(fileRowId: String, ownerId: String = "") {
        val existingSlot = activeSlotMap[fileRowId] ?: return
        if (ownerId.isNotEmpty() && existingSlot.ownerId.isNotEmpty() && existingSlot.ownerId != ownerId) {
            return
        }
        val removed = activeSlotMap.remove(fileRowId)
        if (removed != null) {
            BlackBoxLogger.logStructured(
                eventName = DiagnosticEventNames.UPLOAD_SLOT_RELEASED,
                severity = DiagnosticSeverity.DEBUG,
                category = BlackBoxCategory.FILE_OP,
                component = "UPLOAD_SCHEDULER",
                operation = "release",
                outcome = DiagnosticOutcome.SUCCESS,
                transferIdRaw = fileRowId,
                torrentIdRaw = removed.infoHash,
                durationMs = (System.currentTimeMillis() - removed.startedAtMs).coerceAtLeast(0L),
                message = "Upload slot released remaining=${activeSlotMap.size}/$configuredMax",
                meta = mapOf("active" to activeSlotMap.size, "cfg" to configuredMax)
            )
            publishStateLocked()
        }
    }

    @Synchronized
    fun removeWaiter(fileRowId: String) {
        queuedSinceByFile.remove(fileRowId)
    }

    const val MAX_WAITER_AGE_MS: Long = 5L * 60L * 1000L

    @Synchronized
    fun activeCount(): Int = activeSlotMap.size

    @Synchronized
    fun isActive(fileRowId: String): Boolean = activeSlotMap.containsKey(fileRowId)

    @Synchronized
    fun activeSnapshot(): Set<String> = activeSlotMap.keys.toSet()

    @Synchronized
    fun updateSlotProgress(
        fileRowId: String,
        fileName: String,
        uploadedBytes: Long,
        totalBytes: Long,
        speedBps: Long,
        stage: FileLifecycleStage? = null
    ) {
        val existing = activeSlotMap[fileRowId] ?: return
        activeSlotMap[fileRowId] = existing.copy(
            fileName = fileName.ifBlank { existing.fileName },
            uploadedBytes = uploadedBytes.coerceAtLeast(0L),
            totalBytes = totalBytes.coerceAtLeast(existing.totalBytes),
            speedBps = speedBps.coerceAtLeast(0L),
            stage = stage ?: existing.stage
        )
        publishStateLocked()
    }

    @Synchronized
    fun updateSlotStage(fileRowId: String, stage: FileLifecycleStage) {
        val existing = activeSlotMap[fileRowId] ?: return
        activeSlotMap[fileRowId] = existing.copy(stage = stage)
        publishStateLocked()
    }

    @Synchronized
    fun updateWaitingCount(count: Int) {
        val clamped = count.coerceAtLeast(0)
        if (waitingCount != clamped) {
            waitingCount = clamped
            publishStateLocked()
        }
    }

    /**
     * Backward-compatible shortcut recording total chunk duration when sub-phase timings aren't provided.
     */
    @Synchronized
    fun recordChunkLatency(latencyMs: Long, nowMs: Long = System.currentTimeMillis()) {
        recordChunkMetrics(
            chunkTransferMs = latencyMs,
            serverResponseMs = -1L,
            networkLatencyMs = -1L,
            storageReadMs = -1L,
            isRetry = false,
            nowMs = nowMs
        )
    }

    /**
     * Records decomposed timing measurements for a completed chunk upload and evaluates
     * adaptive concurrency with percentiles, hysteresis, and gradual -1/+1 stepping.
     */
    @Synchronized
    fun recordChunkMetrics(
        chunkTransferMs: Long,
        serverResponseMs: Long = -1L,
        networkLatencyMs: Long = -1L,
        storageReadMs: Long = -1L,
        isRetry: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (chunkTransferMs >= 0L) pushSample(chunkTransferWindow, chunkTransferMs)
        if (serverResponseMs >= 0L) pushSample(serverResponseWindow, serverResponseMs)
        if (networkLatencyMs >= 0L) pushSample(networkLatencyWindow, networkLatencyMs)
        if (storageReadMs >= 0L) pushSample(storageReadWindow, storageReadMs)
        pushOutcome(OutcomeSample(isTimeout = false, isRetry = isRetry, isServerThrottle = false))
        if (!isRetry) consecutiveErrors = 0

        evaluateAdaptiveStateLocked(nowMs)
        publishStateLocked(nowMs)
    }

    @Synchronized
    fun recordSessionCreateLatency(latencyMs: Long, errno: Int = 0, nowMs: Long = System.currentTimeMillis()) {
        if (latencyMs >= 0L) pushSample(sessionCreateWindow, latencyMs)
        when (errno) {
            31355 -> recordSessionErrorInternal("PRECREATE errno=31355", nowMs)
            4000023, 4000020 -> recordServerThrottleInternal("PRECREATE errno=$errno", nowMs)
        }
        publishStateLocked(nowMs)
    }

    @Synchronized
    fun recordMergeLatency(latencyMs: Long, errno: Int = 0, httpStatus: Int = 200, nowMs: Long = System.currentTimeMillis()) {
        if (latencyMs >= 0L) pushSample(mergeLatencyWindow, latencyMs)
        if (errno == 31355) {
            // Session expired/invalid — NEVER trigger global server throttling
            recordSessionErrorInternal("MERGE errno=31355 http=$httpStatus", nowMs)
        } else if (httpStatus == 429 || httpStatus >= 500) {
            recordServerThrottleInternal("MERGE http=$httpStatus errno=$errno", nowMs)
        } else if (latencyMs > MERGE_LATENCY_WARN_MS && httpStatus in 200..299 && errno == 0) {
            // Slow merge hints at server processing delay — hold concurrency without stepping up
            serverThrottleUntilMs = maxOf(serverThrottleUntilMs, nowMs + RECOVERY_STEP_COOLDOWN_MS)
        }
        publishStateLocked(nowMs)
    }

    /**
     * Records an upload-session lifecycle error (e.g., TeraBox errno=31355 or stale uploadId).
     * Explicitly separated from [recordServerThrottle]: never reduces global adaptiveCap or
     * sets serverThrottleUntilMs, so healthy parallel uploads continue unimpeded.
     */
    @Synchronized
    fun recordSessionError(detail: String = "", nowMs: Long = System.currentTimeMillis()) {
        recordSessionErrorInternal(detail, nowMs)
        publishStateLocked(nowMs)
    }

    private fun recordSessionErrorInternal(detail: String, nowMs: Long) {
        sessionErrorCount++
        pushOutcome(OutcomeSample(isTimeout = false, isRetry = false, isServerThrottle = false))
        runCatching {
            AppEventLogger.warn(
                EventCategory.CLOUD,
                "Upload session error (isolated from global throttling): ${detail.take(120)}"
            )
        }
    }

    @Synchronized
    fun recordServerThrottle(detail: String = "", nowMs: Long = System.currentTimeMillis()) {
        recordServerThrottleInternal(detail, nowMs)
        publishStateLocked(nowMs)
    }

    private fun recordServerThrottleInternal(detail: String, nowMs: Long) {
        serverThrottleCount++
        pushOutcome(OutcomeSample(isTimeout = false, isRetry = true, isServerThrottle = true))
        val prevEff = computeEffectiveConcurrencyLocked(nowMs)
        serverThrottleUntilMs = maxOf(serverThrottleUntilMs, nowMs + SERVER_THROTTLE_HOLD_MS)
        healthyChunkStreak = 0
        elevatedStreak++

        // Step down gradually by 1 slot on server throttling (never jump 4 -> 1 abruptly unless repeated)
        if (prevEff > MIN_CONCURRENCY && (nowMs - lastStepChangeMs >= 5_000L || lastStepChangeMs == 0L)) {
            adaptiveCap = (adaptiveCap - 1).coerceIn(MIN_CONCURRENCY, configuredMax)
            activeThrottleReason = UploadThrottleReason.SERVER_THROTTLING
            lastStepChangeMs = nowMs
            val newEff = computeEffectiveConcurrencyLocked(nowMs)
            logTransition(prevEff, newEff, UploadThrottleReason.SERVER_THROTTLING.name, detail.take(100))
        } else if (!isMemoryThrottledLocked(nowMs)) {
            activeThrottleReason = UploadThrottleReason.SERVER_THROTTLING
        }
    }

    @Synchronized
    fun recordRetryAttempt(isTimeout: Boolean = false, detail: String = "", nowMs: Long = System.currentTimeMillis()) {
        pushOutcome(OutcomeSample(isTimeout = isTimeout, isRetry = true, isServerThrottle = false))
        if (isTimeout) {
            recordNetworkError(detail.ifBlank { "timeout" }, nowMs)
        } else {
            evaluateAdaptiveStateLocked(nowMs)
            publishStateLocked(nowMs)
        }
    }

    /**
     * Signals socket closure / timeout during upload chunk transfer.
     * Avoids overreacting to a single transient blip when configured > 2 by stepping down
     * gradually by 1 slot; repeated consecutive errors step down further.
     */
    @Synchronized
    fun recordNetworkError(detail: String = "", nowMs: Long = System.currentTimeMillis()) {
        val prevEff = computeEffectiveConcurrencyLocked(nowMs)
        consecutiveErrors++
        healthyChunkStreak = 0
        elevatedStreak++
        pushOutcome(OutcomeSample(isTimeout = true, isRetry = true, isServerThrottle = false))

        val isTransientSingle = consecutiveErrors == 1 && configuredMax > 2
        if (!isTransientSingle || elevatedStreak >= HYSTERESIS_ELEVATED_STREAK) {
            networkThrottleUntilMs = maxOf(networkThrottleUntilMs, nowMs + ERROR_COOLDOWN_MS)
            val nextCap = (minOf(adaptiveCap, configuredMax) - 1).coerceIn(MIN_CONCURRENCY, configuredMax)
            if (nextCap < adaptiveCap || activeThrottleReason == UploadThrottleReason.NONE) {
                adaptiveCap = nextCap
                lastStepChangeMs = nowMs
            }
            if (!isMemoryThrottledLocked(nowMs) && !isServerThrottledLocked(nowMs)) {
                activeThrottleReason = UploadThrottleReason.NETWORK_ERRORS
            }
            val newEff = computeEffectiveConcurrencyLocked(nowMs)
            if (newEff != prevEff) {
                logTransition(prevEff, newEff, activeThrottleReason.name, detail.take(100))
            }
        }
        publishStateLocked(nowMs)
    }

    /**
     * Legacy overload when caller doesn't supply RAM telemetry.
     */
    @Suppress("DEPRECATION")
    @Synchronized
    fun onMemoryTrim(level: Int, nowMs: Long = System.currentTimeMillis()) {
        onMemoryTrim(
            level = level,
            availRamMb = -1L,
            pssMb = -1L,
            rssMb = -1L,
            nativeHeapMb = -1L,
            totalRamMb = -1L,
            nowMs = nowMs
        )
    }

    /**
     * Memory-aware handler for ComponentCallbacks2.onTrimMemory().
     * Distinguishes isolated Android trim callbacks on healthy RAM from genuine memory pressure:
     * - If actual telemetry confirms healthy RAM (free >= 500 MB and PSS <= 260 MB, ratio < 0.25):
     *   do NOT hard-clamp 4 -> 1; require repeated trim streak >= 2 and step down by at most 1.
     * - If genuine critical pressure (free in 1..349 MB, PSS >= 400 MB, or PSS/total >= 0.30):
     *   clamp immediately to 1 slot.
     */
    @Suppress("DEPRECATION")
    @Synchronized
    fun onMemoryTrim(
        level: Int,
        availRamMb: Long,
        pssMb: Long,
        rssMb: Long = -1L,
        nativeHeapMb: Long = -1L,
        totalRamMb: Long = -1L,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (level < ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) return
        trimCallbackCount++
        val prevEff = computeEffectiveConcurrencyLocked(nowMs)
        val hasTelemetry = availRamMb > 0L || pssMb > 0L
        val pssRatio = if (totalRamMb > 0L && pssMb > 0L) pssMb.toFloat() / totalRamMb.toFloat() else 0f
        val genuineCriticalPressure = if (hasTelemetry) {
            (availRamMb in 1L..349L) || pssMb >= 400L || pssRatio >= 0.30f
        } else {
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        }
        val healthyRam = hasTelemetry &&
            (availRamMb >= 500L || availRamMb <= 0L) &&
            (pssMb in 0L..260L || pssMb < 0L) &&
            pssRatio < 0.25f

        val memSummary = "level=$level avail=${availRamMb}MB pss=${pssMb}MB rss=${rssMb}MB native=${nativeHeapMb}MB total=${totalRamMb}MB"
        if (healthyRam) {
            trimStreakOnHealthyRam++
            if (trimStreakOnHealthyRam < 2) {
                // Isolated callback while RAM is healthy — keep active concurrency intact
                publishStateLocked(nowMs)
                return
            }
            // Repeated trim callbacks even with healthy RAM: step down gently by 1 (never 4 -> 1)
            trimStreakOnHealthyRam = 0
            memoryThrottleUntilMs = maxOf(memoryThrottleUntilMs, nowMs + MEMORY_COOLDOWN_MS / 2L)
            healthyChunkStreak = 0
            activeThrottleReason = UploadThrottleReason.LOW_MEMORY
            adaptiveCap = (minOf(adaptiveCap, configuredMax) - 1).coerceIn(MIN_CONCURRENCY, configuredMax)
            lastStepChangeMs = nowMs
            val newEff = computeEffectiveConcurrencyLocked(nowMs)
            if (newEff != prevEff) {
                logTransition(prevEff, newEff, UploadThrottleReason.LOW_MEMORY.name, "repeated trim on healthy RAM ($memSummary)")
            }
            publishStateLocked(nowMs)
            return
        }

        trimStreakOnHealthyRam = 0
        memoryThrottleUntilMs = maxOf(memoryThrottleUntilMs, nowMs + MEMORY_COOLDOWN_MS)
        healthyChunkStreak = 0
        activeThrottleReason = UploadThrottleReason.LOW_MEMORY
        if (genuineCriticalPressure) {
            memoryHardClampToOne = true
            adaptiveCap = MIN_CONCURRENCY
        } else {
            adaptiveCap = (minOf(adaptiveCap, configuredMax) - 1).coerceIn(MIN_CONCURRENCY, configuredMax)
        }
        lastStepChangeMs = nowMs
        val newEff = computeEffectiveConcurrencyLocked(nowMs)
        if (newEff != prevEff) {
            logTransition(prevEff, newEff, UploadThrottleReason.LOW_MEMORY.name, "onTrimMemory($memSummary, critical=$genuineCriticalPressure)")
        }
        publishStateLocked(nowMs)
    }

    private fun evaluateAdaptiveStateLocked(nowMs: Long) {
        val transferStats = computeStats(chunkTransferWindow)
        val serverStats = computeStats(serverResponseWindow)
        val storageStats = computeStats(storageReadWindow)
        val (timeoutRate, retryRate) = computeOutcomeRates()

        val hasEnoughLatencySamples = transferStats.count >= MIN_SAMPLES_FOR_LATENCY_DECISION
        val serverSlow = serverStats.count >= 3 &&
            (serverStats.p95Ms > SERVER_RESPONSE_WARN_MS || serverStats.avgMs > SERVER_RESPONSE_WARN_MS)
        val storageSlow = storageStats.count >= 3 &&
            storageStats.p95Ms > STORAGE_READ_WARN_MS &&
            (serverStats.count < 3 || serverStats.avgMs < SERVER_RESPONSE_WARN_MS)
        val networkSlow = hasEnoughLatencySamples &&
            transferStats.p95Ms > HIGH_LATENCY_THRESHOLD_MS &&
            transferStats.avgMs > HIGH_LATENCY_THRESHOLD_MS
        val serverAckHealthy = serverStats.count >= 3 && serverStats.p95Ms <= SERVER_RESPONSE_WARN_MS
        val highErrorRate = outcomeWindow.size >= 5 &&
            (timeoutRate >= TIMEOUT_RATE_STEP_DOWN || retryRate >= RETRY_RATE_STEP_DOWN)

        val elevatedNow = serverSlow || storageSlow || networkSlow || highErrorRate

        if (elevatedNow) {
            elevatedStreak++
            healthyChunkStreak = 0

            val detectedReason = when {
                isMemoryThrottledLocked(nowMs) -> UploadThrottleReason.LOW_MEMORY
                serverSlow || (isServerThrottledLocked(nowMs) && !serverAckHealthy) -> UploadThrottleReason.SERVER_THROTTLING
                storageSlow -> UploadThrottleReason.STORAGE_SLOW
                highErrorRate -> UploadThrottleReason.NETWORK_ERRORS
                else -> UploadThrottleReason.HIGH_LATENCY
            }

            // Hysteresis: do not react to a single slow chunk
            if (elevatedStreak >= HYSTERESIS_ELEVATED_STREAK) {
                if (detectedReason == UploadThrottleReason.SERVER_THROTTLING) {
                    serverThrottleUntilMs = maxOf(serverThrottleUntilMs, nowMs + SERVER_THROTTLE_HOLD_MS)
                } else {
                    networkThrottleUntilMs = maxOf(networkThrottleUntilMs, nowMs + ERROR_COOLDOWN_MS)
                }
                val prevEff = computeEffectiveConcurrencyLocked(nowMs)
                if (prevEff > MIN_CONCURRENCY && (lastStepChangeMs == 0L || nowMs - lastStepChangeMs >= RECOVERY_STEP_COOLDOWN_MS / 2L)) {
                    adaptiveCap = (minOf(adaptiveCap, configuredMax) - 1).coerceIn(MIN_CONCURRENCY, configuredMax)
                    activeThrottleReason = detectedReason
                    lastStepChangeMs = nowMs
                    val newEff = computeEffectiveConcurrencyLocked(nowMs)
                    if (newEff != prevEff) {
                        logTransition(
                            prevEff,
                            newEff,
                            detectedReason.name,
                            "xferP95=${transferStats.p95Ms}ms srvP95=${serverStats.p95Ms}ms ioP95=${storageStats.p95Ms}ms to=${pct(timeoutRate)} retry=${pct(retryRate)}"
                        )
                    }
                } else if (!isMemoryThrottledLocked(nowMs)) {
                    activeThrottleReason = detectedReason
                }
            }
        } else {
            elevatedStreak = 0
            val lastTransfer = chunkTransferWindow.peekLast() ?: 0L
            val lastServer = serverResponseWindow.peekLast() ?: 0L
            val transferHealthy = lastTransfer in 0L..(HIGH_LATENCY_THRESHOLD_MS * 3L / 4L)
            val serverHealthy = serverResponseWindow.isEmpty() || lastServer <= SERVER_RESPONSE_WARN_MS * 3L / 4L
            if (transferHealthy && serverHealthy) {
                healthyChunkStreak++
                tryGradualRecoveryLocked(nowMs)
            }
        }
    }

    private fun tryGradualRecoveryLocked(nowMs: Long) {
        // NEVER increase concurrency while server-side throttling hold is active
        if (isServerThrottledLocked(nowMs)) return
        if (isMemoryThrottledLocked(nowMs)) return
        if (isNetworkThrottledLocked(nowMs)) return
        if (adaptiveCap >= configuredMax) {
            activeThrottleReason = UploadThrottleReason.NONE
            memoryHardClampToOne = false
            return
        }
        val cooldownMet = lastStepChangeMs == 0L || nowMs - lastStepChangeMs >= RECOVERY_STEP_COOLDOWN_MS
        if (healthyChunkStreak >= RECOVERY_HEALTHY_CHUNKS && cooldownMet) {
            val prevEff = computeEffectiveConcurrencyLocked(nowMs)
            adaptiveCap = (adaptiveCap + 1).coerceAtMost(configuredMax)
            healthyChunkStreak = 0
            lastStepChangeMs = nowMs
            memoryHardClampToOne = false
            if (adaptiveCap >= configuredMax) {
                activeThrottleReason = UploadThrottleReason.NONE
            }
            val newEff = computeEffectiveConcurrencyLocked(nowMs)
            if (newEff != prevEff) {
                logTransition(prevEff, newEff, "RECOVERY", "gradual step-up after healthy streak")
            }
        }
    }

    /**
     * Immediate handoff notification invoked by TorrentCloudService as soon as a file reaches
     * DOWNLOAD_COMPLETE. Enqueues unique WorkManager work without blocking the torrent downloader.
     */
    fun onFileReadyForUpload(
        context: Context,
        infoHash: String,
        fileIndex: Int,
        torrentId: String,
        transferId: String,
        driveId: String,
        remotePath: String,
        localPath: String,
        requiresWifi: Boolean = false
    ) {
        TorrentFileUploadWorker.enqueueUnique(
            context = context,
            infoHash = infoHash,
            fileIndex = fileIndex,
            torrentId = torrentId,
            transferId = transferId,
            driveId = driveId,
            remotePath = remotePath,
            localPath = localPath,
            requiresWifi = requiresWifi
        )
    }

    @Synchronized
    fun tickRecovery(nowMs: Long = System.currentTimeMillis()) {
        val prevEff = computeEffectiveConcurrencyLocked(nowMs)
        val prevReason = activeThrottleReason

        if (!isMemoryThrottledLocked(nowMs)) {
            memoryHardClampToOne = false
        }

        if (!isMemoryThrottledLocked(nowMs) && !isServerThrottledLocked(nowMs) && !isNetworkThrottledLocked(nowMs)) {
            if (adaptiveCap < configuredMax) {
                val cooldownMet = lastStepChangeMs == 0L || nowMs - lastStepChangeMs >= RECOVERY_STEP_COOLDOWN_MS
                if (cooldownMet) {
                    // Gradual restoration (+1 slot per recovery window)
                    adaptiveCap = (adaptiveCap + 1).coerceAtMost(configuredMax)
                    lastStepChangeMs = nowMs
                    if (adaptiveCap >= configuredMax) {
                        activeThrottleReason = UploadThrottleReason.NONE
                    }
                }
            } else {
                activeThrottleReason = UploadThrottleReason.NONE
            }
        } else if (isMemoryThrottledLocked(nowMs)) {
            activeThrottleReason = UploadThrottleReason.LOW_MEMORY
        } else if (isServerThrottledLocked(nowMs)) {
            activeThrottleReason = UploadThrottleReason.SERVER_THROTTLING
        } else if (isNetworkThrottledLocked(nowMs) && activeThrottleReason == UploadThrottleReason.LOW_MEMORY) {
            activeThrottleReason = UploadThrottleReason.NETWORK_ERRORS
        }

        val newEff = computeEffectiveConcurrencyLocked(nowMs)
        if (newEff != prevEff) {
            logTransition(prevEff, newEff, "RECOVERY_TICK", "gradual restoration")
        }
        if (newEff != prevEff || prevReason != activeThrottleReason) {
            publishStateLocked(nowMs)
        }
    }

    @Synchronized
    fun resetForTest(defaultMax: Int = DEFAULT_MAX_CONCURRENCY) {
        configuredMax = defaultMax.coerceIn(MIN_CONCURRENCY, MAX_CONCURRENCY)
        adaptiveCap = configuredMax
        uploadBandwidthLimitKbps = 0
        activeSlotMap.clear()
        chunkTransferWindow.clear()
        serverResponseWindow.clear()
        networkLatencyWindow.clear()
        sessionCreateWindow.clear()
        mergeLatencyWindow.clear()
        storageReadWindow.clear()
        outcomeWindow.clear()
        elevatedStreak = 0
        healthyChunkStreak = 0
        consecutiveErrors = 0
        trimStreakOnHealthyRam = 0
        lastStepChangeMs = 0L
        networkThrottleUntilMs = 0L
        serverThrottleUntilMs = 0L
        memoryThrottleUntilMs = 0L
        memoryHardClampToOne = false
        activeThrottleReason = UploadThrottleReason.NONE
        serverThrottleCount = 0
        sessionErrorCount = 0
        trimCallbackCount = 0
        waitingCount = 0
        queuedSinceByFile.clear()
        _state.value = UploadSchedulerState(
            configuredMaxConcurrency = configuredMax,
            effectiveMaxConcurrency = configuredMax
        )
    }

    private fun computeEffectiveConcurrencyLocked(nowMs: Long): Int {
        if (memoryHardClampToOne && isMemoryThrottledLocked(nowMs)) return MIN_CONCURRENCY
        val clamped = adaptiveCap.coerceIn(MIN_CONCURRENCY, configuredMax)
        val anyThrottle = isMemoryThrottledLocked(nowMs) || isServerThrottledLocked(nowMs) || isNetworkThrottledLocked(nowMs)
        return if (anyThrottle) clamped.coerceAtMost(configuredMax) else clamped
    }

    private fun isNetworkThrottledLocked(nowMs: Long): Boolean = nowMs < networkThrottleUntilMs
    private fun isServerThrottledLocked(nowMs: Long): Boolean = nowMs < serverThrottleUntilMs
    private fun isMemoryThrottledLocked(nowMs: Long): Boolean = nowMs < memoryThrottleUntilMs

    private fun pushSample(window: ArrayDeque<Long>, value: Long) {
        val clamped = value.coerceAtLeast(0L)
        if (window.size >= MAX_LATENCY_SAMPLES) window.removeFirst()
        window.addLast(clamped)
    }

    private fun pushOutcome(sample: OutcomeSample) {
        if (outcomeWindow.size >= MAX_OUTCOME_SAMPLES) outcomeWindow.removeFirst()
        outcomeWindow.addLast(sample)
    }

    private fun computeOutcomeRates(): Pair<Float, Float> {
        if (outcomeWindow.isEmpty()) return 0f to 0f
        var timeouts = 0
        var retries = 0
        for (o in outcomeWindow) {
            if (o.isTimeout) timeouts++
            if (o.isRetry) retries++
        }
        val n = outcomeWindow.size.toFloat()
        return (timeouts / n) to (retries / n)
    }

    private fun buildTelemetryLocked(nowMs: Long): UploadThrottleTelemetry {
        val (timeoutRate, retryRate) = computeOutcomeRates()
        val xfer = computeStats(chunkTransferWindow)
        val srv = computeStats(serverResponseWindow)
        val net = computeStats(networkLatencyWindow)
        val sess = computeStats(sessionCreateWindow)
        val merge = computeStats(mergeLatencyWindow)
        val io = computeStats(storageReadWindow)
        return UploadThrottleTelemetry(
            chunkTransfer = xfer,
            serverResponse = srv,
            networkLatency = net,
            sessionCreate = sess,
            mergeLatency = merge,
            storageRead = io,
            timeoutRate = timeoutRate,
            retryRate = retryRate,
            serverThrottleEvents = serverThrottleCount,
            sessionErrorEvents = sessionErrorCount,
            trimCallbackEvents = trimCallbackCount,
            dominantBottleneck = activeThrottleReason.name,
            serverThrottleHoldActive = isServerThrottledLocked(nowMs)
        )
    }

    private fun logTransition(prev: Int, next: Int, reason: String, detail: String) {
        val telemetry = buildTelemetryLocked(System.currentTimeMillis())
        runCatching {
            AppEventLogger.warn(
                EventCategory.CLOUD,
                "Adaptive upload concurrency $prev -> $next (cfg=$configuredMax) [$reason]: $detail"
            )
            BlackBoxLogger.logConcurrencyChange(
                previousEffective = prev,
                newEffective = next,
                configuredMax = configuredMax,
                reason = reason,
                detail = detail,
                extraMeta = mapOf(
                    "transfer_p95_ms" to telemetry.chunkTransfer.p95Ms,
                    "server_p95_ms" to telemetry.serverResponse.p95Ms,
                    "storage_p95_ms" to telemetry.storageRead.p95Ms,
                    "timeout_rate" to telemetry.timeoutRate,
                    "retry_rate" to telemetry.retryRate
                )
            )
            BlackBoxLogger.logStructured(
                eventName = DiagnosticEventNames.UPLOAD_CONCURRENCY_CHANGED,
                severity = if (next < prev) DiagnosticSeverity.WARN else DiagnosticSeverity.INFO,
                category = BlackBoxCategory.SYSTEM,
                component = "UPLOAD_SCHEDULER",
                operation = "concurrency_adjust",
                outcome = DiagnosticOutcome.UPDATED,
                reasonCode = reason,
                previousState = "slots=$prev",
                newState = "slots=$next",
                message = "Concurrency $prev -> $next (cfg=$configuredMax) reason=$reason",
                meta = mapOf(
                    "prev_eff" to prev,
                    "new_eff" to next,
                    "cfg" to configuredMax,
                    "timeout_rate" to telemetry.timeoutRate,
                    "retry_rate" to telemetry.retryRate
                )
            )
        }
    }

    private fun pct(rate: Float): String = "${(rate * 100f).toInt()}%"

    internal fun computeStats(samples: Collection<Long>): LatencyStats {
        if (samples.isEmpty()) return LatencyStats()
        val sorted = samples.toLongArray()
        sorted.sort()
        var sum = 0L
        for (v in sorted) sum += v
        val avg = sum / sorted.size
        val p50 = percentileOfSorted(sorted, 0.50)
        val p95 = percentileOfSorted(sorted, 0.95)
        return LatencyStats(count = sorted.size, avgMs = avg, p50Ms = p50, p95Ms = p95)
    }

    private fun percentileOfSorted(sorted: LongArray, fraction: Double): Long {
        if (sorted.isEmpty()) return 0L
        val idx = (((sorted.size - 1) * fraction).toInt()).coerceIn(0, sorted.size - 1)
        return sorted[idx]
    }

    private fun publishStateLocked(nowMs: Long = System.currentTimeMillis()) {
        val effective = computeEffectiveConcurrencyLocked(nowMs)
        val telemetry = buildTelemetryLocked(nowMs)
        val slots = activeSlotMap.values.toList()
        val totalSpeed = slots.sumOf { it.speedBps }
        val displayReason = if (effective < configuredMax || activeThrottleReason != UploadThrottleReason.NONE) {
            activeThrottleReason
        } else {
            UploadThrottleReason.NONE
        }
        _state.update {
            UploadSchedulerState(
                configuredMaxConcurrency = configuredMax,
                effectiveMaxConcurrency = effective,
                activeSlots = slots,
                waitingCount = waitingCount,
                totalUploadSpeedBps = totalSpeed,
                throttleReason = displayReason,
                avgChunkLatencyMs = telemetry.chunkTransfer.avgMs,
                telemetry = telemetry
            )
        }
    }
}
