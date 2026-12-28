package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.FileLifecycleStage
import com.example.data.TorrentEntity
import com.example.data.TorrentFileEntity
import com.example.data.TorrentFilePriority
import com.example.data.TorrentProgressMetrics
import com.example.data.naturalCompare
import com.example.torrent.TorrentCloudService
import com.example.ui.components.GlassBadge
import com.example.ui.components.GlowingProgressBar
import com.example.ui.components.LiquidGlassCard
import com.example.ui.components.formatBytes
import com.example.ui.components.formatSpeed
import com.example.ui.theme.LocalLiquidGlassPalette
import com.example.workers.ActiveUploadSlot
import com.example.workers.ReconcileStatus
import java.util.Locale

private sealed class ChecklistRow(val key: String, val depth: Int) {
    class FolderNode(
        val folderPath: String,
        val folderName: String,
        depth: Int,
        val fileCount: Int,
        val doneCount: Int,
        val dlDoneCount: Int,
        val totalBytes: Long,
        val expanded: Boolean
    ) : ChecklistRow("dir::$folderPath", depth)

    class FileNode(
        val file: TorrentFileEntity,
        depth: Int
    ) : ChecklistRow("file::${file.id}", depth)
}

private class ChecklistMutableDir(val name: String, val fullPath: String) {
    val dirs = linkedMapOf<String, ChecklistMutableDir>()
    val files = mutableListOf<TorrentFileEntity>()
    var fileCount = 0
    var doneCount = 0
    var dlDoneCount = 0
    var totalBytes = 0L
}

private fun buildChecklistTreeRows(
    files: List<TorrentFileEntity>,
    isCloudTorrent: Boolean,
    expandedMap: Map<String, Boolean>
): List<ChecklistRow> {
    val root = ChecklistMutableDir("", "")
    for (f in files) {
        val clean = f.relativePath.replace('\\', '/').trim('/')
        val parts = if (clean.isBlank()) listOf(f.fileName) else clean.split('/').filter { it.isNotEmpty() }
        var cur = root
        val pathBuilder = StringBuilder()
        for (i in 0 until (parts.size - 1)) {
            val seg = parts[i]
            if (pathBuilder.isNotEmpty()) pathBuilder.append('/')
            pathBuilder.append(seg)
            val full = pathBuilder.toString()
            cur = cur.dirs.getOrPut(seg) { ChecklistMutableDir(seg, full) }
        }
        cur.files.add(f)
    }

    fun rollup(node: ChecklistMutableDir) {
        var fc = 0
        var done = 0
        var dlDone = 0
        var bytes = 0L
        for (child in node.dirs.values) {
            rollup(child)
            fc += child.fileCount
            done += child.doneCount
            dlDone += child.dlDoneCount
            bytes += child.totalBytes
        }
        for (f in node.files) {
            if (!f.isEffectivePadding) {
                fc++
                bytes += f.sizeBytes.coerceAtLeast(0L)
                val isDl = f.isDownloadDoneOrLater
                val isUl = f.isUploadVerifiedOrLater ||
                    f.stageEnum == FileLifecycleStage.REMOTE_VERIFIED ||
                    f.stageEnum == FileLifecycleStage.LOCAL_DELETE_PENDING ||
                    f.stageEnum == FileLifecycleStage.COMPLETED
                if (isDl) dlDone++
                if (if (isCloudTorrent) isUl else isDl) done++
            }
        }
        node.fileCount = fc
        node.doneCount = done
        node.dlDoneCount = dlDone
        node.totalBytes = bytes
    }
    rollup(root)

    val out = mutableListOf<ChecklistRow>()
    fun flatten(node: ChecklistMutableDir, depth: Int) {
        node.dirs.values
            .sortedWith { a, b -> naturalCompare(a.name, b.name) }
            .forEach { dir ->
                val expanded = expandedMap[dir.fullPath] ?: true
                out.add(
                    ChecklistRow.FolderNode(
                        folderPath = dir.fullPath,
                        folderName = dir.name,
                        depth = depth,
                        fileCount = dir.fileCount,
                        doneCount = dir.doneCount,
                        dlDoneCount = dir.dlDoneCount,
                        totalBytes = dir.totalBytes,
                        expanded = expanded
                    )
                )
                if (expanded) flatten(dir, depth + 1)
            }
        node.files
            .sortedBy { it.fileIndex }
            .forEach { out.add(ChecklistRow.FileNode(it, depth)) }
    }
    flatten(root, 0)
    return out
}

