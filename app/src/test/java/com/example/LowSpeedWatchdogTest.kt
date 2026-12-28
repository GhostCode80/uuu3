package com.example

import com.example.data.AppPreferences
import com.example.diagnostics.AppEvent
import com.example.diagnostics.EventCategory
import com.example.diagnostics.EventLevel
import com.example.torrent.StallDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LowSpeedWatchdogTest {

    @Test
    fun appPreferencesHaveRequestedWatchdogDefaults() {
        val prefs = AppPreferences()
        assertTrue(prefs.autoRestartStalled)
        assertEquals(30, prefs.stallMinSpeedKbps)
        assertEquals(20, prefs.stallCheckIntervalSec)
        assertEquals(3, prefs.stallPauseDurationSec)
        assertEquals(15, prefs.stallGracePeriodSec)
    }

    @Test
    fun gracePeriodSkipsSpeedMonitoringForFirst15Seconds() {
        val out = StallDetector.evaluateLowSpeedWatchdog(
            StallDetector.LowSpeedWatchdogInput(
                isDownloading = true,
                isComplete = false,
                hasMetadata = true,
                dlBps = 0L,
                nowMs = 14_000L,
                startedAtMs = 0L,
                lowSpeedSinceMs = 0L,
                gracePeriodMs = 15_000L,
                minSpeedThresholdBps = 30L * 1024L,
                lowSpeedDurationMs = 20_000L
            )
        )
        assertFalse(out.shouldRestart)
        assertEquals(0L, out.updatedLowSpeedSinceMs)
    }

    @Test
    fun briefDipResetsTimerWhenSpeedRecovers() {
        val firstDip = StallDetector.evaluateLowSpeedWatchdog(
            StallDetector.LowSpeedWatchdogInput(
                isDownloading = true,
                isComplete = false,
                hasMetadata = true,
                dlBps = 10L * 1024L,
                nowMs = 20_000L,
                startedAtMs = 0L,
                lowSpeedSinceMs = 0L,
                gracePeriodMs = 15_000L,
                minSpeedThresholdBps = 30L * 1024L,
                lowSpeedDurationMs = 20_000L
            )
        )
        assertFalse(firstDip.shouldRestart)
        assertEquals(20_000L, firstDip.updatedLowSpeedSinceMs)

        val recovered = StallDetector.evaluateLowSpeedWatchdog(
            StallDetector.LowSpeedWatchdogInput(
                isDownloading = true,
                isComplete = false,
                hasMetadata = true,
                dlBps = 35L * 1024L,
                nowMs = 25_000L,
                startedAtMs = 0L,
                lowSpeedSinceMs = firstDip.updatedLowSpeedSinceMs,
                gracePeriodMs = 15_000L,
                minSpeedThresholdBps = 30L * 1024L,
                lowSpeedDurationMs = 20_000L
            )
        )
        assertFalse(recovered.shouldRestart)
        assertEquals(0L, recovered.updatedLowSpeedSinceMs)
    }

    @Test
    fun continuousLowSpeedTriggersRestartAtConfiguredDuration() {
        val start = StallDetector.evaluateLowSpeedWatchdog(
            StallDetector.LowSpeedWatchdogInput(
                isDownloading = true,
                isComplete = false,
                hasMetadata = true,
                dlBps = 12L * 1024L,
                nowMs = 20_000L,
                startedAtMs = 0L,
                lowSpeedSinceMs = 0L,
                gracePeriodMs = 15_000L,
                minSpeedThresholdBps = 30L * 1024L,
                lowSpeedDurationMs = 20_000L
            )
        )
        assertFalse(start.shouldRestart)

        val trigger = StallDetector.evaluateLowSpeedWatchdog(
            StallDetector.LowSpeedWatchdogInput(
                isDownloading = true,
                isComplete = false,
                hasMetadata = true,
                dlBps = 12L * 1024L,
                nowMs = 40_000L,
                startedAtMs = 0L,
                lowSpeedSinceMs = start.updatedLowSpeedSinceMs,
                gracePeriodMs = 15_000L,
                minSpeedThresholdBps = 30L * 1024L,
                lowSpeedDurationMs = 20_000L
            )
        )
        assertTrue(trigger.shouldRestart)
        assertEquals(0L, trigger.updatedLowSpeedSinceMs)
    }

    @Test
    fun ineligibleStatesNeverTriggerWatchdogRestart() {
        val base = StallDetector.LowSpeedWatchdogInput(
            isDownloading = true,
            isComplete = false,
            hasMetadata = true,
            dlBps = 0L,
            nowMs = 60_000L,
            startedAtMs = 0L,
            lowSpeedSinceMs = 20_000L,
            gracePeriodMs = 15_000L,
            minSpeedThresholdBps = 30L * 1024L,
            lowSpeedDurationMs = 20_000L
        )
        assertFalse(StallDetector.evaluateLowSpeedWatchdog(base.copy(isComplete = true)).shouldRestart)
        assertFalse(StallDetector.evaluateLowSpeedWatchdog(base.copy(hasMetadata = false)).shouldRestart)
        assertFalse(StallDetector.evaluateLowSpeedWatchdog(base.copy(isDownloading = false)).shouldRestart)
    }

    @Test
    fun watchdogEventFormatsWithWarnAndTorrentWatchdogTags() {
        val event = AppEvent(
            id = 1L,
            timestampMs = 0L,
            level = EventLevel.WARN,
            category = EventCategory.TORRENT_WATCHDOG,
            message = "Low speed restart"
        )
        assertTrue(event.formattedLine().contains("[WARN] [TORRENT_WATCHDOG]"))
    }
}
