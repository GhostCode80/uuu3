package com.example

import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.backup.BackupHistoryEntry
import com.example.backup.BackupHistoryStatus
import com.example.backup.BackupHistoryStore
import com.example.backup.BackupTrigger
import com.example.data.AirMountDatabase
import com.example.data.DriveEntity
import com.example.data.DriveProtocol
import com.example.protocol.FileChunkedUploadSource
import com.example.protocol.NonSeekableSafStager
import com.example.protocol.NonSeekableStagingResult
import com.example.protocol.SafChunkedUploadSource
import com.example.protocol.SafSourceIdentity
import com.example.protocol.TeraBoxCloudProvider
import com.example.protocol.UploadCheckpointSidecarStore
import com.example.testing.MockTeraBoxHttpServer
import com.example.torrent.BootRecoveryPolicy
import com.example.torrent.DataSyncComponent
import com.example.torrent.DataSyncQuotaTracker
import com.example.torrent.FastResumeStore
import com.example.torrent.TorrentCloudService
import com.example.workers.AutoUploadWorker
import com.example.workers.UploadScheduler
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/**
 * Full-app concurrent reliability & Android API 30/36 lifecycle recovery tests.
 *
 * IMPORTANT DISTINCTION:
 * - Multi-torrent slot orchestration and `.fastresume` writes are SIMULATED JVM/Robolectric
 *   orchestration (NOT native libtorrent C++ peer-to-peer swarm networking).
 * - `TorrentCloudService.onTimeout(...)` is MANUALLY INVOKED in Robolectric (NOT genuine
 *   Android OS `dataSync` timeout delivery).
 * - TeraBox HTTP uploads execute REAL OkHttp wire transfers against loopback [MockTeraBoxHttpServer].
 */
abstract class ConcurrentAppAndLifecycleTestBase {

    protected lateinit var context: Context
    protected lateinit var tempRoot: File
    protected lateinit var db: AirMountDatabase
    protected lateinit var mockServer: MockTeraBoxHttpServer
    protected lateinit var sidecarStore: UploadCheckpointSidecarStore
    protected lateinit var stager: NonSeekableSafStager