@Composable
fun TorrentDetailsScreen(
    torrent: TorrentEntity,
    files: List<TorrentFileEntity>,
    metrics: TorrentProgressMetrics?,
    liveProgress: TorrentCloudService.Companion.LiveTorrentProgress?,
    activeUploadSlots: List<ActiveUploadSlot>,
    reconcileStatus: ReconcileStatus,
    onBack: () -> Unit,
    onVerifyAndSync: () -> Unit,
    onChangePriority: (TorrentFileEntity, TorrentFilePriority) -> Unit,
    onRetryFile: (Int) -> Unit,
    onOpenLocalFile: (TorrentFileEntity) -> Unit,
    modifier: Modifier = Modifier
) {
    BackHandler(onBack = onBack)
    val glass = LocalLiquidGlassPalette.current
    val expandedState = remember(torrent.id) { mutableStateMapOf<String, Boolean>() }
    val slotByFileRowId = remember(activeUploadSlots) { activeUploadSlots.associateBy { it.fileRowId } }
    val isReconcilingThis = reconcileStatus.isRunning &&
        (reconcileStatus.activeTorrentId == null || reconcileStatus.activeTorrentId == torrent.id)

    val rows = remember(files, expandedState.toMap(), torrent.downloadToCloud) {
        buildChecklistTreeRows(files, torrent.downloadToCloud, expandedState)
    }

    val dlFraction = metrics?.dlByteFraction ?: torrent.progress.coerceIn(0f, 1f)
    val ulFraction = metrics?.ulByteFraction ?: 0f

    Column(
        modifier = modifier
            .fillMaxSize()
            .testTag("torrent_details_screen")
    ) {
        // Header bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier.testTag("details_back_button")
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back to Downloads",
                    tint = glass.textPrimary
                )
            }
            Column(modifier = Modifier.weight(1f).padding(horizontal = 4.dp)) {
                Text(
                    text = torrent.name,
                    color = glass.textPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (torrent.downloadToCloud) {
                        "${torrent.engineProfileEnum.label} • Cloud Sync Checklist"
                    } else {
                        "${torrent.engineProfileEnum.label} • Local Checklist"
                    },
                    color = glass.textSecondary,
                    fontSize = 11.sp,
                    maxLines = 1
                )
            }
            IconButton(
                onClick = onVerifyAndSync,
                enabled = !isReconcilingThis,
                modifier = Modifier.testTag("details_verify_sync_button")
            ) {
                if (isReconcilingThis) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = glass.accentEmerald
                    )
                } else {
                    Icon(
                        imageVector = Icons.Filled.Sync,
                        contentDescription = "Verify and Sync Files",
                        tint = glass.accentEmerald
                    )
                }
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 112.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Overall summary card
            item(key = "details_summary") {
                LiquidGlassCard(
                    accentGlow = glass.accentCyan,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Overall Progress",
                                color = glass.textPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            val totalCount = metrics?.totalEligibleFiles ?: files.count { !it.isEffectivePadding }
                            val ulCount = metrics?.uploadedFiles ?: 0
                            val dlCount = metrics?.downloadedFiles ?: 0
                            GlassBadge(
                                text = if (torrent.downloadToCloud) "$ulCount/$totalCount cloud" else "$dlCount/$totalCount done",
                                accent = if (totalCount > 0 && (if (torrent.downloadToCloud) ulCount else dlCount) >= totalCount) glass.accentEmerald else glass.accentCyan
                            )
                        }
                        // DL bar
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(
                                    text = "Downloaded (${metrics?.downloadedFiles ?: 0}/${metrics?.totalEligibleFiles ?: 0})",
                                    color = glass.textSecondary,
                                    fontSize = 11.sp
                                )
                                Text(
                                    text = "${String.format(Locale.US, "%.1f", dlFraction * 100f)}% • ↓ ${formatSpeed(liveProgress?.dlSpeedBps ?: torrent.downloadSpeedBps)}",
                                    color = glass.accentCyan,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            GlowingProgressBar(dlFraction, height = 6.dp, startColor = glass.accentCyan, endColor = glass.accentEmerald)
                        }
                        // UL bar
                        if (torrent.downloadToCloud) {
                            val ulSpeed = activeUploadSlots.filter { it.torrentId == torrent.id }.sumOf { it.speedBps }
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(
                                        text = "Uploaded & Verified (${metrics?.uploadedFiles ?: 0}/${metrics?.totalEligibleFiles ?: 0})",
                                        color = glass.textSecondary,
                                        fontSize = 11.sp
                                    )
                                    Text(
                                        text = "${String.format(Locale.US, "%.1f", ulFraction * 100f)}% • ↑ ${formatSpeed(ulSpeed)}",
                                        color = glass.accentMagenta,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                                GlowingProgressBar(ulFraction, height = 6.dp, startColor = glass.accentViolet, endColor = glass.accentMagenta)
                            }
                        }
                        if (reconcileStatus.lastSummary.isNotBlank()) {
                            Text(
                                text = reconcileStatus.lastSummary,
                                color = if (isReconcilingThis) glass.accentEmerald else glass.textSecondary,
                                fontSize = 11.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Path: /Torrents/${torrent.name}/",
                                color = glass.textSecondary,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = onVerifyAndSync,
                                enabled = !isReconcilingThis,
                                modifier = Modifier.minimumInteractiveComponentSize()
                            ) {
                                Icon(Icons.Filled.Sync, contentDescription = null, modifier = Modifier.size(16.dp), tint = glass.accentEmerald)
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = if (isReconcilingThis) "Syncing…" else "Verify & Sync",
                                    color = glass.accentEmerald,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }
            }

            if (rows.isEmpty()) {
                item(key = "details_empty") {
                    LiquidGlassCard(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "No files indexed yet. Wait for metadata or tap Verify & Sync.",
                            color = glass.textSecondary,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                }
            } else {
                items(rows, key = { it.key }) { row ->
                    when (row) {
                        is ChecklistRow.FolderNode -> {
                            val indent = (row.depth * 12).coerceAtMost(60).dp
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = indent)
                                    .minimumInteractiveComponentSize()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(glass.subtleFill)
                                    .border(0.7.dp, glass.borderMid, RoundedCornerShape(14.dp))
                                    .clickable { expandedState[row.folderPath] = !row.expanded }
                                    .padding(horizontal = 12.dp, vertical = 10.dp)
                                    .testTag("checklist_folder_${row.folderPath}"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = if (row.expanded) Icons.Filled.FolderOpen else Icons.Filled.Folder,
                                    contentDescription = if (row.expanded) "Collapse folder" else "Expand folder",
                                    tint = glass.accentAmber,
                                    modifier = Modifier.size(20.dp)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = row.folderName,
                                        color = glass.textPrimary,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "DL ${row.dlDoneCount}/${row.fileCount} • ${formatBytes(row.totalBytes)}",
                                        color = glass.textSecondary,
                                        fontSize = 10.sp
                                    )
                                }
                                GlassBadge(
                                    text = "${row.doneCount}/${row.fileCount} done",
                                    accent = if (row.fileCount > 0 && row.doneCount >= row.fileCount) glass.accentEmerald else glass.accentCyan
                                )
                                Icon(
                                    imageVector = if (row.expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                    contentDescription = if (row.expanded) "Collapse" else "Expand",
                                    tint = glass.textSecondary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }

                        is ChecklistRow.FileNode -> {
                            val f = row.file
                            val indent = (row.depth * 12).coerceAtMost(60).dp
                            val slot = slotByFileRowId[f.id]
                            val liveBytes = if (liveProgress != null && f.fileIndex in liveProgress.fileProgress.indices && !f.isDownloadDoneOrLater) {
                                maxOf(f.downloadedBytes, liveProgress.fileProgress[f.fileIndex]).coerceIn(0L, f.sizeBytes.coerceAtLeast(0L))
                            } else f.downloadedBytes
                            val isDlDone = f.isDownloadDoneOrLater
                            val isUlVerified = f.isUploadVerifiedOrLater ||
                                f.stageEnum == FileLifecycleStage.REMOTE_VERIFIED ||
                                f.stageEnum == FileLifecycleStage.LOCAL_DELETE_PENDING ||
                                f.stageEnum == FileLifecycleStage.COMPLETED
                            val isFailedOrConflict = f.quarantined || f.remoteConflict ||
                                f.stageEnum == FileLifecycleStage.FAILED || f.stageEnum == FileLifecycleStage.REMOTE_CONFLICT
                            val dlPct = if (isDlDone) 1f else if (f.sizeBytes > 0L) (liveBytes.toFloat() / f.sizeBytes.toFloat()).coerceIn(0f, 1f) else f.progress.coerceIn(0f, 1f)
                            val ulBytes = if (isUlVerified) f.sizeBytes else maxOf(f.uploadedBytes, slot?.uploadedBytes ?: 0L).coerceIn(0L, f.sizeBytes.coerceAtLeast(0L))
                            val ulPct = if (isUlVerified) 1f else if (f.sizeBytes > 0L) (ulBytes.toFloat() / f.sizeBytes.toFloat()).coerceIn(0f, 1f) else 0f

                            val showUploadBar = torrent.downloadToCloud && (slot != null || (isDlDone && !isUlVerified) || f.stageEnum == FileLifecycleStage.UPLOADING || f.stageEnum == FileLifecycleStage.REMOTE_VERIFICATION)
                            val barProgress = if (showUploadBar) ulPct else dlPct
                            val barStart = when {
                                isFailedOrConflict -> glass.accentRose
                                isUlVerified -> glass.accentEmerald
                                showUploadBar -> glass.accentViolet
                                else -> glass.accentCyan
                            }
                            val barEnd = when {
                                isFailedOrConflict -> glass.accentRose
                                isUlVerified -> glass.accentCyan
                                showUploadBar -> glass.accentMagenta
                                else -> glass.accentEmerald
                            }
                            var prioMenuOpen by remember(f.id) { mutableStateOf(false) }

                            LiquidGlassCard(
                                cornerRadius = 14.dp,
                                accentGlow = if (isFailedOrConflict) glass.accentRose else if (isUlVerified) glass.accentEmerald else null,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = indent)
                                    .clickable(enabled = !f.localDeleted && f.isDownloadDoneOrLater) { onOpenLocalFile(f) }
                                    .testTag("checklist_file_${f.fileIndex}")
                            ) {
                                Column(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Icon(
                                            imageVector = when {
                                                isFailedOrConflict -> Icons.Filled.WarningAmber
                                                isUlVerified -> Icons.Filled.CloudDone
                                                slot != null -> Icons.Filled.CloudUpload
                                                isDlDone -> Icons.Filled.CheckCircle
                                                f.stageEnum == FileLifecycleStage.DOWNLOADING -> Icons.Filled.Download
                                                else -> Icons.Filled.InsertDriveFile
                                            },
                                            contentDescription = f.stageEnum.label,
                                            tint = when {
                                                isFailedOrConflict -> glass.accentRose
                                                isUlVerified -> glass.accentEmerald
                                                slot != null -> glass.accentMagenta
                                                isDlDone -> glass.accentCyan
                                                else -> glass.textSecondary
                                            },
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = f.fileName,
                                                color = glass.textPrimary,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = buildString {
                                                    append(formatBytes(f.sizeBytes))
                                                    append(" • ")
                                                    append(slot?.stage?.label ?: f.stageEnum.label)
                                                    if (slot != null && slot.speedBps > 0L) {
                                                        append(" • ↑ ${formatSpeed(slot.speedBps)}")
                                                    }
                                                },
                                                color = glass.textSecondary,
                                                fontSize = 10.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        // Priority selector chip
                                        Box {
                                            Text(
                                                text = f.priorityEnum.label,
                                                color = when (f.priorityEnum) {
                                                    TorrentFilePriority.SKIP -> glass.accentRose
                                                    TorrentFilePriority.HIGH -> glass.accentAmber
                                                    TorrentFilePriority.MAX -> glass.accentMagenta
                                                    TorrentFilePriority.NORMAL -> glass.accentCyan
                                                },
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                modifier = Modifier
                                                    .minimumInteractiveComponentSize()
                                                    .clip(RoundedCornerShape(8.dp))
                                                    .background(glass.subtleFill)
                                                    .clickable { prioMenuOpen = true }
                                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                                            )
                                            DropdownMenu(
                                                expanded = prioMenuOpen,
                                                onDismissRequest = { prioMenuOpen = false },
                                                modifier = Modifier.background(glass.surfaceElevated)
                                            ) {
                                                TorrentFilePriority.entries.forEach { prio ->
                                                    DropdownMenuItem(
                                                        text = { Text(prio.label, color = glass.textPrimary) },
                                                        onClick = {
                                                            prioMenuOpen = false
                                                            onChangePriority(f, prio)
                                                        }
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    // Checklist badges: Downloaded & Uploaded & Verified
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        CheckStatusChip(
                                            label = if (isDlDone) "✓ DL" else "DL ${(dlPct * 100f).toInt()}%",
                                            checked = isDlDone,
                                            accent = glass.accentCyan
                                        )
                                        if (torrent.downloadToCloud) {
                                            CheckStatusChip(
                                                label = if (isUlVerified) "✓ Cloud" else if (slot != null) "UL ${(ulPct * 100f).toInt()}%" else "Cloud",
                                                checked = isUlVerified,
                                                accent = glass.accentEmerald
                                            )
                                        }
                                        Spacer(Modifier.weight(1f))
                                        Text(
                                            text = "${(barProgress * 100f).toInt()}%",
                                            color = if (isUlVerified) glass.accentEmerald else if (showUploadBar) glass.accentMagenta else glass.accentCyan,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        if (isFailedOrConflict) {
                                            IconButton(
                                                onClick = { onRetryFile(f.fileIndex) },
                                                modifier = Modifier.testTag("checklist_retry_${f.fileIndex}")
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Filled.Refresh,
                                                    contentDescription = "Retry file",
                                                    tint = glass.accentAmber,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            }
                                        }
                                    }

                                    GlowingProgressBar(
                                        progress = barProgress,
                                        height = 4.dp,
                                        startColor = barStart,
                                        endColor = barEnd
                                    )

                                    if (f.remoteConflict) {
                                        Text(
                                            text = "Remote size conflict detected — tap retry or Verify & Sync.",
                                            color = glass.accentRose,
                                            fontSize = 10.sp,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    } else if (f.quarantined) {
                                        Text(
                                            text = "Upload failed (${f.uploadFailures} attempts) — tap retry to re-queue.",
                                            color = glass.accentRose,
                                            fontSize = 10.sp,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CheckStatusChip(
    label: String,
    checked: Boolean,
    accent: Color
) {
    val glass = LocalLiquidGlassPalette.current
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (checked) accent.copy(alpha = if (glass.isDark) 0.20f else 0.14f) else glass.subtleFill)
            .border(
                width = 0.7.dp,
                color = if (checked) accent.copy(alpha = 0.55f) else glass.borderBottom,
                shape = RoundedCornerShape(50)
            )
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Icon(
            imageVector = if (checked) Icons.Filled.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
            contentDescription = label,
            tint = if (checked) accent else glass.textSecondary,
            modifier = Modifier.size(12.dp)
        )
        Text(
            text = label,
            color = if (checked) accent else glass.textSecondary,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false
        )
    }
}
