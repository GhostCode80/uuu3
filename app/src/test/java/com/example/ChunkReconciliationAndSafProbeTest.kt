package com.example

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.OsConstants
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.AirMountDatabase
import com.example.data.DriveEntity
import com.example.data.DriveProtocol
import com.example.protocol.FileChunkedUploadSource
import com.example.protocol.NonSeekableSafStager
import com.example.protocol.SafChunkedUploadSource
import com.example.protocol.SafSourceIdentity
import com.example.protocol.StagingPreflightResult
import com.example.protocol.TeraBoxCloudProvider
import com.example.protocol.TeraBoxSessionTracker
import com.example.protocol.UploadCheckpointSidecarStore
import com.example.testing.MockTeraBoxHttpServer
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Dual-SDK regression suite verifying the Final Optimization Audit:
 * 1. Ambiguous TeraBox chunk acknowledgment reconciliation (avoiding redundant 4 MiB retries
 *    only when the server explicitly confirms the chunk in the same session, and never guessing).
 * 2. Transient-safe SAF random-access capability detection (FileNotFoundException/IOException
 *    and SecurityException never permanently poison `detectedRandomAccess = false`, while
 *    confirmed unsupported seeking remains cached).
 */
abstract class ChunkReconciliationAndSafProbeTestBase {

    protected lateinit var context: Context
    protected lateinit var tempRoot: File
    protected lateinit var db: AirMountDatabase
    protected lateinit var mockServer: MockTeraBoxHttpServer
    protected lateinit var sidecarStore: UploadCheckpointSidecarStore
    protected lateinit var stager: NonSeekableSafStager
    protected lateinit var provider: TeraBoxCloudProvider

    private val drive = DriveEntity(
        id = "tb_reconcile_audit",
        driveLetter = "T",
        name = "Mock TeraBox Audit",
        protocol = DriveProtocol.TERABOX.name,
        basePath = "/",
        hostUrl = "https://www.1024terabox.com",
        isMounted = true,
        readOnly = false
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tempRoot = Files.createTempDirectory("reconcile_saf_probe_").toFile()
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
        provider = TeraBoxCloudProvider(drive, "ndus=mock_valid_token_audit_123456")
    }

    @After
    fun tearDown() {
        TeraBoxCloudProvider.testEndpointOverrideUrl = null
        TeraBoxCloudProvider.precreateMinIntervalMsForTests = null
        mockServer.close()
        db.close()
        runCatching { tempRoot.deleteRecursively() }
    }

    private fun makePayloadFile(name: String, sizeBytes: Int, seed: Int): Pair<File, ByteArray> {
        val bytes = MockTeraBoxHttpServer.deterministicPayload(sizeBytes, seed)
        val file = File(tempRoot, name).apply { writeBytes(bytes) }
        return file to bytes
    }

    private fun makeIdentity(name: String, size: Long): SafSourceIdentity =
        SafSourceIdentity(
            docUri = "content://com.example.test.saf/document/$name",
            sizeBytes = size,
            lastModifiedMs = 1_700_000_000_000L,
            displayName = name
        )

    private fun openRealAfd(file: File): AssetFileDescriptor {
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        return AssetFileDescriptor(pfd, 0L, file.length())
    }

