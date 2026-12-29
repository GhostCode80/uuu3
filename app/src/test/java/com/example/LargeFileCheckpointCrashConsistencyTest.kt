package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.AirMountDatabase
import com.example.data.DriveEntity
import com.example.data.DriveProtocol
import com.example.data.TransferEntity
import com.example.data.TransferStatus
import com.example.data.TransferType
import com.example.data.UploadCheckpointEntity
import com.example.protocol.NonSeekableSafStager
import com.example.protocol.NonSeekableStagingResult
import com.example.protocol.SafChunkedUploadSource
import com.example.protocol.SafSourceIdentity
import com.example.protocol.SidecarCapacityExceededException
import com.example.protocol.SidecarReconcileStatus
import com.example.protocol.TeraBoxCloudProvider
import com.example.protocol.TeraBoxSessionTracker
import com.example.protocol.UploadCheckpointSidecar
import com.example.protocol.UploadCheckpointSidecarStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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
class LargeFileCheckpointCrashConsistencyTest {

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
        TeraBoxSessionTracker.clearAllForTests()
    }

    @After
    fun tearDown() {
        db.close()
        TeraBoxSessionTracker.clearAllForTests()
    }

    private fun fakeHash(seed: Int): String = "%064x".format(seed)

    private fun makeDrive(): DriveEntity = DriveEntity(
        id = "drive-crash-audit",
        name = "TeraBox Audit",
        driveLetter = "T",
        protocol = DriveProtocol.TERABOX.name,
        hostUrl = "https://www.terabox.com"
    )

    private fun makeFakeSource(name: String, bytes: ByteArray): SafChunkedUploadSource =
        SafChunkedUploadSource(
            contentResolver = null,
            uri = null,
            initialIdentity = SafSourceIdentity(
                docUri = "content://doc/$name",
                sizeBytes = bytes.size.toLong(),
                lastModifiedMs = 1_730_000_000_000L,
                displayName = name
            ),
            streamOpener = { ByteArrayInputStream(bytes) },
            seekableDescriptorOpener = { null },
            metadataVerifier = { true }
        )

    // 1. Sidecar exceeding 512 KB (v1 JSON rejects >512 KB without silent truncation)
    @Test
    fun v1SidecarExceeding512Kb_failsFastWithCapacityExceptionInsteadOfTruncating() {
        val hashes = (0 until 8_500).associateWith { fakeHash(it) }
        val meta = UploadCheckpointSidecar(
            fileRowId = "huge-v1",
            cleanWorkingHost = "https://c-jp.terabox.com",
            acknowledgedChunks = (0 until 8_500).toSet(),
            chunkSha256ByIndex = hashes,
            totalChunks = 8_500
        )
        try {
            UploadCheckpointSidecarStore.serializeWithIntegrity(meta)
            fail("Expected SidecarCapacityExceededException for >512 KB v1 JSON sidecar")
        } catch (e: SidecarCapacityExceededException) {
            assertTrue(e.message.orEmpty().contains("512"))
        }

        // Also reject files exceeding MAX_SUPPORTED_CHUNKS before upload starts
        val overLimitBytes = (UploadCheckpointSidecarStore.MAX_SUPPORTED_CHUNKS.toLong() + 1L) * TeraBoxCloudProvider.CHUNK_SIZE_BYTES
        try {
            UploadCheckpointSidecarStore.validateCheckpointCapacityOrThrow(
                fileSizeBytes = overLimitBytes,
                chunkSizeBytes = TeraBoxCloudProvider.CHUNK_SIZE_BYTES
            )
            fail("Expected SidecarCapacityExceededException for >65,536 chunks")
        } catch (_: SidecarCapacityExceededException) {
            // Expected
        }
    }

    // 2. Large files requiring more than 8,192 chunk fingerprints
    @Test
    fun largeFileWithMoreThan8192ChunkFingerprints_persistsAndVerifiesEveryHashLosslessly() {
        val store = UploadCheckpointSidecarStore(File(tempFolder.root, "sidecars_10k"))
        val totalChunks = 9_500 // > 8,192 (~37.1 GiB at 4 MiB chunks)
        val hashes = (0 until totalChunks).associateWith { fakeHash(it + 1) }
        val acks = (0 until totalChunks).toSet()
        val meta = UploadCheckpointSidecar(
            fileRowId = "row-9500",
            cleanWorkingHost = "https://c-all.terabox.com",
            sessionCreatedAtMs = 1_730_000_000_000L,
            sourceFingerprint = "0123456789abcdef",
            acknowledgedChunks = acks,
            chunkSha256ByIndex = hashes,
            expectedUploadId = "uid-9500",
            totalChunks = totalChunks,
            nextPartSeq = totalChunks,
            uploadedBytes = totalChunks.toLong() * 4L * 1024L * 1024L
        )
        val written = store.writeOrThrow(meta)
        assertEquals(UploadCheckpointSidecarStore.SCHEMA_VERSION_V2, written.schemaVersion)
        assertTrue(written.committed)

        val manifest = store.fileFor("row-9500")
        assertTrue("Manifest JSON must stay compact (< 64 KB)", manifest.length() < 64L * 1024L)

        val reloaded = store.read("row-9500")
        assertNotNull(reloaded)
        assertEquals(totalChunks, reloaded!!.chunkSha256ByIndex.size)
        assertEquals(totalChunks, reloaded.acknowledgedChunks.size)
        assertEquals(fakeHash(1), reloaded.chunkSha256ByIndex[0])
        assertEquals(fakeHash(4097), reloaded.chunkSha256ByIndex[4096])
        assertEquals(fakeHash(totalChunks), reloaded.chunkSha256ByIndex[totalChunks - 1])
    }

    // 3. Sidecar segmented scalable persistence & storage math
    @Test
    fun segmentedBinaryStorage_splitsAcrossBoundedSegmentsAndDetectsBitFlip() {
        val store = UploadCheckpointSidecarStore(File(tempFolder.root, "sidecars_seg"))
        val totalChunks = UploadCheckpointSidecarStore.CHUNKS_PER_SEGMENT * 2 + 17 // 3 segments
        val hashes = (0 until totalChunks).associateWith { fakeHash(it + 100) }
        val meta = UploadCheckpointSidecar(
            fileRowId = "row-seg",
            cleanWorkingHost = "https://c-jp.terabox.com",
            chunkSha256ByIndex = hashes,
            totalChunks = totalChunks,
            expectedUploadId = "uid-seg"
        )
        val committed = store.writeOrThrow(meta)
        assertEquals(3, (0..2).count { store.segmentFileFor("row-seg", committed.generation, it).exists() })
        for (segIdx in 0..2) {
            assertTrue(
                store.segmentFileFor("row-seg", committed.generation, segIdx).length() <
                    UploadCheckpointSidecarStore.MAX_SEGMENT_BYTES
            )
        }
        assertEquals(8_192L, UploadCheckpointSidecarStore.fingerprintBytesPerGiB(4 * 1024 * 1024))

        // Corrupt a byte inside segment #1 -> read MUST return null (never silently truncate)
        val seg1 = store.segmentFileFor("row-seg", committed.generation, 1)
        val tampered = seg1.readBytes().also { it[20] = (it[20].toInt() xor 0xFF).toByte() }
        seg1.writeBytes(tampered)
        assertNull("Tampered binary segment must fail integrity verification", store.read("row-seg"))
    }

    // 4. Process death after sidecar persistence (.pending) but before Room update
    @Test
    fun crashAfterSidecarPendingBeforeRoomUpdate_rollsBackAndPreservesCommittedChunks() {
        val store = UploadCheckpointSidecarStore(File(tempFolder.root, "sidecars_crash_a"))
        val rowId = "row-crash-a"
        val uid = "uid-stable"

        // Generation 1 committed in both stores (chunks 0..1)
        val gen1 = store.writeOrThrow(
            UploadCheckpointSidecar(
                fileRowId = rowId,
                cleanWorkingHost = "https://c-jp.terabox.com",
                acknowledgedChunks = setOf(0, 1),
                chunkSha256ByIndex = mapOf(0 to fakeHash(10), 1 to fakeHash(11)),
                expectedUploadId = uid,
                totalChunks = 4,
                nextPartSeq = 2,
                uploadedBytes = 8192L
            )
        )
        // Phase 1 wrote gen 2 pending (chunks 0..2), then process died BEFORE Room updated
        val gen2Pending = store.preparePendingWrite(
            gen1.copy(
                acknowledgedChunks = setOf(0, 1, 2),
                chunkSha256ByIndex = mapOf(0 to fakeHash(10), 1 to fakeHash(11), 2 to fakeHash(12)),
                nextPartSeq = 3,
                uploadedBytes = 12288L
            )
        )
        assertTrue(store.pendingFileFor(rowId).exists())

        // Room still shows gen 1 (nextPartSeq = 2, uploadedBytes = 8192)
        val reconciled = store.reconcile(
            fileRowId = rowId,
            roomUploadId = uid,
            roomNextPartSeq = 2,
            roomUploadedBytes = 8192L
        )
        assertEquals(SidecarReconcileStatus.ROLLED_BACK_PENDING, reconciled.status)
        assertNotNull(reloadedOrNull(reconciled))
        assertEquals(gen1.generation, reconciled.sidecar!!.generation)
        assertEquals(setOf(0, 1), reconciled.sidecar!!.acknowledgedChunks)
        assertFalse(store.pendingFileFor(rowId).exists())
        assertFalse(store.segmentFileFor(rowId, gen2Pending.generation, 0).exists())
    }

    private fun reloadedOrNull(r: com.example.protocol.SidecarReconcileResult) = r.sidecar

    // 5. Process death after Room update but before sidecar commit
    @Test
    fun crashAfterRoomUpdateBeforeSidecarCommit_rollsForwardPendingGenerationSafely() {
        val store = UploadCheckpointSidecarStore(File(tempFolder.root, "sidecars_crash_b"))
        val rowId = "row-crash-b"
        val uid = "uid-rollfwd"

        val gen1 = store.writeOrThrow(
            UploadCheckpointSidecar(
                fileRowId = rowId,
                cleanWorkingHost = "https://c-jp.terabox.com",
                acknowledgedChunks = setOf(0),
                chunkSha256ByIndex = mapOf(0 to fakeHash(20)),
                expectedUploadId = uid,
                totalChunks = 4,
                nextPartSeq = 1,
                uploadedBytes = 4096L
            )
        )
        // Phase 1 prepared gen 2, Phase 2 updated Room to nextPartSeq=2/8192B, process died before Phase 3!
        val gen2Pending = store.preparePendingWrite(
            gen1.copy(
                acknowledgedChunks = setOf(0, 1),
                chunkSha256ByIndex = mapOf(0 to fakeHash(20), 1 to fakeHash(21)),
                nextPartSeq = 2,
                uploadedBytes = 8192L
            )
        )
        assertTrue(store.pendingFileFor(rowId).exists())

        val reconciled = store.reconcile(
            fileRowId = rowId,
            roomUploadId = uid,
            roomNextPartSeq = 2,
            roomUploadedBytes = 8192L
        )
        assertEquals(SidecarReconcileStatus.ROLLED_FORWARD_PENDING, reconciled.status)
        assertNotNull(reconciled.sidecar)
        assertEquals(gen2Pending.generation, reconciled.sidecar!!.generation)
        assertTrue(reconciled.sidecar!!.committed)
        assertEquals(setOf(0, 1), reconciled.sidecar!!.acknowledgedChunks)
        assertFalse(store.pendingFileFor(rowId).exists())
        assertFalse(store.segmentFileFor(rowId, gen1.generation, 0).exists())
    }

    // 6. Recovery from an orphaned sidecar
    @Test
    fun orphanedSidecarWithNoRoomRow_neverTrustedAndCleanedUpSafely() {
        val store = UploadCheckpointSidecarStore(File(tempFolder.root, "sidecars_orphan"))
        store.writeOrThrow(
            UploadCheckpointSidecar(
                fileRowId = "orphan-row",
                cleanWorkingHost = "https://c-jp.terabox.com",
                acknowledgedChunks = setOf(0, 1),
                chunkSha256ByIndex = mapOf(0 to fakeHash(1), 1 to fakeHash(2)),
                expectedUploadId = "uid-orphan"
            )
        )
        store.writeOrThrow(
            UploadCheckpointSidecar(
                fileRowId = "live-row",
                cleanWorkingHost = "https://c-jp.terabox.com",
                acknowledgedChunks = setOf(0),
                chunkSha256ByIndex = mapOf(0 to fakeHash(3)),
                expectedUploadId = "uid-live"
            )
        )

        val result = store.reconcile(fileRowId = "orphan-row", roomUploadId = null)
        assertEquals(SidecarReconcileStatus.ORPHANED_SIDECAR_CLEANED, result.status)
        assertNull(result.sidecar)
        assertNull(store.read("orphan-row"))
        assertNotNull("Active sidecar must never be removed", store.read("live-row"))

        // Also verify bulk sweep keeps live row and deletes any other orphan
        store.writeOrThrow(
            UploadCheckpointSidecar(
                fileRowId = "orphan-2",
                cleanWorkingHost = "https://c-jp.terabox.com",
                chunkSha256ByIndex = mapOf(0 to fakeHash(9))
            )
        )
        val removed = store.cleanupOrphanedSidecars(setOf("live-row"))
        assertTrue(removed >= 1)
        assertNull(store.read("orphan-2"))
        assertNotNull(store.read("live-row"))
    }

    // 7. Recovery from an incomplete checkpoint generation & session mismatch
    @Test
    fun incompletePendingAndSessionMismatch_recoveredSafelyWithoutMixingSessions() {
        val store = UploadCheckpointSidecarStore(File(tempFolder.root, "sidecars_incomplete"))
        val rowId = "row-inc"
        store.writeOrThrow(
            UploadCheckpointSidecar(
                fileRowId = rowId,
                cleanWorkingHost = "https://c-jp.terabox.com",
                acknowledgedChunks = setOf(0, 1),
                chunkSha256ByIndex = mapOf(0 to fakeHash(30), 1 to fakeHash(31)),
                expectedUploadId = "uid-old",
                nextPartSeq = 2,
                uploadedBytes = 8192L
            )
        )
        // Truncated/corrupt pending file simulating crash mid-manifest write
        store.pendingFileFor(rowId).writeText("{\"payload\":{\"incomplete")
        val rec = store.reconcile(rowId, roomUploadId = "uid-old", roomNextPartSeq = 2, roomUploadedBytes = 8192L)
        assertEquals(SidecarReconcileStatus.MATCHED_COMMITTED, rec.status)
        assertFalse(store.pendingFileFor(rowId).exists())
        assertEquals(setOf(0, 1), rec.sidecar!!.acknowledgedChunks)

        // Room now holds a NEW uploadId -> sidecar from old session MUST NOT be trusted
        val mismatch = store.reconcile(rowId, roomUploadId = "uid-new", roomNextPartSeq = 0, roomUploadedBytes = 0L)
        assertEquals(SidecarReconcileStatus.SESSION_MISMATCH_STALE_SIDECAR, mismatch.status)
        assertNull(mismatch.sidecar)
    }

    // 8. Concurrent updates under fenced locks (Room + two-phase sidecar)
    @Test
    fun concurrentTwoPhaseUpdatesUnderFencedLocks_stayConsistentWithMonotonicGeneration() = runBlocking {
        val store = UploadCheckpointSidecarStore(File(tempFolder.root, "sidecars_fenced"))
        val rowId = "tx_fenced_1"
        val txDao = db.transferDao()
        val cpDao = db.uploadCheckpointDao()
        txDao.upsert(
            TransferEntity(
                id = rowId,
                type = TransferType.UPLOAD.name,
                sourceDriveId = "saf-local",
                sourceDriveLabel = "Device",
                sourcePath = "content://doc/fenced.bin",
                targetDriveId = "drive-crash-audit",
                targetDriveLabel = "TeraBox Audit",
                targetPath = "/AutoCloud/fenced.bin",
                fileName = "fenced.bin",
                totalBytes = 100_000L,
                status = TransferStatus.QUEUED.name
            )
        )
        val tokenA = txDao.claimLockWithFence(rowId, "worker-A", System.currentTimeMillis(), 60_000L)
        assertNotNull(tokenA)
        assertTrue(tokenA!! > 0L)
        // Stale worker B cannot steal active lease
        val tokenB = txDao.claimLockWithFence(rowId, "worker-B", System.currentTimeMillis(), 60_000L)
        assertNull(tokenB)

        val provider = TeraBoxCloudProvider(makeDrive(), "ndus=fake")
        val src = makeFakeSource("fenced.bin", ByteArray(4096) { it.toByte() })
        for (step in 1..5) {
            provider.persistUploadCheckpoint(
                checkpointDao = cpDao,
                sidecarStore = store,
                source = src,
                fileRowId = rowId,
                fullPath = "/AutoCloud/fenced.bin",
                workingHost = "https://c-jp.terabox.com#precreate_ts=123",
                sessionCreatedAtMs = 1_730_000_000_000L,
                sourceFingerprint = "abcdef0123456789",
                acknowledgedChunks = (0 until step).toSet(),
                chunkSha256ByIndex = (0 until step).associateWith { fakeHash(it + 500) },
                uploadId = "uid-fenced",
                blockJson = "[]",
                fileSize = 100_000L,
                chunkSize = 4096,
                nextPartSeq = step,
                uploadedBytes = step * 4096L,
                totalChunks = 25,
                networkBytesUploaded = step * 4096L,
                remoteAcknowledgedBytes = step * 4096L
            )
        }
        src.close()

        val roomCp = cpDao.getById(rowId)
        assertNotNull(roomCp)
        assertEquals("https://c-jp.terabox.com", roomCp!!.workingHost)
        assertEquals(5, roomCp.nextPartSeq)
        val sidecar = store.read(rowId)
        assertNotNull(sidecar)
        assertEquals(5L, sidecar!!.generation)
        assertTrue(sidecar.committed)
        assertEquals(20_480L, sidecar.networkBytesUploaded)
        assertEquals(20_480L, sidecar.remoteAcknowledgedBytes)
        assertEquals(0L, sidecar.rereadBytesTotal)
        assertEquals(0L, sidecar.stagingBytesWritten)
    }

    // 9. Interrupted staging finalization (.stage.part never treated as completed)
    @Test
    fun interruptedStagingPartFile_neverTreatedAsCompletedStage() {
        val dir = File(tempFolder.root, "files/stage_part")
        val stager = NonSeekableSafStager(dir)
        val key = "k-interrupted"
        val part = stager.partFileFor(key)
        part.writeBytes(ByteArray(128 * 1024) { 0x42 })
        assertTrue(part.exists())
        assertNull(
            "Interrupted .stage.part MUST NEVER be treated as a completed stage",
            stager.resolveCompletedStage(key, 128L * 1024L)
        )
    }

    // 10. Insufficient persistent storage during staging (does NOT invalidate checkpoint)
    @Test
    fun insufficientPersistentStorage_skipsStagingSafelyWithoutTouchingExistingCheckpoint() {
        val dir = File(tempFolder.root, "files/stage_low")
        val stager = NonSeekableSafStager(
            stagingDir = dir,
            reserveBytes = 32L * 1024L * 1024L,
            maxTotalStagingBytes = 1024L * 1024L * 1024L,
            availableSpaceProvider = { 10L * 1024L * 1024L }
        )
        val src = makeFakeSource("big.bin", ByteArray(256 * 1024) { 1 })
        val res = stager.stageIfCapacityAvailable("k-low", src, 64 * 1024)
        src.close()
        assertTrue(res is NonSeekableStagingResult.Skipped)
        assertTrue((res as NonSeekableStagingResult.Skipped).reason.contains("Insufficient persistent storage"))
        assertEquals(0L, stager.currentReservedBytes())
    }

    // 11. Cleanup of abandoned staging files after restart (active files preserved)
    @Test
    fun restartCleanup_deletesAbandonedAndPartFilesWhileProtectingActiveStage() {
        val dir = File(tempFolder.root, "files/stage_cleanup")
        val stager = NonSeekableSafStager(dir)
        stager.stageFileFor("active-key").writeBytes(ByteArray(1024))
        stager.registerActiveStage("active-key")
        stager.stageFileFor("retained-key").writeBytes(ByteArray(1024))
        stager.stageFileFor("abandoned-key").writeBytes(ByteArray(1024))
        stager.partFileFor("abandoned-key").writeBytes(ByteArray(512))
        stager.partFileFor("active-key").writeBytes(ByteArray(512))

        val removed = stager.cleanupAbandonedStages(retainedKeys = setOf("retained-key"))
        assertEquals(2, removed)
        assertTrue("Active stage must not be deleted", stager.stageFileFor("active-key").exists())
        assertTrue("Active part must not be deleted", stager.partFileFor("active-key").exists())
        assertTrue("Retained stage must not be deleted", stager.stageFileFor("retained-key").exists())
        assertFalse(stager.stageFileFor("abandoned-key").exists())
        assertFalse(stager.partFileFor("abandoned-key").exists())

        stager.unregisterActiveStage("active-key")
    }

    // 12. Concurrent staging budget enforcement
    @Test
    fun concurrentStagingBudgetEnforcement_preventsExceedingConfiguredCap() {
        val dir = File(tempFolder.root, "files/stage_budget")
        val payloadSize = 200 * 1024
        val stager = NonSeekableSafStager(
            stagingDir = dir,
            reserveBytes = 1024L,
            maxTotalStagingBytes = 450L * 1024L, // Fits at most 2 concurrent 200 KB stages
            availableSpaceProvider = { 100L * 1024L * 1024L }
        )
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val done = CountDownLatch(4)
        val stagedCount = AtomicInteger(0)
        val skippedCount = AtomicInteger(0)

        for (i in 0 until 4) {
            pool.submit {
                try {
                    start.await()
                    val src = makeFakeSource("f$i.bin", ByteArray(payloadSize) { i.toByte() })
                    when (stager.stageIfCapacityAvailable("k-$i", src, 64 * 1024)) {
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
        assertEquals("At most 2 files should fit inside the 450 KB budget", 2, stagedCount.get())
        assertEquals(2, skippedCount.get())
        assertTrue(stager.currentStagingUsageBytes() <= 450L * 1024L)
        assertEquals(0L, stager.currentReservedBytes())
    }

    // 13. Backup and restore of segmented integrity metadata
    @Test
    fun backupAndRestoreOfSegmentedV2Metadata_preservesAllHashesAndClearsEphemeralState() {
        val srcStore = UploadCheckpointSidecarStore(File(tempFolder.root, "src_sidecars"))
        val totalChunks = UploadCheckpointSidecarStore.CHUNKS_PER_SEGMENT + 50 // 2 binary segments
        val hashes = (0 until totalChunks).associateWith { fakeHash(it + 1000) }
        srcStore.writeOrThrow(
            UploadCheckpointSidecar(
                fileRowId = "row-backup-v2",
                cleanWorkingHost = "https://c-jp.terabox.com#precreate_ts=55",
                sessionCreatedAtMs = 999_999L,
                sourceFingerprint = "deadbeefcafebabe",
                acknowledgedChunks = setOf(0, 1, 2),
                chunkSha256ByIndex = hashes,
                stagedFilePath = "/data/files/saf_upload_stage/tmp.stage",
                expectedUploadId = "uid-secret",
                totalChunks = totalChunks,
                nextPartSeq = 3,
                uploadedBytes = 12_288L
            )
        )

        val backupDir = File(tempFolder.root, "backup_stage")
        backupDir.mkdirs()
        val entries = srcStore.exportAllSanitizedForBackup()
        assertEquals("Expected 2 .seg files + 1 manifest .json", 3, entries.size)
        for (entry in entries) {
            File(backupDir, entry.relativeName).writeBytes(entry.bytes)
        }

        val dstStore = UploadCheckpointSidecarStore(File(tempFolder.root, "dst_sidecars"))
        assertEquals(1, dstStore.restoreFromBackupDir(backupDir))
        val restored = dstStore.read("row-backup-v2")
        assertNotNull(restored)
        assertEquals("https://c-jp.terabox.com", restored!!.cleanWorkingHost)
        assertEquals(0L, restored.sessionCreatedAtMs)
        assertEquals("", restored.expectedUploadId)
        assertEquals("", restored.stagedFilePath)
        assertTrue(restored.acknowledgedChunks.isEmpty())
        assertEquals(totalChunks, restored.chunkSha256ByIndex.size)
        assertEquals(fakeHash(1000), restored.chunkSha256ByIndex[0])
        assertEquals(fakeHash(1000 + totalChunks - 1), restored.chunkSha256ByIndex[totalChunks - 1])
    }

    // 14. Exact worst-case reread formula & no regressions in TeraBox session recovery
    @Test
    fun worstCaseRereadFormulaAndTeraBoxSessionRecovery_exactAndRegressionFree() {
        val c = 4L * 1024L * 1024L // 4 MiB
        val n = 256                 // 1 GiB file
        val worstCase = NonSeekableSafStager.worstCaseSequentialRereadBytes(c, n)
        // C * N(N-1)/2 = 4 MiB * 256 * 255 / 2 = 130,560 MiB = 127.5 GiB
        val expectedBytes = 130_560L * 1024L * 1024L
        assertEquals(expectedBytes, worstCase)
        assertEquals(127.5, worstCase.toDouble() / (1024.0 * 1024.0 * 1024.0), 0.0001)

        // Legacy workingHost session recovery still works cleanly
        val now = 1_730_000_500_000L
        val host = TeraBoxSessionTracker.encodeWorkingHostMetadata(
            rawHost = "https://c-jp.terabox.com",
            createdAtMs = now - 30_000L,
            sourceFingerprint = "0123456789abcdef",
            acknowledgedChunks = setOf(0, 1, 2)
        )
        val cp = UploadCheckpointEntity(
            fileRowId = "legacy-ok",
            driveId = "d1",
            remotePath = "/AutoCloud/v.mp4",
            workingHost = host,
            uploadId = "uid-leg",
            blockListJson = "[]",
            totalSizeBytes = 12_288L,
            chunkSizeBytes = 4096,
            nextPartSeq = 3,
            uploadedBytes = 12_288L,
            updatedAtMs = now
        )
        assertTrue(
            TeraBoxCloudProvider.isUploadSessionReusable(
                cp = cp,
                driveId = "d1",
                remotePath = "/AutoCloud/v.mp4",
                fileSize = 12_288L,
                chunkSize = 4096,
                nowMs = now,
                maxAgeMs = 10 * 60 * 1000L,
                expectedSourceFingerprint = "0123456789abcdef",
                sidecar = null
            )
        )
    }
}