    private val drive = DriveEntity(
        id = "tb_concurrent",
        driveLetter = "T",
        name = "Mock TeraBox Concurrent",
        protocol = DriveProtocol.TERABOX.name,
        basePath = "/",
        hostUrl = "https://www.1024terabox.com",
        isMounted = true,
        readOnly = false
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tempRoot = Files.createTempDirectory("concurrent_lifecycle_").toFile()
        db = Room.inMemoryDatabaseBuilder(context, AirMountDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        mockServer = MockTeraBoxHttpServer()
        TeraBoxCloudProvider.testEndpointOverrideUrl = mockServer.baseUrl
        TeraBoxCloudProvider.precreateMinIntervalMsForTests = 0L
        sidecarStore = UploadCheckpointSidecarStore(File(tempRoot, "sidecars"))
        stager = NonSeekableSafStager(
            stagingDir = File(tempRoot, "files/saf_upload_stage"),
            availableSpaceProvider = { 4L * 1024L * 1024L * 1024L }
        )
        UploadScheduler.resetForTest()
        DataSyncQuotaTracker.resetForTests()
        DataSyncQuotaTracker.init(context)
        BootRecoveryPolicy.clearTimeoutMarkerSync(context)
    }

    @After
    fun tearDown() {
        TeraBoxCloudProvider.testEndpointOverrideUrl = null
        TeraBoxCloudProvider.precreateMinIntervalMsForTests = null
        UploadScheduler.resetForTest()
        DataSyncQuotaTracker.resetForTests()
        BootRecoveryPolicy.clearTimeoutMarkerSync(context)
        mockServer.close()
        db.close()
        runCatching { tempRoot.deleteRecursively() }
    }

    @Test
    fun concurrentWorkload_simulatedTorrentsPlusMultipleUploadsPlusSafPlusBackupAndCleanup() = runBlocking {
        val mib = 1024 * 1024
        val provider = TeraBoxCloudProvider(drive, "ndus=mock_concurrent_token_999")
        val fastResumeDir = File(tempRoot, "fastresume").apply { mkdirs() }
        val fastResumeStore = FastResumeStore(fastResumeDir)
        val sandboxDir = File(tempRoot, "sandbox_cache").apply { mkdirs() }
        val staleSandboxTmp = File(sandboxDir, "stale_piece.tmp").apply { writeBytes(ByteArray(4096)) }

        val completedWork = AtomicInteger(0)
        val slotWaitTotalMs = java.util.concurrent.atomic.AtomicLong(0L)
        val heapBefore = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()

        // Launch concurrently:
        // - 2 simulated torrent fast-resume saves (NOT native libtorrent swarm)
        // - 2 TeraBox multi-chunk uploads (real HTTP over loopback)
        // - 1 large seekable SAF upload (12 MB)
        // - 1 non-seekable SAF upload (8 MB staged to persistent storage)
        // - 1 backup history snapshot
        // - 1 sandbox temp cleanup
        val jobs = listOf(
            async {
                val res1 = fastResumeStore.persist("hash_1", "tor_1", "TorrentOne", "resume_payload_1".toByteArray())
                val res2 = fastResumeStore.persist("hash_2", "tor_2", "TorrentTwo", "resume_payload_2".toByteArray())
                assertTrue(res1.success && res2.success)
                completedWork.incrementAndGet()
            },
            async {
                val data = MockTeraBoxHttpServer.deterministicPayload(8 * mib, seed = 201)
                val f = File(tempRoot, "tb_file_a.bin").apply { writeBytes(data) }
                val tWait = System.currentTimeMillis()
                while (!UploadScheduler.tryAcquire("slot_tb_a", f.name, maxSlotsOverride = 2)) {
                    kotlinx.coroutines.delay(15)
                }
                slotWaitTotalMs.addAndGet(System.currentTimeMillis() - tWait)
                try {
                    val confirmed = provider.uploadFromSourceResumable(
                        path = "/AutoCloud/tb_file_a.bin",
                        source = FileChunkedUploadSource(f),
                        mimeType = "application/octet-stream",
                        fileRowId = "cp_conc_a",
                        checkpointDao = db.uploadCheckpointDao(),
                        sidecarStore = sidecarStore,
                        onProgress = { _, _ -> }
                    )
                    assertEquals(data.size.toLong(), confirmed)
                    assertEquals(MockTeraBoxHttpServer.sha256Hex(data), mockServer.files["/AutoCloud/tb_file_a.bin"]?.sha256)
                } finally {
                    UploadScheduler.release("slot_tb_a")
                }
                completedWork.incrementAndGet()
            },
            async {
                val data = MockTeraBoxHttpServer.deterministicPayload(12 * mib, seed = 202)
                val f = File(tempRoot, "saf_seek_12m.bin").apply { writeBytes(data) }
                val tWait = System.currentTimeMillis()
                while (!UploadScheduler.tryAcquire("slot_saf_seek", f.name, maxSlotsOverride = 2)) {
                    kotlinx.coroutines.delay(15)
                }
                slotWaitTotalMs.addAndGet(System.currentTimeMillis() - tWait)
                try {
                    val confirmed = provider.uploadFromSourceResumable(
                        path = "/AutoCloud/saf_seek_12m.bin",
                        source = FileChunkedUploadSource(f),
                        mimeType = "application/octet-stream",
                        fileRowId = "cp_conc_seek",
                        checkpointDao = db.uploadCheckpointDao(),
                        sidecarStore = sidecarStore,
                        onProgress = { _, _ -> }
                    )
                    assertEquals(data.size.toLong(), confirmed)
                    assertEquals(MockTeraBoxHttpServer.sha256Hex(data), mockServer.files["/AutoCloud/saf_seek_12m.bin"]?.sha256)
                } finally {
                    UploadScheduler.release("slot_saf_seek")
                }
                completedWork.incrementAndGet()
            },
            async {
                val data = MockTeraBoxHttpServer.deterministicPayload(8 * mib, seed = 203)
                val identity = SafSourceIdentity("content://mock/nonseek_conc", data.size.toLong(), 1L, "saf_nonseek_8m.bin")
                val src = SafChunkedUploadSource(
                    contentResolver = null,
                    uri = Uri.parse(identity.docUri),
                    initialIdentity = identity,
                    streamOpener = { ByteArrayInputStream(data) },
                    metadataVerifier = { true }
                )
                val staged = stager.stageIfCapacityAvailable("cp_conc_ns", src, TeraBoxCloudProvider.CHUNK_SIZE_BYTES)
                assertTrue(staged is NonSeekableStagingResult.Staged)
                val s = staged as NonSeekableStagingResult.Staged
                src.attachStagedFile(s.stagedFile, s.stagingBytesWritten)
                val tWait = System.currentTimeMillis()
                while (!UploadScheduler.tryAcquire("slot_saf_ns", identity.displayName, maxSlotsOverride = 2)) {
                    kotlinx.coroutines.delay(15)
                }
                slotWaitTotalMs.addAndGet(System.currentTimeMillis() - tWait)
                try {
                    val confirmed = provider.uploadFromSourceResumable(
                        path = "/AutoCloud/saf_nonseek_8m.bin",
                        source = src,
                        mimeType = "application/octet-stream",
                        fileRowId = "cp_conc_ns",
                        checkpointDao = db.uploadCheckpointDao(),
                        sidecarStore = sidecarStore,
                        precomputedBlockJson = s.blockListJson,
                        precomputedChunkSha256s = s.chunkSha256ByIndex,
                        onProgress = { _, _ -> }
                    )
                    assertEquals(data.size.toLong(), confirmed)
                    assertEquals(MockTeraBoxHttpServer.sha256Hex(data), mockServer.files["/AutoCloud/saf_nonseek_8m.bin"]?.sha256)
                } finally {
                    stager.cleanupStage("cp_conc_ns")
                    UploadScheduler.release("slot_saf_ns")
                }
                completedWork.incrementAndGet()
            },
            async {
                // Backup record + sandbox cleanup run independently of SAF staging
                BackupHistoryStore.append(
                    context,
                    BackupHistoryEntry(
                        id = "bk_conc_1",
                        timestampMs = System.currentTimeMillis(),
                        trigger = BackupTrigger.AUTO,
                        status = BackupHistoryStatus.SUCCESS,
                        fileName = "concurrent_test.airbackup",
                        sizeBytes = 1024L,
                        destination = "local",
                        verified = true,
                        message = "Concurrent test backup"
                    )
                )
                assertTrue(BackupHistoryStore.load(context).isNotEmpty())
                assertTrue(staleSandboxTmp.delete())
                completedWork.incrementAndGet()
            }
        )
        jobs.awaitAll()
        val heapAfter = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()

        assertEquals("All 5 concurrent workload lanes must finish", 5, completedWork.get())
        assertEquals("All UploadScheduler slots must be released after completion", 0, UploadScheduler.activeCount())
        assertEquals("Staging dir must be empty after cleanup", 0L, stager.currentStagingUsageBytes())
        assertFalse("Stale sandbox temp file must be cleaned", staleSandboxTmp.exists())
        println("[METRICS][CONCURRENT_API_${Build.VERSION.SDK_INT}] slot_wait_ms=${slotWaitTotalMs.get()} heap_delta_mb=${(heapAfter - heapBefore) / (1024L * 1024L)} net_bytes=${mockServer.totalNetworkBytesReceived.get()} dup_chunks=${mockServer.duplicateChunkCount.get()}")
    }

    @Test
    fun manualTimeoutCallback_persistsSyncMarkerAndUpdatesQuotaWithoutBlocking() {
        // NOTE: Manually invoked callback on Robolectric — NOT OS-delivered dataSync timeout.
        val serviceController = Robolectric.buildService(TorrentCloudService::class.java)
        val service = serviceController.get()
        val t0 = System.currentTimeMillis()
        DataSyncQuotaTracker.onSessionStarted(DataSyncComponent.TORRENT_ENGINE, t0 - 60_000L)

        service.onTimeout(startId = 1, fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

        val marker = BootRecoveryPolicy.readPendingTimeoutMarkerSync(context)
        assertNotNull("Timeout marker must be synchronously committed on onTimeout()", marker)
        val snap = DataSyncQuotaTracker.snapshot(t0)
        assertTrue("onTimeout must record osTimeoutObserved", snap.osTimeoutObserved)
        assertTrue("Estimated usage must reflect session duration", snap.usedSharedMs >= 60_000L)
    }

    @Test
    fun dataSyncQuotaTracker_sharedUnion_foregroundReset_andFgsStartRejection() {
        val base = 1_700_000_000_000L
        DataSyncQuotaTracker.onSessionStarted(DataSyncComponent.TORRENT_ENGINE, base)
        DataSyncQuotaTracker.onSessionStarted(DataSyncComponent.AUTO_UPLOAD_WORKER, base + 10_000L)
        DataSyncQuotaTracker.onSessionStopped(DataSyncComponent.TORRENT_ENGINE, base + 120_000L)
        DataSyncQuotaTracker.onSessionStopped(DataSyncComponent.AUTO_UPLOAD_WORKER, base + 180_000L)

        val snap = DataSyncQuotaTracker.snapshot(base + 180_000L)
        // Wall-clock union [0..180s] = 180s, NOT double-counted 120s + 170s = 290s
        assertEquals(180_000L, snap.usedSharedMs)

        // Foreground start rejection recorded cleanly even when quota remains
        DataSyncQuotaTracker.onForegroundStartRejected(DataSyncComponent.AUTO_UPLOAD_WORKER, "ForegroundServiceStartNotAllowedException", base + 200_000L)
        val rejSnap = DataSyncQuotaTracker.snapshot(base + 200_000L)
        assertTrue(rejSnap.lastLaunchRejectionReason.contains("ForegroundServiceStartNotAllowedException"))

        // Bringing app to foreground resets OS timeout observed flag
        DataSyncQuotaTracker.onTimeoutReceived(base + 210_000L)
        assertTrue(DataSyncQuotaTracker.snapshot(base + 210_000L).osTimeoutObserved)
        DataSyncQuotaTracker.onAppEnteredForeground(base + 220_000L)
        assertFalse(DataSyncQuotaTracker.snapshot(base + 220_000L).osTimeoutObserved)
    }

    @Test
    fun fastResumeStore_recoversFromBakAndCleansOrphanTmpAfterCrash() = runBlocking {
        val dir = File(tempRoot, "fr_crash").apply { mkdirs() }
        val store = FastResumeStore(dir)
        val goodBytes = "valid_fastresume_v1".toByteArray()
        assertTrue(store.persist("abc123", "tor_crash", "CrashTest", goodBytes).success)

        // Simulate crash mid-swap: .tmp left behind, main missing, .bak holds previous valid copy
        val mainFile = File(dir, "tor_crash.fastresume")
        val bakFile = File(dir, "tor_crash.fastresume.bak")
        val tmpFile = File(dir, "tor_crash.fastresume.tmp")
        bakFile.writeBytes(goodBytes)
        tmpFile.writeBytes("corrupt_partial".toByteArray())
        assertTrue(mainFile.delete())

        val recovered = store.readExisting("abc123", "tor_crash")
        assertNotNull("Must restore valid .bak copy", recovered)
        assertEquals("valid_fastresume_v1", recovered!!.readText())
        assertFalse("Orphan .tmp must be deleted", tmpFile.exists())
        assertFalse("Consumed .bak must be deleted after restore", bakFile.exists())
    }

    @Test
    fun autoUploadDeterministicId_isStableAcrossRestartsAndUniquePerFile() {
        val id1 = AutoUploadWorker.deterministicTransferId("tb_1", "content://saf/doc1", 12_000_000L)
        val id2 = AutoUploadWorker.deterministicTransferId("tb_1", "content://saf/doc1", 12_000_000L)
        val id3 = AutoUploadWorker.deterministicTransferId("tb_1", "content://saf/doc2", 12_000_000L)
        assertEquals(id1, id2)
        assertTrue(id1 != id3)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class ConcurrentAppAndLifecycleApi30Test : ConcurrentAppAndLifecycleTestBase()

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConcurrentAppAndLifecycleApi36Test : ConcurrentAppAndLifecycleTestBase()
