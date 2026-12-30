package com.example

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.example.data.PreferencesRepository
import com.example.receiver.BootCompletedReceiver
import com.example.torrent.BootRecoveryDecision
import com.example.torrent.BootRecoveryPolicy
import com.example.torrent.TorrentEngineProfile
import com.example.workers.TorrentFileUploadWorker
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AlwaysActiveAndBootRecoveryTest {

    @Test
    fun brandingAndIdentity_configuredAsSeparateGaliiAirDriwApp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("Water Drive Live", ctx.getString(R.string.app_name))
        assertEquals("Water Drive Live Storage", ctx.getString(R.string.provider_label))
        assertEquals("com.aistudio.waterdrivelive.qvxnrt", BuildConfig.APPLICATION_ID)
    }

    @Test
    fun bootPolicy_android11To14ResumesDirectly_android15And16RequireUserTap() {
        // Android 11 (30), 12 (31), 14 (34)
        assertTrue(BootRecoveryPolicy.canStartDataSyncFgsFromBoot(30))
        assertTrue(BootRecoveryPolicy.canStartDataSyncFgsFromBoot(34))
        assertFalse(BootRecoveryPolicy.canStartDataSyncFgsFromBoot(35))
        assertFalse(BootRecoveryPolicy.canStartDataSyncFgsFromBoot(36))

        // Android 11 (30) can resume directly from boot
        val api30 = BootRecoveryPolicy.evaluateRecoveryDecision(
            autoResumeEnabled = true,
            pendingTorrentCount = 2,
            pendingUploadCount = 1,
            storageBlocked = false,
            sdkInt = 30,
            isAppInForeground = false,
            triggeredByBoot = true
        )
        assertTrue(api30 is BootRecoveryDecision.ResumeDirectly)

        // Android 14 (34) background FGS start restricted unless foreground
        val api34Bg = BootRecoveryPolicy.evaluateRecoveryDecision(
            autoResumeEnabled = true,
            pendingTorrentCount = 2,
            pendingUploadCount = 1,
            storageBlocked = false,
            sdkInt = 34,
            isAppInForeground = false,
            triggeredByBoot = true
        )
        assertTrue(api34Bg is BootRecoveryDecision.ReconcileAndNotifyTapToResume)

        // Android 15 (35) and Android 16 (36) NEVER bypass dataSync BOOT_COMPLETED restriction
        for (sdk in listOf(35, 36)) {
            val res = BootRecoveryPolicy.evaluateRecoveryDecision(
                autoResumeEnabled = true,
                pendingTorrentCount = 2,
                pendingUploadCount = 1,
                storageBlocked = false,
                sdkInt = sdk,
                isAppInForeground = false,
                triggeredByBoot = true
            )
            assertTrue("Expected Tap-to-Resume on API $sdk", res is BootRecoveryDecision.ReconcileAndNotifyTapToResume)
            val notify = res as BootRecoveryDecision.ReconcileAndNotifyTapToResume
            assertTrue(notify.reason.contains("tap", ignoreCase = true))
            assertEquals(2, notify.torrentCount)
            assertEquals(1, notify.uploadCount)
        }

        // Uploads-only recovery runs via WorkManager without requiring boot FGS launch even on API 35/36
        val uploadsOnly = BootRecoveryPolicy.evaluateRecoveryDecision(
            autoResumeEnabled = true,
            pendingTorrentCount = 0,
            pendingUploadCount = 3,
            storageBlocked = true,
            sdkInt = 36,
            isAppInForeground = false,
            triggeredByBoot = true
        )
        assertTrue(uploadsOnly is BootRecoveryDecision.ResumeDirectly)
        assertEquals(3, (uploadsOnly as BootRecoveryDecision.ResumeDirectly).uploadCount)
    }

    @Test
    fun bootPolicy_disabledOrNoPendingWorkOrStorageBlocked() {
        val disabled = BootRecoveryPolicy.evaluateRecoveryDecision(
            autoResumeEnabled = false,
            pendingTorrentCount = 3,
            pendingUploadCount = 2,
            storageBlocked = false,
            sdkInt = 30
        )
        assertEquals(BootRecoveryDecision.Disabled, disabled)

        val empty = BootRecoveryPolicy.evaluateRecoveryDecision(
            autoResumeEnabled = true,
            pendingTorrentCount = 0,
            pendingUploadCount = 0,
            storageBlocked = false,
            sdkInt = 36
        )
        assertEquals(BootRecoveryDecision.NoPendingWork, empty)

        val lowDisk = BootRecoveryPolicy.evaluateRecoveryDecision(
            autoResumeEnabled = true,
            pendingTorrentCount = 1,
            pendingUploadCount = 0,
            storageBlocked = true,
            storageBlockReason = "Below Safe Headroom",
            sdkInt = 30
        )
        assertTrue(lowDisk is BootRecoveryDecision.BlockedByStoragePressure)
    }

    @Test
    fun lockPolicy_neverHoldsPermanentLockWhenIdle() {
        // Idle + keepTransfersActive ON + remote OFF -> NO wake lock
        assertFalse(
            BootRecoveryPolicy.shouldAcquireTransferLocks(
                keepTransfersActive = true,
                legacyWakeLockEnabled = true,
                hasActiveWork = false,
                remoteServerRunning = false
            )
        )
        // Active DL/UL + keepTransfersActive ON -> hold wake lock
        assertTrue(
            BootRecoveryPolicy.shouldAcquireTransferLocks(
                keepTransfersActive = true,
                legacyWakeLockEnabled = false,
                hasActiveWork = true,
                remoteServerRunning = false
            )
        )
        // Active DL/UL + both OFF -> NO wake lock
        assertFalse(
            BootRecoveryPolicy.shouldAcquireTransferLocks(
                keepTransfersActive = false,
                legacyWakeLockEnabled = false,
                hasActiveWork = true,
                remoteServerRunning = false
            )
        )
        // LAN Remote Server explicitly ON + keepTransfersActive ON -> hold lock
        assertTrue(
            BootRecoveryPolicy.shouldAcquireTransferLocks(
                keepTransfersActive = true,
                legacyWakeLockEnabled = false,
                hasActiveWork = false,
                remoteServerRunning = true
            )
        )
    }

    @Test
    fun profileRecovery_ignoresInterruptedPendingProfile() {
        val (profile, interrupted) = BootRecoveryPolicy.resolveConfirmedProfile(
            storedConfirmedProfile = "TRADITIONAL",
            pendingProfile = "SEQUENTIAL"
        )
        assertEquals(TorrentEngineProfile.TRADITIONAL, profile)
        assertTrue(interrupted)

        val (cleanProfile, cleanInterrupted) = BootRecoveryPolicy.resolveConfirmedProfile(
            storedConfirmedProfile = "SEQUENTIAL",
            pendingProfile = ""
        )
        assertEquals(TorrentEngineProfile.SEQUENTIAL, cleanProfile)
        assertFalse(cleanInterrupted)
    }

    @Test
    fun preferences_persistAlwaysActiveAutoResumeAndRecoveryStateAcrossRestart() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val repo1 = PreferencesRepository(ctx)
        repo1.setKeepTransfersActive(false)
        repo1.setAutoResumeAfterReboot(true)
        repo1.setBootRecoveryState("Tap to resume 2 download(s)", needsUserTap = true, timestampMs = 123456L)

        // Fresh repository simulates app restart
        val repo2 = PreferencesRepository(ctx)
        val loaded = repo2.preferences.first()
        assertFalse(loaded.keepTransfersActive)
        assertTrue(loaded.autoResumeAfterReboot)
        assertTrue(loaded.bootRecoveryNeedsUserTap)
        assertEquals("Tap to resume 2 download(s)", loaded.bootRecoveryStatus)
        assertEquals(123456L, loaded.bootRecoveryTimestampMs)

        // Disabling auto-resume clears tap-to-resume prompt honestly
        repo2.setAutoResumeAfterReboot(false)
        val afterDisable = repo2.preferences.first()
        assertFalse(afterDisable.autoResumeAfterReboot)
        assertFalse(afterDisable.bootRecoveryNeedsUserTap)
    }

    @Test
    fun duplicateUploadWorkName_isDeterministicAndCaseInsensitive() {
        val a = TorrentFileUploadWorker.uniqueWorkName("ABCDEF0123456789ABCDEF0123456789ABCDEF01", 3)
        val b = TorrentFileUploadWorker.uniqueWorkName("abcdef0123456789abcdef0123456789abcdef01", 3)
        assertEquals(a, b)
    }

    @Test
    fun fgsRestrictionClassifier_identifiesOsBlocks() {
        assertTrue(BootRecoveryPolicy.isForegroundServiceRestrictionError(SecurityException("denied")))
        assertTrue(BootRecoveryPolicy.isForegroundServiceRestrictionError(IllegalStateException("Not allowed to start service from background")))
        assertFalse(BootRecoveryPolicy.isForegroundServiceRestrictionError(IllegalArgumentException("bad input")))
    }

    @Test
    fun bootReceiverAndNotification_handleActionsSafely() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val receiver = BootCompletedReceiver()

        // Should never throw even with WorkManager uninitialized in unit test context
        receiver.onReceive(ctx, Intent(Intent.ACTION_BOOT_COMPLETED))
        receiver.onReceive(ctx, Intent(Intent.ACTION_USER_UNLOCKED))
        receiver.onReceive(ctx, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        receiver.onReceive(ctx, Intent("android.intent.action.UNSUPPORTED_TEST"))

        BootRecoveryPolicy.postTapToResumeNotification(ctx, "Water Drive Live", "Tap to resume")
        BootRecoveryPolicy.clearTapToResumeNotification(ctx)
    }
}
