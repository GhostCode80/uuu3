package com.example

import com.example.data.AppPreferences
import com.example.data.FileLifecycleStage
import com.example.data.TorrentFileEntity
import com.example.data.TorrentFilePriority
import com.example.diagnostics.AppEvent
import com.example.diagnostics.EventCategory
import com.example.diagnostics.EventLevel
import com.example.protocol.TeraBoxCloudProvider
import com.example.torrent.PieceSelectionStrategy
import com.example.torrent.SrtfScheduler
import com.example.torrent.TorrentCloudService
import com.example.torrent.TraditionalScheduler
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
class AdaptiveTraditionalSchedulerTest {

    private val mb = 1024L * 1024L
    private val gb = 1024L * mb

    private fun sampleFile(
        index: Int,
        name: String = "ep_$index.mkv",
        sizeBytes: Long = 200L * mb,
        downloadedBytes: Long = 0L,
        priority: TorrentFilePriority = TorrentFilePriority.NORMAL,
        stage: FileLifecycleStage = FileLifecycleStage.DISCOVERED,
        cloudUploaded: Boolean = false,
        quarantined: Boolean = false,
        remoteConflict: Boolean = false,
        isPaddingFile: Boolean = false
    ) = TorrentFileEntity(
        id = "t_adapt::$index",
        torrentId = "t_adapt",
        fileIndex = index,
        relativePath = name,
        fileName = name,
        sizeBytes = sizeBytes,
        downloadedBytes = downloadedBytes,
        priority = priority.name,
        cloudUploaded = cloudUploaded,
        quarantined = quarantined,
        remoteConflict = remoteConflict,
        isPaddingFile = isPaddingFile,
        stage = stage.name
    )

    private fun adaptiveConfig(
        fillRatio: Float,
        configuredMax: Int = 0,
        enabled: Boolean = true,
        isLargeCapActive: Boolean = true,
        downloadToCloud: Boolean = true,
        policy: TraditionalScheduler.AdaptivePolicy = TraditionalScheduler.AdaptivePolicy(
            enabled = enabled,
            lowThresholdRatio = 0.60f,
            highThresholdRatio = 0.80f,
            lowLimit = 6,
            midLimit = 2,
            highLimit = 1
        )
    ) = TraditionalScheduler.Config(
        maxSimultaneousFiles = configuredMax,
        pieceSelection = PieceSelectionStrategy.RAREST_FIRST,
        downloadToCloud = downloadToCloud,
        targetIsTeraBox = true,
        skipSidecarMetadata = false,
        isLargeCapActive = isLargeCapActive,
        sandboxFillRatio = fillRatio,
        adaptivePolicy = policy
    )

    // --- Threshold Transitions & Recovery ---

    @Test
    fun adaptiveThresholdsApplyExactLimitsAcrossUtilizationBands() {
        val files = (0 until 148).map { sampleFile(it) }

        val below60 = TraditionalScheduler.plan(files, emptySet(), adaptiveConfig(fillRatio = 0.59f))
        assertTrue(below60.adaptiveActive)
        assertEquals(TraditionalScheduler.PressureTier.NORMAL, below60.pressureTier)
        assertEquals(6, below60.effectiveMaxFiles)
        assertEquals(6, below60.activeFileIndices.size)
        assertEquals(0, below60.configuredMaxFiles)

        val at60 = TraditionalScheduler.plan(files, emptySet(), adaptiveConfig(fillRatio = 0.60f))
        assertEquals(TraditionalScheduler.PressureTier.ELEVATED, at60.pressureTier)
        assertEquals(2, at60.effectiveMaxFiles)
        assertEquals(2, at60.activeFileIndices.size)

        val at79 = TraditionalScheduler.plan(files, emptySet(), adaptiveConfig(fillRatio = 0.79f))
        assertEquals(TraditionalScheduler.PressureTier.ELEVATED, at79.pressureTier)
        assertEquals(2, at79.effectiveMaxFiles)
        assertEquals(2, at79.activeFileIndices.size)

        val at80 = TraditionalScheduler.plan(files, emptySet(), adaptiveConfig(fillRatio = 0.80f))
        assertEquals(TraditionalScheduler.PressureTier.HIGH, at80.pressureTier)
        assertEquals(1, at80.effectiveMaxFiles)
        assertEquals(1, at80.activeFileIndices.size)

        val at100 = TraditionalScheduler.plan(files, emptySet(), adaptiveConfig(fillRatio = 1.0f))
        assertEquals(TraditionalScheduler.PressureTier.HIGH, at100.pressureTier)
        assertEquals(1, at100.effectiveMaxFiles)
        assertEquals(1, at100.activeFileIndices.size)

        // Recovery: after cleanup frees space back to 45%, window automatically expands back to 6
        val recovered = TraditionalScheduler.plan(
            files,
            emptySet(),
            adaptiveConfig(fillRatio = 0.45f),
            previousActiveIndices = at80.activeFileIndices
        )
        assertEquals(TraditionalScheduler.PressureTier.NORMAL, recovered.pressureTier)
        assertEquals(6, recovered.effectiveMaxFiles)
        assertEquals(6, recovered.activeFileIndices.size)
        assertTrue(recovered.activeFileIndices.containsAll(at80.activeFileIndices))
    }

