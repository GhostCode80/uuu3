package com.example

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import androidx.test.core.app.ApplicationProvider
import com.example.data.PreferencesRepository
import com.example.data.TransferEntity
import com.example.data.TransferStatus
import com.example.data.TransferType
import com.example.diagnostics.BlackBoxLogger
import com.example.torrent.SandboxLimitMode
import com.example.torrent.SandboxPressureLevel
import com.example.torrent.SandboxStoragePolicy
import com.example.torrent.TorrentCloudService
import com.example.torrent.TorrentIdentityHelper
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
class SandboxStorageAndFinalAuditTest {

    private val gb = 1024L * 1024L * 1024L
    private val mb = 1024L * 1024L

    @Test
    fun automaticMode_scalesSafelyAndPreserves2GbLargeTorrentDefault() {
        val snap = SandboxStoragePolicy.computeSnapshot(
            mode = SandboxLimitMode.AUTOMATIC,
            manualLimitMb = 8192,
            totalPhoneStorageBytes = 64L * gb,
            availablePhysicalStorageBytes = 20L * gb,
            currentSandboxUsageBytes = 1L * gb,
            protectedReserveBytes = 2L * gb,
            pendingPieceWriteBytes = 64L * mb,
            hasLargeCloudTorrent = true
        )
        assertEquals(2L * gb, snap.effectiveLimitBytes)
        assertTrue(snap.isLargeTorrentCapActive)
        assertEquals(SandboxPressureLevel.HEALTHY, snap.pressureLevel)
        assertTrue(snap.remainingSandboxCapacityBytes > 900L * mb)
    }

    @Test
    fun automaticMode_recalculatesLowerWhenPhoneStorageShrinks() {
        val roomy = SandboxStoragePolicy.computeSnapshot(
            mode = SandboxLimitMode.AUTOMATIC,
            manualLimitMb = 6656,
            totalPhoneStorageBytes = 64L * gb,
            availablePhysicalStorageBytes = 25L * gb,
            currentSandboxUsageBytes = 512L * mb,
            protectedReserveBytes = 2L * gb,
            hasLargeCloudTorrent = false
        )
        val tight = SandboxStoragePolicy.computeSnapshot(
            mode = SandboxLimitMode.AUTOMATIC,
            manualLimitMb = 6656,
            totalPhoneStorageBytes = 64L * gb,
            availablePhysicalStorageBytes = 4L * gb,
            currentSandboxUsageBytes = 512L * mb,
            protectedReserveBytes = 2L * gb,
            hasLargeCloudTorrent = false
        )
        assertTrue(tight.effectiveLimitBytes < roomy.effectiveLimitBytes)
    }

    @Test
    fun manualMode_canRaiseLargeTorrentSoftCapWhenPhysicalStoragePermits() {
        val snap = SandboxStoragePolicy.computeSnapshot(
            mode = SandboxLimitMode.MANUAL,
            manualLimitMb = 5120, // 5 GB
            totalPhoneStorageBytes = 64L * gb,
            availablePhysicalStorageBytes = 20L * gb,
            currentSandboxUsageBytes = 1L * gb,
            protectedReserveBytes = 2L * gb,
            pendingPieceWriteBytes = 32L * mb,
            hasLargeCloudTorrent = true
        )
        assertEquals(5L * gb, snap.effectiveLimitBytes)
        assertFalse(snap.cappedByPhysicalStorage)
        assertFalse(snap.cappedBySafetyLimit)
        assertTrue(snap.remainingSandboxCapacityBytes > 3L * gb)
    }

    @Test
    fun manualMode_clampsToPhysicalStorageSafeLimitWhenReserveIsTight() {
        val snap = SandboxStoragePolicy.computeSnapshot(
            mode = SandboxLimitMode.MANUAL,
            manualLimitMb = 10240, // 10 GB requested
            totalPhoneStorageBytes = 32L * gb,
            availablePhysicalStorageBytes = 4L * gb,
            currentSandboxUsageBytes = 1L * gb,
            protectedReserveBytes = 2L * gb,
            pendingPieceWriteBytes = 64L * mb,
            hasLargeCloudTorrent = false
        )
        // physicalSafe = free (4) + sandbox (1) - reserve (2) = 3 GB
        assertEquals(3L * gb, snap.effectiveLimitBytes)
        assertTrue(snap.cappedByPhysicalStorage)
        assertEquals(2L * gb - 64L * mb, snap.remainingSandboxCapacityBytes)
    }

    @Test
    fun decreasingLimitBelowCurrentUsage_flagsWarningWithoutDeleting() {
        val snap = SandboxStoragePolicy.computeSnapshot(
            mode = SandboxLimitMode.MANUAL,
            manualLimitMb = 1536, // 1.5 GB
            totalPhoneStorageBytes = 64L * gb,
            availablePhysicalStorageBytes = 15L * gb,
            currentSandboxUsageBytes = 3L * gb,
            protectedReserveBytes = 2L * gb,
            pendingPieceWriteBytes = 32L * mb,
            hasLargeCloudTorrent = false
        )
        assertTrue(snap.isBelowCurrentUsage)
        assertEquals(0L, snap.remainingSandboxCapacityBytes)
        assertEquals(SandboxPressureLevel.CRITICAL, snap.pressureLevel)
        assertTrue(snap.explanation.contains("kept intact", ignoreCase = true))
    }

