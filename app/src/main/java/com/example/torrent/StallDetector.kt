package com.example.torrent

/**
 * Pure, unit-testable activity-aware stall decision engine for torrent downloads.
 *
 * Eliminates false STALL_RESTART cycles triggered solely by unchanged torrent-wide
 * completion percentages (for example after deleting completed files or changing
 * file priorities to IGNORE while libtorrent is still actively downloading).
 */
enum class StallDecision {
    COMPLETE,
    ERROR,
    HEALTHY,
    GRACE_PERIOD,
    NO_PEERS,
    NO_SEEDS,
    SOFT_RECOVERY,
    RESTART
}

data class StallCheckInput(
    val dlBps: Long,
    val totalWantedDone: Long,
    val totalWanted: Long,
    val lastProgressBytes: Long,
    val lastActiveMs: Long,
    val startedAtMs: Long,
    val lastPieceReceivedMs: Long,
    val numPeers: Int,
    val numSeeds: Int,
    val isFinished: Boolean,
    val hasError: Boolean,
    val isDownloadingState: Boolean,
    val softRecoveryAttempted: Boolean,
    val nowMs: Long,
    val gracePeriodMs: Long,
    val stallThresholdMs: Long,
    val minSpeedThresholdBps: Long,
    val minProgressDeltaBytes: Long = 1024L,
    val totalPayloadDownload: Long = 0L,
    val lastPayloadDownload: Long = 0L
)

data class StallCheckOutput(
    val decision: StallDecision,
    val updatedLastProgressBytes: Long,
    val updatedLastActiveMs: Long,
    val rebasedBytes: Boolean,
    val reason: String,
    val updatedLastPayloadDownload: Long = 0L
)

object StallDetector {

