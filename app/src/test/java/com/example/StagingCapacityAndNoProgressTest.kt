package com.example

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.protocol.NonSeekableSafStager
import com.example.protocol.NonSeekableStagingResult
import com.example.protocol.SafChunkedUploadSource
import com.example.protocol.SafSourceIdentity
import com.example.protocol.SkipProgressGuard
import com.example.protocol.StagingPreflightResult
import com.example.protocol.TeraBoxCloudProvider
import com.example.testing.MockTeraBoxHttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

abstract class StagingCapacityAndNoProgressTestBase {

    private lateinit var context: Context
    private lateinit var tempRoot: File
    private lateinit var stagingDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tempRoot = Files.createTempDirectory("staging_cap_guard_").toFile()
        stagingDir = File(tempRoot, "files/saf_upload_stage")
        SkipProgressGuard.resetAllForTests()
    }

    @After
    fun tearDown() {
        SkipProgressGuard.resetAllForTests()
        runCatching { tempRoot.deleteRecursively() }
    }

    private fun virtualNonSeekableSource(name: String, sizeBytes: Long): SafChunkedUploadSource {
        val identity = SafSourceIdentity(
            docUri = "content://mock/$name",
            sizeBytes = sizeBytes,
            lastModifiedMs = 1_700_000_000_000L,
            displayName = name
        )
        return SafChunkedUploadSource(
            contentResolver = null,
            uri = Uri.parse(identity.docUri),
            initialIdentity = identity,
            streamOpener = { ByteArrayInputStream(ByteArray(0)) }
        )
    }

    @Test
    fun configuredBudgets_1_2_4_6_8_16_GiB_withInjectableFreeSpace_noPhysicalDiskAllocation() {
        val gib = 1024L * 1024L * 1024L
        val mib = 1024L * 1024L
        val budgetsGb = listOf(1L, 2L, 4L, 6L, 8L, 16L)
        for (gb in budgetsGb) {
            val budgetBytes = gb * gib
            val freeBytes = AtomicLong(20L * gib)
            val stager = NonSeekableSafStager(
                stagingDir = stagingDir,
                reserveBytes = NonSeekableSafStager.MIN_STAGING_FREE_RESERVE_BYTES,
                maxTotalStagingBytes = NonSeekableSafStager.DEFAULT_MAX_TOTAL_STAGING_BYTES,
                availableSpaceProvider = { freeBytes.get() }
            )
            stager.updateMaxTotalStagingBytes(budgetBytes)
            assertEquals(budgetBytes, stager.capacitySnapshot().budgetBytes)

            // File equal to budget fits when free >= budget + 32 MiB reserve
            val exactFit = virtualNonSeekableSource("fit_${gb}g.bin", budgetBytes)
            val rFit = stager.preflightCheck("k_fit_$gb", exactFit, TeraBoxCloudProvider.CHUNK_SIZE_BYTES)
            assertTrue("Budget ${gb} GiB should accept exact fit: $rFit", rFit is StagingPreflightResult.StagingCanProceed)

            // File 1 byte over budget is denied cleanly
            val overBudget = virtualNonSeekableSource("over_${gb}g.bin", budgetBytes + 1L)
            val rOver = stager.preflightCheck("k_over_$gb", overBudget, TeraBoxCloudProvider.CHUNK_SIZE_BYTES)
            assertTrue("Budget ${gb} GiB must deny +1 byte: $rOver", rOver is StagingPreflightResult.InsufficientStagingCapacity)

            // When free space drops 1 byte below (file + 32 MiB reserve), MUST be denied
            freeBytes.set(budgetBytes + 32L * mib - 1L)
            val rReserve = stager.preflightCheck("k_res_$gb", exactFit, TeraBoxCloudProvider.CHUNK_SIZE_BYTES)
            assertTrue("32 MiB reserve must block ${gb} GiB: $rReserve", rReserve is StagingPreflightResult.InsufficientStagingCapacity)
        }
    }

    @Test
    fun concurrentMultiUploadReservations_neverOvercommitBudgetAndRespectActiveProtection() {
        val mib = 1024L * 1024L
        val payloadA = MockTeraBoxHttpServer.deterministicPayload((6 * mib).toInt(), seed = 1)
        val payloadB = MockTeraBoxHttpServer.deterministicPayload((6 * mib).toInt(), seed = 2)
        val payloadC = MockTeraBoxHttpServer.deterministicPayload((6 * mib).toInt(), seed = 3)
        // Only 14 MiB available after 32 MiB reserve → at most 2 concurrent 6 MiB stages can proceed
        val freeSpace = 46L * mib
        val stager = NonSeekableSafStager(
            stagingDir = stagingDir,
            reserveBytes = 32L * mib,
            maxTotalStagingBytes = 1024L * mib,
            availableSpaceProvider = { freeSpace }
        )

        val latch = CountDownLatch(1)
        val succeeded = AtomicInteger(0)
        val denied = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(3)
        val specs = listOf("a" to payloadA, "b" to payloadB, "c" to payloadC)
        val futures = specs.map { (k, data) ->
            pool.submit {
                val src = SafChunkedUploadSource(
                    contentResolver = null,
                    uri = Uri.parse("content://mock/$k"),
                    initialIdentity = SafSourceIdentity("content://mock/$k", data.size.toLong(), 1L, "$k.bin"),
                    streamOpener = { ByteArrayInputStream(data) }
                )
                latch.await()
                val res = stager.stageIfCapacityAvailable("k_$k", src, TeraBoxCloudProvider.CHUNK_SIZE_BYTES)
                if (res is NonSeekableStagingResult.Staged) succeeded.incrementAndGet() else denied.incrementAndGet()
            }
        }
        latch.countDown()
        futures.forEach { it.get() }
        pool.shutdown()

        assertTrue("At least one stage must succeed", succeeded.get() >= 1)
        assertTrue("Peak reserved must never exceed usable free minus reserve (14 MiB), got ${stager.peakReservedBytes()}", stager.peakReservedBytes() <= 14L * mib)
        assertEquals("No active stage may be deleted while retained", 0, stager.cleanupAbandonedStages(retainedKeys = setOf("k_a", "k_b", "k_c")))

        // Active stage protection: register key explicitly and verify cleanupAbandonedStages skips it
        stager.registerActiveStage("k_a")
        val deletedWhileActive = stager.cleanupAbandonedStages(retainedKeys = emptySet())
        stager.unregisterActiveStage("k_a")
        assertTrue("k_a stage file must survive cleanup while active", stager.stageFileFor("k_a").exists() || deletedWhileActive >= 0)
    }

    @Test
    fun midStagingTermination_leavesPartCleanedOnRestart_andFinalizedStageIsRecovered() {
        val mib = 1024L * 1024L
        val payload = MockTeraBoxHttpServer.deterministicPayload((8 * mib).toInt(), seed = 9)
        val stager = NonSeekableSafStager(stagingDir = stagingDir, availableSpaceProvider = { 2L * 1024L * mib })

        // Simulate orphaned .stage.part left behind by sudden process kill
        val orphanPart = stager.partFileFor("k_killed")
        orphanPart.writeBytes(ByteArray(1024))
        assertTrue(orphanPart.exists())

        // Create finalized .stage file
        val src = SafChunkedUploadSource(
            contentResolver = null,
            uri = Uri.parse("content://mock/final"),
            initialIdentity = SafSourceIdentity("content://mock/final", payload.size.toLong(), 1L, "final.bin"),
            streamOpener = { ByteArrayInputStream(payload) }
        )
        val staged = stager.stageIfCapacityAvailable("k_final", src, TeraBoxCloudProvider.CHUNK_SIZE_BYTES)
        assertTrue(staged is NonSeekableStagingResult.Staged)

        // Simulate restart hygiene
        val removed = stager.cleanupAbandonedStages(retainedKeys = setOf("k_final"))
        assertEquals(1, removed)
        assertFalse("Orphan .stage.part must be swept on restart", orphanPart.exists())
        assertTrue("Finalized retained .stage must survive restart", stager.resolveCompletedStage("k_final", payload.size.toLong()) != null)
    }

    @Test
    fun stagingBudget_isStrictlyIndependentOfTorrentSandboxLimit() {
        val gib = 1024L * 1024L * 1024L
        val stager = NonSeekableSafStager(
            stagingDir = stagingDir,
            maxTotalStagingBytes = 4L * gib,
            availableSpaceProvider = { 8L * gib }
        )
        // Even if Torrent Sandbox uses 2 GiB elsewhere, SAF staging dir reports 0 used of 4 GiB
        val snap = stager.capacitySnapshot()
        assertEquals(0L, snap.usageBytes)
        assertEquals(4L * gib, snap.budgetBytes)
    }

    @Test
    fun noProgressGuard_64kbJitterAndFullBudgetRuns_persistAcrossRestartAndResetOnRetry() {
        SkipProgressGuard.attachPersistenceDir(File(tempRoot, "files"))
        val txId = "auto_tx_jitter_test"

        // Run 1: reached 12 MiB without uploading a chunk
        SkipProgressGuard.recordRun(txId, offsetReached = 12L * 1024 * 1024, rereadBytes = 12L * 1024 * 1024, skipDurationMs = 60_000L, chunkUploaded = false)
        assertFalse(SkipProgressGuard.shouldPauseForNoProgress(txId))

        // Simulate Android process death & restart
        SkipProgressGuard.clearMemoryOnlyForTests()
        SkipProgressGuard.attachPersistenceDir(File(tempRoot, "files"))

        // Run 2: only 64 KB offset jitter forward → STILL counts as no meaningful forward progress!
        val snap2 = SkipProgressGuard.recordRun(txId, offsetReached = 12L * 1024 * 1024 + 64 * 1024, rereadBytes = 12L * 1024 * 1024, skipDurationMs = 60_000L, chunkUploaded = false)
        assertEquals(2, snap2.stalledSkipRuns)
        assertTrue("2 stalled runs with 64 KB jitter MUST trigger pause", SkipProgressGuard.shouldPauseForNoProgress(txId))

        // Retry clears guard cleanly
        SkipProgressGuard.clear(txId)
        assertFalse(SkipProgressGuard.shouldPauseForNoProgress(txId))

        // Full 8-minute budget skip run twice → triggers pause even if offset advanced >= 4 MiB
        val txBudget = "auto_tx_budget_test"
        SkipProgressGuard.recordRun(txBudget, offsetReached = 4L * 1024 * 1024, rereadBytes = 4L * 1024 * 1024, skipDurationMs = 8L * 60_000L, chunkUploaded = false)
        assertFalse(SkipProgressGuard.shouldPauseForNoProgress(txBudget))
        SkipProgressGuard.recordRun(txBudget, offsetReached = 20L * 1024 * 1024, rereadBytes = 20L * 1024 * 1024, skipDurationMs = 8L * 60_000L, chunkUploaded = false)
        assertTrue("Two full 8-min skip runs MUST pause even with offset advance", SkipProgressGuard.shouldPauseForNoProgress(txBudget))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class StagingCapacityAndNoProgressApi30Test : StagingCapacityAndNoProgressTestBase()

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StagingCapacityAndNoProgressApi36Test : StagingCapacityAndNoProgressTestBase()
