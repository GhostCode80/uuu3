package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.AirMountApp
import com.example.diagnostics.AppEvent
import com.example.diagnostics.AppEventLogger
import com.example.diagnostics.DeviceProfile
import com.example.diagnostics.DeviceTier
import com.example.diagnostics.EventCategory
import com.example.diagnostics.EventLevel
import com.example.ui.components.PillBadge
import com.example.ui.components.SectionHeader
import com.example.ui.components.formatBytes
import com.example.ui.theme.AirAmber
import com.example.ui.theme.AirTeal
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class EventFilter(val label: String) {
    ALL("All"),
    ERRORS("Errors"),
    MEMORY("Memory"),
    STORAGE("Storage"),
    TORRENT("Torrent"),
    CLOUD("Cloud");

    fun matches(event: AppEvent): Boolean = when (this) {
        ALL -> true
        ERRORS -> event.level != EventLevel.INFO || event.category == EventCategory.CRASH || event.category == EventCategory.EXIT
        MEMORY -> event.category == EventCategory.MEMORY || event.category == EventCategory.EXIT
        STORAGE -> event.category == EventCategory.STORAGE || event.category == EventCategory.SANDBOX_PRESSURE || event.category == EventCategory.SANDBOX_STORAGE || event.category == EventCategory.SAFE_DELETE
        TORRENT -> event.category == EventCategory.TORRENT || event.category == EventCategory.ADAPTIVE_SCHEDULER || event.category == EventCategory.FILE_SELECTION || event.category == EventCategory.TRADITIONAL_ENGINE || event.category == EventCategory.SEQUENTIAL_ENGINE || event.category == EventCategory.FILE_COMPLETION
        CLOUD -> event.category == EventCategory.CLOUD || event.category == EventCategory.UPLOAD_SCHEDULER || event.category == EventCategory.REMOTE_VERIFY
    }
}