    @Test
    fun physicalStorageExhaustion_reportsCriticalZeroHeadroomAndBlocksResume() {
        val snap = SandboxStoragePolicy.computeSnapshot(
            mode = SandboxLimitMode.MANUAL,
            manualLimitMb = 4096,
            totalPhoneStorageBytes = 32L * gb,
            availablePhysicalStorageBytes = 500L * mb,
            currentSandboxUsageBytes = 1L * gb,
            protectedReserveBytes = 2L * gb,
            pendingPieceWriteBytes = 32L * mb,
            hasLargeCloudTorrent = true
        )
        assertEquals(0L, snap.remainingSandboxCapacityBytes)
        assertEquals(SandboxPressureLevel.CRITICAL, snap.pressureLevel)
        assertFalse(
            SandboxStoragePolicy.canResumeFromPausedCap(
                snapshot = snap,
                criticallyLowDisk = false,
                hasRamHold = false,
                freeDiskBytesAvailable = 500L * mb
            )
        )
    }

    @Test
    fun pausedCapRecovery_doesNotResumeOverThresholdEvenWithoutUploadBacklog() {
        val overThreshold = SandboxStoragePolicy.computeSnapshot(
            mode = SandboxLimitMode.AUTOMATIC,
            manualLimitMb = 6656,
            totalPhoneStorageBytes = 64L * gb,
            availablePhysicalStorageBytes = 20L * gb,
            currentSandboxUsageBytes = 1900L * mb, // > 1600 MB resume threshold
            protectedReserveBytes = 2L * gb,
            pendingPieceWriteBytes = 32L * mb,
            hasLargeCloudTorrent = true
        )
        assertFalse(
            SandboxStoragePolicy.canResumeFromPausedCap(
                snapshot = overThreshold,
                criticallyLowDisk = false,
                hasRamHold = false,
                freeDiskBytesAvailable = 20L * gb
            )
        )

        val recovered = SandboxStoragePolicy.computeSnapshot(
            mode = SandboxLimitMode.AUTOMATIC,
            manualLimitMb = 6656,
            totalPhoneStorageBytes = 64L * gb,
            availablePhysicalStorageBytes = 20L * gb,
            currentSandboxUsageBytes = 1200L * mb, // <= 1600 MB resume threshold
            protectedReserveBytes = 2L * gb,
            pendingPieceWriteBytes = 32L * mb,
            hasLargeCloudTorrent = true
        )
        assertTrue(
            SandboxStoragePolicy.canResumeFromPausedCap(
                snapshot = recovered,
                criticallyLowDisk = false,
                hasRamHold = false,
                freeDiskBytesAvailable = 20L * gb
            )
        )
    }

    @Test
    fun preferencesRepository_persistsSandboxModeAndManualLimitAcrossInstances() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val repo1 = PreferencesRepository(ctx)
        repo1.applySandboxStoragePolicy(SandboxLimitMode.MANUAL.name, 4608)
        val firstRead = repo1.preferences.first()
        assertEquals("MANUAL", firstRead.sandboxLimitMode)
        assertEquals(4608, firstRead.torrentSandboxCapMb)
        assertEquals(4, firstRead.torrentSandboxCapGb)

        // Second repository instance simulates reading persisted state after restart
        val repo2 = PreferencesRepository(ctx)
        val reloaded = repo2.preferences.first()
        assertEquals(SandboxLimitMode.MANUAL, reloaded.sandboxLimitModeEnum)
        assertEquals(4608, reloaded.torrentSandboxCapMb)

