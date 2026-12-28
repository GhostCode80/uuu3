package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Category
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DriveFileMove
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.FormatListNumbered
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.PlayCircleOutline
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.RocketLaunch
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.VerticalAlignCenter
import androidx.compose.material.icons.outlined.ViewList
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.TorrentEntity
import com.example.data.TorrentFileEntity
import com.example.data.TorrentState
import com.example.ui.components.formatBytes
import com.example.ui.theme.LocalLiquidGlassPalette
import java.util.Locale

val TORRENT_CATEGORY_PRESETS = listOf("EXTREME", "FUN", "HARD", "LIGHT", "PLOT", "HMV")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TorrentActionSheet(
    torrent: TorrentEntity,
    onDismiss: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onForceStart: () -> Unit,
    onRemoveRequest: () -> Unit,
    onSetLocationRequest: () -> Unit,
    onRenameRequest: () -> Unit,
    onManageContent: () -> Unit,
    onOpenDestinationFolder: () -> Unit,
    onEditTrackersRequest: () -> Unit,
    onCategoryTagsRequest: () -> Unit,
    onToggleAutoManage: (Boolean) -> Unit,
    onTorrentOptionsRequest: () -> Unit,
    onPreviewFileRequest: () -> Unit,
    onToggleSequential: (Boolean) -> Unit,
    onToggleFirstLastPieces: (Boolean) -> Unit,
    onForceRecheck: () -> Unit,
    onForceReannounce: () -> Unit,
    onVerifyAndSync: () -> Unit = {},
    onCopyName: () -> Unit,
    onCopyInfoHash: () -> Unit,
    onCopyMagnet: () -> Unit,
    onExportTorrent: () -> Unit
) {
    val glass = LocalLiquidGlassPalette.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var copyExpanded by remember { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = glass.surfaceElevated,
        contentColor = glass.textPrimary,
        dragHandle = {
            Spacer(
                modifier = Modifier
                    .padding(top = 12.dp, bottom = 6.dp)
                    .width(40.dp)
                    .height(4.dp)
                    .clip(RoundedCornerShape(50))
                    .background(glass.textSecondary.copy(alpha = 0.35f))
            )
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 620.dp)
                .verticalScroll(rememberScrollState())
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(horizontal = 16.dp, vertical = 6.dp)
        ) {
            Text(
                text = torrent.name,
                color = glass.textPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 8.dp)
            )
            Text(
                text = buildString {
                    append(torrent.stateEnum.label)
                    if (torrent.totalBytes > 0L) append(" • ${formatBytes(torrent.totalBytes)}")
                    if (torrent.category.isNotBlank()) append(" • #${torrent.category}")
                    if (torrent.forceStarted) append(" • Force Started")
                },
                color = glass.textSecondary,
                fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
            )
            Spacer(Modifier.height(8.dp))

            // 1. Playback & Queue
            SheetSection("Playback & Queue")
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val isPaused = torrent.stateEnum == TorrentState.PAUSED || torrent.stateEnum == TorrentState.PAUSED_CAP || torrent.stateEnum == TorrentState.ERROR
                QuickPillButton(
                    label = if (isPaused) "Start" else "Stop",
                    icon = if (isPaused) Icons.Outlined.PlayArrow else Icons.Outlined.Pause,
                    accent = if (isPaused) glass.accentEmerald else glass.accentAmber,
                    onClick = { onDismiss(); if (isPaused) onStart() else onStop() },
                    modifier = Modifier.weight(1f).testTag("action_start_stop")
                )
                QuickPillButton(
                    label = "Force Start",
                    icon = Icons.Outlined.Bolt,
                    accent = glass.accentCyan,
                    onClick = { onDismiss(); onForceStart() },
                    modifier = Modifier.weight(1f).testTag("action_force_start")
                )
                QuickPillButton(
                    label = "Remove",
                    icon = Icons.Outlined.Delete,
                    accent = glass.accentRose,
                    onClick = { onDismiss(); onRemoveRequest() },
                    modifier = Modifier.weight(1f).testTag("action_remove")
                )
            }

            // 2. File & Folder Management
            SheetSection("File & Folder Management")
            SheetRow("Set location…", Icons.Outlined.DriveFileMove, glass.accentCyan) { onDismiss(); onSetLocationRequest() }
            SheetRow("Rename…", Icons.Outlined.Edit, glass.accentCyan) { onDismiss(); onRenameRequest() }
            SheetRow("Manage content…", Icons.Outlined.ViewList, glass.accentViolet) { onDismiss(); onManageContent() }
            SheetRow("Open destination folder", Icons.Outlined.FolderOpen, glass.accentEmerald) { onDismiss(); onOpenDestinationFolder() }

            // 3. Trackers, Organization & Options
            SheetSection("Trackers, Organization & Options")
            SheetRow("Edit trackers…", Icons.Outlined.Link, glass.accentCyan) { onDismiss(); onEditTrackersRequest() }
            SheetRow(
                label = if (torrent.category.isNotBlank()) "Category & Tags (${torrent.category})" else "Category & Tags",
                icon = Icons.Outlined.Category,
                accent = glass.accentMagenta
            ) { onDismiss(); onCategoryTagsRequest() }
            SheetToggleRow(
                label = "Automatic Torrent Management",
                subtitle = if (torrent.category.isNotBlank()) "/Torrents/${torrent.category}/" else "Organize by category",
                icon = Icons.Outlined.Category,
                accent = glass.accentViolet,
                checked = torrent.autoManage,
                onCheckedChange = { onToggleAutoManage(it) }
            )
            SheetRow("Torrent options… (speed & ratio)", Icons.Outlined.Speed, glass.accentAmber) { onDismiss(); onTorrentOptionsRequest() }

            // 4. Streaming & Pieces
            SheetSection("Streaming & Pieces")
            SheetRow("Preview file…", Icons.Outlined.PlayCircleOutline, glass.accentEmerald) { onDismiss(); onPreviewFileRequest() }
            SheetToggleRow(
                label = "Download in sequential order",
                icon = Icons.Outlined.FormatListNumbered,
                accent = glass.accentCyan,
                checked = torrent.sequential,
                onCheckedChange = { onToggleSequential(it) }
            )
            SheetToggleRow(
                label = "Download first and last pieces first",
                subtitle = "Prioritize first & last 5% for instant preview",
                icon = Icons.Outlined.VerticalAlignCenter,
                accent = glass.accentMagenta,
                checked = torrent.firstLastPiecesFirst,
                onCheckedChange = { onToggleFirstLastPieces(it) }
            )

            // 5. Maintenance & Sharing
            SheetSection("Maintenance & Sharing")
            SheetRow("Verify & Sync Files", Icons.Outlined.Sync, glass.accentEmerald) { onDismiss(); onVerifyAndSync() }
            SheetRow("Force recheck", Icons.Outlined.Refresh, glass.accentCyan) { onDismiss(); onForceRecheck() }
            SheetRow("Force reannounce (trackers + DHT)", Icons.Outlined.RocketLaunch, glass.accentEmerald) { onDismiss(); onForceReannounce() }
            SheetRow(
                label = if (copyExpanded) "Copy (hide options)" else "Copy ▸",
                icon = Icons.Outlined.ContentCopy,
                accent = glass.accentViolet
            ) { copyExpanded = !copyExpanded }
            if (copyExpanded) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 12.dp, bottom = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    QuickPillButton("Name", Icons.Outlined.ContentCopy, glass.accentCyan, { onDismiss(); onCopyName() }, Modifier.weight(1f))
                    QuickPillButton("Hash v1", Icons.Outlined.ContentCopy, glass.accentViolet, { onDismiss(); onCopyInfoHash() }, Modifier.weight(1f))
                    QuickPillButton("Magnet", Icons.Outlined.Link, glass.accentMagenta, { onDismiss(); onCopyMagnet() }, Modifier.weight(1f))
                }
            }
            SheetRow("Export .torrent…", Icons.Outlined.FileDownload, glass.accentAmber) { onDismiss(); onExportTorrent() }

            Spacer(Modifier.height(14.dp))
        }
    }
}