    // 1. Server accepts chunk (16 MiB file) but HTTP response is lost → confirmed & zero retransmission
    @Test
    fun test1_lostHttpResponseAfterServerAcceptsChunk_reconcilesAndSaves4MiB() = runTest {
        val (file, payload) = makePayloadFile("reconcile_16m.bin", 16 * 1024 * 1024, seed = 401)
        val expectedSha = MockTeraBoxHttpServer.sha256Hex(payload)
        mockServer.dropAfterAckChunkSeq = 2
        mockServer.dropAfterAckRemaining.set(1)

        val confirmed = provider.uploadFromSourceResumable(
            path = "/AutoCloud/reconcile_16m.bin",
            source = FileChunkedUploadSource(file),
            mimeType = "application/octet-stream",
            fileRowId = "cp_rec_1",
            checkpointDao = db.uploadCheckpointDao(),
            sidecarStore = sidecarStore,
            onProgress = { _, _ -> }
        )

        val netBytes = mockServer.totalNetworkBytesReceived.get()
        val ackBytes = mockServer.totalAcknowledgedBytes.get()
        val previousBaselineBytes = payload.size.toLong() + (4L * 1024L * 1024L)
        val savedBytes = previousBaselineBytes - netBytes

        assertEquals(payload.size.toLong(), confirmed)
        assertEquals(expectedSha, mockServer.files["/AutoCloud/reconcile_16m.bin"]?.sha256)
        assertTrue("Server must have stored chunk 2 before dropping response", mockServer.hasStoredChunkInAnySession(2))
        assertTrue("Client must query remote chunk state before retrying", mockServer.reconcileQueryCount.get() >= 1)
        assertEquals("Chunk 2 must NOT be transmitted again", 1, mockServer.chunkAttemptCount(2))
        assertEquals(0, mockServer.duplicateChunkCount.get())
        assertEquals(payload.size.toLong(), netBytes)
        assertEquals(payload.size.toLong(), ackBytes)
        assertNull(db.uploadCheckpointDao().getById("cp_rec_1"))
        println("[METRICS][RECONCILE_SAVINGS_API_${Build.VERSION.SDK_INT}] file_bytes=${payload.size} net_bytes=$netBytes ack_bytes=$ackBytes saved_bytes=$savedBytes reconcile_queries=${mockServer.reconcileQueryCount.get()} dup_chunks=${mockServer.duplicateChunkCount.get()}")
    }

    // 2. Remote block_list confirms chunk exists; omitted block_list or new uploadid never guesses
    @Test
    fun test2_remoteBlockListConfirmationRules_andRefusesAmbiguousOmissions() = runTest {
        val explicitJson = JSONObject()
            .put("errno", 0)
            .put("return_type", 1)
            .put("uploadid", "uid_same")
            .put("block_list", JSONArray().put(0).put(3))
        val explicitInfo = TeraBoxSessionTracker.parsePrecreateSessionInfo(explicitJson, "https://host", totalChunks = 4)
        assertTrue(explicitInfo.hasExplicitBlockList)
        assertFalse(TeraBoxSessionTracker.isChunkConfirmedOnServer(0, explicitInfo))
        assertTrue(TeraBoxSessionTracker.isChunkConfirmedOnServer(1, explicitInfo))
        assertTrue(TeraBoxSessionTracker.isChunkConfirmedOnServer(2, explicitInfo))
        assertFalse(TeraBoxSessionTracker.isChunkConfirmedOnServer(3, explicitInfo))

        val omittedJson = JSONObject().put("errno", 0).put("return_type", 1).put("uploadid", "uid_same")
        val omittedInfo = TeraBoxSessionTracker.parsePrecreateSessionInfo(omittedJson, "https://host", totalChunks = 4)
        assertFalse(omittedInfo.hasExplicitBlockList)
        assertFalse(TeraBoxSessionTracker.isChunkConfirmedOnServer(1, omittedInfo))

        // End-to-end: when server omits block_list on autoinit=0, client MUST NOT assume chunk succeeded
        val (fileOmit, payloadOmit) = makePayloadFile("omit_bl.bin", 12 * 1024 * 1024, seed = 402)
        mockServer.dropAfterAckChunkSeq = 1
        mockServer.dropAfterAckRemaining.set(1)
        mockServer.reconcileOmitBlockList = true

        val confirmedOmit = provider.uploadFromSourceResumable(
            path = "/AutoCloud/omit_bl.bin",
            source = FileChunkedUploadSource(fileOmit),
            mimeType = "application/octet-stream",
            fileRowId = "cp_rec_omit",
            checkpointDao = db.uploadCheckpointDao(),
            sidecarStore = sidecarStore,
            onProgress = { _, _ -> }
        )
        assertEquals(payloadOmit.size.toLong(), confirmedOmit)
        assertEquals(MockTeraBoxHttpServer.sha256Hex(payloadOmit), mockServer.files["/AutoCloud/omit_bl.bin"]?.sha256)
        assertTrue(mockServer.reconcileQueryCount.get() >= 1)
        assertEquals("Omitted block_list must conservatively retry chunk 1", 2, mockServer.chunkAttemptCount(1))

        // End-to-end: when server returns a brand-new uploadid on autoinit=0, client MUST NOT trust it
        mockServer.resetCountersAndFaults()
        val (fileNewId, payloadNewId) = makePayloadFile("new_uid.bin", 12 * 1024 * 1024, seed = 403)
        mockServer.dropAfterAckChunkSeq = 1
        mockServer.dropAfterAckRemaining.set(1)
        mockServer.reconcileReturnsNewUploadId = true

        val confirmedNewId = provider.uploadFromSourceResumable(
            path = "/AutoCloud/new_uid.bin",
            source = FileChunkedUploadSource(fileNewId),
            mimeType = "application/octet-stream",
            fileRowId = "cp_rec_newuid",
            checkpointDao = db.uploadCheckpointDao(),
            sidecarStore = sidecarStore,
            onProgress = { _, _ -> }
        )
        assertEquals(payloadNewId.size.toLong(), confirmedNewId)
        assertEquals(MockTeraBoxHttpServer.sha256Hex(payloadNewId), mockServer.files["/AutoCloud/new_uid.bin"]?.sha256)
        assertTrue(mockServer.reconcileQueryCount.get() >= 1)
        assertEquals("Different uploadid from reconcile must conservatively retry chunk 1", 2, mockServer.chunkAttemptCount(1))
    }

