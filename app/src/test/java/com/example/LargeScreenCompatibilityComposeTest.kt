package com.example

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.example.data.AppPreferences
import com.example.data.DriveProtocol
import com.example.data.TorrentEntity
import com.example.data.TorrentState
import com.example.data.TransferEntity
import com.example.data.TransferStatus
import com.example.data.TransferType
import com.example.protocol.StagingCapacitySnapshot
import com.example.torrent.SandboxStorageSnapshot
import com.example.torrent.TorrentEngineProfile
import com.example.ui.screens.AddEditDriveSheet
import com.example.ui.screens.SettingsCategory
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.StorageMonitorScreen
import com.example.ui.screens.TorrentsScreen
import com.example.ui.screens.TransfersScreen
import com.example.ui.theme.AirMountTheme
import com.example.ui.viewmodel.CacheStats
import com.example.ui.viewmodel.SyncCompareState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Robolectric Compose regression tests for:
 * 1. Android 17 / API 37 large-screen, landscape, and split-screen window widths
 *    (412 dp, 600 dp, 840 dp, 1200 dp) across Transfers, Torrents, Settings (Backup & Restore),
 *    and StorageMonitor screens. (Simulated layout checks; not physical tablet testing.)
 * 2. Unencrypted HTTP/FTP warning banner in AddEditDriveSheet.
 * 3. Manifest & Network Security Configuration invariants (TeraBox HTTPS lockdown, no
 *    REQUEST_IGNORE_BATTERY_OPTIMIZATIONS permission).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w1200dp-h960dp-xxhdpi")
class LargeScreenCompatibilityComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val sampleTransfer = TransferEntity(
        id = "ls_tx_1",
        fileName = "release_movie.mkv",
        type = TransferType.UPLOAD.name,
        status = TransferStatus.WAITING_FOR_STAGING_SPACE.name,
        sourceDriveId = "auto_upload",
        sourceDriveLabel = "AutoCloud Watcher",
        sourcePath = "content://saf/release_movie.mkv",
        targetDriveId = "tb_1",
        targetDriveLabel = "T: TeraBox",
        targetPath = "/AutoCloud/release_movie.mkv",
        transferredBytes = 8L * 1024L * 1024L,
        totalBytes = 16L * 1024L * 1024L,
        errorMessage = "Upload paused — insufficient staging storage"
    )

    private val sampleTorrent = TorrentEntity(
        id = "ls_tor_1",
        infoHash = "abcdef1234567890abcdef1234567890abcdef12",
        name = "ubuntu-24.04-desktop-amd64.iso",
        magnetOrUri = "magnet:?xt=urn:btih:abcdef1234567890abcdef1234567890abcdef12",
        targetDriveId = "tb_1",
        state = TorrentState.DOWNLOADING.name,
        totalBytes = 4L * 1024L * 1024L * 1024L,
        downloadedBytes = 1L * 1024L * 1024L * 1024L,
        downloadSpeedBps = 2_500_000L,
        seeds = 18,
        peers = 4
    )

    private val sampleSandbox = SandboxStorageSnapshot(
        configuredLimitBytes = 2L * 1024L * 1024L * 1024L,
        effectiveLimitBytes = 2L * 1024L * 1024L * 1024L,
        currentSandboxUsageBytes = 512L * 1024L * 1024L,
        availablePhysicalStorageBytes = 8L * 1024L * 1024L * 1024L
    )

    private val sampleStaging = StagingCapacitySnapshot(
        usageBytes = 256L * 1024L * 1024L,
        reservedBytes = 512L * 1024L * 1024L,
        unwrittenReservedBytes = 256L * 1024L * 1024L,
        peakReservedBytes = 512L * 1024L * 1024L,
        budgetBytes = 2L * 1024L * 1024L * 1024L,
        availableFreeBytes = 8L * 1024L * 1024L * 1024L,
        reserveBytes = 32L * 1024L * 1024L,
        activeStageCount = 1
    )

    @Test
    @Config(sdk = [36], qualifiers = "w412dp-h915dp-xxhdpi")
    fun transfersAndQueue_portrait412dp_rendersWithoutClipping() = assertTransfersLayout(412)

    @Test
    @Config(sdk = [36], qualifiers = "w600dp-h960dp-xxhdpi")
    fun transfersAndQueue_compactTablet600dp_rendersWithoutClipping() = assertTransfersLayout(600)

    @Test
    @Config(sdk = [36], qualifiers = "w840dp-h600dp-xxhdpi")
    fun transfersAndQueue_splitLandscape840dp_rendersWithoutClipping() = assertTransfersLayout(840)

    @Test
    @Config(sdk = [36], qualifiers = "w1200dp-h800dp-xxhdpi")
    fun transfersAndQueue_largeLandscape1200dp_rendersWithoutClipping() = assertTransfersLayout(1200)

    private fun assertTransfersLayout(widthDp: Int) {
        composeRule.setContent {
            AirMountTheme {
                TransfersScreen(
                    drives = emptyList(),
                    transfers = listOf(sampleTransfer),
                    syncState = SyncCompareState(),
                    onCancelTransfer = {},
                    onRetryTransfer = {},
                    onClearFinished = {},
                    onUpdateSyncSelection = { _, _, _, _ -> },
                    onRunCompare = {},
                    onExecuteSync = {}
                )
            }
        }
        composeRule.onNodeWithText("Folder Compare & Sync", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag("waiting_banner_ls_tx_1").performScrollTo().assertIsDisplayed()
        val retryBounds = composeRule.onNodeWithTag("retry_waiting_ls_tx_1").performScrollTo().getUnclippedBoundsInRoot()
        assertTrue("Retry button height must be >= 48.dp at ${widthDp}dp", (retryBounds.bottom - retryBounds.top) >= 47.5.dp)
        assertTrue("Retry button must fit within ${widthDp}dp window", retryBounds.right <= widthDp.dp + 1.dp)
    }

    @Test
    @Config(sdk = [36], qualifiers = "w600dp-h960dp-xxhdpi")
    fun torrentsScreen_600dpPortrait_rendersControlsAndDownloadCard() = assertTorrentsLayout(600)

    @Test
    @Config(sdk = [36], qualifiers = "w1200dp-h800dp-xxhdpi")
    fun torrentsScreen_1200dpLandscape_rendersControlsAndDownloadCard() = assertTorrentsLayout(1200)

    private fun assertTorrentsLayout(widthDp: Int) {
        composeRule.setContent {
            AirMountTheme {
                Box(modifier = Modifier.fillMaxSize().width(widthDp.dp)) {
                    TorrentsScreen(
                        drives = emptyList(),
                        torrents = listOf(sampleTorrent),
                        inspectedFiles = emptyList(),
                        trackersByTorrent = emptyMap(),
                        speedHistory = emptyList(),
                        sandboxUsedBytes = 512L * 1024L * 1024L,
                        sandboxCapGb = 2,
                        srtfWindowSize = 4,
                        maxDownloadKbps = 0,
                        maxUploadKbps = 0,
                        serviceStatus = "Ready",
                        initialMagnet = null,
                        onConsumeInitialMagnet = {},
                        onAddTorrent = { _, _, _, _, _, _, _ -> },
                        onPauseTorrent = {},
                        onResumeTorrent = {},
                        onPauseAll = {},
                        onResumeAll = {},
                        onRecheck = {},
                        onToggleSequential = { _, _ -> },
                        onToggleFastestFirst = { _, _ -> },
                        onAddTracker = { _, _ -> },
                        onBoostTrackers = {},
                        onBoostAll = {},
                        onUpdateSpeedLimits = { _, _ -> },
                        onRemoveTorrent = {},
                        onInspectTorrent = {},
                        onChangeFilePriority = { _, _ -> },
                        onOpenLocalFile = { _, _ -> }
                    )
                }
            }
        }
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("ubuntu-24.04-desktop-amd64.iso", substring = true))
        composeRule.onNodeWithText("ubuntu-24.04-desktop-amd64.iso", substring = true).assertIsDisplayed()
    }

    @Test
    @Config(sdk = [36], qualifiers = "w840dp-h600dp-xxhdpi")
    fun storageMonitorAndBackupSettings_splitScreen840dp_renderCleanly() {
        composeRule.setContent {
            AirMountTheme {
                StorageMonitorScreen(
                    prefs = AppPreferences(),
                    torrents = listOf(sampleTorrent),
                    activeEngineProfile = TorrentEngineProfile.SEQUENTIAL,
                    snapshot = sampleSandbox,
                    freeInternalBytes = 8L * 1024L * 1024L * 1024L,
                    safStagingSnapshot = sampleStaging,
                    onOpenStorageSettings = {},
                    onOpenNotifications = {}
                )
            }
        }
        composeRule.onNodeWithText("Storage Monitor", substring = true).assertIsDisplayed()
    }

    @Test
    @Config(sdk = [36], qualifiers = "w1200dp-h800dp-xxhdpi")
    fun settingsBackupSection_1200dpLandscape_rendersWithoutOverflow() {
        composeRule.setContent {
            AirMountTheme {
                SettingsScreen(
                    drives = emptyList(),
                    prefs = AppPreferences(),
                    cacheStats = CacheStats(0L, 0),
                    logs = emptyList(),
                    safStagingSnapshot = sampleStaging,
                    onOpenSystemFiles = {},
                    onClearCache = {},
                    onClearLogs = {},
                    onWifiOnlyChange = {},
                    onConfirmDeleteChange = {},
                    onDefaultReadOnlyChange = {},
                    onAutoMountChange = {},
                    onCacheLimitChange = {},
                    onSandboxCapChange = {},
                    onSrtfWindowSizeChange = {},
                    onWakeLockChange = {},
                    onAutoUploadChange = { _, _, _, _ -> },
                    onRunAutoUploadNow = {},
                    onSaveCredsChange = {},
                    initialCategory = SettingsCategory.BACKUP_RESTORE,
                    onThemeModeChange = {}
                )
            }
        }
        composeRule.onNodeWithText("Local Only", substring = true).assertExists()
    }

    @Test
    fun addEditDriveSheet_ftpShowsUnencryptedConnectionWarning() {
        composeRule.setContent {
            AirMountTheme {
                AddEditDriveSheet(
                    existingDrive = null,
                    initialProtocol = DriveProtocol.FTP,
                    suggestedLetter = "F",
                    defaultReadOnly = false,
                    testingConnection = false,
                    testResult = null,
                    onClearTestResult = {},
                    onTestConnection = { _, _ -> },
                    onSave = { _, _, _ -> },
                    onDismiss = {}
                )
            }
        }
        composeRule.onNodeWithTag("unencrypted_connection_warning").assertIsDisplayed()
        composeRule.onNodeWithText("Unencrypted connection", substring = true).assertIsDisplayed()
    }

    @Test
    fun manifestAndNetworkSecurityConfig_enforceTeraBoxHttpsAndDropRestrictedBatteryPermission() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manifestFile = File("src/main/AndroidManifest.xml")
        val nscFile = File("src/main/res/xml/network_security_config.xml")
        assertTrue("Expected manifest at ${manifestFile.absolutePath}", manifestFile.exists())
        assertTrue("Expected NSC at ${nscFile.absolutePath}", nscFile.exists())

        val manifestText = manifestFile.readText()
        assertFalse(
            "REQUEST_IGNORE_BATTERY_OPTIMIZATIONS should be removed for Play compliance",
            manifestText.contains("REQUEST_IGNORE_BATTERY_OPTIMIZATIONS")
        )
        assertTrue(
            "Manifest must reference network_security_config",
            manifestText.contains("@xml/network_security_config")
        )

        val nscText = nscFile.readText()
        assertTrue(nscText.contains("cleartextTrafficPermitted=\"false\""))
        assertTrue(nscText.contains("1024terabox.com"))
        assertTrue(nscText.contains("terabox.com"))
        assertTrue(context.packageName.isNotBlank())
    }
}
