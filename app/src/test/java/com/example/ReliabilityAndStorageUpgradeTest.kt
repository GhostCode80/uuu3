package com.example

import com.example.data.TorrentState
import com.example.data.TransferEntity
import com.example.data.TransferStatus
import com.example.data.TransferType
import com.example.protocol.RemoteVerificationState
import com.example.protocol.TeraBoxCloudProvider
import com.example.protocol.TeraBoxVerification
import com.example.torrent.StallDetector
import com.example.torrent.StorageCapacityMonitor
import com.example.torrent.TorrentCloudService
import com.example.ui.viewmodel.AppTab
import com.example.workers.AutoSyncCoordinator
import com.example.workers.UploadTaskKey
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicReference

/**
 * Comprehensive verification suite for Water Drive Live's Reliability & Storage-Accuracy Upgrade.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class ReliabilityAndStorageUpgradeTest {

    private val gb = 1024L * 1024L * 1024L
    private val mb = 1024L * 1024L

    @Test
    fun storageCapacityMonitor_clampsUsableBudgetToRealDeviceSpaceAndAppliesHysteresis() {
        assertEquals(listOf(1024, 1536, 2048, 3072), StorageCapacityMonitor.OS_SAFETY_RESERVE_PRESETS_MB)
        assertEquals(1536, StorageCapacityMonitor.DEFAULT_OS_SAFETY_RESERVE_MB)

        // Device free = 3.0 GB, OS reserve = 1.5 GB -> device headroom = 1.5 GB
        // Sandbox cap = 6.0 GB, used = 1.0 GB -> sandbox headroom = 5.0 GB
        // Expected usable budget = min(5.0, 1.5) = 1.5 GB; capped by device storage!
        val capped = StorageCapacityMonitor.computeSnapshot(
            realDeviceFreeBytes = 3L * gb,
            realDeviceTotalBytes = 32L * gb,
            sandboxUsedBytes = 1L * gb,
            sandboxCapBytes = 6L * gb,
            osSafetyReserveBytes = 1536L * mb,
            currentlyPausedForLowRealStorage = false
        )
        assertEquals(1536L * mb, capped.realUsableBudgetBytes)
        assertEquals(2560L * mb, capped.effectiveSandboxLimitBytes)
        assertTrue(capped.isCappedByDeviceStorage)
        assertFalse(capped.isLowRealStoragePaused)

        // Dropping to exactly OS safety reserve pauses active downloads
        val paused = StorageCapacityMonitor.computeSnapshot(
            realDeviceFreeBytes = 1536L * mb,
            sandboxUsedBytes = 2L * gb,
            sandboxCapBytes = 6L * gb,
            osSafetyReserveBytes = 1536L * mb,
            currentlyPausedForLowRealStorage = false
        )
        assertTrue(paused.isLowRealStoragePaused)
        assertEquals(0L, paused.realUsableBudgetBytes)

        // Hysteresis: recovering only +256 MB stays paused
        assertTrue(
            StorageCapacityMonitor.shouldPauseForLowRealStorage(
                realDeviceFreeBytes = 1536L * mb + 256L * mb,
                osSafetyReserveBytes = 1536L * mb,
                currentlyPaused = true
            )
        )
        // Hysteresis: recovering full +512 MB resumes automatically
        assertFalse(
            StorageCapacityMonitor.shouldPauseForLowRealStorage(
                realDeviceFreeBytes = 1536L * mb + 512L * mb,
                osSafetyReserveBytes = 1536L * mb,
                currentlyPaused = true
            )
        )
    }

    @Test
    fun teraBoxHosts_alwaysUpgradeHttpToHttpsWithoutBreakingNonTeraBoxUrls() {
        assertEquals(
            "https://dm2-cdata.terabox.com",
            TeraBoxCloudProvider.normalizeHttpsUploadHost("http://dm2-cdata.terabox.com/")
        )
        assertEquals(
            "https://kul-cdata.terabox.com",
            TeraBoxCloudProvider.normalizeHttpsUploadHost("http://kul-cdata.terabox.com")
        )
        assertEquals(
            "https://c-jp.terabox.com",
            TeraBoxCloudProvider.normalizeHttpsUploadHost("c-jp.terabox.com")
        )
        assertEquals(
            "https://dm1-cdata.terabox.com",
            TeraBoxCloudProvider.normalizeHttpsUploadHost("//dm1-cdata.terabox.com/")
        )

        val observedUrl = AtomicReference<String>("")
        val fakeChain = object : Interceptor.Chain {
            private val req = Request.Builder()
                .url("http://dm2-cdata.terabox.com/rest/2.0/pcs/superfile2?method=upload&partseq=1")
                .build()
            override fun request(): Request = req
            override fun proceed(request: Request): Response {
                observedUrl.set(request.url.toString())
                return Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("{}".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            override fun connection() = null
            override fun call() = error("unused")
            override fun connectTimeoutMillis() = 0
            override fun withConnectTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit) = this
            override fun readTimeoutMillis() = 0
            override fun withReadTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit) = this
            override fun writeTimeoutMillis() = 0
            override fun withWriteTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit) = this
        }
        TeraBoxCloudProvider.httpsUpgradeInterceptor.intercept(fakeChain)
        assertTrue(
            "Expected strict https:// URL upgrade, got: ${observedUrl.get()}",
            observedUrl.get().startsWith("https://dm2-cdata.terabox.com/")
        )
        assertFalse(TeraBoxCloudProvider.isTeraBoxDomain("example.org"))
        assertTrue(TeraBoxCloudProvider.isTeraBoxDomain("kul-cdata.terabox.com"))
    }

    @Test
    fun teraBoxVerification_mapsErrnoMinus9ToRemoteNotFoundAnd460030ToTokenRefresh() {
        val missingFolder = TeraBoxVerification.evaluate(
            expectedLocalSize = 1024L,
            localMd5 = TeraBoxVerification.EMPTY_FILE_MD5,
            serverSizePresent = false,
            serverSize = -1L,
            serverMd5Raw = "",
            remoteEntryExists = false,
            listErrno = -9
        )
        assertEquals(RemoteVerificationState.REMOTE_NOT_FOUND, missingFolder.state)
        assertFalse(missingFolder.canDeleteLocal)
        assertFalse(missingFolder.isConfirmedMatch)

        val tokenExpired = TeraBoxCloudProvider.validateMergeCreateResponse(
            httpCode = 200,
            body = """{"errno":460030,"errmsg":"token expired"}""",
            expectedSize = 4096L,
            expectedSingleChunkMd5 = TeraBoxVerification.EMPTY_FILE_MD5
        )
        assertEquals(TeraBoxCloudProvider.Companion.MergeResponseVerdict.TOKEN_REFRESH_RETRY, tokenExpired.verdict)
    }

    @Test
    fun deferredCleanupSweeper_reclaimsVerifiedPendingAndProtectsLocalVault() {
        assertTrue(
            "Completed torrent must sweep verified LOCAL_DELETE_PENDING file",
            AutoSyncCoordinator.shouldSweepVerifiedLocalFile(
                downloadToCloud = true,
                isVerifiedUploaded = true,
                torrentState = TorrentState.COMPLETED,
                adjacentUnfinishedCount = 0,
                handleAllowsDelete = false
            )
        )
        assertTrue(
            "Paused torrent must sweep verified LOCAL_DELETE_PENDING file",
            AutoSyncCoordinator.shouldSweepVerifiedLocalFile(
                downloadToCloud = true,
                isVerifiedUploaded = true,
                torrentState = TorrentState.PAUSED,
                adjacentUnfinishedCount = 2,
                handleAllowsDelete = false
            )
        )
        assertTrue(
            "Zero unfinished adjacent files must sweep verified file immediately",
            AutoSyncCoordinator.shouldSweepVerifiedLocalFile(
                downloadToCloud = true,
                isVerifiedUploaded = true,
                torrentState = TorrentState.DOWNLOADING,
                adjacentUnfinishedCount = 0,
                handleAllowsDelete = false
            )
        )
        assertFalse(
            "Local Vault files (downloadToCloud=false) must NEVER be deleted",
            AutoSyncCoordinator.shouldSweepVerifiedLocalFile(
                downloadToCloud = false,
                isVerifiedUploaded = true,
                torrentState = TorrentState.COMPLETED,
                adjacentUnfinishedCount = 0,
                handleAllowsDelete = true
            )
        )
    }

    @Test
    fun uploadTaskKey_distinguishesIdenticalFilenamesAcrossSubfoldersAndDeduplicatesExactMatches() {
        val crow = TransferEntity(
            id = "tx_crow",
            fileName = "21.jpg",
            type = TransferType.UPLOAD.name,
            status = TransferStatus.QUEUED.name,
            sourceDriveId = "auto_upload",
            sourceDriveLabel = "Auto",
            sourcePath = "content://doc/Crow/21.jpg",
            targetDriveId = "tb1",
            targetDriveLabel = "T: TeraBox",
            targetPath = "/Torrents/Crow/21.jpg",
            totalBytes = 1000L
        )
        val tiandao = crow.copy(
            id = "tx_tiandao",
            sourcePath = "content://doc/Tiandao/21.jpg",
            targetPath = "/Torrents/Tiandao/21.jpg"
        )
        val dupCrowFailed = crow.copy(
            id = "tx_crow_old",
            status = TransferStatus.FAILED.name,
            errorMessage = "Folder does not exist yet on TeraBox (errno -9)."
        )

        assertFalse(
            "Crow/21.jpg and Tiandao/21.jpg must produce distinct composite keys",
            UploadTaskKey.compositeDedupKey(crow) == UploadTaskKey.compositeDedupKey(tiandao)
        )
        assertEquals("Crow / 21.jpg", UploadTaskKey.formatDisplayLabel(crow))
        assertEquals("Tiandao / 21.jpg", UploadTaskKey.formatDisplayLabel(tiandao))
        assertTrue(UploadTaskKey.isFalseErrnoMinus9Conflict(dupCrowFailed))

        val toDelete = UploadTaskKey.selectDuplicateRowsToRemove(listOf(crow, tiandao, dupCrowFailed))
        assertEquals(listOf("tx_crow_old"), toDelete.map { it.id })
    }

    @Test
    fun torrentTitleResolver_replacesPlaceholderMagnetNamesAndPreservesRealTitles() {
        assertEquals(
            "My Linux ISO",
            TorrentCloudService.resolveBestTorrentTitle(
                currentName = "Torrent b262b203",
                metadataName = "My Linux ISO",
                filePaths = listOf("My Linux ISO/disk.iso")
            )
        )
        assertEquals(
            "Season 01",
            TorrentCloudService.resolveBestTorrentTitle(
                currentName = "Torrent 13ecd619",
                metadataName = "",
                filePaths = listOf("Season 01/ep01.mkv")
            )
        )
        assertEquals(
            "Real Archive Name",
            TorrentCloudService.resolveBestTorrentTitle(
                currentName = "Real Archive Name",
                metadataName = "Torrent aabbccdd",
                filePaths = emptyList()
            )
        )
    }

    @Test
    fun watchdog_preservesLowSeedActiveTransfersAndRequiresFiveMinutesAtZeroBps() {
        val now = 1_000_000L
        val activeSlowSeed = StallDetector.evaluateLowSpeedWatchdog(
            StallDetector.LowSpeedWatchdogInput(
                isDownloading = true,
                isComplete = false,
                hasMetadata = true,
                dlBps = 12_000L, // Slow (<76 KB/s) but actively transferring!
                minSpeedThresholdBps = 76_000L,
                lowSpeedDurationMs = 60_000L,
                gracePeriodMs = 15_000L,
                startedAtMs = now - 300_000L,
                lowSpeedSinceMs = now - 200_000L,
                nowMs = now,
                numPeers = 2,
                numSeeds = 1
            )
        )
        assertFalse("Actively transferring low-seed torrent must NOT restart", activeSlowSeed.shouldRestart)
        assertEquals(0L, activeSlowSeed.updatedLowSpeedSinceMs)

        val zeroBpsTwoMin = StallDetector.evaluateLowSpeedWatchdog(
            StallDetector.LowSpeedWatchdogInput(
                isDownloading = true,
                isComplete = false,
                hasMetadata = true,
                dlBps = 0L,
                minSpeedThresholdBps = 76_000L,
                lowSpeedDurationMs = 60_000L,
                gracePeriodMs = 15_000L,
                startedAtMs = now - 600_000L,
                lowSpeedSinceMs = now - 120_000L, // Only 2 min at 0 B/s
                nowMs = now,
                numPeers = 2,
                numSeeds = 1
            )
        )
        assertFalse("Low-seed 0 B/s torrent must NOT restart before 5 minutes", zeroBpsTwoMin.shouldRestart)

        val zeroBpsSixMin = StallDetector.evaluateLowSpeedWatchdog(
            StallDetector.LowSpeedWatchdogInput(
                isDownloading = true,
                isComplete = false,
                hasMetadata = true,
                dlBps = 0L,
                minSpeedThresholdBps = 76_000L,
                lowSpeedDurationMs = 60_000L,
                gracePeriodMs = 15_000L,
                startedAtMs = now - 600_000L,
                lowSpeedSinceMs = now - 360_000L, // 6 min at 0 B/s
                nowMs = now,
                numPeers = 2,
                numSeeds = 1
            )
        )
        assertTrue("Low-seed 0 B/s torrent SHOULD restart after 5+ minutes", zeroBpsSixMin.shouldRestart)
    }

    @Test
    fun navigationBar_keepsFourTabsWithDrives() {
        assertEquals(listOf("DOWNLOADS", "CLOUD", "DRIVES", "SETTINGS"), AppTab.entries.map { it.name })
    }
}
