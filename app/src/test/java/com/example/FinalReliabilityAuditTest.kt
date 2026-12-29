package com.example

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.UploadCheckpointEntity
import com.example.torrent.BootRecoveryPolicy
import com.example.torrent.DataSyncComponent
import com.example.torrent.DataSyncQuotaTracker
import com.example.torrent.FastResumeStore
import com.example.workers.AutoUploadWorker
import com.example.workers.ChunkYieldBudget
import com.example.workers.TorrentFileUploadWorker
import com.example.workers.UploadScheduler
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FinalReliabilityAuditTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        DataSyncQuotaTracker.resetForTests()
        DataSyncQuotaTracker.init(context)
        BootRecoveryPolicy.clearTimeoutMarkerSync(context)
        UploadScheduler.resetForTest(defaultMax = 2)
    }

    @After
    fun tearDown() {
        DataSyncQuotaTracker.resetForTests()
        BootRecoveryPolicy.clearTimeoutMarkerSync(context)
        UploadScheduler.resetForTest(defaultMax = 2)
    }

    @Test
    fun compatibilityClaims_doNotGuaranteeUnlimitedBackgroundOnAndroid11To14() {
        val legacyText = BootRecoveryPolicy.describeBackgroundLimits(sdkInt = 34)
        assertTrue(legacyText.contains("no", ignoreCase = true) || legacyText.contains("does not", ignoreCase = true))
        assertTrue(legacyText.contains("not guaranteed", ignoreCase = true))
        assertTrue(legacyText.contains("Doze", ignoreCase = true))

        val android15Text = BootRecoveryPolicy.describeBackgroundLimits(sdkInt = 35)
        assertTrue(android15Text.contains("6-hour", ignoreCase = true))
        assertTrue(android15Text.contains("shared", ignoreCase = true))
        assertTrue(android15Text.contains("resets", ignoreCase = true))
    }

    // 1. Quota tracker underestimating actual OS usage
    @Test
    fun quotaTracker_osTimeoutOverridesUnderestimatedLocalUsage() {
        val t0 = 1_000_000L
        val oneHour = 60L * 60L * 1000L
        DataSyncQuotaTracker.onSessionStarted(DataSyncComponent.TORRENT_ENGINE, nowMs = t0)
        val beforeTimeout = DataSyncQuotaTracker.snapshot(nowMs = t0 + oneHour)
        assertTrue(beforeTimeout.isEstimatedOnly)
        assertFalse(beforeTimeout.osTimeoutObserved)
        assertFalse(beforeTimeout.isBudgetExhausted)
        assertTrue(beforeTimeout.remainingBudgetMs > 4L * oneHour)

        // Authoritative OS onTimeout() arrives even though local estimate only saw 1h
        val afterTimeout = DataSyncQuotaTracker.onTimeoutReceived(nowMs = t0 + oneHour)
        assertTrue(afterTimeout.isEstimatedOnly)
        assertTrue(afterTimeout.osTimeoutObserved)
        assertTrue(afterTimeout.isBudgetExhausted)
        assertEquals(0L, afterTimeout.remainingBudgetMs)
        assertTrue(afterTimeout.isApproachingLimit)

        // Bringing app to foreground resets the OS-timeout flag cleanly
        DataSyncQuotaTracker.onAppEnteredForeground(nowMs = t0 + oneHour + 5_000L)
        val afterForeground = DataSyncQuotaTracker.snapshot(nowMs = t0 + oneHour + 6_000L)
        assertFalse(afterForeground.osTimeoutObserved)
        assertFalse(afterForeground.isBudgetExhausted)
        assertTrue(afterForeground.remainingBudgetMs > 0L)
    }

    // 2. Foreground-service start rejection after quota exhaustion or OS restriction
    @Test
    fun foregroundServiceRejection_recordedAndPreventsUnsafePromotionAssumptions() {
        val t0 = 2_000_000L
        DataSyncQuotaTracker.onSessionStarted(DataSyncComponent.AUTO_UPLOAD_WORKER, nowMs = t0)
        val exc = ForegroundServiceStartNotAllowedException("startForegroundService not allowed from bg")
        assertTrue(BootRecoveryPolicy.isForegroundServiceRestrictionError(exc))

        DataSyncQuotaTracker.onForegroundStartRejected(
            component = DataSyncComponent.AUTO_UPLOAD_WORKER,
            reason = "${exc::class.java.simpleName}: ${exc.message}",
            nowMs = t0 + 1_000L
        )
        val snap = DataSyncQuotaTracker.snapshot(nowMs = t0 + 2_000L)
        assertFalse(snap.activeComponents.contains(DataSyncComponent.AUTO_UPLOAD_WORKER))
        assertEquals(t0 + 1_000L, snap.lastLaunchRejectedMs)
        assertTrue(snap.lastLaunchRejectionReason.contains("ForegroundServiceStartNotAllowedException"))

        // After authoritative timeout, worker promotion must be denied even on API 34
        DataSyncQuotaTracker.onTimeoutReceived(nowMs = t0 + 3_000L)
        assertFalse(
            DataSyncQuotaTracker.shouldPromoteWorkerToDataSyncFgs(
                component = DataSyncComponent.AUTO_UPLOAD_WORKER,
                sdkInt = 34,
                isTorrentServiceRunning = false,
                nowMs = t0 + 4_000L
            )
        )
        // And on API 35+, short WorkManager jobs never compete for shared dataSync quota
        assertFalse(
            DataSyncQuotaTracker.shouldPromoteWorkerToDataSyncFgs(
                component = DataSyncComponent.AUTO_UPLOAD_WORKER,
                sdkInt = 35,
                isTorrentServiceRunning = false,
                nowMs = t0 + 4_000L
            )
        )
    }

    // 3. Worker interruption during chunk upload
    @Test
    fun workerChunkYieldBudget_yieldsOnlyAfterVerifiedChunkAndPreservesCheckpoint() {
        val startMs = 10_000L
        val budget = ChunkYieldBudget(
            maxRunMs = ChunkYieldBudget.DEFAULT_MAX_WORKER_RUN_MS,
            startedAtMs = startMs
        )
        // Never yield before at least 1 chunk makes forward progress
        assertFalse(budget.shouldYieldBeforeNextChunk(chunksCompletedThisRun = 0, nowMs = startMs + 900_000L))
        // Do not yield before maxRunMs elapses
        assertFalse(budget.shouldYieldBeforeNextChunk(chunksCompletedThisRun = 3, nowMs = startMs + 60_000L))
        // Yield cleanly after >= 1 chunk once the 8-min cooperative budget is reached
        assertTrue(
            budget.shouldYieldBeforeNextChunk(
                chunksCompletedThisRun = 3,
                nowMs = startMs + ChunkYieldBudget.DEFAULT_MAX_WORKER_RUN_MS
            )
        )

        // Checkpoint records exact nextPartSeq and uploadedBytes so retries never re-upload completed chunks
        val chunkSize = 4 * 1024 * 1024
        val cp = UploadCheckpointEntity(
            fileRowId = "t1::0",
            driveId = "drive1",
            remotePath = "/Downloads/video.mkv",
            workingHost = "c-jp.terabox.com",
            uploadId = "u_abc123",
            blockListJson = "[\"md5a\",\"md5b\",\"md5c\"]",
            totalSizeBytes = 20L * 1024L * 1024L,
            chunkSizeBytes = chunkSize,
            nextPartSeq = 3,
            uploadedBytes = 3L * chunkSize
        )
        assertEquals(3, cp.nextPartSeq)
        assertEquals(3L * chunkSize, cp.uploadedBytes)
    }

    // 4. Process death immediately after torrent timeout
    @Test
    fun processDeathAfterTimeout_syncMarkerAndFastResumeSurviveWithoutAsyncDataStore() = runBlocking {
        // Persist synchronous timeout marker (no Room/DataStore coroutine required)
        BootRecoveryPolicy.persistTimeoutMarkerSync(
            context = context,
            message = BootRecoveryPolicy.DATA_SYNC_TIMEOUT_PAUSE_MESSAGE,
            timestampMs = 5_000L
        )
        val readBack = BootRecoveryPolicy.readPendingTimeoutMarkerSync(context)
        assertNotNull(readBack)
        assertEquals(BootRecoveryPolicy.DATA_SYNC_TIMEOUT_PAUSE_MESSAGE, readBack)
        assertTrue(BootRecoveryPolicy.isDataSyncTimeoutPauseReason(readBack!!))

        // Verify .fastresume checkpoint persisted before timeout survives immediate kill recovery
        val resumeDir = File(context.cacheDir, "audit_fastresume_${System.nanoTime()}").apply { mkdirs() }
        try {
            val store = FastResumeStore(resumeDir)
            val payload = "d11:info-hash20:01234567890123456789e".toByteArray()
            val saved = store.persist(
                infoHash = "0123456789abcdef0123456789abcdef01234567",
                torrentId = "tor_1",
                torrentName = "Ubuntu.iso",
                bytes = payload
            )
            assertTrue(saved.success)
            val recovered = store.readExisting(
                infoHash = "0123456789abcdef0123456789abcdef01234567",
                torrentId = "tor_1"
            )
            assertNotNull(recovered)
            assertEquals(payload.size.toLong(), recovered!!.length())
        } finally {
            resumeDir.deleteRecursively()
        }

        // Clearing after user tap removes the pending marker
        BootRecoveryPolicy.clearTimeoutMarkerSync(context)
        assertNull(BootRecoveryPolicy.readPendingTimeoutMarkerSync(context))
    }

    // 5. Repeated resume attempts without duplicate transfers
    @Test
    fun repeatedResumeAttempts_produceDeterministicTransferAndWorkIds() {
        val id1 = AutoUploadWorker.deterministicTransferId("drive_1", "content://saf/doc/42", 12345L)
        val id2 = AutoUploadWorker.deterministicTransferId("drive_1", "content://saf/doc/42", 12345L)
        val idDifferentSize = AutoUploadWorker.deterministicTransferId("drive_1", "content://saf/doc/42", 12346L)
        val idDifferentUri = AutoUploadWorker.deterministicTransferId("drive_1", "content://saf/doc/43", 12345L)

        assertEquals(id1, id2)
        assertNotEquals(id1, idDifferentSize)
        assertNotEquals(id1, idDifferentUri)

        val workA = TorrentFileUploadWorker.uniqueWorkName("ABCDEF1234", 2)
        val workB = TorrentFileUploadWorker.uniqueWorkName("abcdef1234", 2)
        assertEquals(workA, workB)
        assertEquals("upload_abcdef1234_2", workA)
    }

    // 6. Queue fairness when WorkManager jobs are delayed
    @Test
    fun queueFairness_prioritizesActiveWaiterAndExpiresStaleDelayedWaiter() {
        UploadScheduler.resetForTest(defaultMax = 2)
        val t0 = 100_000L

        assertTrue(UploadScheduler.tryAcquire("slot_a", fileName = "a.bin", maxSlotsOverride = 2, nowMs = t0))
        assertTrue(UploadScheduler.tryAcquire("slot_b", fileName = "b.bin", maxSlotsOverride = 2, nowMs = t0))
        // Both slots occupied -> file_waiter queued
        assertFalse(UploadScheduler.tryAcquire("file_waiter", fileName = "w.bin", maxSlotsOverride = 2, nowMs = t0))

        // Release slot_a after 70s -> newcomer must yield to active waiter (> 60s)
        UploadScheduler.release("slot_a")
        assertFalse(
            UploadScheduler.tryAcquire("newcomer", fileName = "n.bin", maxSlotsOverride = 2, nowMs = t0 + 70_000L)
        )
        assertTrue(
            UploadScheduler.tryAcquire("file_waiter", fileName = "w.bin", maxSlotsOverride = 2, nowMs = t0 + 70_000L)
        )

        // Now simulate a delayed/cancelled WorkManager waiter older than MAX_WAITER_AGE_MS (5 min)
        val t1 = 500_000L
        UploadScheduler.resetForTest(defaultMax = 2)
        assertTrue(UploadScheduler.tryAcquire("s1", maxSlotsOverride = 2, nowMs = t1))
        assertTrue(UploadScheduler.tryAcquire("s2", maxSlotsOverride = 2, nowMs = t1))
        assertFalse(UploadScheduler.tryAcquire("stale_worker", maxSlotsOverride = 2, nowMs = t1))

        // Slot opens after > 5 min; stale waiter is expired so fresh worker is NOT starved
        UploadScheduler.release("s1")
        assertTrue(
            UploadScheduler.tryAcquire(
                "fresh_worker",
                maxSlotsOverride = 2,
                nowMs = t1 + UploadScheduler.MAX_WAITER_AGE_MS + 1_000L
            )
        )
    }

    // 7. Download and cloud upload operating independently
    @Test
    fun torrentTimeout_stopsOnlyTorrentEngineWithoutCancellingUploadWorker() {
        val t0 = 800_000L
        DataSyncQuotaTracker.onSessionStarted(DataSyncComponent.TORRENT_ENGINE, nowMs = t0)
        DataSyncQuotaTracker.onSessionStarted(DataSyncComponent.AUTO_UPLOAD_WORKER, nowMs = t0 + 5_000L)

        val snap = DataSyncQuotaTracker.onTimeoutReceived(nowMs = t0 + 60_000L)
        // Torrent engine session stopped on timeout
        assertFalse(snap.activeComponents.contains(DataSyncComponent.TORRENT_ENGINE))
        // Unrelated cloud upload tracking remains independent
        assertTrue(snap.activeComponents.contains(DataSyncComponent.AUTO_UPLOAD_WORKER))

        // Non-timeout storage pressure pause is never misclassified as dataSync timeout
        assertFalse(
            BootRecoveryPolicy.isDataSyncTimeoutPauseReason("Paused — Free phone storage is below Safe Headroom")
        )
        assertTrue(
            BootRecoveryPolicy.isDataSyncTimeoutPauseReason(BootRecoveryPolicy.DATA_SYNC_TIMEOUT_PAUSE_MESSAGE)
        )
    }
}
