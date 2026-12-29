package com.example

import android.content.Context
import android.os.ParcelFileDescriptor
import android.content.res.AssetFileDescriptor
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.AirMountDatabase
import com.example.data.TransferEntity
import com.example.data.TransferStatus
import com.example.data.TransferType
import com.example.protocol.NonSeekableSafStager
import com.example.protocol.NonSeekableStagingResult
import com.example.protocol.SafChunkedUploadSource
import com.example.protocol.SafSourceIdentity
import com.example.protocol.SkipProgressGuard
import com.example.protocol.SourceSkipAbortedException
import com.example.protocol.StagingPreflightResult
import com.example.protocol.TeraBoxCloudProvider
import com.example.protocol.TeraBoxSessionTracker
import com.example.protocol.UploadCheckpointSidecar
import com.example.protocol.UploadCheckpointSidecarStore
import com.example.protocol.skipExactlyBounded
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SafStagingPreflightProgressTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var db: AirMountDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AirMountDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        SkipProgressGuard.resetAllForTests()
        TeraBoxSessionTracker.clearAllForTests()
    }

    @After
    fun tearDown() {
        db.close()
        SkipProgressGuard.resetAllForTests()
        TeraBoxSessionTracker.clearAllForTests()
    }

    private fun makeNonSeekableSource(name: String, sizeBytes: Long, onOpen: (() -> Unit)? = null): SafChunkedUploadSource =
        SafChunkedUploadSource(
            contentResolver = null,
            uri = null,
            initialIdentity = SafSourceIdentity(
                docUri = "content://remote/$name",
                sizeBytes = sizeBytes,
                lastModifiedMs = 1_730_000_000_000L,
                displayName = name
            ),
            streamOpener = {
                onOpen?.invoke()
                ByteArrayInputStream(ByteArray(0))
            },
            seekableDescriptorOpener = { null },
            metadataVerifier = { true }
        )

    private fun makeSeekableSource(name: String, backingFile: File): SafChunkedUploadSource {
        val identity = SafSourceIdentity(
            docUri = "content://local/$name",
            sizeBytes = backingFile.length(),
            lastModifiedMs = backingFile.lastModified(),
            displayName = name
        )
        return SafChunkedUploadSource(
            contentResolver = null,
            uri = null,
            initialIdentity = identity,
            seekableDescriptorOpener = {
                val pfd = ParcelFileDescriptor.open(backingFile, ParcelFileDescriptor.MODE_READ_ONLY)
                AssetFileDescriptor(pfd, 0L, backingFile.length())
            },
            metadataVerifier = { true }
        )
    }

    // 1. A 3 GB non-seekable source with insufficient staging capacity (default 1 GiB budget)
    @Test
    fun threeGbNonSeekableSource_failsPreflightUnderDefault1GbBudget() {
        val dir = File(tempFolder.root, "files/stage_3gb")
        val stager = NonSeekableSafStager(
            stagingDir = dir,
            reserveBytes = NonSeekableSafStager.MIN_STAGING_FREE_RESERVE_BYTES,
            maxTotalStagingBytes = NonSeekableSafStager.DEFAULT_MAX_TOTAL_STAGING_BYTES, // 1 GiB
            availableSpaceProvider = { 10L * 1024L * 1024L * 1024L } // 10 GiB free on disk
        )
        val threeGb = 3L * 1024L * 1024L * 1024L
        val src = makeNonSeekableSource("movie_3gb.mkv", threeGb)
        val res = stager.preflightCheck("k-3gb", src, TeraBoxCloudProvider.CHUNK_SIZE_BYTES)
        src.close()

        assertTrue(res is StagingPreflightResult.InsufficientStagingCapacity)
        val insuff = res as StagingPreflightResult.InsufficientStagingCapacity
        assertEquals(threeGb, insuff.requiredBytes)
        assertEquals(NonSeekableSafStager.DEFAULT_MAX_TOTAL_STAGING_BYTES, insuff.budgetBytes)
        val msg = SkipProgressGuard.formatInsufficientStagingMessage(insuff)
        assertTrue(msg.contains(SkipProgressGuard.STATUS_PAUSED_STAGING))
        assertTrue(msg.contains("3.00 GiB"))
        assertTrue(msg.contains("1.00 GiB"))
    }

    // 2. A source that repeatedly reaches the same offset before yielding
    @Test
    fun sourceRepeatedlyStallingAtSameOffset_incrementsStallCounterAndTracksTelemetry() {
        val txId = "tx-stall-same"
        val offset = 500L * 1024L * 1024L // 500 MiB

        val run1 = SkipProgressGuard.recordRun(txId, offsetReached = offset, rereadBytes = offset, skipDurationMs = 480_000L, chunkUploaded = false)
        assertEquals(1, run1.stalledSkipRuns)
        assertFalse(SkipProgressGuard.shouldPauseForNoProgress(txId))

        // Second run hits exact same offset with zero chunk uploaded -> pause!
        val run2 = SkipProgressGuard.recordRun(txId, offsetReached = offset, rereadBytes = offset, skipDurationMs = 480_000L, chunkUploaded = false)
        assertEquals(2, run2.stalledSkipRuns)
        assertEquals(offset * 2L, run2.totalRereadBytes)
        assertTrue(SkipProgressGuard.shouldPauseForNoProgress(txId))
    }

    // 3. Detection of repeated no-progress retries (resets when chunk uploads or offset advances meaningfully >= 4 MiB)
    @Test
    fun forwardProgressOrChunkUpload_resetsNoProgressRetryCounter() {
        val txId = "tx-reset-progress"
        val baseOffset = 4L * 1024L * 1024L
        SkipProgressGuard.recordRun(txId, offsetReached = baseOffset, rereadBytes = baseOffset, skipDurationMs = 60_000L, chunkUploaded = false)
        assertEquals(1, SkipProgressGuard.snapshotFor(txId).stalledSkipRuns)

        // Meaningful offset advance (>= 4 MiB chunk) -> resets stalled counter
        val advancedOffset = baseOffset + SkipProgressGuard.MIN_MEANINGFUL_PROGRESS_BYTES
        val advanced = SkipProgressGuard.recordRun(txId, offsetReached = advancedOffset, rereadBytes = advancedOffset, skipDurationMs = 60_000L, chunkUploaded = false)
        assertEquals(0, advanced.stalledSkipRuns)

        // Stall once, then upload a chunk -> resets again
        SkipProgressGuard.recordRun(txId, offsetReached = advancedOffset, rereadBytes = advancedOffset, skipDurationMs = 60_000L, chunkUploaded = false)
        assertEquals(1, SkipProgressGuard.snapshotFor(txId).stalledSkipRuns)
        val chunkOk = SkipProgressGuard.recordRun(txId, offsetReached = advancedOffset, rereadBytes = 0L, skipDurationMs = 5_000L, chunkUploaded = true)
        assertEquals(0, chunkOk.stalledSkipRuns)
        assertFalse(SkipProgressGuard.shouldPauseForNoProgress(txId))
    }

    // 4. Correct transition to a recoverable waiting state (not FAILED)
    @Test
    fun waitingStates_areDistinctFromFailedAndRecoverableInLedger() = runBlocking {
        assertTrue(TransferStatus.WAITING_FOR_STAGING_SPACE.isWaiting)
        assertTrue(TransferStatus.WAITING_FOR_SOURCE_ACCESS.isWaiting)
        assertFalse(TransferStatus.FAILED.isWaiting)
        assertEquals("Waiting for staging storage", TransferStatus.WAITING_FOR_STAGING_SPACE.label)
        assertEquals("Waiting for source access", TransferStatus.WAITING_FOR_SOURCE_ACCESS.label)
        assertEquals("Resuming from verified chunk 125/750", SkipProgressGuard.resumingChunkStatus(125, 750))

        val txId = "tx-waiting-ledger"
        db.transferDao().upsert(
            TransferEntity(
                id = txId,
                type = TransferType.UPLOAD.name,
                sourceDriveId = "saf",
                sourceDriveLabel = "Device",
                sourcePath = "content://remote/big.mkv",
                targetDriveId = "drive-tb",
                targetDriveLabel = "TeraBox",
                targetPath = "/AutoCloud/big.mkv",
                fileName = "big.mkv",
                totalBytes = 3L * 1024L * 1024L * 1024L,
                status = TransferStatus.WAITING_FOR_STAGING_SPACE.name,
                errorMessage = SkipProgressGuard.STATUS_PAUSED_STAGING
            )
        )
        val stored = db.transferDao().getById(txId)
        assertNotNull(stored)
        assertEquals(TransferStatus.WAITING_FOR_STAGING_SPACE, stored!!.statusEnum)
        assertTrue(stored.statusEnum.isWaiting)
    }

    // 5. Successful retry after staging capacity becomes available
    @Test
    fun retryAfterStagingCapacityBecomesAvailable_passesPreflightAndStages() {
        var freeDisk = 50L * 1024L * 1024L // 50 MiB free initially
        val dir = File(tempFolder.root, "files/stage_retry")
        val payload = ByteArray(100 * 1024) { it.toByte() }
        val stager = NonSeekableSafStager(
            stagingDir = dir,
            reserveBytes = 64L * 1024L * 1024L,
            maxTotalStagingBytes = 1024L * 1024L * 1024L,
            availableSpaceProvider = { freeDisk }
        )
        val src = SafChunkedUploadSource(
            contentResolver = null,
            uri = null,
            initialIdentity = SafSourceIdentity("content://remote/retry.bin", payload.size.toLong(), 1000L, "retry.bin"),
            streamOpener = { ByteArrayInputStream(payload) },
            seekableDescriptorOpener = { null },
            metadataVerifier = { true }
        )

        val blocked = stager.preflightCheck("k-retry", src, 32 * 1024)
        assertTrue(blocked is StagingPreflightResult.InsufficientStagingCapacity)

        // User frees persistent storage -> retry succeeds cleanly
        freeDisk = 512L * 1024L * 1024L
        val allowed = stager.preflightCheck("k-retry", src, 32 * 1024)
        assertTrue(allowed is StagingPreflightResult.StagingCanProceed)

        val staged = stager.stageIfCapacityAvailable("k-retry", src, 32 * 1024)
        assertTrue(staged is NonSeekableStagingResult.Staged)
        src.close()
    }

    // 6. A larger configurable staging budget (3 GB file allowed under 4 GiB budget)
    @Test
    fun largerConfigurableStagingBudget_allows3GbNonSeekablePreflight() {
        val dir = File(tempFolder.root, "files/stage_4gb")
        val stager = NonSeekableSafStager(
            stagingDir = dir,
            reserveBytes = NonSeekableSafStager.MIN_STAGING_FREE_RESERVE_BYTES,
            maxTotalStagingBytes = NonSeekableSafStager.DEFAULT_MAX_TOTAL_STAGING_BYTES,
            availableSpaceProvider = { 10L * 1024L * 1024L * 1024L }
        )
        val threeGb = 3L * 1024L * 1024L * 1024L
        val src = makeNonSeekableSource("movie_3gb.mkv", threeGb)

        assertTrue(stager.preflightCheck("k-3gb", src, TeraBoxCloudProvider.CHUNK_SIZE_BYTES) is StagingPreflightResult.InsufficientStagingCapacity)

        // Dynamically raise budget to 4 GiB (no restart needed)
        stager.updateMaxTotalStagingBytes(4L * 1024L * 1024L * 1024L)
        assertTrue(stager.preflightCheck("k-3gb", src, TeraBoxCloudProvider.CHUNK_SIZE_BYTES) is StagingPreflightResult.StagingCanProceed)
        src.close()
    }

    // 7. Concurrent uploads competing for staging reservations
    @Test
    fun concurrentUploadsCompetingForStagingReservations_neverExceedGlobalCap() {
        val dir = File(tempFolder.root, "files/stage_compete")
        val payloadSize = 150 * 1024
        val stager = NonSeekableSafStager(
            stagingDir = dir,
            reserveBytes = 1024L,
            maxTotalStagingBytes = 350L * 1024L, // Allows at most 2 concurrent 150 KB files
            availableSpaceProvider = { 500L * 1024L * 1024L }
        )
        val pool = Executors.newFixedThreadPool(5)
        val start = CountDownLatch(1)
        val done = CountDownLatch(5)
        val stagedCount = AtomicInteger(0)
        val skippedCount = AtomicInteger(0)

        for (i in 0 until 5) {
            pool.submit {
                try {
                    start.await()
                    val data = ByteArray(payloadSize) { i.toByte() }
                    val src = SafChunkedUploadSource(
                        contentResolver = null,
                        uri = null,
                        initialIdentity = SafSourceIdentity("content://remote/c$i.bin", payloadSize.toLong(), 100L, "c$i.bin"),
                        streamOpener = { ByteArrayInputStream(data) },
                        seekableDescriptorOpener = { null },
                        metadataVerifier = { true }
                    )
                    when (stager.stageIfCapacityAvailable("c-$i", src, 64 * 1024)) {
                        is NonSeekableStagingResult.Staged -> stagedCount.incrementAndGet()
                        is NonSeekableStagingResult.Skipped -> skippedCount.incrementAndGet()
                    }
                    src.close()
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        assertTrue(done.await(15, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertEquals(2, stagedCount.get())
        assertEquals(3, skippedCount.get())
        assertTrue(stager.currentStagingUsageBytes() <= 350L * 1024L)
    }

    // 8. No deletion of active staging files when capacity is insufficient
    @Test
    fun insufficientCapacityPreflightAndCleanup_neverDeletesActiveStagingFiles() {
        val dir = File(tempFolder.root, "files/stage_nodelete")
        val stager = NonSeekableSafStager(
            stagingDir = dir,
            reserveBytes = 1024L,
            maxTotalStagingBytes = 300L * 1024L,
            availableSpaceProvider = { 500L * 1024L * 1024L }
        )
        val activeData = ByteArray(200 * 1024) { 7 }
        val activeSrc = SafChunkedUploadSource(
            contentResolver = null, uri = null,
            initialIdentity = SafSourceIdentity("content://remote/active.bin", activeData.size.toLong(), 10L, "active.bin"),
            streamOpener = { ByteArrayInputStream(activeData) }, seekableDescriptorOpener = { null }, metadataVerifier = { true }
        )
        val first = stager.stageIfCapacityAvailable("k-active", activeSrc, 64 * 1024)
        assertTrue(first is NonSeekableStagingResult.Staged)
        val activeFile = (first as NonSeekableStagingResult.Staged).stagedFile

        // Second file cannot fit -> must fail preflight WITHOUT deleting activeFile
        val secondSrc = makeNonSeekableSource("second.bin", 200L * 1024L)
        val secondPreflight = stager.preflightCheck("k-second", secondSrc, 64 * 1024)
        assertTrue(secondPreflight is StagingPreflightResult.InsufficientStagingCapacity)
        assertTrue("Active staging file must remain intact", activeFile.exists())
        assertEquals(0, stager.cleanupAbandonedStages(emptySet()))
        assertTrue("Active stage must not be swept by abandoned cleanup", activeFile.exists())

        activeSrc.close()
        secondSrc.close()
        stager.unregisterActiveStage("k-active")
    }

    // 9. No upload-session creation / remote stream open when preflight fails
    @Test
    fun failedPreflight_neverOpensRemoteSourceStreamOrCreatesSession() {
        val opens = AtomicInteger(0)
        val dir = File(tempFolder.root, "files/stage_noopen")
        val stager = NonSeekableSafStager(
            stagingDir = dir,
            reserveBytes = 32L * 1024L * 1024L,
            maxTotalStagingBytes = 1024L * 1024L * 1024L,
            availableSpaceProvider = { 10L * 1024L * 1024L }
        )
        val src = makeNonSeekableSource("huge.bin", 2L * 1024L * 1024L * 1024L) { opens.incrementAndGet() }
        val preflight = stager.preflightCheck("k-noopen", src, TeraBoxCloudProvider.CHUNK_SIZE_BYTES)
        src.close()

        assertTrue(preflight is StagingPreflightResult.InsufficientStagingCapacity)
        assertEquals("Failed preflight must never open the remote SAF stream", 0, opens.get())
    }

    // 10. Successful resumption after sufficient storage is provided (existing stage reused with 0 reread)
    @Test
    fun existingCompletedStage_reusedOnPreflightWithZeroRereadBytes() {
        val dir = File(tempFolder.root, "files/stage_resume")
        val payload = ByteArray(128 * 1024) { (it % 251).toByte() }
        val stager = NonSeekableSafStager(dir, reserveBytes = 1024L, availableSpaceProvider = { 100L * 1024L * 1024L })
        val opens = AtomicInteger(0)
        val src1 = SafChunkedUploadSource(
            contentResolver = null, uri = null,
            initialIdentity = SafSourceIdentity("content://remote/resume.bin", payload.size.toLong(), 100L, "resume.bin"),
            streamOpener = { opens.incrementAndGet(); ByteArrayInputStream(payload) },
            seekableDescriptorOpener = { null }, metadataVerifier = { true }
        )
        val staged = stager.stageIfCapacityAvailable("k-resume", src1, 32 * 1024) as NonSeekableStagingResult.Staged
        src1.close()
        assertEquals(1, opens.get())

        // Simulate next WorkManager run: preflight returns ExistingStageReady with 0 additional opens
        val src2 = makeNonSeekableSource("resume.bin", payload.size.toLong()) { opens.incrementAndGet() }
        val preflight = stager.preflightCheck("k-resume", src2, 32 * 1024)
        assertTrue(preflight is StagingPreflightResult.ExistingStageReady)
        src2.attachStagedFile((preflight as StagingPreflightResult.ExistingStageReady).stagedFile, bytesWrittenThisRun = 0L)
        assertTrue(src2.supportsRandomAccess)
        assertEquals(0L, src2.rereadStats().rereadBytesTotal)
        assertEquals(1, opens.get())
        assertEquals(staged.stagedFile.absolutePath, src2.rereadStats().stagedFilePath)
        src2.close()
    }

    // 11. Seekable sources continue without unnecessary staging even under tight staging budget
    @Test
    fun seekableSource_bypassesStagingCompletelyEvenWhenStagingBudgetIsFull() {
        val backing = File(tempFolder.root, "seekable_movie.bin").apply {
            writeBytes(ByteArray(256 * 1024) { it.toByte() })
        }
        val dir = File(tempFolder.root, "files/stage_seekable")
        val stager = NonSeekableSafStager(
            stagingDir = dir,
            reserveBytes = 500L * 1024L * 1024L, // Virtually zero free disk for staging
            maxTotalStagingBytes = 1024L,
            availableSpaceProvider = { 0L }
        )
        val src = makeSeekableSource("seekable_movie.bin", backing)
        val preflight = stager.preflightCheck("k-seek", src, 64 * 1024)
        src.close()

        assertTrue(preflight is StagingPreflightResult.SeekableNoStagingNeeded)
        assertEquals(0L, stager.currentStagingUsageBytes())
    }

    // 12. Existing checkpoint and backup compatibility (v1 + v2)
    @Test
    fun existingCheckpointsAndBackupFormat_remainFullyCompatible() {
        val store = UploadCheckpointSidecarStore(File(tempFolder.root, "sidecars_compat"))
        val meta = UploadCheckpointSidecar(
            fileRowId = "compat-row",
            cleanWorkingHost = "https://c-jp.terabox.com#precreate_ts=123",
            sessionCreatedAtMs = 1_730_000_000_000L,
            sourceFingerprint = "abcdef0123456789",
            acknowledgedChunks = setOf(0, 1),
            chunkSha256ByIndex = mapOf(0 to "a".repeat(64), 1 to "b".repeat(64)),
            expectedUploadId = "uid-compat",
            totalChunks = 2,
            nextPartSeq = 2,
            uploadedBytes = 8192L
        )
        // V1 JSON serialization still parses cleanly
        val v1Json = UploadCheckpointSidecarStore.serializeWithIntegrity(meta)
        val v1Parsed = UploadCheckpointSidecarStore.parseAndVerify(v1Json)
        assertNotNull(v1Parsed)
        assertEquals(UploadCheckpointSidecarStore.SCHEMA_VERSION_V1, v1Parsed!!.schemaVersion)

        // V2 segmented store backup/restore round-trips cleanly
        store.writeOrThrow(meta)
        val backupDir = File(tempFolder.root, "backup_compat").apply { mkdirs() }
        store.exportAllSanitizedForBackup().forEach { File(backupDir, it.relativeName).writeBytes(it.bytes) }
        val dst = UploadCheckpointSidecarStore(File(tempFolder.root, "dst_compat"))
        assertEquals(1, dst.restoreFromBackupDir(backupDir))
        val restored = dst.read("compat-row")
        assertNotNull(restored)
        assertEquals("https://c-jp.terabox.com", restored!!.cleanWorkingHost)
        assertEquals(2, restored.chunkSha256ByIndex.size)
    }

    // 13. Small buffer jitter (< 4 MiB) does NOT reset stalled counter
    @Test
    fun nearSameOffsetJitter_stillTriggersNoProgressPause() {
        val txId = "tx-jitter"
        val off1 = 500L * 1024L * 1024L
        val off2 = off1 + 64L * 1024L // Only one 64 KiB buffer farther

        SkipProgressGuard.recordRun(txId, offsetReached = off1, rereadBytes = off1, skipDurationMs = 120_000L, chunkUploaded = false)
        assertFalse(SkipProgressGuard.shouldPauseForNoProgress(txId))

        val run2 = SkipProgressGuard.recordRun(txId, offsetReached = off2, rereadBytes = off2, skipDurationMs = 120_000L, chunkUploaded = false)
        assertEquals(2, run2.stalledSkipRuns)
        assertTrue("Tiny 64 KiB jitter must NOT reset no-progress retry guard", SkipProgressGuard.shouldPauseForNoProgress(txId))
    }

    // 14. Repeated full-budget skip runs pause even if offset advances past 4 MiB
    @Test
    fun repeatedFullBudgetRunsWithoutChunkUpload_pauseTransfer() {
        val txId = "tx-full-budget"
        val fullBudget = SkipProgressGuard.FULL_BUDGET_DURATION_MS + 10_000L

        val r1 = SkipProgressGuard.recordRun(txId, offsetReached = 100L * 1024L * 1024L, rereadBytes = 100L * 1024L * 1024L, skipDurationMs = fullBudget, chunkUploaded = false)
        assertEquals(1, r1.fullBudgetSkipRuns)
        assertFalse(SkipProgressGuard.shouldPauseForNoProgress(txId))

        val r2 = SkipProgressGuard.recordRun(txId, offsetReached = 120L * 1024L * 1024L, rereadBytes = 120L * 1024L * 1024L, skipDurationMs = fullBudget, chunkUploaded = false)
        assertEquals(2, r2.fullBudgetSkipRuns)
        assertTrue(SkipProgressGuard.shouldPauseForNoProgress(txId))
    }

    // 15. SkipProgressGuard persists across simulated process kills
    @Test
    fun skipProgressGuard_persistsAcrossSimulatedProcessRestart() {
        val persistDir = File(tempFolder.root, "persist_guard").apply { mkdirs() }
        val txId = "tx-restart-guard"
        SkipProgressGuard.attachPersistenceDir(persistDir)
        SkipProgressGuard.recordRun(
            txId,
            offsetReached = 256L * 1024L * 1024L,
            rereadBytes = 256L * 1024L * 1024L,
            skipDurationMs = 480_000L,
            chunkUploaded = false,
            duringStaging = true
        )
        assertEquals(1, SkipProgressGuard.snapshotFor(txId).stalledSkipRuns)

        // Simulate process kill: wipe in-memory map and re-attach persistence dir
        SkipProgressGuard.clearMemoryOnlyForTests()
        assertEquals(0, SkipProgressGuard.snapshotFor(txId).stalledSkipRuns)
        SkipProgressGuard.attachPersistenceDir(File(persistDir.absolutePath + "/../persist_guard"))
        // Use a fresh reset of target path matching persistDir to trigger reload
        SkipProgressGuard.attachPersistenceDir(persistDir)
        val reloaded = SkipProgressGuard.snapshotFor(txId)
        assertEquals(1, reloaded.stalledSkipRuns)
        assertEquals(256L * 1024L * 1024L, reloaded.lastOffsetReached)
        assertTrue(reloaded.lastAbortDuringStaging)

        // Second run after restart triggers pause
        SkipProgressGuard.recordRun(txId, offsetReached = 256L * 1024L * 1024L, rereadBytes = 256L * 1024L * 1024L, skipDurationMs = 480_000L, chunkUploaded = false, duringStaging = true)
        assertTrue(SkipProgressGuard.shouldPauseForNoProgress(txId))
    }

    // 16. SourceSkipAbortedException carries offset/reread/duringStaging telemetry & cleans .stage.part
    @Test
    fun stagingAndSkipAbort_populateTelemetryAndCleanPartialStage() {
        val dir = File(tempFolder.root, "files/stage_abort")
        val payload = ByteArray(256 * 1024) { 3 }
        val stager = NonSeekableSafStager(dir, reserveBytes = 1024L, availableSpaceProvider = { 100L * 1024L * 1024L })
        val src = SafChunkedUploadSource(
            contentResolver = null,
            uri = null,
            initialIdentity = SafSourceIdentity("content://remote/abort.bin", payload.size.toLong(), 10L, "abort.bin"),
            streamOpener = { ByteArrayInputStream(payload) },
            seekableDescriptorOpener = { null },
            metadataVerifier = { true }
        )
        var calls = 0
        var caughtStage: SourceSkipAbortedException? = null
        try {
            stager.stageIfCapacityAvailable("k-abort", src, 64 * 1024, bufferSizeBytes = 16 * 1024) {
                calls++
                calls > 2
            }
        } catch (e: SourceSkipAbortedException) {
            caughtStage = e
        }
        src.close()
        assertNotNull(caughtStage)
        assertTrue(caughtStage!!.duringStaging)
        assertTrue(caughtStage.offsetReachedBytes > 0L)
        assertEquals(caughtStage.offsetReachedBytes, caughtStage.rereadBytes)
        assertTrue(caughtStage.elapsedMs >= 0L)
        assertFalse(stager.stageFileFor("k-abort").exists())
        assertFalse(stager.partFileFor("k-abort").exists())

        // Verify skipExactlyBounded telemetry
        var skipCalls = 0
        var caughtSkip: SourceSkipAbortedException? = null
        try {
            skipExactlyBounded(
                input = ByteArrayInputStream(payload),
                bytesToSkip = payload.size.toLong(),
                scratchBuffer = ByteArray(16 * 1024),
                shouldAbort = {
                    skipCalls++
                    skipCalls > 3
                }
            )
        } catch (e: SourceSkipAbortedException) {
            caughtSkip = e
        }
        assertNotNull(caughtSkip)
        assertFalse(caughtSkip!!.duringStaging)
        assertEquals(3L * 16L * 1024L, caughtSkip.offsetReachedBytes)
        assertEquals(3L * 16L * 1024L, caughtSkip.rereadBytes)
    }

    // 17. Peak concurrent reservation invariant & capacitySnapshot()
    @Test
    fun peakConcurrentReservation_neverExceedsConfiguredBudget() {
        val dir = File(tempFolder.root, "files/stage_peak")
        val payloadSize = 128 * 1024
        val budget = 300L * 1024L // At most 2 files of 128 KB
        val stager = NonSeekableSafStager(
            stagingDir = dir,
            reserveBytes = 1024L,
            maxTotalStagingBytes = budget,
            availableSpaceProvider = { 500L * 1024L * 1024L }
        )
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val done = CountDownLatch(4)
        for (i in 0 until 4) {
            pool.submit {
                try {
                    start.await()
                    val data = ByteArray(payloadSize) { i.toByte() }
                    val src = SafChunkedUploadSource(
                        contentResolver = null,
                        uri = null,
                        initialIdentity = SafSourceIdentity("content://remote/p$i.bin", payloadSize.toLong(), 100L, "p$i.bin"),
                        streamOpener = { ByteArrayInputStream(data) },
                        seekableDescriptorOpener = { null },
                        metadataVerifier = { true }
                    )
                    stager.stageIfCapacityAvailable("p-$i", src, 64 * 1024)
                    src.close()
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        assertTrue(done.await(15, TimeUnit.SECONDS))
        pool.shutdownNow()
        val snap = stager.capacitySnapshot()
        assertTrue("Peak reserved (${snap.peakReservedBytes}) must not exceed budget ($budget)", snap.peakReservedBytes <= budget)
        assertTrue(snap.peakReservedBytes > 0L)
        assertEquals(budget, snap.budgetBytes)
        assertEquals(0L, snap.reservedBytes)
    }

    // 18. Unknown source size (-1L) fails preflight cleanly without opening stream
    @Test
    fun unknownSourceSize_failsPreflightWithSourceAccessUnavailable() {
        val opens = AtomicInteger(0)
        val dir = File(tempFolder.root, "files/stage_unknown")
        val stager = NonSeekableSafStager(dir)
        val src = makeNonSeekableSource("unknown.bin", -1L) { opens.incrementAndGet() }
        val res = stager.preflightCheck("k-unknown", src, TeraBoxCloudProvider.CHUNK_SIZE_BYTES)
        src.close()
        assertTrue(res is StagingPreflightResult.SourceAccessUnavailable)
        assertEquals(0, opens.get())
    }
}