@Composable
fun DeviceHealthCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val profile = remember(context) {
        (context.applicationContext as? AirMountApp)?.deviceProfile ?: DeviceProfile.detect(context)
    }
    var liveStats by remember { mutableStateOf(DeviceProfile.readLiveStats(context)) }

    val tierColor = when (profile.tier) {
        DeviceTier.ULTRA_LIGHT -> AirAmber
        DeviceTier.BALANCED -> MaterialTheme.colorScheme.primary
        DeviceTier.STANDARD -> AirTeal
    }

    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, tierColor.copy(alpha = 0.35f)),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = tierColor.copy(alpha = 0.14f),
                    modifier = Modifier.size(44.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.Memory, contentDescription = null, tint = tierColor)
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            "${profile.manufacturer} ${profile.model}".trim(),
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        PillBadge(profile.tier.label, tierColor.copy(alpha = 0.16f), tierColor)
                    }
                    Text(
                        "${profile.cpuCores} cores • ${profile.totalRamGbText} RAM • Android API ${profile.sdkInt}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(
                    onClick = { liveStats = DeviceProfile.readLiveStats(context) },
                    modifier = Modifier.testTag("refresh_device_stats_button")
                ) {
                    Icon(Icons.Filled.Refresh, contentDescription = "Refresh device stats", modifier = Modifier.size(20.dp))
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                    modifier = Modifier.weight(1f)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            Icons.Filled.Memory,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = if (liveStats.isLowMemory || liveStats.availRamBytes < profile.lowRamTrimBytes) {
                                MaterialTheme.colorScheme.error
                            } else {
                                AirTeal
                            }
                        )
                        Column {
                            Text("Free RAM", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(
                                "${liveStats.availRamBytes / (1024L * 1024L)} MB",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                    modifier = Modifier.weight(1f)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            Icons.Filled.Storage,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = if (liveStats.freeStorageBytes < profile.lowDiskResumeBytes) AirAmber else AirTeal
                        )
                        Column {
                            Text("Free Storage", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(
                                formatBytes(liveStats.freeStorageBytes),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }

            Text(
                text = "Engine limits: ${profile.aioThreads} I/O thread • ${profile.connectionsLimit} max peers • ${profile.activeDownloads} active torrent • ${profile.maxConcurrentUploads} upload • SRTF max ${profile.srtfWindowCap} files • ${profile.pollIntervalMs / 1000}s poll",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (profile.isAggressiveOem) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = AirAmber.copy(alpha = 0.12f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Icon(
                            Icons.Filled.WarningAmber,
                            contentDescription = null,
                            tint = AirAmber,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = if (profile.isTecnoFamily) {
                                "TECNO HiOS tip: Open Phone Master & Android Battery settings, allow Water Drive Live to run Unrestricted, and turn off App Freeze / Power Marathon for it so background downloads stay alive."
                            } else {
                                "Background tip: Set Water Drive Live battery usage to Unrestricted / Don't optimize so Android does not close active downloads."
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun EventLogHeaderRow(
    eventCount: Int,
    onCopyAll: () -> Unit,
    onViewAll: () -> Unit,
    onClear: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            SectionHeader(title = "APP EVENT LOG", trailing = "$eventCount", modifier = Modifier.weight(1f))
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(
                onClick = onCopyAll,
                modifier = Modifier.testTag("copy_event_log_button")
            ) {
                Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Copy")
            }
            OutlinedButton(
                onClick = onViewAll,
                modifier = Modifier.testTag("view_all_event_log_button")
            ) {
                Icon(Icons.Filled.BugReport, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("View All")
            }
            Spacer(Modifier.weight(1f))
            if (eventCount > 0) {
                TextButton(
                    onClick = onClear,
                    modifier = Modifier.testTag("clear_event_log_button")
                ) {
                    Icon(Icons.Filled.DeleteOutline, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Clear")
                }
            }
        }
    }
}

@Composable
fun EventFilterBar(
    selectedIndex: Int,
    onSelect: (Int) -> Unit
) {
    val filters = EventFilter.entries
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        filters.forEachIndexed { idx, filter ->
            FilterChip(
                selected = selectedIndex == idx,
                onClick = { onSelect(idx) },
                label = { Text(filter.label) },
                modifier = Modifier.testTag("event_filter_${filter.name.lowercase()}")
            )
        }
    }
}

fun filterAppEvents(events: List<AppEvent>, filterIndex: Int): List<AppEvent> {
    val filter = EventFilter.entries.getOrElse(filterIndex) { EventFilter.ALL }
    return events.filter { filter.matches(it) }
}

@Composable
fun AppEventRow(event: AppEvent) {
    val accent = when (event.level) {
        EventLevel.ERROR -> MaterialTheme.colorScheme.error
        EventLevel.WARN -> AirAmber
        EventLevel.INFO -> AirTeal
    }
    val icon = when (event.level) {
        EventLevel.ERROR -> Icons.Filled.ErrorOutline
        EventLevel.WARN -> Icons.Filled.WarningAmber
        EventLevel.INFO -> Icons.Filled.Info
    }
    val timeText = remember(event.timestampMs) {
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(event.timestampMs))
    }

    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                icon,
                contentDescription = event.level.tag,
                tint = accent,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(18.dp)
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    PillBadge(event.category.label.uppercase(Locale.US), accent.copy(alpha = 0.14f), accent)
                    Text(
                        timeText,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    event.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
fun FullEventLogDialog(
    events: List<AppEvent>,
    onDismiss: () -> Unit,
    onCopyAll: () -> Unit,
    onClear: () -> Unit
) {
    var filterIdx by remember { mutableStateOf(0) }
    val filtered = remember(events, filterIdx) { filterAppEvents(events, filterIdx) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(Icons.Filled.BugReport, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Text("Event Log (${filtered.size})")
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                EventFilterBar(selectedIndex = filterIdx, onSelect = { filterIdx = it })
                if (filtered.isEmpty()) {
                    Text(
                        "No events recorded for this filter yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 12.dp)
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 360.dp),
                        contentPadding = PaddingValues(vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(filtered, key = { it.id }) { event ->
                            AppEventRow(event)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onCopyAll, modifier = Modifier.testTag("dialog_copy_events_button")) {
                Text("Copy All")
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (events.isNotEmpty()) {
                    TextButton(onClick = onClear) { Text("Clear") }
                }
                TextButton(onClick = onDismiss) { Text("Close") }
            }
        }
    )
}

fun copyEventLogToClipboard(context: Context) {
    val profile = (context.applicationContext as? AirMountApp)?.deviceProfile ?: DeviceProfile.detect(context)
    val text = AppEventLogger.formatAllForExport(profile.summaryLine())
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("Water Drive Live Event Log", text))
    Toast.makeText(context, "Event log copied", Toast.LENGTH_SHORT).show()
}
