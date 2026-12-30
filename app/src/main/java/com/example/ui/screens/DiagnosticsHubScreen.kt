package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.AppPreferences
import com.example.data.ConnectionLogEntity
import com.example.diagnostics.AppEventLogger
import com.example.diagnostics.BlackBoxEvent
import com.example.diagnostics.DiagnosticsReport
import com.example.diagnostics.DownloadSpeedLogger
import com.example.ui.components.GlassIconSquircle
import com.example.ui.components.HelpTopic
import com.example.ui.components.InfoIconButton
import com.example.ui.components.LiquidGlassCard
import com.example.ui.components.PillBadge
import com.example.ui.components.SectionHeader
import com.example.ui.components.formatRelativeDate
import com.example.ui.theme.AirAmber
import com.example.ui.theme.AirTeal
import com.example.ui.theme.LocalLiquidGlassPalette

enum class DiagnosticsSection(val label: String) {
    BLACK_BOX("Black-Box"),
    PERFORMANCE("Events & Speed"),
    CONNECTIONS("Connections")
}

/**
 * Dedicated Diagnostics tab hosting Black-Box logs, live system telemetry, recovery events,
 * download speed logs, and connection logs outside of Settings.
 */
@Composable
fun DiagnosticsHubScreen(
    prefs: AppPreferences,
    blackBoxEvents: List<BlackBoxEvent>,
    report: DiagnosticsReport?,
    isAnalyzing: Boolean,
    logsFolderBytes: Long,
    connectionLogs: List<ConnectionLogEntity>,
    onRunAnalysis: () -> Unit,
    onExportReport: () -> Unit,
    onClearBlackBoxLogs: () -> Unit,
    onClearConnectionLogs: () -> Unit,
    onOpenNotifications: () -> Unit,
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val glass = LocalLiquidGlassPalette.current
    val context = LocalContext.current
    if (onBack != null) {
        BackHandler(onBack = onBack)
    }
    var selectedSection by remember { mutableStateOf(DiagnosticsSection.BLACK_BOX) }

    val appEvents by AppEventLogger.events.collectAsStateWithLifecycle()
    val speedLogEntries by DownloadSpeedLogger.entries.collectAsStateWithLifecycle()
    val speedSummary by DownloadSpeedLogger.summary.collectAsStateWithLifecycle()
    var eventFilterIndex by remember { mutableIntStateOf(0) }
    var showAllEventsDialog by remember { mutableStateOf(false) }
    var showAllSpeedLogsDialog by remember { mutableStateOf(false) }

    val filteredAppEvents = remember(appEvents, eventFilterIndex) {
        filterAppEvents(appEvents, eventFilterIndex)
    }

    if (showAllEventsDialog) {
        FullEventLogDialog(
            events = appEvents,
            onDismiss = { showAllEventsDialog = false },
            onCopyAll = { copyEventLogToClipboard(context) },
            onClear = { AppEventLogger.clear() }
        )
    }

    if (showAllSpeedLogsDialog) {
        FullDownloadLogDialog(
            entries = speedLogEntries,
            summary = speedSummary,
            onDismiss = { showAllSpeedLogsDialog = false },
            onCopy = { copySpeedLogToClipboard(context) },
            onClearEntries = { DownloadSpeedLogger.clearEntries() },
            onResetAll = { DownloadSpeedLogger.resetAllRecords() }
        )
    }

    Column(
        modifier = modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 720.dp)
                .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    if (onBack != null) {
                        IconButton(
                            onClick = onBack,
                            modifier = Modifier.testTag("diagnostics_back_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Back to Settings",
                                tint = glass.textPrimary
                            )
                        }
                    } else {
                        GlassIconSquircle(Icons.Filled.Terminal, glass.accentViolet, size = 42.dp, iconSize = 20.dp)
                    }
                    Column {
                        Text(
                            text = "Diagnostics",
                            style = MaterialTheme.typography.headlineSmall,
                            color = glass.textPrimary,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "${blackBoxEvents.size} black-box • ${appEvents.size} events • ${connectionLogs.size} conn",
                            style = MaterialTheme.typography.bodySmall,
                            color = glass.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                IconButton(
                    onClick = onOpenNotifications,
                    modifier = Modifier.testTag("diagnostics_notifications_button")
                ) {
                    if (prefs.bootRecoveryNeedsUserTap) {
                        BadgedBox(badge = { Badge(containerColor = AirAmber) }) {
                            Icon(Icons.Filled.Notifications, contentDescription = "Notifications", tint = glass.textPrimary)
                        }
                    } else {
                        Icon(Icons.Filled.Notifications, contentDescription = "Notifications", tint = glass.textPrimary)
                    }
                }
            }

            // Segmented switcher
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(glass.subtleFill)
                    .border(1.dp, glass.borderBottom, RoundedCornerShape(16.dp))
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                DiagnosticsSection.entries.forEach { section ->
                    val selected = section == selectedSection
                    val accent = when (section) {
                        DiagnosticsSection.BLACK_BOX -> glass.accentCyan
                        DiagnosticsSection.PERFORMANCE -> glass.accentViolet
                        DiagnosticsSection.CONNECTIONS -> glass.accentEmerald
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .minimumInteractiveComponentSize()
                            .clip(RoundedCornerShape(12.dp))
                            .background(
                                if (selected) accent.copy(alpha = if (glass.isDark) 0.22f else 0.14f)
                                else Color.Transparent
                            )
                            .border(
                                width = if (selected) 1.dp else 0.dp,
                                color = if (selected) accent.copy(alpha = 0.55f) else Color.Transparent,
                                shape = RoundedCornerShape(12.dp)
                            )
                            .clickable { selectedSection = section }
                            .padding(horizontal = 6.dp, vertical = 8.dp)
                            .testTag("diagnostics_segment_${section.name.lowercase()}"),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = section.label,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (selected) accent else glass.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (selectedSection) {
                DiagnosticsSection.BLACK_BOX -> BlackBoxLogScreen(
                    events = blackBoxEvents,
                    report = report,
                    isAnalyzing = isAnalyzing,
                    logsFolderBytes = logsFolderBytes,
                    onBack = {},
                    onRunAnalysis = onRunAnalysis,
                    onExportReport = onExportReport,
                    onClearLogs = onClearBlackBoxLogs,
                    embedded = true,
                    modifier = Modifier.fillMaxSize()
                )
                DiagnosticsSection.PERFORMANCE -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxSize()
                                .widthIn(max = 720.dp),
                            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 112.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            item { DeviceHealthCard() }

                            if (prefs.bootRecoveryStatus.isNotBlank()) {
                                item {
                                    LiquidGlassCard(
                                        accentGlow = if (prefs.bootRecoveryNeedsUserTap) AirAmber else glass.accentCyan,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(14.dp),
                                            verticalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    text = "Last Boot Recovery Event",
                                                    style = MaterialTheme.typography.titleSmall,
                                                    color = glass.textPrimary
                                                )
                                                PillBadge(
                                                    text = if (prefs.bootRecoveryNeedsUserTap) "TAP NEEDED" else "OK",
                                                    containerColor = (if (prefs.bootRecoveryNeedsUserTap) AirAmber else AirTeal).copy(alpha = 0.16f),
                                                    contentColor = if (prefs.bootRecoveryNeedsUserTap) AirAmber else AirTeal
                                                )
                                            }
                                            Text(
                                                text = prefs.bootRecoveryStatus,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = glass.textSecondary,
                                                fontFamily = FontFamily.Monospace
                                            )
                                        }
                                    }
                                }
                            }

                            item {
                                DownloadSpeedLogCard(
                                    entries = speedLogEntries,
                                    summary = speedSummary,
                                    onCopy = { copySpeedLogToClipboard(context) },
                                    onViewAll = { showAllSpeedLogsDialog = true },
                                    onClear = { DownloadSpeedLogger.clearEntries() }
                                )
                            }

                            item {
                                EventLogHeaderRow(
                                    eventCount = appEvents.size,
                                    onCopyAll = { copyEventLogToClipboard(context) },
                                    onViewAll = { showAllEventsDialog = true },
                                    onClear = { AppEventLogger.clear() }
                                )
                            }
                            item {
                                EventFilterBar(
                                    selectedIndex = eventFilterIndex,
                                    onSelect = { eventFilterIndex = it }
                                )
                            }
                            if (filteredAppEvents.isEmpty()) {
                                item {
                                    Text(
                                        text = "No matching events recorded yet.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = glass.textSecondary,
                                        modifier = Modifier.padding(horizontal = 4.dp)
                                    )
                                }
                            } else {
                                items(filteredAppEvents.take(25), key = { "diag_ev_${it.id}" }) { event ->
                                    AppEventRow(event)
                                }
                            }
                        }
                    }
                }
                DiagnosticsSection.CONNECTIONS -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxSize()
                                .widthIn(max = 720.dp),
                            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 112.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            item {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    SectionHeader(title = "CONNECTION LOGS", modifier = Modifier.weight(1f))
                                    InfoIconButton(topic = HelpTopic.CONNECTION_LOGS)
                                    if (connectionLogs.isNotEmpty()) {
                                        TextButton(onClick = onClearConnectionLogs) { Text("Clear") }
                                    }
                                }
                            }
                            if (connectionLogs.isEmpty()) {
                                item {
                                    LiquidGlassCard(modifier = Modifier.fillMaxWidth()) {
                                        Text(
                                            text = "No connection events recorded yet.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = glass.textSecondary,
                                            modifier = Modifier.padding(16.dp)
                                        )
                                    }
                                }
                            } else {
                                items(connectionLogs.take(40), key = { "conn_${it.id}" }) { log ->
                                    Card(
                                        shape = RoundedCornerShape(14.dp),
                                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 12.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            Icon(
                                                if (log.success) Icons.Filled.CheckCircle else Icons.Filled.ErrorOutline,
                                                contentDescription = null,
                                                tint = if (log.success) AirTeal else MaterialTheme.colorScheme.error,
                                                modifier = Modifier.size(18.dp)
                                            )
                                            Column(modifier = Modifier.weight(1f)) {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                                ) {
                                                    Text(
                                                        log.driveName,
                                                        style = MaterialTheme.typography.titleSmall,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                    PillBadge(
                                                        log.protocol,
                                                        MaterialTheme.colorScheme.surfaceVariant,
                                                        MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                                Text(
                                                    "${log.message} • ${formatRelativeDate(log.timestampMs)}",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                            if (log.latencyMs > 0L) {
                                                Text(
                                                    "${log.latencyMs}ms",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.primary,
                                                    fontWeight = FontWeight.SemiBold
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
    }
}
