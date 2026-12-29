package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.AirMountDatabase
import com.example.data.DriveEntity
import com.example.data.DriveProtocol
import com.example.data.UploadCheckpointEntity
import com.example.protocol.NonSeekableSafStager
import com.example.protocol.NonSeekableStagingResult
import com.example.protocol.RemoteVerificationState
import com.example.protocol.SafChunkedUploadSource
import com.example.protocol.SafSourceIdentity
import com.example.protocol.SourceDocumentModifiedException
import com.example.protocol.SourceSkipAbortedException
import com.example.protocol.TeraBoxCloudProvider
import com.example.protocol.TeraBoxSessionTracker
import com.example.protocol.TeraBoxVerification
import com.example.protocol.UploadCheckpointSidecar
import com.example.protocol.UploadCheckpointSidecarStore
import com.example.protocol.skipExactlyBounded
import com.example.workers.AutoUploadWorker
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
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FinalSafResumabilityAuditTest {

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

    private fun sha256Hex(bytes: ByteArray, offset: Int = 0, len: Int = bytes.size - offset): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(bytes, offset, len)
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun md5Hex(bytes: ByteArray, offset: Int = 0, len: Int = bytes.size - offset): String {
        val md = MessageDigest.getInstance("MD5")
        md.update(bytes, offset, len)
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun readSlice(
        source: SafChunkedUploadSource,
        offset: Long,
        length: Long,
        shouldAbort: (() -> Boolean)? = null
    ): ByteArray {
        val out = ByteArrayOutputStream(length.toInt())
        val buf = ByteArray(16 * 1024)
        source.openSliceReaderWithControl(offset, length, shouldAbort).use { reader ->
            while (true) {
                val n = reader.read(buf, 0, buf.size)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    private fun syntheticBytes(size: Int, salt: Byte = 0): ByteArray =
        ByteArray(size) { i -> (((i * 31) + (i ushr 12) + salt.toInt()) and 0xFF).toByte() }

    private fun makeDrive(): DriveEntity = DriveEntity(
        id = "drive-tb-audit",
        name = "TeraBox Audit",
        driveLetter = "T",
        protocol = DriveProtocol.TERABOX.name,
        hostUrl = "https://www.terabox.com"
    )

    // 1. Large non-seekable SAF document resumed at a high offset
    @Test
    fun largeNonSeekableSafDocument_resumesAtHighOffsetWithExactSliceAndRereadCount() {
        val chunkSize = 256 * 1024 // 256 KB logical chunk for fast JVM execution
        val totalChunks = 16
        val payload = syntheticBytes(chunkSize * totalChunks)
        val highOffset = (13L * chunkSize)
        val identity = SafSourceIdentity(
            docUri = "content://com.example.remote/document/large_nonseek.bin",
            sizeBytes = payload.size.toLong(),
            lastModifiedMs = 1_720_000_000_000L,
            displayName = "large_nonseek.bin"
        )
        val source = SafChunkedUploadSource(
            contentResolver = null,
            uri = null,
            initialIdentity = identity,
            bufferSizeBytes = 32 * 1024,
            streamOpener = { ByteArrayInputStream(payload) },
            seekableDescriptorOpener = { null },
            metadataVerifier = { true }
        )
        source.use {
            assertFalse(it.probeRandomAccess())
            val slice = readSlice(it, highOffset, chunkSize.toLong())
            val expected = payload.copyOfRange(highOffset.toInt(), highOffset.toInt() + chunkSize)
            assertArrayEquals(expected, slice)
            val stats = it.rereadStats()
            assertEquals(highOffset, stats.rereadBytesTotal)
            assertEquals(1, stats.rereadOperations)
            assertFalse(stats.stagedToDisk)
        }
    }

    // 2. Cancellation during forward skipping
    @Test
    fun cancellationDuringForwardSkipping_abortsImmediatelyWithSourceSkipAbortedException() {
        val totalSize = 2 * 1024 * 1024 // 2 MB
        val payload = syntheticBytes(totalSize)
        val abort = AtomicBoolean(false)
        val skippedCounter = AtomicLong(0L)
        val iterations = AtomicInteger(0)

        try {
            skipExactlyBounded(
                input = ByteArrayInputStream(payload),
                bytesToSkip = (totalSize - 64 * 1024).toLong(),
                scratchBuffer = ByteArray(64 * 1024),
                onBytesSkipped = { delta ->
                    skippedCounter.addAndGet(delta)
                    if (iterations.incrementAndGet() >= 3) {
                        abort.set(true)
                    }
                },
                shouldAbort = { abort.get() }
            )
            fail("Expected SourceSkipAbortedException during forward skip")
        } catch (_: SourceSkipAbortedException) {
            assertTrue("Should abort after only a few 64 KB iterations", skippedCounter.get() <= 4L * 64 * 1024)
        }

        // Also verify via SafChunkedUploadSource.openSliceReaderWithControl
        val abort2 = AtomicBoolean(false)
        val identity = SafSourceIdentity(
            docUri = "content://com.example.remote/document/abort_skip.bin",
            sizeBytes = totalSize.toLong(),
            lastModifiedMs = 1_720_000_000_000L,
            displayName = "abort_skip.bin"
        )
        val source = SafChunkedUploadSource(
            contentResolver = null,
            uri = null,
            initialIdentity = identity,
            bufferSizeBytes = 64 * 1024,
            streamOpener = { ByteArrayInputStream(payload) },
            seekableDescriptorOpener = { null },
            metadataVerifier = { true }
        )
        val readCount = AtomicInteger(0)
        source.use {
            try {
                it.openSliceReaderWithControl(
                    offset = (totalSize - 64 * 1024).toLong(),
                    length = 64 * 1024L,
                    shouldAbort = { readCount.incrementAndGet() >= 2 || abort2.get() }
                )
                fail("Expected SourceSkipAbortedException from openSliceReaderWithControl")
            } catch (_: SourceSkipAbortedException) {
                assertTrue("Must not read entire file before aborting", it.rereadStats().rereadBytesTotal < totalSize.toLong() / 2)
            }
        }
    }

    // 3. Reread-cost accounting across repeated worker executions
    @Test
    fun rereadCostAccounting_accumulatesExactBytesAcrossRepeatedResumes() {
        val chunkSize = 128 * 1024
        val totalChunks = 8
        val payload = syntheticBytes(chunkSize * totalChunks)
        val identity = SafSourceIdentity(
            docUri = "content://com.example.remote/document/reread_cost.bin",
            sizeBytes = payload.size.toLong(),
            lastModifiedMs = 1_720_000_000_000L,
            displayName = "reread_cost.bin"
        )
        var cumulativeReread = 0L
        var expectedCumulative = 0L
        // Simulate 3 separate WorkManager executions resuming at chunks 2, 4, and 6
        for (resumeChunk in listOf(2, 4, 6)) {
            val offset = resumeChunk.toLong() * chunkSize
            expectedCumulative += offset
            val source = SafChunkedUploadSource(
                contentResolver = null,
                uri = null,
                initialIdentity = identity,
                bufferSizeBytes = 32 * 1024,
                streamOpener = { ByteArrayInputStream(payload) },
                seekableDescriptorOpener = { null },
                metadataVerifier = { true }
            )
            source.use {
                val data = readSlice(it, offset, chunkSize.toLong())
                assertEquals(chunkSize, data.size)
                val stats = it.rereadStats()
                assertEquals(offset, stats.rereadBytesTotal)
                assertEquals(1, stats.rereadOperations)
                cumulativeReread += stats.rereadBytesTotal
            }
        }
        assertEquals(expectedCumulative, cumulativeReread)
    }

    // 4. Durable staging recovery (persistent dir outside cacheDir, single-pass MD5 + SHA-256, 0 reread, low space skip, cleanup)
    @Test
    fun durableStagingRecovery_stagesOutsideCacheDirWithSinglePassAndZeroRereadAndCleanRemoval() {
        val chunkSize = 128 * 1024
        val payload = syntheticBytes(chunkSize * 3 + 5000)
        val openCount = AtomicInteger(0)
        val identity = SafSourceIdentity(
            docUri = "content://com.example.remote/document/stage_me.bin",
            sizeBytes = payload.size.toLong(),
            lastModifiedMs = 1_720_000_000_000L,
            displayName = "stage_me.bin"
        )
        val source = SafChunkedUploadSource(
            contentResolver = null,
            uri = null,
            initialIdentity = identity,
            bufferSizeBytes = 32 * 1024,
            streamOpener = {
                openCount.incrementAndGet()
                ByteArrayInputStream(payload)
            },
            seekableDescriptorOpener = { null },
            metadataVerifier = { true }
        )

        // Reject cacheDir path
        val badCacheDir = File(tempFolder.root, "cache/saf_stage")
        val cacheRejected = try {
            NonSeekableSafStager(badCacheDir)
            false
        } catch (_: IllegalArgumentException) {
            true
        }
        assertTrue("Stager must refuse cacheDir path", cacheRejected)

        val persistentDir = File(tempFolder.root, "files/saf_upload_stage")
        val lowSpaceStager = NonSeekableSafStager(
            stagingDir = persistentDir,
            reserveBytes = 32L * 1024L * 1024L,
            availableSpaceProvider = { 1024L }
        )
        val skipped = lowSpaceStager.stageIfCapacityAvailable("k-low", source, chunkSize)
        assertTrue(skipped is NonSeekableStagingResult.Skipped)
        assertEquals(0, openCount.get())

        val stager = NonSeekableSafStager(
            stagingDir = persistentDir,
            reserveBytes = 1024L,
            availableSpaceProvider = { payload.size.toLong() + 1024L * 1024L }
        )
        val result = stager.stageIfCapacityAvailable("k-stage", source, chunkSize)
        assertTrue(result is NonSeekableStagingResult.Staged)
        val staged = result as NonSeekableStagingResult.Staged
        assertEquals("Staging must stream remote source exactly once", 1, openCount.get())
        assertEquals(4, staged.totalChunks)
        assertEquals(4, staged.chunkSha256ByIndex.size)
        assertFalse(stager.partFileFor("k-stage").exists())
        assertTrue(staged.stagedFile.exists())

        // Verify computed MD5 block list and SHA-256 map match payload
        val blocks = JSONArray(staged.blockListJson)
        assertEquals(md5Hex(payload, 0, chunkSize), blocks.getString(0))
        assertEquals(sha256Hex(payload, 0, chunkSize), staged.chunkSha256ByIndex[0])
        assertEquals(sha256Hex(payload, chunkSize * 3, 5000), staged.chunkSha256ByIndex[3])

        // Attach staged file -> O(1) seek with 0 remote opens and 0 reread bytes
        source.attachStagedFile(staged.stagedFile)
        assertTrue(source.supportsRandomAccess)
        val slice3 = readSlice(source, (chunkSize * 3).toLong(), 5000L)
        assertArrayEquals(payload.copyOfRange(chunkSize * 3, payload.size), slice3)
        assertEquals(1, openCount.get())
        assertEquals(0L, source.rereadStats().rereadBytesTotal)
        assertTrue(source.rereadStats().stagedToDisk)

        stager.cleanupStage("k-stage")
        assertFalse(staged.stagedFile.exists())
        assertFalse(stager.partFileFor("k-stage").exists())
        source.close()
    }

    // 5. Source content modified while URI, size, and lastModified remain unchanged
    @Test
    fun sourceContentModifiedWithIdenticalMetadata_detectedByChunkSha256() {
        val chunkSize = 128 * 1024
        val original = syntheticBytes(chunkSize * 2)
        val tampered = original.copyOf().also { it[chunkSize + 42] = (it[chunkSize + 42].toInt() xor 0xFF).toByte() }
        val sameIdentity = SafSourceIdentity(
            docUri = "content://com.example.remote/document/silent_flip.bin",
            sizeBytes = original.size.toLong(),
            lastModifiedMs = 1_720_000_000_000L,
            displayName = "silent_flip.bin"
        )
        val srcOriginal = SafChunkedUploadSource(
            contentResolver = null, uri = null, initialIdentity = sameIdentity,
            streamOpener = { ByteArrayInputStream(original) }, seekableDescriptorOpener = { null }, metadataVerifier = { true }
        )
        val srcTampered = SafChunkedUploadSource(
            contentResolver = null, uri = null, initialIdentity = sameIdentity,
            streamOpener = { ByteArrayInputStream(tampered) }, seekableDescriptorOpener = { null }, metadataVerifier = { true }
        )
        assertEquals(srcOriginal.identityToken, srcTampered.identityToken)
        val (_, origHashes) = srcOriginal.computeBlockListAndChunkSha256s(chunkSize)
        assertTrue(srcTampered.verifyChunkSha256(0, chunkSize, origHashes[0]!!))
        assertFalse(
            "Single-byte flip with identical URI/size/lastModified MUST fail SHA-256 check",
            srcTampered.verifyChunkSha256(1, chunkSize, origHashes[1]!!)
        )
        srcOriginal.close()
        srcTampered.close()
    }

    // 6. Acknowledged source chunk hash mismatch
    @Test
    fun acknowledgedChunkHashVerification_rejectsMissingBlankMalformedOrWrongSha256() {
        val chunkSize = 64 * 1024
        val payload = syntheticBytes(chunkSize)
        val source = SafChunkedUploadSource(
            contentResolver = null,
            uri = null,
            initialIdentity = SafSourceIdentity("content://doc/hashcheck", payload.size.toLong(), 100L, "hashcheck.bin"),
            streamOpener = { ByteArrayInputStream(payload) },
            seekableDescriptorOpener = { null },
            metadataVerifier = { true }
        )
        source.use {
            val validHash = sha256Hex(payload)
            assertTrue(it.verifyChunkSha256(0, chunkSize, validHash))
            assertFalse(it.verifyChunkSha256(0, chunkSize, ""))
            assertFalse(it.verifyChunkSha256(0, chunkSize, "not-a-sha256"))
            assertFalse(it.verifyChunkSha256(0, chunkSize, "0".repeat(64)))
        }
    }

    // 7. Preventing mixed-version chunks from reaching MERGE_CREATE
    @Test
    fun verifyAcknowledgedSourceChunksOrThrow_invalidatesCheckpointAndSidecarOnMismatch() = runBlocking {
        val chunkSize = 64 * 1024
        val v1 = syntheticBytes(chunkSize * 2, salt = 1)
        val v2 = v1.copyOf().also { it[100] = (it[100].toInt() xor 0x5A).toByte() }
        val fileRowId = "saf_tx_mixed_version"
        val remotePath = "/AirMount/mixed.bin"
        val uploadId = "uid-mixed-123"
        val sidecarStore = UploadCheckpointSidecarStore(File(tempFolder.root, "sidecars_mixed"))

        val v1Chunk0Hash = sha256Hex(v1, 0, chunkSize)
        val v1Chunk1Hash = sha256Hex(v1, chunkSize, chunkSize)

        db.uploadCheckpointDao().upsert(
            UploadCheckpointEntity(
                fileRowId = fileRowId,
                driveId = "drive-tb-audit",
                remotePath = remotePath,
                workingHost = "https://c-jp.terabox.com",
                uploadId = uploadId,
                blockListJson = "[]",
                totalSizeBytes = v2.size.toLong(),
                chunkSizeBytes = chunkSize,
                nextPartSeq = 1,
                uploadedBytes = chunkSize.toLong(),
                updatedAtMs = System.currentTimeMillis()
            )
        )
        sidecarStore.write(
            UploadCheckpointSidecar(
                fileRowId = fileRowId,
                cleanWorkingHost = "https://c-jp.terabox.com",
                sessionCreatedAtMs = System.currentTimeMillis(),
                sourceFingerprint = "abcdef1234567890",
                sourceLastModifiedMs = 1_720_000_000_000L,
                acknowledgedChunks = setOf(0),
                chunkSha256ByIndex = mapOf(0 to v1Chunk0Hash, 1 to v1Chunk1Hash)
            )
        )
        TeraBoxSessionTracker.recordSessionCreated("drive-tb-audit", remotePath, uploadId, System.currentTimeMillis())

        val sourceV2 = SafChunkedUploadSource(
            contentResolver = null,
            uri = null,
            initialIdentity = SafSourceIdentity("content://doc/mixed", v2.size.toLong(), 1_720_000_000_000L, "mixed.bin"),
            streamOpener = { ByteArrayInputStream(v2) },
            seekableDescriptorOpener = { null },
            metadataVerifier = { true }
        )

        val provider = TeraBoxCloudProvider(makeDrive(), "ndus=fake_test_token")
        var threw = false
        try {
            provider.verifyAcknowledgedSourceChunksOrThrow(
                source = sourceV2,
                acknowledgedChunks = setOf(0),
                recordedChunkSha256s = mapOf(0 to v1Chunk0Hash, 1 to v1Chunk1Hash),
                chunkSize = chunkSize,
                fileRowId = fileRowId,
                checkpointDao = db.uploadCheckpointDao(),
                sidecarStore = sidecarStore,
                uploadId = uploadId,
                fullPath = remotePath,
                shouldAbortIo = null
            )
        } catch (_: SourceDocumentModifiedException) {
            threw = true
        } finally {
            sourceV2.close()
        }

        assertTrue("Must block MERGE_CREATE with SourceDocumentModifiedException on chunk mismatch", threw)
        assertNull("Room checkpoint must be invalidated", db.uploadCheckpointDao().getById(fileRowId))
        assertNull("Sidecar must be deleted", sidecarStore.read(fileRowId))
        assertNull("Session tracker entry must be removed", TeraBoxSessionTracker.getSessionCreatedAtMs("drive-tb-audit", remotePath, uploadId))
    }

    // 8. Missing or null lastModified metadata
    @Test
    fun missingLastModifiedMetadata_handledSafelyWhilePreservingIdentityAndChunkChecks() {
        val missingId = SafSourceIdentity(
            docUri = "content://com.example.cloud/document/no_mtime.mp4",
            sizeBytes = 50_000L,
            lastModifiedMs = -1L,
            displayName = "no_mtime.mp4"
        )
        assertFalse(missingId.hasReliableLastModified)
        assertEquals(24, missingId.identityToken().length)
        assertTrue(missingId.isCompatibleWith(missingId.identityToken()))

        val zeroId = missingId.copy(lastModifiedMs = 0L)
        assertFalse(zeroId.hasReliableLastModified)
        assertNotEquals(missingId.identityToken(), zeroId.identityToken())

        val validId = missingId.copy(lastModifiedMs = 1_720_000_000_000L)
        assertTrue(validId.hasReliableLastModified)
    }

    // 9. Malformed workingHost & sidecar checkpoint metadata
    @Test
    fun malformedWorkingHostAndSidecarMetadata_rejectedSafely() {
        // Legacy workingHost fragment hardening
        assertTrue(TeraBoxSessionTracker.decodeAcknowledgedChunks("https://h#ack=0,2,,4").isEmpty())
        assertTrue(TeraBoxSessionTracker.decodeAcknowledgedChunks("https://h#ack=5-2").isEmpty())
        assertTrue(TeraBoxSessionTracker.decodeAcknowledgedChunks("https://h#ack=-1").isEmpty())
        assertTrue(TeraBoxSessionTracker.decodeAcknowledgedChunks("https://h#ack=0-9999").isEmpty())
        assertTrue(TeraBoxSessionTracker.decodeAcknowledgedChunks("https://h#ack=" + "1,".repeat(9000)).isEmpty())
        assertEquals("", TeraBoxSessionTracker.decodeSourceFingerprint("https://h#src_fp=short"))
        assertEquals("", TeraBoxSessionTracker.decodeSourceFingerprint("https://h#src_fp=zzzzzzzzzzzz"))

        // Sidecar integrity, schemaVersion, oversized, and tampered payload rejection
        val validMeta = UploadCheckpointSidecar(
            fileRowId = "row-1",
            cleanWorkingHost = "https://c-jp.terabox.com#precreate_ts=123",
            sessionCreatedAtMs = 123_456L,
            sourceFingerprint = "deadbeef01234567",
            acknowledgedChunks = setOf(0, 1),
            chunkSha256ByIndex = mapOf(0 to "a".repeat(64), 1 to "b".repeat(64))
        )
        val goodJson = UploadCheckpointSidecarStore.serializeWithIntegrity(validMeta)
        val parsed = UploadCheckpointSidecarStore.parseAndVerify(goodJson)
        assertNotNull(parsed)
        assertEquals("https://c-jp.terabox.com", parsed!!.cleanWorkingHost)

        // Tampered payload
        val tamperedObj = JSONObject(goodJson)
        tamperedObj.getJSONObject("payload").put("rereadBytesTotal", 999999L)
        assertNull(UploadCheckpointSidecarStore.parseAndVerify(tamperedObj.toString()))

        // Bad integrity hash
        val badHashObj = JSONObject(goodJson).put("integritySha256", "0".repeat(64))
        assertNull(UploadCheckpointSidecarStore.parseAndVerify(badHashObj.toString()))

        // Wrong schema version
        val wrongVersionPayload = JSONObject(goodJson).getJSONObject("payload").put("schemaVersion", 99)
        val wrongVersionDigest = sha256Hex(wrongVersionPayload.toString().toByteArray(Charsets.UTF_8))
        val wrongVersionJson = JSONObject()
            .put("payload", wrongVersionPayload)
            .put("integritySha256", wrongVersionDigest)
            .toString()
        assertNull(UploadCheckpointSidecarStore.parseAndVerify(wrongVersionJson))

        // Invalid JSON
        assertNull(UploadCheckpointSidecarStore.parseAndVerify("{broken"))
    }

    // 10. Legacy checkpoint compatibility
    @Test
    fun legacyCheckpointWithWorkingHostFragments_remainsReadableWhenSidecarAbsent() {
        val now = 1_720_000_500_000L
        val precreateTs = now - 60_000L
        val fp = "0123456789abcdef01234567"
        val legacyHost = TeraBoxSessionTracker.encodeWorkingHostMetadata(
            rawHost = "https://c-all.terabox.com",
            createdAtMs = precreateTs,
            sourceFingerprint = fp,
            acknowledgedChunks = setOf(0, 1, 2, 5)
        )
        assertEquals("https://c-all.terabox.com", TeraBoxSessionTracker.stripSessionMetadata(legacyHost))
        assertEquals(precreateTs, TeraBoxSessionTracker.decodeSessionCreatedAtMs(legacyHost))
        assertEquals(fp, TeraBoxSessionTracker.decodeSourceFingerprint(legacyHost))
        assertEquals(setOf(0, 1, 2, 5), TeraBoxSessionTracker.decodeAcknowledgedChunks(legacyHost))

        val legacyCp = UploadCheckpointEntity(
            fileRowId = "legacy-row",
            driveId = "d1",
            remotePath = "/AirMount/legacy.mkv",
            workingHost = legacyHost,
            uploadId = "uid-legacy",
            blockListJson = "[]",
            totalSizeBytes = 10_000L,
            chunkSizeBytes = 4096,
            nextPartSeq = 3,
            uploadedBytes = 8192L,
            updatedAtMs = now
        )
        assertTrue(
            TeraBoxCloudProvider.isUploadSessionReusable(
                cp = legacyCp,
                driveId = "d1",
                remotePath = "/AirMount/legacy.mkv",
                fileSize = 10_000L,
                chunkSize = 4096,
                nowMs = now,
                maxAgeMs = 10 * 60 * 1000L,
                expectedSourceFingerprint = fp,
                sidecar = null
            )
        )
    }

    // 11. Concurrent checkpoint updates
    @Test
    fun concurrentSidecarUpdates_produceZeroCorruptionAndNoOrphanTempFiles() {
        val dir = File(tempFolder.root, "sidecars_concurrent")
        val store = UploadCheckpointSidecarStore(dir)
        val fileRowId = "concurrent-row"
        val threads = 8
        val iterationsPerThread = 25
        val pool = Executors.newFixedThreadPool(threads)
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(threads)
        val failures = AtomicInteger(0)

        for (t in 0 until threads) {
            pool.submit {
                try {
                    startLatch.await()
                    for (i in 0 until iterationsPerThread) {
                        val seq = t * 100 + i
                        val ok = store.write(
                            UploadCheckpointSidecar(
                                fileRowId = fileRowId,
                                cleanWorkingHost = "https://c-jp.terabox.com",
                                sessionCreatedAtMs = 1_000L + seq,
                                sourceFingerprint = "abcdef0123456789",
                                acknowledgedChunks = setOf(i % 10),
                                chunkSha256ByIndex = mapOf(i % 10 to "%064x".format(seq)),
                                rereadBytesTotal = seq.toLong() * 64L
                            )
                        )
                        if (!ok) failures.incrementAndGet()
                        val readBack = store.read(fileRowId)
                        if (readBack == null || readBack.fileRowId != fileRowId) {
                            failures.incrementAndGet()
                        }
                    }
                } catch (_: Throwable) {
                    failures.incrementAndGet()
                } finally {
                    doneLatch.countDown()
                }
            }
        }
        startLatch.countDown()
        assertTrue(doneLatch.await(15, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertEquals(0, failures.get())
        val leftoverTmps = dir.listFiles { f -> f.name.endsWith(".tmp") } ?: emptyArray()
        assertEquals("No .tmp files should remain after concurrent writes", 0, leftoverTmps.size)
        assertNotNull(store.read(fileRowId))
    }

    // 12. Process death while checkpoint metadata is being persisted
    @Test
    fun processDeathMidWrite_cleansOrphanTempFileAndPreservesLastCommittedSidecar() {
        val dir = File(tempFolder.root, "sidecars_crash")
        val store = UploadCheckpointSidecarStore(dir)
        val rowId = "crash-row"
        val validMeta = UploadCheckpointSidecar(
            fileRowId = rowId,
            cleanWorkingHost = "https://c-jp.terabox.com",
            sessionCreatedAtMs = 55_555L,
            sourceFingerprint = "fedcba9876543210",
            acknowledgedChunks = setOf(0, 1),
            chunkSha256ByIndex = mapOf(0 to "c".repeat(64), 1 to "d".repeat(64)),
            rereadBytesTotal = 4096L
        )
        assertTrue(store.write(validMeta))

        // Simulate abrupt process kill leaving a truncated .tmp file next to the committed sidecar
        val tmpFile = File(dir, "${store.fileNameFor(rowId)}.tmp")
        tmpFile.writeText("{\"payload\":{\"fileRowId\":\"corrupt-half-write")
        assertTrue(tmpFile.exists())

        // Simulate fresh process clearing in-memory session tracker
        TeraBoxSessionTracker.clearAllForTests()

        val recovered = store.read(rowId)
        assertNotNull(recovered)
        assertEquals(55_555L, recovered!!.sessionCreatedAtMs)
        assertEquals(setOf(0, 1), recovered.acknowledgedChunks)
        assertEquals("c".repeat(64), recovered.chunkSha256ByIndex[0])
        assertFalse("Orphan .tmp file must be cleaned up on read", tmpFile.exists())
    }

    // 13. Backup and restoration of sidecar checkpoint metadata
    @Test
    fun sidecarBackupAndRestore_sanitizesEphemeralSessionAndRoundTripsWithIntegrity() {
        val original = UploadCheckpointSidecar(
            fileRowId = "backup-row",
            cleanWorkingHost = "https://c-jp.terabox.com#precreate_ts=9999#ack=0-3",
            sessionCreatedAtMs = 1_720_000_000_000L,
            sourceFingerprint = "0123456789abcdef",
            sourceLastModifiedMs = 1_719_999_000_000L,
            acknowledgedChunks = setOf(0, 1, 2, 3),
            chunkSha256ByIndex = mapOf(0 to "e".repeat(64), 1 to "f".repeat(64)),
            stagedFilePath = "/data/user/0/app/files/saf_upload_stage/abc.stage",
            rereadBytesTotal = 8192L
        )
        val sanitized = UploadCheckpointSidecarStore.sanitizeForBackup(original)
        assertEquals("https://c-jp.terabox.com", sanitized.cleanWorkingHost)
        assertEquals(0L, sanitized.sessionCreatedAtMs)
        assertTrue(sanitized.acknowledgedChunks.isEmpty())
        assertEquals("", sanitized.stagedFilePath)
        assertEquals("0123456789abcdef", sanitized.sourceFingerprint)
        assertEquals("e".repeat(64), sanitized.chunkSha256ByIndex[0])

        val serialized = UploadCheckpointSidecarStore.serializeWithIntegrity(sanitized)
        val restored = UploadCheckpointSidecarStore.parseAndVerify(serialized)
        assertNotNull(restored)
        assertEquals(0L, restored!!.sessionCreatedAtMs)
        assertTrue(restored.acknowledgedChunks.isEmpty())
        assertEquals("", restored.stagedFilePath)
        assertEquals("f".repeat(64), restored.chunkSha256ByIndex[1])

        // Verify live store write & read round-trip
        val liveStore = UploadCheckpointSidecarStore(File(tempFolder.root, "sidecars_restore"))
        assertTrue(liveStore.write(restored))
        val reloaded = liveStore.read("backup-row")
        assertNotNull(reloaded)
        assertEquals("https://c-jp.terabox.com", reloaded!!.cleanWorkingHost)
        assertEquals("0123456789abcdef", reloaded.sourceFingerprint)
    }

    // 14. Successful final remote verification
    @Test
    fun finalRemoteVerification_requiresExactSizeAndValidMd5ForVerifiedIdentical() {
        val validMd5 = "0123456789abcdef0123456789abcdef"
        val identical = TeraBoxVerification.evaluate(
            expectedLocalSize = 123_456L,
            localMd5 = validMd5,
            serverSizePresent = true,
            serverSize = 123_456L,
            serverMd5Raw = validMd5,
            remoteEntryExists = true,
            listErrno = 0,
            isFreshPostUpload = false
        )
        assertEquals(RemoteVerificationState.VERIFIED_IDENTICAL, identical.state)
        assertTrue(identical.isConfirmedMatch)

        val sizeOnly = TeraBoxVerification.evaluate(
            expectedLocalSize = 123_456L,
            localMd5 = validMd5,
            serverSizePresent = true,
            serverSize = 123_456L,
            serverMd5Raw = "",
            remoteEntryExists = true,
            listErrno = 0,
            isFreshPostUpload = false
        )
        assertEquals(RemoteVerificationState.SIZE_MATCH_ONLY, sizeOnly.state)
        assertFalse(sizeOnly.isConfirmedMatch)

        assertTrue(AutoUploadWorker.isRemoteCompletionVerified(expectedSize = 123_456L, confirmedSize = 123_456L))
        assertFalse(AutoUploadWorker.isRemoteCompletionVerified(expectedSize = 123_456L, confirmedSize = 123_455L))
        assertFalse(AutoUploadWorker.isRemoteCompletionVerified(expectedSize = 123_456L, confirmedSize = -1L))
    }
}
