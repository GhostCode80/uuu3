package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.AirMountDatabase
import com.example.data.AppPreferences
import com.example.data.FileLifecycleStage
import com.example.data.TorrentFileEntity
import com.example.data.TransferEntity
import com.example.data.TransferStatus
import com.example.data.TransferType
import com.example.data.UploadCheckpointEntity
import com.example.diagnostics.DeviceProfile
import com.example.protocol.TeraBoxCloudProvider
import com.example.torrent.SrtfScheduler
import com.example.torrent.StallCheckInput
import com.example.torrent.StallDecision
import com.example.torrent.StallDetector
import com.example.workers.GlobalUploadCoordinator
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.Priority
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36]) // Pinned to API 36 for Robolectric 4.16.1
class TargetedPerfReliabilityTest {

    private lateinit var db: AirMountDatabase

    @Before
    fun setUp() {
        GlobalUploadCoordinator.clearForTest()
        TeraBoxCloudProvider.maxUploadSessionAgeMs = TeraBoxCloudProvider.DEFAULT_MAX_UPLOAD_SESSION_AGE_MS
        TeraBoxCloudProvider.maxParallelUploadStreams = TeraBoxCloudProvider.DEFAULT_MAX_PARALLEL_UPLOAD_STREAMS
        TeraBoxCloudProvider.maxActiveTorrentUploads = TeraBoxCloudProvider.DEFAULT_MAX_ACTIVE_TORRENT_UPLOADS
        GlobalUploadCoordinator.maxActiveTorrentUploads = GlobalUploadCoordinator.DEFAULT_MAX_ACTIVE_TORRENT_UPLOADS

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AirMountDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        GlobalUploadCoordinator.clearForTest()
        db.close()
    }

    // -------------------------------------------------------------------------
    // 1. TeraBox Upload Session Recovery & Expiry
    // -------------------------------------------------------------------------

    @Test
    fun teraboxSession_reusableWithinConservativeAgeWindow_rejectedWhenExpiredOrSkewed() {
        val now = 1_700_000_000_000L
        val maxAge = 30L * 60L * 1000L
        val fresh = UploadCheckpointEntity(
            fileRowId = "t1::0",
            driveId = "drive_tb",
            remotePath = "/Torrents/Show/ep01.mkv",
            workingHost = "https://www.1024terabox.com",
            uploadId = "uid_fresh",
            blockListJson = "[\"abc\"]",
            totalSizeBytes = 100_000_000L,
            chunkSizeBytes = TeraBoxCloudProvider.CHUNK_SIZE_BYTES,
            nextPartSeq = 4,
            uploadedBytes = 16L * 1024L * 1024L,
            updatedAtMs = now - (10L * 60L * 1000L)
        )
        assertTrue(
            TeraBoxCloudProvider.isUploadSessionReusable(
                cp = fresh,
                driveId = "drive_tb",
                remotePath = "/Torrents/Show/ep01.mkv",
                fileSize = 100_000_000L,
                chunkSize = TeraBoxCloudProvider.CHUNK_SIZE_BYTES,
                nowMs = now,
                maxAgeMs = maxAge
            )
        )

        val expired = fresh.copy(updatedAtMs = now - maxAge - 1L)
        assertFalse(
            TeraBoxCloudProvider.isUploadSessionReusable(
                cp = expired,
                driveId = "drive_tb",
                remotePath = "/Torrents/Show/ep01.mkv",
                fileSize = 100_000_000L,
                chunkSize = TeraBoxCloudProvider.CHUNK_SIZE_BYTES,
                nowMs = now,
                maxAgeMs = maxAge
            )
        )

        val futureSkewed = fresh.copy(updatedAtMs = now + 60_000L)
        assertFalse(
            TeraBoxCloudProvider.isUploadSessionReusable(
                cp = futureSkewed,
                driveId = "drive_tb",
                remotePath = "/Torrents/Show/ep01.mkv",
                fileSize = 100_000_000L,
                chunkSize = TeraBoxCloudProvider.CHUNK_SIZE_BYTES,
                nowMs = now,
                maxAgeMs = maxAge
            )
        )

        val wrongSize = fresh.copy(totalSizeBytes = 999L)
        assertFalse(
            TeraBoxCloudProvider.isUploadSessionReusable(
                cp = wrongSize,
                driveId = "drive_tb",
                remotePath = "/Torrents/Show/ep01.mkv",
                fileSize = 100_000_000L,
                chunkSize = TeraBoxCloudProvider.CHUNK_SIZE_BYTES,
                nowMs = now,
                maxAgeMs = maxAge
            )
        )

        val blankUid = fresh.copy(uploadId = "   ")
        assertFalse(
            TeraBoxCloudProvider.isUploadSessionReusable(
                cp = blankUid,
                driveId = "drive_tb",
                remotePath = "/Torrents/Show/ep01.mkv",
                fileSize = 100_000_000L,
                chunkSize = TeraBoxCloudProvider.CHUNK_SIZE_BYTES,
                nowMs = now,
                maxAgeMs = maxAge
            )
        )
    }

