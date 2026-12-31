package com.example.ui.screens

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.rounded.SyncAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.DriveEntity
import com.example.data.DriveProtocol
import com.example.ui.components.DriveLetterBadge
import com.example.ui.components.EmptyStateView
import com.example.ui.components.HelpTopic
import com.example.ui.components.InfoIconButton
import com.example.ui.components.PillBadge
import com.example.ui.components.SectionHeader
import com.example.ui.components.StorageUsageBar
import com.example.ui.components.driveAccentColor
import com.example.ui.components.formatBytes
import com.example.ui.components.formatRelativeDate
import com.example.ui.components.openBatteryOptimizationPrompt
import com.example.ui.components.openOemAutoStartSettings
import com.example.ui.components.rememberIsIgnoringBatteryOptimizations
import com.example.ui.theme.AirAmber
import com.example.ui.theme.AirAmberContainerLight
import com.example.ui.theme.AirTeal

@Composable
fun DrivesScreen(
    drives: List<DriveEntity>,
    cacheBytes: Long,
    activeTransferCount: Int,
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
    val context = LocalContext.current
    val ignoringBattery = rememberIsIgnoringBatteryOptimizations()
    var dismissBatteryPrompt by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<DriveEntity?>(null) }
    val mountedCount = remember(drives) { drives.count { it.isMounted } }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = Color.Transparent,
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { onAddDrive(null) },
                icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                text = { Text(stringResource(R.string.action_add_drive)) },
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier
                    .padding(bottom = 84.dp)
                    .testTag("add_drive_fab")
            )
        }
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
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 12.dp,
                    bottom = 148.dp
                ),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                item {
                    DrivesHeroCard(
                        mountedCount = mountedCount,
                        totalCount = drives.size,
                        cacheBytes = cacheBytes,
                        activeTransfers = activeTransferCount,
                        onOpenSystemFiles = onOpenSystemFiles
                    )
                }

                if (!ignoringBattery && !dismissBatteryPrompt) {
                    item {
                        Card(
                            shape = RoundedCornerShape(16.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                            border = BorderStroke(1.dp, AirAmber.copy(alpha = 0.55f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 14.dp, end = 6.dp, top = 12.dp, bottom = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = AirAmber.copy(alpha = 0.16f),
                                        modifier = Modifier.size(40.dp)
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(Icons.Filled.Security, null, tint = AirAmber, modifier = Modifier.size(20.dp))
                                        }
                                    }
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            "Enable 24/7 background survival",
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        Text(
                                            "Open Android battery settings or Auto-Start to reduce background interruptions. Doze, OS limits, and OEM task killers may still pause jobs; WorkManager and checkpoints handle recovery.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    IconButton(
                                        onClick = { dismissBatteryPrompt = true },
                                        modifier = Modifier.testTag("dismiss_battery_prompt_button")
                                    ) {
                                        Icon(Icons.Filled.Close, contentDescription = "Dismiss battery prompt", modifier = Modifier.size(18.dp))
                                    }
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = 8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    FilledTonalButton(
                                        onClick = { openBatteryOptimizationPrompt(context) },
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("home_battery_optimization_button")
                                    ) {
                                        Text("Allow Battery", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    OutlinedButton(
                                        onClick = { openOemAutoStartSettings(context) },
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("home_oem_autostart_button")
                                    ) {
                                        Text("Auto-Start", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                    }
                }

                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            SectionHeader(title = "UK UPLOADER QUICK ACTIONS", trailing = "TERABOX & TORRENT", modifier = Modifier.weight(1f))
                            InfoIconButton(topic = HelpTopic.QUICK_ACTIONS_DRIVES)
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = onTeraBoxLogin,
                                modifier = Modifier.testTag("terabox_google_login_button")
                            ) {
                                Icon(Icons.Filled.Cloud, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("TeraBox Login (Google)")
                            }
                            FilledTonalButton(
                                onClick = onQuickAddMagnet,
                                modifier = Modifier.testTag("quick_add_magnet_button")
                            ) {
                                Text("Add Magnet")
                            }
                            FilledTonalButton(
                                onClick = onQuickPickTorrentFile,
                                modifier = Modifier.testTag("quick_pick_torrent_button")
                            ) {
                                Text(".torrent File")
                            }
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            AssistChip(
                                onClick = { onAddDrive(DriveProtocol.WEBDAV) },
                                label = { Text("WebDAV") },
                                leadingIcon = { Icon(Icons.Filled.Cloud, null, Modifier.size(18.dp)) },
                                modifier = Modifier.testTag("quick_webdav_chip")
                            )
                            AssistChip(
                                onClick = { onAddDrive(DriveProtocol.S3) },
                                label = { Text("S3 Storage") },
                                leadingIcon = { Icon(Icons.Filled.Storage, null, Modifier.size(18.dp)) }
                            )
                            AssistChip(
                                onClick = { onAddDrive(DriveProtocol.FTP) },
                                label = { Text("FTP") },
                                leadingIcon = { Icon(Icons.Rounded.SyncAlt, null, Modifier.size(18.dp)) },
                                modifier = Modifier.testTag("quick_ftp_chip")
                            )
                            AssistChip(
                                onClick = { onAddDrive(DriveProtocol.SAF) },
                                label = { Text("Android Folder") },
                                leadingIcon = { Icon(Icons.Filled.PhoneAndroid, null, Modifier.size(18.dp)) },
                                modifier = Modifier.testTag("quick_saf_chip")
                            )
                            AssistChip(
                                onClick = { onAddDrive(DriveProtocol.POOLED) },
                                label = { Text("Pool Drives") },
                                leadingIcon = { Icon(Icons.Filled.Storage, null, Modifier.size(18.dp)) }
                            )
                        }
                    }
                }

                item {
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        SectionHeader(
                            title = "CONFIGURED DISKS",
                            trailing = "$mountedCount / ${drives.size} MOUNTED",
                            modifier = Modifier.weight(1f)
                        )
                        InfoIconButton(topic = HelpTopic.VIRTUAL_DRIVE_SAF)
                    }
                }

                if (drives.isEmpty()) {
                    item {
                        EmptyStateView(
                            icon = Icons.Filled.Cloud,
                            title = stringResource(R.string.empty_drives_title),
                            subtitle = stringResource(R.string.empty_drives_subtitle),
                            actionLabel = stringResource(R.string.action_add_drive),
                            onAction = { onAddDrive(null) }
                        )
                    }
                } else {
                    items(drives, key = { it.id }) { drive ->
                        DriveCard(
                            drive = drive,
                            onOpen = { onOpenDrive(drive) },
                            onToggleMount = { onToggleMount(drive) },
                            onEdit = { onEditDrive(drive) },
                            onDelete = { pendingDelete = drive },
                            onCopyCookie = { ndusOnly -> onCopyDriveCookie(drive, ndusOnly) },
                            onReLoginTeraBox = { onReLoginTeraBox(drive) },
                            onOpenTeraBoxWeb = { onOpenTeraBoxWeb(drive) }
                        )
                    }
                }
            }
        }
    }

    pendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Remove ${target.normalizedLetter} ${target.name}?") },
            text = {
                Text("This unmounts and removes the saved configuration. Remote files on your server are never deleted.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        onDeleteDrive(target)
                        pendingDelete = null
                    },
                    modifier = Modifier.testTag("confirm_delete_drive_button")
                ) { Text(stringResource(R.string.action_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

@Composable
private fun DrivesHeroCard(
    mountedCount: Int,
    totalCount: Int,
    cacheBytes: Long,
    activeTransfers: Int,
    onOpenSystemFiles: () -> Unit
) {
    val primary = MaterialTheme.colorScheme.primary
    val gradient = Brush.linearGradient(
        colors = listOf(primary, primary.copy(alpha = 0.82f), Color(0xFF0A2540))
    )
    Surface(
        shape = RoundedCornerShape(22.dp),
        modifier = Modifier.fillMaxWidth(),
        tonalElevation = 2.dp
    ) {
        Column(
            modifier = Modifier
                .background(gradient)
                .padding(20.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Water Drive Live",
                        style = MaterialTheme.typography.headlineSmall,
                        color = Color.White,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = "TeraBox Google Login • Magnet & .torrent • Cloud Mount",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White.copy(alpha = 0.82f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = Color.White.copy(alpha = 0.16f),
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(onClick = onOpenSystemFiles)
                        .testTag("open_system_files_button")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.OpenInNew,
                            contentDescription = "Open system Files app",
                            tint = Color.White,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "Files",
                            style = MaterialTheme.typography.labelMedium,
                            color = Color.White,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
            Spacer(Modifier.height(18.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                HeroStatTile("Mounted", "$mountedCount / $totalCount", Modifier.weight(1f))
                HeroStatTile("Cache", formatBytes(cacheBytes), Modifier.weight(1f))
                HeroStatTile("Queue", "$activeTransfers active", Modifier.weight(1f))
            }
            val realStorage by com.example.torrent.StorageCapacityMonitor.snapshot.collectAsStateWithLifecycle()
            if (realStorage.realDeviceFreeBytes > 0L || realStorage.sandboxCapBytes > 0L) {
                Spacer(Modifier.height(10.dp))
                val realFreeText = if (realStorage.realDeviceFreeBytes > 0L) {
                    com.example.torrent.StorageCapacityMonitor.formatGb(realStorage.realDeviceFreeBytes)
                } else "—"
                val sandboxLimitText = com.example.torrent.StorageCapacityMonitor.formatGb(
                    realStorage.effectiveSandboxLimitBytes.takeIf { it > 0L } ?: realStorage.sandboxCapBytes
                )
                val sandboxUsedText = com.example.torrent.StorageCapacityMonitor.formatGb(realStorage.sandboxUsedBytes)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Phone Free: $realFreeText" + if (realStorage.isLowRealStoragePaused) " (Paused)" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (realStorage.isLowRealStoragePaused) Color(0xFFFFD166) else Color.White.copy(alpha = 0.88f),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Sandbox: $sandboxUsedText / $sandboxLimitText" + if (realStorage.isCappedByDeviceStorage) " (Capped)" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (realStorage.isCappedByDeviceStorage) Color(0xFFFFD166) else Color.White.copy(alpha = 0.88f),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun HeroStatTile(label: String, value: String, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color.White.copy(alpha = 0.13f),
        modifier = modifier
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text(
                text = label.uppercase(),
                style = MaterialTheme.typography.labelSmall,
                color = Color.White.copy(alpha = 0.72f)
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun DriveCard(
    drive: DriveEntity,
    onOpen: () -> Unit,
    onToggleMount: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onCopyCookie: (Boolean) -> Unit,
    onReLoginTeraBox: () -> Unit,
    onOpenTeraBoxWeb: () -> Unit
) {
    var menuOpen by remember { mutableStateOf(false) }
    val accent = driveAccentColor(drive.accentIndex)
    val endpointSummary = when (drive.protocolEnum) {
        DriveProtocol.LOCAL -> "App private volume • /mounts/${drive.id}"
        DriveProtocol.SAF -> "Android Storage Access Framework"
        DriveProtocol.POOLED -> "Unified virtual pool of all mounted drives"
        else ->
            drive.hostUrl.ifBlank { "Bridge/endpoint URL not set" } +
                if (drive.basePath != "/" && drive.basePath.isNotBlank()) " ${drive.basePath}" else ""
    }

    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            width = 1.dp,
            color = if (drive.isMounted) accent.copy(alpha = 0.25f) else MaterialTheme.colorScheme.outlineVariant
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = if (drive.isMounted) 2.dp else 0.dp),
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize()
            .clip(RoundedCornerShape(18.dp))
            .clickable { if (drive.isMounted) onOpen() else onEdit() }
            .testTag("drive_card_${drive.id}")
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                DriveLetterBadge(
                    letter = drive.driveLetter,
                    accentIndex = drive.accentIndex,
                    isMounted = drive.isMounted
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = drive.name,
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (drive.readOnly || !drive.protocolEnum.supportsWrite) {
                            Icon(
                                Icons.Filled.Lock,
                                contentDescription = "Read only",
                                tint = MaterialTheme.colorScheme.tertiary,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = endpointSummary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        PillBadge(
                            text = drive.protocolEnum.shortCode,
                            containerColor = accent.copy(alpha = 0.14f),
                            contentColor = accent
                        )
                        PillBadge(
                            text = if (drive.isMounted) "MOUNTED" else "OFFLINE",
                            containerColor = if (drive.isMounted) AirTeal.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = if (drive.isMounted) AirTeal else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        PillBadge(
                            text = drive.cacheModeEnum.displayName.uppercase(),
                            containerColor = if (drive.readOnly) AirAmberContainerLight else MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = if (drive.readOnly) Color(0xFF92400E) else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Box {
                    IconButton(
                        onClick = { menuOpen = true },
                        modifier = Modifier.testTag("drive_menu_${drive.id}")
                    ) {
                        Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.cd_more_options))
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text(if (drive.isMounted) "Unmount" else "Mount") },
                            leadingIcon = { Icon(Icons.Filled.PowerSettingsNew, null) },
                            onClick = {
                                menuOpen = false
                                onToggleMount()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Configure") },
                            leadingIcon = { Icon(Icons.Filled.Edit, null) },
                            onClick = {
                                menuOpen = false
                                onEdit()
                            }
                        )
                        if (drive.protocolEnum == DriveProtocol.TERABOX) {
                            DropdownMenuItem(
                                text = { Text("Browse in Web (Fallback)") },
                                leadingIcon = { Icon(Icons.Filled.Language, null) },
                                onClick = {
                                    menuOpen = false
                                    onOpenTeraBoxWeb()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Refresh Login / Import") },
                                leadingIcon = { Icon(Icons.Filled.Cloud, null) },
                                onClick = {
                                    menuOpen = false
                                    onReLoginTeraBox()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Copy ndus Cookie") },
                                leadingIcon = { Icon(Icons.Filled.ContentCopy, null) },
                                onClick = {
                                    menuOpen = false
                                    onCopyCookie(true)
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Copy All Cookies") },
                                leadingIcon = { Icon(Icons.Filled.ContentCopy, null) },
                                onClick = {
                                    menuOpen = false
                                    onCopyCookie(false)
                                }
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Remove Drive", color = MaterialTheme.colorScheme.error) },
                            leadingIcon = { Icon(Icons.Filled.DeleteOutline, null, tint = MaterialTheme.colorScheme.error) },
                            onClick = {
                                menuOpen = false
                                onDelete()
                            }
                        )
                    }
                }
            }

            if (drive.lastError.isNotBlank()) {
                Spacer(Modifier.height(10.dp))
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = drive.lastError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(Modifier.height(12.dp))
            StorageUsageBar(
                usedBytes = drive.usedSpaceBytes,
                totalBytes = drive.totalSpaceBytes,
                accentColor = accent
            )
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Switch(
                        checked = drive.isMounted,
                        onCheckedChange = { onToggleMount() },
                        modifier = Modifier.testTag("mount_switch_${drive.id}")
                    )
                    Text(
                        text = if (drive.isMounted) "Active" else "Unmounted",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (drive.isMounted) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    InfoIconButton(topic = HelpTopic.MOUNT_DRIVE)
                    if (drive.lastConnectedMs > 0L) {
                        Text(
                            text = "• ${formatRelativeDate(drive.lastConnectedMs)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                FilledTonalButton(
                    onClick = onOpen,
                    enabled = drive.isMounted,
                    modifier = Modifier.testTag("open_drive_button_${drive.id}")
                ) {
                    Text(stringResource(R.string.action_open))
                }
            }
        }
    }
}