    fun evaluate(input: StallCheckInput): StallCheckOutput {
        if (input.isFinished || (input.totalWanted > 0L && input.totalWantedDone >= input.totalWanted)) {
            return StallCheckOutput(
                decision = StallDecision.COMPLETE,
                updatedLastProgressBytes = input.totalWantedDone,
                updatedLastActiveMs = input.nowMs,
                rebasedBytes = false,
                reason = "complete"
            )
        }
        if (input.hasError) {
            return StallCheckOutput(
                decision = StallDecision.ERROR,
                updatedLastProgressBytes = input.totalWantedDone,
                updatedLastActiveMs = input.lastActiveMs,
                rebasedBytes = false,
                reason = "error state"
            )
        }
        if (!input.isDownloadingState) {
            return StallCheckOutput(
                decision = StallDecision.HEALTHY,
                updatedLastProgressBytes = input.totalWantedDone,
                updatedLastActiveMs = input.nowMs,
                rebasedBytes = false,
                reason = "not downloading"
            )
        }

        // Rebase downward silently if totalWantedDone shrank (e.g. after deleting a completed file
        // or setting its priority to Priority.IGNORE) so it never looks like a stall.
        val rebased = input.totalWantedDone < input.lastProgressBytes
        val baseProgressBytes = if (rebased) input.totalWantedDone else input.lastProgressBytes
        val bytesAdvanced = input.totalWantedDone >= baseProgressBytes + input.minProgressDeltaBytes
        val payloadAdvanced = input.totalPayloadDownload > input.lastPayloadDownload &&
            input.totalPayloadDownload >= input.lastPayloadDownload + input.minProgressDeltaBytes
        val nextPayloadDownload = maxOf(input.totalPayloadDownload, input.lastPayloadDownload)
        val pieceRecentlyReceived = input.lastPieceReceivedMs > 0L &&
            (input.nowMs - input.lastPieceReceivedMs) < input.stallThresholdMs
        val activeSpeedHealthy = input.dlBps > 0L &&
            (input.minSpeedThresholdBps <= 0L || input.dlBps >= input.minSpeedThresholdBps)

        // Activity-aware health check: never declare a stall while actively downloading bytes,
        // receiving pieces, increasing totalPayloadDownload, or reporting healthy download speed.
        if (activeSpeedHealthy || bytesAdvanced || payloadAdvanced || (input.dlBps > 0L && pieceRecentlyReceived)) {
            val nextBytes = if (rebased || input.totalWantedDone > baseProgressBytes) {
                input.totalWantedDone
            } else {
                baseProgressBytes
            }
            val reason = when {
                activeSpeedHealthy && rebased -> "active speed (${input.dlBps / 1024L} KB/s), rebased bytes"
                activeSpeedHealthy -> "active speed (${input.dlBps / 1024L} KB/s)"
                payloadAdvanced -> "payload download increasing (+${input.totalPayloadDownload - input.lastPayloadDownload}B)"
                bytesAdvanced -> "bytes advanced (+${input.totalWantedDone - baseProgressBytes}B)"
                else -> "recent piece received"
            }
            return StallCheckOutput(
                decision = StallDecision.HEALTHY,
                updatedLastProgressBytes = nextBytes,
                updatedLastActiveMs = input.nowMs,
                rebasedBytes = rebased,
                reason = reason,
                updatedLastPayloadDownload = nextPayloadDownload
            )
        }

        // If bytes merely rebased without speed, update baseline and keep watching cleanly.
        val effectiveLastActiveMs = if (rebased) input.nowMs else input.lastActiveMs

        // Respect startup/post-recovery grace period.
        if (input.nowMs - input.startedAtMs < input.gracePeriodMs) {
            return StallCheckOutput(
                decision = StallDecision.GRACE_PERIOD,
                updatedLastProgressBytes = baseProgressBytes,
                updatedLastActiveMs = effectiveLastActiveMs,
                rebasedBytes = rebased,
                reason = "grace period"
            )
        }

        // Wait until the full inactivity threshold has elapsed before intervening.
        if (input.nowMs - effectiveLastActiveMs < input.stallThresholdMs) {
            return StallCheckOutput(
                decision = StallDecision.HEALTHY,
                updatedLastProgressBytes = baseProgressBytes,
                updatedLastActiveMs = effectiveLastActiveMs,
                rebasedBytes = rebased,
                reason = "within stall window"
            )
        }

        // Distinguish root causes before touching healthy peer connections.
        if (input.numPeers <= 0) {
            return StallCheckOutput(
                decision = StallDecision.NO_PEERS,
                updatedLastProgressBytes = baseProgressBytes,
                updatedLastActiveMs = effectiveLastActiveMs,
                rebasedBytes = rebased,
                reason = "no peers connected"
            )
        }

        if (input.numSeeds <= 0 && input.dlBps == 0L) {
            return StallCheckOutput(
                decision = StallDecision.NO_SEEDS,
                updatedLastProgressBytes = baseProgressBytes,
                updatedLastActiveMs = effectiveLastActiveMs,
                rebasedBytes = rebased,
                reason = "no seeds available (peers=${input.numPeers})"
            )
        }

        // Try lightweight reannounce/DHT refresh first before a disruptive pause/resume.
        if (!input.softRecoveryAttempted) {
            return StallCheckOutput(
                decision = StallDecision.SOFT_RECOVERY,
                updatedLastProgressBytes = baseProgressBytes,
                updatedLastActiveMs = input.nowMs,
                rebasedBytes = rebased,
                reason = "soft recovery (peers=${input.numPeers}, seeds=${input.numSeeds}, dl=${input.dlBps / 1024L} KB/s)"
            )
        }

        return StallCheckOutput(
            decision = StallDecision.RESTART,
            updatedLastProgressBytes = baseProgressBytes,
            updatedLastActiveMs = input.nowMs,
            rebasedBytes = rebased,
            reason = "prolonged stall after soft recovery (peers=${input.numPeers}, seeds=${input.numSeeds}, dl=${input.dlBps / 1024L} KB/s)"
        )
    }

    data class LowSpeedWatchdogInput(
        val isDownloading: Boolean,
        val isComplete: Boolean,
        val hasMetadata: Boolean,
        val dlBps: Long,
        val nowMs: Long,
        val startedAtMs: Long,
        val lowSpeedSinceMs: Long,
        val gracePeriodMs: Long,
        val minSpeedThresholdBps: Long,
        val lowSpeedDurationMs: Long,
        val numPeers: Int = -1,
        val numSeeds: Int = -1,
        val consecutiveRestarts: Int = 0,
        val lastRestartMs: Long = 0L
    )

    data class LowSpeedWatchdogOutput(
        val shouldRestart: Boolean,
        val updatedLowSpeedSinceMs: Long,
        val reason: String,
        val shouldReannounceOnly: Boolean = false,
        val backoffCooldownMs: Long = 0L
    )

