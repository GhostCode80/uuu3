package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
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
import com.example.data.naturalCompare
import com.example.protocol.TeraBoxCloudProvider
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

private sealed class TreeRow(val key: String, val depth: Int) {
    class FolderRow(
        val folderPath: String,
        val folderName: String,
        depth: Int,
        val fileCount: Int,
        val uploadedCount: Int,
        val downloadedCount: Int,
        val totalBytes: Long,
        val expanded: Boolean
    ) : TreeRow("dir::$folderPath", depth)

    class FileRow(
        val file: TorrentFileEntity,
        depth: Int
    ) : TreeRow("file::${file.id}", depth)
}

private class MutableDirNode(val name: String, val fullPath: String) {
    val dirs = linkedMapOf<String, MutableDirNode>()
    val files = mutableListOf<TorrentFileEntity>()
    var fileCount: Int = 0
    var uploadedCount: Int = 0
    var downloadedCount: Int = 0
    var totalBytes: Long = 0L
}

private fun buildVisibleTreeRows(
    files: List<TorrentFileEntity>,
    expandedMap: Map<String, Boolean>,
    defaultExpandedDepth: Int = 2
): List<TreeRow> {
    val root = MutableDirNode("", "")
    for (f in files) {
        val cleanPath = f.relativePath.replace('\\', '/').trim('/')
        val parts = if (cleanPath.isBlank()) listOf(f.fileName) else cleanPath.split('/').filter { it.isNotEmpty() }
        var cur = root
        val pathBuilder = StringBuilder()
        for (i in 0 until (parts.size - 1)) {
            val seg = parts[i]
            if (pathBuilder.isNotEmpty()) pathBuilder.append('/')
            pathBuilder.append(seg)
            val full = pathBuilder.toString()
            cur = cur.dirs.getOrPut(seg) { MutableDirNode(seg, full) }
        }
        cur.files.add(f)
    }

    fun rollup(node: MutableDirNode) {
        var fc = 0
        var uc = 0
        var dc = 0
        var bytes = 0L
        for (child in node.dirs.values) {
            rollup(child)
            fc += child.fileCount
            uc += child.uploadedCount
            dc += child.downloadedCount
            bytes += child.totalBytes
        }
        for (f in node.files) {
            if (!f.isEffectivePadding) {
                fc++
                bytes += f.sizeBytes.coerceAtLeast(0L)
                if (f.isDownloadDoneOrLater) dc++
                if (f.isUploadVerifiedOrLater) uc++
            }
        }
        node.fileCount = fc
        node.uploadedCount = uc
        node.downloadedCount = dc
        node.totalBytes = bytes
    }
    rollup(root)

    val out = mutableListOf<TreeRow>()
    fun flatten(node: MutableDirNode, depth: Int) {
        val sortedDirs = node.dirs.values.sortedWith { a, b -> naturalCompare(a.name, b.name) }
        for (dir in sortedDirs) {
            val isExpanded = expandedMap[dir.fullPath] ?: (depth < defaultExpandedDepth)
            out.add(
                TreeRow.FolderRow(
                    folderPath = dir.fullPath,
                    folderName = dir.name,
                    depth = depth,
                    fileCount = dir.fileCount,
                    uploadedCount = dir.uploadedCount,
                    downloadedCount = dir.downloadedCount,
                    totalBytes = dir.totalBytes,
                    expanded = isExpanded
                )
            )
            if (isExpanded) {
                flatten(dir, depth + 1)
            }
        }
        val sortedFiles = node.files.sortedWith { a, b -> a.fileIndex.compareTo(b.fileIndex) }
        for (file in sortedFiles) {
            out.add(TreeRow.FileRow(file, depth))
        }
    }
    flatten(root, 0)
    return out
}

/**
 * Collapsible folder-tree explorer for TorrentInspectorSheet Files tab.
 * Mirrors the torrent's exact original directory hierarchy with per-file DL/UL progress
 * and explicit FileLifecycleStage badges.
 */
