package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.PreferencesRepository
import com.example.torrent.SandboxLimitMode
import com.example.torrent.SandboxPressureLevel
import com.example.torrent.SandboxStoragePolicy
import com.example.torrent.TraditionalScheduler
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SafeHeadroomAndFixedAllocationTest {

    private val gb = SandboxStoragePolicy.GIB
    private val mb = SandboxStoragePolicy.MIB

    // =========================================================================
    // 1. User-Configurable Safe Headroom Tests
    // =========================================================================

    @Test
    fun safeHeadroom_defaultValueUsesMandatoryDeviceProfileFloor() {
        val standardFloor = 768L * mb
        val ultraLightFloor = 1024L * mb

        assertEquals(standardFloor, SandboxStoragePolicy.resolveProtectedReserveBytes(0, standardFloor))
        assertEquals(ultraLightFloor, SandboxStoragePolicy.resolveProtectedReserveBytes(0, ultraLightFloor))

        val validation = SandboxStoragePolicy.validateSafeHeadroom(
            configuredSafeHeadroomMb = 0,
            mandatoryFloorBytes = ultraLightFloor,
            availablePhysicalStorageBytes = 12L * gb,
            totalPhoneStorageBytes = 24L * gb
        )
        assertEquals(ultraLightFloor, validation.effectiveReserveBytes)
        assertFalse(validation.isClampedToFloor)
        assertFalse(validation.exceedsAvailablePhysicalStorage)
        assertNull(validation.warningMessage)
    }

    @Test
    fun safeHeadroom_persistsCustomValueAcrossRestartSimulation() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val repo1 = PreferencesRepository(ctx)

        // Set 5 GB Safe Headroom independently of sandbox allocation
        repo1.applySandboxStoragePolicy(SandboxLimitMode.MANUAL.name, 10240)
        repo1.setSafeHeadroomMb(5120)

        val beforeRestart = repo1.preferences.first()
        assertEquals(5120, beforeRestart.safeHeadroomMb)
        assertEquals(10240, beforeRestart.torrentSandboxCapMb)

        // Simulate app restart with a fresh PreferencesRepository instance
        val repo2 = PreferencesRepository(ctx)
        val afterRestart = repo2.preferences.first()
        assertEquals(5120, afterRestart.safeHeadroomMb)
        assertEquals(10240, afterRestart.torrentSandboxCapMb)

        // Reset back to default (0) does not affect manual allocation
        repo2.setSafeHeadroomMb(0)
        val afterReset = repo2.preferences.first()
        assertEquals(0, afterReset.safeHeadroomMb)
        assertEquals(10240, afterReset.torrentSandboxCapMb)
    }

    @Test
    fun safeHeadroom_increasingAndDecreasingUpdatesRemainingCapacityWithoutChangingSavedAllocation() {
        val total = 24L * gb
        val free = 12L * gb
        val used = 2L * gb
        val configuredMb = 10240 // 10 GB

        val lowHeadroom = SandboxStoragePolicy.computeSnapshot(
            mode = SandboxLimitMode.MANUAL,
            manualLimitMb = configuredMb,
            totalPhoneStorageBytes = total,
            availablePhysicalStorageBytes = free,
            currentSandboxUsageBytes = used,
            protectedReserveBytes = SandboxStoragePolicy.resolveProtectedReserveBytes(2048, 1L * gb),
            mandatorySafetyFloorBytes = 1L * gb
        )
        // physicalSafe = 12 + 2 - 2 = 12 GB >= 10 GB -> effective = 10 GB
        assertEquals(10L * gb, lowHeadroom.configuredLimitBytes)
        assertEquals(10L * gb, lowHeadroom.effectiveLimitBytes)
        assertEquals(2L * gb, lowHeadroom.protectedReserveBytes)
        assertEquals(8L * gb, lowHeadroom.remainingSandboxCapacityBytes)

        // Increase Safe Headroom to 8 GB
        val highHeadroom = SandboxStoragePolicy.computeSnapshot(
            mode = SandboxLimitMode.MANUAL,
            manualLimitMb = configuredMb,
            totalPhoneStorageBytes = total,
            availablePhysicalStorageBytes = free,
            currentSandboxUsageBytes = used,
            protectedReserveBytes = SandboxStoragePolicy.resolveProtectedReserveBytes(8192, 1L * gb),
            mandatorySafetyFloorBytes = 1L * gb
        )
        // physicalSafe = 12 + 2 - 8 = 6 GB < 10 GB -> effective temporarily capped to 6 GB
        assertEquals(10L * gb, highHeadroom.configuredLimitBytes)
        assertEquals(6L * gb, highHeadroom.effectiveLimitBytes)
        assertEquals(8L * gb, highHeadroom.protectedReserveBytes)
        assertEquals(4L * gb, highHeadroom.remainingSandboxCapacityBytes)
        assertTrue(highHeadroom.cappedByPhysicalStorage)
        assertFalse(highHeadroom.isConfiguredLimitPhysicallySafe)

        // Decrease Safe Headroom to 4 GB -> restores full 10 GB effective allocation
        val reducedHeadroom = SandboxStoragePolicy.computeSnapshot(
            mode = SandboxLimitMode.MANUAL,
            manualLimitMb = configuredMb,
            totalPhoneStorageBytes = total,
            availablePhysicalStorageBytes = free,
            currentSandboxUsageBytes = used,
            protectedReserveBytes = SandboxStoragePolicy.resolveProtectedReserveBytes(4096, 1L * gb),
            mandatorySafetyFloorBytes = 1L * gb
        )
        // physicalSafe = 12 + 2 - 4 = 10 GB
        assertEquals(10L * gb, reducedHeadroom.configuredLimitBytes)
        assertEquals(10L * gb, reducedHeadroom.effectiveLimitBytes)
        assertEquals(4L * gb, reducedHeadroom.protectedReserveBytes)
        assertTrue(reducedHeadroom.isConfiguredLimitPhysicallySafe)
    }

    @Test
    fun safeHeadroom_cannotDisableMandatoryPhysicalSafetyFloor() {
        val mandatoryFloor = 1024L * mb // 1 GB
        val resolvedLow = SandboxStoragePolicy.resolveProtectedReserveBytes(
            configuredSafeHeadroomMb = 256,
            mandatoryFloorBytes = mandatoryFloor
        )
        assertEquals(mandatoryFloor, resolvedLow)

        val validation = SandboxStoragePolicy.validateSafeHeadroom(
            configuredSafeHeadroomMb = 512,
            mandatoryFloorBytes = mandatoryFloor,
            availablePhysicalStorageBytes = 10L * gb,
            totalPhoneStorageBytes = 32L * gb
        )
        assertEquals(mandatoryFloor, validation.effectiveReserveBytes)
        assertTrue(validation.isClampedToFloor)
        assertNotNull(validation.warningMessage)
    }

    @Test
    fun safeHeadroom_validatesAgainstAvailableAndTotalPhysicalStorage() {
        val overFree = SandboxStoragePolicy.validateSafeHeadroom(
            configuredSafeHeadroomMb = 10240, // 10 GB
            mandatoryFloorBytes = 1L * gb,
            availablePhysicalStorageBytes = 8L * gb,
            totalPhoneStorageBytes = 24L * gb
        )
        assertTrue(overFree.exceedsAvailablePhysicalStorage)
        assertFalse(overFree.exceedsTotalStorage)
        assertNotNull(overFree.warningMessage)

        val overTotal = SandboxStoragePolicy.validateSafeHeadroom(
            configuredSafeHeadroomMb = 20480, // 20 GB
            mandatoryFloorBytes = 1L * gb,
            availablePhysicalStorageBytes = 12L * gb,
            totalPhoneStorageBytes = 16L * gb
        )
        assertTrue(overTotal.exceedsTotalStorage)
        assertNotNull(overTotal.warningMessage)
    }

    @Test
    fun safeHeadroom_appliesToBothSequentialAndTraditionalProfiles() {
        val configuredReserve = SandboxStoragePolicy.resolveProtectedReserveBytes(5120, 1L * gb) // 5 GB
        val freeDisk = 7L * gb
        val sandboxUsed = 1L * gb
        val cap = 10L * gb

        // Traditional profile budget respects custom Safe Headroom (7 - 5 = 2 GB, not 10 - 1 = 9 GB)
        val traditionalBudget = TraditionalScheduler.computeAvailableBudgetBytes(
            capBytes = cap,
            sandboxBytes = sandboxUsed,
            freeDiskBytes = freeDisk,
            minFreeReserveBytes = configuredReserve,
            pendingPieceWriteBytes = 64L * mb
        )
        assertEquals(2L * gb - 64L * mb, traditionalBudget)

        // Sequential profile snapshot & PAUSED_CAP recovery respect the exact same Safe Headroom
        val seqSnapshot = SandboxStoragePolicy.computeSnapshot(
            mode = SandboxLimitMode.MANUAL,
            manualLimitMb = 10240,
            totalPhoneStorageBytes = 24L * gb,
            availablePhysicalStorageBytes = freeDisk,
            currentSandboxUsageBytes = sandboxUsed,
            protectedReserveBytes = configuredReserve,
            pendingPieceWriteBytes = 64L * mb,
            mandatorySafetyFloorBytes = 1L * gb
        )
        assertEquals(2L * gb - 64L * mb, seqSnapshot.remainingSandboxCapacityBytes)
        assertTrue(
            SandboxStoragePolicy.canResumeFromPausedCap(
                snapshot = seqSnapshot,
                criticallyLowDisk = false,
                hasRamHold = false,
                freeDiskBytesAvailable = freeDisk
            )
        )

        // If free disk drops below the custom 5 GB Safe Headroom, recovery is blocked safely
        val blockedSnapshot = SandboxStoragePolicy.computeSnapshot(
            mode = SandboxLimitMode.MANUAL,
            manualLimitMb = 10240,
            totalPhoneStorageBytes = 24L * gb,
            availablePhysicalStorageBytes = 4L * gb,
            currentSandboxUsageBytes = sandboxUsed,
            protectedReserveBytes = configuredReserve,
            pendingPieceWriteBytes = 64L * mb,
            mandatorySafetyFloorBytes = 1L * gb
        )
        assertEquals(0L, blockedSnapshot.remainingSandboxCapacityBytes)
        assertFalse(
            SandboxStoragePolicy.canResumeFromPausedCap(
                snapshot = blockedSnapshot,
                criticallyLowDisk = false,
                hasRamHold = false,
                freeDiskBytesAvailable = 4L * gb
            )
        )
    }

    // =========================================================================
    // 2. Fixed Manual Sandbox Storage Allocation Tests
    // =========================================================================

    @Test
    fun fixedAllocation_retains10GbAcrossRestartAndNeverAutoResizesWithFreeSpace() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val repo1 = PreferencesRepository(ctx)
        repo1.applySandboxStoragePolicy(SandboxLimitMode.MANUAL.name, 10240) // 10 GB
        repo1.setSafeHeadroomMb(1024) // 1 GB

        // Reload to simulate app restart
        val repo2 = PreferencesRepository(ctx)
        val prefs = repo2.preferences.first()
        assertEquals(SandboxLimitMode.MANUAL, prefs.sandboxLimitModeEnum)
        assertEquals(10240, prefs.torrentSandboxCapMb)
        assertEquals(10, prefs.torrentSandboxCapGb)

        val reserveBytes = SandboxStoragePolicy.resolveProtectedReserveBytes(prefs.safeHeadroomMb, 1L * gb)

        // Scenario A: 24 GB total, 12 GB free -> configured stays 10 GB, effective = 10 GB
        val with12GbFree = SandboxStoragePolicy.computeSnapshot(
            mode = prefs.sandboxLimitModeEnum,
            manualLimitMb = prefs.torrentSandboxCapMb,
            totalPhoneStorageBytes = 24L * gb,
            availablePhysicalStorageBytes = 12L * gb,
            currentSandboxUsageBytes = 0L,
            protectedReserveBytes = reserveBytes,
            mandatorySafetyFloorBytes = 1L * gb
        )
        assertEquals(10L * gb, with12GbFree.configuredLimitBytes)
        assertEquals(10L * gb, with12GbFree.effectiveLimitBytes)
        assertTrue(with12GbFree.isConfiguredLimitPhysicallySafe)

        // Scenario B: free drops from 12 GB to 8 GB -> configured STILL 10 GB, effective safely limited to 7 GB
        val with8GbFree = SandboxStoragePolicy.computeSnapshot(
            mode = prefs.sandboxLimitModeEnum,
            manualLimitMb = prefs.torrentSandboxCapMb,
            totalPhoneStorageBytes = 24L * gb,
            availablePhysicalStorageBytes = 8L * gb,
            currentSandboxUsageBytes = 0L,
            protectedReserveBytes = reserveBytes,
            mandatorySafetyFloorBytes = 1L * gb
        )
        assertEquals(10L * gb, with8GbFree.configuredLimitBytes)
        assertEquals(7L * gb, with8GbFree.effectiveLimitBytes)
        assertTrue(with8GbFree.cappedByPhysicalStorage)
        assertFalse(with8GbFree.isConfiguredLimitPhysicallySafe)

        // Scenario C: free grows to 15 GB and 20 GB -> configured AND effective cap strictly stay 10 GB
        val with15GbFree = SandboxStoragePolicy.computeSnapshot(
            mode = prefs.sandboxLimitModeEnum,
            manualLimitMb = prefs.torrentSandboxCapMb,
            totalPhoneStorageBytes = 24L * gb,
            availablePhysicalStorageBytes = 15L * gb,
            currentSandboxUsageBytes = 0L,
            protectedReserveBytes = reserveBytes,
            mandatorySafetyFloorBytes = 1L * gb
        )
        val with20GbFree = SandboxStoragePolicy.computeSnapshot(
            mode = prefs.sandboxLimitModeEnum,
            manualLimitMb = prefs.torrentSandboxCapMb,
            totalPhoneStorageBytes = 24L * gb,
            availablePhysicalStorageBytes = 20L * gb,
            currentSandboxUsageBytes = 0L,
            protectedReserveBytes = reserveBytes,
            mandatorySafetyFloorBytes = 1L * gb
        )
        assertEquals(10L * gb, with15GbFree.configuredLimitBytes)
        assertEquals(10L * gb, with15GbFree.effectiveLimitBytes)
        assertTrue(with15GbFree.isConfiguredLimitPhysicallySafe)
        assertEquals(10L * gb, with20GbFree.configuredLimitBytes)
        assertEquals(10L * gb, with20GbFree.effectiveLimitBytes)
    }

    @Test
    fun fixedAllocation_simultaneousDownloadUploadReclamationAndAutoRecovery() {
        val reserve = 1L * gb
        val pending = 0L

        // 10 GB allocation, 6 GB occupied -> 4 GB remaining
        val active = SandboxStoragePolicy.computeSnapshot(
            mode = SandboxLimitMode.MANUAL,
            manualLimitMb = 10240,
            totalPhoneStorageBytes = 24L * gb,
            availablePhysicalStorageBytes = 12L * gb,
            currentSandboxUsageBytes = 6L * gb,
            protectedReserveBytes = reserve,
            pendingPieceWriteBytes = pending
        )
        assertEquals(10L * gb, active.configuredLimitBytes)
        assertEquals(6L * gb, active.currentSandboxUsageBytes)
        assertEquals(4L * gb, active.remainingSandboxCapacityBytes)

        // Sandbox fills to 9.5 GB (past 92% pause threshold = 9.2 GB) while uploaded files are NOT yet cleaned up
        val beforeCleanup = SandboxStoragePolicy.computeSnapshot(
            mode = SandboxLimitMode.MANUAL,
            manualLimitMb = 10240,
            totalPhoneStorageBytes = 24L * gb,
            availablePhysicalStorageBytes = 8500L * mb,
            currentSandboxUsageBytes = 9728L * mb, // 9.5 GB
            protectedReserveBytes = reserve,
            pendingPieceWriteBytes = pending
        )
        assertTrue(beforeCleanup.currentSandboxUsageBytes >= beforeCleanup.pauseThresholdBytes)
        assertFalse(
            SandboxStoragePolicy.canResumeFromPausedCap(
                snapshot = beforeCleanup,
                criticallyLowDisk = false,
                hasRamHold = false,
                freeDiskBytesAvailable = 8500L * mb
            )
        )

        // After remote verification and local deletion reclaim 2.5 GB -> usage drops to 7.0 GB (<= 8.0 GB resume threshold)
        val afterCleanup = SandboxStoragePolicy.computeSnapshot(
            mode = SandboxLimitMode.MANUAL,
            manualLimitMb = 10240,
            totalPhoneStorageBytes = 24L * gb,
            availablePhysicalStorageBytes = 11L * gb,
            currentSandboxUsageBytes = 7L * gb,
            protectedReserveBytes = reserve,
            pendingPieceWriteBytes = pending
        )
        assertEquals(3L * gb, afterCleanup.remainingSandboxCapacityBytes)
        assertEquals(SandboxPressureLevel.ELEVATED, afterCleanup.pressureLevel)
        assertTrue(
            SandboxStoragePolicy.canResumeFromPausedCap(
                snapshot = afterCleanup,
                criticallyLowDisk = false,
                hasRamHold = false,
                freeDiskBytesAvailable = 11L * gb
            )
        )
    }

    @Test
    fun fixedAllocation_manualIncreaseAndDecreaseRespectsExistingFiles() {
        // Decreasing manually from 10 GB to 5 GB when 6 GB is occupied flags warning with 0 remaining capacity
        val decreased = SandboxStoragePolicy.computeSnapshot(
            mode = SandboxLimitMode.MANUAL,
            manualLimitMb = 5120,
            totalPhoneStorageBytes = 24L * gb,
            availablePhysicalStorageBytes = 12L * gb,
            currentSandboxUsageBytes = 6L * gb,
            protectedReserveBytes = 1L * gb
        )
        assertEquals(5L * gb, decreased.configuredLimitBytes)
        assertEquals(5L * gb, decreased.effectiveLimitBytes)
        assertTrue(decreased.isBelowCurrentUsage)
        assertEquals(0L, decreased.remainingSandboxCapacityBytes)
        assertTrue(decreased.explanation.contains("kept intact", ignoreCase = true))

        // Increasing manually to 15 GB when phone has 20 GB free restores 9 GB remaining capacity
        val increased = SandboxStoragePolicy.computeSnapshot(
            mode = SandboxLimitMode.MANUAL,
            manualLimitMb = 15360,
            totalPhoneStorageBytes = 32L * gb,
            availablePhysicalStorageBytes = 20L * gb,
            currentSandboxUsageBytes = 6L * gb,
            protectedReserveBytes = 1L * gb
        )
        assertEquals(15L * gb, increased.configuredLimitBytes)
        assertEquals(15L * gb, increased.effectiveLimitBytes)
        assertFalse(increased.isBelowCurrentUsage)
        assertEquals(9L * gb, increased.remainingSandboxCapacityBytes)
    }
}