    /**
     * Evaluates the user-configurable Low-Speed Auto-Restart watchdog rule:
     * - Only monitors active DOWNLOADING torrents with metadata synced and progress < 100%.
     * - Enforces an initial grace period after start/resume (default 15s).
     * - Brief dips reset immediately when download speed recovers >= minSpeedThresholdBps.
     * - When peers or seeds are unavailable (0 peers or 0 seeds with 0 B/s), prefers tracker/DHT
     *   re-announcement instead of disruptive pause/resume cycles.
     * - Applies exponential backoff cooldown between consecutive restarts (capped at 5 minutes).
     */
    fun evaluateLowSpeedWatchdog(input: LowSpeedWatchdogInput): LowSpeedWatchdogOutput {
        if (!input.isDownloading || input.isComplete || !input.hasMetadata) {
            return LowSpeedWatchdogOutput(
                shouldRestart = false,
                updatedLowSpeedSinceMs = 0L,
                reason = "not eligible for monitoring"
            )
        }
        if (input.nowMs - input.startedAtMs < input.gracePeriodMs) {
            return LowSpeedWatchdogOutput(
                shouldRestart = false,
                updatedLowSpeedSinceMs = 0L,
                reason = "initial grace period"
            )
        }
        if (input.dlBps >= input.minSpeedThresholdBps) {
            return LowSpeedWatchdogOutput(
                shouldRestart = false,
                updatedLowSpeedSinceMs = 0L,
                reason = "speed healthy (${input.dlBps / 1024L} KB/s >= ${input.minSpeedThresholdBps / 1024L} KB/s)"
            )
        }
        // On low-seed torrents (1..3 peers), never disrupt an actively transferring torrent (dlBps > 0)
        // with pause/resume cycles that drop fragile seeds.
        if (input.numPeers in 1..3 && input.dlBps > 0L) {
            return LowSpeedWatchdogOutput(
                shouldRestart = false,
                updatedLowSpeedSinceMs = 0L,
                reason = "active slow seed transfer (${input.dlBps / 1024L} KB/s, peers=${input.numPeers}) — preserving connection"
            )
        }
        val lowSince = if (input.lowSpeedSinceMs > 0L) input.lowSpeedSinceMs else input.nowMs
        val elapsedMs = (input.nowMs - lowSince).coerceAtLeast(0L)
        // For low-seed torrents (1..3 peers) at 0 B/s, require a full 5+ minutes before any restart.
        val requiredStallMs = if (input.numPeers in 1..3 && input.dlBps == 0L) {
            maxOf(input.lowSpeedDurationMs, LOW_SEED_ZERO_BPS_STALL_MS)
        } else {
            input.lowSpeedDurationMs
        }
        if (elapsedMs < requiredStallMs) {
            return LowSpeedWatchdogOutput(
                shouldRestart = false,
                updatedLowSpeedSinceMs = lowSince,
                reason = "low speed for ${elapsedMs / 1000L}s / ${requiredStallMs / 1000L}s"
            )
        }
        // Exponential backoff cooldown when previous restarts already happened
        if (input.consecutiveRestarts > 0 && input.lastRestartMs > 0L) {
            val shift = (input.consecutiveRestarts - 1).coerceIn(0, 5)
            val cooldownMs = (15_000L * (1L shl shift)).coerceAtMost(300_000L)
            val sinceLastRestart = (input.nowMs - input.lastRestartMs).coerceAtLeast(0L)
            if (sinceLastRestart < cooldownMs) {
                return LowSpeedWatchdogOutput(
                    shouldRestart = false,
                    updatedLowSpeedSinceMs = lowSince,
                    reason = "restart backoff cooldown (${sinceLastRestart / 1000L}s / ${cooldownMs / 1000L}s)",
                    shouldReannounceOnly = false,
                    backoffCooldownMs = cooldownMs
                )
            }
        }
        // Do NOT pause/resume a torrent that simply has no connected peers or no seeds available
        if (input.numPeers == 0) {
            return LowSpeedWatchdogOutput(
                shouldRestart = false,
                updatedLowSpeedSinceMs = input.nowMs,
                reason = "no connected peers — reannouncing tracker/DHT instead of pause/resume",
                shouldReannounceOnly = true
            )
        }
        if (input.numSeeds == 0 && input.dlBps == 0L) {
            return LowSpeedWatchdogOutput(
                shouldRestart = false,
                updatedLowSpeedSinceMs = input.nowMs,
                reason = "no seeds available (peers=${input.numPeers}) — reannouncing tracker/DHT instead of pause/resume",
                shouldReannounceOnly = true
            )
        }
        val nextShift = input.consecutiveRestarts.coerceIn(0, 5)
        val nextCooldownMs = (15_000L * (1L shl nextShift)).coerceAtMost(300_000L)
        return LowSpeedWatchdogOutput(
            shouldRestart = true,
            updatedLowSpeedSinceMs = 0L,
            reason = "speed ${input.dlBps / 1024L} KB/s < ${input.minSpeedThresholdBps / 1024L} KB/s for ${elapsedMs / 1000L}s",
            shouldReannounceOnly = false,
            backoffCooldownMs = nextCooldownMs
        )
    }

    const val LOW_SEED_ZERO_BPS_STALL_MS: Long = 5L * 60L * 1000L
}
