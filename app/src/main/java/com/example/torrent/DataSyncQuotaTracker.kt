package com.example.torrent

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import java.util.concurrent.ConcurrentHashMap

enum class DataSyncComponent(val label: String) {
    TORRENT_ENGINE("TorrentCloudService"),
    AUTO_UPLOAD_WORKER("AutoUploadWorker"),
    BACKUP_WORKER("BackupWorker")
}

data class DataSyncQuotaSnapshot(
    val usedSharedMs: Long,
    val remainingBudgetMs: Long,
    val budgetLimitMs: Long,
    val activeComponents: Set<DataSyncComponent>,
    val perComponentMs: Map<DataSyncComponent, Long>,
    val lastForegroundResetMs: Long,
    val isApproachingLimit: Boolean,
    val isBudgetExhausted: Boolean,
    val isEstimatedOnly: Boolean = true,
    val osTimeoutObserved: Boolean = false,
    val lastLaunchRejectedMs: Long = 0L,
    val lastLaunchRejectionReason: String = ""
)

/**
 * Internal **estimate and diagnostic tracker** for shared Android 15+ (API 35+) `dataSync`
 * foreground-service usage across app components (`TorrentCloudService`, `AutoUploadWorker`,
 * `BackupWorker`).
 *
 * IMPORTANT: This tracker is NOT the source of truth for Android's quota and NEVER guarantees
 * that Android will permit another foreground-service launch.
 *
 * Accurate platform semantics:
 * - Android 11–14 (API 30–34): There is no 6-hour `dataSync` timeout, but background execution
 *   is NOT guaranteed unlimited (Doze, App Standby, OEM battery killers, memory pressure, and
 *   Android 12+ background FGS launch restrictions still apply).
 * - Android 15+ (API 35+): A shared 6-hour-per-24-hour `dataSync` allowance applies across
 *   every `dataSync` FGS in the app (wall-clock union of intervals, not double-counted).
 *   Bringing the app to the foreground resets the OS allowance.
 * - `Service.onTimeout()` is the authoritative OS timeout signal; this tracker may underestimate
 *   or lag actual OS usage (for example across force-stops, crashes, or OS-enforced suspensions).
 */
object DataSyncQuotaTracker {
    const val BUDGET_LIMIT_MS: Long = 6L * 60L * 60L * 1000L // 6 hours
    const val ROLLING_WINDOW_MS: Long = 24L * 60L * 60L * 1000L // 24 hours
    const val URGENT_CHECKPOINT_THRESHOLD_MS: Long = 5L * 60L * 1000L // 5 min before 6h limit

    private const val PREFS_NAME = "galii_datasync_quota"
    private const val KEY_INTERVALS = "intervals_v1"
    private const val KEY_LAST_FG_RESET = "last_fg_reset_ms"
    private const val KEY_LAST_TIMEOUT_MS = "last_timeout_ms"
    private const val KEY_OS_TIMEOUT_OBSERVED = "os_timeout_observed"
    private const val KEY_LAST_REJECT_MS = "last_launch_rejected_ms"
    private const val KEY_LAST_REJECT_REASON = "last_launch_rejected_reason"

    private data class RecordedInterval(
        val component: DataSyncComponent,
        val startMs: Long,
        val endMs: Long
    )

    private val lock = Any()
    private val activeStarts = ConcurrentHashMap<DataSyncComponent, Long>()
    private val recordedIntervals = mutableListOf<RecordedInterval>()

    @Volatile
    private var lastForegroundResetMs: Long = 0L

    @Volatile
    private var lastTimeoutMs: Long = 0L

    @Volatile
    private var osTimeoutObserved: Boolean = false

    @Volatile
    private var lastLaunchRejectedMs: Long = 0L

    @Volatile
    private var lastLaunchRejectionReason: String = ""

