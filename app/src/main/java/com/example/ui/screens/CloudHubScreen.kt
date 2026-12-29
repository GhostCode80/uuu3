package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.DriveEntity
import com.example.data.DriveProtocol
import com.example.data.TransferEntity
import com.example.ui.components.GlassIconSquircle
import com.example.protocol.ConflictTaskUiState
import com.example.ui.theme.AirAmber
import com.example.ui.theme.LocalLiquidGlassPalette
import com.example.ui.viewmodel.SyncCompareState

enum class CloudSection(val label: String) {
    UPLOADS("Upload Queue"),
    DRIVES("Cloud Drives")
}

/**
 * Dedicated Cloud tab combining the TeraBox / cloud upload queue with mounted cloud drives
 * via a clean top segmented switcher so all cloud features stay in one logical home.
 */
@Composable
fun CloudHubScreen(
    selectedSection: CloudSection,
    onSelectSection: (CloudSection) -> Unit,
    activeTransferCount: Int,
    hasRecoveryAlert: Boolean,
    onOpenNotifications: () -> Unit,
    drives: List<DriveEntity>,
    transfers: List<TransferEntity>,
    syncState: SyncCompareState,
    cacheBytes: Long,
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
    onOpenDrive: (DriveEntity) -> Unit,
    onToggleMount: (DriveEntity) -> Unit,
    onAddDrive: (DriveProtocol?) -> Unit,
    onTeraBoxLogin: () -> Unit,
    onQuickAddMagnet: () -> Unit,
    onQuickPickTorrentFile: () -> Unit,
    onEditDrive: (DriveEntity) -> Unit,
    onDeleteDrive: (DriveEntity) -> Unit,
    onCopyDriveCookie: (DriveEntity, Boolean) -> Unit,
    onReLoginTeraBox: (DriveEntity) -> Unit,
    onOpenTeraBoxWeb: (DriveEntity) -> Unit,
    onOpenSystemFiles: () -> Unit,
    modifier: Modifier = Modifier
) {
    val glass = LocalLiquidGlassPalette.current
    val mountedCount = drives.count { it.isMounted }

    Column(
        modifier = modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 720.dp)
                .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    GlassIconSquircle(Icons.Filled.Cloud, glass.accentSky, size = 42.dp, iconSize = 20.dp)
                    Column {
                        Text(
                            text = "Cloud",
                            style = MaterialTheme.typography.headlineSmall,
                            color = glass.textPrimary,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "$activeTransferCount queued • $mountedCount mounted drive${if (mountedCount == 1) "" else "s"}",
                            style = MaterialTheme.typography.bodySmall,
                            color = glass.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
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
            }

            // Segmented Liquid Glass switcher
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(glass.subtleFill)
                    .border(1.dp, glass.borderBottom, RoundedCornerShape(16.dp))
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                CloudSection.entries.forEach { section ->
                    val selected = section == selectedSection
                    val accent = if (section == CloudSection.UPLOADS) glass.accentCyan else glass.accentSky
                    val icon = if (section == CloudSection.UPLOADS) Icons.Filled.CloudUpload else Icons.Filled.Storage
                    val label = when (section) {
                        CloudSection.UPLOADS -> if (activeTransferCount > 0) "Uploads ($activeTransferCount)" else "Upload Queue"
                        CloudSection.DRIVES -> "Drives ($mountedCount)"
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .minimumInteractiveComponentSize()
                            .clip(RoundedCornerShape(12.dp))
                            .background(
                                if (selected) accent.copy(alpha = if (glass.isDark) 0.22f else 0.14f)
                                else androidx.compose.ui.graphics.Color.Transparent
                            )
                            .border(
                                width = if (selected) 1.dp else 0.dp,
                                color = if (selected) accent.copy(alpha = 0.55f) else androidx.compose.ui.graphics.Color.Transparent,
                                shape = RoundedCornerShape(12.dp)
                            )
                            .clickable { onSelectSection(section) }
                            .padding(horizontal = 10.dp, vertical = 10.dp)
                            .testTag("cloud_segment_${section.name.lowercase()}"),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = if (selected) accent else glass.textSecondary,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                color = if (selected) accent else glass.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (selectedSection) {
                CloudSection.UPLOADS -> TransfersScreen(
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
                    modifier = Modifier.fillMaxSize()
                )
                CloudSection.DRIVES -> DrivesScreen(
                    drives = drives,
                    cacheBytes = cacheBytes,
                    activeTransferCount = activeTransferCount,
                    onOpenDrive = onOpenDrive,
                    onToggleMount = onToggleMount,
                    onAddDrive = onAddDrive,
                    onTeraBoxLogin = onTeraBoxLogin,
                    onQuickAddMagnet = onQuickAddMagnet,
                    onQuickPickTorrentFile = onQuickPickTorrentFile,
                    onEditDrive = onEditDrive,
                    onDeleteDrive = onDeleteDrive,
                    onCopyDriveCookie = onCopyDriveCookie,
                    onReLoginTeraBox = onReLoginTeraBox,
                    onOpenTeraBoxWeb = onOpenTeraBoxWeb,
                    onOpenSystemFiles = onOpenSystemFiles,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
}
