package com.example

import android.content.ComponentCallbacks2
import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.AirMountDatabase
import com.example.data.FileLifecycleStage
import com.example.data.TorrentEntity
import com.example.data.TorrentFileEntity
import com.example.data.TorrentState
import com.example.data.TransferEntity
import com.example.data.TransferStatus
import com.example.data.TransferType
import com.example.data.UploadCheckpointEntity
import com.example.data.computeTorrentProgressMetrics
import com.example.protocol.TeraBoxCloudProvider
import com.example.torrent.StallCheckInput
import com.example.torrent.StallDecision
import com.example.torrent.StallDetector
import com.example.workers.UploadScheduler
import com.example.workers.UploadThrottleReason
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConcurrentUploadAndReconcileTest {

    private lateinit var context: Context
    private lateinit var db: AirMountDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        UploadScheduler.resetForTest(defaultMax = 2)
        TeraBoxCloudProvider.maxActiveTorrentUploads = TeraBoxCloudProvider.DEFAULT_MAX_ACTIVE_TORRENT_UPLOADS
        TeraBoxCloudProvider.maxUploadSessionAgeMs = TeraBoxCloudProvider.DEFAULT_MAX_UPLOAD_SESSION_AGE_MS
        db = Room.inMemoryDatabaseBuilder(context, AirMountDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
        UploadScheduler.resetForTest(defaultMax = 2)
    }

    @Test
    fun uploadScheduler_enforcesConfiguredSlotLimitOneToFour() {
        assertEquals(2, UploadScheduler.getConfiguredMaxConcurrency())

        // Default 2 slots
        assertTrue(UploadScheduler.tryAcquire("f0", fileName = "ep01.mkv"))
        assertTrue(UploadScheduler.tryAcquire("f1", fileName = "ep02.mkv"))
        assertFalse(UploadScheduler.tryAcquire("f2", fileName = "ep03.mkv"))
        assertEquals(2, UploadScheduler.activeCount())

        // Expanding to 4 allows 2 more
        UploadScheduler.setConfiguredMaxConcurrency(4)
        assertTrue(UploadScheduler.tryAcquire("f2", fileName = "ep03.mkv"))
        assertTrue(UploadScheduler.tryAcquire("f3", fileName = "ep04.mkv"))
        assertFalse(UploadScheduler.tryAcquire("f4", fileName = "ep05.mkv"))
        assertEquals(4, UploadScheduler.activeCount())

        // Clamping out-of-range inputs
        UploadScheduler.setConfiguredMaxConcurrency(9)
        assertEquals(4, UploadScheduler.getConfiguredMaxConcurrency())
        UploadScheduler.setConfiguredMaxConcurrency(0)
        assertEquals(1, UploadScheduler.getConfiguredMaxConcurrency())

        // Release frees capacity
        UploadScheduler.release("f0")
        assertEquals(3, UploadScheduler.activeCount())
    }

    @Suppress("DEPRECATION")
    @Test
    fun uploadScheduler_adaptiveStepDownOnHighLatencyAndMemoryTrimAndRecovery() {
        UploadScheduler.setConfiguredMaxConcurrency(3)
        val t0 = 1_000_000L

        // Single slow chunk spike MUST NOT throttle (hysteresis)
        UploadScheduler.recordChunkLatency(6_200L, nowMs = t0)
        assertEquals(3, UploadScheduler.getEffectiveMaxConcurrency(nowMs = t0 + 100L))

        // Sustained elevated latency (>=4 samples, >=2 elevated ticks) steps down gradually 3 -> 2
        UploadScheduler.recordChunkLatency(5_800L, nowMs = t0 + 200L)
        UploadScheduler.recordChunkLatency(5_900L, nowMs = t0 + 300L)
        UploadScheduler.recordChunkLatency(6_100L, nowMs = t0 + 400L)
        UploadScheduler.recordChunkLatency(6_300L, nowMs = t0 + 500L)
        assertEquals(2, UploadScheduler.getEffectiveMaxConcurrency(nowMs = t0 + 600L))
        assertEquals(UploadThrottleReason.HIGH_LATENCY, UploadScheduler.state.value.throttleReason)
        assertTrue(UploadScheduler.state.value.isThrottled)

        // Memory trim steps down further (2 -> 1)
        UploadScheduler.onMemoryTrim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW, nowMs = t0 + 700L)
        assertEquals(1, UploadScheduler.getEffectiveMaxConcurrency(nowMs = t0 + 1_000L))
        assertEquals(UploadThrottleReason.LOW_MEMORY, UploadScheduler.state.value.throttleReason)

        // Gradual recovery (+1 slot per cooldown window): 1 -> 2 -> 3
        val afterFirst = t0 + 120_000L
        UploadScheduler.tickRecovery(nowMs = afterFirst)
        assertEquals(2, UploadScheduler.getEffectiveMaxConcurrency(nowMs = afterFirst + 100L))

        val afterSecond = afterFirst + 25_000L
        UploadScheduler.tickRecovery(nowMs = afterSecond)
        assertEquals(3, UploadScheduler.getEffectiveMaxConcurrency(nowMs = afterSecond + 100L))
        assertEquals(UploadThrottleReason.NONE, UploadScheduler.state.value.throttleReason)
        assertFalse(UploadScheduler.state.value.isThrottled)
    }

    @Test
    fun uploadScheduler_adaptiveStepDownOnNetworkError() {
        UploadScheduler.setConfiguredMaxConcurrency(2)
        val t0 = 500_000L
        UploadScheduler.recordNetworkError("Socket closed", nowMs = t0)
        assertEquals(1, UploadScheduler.getEffectiveMaxConcurrency(nowMs = t0 + 1_000L))
        assertEquals(UploadThrottleReason.NETWORK_ERRORS, UploadScheduler.state.value.throttleReason)
        assertTrue(UploadScheduler.tryAcquire("slotA", nowMs = t0 + 1_000L))
        assertFalse(UploadScheduler.tryAcquire("slotB", nowMs = t0 + 1_000L))
    }

    @Test
    fun transferFencingLock_rejectsStaleWorkerAfterLeaseTakeover() = runBlocking {
        val xf = TransferEntity(
            id = "xf_fence",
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
        db.transferDao().upsert(xf)

        val t0 = 100_000L
        val tokenA = db.transferDao().claimLockWithFence("xf_fence", "worker_A", nowMs = t0, leaseDurationMs = 10_000L)
        assertNotNull(tokenA)
        assertEquals(1L, tokenA)

        // Worker B cannot claim while Worker A lease is active
        assertNull(db.transferDao().claimLockWithFence("xf_fence", "worker_B", nowMs = t0 + 5_000L, leaseDurationMs = 10_000L))

        // After lease expiry, Worker B takes over and gets higher fencing token
        val tokenB = db.transferDao().claimLockWithFence("xf_fence", "worker_B", nowMs = t0 + 15_000L, leaseDurationMs = 10_000L)
        assertNotNull(tokenB)
        assertTrue(tokenB!! > tokenA!!)

        // Stale Worker A calls are rejected
        assertEquals(0, db.transferDao().renewLockWithFence("xf_fence", "worker_A", tokenA, nowMs = t0 + 16_000L))
        assertEquals(
            0,
            db.transferDao().updateProgressWithFence(
                "xf_fence", "worker_A", tokenA,
                TransferStatus.COMPLETED.name, 10_000L, 10_000L, 0L, "", t0 + 16_000L
            )
        )
        assertEquals(0, db.transferDao().releaseLockWithFence("xf_fence", "worker_A", tokenA, nowMs = t0 + 16_000L))

        // Current Worker B succeeds
        assertEquals(1, db.transferDao().renewLockWithFence("xf_fence", "worker_B", tokenB, nowMs = t0 + 16_000L))
        assertEquals(
            1,
            db.transferDao().updateProgressWithFence(
                "xf_fence", "worker_B", tokenB,
                TransferStatus.COMPLETED.name, 10_000L, 10_000L, 0L, "", t0 + 17_000L
            )
        )
        assertEquals(1, db.transferDao().releaseLockWithFence("xf_fence", "worker_B", tokenB, nowMs = t0 + 17_000L))
    }

    @Test
    fun teraboxSessionExpiry_expiresAfterTenMinutes() {
        val now = 2_000_000L
        assertEquals(10L * 60L * 1000L, TeraBoxCloudProvider.DEFAULT_MAX_UPLOAD_SESSION_AGE_MS)
        val fresh = UploadCheckpointEntity(
            fileRowId = "k1",
            driveId = "drive_tb",
            remotePath = "/Torrents/Show/ep01.mkv",
            workingHost = "https://www.terabox.com",
            uploadId = "uid_fresh",
            blockListJson = "[\"abc\"]",
            totalSizeBytes = 100_000_000L,
            chunkSizeBytes = TeraBoxCloudProvider.CHUNK_SIZE_BYTES,
            nextPartSeq = 1,
            uploadedBytes = TeraBoxCloudProvider.CHUNK_SIZE_BYTES.toLong(),
            updatedAtMs = now - (9L * 60_000L)
        )
        val stale = fresh.copy(updatedAtMs = now - (11L * 60_000L))

        assertTrue(
            TeraBoxCloudProvider.isUploadSessionReusable(
                cp = fresh,
                driveId = "drive_tb",
                remotePath = "/Torrents/Show/ep01.mkv",
                fileSize = 100_000_000L,
                chunkSize = TeraBoxCloudProvider.CHUNK_SIZE_BYTES,
                nowMs = now
            )
        )
        assertFalse(
            TeraBoxCloudProvider.isUploadSessionReusable(
                cp = stale,
                driveId = "drive_tb",
                remotePath = "/Torrents/Show/ep01.mkv",
                fileSize = 100_000_000L,
                chunkSize = TeraBoxCloudProvider.CHUNK_SIZE_BYTES,
                nowMs = now
            )
        )
    }

    @Test
    fun uploadRateLimiter_respectsUserCapAndUplinkGuard() {
        val limiter = TeraBoxCloudProvider.Companion.UploadRateLimiter()
        assertEquals(0L, limiter.effectiveLimitBytesPerSec(userLimitKbps = 0, uplinkGuardActive = false))
        assertEquals(512L * 1024L, limiter.effectiveLimitBytesPerSec(userLimitKbps = 512, uplinkGuardActive = false))
        assertEquals(200L * 1024L, limiter.effectiveLimitBytesPerSec(userLimitKbps = 0, uplinkGuardActive = true))
        // Picks stricter of user cap vs uplink guard
        assertEquals(128L * 1024L, limiter.effectiveLimitBytesPerSec(userLimitKbps = 128, uplinkGuardActive = true))
        assertEquals(200L * 1024L, limiter.effectiveLimitBytesPerSec(userLimitKbps = 1024, uplinkGuardActive = true))
    }

    @Test
    fun stallDetector_keepsHealthyWhenTotalPayloadDownloadAdvances() {
        val now = 600_000L
        val out = StallDetector.evaluate(
            StallCheckInput(
                dlBps = 10_000L,
                totalWantedDone = 50_000L,
                totalWanted = 1_000_000L,
                lastProgressBytes = 50_000L,
                lastActiveMs = now - 180_000L,
                startedAtMs = now - 240_000L,
                lastPieceReceivedMs = now - 180_000L,
                numPeers = 4,
                numSeeds = 2,
                isFinished = false,
                hasError = false,
                isDownloadingState = true,
                softRecoveryAttempted = true,
                nowMs = now,
                gracePeriodMs = 60_000L,
                stallThresholdMs = 90_000L,
                minSpeedThresholdBps = 25_000L,
                totalPayloadDownload = 120_000L,
                lastPayloadDownload = 100_000L
            )
        )
        assertEquals(StallDecision.HEALTHY, out.decision)
        assertEquals(120_000L, out.updatedLastPayloadDownload)
    }

    @Test
    fun progressMetrics_countsLocalDeletePendingAsUploadedAndNeverPromotesFinishedAsActive() {
        val torrent = TorrentEntity(
            id = "t1",
            infoHash = "0123456789abcdef0123456789abcdef01234567",
            name = "Show",
            magnetOrUri = "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567",
            saveDir = "/sandbox/Show",
            targetDriveId = "tb_drive",
            downloadToCloud = true,
            state = TorrentState.DOWNLOADING.name
        )
        val f0 = TorrentFileEntity(
            id = "t1::0", torrentId = "t1", fileIndex = 0, relativePath = "Show/ep01.mkv",
            fileName = "ep01.mkv", sizeBytes = 1000L, downloadedBytes = 1000L, uploadedBytes = 1000L,
            stage = FileLifecycleStage.COMPLETED.name
        )
        val f1 = TorrentFileEntity(
            id = "t1::1", torrentId = "t1", fileIndex = 1, relativePath = "Show/ep02.mkv",
            fileName = "ep02.mkv", sizeBytes = 1000L, downloadedBytes = 1000L, uploadedBytes = 1000L,
            stage = FileLifecycleStage.LOCAL_DELETE_PENDING.name
        )
        val f2 = TorrentFileEntity(
            id = "t1::2", torrentId = "t1", fileIndex = 2, relativePath = "Show/ep03.mkv",
            fileName = "ep03.mkv", sizeBytes = 1000L, downloadedBytes = 1000L, uploadedBytes = 1000L,
            stage = FileLifecycleStage.REMOTE_VERIFIED.name
        )
        val f3 = TorrentFileEntity(
            id = "t1::3", torrentId = "t1", fileIndex = 3, relativePath = "Show/ep04.mkv",
            fileName = "ep04.mkv", sizeBytes = 1000L, downloadedBytes = 500L, uploadedBytes = 0L,
            stage = FileLifecycleStage.DOWNLOADING.name
        )

        val metrics = computeTorrentProgressMetrics(torrent, listOf(f0, f1, f2, f3))
        assertEquals(4, metrics.totalEligibleFiles)
        assertEquals(3, metrics.uploadedFiles)
        assertEquals("ep04.mkv", metrics.activeFileName)
        assertEquals(FileLifecycleStage.DOWNLOADING, metrics.activeStage)

        // When all files are COMPLETED, activeFileName must be blank
        val allDone = computeTorrentProgressMetrics(
            torrent,
            listOf(f0, f1.copy(stage = FileLifecycleStage.COMPLETED.name), f2.copy(stage = FileLifecycleStage.COMPLETED.name))
        )
        assertEquals(3, allDone.uploadedFiles)
        assertEquals("", allDone.activeFileName)
        assertEquals(FileLifecycleStage.COMPLETED, allDone.activeStage)
    }

    @Test
    fun migration8To9_addsLeaseExpiresAtAndFencingTokenWithoutDataLoss() {
        val dbName = "mig_8_9_test.db"
        context.deleteDatabase(dbName)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(8) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            """
                            CREATE TABLE IF NOT EXISTS transfers (
                                id TEXT NOT NULL PRIMARY KEY,
                                fileName TEXT NOT NULL,
                                type TEXT NOT NULL,
                                status TEXT NOT NULL,
                                sourceDriveId TEXT NOT NULL,
                                sourceDriveLabel TEXT NOT NULL,
                                sourcePath TEXT NOT NULL,
                                targetDriveId TEXT NOT NULL,
                                targetDriveLabel TEXT NOT NULL,
                                targetPath TEXT NOT NULL,
                                totalBytes INTEGER NOT NULL,
                                transferredBytes INTEGER NOT NULL,
                                speedBytesPerSec INTEGER NOT NULL,
                                errorMessage TEXT NOT NULL,
                                retryCount INTEGER NOT NULL,
                                createdAtMs INTEGER NOT NULL,
                                updatedAtMs INTEGER NOT NULL,
                                idempotencyKey TEXT NOT NULL DEFAULT '',
                                workerLockOwner TEXT NOT NULL DEFAULT '',
                                lockTimestamp INTEGER NOT NULL DEFAULT 0
                            )
                            """.trimIndent()
                        )
                        db.execSQL(
                            """
                            INSERT INTO transfers (
                                id, fileName, type, status, sourceDriveId, sourceDriveLabel, sourcePath,
                                targetDriveId, targetDriveLabel, targetPath, totalBytes, transferredBytes,
                                speedBytesPerSec, errorMessage, retryCount, createdAtMs, updatedAtMs,
                                idempotencyKey, workerLockOwner, lockTimestamp
                            ) VALUES (
                                't_keep', 'ep01.mkv', 'UPLOAD', 'QUEUED', 'local', 'Sandbox', '/s/ep01.mkv',
                                'tb', 'TeraBox', '/Torrents/Show/ep01.mkv', 5000, 1000, 0, '', 0, 100, 200,
                                'key1', 'owner1', 1000
                            )
                            """.trimIndent()
                        )
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        val sqlite = helper.writableDatabase
        AirMountDatabase.MIGRATION_8_9.migrate(sqlite)

        sqlite.query("SELECT id, leaseExpiresAt, fencingToken FROM transfers WHERE id = 't_keep'").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("t_keep", cursor.getString(0))
            assertTrue(cursor.getLong(1) > 1000L)
            assertEquals(0L, cursor.getLong(2))
        }
        sqlite.close()
        helper.close()
        context.deleteDatabase(dbName)
    }

    @Test
    fun remoteWebUi_containsLiquidGlassAndWatchdogControls() {
        val html = com.example.remote.RemoteControlWebUi.HTML
        // Visual tokens
        assertTrue(html.contains("#090D1E"))
        assertTrue(html.contains("#2563EB"))
        assertTrue(html.contains("#4F46E5"))
        assertTrue(html.contains("#7C3AED"))
        assertTrue(html.contains("backdrop-filter:blur(24px)"))
        assertTrue(html.contains("24px"))
        assertTrue(html.contains("rgba(255,255,255,0.25)"))
        // Features & Watchdog
        assertTrue(html.contains("Smart Speed Watchdog"))
        assertTrue(html.contains("min=\"10\" max=\"50\" step=\"1\" value=\"25\""))
        assertTrue(html.contains("sparkDl"))
        assertTrue(html.contains("sparkUl"))
        assertTrue(html.contains("sparkPeers"))
        assertTrue(html.contains("/api/watchdog"))
        // Zero external CDN dependencies
        assertFalse(html.contains("https://fonts.googleapis.com"))
        assertFalse(html.contains("https://cdn."))
    }
}
