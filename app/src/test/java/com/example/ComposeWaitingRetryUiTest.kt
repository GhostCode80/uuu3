package com.example

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import com.example.data.AppPreferences
import com.example.data.TransferEntity
import com.example.data.TransferStatus
import com.example.data.TransferType
import com.example.protocol.StagingCapacitySnapshot
import com.example.torrent.SandboxStorageSnapshot
import com.example.torrent.TorrentEngineProfile
import com.example.ui.screens.SettingsCategory
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.StorageMonitorScreen
import com.example.ui.screens.TransfersScreen
import com.example.ui.theme.AirMountTheme
import com.example.ui.viewmodel.CacheStats
import com.example.ui.viewmodel.SyncCompareState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Robolectric Compose UI tests verifying waiting banners (`PAUSED • NOT FAILED`),
 * preserved progress state, Retry Upload accessibility & click dispatch, SAF staging
 * monitor readout, and Settings staging budget warning & chip interaction on API 30 & 36.
 */
abstract class ComposeWaitingRetryUiTestBase {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun transfersScreen_showsWaitingBannerPausedNotFailed_andRetryButtonTriggersCallback() {
        val waitingStaging = TransferEntity(
            id = "auto_tx_stage_wait",
            fileName = "big_pipe.mkv",
            type = TransferType.UPLOAD.name,
            status = TransferStatus.WAITING_FOR_STAGING_SPACE.name,
            sourceDriveId = "auto_upload",
            sourceDriveLabel = "AutoCloud Watcher",
            sourcePath = "content://saf/big_pipe.mkv",
            targetDriveId = "tb_1",
            targetDriveLabel = "T: TeraBox",
            targetPath = "/AutoCloud/big_pipe.mkv",
            transferredBytes = 8L * 1024L * 1024L,
            totalBytes = 16L * 1024L * 1024L,
            errorMessage = "Upload paused — insufficient staging storage"
        )
        var retriedId: String? = null

        composeRule.setContent {
            AirMountTheme {
                TransfersScreen(
                    drives = emptyList(),
                    transfers = listOf(waitingStaging),
                    syncState = SyncCompareState(),
                    onCancelTransfer = {},
                    onRetryTransfer = { retriedId = it.id },
                    onClearFinished = {},
                    onUpdateSyncSelection = { _, _, _, _ -> },
                    onRunCompare = {},
                    onExecuteSync = {}
                )
            }
        }

        composeRule.onNodeWithTag("waiting_banner_auto_tx_stage_wait").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("PAUSED • NOT FAILED", substring = false).assertIsDisplayed()
        composeRule.onNodeWithTag("retry_waiting_auto_tx_stage_wait").performScrollTo().assertIsDisplayed()

        // Verify accessible minimum 48.dp touch target height
        val bounds = composeRule.onNodeWithTag("retry_waiting_auto_tx_stage_wait").getUnclippedBoundsInRoot()
        val heightDp = bounds.bottom - bounds.top
        assertTrue("Retry Upload button height must be >= 48.dp, got $heightDp", heightDp >= 47.5.dp)

        composeRule.onNodeWithTag("retry_waiting_auto_tx_stage_wait").performClick()
        assertEquals("auto_tx_stage_wait", retriedId)
    }

    @Test
    fun storageMonitorScreen_displaysSeparateSafStagingCard() {
        val gib = 1024L * 1024L * 1024L
        val mib = 1024L * 1024L
        val stagingSnap = StagingCapacitySnapshot(
            usageBytes = 256L * mib,
            reservedBytes = 512L * mib,
            unwrittenReservedBytes = 256L * mib,
            peakReservedBytes = 768L * mib,
            budgetBytes = 2L * gib,
            availableFreeBytes = 6L * gib,
            reserveBytes = 32L * mib,
            activeStageCount = 1
        )
        val sandboxSnap = SandboxStorageSnapshot(
            configuredLimitBytes = 2L * gib,
            effectiveLimitBytes = 2L * gib,
            currentSandboxUsageBytes = 128L * mib,
            availablePhysicalStorageBytes = 6L * gib
        )

        composeRule.setContent {
            AirMountTheme {
                StorageMonitorScreen(
                    prefs = AppPreferences(),
                    torrents = emptyList(),
                    activeEngineProfile = TorrentEngineProfile.SEQUENTIAL,
                    snapshot = sandboxSnap,
                    freeInternalBytes = 6L * gib,
                    safStagingSnapshot = stagingSnap,
                    onOpenStorageSettings = {},
                    onOpenNotifications = {}
                )
            }
        }

        composeRule.onNodeWithTag("saf_staging_monitor_card").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("SAF STAGING STORAGE").assertIsDisplayed()
        composeRule.onNodeWithText("SEPARATE").assertIsDisplayed()
        composeRule.onNodeWithText("Active Reserved / Peak").assertIsDisplayed()
        composeRule.onNodeWithText("Mandatory Safety Reserve").assertIsDisplayed()
    }

    @Test
    fun settingsScreen_showsOverBudgetWarning_andChipSelectsBudget() {
        val gib = 1024L * 1024L * 1024L
        val mib = 1024L * 1024L
        var selectedMb = 4096
        val stagingSnap = StagingCapacitySnapshot(
            usageBytes = 100L * mib,
            reservedBytes = 0L,
            budgetBytes = 4L * gib,
            availableFreeBytes = 2L * gib,
            reserveBytes = 32L * mib
        )

        composeRule.setContent {
            AirMountTheme {
                SettingsScreen(
                    drives = emptyList(),
                    prefs = AppPreferences(safStagingBudgetMb = 4096),
                    cacheStats = CacheStats(0L, 0),
                    logs = emptyList(),
                    safStagingSnapshot = stagingSnap,
                    onSafStagingBudgetMbChange = { selectedMb = it },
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
                    initialCategory = SettingsCategory.CLOUD_UPLOAD,
                    onThemeModeChange = {}
                )
            }
        }

        composeRule.onNodeWithText("exceeds currently available persistent storage", substring = true).assertExists()
        composeRule.onNodeWithTag("saf_staging_budget_chip_2048").performScrollTo().assertExists().performClick()
        assertEquals(2048, selectedMb)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w412dp-h915dp-xxhdpi")
class ComposeWaitingRetryUiApi30Test : ComposeWaitingRetryUiTestBase()

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w412dp-h915dp-xxhdpi")
class ComposeWaitingRetryUiApi36Test : ComposeWaitingRetryUiTestBase()