    @Volatile
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        val appCtx = context.applicationContext ?: return
        synchronized(lock) {
            if (prefs != null) return
            val sp = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs = sp
            lastForegroundResetMs = sp.getLong(KEY_LAST_FG_RESET, 0L)
            lastTimeoutMs = sp.getLong(KEY_LAST_TIMEOUT_MS, 0L)
            osTimeoutObserved = sp.getBoolean(KEY_OS_TIMEOUT_OBSERVED, false)
            lastLaunchRejectedMs = sp.getLong(KEY_LAST_REJECT_MS, 0L)
            lastLaunchRejectionReason = sp.getString(KEY_LAST_REJECT_REASON, "").orEmpty()
            val raw = sp.getString(KEY_INTERVALS, "").orEmpty()
            recordedIntervals.clear()
            if (raw.isNotBlank()) {
                for (entry in raw.split(';')) {
                    val parts = entry.split(',')
                    if (parts.size != 3) continue
                    val comp = runCatching { DataSyncComponent.valueOf(parts[0]) }.getOrNull() ?: continue
                    val start = parts[1].toLongOrNull() ?: continue
                    val end = parts[2].toLongOrNull() ?: continue
                    if (end > start) {
                        recordedIntervals.add(RecordedInterval(comp, start, end))
                    }
                }
            }
            pruneLocked(System.currentTimeMillis())
        }
    }

    fun onAppEnteredForeground(nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            // Close and restart active background intervals cleanly at the foreground reset boundary
            for ((comp, start) in activeStarts.entries.toList()) {
                if (nowMs > start) {
                    recordedIntervals.add(RecordedInterval(comp, start, nowMs))
                    activeStarts[comp] = nowMs
                }
            }
            lastForegroundResetMs = nowMs
            osTimeoutObserved = false
            pruneLocked(nowMs)
            persistLocked()
        }
    }

    fun onSessionStarted(component: DataSyncComponent, nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            if (!activeStarts.containsKey(component)) {
                activeStarts[component] = nowMs
            }
        }
    }

    fun onSessionStopped(component: DataSyncComponent, nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            val start = activeStarts.remove(component) ?: return
            if (nowMs > start) {
                recordedIntervals.add(RecordedInterval(component, start, nowMs))
                pruneLocked(nowMs)
                persistLocked()
            }
        }
    }

    /**
     * Records an OS foreground-service start rejection (e.g. `ForegroundServiceStartNotAllowedException`),
     * even when our internal estimate still shows remaining allowance.
     */
    fun onForegroundStartRejected(
        component: DataSyncComponent,
        reason: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        synchronized(lock) {
            activeStarts.remove(component)
            lastLaunchRejectedMs = nowMs
            lastLaunchRejectionReason = reason.take(180)
            persistLocked()
        }
        com.example.diagnostics.BlackBoxLogger.logStructured(
            eventName = com.example.diagnostics.DiagnosticEventNames.FGS_START_REJECTED,
            severity = com.example.diagnostics.DiagnosticSeverity.WARN,
            category = com.example.diagnostics.BlackBoxCategory.SYSTEM,
            component = component.label,
            operation = "start_fgs",
            outcome = com.example.diagnostics.DiagnosticOutcome.BLOCKED,
            reasonCode = "os_rejected",
            message = "FGS start rejected for ${component.label}",
            meta = mapOf("reason" to reason.take(140))
        )
    }

    /**
     * Records the authoritative OS `Service.onTimeout()` signal. Marks the local estimate as
     * timeout-confirmed even if the tracked wall-clock duration was below 6 hours.
     */
    fun onTimeoutReceived(nowMs: Long = System.currentTimeMillis()): DataSyncQuotaSnapshot {
        val snap = synchronized(lock) {
            lastTimeoutMs = nowMs
            osTimeoutObserved = true
            val start = activeStarts.remove(DataSyncComponent.TORRENT_ENGINE)
            if (start != null && nowMs > start) {
                recordedIntervals.add(RecordedInterval(DataSyncComponent.TORRENT_ENGINE, start, nowMs))
            }
            pruneLocked(nowMs)
            persistLocked()
            snapshotLocked(nowMs)
        }
        com.example.diagnostics.BlackBoxLogger.logStructured(
            eventName = com.example.diagnostics.DiagnosticEventNames.FGS_TIMEOUT_OBSERVED,
            severity = com.example.diagnostics.DiagnosticSeverity.WARN,
            category = com.example.diagnostics.BlackBoxCategory.SYSTEM,
            component = "TorrentCloudService",
            operation = "os_on_timeout",
            outcome = com.example.diagnostics.DiagnosticOutcome.PAUSED,
            reasonCode = "os_timeout_callback",
            message = "Authoritative OS onTimeout received estUsed=${formatDurationCompact(snap.usedSharedMs)}",
            meta = mapOf("est_used_ms" to snap.usedSharedMs, "estimated_only" to true, "os_timeout_observed" to true)
        )
        return snap
    }

    fun lastTimeoutTimestampMs(): Long = lastTimeoutMs

    fun snapshot(nowMs: Long = System.currentTimeMillis()): DataSyncQuotaSnapshot {
        synchronized(lock) {
            pruneLocked(nowMs)
            return snapshotLocked(nowMs)
        }
    }

    /**
     * Accelerates `.fastresume` checkpointing to every 10s when our internal estimate suggests
     * approaching the 6-hour Android 15+ `dataSync` limit. Because the estimate can lag actual
     * OS usage, regular 30s `.fastresume` saves remain enabled at all times.
     */
    fun shouldCheckpointUrgently(
        nowMs: Long = System.currentTimeMillis(),
        sdkInt: Int = Build.VERSION.SDK_INT
    ): Boolean {
        if (sdkInt < 35) return false
        return snapshot(nowMs).isApproachingLimit
    }

    /**
     * Advisory policy for whether a background WorkManager worker should attempt to promote itself
     * to a `FOREGROUND_SERVICE_TYPE_DATA_SYNC` foreground service.
     *
     * Returning `true` does NOT guarantee Android permits the foreground-service launch; callers
     * MUST always catch `ForegroundServiceStartNotAllowedException` and fall back safely.
     *
     * On Android 15+ (API 35+), `dataSync` shares one 6-hour-per-24h allowance across the app,
     * so short/interruptible WorkManager jobs (`AutoUploadWorker`, `BackupWorker`) stay in
     * standard WorkManager execution windows instead of competing with `TorrentCloudService`.
     */
    fun shouldPromoteWorkerToDataSyncFgs(
        component: DataSyncComponent,
        sdkInt: Int = Build.VERSION.SDK_INT,
        isTorrentServiceRunning: Boolean = TorrentCloudService.isServiceRunning,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (component == DataSyncComponent.TORRENT_ENGINE) return true
        // Android 15+ shared 6-hour allowance: keep standard WorkManager jobs out of dataSync FGS
        if (sdkInt >= 35) return false
        // Android 11–14: no 6h timeout, but avoid redundant FGS contention when TorrentCloudService holds it
        if (isTorrentServiceRunning) return false
        val snap = snapshot(nowMs)
        return !snap.isBudgetExhausted && !snap.osTimeoutObserved
    }

    /**
     * Clears in-memory state (used by unit tests).
     */
    fun resetForTests() {
        synchronized(lock) {
            activeStarts.clear()
            recordedIntervals.clear()
            lastForegroundResetMs = 0L
            lastTimeoutMs = 0L
            osTimeoutObserved = false
            lastLaunchRejectedMs = 0L
            lastLaunchRejectionReason = ""
            prefs = null
        }
    }

    private fun effectiveWindowStart(nowMs: Long): Long {
        val rollingStart = nowMs - ROLLING_WINDOW_MS
        return maxOf(rollingStart, lastForegroundResetMs)
    }

    private fun pruneLocked(nowMs: Long) {
        val cutoff = nowMs - ROLLING_WINDOW_MS
        recordedIntervals.removeAll { it.endMs <= cutoff }
        if (recordedIntervals.size > 400) {
            recordedIntervals.sortBy { it.startMs }
            while (recordedIntervals.size > 400) {
                recordedIntervals.removeAt(0)
            }
        }
    }

    private fun snapshotLocked(nowMs: Long): DataSyncQuotaSnapshot {
        val windowStart = effectiveWindowStart(nowMs)
        val mergedRanges = mutableListOf<Pair<Long, Long>>()
        val perComponent = mutableMapOf<DataSyncComponent, Long>()
        DataSyncComponent.entries.forEach { perComponent[it] = 0L }

        fun addClipped(comp: DataSyncComponent, rawStart: Long, rawEnd: Long) {
            val s = maxOf(rawStart, windowStart)
            val e = minOf(rawEnd, nowMs)
            if (e <= s) return
            perComponent[comp] = (perComponent[comp] ?: 0L) + (e - s)
            mergedRanges.add(s to e)
        }

        for (iv in recordedIntervals) {
            addClipped(iv.component, iv.startMs, iv.endMs)
        }
        for ((comp, start) in activeStarts) {
            addClipped(comp, start, nowMs)
        }

        val sharedUsedMs = mergeDurationMs(mergedRanges)
        val remaining = (BUDGET_LIMIT_MS - sharedUsedMs).coerceAtLeast(0L)
        val exhausted = remaining == 0L || osTimeoutObserved
        return DataSyncQuotaSnapshot(
            usedSharedMs = sharedUsedMs,
            remainingBudgetMs = if (osTimeoutObserved) 0L else remaining,
            budgetLimitMs = BUDGET_LIMIT_MS,
            activeComponents = activeStarts.keys.toSet(),
            perComponentMs = perComponent.toMap(),
            lastForegroundResetMs = lastForegroundResetMs,
            isApproachingLimit = remaining <= URGENT_CHECKPOINT_THRESHOLD_MS || osTimeoutObserved,
            isBudgetExhausted = exhausted,
            isEstimatedOnly = true,
            osTimeoutObserved = osTimeoutObserved,
            lastLaunchRejectedMs = lastLaunchRejectedMs,
            lastLaunchRejectionReason = lastLaunchRejectionReason
        )
    }

    private fun mergeDurationMs(ranges: List<Pair<Long, Long>>): Long {
        if (ranges.isEmpty()) return 0L
        val sorted = ranges.sortedWith(compareBy({ it.first }, { it.second }))
        var total = 0L
        var curStart = sorted[0].first
        var curEnd = sorted[0].second
        for (i in 1 until sorted.size) {
            val (s, e) = sorted[i]
            if (s <= curEnd) {
                if (e > curEnd) curEnd = e
            } else {
                total += (curEnd - curStart)
                curStart = s
                curEnd = e
            }
        }
        total += (curEnd - curStart)
        return total
    }

    private fun persistLocked() {
        val sp = prefs ?: return
        val encoded = recordedIntervals.joinToString(";") { "${it.component.name},${it.startMs},${it.endMs}" }
        runCatching {
            sp.edit()
                .putString(KEY_INTERVALS, encoded)
                .putLong(KEY_LAST_FG_RESET, lastForegroundResetMs)
                .putLong(KEY_LAST_TIMEOUT_MS, lastTimeoutMs)
                .putBoolean(KEY_OS_TIMEOUT_OBSERVED, osTimeoutObserved)
                .putLong(KEY_LAST_REJECT_MS, lastLaunchRejectedMs)
                .putString(KEY_LAST_REJECT_REASON, lastLaunchRejectionReason)
                .apply()
        }
    }

    fun formatDurationCompact(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return when {
            hours > 0L -> "${hours}h ${mins}m"
            mins > 0L -> "${mins}m ${secs}s"
            else -> "${secs}s"
        }
    }
}
