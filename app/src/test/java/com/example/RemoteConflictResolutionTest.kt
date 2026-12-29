package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.AirMountDatabase
import com.example.data.DriveEntity
import com.example.data.DriveProtocol
import com.example.data.FileLifecycleStage
import com.example.data.LedgerFileStatus
import com.example.data.PreferencesRepository
import com.example.data.RemoteFile
import com.example.data.TorrentEntity
import com.example.data.TorrentFileEntity
import com.example.data.TorrentTaskLedgerEntity
import com.example.data.TransferEntity
import com.example.data.TransferStatus
import com.example.data.TransferType
import com.example.data.UploadCheckpointEntity
import com.example.protocol.ConflictResolutionResult
import com.example.protocol.RemoteConflictInfo
import com.example.protocol.RemoteConflictKind
import com.example.protocol.RemoteConflictOperations
import com.example.protocol.RemoteDeleteVerification
import com.example.protocol.TeraBoxCloudProvider
import com.example.workers.RemoteConflictCoordinator
import com.example.workers.UploadEnqueueRequest
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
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
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RemoteConflictResolutionTest {

    private lateinit var context: Context
    private lateinit var db: AirMountDatabase
    private lateinit var tempDir: File

    private val infoHash = "0123456789abcdef0123456789abcdef01234567"
    private val torrentId = "tor_1"
    private val fileIndex = 0
    private val fileRowId = "$torrentId::$fileIndex"
    private val transferId = "tor_tx_${infoHash}_$fileIndex"
    private val driveId = "terabox_1"
    private val remotePath = "/Galii/Shows/Episode01.mp4"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AirMountDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        tempDir = File(context.cacheDir, "conflict_test_${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        db.close()
        tempDir.deleteRecursively()
    }

    private fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }

    private suspend fun seedTask(
        content: ByteArray = ByteArray(1024) { (it % 127).toByte() },
        errorMessage: String = "",
        stage: FileLifecycleStage = FileLifecycleStage.REMOTE_CONFLICT,
        ledgerStatus: LedgerFileStatus = LedgerFileStatus.FAILED,
        withCheckpoint: Boolean = true,
        transferStatus: TransferStatus = TransferStatus.FAILED
    ): File {
        val localFile = File(tempDir, "Episode01.mp4").apply { writeBytes(content) }
        db.driveDao().upsert(
            DriveEntity(
                id = driveId,
                name = "TeraBox",
                protocol = DriveProtocol.TERABOX.name,
                driveLetter = "T",
                hostUrl = "https://www.terabox.com",
                basePath = "/Galii",
                isMounted = true
            )
        )
        db.torrentDao().upsert(
            TorrentEntity(
                id = torrentId,
                infoHash = infoHash,
                name = "Shows",
                magnetOrUri = "magnet:?xt=urn:btih:$infoHash",
                saveDir = tempDir.absolutePath,
                downloadToCloud = true,
                targetDriveId = driveId,
                targetCloudPath = "/Shows",
                totalBytes = content.size.toLong()
            )
        )
        db.torrentFileDao().upsertAll(
            listOf(
                TorrentFileEntity(
                    id = fileRowId,
                    torrentId = torrentId,
                    fileIndex = fileIndex,
                    fileName = "Episode01.mp4",
                    relativePath = "Episode01.mp4",
                    sizeBytes = content.size.toLong(),
                    downloadedBytes = content.size.toLong(),
                    uploadedBytes = 512L,
                    stage = stage.name,
                    remotePath = remotePath,
                    remoteConflict = stage == FileLifecycleStage.REMOTE_CONFLICT,
                    quarantined = stage == FileLifecycleStage.REMOTE_CONFLICT,
                    uploadFailures = if (stage == FileLifecycleStage.REMOTE_CONFLICT) 1 else 0
                )
            )
        )
        db.torrentTaskLedgerDao().upsertAll(
            listOf(
                TorrentTaskLedgerEntity(
                    id = "${infoHash}::$fileIndex",
                    infoHash = infoHash,
                    torrentName = "Shows",
                    fileIndex = fileIndex,
                    fileName = "Episode01.mp4",
                    relativePath = "Episode01.mp4",
                    sizeBytes = content.size.toLong(),
                    status = ledgerStatus.name,
                    remotePath = remotePath
                )
            )
        )
        db.transferDao().upsert(
            TransferEntity(
                id = transferId,
                fileName = "Episode01.mp4",
                type = TransferType.UPLOAD.name,
                status = transferStatus.name,
                sourceDriveId = "torrent_sandbox",
                sourceDriveLabel = "Torrent Sandbox",
                sourcePath = localFile.absolutePath,
                targetDriveId = driveId,
                targetDriveLabel = "T: TeraBox",
                targetPath = remotePath,
                totalBytes = content.size.toLong(),
                transferredBytes = 0L,
                errorMessage = errorMessage
            )
        )
        if (withCheckpoint) {
            db.uploadCheckpointDao().upsert(
                UploadCheckpointEntity(
                    fileRowId = fileRowId,
                    driveId = driveId,
                    remotePath = remotePath,
                    workingHost = "https://www.terabox.com",
                    uploadId = "up_session_1",
                    blockListJson = "[\"abc\"]",
                    totalSizeBytes = content.size.toLong(),
                    chunkSizeBytes = 4 * 1024 * 1024,
                    nextPartSeq = 0,
                    uploadedBytes = 512L
                )
            )
        }
        return localFile
    }

    private class FakeRemoteOps(
        var lookupResult: Pair<Int, RemoteFile?> = 0 to null,
        var deleteResult: RemoteDeleteVerification = RemoteDeleteVerification.ConfirmedDeleted,
        var deleteDelayMs: Long = 0L
    ) : RemoteConflictOperations {
        val lookupCalls = AtomicInteger(0)
        val deleteCalls = AtomicInteger(0)
        val invalidatedPaths = CopyOnWriteArrayList<String>()

        override suspend fun lookupRemoteFile(fullPath: String): Pair<Int, RemoteFile?> {
            lookupCalls.incrementAndGet()
            return lookupResult
        }

        override suspend fun deleteRemoteFileAndVerify(
            fullPath: String,
            maxPolls: Int,
            initialDelayMs: Long
        ): RemoteDeleteVerification {
            deleteCalls.incrementAndGet()
            if (deleteDelayMs > 0L) delay(deleteDelayMs)
            return deleteResult
        }

        override suspend fun invalidateCachesForFile(fullPath: String) {
            invalidatedPaths.add(fullPath)
        }

        override fun describeError(errno: Int): String = "TeraBox errno=$errno"
    }

    private fun buildCoordinator(
        ops: FakeRemoteOps,
        autoReplace: Boolean = true,
        enqueued: MutableList<UploadEnqueueRequest> = CopyOnWriteArrayList(),
        verifiedEvents: MutableList<Triple<String, String, Int>> = CopyOnWriteArrayList()
    ): RemoteConflictCoordinator = RemoteConflictCoordinator(
        db = db,
        operationsFactory = { ops },
        isAutoReplaceIncompleteEnabled = { autoReplace },
        enqueueUpload = { enqueued.add(it) },
        onTaskVerifiedExternally = { tid, hash, idx -> verifiedEvents.add(Triple(tid, hash, idx)) }
    )

    @Test
    fun classification_distinguishesIncompleteIdenticalDifferentAndUncertain() {
        val incomplete = RemoteConflictInfo.classify(
            remotePath = remotePath,
            localSize = 1000L,
            remoteSize = 400L
        )
        assertEquals(RemoteConflictKind.INCOMPLETE, incomplete.kind)
        assertTrue(incomplete.kind.isEligibleForAutoReplace)
        assertTrue(incomplete.canDeleteRemote)

        val identicalNoMd5 = RemoteConflictInfo.classify(
            remotePath = remotePath,
            localSize = 1000L,
            remoteSize = 1000L
        )
        assertEquals(RemoteConflictKind.IDENTICAL, identicalNoMd5.kind)
        assertFalse(identicalNoMd5.kind.isEligibleForAutoReplace)

        val identicalWithMd5 = RemoteConflictInfo.classify(
            remotePath = remotePath,
            localSize = 1000L,
            remoteSize = 1000L,
            localMd5 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            remoteMd5 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        )
        assertEquals(RemoteConflictKind.IDENTICAL, identicalWithMd5.kind)

        val larger = RemoteConflictInfo.classify(
            remotePath = remotePath,
            localSize = 1000L,
            remoteSize = 2000L
        )
        assertEquals(RemoteConflictKind.DIFFERENT, larger.kind)
        assertFalse(larger.kind.isEligibleForAutoReplace)

        val md5Mismatch = RemoteConflictInfo.classify(
            remotePath = remotePath,
            localSize = 1000L,
            remoteSize = 1000L,
            localMd5 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            remoteMd5 = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        )
        assertEquals(RemoteConflictKind.DIFFERENT, md5Mismatch.kind)
        assertFalse(md5Mismatch.kind.isEligibleForAutoReplace)

        val zeroByteAmbiguous = RemoteConflictInfo.classify(
            remotePath = remotePath,
            localSize = 1000L,
            remoteSize = 0L
        )
        assertEquals(RemoteConflictKind.UNCERTAIN, zeroByteAmbiguous.kind)
        assertFalse(zeroByteAmbiguous.kind.isEligibleForAutoReplace)

        val apiError = RemoteConflictInfo.classify(
            remotePath = remotePath,
            localSize = 1000L,
            remoteSize = -1L,
            remoteConfirmedPresent = false,
            metadataError = "timeout"
        )
        assertEquals(RemoteConflictKind.UNCERTAIN, apiError.kind)
        assertFalse(apiError.canDeleteRemote)

        // Structured marker round-trip survives Room persistence
        val encoded = incomplete.toErrorMessage()
        val parsed = RemoteConflictInfo.parseFromErrorMessage(encoded)
        assertNotNull(parsed)
        assertEquals(RemoteConflictKind.INCOMPLETE, parsed!!.kind)
        assertEquals(1000L, parsed.localSize)
        assertEquals(400L, parsed.remoteSize)
        assertEquals(remotePath, parsed.remotePath)

        // Legacy error string backwards compatibility
        val legacy = RemoteConflictInfo.parseFromErrorMessage(
            "Remote path conflict at $remotePath (local=1024B, remote=512B) — refusing to overwrite or rename",
            fallbackRemotePath = remotePath
        )
        assertNotNull(legacy)
        assertEquals(RemoteConflictKind.INCOMPLETE, legacy!!.kind)
        assertEquals(512L, legacy.remoteSize)
    }

    @Test
    fun replaceFile_verifiesDeletion_invalidatesCache_reusesTaskAndKeepsLocalFile() = runBlocking {
        val localFile = seedTask()
        val ops = FakeRemoteOps(
            lookupResult = 0 to RemoteFile("Episode01.mp4", remotePath, false, 300L, 0L, "video/mp4"),
            deleteResult = RemoteDeleteVerification.ConfirmedDeleted
        )
        val enqueued = CopyOnWriteArrayList<UploadEnqueueRequest>()
        val coordinator = buildCoordinator(ops, enqueued = enqueued)

        val result = coordinator.replaceConflictFile(transferId)
        assertTrue(result is ConflictResolutionResult.ReplacedAndQueued)
        assertEquals(1, ops.deleteCalls.get())
        assertTrue(ops.invalidatedPaths.size >= 2)
        assertEquals(1, enqueued.size)
        assertEquals(transferId, enqueued.first().transferId)

        // Existing rows reused — NO duplicates
        assertEquals(1, db.transferDao().observeAll().first().size)
        val updatedTransfer = db.transferDao().getById(transferId)!!
        assertEquals(TransferStatus.QUEUED.name, updatedTransfer.status)
        assertEquals(0L, updatedTransfer.transferredBytes)
        assertEquals("", updatedTransfer.errorMessage)

        val updatedFile = db.torrentFileDao().getById(fileRowId)!!
        assertEquals(FileLifecycleStage.DOWNLOAD_COMPLETE.name, updatedFile.stage)
        assertFalse(updatedFile.remoteConflict)
        assertFalse(updatedFile.quarantined)
        assertEquals(0L, updatedFile.uploadedBytes)

        assertNull(db.uploadCheckpointDao().getById(fileRowId))
        assertTrue("Local torrent file MUST be preserved", localFile.exists())
        assertEquals(1024L, localFile.length())
    }

    @Test
    fun deleteRemoteOnly_keepsLocalFileAndTaskForManualRetry() = runBlocking {
        val localFile = seedTask()
        val ops = FakeRemoteOps(
            lookupResult = 0 to RemoteFile("Episode01.mp4", remotePath, false, 800L, 0L, "video/mp4"),
            deleteResult = RemoteDeleteVerification.ConfirmedDeleted
        )
        val enqueued = CopyOnWriteArrayList<UploadEnqueueRequest>()
        val coordinator = buildCoordinator(ops, enqueued = enqueued)

        val result = coordinator.deleteRemoteOnly(transferId)
        assertTrue(result is ConflictResolutionResult.RemoteDeleted)
        assertEquals(1, ops.deleteCalls.get())
        assertTrue(ops.invalidatedPaths.contains(remotePath))
        assertEquals(0, enqueued.size) // Does NOT auto-restart upload

        val updatedTransfer = db.transferDao().getById(transferId)!!
        assertEquals(TransferStatus.FAILED.name, updatedTransfer.status)
        assertTrue(updatedTransfer.errorMessage.contains("Remote file deleted", ignoreCase = true))

        val updatedFile = db.torrentFileDao().getById(fileRowId)!!
        assertFalse(updatedFile.remoteConflict)
        assertFalse(updatedFile.quarantined)
        assertEquals(FileLifecycleStage.DOWNLOAD_COMPLETE.name, updatedFile.stage)
        assertNull(db.uploadCheckpointDao().getById(fileRowId))
        assertTrue("Local file MUST remain intact", localFile.exists())
    }

    @Test
    fun retryAndSkipVerify_exactSizeAsksUser_andSkipVerifiesWithoutDeletingLocal() = runBlocking {
        val bytes = ByteArray(1024) { (it % 97).toByte() }
        val localFile = seedTask(content = bytes)
        val ops = FakeRemoteOps(
            lookupResult = 0 to RemoteFile(
                name = "Episode01.mp4",
                path = remotePath,
                isDirectory = false,
                sizeBytes = bytes.size.toLong(),
                lastModifiedMs = 0L,
                mimeType = "video/mp4",
                md5 = md5Hex(bytes)
            )
        )
        val enqueued = CopyOnWriteArrayList<UploadEnqueueRequest>()
        val verified = CopyOnWriteArrayList<Triple<String, String, Int>>()
        val coordinator = buildCoordinator(ops, autoReplace = true, enqueued = enqueued, verifiedEvents = verified)

        // Confirmed Phase 1 rule: exact-size match NEVER auto-deletes and NEVER silently marks verified
        val retryRes = coordinator.retryWithFreshMetadata(transferId)
        assertTrue(retryRes is ConflictResolutionResult.ConflictDetected)
        assertEquals(RemoteConflictKind.IDENTICAL, (retryRes as ConflictResolutionResult.ConflictDetected).info.kind)
        assertEquals(0, ops.deleteCalls.get())
        assertEquals(0, enqueued.size)

        // User explicitly chooses Skip & Verify
        val skipRes = coordinator.skipAndVerifyExisting(transferId)
        assertTrue(skipRes is ConflictResolutionResult.SkippedAndVerified)
        assertEquals(1, verified.size)

        val fileRow = db.torrentFileDao().getById(fileRowId)!!
        assertTrue(fileRow.cloudUploaded)
        assertFalse("Local file MUST NOT be deleted during Skip & Verify", fileRow.localDeleted)
        assertEquals(FileLifecycleStage.LOCAL_DELETE_PENDING.name, fileRow.stage)
        assertTrue(localFile.exists())

        val ledgerRow = db.torrentTaskLedgerDao().getByHashAndIndex(infoHash, fileIndex)!!
        assertEquals(LedgerFileStatus.UPLOADED.name, ledgerRow.status)

        val txRow = db.transferDao().getById(transferId)!!
        assertEquals(TransferStatus.COMPLETED.name, txRow.status)
    }

    @Test
    fun retry_autoReplacesIncompleteWhenEnabled_andAsksUserWhenDisabled() = runBlocking {
        seedTask()
        val ops = FakeRemoteOps(
            lookupResult = 0 to RemoteFile("Episode01.mp4", remotePath, false, 250L, 0L, "video/mp4"),
            deleteResult = RemoteDeleteVerification.ConfirmedDeleted
        )
        val enqueuedOff = CopyOnWriteArrayList<UploadEnqueueRequest>()
        val coordOff = buildCoordinator(ops, autoReplace = false, enqueued = enqueuedOff)

        val resOff = coordOff.retryWithFreshMetadata(transferId)
        assertTrue(resOff is ConflictResolutionResult.ConflictDetected)
        assertEquals(RemoteConflictKind.INCOMPLETE, (resOff as ConflictResolutionResult.ConflictDetected).info.kind)
        assertEquals(0, ops.deleteCalls.get())
        assertEquals(0, enqueuedOff.size)

        val enqueuedOn = CopyOnWriteArrayList<UploadEnqueueRequest>()
        val coordOn = buildCoordinator(ops, autoReplace = true, enqueued = enqueuedOn)

        val resOn = coordOn.retryWithFreshMetadata(transferId)
        assertTrue(resOn is ConflictResolutionResult.ReplacedAndQueued)
        assertEquals(1, ops.deleteCalls.get())
        assertEquals(1, enqueuedOn.size)
        assertEquals(transferId, enqueuedOn.first().transferId)
    }

    @Test
    fun deleteFailureAndUncertainAsyncVerification_neverResetTaskOrCheckpoint() = runBlocking {
        val localFile = seedTask()

        // Case 1: delete returned StillPresent (async=2 verification timeout)
        val opsStillPresent = FakeRemoteOps(
            lookupResult = 0 to RemoteFile("Episode01.mp4", remotePath, false, 250L, 0L, "video/mp4"),
            deleteResult = RemoteDeleteVerification.StillPresent
        )
        val enqueued = CopyOnWriteArrayList<UploadEnqueueRequest>()
        val coord1 = buildCoordinator(opsStillPresent, enqueued = enqueued)
        val res1 = coord1.replaceConflictFile(transferId)
        assertTrue(res1 is ConflictResolutionResult.Error)
        assertEquals(0, enqueued.size)
        assertNotNull("Checkpoint MUST be preserved on uncertain delete", db.uploadCheckpointDao().getById(fileRowId))
        assertEquals(TransferStatus.FAILED.name, db.transferDao().getById(transferId)!!.status)
        assertTrue(localFile.exists())

        // Case 2: auth error (-6) during delete
        val opsAuthFail = FakeRemoteOps(
            lookupResult = 0 to RemoteFile("Episode01.mp4", remotePath, false, 250L, 0L, "video/mp4"),
            deleteResult = RemoteDeleteVerification.Failed(errno = -6, message = "Auth rejected", isAuthError = true)
        )
        val coord2 = buildCoordinator(opsAuthFail, enqueued = enqueued)
        val res2 = coord2.replaceConflictFile(transferId)
        assertTrue(res2 is ConflictResolutionResult.Error)
        assertTrue((res2 as ConflictResolutionResult.Error).isAuthError)
        assertEquals(0, enqueued.size)
        assertNotNull("Checkpoint MUST be preserved on auth failure", db.uploadCheckpointDao().getById(fileRowId))
        assertTrue(localFile.exists())
    }

    @Test
    fun concurrentDoubleTap_blockedByPerTaskMutex_issuesSingleDelete() = runBlocking {
        seedTask()
        val ops = FakeRemoteOps(
            lookupResult = 0 to RemoteFile("Episode01.mp4", remotePath, false, 300L, 0L, "video/mp4"),
            deleteResult = RemoteDeleteVerification.ConfirmedDeleted,
            deleteDelayMs = 150L
        )
        val enqueued = CopyOnWriteArrayList<UploadEnqueueRequest>()
        val coordinator = buildCoordinator(ops, enqueued = enqueued)

        val firstJob = async { coordinator.replaceConflictFile(transferId) }
        delay(30L)
        val secondJob = async { coordinator.deleteRemoteOnly(transferId) }

        val firstRes = firstJob.await()
        val secondRes = secondJob.await()

        assertTrue(firstRes is ConflictResolutionResult.ReplacedAndQueued)
        assertTrue(secondRes is ConflictResolutionResult.Error)
        assertEquals("Only ONE delete call may execute concurrently", 1, ops.deleteCalls.get())
        assertEquals(1, enqueued.size)
    }

    @Test
    fun expiredLeaseRecovery_reclaimsStaleLockWithoutDuplicateRows_andProtectsUploadedLedger() = runBlocking {
        seedTask(ledgerStatus = LedgerFileStatus.UPLOADED)
        // Simulate process crash holding an expired lease
        val now = System.currentTimeMillis()
        db.transferDao().claimLockWithFence(
            id = transferId,
            owner = "crashed_worker",
            nowMs = now - 600_000L,
            leaseDurationMs = 60_000L
        )
        val ops = FakeRemoteOps(lookupResult = 0 to null)
        val enqueued = CopyOnWriteArrayList<UploadEnqueueRequest>()
        val coordinator = buildCoordinator(ops, enqueued = enqueued)

        val retryRes = coordinator.retryWithFreshMetadata(transferId)
        assertTrue(retryRes is ConflictResolutionResult.RetryQueued)
        assertEquals(1, db.transferDao().observeAll().first().size)
        assertEquals(
            "Ledger row already marked UPLOADED must NEVER be downgraded",
            LedgerFileStatus.UPLOADED.name,
            db.torrentTaskLedgerDao().getByHashAndIndex(infoHash, fileIndex)!!.status
        )
        assertEquals(1, enqueued.size)
    }

    @Test
    fun autoReplacePreference_defaultsOnAndPersistsToggle() = runBlocking {
        val repo = PreferencesRepository(context)
        assertTrue("Confirmed Phase 1 default must be ON", repo.preferences.first().autoReplaceIncompleteUploads)
        repo.setAutoReplaceIncompleteUploads(false)
        assertFalse(repo.preferences.first().autoReplaceIncompleteUploads)
        repo.setAutoReplaceIncompleteUploads(true)
        assertTrue(repo.preferences.first().autoReplaceIncompleteUploads)
    }

    @Test
    fun teraBoxProvider_invalidateCachesClearsWithoutCrash_andDoesNotCrashOnBlankAuth() = runBlocking {
        val drive = DriveEntity(
            id = driveId,
            name = "TeraBox",
            protocol = DriveProtocol.TERABOX.name,
            driveLetter = "T",
            hostUrl = "https://www.terabox.com",
            basePath = "/Galii",
            isMounted = true
        )
        val provider = TeraBoxCloudProvider(drive, "")
        provider.invalidateCachesForFile("/Galii/Shows/Episode01.mp4")
        val delRes = provider.deleteRemoteFileAndVerify("/Galii/Shows/Episode01.mp4")
        assertTrue(delRes is RemoteDeleteVerification.Failed)
        assertTrue((delRes as RemoteDeleteVerification.Failed).isAuthError)
    }
}