    @Test
    fun adaptiveDisabledOrNonLargeOrDeviceOnlyPreservesUnlimitedBehavior() {
        val files = (0 until 20).map { sampleFile(it) }

        val disabled = TraditionalScheduler.plan(files, emptySet(), adaptiveConfig(fillRatio = 0.90f, enabled = false))
        assertFalse(disabled.adaptiveActive)
        assertEquals(TraditionalScheduler.PressureTier.NONE, disabled.pressureTier)
        assertEquals(20, disabled.activeFileIndices.size)

        val notLargeCap = TraditionalScheduler.plan(files, emptySet(), adaptiveConfig(fillRatio = 0.90f, isLargeCapActive = false))
        assertFalse(notLargeCap.adaptiveActive)
        assertEquals(20, notLargeCap.activeFileIndices.size)

        val deviceOnly = TraditionalScheduler.plan(files, emptySet(), adaptiveConfig(fillRatio = 0.90f, downloadToCloud = false))
        assertFalse(deviceOnly.adaptiveActive)
        assertEquals(20, deviceOnly.activeFileIndices.size)
    }

    @Test
    fun stricterUserLimitIsRespectedAndNeverOverwritten() {
        val files = (0 until 12).map { sampleFile(it) }

        // User set 2, adaptive LOW allows 6 -> effective must be 2, configured stays 2
        val low = TraditionalScheduler.plan(files, emptySet(), adaptiveConfig(fillRatio = 0.30f, configuredMax = 2))
        assertEquals(2, low.configuredMaxFiles)
        assertEquals(2, low.effectiveMaxFiles)
        assertEquals(2, low.activeFileIndices.size)

        // At 85% adaptive HIGH imposes 1 -> effective drops to 1, configured remains 2
        val high = TraditionalScheduler.plan(files, emptySet(), adaptiveConfig(fillRatio = 0.85f, configuredMax = 2))
        assertEquals(2, high.configuredMaxFiles)
        assertEquals(1, high.effectiveMaxFiles)
        assertEquals(1, high.activeFileIndices.size)
    }

    @Test
    fun customConfiguredThresholdsAndLimitsAreHonored() {
        val files = (0 until 15).map { sampleFile(it) }
        val customPolicy = TraditionalScheduler.AdaptivePolicy(
            enabled = true,
            lowThresholdRatio = 0.50f,
            highThresholdRatio = 0.70f,
            lowLimit = 8,
            midLimit = 3,
            highLimit = 1
        )
        assertEquals(8, TraditionalScheduler.plan(files, emptySet(), adaptiveConfig(0.49f, policy = customPolicy)).activeFileIndices.size)
        assertEquals(3, TraditionalScheduler.plan(files, emptySet(), adaptiveConfig(0.50f, policy = customPolicy)).activeFileIndices.size)
        assertEquals(1, TraditionalScheduler.plan(files, emptySet(), adaptiveConfig(0.70f, policy = customPolicy)).activeFileIndices.size)
    }

    // --- File Selection Priority & Anti-Thrashing ---