    @Test
    fun teraboxDefaults_enforceSingleChunkAndDefaultTwoGlobalUploads() {
        assertEquals(1, TeraBoxCloudProvider.DEFAULT_MAX_PARALLEL_UPLOAD_STREAMS)
        assertEquals(1, TeraBoxCloudProvider.maxParallelUploadStreams)
        assertEquals(2, TeraBoxCloudProvider.DEFAULT_MAX_ACTIVE_TORRENT_UPLOADS)
        assertEquals(2, TeraBoxCloudProvider.maxActiveTorrentUploads)
        assertEquals(2, GlobalUploadCoordinator.DEFAULT_MAX_ACTIVE_TORRENT_UPLOADS)
        assertEquals(2, GlobalUploadCoordinator.maxActiveTorrentUploads)
        assertTrue(TeraBoxCloudProvider.DEFAULT_MAX_UPLOAD_SESSION_AGE_MS in (10L * 60_000L)..(60L * 60_000L))
    }

    @Test
    fun uploadRecovery_preservesDownloadCompleteAndKeepsTorrentFileIgnored() = runBlocking {
        val file = TorrentFileEntity(
            id = "t1::0",
            torrentId = "t1",
            fileIndex = 0,
            relativePath = "Show/ep01.mkv",
            fileName = "ep01.mkv",
            sizeBytes = 50_000_000L,
            downloadedBytes = 50_000_000L,
            stage = FileLifecycleStage.DOWNLOAD_COMPLETE.name
        )
        val next = TorrentFileEntity(
            id = "t1::1",
            torrentId = "t1",
            fileIndex = 1,
            relativePath = "Show/ep02.mkv",
            fileName = "ep02.mkv",
            sizeBytes = 50_000_000L,
            downloadedBytes = 0L,
            stage = FileLifecycleStage.DISCOVERED.name
        )
        val scheduler = SrtfScheduler()
        val plan = scheduler.rankAndPlan(
            torrentId = "t1",
            files = listOf(file, next),
            fileProgress = null,
            totalDownloadSpeedBps = 0L,
            seeds = 4,
            peers = 8,
            windowSize = 4,
            fastestFirstEnabled = false,
            isTeraBoxTarget = true
        )
        // Upload retry/recovery keeps stage DOWNLOAD_COMPLETE so libtorrent never re-downloads ep01
        assertEquals(Priority.IGNORE, plan.priorityArray[0])
        assertTrue(plan.priorityArray[1] != Priority.IGNORE)
    }

    @Test
    fun checkpointExpiry_memoryTrimNeverDeletesPersistedCheckpoint() = runBlocking {
        val cp = UploadCheckpointEntity(
            fileRowId = "t1::2",
            driveId = "drive_tb",
            remotePath = "/Torrents/Show/ep03.mkv",
            workingHost = "https://www.1024terabox.com",
            uploadId = "uid_active",
            blockListJson = "[\"aaa\",\"bbb\"]",
            totalSizeBytes = 8L * 1024L * 1024L,
            chunkSizeBytes = TeraBoxCloudProvider.CHUNK_SIZE_BYTES,
            nextPartSeq = 1,
            uploadedBytes = 4L * 1024L * 1024L,
            updatedAtMs = System.currentTimeMillis()
        )
        db.uploadCheckpointDao().upsert(cp)

        // Trim disposable caches & idle sockets
        TeraBoxCloudProvider.clearDisposableCaches()
        TeraBoxCloudProvider.evictIdleConnections()

        val afterTrim = db.uploadCheckpointDao().getById("t1::2")
        assertNotNull(afterTrim)
        assertEquals("uid_active", afterTrim?.uploadId)
        assertEquals(1, afterTrim?.nextPartSeq)
    }

    // -------------------------------------------------------------------------
    // 2. Activity-Aware Torrent Stall Detector
    // -------------------------------------------------------------------------