@Composable
private fun SheetSection(title: String) {
    val glass = LocalLiquidGlassPalette.current
    HorizontalDivider(color = glass.borderBottom, modifier = Modifier.padding(vertical = 6.dp))
    Text(
        text = title.uppercase(Locale.US),
        color = glass.textSecondary,
        fontSize = 10.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 0.9.sp,
        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
    )
}

@Composable
private fun QuickPillButton(
    label: String,
    icon: ImageVector,
    accent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val glass = LocalLiquidGlassPalette.current
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .clip(shape)
            .background(accent.copy(alpha = if (glass.isDark) 0.14f else 0.10f), shape)
            .border(0.8.dp, accent.copy(alpha = 0.42f), shape)
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(icon, contentDescription = label, tint = accent, modifier = Modifier.size(19.dp))
        Spacer(Modifier.height(3.dp))
        Text(label, color = glass.textPrimary, fontSize = 11.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun SheetRow(
    label: String,
    icon: ImageVector,
    accent: Color,
    onClick: () -> Unit
) {
    val glass = LocalLiquidGlassPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(14.dp))
        Text(label, color = glass.textPrimary, fontSize = 14.sp, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun SheetToggleRow(
    label: String,
    icon: ImageVector,
    accent: Color,
    checked: Boolean,
    subtitle: String? = null,
    onCheckedChange: (Boolean) -> Unit
) {
    val glass = LocalLiquidGlassPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(12.dp))
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(label, color = glass.textPrimary, fontSize = 14.sp)
            if (!subtitle.isNullOrBlank()) {
                Text(subtitle, color = glass.textSecondary, fontSize = 11.sp)
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(checkedTrackColor = accent)
        )
    }
}

@Composable
private fun dialogTextColors() = LocalLiquidGlassPalette.current.let { glass ->
    OutlinedTextFieldDefaults.colors(
        focusedBorderColor = glass.accentCyan,
        unfocusedBorderColor = glass.borderMid,
        focusedTextColor = glass.textPrimary,
        unfocusedTextColor = glass.textPrimary,
        focusedLabelColor = glass.accentCyan,
        unfocusedLabelColor = glass.textSecondary
    )
}

@Composable
fun RemoveTorrentDialog(
    torrent: TorrentEntity,
    onConfirm: (deleteLocalFiles: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val glass = LocalLiquidGlassPalette.current
    var deleteLocal by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = glass.surfaceElevated,
        titleContentColor = glass.textPrimary,
        textContentColor = glass.textSecondary,
        title = { Text("Remove Torrent?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Remove \"${torrent.name}\" from the download queue? Cloud files on TeraBox are never deleted.",
                    color = glass.textSecondary,
                    fontSize = 13.sp
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .clickable { deleteLocal = !deleteLocal },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = deleteLocal,
                        onCheckedChange = { deleteLocal = it },
                        colors = CheckboxDefaults.colors(checkedColor = glass.accentRose)
                    )
                    Text("Also delete local files from device storage", color = glass.textPrimary, fontSize = 13.sp)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(deleteLocal); onDismiss() },
                colors = ButtonDefaults.buttonColors(containerColor = glass.accentRose, contentColor = Color.White),
                shape = RoundedCornerShape(50)
            ) {
                Text("Remove")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = glass.textSecondary) }
        }
    )
}