@Composable
fun TorrentFolderTreeList(
    torrent: TorrentEntity,
    files: List<TorrentFileEntity>,
    totalFileCount: Int,
    hasMoreFiles: Boolean,
    isTeraBoxTarget: Boolean,
    onLoadMoreFiles: () -> Unit,
    onRetryQuarantined: (Int) -> Unit,
    onChangePriority: (TorrentFileEntity, TorrentFilePriority) -> Unit,
    onOpenLocalFile: (TorrentFileEntity) -> Unit,
    modifier: Modifier = Modifier
) {
    val expandedState = remember(torrent.id) { mutableStateMapOf<String, Boolean>() }
    val rows = remember(files, expandedState.toMap()) {
        buildVisibleTreeRows(files, expandedState)
    }

    LazyColumn(
        modifier = modifier.height(310.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        items(rows, key = { it.key }) { row ->
            when (row) {
                is TreeRow.FolderRow -> {
                    val indent = (row.depth * 14).coerceAtMost(70).dp
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = indent)
                            .minimumInteractiveComponentSize()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.White.copy(alpha = 0.06f))
                            .clickable {
                                expandedState[row.folderPath] = !row.expanded
                            }
                            .padding(horizontal = 10.dp, vertical = 8.dp)
                            .testTag("tree_folder_${row.folderPath}"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = if (row.expanded) Icons.Filled.FolderOpen else Icons.Filled.Folder,
                            contentDescription = if (row.expanded) "Collapse folder" else "Expand folder",
                            tint = GlassAmber,
                            modifier = Modifier.size(18.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = row.folderName,
                                color = GlassTextPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = if (torrent.downloadToCloud) {
                                    "${row.fileCount} files • DL ${row.downloadedCount} • UL ${row.uploadedCount} • ${formatBytes(row.totalBytes)}"
                                } else {
                                    "${row.fileCount} files • DL ${row.downloadedCount} • ${formatBytes(row.totalBytes)}"
                                },
                                color = GlassTextSecondary,
                                fontSize = 10.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Icon(
                            imageVector = if (row.expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                            contentDescription = if (row.expanded) "Collapse" else "Expand",
                            tint = GlassTextSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
                is TreeRow.FileRow -> {
                    val f = row.file
                    val indent = (row.depth * 14).coerceAtMost(70).dp
                    val stage = f.stageEnum
                    val isSkipped = f.priorityEnum == TorrentFilePriority.SKIP
                    val isPadding = f.isEffectivePadding
                    val exceedsTeraBoxLimit = isTeraBoxTarget && f.sizeBytes > TeraBoxCloudProvider.MAX_SINGLE_FILE_BYTES
                    val stageColor = when {
                        exceedsTeraBoxLimit -> GlassRose
                        isPadding -> GlassTextSecondary
                        isSkipped -> GlassTextSecondary
                        else -> stageAccentColor(stage)
                    }
                    val borderColor = when {
                        stage == FileLifecycleStage.REMOTE_CONFLICT || f.quarantined || exceedsTeraBoxLimit -> GlassRose.copy(alpha = 0.7f)
                        f.isFastestNext && !f.isDownloadDoneOrLater -> GlassCyan
                        f.isStalled -> GlassAmber.copy(alpha = 0.7f)
                        else -> Color.White.copy(alpha = 0.08f)
                    }

                    Surface(
                        color = if (f.isFastestNext && !f.isDownloadDoneOrLater) GlassCyan.copy(alpha = 0.12f)
                        else Color.White.copy(alpha = 0.04f),
                        border = BorderStroke(1.dp, borderColor),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = indent)
                            .testTag("torrent_file_${f.fileIndex}")
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = if (f.isUploadVerifiedOrLater) Icons.Filled.CloudDone else Icons.Filled.InsertDriveFile,
                                    contentDescription = null,
                                    tint = stageColor,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = f.fileName,
                                    color = if (isPadding || isSkipped) GlassTextSecondary else GlassTextPrimary,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                val badgeText = when {
                                    isPadding -> "PADDING"
                                    exceedsTeraBoxLimit -> "> 3.95 GB"
                                    isSkipped -> "SKIP"
                                    f.isStalled && !f.isDownloadDoneOrLater -> "PAUSED/STALL"
                                    else -> stage.label.uppercase()
                                }
                                GlassBadge(badgeText, stageColor)
                            }
                            if (!isPadding) {
                                // Download Progress Bar
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            text = "DL ${formatBytes(if (f.isDownloadDoneOrLater) f.sizeBytes else f.downloadedBytes)} / ${formatBytes(f.sizeBytes)}",
                                            color = GlassTextSecondary,
                                            fontSize = 10.sp
                                        )
                                        Text(
                                            text = "${(f.progress * 100f).toInt()}%",
                                            color = GlassCyan,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                    GlowingProgressBar(
                                        progress = f.progress,
                                        height = 4.dp,
                                        startColor = GlassCyan,
                                        endColor = GlassEmerald
                                    )
                                }
                                // Upload Progress Bar (for cloud torrents)
                                if (torrent.downloadToCloud) {
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Text(
                                                text = "UL ${formatBytes(if (f.isUploadVerifiedOrLater) f.sizeBytes else f.uploadedBytes)} / ${formatBytes(f.sizeBytes)}",
                                                color = GlassTextSecondary,
                                                fontSize = 10.sp
                                            )
                                            Text(
                                                text = "${(f.uploadProgress * 100f).toInt()}%",
                                                color = GlassMagenta,
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        }
                                        GlowingProgressBar(
                                            progress = f.uploadProgress,
                                            height = 4.dp,
                                            startColor = GlassViolet,
                                            endColor = GlassMagenta
                                        )
                                    }
                                }
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.horizontalScroll(rememberScrollState())
                                ) {
                                    TorrentFilePriority.entries.forEach { p ->
                                        FilterChip(
                                            selected = f.priorityEnum == p,
                                            onClick = { onChangePriority(f, p) },
                                            label = { Text(p.label, style = MaterialTheme.typography.labelSmall) }
                                        )
                                    }
                                    if (f.quarantined || stage == FileLifecycleStage.FAILED || stage == FileLifecycleStage.REMOTE_CONFLICT) {
                                        OutlinedButton(
                                            onClick = { onRetryQuarantined(f.fileIndex) },
                                            modifier = Modifier.testTag("retry_quarantined_${f.fileIndex}")
                                        ) {
                                            Icon(Icons.Filled.WarningAmber, contentDescription = null, modifier = Modifier.size(16.dp), tint = GlassRose)
                                            Spacer(Modifier.width(4.dp))
                                            Text(
                                                if (stage == FileLifecycleStage.REMOTE_CONFLICT) "Re-check Conflict" else "Retry Upload",
                                                style = MaterialTheme.typography.labelSmall
                                            )
                                        }
                                    }
                                    if (!torrent.downloadToCloud && f.isDownloadDoneOrLater && !f.localDeleted) {
                                        TextButton(onClick = { onOpenLocalFile(f) }) { Text("Open") }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (hasMoreFiles) {
            item(key = "load_more_files") {
                OutlinedButton(
                    onClick = onLoadMoreFiles,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("load_more_files_button")
                ) {
                    Text("Load more (${files.size} / $totalFileCount)")
                }
            }
        }
    }
}
