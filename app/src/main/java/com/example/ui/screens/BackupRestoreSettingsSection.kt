package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.AirMountApp
import com.example.backup.BackupCategory
import com.example.backup.BackupExportOptions
import com.example.backup.BackupFrequency
import com.example.backup.BackupHistoryEntry
import com.example.backup.BackupHistoryStatus
import com.example.backup.BackupHistoryStore
import com.example.backup.BackupPreview
import com.example.backup.BackupRestoreResult
import com.example.backup.BackupRestoreSelection
import com.example.backup.BackupTrigger
import com.example.backup.BackupWorker
import com.example.backup.ProfileBackupManager
import com.example.backup.StoredBackupItem
import com.example.data.AppPreferences
import com.example.data.DriveEntity
import com.example.ui.components.GlassIconSquircle
import com.example.ui.components.LiquidGlassCard
import com.example.ui.components.PillBadge
import com.example.ui.components.SectionHeader
import com.example.ui.components.formatBytes
import com.example.ui.theme.AirAmber
import com.example.ui.theme.AirTeal
import com.example.ui.theme.LocalLiquidGlassPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

internal fun LazyListScope.backupRestoreContent(prefs: AppPreferences) {
    item(key = "backup_restore_panel") {
        BackupRestorePanel(prefs = prefs)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BackupRestorePanel(prefs: AppPreferences) {
    val context = LocalContext.current
    val app = context.applicationContext as? AirMountApp
    val scope = rememberCoroutineScope()
    val glass = LocalLiquidGlassPalette.current
    val runState by ProfileBackupManager.runState.collectAsState()

    var backups by remember { mutableStateOf<List<StoredBackupItem>>(emptyList()) }
    var history by remember { mutableStateOf<List<BackupHistoryEntry>>(emptyList()) }
    var drives by remember { mutableStateOf<List<DriveEntity>>(emptyList()) }
    var workSnapshot by remember { mutableStateOf<BackupWorker.ScheduledWorkSnapshot?>(null) }
    var safAccess by remember { mutableStateOf(ProfileBackupManager.SafFolderStatus.NOT_CONFIGURED to "Not selected") }
    var busyMessage by remember { mutableStateOf<String?>(null) }
    var statusBanner by remember { mutableStateOf<Pair<String, Boolean>?>(null) } // message, isError

    // Export dialog state
    var showExportDialog by remember { mutableStateOf(false) }
    var exportIncludeDiagnostics by remember { mutableStateOf(true) }
    var exportEncrypt by remember { mutableStateOf(false) }
    var exportPassword by remember { mutableStateOf("") }
    var pendingExportOptions by remember { mutableStateOf(BackupExportOptions()) }

    // Restore preview / selection dialog state
    var pendingRestoreUri by remember { mutableStateOf<Uri?>(null) }
    var pendingRestoreFile by remember { mutableStateOf<File?>(null) }
    var pendingPreview by remember { mutableStateOf<BackupPreview?>(null) }
    var restoreCategories by remember { mutableStateOf(BackupCategory.entries.toSet()) }
    var restorePassword by remember { mutableStateOf("") }
    var pendingShareFile by remember { mutableStateOf<File?>(null) }
    var pendingDeleteBackup by remember { mutableStateOf<StoredBackupItem?>(null) }

    // Auto-backup editable state synced with prefs
    var autoEnabled by remember(prefs.autoBackupEnabled) { mutableStateOf(prefs.autoBackupEnabled) }
    var autoFreq by remember(prefs.autoBackupFrequency) { mutableStateOf(BackupFrequency.fromStored(prefs.autoBackupFrequency)) }
    var autoMaxRetained by remember(prefs.autoBackupMaxRetained) { mutableIntStateOf(prefs.autoBackupMaxRetained) }
    var autoIncludeDiag by remember(prefs.autoBackupIncludeDiagnostics) { mutableStateOf(prefs.autoBackupIncludeDiagnostics) }
    var autoEncrypt by remember(prefs.autoBackupEncrypt) { mutableStateOf(prefs.autoBackupEncrypt) }
    var autoDestUri by remember(prefs.autoBackupDestinationUri) { mutableStateOf(prefs.autoBackupDestinationUri) }
    var autoCloudDriveId by remember(prefs.autoBackupCloudDriveId) { mutableStateOf(prefs.autoBackupCloudDriveId) }
    var autoCloudFolder by remember(prefs.autoBackupCloudFolderPath) { mutableStateOf(prefs.autoBackupCloudFolderPath) }
    var showAllHistory by remember { mutableStateOf(false) }

    val dateFmt = remember { SimpleDateFormat("MMM d, yyyy • HH:mm", Locale.US) }

    suspend fun refreshAll() {
        val loadedBackups = withContext(Dispatchers.IO) { ProfileBackupManager.listStoredBackups(context) }
        val loadedHistory = withContext(Dispatchers.IO) { BackupHistoryStore.load(context) }
        val loadedDrives = withContext(Dispatchers.IO) { app?.database?.driveDao()?.getAllSync().orEmpty() }
        val safState = withContext(Dispatchers.IO) { ProfileBackupManager.checkSafFolderAccess(context, autoDestUri) }
        val wmSnap = withContext(Dispatchers.IO) {
            BackupWorker.queryWorkSnapshot(context, autoFreq, prefs.nextBackupTimestampMs)
        }
        backups = loadedBackups
        history = loadedHistory
        drives = loadedDrives
        safAccess = safState
        workSnapshot = wmSnap
    }

    LaunchedEffect(autoDestUri, autoFreq, autoEnabled, prefs.lastBackupTimestampMs) {
        refreshAll()
    }

    val createBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri == null || app == null) return@rememberLauncherForActivityResult
        scope.launch {
            busyMessage = "Exporting profile backup..."
            val res = ProfileBackupManager.exportToUri(
                context = context,
                db = app.database,
                prefsRepo = app.preferencesRepository,
                destUri = uri,
                options = pendingExportOptions
            )
            busyMessage = null
            res.onSuccess {
                statusBanner = it.message to false
                refreshAll()
            }.onFailure {
                statusBanner = "Export failed: ${it.message}" to true
                refreshAll()
            }
        }
    }

    val shareBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        val src = pendingShareFile
        pendingShareFile = null
        if (uri == null || src == null) return@rememberLauncherForActivityResult
        scope.launch {
            busyMessage = "Copying backup archive..."
            val res = ProfileBackupManager.copyBackupFileToUri(context, src, uri)
            busyMessage = null
            res.onSuccess {
                statusBanner = "Exported ${src.name}" to false
            }.onFailure {
                statusBanner = "Copy failed: ${it.message}" to true
            }
        }
    }

    val openBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busyMessage = "Verifying backup integrity..."
            val res = ProfileBackupManager.previewFromUri(context, uri)
            busyMessage = null
            res.onSuccess { preview ->
                pendingRestoreUri = uri
                pendingRestoreFile = null
                pendingPreview = preview
                restoreCategories = preview.availableCategories
                restorePassword = ""
            }.onFailure { err ->
                statusBanner = "Invalid backup: ${err.message}" to true
            }
        }
    }

    val pickAutoBackupFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null || app == null) return@rememberLauncherForActivityResult
        val persistedOk = runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            true
        }.getOrDefault(false)
        autoDestUri = uri.toString()
        scope.launch {
            app.preferencesRepository.saveAutoBackupSettings(
                enabled = autoEnabled,
                frequency = autoFreq.stored,
                maxRetained = autoMaxRetained,
                includeDiagnostics = autoIncludeDiag,
                encrypt = autoEncrypt,
                destinationUri = autoDestUri,
                cloudDriveId = autoCloudDriveId,
                cloudFolderPath = autoCloudFolder
            )
            refreshAll()
            statusBanner = if (persistedOk) {
                "Backup folder saved with persistent read/write access" to false
            } else {
                "Folder selected, but Android did not grant persistent permission — verify folder access" to true
            }
        }
    }

    val isBusy = busyMessage != null || runState.isRunning

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Status feedback banner
        statusBanner?.let { (msg, isError) ->
            val accent = if (isError) MaterialTheme.colorScheme.error else AirTeal
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = accent.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = if (isError) Icons.Filled.Warning else Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = glass.textPrimary,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = { statusBanner = null }) {
                        Text("Dismiss")
                    }
                }
            }
        }

        // Live non-blocking backup progress card
        if (runState.isRunning || busyMessage != null) {
            LiquidGlassCard(
                accentGlow = glass.accentCyan.copy(alpha = 0.4f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text(
                            text = if (runState.isRunning) {
                                "${runState.stageLabel.ifBlank { "Creating backup..." }} (${(runState.progress * 100).toInt()}%)"
                            } else {
                                busyMessage.orEmpty()
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = glass.textPrimary,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    if (runState.isRunning) {
                        LinearProgressIndicator(
                            progress = { runState.progress.coerceIn(0.05f, 1f) },
                            modifier = Modifier.fillMaxWidth().height(6.dp)
                        )
                    }
                    Text(
                        "Downloads and cloud uploads continue running normally during backup creation.",
                        style = MaterialTheme.typography.labelSmall,
                        color = glass.textSecondary
                    )
                }
            }
        }

        // Primary actions: Create Backup Now, Export & Restore
        SectionHeader(title = "Manual Backup & Restore")
        LiquidGlassCard(
            accentGlow = glass.accentCyan.copy(alpha = 0.35f),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    GlassIconSquircle(Icons.Filled.Backup, glass.accentCyan, size = 44.dp, iconSize = 22.dp)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Complete Profile Archive",
                            style = MaterialTheme.typography.titleMedium,
                            color = glass.textPrimary,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "Consistent snapshot of settings, cloud configs, .torrent metadata, fast-resume, queues, ledger & checkpoints.",
                            style = MaterialTheme.typography.bodySmall,
                            color = glass.textSecondary
                        )
                    }
                }

                // Prominent Create Backup Now primary button
                Button(
                    onClick = {
                        if (app == null) return@Button
                        scope.launch {
                            val res = ProfileBackupManager.exportToInternalBackup(
                                context = context,
                                db = app.database,
                                prefsRepo = app.preferencesRepository,
                                options = BackupExportOptions(
                                    includeDiagnostics = autoIncludeDiag,
                                    encryptCredentials = false,
                                    trigger = BackupTrigger.MANUAL,
                                    allowOverwrite = false
                                ),
                                maxRetained = autoMaxRetained
                            )
                            res.onSuccess { exported ->
                                val mirrorNotes = mutableListOf<String>()
                                if (autoDestUri.isNotBlank()) {
                                    ProfileBackupManager.mirrorToSafFolder(
                                        context, exported.file, autoDestUri, enforcePersistedPermission = true
                                    ).onSuccess {
                                        app.preferencesRepository.setLastSafBackupInfo(
                                            timestampMs = exported.manifest.createdAtMs,
                                            sizeBytes = exported.sizeBytes,
                                            fileName = exported.file.name,
                                            status = "Verified • SHA-256 OK",
                                            verified = true
                                        )
                                        mirrorNotes.add("mirrored & verified in SAF folder")
                                        BackupHistoryStore.append(
                                            context,
                                            BackupHistoryEntry(
                                                id = UUID.randomUUID().toString(),
                                                timestampMs = System.currentTimeMillis(),
                                                trigger = BackupTrigger.MANUAL,
                                                status = BackupHistoryStatus.SUCCESS,
                                                fileName = exported.file.name,
                                                sizeBytes = exported.sizeBytes,
                                                destination = "External SAF Folder",
                                                verified = true,
                                                message = "Mirrored & SHA-256 verified"
                                            )
                                        )
                                    }.onFailure { err ->
                                        app.preferencesRepository.recordSafBackupFailure("FAILED: ${err.message}")
                                        mirrorNotes.add("SAF mirror failed: ${err.message}")
                                        BackupHistoryStore.append(
                                            context,
                                            BackupHistoryEntry(
                                                id = UUID.randomUUID().toString(),
                                                timestampMs = System.currentTimeMillis(),
                                                trigger = BackupTrigger.MANUAL,
                                                status = BackupHistoryStatus.FAILED,
                                                fileName = exported.file.name,
                                                sizeBytes = exported.sizeBytes,
                                                destination = "External SAF Folder",
                                                verified = false,
                                                message = "SAF mirror failed: ${err.message}"
                                            )
                                        )
                                    }
                                }
                                if (autoCloudDriveId.isNotBlank()) {
                                    ProfileBackupManager.mirrorToCloudDrive(
                                        context, app.database, exported.file, autoCloudDriveId, autoCloudFolder
                                    ).onSuccess { dest ->
                                        mirrorNotes.add("uploaded to $dest")
                                    }.onFailure { err ->
                                        mirrorNotes.add("Cloud mirror failed: ${err.message}")
                                        BackupHistoryStore.append(
                                            context,
                                            BackupHistoryEntry(
                                                id = UUID.randomUUID().toString(),
                                                timestampMs = System.currentTimeMillis(),
                                                trigger = BackupTrigger.MANUAL,
                                                status = BackupHistoryStatus.FAILED,
                                                fileName = exported.file.name,
                                                sizeBytes = exported.sizeBytes,
                                                destination = "Cloud Drive",
                                                verified = false,
                                                message = "Cloud mirror failed: ${err.message}"
                                            )
                                        )
                                    }
                                }
                                val summary = buildString {
                                    append("Verified backup saved: ${exported.file.name} (${formatBytes(exported.sizeBytes)})")
                                    if (mirrorNotes.isNotEmpty()) append(" • ${mirrorNotes.joinToString(" • ")}")
                                }
                                val hasMirrorErr = mirrorNotes.any { it.contains("failed", ignoreCase = true) }
                                statusBanner = summary to hasMirrorErr
                                refreshAll()
                            }.onFailure { err ->
                                statusBanner = "Backup failed: ${err.message}" to true
                                refreshAll()
                            }
                        }
                    },
                    enabled = !isBusy,
                    modifier = Modifier.fillMaxWidth().testTag("backup_create_now_button")
                ) {
                    Icon(Icons.Filled.Backup, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Create Backup Now")
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            exportIncludeDiagnostics = autoIncludeDiag
                            exportEncrypt = false
                            exportPassword = ""
                            showExportDialog = true
                        },
                        enabled = !isBusy,
                        modifier = Modifier.weight(1f).testTag("backup_export_button")
                    ) {
                        Icon(Icons.Filled.FileUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Export Copy")
                    }
                    OutlinedButton(
                        onClick = { openBackupLauncher.launch(arrayOf("application/zip", "application/octet-stream")) },
                        enabled = !isBusy,
                        modifier = Modifier.weight(1f).testTag("backup_import_button")
                    ) {
                        Icon(Icons.Filled.FileDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Restore")
                    }
                }
            }
        }

        // Backup Information & Schedule Summary
        SectionHeader(title = "Backup Status & Schedule")
        LiquidGlassCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(Icons.Filled.Info, contentDescription = null, tint = glass.accentSky, modifier = Modifier.size(18.dp))
                    Text(
                        "Status & Integrity",
                        style = MaterialTheme.typography.titleSmall,
                        color = glass.textPrimary,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                val latestLocalName = backups.firstOrNull()?.name.orEmpty()
                val inBothDestinations = prefs.lastSafBackupVerified &&
                    latestLocalName.isNotBlank() &&
                    prefs.lastSafBackupFileName == latestLocalName &&
                    autoDestUri.isNotBlank()
                val protectionColor = when {
                    inBothDestinations -> AirTeal
                    autoDestUri.isNotBlank() && prefs.lastSafBackupStatus.startsWith("FAILED") -> MaterialTheme.colorScheme.error
                    else -> AirAmber
                }
                val protectionLabel = when {
                    inBothDestinations -> "Protected in Both Destinations (Local + External SAF)"
                    autoDestUri.isNotBlank() && prefs.lastSafBackupStatus.startsWith("FAILED") -> "Local Only — External SAF Mirror Failed"
                    else -> "Local Only — Will Not Survive Uninstall / Clear Data"
                }
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = protectionColor.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, protectionColor.copy(alpha = 0.35f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = protectionLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = protectionColor,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                    )
                }

                // Local Internal Backup (app-private filesDir/backups/)
                Text(
                    "Local Internal Backup (App-Private)",
                    style = MaterialTheme.typography.labelMedium,
                    color = glass.textPrimary,
                    fontWeight = FontWeight.SemiBold
                )
                InfoKeyVal(
                    "Last Successful Local",
                    if (prefs.lastBackupTimestampMs > 0L) dateFmt.format(Date(prefs.lastBackupTimestampMs)) else "Never"
                )
                InfoKeyVal(
                    "Local Archive Size",
                    if (prefs.lastBackupSizeBytes > 0L) formatBytes(prefs.lastBackupSizeBytes) else "—"
                )
                InfoKeyVal("Local Status", prefs.lastBackupStatus.ifBlank { "Ready" })
                InfoKeyVal("Stored Local Backups", "${backups.size} / $autoMaxRetained max")

                HorizontalDivider(color = glass.textSecondary.copy(alpha = 0.12f))

                // External SAF Backup (survives uninstall / app data clear)
                Text(
                    "External SAF Backup (Survives Uninstall)",
                    style = MaterialTheme.typography.labelMedium,
                    color = glass.textPrimary,
                    fontWeight = FontWeight.SemiBold
                )
                InfoKeyVal(
                    "Last Verified External",
                    if (prefs.lastSafBackupTimestampMs > 0L) dateFmt.format(Date(prefs.lastSafBackupTimestampMs)) else "None verified"
                )
                InfoKeyVal(
                    "External Archive Size",
                    if (prefs.lastSafBackupSizeBytes > 0L) formatBytes(prefs.lastSafBackupSizeBytes) else "—"
                )
                InfoKeyVal(
                    "External Status",
                    when {
                        autoDestUri.isBlank() -> "No SAF folder selected"
                        prefs.lastSafBackupStatus.isNotBlank() -> prefs.lastSafBackupStatus
                        else -> "Waiting for first mirror"
                    }
                )
                if (prefs.lastSafBackupFileName.isNotBlank()) {
                    InfoKeyVal("Latest External File", prefs.lastSafBackupFileName)
                }

                HorizontalDivider(color = glass.textSecondary.copy(alpha = 0.12f))

                val nextEstimateMs = when {
                    !autoEnabled -> 0L
                    (workSnapshot?.nextRunEstimateMs ?: 0L) > 0L -> workSnapshot!!.nextRunEstimateMs
                    prefs.nextBackupTimestampMs > 0L -> prefs.nextBackupTimestampMs
                    else -> BackupWorker.computeNextEstimateMs(System.currentTimeMillis(), autoFreq)
                }
                InfoKeyVal(
                    "Next Scheduled Backup",
                    if (!autoEnabled) "Paused (Auto OFF)" else "~${dateFmt.format(Date(nextEstimateMs))}"
                )
                InfoKeyVal(
                    "WorkManager State",
                    if (!autoEnabled) "CANCELLED" else "${workSnapshot?.stateLabel ?: "ENQUEUED"} (${autoFreq.intervalHours}h)"
                )
                InfoKeyVal("Last Restore Result", prefs.lastRestoreResult.ifBlank { "None" })
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = glass.textSecondary.copy(alpha = 0.08f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        "Local backups alone are deleted if you clear app data or uninstall. Select an external SAF folder for durable copies. Android may delay WorkManager backups due to Doze, battery optimization, or system limits; Force Stop pauses scheduled backups until you reopen the app. Cloud tokens are never exported in plaintext.",
                        style = MaterialTheme.typography.labelSmall,
                        color = glass.textSecondary,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
        }

        // Automatic Backup Settings
        SectionHeader(title = "Automatic Backup")
        LiquidGlassCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        GlassIconSquircle(Icons.Filled.Schedule, glass.accentEmerald, size = 38.dp, iconSize = 20.dp)
                        Column {
                            Text("Automatic Backup", style = MaterialTheme.typography.titleSmall, color = glass.textPrimary)
                            Text("Default: every 6 hours • survives closure & reboot", style = MaterialTheme.typography.bodySmall, color = glass.textSecondary)
                        }
                    }
                    Switch(
                        checked = autoEnabled,
                        onCheckedChange = { checked ->
                            autoEnabled = checked
                            if (app != null) {
                                scope.launch {
                                    app.preferencesRepository.saveAutoBackupSettings(
                                        checked, autoFreq.stored, autoMaxRetained, autoIncludeDiag, autoEncrypt, autoDestUri,
                                        cloudDriveId = autoCloudDriveId, cloudFolderPath = autoCloudFolder
                                    )
                                    BackupWorker.schedule(context, checked, autoFreq, updateExisting = true)
                                    app.preferencesRepository.setNextBackupTimestampMs(
                                        if (checked) BackupWorker.computeNextEstimateMs(System.currentTimeMillis(), autoFreq) else 0L
                                    )
                                    refreshAll()
                                }
                            }
                        },
                        modifier = Modifier.testTag("backup_auto_switch")
                    )
                }

                HorizontalDivider(color = glass.textSecondary.copy(alpha = 0.15f))

                Text("Backup Interval", style = MaterialTheme.typography.labelMedium, color = glass.textSecondary)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    BackupFrequency.entries.forEach { freq ->
                        FilterChip(
                            selected = autoFreq == freq,
                            onClick = {
                                autoFreq = freq
                                if (app != null) {
                                    scope.launch {
                                        app.preferencesRepository.saveAutoBackupSettings(
                                            autoEnabled, freq.stored, autoMaxRetained, autoIncludeDiag, autoEncrypt, autoDestUri,
                                            cloudDriveId = autoCloudDriveId, cloudFolderPath = autoCloudFolder
                                        )
                                        if (autoEnabled) {
                                            BackupWorker.schedule(context, true, freq, updateExisting = true)
                                            app.preferencesRepository.setNextBackupTimestampMs(
                                                BackupWorker.computeNextEstimateMs(System.currentTimeMillis(), freq)
                                            )
                                        }
                                        refreshAll()
                                    }
                                }
                            },
                            label = { Text(freq.label) },
                            modifier = Modifier.testTag("backup_freq_${freq.stored.lowercase()}")
                        )
                    }
                }

                Text("Maximum Backups to Keep: $autoMaxRetained", style = MaterialTheme.typography.labelMedium, color = glass.textSecondary)
                Slider(
                    value = autoMaxRetained.toFloat(),
                    onValueChange = { autoMaxRetained = it.toInt().coerceIn(1, 30) },
                    onValueChangeFinished = {
                        if (app != null) {
                            scope.launch {
                                app.preferencesRepository.saveAutoBackupSettings(
                                    autoEnabled, autoFreq.stored, autoMaxRetained, autoIncludeDiag, autoEncrypt, autoDestUri,
                                    cloudDriveId = autoCloudDriveId, cloudFolderPath = autoCloudFolder
                                )
                                ProfileBackupManager.pruneOldBackups(context, autoMaxRetained)
                                refreshAll()
                            }
                        }
                    },
                    valueRange = 1f..30f,
                    steps = 28,
                    modifier = Modifier.testTag("backup_retention_slider")
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Include Diagnostic Logs", style = MaterialTheme.typography.bodyMedium, color = glass.textPrimary)
                        Text("Secret-redacted event summary & recent logs", style = MaterialTheme.typography.labelSmall, color = glass.textSecondary)
                    }
                    Switch(
                        checked = autoIncludeDiag,
                        onCheckedChange = { v ->
                            autoIncludeDiag = v
                            if (app != null) {
                                scope.launch {
                                    app.preferencesRepository.saveAutoBackupSettings(
                                        autoEnabled, autoFreq.stored, autoMaxRetained, v, autoEncrypt, autoDestUri,
                                        cloudDriveId = autoCloudDriveId, cloudFolderPath = autoCloudFolder
                                    )
                                }
                            }
                        },
                        modifier = Modifier.testTag("backup_include_diagnostics_switch")
                    )
                }

                HorizontalDivider(color = glass.textSecondary.copy(alpha = 0.15f))

                // Backup Destination controls
                Text("Backup Destination", style = MaterialTheme.typography.labelMedium, color = glass.textSecondary)
                Text(
                    "Primary: Protected App Storage (filesDir/backups/ — never cacheDir)",
                    style = MaterialTheme.typography.bodySmall,
                    color = glass.textPrimary
                )

                // SAF Mirror Folder status & actions
                val (safStatus, safMessage) = safAccess
                val safColor = when (safStatus) {
                    ProfileBackupManager.SafFolderStatus.ACCESSIBLE -> AirTeal
                    ProfileBackupManager.SafFolderStatus.NOT_CONFIGURED -> glass.textSecondary
                    else -> MaterialTheme.colorScheme.error
                }
                Text(
                    "SAF Mirror: $safMessage",
                    style = MaterialTheme.typography.labelSmall,
                    color = safColor
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { pickAutoBackupFolderLauncher.launch(null) },
                        modifier = Modifier.weight(1f).testTag("backup_pick_folder_button")
                    ) {
                        Icon(Icons.Filled.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = if (autoDestUri.isBlank()) "Select SAF Folder" else "Change Folder",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (autoDestUri.isNotBlank()) {
                        OutlinedButton(
                            onClick = {
                                autoDestUri = ""
                                if (app != null) {
                                    scope.launch {
                                        app.preferencesRepository.saveAutoBackupSettings(
                                            autoEnabled, autoFreq.stored, autoMaxRetained, autoIncludeDiag, autoEncrypt, "",
                                            cloudDriveId = autoCloudDriveId, cloudFolderPath = autoCloudFolder
                                        )
                                        refreshAll()
                                    }
                                }
                            },
                            modifier = Modifier.testTag("backup_clear_folder_button")
                        ) {
                            Text("Clear")
                        }
                    }
                }

                // Optional secondary Cloud Drive mirror
                val writableDrives = drives.filter { !it.readOnly && it.isMounted }
                if (writableDrives.isNotEmpty()) {
                    Text("Cloud Mirror (Optional Secondary Copy)", style = MaterialTheme.typography.labelMedium, color = glass.textSecondary)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        FilterChip(
                            selected = autoCloudDriveId.isBlank(),
                            onClick = {
                                autoCloudDriveId = ""
                                if (app != null) {
                                    scope.launch {
                                        app.preferencesRepository.saveAutoBackupSettings(
                                            autoEnabled, autoFreq.stored, autoMaxRetained, autoIncludeDiag, autoEncrypt, autoDestUri,
                                            cloudDriveId = "", cloudFolderPath = autoCloudFolder
                                        )
                                    }
                                }
                            },
                            label = { Text("None") }
                        )
                        writableDrives.forEach { d ->
                            FilterChip(
                                selected = autoCloudDriveId == d.id,
                                onClick = {
                                    autoCloudDriveId = d.id
                                    if (app != null) {
                                        scope.launch {
                                            app.preferencesRepository.saveAutoBackupSettings(
                                                autoEnabled, autoFreq.stored, autoMaxRetained, autoIncludeDiag, autoEncrypt, autoDestUri,
                                                cloudDriveId = d.id, cloudFolderPath = autoCloudFolder
                                            )
                                        }
                                    }
                                },
                                leadingIcon = { Icon(Icons.Filled.CloudUpload, contentDescription = null, modifier = Modifier.size(16.dp)) },
                                label = { Text(d.name, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            )
                        }
                    }
                    if (autoCloudDriveId.isNotBlank()) {
                        OutlinedTextField(
                            value = autoCloudFolder,
                            onValueChange = { autoCloudFolder = it },
                            label = { Text("Cloud backup folder path") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().testTag("backup_cloud_folder_input")
                        )
                        OutlinedButton(
                            onClick = {
                                if (app != null) {
                                    scope.launch {
                                        app.preferencesRepository.saveAutoBackupSettings(
                                            autoEnabled, autoFreq.stored, autoMaxRetained, autoIncludeDiag, autoEncrypt, autoDestUri,
                                            cloudDriveId = autoCloudDriveId, cloudFolderPath = autoCloudFolder
                                        )
                                        statusBanner = "Cloud backup folder saved" to false
                                    }
                                }
                            },
                            modifier = Modifier.testTag("backup_save_cloud_folder_button")
                        ) {
                            Text("Save Cloud Folder")
                        }
                    }
                }
            }
        }

        // Backup History (including failures & skipped attempts)
        SectionHeader(title = "Backup History (${history.size})")
        if (history.isEmpty()) {
            LiquidGlassCard(modifier = Modifier.fillMaxWidth()) {
                Text(
                    "No backup attempts recorded yet. Automatic backups run every ${autoFreq.intervalHours} hour(s).",
                    style = MaterialTheme.typography.bodySmall,
                    color = glass.textSecondary,
                    modifier = Modifier.padding(16.dp)
                )
            }
        } else {
            val visible = if (showAllHistory) history else history.take(6)
            LiquidGlassCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    visible.forEachIndexed { idx, entry ->
                        val statusColor = when (entry.status) {
                            BackupHistoryStatus.SUCCESS -> AirTeal
                            BackupHistoryStatus.FAILED -> MaterialTheme.colorScheme.error
                            BackupHistoryStatus.SKIPPED -> AirAmber
                        }
                        val statusIcon = when (entry.status) {
                            BackupHistoryStatus.SUCCESS -> Icons.Filled.CheckCircle
                            BackupHistoryStatus.FAILED -> Icons.Filled.ErrorOutline
                            BackupHistoryStatus.SKIPPED -> Icons.Filled.History
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(statusIcon, contentDescription = entry.status.name, tint = statusColor, modifier = Modifier.size(18.dp).padding(top = 2.dp))
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        dateFmt.format(Date(entry.timestampMs)),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = glass.textPrimary,
                                        fontWeight = FontWeight.Medium
                                    )
                                    PillBadge(
                                        text = entry.trigger.name,
                                        containerColor = glass.accentCyan.copy(alpha = 0.14f),
                                        contentColor = glass.accentCyan
                                    )
                                    if (entry.verified) {
                                        PillBadge("SHA-256 OK", AirTeal.copy(alpha = 0.16f), AirTeal)
                                    }
                                }
                                Text(
                                    buildString {
                                        append(entry.status.name)
                                        if (entry.sizeBytes > 0L) append(" • ${formatBytes(entry.sizeBytes)}")
                                        if (entry.destination.isNotBlank()) append(" • ${entry.destination}")
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = statusColor
                                )
                                if (entry.message.isNotBlank()) {
                                    Text(
                                        entry.message,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = glass.textSecondary,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                        if (idx < visible.lastIndex) {
                            HorizontalDivider(color = glass.textSecondary.copy(alpha = 0.12f))
                        }
                    }
                    if (history.size > 6) {
                        TextButton(
                            onClick = { showAllHistory = !showAllHistory },
                            modifier = Modifier.align(Alignment.End)
                        ) {
                            Text(if (showAllHistory) "Show Less" else "Show All (${history.size})")
                        }
                    }
                }
            }
        }

        // Manage Existing Backups
        SectionHeader(title = "Saved Local Backups (${backups.size})")
        if (backups.isEmpty()) {
            LiquidGlassCard(modifier = Modifier.fillMaxWidth()) {
                Text(
                    "No local backup archives yet. Tap Create Backup Now above.",
                    style = MaterialTheme.typography.bodySmall,
                    color = glass.textSecondary,
                    modifier = Modifier.padding(16.dp)
                )
            }
        } else {
            backups.forEach { item ->
                LiquidGlassCard(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                item.name,
                                style = MaterialTheme.typography.bodyMedium,
                                color = glass.textPrimary,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                "${dateFmt.format(Date(item.createdAtMs))} • ${formatBytes(item.sizeBytes)} • ${item.torrentCount}T/${item.driveCount}D",
                                style = MaterialTheme.typography.bodySmall,
                                color = glass.textSecondary
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                PillBadge(item.trigger, glass.accentSky.copy(alpha = 0.15f), glass.accentSky)
                                if (item.encrypted) {
                                    PillBadge("Encrypted", AirTeal.copy(alpha = 0.2f), AirTeal)
                                }
                            }
                        }
                        IconButton(
                            onClick = {
                                pendingShareFile = item.file
                                shareBackupLauncher.launch(item.name)
                            }
                        ) {
                            Icon(Icons.Filled.Share, contentDescription = "Export backup copy", tint = glass.textPrimary)
                        }
                        IconButton(
                            onClick = {
                                scope.launch {
                                    busyMessage = "Verifying backup..."
                                    val res = ProfileBackupManager.previewFromFile(item.file)
                                    busyMessage = null
                                    res.onSuccess { preview ->
                                        pendingRestoreFile = item.file
                                        pendingRestoreUri = null
                                        pendingPreview = preview
                                        restoreCategories = preview.availableCategories
                                        restorePassword = ""
                                    }.onFailure { err ->
                                        statusBanner = "Corrupted backup: ${err.message}" to true
                                    }
                                }
                            }
                        ) {
                            Icon(Icons.Filled.Restore, contentDescription = "Restore backup", tint = glass.accentCyan)
                        }
                        IconButton(onClick = { pendingDeleteBackup = item }) {
                            Icon(Icons.Filled.DeleteOutline, contentDescription = "Delete backup", tint = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }

    // Export Options Dialog
    if (showExportDialog) {
        AlertDialog(
            onDismissRequest = { showExportDialog = false },
            icon = { Icon(Icons.Filled.Lock, contentDescription = null) },
            title = { Text("Export Complete Profile") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "Choose what to include in your backup archive. Plaintext credentials are never exported.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clickable { exportIncludeDiagnostics = !exportIncludeDiagnostics }
                    ) {
                        Checkbox(checked = exportIncludeDiagnostics, onCheckedChange = { exportIncludeDiagnostics = it })
                        Text("Include secret-redacted diagnostics")
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clickable { exportEncrypt = !exportEncrypt }
                    ) {
                        Checkbox(checked = exportEncrypt, onCheckedChange = { exportEncrypt = it })
                        Text("Encrypt cloud credentials (AES-256-GCM)")
                    }
                    if (exportEncrypt) {
                        OutlinedTextField(
                            value = exportPassword,
                            onValueChange = { exportPassword = it },
                            label = { Text("Encryption password") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (exportEncrypt && exportPassword.length < 4) {
                            statusBanner = "Use a password of at least 4 characters to encrypt credentials" to true
                            return@Button
                        }
                        pendingExportOptions = BackupExportOptions(
                            includeDiagnostics = exportIncludeDiagnostics,
                            encryptCredentials = exportEncrypt,
                            password = exportPassword,
                            trigger = BackupTrigger.MANUAL
                        )
                        showExportDialog = false
                        createBackupLauncher.launch(ProfileBackupManager.generateBackupFileName())
                    }
                ) { Text("Choose Destination") }
            },
            dismissButton = {
                TextButton(onClick = { showExportDialog = false }) { Text("Cancel") }
            }
        )
    }

    // Restore Preview & Category Selection Dialog
    pendingPreview?.let { preview ->
        AlertDialog(
            onDismissRequest = { pendingPreview = null },
            icon = {
                Icon(
                    imageVector = if (preview.integrityVerified) Icons.Filled.Restore else Icons.Filled.Warning,
                    contentDescription = null,
                    tint = if (preview.integrityVerified) AirTeal else AirAmber
                )
            },
            title = { Text("Restore Profile Preview") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Format v${preview.manifest.formatVersion} • ${preview.manifest.torrentCount} torrent(s) • ${preview.manifest.driveCount} drive(s) • ${formatBytes(preview.archiveSizeBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (!preview.integrityVerified) {
                        Text(
                            "Integrity check failed: ${preview.integrityErrors.firstOrNull() ?: "corrupted archive"}",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    } else {
                        Text("SHA-256 integrity verified", color = AirTeal, style = MaterialTheme.typography.labelSmall)
                    }
                    if (preview.hasEncryptedCredentials) {
                        OutlinedTextField(
                            value = restorePassword,
                            onValueChange = { restorePassword = it },
                            label = { Text("Backup password for credentials") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Text("Select categories to restore:", style = MaterialTheme.typography.labelMedium)
                    preview.availableCategories.forEach { cat ->
                        val checked = cat in restoreCategories
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().clickable {
                                restoreCategories = if (checked) restoreCategories - cat else restoreCategories + cat
                            }
                        ) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = {
                                    restoreCategories = if (it) restoreCategories + cat else restoreCategories - cat
                                }
                            )
                            Text(cat.label, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Text(
                        "Existing local/remote media files and the backup archive itself will never be deleted.",
                        style = MaterialTheme.typography.labelSmall,
                        color = glass.textSecondary
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = preview.integrityVerified && restoreCategories.isNotEmpty(),
                    onClick = {
                        val srcFile = pendingRestoreFile
                        val srcUri = pendingRestoreUri
                        val selection = BackupRestoreSelection(
                            categories = restoreCategories,
                            password = restorePassword
                        )
                        pendingPreview = null
                        if (app == null) return@Button
                        scope.launch {
                            busyMessage = "Restoring profile atomically..."
                            val result = when {
                                srcFile != null -> ProfileBackupManager.restoreFromFile(
                                    context, app.database, app.preferencesRepository, srcFile, selection
                                )
                                srcUri != null -> ProfileBackupManager.restoreFromUri(
                                    context, app.database, app.preferencesRepository, srcUri, selection
                                )
                                else -> BackupRestoreResult.Failure("No backup source selected")
                            }
                            busyMessage = null
                            when (result) {
                                is BackupRestoreResult.Success -> {
                                    statusBanner = result.message to false
                                }
                                is BackupRestoreResult.Failure -> {
                                    statusBanner = result.reason to true
                                }
                            }
                        }
                    }
                ) { Text("Restore Selected") }
            },
            dismissButton = {
                TextButton(onClick = { pendingPreview = null }) { Text("Cancel") }
            }
        )
    }

    pendingDeleteBackup?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDeleteBackup = null },
            title = { Text("Delete Backup?") },
            text = { Text("Delete ${target.name} from local backup storage? Your torrents and cloud files will not be affected.") },
            confirmButton = {
                Button(onClick = {
                    ProfileBackupManager.deleteStoredBackup(target.file)
                    pendingDeleteBackup = null
                    scope.launch { refreshAll() }
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteBackup = null }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun InfoKeyVal(label: String, value: String) {
    val glass = LocalLiquidGlassPalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = glass.textSecondary)
        Text(
            value,
            style = MaterialTheme.typography.bodySmall,
            color = glass.textPrimary,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