@Composable
fun SetLocationDialog(
    torrent: TorrentEntity,
    onConfirm: (newPath: String) -> Unit,
    onDismiss: () -> Unit
) {
    val glass = LocalLiquidGlassPalette.current
    var path by remember { mutableStateOf(torrent.saveDir.ifBlank { "/Torrents" }) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = glass.surfaceElevated,
        titleContentColor = glass.textPrimary,
        title = { Text("Set Storage Location") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Moves torrent files via libtorrent4j moveStorage():", color = glass.textSecondary, fontSize = 12.sp)
                OutlinedTextField(
                    value = path,
                    onValueChange = { path = it },
                    label = { Text("Destination folder path") },
                    singleLine = true,
                    colors = dialogTextColors(),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(path.trim()); onDismiss() },
                colors = ButtonDefaults.buttonColors(containerColor = glass.accentCyan, contentColor = glass.onAccent),
                shape = RoundedCornerShape(50)
            ) { Text("Move") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = glass.textSecondary) }
        }
    )
}

@Composable
fun RenameTorrentDialog(
    torrent: TorrentEntity,
    onConfirm: (newName: String) -> Unit,
    onDismiss: () -> Unit
) {
    val glass = LocalLiquidGlassPalette.current
    var name by remember { mutableStateOf(torrent.name) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = glass.surfaceElevated,
        titleContentColor = glass.textPrimary,
        title = { Text("Rename Torrent") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Display & root folder name") },
                singleLine = true,
                colors = dialogTextColors(),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Button(
                onClick = { if (name.trim().isNotEmpty()) onConfirm(name.trim()); onDismiss() },
                colors = ButtonDefaults.buttonColors(containerColor = glass.accentCyan, contentColor = glass.onAccent),
                shape = RoundedCornerShape(50)
            ) { Text("Rename") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = glass.textSecondary) }
        }
    )
}

