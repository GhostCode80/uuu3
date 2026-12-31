package com.example.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.CompareArrows
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.DriveEntity
import com.example.data.TransferEntity
import com.example.protocol.ConflictTaskUiState
import com.example.ui.components.GlassIconSquircle
import com.example.ui.components.SyncNowPillButton
import com.example.ui.theme.AirAmber
import com.example.ui.theme.LocalLiquidGlassPalette
import com.example.ui.viewmodel.SyncCompareState
import com.example.workers.AutoSyncCoordinator
import com.example.workers.AutoSyncState

/**
 * Streamlined Cloud tab focused directly on the active Upload Queue & live Auto-Sync status.
 * Mounted cloud drives and pools live directly in the top-level Drives tab.
 * Folder Compare & Sync stays cleanly accessible via the top overflow menu.
 */
@Composable
fun CloudHubScreen(
    activeTransferCount: Int,
    hasRecoveryAlert: Boolean,
    onOpenNotifications: () -> Unit,
    drives: List<DriveEntity>,
    transfers: List<TransferEntity>,
    syncState: SyncCompareState,
    autoSyncState: AutoSyncState = AutoSyncState(),
    onSyncNow: () -> Unit = {},
    onCancelTransfer: (String) -> Unit,
    onRetryTransfer: (TransferEntity) -> Unit,
    onReplaceConflict: (TransferEntity) -> Unit = {},
    onDeleteRemoteConflict: (TransferEntity) -> Unit = {},
    onSkipAndVerifyConflict: (TransferEntity) -> Unit = {},
    conflictUiStates: Map<String, ConflictTaskUiState> = emptyMap(),
    isBulkVerifyingIdentical: Boolean = false,
    onBulkVerifyIdentical: () -> Unit = {},
    onClearFinished: () -> Unit,
    onClearHistory: () -> Unit,
    onUpdateSyncSelection: (DriveEntity?, String, DriveEntity?, String) -> Unit,
    onRunCompare: () -> Unit,
    onExecuteSync: () -> Unit,
    stalledTransferIds: Set<String>,
    modifier: Modifier = Modifier
) {
    val glass = LocalLiquidGlassPalette.current
    var overflowExpanded by remember { mutableStateOf(false) }
    var openCompareRequest by remember { mutableIntStateOf(0) }

    Column(
        modifier = modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 720.dp)
                .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f)
            ) {
                GlassIconSquircle(Icons.Filled.Cloud, glass.accentSky, size = 40.dp, iconSize = 20.dp)
                Column {
                    Text(
                        text = "Cloud",
                        style = MaterialTheme.typography.headlineSmall,
                        color = glass.textPrimary,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "$activeTransferCount queued • ${AutoSyncCoordinator.formatIntervalBadge(autoSyncState.intervalSeconds)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = glass.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                SyncNowPillButton(
                    syncState = autoSyncState,
                    onClick = onSyncNow,
                    testTag = "cloud_sync_now_button"
                )
                IconButton(
                    onClick = onOpenNotifications,
                    modifier = Modifier.testTag("cloud_notifications_button")
                ) {
                    if (hasRecoveryAlert) {
                        BadgedBox(badge = { Badge(containerColor = AirAmber) }) {
                            Icon(Icons.Filled.Notifications, contentDescription = "Notifications", tint = glass.textPrimary)
                        }
                    } else {
                        Icon(Icons.Filled.Notifications, contentDescription = "Notifications", tint = glass.textPrimary)
                    }
                }
                Box {
                    IconButton(
                        onClick = { overflowExpanded = true },
                        modifier = Modifier.testTag("cloud_overflow_button")
                    ) {
                        Icon(Icons.Filled.MoreVert, contentDescription = "More cloud actions", tint = glass.textPrimary)
                    }
                    DropdownMenu(
                        expanded = overflowExpanded,
                        onDismissRequest = { overflowExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("Compare & Sync Folders") },
                            leadingIcon = { Icon(Icons.Filled.CompareArrows, contentDescription = null) },
                            onClick = {
                                overflowExpanded = false
                                openCompareRequest++
                            },
                            modifier = Modifier.testTag("cloud_menu_compare_sync")
                        )
                    }
                }
            }
        }

        TransfersScreen(
            drives = drives,
            transfers = transfers,
            syncState = syncState,
            onCancelTransfer = onCancelTransfer,
            onRetryTransfer = onRetryTransfer,
            onReplaceConflict = onReplaceConflict,
            onDeleteRemoteConflict = onDeleteRemoteConflict,
            onSkipAndVerifyConflict = onSkipAndVerifyConflict,
            conflictUiStates = conflictUiStates,
            isBulkVerifying = isBulkVerifyingIdentical,
            onBulkVerifyIdentical = onBulkVerifyIdentical,
            onClearFinished = onClearFinished,
            onClearHistory = onClearHistory,
            onUpdateSyncSelection = onUpdateSyncSelection,
            onRunCompare = onRunCompare,
            onExecuteSync = onExecuteSync,
            stalledTransferIds = stalledTransferIds,
            showCompareCard = false,
            openCompareRequest = openCompareRequest,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        )
    }
}