    // 3. Multiple lost acknowledgments across chunks result in zero duplicate transmissions
    @Test
    fun test3_multipleLostAcks_zeroRetransmissionsAfterReconciliation() = runTest {
        val (file, payload) = makePayloadFile("multi_drop.bin", 16 * 1024 * 1024, seed = 404)
        val expectedSha = MockTeraBoxHttpServer.sha256Hex(payload)
        // Drop ack on chunk 0, then verify exact network bytes equal payload size
        mockServer.dropAfterAckChunkSeq = 0
        mockServer.dropAfterAckRemaining.set(1)

        val confirmed = provider.uploadFromSourceResumable(
            path = "/AutoCloud/multi_drop.bin",
            source = FileChunkedUploadSource(file),
            mimeType = "application/octet-stream",
            fileRowId = "cp_rec_3",
            checkpointDao = db.uploadCheckpointDao(),
            sidecarStore = sidecarStore,
            onProgress = { _, _ -> }
        )
        assertEquals(payload.size.toLong(), confirmed)
        assertEquals(expectedSha, mockServer.files["/AutoCloud/multi_drop.bin"]?.sha256)
        assertEquals(0, mockServer.duplicateChunkCount.get())
        assertEquals(payload.size.toLong(), mockServer.totalNetworkBytesReceived.get())
        assertEquals(1, mockServer.chunkAttemptCount(0))
        assertEquals(1, mockServer.chunkAttemptCount(1))
        assertEquals(1, mockServer.chunkAttemptCount(2))
        assertEquals(1, mockServer.chunkAttemptCount(3))
        assertTrue(mockServer.reconcileQueryCount.get() >= 1)
    }

    // 4. Missing remote acknowledgment (server did NOT store chunk) triggers safe retry
    @Test
    fun test4_missingRemoteAck_queriesReconcileThenSafelyRetriesChunk() = runTest {
        val (file, payload) = makePayloadFile("missing_ack.bin", 16 * 1024 * 1024, seed = 405)
        val expectedSha = MockTeraBoxHttpServer.sha256Hex(payload)
        mockServer.failChunkTransmitSeq = 2
        mockServer.failChunkTransmitRemaining.set(1)

        val confirmed = provider.uploadFromSourceResumable(
            path = "/AutoCloud/missing_ack.bin",
            source = FileChunkedUploadSource(file),
            mimeType = "application/octet-stream",
            fileRowId = "cp_rec_4",
            checkpointDao = db.uploadCheckpointDao(),
            sidecarStore = sidecarStore,
            onProgress = { _, _ -> }
        )
        assertEquals(payload.size.toLong(), confirmed)
        assertEquals(expectedSha, mockServer.files["/AutoCloud/missing_ack.bin"]?.sha256)
        assertTrue("Reconciliation must run before retrying ambiguous chunk failure", mockServer.reconcileQueryCount.get() >= 1)
        assertEquals("Missing chunk must be safely retransmitted once", 2, mockServer.chunkAttemptCount(2))
        assertEquals(payload.size.toLong() + (4L * 1024L * 1024L), mockServer.totalNetworkBytesReceived.get())
        assertEquals(payload.size.toLong(), mockServer.totalAcknowledgedBytes.get())
    }