@Composable
fun EditTrackersDialog(
    torrent: TorrentEntity,
    initialTrackers: List<String>,
    onConfirm: (trackersText: String) -> Unit,
    onDismiss: () -> Unit
) {
    val glass = LocalLiquidGlassPalette.current
    var text by remember { mutableStateOf(initialTrackers.joinToString("\n")) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = glass.surfaceElevated,
        titleContentColor = glass.textPrimary,
        title = { Text("Edit Trackers") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("One tracker URL per line (blank lines separate tiers):", color = glass.textSecondary, fontSize = 12.sp)
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("Tracker URLs") },
                    minLines = 5,
                    maxLines = 10,
                    colors = dialogTextColors(),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(text); onDismiss() },
                colors = ButtonDefaults.buttonColors(containerColor = glass.accentCyan, contentColor = glass.onAccent),
                shape = RoundedCornerShape(50)
            ) { Text("Replace Trackers") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = glass.textSecondary) }
        }
    )
}

@Composable
fun CategoryTagsDialog(
    torrent: TorrentEntity,
    onConfirm: (category: String, tags: String, autoManage: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val glass = LocalLiquidGlassPalette.current
    var category by remember { mutableStateOf(torrent.category) }
    var tags by remember { mutableStateOf(torrent.tags) }
    var autoManage by remember { mutableStateOf(torrent.autoManage) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = glass.surfaceElevated,
        titleContentColor = glass.textPrimary,
        title = { Text("Category & Tags") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Quick presets:", color = glass.textSecondary, fontSize = 12.sp)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    TORRENT_CATEGORY_PRESETS.forEach { preset ->
                        FilterChip(
                            selected = category.equals(preset, ignoreCase = true),
                            onClick = { category = if (category.equals(preset, true)) "" else preset },
                            label = { Text(preset, fontSize = 11.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = glass.accentMagenta.copy(alpha = 0.24f),
                                selectedLabelColor = glass.textPrimary
                            ),
                            modifier = Modifier.minimumInteractiveComponentSize()
                        )
                    }
                }
                OutlinedTextField(
                    value = category,
                    onValueChange = { category = it },
                    label = { Text("Custom category") },
                    singleLine = true,
                    colors = dialogTextColors(),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = tags,
                    onValueChange = { tags = it },
                    label = { Text("Tags (comma-separated)") },
                    singleLine = true,
                    colors = dialogTextColors(),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .clickable { autoManage = !autoManage },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Automatic Torrent Management", color = glass.textPrimary, fontSize = 13.sp)
                        Text(
                            if (category.isNotBlank()) "Path: /Torrents/$category/" else "Uses /Torrents/",
                            color = glass.textSecondary,
                            fontSize = 11.sp
                        )
                    }
                    Switch(checked = autoManage, onCheckedChange = { autoManage = it })
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(category.trim(), tags.trim(), autoManage); onDismiss() },
                colors = ButtonDefaults.buttonColors(containerColor = glass.accentMagenta, contentColor = Color.White),
                shape = RoundedCornerShape(50)
            ) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = glass.textSecondary) }
        }
    )
}