        repo2.applySandboxStoragePolicy(SandboxLimitMode.AUTOMATIC.name, 6656)
        assertEquals(SandboxLimitMode.AUTOMATIC, repo2.preferences.first().sandboxLimitModeEnum)
    }

    @Test
    fun uploadDeduplication_verifiesSourceFileIndexSizeAndDestination() {
        val base = TransferEntity(
            id = "tor_tx_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa_3",
            fileName = "episode.mkv",
            type = TransferType.UPLOAD.name,
            status = TransferStatus.COMPLETED.name,
            sourceDriveId = "torrent_sandbox",
            sourceDriveLabel = "Torrent Sandbox",
            sourcePath = "/data/torrent_sandbox/Show/episode.mkv",
            targetDriveId = "tbox",
            targetDriveLabel = "T: TeraBox",
            targetPath = "/Torrents/Show/episode.mkv",
            totalBytes = 500_000_000L
        )

        // Exact logical match succeeds
        assertTrue(
            TorrentIdentityHelper.isMatchingTorrentTransfer(
                existing = base,
                expectedTransferId = "tor_tx_bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb_3",
                expectedSourcePath = "/data/torrent_sandbox/Show/episode.mkv",
                expectedTargetDriveId = "tbox",
                expectedTargetPath = "/Torrents/Show/episode.mkv",
                expectedSizeBytes = 500_000_000L,
                expectedFileIndex = 3
            )
        )
        // Different fileIndex rejected
        assertFalse(
            TorrentIdentityHelper.isMatchingTorrentTransfer(
                existing = base,
                expectedTransferId = "tor_tx_bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb_4",
                expectedSourcePath = "/data/torrent_sandbox/Show/episode.mkv",
                expectedTargetDriveId = "tbox",
                expectedTargetPath = "/Torrents/Show/episode.mkv",
                expectedSizeBytes = 500_000_000L,
                expectedFileIndex = 4
            )
        )
        // Different expected byte size rejected
        assertFalse(
            TorrentIdentityHelper.isMatchingTorrentTransfer(
                existing = base,
                expectedTransferId = "tor_tx_bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb_3",
                expectedSourcePath = "/data/torrent_sandbox/Show/episode.mkv",
                expectedTargetDriveId = "tbox",
                expectedTargetPath = "/Torrents/Show/episode.mkv",
                expectedSizeBytes = 750_000_000L,
                expectedFileIndex = 3
            )
        )
        // Different source path rejected
        assertFalse(
            TorrentIdentityHelper.isMatchingTorrentTransfer(
                existing = base,
                expectedTransferId = "tor_tx_bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb_3",
                expectedSourcePath = "/data/torrent_sandbox/OtherRelease/episode.mkv",
                expectedTargetDriveId = "tbox",
                expectedTargetPath = "/Torrents/Show/episode.mkv",
                expectedSizeBytes = 500_000_000L,
                expectedFileIndex = 3
            )
        )
    }

    @Test
    fun torrentIdentity_acceptsV1AndHybrid_rejectsV2OnlyAndZeroHash() {
        val v1Hash = "0123456789abcdef0123456789abcdef01234567"
        val v2Hash = "a".repeat(64)

        val v1Res = TorrentIdentityHelper.inspectMagnetOrHash("magnet:?xt=urn:btih:$v1Hash&dn=Test")
        assertTrue(v1Res is TorrentIdentityHelper.MagnetCheckResult.Supported)
        assertFalse((v1Res as TorrentIdentityHelper.MagnetCheckResult.Supported).isHybrid)
        assertEquals(v1Hash, TorrentCloudService.extractInfoHash("magnet:?xt=urn:btih:$v1Hash"))

        val hybridRes = TorrentIdentityHelper.inspectMagnetOrHash("magnet:?xt=urn:btih:$v1Hash&xt=urn:btmh:1220$v2Hash")
        assertTrue(hybridRes is TorrentIdentityHelper.MagnetCheckResult.Supported)
        assertTrue((hybridRes as TorrentIdentityHelper.MagnetCheckResult.Supported).isHybrid)

        val v2OnlyRes = TorrentIdentityHelper.inspectMagnetOrHash("magnet:?xt=urn:btmh:1220$v2Hash&dn=V2Only")
        assertTrue(v2OnlyRes is TorrentIdentityHelper.MagnetCheckResult.UnsupportedV2Only)
        assertEquals("", TorrentCloudService.extractInfoHash("magnet:?xt=urn:btmh:1220$v2Hash"))

        val zeroRes = TorrentIdentityHelper.inspectMagnetOrHash("0".repeat(40))
        assertTrue(zeroRes is TorrentIdentityHelper.MagnetCheckResult.Invalid)
    }

    @Test
    fun blackBoxLogger_redactsExtendedSecrets() {
        val raw = "ndut_fmt=SUPER_SECRET_COOKIE; proxy_password=MY_PROXY_PASS; {\"ndus\":\"TOKEN123\"}"
        val redacted = BlackBoxLogger.redactSecrets(raw)
        assertFalse(redacted.contains("SUPER_SECRET_COOKIE"))
        assertFalse(redacted.contains("MY_PROXY_PASS"))
        assertFalse(redacted.contains("TOKEN123"))
        assertTrue(redacted.contains("[REDACTED]"))
    }

    @Test
    fun manifest_declaresDataSyncForegroundServiceTypeForWorkManagerAndEngine() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val pkgInfo = ctx.packageManager.getPackageInfo(ctx.packageName, PackageManager.GET_SERVICES)
        val services = pkgInfo.services.orEmpty()
        val torrentSvc = services.firstOrNull { it.name.endsWith("TorrentCloudService") }
        val wmSvc = services.firstOrNull { it.name == "androidx.work.impl.foreground.SystemForegroundService" }

        assertTrue("TorrentCloudService should be registered", torrentSvc != null)
        assertTrue(
            "TorrentCloudService must declare FOREGROUND_SERVICE_TYPE_DATA_SYNC",
            (torrentSvc!!.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) != 0
        )
        assertTrue("WorkManager SystemForegroundService should be registered", wmSvc != null)
        assertTrue(
            "WorkManager SystemForegroundService must declare FOREGROUND_SERVICE_TYPE_DATA_SYNC",
            (wmSvc!!.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) != 0
        )
    }
}
