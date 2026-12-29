package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.AirMountDatabase
import com.example.data.AppPreferences
import com.example.data.DriveEntity
import com.example.data.DriveProtocol
import com.example.data.FileLifecycleStage
import com.example.data.LedgerFileStatus
import com.example.data.PreferencesRepository
import com.example.data.RemoteFile
import com.example.data.TorrentEntity
import com.example.data.TorrentFileEntity
import com.example.data.TorrentState
import com.example.data.TorrentTaskLedgerEntity
import com.example.data.TransferEntity
import com.example.data.TransferStatus
import com.example.data.TransferType
import com.example.data.UploadCheckpointEntity
import com.example.diagnostics.AppEventLogger
import com.example.protocol.ConflictResolutionResult
import com.example.protocol.IdenticalResolveTrigger
import com.example.protocol.IdenticalSourceType
import com.example.protocol.RemoteConflictInfo
import com.example.protocol.RemoteConflictKind
import com.example.protocol.RemoteConflictOperations
import com.example.protocol.RemoteDeleteVerification
import com.example.protocol.RemoteVerificationState
import com.example.protocol.SandboxCleanupOutcome
import com.example.workers.RemoteConflictCoordinator
import com.example.workers.TorrentFileUploadWorker
import com.example.workers.UploadEnqueueRequest
import com.example.workers.UploadScheduler
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AutoVerifyIdenticalRemoteTest {

    private lateinit var context: Context
    private lateinit var db: AirMountDatabase
    private lateinit var tempDir: File

    private val driveId = "terabox_test"
    private val infoHashA = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    private val infoHashB = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
    private val infoHashDl = "dddddddddddddddddddddddddddddddddddddddd"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AirMountDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        tempDir = File(context.cacheDir, "auto_verify_test_${System.nanoTime()}").apply { mkdirs() }
        UploadScheduler.resetForTest()
    }

    @After
    fun tearDown() {
        UploadScheduler.resetForTest()
        db.close()
        tempDir.deleteRecursively()
    }

    private fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }

    private suspend fun ensureDrive() {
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
    }

    private suspend fun seedSandboxTask(
        torrentId: String,
        infoHash: String,
        fileIndex: Int,
        fileName: String,
        content: ByteArray,
        remotePath: String = "/Galii/$fileName",
        errorMessage: String = "",
        stage: FileLifecycleStage = FileLifecycleStage.REMOTE_CONFLICT,
        ledgerStatus: LedgerFileStatus = LedgerFileStatus.FAILED,
        transferStatus: TransferStatus = TransferStatus.FAILED,
        withCheckpoint: Boolean = true
    ): Triple<TorrentEntity, TorrentFileEntity, File> {
        ensureDrive()
        val localFile = File(tempDir, fileName).apply { writeBytes(content) }
        val torrent = TorrentEntity(
            id = torrentId,
            infoHash = infoHash,
            name = "Torrent_$torrentId",
            magnetOrUri = "magnet:?xt=urn:btih:$infoHash",
            saveDir = tempDir.absolutePath,
            downloadToCloud = true,
            targetDriveId = driveId,
            targetCloudPath = "/Galii",
            totalBytes = content.size.toLong(),
            uploadedBytes = 0L,
            state = TorrentState.UPLOADING.name
        )
        db.torrentDao().upsert(torrent)
        val fileRowId = "$torrentId::$fileIndex"
        val fileEntity = TorrentFileEntity(
            id = fileRowId,
            torrentId = torrentId,
            fileIndex = fileIndex,
            relativePath = fileName,
            fileName = fileName,
            sizeBytes = content.size.toLong(),
            downloadedBytes = content.size.toLong(),
            uploadedBytes = 0L,
            stage = stage.name,
            remotePath = remotePath,
            remoteConflict = stage == FileLifecycleStage.REMOTE_CONFLICT,
            quarantined = stage == FileLifecycleStage.REMOTE_CONFLICT,
            cloudUploaded = false,
            localDeleted = false
        )
        db.torrentFileDao().upsertAll(listOf(fileEntity))
        db.torrentTaskLedgerDao().upsertAll(
            listOf(
                TorrentTaskLedgerEntity(
                    id = "${infoHash.lowercase()}::$fileIndex",
                    infoHash = infoHash.lowercase(),
                    torrentName = torrent.name,
                    fileIndex = fileIndex,
                    fileName = fileName,
                    relativePath = fileName,
                    sizeBytes = content.size.toLong(),
                    status = ledgerStatus.name,
                    remotePath = remotePath
                )
            )
        )
        if (withCheckpoint) {
            db.uploadCheckpointDao().upsert(
                UploadCheckpointEntity(
                    fileRowId = fileRowId,
                    driveId = driveId,
                    remotePath = remotePath,
                    workingHost = "https://www.terabox.com",
                    uploadId = "uid_$fileIndex",
                    blockListJson = "[]",
                    totalSizeBytes = content.size.toLong(),
                    chunkSizeBytes = 4 * 1024 * 1024,
                    nextPartSeq = 1,
                    uploadedBytes = 512L
                )
            )
        }
        val transferId = "tor_tx_${infoHash.lowercase()}_$fileIndex"
        db.transferDao().upsert(
            TransferEntity(
                id = transferId,
                type = TransferType.UPLOAD.name,
                fileName = fileName,
                sourceDriveId = "torrent_sandbox",
                sourceDriveLabel = "Torrent Sandbox",
                sourcePath = localFile.absolutePath,
                targetDriveId = driveId,
                targetDriveLabel = "TeraBox",
                targetPath = remotePath,
                totalBytes = content.size.toLong(),
                transferredBytes = 0L,
                status = transferStatus.name,
                errorMessage = errorMessage
            )
        )
        return Triple(torrent, fileEntity, localFile)
    }

    private suspend fun seedLocalVaultTask(
        transferId: String = "local_vault_tx_welcome",
        fileName: String = "Welcome_AirMount.md",
        content: ByteArray = "# Welcome to AirMount\nLocal Vault source file.".toByteArray(),
        remotePath: String = "/Galii/Welcome_AirMount.md",
        errorMessage: String = ""
    ): File {
        ensureDrive()
        val localFile = File(tempDir, fileName).apply { writeBytes(content) }
        db.transferDao().upsert(
            TransferEntity(
                id = transferId,
                type = TransferType.UPLOAD.name,
                fileName = fileName,
                sourceDriveId = AirMountDatabase.DEFAULT_LOCAL_DRIVE_ID,
                sourceDriveLabel = "L: Local Vault",
                sourcePath = localFile.absolutePath,
                targetDriveId = driveId,
                targetDriveLabel = "TeraBox",
                targetPath = remotePath,
                totalBytes = content.size.toLong(),
                transferredBytes = 0L,
                status = TransferStatus.FAILED.name,
                errorMessage = errorMessage
            )
        )
        return localFile
    }

    private class FakeOps(
        private val lookupHandler: suspend (String) -> Pair<Int, RemoteFile?>,
        private val deleteHandler: suspend (String) -> RemoteDeleteVerification = { RemoteDeleteVerification.ConfirmedDeleted }
    ) : RemoteConflictOperations {
        val lookups = AtomicInteger(0)
        val deletes = AtomicInteger(0)
        override suspend fun lookupRemoteFile(fullPath: String): Pair<Int, RemoteFile?> {
            lookups.incrementAndGet()
            return lookupHandler(fullPath)
        }
        override suspend fun deleteRemoteFileAndVerify(
            fullPath: String,
            maxPolls: Int,
            initialDelayMs: Long
        ): RemoteDeleteVerification {
            deletes.incrementAndGet()
            return deleteHandler(fullPath)
        }
        override suspend fun invalidateCachesForFile(fullPath: String) = Unit
    }

    private fun buildCoordinator(
        ops: RemoteConflictOperations,
        autoVerifyEnabled: Boolean = true,
        autoReplaceEnabled: Boolean = false,
        deleteLocalFile: Boolean = true,
        onReclaimed: AtomicLong = AtomicLong(0L),
        advancedIds: CopyOnWriteArrayList<String> = CopyOnWriteArrayList(),
        enqueued: CopyOnWriteArrayList<UploadEnqueueRequest> = CopyOnWriteArrayList(),
        deleteOutcomeOverride: ((File) -> SandboxCleanupOutcome)? = null
    ): RemoteConflictCoordinator {
        return RemoteConflictCoordinator(
            db = db,
            operationsFactory = { ops },
            isAutoReplaceIncompleteEnabled = { autoReplaceEnabled },
            isWifiOnlyEnabled = { false },
            enqueueUpload = { enqueued.add(it) },
            isAutoVerifyIdenticalEnabled = { autoVerifyEnabled },
            cleanupSandboxFile = { _, f, localFile, rPath, _ ->
                if (deleteOutcomeOverride != null) {
                    deleteOutcomeOverride(localFile)
                } else if (deleteLocalFile) {
                    val sz = localFile.length()
                    val gone = localFile.delete() || !localFile.exists()
                    if (gone) {
                        db.torrentFileDao().markUploadedAndDeleted(
                            id = f.id,
                            deleted = true,
                            stage = FileLifecycleStage.COMPLETED.name,
                            remotePath = rPath
                        )
                        SandboxCleanupOutcome.Deleted(sz)
                    } else {
                        SandboxCleanupOutcome.Failed("delete failed")
                    }
                } else {
                    SandboxCleanupOutcome.Deferred
                }
            },
            onSandboxSpaceReclaimed = { bytes -> onReclaimed.addAndGet(bytes) },
            onQueueAdvance = { txId, _ -> advancedIds.add(txId) }
        )
    }

    @Test
    fun `1 default preference autoVerifyIdenticalRemoteFiles is true`() = runBlocking {
        assertTrue(AppPreferences().autoVerifyIdenticalRemoteFiles)
        val repo = PreferencesRepository(context)
        repo.setAutoVerifyIdenticalRemoteFiles(true)
        assertTrue(repo.preferences.first().autoVerifyIdenticalRemoteFiles)
        repo.setAutoVerifyIdenticalRemoteFiles(false)
        assertFalse(repo.preferences.first().autoVerifyIdenticalRemoteFiles)
        // Restore default
        repo.setAutoVerifyIdenticalRemoteFiles(true)
    }

    @Test
    fun `2 toggle OFF preserves manual conflict card instead of auto-resolving`() = runBlocking {
        val content = ByteArray(2048) { (it * 3 % 251).toByte() }
        val md5 = md5Hex(content)
        val (_, _, localFile) = seedSandboxTask("t1", infoHashA, 0, "ep1.mp4", content)
        val transferId = "tor_tx_${infoHashA}_0"
        val ops = FakeOps(lookupHandler = {
            0 to RemoteFile("ep1.mp4", "/Galii/ep1.mp4", false, content.size.toLong(), 0L, md5 = md5)
        })
        val coordinator = buildCoordinator(ops, autoVerifyEnabled = false)

        val res = coordinator.retryWithFreshMetadata(transferId)
        assertTrue("Expected ConflictDetected when toggle is OFF, got $res", res is ConflictResolutionResult.ConflictDetected)
        assertEquals(RemoteConflictKind.IDENTICAL, (res as ConflictResolutionResult.ConflictDetected).info.kind)
        assertTrue(localFile.exists())
        assertEquals(TransferStatus.FAILED.name, db.transferDao().getById(transferId)?.status)
    }

    @Test
    fun `3 pre-upload VERIFIED_IDENTICAL auto-resolves without starting upload session`() = runBlocking {
        val content = ByteArray(4096) { (it % 97).toByte() }
        val md5 = md5Hex(content)
        val (_, _, localFile) = seedSandboxTask("t_pre", infoHashA, 0, "pre.mp4", content)
        val transferId = "tor_tx_${infoHashA}_0"
        val ops = FakeOps(lookupHandler = {
            0 to RemoteFile("pre.mp4", "/Galii/pre.mp4", false, content.size.toLong(), 0L, md5 = md5)
        })
        val reclaimed = AtomicLong(0L)
        val advanced = CopyOnWriteArrayList<String>()
        val enqueued = CopyOnWriteArrayList<UploadEnqueueRequest>()
        val coordinator = buildCoordinator(ops, autoVerifyEnabled = true, onReclaimed = reclaimed, advancedIds = advanced, enqueued = enqueued)

        val info = RemoteConflictInfo.classify("/Galii/pre.mp4", content.size.toLong(), content.size.toLong(), md5, md5)
        assertTrue(info.isAuthoritativelyVerifiedIdentical)

        val res = coordinator.resolveIdenticalRemote(
            transferId = transferId,
            source = IdenticalSourceType.TORRENT_SANDBOX,
            trigger = IdenticalResolveTrigger.AUTO_PRE_UPLOAD,
            preVerifiedInfo = info
        )
        assertTrue(res is ConflictResolutionResult.SkippedAndVerified)
        val skipped = res as ConflictResolutionResult.SkippedAndVerified
        assertEquals(RemoteVerificationState.VERIFIED_IDENTICAL.name, skipped.verificationState)
        assertEquals(content.size.toLong(), reclaimed.get())
        assertFalse(localFile.exists())
        assertTrue(enqueued.isEmpty())
        assertTrue(advanced.contains(transferId))
        assertEquals(TransferStatus.COMPLETED.name, db.transferDao().getById(transferId)?.status)
        assertEquals(LedgerFileStatus.UPLOADED.name, db.torrentTaskLedgerDao().getByHashAndIndex(infoHashA, 0)?.status)
        assertEquals(0L, db.torrentDao().getById("t_pre")?.uploadedBytes)
    }

    @Test
    fun `4 commit-time errno minus 8 with VERIFIED_IDENTICAL auto-resolves cleanly`() = runBlocking {
        val content = ByteArray(1536) { (it % 53).toByte() }
        val md5 = md5Hex(content)
        val (_, _, localFile) = seedSandboxTask("t_commit", infoHashA, 0, "commit.mp4", content)
        val transferId = "tor_tx_${infoHashA}_0"
        val ops = FakeOps(lookupHandler = {
            0 to RemoteFile("commit.mp4", "/Galii/commit.mp4", false, content.size.toLong(), 0L, md5 = md5)
        })
        val coordinator = buildCoordinator(ops, autoVerifyEnabled = true)

        val res = coordinator.resolveIdenticalRemote(
            transferId = transferId,
            source = IdenticalSourceType.TORRENT_SANDBOX,
            trigger = IdenticalResolveTrigger.AUTO_COMMIT_CONFLICT
        )
        assertTrue(res is ConflictResolutionResult.SkippedAndVerified)
        assertFalse(localFile.exists())
        assertEquals(FileLifecycleStage.COMPLETED.name, db.torrentFileDao().getById("t_commit::0")?.stage)
        assertTrue(db.torrentFileDao().getById("t_commit::0")?.localDeleted == true)
    }

    @Test
    fun `5 size match with missing MD5 stays SIZE_MATCH_ONLY and never auto-deletes local file`() = runBlocking {
        val content = ByteArray(1024) { 7 }
        val (_, _, localFile) = seedSandboxTask("t_nomd5", infoHashA, 0, "nomd5.mp4", content)
        val transferId = "tor_tx_${infoHashA}_0"
        val ops = FakeOps(lookupHandler = {
            0 to RemoteFile("nomd5.mp4", "/Galii/nomd5.mp4", false, content.size.toLong(), 0L, md5 = "")
        })
        val reclaimed = AtomicLong(0L)
        val coordinator = buildCoordinator(ops, autoVerifyEnabled = true, onReclaimed = reclaimed)

        val res = coordinator.resolveIdenticalRemote(
            transferId = transferId,
            trigger = IdenticalResolveTrigger.AUTO_PRE_UPLOAD
        )
        assertTrue(res is ConflictResolutionResult.ConflictDetected)
        assertTrue(localFile.exists())
        assertEquals(0L, reclaimed.get())
        assertFalse(db.torrentFileDao().getById("t_nomd5::0")?.cloudUploaded == true)
        assertFalse(
            RemoteConflictInfo.isEligibleForBulkIdenticalVerify(
                TransferStatus.FAILED,
                (res as ConflictResolutionResult.ConflictDetected).info.toErrorMessage(),
                "/Galii/nomd5.mp4",
                content.size.toLong()
            )
        )
    }

    @Test
    fun `6 size match with mismatched MD5 is rejected and local file preserved`() = runBlocking {
        val content = ByteArray(1024) { 11 }
        val wrongMd5 = "00000000000000000000000000000000"
        val (_, _, localFile) = seedSandboxTask("t_badmd5", infoHashA, 0, "badmd5.mp4", content)
        val transferId = "tor_tx_${infoHashA}_0"
        val ops = FakeOps(lookupHandler = {
            0 to RemoteFile("badmd5.mp4", "/Galii/badmd5.mp4", false, content.size.toLong(), 0L, md5 = wrongMd5)
        })
        val coordinator = buildCoordinator(ops, autoVerifyEnabled = true)

        val res = coordinator.resolveIdenticalRemote(transferId, trigger = IdenticalResolveTrigger.AUTO_COMMIT_CONFLICT)
        assertTrue(res is ConflictResolutionResult.ConflictDetected)
        assertEquals(RemoteConflictKind.DIFFERENT, (res as ConflictResolutionResult.ConflictDetected).info.kind)
        assertTrue(localFile.exists())
        assertEquals(TransferStatus.FAILED.name, db.transferDao().getById(transferId)?.status)
    }

    @Test
    fun `7 invalid non-32-hex MD5 is rejected for auto-verify`() = runBlocking {
        val content = ByteArray(512) { 21 }
        val (_, _, localFile) = seedSandboxTask("t_invmd5", infoHashA, 0, "inv.mp4", content)
        val transferId = "tor_tx_${infoHashA}_0"
        val ops = FakeOps(lookupHandler = {
            0 to RemoteFile("inv.mp4", "/Galii/inv.mp4", false, content.size.toLong(), 0L, md5 = "not-a-valid-md5-hash!!")
        })
        val coordinator = buildCoordinator(ops, autoVerifyEnabled = true)

        val res = coordinator.resolveIdenticalRemote(transferId, trigger = IdenticalResolveTrigger.AUTO_PRE_UPLOAD)
        assertTrue(res is ConflictResolutionResult.ConflictDetected)
        assertTrue(localFile.exists())
        assertFalse(db.torrentFileDao().getById("t_invmd5::0")?.cloudUploaded == true)
    }

    @Test
    fun `8 and 9 sandbox file deleted and accounting updated ONLY after confirmed deletion`() = runBlocking {
        val content = ByteArray(3072) { 42 }
        val md5 = md5Hex(content)
        val (_, _, localFile) = seedSandboxTask("t_faildel", infoHashA, 0, "faildel.mp4", content)
        val transferId = "tor_tx_${infoHashA}_0"
        val ops = FakeOps(lookupHandler = {
            0 to RemoteFile("faildel.mp4", "/Galii/faildel.mp4", false, content.size.toLong(), 0L, md5 = md5)
        })
        val reclaimed = AtomicLong(0L)
        val coordinator = buildCoordinator(
            ops,
            onReclaimed = reclaimed,
            deleteOutcomeOverride = { SandboxCleanupOutcome.Failed("simulated IO lock") }
        )

        val res = coordinator.resolveIdenticalRemote(transferId, trigger = IdenticalResolveTrigger.AUTO_PRE_UPLOAD)
        assertTrue(res is ConflictResolutionResult.SkippedAndVerified)
        val skipped = res as ConflictResolutionResult.SkippedAndVerified
        assertTrue(skipped.cleanupFailed)
        assertEquals(0L, skipped.freedBytes)
        assertEquals(0L, reclaimed.get())
        assertTrue(localFile.exists())
        assertEquals(FileLifecycleStage.LOCAL_DELETE_PENDING.name, db.torrentFileDao().getById("t_faildel::0")?.stage)
        assertFalse(db.torrentFileDao().getById("t_faildel::0")?.localDeleted == true)
    }

    @Test
    fun `10 and 11 Local Vault file completes without torrent record and preserves original file`() = runBlocking {
        val content = "# Welcome to AirMount\nKeep this Local Vault file safe.".toByteArray()
        val md5 = md5Hex(content)
        val localFile = seedLocalVaultTask(content = content)
        val ops = FakeOps(lookupHandler = {
            0 to RemoteFile("Welcome_AirMount.md", "/Galii/Welcome_AirMount.md", false, content.size.toLong(), 0L, md5 = md5)
        })
        val reclaimed = AtomicLong(0L)
        val advanced = CopyOnWriteArrayList<String>()
        val coordinator = buildCoordinator(ops, onReclaimed = reclaimed, advancedIds = advanced)

        val res = coordinator.skipAndVerifyExisting("local_vault_tx_welcome")
        assertTrue("Expected SkippedAndVerified for Local Vault, got $res", res is ConflictResolutionResult.SkippedAndVerified)
        val skipped = res as ConflictResolutionResult.SkippedAndVerified
        assertEquals(IdenticalSourceType.LOCAL_VAULT.tag, skipped.sourceType)
        assertEquals(0L, skipped.freedBytes)
        assertEquals(0L, reclaimed.get())
        assertTrue("Local Vault original file MUST NOT be deleted", localFile.exists())
        assertEquals(TransferStatus.COMPLETED.name, db.transferDao().getById("local_vault_tx_welcome")?.status)
        assertTrue(advanced.contains("local_vault_tx_welcome"))
        assertTrue(AppEventLogger.events.value.any { it.message.contains("IDENTICAL_REMOTE_LOCAL_VAULT_COMPLETED") })
    }

    @Test
    fun `12 bulk verifies all eligible tasks and excludes ineligible ones`() = runBlocking {
        val c1 = ByteArray(4096) { 1 }
        val c2 = ByteArray(2048) { 2 }
        val cSizeOnly = ByteArray(1024) { 3 }
        val (_, _, f1) = seedSandboxTask("tb1", infoHashA, 0, "b1.mp4", c1)
        val (_, _, f2) = seedSandboxTask("tb2", infoHashB, 0, "b2.mp4", c2)
        val (_, _, f3) = seedSandboxTask("tb3", "cccccccccccccccccccccccccccccccccccccccc", 0, "b3.mp4", cSizeOnly)
        val tx1 = "tor_tx_${infoHashA}_0"
        val tx2 = "tor_tx_${infoHashB}_0"
        val tx3 = "tor_tx_cccccccccccccccccccccccccccccccccccccccc_0"

        val ops = FakeOps(lookupHandler = { path ->
            when {
                path.endsWith("b1.mp4") -> 0 to RemoteFile("b1.mp4", path, false, c1.size.toLong(), 0L, md5 = md5Hex(c1))
                path.endsWith("b2.mp4") -> 0 to RemoteFile("b2.mp4", path, false, c2.size.toLong(), 0L, md5 = md5Hex(c2))
                else -> 0 to RemoteFile("b3.mp4", path, false, cSizeOnly.size.toLong(), 0L, md5 = "")
            }
        })
        val reclaimed = AtomicLong(0L)
        val coordinator = buildCoordinator(ops, onReclaimed = reclaimed)

        val summary = coordinator.bulkVerifyIdentical(listOf(tx1, tx2, tx3))
        assertEquals(2, summary.verifiedCount)
        assertEquals(1, summary.manualRequiredCount)
        assertEquals(6144L, summary.freedSandboxBytes)
        assertEquals(6144L, reclaimed.get())
        assertFalse(f1.exists())
        assertFalse(f2.exists())
        assertTrue(f3.exists())
        assertFalse(coordinator.isBulkVerifying.value)
        assertTrue(summary.toUserSummary().contains("Verified 2"))
    }

    @Test
    fun `13 bulk continues when one task fails`() = runBlocking {
        val c1 = ByteArray(1024) { 4 }
        val c2 = ByteArray(2048) { 5 }
        val (_, _, f1) = seedSandboxTask("tf1", infoHashA, 0, "ok1.mp4", c1)
        val (_, _, f2) = seedSandboxTask("tf2", infoHashB, 0, "err2.mp4", c2)
        val tx1 = "tor_tx_${infoHashA}_0"
        val tx2 = "tor_tx_${infoHashB}_0"
        val ops = FakeOps(lookupHandler = { path ->
            if (path.endsWith("err2.mp4")) {
                -6 to null
            } else {
                0 to RemoteFile("ok1.mp4", path, false, c1.size.toLong(), 0L, md5 = md5Hex(c1))
            }
        })
        val coordinator = buildCoordinator(ops)

        val summary = coordinator.bulkVerifyIdentical(listOf(tx2, tx1))
        assertEquals(1, summary.verifiedCount)
        assertEquals(1, summary.failedCount)
        assertFalse(f1.exists())
        assertTrue(f2.exists())
        assertEquals(1024L, summary.freedSandboxBytes)
    }

    @Test
    fun `14 repeated callbacks on completed task are idempotent`() = runBlocking {
        val content = ByteArray(2048) { 9 }
        val md5 = md5Hex(content)
        seedSandboxTask("t_idem", infoHashA, 0, "idem.mp4", content)
        val transferId = "tor_tx_${infoHashA}_0"
        val ops = FakeOps(lookupHandler = {
            0 to RemoteFile("idem.mp4", "/Galii/idem.mp4", false, content.size.toLong(), 0L, md5 = md5)
        })
        val reclaimed = AtomicLong(0L)
        val advanced = CopyOnWriteArrayList<String>()
        val coordinator = buildCoordinator(ops, onReclaimed = reclaimed, advancedIds = advanced)

        val first = coordinator.resolveIdenticalRemote(transferId, trigger = IdenticalResolveTrigger.AUTO_PRE_UPLOAD)
        val second = coordinator.resolveIdenticalRemote(transferId, trigger = IdenticalResolveTrigger.MANUAL)
        val third = coordinator.bulkVerifyIdentical(listOf(transferId))

        assertTrue(first is ConflictResolutionResult.SkippedAndVerified)
        assertFalse((first as ConflictResolutionResult.SkippedAndVerified).alreadyCompleted)
        assertTrue(second is ConflictResolutionResult.SkippedAndVerified)
        assertTrue((second as ConflictResolutionResult.SkippedAndVerified).alreadyCompleted)
        assertEquals(0, third.verifiedCount)
        assertEquals(2048L, reclaimed.get())
        assertEquals(1, advanced.size)
        assertEquals(0L, db.torrentDao().getById("t_idem")?.uploadedBytes)
    }

    @Test
    fun `15 16 and 17 queue advances while torrent download and sibling upload stay active`() = runBlocking {
        // Active unrelated download
        db.torrentDao().upsert(
            TorrentEntity(
                id = "t_dl",
                infoHash = infoHashDl,
                name = "ActiveDL",
                magnetOrUri = "magnet:?xt=urn:btih:$infoHashDl",
                saveDir = tempDir.absolutePath,
                downloadToCloud = true,
                targetDriveId = driveId,
                targetCloudPath = "/Galii",
                totalBytes = 10_000L,
                state = TorrentState.DOWNLOADING.name
            )
        )
        // Sibling concurrent upload slot
        assertTrue(UploadScheduler.tryAcquire("other::0", "other", infoHashB, 0, "sib.mp4", maxSlotsOverride = 2))
        val content = ByteArray(1024) { 15 }
        val md5 = md5Hex(content)
        seedSandboxTask("t_adv", infoHashA, 0, "adv.mp4", content)
        val txId = "tor_tx_${infoHashA}_0"
        val ops = FakeOps(lookupHandler = {
            0 to RemoteFile("adv.mp4", "/Galii/adv.mp4", false, content.size.toLong(), 0L, md5 = md5)
        })
        val advanced = CopyOnWriteArrayList<String>()
        val coordinator = buildCoordinator(ops, advancedIds = advanced)

        val res = coordinator.resolveIdenticalRemote(txId, trigger = IdenticalResolveTrigger.AUTO_PRE_UPLOAD)
        assertTrue(res is ConflictResolutionResult.SkippedAndVerified)
        assertEquals(listOf(txId), advanced)
        assertEquals(TorrentState.DOWNLOADING.name, db.torrentDao().getById("t_dl")?.state)
        assertEquals(1, UploadScheduler.activeCount())
    }

    @Test
    fun `18 and 19 crash between completion and deletion recovers and stays completed`() = runBlocking {
        val content = ByteArray(1024) { 33 }
        val md5 = md5Hex(content)
        val (torrent, file, localFile) = seedSandboxTask("t_crash", infoHashA, 0, "crash.mp4", content)
        val txId = "tor_tx_${infoHashA}_0"
        val ops = FakeOps(lookupHandler = {
            0 to RemoteFile("crash.mp4", "/Galii/crash.mp4", false, content.size.toLong(), 0L, md5 = md5)
        })
        // First coordinator simulates process death after Room commit, before file delete
        val coordBeforeCrash = buildCoordinator(ops, deleteLocalFile = false)
        val res1 = coordBeforeCrash.resolveIdenticalRemote(txId, trigger = IdenticalResolveTrigger.AUTO_PRE_UPLOAD)
        assertTrue(res1 is ConflictResolutionResult.SkippedAndVerified)
        assertEquals(TransferStatus.COMPLETED.name, db.transferDao().getById(txId)?.status)
        assertEquals(FileLifecycleStage.LOCAL_DELETE_PENDING.name, db.torrentFileDao().getById(file.id)?.stage)
        assertTrue(localFile.exists())

        // Fresh coordinator after restart sees COMPLETED and idle bulk flag
        val coordAfterRestart = buildCoordinator(ops)
        assertFalse(coordAfterRestart.isBulkVerifying.value)
        val res2 = coordAfterRestart.resolveIdenticalRemote(txId, trigger = IdenticalResolveTrigger.AUTO_PRE_UPLOAD)
        assertTrue((res2 as ConflictResolutionResult.SkippedAndVerified).alreadyCompleted)

        // Deferred cleanup safely deletes file via shared helper
        val cleanup = TorrentFileUploadWorker.performSafeSandboxDelete(
            db = db,
            torrent = torrent,
            fileRowId = file.id,
            fileIndex = file.fileIndex,
            fileName = file.fileName,
            infoHash = torrent.infoHash,
            localFile = localFile,
            remotePath = file.remotePath,
            autoDeleteEnabled = true,
            opId = "recover_test",
            jobId = "recover_job"
        )
        assertEquals(SandboxCleanupOutcome.Deleted(1024L), cleanup)
        assertFalse(localFile.exists())
        assertEquals(FileLifecycleStage.COMPLETED.name, db.torrentFileDao().getById(file.id)?.stage)
    }

    @Test
    fun `20 replace delete remote and unequal sizes remain unchanged`() = runBlocking {
        val content = ByteArray(2048) { 77 }
        val (_, _, localFile) = seedSandboxTask("t_reg", infoHashA, 0, "reg.mp4", content)
        val txId = "tor_tx_${infoHashA}_0"
        val ops = FakeOps(
            lookupHandler = { 0 to RemoteFile("reg.mp4", "/Galii/reg.mp4", false, 512L, 0L) },
            deleteHandler = { RemoteDeleteVerification.ConfirmedDeleted }
        )
        val enqueued = CopyOnWriteArrayList<UploadEnqueueRequest>()
        val coordinator = buildCoordinator(ops, autoVerifyEnabled = true, enqueued = enqueued)

        val delRes = coordinator.deleteRemoteOnly(txId)
        assertTrue(delRes is ConflictResolutionResult.RemoteDeleted)
        assertTrue(localFile.exists())

        val repRes = coordinator.replaceConflictFile(txId)
        assertTrue(repRes is ConflictResolutionResult.ReplacedAndQueued)
        assertEquals(1, enqueued.size)
        assertTrue(localFile.exists())
        assertNotNull(db.transferDao().getById(txId))
    }
}