@Composable
fun TorrentOptionsDialog(
    torrent: TorrentEntity,
    onConfirm: (dlLimitKbps: Int, ulLimitKbps: Int, shareRatioLimit: Float) -> Unit,
    onDismiss: () -> Unit
) {
    val glass = LocalLiquidGlassPalette.current
    var dl by remember { mutableStateOf(torrent.maxDlLimitKbps.toString()) }
    var ul by remember { mutableStateOf(torrent.maxUlLimitKbps.toString()) }
    var ratio by remember { mutableStateOf(if (torrent.shareRatioLimit > 0f) torrent.shareRatioLimit.toString() else "0") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = glass.surfaceElevated,
        titleContentColor = glass.textPrimary,
        title = { Text("Torrent Options") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Per-torrent caps (0 = use global limit / no ratio cap):", color = glass.textSecondary, fontSize = 12.sp)
                OutlinedTextField(
                    value = dl,
                    onValueChange = { dl = it.filter(Char::isDigit) },
                    label = { Text("Download rate limit (KiB/s)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = dialogTextColors(),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = ul,
                    onValueChange = { ul = it.filter(Char::isDigit) },
                    label = { Text("Upload rate limit (KiB/s)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = dialogTextColors(),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = ratio,
                    onValueChange = { ratio = it.filter { c -> c.isDigit() || c == '.' } },
                    label = { Text("Share ratio limit (e.g. 1.5)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    colors = dialogTextColors(),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onConfirm(
                        dl.trim().toIntOrNull()?.coerceAtLeast(0) ?: 0,
                        ul.trim().toIntOrNull()?.coerceAtLeast(0) ?: 0,
                        ratio.trim().toFloatOrNull()?.coerceAtLeast(0f) ?: 0f
                    )
                    onDismiss()
                },
                colors = ButtonDefaults.buttonColors(containerColor = glass.accentAmber, contentColor = Color(0xFF1F1600)),
                shape = RoundedCornerShape(50)
            ) { Text("Apply", fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = glass.textSecondary) }
        }
    )
}

@Composable
fun PreviewFilesPickerDialog(
    files: List<TorrentFileEntity>,
    onPick: (TorrentFileEntity) -> Unit,
    onDismiss: () -> Unit
) {
    val glass = LocalLiquidGlassPalette.current
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = glass.surfaceElevated,
        titleContentColor = glass.textPrimary,
        title = { Text("Preview File") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (files.isEmpty()) {
                    Text("No files indexed yet for this torrent.", color = glass.textSecondary, fontSize = 13.sp)
                } else {
                    files.forEach { file ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(12.dp))
                                .background(glass.subtleFill)
                                .clickable { onPick(file); onDismiss() }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Outlined.PlayCircleOutline, contentDescription = null, tint = glass.accentEmerald, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(file.fileName, color = glass.textPrimary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "${(file.progress * 100).toInt()}% • ${formatBytes(file.sizeBytes)}",
                                    color = glass.textSecondary,
                                    fontSize = 11.sp
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close", color = glass.accentCyan) }
        }
    )
}