    private fun baseInput(now: Long): StallCheckInput = StallCheckInput(
        dlBps = 0L,
        totalWantedDone = 10_000_000L,
        totalWanted = 100_000_000L,
        lastProgressBytes = 10_000_000L,
        lastActiveMs = now - 200_000L,
        startedAtMs = now - 400_000L,
        lastPieceReceivedMs = 0L,
        numPeers = 12,
        numSeeds = 3,
        isFinished = false,
        hasError = false,
        isDownloadingState = true,
        softRecoveryAttempted = false,
        nowMs = now,
        gracePeriodMs = 90_000L,
        stallThresholdMs = 150_000L,
        minSpeedThresholdBps = 25L * 1024L
    )

    @Test
    fun stallDetector_healthySpeedWithUnchangedPercent_neverRestarts() {
        val now = 1_000_000L
        val out = StallDetector.evaluate(
            baseInput(now).copy(
                dlBps = 2L * 1024L * 1024L, // ~2.0 MB/s active download
                totalWantedDone = 10_000_000L,
                lastProgressBytes = 10_000_000L
            )
        )
        assertEquals(StallDecision.HEALTHY, out.decision)
        assertEquals(now, out.updatedLastActiveMs)
    }

    @Test
    fun stallDetector_increasingDownloadedBytes_reportsHealthy() {
        val now = 1_000_000L
        val out = StallDetector.evaluate(
            baseInput(now).copy(
                dlBps = 0L, // instantaneous rate blip
                totalWantedDone = 10_500_000L,
                lastProgressBytes = 10_000_000L
            )
        )
        assertEquals(StallDecision.HEALTHY, out.decision)
        assertEquals(10_500_000L, out.updatedLastProgressBytes)
        assertEquals(now, out.updatedLastActiveMs)
    }

    @Test
    fun stallDetector_completedFileDeletionLoweringTotalWantedDone_rebasesWithoutStall() {
        val now = 1_000_000L
        val out = StallDetector.evaluate(
            baseInput(now).copy(
                dlBps = 1_700_000L, // ~1.7 MB/s while totalWantedDone shrank after deleting completed file
                totalWantedDone = 4_000_000L,
                lastProgressBytes = 50_000_000L
            )
        )
        assertEquals(StallDecision.HEALTHY, out.decision)
        assertTrue(out.rebasedBytes)
        assertEquals(4_000_000L, out.updatedLastProgressBytes)
        assertEquals(now, out.updatedLastActiveMs)
    }

    @Test
    fun stallDetector_zeroSpeedWithNoPeers_returnsNoPeersNeverRestart() {
        val now = 1_000_000L
        val out = StallDetector.evaluate(
            baseInput(now).copy(numPeers = 0, numSeeds = 0, softRecoveryAttempted = true)
        )
        assertEquals(StallDecision.NO_PEERS, out.decision)
    }

    @Test
    fun stallDetector_zeroSpeedWithNoSeeds_returnsNoSeedsNeverRestart() {
        val now = 1_000_000L
        val out = StallDetector.evaluate(
            baseInput(now).copy(numPeers = 5, numSeeds = 0, softRecoveryAttempted = true)
        )
        assertEquals(StallDecision.NO_SEEDS, out.decision)
    }

    @Test
    fun stallDetector_zeroSpeedWithPeers_softRecoveryFirstThenRestart() {
        val now = 1_000_000L
        val first = StallDetector.evaluate(baseInput(now).copy(softRecoveryAttempted = false))
        assertEquals(StallDecision.SOFT_RECOVERY, first.decision)
        assertEquals(now, first.updatedLastActiveMs)

        // Immediately after soft recovery, stays healthy until next full threshold window
        val waiting = StallDetector.evaluate(
            baseInput(now + 30_000L).copy(
                lastActiveMs = first.updatedLastActiveMs,
                softRecoveryAttempted = true
            )
        )
        assertEquals(StallDecision.HEALTHY, waiting.decision)

        // After prolonged inactivity post-soft-recovery with peers & seeds, escalates to RESTART
        val second = StallDetector.evaluate(
            baseInput(now + 160_000L).copy(
                lastActiveMs = first.updatedLastActiveMs,
                softRecoveryAttempted = true
            )
        )
        assertEquals(StallDecision.RESTART, second.decision)
    }

    @Test
    fun stallDetector_recentPieceActivityWithLowRate_staysHealthy() {
        val now = 1_000_000L
        val out = StallDetector.evaluate(
            baseInput(now).copy(
                dlBps = 5_000L, // below 25 KB/s threshold, yet still actively finishing pieces
                lastPieceReceivedMs = now - 20_000L
            )
        )
        assertEquals(StallDecision.HEALTHY, out.decision)
    }

