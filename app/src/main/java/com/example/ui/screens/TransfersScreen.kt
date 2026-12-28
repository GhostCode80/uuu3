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
import com.example.ui.theme.AirAmber
import com.example.ui.theme.AirTeal
import com.example.ui.theme.GlassAmber
import com.example.ui.theme.GlassCyan
import com.example.ui.theme.GlassEmerald
import com.example.ui.theme.GlassMagenta
import com.example.ui.theme.GlassRose
import com.example.ui.theme.GlassTextPrimary
import com.example.ui.theme.GlassTextSecondary
import com.example.ui.theme.GlassViolet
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
    onClearFinished: () -> Unit,
    onClearHistory: () -> Unit = onClearFinished,
    onUpdateSyncSelection: (DriveEntity?, String, DriveEntity?, String) -> Unit,
    onRunCompare: () -> Unit,
    onExecuteSync: () -> Unit,
    stalledTransferIds: Set<String> = emptySet(),
    modifier: Modifier = Modifier
) {
    var filter by remember { mutableStateOf(TransferFilter.ALL) }
    var showSyncDialog by remember { mutableStateOf(false) }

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
            TransferFilter.ACTIVE -> activeAndFailed.filter { it.statusEnum == TransferStatus.RUNNING || it.statusEnum == TransferStatus.QUEUED }
            TransferFilter.COMPLETED -> emptyList()
            TransferFilter.FAILED -> activeAndFailed.filter { it.statusEnum == TransferStatus.FAILED || it.statusEnum == TransferStatus.CANCELLED }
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
                item {
                    LiquidGlassCard(
                        accentGlow = GlassViolet,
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
                        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            SectionHeader(title = "ACTIVE UPLOAD QUEUE", trailing = "${filteredQueue.size} ITEMS", modifier = Modifier.weight(1f))
                            InfoIconButton(topic = HelpTopic.TRANSFER_QUEUE)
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
                            TransferRowCard(
                                transfer = transfer,
                                isStalledRecovering = transfer.id in stalledTransferIds,
                                onCancel = { onCancelTransfer(transfer.id) },
                                onRetry = { onRetryTransfer(transfer) }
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
                                onCancel = {},
                                onRetry = { onRetryTransfer(transfer) }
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
}

@Composable
private fun TransferRowCard(
    transfer: TransferEntity,
    isStalledRecovering: Boolean = false,
    onCancel: () -> Unit,
    onRetry: () -> Unit
) {
    val status = transfer.statusEnum
    val statusColor = when (status) {
        TransferStatus.COMPLETED -> GlassEmerald
        TransferStatus.RUNNING, TransferStatus.QUEUED -> GlassMagenta
        TransferStatus.FAILED -> GlassRose
        TransferStatus.CANCELLED -> GlassAmber
    }
    val typeIcon = when (transfer.typeEnum) {
        TransferType.UPLOAD -> Icons.Filled.ArrowUpward
        TransferType.DOWNLOAD -> Icons.Filled.ArrowDownward
        else -> Icons.Filled.Sync
    }

    LiquidGlassCard(
        cornerRadius = 20.dp,
        accentGlow = statusColor,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                GlassIconSquircle(
                    icon = when (status) {
                        TransferStatus.COMPLETED -> Icons.Filled.CheckCircle
                        TransferStatus.FAILED -> Icons.Filled.ErrorOutline
                        else -> typeIcon
                    },
                    accent = statusColor,
                    size = 40.dp,
                    iconSize = 20.dp
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = transfer.fileName,
                        style = MaterialTheme.typography.titleSmall,
                        color = GlassTextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${transfer.sourceDriveLabel} → ${transfer.targetDriveLabel}",
                        style = MaterialTheme.typography.bodySmall,
                        color = GlassTextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                GlassBadge(text = status.label.uppercase(), accent = statusColor)
            }

            if (isStalledRecovering) {
                Spacer(Modifier.height(6.dp))
                GlassBadge(text = "Stalled — Auto-restarting...", accent = GlassAmber)
            }

            Spacer(Modifier.height(10.dp))

            if (status == TransferStatus.RUNNING || status == TransferStatus.QUEUED) {
                GlowingProgressBar(
                    progress = transfer.progressFraction,
                    startColor = GlassCyan,
                    endColor = GlassMagenta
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
                        IconButton(onClick = onCancel) {
                            Icon(Icons.Filled.Close, contentDescription = "Cancel transfer")
                        }
                    } else if (status == TransferStatus.FAILED || status == TransferStatus.CANCELLED) {
                        IconButton(onClick = onRetry) {
                            Icon(Icons.Filled.Replay, contentDescription = "Retry transfer")
                        }
                    }
                }
            }

            if (transfer.errorMessage.isNotBlank() && status == TransferStatus.FAILED) {
                Text(
                    text = transfer.errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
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