    @Test
    fun selectionPrioritizesStartedHighestRatioSmallestRemainingAndAvoidsRotation() {
        val files = listOf(
            sampleFile(0, sizeBytes = 100L * mb, downloadedBytes = 0L),
            sampleFile(1, sizeBytes = 200L * mb, downloadedBytes = 100L * mb), // 50%, 100MB left
            sampleFile(2, sizeBytes = 100L * mb, downloadedBytes = 80L * mb),  // 80%, 20MB left
            sampleFile(3, sizeBytes = 100L * mb, downloadedBytes = 80L * mb),  // 80%, 20MB left
            sampleFile(4, sizeBytes = 200L * mb, downloadedBytes = 160L * mb), // 80%, 40MB left
            sampleFile(5, stage = FileLifecycleStage.REMOTE_VERIFIED, downloadedBytes = 180L * mb),
            sampleFile(6, quarantined = true, downloadedBytes = 190L * mb),
            sampleFile(7, isPaddingFile = true, downloadedBytes = 190L * mb),
            sampleFile(8, priority = TorrentFilePriority.SKIP, downloadedBytes = 190L * mb),
            sampleFile(9, sizeBytes = TeraBoxCloudProvider.MAX_SINGLE_FILE_BYTES + 1L, downloadedBytes = 100L * mb)
        )

        // With previousActive = {3}, file 3 must stay selected over file 2 (same ratio & remaining bytes)
        val highPlan = TraditionalScheduler.plan(
            files = files,
            uploadedLedgerIndices = emptySet(),
            config = adaptiveConfig(fillRatio = 0.85f),
            previousActiveIndices = setOf(3)
        )
        assertEquals(setOf(3), highPlan.activeFileIndices)
        assertFalse(highPlan.selectionChanged)

        // Without previousActive, file 2 beats file 4 (same 80% ratio, smaller remaining bytes)
        val midPlan = TraditionalScheduler.plan(
            files = files,
            uploadedLedgerIndices = emptySet(),
            config = adaptiveConfig(fillRatio = 0.65f),
            previousActiveIndices = emptySet()
        )
        assertEquals(setOf(2, 3), midPlan.activeFileIndices)
        assertTrue(midPlan.selectionChanged)
        assertEquals(setOf(2, 3), midPlan.addedActiveIndices)

        // Ineligible files 5..9 must always be IGNORE
        for (idx in 5..9) {
            assertEquals(Priority.IGNORE, midPlan.priorities[idx])
        }
    }

    // --- ETA & Physical Completion Ordering ---

    @Test
    fun etaCalculationReturnsUnavailableWhenSpeedOrRemainingUnknown() {
        assertEquals(-1L, TraditionalScheduler.calculateEtaSeconds(remainingBytes = 0L, downloadSpeedBps = 1_000_000L))
        assertEquals(-1L, TraditionalScheduler.calculateEtaSeconds(remainingBytes = 10_000_000L, downloadSpeedBps = 0L))
        assertEquals(-1L, TraditionalScheduler.calculateEtaSeconds(remainingBytes = 10_000_000L, downloadSpeedBps = -500L))
        assertEquals(10L, TraditionalScheduler.calculateEtaSeconds(remainingBytes = 10_000_000L, downloadSpeedBps = 1_000_000L))
        // Ceiling rounds up partial seconds cleanly
        assertEquals(11L, TraditionalScheduler.calculateEtaSeconds(remainingBytes = 10_000_001L, downloadSpeedBps = 1_000_000L))
        assertEquals(1L, TraditionalScheduler.calculateEtaSeconds(remainingBytes = 1L, downloadSpeedBps = 2_000_000L))
    }

    @Test
    fun physicalCompletionCheckHandlesNormalPendingFlushMissingAndZeroByteFiles() {
        assertTrue(TraditionalScheduler.isPhysicallyComplete(exists = true, actualLengthBytes = 1024L, expectedSizeBytes = 1024L))
        assertTrue(TraditionalScheduler.isPhysicallyComplete(exists = true, actualLengthBytes = 2048L, expectedSizeBytes = 1024L))
        // Alert arrived before disk flush finished -> must NOT mark DOWNLOAD_COMPLETE
        assertFalse(TraditionalScheduler.isPhysicallyComplete(exists = true, actualLengthBytes = 512L, expectedSizeBytes = 1024L))
        assertFalse(TraditionalScheduler.isPhysicallyComplete(exists = false, actualLengthBytes = 0L, expectedSizeBytes = 1024L))
        // 0-byte files handled explicitly
        assertTrue(TraditionalScheduler.isPhysicallyComplete(exists = true, actualLengthBytes = 0L, expectedSizeBytes = 0L))
        assertFalse(TraditionalScheduler.isPhysicallyComplete(exists = true, actualLengthBytes = 12L, expectedSizeBytes = 0L))
    }

    // --- Sandbox Pressure & Recovery Scenarios ---

