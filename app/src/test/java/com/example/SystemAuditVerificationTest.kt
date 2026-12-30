package com.example

import com.example.backup.ProfileBackupManager
import com.example.data.FileLifecycleStage
import com.example.data.TorrentFileEntity
import com.example.data.TorrentFilePriority
import com.example.diagnostics.DiagnosticRedactor
import com.example.protocol.FileChunkedUploadSource
import com.example.protocol.RemoteVerificationState
import com.example.protocol.TeraBoxCloudProvider
import com.example.protocol.TeraBoxSessionTracker
import com.example.protocol.TeraBoxVerification
import com.example.protocol.readBoundedResponseText
import com.example.torrent.TorrentCloudService
import com.example.torrent.TorrentCompletionGuard
import com.example.ui.viewmodel.AppTab
import com.example.workers.AutoSyncCoordinator
import com.example.workers.AutoSyncResult
import com.example.workers.UploadScheduler
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Autonomous System Audit Verification Suite for Water Drive Live.
 *
 * Covers:
 * 1. Concurrent AutoSyncCoordinator + UploadScheduler exclusivity & backoff
 * 2. Premature torrent finish guard & stranded partial recovery
 * 3. TeraBox errno=31355 session expiry, MD5 mismatch, errno=-8 verification & SAFE_DELETE fail-safe
 * 4. Multi-account driveId session isolation & Profile Backup/Restore uk mismatch guard
 * 5. Bounded 64 KB streaming buffer, bounded HTTP response reader & Diagnostics cookie redaction
 * 6. 4-tab balanced navigation layout (Downloads, Cloud, Drives, Settings)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class SystemAuditVerificationTest {

    @Test
    fun navigationBar_hasStrictlyFourBalancedTabsWithDrives() {
        val tabs = AppTab.entries.map { it.name }
        assertEquals(listOf("DOWNLOADS", "CLOUD", "DRIVES", "SETTINGS"), tabs)
        assertEquals("Drives", AppTab.DRIVES.label)
        assertFalse("Diagnostics must live inside Settings, not bottom nav", tabs.contains("DIAGNOSTICS"))
        assertFalse("Storage Monitor must live inside Settings, not bottom nav", tabs.contains("STORAGE"))
    }

    @Test
    fun autoSyncCoordinator_mutexPreventsOverlappingRuns() = runBlocking {
        val concurrentExecutions = AtomicInteger(0)
        val maxObservedConcurrency = AtomicInteger(0)
        val enteredCount = AtomicInteger(0)

        val jobs = (1..8).map {
            async {
                AutoSyncCoordinator.runExclusive {
                    enteredCount.incrementAndGet()
                    val now = concurrentExecutions.incrementAndGet()
                    maxObservedConcurrency.updateAndGet { prev -> maxOf(prev, now) }
                    delay(80L)
                    concurrentExecutions.decrementAndGet()
                    true
                }
            }
        }
        val results = jobs.awaitAll()
        assertEquals("Exactly one caller may enter while syncMutex is locked", 1, enteredCount.get())
        assertEquals("Mutex must guarantee max concurrency == 1", 1, maxObservedConcurrency.get())
        assertEquals("Overlapping callers must skip cleanly (return null)", 7, results.count { it == null })
    }

    @Test
    fun uploadScheduler_preventsDuplicateAcquireForSameFile() = runBlocking {
        UploadScheduler.resetForTest(defaultMax = 2)
        val first = UploadScheduler.tryAcquire("t_dup::0", "tx_1", ownerId = "worker_A")
        val duplicateOtherWorker = UploadScheduler.tryAcquire("t_dup::0", "tx_2", ownerId = "worker_B")
        val sameWorkerReentrant = UploadScheduler.tryAcquire("t_dup::0", "tx_1", ownerId = "worker_A")
        UploadScheduler.release("t_dup::0", ownerId = "worker_B")
        val stillHeldAfterWrongRelease = UploadScheduler.isActive("t_dup::0")
        val secondFile = UploadScheduler.tryAcquire("t_dup::1", "tx_3", ownerId = "worker_C")
        val thirdFileOverCap = UploadScheduler.tryAcquire("t_dup::2", "tx_4", ownerId = "worker_D")
        assertTrue("First claim for t_dup::0 must succeed", first)
        assertFalse("Competing worker claim for same fileRowId must be rejected", duplicateOtherWorker)
        assertTrue("Same owner re-entering its own slot remains idempotent", sameWorkerReentrant)
        assertTrue("Wrong owner release must NOT evict worker_A's active slot", stillHeldAfterWrongRelease)
        assertTrue("Second distinct file within cap=2 must succeed", secondFile)
        assertFalse("Third concurrent file must respect max concurrency=2", thirdFileOverCap)
        UploadScheduler.release("t_dup::0", ownerId = "worker_A")
        UploadScheduler.release("t_dup::1", ownerId = "worker_C")
        UploadScheduler.resetForTest()
    }

    @Test
    fun autoSyncCoordinator_exponentialBackoffCapsCorrectly() {
        assertEquals(0L, AutoSyncCoordinator.computeBackoffMs(0))
        assertEquals(AutoSyncCoordinator.MIN_BACKOFF_MS, AutoSyncCoordinator.computeBackoffMs(1))
        assertEquals(30_000L, AutoSyncCoordinator.computeBackoffMs(2))
        assertEquals(60_000L, AutoSyncCoordinator.computeBackoffMs(3))
        assertEquals(AutoSyncCoordinator.MAX_BACKOFF_MS, AutoSyncCoordinator.computeBackoffMs(20))
        assertEquals("Auto: 1m", AutoSyncCoordinator.formatIntervalBadge(60))
        assertEquals("Auto: 30s", AutoSyncCoordinator.formatIntervalBadge(30))
        assertEquals("Auto: 5m", AutoSyncCoordinator.formatIntervalBadge(300))
        assertEquals("Manual", AutoSyncCoordinator.formatIntervalBadge(0))
    }

    @Test
    fun autoSyncResult_summaryIsConciseAndHumanReadable() {
        assertEquals("Everything in sync", AutoSyncResult(ran = true).toSummary())
        assertEquals(
            "Queued 2 • verified 3 • cleaned 1 • resumed 1 partial",
            AutoSyncResult(
                ran = true,
                enqueuedUploads = 2,
                verifiedRemote = 3,
                cleanedLocal = 1,
                restoredPartial = 1
            ).toSummary()
        )
        assertEquals(
            "Sync already running",
            AutoSyncResult(ran = false, skippedReason = "Sync already running").toSummary()
        )
    }

    @Test
    fun prematureTorrentFinish_detectsStrandedPartialAndBlocksCompletion() {
        val partialFile = TorrentFileEntity(
            id = "t1::0",
            torrentId = "t1",
            fileIndex = 0,
            relativePath = "Movie/video.mkv",
            fileName = "video.mkv",
            sizeBytes = 100_000_000L,
            downloadedBytes = 100_000_000L,
            priority = TorrentFilePriority.NORMAL.name,
            stage = FileLifecycleStage.DOWNLOAD_COMPLETE.name,
            cloudUploaded = false
        )
        assertFalse(
            "Physical disk bytes < expectedBytes must NEVER be considered complete",
            TorrentCompletionGuard.isFilePhysicallyComplete(
                actualDiskBytes = 42_000_000L,
                expectedBytes = 100_000_000L,
                diskExists = true
            )
        )
        assertTrue(
            "Incomplete file wrongly marked DOWNLOAD_COMPLETE must be flagged as stranded partial",
            TorrentCompletionGuard.isStrandedPartial(
                file = partialFile,
                diskExists = true,
                actualDiskBytes = 42_000_000L,
                downloadToCloud = true
            )
        )
        assertTrue(
            "Local disk file matching exact byte length must pass completion guard",
            TorrentCompletionGuard.isFilePhysicallyComplete(
                actualDiskBytes = 100_000_000L,
                expectedBytes = 100_000_000L,
                diskExists = true
            )
        )
    }

    @Test
    fun teraBoxChunkAndMergeValidation_handles31355Minus8Md5AndHtml() {
        val chunk31355 = TeraBoxCloudProvider.validateChunkResponse(
            httpCode = 200,
            body = """{"errno":31355,"errmsg":"session expired"}""",
            expectedChunkMd5 = "d41d8cd98f00b204e9800998ecf8427e"
        )
        assertEquals(TeraBoxCloudProvider.Companion.ChunkResponseVerdict.SESSION_EXPIRED_31355, chunk31355.verdict)

        val chunkMd5Mismatch = TeraBoxCloudProvider.validateChunkResponse(
            httpCode = 200,
            body = """{"md5":"098f6bcd4621d373cade4e832627b4f6"}""",
            expectedChunkMd5 = "d41d8cd98f00b204e9800998ecf8427e"
        )
        assertEquals(TeraBoxCloudProvider.Companion.ChunkResponseVerdict.MD5_MISMATCH, chunkMd5Mismatch.verdict)

        val chunkHtml = TeraBoxCloudProvider.validateChunkResponse(
            httpCode = 200,
            body = "<html><body>Challenge</body></html>",
            expectedChunkMd5 = "d41d8cd98f00b204e9800998ecf8427e"
        )
        assertEquals(TeraBoxCloudProvider.Companion.ChunkResponseVerdict.NON_JSON_OR_INVALID_BODY, chunkHtml.verdict)

        val merge31355 = TeraBoxCloudProvider.validateMergeCreateResponse(
            httpCode = 200,
            body = """{"errno":31355}""",
            expectedSize = 4096L,
            expectedSingleChunkMd5 = "d41d8cd98f00b204e9800998ecf8427e"
        )
        assertEquals(TeraBoxCloudProvider.Companion.MergeResponseVerdict.SESSION_EXPIRED_31355, merge31355.verdict)

        val mergeMinus8 = TeraBoxCloudProvider.validateMergeCreateResponse(
            httpCode = 200,
            body = """{"errno":-8}""",
            expectedSize = 4096L,
            expectedSingleChunkMd5 = "d41d8cd98f00b204e9800998ecf8427e"
        )
        assertEquals(TeraBoxCloudProvider.Companion.MergeResponseVerdict.ALREADY_EXISTS_MINUS_8, mergeMinus8.verdict)

        val mergeBadJson = TeraBoxCloudProvider.validateMergeCreateResponse(
            httpCode = 200,
            body = "{not-valid-json",
            expectedSize = 4096L,
            expectedSingleChunkMd5 = ""
        )
        assertEquals(TeraBoxCloudProvider.Companion.MergeResponseVerdict.INVALID_RESPONSE, mergeBadJson.verdict)
    }

    @Test
    fun teraBoxVerification_requiresExactSizeAndHandlesMismatchAndErrors() {
        val validMd5 = "d41d8cd98f00b204e9800998ecf8427e"
        val otherMd5 = "098f6bcd4621d373cade4e832627b4f6"

        val identical = TeraBoxVerification.evaluate(
            expectedLocalSize = 4096L,
            localMd5 = validMd5,
            serverSizePresent = true,
            serverSize = 4096L,
            serverMd5Raw = validMd5,
            remoteEntryExists = true,
            listErrno = 0
        )
        assertEquals(RemoteVerificationState.VERIFIED_IDENTICAL, identical.state)
        assertTrue(identical.isConfirmedMatch)
        assertTrue(identical.canDeleteLocal)

        val mismatch = TeraBoxVerification.evaluate(
            expectedLocalSize = 4096L,
            localMd5 = validMd5,
            serverSizePresent = true,
            serverSize = 4096L,
            serverMd5Raw = otherMd5,
            remoteEntryExists = true,
            listErrno = 0
        )
        assertEquals(RemoteVerificationState.CHECKSUM_MISMATCH, mismatch.state)
        assertFalse(mismatch.canDeleteLocal)

        val apiFailure = TeraBoxVerification.evaluate(
            expectedLocalSize = 4096L,
            localMd5 = validMd5,
            serverSizePresent = true,
            serverSize = 4096L,
            serverMd5Raw = validMd5,
            remoteEntryExists = true,
            listErrno = 31355
        )
        assertEquals(RemoteVerificationState.VERIFICATION_FAILED, apiFailure.state)
        assertFalse(apiFailure.canDeleteLocal)
    }

    @Test
    fun safeDelete_failsSafeWhenUnfinishedAdjacentFilesExistAndHandleUnavailable() {
        val unsafeDelete = TorrentCloudService.canSafelyDeleteLocalFile(
            infoHash = "0123456789abcdef0123456789abcdef01234567",
            fileIndex = 0,
            unfinishedIndices = setOf(1, 2)
        )
        assertFalse("SAFE_DELETE must refuse deletion when unfinished adjacent files exist and handle is offline", unsafeDelete)
    }

    @Test
    fun multiAccountSessionIsolation_andProfileBackupUkGuard() {
        TeraBoxSessionTracker.recordSessionCreated("drive_A", "/Torrents/Show/ep1.mkv", "uid_shared", 1_000L)
        TeraBoxSessionTracker.recordSessionCreated("drive_B", "/Torrents/Show/ep1.mkv", "uid_shared", 2_000L)
        assertEquals(1_000L, TeraBoxSessionTracker.getSessionCreatedAtMs("drive_A", "/Torrents/Show/ep1.mkv", "uid_shared"))
        assertEquals(2_000L, TeraBoxSessionTracker.getSessionCreatedAtMs("drive_B", "/Torrents/Show/ep1.mkv", "uid_shared"))
        TeraBoxSessionTracker.invalidatePath("drive_A", "/Torrents/Show/ep1.mkv")
        assertNull(TeraBoxSessionTracker.getSessionCreatedAtMs("drive_A", "/Torrents/Show/ep1.mkv", "uid_shared"))
        assertNotNull("Invalidating drive_A must NOT leak into drive_B session", TeraBoxSessionTracker.getSessionCreatedAtMs("drive_B", "/Torrents/Show/ep1.mkv", "uid_shared"))
        TeraBoxSessionTracker.removeSession("drive_B", "/Torrents/Show/ep1.mkv", "uid_shared")

        val ukA = ProfileBackupManager.extractAccountKey("user@mail|uk=440011223344", "")
        val ukB = ProfileBackupManager.extractAccountKey("other_user", "ndus=secret; uk=998877665544; browserid=abc")
        val missing = ProfileBackupManager.extractAccountKey("plain_user", "ndus=secret")
        assertEquals("440011223344", ukA)
        assertEquals("998877665544", ukB)
        assertEquals("", missing)
        assertFalse("Distinct TeraBox uk IDs must never match", ukA == ukB)
    }

    @Test
    fun boundedStreamingBuffer_andHttpResponseSizeCap_enforceMemorySafety() {
        assertEquals(64 * 1024, FileChunkedUploadSource.DEFAULT_BUFFER_SIZE_BYTES)
        val tmp = File.createTempFile("chunk_audit_", ".bin")
        try {
            tmp.writeBytes(ByteArray(128 * 1024) { (it % 251).toByte() })
            val source = FileChunkedUploadSource(tmp, bufferSizeBytes = 64 * 1024)
            assertEquals(128L * 1024L, source.sizeBytes)
            val reader = source.openSliceReader(offset = 64L * 1024L, length = 64L * 1024L)
            val buf = ByteArray(64 * 1024)
            var totalRead = 0
            try {
                while (true) {
                    val n = reader.read(buf, 0, buf.size)
                    if (n <= 0) break
                    totalRead += n
                }
            } finally {
                reader.close()
            }
            assertEquals(64 * 1024, totalRead)
            source.close()
        } finally {
            tmp.delete()
        }

        val req = Request.Builder().url("https://example.test/api").build()
        val okResp = Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body("""{"errno":0}""".toResponseBody("application/json".toMediaType()))
            .build()
        assertEquals("""{"errno":0}""", readBoundedResponseText(okResp, maxBytes = 1024))

        val hugeResp = Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(ByteArray(2048) { 'x'.code.toByte() }.toResponseBody("text/html".toMediaType()))
            .build()
        val threw = runCatching { readBoundedResponseText(hugeResp, maxBytes = 1024) }.isFailure
        assertTrue("readBoundedResponseText must reject responses exceeding maxBytes", threw)
    }

    @Test
    fun diagnosticsRedactor_masksCookiesAndTokens() {
        val raw = "Cookie: ndus=ABCDEF123456; ndut_fmt=XYZ789; bdstoken=999aaa&jsToken=MYSECRETJS"
        val safe = DiagnosticRedactor.redact(raw)
        assertFalse("ndus must be redacted", safe.contains("ABCDEF123456"))
        assertFalse("ndut_fmt must be redacted", safe.contains("XYZ789"))
        assertFalse("bdstoken must be redacted", safe.contains("999aaa"))
        assertFalse("jsToken must be redacted", safe.contains("MYSECRETJS"))
        assertTrue(safe.contains("[REDACTED]"))
    }
}
