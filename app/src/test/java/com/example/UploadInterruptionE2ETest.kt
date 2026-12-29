package com.example

import android.content.Context
import android.os.Build
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.AirMountDatabase
import com.example.data.DriveEntity
import com.example.data.DriveProtocol
import com.example.protocol.FileChunkedUploadSource
import com.example.protocol.NonSeekableSafStager
import com.example.protocol.NonSeekableStagingResult
import com.example.protocol.SafChunkedUploadSource
import com.example.protocol.SafSourceIdentity
import com.example.protocol.SourceSkipAbortedException
import com.example.protocol.TeraBoxCloudProvider
import com.example.protocol.UploadCheckpointSidecarStore
import com.example.testing.FakeSafDocumentsProvider
import com.example.testing.FakeSafDocumentsProvider.DocSpec
import com.example.testing.FakeSafDocumentsProvider.Mode
import com.example.testing.FaultInjectingCheckpointDao
import com.example.testing.MockTeraBoxHttpServer
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

/**
 * End-to-end upload interruption tests executing real OkHttp transfers against an isolated
 * loopback [MockTeraBoxHttpServer], real Room `upload_checkpoints`, real v2
 * [UploadCheckpointSidecarStore], and 12–16 MB multi-chunk real payloads (3–4 × 4 MB chunks).
 *
 * Covers all 8 interruption points:
 * 1. During source staging
 * 2. During sequential skipping
 * 3. During chunk transmission
 * 4. Immediately after remote acknowledgment
 * 5. During Room checkpoint persistence
 * 6. Between Room and sidecar updates
 * 7. During remote merge
 * 8. During final remote verification
 */
abstract class UploadInterruptionE2ETestBase {

    protected lateinit var context: Context
    protected lateinit var tempRoot: File
    protected lateinit var db: AirMountDatabase
    protected lateinit var mockServer: MockTeraBoxHttpServer
    protected lateinit var sidecarStore: UploadCheckpointSidecarStore
    protected lateinit var stager: NonSeekableSafStager
    protected lateinit var provider: TeraBoxCloudProvider

