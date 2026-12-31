package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CompareArrows
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.DriveEntity
import com.example.data.SyncDiffStatus
import com.example.data.TransferEntity
import com.example.data.TransferStatus
import com.example.data.TransferType
import com.example.data.deduplicateTransfers
import com.example.ui.components.EmptyStateView
import com.example.ui.components.HelpTopic
import com.example.ui.components.InfoIconButton
import com.example.ui.components.PillBadge
import com.example.ui.components.SectionHeader
import com.example.ui.components.formatBytes
import com.example.ui.components.formatSpeed
import com.example.ui.components.GlassBadge
import com.example.ui.components.GlassIconSquircle
import com.example.ui.components.GlowingProgressBar
import com.example.ui.components.LiquidGlassCard
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.FindReplace
import androidx.compose.material.icons.filled.HelpOutline
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.ButtonDefaults
import com.example.protocol.ConflictActionPhase
import com.example.protocol.ConflictTaskUiState
import com.example.protocol.RemoteConflictInfo
import com.example.protocol.RemoteConflictKind
import com.example.ui.theme.AirAmber
import com.example.ui.theme.AirTeal
import com.example.ui.theme.LocalLiquidGlassPalette
import com.example.ui.viewmodel.SyncCompareState

private enum class TransferFilter(val label: String) {
    ALL("All"), ACTIVE("Active"), COMPLETED("Done"), FAILED("Failed")
}

