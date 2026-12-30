package com.example.ui.screens

import android.text.format.DateFormat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.AppPreferences
import com.example.diagnostics.BlackBoxLogger
import com.example.diagnostics.DiagnosticBundleExporter
import com.example.diagnostics.DiagnosticSchema
import com.example.ui.theme.AirAmber
import com.example.ui.theme.AirTeal
import com.example.ui.theme.GlassCyan
import com.example.ui.theme.LocalLiquidGlassPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Date
import java.util.Locale

internal fun LazyListScope.diagnosticsLoggingContent(
    prefs: AppPreferences,
    onDiagLoggingEnabledChange: (Boolean) -> Unit,
    onDiagDetailLevelChange: (String) -> Unit,
    onDiagMaxStorageMbChange: (Int) -> Unit,
    onOpenBlackBoxLogs: () -> Unit,
    onClearBlackBoxLogs: () -> Unit
) {
    item(key = "diag_logging_section") {
        DiagnosticsLoggingCard(
            prefs = prefs,
            onDiagLoggingEnabledChange = onDiagLoggingEnabledChange,
            onDiagDetailLevelChange = onDiagDetailLevelChange,
            onDiagMaxStorageMbChange = onDiagMaxStorageMbChange,
            onOpenBlackBoxLogs = onOpenBlackBoxLogs,
            onClearBlackBoxLogs = onClearBlackBoxLogs
        )
    }
}