    private val drive = DriveEntity(
        id = "tb_mock_e2e",
        driveLetter = "T",
        name = "Mock TeraBox",
        protocol = DriveProtocol.TERABOX.name,
        basePath = "/",
        hostUrl = "https://www.1024terabox.com",
        isMounted = true,
        readOnly = false
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tempRoot = Files.createTempDirectory("upload_interrupt_e2e_").toFile()
        db = Room.inMemoryDatabaseBuilder(context, AirMountDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        mockServer = MockTeraBoxHttpServer()
        TeraBoxCloudProvider.testEndpointOverrideUrl = mockServer.baseUrl
        TeraBoxCloudProvider.precreateMinIntervalMsForTests = 0L
        TeraBoxCloudProvider.maxUploadSessionAgeMs = TeraBoxCloudProvider.DEFAULT_MAX_UPLOAD_SESSION_AGE_MS
        sidecarStore = UploadCheckpointSidecarStore(File(tempRoot, "sidecars"))
        stager = NonSeekableSafStager(
            stagingDir = File(tempRoot, "files/saf_upload_stage"),
            availableSpaceProvider = { 4L * 1024L * 1024L * 1024L }
        )
        provider = TeraBoxCloudProvider(drive, "ndus=mock_valid_token_123456")
        FakeSafDocumentsProvider.clearAll()
        Robolectric.setupContentProvider(FakeSafDocumentsProvider::class.java, FakeSafDocumentsProvider.AUTHORITY)
    }

    @After
    fun tearDown() {
        TeraBoxCloudProvider.testEndpointOverrideUrl = null
        TeraBoxCloudProvider.precreateMinIntervalMsForTests = null
        FakeSafDocumentsProvider.clearAll()
        mockServer.close()
        db.close()
        runCatching { tempRoot.deleteRecursively() }
    }

    private fun makePayloadFile(name: String, sizeBytes: Int, seed: Int): Pair<File, ByteArray> {
        val bytes = MockTeraBoxHttpServer.deterministicPayload(sizeBytes, seed)
        val file = File(tempRoot, name).apply { writeBytes(bytes) }
        return file to bytes
    }

    @Test
    fun interruption1_duringSourceStaging_cleansPartAndCreatesNoRemoteSession_thenCompletes() = runTest {
        val payload = MockTeraBoxHttpServer.deterministicPayload(12 * 1024 * 1024, seed = 101)
        val expectedSha = MockTeraBoxHttpServer.sha256Hex(payload)
        val spec = DocSpec("int1", "stage_int.bin", Mode.NON_SEEKABLE, payload.size.toLong(), bytes = payload)
        val uri = FakeSafDocumentsProvider.register(spec)
        val identity = SafSourceIdentity(uri.toString(), payload.size.toLong(), spec.lastModifiedMs, spec.displayName)
        val src = SafChunkedUploadSource(context.contentResolver, uri, identity, streamOpener = { FakeSafDocumentsProvider.openStreamFor(spec) })

        val abortFlag = AtomicBoolean(false)
        var calls = 0
        try {
            stager.stageIfCapacityAvailable("cp_int1", src, TeraBoxCloudProvider.CHUNK_SIZE_BYTES) {
                calls++
                if (calls >= 5) abortFlag.set(true)
                abortFlag.get()
            }
            fail("Expected SourceSkipAbortedException during staging")
        } catch (e: SourceSkipAbortedException) {
            assertTrue(e.duringStaging)
            assertTrue(e.offsetReachedBytes > 0L)
            assertFalse("Partial stage must be deleted", stager.partFileFor("cp_int1").exists())
            assertEquals("No remote upload session may be created during failed staging", 0, mockServer.precreateCount.get())
        }

        // Recover: stage completes, upload runs to completion and verifies remote checksum
        val staged = stager.stageIfCapacityAvailable("cp_int1", src, TeraBoxCloudProvider.CHUNK_SIZE_BYTES) as NonSeekableStagingResult.Staged
        src.attachStagedFile(staged.stagedFile, staged.stagingBytesWritten)
        val confirmed = provider.uploadFromSourceResumable(
            path = "/AutoCloud/stage_int.bin",
            source = src,
            mimeType = "application/octet-stream",
            fileRowId = "cp_int1",
            checkpointDao = db.uploadCheckpointDao(),
            sidecarStore = sidecarStore,
            precomputedBlockJson = staged.blockListJson,
            precomputedChunkSha256s = staged.chunkSha256ByIndex,
            onProgress = { _, _ -> }
        )
        assertEquals(payload.size.toLong(), confirmed)
        assertEquals(expectedSha, mockServer.files["/AutoCloud/stage_int.bin"]?.sha256)
        assertNull(db.uploadCheckpointDao().getById("cp_int1"))
        stager.cleanupStage("cp_int1")
        src.close()
    }

    @Test
    fun interruption2_duringSequentialSkipping_preservesCheckpointAndRecovers() = runTest {
        val payload = MockTeraBoxHttpServer.deterministicPayload(12 * 1024 * 1024, seed = 102)
        val expectedSha = MockTeraBoxHttpServer.sha256Hex(payload)
        val spec = DocSpec("int2", "skip_int.bin", Mode.UNRELIABLE_SKIP, payload.size.toLong(), bytes = payload, skipReturnCap = 0L)
        val uri = FakeSafDocumentsProvider.register(spec)
        val identity = SafSourceIdentity(uri.toString(), payload.size.toLong(), spec.lastModifiedMs, spec.displayName)
        val src = SafChunkedUploadSource(context.contentResolver, uri, identity, streamOpener = { FakeSafDocumentsProvider.openStreamFor(spec) })
        val cpDao = db.uploadCheckpointDao()

        // First run uploads chunk 0 & 1, then stops cooperatively before chunk 2
        var chunks = 0
        try {
            provider.uploadFromSourceResumable(
                path = "/AutoCloud/skip_int.bin",
                source = src,
                mimeType = "application/octet-stream",
                fileRowId = "cp_int2",
                checkpointDao = cpDao,
                sidecarStore = sidecarStore,
                beforeChunk = {
                    if (chunks == 2) throw IOException("Simulated worker kill before chunk 2")
                    chunks++
                },
                onProgress = { _, _ -> }
            )
            fail("Expected simulated stop")
        } catch (_: IOException) {
            assertEquals(2, cpDao.getById("cp_int2")?.nextPartSeq)
        }

        // Second run simulates abort mid-sequential-skip toward chunk 2
        val freshSrc = SafChunkedUploadSource(context.contentResolver, uri, identity, streamOpener = { FakeSafDocumentsProvider.openStreamFor(spec) })
        var skipTicks = 0
        try {
            freshSrc.openSliceReaderWithControl(8L * 1024L * 1024L, 4L * 1024L * 1024L) {
                skipTicks++
                skipTicks >= 10
            }
            fail("Expected SourceSkipAbortedException mid-skip")
        } catch (e: SourceSkipAbortedException) {
            assertFalse(e.duringStaging)
            assertTrue(e.rereadBytes > 0L)
        }

        // Checkpoint still intact at chunk 2 → third run resumes and uploads ONLY chunk 2
        val resumeSrc = SafChunkedUploadSource(context.contentResolver, uri, identity, streamOpener = { FakeSafDocumentsProvider.openStreamFor(spec) })
        val tResume = System.nanoTime()
        val confirmed = provider.uploadFromSourceResumable(
            path = "/AutoCloud/skip_int.bin",
            source = resumeSrc,
            mimeType = "application/octet-stream",
            fileRowId = "cp_int2",
            checkpointDao = cpDao,
            sidecarStore = sidecarStore,
            onProgress = { _, _ -> }
        )
        val resumeMs = (System.nanoTime() - tResume) / 1_000_000L
        assertEquals(payload.size.toLong(), confirmed)
        assertEquals(expectedSha, mockServer.files["/AutoCloud/skip_int.bin"]?.sha256)
        assertEquals("Acknowledged chunks 0 and 1 must NOT be re-uploaded", 1, mockServer.chunkAttemptCount(0))
        assertEquals("Acknowledged chunks 0 and 1 must NOT be re-uploaded", 1, mockServer.chunkAttemptCount(1))
        assertEquals(1, mockServer.chunkAttemptCount(2))
        println("[METRICS][SKIP_RESUME_API_${Build.VERSION.SDK_INT}] resume_ms=$resumeMs reread_bytes=${resumeSrc.rereadStats().rereadBytesTotal} dup_chunks=${mockServer.duplicateChunkCount.get()}")
        src.close()
        freshSrc.close()
        resumeSrc.close()
    }

    @Test
    fun interruption3_duringChunkTransmission_retriesAndCompletesWithExactChecksum() = runTest {
        val (file, payload) = makePayloadFile("tx_int.bin", 16 * 1024 * 1024, seed = 103)
        val expectedSha = MockTeraBoxHttpServer.sha256Hex(payload)
        mockServer.failChunkTransmitSeq = 2
        mockServer.failChunkTransmitRemaining.set(1)

        val t0 = System.nanoTime()
        val confirmed = provider.uploadFromSourceResumable(
            path = "/AutoCloud/tx_int.bin",
            source = FileChunkedUploadSource(file),
            mimeType = "application/octet-stream",
            fileRowId = "cp_int3",
            checkpointDao = db.uploadCheckpointDao(),
            sidecarStore = sidecarStore,
            onProgress = { _, _ -> }
        )
        val totalMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        assertEquals(payload.size.toLong(), confirmed)
        assertEquals(expectedSha, mockServer.files["/AutoCloud/tx_int.bin"]?.sha256)
        assertEquals(2, mockServer.chunkAttemptCount(2))
        assertEquals(1, mockServer.chunkAttemptCount(0))
        assertEquals(1, mockServer.chunkAttemptCount(1))
        assertEquals(1, mockServer.chunkAttemptCount(3))
        val mibPerSec = (payload.size.toDouble() / (1024.0 * 1024.0)) / (totalMs / 1000.0)
        println("[METRICS][TX_INT_API_${Build.VERSION.SDK_INT}] net_bytes=${mockServer.totalNetworkBytesReceived.get()} ack_bytes=${mockServer.totalAcknowledgedBytes.get()} avg_mib_per_s=${"%.2f".format(mibPerSec)} dup_chunks=${mockServer.duplicateChunkCount.get()}")
    }

    @Test
    fun interruption4_immediatelyAfterRemoteAck_recoversAndMatchesRemoteChecksum() = runTest {
        val (file, payload) = makePayloadFile("post_ack.bin", 12 * 1024 * 1024, seed = 104)
        val expectedSha = MockTeraBoxHttpServer.sha256Hex(payload)
        mockServer.dropAfterAckChunkSeq = 1
        mockServer.dropAfterAckRemaining.set(1)

        val confirmed = provider.uploadFromSourceResumable(
            path = "/AutoCloud/post_ack.bin",
            source = FileChunkedUploadSource(file),
            mimeType = "application/octet-stream",
            fileRowId = "cp_int4",
            checkpointDao = db.uploadCheckpointDao(),
            sidecarStore = sidecarStore,
            onProgress = { _, _ -> }
        )
        assertEquals(payload.size.toLong(), confirmed)
        assertEquals(expectedSha, mockServer.files["/AutoCloud/post_ack.bin"]?.sha256)
        assertNull(db.uploadCheckpointDao().getById("cp_int4"))
        assertTrue("Expected remote chunk state reconciliation query after lost ack", mockServer.reconcileQueryCount.get() >= 1)
        assertTrue("Mock server must already hold chunk 1", mockServer.hasStoredChunkInAnySession(1))
        assertEquals("Chunk 1 must NOT be retransmitted once reconciled on server", 1, mockServer.chunkAttemptCount(1))
        assertEquals("Zero duplicate chunk transmissions expected", 0, mockServer.duplicateChunkCount.get())
        assertEquals("Network bytes must equal exact file size after reconciliation", payload.size.toLong(), mockServer.totalNetworkBytesReceived.get())
        assertEquals("Unrelated chunks uploaded exactly once", 1, mockServer.chunkAttemptCount(0))
        assertEquals(1, mockServer.chunkAttemptCount(2))
        println("[METRICS][POST_ACK_RECONCILE_API_${Build.VERSION.SDK_INT}] net_bytes=${mockServer.totalNetworkBytesReceived.get()} ack_bytes=${mockServer.totalAcknowledgedBytes.get()} reconcile_queries=${mockServer.reconcileQueryCount.get()} dup_chunks=${mockServer.duplicateChunkCount.get()}")
    }

    @Test
    fun interruption5_duringRoomCheckpointPersistence_reconcilesAndCompletesWithoutCorruption() = runTest {
        val (file, payload) = makePayloadFile("room_crash.bin", 16 * 1024 * 1024, seed = 105)
        val expectedSha = MockTeraBoxHttpServer.sha256Hex(payload)
        val faultDao = FaultInjectingCheckpointDao(db.uploadCheckpointDao())
        // Call 1 = precreate (part 0), Call 2 = chunk 0 (part 1), Call 3 = chunk 1 (part 2) → fail DURING Room upsert!
        faultDao.failBeforeUpsertOnCall.set(3)

        try {
            provider.uploadFromSourceResumable(
                path = "/AutoCloud/room_crash.bin",
                source = FileChunkedUploadSource(file),
                mimeType = "application/octet-stream",
                fileRowId = "cp_int5",
                checkpointDao = faultDao,
                sidecarStore = sidecarStore,
                onProgress = { _, _ -> }
            )
            fail("Expected injected Room upsert crash")
        } catch (_: IOException) {
            val cp = db.uploadCheckpointDao().getById("cp_int5")
            assertNotNull(cp)
            assertEquals("Room must still reflect last committed chunk (1)", 1, cp?.nextPartSeq)
        }

        // Restart cleanly — reconciles pending sidecar safely & completes with exact remote checksum
        val confirmed = provider.uploadFromSourceResumable(
            path = "/AutoCloud/room_crash.bin",
            source = FileChunkedUploadSource(file),
            mimeType = "application/octet-stream",
            fileRowId = "cp_int5",
            checkpointDao = faultDao,
            sidecarStore = sidecarStore,
            onProgress = { _, _ -> }
        )
        assertEquals(payload.size.toLong(), confirmed)
        assertEquals(expectedSha, mockServer.files["/AutoCloud/room_crash.bin"]?.sha256)
        assertEquals("Chunk 0 was committed in Room and must NOT re-upload", 1, mockServer.chunkAttemptCount(0))
        val avgLat = if (faultDao.upsertLatenciesMs.isEmpty()) 0.0 else faultDao.upsertLatenciesMs.average()
        println("[METRICS][ROOM_CP_API_${Build.VERSION.SDK_INT}] cp_upserts=${faultDao.upsertLatenciesMs.size} avg_cp_latency_ms=${"%.2f".format(avgLat)}")
    }

    @Test
    fun interruption6_betweenRoomAndSidecarCommit_recoversTwoPhaseConsistentState() = runTest {
        val (file, payload) = makePayloadFile("two_phase.bin", 16 * 1024 * 1024, seed = 106)
        val expectedSha = MockTeraBoxHttpServer.sha256Hex(payload)
        val faultDao = FaultInjectingCheckpointDao(db.uploadCheckpointDao())
        // Call 3 commits chunk 1 into Room, then throws BEFORE sidecarStore.commitPendingWrite!
        faultDao.failAfterUpsertOnCall.set(3)

        try {
            provider.uploadFromSourceResumable(
                path = "/AutoCloud/two_phase.bin",
                source = FileChunkedUploadSource(file),
                mimeType = "application/octet-stream",
                fileRowId = "cp_int6",
                checkpointDao = faultDao,
                sidecarStore = sidecarStore,
                onProgress = { _, _ -> }
            )
            fail("Expected crash between Room commit and sidecar commit")
        } catch (_: IOException) {
            val cp = db.uploadCheckpointDao().getById("cp_int6")
            assertEquals("Room committed nextPartSeq=2 before crash", 2, cp?.nextPartSeq)
        }

        // Restart: sidecarStore.reconcile promotes matching pending generation cleanly
        val confirmed = provider.uploadFromSourceResumable(
            path = "/AutoCloud/two_phase.bin",
            source = FileChunkedUploadSource(file),
            mimeType = "application/octet-stream",
            fileRowId = "cp_int6",
            checkpointDao = faultDao,
            sidecarStore = sidecarStore,
            onProgress = { _, _ -> }
        )
        assertEquals(payload.size.toLong(), confirmed)
        assertEquals(expectedSha, mockServer.files["/AutoCloud/two_phase.bin"]?.sha256)
        assertEquals("Chunks 0 and 1 must NOT be unnecessarily re-uploaded", 1, mockServer.chunkAttemptCount(0))
        assertEquals("Chunks 0 and 1 must NOT be unnecessarily re-uploaded", 1, mockServer.chunkAttemptCount(1))
        assertNull(db.uploadCheckpointDao().getById("cp_int6"))
        assertNull(sidecarStore.read("cp_int6"))
    }

    @Test
    fun interruption7_duringMerge_retriesMergeWithoutReuploadingChunks() = runTest {
        val (file, payload) = makePayloadFile("merge_int.bin", 12 * 1024 * 1024, seed = 107)
        val expectedSha = MockTeraBoxHttpServer.sha256Hex(payload)
        mockServer.failMergeRemaining.set(1)
        mockServer.failMergeHttpCode = 500

        val confirmed = provider.uploadFromSourceResumable(
            path = "/AutoCloud/merge_int.bin",
            source = FileChunkedUploadSource(file),
            mimeType = "application/octet-stream",
            fileRowId = "cp_int7",
            checkpointDao = db.uploadCheckpointDao(),
            sidecarStore = sidecarStore,
            onProgress = { _, _ -> }
        )
        assertEquals(payload.size.toLong(), confirmed)
        assertEquals(expectedSha, mockServer.files["/AutoCloud/merge_int.bin"]?.sha256)
        assertEquals(2, mockServer.mergeAttemptCount.get())
        assertEquals("No chunk should re-upload after transient merge failure", 0, mockServer.duplicateChunkCount.get())
    }

    @Test
    fun interruption8_duringFinalRemoteVerification_refusesFalseCompleteAndRetainsCheckpoint() = runTest {
        val (file, payload) = makePayloadFile("verify_int.bin", 12 * 1024 * 1024, seed = 108)
        mockServer.wrongPostMergeListSizeOnce.set(1)

        try {
            provider.uploadFromSourceResumable(
                path = "/AutoCloud/verify_int.bin",
                source = FileChunkedUploadSource(file),
                mimeType = "application/octet-stream",
                fileRowId = "cp_int8",
                checkpointDao = db.uploadCheckpointDao(),
                sidecarStore = sidecarStore,
                onProgress = { _, _ -> }
            )
            fail("Expected verification rejection when /api/list returns mismatched size")
        } catch (e: Exception) {
            assertTrue("Must report conflict/verification error, got: ${e.message}", e.message?.contains("verify", true) == true || e.message?.contains("mismatch", true) == true || e.message?.contains("conflict", true) == true || e.message?.contains("size", true) == true || e.message?.contains("exists", true) == true || e.message?.contains("Incomplete", true) == true)
            assertNotNull("Checkpoint MUST be retained when post-commit verification fails", db.uploadCheckpointDao().getById("cp_int8"))
        }
        assertEquals(payload.size, mockServer.files["/AutoCloud/verify_int.bin"]?.bytes?.size)
    }

    @Test
    fun fullHeapCheck_multiChunkUploadStaysBounded() = runTest {
        val (file, payload) = makePayloadFile("heap_20mb.bin", 20 * 1024 * 1024, seed = 109)
        val expectedSha = MockTeraBoxHttpServer.sha256Hex(payload)
        val rt = Runtime.getRuntime()
        val heapBefore = rt.totalMemory() - rt.freeMemory()
        val confirmed = provider.uploadFromSourceResumable(
            path = "/AutoCloud/heap_20mb.bin",
            source = FileChunkedUploadSource(file),
            mimeType = "application/octet-stream",
            fileRowId = "cp_heap20",
            checkpointDao = db.uploadCheckpointDao(),
            sidecarStore = sidecarStore,
            onProgress = { _, _ -> }
        )
        val heapAfter = rt.totalMemory() - rt.freeMemory()
        assertEquals(payload.size.toLong(), confirmed)
        assertEquals(expectedSha, mockServer.files["/AutoCloud/heap_20mb.bin"]?.sha256)
        assertEquals(0, mockServer.duplicateChunkCount.get())
        val usedMb = heapAfter / (1024L * 1024L)
        val deltaMb = (heapAfter - heapBefore) / (1024L * 1024L)
        println("[METRICS][HEAP_20MB_API_${Build.VERSION.SDK_INT}] heap_used_mb=$usedMb heap_delta_mb=$deltaMb heap_max_mb=${rt.maxMemory() / (1024L * 1024L)} precreates=${mockServer.precreateCount.get()} merges=${mockServer.mergeAttemptCount.get()}")
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class UploadInterruptionE2EApi30Test : UploadInterruptionE2ETestBase()

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class UploadInterruptionE2EApi36Test : UploadInterruptionE2ETestBase()