    @Test
    fun largeTorrentAt89PercentWithZeroCompletedFilesFocusesOnOneFileWithoutDeadlock() {
        val files = (0 until 148).map { idx ->
            sampleFile(
                index = idx,
                sizeBytes = 200L * mb,
                downloadedBytes = if (idx == 42) 150L * mb else 10L * mb
            )
        }
        val plan = TraditionalScheduler.plan(
            files = files,
            uploadedLedgerIndices = emptySet(),
            config = adaptiveConfig(fillRatio = 0.89f)
        )
        assertEquals(setOf(42), plan.activeFileIndices)
        assertEquals(50L * mb, plan.remainingActiveBytes)

        // With 0 completed files waiting to upload, shouldPauseForUploadBuffer stays false so file 42 finishes
        assertFalse(
            TorrentCloudService.shouldPauseForUploadBuffer(
                sandboxBytes = 2050L * mb,
                pauseThreshold = 2L * gb,
                isLargeTorrentCapActive = true,
                hasCompletedPendingUploadOrCleanup = false
            )
        )
        // Once file 42 completes, pause triggers at 2 GB cap until upload + safe delete free space
        assertTrue(
            TorrentCloudService.shouldPauseForUploadBuffer(
                sandboxBytes = 2050L * mb,
                pauseThreshold = 2L * gb,
                isLargeTorrentCapActive = true,
                hasCompletedPendingUploadOrCleanup = true
            )
        )
        // After cleanup drops sandbox below 1.6 GB resume threshold, pause clears
        assertFalse(
            TorrentCloudService.shouldPauseForUploadBuffer(
                sandboxBytes = 1550L * mb,
                pauseThreshold = 2L * gb,
                isLargeTorrentCapActive = true,
                hasCompletedPendingUploadOrCleanup = false
            )
        )
    }

    @Test
    fun physicalLowDiskReserveBoundsEffectiveBufferCap() {
        val thresholds = TorrentCloudService.computeEffectiveBufferThresholds(
            hasLargeCloudTorrent = true,
            userCapBytes = 6656L * mb,
            freeDiskBytes = 1000L * mb,
            sandboxBytes = 900L * mb,
            minFreeReserveBytes = 512L * mb
        )
        assertTrue(thresholds.isLargeTorrentCapActive)
        assertTrue(thresholds.capBytes < 2L * gb)
        assertTrue(thresholds.resumeThreshold < thresholds.pauseThreshold)
    }

    // --- Preferences & Diagnostics Tags & Sequential Regression ---

    @Test
    fun appPreferencesAdaptiveDefaultsMatchSpec() {
        val prefs = AppPreferences()
        assertTrue(prefs.traditionalAdaptiveBufferEnabled)
        assertEquals(60, prefs.traditionalAdaptiveLowThresholdPct)
        assertEquals(80, prefs.traditionalAdaptiveHighThresholdPct)
        assertEquals(6, prefs.traditionalAdaptiveLowLimit)
        assertEquals(2, prefs.traditionalAdaptiveMidLimit)
        assertEquals(1, prefs.traditionalAdaptiveHighLimit)
        val policy = prefs.traditionalAdaptivePolicy
        assertTrue(policy.enabled)
        assertEquals(0.60f, policy.safeLowThreshold, 0.001f)
        assertEquals(0.80f, policy.safeHighThreshold, 0.001f)
        assertEquals(6, policy.safeLowLimit)
        assertEquals(2, policy.safeMidLimit)
        assertEquals(1, policy.safeHighLimit)
    }

    @Test
    fun eventLoggerIncludesNewAdaptiveStructuredTags() {
        val expected = listOf(
            EventCategory.ADAPTIVE_SCHEDULER to "ADAPTIVE_SCHEDULER",
            EventCategory.SANDBOX_PRESSURE to "SANDBOX_PRESSURE",
            EventCategory.FILE_SELECTION to "FILE_SELECTION"
        )
        for ((category, tag) in expected) {
            val line = AppEvent(
                id = 1L,
                timestampMs = 1_700_000_000_000L,
                level = EventLevel.INFO,
                category = category,
                message = "diagnostic"
            ).formattedLine()
            assertTrue("Expected [$tag] in '$line'", line.contains("[$tag]"))
        }
    }

    @Test
    fun sequentialSchedulerUnchangedUnderHighSandboxPressure() {
        val scheduler = SrtfScheduler()
        val files = listOf(
            sampleFile(0, sizeBytes = 400L * mb),
            sampleFile(1, sizeBytes = 400L * mb),
            sampleFile(2, sizeBytes = 400L * mb)
        )
        val result = scheduler.rankAndPlan(
            torrentId = "seq_reg",
            files = files,
            fileProgress = longArrayOf(0L, 0L, 0L),
            totalDownloadSpeedBps = 1_500_000L,
            seeds = 4,
            peers = 8,
            windowSize = 2,
            fastestFirstEnabled = false,
            sandboxFillRatio = 0.85f,
            isTeraBoxTarget = true,
            skipSidecarMetadata = true,
            downloadSubtitlesLast = true,
            nowMs = 5_000L
        )
        assertEquals(1, result.windowDecision.effectiveWindow)
        assertTrue(result.priorityArray[0].swig() > Priority.IGNORE.swig())
        assertEquals(Priority.IGNORE, result.priorityArray[1])
        assertEquals(Priority.IGNORE, result.priorityArray[2])
    }
}
