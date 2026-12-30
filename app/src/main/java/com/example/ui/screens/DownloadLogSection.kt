package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.diagnostics.DownloadSpeedLogger
import com.example.diagnostics.SpeedLogEntry
import com.example.diagnostics.SpeedRecordSummary
import com.example.ui.components.PillBadge
import com.example.ui.components.SectionHeader
import com.example.ui.components.formatBytes
import com.example.ui.theme.AirAmber
import com.example.ui.theme.AirTeal
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun DownloadSpeedSummaryStrip(
    summary: SpeedRecordSummary,
    onOpenLog: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onOpenLog,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        modifier = modifier
            .fillMaxWidth()
            .testTag("open_speed_log_strip")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f).padding(end = 8.dp)
            ) {
                Icon(Icons.Filled.Speed, contentDescription = null, tint = AirTeal, modifier = Modifier.size(18.dp))
                Column {
                    Text(
                        "Peak ↓ ${SpeedLogEntry.formatSpeed(summary.peakDlBps)}  •  Avg ↓ ${SpeedLogEntry.formatSpeed(summary.avgDlBps)}",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        "Peak ↑ ${SpeedLogEntry.formatSpeed(summary.peakUlBps)}  •  ${summary.sampleCount} recorded",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Text(
                "Speed Log",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
fun DownloadSpeedLogCard(
    entries: List<SpeedLogEntry>,
    summary: SpeedRecordSummary,
    onCopy: () -> Unit,
    onViewAll: () -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionHeader(title = "DOWNLOAD & SPEED RECORD", trailing = "${entries.size} SAMPLES")
        Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SpeedStatBox(
                        label = "Peak DL",
                        value = SpeedLogEntry.formatSpeed(summary.peakDlBps),
                        sub = if (summary.peakDlTorrent.isNotBlank()) summary.peakDlTorrent else "No record yet",
                        accent = AirTeal,
                        isDownload = true,
                        modifier = Modifier.weight(1f)
                    )
                    SpeedStatBox(
                        label = "Peak UL",
                        value = SpeedLogEntry.formatSpeed(summary.peakUlBps),
                        sub = "Avg ↑ ${SpeedLogEntry.formatSpeed(summary.avgUlBps)}",
                        accent = MaterialTheme.colorScheme.primary,
                        isDownload = false,
                        modifier = Modifier.weight(1f)
                    )
                }

                SpeedHistoryCanvas(
                    entries = entries,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(64.dp)
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(onClick = onCopy, modifier = Modifier.testTag("copy_speed_log_button")) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Copy")
                    }
                    OutlinedButton(onClick = onViewAll, modifier = Modifier.testTag("view_speed_log_button")) {
                        Icon(Icons.Filled.Speed, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("View All")
                    }
                    Spacer(Modifier.weight(1f))
                    if (entries.isNotEmpty()) {
                        TextButton(onClick = onClear, modifier = Modifier.testTag("clear_speed_log_button")) {
                            Icon(Icons.Filled.DeleteOutline, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Clear")
                        }
                    }
                }

                if (entries.isEmpty()) {
                    Text(
                        "No download speed samples recorded yet. Samples save automatically every 12 seconds while downloading or uploading.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    entries.take(5).forEach { entry ->
                        SpeedLogRow(entry)
                    }
                }
            }
        }
    }
}

@Composable
private fun SpeedStatBox(
    label: String,
    value: String,
    sub: String,
    accent: androidx.compose.ui.graphics.Color,
    isDownload: Boolean,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        modifier = modifier
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(
                    if (isDownload) Icons.Filled.ArrowDownward else Icons.Filled.ArrowUpward,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(14.dp)
                )
                Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(value, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = accent)
            Text(
                sub,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun SpeedHistoryCanvas(
    entries: List<SpeedLogEntry>,
    modifier: Modifier = Modifier
) {
    val dlColor = AirTeal
    val ulColor = MaterialTheme.colorScheme.primary
    val gridColor = MaterialTheme.colorScheme.outlineVariant

    val chronological = remember(entries) { entries.take(40).reversed() }

    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        drawLine(gridColor, Offset(0f, h * 0.5f), Offset(w, h * 0.5f), strokeWidth = 1.dp.toPx())
        drawLine(gridColor, Offset(0f, h - 1f), Offset(w, h - 1f), strokeWidth = 1.dp.toPx())
        if (chronological.size < 2) return@Canvas

        val maxRate = chronological.maxOf { maxOf(it.dlBps, it.ulBps) }.coerceAtLeast(1024L).toFloat()
        val stepX = w / (chronological.size - 1).coerceAtLeast(1)

        val dlPath = Path()
        val ulPath = Path()
        chronological.forEachIndexed { i, sample ->
            val x = i * stepX
            val dlY = (h - (sample.dlBps / maxRate) * (h - 6.dp.toPx()) - 2.dp.toPx()).coerceIn(2f, h - 2f)
            val ulY = (h - (sample.ulBps / maxRate) * (h - 6.dp.toPx()) - 2.dp.toPx()).coerceIn(2f, h - 2f)
            if (i == 0) {
                dlPath.moveTo(x, dlY)
                ulPath.moveTo(x, ulY)
            } else {
                dlPath.lineTo(x, dlY)
                ulPath.lineTo(x, ulY)
            }
        }
        drawPath(ulPath, ulColor.copy(alpha = 0.7f), style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawPath(dlPath, dlColor, style = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
fun SpeedLogRow(entry: SpeedLogEntry) {
    val timeText = remember(entry.timestampMs) {
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(entry.timestampMs))
    }
    val isPeak = entry.note.startsWith("PEAK")
    val badgeColor = when {
        isPeak -> AirAmber
        entry.note == "COMPLETED" -> AirTeal
        entry.note == "PAUSED" || entry.note == "ERROR" -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.primary
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        timeText,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        entry.torrentName,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (entry.note.isNotBlank()) {
                    PillBadge(entry.note, badgeColor.copy(alpha = 0.16f), badgeColor)
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "↓ ${SpeedLogEntry.formatSpeed(entry.dlBps)}  •  ↑ ${SpeedLogEntry.formatSpeed(entry.ulBps)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = AirTeal,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    buildString {
                        append("S:${entry.seeds} P:${entry.peers}")
                        if (entry.totalBytes > 0L) {
                            append(" • ")
                            append(formatBytes(entry.downloadedBytes))
                        }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
fun FullDownloadLogDialog(
    entries: List<SpeedLogEntry>,
    summary: SpeedRecordSummary,
    onDismiss: () -> Unit,
    onCopy: () -> Unit,
    onClearEntries: () -> Unit,
    onResetAll: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Filled.Speed, contentDescription = null, tint = AirTeal)
                Text("Download Speed Log")
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SpeedStatBox(
                        label = "Peak DL",
                        value = SpeedLogEntry.formatSpeed(summary.peakDlBps),
                        sub = "Avg ↓ ${SpeedLogEntry.formatSpeed(summary.avgDlBps)}",
                        accent = AirTeal,
                        isDownload = true,
                        modifier = Modifier.weight(1f)
                    )
                    SpeedStatBox(
                        label = "Peak UL",
                        value = SpeedLogEntry.formatSpeed(summary.peakUlBps),
                        sub = "Avg ↑ ${SpeedLogEntry.formatSpeed(summary.avgUlBps)}",
                        accent = MaterialTheme.colorScheme.primary,
                        isDownload = false,
                        modifier = Modifier.weight(1f)
                    )
                }
                SpeedHistoryCanvas(
                    entries = entries,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(60.dp)
                )
                if (entries.isEmpty()) {
                    Text(
                        "No download speed samples recorded yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 300.dp),
                        contentPadding = PaddingValues(vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(entries, key = { it.id }) { entry ->
                            SpeedLogRow(entry)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onCopy, modifier = Modifier.testTag("dialog_copy_speed_log_button")) {
                Text("Copy All")
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (entries.isNotEmpty()) {
                    TextButton(onClick = onClearEntries) { Text("Clear") }
                } else if (summary.peakDlBps > 0L || summary.peakUlBps > 0L) {
                    TextButton(onClick = onResetAll) { Text("Reset Peaks") }
                }
                TextButton(onClick = onDismiss) { Text("Close") }
            }
        }
    )
}

fun copySpeedLogToClipboard(context: Context) {
    val text = DownloadSpeedLogger.formatForExport()
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("Water Drive Live Speed Log", text))
    Toast.makeText(context, "Download speed log copied", Toast.LENGTH_SHORT).show()
}