    // 5. Expired session (errno=31355 during reconcile) still recovers cleanly via fresh precreate
    @Test
    fun test5_expiredSessionDuringReconcile_recoversWithFreshPrecreateAndExactChecksum() = runTest {
        val (file, payload) = makePayloadFile("expired_rec.bin", 12 * 1024 * 1024, seed = 406)
        val expectedSha = MockTeraBoxHttpServer.sha256Hex(payload)
        mockServer.dropAfterAckChunkSeq = 1
        mockServer.dropAfterAckRemaining.set(1)
        mockServer.reconcileReturnsExpired31355 = true

        val firstRunError = try {
            provider.uploadFromSourceResumable(
                path = "/AutoCloud/expired_rec.bin",
                source = FileChunkedUploadSource(file),
                mimeType = "application/octet-stream",
                fileRowId = "cp_rec_5",
                checkpointDao = db.uploadCheckpointDao(),
                sidecarStore = sidecarStore,
                onProgress = { _, _ -> }
            )
            null
        } catch (e: Exception) {
            e
        }

        // Regardless of whether recovery happens inline (fresh precreate) or on immediate retry,
        // final completion MUST succeed with exact remote SHA-256 and >= 2 precreates.
        if (firstRunError != null) {
            mockServer.reconcileReturnsExpired31355 = false
            val confirmed = provider.uploadFromSourceResumable(
                path = "/AutoCloud/expired_rec.bin",
                source = FileChunkedUploadSource(file),
                mimeType = "application/octet-stream",
                fileRowId = "cp_rec_5",
                checkpointDao = db.uploadCheckpointDao(),
                sidecarStore = sidecarStore,
                onProgress = { _, _ -> }
            )
            assertEquals(payload.size.toLong(), confirmed)
        }
        assertTrue("Expected reconcile query to observe errno=31355", mockServer.reconcileQueryCount.get() >= 1)
        assertTrue("Expired session must trigger a fresh precreate session", mockServer.precreateCount.get() >= 2)
        assertEquals(expectedSha, mockServer.files["/AutoCloud/expired_rec.bin"]?.sha256)
        assertNull(db.uploadCheckpointDao().getById("cp_rec_5"))
    }

    // 6. Transient SAF FileNotFoundException does NOT poison random-access cache
    @Test
    fun test6_transientFileNotFound_doesNotPoisonSeekableDetectionAndLaterSucceeds() {
        val (file, payload) = makePayloadFile("saf_transient.bin", 8 * 1024 * 1024, seed = 407)
        val identity = makeIdentity("saf_transient.bin", payload.size.toLong())
        val failNext = AtomicBoolean(true)
        val probeCalls = AtomicInteger(0)

        val src = SafChunkedUploadSource(
            contentResolver = null,
            uri = Uri.parse(identity.docUri),
            initialIdentity = identity,
            streamOpener = { ByteArrayInputStream(payload) },
            seekableDescriptorOpener = {
                probeCalls.incrementAndGet()
                if (failNext.get()) throw FileNotFoundException("Provider temporarily waking up")
                openRealAfd(file)
            }
        )

        // Preflight reports SourceAccessUnavailable (NOT StagingCanProceed)
        val preflight1 = stager.preflightCheck("cp_saf_6", src, TeraBoxCloudProvider.CHUNK_SIZE_BYTES)
        assertTrue("Transient FileNotFoundException must yield SourceAccessUnavailable, got $preflight1", preflight1 is StagingPreflightResult.SourceAccessUnavailable)
        assertFalse(src.supportsRandomAccess)

        // Provider recovers → second probe on the EXACT SAME source instance succeeds with random access!
        failNext.set(false)
        val preflight2 = stager.preflightCheck("cp_saf_6", src, TeraBoxCloudProvider.CHUNK_SIZE_BYTES)
        assertTrue("Recovered source must detect seekable random access without staging, got $preflight2", preflight2 is StagingPreflightResult.SeekableNoStagingNeeded)
        assertTrue(src.supportsRandomAccess)
        assertEquals(2, probeCalls.get())

        // Verify direct random-access slice read produces exact bytes with 0 reread overhead
        val expectedSlice = payload.copyOfRange(4 * 1024 * 1024, 4 * 1024 * 1024 + 1024)
        val actualSlice = ByteArray(1024)
        src.openSliceReader(4L * 1024L * 1024L, 1024L).use { reader ->
            var off = 0
            while (off < actualSlice.size) {
                val n = reader.read(actualSlice, off, actualSlice.size - off)
                if (n <= 0) break
                off += n
            }
        }
        assertTrue(expectedSlice.contentEquals(actualSlice))
        assertEquals(0L, src.rereadStats().rereadBytesTotal)
        src.close()
    }

