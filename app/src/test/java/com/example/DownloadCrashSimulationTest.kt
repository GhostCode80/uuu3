package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.FileLifecycleStage
import com.example.data.TorrentEntity
import com.example.data.TorrentFileEntity
import com.example.data.TorrentFilePriority
import com.example.data.TorrentState
import com.example.data.computeTorrentProgressMetrics
import com.example.torrent.CompletionNotifier
import com.example.torrent.SandboxLimitMode
import com.example.torrent.SandboxPressureLevel
import com.example.torrent.SandboxStoragePolicy
import com.example.torrent.SrtfScheduler
import com.example.torrent.TraditionalScheduler
import com.example.workers.ReconcileWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.Priority
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DownloadCrashSimulationTest {

    private val mb = SandboxStoragePolicy.MIB
    private val gb = SandboxStoragePolicy.GIB

    private fun makeFile(
        torrentId: String = "tor_sim",
        index: Int,
        name: String = "ep_$index.mkv",
        sizeBytes: Long = 350L * mb,
        downloadedBytes: Long = 0L,
        stage: FileLifecycleStage = FileLifecycleStage.DISCOVERED,
        priority: TorrentFilePriority = TorrentFilePriority.NORMAL,
        cloudUploaded: Boolean = false,
        localDeleted: Boolean = false,
        relativePath: String = name
    ) = TorrentFileEntity(
        id = "$torrentId::$index",
        torrentId = torrentId,
        fileIndex = index,
        relativePath = relativePath,
        fileName = name,
        sizeBytes = sizeBytes,
        downloadedBytes = downloadedBytes,
        priority = priority.name,
        cloudUploaded = cloudUploaded,
        localDeleted = localDeleted,
        stage = stage.name
    )

    private fun makeTorrent(
        id: String = "tor_sim",
        name: String = "Season 1",
        totalBytes: Long = 2L * gb,
        downloadedBytes: Long = 0L
    ) = TorrentEntity(
        id = id,
        infoHash = "0123456789abcdef0123456789abcdef01234567",
        name = name,
        magnetOrUri = "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567",
        state = TorrentState.DOWNLOADING.name,
        targetDriveId = "drive_tb",
        targetCloudPath = "/Torrents",
        downloadToCloud = true,
        totalBytes = totalBytes,
        downloadedBytes = downloadedBytes,
        saveDir = "/data/user/0/com.example/files/torrent_sandbox/tor_sim"
    )

    @Test
    fun srtfScheduler_nonFiniteFillRatioThrottlesSafelyToDraining() {
        val scheduler = SrtfScheduler()
        val files = (0 until 6).map { makeFile(index = it, sizeBytes = 200L * mb) }

        for (badRatio in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            val decision = SrtfScheduler.computeAdaptiveWindow(
                sandboxFillRatio = badRatio,
                topCandidateSizeBytes = 200L * mb,
                userWindow = 4
            )
            assertEquals("Expected draining window for $badRatio", 1, decision.effectiveWindow)
            assertEquals("DRAINING", decision.modeLabel)

            val result = scheduler.rankAndPlan(
                torrentId = "tor_nan",
                files = files,
                fileProgress = null,
                totalDownloadSpeedBps = 5L * mb,
                seeds = 10,
                peers = 20,
                windowSize = 4,
                fastestFirstEnabled = true,
                sandboxFillRatio = badRatio,
                nowMs = 10_000L
            )
            assertEquals(1, result.windowDecision.effectiveWindow)
            assertEquals(1, result.plans.count { it.isInActiveWindow })
        }

        // Negative finite ratio clamps to 0f (healthy)
        val negDecision = SrtfScheduler.computeAdaptiveWindow(-0.5f, 200L * mb, 4)
        assertEquals(4, negDecision.effectiveWindow)
    }

    @Test
    fun schedulers_corruptedMetadataAndHugeDeltaDoNotOomOrOverflow() {
        val srtf = SrtfScheduler()
        val hugeSize = Long.MAX_VALUE / 2L
        val corruptedFiles = listOf(
            makeFile(index = -5, name = "neg.mkv", sizeBytes = 100L * mb, downloadedBytes = -500L),
            makeFile(index = 0, name = "empty.txt", sizeBytes = 0L, downloadedBytes = 0L),
            makeFile(index = 1, name = "huge.mkv", sizeBytes = hugeSize, downloadedBytes = 0L),
            makeFile(index = 1_000_000_000, name = "oom_index.mkv", sizeBytes = 50L * mb, downloadedBytes = 0L)
        )

        // First sample at t=1000ms
        val first = srtf.rankAndPlan(
            torrentId = "tor_corrupt",
            files = corruptedFiles,
            fileProgress = longArrayOf(0L, 0L),
            totalDownloadSpeedBps = 10L * mb,
            seeds = 5,
            peers = 5,
            windowSize = 4,
            fastestFirstEnabled = true,
            sandboxFillRatio = 0.2f,
            skipSidecarMetadata = false,
            nowMs = 1_000L
        )
        assertTrue(first.priorityArray.size <= SrtfScheduler.MAX_SAFE_PRIORITY_INDEX + 1)

        // Second sample jumps by huge byte delta (> Long.MAX_VALUE / 1000) to verify no Long overflow
        val second = srtf.rankAndPlan(
            torrentId = "tor_corrupt",
            files = corruptedFiles,
            fileProgress = longArrayOf(0L, hugeSize / 2L),
            totalDownloadSpeedBps = 10L * mb,
            seeds = 5,
            peers = 5,
            windowSize = 4,
            fastestFirstEnabled = true,
            sandboxFillRatio = 0.2f,
            skipSidecarMetadata = false,
            nowMs = 2_000L
        )
        val hugePlan = second.plans.first { it.fileIndex == 1 }
        assertTrue("Rolling speed must not overflow negative: ${hugePlan.speedBytesPerSec}", hugePlan.speedBytesPerSec >= 0L)

        // Traditional scheduler must also cap array allocation and handle negative/huge file indices
        val tradPlan = TraditionalScheduler.plan(
            files = corruptedFiles,
            uploadedLedgerIndices = emptySet(),
            config = TraditionalScheduler.Config(
                maxSimultaneousFiles = 0,
                downloadToCloud = true,
                targetIsTeraBox = false,
                isLargeCapActive = true,
                sandboxFillRatio = Float.NaN,
                adaptivePolicy = TraditionalScheduler.AdaptivePolicy(enabled = true)
            )
        )
        assertTrue(tradPlan.priorities.size <= SrtfScheduler.MAX_SAFE_PRIORITY_INDEX + 1)
        assertEquals(TraditionalScheduler.PressureTier.HIGH, tradPlan.pressureTier)
        assertEquals(1, tradPlan.effectiveMaxFiles)
    }

    @Test
    fun traditionalScheduler_nonFiniteFillRatioResolvesToHighPressure() {
        val policy = TraditionalScheduler.AdaptivePolicy(
            enabled = true,
            lowThresholdRatio = 0.60f,
            highThresholdRatio = 0.80f,
            lowLimit = 6,
            midLimit = 2,
            highLimit = 1
        )
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            val res = TraditionalScheduler.resolveEffectiveMaxFiles(
                configuredMaxFiles = 0,
                downloadToCloud = true,
                isLargeCapActive = true,
                sandboxFillRatio = bad,
                policy = policy
            )
            assertTrue(res.adaptiveActive)
            assertEquals(TraditionalScheduler.PressureTier.HIGH, res.pressureTier)
            assertEquals(1, res.effectiveMaxFiles)
        }
    }

    @Test
    fun storagePolicy_survivesEnospCollapseAndUnknownDiskSize() {
        // Sudden ENOSPC (0 bytes free)
        val enosp = SandboxStoragePolicy.computeSnapshot(
            mode = SandboxLimitMode.MANUAL,
            manualLimitMb = 10240,
            totalPhoneStorageBytes = 32L * gb,
            availablePhysicalStorageBytes = 0L,
            currentSandboxUsageBytes = 4L * gb,
            protectedReserveBytes = 1L * gb,
            pendingPieceWriteBytes = 64L * mb
        )
        assertEquals(0L, enosp.remainingSandboxCapacityBytes)
        assertEquals(SandboxPressureLevel.CRITICAL, enosp.pressureLevel)
        assertFalse(enosp.isConfiguredLimitPhysicallySafe)
        assertFalse(
            SandboxStoragePolicy.canResumeFromPausedCap(
                snapshot = enosp,
                criticallyLowDisk = true,
                hasRamHold = false,
                freeDiskBytesAvailable = 0L
            )
        )

        // Unknown free disk (Long.MAX_VALUE sentinel) does not overflow or crash
        val unknown = SandboxStoragePolicy.computeSnapshot(
            mode = SandboxLimitMode.MANUAL,
            manualLimitMb = 6144,
            totalPhoneStorageBytes = 0L,
            availablePhysicalStorageBytes = Long.MAX_VALUE,
            currentSandboxUsageBytes = 2L * gb,
            protectedReserveBytes = 1L * gb
        )
        assertEquals(6L * gb, unknown.configuredLimitBytes)
        assertEquals(4L * gb, unknown.remainingSandboxCapacityBytes)
        assertTrue(unknown.isConfiguredLimitPhysicallySafe)

        // Traditional helpers with extreme / negative inputs
        assertEquals(
            0L,
            TraditionalScheduler.computeAvailableBudgetBytes(
                capBytes = 10L * gb,
                sandboxBytes = -100L,
                freeDiskBytes = 0L,
                minFreeReserveBytes = 1L * gb,
                pendingPieceWriteBytes = -50L
            )
        )
        assertEquals(-1L, TraditionalScheduler.calculateEtaSeconds(0L, 100L))
        assertEquals(-1L, TraditionalScheduler.calculateEtaSeconds(1000L, 0L))
        assertEquals(-1L, TraditionalScheduler.calculateEtaSeconds(1000L, -5L))
        assertTrue(TraditionalScheduler.isPhysicallyComplete(exists = true, actualLengthBytes = 0L, expectedSizeBytes = 0L))
        assertFalse(TraditionalScheduler.isPhysicallyComplete(exists = false, actualLengthBytes = 0L, expectedSizeBytes = 0L))
    }

    @Test
    fun fullDownloadUploadCrashRecoverySimulation_preservesProgressAndBlocksOverflow() {
        val scheduler = SrtfScheduler()
        val torrent = makeTorrent(totalBytes = 1400L * mb)
        val initialFiles = (0 until 4).map { makeFile(index = it, sizeBytes = 350L * mb) }

        // Tick 1: healthy download starts on file 0
        val tick1 = scheduler.rankAndPlan(
            torrentId = torrent.id,
            files = initialFiles,
            fileProgress = longArrayOf(150L * mb, 0L, 0L, 0L),
            totalDownloadSpeedBps = 4L * mb,
            seeds = 8,
            peers = 15,
            windowSize = 4,
            fastestFirstEnabled = false,
            sandboxFillRatio = 0.25f,
            nowMs = 1_000L
        )
        assertEquals(1, tick1.plans.count { it.isInActiveWindow })
        assertEquals(Priority.DEFAULT, tick1.priorityArray[0])
        assertEquals(Priority.IGNORE, tick1.priorityArray[1])

        // Tick 2: phone free space suddenly collapses mid-download (e.g., another app fills disk)
        val collapsedSnapshot = SandboxStoragePolicy.computeSnapshot(
            mode = SandboxLimitMode.MANUAL,
            manualLimitMb = 10240,
            totalPhoneStorageBytes = 24L * gb,
            availablePhysicalStorageBytes = 500L * mb, // below 1 GB reserve
            currentSandboxUsageBytes = 350L * mb,
            protectedReserveBytes = 1L * gb
        )
        assertEquals(SandboxPressureLevel.CRITICAL, collapsedSnapshot.pressureLevel)
        assertFalse(
            SandboxStoragePolicy.canResumeFromPausedCap(
                snapshot = collapsedSnapshot,
                criticallyLowDisk = false,
                hasRamHold = false,
                freeDiskBytesAvailable = 500L * mb
            )
        )

        // Tick 3: file 0 completes, uploads, and is cleaned up locally; app crashes & restarts.
        // Progress metrics must never drop to 0 or re-schedule file 0.
        val afterRestartFiles = listOf(
            makeFile(
                index = 0,
                sizeBytes = 350L * mb,
                downloadedBytes = 350L * mb,
                stage = FileLifecycleStage.COMPLETED,
                cloudUploaded = true,
                localDeleted = true
            ),
            makeFile(index = 1, sizeBytes = 350L * mb, downloadedBytes = 120L * mb, stage = FileLifecycleStage.DOWNLOADING),
            makeFile(index = 2, sizeBytes = 350L * mb),
            makeFile(index = 3, sizeBytes = 350L * mb)
        )
        val metrics = computeTorrentProgressMetrics(torrent, afterRestartFiles)
        assertEquals(1, metrics.uploadedFiles)
        assertEquals(1, metrics.downloadedFiles)
        assertEquals(25f, metrics.ulFilePercent, 0.01f)

        val tickAfterRestart = scheduler.rankAndPlan(
            torrentId = torrent.id,
            files = afterRestartFiles,
            fileProgress = longArrayOf(0L, 120L * mb, 0L, 0L), // local file 0 deleted -> 0L on disk
            totalDownloadSpeedBps = 3L * mb,
            seeds = 6,
            peers = 10,
            windowSize = 4,
            fastestFirstEnabled = false,
            sandboxFillRatio = 0.20f,
            nowMs = 60_000L
        )
        assertEquals(Priority.IGNORE, tickAfterRestart.priorityArray[0])
        assertEquals(Priority.DEFAULT, tickAfterRestart.priorityArray[1])
    }

    @Test
    fun completionNotifier_burstKeepsOnlyNewestFiveWithoutCrashing() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        CompletionNotifier.clearAll(ctx)

        repeat(15) { i ->
            CompletionNotifier.notifyCompleted(ctx, "Galii Air Drive", "Uploaded file #$i")
        }

        val prefs = ctx.getSharedPreferences("completion_notif_prefs", Context.MODE_PRIVATE)
        val storedIds = prefs.getString("active_notif_ids", "").orEmpty()
            .split(',')
            .filter { it.isNotBlank() }
        assertEquals(CompletionNotifier.MAX_COMPLETED_HISTORY, storedIds.size)

        CompletionNotifier.clearAll(ctx)
        val afterClear = prefs.getString("active_notif_ids", "").orEmpty()
        assertTrue(afterClear.isEmpty())
    }

    @Test
    fun reconcileWorker_sanitizesPathEdgeCasesAndEnqueuesSafely() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val weirdTorrent = makeTorrent(name = "  Bad:Name*/With?Chars..  ")
        val rootPath = ReconcileWorker.buildTorrentRootRemotePath(weirdTorrent)
        assertFalse(rootPath.contains('*'))
        assertFalse(rootPath.contains('?'))
        assertFalse(rootPath.contains(':'))

        val traversalFile = makeFile(
            index = 0,
            name = "ep1.mkv",
            relativePath = "../../etc/passwd"
        )
        val safeRel = ReconcileWorker.normalizeRelativeForTorrent(weirdTorrent, traversalFile)
        assertFalse(safeRel.contains(".."))

        // WorkManager is not initialized in plain Robolectric context -> enqueue must not crash
        ReconcileWorker.enqueue(ctx, weirdTorrent.id)
    }
}
