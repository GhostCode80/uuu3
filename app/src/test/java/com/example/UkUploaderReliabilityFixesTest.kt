package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.AirMountDatabase
import com.example.data.FileLifecycleStage
import com.example.data.TorrentEntity
import com.example.data.TorrentFileEntity
import com.example.data.TorrentFilePriority
import com.example.data.TorrentState
import com.example.data.UploadCheckpointEntity
import com.example.protocol.TeraBoxCloudProvider
import com.example.protocol.TeraBoxSessionTracker
import com.example.torrent.CompletionClaimResult
import com.example.torrent.FastResumePersistMethod
import com.example.torrent.FastResumeStore
import com.example.torrent.TorrentCompletionGuard
import com.example.torrent.TorrentCompletionStatus
import com.example.torrent.UploadCompletionDeduplicator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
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
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class UkUploaderReliabilityFixesTest {

    private lateinit var context: Context
    private lateinit var db: AirMountDatabase
    private lateinit var tempDir: File

    private val infoHash = "abcdef0123456789abcdef0123456789abcdef01"
    private val torrentId = "tor_animu"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AirMountDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        tempDir = File(context.cacheDir, "uk_uploader_fix_test_${System.nanoTime()}").apply { mkdirs() }
        TeraBoxSessionTracker.clearAllForTests()
    }

    @After
    fun tearDown() {
        db.close()
        tempDir.deleteRecursively()
        TeraBoxSessionTracker.clearAllForTests()
    }

    // -------------------------------------------------------------------------
    // 1. TORRENT COMPLETION GUARD & STRANDED PARTIAL FILES (#128)
    // -------------------------------------------------------------------------

    @Test
    fun torrentFinishedAt48Percent_keepsTorrentIncompleteAndFlagsStrandedFile() {
        val file128 = TorrentFileEntity(
            id = "$torrentId::128",
            torrentId = torrentId,
            fileIndex = 128,
            relativePath = "animu/episode_128.mkv",
            fileName = "episode_128.mkv",
            sizeBytes = 215_477_662L,
            downloadedBytes = 104_127_293L,
            priority = TorrentFilePriority.NORMAL.name,
            stage = FileLifecycleStage.DOWNLOADING.name
        )
        val cloudVerified = TorrentFileEntity(
            id = "$torrentId::127",
            torrentId = torrentId,
            fileIndex = 127,
            relativePath = "animu/episode_127.mkv",
            fileName = "episode_127.mkv",
            sizeBytes = 200_000_000L,
            downloadedBytes = 200_000_000L,
            cloudUploaded = true,
            localDeleted = true,
            priority = TorrentFilePriority.SKIP.name,
            stage = FileLifecycleStage.COMPLETED.name
        )

        val verdict = TorrentCompletionGuard.evaluate(
            downloadToCloud = true,
            allFiles = listOf(cloudVerified, file128),
            saveDir = tempDir.absolutePath,
            diskProbe = { f ->
                when (f.fileIndex) {
                    127 -> false to -1L // already deleted after remote verification
                    128 -> true to 104_127_293L // ~48% partial file on disk
                    else -> false to -1L
                }
            }
        )

        assertEquals(TorrentCompletionStatus.INCOMPLETE_FILES, verdict.status)
        assertFalse(verdict.canMarkGloballyComplete)
        assertTrue(verdict.hasIncompleteFiles)
        assertEquals(1, verdict.eligibleCount)
        assertEquals(1, verdict.cloudVerifiedCount)
        assertEquals(128, verdict.incompleteFiles.single().fileIndex)
        assertEquals(104_127_293L, verdict.incompleteFiles.single().actualDiskBytes)
        assertEquals(215_477_662L, verdict.incompleteFiles.single().expectedBytes)
        assertTrue(TorrentCompletionGuard.isStrandedPartial(file128, true, 104_127_293L))
        // Cloud-verified file is NEVER treated as stranded or re-downloaded
        assertFalse(TorrentCompletionGuard.isStrandedPartial(cloudVerified, false, -1L))
    }

    @Test
    fun torrentCompletesOnlyWhenAllEligibleFilesPassPhysicalAndStageValidation() {
        val f0 = TorrentFileEntity(
            id = "$torrentId::0",
            torrentId = torrentId,
            fileIndex = 0,
            relativePath = "ep0.mkv",
            fileName = "ep0.mkv",
            sizeBytes = 1000L,
            downloadedBytes = 1000L,
            cloudUploaded = true,
            localDeleted = true,
            stage = FileLifecycleStage.COMPLETED.name
        )
        val f1WrongStage = TorrentFileEntity(
            id = "$torrentId::1",
            torrentId = torrentId,
            fileIndex = 1,
            relativePath = "ep1.mkv",
            fileName = "ep1.mkv",
            sizeBytes = 2000L,
            downloadedBytes = 1000L,
            stage = FileLifecycleStage.DOWNLOADING.name
        )

        // Exact disk bytes present, but DB stage not yet DOWNLOAD_COMPLETE -> still incomplete
        val vStageMismatch = TorrentCompletionGuard.evaluate(
            downloadToCloud = true,
            allFiles = listOf(f0, f1WrongStage),
            saveDir = tempDir.absolutePath,
            diskProbe = { f -> if (f.fileIndex == 1) true to 2000L else false to -1L }
        )
        assertEquals(TorrentCompletionStatus.INCOMPLETE_FILES, vStageMismatch.status)

        // Once stage reaches DOWNLOAD_COMPLETE and disk bytes match exactly -> ALL_FILES_READY_FOR_UPLOAD
        val f1Complete = f1WrongStage.copy(downloadedBytes = 2000L, stage = FileLifecycleStage.DOWNLOAD_COMPLETE.name)
        val vReady = TorrentCompletionGuard.evaluate(
            downloadToCloud = true,
            allFiles = listOf(f0, f1Complete),
            saveDir = tempDir.absolutePath,
            diskProbe = { f -> if (f.fileIndex == 1) true to 2000L else false to -1L }
        )
        assertEquals(TorrentCompletionStatus.ALL_FILES_READY_FOR_UPLOAD, vReady.status)
        assertFalse(vReady.hasIncompleteFiles)
        assertEquals(1, vReady.readyFiles.size)

        // Once all eligible files are cloud-verified -> ALL_CLOUD_VERIFIED (can mark globally complete)
        val f1Verified = f1Complete.copy(cloudUploaded = true, stage = FileLifecycleStage.REMOTE_VERIFIED.name)
        val vVerified = TorrentCompletionGuard.evaluate(
            downloadToCloud = true,
            allFiles = listOf(f0, f1Verified),
            saveDir = tempDir.absolutePath,
            diskProbe = { false to -1L }
        )
        assertEquals(TorrentCompletionStatus.ALL_CLOUD_VERIFIED, vVerified.status)
        assertTrue(vVerified.canMarkGloballyComplete)
        assertFalse(vVerified.hasIncompleteFiles)
    }

    @Test
    fun paddingAndUserSkippedFilesExcluded_directModeCompletesOnlyWhenDiskVerified() {
        val pad = TorrentFileEntity(
            id = "$torrentId::0",
            torrentId = torrentId,
            fileIndex = 0,
            relativePath = ".pad/4096",
            fileName = "4096",
            sizeBytes = 4096L,
            isPaddingFile = true
        )
        val skipped = TorrentFileEntity(
            id = "$torrentId::1",
            torrentId = torrentId,
            fileIndex = 1,
            relativePath = "extra.nfo",
            fileName = "extra.nfo",
            sizeBytes = 500L,
            priority = TorrentFilePriority.SKIP.name
        )
        val wanted = TorrentFileEntity(
            id = "$torrentId::2",
            torrentId = torrentId,
            fileIndex = 2,
            relativePath = "video.mp4",
            fileName = "video.mp4",
            sizeBytes = 4000L,
            downloadedBytes = 4000L,
            stage = FileLifecycleStage.COMPLETED.name
        )

        val partial = TorrentCompletionGuard.evaluate(
            downloadToCloud = false,
            allFiles = listOf(pad, skipped, wanted),
            saveDir = tempDir.absolutePath,
            diskProbe = { f -> if (f.fileIndex == 2) true to 3999L else false to -1L }
        )
        assertEquals(TorrentCompletionStatus.INCOMPLETE_FILES, partial.status)
        assertFalse(partial.canMarkGloballyComplete)

        val exact = TorrentCompletionGuard.evaluate(
            downloadToCloud = false,
            allFiles = listOf(pad, skipped, wanted),
            saveDir = tempDir.absolutePath,
            diskProbe = { f -> if (f.fileIndex == 2) true to 4000L else false to -1L }
        )
        assertEquals(TorrentCompletionStatus.ALL_DIRECT_COMPLETE, exact.status)
        assertTrue(exact.canMarkGloballyComplete)
    }

    // -------------------------------------------------------------------------
    // 2. FASTRESUME STORE (CONCURRENCY, ATOMIC FAILURE, FALLBACK, SURVIVAL)
    // -------------------------------------------------------------------------

    @Test
    fun fastResumeConcurrentWritesForSameInfoHash_serializeCleanlyWithoutCorruption() = runBlocking {
        val resumeDir = File(tempDir, "resume_concurrent").apply { mkdirs() }
        val store = FastResumeStore(resumeDir)
        val payloadA = ByteArray(4096) { 0x11 }
        val payloadB = ByteArray(4096) { 0x22 }

        val results = listOf(
            async(Dispatchers.IO) { store.persist(infoHash, torrentId, "animu", payloadA) },
            async(Dispatchers.IO) { store.persist(infoHash, torrentId, "animu", payloadB) }
        ).awaitAll()

        assertTrue(results.all { it.success })
        val out = File(resumeDir, "$torrentId.fastresume")
        assertTrue(out.exists())
        val finalBytes = out.readBytes()
        assertTrue(finalBytes.contentEquals(payloadA) || finalBytes.contentEquals(payloadB))
        assertFalse(File(resumeDir, "$torrentId.fastresume.tmp").exists())
        assertFalse(File(resumeDir, "$torrentId.fastresume.bak").exists())
    }

    @Test
    fun fastResumeAtomicFailure_fallsBackCleanlyToVerifiedCopyAndCleansTemp() = runBlocking {
        val resumeDir = File(tempDir, "resume_fallback").apply { mkdirs() }
        val out = File(resumeDir, "$torrentId.fastresume")
        val initial = "OLD_VALID_RESUME_DATA".toByteArray()
        out.writeBytes(initial)

        val logs = CopyOnWriteArrayList<String>()
        val store = FastResumeStore(
            resumeDir = resumeDir,
            logger = { _, msg -> logs.add(msg) },
            atomicMover = { _, _ -> throw IOException("EXDEV simulated lock") },
            fallbackRenamer = { _, _ -> false }
        )

        val updated = "NEW_VALID_RESUME_DATA_V2_EXTENDED".toByteArray()
        val result = store.persist(infoHash, torrentId, "animu", updated)

        assertTrue(result.success)
        assertEquals(FastResumePersistMethod.VERIFIED_COPY_FALLBACK, result.method)
        assertArrayEquals(updated, out.readBytes())
        assertFalse(File(resumeDir, "$torrentId.fastresume.tmp").exists())
        assertFalse(File(resumeDir, "$torrentId.fastresume.bak").exists())
        assertTrue(logs.any { it.contains("[FASTRESUME_SYNC]") && it.contains("VERIFIED_COPY_FALLBACK") })
    }

    @Test
    fun fastResumeTotalReplacementFailure_preservesPreviousValidCopyIntact() = runBlocking {
        val resumeDir = File(tempDir, "resume_preserve").apply { mkdirs() }
        val out = File(resumeDir, "$torrentId.fastresume")
        val originalBytes = "PREVIOUS_VALID_RESUME_BYTES_123456".toByteArray()
        out.writeBytes(originalBytes)

        val logs = CopyOnWriteArrayList<String>()
        val store = FastResumeStore(
            resumeDir = resumeDir,
            logger = { _, msg -> logs.add(msg) },
            atomicMover = { _, _ -> throw IOException("Simulated EACCES atomic move") },
            fallbackRenamer = { _, _ -> false },
            copyVerifier = { _, _, _ -> false }
        )

        val result = store.persist(infoHash, torrentId, "animu", "NEW_UNWRITEABLE_BYTES".toByteArray())

        assertFalse(result.success)
        assertEquals(FastResumePersistMethod.FAILED, result.method)
        assertTrue(result.previousCopyPreserved)
        assertArrayEquals(originalBytes, out.readBytes())
        assertFalse(File(resumeDir, "$torrentId.fastresume.tmp").exists())
        assertTrue(logs.any { it.contains("[FASTRESUME_SYNC]") && it.contains("EACCES") })
    }

    // -------------------------------------------------------------------------
    // 3. UPLOAD DEDUPLICATION (ATOMIC ROOM TRANSACTION)
    // -------------------------------------------------------------------------

    private suspend fun seedCloudTorrentAndFile(
        fileIndex: Int = 128,
        sizeBytes: Long = 10_000L,
        stage: FileLifecycleStage = FileLifecycleStage.DOWNLOADING
    ): Pair<TorrentEntity, TorrentFileEntity> {
        val torrent = TorrentEntity(
            id = torrentId,
            name = "animu",
            magnetOrUri = "magnet:?xt=urn:btih:$infoHash",
            infoHash = infoHash,
            saveDir = tempDir.absolutePath,
            downloadToCloud = true,
            targetDriveId = "drv_tb",
            targetCloudPath = "/Torrents",
            state = TorrentState.DOWNLOADING.name
        )
        val file = TorrentFileEntity(
            id = "$torrentId::$fileIndex",
            torrentId = torrentId,
            fileIndex = fileIndex,
            relativePath = "animu/ep_$fileIndex.mkv",
            fileName = "ep_$fileIndex.mkv",
            sizeBytes = sizeBytes,
            downloadedBytes = sizeBytes,
            stage = stage.name
        )
        db.torrentDao().upsert(torrent)
        db.torrentFileDao().upsertAll(listOf(file))
        return torrent to file
    }

    @Test
    fun duplicateAndSimultaneousCompletionCallbacks_createExactlyOneUploadTask() = runBlocking {
        val (torrent, file) = seedCloudTorrentAndFile()
        val localPath = File(tempDir, file.relativePath).absolutePath
        val remotePath = "/Torrents/animu/ep_128.mkv"

        // Fire 6 simultaneous completion callbacks (simulating alert + torrentFinished + sweep race)
        val claims = (1..6).map {
            async(Dispatchers.IO) {
                UploadCompletionDeduplicator.claimCompletionAndQueueAtomically(
                    db = db,
                    torrent = torrent,
                    fileRowId = file.id,
                    localFilePath = localPath,
                    actualDiskBytes = file.sizeBytes,
                    targetDriveId = "drv_tb",
                    targetDriveLabel = "T: TeraBox",
                    remotePath = remotePath,
                    shouldQueueUpload = true
                )
            }
        }.awaitAll()

        val winners = claims.filterIsInstance<CompletionClaimResult.ClaimedForUpload>()
        val skipped = claims.filterIsInstance<CompletionClaimResult.AlreadyProcessed>()
        assertEquals("Exactly one callback should claim upload", 1, winners.size)
        assertEquals("All other 5 callbacks must be deduplicated", 5, skipped.size)

        // Repeat reconciliation call afterward — still zero duplicates
        val repeated = UploadCompletionDeduplicator.claimCompletionAndQueueAtomically(
            db = db,
            torrent = torrent,
            fileRowId = file.id,
            localFilePath = localPath,
            actualDiskBytes = file.sizeBytes,
            targetDriveId = "drv_tb",
            targetDriveLabel = "T: TeraBox",
            remotePath = remotePath,
            shouldQueueUpload = true
        )
        assertTrue(repeated is CompletionClaimResult.AlreadyProcessed)

        val transfers = db.transferDao().observeAll().first()
        assertEquals(1, transfers.size)
        assertEquals("tor_tx_${infoHash}_128", transfers.single().id)
        val updatedFile = db.torrentFileDao().getById(file.id)
        assertNotNull(updatedFile)
        assertEquals(FileLifecycleStage.UPLOAD_QUEUED, updatedFile!!.stageEnum)
    }

    @Test
    fun alreadyVerifiedOrUploadingFile_neverRequeuesDuringReconciliation() = runBlocking {
        val (torrent, file) = seedCloudTorrentAndFile(stage = FileLifecycleStage.REMOTE_VERIFIED)
        val res = UploadCompletionDeduplicator.claimCompletionAndQueueAtomically(
            db = db,
            torrent = torrent,
            fileRowId = file.id,
            localFilePath = "/tmp/x.mkv",
            actualDiskBytes = file.sizeBytes,
            targetDriveId = "drv_tb",
            targetDriveLabel = "T: TeraBox",
            remotePath = "/Torrents/animu/x.mkv",
            shouldQueueUpload = true
        )
        assertTrue(res is CompletionClaimResult.AlreadyProcessed)
        assertEquals(0, db.transferDao().observeAll().first().size)
    }

    // -------------------------------------------------------------------------
    // 4. TERABOX SESSION VALIDITY (>10 MIN) & errno=31355 RECOVERY
    // -------------------------------------------------------------------------

    @Test
    fun sessionOlderThan10Minutes_rejectedEvenWhenLastChunkUpdatedRecently() {
        val nowMs = 1_700_000_000_000L
        val sessionCreated11MinAgo = nowMs - (11 * 60 * 1000L)
        val lastChunk5SecAgo = nowMs - 5_000L

        val cp = UploadCheckpointEntity(
            fileRowId = "$torrentId::1",
            driveId = "drv_tb",
            remotePath = "/Torrents/animu/ep1.mkv",
            workingHost = "https://www.terabox.com",
            uploadId = "uid_slow_123",
            blockListJson = "[\"aaa\",\"bbb\"]",
            totalSizeBytes = 8 * 1024 * 1024L,
            chunkSizeBytes = 4 * 1024 * 1024,
            nextPartSeq = 1,
            uploadedBytes = 4 * 1024 * 1024L,
            updatedAtMs = lastChunk5SecAgo // looks fresh!
        )

        // True creation time >10m ago MUST fail both reuse check and pre-MERGE_CREATE check
        assertFalse(
            TeraBoxCloudProvider.isUploadSessionReusable(
                cp = cp,
                driveId = "drv_tb",
                remotePath = "/Torrents/animu/ep1.mkv",
                fileSize = 8 * 1024 * 1024L,
                chunkSize = 4 * 1024 * 1024,
                nowMs = nowMs,
                maxAgeMs = TeraBoxSessionTracker.DEFAULT_MAX_SESSION_AGE_MS,
                sessionCreatedAtMs = sessionCreated11MinAgo
            )
        )
        assertFalse(
            TeraBoxSessionTracker.isSessionValidForMerge(
                sessionCreatedAtMs = sessionCreated11MinAgo,
                nowMs = nowMs,
                maxAgeMs = TeraBoxSessionTracker.DEFAULT_MAX_SESSION_AGE_MS
            )
        )

        // Fresh session created 2 minutes ago passes validation
        assertTrue(
            TeraBoxSessionTracker.isSessionValidForMerge(
                sessionCreatedAtMs = nowMs - (2 * 60 * 1000L),
                nowMs = nowMs,
                maxAgeMs = TeraBoxSessionTracker.DEFAULT_MAX_SESSION_AGE_MS
            )
        )
    }

    @Test
    fun precreateParser_handlesRapidUploadHitAndPartialMissingBlockList() {
        // Case A: return_type == 2 -> skip all chunk uploads (rapid hit, must still verify via /api/list)
        val rapidJson = JSONObject("""{"errno":0,"return_type":2,"uploadid":""}""")
        val rapid = TeraBoxSessionTracker.parsePrecreateSessionInfo(rapidJson, "https://www.terabox.com", totalChunks = 4)
        assertTrue(rapid.isRapidUploadHit)
        assertTrue(rapid.canSkipChunkUploads())
        assertTrue(rapid.missingBlockIndices.isEmpty())
        assertFalse(TeraBoxSessionTracker.shouldUploadChunk(0, rapid))
        assertFalse(TeraBoxSessionTracker.shouldUploadChunk(3, rapid))

        // Case B: block_list only asks for chunks [2, 3] -> preserve cached chunks [0, 1]!
        val partialJson = JSONObject("""{"errno":0,"return_type":1,"uploadid":"uid_new_99","block_list":[2,3]}""")
        val partial = TeraBoxSessionTracker.parsePrecreateSessionInfo(partialJson, "https://www.terabox.com", totalChunks = 4)
        assertFalse(partial.isRapidUploadHit)
        assertEquals(setOf(2, 3), partial.missingBlockIndices)
        assertFalse(TeraBoxSessionTracker.shouldUploadChunk(0, partial))
        assertFalse(TeraBoxSessionTracker.shouldUploadChunk(1, partial))
        assertTrue(TeraBoxSessionTracker.shouldUploadChunk(2, partial))
        assertTrue(TeraBoxSessionTracker.shouldUploadChunk(3, partial))

        // Case C: omitted block_list conservatively treats all chunks as missing
        val omittedJson = JSONObject("""{"errno":0,"return_type":1,"uploadid":"uid_new_100"}""")
        val omitted = TeraBoxSessionTracker.parsePrecreateSessionInfo(omittedJson, "https://www.terabox.com", totalChunks = 3)
        assertEquals(setOf(0, 1, 2), omitted.missingBlockIndices)
    }

    @Test
    fun mergeCreateValidation_detects31355AndRequiresListVerifyEvenOnErrno0() {
        val expired = TeraBoxCloudProvider.validateMergeCreateResponse(
            httpCode = 200,
            body = """{"errno":31355,"errmsg":"upload session invalid"}""",
            expectedSize = 5_000_000L
        )
        assertEquals(TeraBoxCloudProvider.Companion.MergeResponseVerdict.SESSION_EXPIRED_31355, expired.verdict)
        assertEquals(31355, expired.errno)

        // errno=0 returns OK_NEEDS_LIST_VERIFY (never trusted as final completion without /api/list)
        val ok = TeraBoxCloudProvider.validateMergeCreateResponse(
            httpCode = 200,
            body = """{"errno":0,"size":5000000,"path":"/Torrents/a.mkv"}""",
            expectedSize = 5_000_000L
        )
        assertEquals(TeraBoxCloudProvider.Companion.MergeResponseVerdict.OK_NEEDS_LIST_VERIFY, ok.verdict)

        // Existing path errno=-8 routes to conflict check (never creates duplicate)
        val exists = TeraBoxCloudProvider.validateMergeCreateResponse(
            httpCode = 200,
            body = """{"errno":-8}""",
            expectedSize = 5_000_000L
        )
        assertEquals(TeraBoxCloudProvider.Companion.MergeResponseVerdict.ALREADY_EXISTS_MINUS_8, exists.verdict)

        // Session tracker stores & evicts independently per (drive, path, uploadId)
        TeraBoxSessionTracker.recordSessionCreated("drv_tb", "/Torrents/a.mkv", "uid_1", 100_000L)
        assertEquals(100_000L, TeraBoxSessionTracker.getSessionCreatedAtMs("drv_tb", "/Torrents/a.mkv", "uid_1"))
        TeraBoxSessionTracker.removeSession("drv_tb", "/Torrents/a.mkv", "uid_1")
        assertNull(TeraBoxSessionTracker.getSessionCreatedAtMs("drv_tb", "/Torrents/a.mkv", "uid_1"))
    }
}