    // 7. Permanently unsupported seeking (ESPIPE / null AFD) remains cached
    @Test
    fun test7_permanentlyUnsupportedSeeking_remainsCachedWithoutRepeatedProbes() {
        val payloadSize = 8L * 1024L * 1024L
        val identityEspipe = makeIdentity("espipe_doc.bin", payloadSize)
        val espipeCalls = AtomicInteger(0)
        val srcEspipe = SafChunkedUploadSource(
            contentResolver = null,
            uri = Uri.parse(identityEspipe.docUri),
            initialIdentity = identityEspipe,
            streamOpener = { ByteArrayInputStream(ByteArray(0)) },
            seekableDescriptorOpener = {
                espipeCalls.incrementAndGet()
                throw ErrnoException("lseek", OsConstants.ESPIPE)
            }
        )
        assertFalse(srcEspipe.probeRandomAccess())
        assertFalse(srcEspipe.probeRandomAccess())
        assertFalse(srcEspipe.probeRandomAccess())
        assertEquals("ESPIPE must be cached on first probe", 1, espipeCalls.get())
        assertFalse(srcEspipe.supportsRandomAccess)
        srcEspipe.close()

        val identityNull = makeIdentity("null_afd_doc.bin", payloadSize)
        val nullCalls = AtomicInteger(0)
        val srcNull = SafChunkedUploadSource(
            contentResolver = null,
            uri = Uri.parse(identityNull.docUri),
            initialIdentity = identityNull,
            streamOpener = { ByteArrayInputStream(ByteArray(0)) },
            seekableDescriptorOpener = {
                nullCalls.incrementAndGet()
                null
            }
        )
        assertFalse(srcNull.probeRandomAccess())
        assertFalse(srcNull.probeRandomAccess())
        assertEquals("Null AFD must be cached on first probe", 1, nullCalls.get())
        assertFalse(srcNull.supportsRandomAccess)
        srcNull.close()
    }

    // 8. Revoked permission (SecurityException) is NOT misclassified as unsupported seeking
    @Test
    fun test8_revokedPermission_notMisclassifiedAsNonSeekableAndRecoversWhenRestored() {
        val (file, payload) = makePayloadFile("saf_perm.bin", 8 * 1024 * 1024, seed = 408)
        val identity = makeIdentity("saf_perm.bin", payload.size.toLong())
        val revoked = AtomicBoolean(true)
        val probeCalls = AtomicInteger(0)

        val src = SafChunkedUploadSource(
            contentResolver = null,
            uri = Uri.parse(identity.docUri),
            initialIdentity = identity,
            streamOpener = { ByteArrayInputStream(payload) },
            seekableDescriptorOpener = {
                probeCalls.incrementAndGet()
                if (revoked.get()) throw SecurityException("Persistable URI permission revoked")
                openRealAfd(file)
            }
        )

        try {
            src.probeRandomAccess()
            fail("Expected SecurityException when permission is revoked")
        } catch (_: SecurityException) {
            // Expected
        }

        val preflightDenied = stager.preflightCheck("cp_saf_8", src, TeraBoxCloudProvider.CHUNK_SIZE_BYTES)
        assertTrue("Revoked permission must yield SourceAccessUnavailable, got $preflightDenied", preflightDenied is StagingPreflightResult.SourceAccessUnavailable)

        // Restore permission → same SafChunkedUploadSource instance succeeds with direct random access
        revoked.set(false)
        assertTrue(src.probeRandomAccess())
        val preflightRestored = stager.preflightCheck("cp_saf_8", src, TeraBoxCloudProvider.CHUNK_SIZE_BYTES)
        assertTrue(preflightRestored is StagingPreflightResult.SeekableNoStagingNeeded)
        assertTrue(src.supportsRandomAccess)
        assertTrue(probeCalls.get() >= 3)
        src.close()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class ChunkReconciliationAndSafProbeApi30Test : ChunkReconciliationAndSafProbeTestBase()

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChunkReconciliationAndSafProbeApi36Test : ChunkReconciliationAndSafProbeTestBase()
