package com.example

import android.content.ComponentCallbacks2
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.AirMountDatabase
import com.example.data.AppPreferences
import com.example.data.DriveEntity
import com.example.data.DriveProtocol
import com.example.data.FileLifecycleStage
import com.example.data.LedgerFileStatus
import com.example.data.TorrentEntity
import com.example.data.TorrentFileEntity
import com.example.data.TorrentTaskLedgerEntity
import com.example.data.TransferEntity
import com.example.data.TransferStatus
import com.example.diagnostics.DiagnosticsAnalyzer
import com.example.protocol.ConflictResolutionResult
import com.example.protocol.RemoteConflictInfo
import com.example.protocol.RemoteConflictKind
import com.example.protocol.RemoteConflictOperations
import com.example.protocol.RemoteDeleteVerification
import com.example.data.RemoteFile
import com.example.protocol.TeraBoxCloudProvider
import com.example.protocol.TeraBoxSessionTracker
import com.example.protocol.TeraBoxVerification
import com.example.protocol.RemoteVerificationState
import com.example.torrent.StallDetector
import com.example.workers.RemoteConflictCoordinator
import com.example.workers.UploadScheduler
import com.example.workers.UploadThrottleReason
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PartAReliabilityFixesTest {

    private lateinit var db: AirMountDatabase
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AirMountDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        tempDir = File(ctx.filesDir, "part_a_test_${System.nanoTime()}").apply { mkdirs() }
        UploadScheduler.resetForTest(defaultMax = 4)
        TeraBoxSessionTracker.clearAllForTests()
    }

    @After
    fun tearDown() {
        db.close()
        tempDir.deleteRecursively()
        UploadScheduler.resetForTest(defaultMax = 2)
        TeraBoxSessionTracker.clearAllForTests()
    }

    // ---- 1. P0 TeraBox Metadata & Verification ----

    @Test
    fun `invalid non-hex md5 hash from TeraBox log produces SIZE_MATCH_ONLY never CHECKSUM_MISMATCH`() {
        val res = TeraBoxVerification.evaluate(
            expectedLocalSize = 193_578_387L,
            localMd5 = "886fb7547a1bc20474facb015ff57c5e",
            serverSizePresent = true,
            serverSize = 193_578_387L,
            serverMd5Raw = "7b3887630hc47abb5ed63939fd5106ee", // 'h' is non-hex!
            remoteEntryExists = true
        )
        assertFalse(TeraBoxVerification.isValidMd5Hex("7b3887630hc47abb5ed63939fd5106ee"))
        assertTrue(TeraBoxVerification.isInvalidNonHexHash("7b3887630hc47abb5ed63939fd5106ee"))
        assertEquals(RemoteVerificationState.SIZE_MATCH_ONLY, res.state)
        assertFalse(res.isConfirmedMatch)
        assertTrue(res.md5WasInvalidFormat)
    }

    @Test
    fun `missing null and coerced zero size for nonzero local file produce METADATA_UNAVAILABLE`() {
        assertEquals(null, TeraBoxVerification.parseServerSize(JSONObject("{}")))
        assertEquals(null, TeraBoxVerification.parseServerSize(JSONObject("""{"size":null}""")))
        assertEquals(0L, TeraBoxVerification.parseServerSize(JSONObject("""{"size":0}""")))

        val res = TeraBoxVerification.evaluate(
            expectedLocalSize = 193_578_387L,
            localMd5 = "",
            serverSizePresent = true,
            serverSize = 0L,
            serverMd5Raw = "",
            remoteEntryExists = true
        )
        assertEquals(RemoteVerificationState.METADATA_UNAVAILABLE, res.state)
        assertFalse(res.isConfirmedMatch)
    }

    @Test
    fun `valid zero-byte file verifies cleanly`() {
        val emptyMd5 = "d41d8cd98f00b204e9800998ecf8427e"
        val res = TeraBoxVerification.evaluate(
            expectedLocalSize = 0L,
            localMd5 = emptyMd5,
            serverSizePresent = true,
            serverSize = 0L,
            serverMd5Raw = emptyMd5,
            remoteEntryExists = true
        )
        assertEquals(RemoteVerificationState.VERIFIED_IDENTICAL, res.state)
        assertTrue(res.isConfirmedMatch)
    }

    @Test
    fun `valid 32-hex md5 match proves VERIFIED_IDENTICAL and real mismatch flags CHECKSUM_MISMATCH`() {
        val ok = TeraBoxVerification.evaluate(
            expectedLocalSize = 2_000_000L,
            localMd5 = "886fb7547a1bc20474facb015ff57c5e",
            serverSizePresent = true,
            serverSize = 2_000_000L,
            serverMd5Raw = "886fb7547a1bc20474facb015ff57c5e",
            remoteEntryExists = true
        )
        assertEquals(RemoteVerificationState.VERIFIED_IDENTICAL, ok.state)
        assertTrue(ok.isConfirmedMatch)

        val bad = TeraBoxVerification.evaluate(
            expectedLocalSize = 2_000_000L,
            localMd5 = "886fb7547a1bc20474facb015ff57c5e",
            serverSizePresent = true,
            serverSize = 2_000_000L,
            serverMd5Raw = "11111111111111111111111111111111",
            remoteEntryExists = true
        )
        assertEquals(RemoteVerificationState.CHECKSUM_MISMATCH, bad.state)
        assertFalse(bad.isConfirmedMatch)
    }

    @Test
    fun `RemoteConflictInfo classify distinguishes VERIFIED_IDENTICAL vs SIZE_MATCH_ONLY`() {
        val verified = RemoteConflictInfo.classify(
            remotePath = "/a/video.mp4",
            localSize = 1024L,
            remoteSize = 1024L,
            localMd5 = "886fb7547a1bc20474facb015ff57c5e",
            remoteMd5 = "886fb7547a1bc20474facb015ff57c5e",
            remoteConfirmedPresent = true
        )
        assertEquals(RemoteConflictKind.IDENTICAL, verified.kind)
        assertTrue(verified.reason.contains("VERIFIED_IDENTICAL"))

        val sizeOnly = RemoteConflictInfo.classify(
            remotePath = "/a/big.mkv",
            localSize = 500_000_000L,
            remoteSize = 500_000_000L,
            localMd5 = "",
            remoteMd5 = "7b3887630hc47abb5ed63939fd5106ee",
            remoteConfirmedPresent = true
        )
        assertEquals(RemoteConflictKind.IDENTICAL, sizeOnly.kind)
        assertTrue(sizeOnly.reason.contains("SIZE_MATCH_ONLY"))
        assertFalse(sizeOnly.reason.contains("VERIFIED_IDENTICAL"))
    }

    // ---- 2. P0 Session Tracker Path Invalidation ----

    @Test
    fun `TeraBoxSessionTracker invalidatePath evicts all stale sessions for remote path`() {
        val now = System.currentTimeMillis()
        TeraBoxSessionTracker.recordSessionCreated("d1", "/Torrents/file.mkv", "up_1", createdAtMs = now - 600_000L)
        TeraBoxSessionTracker.recordSessionCreated("d1", "/Torrents/other.mkv", "up_2", createdAtMs = now)
        TeraBoxSessionTracker.invalidatePath("d1", "/Torrents/file.mkv")
        assertEquals(null, TeraBoxSessionTracker.getSessionCreatedAtMs("d1", "/Torrents/file.mkv", "up_1"))
        assertNotNull(TeraBoxSessionTracker.getSessionCreatedAtMs("d1", "/Torrents/other.mkv", "up_2"))
    }

    // ---- 3. P1 Upload Scheduler & Concurrency ----

    @Test
    fun `errno 31355 never triggers global SERVER_THROTTLING while HTTP 429 does`() {
        val t0 = 1_000_000L
        UploadScheduler.resetForTest(defaultMax = 4)

        UploadScheduler.recordSessionCreateLatency(500L, errno = 31355, nowMs = t0)
        UploadScheduler.recordMergeLatency(800L, errno = 31355, httpStatus = 200, nowMs = t0 + 1000L)
        UploadScheduler.recordSessionError("SUPERFILE2 errno=31355", nowMs = t0 + 2000L)

        val stateAfter31355 = UploadScheduler.state.value
        assertEquals(4, stateAfter31355.effectiveMaxConcurrency)
        assertEquals(0, stateAfter31355.telemetry.serverThrottleEvents)
        assertEquals(3, stateAfter31355.telemetry.sessionErrorEvents)
        assertFalse(stateAfter31355.telemetry.serverThrottleHoldActive)

        // Genuine HTTP 429 MUST trigger SERVER_THROTTLING and step down by 1
        UploadScheduler.recordMergeLatency(900L, errno = 0, httpStatus = 429, nowMs = t0 + 3000L)
        val stateAfter429 = UploadScheduler.state.value
        assertEquals(3, stateAfter429.effectiveMaxConcurrency)
        assertEquals(UploadThrottleReason.SERVER_THROTTLING, stateAfter429.throttleReason)
        assertTrue(stateAfter429.telemetry.serverThrottleHoldActive)
    }

    @Test
    fun `slow chunk transfer with healthy server ack classifies as HIGH_LATENCY not SERVER_THROTTLING`() {
        val t0 = 2_000_000L
        UploadScheduler.resetForTest(defaultMax = 4)
        repeat(6) { i ->
            UploadScheduler.recordChunkMetrics(
                chunkTransferMs = 10_500L,
                serverResponseMs = 888L,
                nowMs = t0 + i * 2_000L
            )
        }
        val st = UploadScheduler.state.value
        assertEquals(UploadThrottleReason.HIGH_LATENCY, st.throttleReason)
        assertEquals(0, st.telemetry.serverThrottleEvents)
    }

    @Test
    fun `queue fairness prevents stranding oldest waiter`() {
        val t0 = 3_000_000L
        UploadScheduler.resetForTest(defaultMax = 2)
        assertTrue(UploadScheduler.tryAcquire("a", nowMs = t0))
        assertTrue(UploadScheduler.tryAcquire("b", nowMs = t0))
        // 'c' waits
        assertFalse(UploadScheduler.tryAcquire("c", nowMs = t0))
        UploadScheduler.release("a")
        // 65s later 'd' tries to cut in front of 'c' — fairness holds the slot for 'c'
        assertFalse(UploadScheduler.tryAcquire("d", nowMs = t0 + 65_000L))
        assertTrue(UploadScheduler.tryAcquire("c", nowMs = t0 + 65_000L))
    }

    // ---- 4. P1 Memory-Aware Concurrency ----

    @Test
    fun `isolated trim callback on healthy RAM does NOT drop 4 to 1 while genuine pressure does`() {
        val t0 = 4_000_000L
        UploadScheduler.resetForTest(defaultMax = 4)

        // Isolated critical callback while device has 973 MB free and 177 MB PSS
        @Suppress("DEPRECATION")
        UploadScheduler.onMemoryTrim(
            level = ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            availRamMb = 973L,
            pssMb = 177L,
            totalRamMb = 3_800L,
            nowMs = t0
        )
        assertEquals(4, UploadScheduler.getEffectiveMaxConcurrency(t0))

        // Second callback still healthy -> gentle step down by 1 (4 -> 3), NOT 4 -> 1
        @Suppress("DEPRECATION")
        UploadScheduler.onMemoryTrim(
            level = ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            availRamMb = 973L,
            pssMb = 177L,
            totalRamMb = 3_800L,
            nowMs = t0 + 5_000L
        )
        assertEquals(3, UploadScheduler.getEffectiveMaxConcurrency(t0 + 5_000L))

        // Genuine low RAM pressure (280 MB free) -> clamps to 1
        @Suppress("DEPRECATION")
        UploadScheduler.onMemoryTrim(
            level = ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            availRamMb = 280L,
            pssMb = 310L,
            totalRamMb = 3_800L,
            nowMs = t0 + 10_000L
        )
        assertEquals(1, UploadScheduler.getEffectiveMaxConcurrency(t0 + 10_000L))
    }

    // ---- 5. P1 Torrent Watchdog & Diagnostics ----

    @Test
    fun `watchdog reannounces only on zero peers or zero seeds and applies exponential backoff`() {
        val t0 = 5_000_000L
        val zeroPeers = StallDetector.evaluateLowSpeedWatchdog(
            StallDetector.LowSpeedWatchdogInput(
                isDownloading = true, isComplete = false, hasMetadata = true,
                dlBps = 0L, nowMs = t0 + 40_000L, startedAtMs = t0, lowSpeedSinceMs = t0 + 15_000L,
                gracePeriodMs = 15_000L, minSpeedThresholdBps = 302 * 1024L, lowSpeedDurationMs = 10_000L,
                numPeers = 0, numSeeds = 0
            )
        )
        assertFalse(zeroPeers.shouldRestart)
        assertTrue(zeroPeers.shouldReannounceOnly)

        val zeroSeeds = StallDetector.evaluateLowSpeedWatchdog(
            StallDetector.LowSpeedWatchdogInput(
                isDownloading = true, isComplete = false, hasMetadata = true,
                dlBps = 0L, nowMs = t0 + 40_000L, startedAtMs = t0, lowSpeedSinceMs = t0 + 15_000L,
                gracePeriodMs = 15_000L, minSpeedThresholdBps = 302 * 1024L, lowSpeedDurationMs = 10_000L,
                numPeers = 5, numSeeds = 0
            )
        )
        assertFalse(zeroSeeds.shouldRestart)
        assertTrue(zeroSeeds.shouldReannounceOnly)

        // Backoff cooldown blocks immediate second pause/resume after a recent restart
        val inBackoff = StallDetector.evaluateLowSpeedWatchdog(
            StallDetector.LowSpeedWatchdogInput(
                isDownloading = true, isComplete = false, hasMetadata = true,
                dlBps = 10_000L, nowMs = t0 + 40_000L, startedAtMs = t0, lowSpeedSinceMs = t0 + 15_000L,
                gracePeriodMs = 15_000L, minSpeedThresholdBps = 302 * 1024L, lowSpeedDurationMs = 10_000L,
                numPeers = 10, numSeeds = 3,
                consecutiveRestarts = 2,
                lastRestartMs = t0 + 25_000L // 15s ago < 30s backoff
            )
        )
        assertFalse(inBackoff.shouldRestart)
        assertTrue(inBackoff.backoffCooldownMs >= 30_000L)
    }

    @Test
    fun `DiagnosticsAnalyzer prints actual configured watchdog threshold and duration`() {
        val logFile = File(tempDir, "session.jsonl")
        val lines = (1..4).map { i ->
            """{"ts":${1000L * i},"lvl":"WARN","cat":"TORRENT_STATE","msg":"Low speed stall restart #$i"}"""
        }
        logFile.writeText(lines.joinToString("\n"))
        val prefs = AppPreferences(stallMinSpeedKbps = 302, stallCheckIntervalSec = 10, stallGracePeriodSec = 15)
        val report = DiagnosticsAnalyzer.analyzeFiles(listOf(logFile), prefs)
        val stallInsight = report.insights.firstOrNull { it.category == "TORRENT ENGINE" && it.title.contains("Stalls") }
        assertNotNull(stallInsight)
        assertTrue(stallInsight!!.recommendation.contains("302 KB/s"))
        assertTrue(stallInsight.recommendation.contains("10s"))
        assertFalse(stallInsight.recommendation.contains("default 30 KB/s"))
    }

    // ---- 6. P0 Replace & Conflict Coordination ----

    @Test
    fun `RemoteConflictCoordinator skips only with explicit VERIFIED_IDENTICAL vs SIZE_MATCH_ONLY message and preserves local file`() = runBlocking {
        val hash = "a".repeat(40)
        val content = "hello-terabox-reliable".toByteArray()
        val localFile = File(tempDir, "sample.txt").apply { writeBytes(content) }
        val md5 = MessageDigest.getInstance("MD5").digest(content).joinToString("") { "%02x".format(it) }

        db.driveDao().upsert(DriveEntity(id = "d1", name = "Tera", driveLetter = "T", protocol = DriveProtocol.TERABOX.name))
        db.torrentDao().upsert(TorrentEntity(id = "t1", name = "T1", infoHash = hash, magnetOrUri = "magnet:?xt=urn:btih:$hash", saveDir = tempDir.absolutePath, targetDriveId = "d1"))
        db.torrentFileDao().upsertAll(listOf(
            TorrentFileEntity(id = "t1::0", torrentId = "t1", fileIndex = 0, fileName = "sample.txt", relativePath = "sample.txt", sizeBytes = content.size.toLong(), downloadedBytes = content.size.toLong(), stage = FileLifecycleStage.REMOTE_CONFLICT.name, remotePath = "/Torrents/sample.txt", quarantined = true, remoteConflict = true)
        ))
        db.torrentTaskLedgerDao().upsertAll(listOf(
            TorrentTaskLedgerEntity(id = "$hash::0", infoHash = hash, torrentName = "T1", fileIndex = 0, relativePath = "sample.txt", fileName = "sample.txt", sizeBytes = content.size.toLong(), status = LedgerFileStatus.FAILED.name, remotePath = "/Torrents/sample.txt")
        ))
        val txId = "tor_tx_${hash}_0"
        db.transferDao().upsert(TransferEntity(id = txId, type = "UPLOAD", fileName = "sample.txt", sourceDriveId = "local", sourceDriveLabel = "Local", sourcePath = localFile.absolutePath, targetDriveId = "d1", targetDriveLabel = "Tera", targetPath = "/Torrents/sample.txt", status = TransferStatus.FAILED.name, totalBytes = content.size.toLong()))

        val fakeOps = object : RemoteConflictOperations {
            override suspend fun invalidateCachesForFile(fullPath: String) {}
            override suspend fun lookupRemoteFile(fullPath: String): Pair<Int, RemoteFile?> =
                0 to RemoteFile("sample.txt", fullPath, false, content.size.toLong(), md5 = md5)
            override suspend fun deleteRemoteFileAndVerify(
                fullPath: String,
                maxPolls: Int,
                initialDelayMs: Long
            ): RemoteDeleteVerification = RemoteDeleteVerification.ConfirmedDeleted
            override fun isAuthErrno(errno: Int): Boolean = false
            override fun describeError(errno: Int): String = "errno=$errno"
        }

        val coord = RemoteConflictCoordinator(
            db = db,
            operationsFactory = { fakeOps },
            isAutoReplaceIncompleteEnabled = { true },
            enqueueUpload = {}
        )
        val result = coord.skipAndVerifyExisting(txId)
        assertTrue(result is ConflictResolutionResult.SkippedAndVerified)
        assertTrue((result as ConflictResolutionResult.SkippedAndVerified).message.contains("checksum & size match"))
        assertTrue(localFile.exists())
    }

    @Test
    fun `concurrent replace requests on same remotePath serialize safely via shared lock`() = runBlocking {
        var deleteCount = 0
        val lock = TeraBoxCloudProvider.withRemotePathLock("d1", "/shared/movie.mkv") { "ok" }
        assertEquals("ok", lock)

        val d1 = async {
            TeraBoxCloudProvider.withRemotePathLock("d1", "/shared/movie.mkv") {
                deleteCount++
                delay(80L)
                deleteCount
            }
        }
        val d2 = async {
            TeraBoxCloudProvider.withRemotePathLock("d1", "/shared/movie.mkv") {
                assertEquals(1, deleteCount)
                deleteCount + 1
            }
        }
        assertEquals(1, d1.await())
        assertEquals(2, d2.await())
    }
}