@Composable
fun TransfersScreen(
    drives: List<DriveEntity>,
    transfers: List<TransferEntity>,
    syncState: SyncCompareState,
    onCancelTransfer: (String) -> Unit,
    onRetryTransfer: (TransferEntity) -> Unit,
    onReplaceConflict: (TransferEntity) -> Unit = {},
    onDeleteRemoteConflict: (TransferEntity) -> Unit = {},
    onSkipAndVerifyConflict: (TransferEntity) -> Unit = {},
    conflictUiStates: Map<String, ConflictTaskUiState> = emptyMap(),
    isBulkVerifying: Boolean = false,
    onBulkVerifyIdentical: () -> Unit = {},
    onClearFinished: () -> Unit,
    onClearHistory: () -> Unit = onClearFinished,
    onUpdateSyncSelection: (DriveEntity?, String, DriveEntity?, String) -> Unit,
    onRunCompare: () -> Unit,
    onExecuteSync: () -> Unit,
    stalledTransferIds: Set<String> = emptySet(),
    showCompareCard: Boolean = true,
    openCompareRequest: Int = 0,
    modifier: Modifier = Modifier
) {
    var filter by remember { mutableStateOf(TransferFilter.ALL) }
    var showSyncDialog by remember { mutableStateOf(false) }
    var pendingReplaceConfirm by remember { mutableStateOf<Pair<TransferEntity, RemoteConflictInfo>?>(null) }
    var pendingDeleteConfirm by remember { mutableStateOf<Pair<TransferEntity, RemoteConflictInfo>?>(null) }

    androidx.compose.runtime.LaunchedEffect(openCompareRequest) {
        if (openCompareRequest > 0) {
            val mounted = drives.filter { it.isMounted }
            if (syncState.sourceDrive == null && mounted.isNotEmpty()) {
                onUpdateSyncSelection(mounted.first(), "/", mounted.getOrNull(1) ?: mounted.first(), "/Backups")
            }
            showSyncDialog = true
        }
    }

    val dedupedTransfers = remember(transfers) { deduplicateTransfers(transfers) }
    val activeAndFailed = remember(dedupedTransfers) {
        dedupedTransfers.filter { it.statusEnum != TransferStatus.COMPLETED }
    }
    val completedHistory = remember(dedupedTransfers) {
        dedupedTransfers
            .filter { it.statusEnum == TransferStatus.COMPLETED }
            .sortedByDescending { it.updatedAtMs }
            .take(5)
    }
    val filteredQueue = remember(activeAndFailed, filter) {
        when (filter) {
            TransferFilter.ALL -> activeAndFailed
            TransferFilter.ACTIVE -> activeAndFailed.filter { it.statusEnum == TransferStatus.RUNNING || it.statusEnum == TransferStatus.QUEUED || it.statusEnum.isWaiting }
            TransferFilter.COMPLETED -> emptyList()
            TransferFilter.FAILED -> activeAndFailed.filter { it.statusEnum == TransferStatus.FAILED || it.statusEnum == TransferStatus.CANCELLED }
        }
    }

    val eligibleIdenticalCount = remember(filteredQueue, conflictUiStates) {
        filteredQueue.count { transfer ->
            RemoteConflictInfo.isEligibleForBulkIdenticalVerify(
                status = transfer.statusEnum,
                errorMessage = transfer.errorMessage,
                targetPath = transfer.targetPath,
                totalBytes = transfer.totalBytes,
                uiConflict = conflictUiStates[transfer.id]?.conflict
            )
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = Color.Transparent
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = innerPadding.calculateBottomPadding()),
            contentAlignment = Alignment.TopCenter
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 720.dp),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 112.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (showCompareCard) {
                    item {
                        LiquidGlassCard(
                            accentGlow = LocalLiquidGlassPalette.current.accentViolet,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Surface(
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.size(44.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(Icons.Filled.CompareArrows, null, tint = MaterialTheme.colorScheme.primary)
                                    }
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text("Folder Compare & Sync", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f, fill = false))
                                        InfoIconButton(topic = HelpTopic.FOLDER_COMPARE_SYNC)
                                    }
                                    Text(
                                        "Mirror missing or newer files between any two mounted drives",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Button(
                                    onClick = {
                                        val mounted = drives.filter { it.isMounted }
                                        if (syncState.sourceDrive == null && mounted.isNotEmpty()) {
                                            onUpdateSyncSelection(mounted.first(), "/", mounted.getOrNull(1) ?: mounted.first(), "/Backups")
                                        }
                                        showSyncDialog = true
                                    },
                                    modifier = Modifier.testTag("open_sync_dialog_button")
                                ) {
                                    Text("Sync")
                                }
                            }
                        }
                    }
                }

                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            TransferFilter.entries.forEach { f ->
                                FilterChip(
                                    selected = filter == f,
                                    onClick = { filter = f },
                                    label = { Text(f.label) }
                                )
                            }
                        }
                        if (dedupedTransfers.any { it.statusEnum in listOf(TransferStatus.COMPLETED, TransferStatus.FAILED, TransferStatus.CANCELLED) }) {
                            IconButton(
                                onClick = onClearFinished,
                                modifier = Modifier.testTag("clear_transfers_button")
                            ) {
                                Icon(Icons.Filled.DeleteSweep, contentDescription = "Clear finished")
                            }
                        }
                    }
                }

                if (filter != TransferFilter.COMPLETED) {
                    item {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                SectionHeader(
                                    title = "ACTIVE UPLOAD QUEUE",
                                    trailing = "${filteredQueue.size} ITEMS",
                                    modifier = Modifier.weight(1f)
                                )
                                InfoIconButton(topic = HelpTopic.TRANSFER_QUEUE)
                            }
                            if (eligibleIdenticalCount > 0 || isBulkVerifying) {
                                androidx.compose.material3.FilledTonalButton(
                                    onClick = onBulkVerifyIdentical,
                                    enabled = !isBulkVerifying && eligibleIdenticalCount > 0,
                                    shape = RoundedCornerShape(12.dp),
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("bulk_verify_identical_button")
                                ) {
                                    if (isBulkVerifying) {
                                        androidx.compose.material3.CircularProgressIndicator(
                                            modifier = Modifier.size(14.dp),
                                            strokeWidth = 2.dp
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            "Verifying...",
                                            style = MaterialTheme.typography.labelMedium,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    } else {
                                        Icon(
                                            Icons.Filled.Verified,
                                            contentDescription = "Verify all identical files",
                                            modifier = Modifier.size(15.dp)
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            "Verify All Identical ($eligibleIdenticalCount)",
                                            style = MaterialTheme.typography.labelMedium,
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (filteredQueue.isEmpty()) {
                        item {
                            EmptyStateView(
                                icon = Icons.Filled.Sync,
                                title = stringResource(R.string.empty_transfers_title),
                                subtitle = stringResource(R.string.empty_transfers_subtitle)
                            )
                        }
                    } else {
                        items(filteredQueue, key = { it.id }) { transfer ->
                            val uiState = conflictUiStates[transfer.id]
                            TransferRowCard(
                                transfer = transfer,
                                isStalledRecovering = transfer.id in stalledTransferIds,
                                conflictUiState = uiState,
                                onCancel = { onCancelTransfer(transfer.id) },
                                onRetry = { onRetryTransfer(transfer) },
                                onRequestReplace = { info -> pendingReplaceConfirm = transfer to info },
                                onRequestDeleteRemote = { info -> pendingDeleteConfirm = transfer to info },
                                onSkipAndVerify = { onSkipAndVerifyConflict(transfer) }
                            )
                        }
                    }
                }

                if (filter == TransferFilter.ALL || filter == TransferFilter.COMPLETED) {
                    item {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            SectionHeader(
                                title = "COMPLETED / NOTIFICATIONS",
                                trailing = "${completedHistory.size}/5",
                                modifier = Modifier.weight(1f)
                            )
                            if (completedHistory.isNotEmpty()) {
                                androidx.compose.material3.TextButton(
                                    onClick = onClearHistory,
                                    modifier = Modifier.testTag("clear_history_button")
                                ) {
                                    Text("Clear History")
                                }
                            }
                        }
                    }
                    if (completedHistory.isEmpty() && filter == TransferFilter.COMPLETED) {
                        item {
                            EmptyStateView(
                                icon = Icons.Filled.CheckCircle,
                                title = "No recent completions",
                                subtitle = "Up to the 5 most recent verified uploads and downloads appear here."
                            )
                        }
                    } else {
                        items(completedHistory, key = { "done_${it.id}" }) { transfer ->
                            TransferRowCard(
                                transfer = transfer,
                                isStalledRecovering = false,
                                conflictUiState = conflictUiStates[transfer.id],
                                onCancel = {},
                                onRetry = { onRetryTransfer(transfer) },
                                onRequestReplace = {},
                                onRequestDeleteRemote = {},
                                onSkipAndVerify = {}
                            )
                        }
                    }
                }
            }
        }
    }

    if (showSyncDialog) {
        SyncCompareDialog(
            drives = drives.filter { it.isMounted },
            state = syncState,
            onUpdateSelection = onUpdateSyncSelection,
            onCompare = onRunCompare,
            onExecuteSync = {
                onExecuteSync()
                showSyncDialog = false
            },
            onDismiss = { showSyncDialog = false }
        )
    }

    pendingReplaceConfirm?.let { (transfer, info) ->
        AlertDialog(
            onDismissRequest = { pendingReplaceConfirm = null },
            icon = {
                Icon(
                    imageVector = Icons.Filled.FindReplace,
                    contentDescription = null,
                    tint = LocalLiquidGlassPalette.current.accentViolet
                )
            },
            title = { Text("Replace Remote File?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = com.example.workers.UploadTaskKey.formatDisplayLabel(transfer),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Remote path: ${info.remotePath.ifBlank { transfer.targetPath }}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = buildString {
                            append("Local: ${formatBytes(info.localSize.coerceAtLeast(transfer.totalBytes))}")
                            append("  •  ")
                            append("Remote: ${if (info.remoteSize >= 0L) formatBytes(info.remoteSize) else "Unknown"}")
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = LocalLiquidGlassPalette.current.accentAmber
                    )
                    Text(
                        text = "This deletes ONLY the remote file on TeraBox, verifies removal via /api/list, resets this upload task, and starts uploading again. Your local file stays safe.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingReplaceConfirm = null
                        onReplaceConflict(transfer)
                    },
                    modifier = Modifier.testTag("confirm_replace_remote_button")
                ) {
                    Text("Replace File")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingReplaceConfirm = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    pendingDeleteConfirm?.let { (transfer, info) ->
        AlertDialog(
            onDismissRequest = { pendingDeleteConfirm = null },
            icon = {
                Icon(
                    imageVector = Icons.Filled.DeleteForever,
                    contentDescription = null,
                    tint = LocalLiquidGlassPalette.current.accentRose
                )
            },
            title = { Text("Delete Remote File Only?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = com.example.workers.UploadTaskKey.formatDisplayLabel(transfer),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Remote path: ${info.remotePath.ifBlank { transfer.targetPath }}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "Only the remote TeraBox copy will be deleted and verified via /api/list. Your local file and upload task will remain intact so you can tap Retry anytime.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingDeleteConfirm = null
                        onDeleteRemoteConflict(transfer)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    modifier = Modifier.testTag("confirm_delete_remote_button")
                ) {
                    Text("Delete Remote")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteConfirm = null }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TransferRowCard(
    transfer: TransferEntity,
    isStalledRecovering: Boolean = false,
    conflictUiState: ConflictTaskUiState? = null,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onRequestReplace: (RemoteConflictInfo) -> Unit,
    onRequestDeleteRemote: (RemoteConflictInfo) -> Unit,
    onSkipAndVerify: () -> Unit
) {
    val glass = LocalLiquidGlassPalette.current
    val status = transfer.statusEnum
    val conflictInfo = remember(transfer.errorMessage, transfer.targetPath, transfer.totalBytes, conflictUiState?.conflict) {
        conflictUiState?.conflict ?: if (status == TransferStatus.FAILED || status == TransferStatus.CANCELLED) {
            RemoteConflictInfo.parseFromErrorMessage(
                errorMessage = transfer.errorMessage,
                fallbackRemotePath = transfer.targetPath,
                fallbackLocalSize = transfer.totalBytes
            )
        } else null
    }
    val isBusy = conflictUiState?.isBusy == true
    val statusColor = when {
        isBusy -> glass.accentCyan
        conflictInfo != null && status == TransferStatus.FAILED -> when (conflictInfo.kind) {
            RemoteConflictKind.INCOMPLETE -> glass.accentAmber
            RemoteConflictKind.IDENTICAL -> glass.accentSky
            RemoteConflictKind.DIFFERENT -> glass.accentRose
            RemoteConflictKind.UNCERTAIN -> glass.accentAmber
        }
        status == TransferStatus.COMPLETED -> glass.accentEmerald
        status.isWaiting -> glass.accentAmber
        status == TransferStatus.RUNNING || status == TransferStatus.QUEUED -> glass.accentMagenta
        status == TransferStatus.FAILED -> glass.accentRose
        else -> glass.accentAmber
    }
    val typeIcon = when (transfer.typeEnum) {
        TransferType.UPLOAD -> Icons.Filled.ArrowUpward
        TransferType.DOWNLOAD -> Icons.Filled.ArrowDownward
        else -> Icons.Filled.Sync
    }

    LiquidGlassCard(
        cornerRadius = 20.dp,
        accentGlow = statusColor,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("transfer_card_${transfer.id}")
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                GlassIconSquircle(
                    icon = when {
                        isBusy -> Icons.Filled.Sync
                        conflictInfo != null && status == TransferStatus.FAILED -> when (conflictInfo.kind) {
                            RemoteConflictKind.INCOMPLETE -> Icons.Filled.WarningAmber
                            RemoteConflictKind.IDENTICAL -> Icons.Filled.CloudDone
                            RemoteConflictKind.DIFFERENT -> Icons.Filled.ErrorOutline
                            RemoteConflictKind.UNCERTAIN -> Icons.Filled.HelpOutline
                        }
                        status == TransferStatus.COMPLETED -> Icons.Filled.CheckCircle
                        status.isWaiting -> Icons.Filled.WarningAmber
                        status == TransferStatus.FAILED -> Icons.Filled.ErrorOutline
                        else -> typeIcon
                    },
                    accent = statusColor,
                    size = 40.dp,
                    iconSize = 20.dp
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = com.example.workers.UploadTaskKey.formatDisplayLabel(transfer),
                        style = MaterialTheme.typography.titleSmall,
                        color = glass.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${transfer.sourceDriveLabel} → ${transfer.targetDriveLabel}",
                        style = MaterialTheme.typography.bodySmall,
                        color = glass.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                GlassBadge(
                    text = when {
                        isBusy -> "WORKING"
                        conflictInfo != null && status == TransferStatus.FAILED -> conflictInfo.kind.label.uppercase()
                        else -> status.label.uppercase()
                    },
                    accent = statusColor
                )
            }

            if (isStalledRecovering) {
                Spacer(Modifier.height(6.dp))
                GlassBadge(text = "Stalled — Auto-restarting...", accent = glass.accentAmber)
            }

            Spacer(Modifier.height(10.dp))

            if (status == TransferStatus.RUNNING || status == TransferStatus.QUEUED || (status.isWaiting && transfer.progressFraction > 0f)) {
                GlowingProgressBar(
                    progress = transfer.progressFraction,
                    startColor = if (status.isWaiting) glass.accentAmber else glass.accentCyan,
                    endColor = if (status.isWaiting) glass.accentAmber else glass.accentMagenta
                )
                Spacer(Modifier.height(6.dp))
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                val stats = buildString {
                    append(formatBytes(transfer.transferredBytes))
                    if (transfer.totalBytes > 0L) append(" / ${formatBytes(transfer.totalBytes)}")
                    if (transfer.speedBytesPerSec > 0L && status == TransferStatus.RUNNING) {
                        append("  •  ${formatSpeed(transfer.speedBytesPerSec)}")
                    }
                }
                Text(
                    text = stats,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row {
                    if (status == TransferStatus.RUNNING || status == TransferStatus.QUEUED) {
                        IconButton(onClick = onCancel, enabled = !isBusy) {
                            Icon(Icons.Filled.Close, contentDescription = "Cancel transfer")
                        }
                    } else if ((status == TransferStatus.FAILED || status == TransferStatus.CANCELLED || status.isWaiting) && conflictInfo == null && !isBusy) {
                        IconButton(
                            onClick = onRetry,
                            modifier = Modifier.testTag("retry_transfer_${transfer.id}")
                        ) {
                            Icon(Icons.Filled.Replay, contentDescription = "Retry transfer")
                        }
                    }
                }
            }

            if (conflictInfo != null && status == TransferStatus.FAILED) {
                Spacer(Modifier.height(8.dp))
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = statusColor.copy(alpha = if (glass.isDark) 0.14f else 0.10f),
                    border = BorderStroke(1.dp, statusColor.copy(alpha = 0.45f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("conflict_banner_${transfer.id}")
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = conflictInfo.kind.label,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = statusColor
                            )
                            val sizeSummary = buildString {
                                append("Local ${formatBytes(conflictInfo.localSize.coerceAtLeast(transfer.totalBytes))}")
                                append(" • Remote ")
                                append(if (conflictInfo.remoteSize >= 0L) formatBytes(conflictInfo.remoteSize) else "Unknown")
                            }
                            Text(
                                text = sizeSummary,
                                style = MaterialTheme.typography.labelSmall,
                                color = glass.textSecondary
                            )
                        }
                        if (conflictInfo.reason.isNotBlank()) {
                            Text(
                                text = conflictInfo.reason,
                                style = MaterialTheme.typography.bodySmall,
                                color = glass.textPrimary
                            )
                        }
                    }
                }
            } else if (status.isWaiting) {
                Spacer(Modifier.height(8.dp))
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = glass.accentAmber.copy(alpha = if (glass.isDark) 0.14f else 0.10f),
                    border = BorderStroke(1.dp, glass.accentAmber.copy(alpha = 0.45f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("waiting_banner_${transfer.id}")
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = status.label,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = glass.accentAmber
                            )
                            Text(
                                text = "PAUSED • NOT FAILED",
                                style = MaterialTheme.typography.labelSmall,
                                color = glass.textSecondary
                            )
                        }
                        if (transfer.errorMessage.isNotBlank()) {
                            Text(
                                text = RemoteConflictInfo.stripMarker(transfer.errorMessage),
                                style = MaterialTheme.typography.bodySmall,
                                color = glass.textPrimary
                            )
                        }
                        val hint = when (status) {
                            TransferStatus.WAITING_FOR_STAGING_SPACE ->
                                "Free persistent storage or raise the SAF Staging Budget in Settings, then tap Retry."
                            else ->
                                "Grant seekable access or free staging storage for this file, then tap Retry."
                        }
                        Text(
                            text = hint,
                            style = MaterialTheme.typography.labelSmall,
                            color = glass.textSecondary
                        )
                        OutlinedButton(
                            onClick = onRetry,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("retry_waiting_${transfer.id}"),
                            border = BorderStroke(1.dp, glass.accentAmber.copy(alpha = 0.7f)),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = glass.accentAmber)
                        ) {
                            Icon(Icons.Filled.Replay, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Retry Upload")
                        }
                    }
                }
            } else if (transfer.errorMessage.isNotBlank() && status == TransferStatus.RUNNING) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = transfer.errorMessage,
                    style = MaterialTheme.typography.labelSmall,
                    color = glass.textSecondary
                )
            } else if (transfer.errorMessage.isNotBlank() && status == TransferStatus.FAILED) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = RemoteConflictInfo.stripMarker(transfer.errorMessage),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            if (!conflictUiState?.feedbackMessage.isNullOrBlank() && !isBusy) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = conflictUiState?.feedbackMessage.orEmpty(),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (conflictUiState?.feedbackIsError == true) glass.accentRose else glass.accentEmerald
                )
            }

            if (status == TransferStatus.FAILED || status == TransferStatus.CANCELLED || isBusy) {
                Spacer(Modifier.height(10.dp))
                AnimatedContent(
                    targetState = isBusy,
                    label = "conflict_action_state"
                ) { busy ->
                    if (busy) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = glass.accentCyan.copy(alpha = if (glass.isDark) 0.16f else 0.12f),
                            border = BorderStroke(1.dp, glass.accentCyan.copy(alpha = 0.45f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("conflict_loading_${transfer.id}")
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = glass.accentCyan
                                )
                                Text(
                                    text = conflictUiState?.phase?.loadingLabel.orEmpty()
                                        .ifBlank { ConflictActionPhase.RESOLVING.loadingLabel },
                                    style = MaterialTheme.typography.labelLarge,
                                    color = glass.textPrimary,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    } else if (conflictInfo != null && status == TransferStatus.FAILED) {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (conflictInfo.kind == RemoteConflictKind.IDENTICAL) {
                                Button(
                                    onClick = onSkipAndVerify,
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("skip_verify_${transfer.id}"),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = glass.accentSky,
                                        contentColor = Color.White
                                    )
                                ) {
                                    Icon(Icons.Filled.CloudDone, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Skip & Verify")
                                }
                            }
                            if (conflictInfo.canDeleteRemote) {
                                Button(
                                    onClick = { onRequestReplace(conflictInfo) },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("replace_file_${transfer.id}"),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = glass.accentCyan,
                                        contentColor = if (glass.isDark) Color(0xFF071310) else Color.White
                                    )
                                ) {
                                    Icon(Icons.Filled.FindReplace, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Replace File")
                                }
                                OutlinedButton(
                                    onClick = { onRequestDeleteRemote(conflictInfo) },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("delete_remote_${transfer.id}"),
                                    border = BorderStroke(1.dp, glass.accentRose.copy(alpha = 0.7f)),
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = glass.accentRose)
                                ) {
                                    Icon(Icons.Filled.DeleteForever, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Delete Remote")
                                }
                            }
                            OutlinedButton(
                                onClick = onRetry,
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("retry_conflict_${transfer.id}")
                            ) {
                                Icon(Icons.Filled.Replay, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Retry")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SyncCompareDialog(
    drives: List<DriveEntity>,
    state: SyncCompareState,
    onUpdateSelection: (DriveEntity?, String, DriveEntity?, String) -> Unit,
    onCompare: () -> Unit,
    onExecuteSync: () -> Unit,
    onDismiss: () -> Unit
) {
    var srcPath by remember(state.sourcePath) { mutableStateOf(state.sourcePath) }
    var dstPath by remember(state.targetPath) { mutableStateOf(state.targetPath) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Compare & Sync Folders") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Source Drive", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    drives.forEach { d ->
                        FilterChip(
                            selected = state.sourceDrive?.id == d.id,
                            onClick = { onUpdateSelection(d, srcPath, state.targetDrive, dstPath) },
                            label = { Text("${d.normalizedLetter} ${d.name}") }
                        )
                    }
                }
                OutlinedTextField(
                    value = srcPath,
                    onValueChange = {
                        srcPath = it
                        onUpdateSelection(state.sourceDrive, it, state.targetDrive, dstPath)
                    },
                    label = { Text("Source Folder Path") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Text("Target Drive", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    drives.forEach { d ->
                        FilterChip(
                            selected = state.targetDrive?.id == d.id,
                            onClick = { onUpdateSelection(state.sourceDrive, srcPath, d, dstPath) },
                            label = { Text("${d.normalizedLetter} ${d.name}") }
                        )
                    }
                }
                OutlinedTextField(
                    value = dstPath,
                    onValueChange = {
                        dstPath = it
                        onUpdateSelection(state.sourceDrive, srcPath, state.targetDrive, it)
                    },
                    label = { Text("Target Folder Path") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedButton(
                    onClick = onCompare,
                    enabled = state.sourceDrive != null && state.targetDrive != null && !state.isComparing,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (state.isComparing) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                    }
                    Text("Compare Folders")
                }

                if (state.error != null) {
                    Text(state.error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }

                if (state.diffs.isNotEmpty()) {
                    val onlySrc = state.diffs.count { it.status == SyncDiffStatus.ONLY_IN_SOURCE }
                    val newerSrc = state.diffs.count { it.status == SyncDiffStatus.SOURCE_NEWER }
                    val same = state.diffs.count { it.status == SyncDiffStatus.SAME }
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "$onlySrc missing in target • $newerSrc newer • $same identical",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            state.diffs.take(5).forEach { diff ->
                                val tag = when (diff.status) {
                                    SyncDiffStatus.ONLY_IN_SOURCE -> "+ Copy"
                                    SyncDiffStatus.SOURCE_NEWER -> "↑ Update"
                                    SyncDiffStatus.ONLY_IN_TARGET -> "Target only"
                                    SyncDiffStatus.TARGET_NEWER -> "Target newer"
                                    SyncDiffStatus.SAME -> "= Match"
                                }
                                Text(
                                    text = "$tag  ${diff.fileName}",
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onExecuteSync,
                enabled = state.diffs.any { it.status == SyncDiffStatus.ONLY_IN_SOURCE || it.status == SyncDiffStatus.SOURCE_NEWER }
            ) {
                Text("Push Changes")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}