    @Test
    fun stallDetector_gracePeriodProtectsStartup() {
        val now = 1_000_000L
        val out = StallDetector.evaluate(
            baseInput(now).copy(
                startedAtMs = now - 30_000L,
                lastActiveMs = now - 30_000L
            )
        )
        assertEquals(StallDecision.GRACE_PERIOD, out.decision)
    }

    // -------------------------------------------------------------------------
    // 3. Global Upload Concurrency & Stale Worker Lock Protection
    // -------------------------------------------------------------------------

    @Test
    fun globalUploadCoordinator_allowsTwoActiveTorrentUploadsByDefault() {
        assertTrue(GlobalUploadCoordinator.tryAcquire("t1::0"))
        assertEquals(1, GlobalUploadCoordinator.activeCount())
        assertTrue(GlobalUploadCoordinator.tryAcquire("t1::1"))
        assertEquals(2, GlobalUploadCoordinator.activeCount())
        assertFalse(GlobalUploadCoordinator.tryAcquire("t2::0"))
        // Idempotent re-acquire for the same file
        assertTrue(GlobalUploadCoordinator.tryAcquire("t1::0"))

        GlobalUploadCoordinator.release("t1::0")
        assertEquals(1, GlobalUploadCoordinator.activeCount())
        assertTrue(GlobalUploadCoordinator.tryAcquire("t2::0"))
        GlobalUploadCoordinator.release("t1::1")
        GlobalUploadCoordinator.release("t2::0")
        assertEquals(0, GlobalUploadCoordinator.activeCount())
    }

    @Test
    fun transferLockTakeover_staleWorkerRenewAndUpdateRejected() = runBlocking {
        val transfer = TransferEntity(
            id = "xf_1",
            fileName = "ep01.mkv",
            type = TransferType.UPLOAD.name,
            status = TransferStatus.QUEUED.name,
            sourceDriveId = "local",
            sourceDriveLabel = "Sandbox",
            sourcePath = "/sandbox/ep01.mkv",
            targetDriveId = "tb",
            targetDriveLabel = "T: TeraBox",
            targetPath = "/Torrents/Show/ep01.mkv",
            totalBytes = 10_000L
        )
        db.transferDao().upsert(transfer)

        val t0 = 1_000_000L
        val leaseMs = 60_000L
        assertTrue(db.transferDao().claimLock("xf_1", "wm_old", t0, leaseMs))
        assertEquals(1, db.transferDao().renewLock("xf_1", "wm_old", t0 + 10_000L))

        // Lease expires and a new worker takes over
        val tTakeover = t0 + 10_000L + leaseMs + 1_000L
        assertTrue(db.transferDao().claimLock("xf_1", "wm_new", tTakeover, leaseMs))

        // Stale worker attempts to renew or write progress/completion — both MUST return 0!
        assertEquals(0, db.transferDao().renewLock("xf_1", "wm_old", tTakeover + 1_000L))
        assertEquals(
            0,
            db.transferDao().updateProgressIfOwner(
                id = "xf_1",
                owner = "wm_old",
                status = TransferStatus.FAILED.name,
                transferred = 0L,
                total = 10_000L,
                speed = 0L,
                error = "stale failure"
            )
        )

        val row = db.transferDao().getById("xf_1")
        assertNotNull(row)
        assertEquals("wm_new", row?.workerLockOwner)
        assertEquals(TransferStatus.QUEUED.name, row?.status)
    }

    // -------------------------------------------------------------------------
    // 4. Android 11 Memory-Pressure Defaults
    // -------------------------------------------------------------------------

    @Test
    fun conservativeConnectionAndUploadDefaults_fitAndroid11Budget() {
        val prefs = AppPreferences()
        assertTrue("maxGlobalConnections should be <= 80, was ${prefs.maxGlobalConnections}", prefs.maxGlobalConnections <= 80)
        assertTrue("maxPerTorrentConnections should be <= 40, was ${prefs.maxPerTorrentConnections}", prefs.maxPerTorrentConnections <= 40)
        assertTrue("maxGlobalUploadSlots should be <= 12, was ${prefs.maxGlobalUploadSlots}", prefs.maxGlobalUploadSlots <= 12)

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val profile = DeviceProfile.detect(ctx)
        assertEquals(1, profile.maxConcurrentUploads)
        assertTrue("connectionsLimit should be <= 120, was ${profile.connectionsLimit}", profile.connectionsLimit <= 120)
        assertTrue(profile.ramGuardConnectionsLimit < profile.connectionsLimit)
    }
}
