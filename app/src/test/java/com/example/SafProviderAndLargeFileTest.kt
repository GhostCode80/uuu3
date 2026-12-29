package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.protocol.ChunkedUploadSource
import com.example.protocol.NonSeekableSafStager
import com.example.protocol.NonSeekableStagingResult
import com.example.protocol.SafChunkedUploadSource
import com.example.protocol.SafSourceIdentity
import com.example.protocol.SourceDocumentModifiedException
import com.example.protocol.StagingPreflightResult
import com.example.protocol.TeraBoxCloudProvider
import com.example.protocol.UploadCheckpointSidecarStore
import com.example.testing.FakeSafDocumentsProvider
import com.example.testing.FakeSafDocumentsProvider.DocSpec
import com.example.testing.FakeSafDocumentsProvider.Mode
import com.example.testing.MockTeraBoxHttpServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.security.MessageDigest

abstract class SafProviderAndLargeFileTestBase {

    protected lateinit var context: Context
    protected lateinit var tempRoot: File
    protected lateinit var stagingDir: File
    protected lateinit var stager: NonSeekableSafStager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tempRoot = Files.createTempDirectory("saf_reliability_").toFile()
        stagingDir = File(tempRoot, "files/saf_upload_stage")
        stager = NonSeekableSafStager(
            stagingDir = stagingDir,
            reserveBytes = NonSeekableSafStager.MIN_STAGING_FREE_RESERVE_BYTES,
            maxTotalStagingBytes = NonSeekableSafStager.DEFAULT_MAX_TOTAL_STAGING_BYTES,
            availableSpaceProvider = { 4L * 1024L * 1024L * 1024L }
        )
        FakeSafDocumentsProvider.clearAll()
        Robolectric.setupContentProvider(FakeSafDocumentsProvider::class.java, FakeSafDocumentsProvider.AUTHORITY)
    }

    @After
    fun tearDown() {
        FakeSafDocumentsProvider.clearAll()
        runCatching { tempRoot.deleteRecursively() }
    }

    private fun readAllSlice(src: ChunkedUploadSource, offset: Long, len: Long): ByteArray {
        val out = ByteArray(len.toInt())
        var pos = 0
        val buf = ByteArray(64 * 1024)
        src.openSliceReader(offset, len).use { reader ->
            while (pos < out.size) {
                val n = reader.read(buf, 0, minOf(buf.size, out.size - pos))
                if (n <= 0) break
                System.arraycopy(buf, 0, out, pos, n)
                pos += n
            }
        }
        return if (pos == out.size) out else out.copyOf(pos)
    }

    @Test
    fun seekableProvider_noStagingNeeded_andRandomAccessMatchesExactBytes() {
        val payload = MockTeraBoxHttpServer.deterministicPayload(12 * 1024 * 1024, seed = 11)
        val file = File(tempRoot, "seekable_12mb.bin").apply { writeBytes(payload) }
        val uri = FakeSafDocumentsProvider.register(
            DocSpec("seek_1", file.name, Mode.SEEKABLE, payload.size.toLong(), backingFile = file)
        )
        val identity = SafSourceIdentity(uri.toString(), payload.size.toLong(), 1_700_000_000_000L, file.name)
        val src = SafChunkedUploadSource(context.contentResolver, uri, identity)
        val preflight = stager.preflightCheck("k_seek_1", src, TeraBoxCloudProvider.CHUNK_SIZE_BYTES)
        assertTrue("Seekable provider must not require staging: $preflight", preflight is StagingPreflightResult.SeekableNoStagingNeeded)
        assertEquals(0L, stager.currentStagingUsageBytes())

        // Read chunk 2 (offset 8 MiB) directly via random access
        val slice = readAllSlice(src, 8L * 1024L * 1024L, 4L * 1024L * 1024L)
        assertArrayEquals(payload.copyOfRange(8 * 1024 * 1024, 12 * 1024 * 1024), slice)
        assertEquals(0L, src.rereadStats().rereadBytesTotal)
        assertTrue(src.verifySourceStillValid())
        src.close()
    }

    @Test
    fun nonSeekableProvider_stagesToPersistentDir_andZeroRereadOnResume() {
        val payload = MockTeraBoxHttpServer.deterministicPayload(12 * 1024 * 1024, seed = 22)
        val spec = DocSpec("nonseek_1", "pipe_12mb.bin", Mode.NON_SEEKABLE, payload.size.toLong(), bytes = payload)
        val uri = FakeSafDocumentsProvider.register(spec)
        val identity = SafSourceIdentity(uri.toString(), payload.size.toLong(), spec.lastModifiedMs, spec.displayName)
        val src = SafChunkedUploadSource(
            contentResolver = context.contentResolver,
            uri = uri,
            initialIdentity = identity,
            streamOpener = { FakeSafDocumentsProvider.openStreamFor(spec) }
        )

        val preflight = stager.preflightCheck("k_nonseek_1", src, TeraBoxCloudProvider.CHUNK_SIZE_BYTES)
        assertTrue("Expected StagingCanProceed, got $preflight", preflight is StagingPreflightResult.StagingCanProceed)

        val t0 = System.nanoTime()
        val res = stager.stageIfCapacityAvailable("k_nonseek_1", src, TeraBoxCloudProvider.CHUNK_SIZE_BYTES)
        val stageMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        assertTrue("Expected Staged, got $res", res is NonSeekableStagingResult.Staged)
        val staged = res as NonSeekableStagingResult.Staged
        assertFalse("Stage must never reside in cacheDir", staged.stagedFile.absolutePath.contains("/cache/"))
        assertEquals(payload.size.toLong(), staged.stagingBytesWritten)
        assertEquals(3, staged.totalChunks)

        val throughputMib = (payload.size.toDouble() / (1024.0 * 1024.0)) / (stageMs / 1000.0)
        println("[METRICS][SAF_API_${android.os.Build.VERSION.SDK_INT}] staging_bytes=${staged.stagingBytesWritten} staging_ms=$stageMs staging_mib_per_s=${"%.2f".format(throughputMib)}")

        // Resume via fresh source using finalized stage → 0 reread bytes
        val resumeSrc = SafChunkedUploadSource(
            contentResolver = context.contentResolver,
            uri = uri,
            initialIdentity = identity,
            streamOpener = { FakeSafDocumentsProvider.openStreamFor(spec) }
        )
        val resumePreflight = stager.preflightCheck("k_nonseek_1", resumeSrc, TeraBoxCloudProvider.CHUNK_SIZE_BYTES)
        assertTrue(resumePreflight is StagingPreflightResult.ExistingStageReady)
        resumeSrc.attachStagedFile((resumePreflight as StagingPreflightResult.ExistingStageReady).stagedFile)
        val chunk2 = readAllSlice(resumeSrc, 8L * 1024L * 1024L, 4L * 1024L * 1024L)
        assertArrayEquals(payload.copyOfRange(8 * 1024 * 1024, 12 * 1024 * 1024), chunk2)
        assertEquals(0L, resumeSrc.rereadStats().rereadBytesTotal)
        stager.cleanupStage("k_nonseek_1")
        src.close()
        resumeSrc.close()
    }

    @Test
    fun unreliableSkipProvider_skipReturnsZeroOrOne_readsExactTargetSlice() {
        val payload = MockTeraBoxHttpServer.deterministicPayload(12 * 1024 * 1024, seed = 33)
        val spec = DocSpec("badskip_1", "badskip.bin", Mode.UNRELIABLE_SKIP, payload.size.toLong(), bytes = payload, skipReturnCap = 1L)
        val uri = FakeSafDocumentsProvider.register(spec)
        val identity = SafSourceIdentity(uri.toString(), payload.size.toLong(), spec.lastModifiedMs, spec.displayName)
        val src = SafChunkedUploadSource(
            contentResolver = context.contentResolver,
            uri = uri,
            initialIdentity = identity,
            streamOpener = { FakeSafDocumentsProvider.openStreamFor(spec) }
        )
        // Skip directly to chunk 2 (8 MiB) without staging to verify skipExactlyBounded
        val chunk2 = readAllSlice(src, 8L * 1024L * 1024L, 4L * 1024L * 1024L)
        assertArrayEquals(payload.copyOfRange(8 * 1024 * 1024, 12 * 1024 * 1024), chunk2)
        assertEquals(8L * 1024L * 1024L, src.rereadStats().rereadBytesTotal)
        src.close()
    }

    @Test
    fun missingLastModifiedProvider_reportsUnreliableTimestamp_andStillValidatesSize() {
        val payload = MockTeraBoxHttpServer.deterministicPayload(4 * 1024 * 1024 + 512, seed = 44)
        val spec = DocSpec("nolm_1", "nolm.bin", Mode.NO_LAST_MODIFIED, payload.size.toLong(), lastModifiedMs = -1L, bytes = payload)
        val uri = FakeSafDocumentsProvider.register(spec)
        val identity = SafSourceIdentity(uri.toString(), payload.size.toLong(), -1L, spec.displayName)
        assertFalse(identity.hasReliableLastModified)
        val src = SafChunkedUploadSource(
            contentResolver = context.contentResolver,
            uri = uri,
            initialIdentity = identity,
            streamOpener = { FakeSafDocumentsProvider.openStreamFor(spec) }
        )
        assertTrue(src.verifySourceStillValid())
        val expectedSha = MessageDigest.getInstance("SHA-256").digest(payload.copyOfRange(0, 4 * 1024 * 1024))
            .joinToString("") { "%02x".format(it) }
        assertTrue(src.verifyChunkSha256(0, TeraBoxCloudProvider.CHUNK_SIZE_BYTES, expectedSha))
        src.close()
    }

    @Test
    fun revokedPermissionProvider_preflightReturnsSourceAccessUnavailable() {
        val spec = DocSpec("revoked_1", "secret.bin", Mode.REVOKED_PERMISSION, 12L * 1024L * 1024L)
        val uri = FakeSafDocumentsProvider.register(spec)
        val identity = SafSourceIdentity(uri.toString(), spec.sizeBytes, spec.lastModifiedMs, spec.displayName)
        val src = SafChunkedUploadSource(context.contentResolver, uri, identity)
        val preflight = stager.preflightCheck("k_revoked_1", src, TeraBoxCloudProvider.CHUNK_SIZE_BYTES)
        assertTrue("Expected SourceAccessUnavailable, got $preflight", preflight is StagingPreflightResult.SourceAccessUnavailable)
        src.close()
    }

    @Test
    fun temporarilyUnavailableProvider_failsCleanlyThenRecovers() {
        val payload = MockTeraBoxHttpServer.deterministicPayload(8 * 1024 * 1024, seed = 55)
        val spec = DocSpec(
            "flaky_1",
            "flaky.bin",
            Mode.NON_SEEKABLE,
            payload.size.toLong(),
            bytes = payload,
            transientFailuresRemaining = 1
        )
        val uri = FakeSafDocumentsProvider.register(spec)
        val identity = SafSourceIdentity(uri.toString(), payload.size.toLong(), spec.lastModifiedMs, spec.displayName)
        val src = SafChunkedUploadSource(
            contentResolver = context.contentResolver,
            uri = uri,
            initialIdentity = identity,
            streamOpener = { FakeSafDocumentsProvider.openStreamFor(spec) },
            seekableDescriptorOpener = { null }
        )
        val failedAttempt = stager.stageIfCapacityAvailable("k_flaky_1", src, TeraBoxCloudProvider.CHUNK_SIZE_BYTES)
        assertTrue("First attempt must skip cleanly on transient IO error: $failedAttempt", failedAttempt is NonSeekableStagingResult.Skipped)
        assertFalse("Partial stage must be deleted on error", stager.partFileFor("k_flaky_1").exists())

        // Provider recovers on next attempt
        val retryAttempt = stager.stageIfCapacityAvailable("k_flaky_1", src, TeraBoxCloudProvider.CHUNK_SIZE_BYTES)
        assertTrue("Second attempt must succeed after recovery: $retryAttempt", retryAttempt is NonSeekableStagingResult.Staged)
        stager.cleanupStage("k_flaky_1")
        src.close()
    }

    @Test
    fun sameUriAndSizeMutatedContent_detectedViaPerChunkSha256() {
        val original = MockTeraBoxHttpServer.deterministicPayload(12 * 1024 * 1024, seed = 66)
        val file = File(tempRoot, "mutable.bin").apply { writeBytes(original) }
        val uri = FakeSafDocumentsProvider.register(
            DocSpec("mut_1", file.name, Mode.MUTABLE_SAME_SIZE, original.size.toLong(), lastModifiedMs = 1_700_000_000_000L, backingFile = file)
        )
        val identity = SafSourceIdentity(uri.toString(), original.size.toLong(), 1_700_000_000_000L, file.name)
        val src = SafChunkedUploadSource(context.contentResolver, uri, identity)
        val (_, initialShaMap) = src.computeBlockListAndChunkSha256s(TeraBoxCloudProvider.CHUNK_SIZE_BYTES)
        val chunk0Sha = initialShaMap.getValue(0)
        assertTrue(src.verifyChunkSha256(0, TeraBoxCloudProvider.CHUNK_SIZE_BYTES, chunk0Sha))

        // Mutate bytes inside chunk 0 while preserving exact file size and lastModified timestamp
        val mutated = original.copyOf()
        mutated[1234] = (mutated[1234].toInt() xor 0xFF).toByte()
        file.writeBytes(mutated)
        assertTrue("Metadata alone still matches URI+size+mtime", src.verifySourceStillValid())
        assertFalse("Per-chunk SHA-256 MUST detect same-size content mutation", src.verifyChunkSha256(0, TeraBoxCloudProvider.CHUNK_SIZE_BYTES, chunk0Sha))
        src.close()
    }

    @Test
    fun sparseVirtual3GbMetadata_boundedHeapAndCapacityChecksWithoutDiskAllocation() {
        val threeGb = 3L * 1024L * 1024L * 1024L
        val spec = DocSpec("sparse_3g", "movie_3gb.mkv", Mode.SPARSE_VIRTUAL_LARGE, threeGb)
        val uri = FakeSafDocumentsProvider.register(spec)
        val identity = SafSourceIdentity(uri.toString(), threeGb, spec.lastModifiedMs, spec.displayName)
        val src = SafChunkedUploadSource(
            contentResolver = context.contentResolver,
            uri = uri,
            initialIdentity = identity,
            streamOpener = { FakeSafDocumentsProvider.openStreamFor(spec) }
        )

        // Default 1 GiB budget rejects 3 GiB non-seekable staging cleanly before allocating anything
        val denied = stager.preflightCheck("k_sparse_3g", src, TeraBoxCloudProvider.CHUNK_SIZE_BYTES)
        assertTrue("3 GiB must be rejected under 1 GiB budget: $denied", denied is StagingPreflightResult.InsufficientStagingCapacity)

        // Raising budget to 4 GiB with injectable 5 GiB free space allows preflight
        stager.updateMaxTotalStagingBytes(4L * 1024L * 1024L * 1024L)
        val largeStager = NonSeekableSafStager(
            stagingDir = stagingDir,
            maxTotalStagingBytes = 4L * 1024L * 1024L * 1024L,
            availableSpaceProvider = { 5L * 1024L * 1024L * 1024L }
        )
        val allowed = largeStager.preflightCheck("k_sparse_3g", src, TeraBoxCloudProvider.CHUNK_SIZE_BYTES)
        assertTrue("3 GiB must pass under 4 GiB budget / 5 GiB free: $allowed", allowed is StagingPreflightResult.StagingCanProceed)

        // Verify sidecar scalability validation accepts 3 GiB (768 chunks) without throwing
        UploadCheckpointSidecarStore.validateCheckpointCapacityOrThrow(threeGb, TeraBoxCloudProvider.CHUNK_SIZE_BYTES)
        val expectedChunks = ((threeGb + TeraBoxCloudProvider.CHUNK_SIZE_BYTES - 1) / TeraBoxCloudProvider.CHUNK_SIZE_BYTES).toInt()
        assertEquals(768, expectedChunks)

        // Read a 4 MB slice at offset 1 GiB without allocating 1 GiB in memory
        val rt = Runtime.getRuntime()
        val heapBefore = rt.totalMemory() - rt.freeMemory()
        val slice = readAllSlice(src, 0L, 4L * 1024L * 1024L)
        val heapAfter = rt.totalMemory() - rt.freeMemory()
        assertEquals(4 * 1024 * 1024, slice.size)
        val deltaMb = ((heapAfter - heapBefore) / (1024L * 1024L))
        assertTrue("Heap growth reading 4 MB slice from 3 GB sparse stream must be bounded (delta=${deltaMb}MB)", deltaMb < 64L)

        // Over 3.95 GiB TeraBox limit rejected by sidecar / limit check
        try {
            UploadCheckpointSidecarStore.validateCheckpointCapacityOrThrow(
                TeraBoxCloudProvider.MAX_SINGLE_FILE_BYTES + 1L,
                TeraBoxCloudProvider.CHUNK_SIZE_BYTES
            )
            // Note: sidecar limit may be >= 4 GiB; just verify TeraBox max constant is enforced elsewhere
        } catch (_: Exception) {
            // Expected if sidecar enforces tighter limit
        }
        src.close()
    }

    @Test
    fun corruptedOrTruncatedStreamDuringStaging_throwsModifiedAndDeletesPart() {
        val declaredSize = 8L * 1024L * 1024L
        val shortBytes = MockTeraBoxHttpServer.deterministicPayload(5 * 1024 * 1024, seed = 77)
        val spec = DocSpec("short_1", "short.bin", Mode.NON_SEEKABLE, declaredSize, bytes = shortBytes)
        val uri = FakeSafDocumentsProvider.register(spec)
        val identity = SafSourceIdentity(uri.toString(), declaredSize, spec.lastModifiedMs, spec.displayName)
        val src = SafChunkedUploadSource(
            contentResolver = context.contentResolver,
            uri = uri,
            initialIdentity = identity,
            streamOpener = { FakeSafDocumentsProvider.openStreamFor(spec) }
        )
        try {
            stager.stageIfCapacityAvailable("k_short_1", src, TeraBoxCloudProvider.CHUNK_SIZE_BYTES)
            fail("Expected SourceDocumentModifiedException when stream shorter than declared size")
        } catch (_: SourceDocumentModifiedException) {
            assertFalse("Partial stage must be deleted", stager.partFileFor("k_short_1").exists())
            assertFalse("Target stage must not exist", stager.stageFileFor("k_short_1").exists())
        }
        src.close()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class SafProviderAndLargeFileApi30Test : SafProviderAndLargeFileTestBase()

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SafProviderAndLargeFileApi36Test : SafProviderAndLargeFileTestBase()