@Composable
fun DiagnosticsLoggingCard(
    prefs: AppPreferences,
    onDiagLoggingEnabledChange: (Boolean) -> Unit,
    onDiagDetailLevelChange: (String) -> Unit,
    onDiagMaxStorageMbChange: (Int) -> Unit,
    onOpenBlackBoxLogs: () -> Unit,
    onClearBlackBoxLogs: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val glass = LocalLiquidGlassPalette.current
    val scope = rememberCoroutineScope()

    val events by BlackBoxLogger.events.collectAsState()
    val folderBytes by BlackBoxLogger.logsFolderBytes.collectAsState()
    val separatedMetrics by BlackBoxLogger.separatedMetrics.collectAsState()
    val stats = remember(events, folderBytes, prefs.diagMaxStorageMb) { BlackBoxLogger.statsSnapshot() }

    var showExportPreview by remember { mutableStateOf(false) }
    var previewText by remember { mutableStateOf("") }
    var showClearConfirm by remember { mutableStateOf(false) }
    var isExporting by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    val exportZipLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        isExporting = true
        statusMessage = null
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                DiagnosticBundleExporter.exportToUri(context, prefs, uri)
            }
            isExporting = false
            statusMessage = result.fold(
                onSuccess = {
                    val kb = it.sizeBytes / 1024L
                    "Diagnostic bundle saved (${kb} KB, ${it.entryCount} files, redacted & checksummed)"
                },
                onFailure = { "Export failed: ${it.message ?: it::class.java.simpleName}" }
            )
        }
    }

    val usedMb = folderBytes / (1024.0 * 1024.0)
    val maxMb = prefs.diagMaxStorageMb.coerceIn(15, 50)
    val usageFraction = (usedMb / maxMb.toDouble()).toFloat().coerceIn(0f, 1f)
    val lastEvent = events.firstOrNull()

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Card 1: Logging controls & retention
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = glass.surfaceTint.copy(alpha = if (glass.isDark) 0.56f else 0.86f),
            border = BorderStroke(1.dp, glass.borderMid),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(Icons.Filled.BugReport, contentDescription = null, tint = GlassCyan)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Event Logging & Privacy",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = glass.textPrimary
                        )
                        Text(
                            text = "Local structured diagnostics (schema v${DiagnosticSchema.EVENT_SCHEMA_VERSION}). Secrets, URIs, paths & IPs are redacted automatically.",
                            style = MaterialTheme.typography.bodySmall,
                            color = glass.textSecondary
                        )
                    }
                }

                HorizontalDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text("Enable Diagnostic Logging", style = MaterialTheme.typography.titleSmall, color = glass.textPrimary)
                        Text(
                            "Records lifecycle, transfer, recovery & safety events on-device only",
                            style = MaterialTheme.typography.bodySmall,
                            color = glass.textSecondary
                        )
                    }
                    Switch(
                        checked = prefs.diagLoggingEnabled,
                        onCheckedChange = onDiagLoggingEnabledChange,
                        modifier = Modifier.testTag("diag_logging_enabled_switch")
                    )
                }

                HorizontalDivider()

                Text("Detail Level", style = MaterialTheme.typography.titleSmall, color = glass.textPrimary)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf("DEBUG", "INFO", "WARN", "ERROR").forEach { lvl ->
                        FilterChip(
                            selected = prefs.diagDetailLevel.equals(lvl, ignoreCase = true),
                            onClick = { onDiagDetailLevelChange(lvl) },
                            label = { Text(lvl, fontSize = 12.sp) },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("diag_level_${lvl.lowercase(Locale.US)}")
                        )
                    }
                }

                Text("Maximum Log Storage", style = MaterialTheme.typography.titleSmall, color = glass.textPrimary)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    DiagnosticSchema.ALLOWED_RETENTION_MB.forEach { mb ->
                        FilterChip(
                            selected = maxMb == mb,
                            onClick = { onDiagMaxStorageMbChange(mb) },
                            label = { Text("$mb MB", fontSize = 12.sp) },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("diag_retention_${mb}mb")
                        )
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Storage Used", style = MaterialTheme.typography.bodySmall, color = glass.textSecondary)
                        Text(
                            text = String.format(Locale.US, "%.2f MB / %d MB", usedMb, maxMb),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = glass.textPrimary,
                            modifier = Modifier.testTag("diag_storage_used_text")
                        )
                    }
                    LinearProgressIndicator(
                        progress = { usageFraction },
                        color = if (usageFraction > 0.85f) AirAmber else AirTeal,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        // Card 2: Counters & Last Event
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = glass.surfaceTint.copy(alpha = if (glass.isDark) 0.56f else 0.86f),
            border = BorderStroke(1.dp, glass.borderMid),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Event Health Counters",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = glass.textPrimary
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DiagStatTile("Recorded", stats.totalRecorded.toString(), glass.accentCyan, Modifier.weight(1f))
                    DiagStatTile("Warnings", stats.warningCount.toString(), AirAmber, Modifier.weight(1f))
                    DiagStatTile("Errors", stats.errorCount.toString(), glass.accentRose, Modifier.weight(1f))
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DiagStatTile("Critical", stats.criticalCount.toString(), glass.accentRose, Modifier.weight(1f))
                    DiagStatTile("Dropped", stats.droppedEvents.toString(), if (stats.droppedEvents > 0) AirAmber else glass.textSecondary, Modifier.weight(1f))
                    DiagStatTile("Recovered", stats.corruptedLinesRecovered.toString(), AirTeal, Modifier.weight(1f))
                }
                HorizontalDivider()
                Text(
                    text = "Separated Byte Counters",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = glass.textSecondary
                )
                Text(
                    text = "Src ${fmtBytes(separatedMetrics.sourceBytesRead)} • Stage ${fmtBytes(separatedMetrics.stagingBytesWritten)} • Net ${fmtBytes(separatedMetrics.networkBytesTransmitted)} • Ack ${fmtBytes(separatedMetrics.remoteBytesAcked)} • Reused ${fmtBytes(separatedMetrics.remoteBytesReused)} • Retx ${fmtBytes(separatedMetrics.duplicateBytesRetransmitted)} • Reread ${fmtBytes(separatedMetrics.sourceRereadBytes)} • Freed ${fmtBytes(separatedMetrics.sandboxBytesDeleted)}",
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
                    color = glass.textPrimary
                )
                if (lastEvent != null) {
                    HorizontalDivider()
                    val ts = remember(lastEvent.timestampMs) {
                        DateFormat.format("yyyy-MM-dd HH:mm:ss", Date(lastEvent.timestampMs)).toString()
                    }
                    Text(
                        text = "Last Event: $ts • ${lastEvent.severity.tag} • ${lastEvent.eventName.ifBlank { lastEvent.subsystem }}",
                        style = MaterialTheme.typography.labelSmall,
                        color = glass.textSecondary
                    )
                    Text(
                        text = lastEvent.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = glass.textPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        // Card 3: Actions
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = glass.surfaceTint.copy(alpha = if (glass.isDark) 0.56f else 0.86f),
            border = BorderStroke(1.dp, glass.borderMid),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = {
                        previewText = "Preparing diagnostic summary..."
                        showExportPreview = true
                        scope.launch {
                            previewText = withContext(Dispatchers.IO) {
                                DiagnosticBundleExporter.buildPreviewSummary(context, prefs).summaryText
                            }
                        }
                    },
                    enabled = !isExporting,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("diag_export_bundle_button")
                ) {
                    if (isExporting) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Filled.FolderZip, contentDescription = null, modifier = Modifier.size(18.dp))
                    }
                    Spacer(Modifier.width(8.dp))
                    Text("Export Diagnostic Bundle (ZIP)")
                }

                OutlinedButton(
                    onClick = onOpenBlackBoxLogs,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("diag_view_recent_events_button")
                ) {
                    Icon(Icons.Filled.Visibility, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("View Recent Events")
                }

                OutlinedButton(
                    onClick = { showClearConfirm = true },
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = glass.accentRose),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("diag_clear_logs_button")
                ) {
                    Icon(Icons.Filled.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Clear Logs")
                }

                if (statusMessage != null) {
                    Text(
                        text = statusMessage!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (statusMessage!!.startsWith("Export failed")) glass.accentRose else AirTeal,
                        modifier = Modifier.testTag("diag_export_status_text")
                    )
                }
            }
        }
    }

    if (showExportPreview) {
        AlertDialog(
            onDismissRequest = { showExportPreview = false },
            title = { Text("Export Diagnostic Bundle") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Review what will be included in the offline ZIP archive. Export is strictly user-initiated.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                    ) {
                        Text(
                            text = previewText,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showExportPreview = false
                        val stamp = DateFormat.format("yyyyMMdd_HHmm", Date()).toString()
                        exportZipLauncher.launch("water_drive_diagnostics_$stamp.zip")
                    },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("diag_export_confirm_button")
                ) {
                    Text("Save ZIP")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showExportPreview = false },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("Clear Diagnostic Logs?") },
            text = {
                Text("This permanently deletes local diagnostic log segments from this device. Active downloads, uploads, and backups are not affected.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        showClearConfirm = false
                        onClearBlackBoxLogs()
                        statusMessage = "Local diagnostic logs cleared."
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = glass.accentRose),
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("diag_clear_confirm_button")
                ) {
                    Text("Clear")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showClearConfirm = false },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun DiagStatTile(
    label: String,
    value: String,
    accent: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier
) {
    val glass = LocalLiquidGlassPalette.current
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = accent.copy(alpha = if (glass.isDark) 0.14f else 0.10f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = glass.textPrimary,
                maxLines = 1
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = glass.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun fmtBytes(bytes: Long): String {
    val b = bytes.coerceAtLeast(0L)
    return when {
        b >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2fGB", b / (1024.0 * 1024.0 * 1024.0))
        b >= 1024L * 1024L -> String.format(Locale.US, "%.1fMB", b / (1024.0 * 1024.0))
        b >= 1024L -> String.format(Locale.US, "%.0fKB", b / 1024.0)
        else -> "${b}B"
    }
}
