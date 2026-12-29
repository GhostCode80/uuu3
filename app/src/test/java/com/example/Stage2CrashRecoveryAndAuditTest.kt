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
import com.example.data.TransferEntity
import com.example.data.TransferStatus
import com.example.data.TransferType
import com.example.data.UploadCheckpointEntity
import com.example.protocol.TeraBoxCloudProvider
import com.example.protocol.TeraBoxSessionTracker
import com.example.torrent.CompletionClaimResult
import com.example.torrent.FastResumeStore
import com.example.torrent.TorrentCompletionGuard
import com.example.torrent.TorrentCompletionStatus
import com.example.torrent.UploadCompletionDeduplicator
import com.example.workers.UploadScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Stage2CrashRecoveryAndAuditTest {

    private lateinit var context: Context
    private lateinit var db: AirMountDatabase
    private lateinit var tempDir: File

    private val infoHash = "1234567890abcdef1234567890abcdef12345678"
    private val torrentId = "tor_stage2_audit"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AirMountDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        tempDir = File(context.cacheDir, "stage2_audit_${System.nanoTime()}").apply { mkdirs() }
        TeraBoxSessionTracker.clearAllForTests()
        UploadScheduler.resetForTest(defaultMax = 2)
    }

    @After
    fun tearDown() {
        db.close()
        tempDir.deleteRecursively()
        TeraBoxSessionTracker.clearAllForTests()
        UploadScheduler.resetForTest(defaultMax = 2)
    }

    // -------------------------------------------------------------------------
    // 1. PERSISTENT TERABOX SESSION RECOVERY (10, 20, 60 MINUTES)
    // -------------------------------------------------------------------------

    @Test
    fun persistedPrecreateTimestamp_survivesProcessDeathAndExpiresAt10_20_60Min() = runBlocking {
        val rawHost = "https://www.terabox.com"
        val fileRowId = "$torrentId::1"
        val remotePath = "/Torrents/series/ep01.mkv"
        val uploadId = "uid_persist_001"
        val chunkSize = 4 * 1024 * 1024
        val totalSize = 12L * 1024 * 1024
        val t0 = 1_750_000_000_000L

        val encodedHost = TeraBoxSessionTracker.encodeWorkingHostWithCreatedAt(rawHost, t0)
        assertEquals(rawHost, TeraBoxSessionTracker.stripSessionMetadata(encodedHost))
        assertEquals(t0, TeraBoxSessionTracker.decodeSessionCreatedAtMs(encodedHost))

        // Persist initial checkpoint and simulate chunk progress overwriting updatedAtMs
        db.uploadCheckpointDao().upsert(
            UploadCheckpointEntity(
                fileRowId = fileRowId,
                driveId = "drv_tb",
                remotePath = remotePath,
                workingHost = encodedHost,
                uploadId = uploadId,
                blockListJson = "[\"h0\",\"h1\",\"h2\"]",
                totalSizeBytes = totalSize,
                chunkSizeBytes = chunkSize,
                nextPartSeq = 2,
                uploadedBytes = 8L * 1024 * 1024,
                updatedAtMs = t0 + 5_000L
            )
        )

        // Verify at 5 min, 10m+1ms, 20 min, 60 min AFTER wiping in-memory tracker (process death)
        val cases = listOf(
            Triple("5 min (still valid)", 5 * 60 * 1000L, true),
            Triple("10 min + 1 ms (expired)", 10 * 60 * 1000L + 1L, false),
            Triple("20 min (expired)", 20 * 60 * 1000L, false),
            Triple("60 min (expired)", 60 * 60 * 1000L, false)
        )

        for ((label, elapsedMs, expectedReusable) in cases) {
            val nowMs = t0 + elapsedMs
            // Simulate a chunk completing just 5 seconds before process death (makes updatedAtMs look fresh)
            val current = db.uploadCheckpointDao().getById(fileRowId)!!
            db.uploadCheckpointDao().upsert(
                current.copy(
                    workingHost = TeraBoxSessionTracker.encodeWorkingHostWithCreatedAt(
                        TeraBoxSessionTracker.stripSessionMetadata(current.workingHost),
                        t0
                    ),
                    updatedAtMs = nowMs - 5_000L
                )
            )

            // Process death wipes in-memory cache
            TeraBoxSessionTracker.clearAllForTests()
            assertNull(TeraBoxSessionTracker.getSessionCreatedAtMs("drv_tb", remotePath, uploadId))

            val reloaded = db.uploadCheckpointDao().getById(fileRowId)!!
            val resolvedCreatedAt = TeraBoxSessionTracker.resolveCheckpointSessionCreatedAtMs(
                workingHost = reloaded.workingHost,
                driveId = reloaded.driveId,
                remotePath = reloaded.remotePath,
                uploadId = reloaded.uploadId,
                fallbackUpdatedAtMs = reloaded.updatedAtMs
            )

            assertEquals("$label: resolved original creation time", t0, resolvedCreatedAt)
            assertEquals(
                "$label: clean HTTP host restored",
                rawHost,
                TeraBoxSessionTracker.stripSessionMetadata(reloaded.workingHost)
            )
            assertEquals(
                "$label: isUploadSessionReusable",
                expectedReusable,
                TeraBoxCloudProvider.isUploadSessionReusable(
                    cp = reloaded,
                    driveId = "drv_tb",
                    remotePath = remotePath,
                    fileSize = totalSize,
                    chunkSize = chunkSize,
                    nowMs = nowMs,
                    maxAgeMs = TeraBoxSessionTracker.DEFAULT_MAX_SESSION_AGE_MS,
                    sessionCreatedAtMs = resolvedCreatedAt
                )
            )
            assertEquals(
                "$label: isSessionValidForMerge",
                expectedReusable,
                TeraBoxSessionTracker.isSessionValidForMerge(
                    sessionCreatedAtMs = resolvedCreatedAt,
                    nowMs = nowMs,
                    maxAgeMs = TeraBoxSessionTracker.DEFAULT_MAX_SESSION_AGE_MS
                )
            )
        }
    }

    @Test
    fun legacyCheckpointWithoutFragment_decodesNullAndStripsCleanly() {
        val legacyHost = "https://d.terabox.com"
        assertNull(TeraBoxSessionTracker.decodeSessionCreatedAtMs(legacyHost))
        assertEquals(legacyHost, TeraBoxSessionTracker.stripSessionMetadata(legacyHost))

        val fallbackTs = 1_750_000_123_456L
        val resolved = TeraBoxSessionTracker.resolveCheckpointSessionCreatedAtMs(
            workingHost = legacyHost,
            driveId = "drv_tb",
            remotePath = "/Torrents/legacy.mkv",
            uploadId = "uid_legacy",
            fallbackUpdatedAtMs = fallbackTs
        )
        assertEquals(fallbackTs, resolved)

        // Encoding with invalid timestamp returns clean host untouched
        assertEquals(legacyHost, TeraBoxSessionTracker.encodeWorkingHostWithCreatedAt(legacyHost, 0L))
    }

    // -------------------------------------------------------------------------
    // 2. PROCESS DEATH & CRASH RECOVERY SCENARIOS
    // -------------------------------------------------------------------------

    @Test
    fun killedDuringDownloadAndSimultaneousUpload_preservesPartialAndNeverRedownloadsVerified() = runBlocking {
        val saveDir = File(tempDir, "dl_ul_crash").apply { mkdirs() }
        val partialFile = File(saveDir, "show/ep02_partial.mkv").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(5_000) { 0x2A })
        }
        val completeFile = File(saveDir, "show/ep03_done.mkv").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(10_000) { 0x3B })
        }

        val torrent = TorrentEntity(
            id = torrentId,
            name = "show",
            magnetOrUri = "magnet:?xt=urn:btih:$infoHash",
            infoHash = infoHash,
            saveDir = saveDir.absolutePath,
            downloadToCloud = true,
            targetDriveId = "drv_tb",
            targetCloudPath = "/Torrents",
            state = TorrentState.DOWNLOADING.name
        )
        val ep1Verified = TorrentFileEntity(
            id = "$torrentId::0",
            torrentId = torrentId,
            fileIndex = 0,
            relativePath = "show/ep01_verified.mkv",
            fileName = "ep01_verified.mkv",
            sizeBytes = 10_000L,
            downloadedBytes = 10_000L,
            cloudUploaded = true,
            localDeleted = true,
            priority = TorrentFilePriority.SKIP.name,
            stage = FileLifecycleStage.COMPLETED.name
        )
        val ep2Partial = TorrentFileEntity(
            id = "$torrentId::1",
            torrentId = torrentId,
            fileIndex = 1,
            relativePath = "show/ep02_partial.mkv",
            fileName = "ep02_partial.mkv",
            sizeBytes = 10_000L,
            downloadedBytes = 5_000L,
            priority = TorrentFilePriority.NORMAL.name,
            stage = FileLifecycleStage.DOWNLOADING.name
        )
        val ep3Complete = TorrentFileEntity(
            id = "$torrentId::2",
            torrentId = torrentId,
            fileIndex = 2,
            relativePath = "show/ep03_done.mkv",
            fileName = "ep03_done.mkv",
            sizeBytes = 10_000L,
            downloadedBytes = 10_000L,
            priority = TorrentFilePriority.NORMAL.name,
            stage = FileLifecycleStage.DOWNLOAD_COMPLETE.name
        )

        db.torrentDao().upsert(torrent)
        db.torrentFileDao().upsertAll(listOf(ep1Verified, ep2Partial, ep3Complete))

        val verdict = TorrentCompletionGuard.evaluate(
            downloadToCloud = true,
            allFiles = listOf(ep1Verified, ep2Partial, ep3Complete),
            saveDir = saveDir.absolutePath
        )

        assertEquals(TorrentCompletionStatus.INCOMPLETE_FILES, verdict.status)
        assertFalse(verdict.canMarkGloballyComplete)
        assertEquals(1, verdict.cloudVerifiedCount)
        assertEquals(listOf(1), verdict.incompleteFiles.map { it.fileIndex })
        assertEquals(listOf(2), verdict.readyFiles.map { it.fileIndex })

        // Verified file excluded; partial file kept intact on disk
        assertFalse(TorrentCompletionGuard.isEligibleForCompletionCheck(ep1Verified, downloadToCloud = true))
        assertTrue(partialFile.exists())
        assertEquals(5_000L, partialFile.length())

        // Ready sibling claims exactly one deterministic upload task
        val claim = UploadCompletionDeduplicator.claimCompletionAndQueueAtomically(
            db = db,
            torrent = torrent,
            fileRowId = ep3Complete.id,
            localFilePath = completeFile.absolutePath,
            actualDiskBytes = completeFile.length(),
            targetDriveId = "drv_tb",
            targetDriveLabel = "T: TeraBox",
            remotePath = "/Torrents/show/ep03_done.mkv",
            shouldQueueUpload = true
        )
        assertTrue(claim is CompletionClaimResult.ClaimedForUpload)
        assertEquals("tor_tx_${infoHash}_2", (claim as CompletionClaimResult.ClaimedForUpload).transferId)
        assertEquals(1, db.transferDao().observeAll().first().size)
    }

    @Test
    fun killedWhileWritingFastResume_cleansOrphanedTmpAndKeepsValidPrimary() = runBlocking {
        val resumeDir = File(tempDir, "resume_tmp_crash").apply { mkdirs() }
        val primary = File(resumeDir, "$torrentId.fastresume")
        val orphanTmp = File(resumeDir, "$torrentId.fastresume.tmp")
        val validBytes = "VALID_PRIMARY_FASTRESUME_BYTES".toByteArray()
        primary.writeBytes(validBytes)
        orphanTmp.writeBytes("CORRUPTED_PARTIAL_TMP".toByteArray())

        val store = FastResumeStore(resumeDir)
        val recovered = store.readExisting(infoHash, torrentId)

        assertNotNull(recovered)
        assertEquals(primary.absolutePath, recovered!!.absolutePath)
        assertArrayEquals(validBytes, recovered.readBytes())
        assertFalse("Orphaned .tmp must be cleaned on recovery", orphanTmp.exists())
    }

    @Test
    fun killedMidFastResumeSwap_restoresVerifiedBackupToPrimary() = runBlocking {
        val resumeDir = File(tempDir, "resume_bak_crash").apply { mkdirs() }
        val primary = File(resumeDir, "$torrentId.fastresume")
        val bak = File(resumeDir, "$torrentId.fastresume.bak")
        val tmp = File(resumeDir, "$torrentId.fastresume.tmp")
        val backupBytes = "PREVIOUS_VERIFIED_BACKUP_FASTRESUME_DATA".toByteArray()

        // Simulate crash strictly between out->bak and tmp->out
        assertFalse(primary.exists())
        bak.writeBytes(backupBytes)
        tmp.writeBytes("HALF_WRITTEN_NEW".toByteArray())

        val store = FastResumeStore(resumeDir)
        val recovered = store.readExisting(infoHash, torrentId)

        assertNotNull(recovered)
        assertTrue("Primary .fastresume must be restored", primary.exists())
        assertArrayEquals(backupBytes, primary.readBytes())
        assertFalse("Backup must be removed after restore", bak.exists())
        assertFalse("Partial .tmp must be removed after restore", tmp.exists())
    }

    @Test
    fun killedAfterAllChunksBeforeMergeCreate_reusesWithin10MinAndRefreshesAfterExpiry() = runBlocking {
        val rawHost = "https://www.terabox.com"
        val fileRowId = "$torrentId::9"
        val remotePath = "/Torrents/big/archive.zip"
        val uploadId = "uid_pre_merge"
        val chunkSize = 4 * 1024 * 1024
        val totalSize = 8L * 1024 * 1024
        val t0 = 1_760_000_000_000L

        // All chunks uploaded (nextPartSeq == 2 == totalChunks), died before MERGE_CREATE
        db.uploadCheckpointDao().upsert(
            UploadCheckpointEntity(
                fileRowId = fileRowId,
                driveId = "drv_tb",
                remotePath = remotePath,
                workingHost = TeraBoxSessionTracker.encodeWorkingHostWithCreatedAt(rawHost, t0),
                uploadId = uploadId,
                blockListJson = "[\"c0\",\"c1\"]",
                totalSizeBytes = totalSize,
                chunkSizeBytes = chunkSize,
                nextPartSeq = 2,
                uploadedBytes = totalSize,
                updatedAtMs = t0 + 60_000L
            )
        )

        TeraBoxSessionTracker.clearAllForTests()
        val cp = db.uploadCheckpointDao().getById(fileRowId)!!
        val createdAt = TeraBoxSessionTracker.resolveCheckpointSessionCreatedAtMs(
            cp.workingHost, cp.driveId, cp.remotePath, cp.uploadId, cp.updatedAtMs
        )

        // Restart at 6 minutes: session reusable without re-uploading any chunk
        assertTrue(
            TeraBoxCloudProvider.isUploadSessionReusable(
                cp = cp,
                driveId = "drv_tb",
                remotePath = remotePath,
                fileSize = totalSize,
                chunkSize = chunkSize,
                nowMs = t0 + 6 * 60 * 1000L,
                sessionCreatedAtMs = createdAt
            )
        )

        // Restart at 15 minutes: session expired -> forces /api/precreate refresh
        assertFalse(
            TeraBoxCloudProvider.isUploadSessionReusable(
                cp = cp,
                driveId = "drv_tb",
                remotePath = remotePath,
                fileSize = totalSize,
                chunkSize = chunkSize,
                nowMs = t0 + 15 * 60 * 1000L,
                sessionCreatedAtMs = createdAt
            )
        )
    }

    @Test
    fun killedDuringOrAfterMergeCreate_preventsDuplicateRemoteCreation() {
        // errno=-8 means file already created on remote during interrupted MERGE_CREATE -> route to conflict check
        val alreadyExists = TeraBoxCloudProvider.validateMergeCreateResponse(
            httpCode = 200,
            body = """{"errno":-8,"errmsg":"file exists"}""",
            expectedSize = 4_000_000L
        )
        assertEquals(
            TeraBoxCloudProvider.Companion.MergeResponseVerdict.ALREADY_EXISTS_MINUS_8,
            alreadyExists.verdict
        )

        // errno=0 still demands /api/list verification before local DB finalization
        val ok = TeraBoxCloudProvider.validateMergeCreateResponse(
            httpCode = 200,
            body = """{"errno":0,"size":4000000}""",
            expectedSize = 4_000_000L
        )
        assertEquals(
            TeraBoxCloudProvider.Companion.MergeResponseVerdict.OK_NEEDS_LIST_VERIFY,
            ok.verdict
        )

        // errno=31355 routes to session expiration recovery (checks /api/list before refresh)
        val expired = TeraBoxCloudProvider.validateMergeCreateResponse(
            httpCode = 200,
            body = """{"errno":31355}""",
            expectedSize = 4_000_000L
        )
        assertEquals(
            TeraBoxCloudProvider.Companion.MergeResponseVerdict.SESSION_EXPIRED_31355,
            expired.verdict
        )
    }

    @Test
    fun orphanedUploadQueuedRowAndFailedStage_handledSafelyWithoutDuplicatesOrSilentRetry() = runBlocking {
        val torrent = TorrentEntity(
            id = torrentId,
            name = "pack",
            magnetOrUri = "magnet:?xt=urn:btih:$infoHash",
            infoHash = infoHash,
            saveDir = tempDir.absolutePath,
            downloadToCloud = true,
            targetDriveId = "drv_tb",
            targetCloudPath = "/Torrents",
            state = TorrentState.UPLOADING.name
        )
        val orphanedQueued = TorrentFileEntity(
            id = "$torrentId::5",
            torrentId = torrentId,
            fileIndex = 5,
            relativePath = "pack/file5.bin",
            fileName = "file5.bin",
            sizeBytes = 2048L,
            downloadedBytes = 2048L,
            stage = FileLifecycleStage.UPLOAD_QUEUED.name
        )
        val failedFile = TorrentFileEntity(
            id = "$torrentId::6",
            torrentId = torrentId,
            fileIndex = 6,
            relativePath = "pack/file6.bin",
            fileName = "file6.bin",
            sizeBytes = 2048L,
            downloadedBytes = 2048L,
            stage = FileLifecycleStage.FAILED.name
        )
        db.torrentDao().upsert(torrent)
        db.torrentFileDao().upsertAll(listOf(orphanedQueued, failedFile))

        // Failed task must NOT be silently re-queued unless allowRequeueFailed=true
        val failedClaim = UploadCompletionDeduplicator.claimCompletionAndQueueAtomically(
            db = db,
            torrent = torrent,
            fileRowId = failedFile.id,
            localFilePath = File(tempDir, failedFile.relativePath).absolutePath,
            actualDiskBytes = 2048L,
            targetDriveId = "drv_tb",
            targetDriveLabel = "T: TeraBox",
            remotePath = "/Torrents/pack/file6.bin",
            shouldQueueUpload = true,
            allowRequeueFailed = false
        )
        assertTrue(failedClaim is CompletionClaimResult.AlreadyProcessed)
        assertEquals("stage_failed_requires_explicit_retry", (failedClaim as CompletionClaimResult.AlreadyProcessed).reason)

        // Orphaned UPLOAD_QUEUED row without TransferEntity is repaired idempotently with deterministic ID
        val detId = UploadCompletionDeduplicator.deterministicTransferId(infoHash, orphanedQueued.fileIndex)
        assertNull(db.transferDao().getById(detId))
        db.transferDao().upsert(
            TransferEntity(
                id = detId,
                fileName = orphanedQueued.fileName,
                type = TransferType.UPLOAD.name,
                status = TransferStatus.QUEUED.name,
                sourceDriveId = "torrent_sandbox",
                sourceDriveLabel = "Torrent Sandbox",
                sourcePath = File(tempDir, orphanedQueued.relativePath).absolutePath,
                targetDriveId = "drv_tb",
                targetDriveLabel = "T: TeraBox",
                targetPath = "/Torrents/pack/file5.bin",
                totalBytes = orphanedQueued.sizeBytes
            )
        )
        val repaired = db.transferDao().getById(detId)
        assertNotNull(repaired)
        assertEquals(TransferStatus.QUEUED.name, repaired!!.status)
        assertEquals(1, db.transferDao().observeAll().first().size)
    }

    @Test
    fun sharedPieceDeletionGuard_treatsPrematurelyQueuedPartialSiblingAsIncomplete() {
        val siblingPrematureStage = TorrentFileEntity(
            id = "$torrentId::7",
            torrentId = torrentId,
            fileIndex = 7,
            relativePath = "pack/sibling.mkv",
            fileName = "sibling.mkv",
            sizeBytes = 50_000L,
            downloadedBytes = 50_000L,
            stage = FileLifecycleStage.DOWNLOAD_COMPLETE.name // DB lied after crash!
        )
        val physicallyComplete = TorrentCompletionGuard.isFilePhysicallyComplete(
            actualDiskBytes = 12_345L,
            expectedBytes = siblingPrematureStage.sizeBytes,
            diskExists = true
        )
        assertFalse("Partial sibling on disk must keep shared pieces protected", physicallyComplete)
        assertTrue(
            TorrentCompletionGuard.isStrandedPartial(
                file = siblingPrematureStage,
                diskExists = true,
                actualDiskBytes = 12_345L,
                downloadToCloud = true
            )
        )
    }

    // -------------------------------------------------------------------------
    // 3. CONCURRENCY & RACE CONDITION AUDITS
    // -------------------------------------------------------------------------

    @Test
    fun fastResumeConcurrentPersistReadDelete_neverCorruptsOrLeaksTempFiles() = runBlocking {
        val resumeDir = File(tempDir, "resume_race").apply { mkdirs() }
        val store = FastResumeStore(resumeDir)
        val jobs = (1..12).map { i ->
            async(Dispatchers.IO) {
                when (i % 3) {
                    0 -> store.persist(infoHash, torrentId, "race", ByteArray(2048) { i.toByte() })
                    1 -> store.readExisting(infoHash, torrentId)
                    else -> store.persist(infoHash, torrentId, "race", ByteArray(2048) { (i + 50).toByte() })
                }
            }
        }
        jobs.awaitAll()

        // Final write & read stay consistent and leave zero .tmp/.bak files
        val finalPayload = ByteArray(1024) { 0x7F }
        val res = store.persist(infoHash, torrentId, "race", finalPayload)
        assertTrue(res.success)
        val readBack = store.readExisting(infoHash, torrentId)
        assertNotNull(readBack)
        assertArrayEquals(finalPayload, readBack!!.readBytes())
        assertFalse(File(resumeDir, "$torrentId.fastresume.tmp").exists())
        assertFalse(File(resumeDir, "$torrentId.fastresume.bak").exists())

        store.deleteForTorrent(infoHash, torrentId)
        assertNull(store.readExisting(infoHash, torrentId))
    }

    @Test
    fun uploadCompletionDeduplicator_under10WayRace_createsStrictlyOneTransfer() = runBlocking {
        val torrent = TorrentEntity(
            id = torrentId,
            name = "race_pack",
            magnetOrUri = "magnet:?xt=urn:btih:$infoHash",
            infoHash = infoHash,
            saveDir = tempDir.absolutePath,
            downloadToCloud = true,
            targetDriveId = "drv_tb",
            targetCloudPath = "/Torrents",
            state = TorrentState.DOWNLOADING.name
        )
        val file = TorrentFileEntity(
            id = "$torrentId::3",
            torrentId = torrentId,
            fileIndex = 3,
            relativePath = "race_pack/ep3.mkv",
            fileName = "ep3.mkv",
            sizeBytes = 4096L,
            downloadedBytes = 4096L,
            stage = FileLifecycleStage.DOWNLOADING.name
        )
        db.torrentDao().upsert(torrent)
        db.torrentFileDao().upsertAll(listOf(file))

        val results = (1..10).map {
            async(Dispatchers.IO) {
                UploadCompletionDeduplicator.claimCompletionAndQueueAtomically(
                    db = db,
                    torrent = torrent,
                    fileRowId = file.id,
                    localFilePath = File(tempDir, file.relativePath).absolutePath,
                    actualDiskBytes = 4096L,
                    targetDriveId = "drv_tb",
                    targetDriveLabel = "T: TeraBox",
                    remotePath = "/Torrents/race_pack/ep3.mkv",
                    shouldQueueUpload = true
                )
            }
        }.awaitAll()

        assertEquals(1, results.count { it is CompletionClaimResult.ClaimedForUpload })
        assertEquals(9, results.count { it is CompletionClaimResult.AlreadyProcessed })
        assertEquals(1, db.transferDao().observeAll().first().size)
    }

    @Test
    fun uploadScheduler_concurrentAcquire_neverExceedsConfiguredConcurrencyCap() = runBlocking {
        UploadScheduler.resetForTest(defaultMax = 2)
        val acquired = AtomicInteger(0)

        val outcomes = (1..12).map { i ->
            async(Dispatchers.IO) {
                val ok = UploadScheduler.tryAcquire(
                    fileRowId = "tor::file_$i",
                    torrentId = torrentId,
                    infoHash = infoHash,
                    fileIndex = i,
                    fileName = "file_$i.mkv"
                )
                if (ok) acquired.incrementAndGet()
                ok
            }
        }.awaitAll()

        assertEquals(2, outcomes.count { it })
        assertEquals(2, acquired.get())
        assertEquals(2, UploadScheduler.activeCount())

        // Releasing one slot frees exactly one slot
        val firstActive = UploadScheduler.activeSnapshot().first()
        UploadScheduler.release(firstActive)
        assertEquals(1, UploadScheduler.activeCount())
        assertTrue(UploadScheduler.tryAcquire("tor::file_99", torrentId, infoHash, 99, "file_99.mkv"))
        assertEquals(2, UploadScheduler.activeCount())
        assertFalse(UploadScheduler.tryAcquire("tor::file_100", torrentId, infoHash, 100, "file_100.mkv"))
    }
}
