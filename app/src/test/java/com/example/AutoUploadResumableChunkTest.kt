package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.AirMountDatabase
import com.example.data.TransferEntity
import com.example.data.TransferStatus
import com.example.data.TransferType
import com.example.data.UploadCheckpointEntity
import com.example.protocol.FileChunkedUploadSource
import com.example.protocol.RemoteVerificationState
import com.example.protocol.SafChunkedUploadSource
import com.example.protocol.SafSourceIdentity
import com.example.protocol.SourceDocumentModifiedException
import com.example.protocol.TeraBoxCloudProvider
import com.example.protocol.TeraBoxSessionTracker
import com.example.protocol.TeraBoxVerification
import com.example.protocol.skipExactlyBounded
import com.example.workers.AutoUploadWorker
import com.example.workers.ChunkYieldBudget
import com.example.workers.UploadScheduler
import com.example.torrent.DataSyncComponent
import com.example.torrent.DataSyncQuotaTracker
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AutoUploadResumableChunkTest {

    private lateinit var context: Context
    private lateinit var db: AirMountDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AirMountDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        TeraBoxSessionTracker.clearAllForTests()
        UploadScheduler.resetForTest(defaultMax = 2)
        DataSyncQuotaTracker.resetForTests()
        AutoUploadWorker.resetDiagnosticsForTests()
    }

    @After
    fun tearDown() {
        db.close()
        TeraBoxSessionTracker.clearAllForTests()
        UploadScheduler.resetForTest(defaultMax = 2)
        DataSyncQuotaTracker.resetForTests()
        AutoUploadWorker.resetDiagnosticsForTests()
    }

    private fun md5Hex(bytes: ByteArray, offset: Int = 0, len: Int = bytes.size - offset): String {
        val md = MessageDigest.getInstance("MD5")
        md.update(bytes, offset, len)
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun readAllSlice(source: SafChunkedUploadSource, offset: Long, len: Long): ByteArray {
        val out = ByteArrayOutputStream(len.toInt())
        val buf = ByteArray(16 * 1024)
        source.openSliceReader(offset, len).use { reader ->
            while (true) {
                val n = reader.read(buf, 0, buf.size)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    // 1. Small SAF file upload
    @Test
    fun smallSafFile_readsBoundedSliceAndComputesExactMd5AndBlockList() {
        val payload = "Hello AutoCloud SAF resumable upload!".repeat(100).toByteArray()
        val identity = SafSourceIdentity(
            docUri = "content://com.example.docs/document/small.txt",
            sizeBytes = payload.size.toLong(),
            lastModifiedMs = 1_700_000_000_000L,
            displayName = "small.txt"
        )
        val source = SafChunkedUploadSource(
            contentResolver = null,
            uri = null,
            initialIdentity = identity,
            streamOpener = { ByteArrayInputStream(payload) },
            seekableDescriptorOpener = { null },
            metadataVerifier = { true }
        )
        source.use {
            val expectedMd5 = md5Hex(payload)
            assertEquals(expectedMd5, it.computeFullMd5IfSingleChunk(TeraBoxCloudProvider.CHUNK_SIZE_BYTES))
            val (blockJson, count) = it.computeBlockListMd5s(TeraBoxCloudProvider.CHUNK_SIZE_BYTES)
            assertEquals(1, count)
            assertEquals(expectedMd5, JSONArray(blockJson).getString(0))
            assertArrayEquals(payload, readAllSlice(it, 0L, payload.size.toLong()))
        }
    }

    // 2. Large SAF file uploaded over multiple executions
    @Test
    fun largeSafFile_persistsBounded4MbCheckpointsAcrossMultipleExecutions() = runBlocking {
        val chunkSize = TeraBoxCloudProvider.CHUNK_SIZE_BYTES // 4 MB
        val totalSize = 10 * 1024 * 1024 // 10 MB -> 3 chunks: 4MB, 4MB, 2MB
        val data = ByteArray(totalSize) { i -> ((i * 31) % 251).toByte() }
        val identity = SafSourceIdentity(
            docUri = "content://com.example.docs/document/movie.mkv",
            sizeBytes = totalSize.toLong(),
            lastModifiedMs = 1_700_000_123_000L,
            displayName = "movie.mkv"
        )
        val cpKey = AutoUploadWorker.checkpointKeyForTransfer(
            AutoUploadWorker.deterministicTransferId("drive_tb", identity.docUri, identity.sizeBytes)
        )
        val sessionCreatedAt = 5_000_000L
        val cpDao = db.uploadCheckpointDao()

        val source = SafChunkedUploadSource(
            contentResolver = null,
            uri = null,
            initialIdentity = identity,
            streamOpener = { ByteArrayInputStream(data) },
            seekableDescriptorOpener = { null },
            metadataVerifier = { true }
        )
        val (blockJson, totalChunks) = source.computeBlockListMd5s(chunkSize)
        assertEquals(3, totalChunks)

        // Execution 1: uploads chunk 0 (0..4MB) and persists checkpoint
        val hostMeta1 = TeraBoxSessionTracker.encodeWorkingHostMetadata(
            rawHost = "https://www.terabox.com",
            createdAtMs = sessionCreatedAt,
            sourceFingerprint = identity.identityToken(),
            acknowledgedChunks = setOf(0)
        )
        cpDao.upsert(
            UploadCheckpointEntity(
                fileRowId = cpKey,
                driveId = "drive_tb",
                remotePath = "/AutoCloud/movie.mkv",
                workingHost = hostMeta1,
                uploadId = "uid_multi_exec",
                blockListJson = blockJson,
                totalSizeBytes = totalSize.toLong(),
                chunkSizeBytes = chunkSize,
                nextPartSeq = 1,
                uploadedBytes = chunkSize.toLong()
            )
        )
        val chunk0Bytes = readAllSlice(source, 0L, chunkSize.toLong())
        assertEquals(JSONArray(blockJson).getString(0), md5Hex(chunk0Bytes))

        // Execution 2: resumes at chunk 1 (4MB..8MB)
        val cpAfter1 = cpDao.getById(cpKey)!!
        assertTrue(
            TeraBoxCloudProvider.isUploadSessionReusable(
                cp = cpAfter1,
                driveId = "drive_tb",
                remotePath = "/AutoCloud/movie.mkv",
                fileSize = totalSize.toLong(),
                chunkSize = chunkSize,
                nowMs = sessionCreatedAt + 120_000L,
                expectedSourceFingerprint = identity.identityToken()
            )
        )
        val chunk1Bytes = readAllSlice(source, chunkSize.toLong(), chunkSize.toLong())
        assertEquals(JSONArray(blockJson).getString(1), md5Hex(chunk1Bytes))
        cpDao.upsert(
            cpAfter1.copy(
                workingHost = TeraBoxSessionTracker.encodeWorkingHostMetadata(
                    "https://www.terabox.com",
                    sessionCreatedAt,
                    identity.identityToken(),
                    setOf(0, 1)
                ),
                nextPartSeq = 2,
                uploadedBytes = 2L * chunkSize
            )
        )

        // Execution 3: resumes at chunk 2 (8MB..10MB)
        val cpAfter2 = cpDao.getById(cpKey)!!
        val lastLen = totalSize - (2 * chunkSize)
        val chunk2Bytes = readAllSlice(source, 2L * chunkSize, lastLen.toLong())
        assertEquals(lastLen, chunk2Bytes.size)
        assertEquals(JSONArray(blockJson).getString(2), md5Hex(chunk2Bytes))
        assertEquals(setOf(0, 1), TeraBoxSessionTracker.decodeAcknowledgedChunks(cpAfter2.workingHost))
        source.close()
    }

    // 3. Yield after the cooperative execution budget
    @Test
    fun cooperativeExecutionBudget_yieldsAfterEightMinutesWithoutFailure() {
        val startMs = 1_000_000L
        val budget = ChunkYieldBudget(startedAtMs = startMs)
        assertEquals(8L * 60L * 1000L, ChunkYieldBudget.DEFAULT_MAX_WORKER_RUN_MS)
        // Must process at least 1 chunk before yielding
        assertFalse(budget.shouldYieldBeforeNextChunk(0, startMs + 600_000L))
        // Before 8 minutes -> continue
        assertFalse(budget.shouldYieldBeforeNextChunk(2, startMs + 479_000L))
        // At 8 minutes -> yield cooperatively
        assertTrue(budget.shouldYieldBeforeNextChunk(2, startMs + 480_000L))
    }

    // 4. Resume after process termination
    @Test
    fun resumeAfterProcessDeath_recoversMetadataFromRoomWithoutInMemoryCache() = runBlocking {
        val identity = SafSourceIdentity(
            docUri = "content://com.example.docs/document/archive.zip",
            sizeBytes = 12L * 1024L * 1024L,
            lastModifiedMs = 1_700_111_222_000L,
            displayName = "archive.zip"
        )
        val createdAt = 10_000_000L
        val cpKey = AutoUploadWorker.checkpointKeyForTransfer("auto_tx_proc_death")
        db.uploadCheckpointDao().upsert(
            UploadCheckpointEntity(
                fileRowId = cpKey,
                driveId = "d1",
                remotePath = "/AutoCloud/archive.zip",
                workingHost = TeraBoxSessionTracker.encodeWorkingHostMetadata(
                    rawHost = "https://www.terabox.com",
                    createdAtMs = createdAt,
                    sourceFingerprint = identity.identityToken(),
                    acknowledgedChunks = setOf(0, 1)
                ),
                uploadId = "uid_killed",
                blockListJson = "[\"a\",\"b\",\"c\"]",
                totalSizeBytes = identity.sizeBytes,
                chunkSizeBytes = TeraBoxCloudProvider.CHUNK_SIZE_BYTES,
                nextPartSeq = 2,
                uploadedBytes = 8L * 1024L * 1024L
            )
        )
        // Simulate process death by clearing all in-memory trackers
        TeraBoxSessionTracker.clearAllForTests()

        val loaded = db.uploadCheckpointDao().getById(cpKey)
        assertNotNull(loaded)
        assertEquals("https://www.terabox.com", TeraBoxSessionTracker.stripSessionMetadata(loaded!!.workingHost))
        assertEquals(createdAt, TeraBoxSessionTracker.decodeSessionCreatedAtMs(loaded.workingHost))
        assertEquals(identity.identityToken(), TeraBoxSessionTracker.decodeSourceFingerprint(loaded.workingHost))
        assertEquals(setOf(0, 1), TeraBoxSessionTracker.decodeAcknowledgedChunks(loaded.workingHost))
    }

    // 5. Resume after worker cancellation
    @Test
    fun resumeAfterWorkerCancellation_retainsCheckpointAndRequeuesTransfer() = runBlocking {
        val txId = AutoUploadWorker.deterministicTransferId("d1", "content://docs/cancel.bin", 8_000_000L)
        val cpKey = AutoUploadWorker.checkpointKeyForTransfer(txId)
        db.transferDao().upsert(
            TransferEntity(
                id = txId,
                fileName = "cancel.bin",
                type = TransferType.UPLOAD.name,
                status = TransferStatus.RUNNING.name,
                sourceDriveId = "auto_upload",
                sourceDriveLabel = "AutoCloud Watcher",
                sourcePath = "content://docs/cancel.bin",
                targetDriveId = "d1",
                targetDriveLabel = "T: TeraBox",
                targetPath = "/AutoCloud/cancel.bin",
                totalBytes = 8_000_000L,
                transferredBytes = 4_000_000L
            )
        )
        val token = db.transferDao().claimLockWithFence(txId, "auto_wm_1", nowMs = 1_000L, leaseDurationMs = 60_000L)!!
        db.uploadCheckpointDao().upsert(
            UploadCheckpointEntity(
                fileRowId = cpKey,
                driveId = "d1",
                remotePath = "/AutoCloud/cancel.bin",
                workingHost = "https://www.terabox.com#precreate_ts=1000",
                uploadId = "uid_c",
                blockListJson = "[\"a\",\"b\"]",
                totalSizeBytes = 8_000_000L,
                chunkSizeBytes = TeraBoxCloudProvider.CHUNK_SIZE_BYTES,
                nextPartSeq = 1,
                uploadedBytes = 4_000_000L
            )
        )
        // Simulate cancellation cleanup releasing lock and requeuing without deleting checkpoint
        db.transferDao().updateProgressWithFence(txId, "auto_wm_1", token, TransferStatus.QUEUED.name, 4_000_000L, 8_000_000L, 0L, "")
        db.transferDao().releaseLockWithFence(txId, "auto_wm_1", token)

        val cp = db.uploadCheckpointDao().getById(cpKey)
        assertNotNull(cp)
        assertEquals(1, cp!!.nextPartSeq)
        val nextToken = db.transferDao().claimLockWithFence(txId, "auto_wm_2", nowMs = 2_000L, leaseDurationMs = 60_000L)
        assertNotNull(nextToken)
    }

    // 6. SAF provider with non-seekable InputStream
    @Test
    fun nonSeekableSafStream_advancesWithBoundedReadsWithoutSkippingErrors() {
        val size = 500_000
        val payload = ByteArray(size) { i -> (i % 199).toByte() }
        val openCalls = AtomicInteger(0)
        // Non-seekable stream whose skip() always returns 0 and read() returns small 1024B pieces
        val nonSeekableOpener: () -> InputStream = {
            openCalls.incrementAndGet()
            object : InputStream() {
                private var pos = 0
                override fun read(): Int = if (pos >= payload.size) -1 else payload[pos++].toInt() and 0xFF
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (pos >= payload.size) return -1
                    val take = minOf(len, 1024, payload.size - pos)
                    System.arraycopy(payload, pos, b, off, take)
                    pos += take
                    return take
                }
                override fun skip(n: Long): Long = 0L // hostile remote SAF provider
            }
        }
        val skipped = skipExactlyBounded(nonSeekableOpener(), 123_456L, ByteArray(4096))
        assertEquals(123_456L, skipped)

        openCalls.set(0)
        val identity = SafSourceIdentity("content://remote/pipe.bin", size.toLong(), 99L, "pipe.bin")
        SafChunkedUploadSource(
            contentResolver = null,
            uri = null,
            initialIdentity = identity,
            bufferSizeBytes = 4096,
            streamOpener = nonSeekableOpener,
            seekableDescriptorOpener = { throw UnsupportedOperationException("ESPIPE") },
            metadataVerifier = { true }
        ).use { src ->
            val part0 = readAllSlice(src, 0L, 200_000L)
            val part1 = readAllSlice(src, 200_000L, 200_000L)
            val part2 = readAllSlice(src, 400_000L, 100_000L)
            // Sequential cursor reused across consecutive chunks -> opened ONLY once!
            assertEquals(1, openCalls.get())
            assertFalse(src.supportsRandomAccess)
            assertArrayEquals(payload.copyOfRange(0, 200_000), part0)
            assertArrayEquals(payload.copyOfRange(200_000, 400_000), part1)
            assertArrayEquals(payload.copyOfRange(400_000, 500_000), part2)
        }
    }

    // 7. SAF provider with revoked permission
    @Test
    fun revokedSafPermission_throwsSecurityExceptionCleanly() {
        val identity = SafSourceIdentity("content://docs/revoked.mp4", 1024L, 10L, "revoked.mp4")
        val src = SafChunkedUploadSource(
            contentResolver = null,
            uri = null,
            initialIdentity = identity,
            streamOpener = { throw SecurityException("Permission Denial") },
            seekableDescriptorOpener = { throw SecurityException("Permission Denial") },
            metadataVerifier = { true }
        )
        var caught = false
        try {
            src.openSliceReader(0L, 1024L)
        } catch (_: SecurityException) {
            caught = true
        } finally {
            src.close()
        }
        assertTrue(caught)
    }

    // 8. Source document modified during an interrupted upload
    @Test
    fun sourceDocumentModified_invalidatesCheckpointInsteadOfMixingVersions() {
        val original = SafSourceIdentity("content://docs/report.pdf", 8_000_000L, 1000L, "report.pdf")
        val modifiedTime = original.copy(lastModifiedMs = 2000L)
        val modifiedSize = original.copy(sizeBytes = 8_000_128L)

        assertFalse(modifiedTime.isCompatibleWith(original.identityToken()))
        assertFalse(modifiedSize.isCompatibleWith(original.identityToken()))

        val cp = UploadCheckpointEntity(
            fileRowId = "auto_cp_x",
            driveId = "d1",
            remotePath = "/AutoCloud/report.pdf",
            workingHost = TeraBoxSessionTracker.encodeWorkingHostMetadata(
                rawHost = "https://www.terabox.com",
                createdAtMs = 5_000L,
                sourceFingerprint = original.identityToken(),
                acknowledgedChunks = setOf(0)
            ),
            uploadId = "uid_mod",
            blockListJson = "[\"a\",\"b\"]",
            totalSizeBytes = 8_000_000L,
            chunkSizeBytes = TeraBoxCloudProvider.CHUNK_SIZE_BYTES,
            nextPartSeq = 1,
            uploadedBytes = 4_000_000L
        )
        assertTrue(
            TeraBoxCloudProvider.isUploadSessionReusable(
                cp = cp, driveId = "d1", remotePath = "/AutoCloud/report.pdf",
                fileSize = 8_000_000L, chunkSize = TeraBoxCloudProvider.CHUNK_SIZE_BYTES,
                nowMs = 6_000L, expectedSourceFingerprint = original.identityToken()
            )
        )
        assertFalse(
            TeraBoxCloudProvider.isUploadSessionReusable(
                cp = cp, driveId = "d1", remotePath = "/AutoCloud/report.pdf",
                fileSize = 8_000_000L, chunkSize = TeraBoxCloudProvider.CHUNK_SIZE_BYTES,
                nowMs = 6_000L, expectedSourceFingerprint = modifiedTime.identityToken()
            )
        )

        val validFlag = AtomicBoolean(false)
        val src = SafChunkedUploadSource(
            contentResolver = null,
            uri = null,
            initialIdentity = original,
            metadataVerifier = { validFlag.get() }
        )
        assertFalse(src.verifySourceStillValid())
        assertTrue(SourceDocumentModifiedException("changed") is IllegalStateException)
    }

    // 9. Expired TeraBox upload session
    @Test
    fun expiredTeraBoxSession_isRejectedEvenWhenChunkUpdatedAtIsFresh() {
        val createdAt = 1_000_000L
        val nowMs = createdAt + TeraBoxSessionTracker.DEFAULT_MAX_SESSION_AGE_MS + 10_000L
        val cp = UploadCheckpointEntity(
            fileRowId = "auto_cp_exp",
            driveId = "d1",
            remotePath = "/AutoCloud/big.iso",
            workingHost = TeraBoxSessionTracker.encodeWorkingHostMetadata(
                rawHost = "https://www.terabox.com",
                createdAtMs = createdAt,
                sourceFingerprint = "abcdef123456"
            ),
            uploadId = "uid_old",
            blockListJson = "[\"a\",\"b\"]",
            totalSizeBytes = 8_000_000L,
            chunkSizeBytes = TeraBoxCloudProvider.CHUNK_SIZE_BYTES,
            nextPartSeq = 1,
            uploadedBytes = 4_000_000L,
            updatedAtMs = nowMs - 1_000L // recently updated chunk does NOT make session fresh!
        )
        assertFalse(
            TeraBoxCloudProvider.isUploadSessionReusable(
                cp = cp,
                driveId = "d1",
                remotePath = "/AutoCloud/big.iso",
                fileSize = 8_000_000L,
                chunkSize = TeraBoxCloudProvider.CHUNK_SIZE_BYTES,
                nowMs = nowMs,
                expectedSourceFingerprint = "abcdef123456"
            )
        )
    }

    // 10. Remote chunk acknowledgment missing or delayed
    @Test
    fun missingOrDelayedRemoteAck_conservativelyReuploadsUnconfirmedChunks() {
        // Precreate without block_list -> conservatively treat ALL chunks as missing
        val omittedJson = JSONObject("""{"errno":0,"uploadid":"u1","return_type":1}""")
        val omittedInfo = TeraBoxSessionTracker.parsePrecreateSessionInfo(omittedJson, "https://www.terabox.com", 4)
        assertEquals(setOf(0, 1, 2, 3), omittedInfo.missingBlockIndices)
        assertTrue(TeraBoxSessionTracker.shouldUploadChunk(0, omittedInfo))

        // Precreate reporting chunks 1 and 3 still missing -> only 0 and 2 confirmed cached
        val partialJson = JSONObject("""{"errno":0,"uploadid":"u2","return_type":1,"block_list":[1,3]}""")
        val partialInfo = TeraBoxSessionTracker.parsePrecreateSessionInfo(partialJson, "https://www.terabox.com", 4)
        assertFalse(TeraBoxSessionTracker.shouldUploadChunk(0, partialInfo))
        assertTrue(TeraBoxSessionTracker.shouldUploadChunk(1, partialInfo))
        assertFalse(TeraBoxSessionTracker.shouldUploadChunk(2, partialInfo))
        assertTrue(TeraBoxSessionTracker.shouldUploadChunk(3, partialInfo))

        // Non-contiguous #ack range encoding/decoding round-trip
        val encoded = TeraBoxSessionTracker.encodeWorkingHostMetadata(
            rawHost = "https://www.terabox.com",
            createdAtMs = 9_999L,
            sourceFingerprint = "001122334455",
            acknowledgedChunks = setOf(0, 1, 2, 5, 7, 8)
        )
        assertEquals(setOf(0, 1, 2, 5, 7, 8), TeraBoxSessionTracker.decodeAcknowledgedChunks(encoded))
    }

    // 11. Duplicate worker execution
    @Test
    fun duplicateWorkerExecution_fencedLeaseAllowsOnlyOneOwner() = runBlocking {
        val txId = AutoUploadWorker.deterministicTransferId("d1", "content://docs/dup.bin", 4_000_000L)
        db.transferDao().upsert(
            TransferEntity(
                id = txId, fileName = "dup.bin", type = TransferType.UPLOAD.name,
                status = TransferStatus.QUEUED.name, sourceDriveId = "auto_upload",
                sourceDriveLabel = "AutoCloud Watcher", sourcePath = "content://docs/dup.bin",
                targetDriveId = "d1", targetDriveLabel = "T: TeraBox", targetPath = "/AutoCloud/dup.bin",
                totalBytes = 4_000_000L
            )
        )
        val now = 50_000L
        val owner1 = db.transferDao().claimLockWithFence(txId, "auto_wm_A", nowMs = now, leaseDurationMs = 300_000L)
        val owner2 = db.transferDao().claimLockWithFence(txId, "auto_wm_B", nowMs = now + 1_000L, leaseDurationMs = 300_000L)
        assertNotNull(owner1)
        assertNull(owner2)
    }

    // 12. Deterministic transfer ID preservation
    @Test
    fun deterministicTransferIdAndCheckpointKey_stayStableAcrossRetries() {
        val id1 = AutoUploadWorker.deterministicTransferId("d1", "content://docs/a.mp4", 999L)
        val id2 = AutoUploadWorker.deterministicTransferId("d1", "content://docs/a.mp4", 999L)
        val idOther = AutoUploadWorker.deterministicTransferId("d1", "content://docs/b.mp4", 999L)
        assertEquals(id1, id2)
        assertNotEquals(id1, idOther)
        assertEquals("auto_cp_$id1", AutoUploadWorker.checkpointKeyForTransfer(id1))
    }

    // 13. Queue advancement after cooperative yield
    @Test
    fun queueAdvancement_releasingSlotOnYieldLetsSiblingUploadProceed() {
        UploadScheduler.resetForTest(defaultMax = 1)
        assertTrue(UploadScheduler.tryAcquire("auto_cp_first", fileName = "first.mkv", maxSlotsOverride = 1))
        assertFalse(UploadScheduler.tryAcquire("auto_cp_second", fileName = "second.mkv", maxSlotsOverride = 1))

        // First worker yields and releases its slot
        UploadScheduler.release("auto_cp_first")
        assertTrue(UploadScheduler.tryAcquire("auto_cp_second", fileName = "second.mkv", maxSlotsOverride = 1))
    }

    // 14. No failure-counter increment on intentional yield
    @Test
    fun intentionalCooperativeYield_doesNotIncrementFailureCounter() {
        val txId = "auto_tx_yield_test"
        AutoUploadWorker.recordCooperativeYield(txId)
        AutoUploadWorker.recordCooperativeYield(txId)
        assertEquals(2, AutoUploadWorker.yieldCountFor(txId))
        assertEquals(0, AutoUploadWorker.failureCountFor(txId))

        AutoUploadWorker.recordFailure(txId)
        assertEquals(1, AutoUploadWorker.failureCountFor(txId))
    }

    // 15. Active torrent downloads continuing during upload yields
    @Test
    fun activeTorrentDownloads_unaffectedByAutoUploadQuotaAndYields() {
        DataSyncQuotaTracker.onSessionStarted(DataSyncComponent.TORRENT_ENGINE, nowMs = 1_000L)
        // Android 15+: AutoUploadWorker never promotes to dataSync FGS
        assertFalse(
            DataSyncQuotaTracker.shouldPromoteWorkerToDataSyncFgs(
                component = DataSyncComponent.AUTO_UPLOAD_WORKER,
                sdkInt = 35,
                isTorrentServiceRunning = true,
                nowMs = 2_000L
            )
        )
        // Android 11–14 while TorrentCloudService runs: avoid redundant FGS contention
        assertFalse(
            DataSyncQuotaTracker.shouldPromoteWorkerToDataSyncFgs(
                component = DataSyncComponent.AUTO_UPLOAD_WORKER,
                sdkInt = 34,
                isTorrentServiceRunning = true,
                nowMs = 2_000L
            )
        )
        assertTrue(DataSyncQuotaTracker.snapshot(2_000L).activeComponents.contains(DataSyncComponent.TORRENT_ENGINE))
    }

    // 16. Multiple uploads continuing without duplicate sessions
    @Test
    fun multipleUploads_keepIndependentCheckpointsAndSchedulerSlots() = runBlocking {
        val idA = AutoUploadWorker.deterministicTransferId("d1", "content://docs/fileA.bin", 8_000_000L)
        val idB = AutoUploadWorker.deterministicTransferId("d1", "content://docs/fileB.bin", 12_000_000L)
        val cpA = AutoUploadWorker.checkpointKeyForTransfer(idA)
        val cpB = AutoUploadWorker.checkpointKeyForTransfer(idB)

        assertNotEquals(idA, idB)
        assertNotEquals(cpA, cpB)
        assertTrue(UploadScheduler.tryAcquire(cpA, fileName = "fileA.bin", maxSlotsOverride = 2))
        assertTrue(UploadScheduler.tryAcquire(cpB, fileName = "fileB.bin", maxSlotsOverride = 2))

        db.uploadCheckpointDao().upsert(
            UploadCheckpointEntity(cpA, "d1", "/AutoCloud/fileA.bin", "https://www.terabox.com#precreate_ts=1", "uid_A", "[]", 8_000_000L, 4_194_304, 1, 4_194_304L)
        )
        db.uploadCheckpointDao().upsert(
            UploadCheckpointEntity(cpB, "d1", "/AutoCloud/fileB.bin", "https://www.terabox.com#precreate_ts=1", "uid_B", "[]", 12_000_000L, 4_194_304, 2, 8_388_608L)
        )
        assertEquals("uid_A", db.uploadCheckpointDao().getById(cpA)!!.uploadId)
        assertEquals("uid_B", db.uploadCheckpointDao().getById(cpB)!!.uploadId)
    }

    // 17. Final checksum and remote verification before completion
    @Test
    fun finalVerification_requiresExactSizeAndStrictMd5AndProtectsLocalVault() {
        val validMd5 = "0123456789abcdef0123456789abcdef"
        val otherMd5 = "fedcba9876543210fedcba9876543210"

        // Size-match-only pre-upload is NOT VERIFIED_IDENTICAL
        val sizeOnly = TeraBoxVerification.evaluate(
            expectedLocalSize = 1000L, localMd5 = validMd5,
            serverSizePresent = true, serverSize = 1000L, serverMd5Raw = "",
            isFreshPostUpload = false
        )
        assertEquals(RemoteVerificationState.SIZE_MATCH_ONLY, sizeOnly.state)
        assertFalse(sizeOnly.canDeleteLocal)

        // Checksum mismatch blocks completion & deletion
        val mismatch = TeraBoxVerification.evaluate(
            expectedLocalSize = 1000L, localMd5 = validMd5,
            serverSizePresent = true, serverSize = 1000L, serverMd5Raw = otherMd5,
            isFreshPostUpload = true
        )
        assertEquals(RemoteVerificationState.CHECKSUM_MISMATCH, mismatch.state)
        assertFalse(mismatch.canDeleteLocal)

        // Matching size + valid MD5 -> VERIFIED_IDENTICAL
        val identical = TeraBoxVerification.evaluate(
            expectedLocalSize = 1000L, localMd5 = validMd5,
            serverSizePresent = true, serverSize = 1000L, serverMd5Raw = validMd5,
            isFreshPostUpload = true
        )
        assertEquals(RemoteVerificationState.VERIFIED_IDENTICAL, identical.state)
        assertTrue(identical.canDeleteLocal)

        assertTrue(AutoUploadWorker.isRemoteCompletionVerified(1000L, 1000L))
        assertFalse(AutoUploadWorker.isRemoteCompletionVerified(1000L, 999L))
        assertFalse(AutoUploadWorker.isRemoteCompletionVerified(1000L, -1L))

        // Local Vault files must never be auto-deleted
        assertTrue(AutoUploadWorker.isLocalVaultSource("/storage/emulated/0/AirMount/device/video.mp4"))
        assertTrue(AutoUploadWorker.isLocalVaultSource("content://local_vault/doc/1"))
        assertFalse(AutoUploadWorker.isLocalVaultSource("content://com.android.externalstorage.documents/document/primary%3AAutoCloud%2Fclip.mp4"))
    }
}
