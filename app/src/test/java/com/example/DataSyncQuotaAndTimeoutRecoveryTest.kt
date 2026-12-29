package com.example

import com.example.torrent.BootRecoveryPolicy
import com.example.torrent.DataSyncComponent
import com.example.torrent.DataSyncQuotaTracker
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DataSyncQuotaAndTimeoutRecoveryTest {

    @Before
    fun setUp() {
        DataSyncQuotaTracker.resetForTests()
    }

    @After
    fun tearDown() {
        DataSyncQuotaTracker.resetForTests()
    }

    @Test
    fun sharedQuota_mergesOverlappingIntervalsWithoutDoubleCounting() {
        val t0 = 1_000_000L
        val hour = 60L * 60L * 1000L

        // TorrentCloudService runs from t0 to t0+3h
        DataSyncQuotaTracker.onSessionStarted(DataSyncComponent.TORRENT_ENGINE, t0)
        // AutoUploadWorker overlaps from t0+1h to t0+2h
        DataSyncQuotaTracker.onSessionStarted(DataSyncComponent.AUTO_UPLOAD_WORKER, t0 + hour)
        DataSyncQuotaTracker.onSessionStopped(DataSyncComponent.AUTO_UPLOAD_WORKER, t0 + 2 * hour)
        DataSyncQuotaTracker.onSessionStopped(DataSyncComponent.TORRENT_ENGINE, t0 + 3 * hour)

        // BackupWorker runs separately from t0+4h to t0+4.5h
        DataSyncQuotaTracker.onSessionStarted(DataSyncComponent.BACKUP_WORKER, t0 + 4 * hour)
        DataSyncQuotaTracker.onSessionStopped(DataSyncComponent.BACKUP_WORKER, t0 + 4 * hour + 30L * 60L * 1000L)

        val snap = DataSyncQuotaTracker.snapshot(t0 + 5 * hour)
        // Wall-clock union = 3h + 0.5h = 3.5h (NOT 4.5h)
        assertEquals(3 * hour + 30L * 60L * 1000L, snap.usedSharedMs)
        assertEquals(2 * hour + 30L * 60L * 1000L, snap.remainingBudgetMs)
        // Per-component tracking still preserves each component's actual duration
        assertEquals(3 * hour, snap.perComponentMs[DataSyncComponent.TORRENT_ENGINE])
        assertEquals(hour, snap.perComponentMs[DataSyncComponent.AUTO_UPLOAD_WORKER])
        assertEquals(30L * 60L * 1000L, snap.perComponentMs[DataSyncComponent.BACKUP_WORKER])
        assertFalse(snap.isApproachingLimit)
        assertFalse(snap.isBudgetExhausted)
    }

    @Test
    fun urgentCheckpoint_triggersOnlyWithinFiveMinutesOnAndroid15Plus() {
        val t0 = 2_000_000L
        val sixHours = DataSyncQuotaTracker.BUDGET_LIMIT_MS
        val fourMinutes = 4L * 60L * 1000L
        val tenMinutes = 10L * 60L * 1000L

        DataSyncQuotaTracker.onSessionStarted(DataSyncComponent.TORRENT_ENGINE, t0)

        // 10 minutes remaining -> not urgent
        assertFalse(DataSyncQuotaTracker.shouldCheckpointUrgently(t0 + sixHours - tenMinutes, sdkInt = 35))
        // 4 minutes remaining -> urgent on API 35 & 36, NOT on API 34
        assertTrue(DataSyncQuotaTracker.shouldCheckpointUrgently(t0 + sixHours - fourMinutes, sdkInt = 35))
        assertTrue(DataSyncQuotaTracker.shouldCheckpointUrgently(t0 + sixHours - fourMinutes, sdkInt = 36))
        assertFalse(DataSyncQuotaTracker.shouldCheckpointUrgently(t0 + sixHours - fourMinutes, sdkInt = 34))
        assertFalse(DataSyncQuotaTracker.shouldCheckpointUrgently(t0 + sixHours - fourMinutes, sdkInt = 30))
    }

    @Test
    fun foregroundEntry_resetsSharedTimerAndPreservesRollingHistory() {
        val t0 = 5_000_000L
        val hour = 60L * 60L * 1000L

        DataSyncQuotaTracker.onSessionStarted(DataSyncComponent.TORRENT_ENGINE, t0)
        // After 5h58m, remaining is 2m -> approaching limit
        val beforeReset = DataSyncQuotaTracker.snapshot(t0 + 5 * hour + 58L * 60L * 1000L)
        assertTrue(beforeReset.isApproachingLimit)

        // User reopens app into foreground -> resets OS 6-hour timer
        val resetTime = t0 + 5 * hour + 58L * 60L * 1000L
        DataSyncQuotaTracker.onAppEnteredForeground(resetTime)
        val afterReset = DataSyncQuotaTracker.snapshot(resetTime + 1000L)
        assertEquals(1000L, afterReset.usedSharedMs)
        assertFalse(afterReset.isApproachingLimit)
        assertEquals(resetTime, afterReset.lastForegroundResetMs)
    }

    @Test
    fun rollingWindow_expiresIntervalsOlderThan24Hours() {
        val t0 = 10_000_000L
        val hour = 60L * 60L * 1000L

        DataSyncQuotaTracker.onSessionStarted(DataSyncComponent.TORRENT_ENGINE, t0)
        DataSyncQuotaTracker.onSessionStopped(DataSyncComponent.TORRENT_ENGINE, t0 + 4 * hour)

        // At t0 + 26h (window is [t0+2h, t0+26h]), 2h of the [t0, t0+4h] interval still remain
        val partiallyClipped = DataSyncQuotaTracker.snapshot(t0 + 26 * hour)
        assertEquals(2 * hour, partiallyClipped.usedSharedMs)

        // At t0 + 29h (25h after interval ended at t0+4h), the old interval has fully expired
        val expired = DataSyncQuotaTracker.snapshot(t0 + 29 * hour)
        assertEquals(0L, expired.usedSharedMs)
        assertEquals(DataSyncQuotaTracker.BUDGET_LIMIT_MS, expired.remainingBudgetMs)
    }

    @Test
    fun timeoutReceived_closesTorrentSessionWithoutClearingActiveWorkers() {
        val t0 = 3_000_000L
        val sixHours = DataSyncQuotaTracker.BUDGET_LIMIT_MS

        DataSyncQuotaTracker.onSessionStarted(DataSyncComponent.TORRENT_ENGINE, t0)
        DataSyncQuotaTracker.onSessionStarted(DataSyncComponent.AUTO_UPLOAD_WORKER, t0 + 1000L)

        val snap = DataSyncQuotaTracker.onTimeoutReceived(t0 + sixHours)
        assertFalse(DataSyncComponent.TORRENT_ENGINE in snap.activeComponents)
        assertTrue(DataSyncComponent.AUTO_UPLOAD_WORKER in snap.activeComponents)
        assertTrue(snap.isBudgetExhausted)
        assertEquals(t0 + sixHours, DataSyncQuotaTracker.lastTimeoutTimestampMs())
    }

    @Test
    fun workerPromotionPolicy_keepsWorkersOutOfDataSyncOnApi35PlusAndWhenTorrentActive() {
        // Android 15/16+: short/interruptible WorkManager jobs never consume shared dataSync FGS budget
        assertFalse(
            DataSyncQuotaTracker.shouldPromoteWorkerToDataSyncFgs(
                component = DataSyncComponent.AUTO_UPLOAD_WORKER,
                sdkInt = 35,
                isTorrentServiceRunning = false
            )
        )
        assertFalse(
            DataSyncQuotaTracker.shouldPromoteWorkerToDataSyncFgs(
                component = DataSyncComponent.BACKUP_WORKER,
                sdkInt = 36,
                isTorrentServiceRunning = false
            )
        )
        // Android 11-14: allowed only when TorrentCloudService isn't already holding FGS
        assertFalse(
            DataSyncQuotaTracker.shouldPromoteWorkerToDataSyncFgs(
                component = DataSyncComponent.AUTO_UPLOAD_WORKER,
                sdkInt = 34,
                isTorrentServiceRunning = true
            )
        )
        assertTrue(
            DataSyncQuotaTracker.shouldPromoteWorkerToDataSyncFgs(
                component = DataSyncComponent.AUTO_UPLOAD_WORKER,
                sdkInt = 34,
                isTorrentServiceRunning = false
            )
        )
        // Torrent engine itself remains allowed (foreground-started)
        assertTrue(
            DataSyncQuotaTracker.shouldPromoteWorkerToDataSyncFgs(
                component = DataSyncComponent.TORRENT_ENGINE,
                sdkInt = 36,
                isTorrentServiceRunning = false
            )
        )
    }

    @Test
    fun timeoutPauseClassifier_matchesTimeoutAndRejectsStorageBlocks() {
        assertTrue(BootRecoveryPolicy.isDataSyncTimeoutPauseReason(BootRecoveryPolicy.DATA_SYNC_TIMEOUT_PAUSE_MESSAGE))
        assertTrue(BootRecoveryPolicy.isDataSyncTimeoutPauseReason("Paused by Android dataSync time limit — tap to resume"))
        assertFalse(BootRecoveryPolicy.isDataSyncTimeoutPauseReason("Recovery paused — free phone storage is below Safe Headroom (1.5 GB)"))
        assertFalse(BootRecoveryPolicy.isDataSyncTimeoutPauseReason("Paused: low storage"))
        assertFalse(BootRecoveryPolicy.isDataSyncTimeoutPauseReason(""))
    }
}
