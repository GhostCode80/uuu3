package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Analytics
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.collectAsState
import com.example.diagnostics.BaselineSnapshot
import com.example.diagnostics.BlackBoxCategory
import com.example.diagnostics.BlackBoxEvent
import com.example.diagnostics.BlackBoxLevel
import com.example.diagnostics.BlackBoxLogger
import com.example.diagnostics.DataFlowSnapshot
import com.example.diagnostics.DiagnosticInsight
import com.example.diagnostics.DiagnosticsReport
import com.example.diagnostics.InsightSeverity
import com.example.diagnostics.InterruptionCategory
import com.example.diagnostics.InterruptionRecord
import com.example.ui.components.AmbientMeshBackground
import com.example.ui.components.GlassBadge
import com.example.ui.components.GlassIconSquircle
import com.example.ui.components.LiquidGlassCard
import com.example.ui.theme.GlassAmber
import com.example.ui.theme.GlassCyan
import com.example.ui.theme.GlassEmerald
import com.example.ui.theme.GlassMagenta
import com.example.ui.theme.GlassRose
import com.example.ui.theme.GlassTextPrimary
import com.example.ui.theme.GlassTextSecondary
import com.example.ui.theme.GlassViolet
import java.util.Locale

private enum class LogFilterPill(val label: String) {
    ALL("ALL"),
    FLOW("LIVE FLOW"),
    ERRORS("ERRORS & CRASHES"),
    SPEED("SPEED"),
    TORRENT("TORRENT"),
    CLOUD("CLOUD"),
    FILES("FILES"),
    SYSTEM("SYSTEM"),
    INSIGHTS("INSIGHTS")
}

private enum class SeverityFilter(val label: String) {
    ALL("All Sev"),
    INFO("INFO+"),
    WARN("WARN+"),
    ERR("ERR/CRIT")
}

private enum class TimeRangeFilter(val label: String, val windowMs: Long) {
    ALL("All", 0L),
    M15("15m", 15L * 60_000L),
    H1("1h", 60L * 60_000L),
    H6("6h", 6L * 60L * 60_000L),
    H24("24h", 24L * 60L * 60_000L)
}

@Composable
fun BlackBoxLogScreen(
    events: List<BlackBoxEvent>,
    report: DiagnosticsReport?,
    isAnalyzing: Boolean,
    logsFolderBytes: Long,
    onBack: () -> Unit,
    onRunAnalysis: () -> Unit,
    onExportReport: () -> Unit,
    onClearLogs: () -> Unit,
    modifier: Modifier = Modifier
) {
    BackHandler(onBack = onBack)

    var selectedPill by remember { mutableStateOf(LogFilterPill.ALL) }
    var severityFilter by remember { mutableStateOf(SeverityFilter.ALL) }
    var timeRange by remember { mutableStateOf(TimeRangeFilter.ALL) }
    var retentionMb by remember { mutableStateOf((BlackBoxLogger.maxLogsDirBytes / (1024L * 1024L)).toInt().coerceIn(5, 50)) }
    var searchQuery by remember { mutableStateOf("") }
    var autoScroll by remember { mutableStateOf(true) }
    val listState = rememberLazyListState()

    val liveFlow by BlackBoxLogger.liveDataFlow.collectAsState()
    val interruptions by BlackBoxLogger.interruptions.collectAsState()
    val baseline by BlackBoxLogger.baseline.collectAsState()

    val filteredEvents = remember(events, selectedPill, severityFilter, timeRange, searchQuery) {
        val q = searchQuery.trim().lowercase(Locale.US)
        val cutoff = if (timeRange.windowMs > 0L) System.currentTimeMillis() - timeRange.windowMs else 0L
        events.filter { ev ->
            val timeOk = cutoff == 0L || ev.timestampMs >= cutoff
            val sevOk = when (severityFilter) {
                SeverityFilter.ALL -> true
                SeverityFilter.INFO -> ev.level != BlackBoxLevel.DEBUG
                SeverityFilter.WARN -> ev.level == BlackBoxLevel.WARN || ev.level == BlackBoxLevel.ERROR || ev.level == BlackBoxLevel.CRASH
                SeverityFilter.ERR -> ev.level == BlackBoxLevel.ERROR || ev.level == BlackBoxLevel.CRASH
            }
            val catOk = when (selectedPill) {
                LogFilterPill.ALL -> true
                LogFilterPill.FLOW -> false
                LogFilterPill.ERRORS -> ev.level == BlackBoxLevel.ERROR || ev.level == BlackBoxLevel.CRASH || ev.category == BlackBoxCategory.UI_ERROR || ev.category == BlackBoxCategory.CRASH
                LogFilterPill.SPEED -> ev.category == BlackBoxCategory.SPEED_LOG
                LogFilterPill.TORRENT -> ev.category == BlackBoxCategory.TORRENT_STATE
                LogFilterPill.CLOUD -> ev.category == BlackBoxCategory.CLOUD_API
                LogFilterPill.FILES -> ev.category == BlackBoxCategory.FILE_OP
                LogFilterPill.SYSTEM -> ev.category == BlackBoxCategory.SYSTEM
                LogFilterPill.INSIGHTS -> false
            }
            val queryOk = q.isEmpty() ||
                ev.message.lowercase(Locale.US).contains(q) ||
                ev.category.tag.lowercase(Locale.US).contains(q) ||
                ev.subsystem.lowercase(Locale.US).contains(q) ||
                ev.operationId.lowercase(Locale.US).contains(q) ||
                ev.jobId.lowercase(Locale.US).contains(q) ||
                ev.fileId.lowercase(Locale.US).contains(q)
            timeOk && sevOk && catOk && queryOk
        }
    }

    LaunchedEffect(filteredEvents.firstOrNull()?.id, autoScroll, selectedPill) {
        if (autoScroll && selectedPill != LogFilterPill.INSIGHTS && selectedPill != LogFilterPill.FLOW && filteredEvents.isNotEmpty()) {
            runCatching { listState.animateScrollToItem(0) }
        }
    }

    LaunchedEffect(selectedPill) {
        if (selectedPill == LogFilterPill.INSIGHTS && report == null && !isAnalyzing) {
            onRunAnalysis()
        }
    }

    val usedMb = remember(logsFolderBytes, retentionMb) {
        String.format(Locale.US, "%.2f MB / %d MB", logsFolderBytes / (1024.0 * 1024.0), retentionMb)
    }

    AmbientMeshBackground(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.statusBars)
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            // Top bar
            LiquidGlassCard(cornerRadius = 20.dp, tintAlpha = 0.68f) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("blackbox_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back",
                            tint = GlassTextPrimary
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Event Log & Diagnostics",
                            color = GlassTextPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "Black-Box Disk Log • $usedMb",
                            color = GlassTextSecondary,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(
                        onClick = onClearLogs,
                        modifier = Modifier.testTag("blackbox_clear_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.DeleteSweep,
                            contentDescription = "Clear logs",
                            tint = GlassRose
                        )
                    }
                    IconButton(
                        onClick = onExportReport,
                        modifier = Modifier.testTag("blackbox_export_icon_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Share,
                            contentDescription = "Export full diagnostic report",
                            tint = GlassCyan
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // Primary Export Full Diagnostic Report CTA
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = onExportReport,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = GlassCyan.copy(alpha = 0.24f),
                        contentColor = GlassTextPrimary
                    ),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .border(1.dp, GlassCyan.copy(alpha = 0.55f), RoundedCornerShape(14.dp))
                        .testTag("export_full_diagnostic_report_button")
                ) {
                    Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(16.dp), tint = GlassCyan)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "Export Full Diagnostic Report",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Button(
                    onClick = {
                        selectedPill = LogFilterPill.INSIGHTS
                        onRunAnalysis()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = GlassViolet.copy(alpha = 0.24f),
                        contentColor = GlassTextPrimary
                    ),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .height(48.dp)
                        .border(1.dp, GlassViolet.copy(alpha = 0.55f), RoundedCornerShape(14.dp))
                        .testTag("run_diagnostics_analyzer_button")
                ) {
                    if (isAnalyzing) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = GlassViolet)
                    } else {
                        Icon(Icons.Filled.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp), tint = GlassViolet)
                    }
                    Spacer(Modifier.width(6.dp))
                    Text("Analyze", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }

            Spacer(Modifier.height(10.dp))

            // Horizontal filter pills
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                LogFilterPill.entries.forEach { pill ->
                    val selected = pill == selectedPill
                    val accent = when (pill) {
                        LogFilterPill.FLOW -> GlassEmerald
                        LogFilterPill.ERRORS -> GlassRose
                        LogFilterPill.SPEED -> GlassCyan
                        LogFilterPill.TORRENT -> GlassCyan
                        LogFilterPill.CLOUD -> GlassViolet
                        LogFilterPill.FILES -> GlassEmerald
                        LogFilterPill.SYSTEM -> GlassAmber
                        LogFilterPill.INSIGHTS -> GlassMagenta
                        LogFilterPill.ALL -> GlassTextPrimary
                    }
                    val shape = RoundedCornerShape(50)
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .clip(shape)
                            .background(if (selected) accent.copy(alpha = 0.24f) else Color.White.copy(alpha = 0.06f), shape)
                            .border(
                                1.dp,
                                if (selected) accent.copy(alpha = 0.72f) else Color.White.copy(alpha = 0.14f),
                                shape
                            )
                            .clickable { selectedPill = pill }
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                            .testTag("log_filter_${pill.name.lowercase(Locale.US)}"),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = pill.label,
                            color = if (selected) accent else GlassTextSecondary,
                            fontSize = 11.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            maxLines = 1
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            if (selectedPill == LogFilterPill.FLOW) {
                LiveDataFlowContent(
                    flow = liveFlow,
                    interruptions = interruptions,
                    baseline = baseline,
                    retentionMb = retentionMb,
                    onSaveBaseline = { BlackBoxLogger.saveBaselineSnapshot() },
                    onRetentionChange = { mb ->
                        retentionMb = mb
                        BlackBoxLogger.setRetentionLimitMb(mb)
                    }
                )
            } else if (selectedPill == LogFilterPill.INSIGHTS) {
                InsightsContent(
                    report = report,
                    isAnalyzing = isAnalyzing,
                    onRunAnalysis = onRunAnalysis
                )
            } else {
                // Search bar + auto-scroll toggle
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = { Text("Search op_id, file, subsystem, errno...", color = GlassTextSecondary, fontSize = 12.sp) },
                        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null, tint = GlassTextSecondary, modifier = Modifier.size(18.dp)) },
                        trailingIcon = {
                            if (searchQuery.isNotEmpty()) {
                                IconButton(onClick = { searchQuery = "" }) {
                                    Icon(Icons.Filled.Clear, contentDescription = "Clear search", tint = GlassTextSecondary, modifier = Modifier.size(18.dp))
                                }
                            }
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = GlassCyan.copy(alpha = 0.7f),
                            unfocusedBorderColor = Color.White.copy(alpha = 0.16f),
                            focusedTextColor = GlassTextPrimary,
                            unfocusedTextColor = GlassTextPrimary,
                            focusedContainerColor = Color(0x88131722),
                            unfocusedContainerColor = Color(0x66131722)
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("blackbox_search_input")
                    )
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Live", color = GlassTextSecondary, fontSize = 10.sp)
                        Switch(
                            checked = autoScroll,
                            onCheckedChange = { autoScroll = it },
                            modifier = Modifier.testTag("blackbox_autoscroll_switch")
                        )
                    }
                }

                Spacer(Modifier.height(6.dp))

                // Severity + Time-range compact filter strip
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SeverityFilter.entries.forEach { sf ->
                        val active = sf == severityFilter
                        val shape = RoundedCornerShape(50)
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(shape)
                                .background(if (active) GlassAmber.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.05f), shape)
                                .border(0.8.dp, if (active) GlassAmber.copy(alpha = 0.65f) else Color.White.copy(alpha = 0.12f), shape)
                                .clickable { severityFilter = sf }
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(sf.label, color = if (active) GlassAmber else GlassTextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                    TimeRangeFilter.entries.forEach { tr ->
                        val active = tr == timeRange
                        val shape = RoundedCornerShape(50)
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(shape)
                                .background(if (active) GlassCyan.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.05f), shape)
                                .border(0.8.dp, if (active) GlassCyan.copy(alpha = 0.65f) else Color.White.copy(alpha = 0.12f), shape)
                                .clickable { timeRange = tr }
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(tr.label, color = if (active) GlassCyan else GlassTextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))

                // Terminal card
                LiquidGlassCard(
                    cornerRadius = 18.dp,
                    tintAlpha = 0.76f,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    if (filteredEvents.isEmpty()) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Icon(Icons.Filled.Terminal, contentDescription = null, tint = GlassTextSecondary, modifier = Modifier.size(34.dp))
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = "No matching events yet",
                                color = GlassTextPrimary,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 14.sp
                            )
                            Text(
                                text = "All crashes, speed samples, TeraBox API calls, and file ops record to /Torrents/.logs/ automatically.",
                                color = GlassTextSecondary,
                                fontSize = 12.sp
                            )
                        }
                    } else {
                        LazyColumn(
                            state = listState,
                            contentPadding = PaddingValues(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            items(filteredEvents, key = { it.id }) { ev ->
                                TerminalLogRow(ev)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TerminalLogRow(ev: BlackBoxEvent) {
    val color = when {
        ev.level == BlackBoxLevel.CRASH || ev.level == BlackBoxLevel.ERROR -> GlassRose
        ev.level == BlackBoxLevel.WARN -> GlassAmber
        ev.category == BlackBoxCategory.SPEED_LOG || ev.category == BlackBoxCategory.TORRENT_STATE -> GlassCyan
        ev.category == BlackBoxCategory.CLOUD_API -> GlassViolet
        ev.category == BlackBoxCategory.FILE_OP -> GlassEmerald
        else -> GlassTextPrimary
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(color.copy(alpha = 0.08f))
            .border(0.6.dp, color.copy(alpha = 0.24f), RoundedCornerShape(10.dp))
            .padding(horizontal = 9.dp, vertical = 6.dp)
    ) {
        Text(
            text = ev.formatTerminalLine(),
            color = color,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
            lineHeight = 14.sp
        )
    }
}

@Composable
private fun InsightsContent(
    report: DiagnosticsReport?,
    isAnalyzing: Boolean,
    onRunAnalysis: () -> Unit
) {
    LazyColumn(
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = PaddingValues(bottom = 20.dp),
        modifier = Modifier.fillMaxSize()
    ) {
        item {
            LiquidGlassCard(cornerRadius = 18.dp, accentGlow = GlassViolet) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            GlassIconSquircle(Icons.Filled.Analytics, GlassViolet)
                            Column {
                                Text("System Efficiency Advisor", color = GlassTextPrimary, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                Text(
                                    text = if (report == null) "Tap Analyze to scan disk JSONL logs"
                                    else "${report.totalEventsScanned} events scanned • ${report.errorCount} errors • ${report.crashCount} crashes",
                                    color = GlassTextSecondary,
                                    fontSize = 11.sp
                                )
                            }
                        }
                        IconButton(
                            onClick = onRunAnalysis,
                            modifier = Modifier.testTag("insights_refresh_button")
                        ) {
                            Icon(Icons.Filled.Refresh, contentDescription = "Re-run diagnostics", tint = GlassCyan)
                        }
                    }

                    if (isAnalyzing) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = GlassCyan)
                            Text("Streaming session JSONL logs on IO thread...", color = GlassTextSecondary, fontSize = 12.sp)
                        }
                    }

                    if (report != null) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            MetricChip(
                                label = "DL Avg / Peak",
                                value = "${report.avgDownloadBps / 1024} / ${report.peakDownloadBps / 1024} KB/s",
                                accent = GlassCyan,
                                modifier = Modifier.weight(1f)
                            )
                            MetricChip(
                                label = "UL Avg / Peak",
                                value = "${report.avgUploadBps / 1024} / ${report.peakUploadBps / 1024} KB/s",
                                accent = GlassViolet,
                                modifier = Modifier.weight(1f)
                            )
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            MetricChip(
                                label = "Overhead / Idle",
                                value = "${String.format(Locale.US, "%.1f", report.overheadRatioPercent)}% • ${report.idleMinutes}m",
                                accent = GlassEmerald,
                                modifier = Modifier.weight(1f)
                            )
                            MetricChip(
                                label = "Stalls / 31355",
                                value = "${report.stallWatchdogTriggers} • ${report.errno31355Count}",
                                accent = if (report.errno31355Count > 0 || report.stallWatchdogTriggers >= 3) GlassAmber else GlassEmerald,
                                modifier = Modifier.weight(1f)
                            )
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            MetricChip(
                                label = "Min Free RAM",
                                value = if (report.minFreeRamMb > 0) "${report.minFreeRamMb} MB" else "Pending",
                                accent = if (report.minFreeRamMb in 1..350L) GlassRose else GlassEmerald,
                                modifier = Modifier.weight(1f)
                            )
                            MetricChip(
                                label = "Net Drops / Therm",
                                value = "${report.networkDropEvents} • ${report.overheatEvents}",
                                accent = if (report.networkDropEvents >= 2 || report.overheatEvents > 0) GlassAmber else GlassEmerald,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            }
        }

        if (report != null) {
            items(report.insights) { insight ->
                InsightCard(insight)
            }
        }
    }
}

@Composable
private fun MetricChip(label: String, value: String, accent: Color, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(accent.copy(alpha = 0.10f))
            .border(0.7.dp, accent.copy(alpha = 0.32f), RoundedCornerShape(12.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Text(label, color = GlassTextSecondary, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(2.dp))
        Text(value, color = GlassTextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun InsightCard(insight: DiagnosticInsight) {
    val (accent, icon) = when (insight.severity) {
        InsightSeverity.CRITICAL -> GlassRose to Icons.Filled.ErrorOutline
        InsightSeverity.WARNING -> GlassAmber to Icons.Filled.WarningAmber
        InsightSeverity.OPTIMAL -> GlassEmerald to Icons.Filled.CheckCircle
    }
    LiquidGlassCard(cornerRadius = 18.dp, accentGlow = accent) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top
        ) {
            GlassIconSquircle(icon = icon, accent = accent, size = 38.dp, iconSize = 18.dp)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = insight.title,
                        color = GlassTextPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                        modifier = Modifier.weight(1f)
                    )
                    GlassBadge(text = insight.severity.label, accent = accent)
                }
                Text(
                    text = insight.recommendation,
                    color = GlassTextSecondary,
                    fontSize = 12.sp,
                    lineHeight = 16.sp
                )
            }
        }
    }
}

@Composable
private fun LiveDataFlowContent(
    flow: DataFlowSnapshot,
    interruptions: List<InterruptionRecord>,
    baseline: BaselineSnapshot?,
    retentionMb: Int,
    onSaveBaseline: () -> Unit,
    onRetentionChange: (Int) -> Unit
) {
    fun fmtMb(bytes: Long): String = String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
    fun fmtKb(bps: Long): String = "${bps / 1024L} KB/s"

    LazyColumn(
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = PaddingValues(bottom = 24.dp),
        modifier = Modifier.fillMaxSize()
    ) {
        item {
            LiquidGlassCard(cornerRadius = 18.dp, accentGlow = GlassEmerald) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Live System Data Flow", color = GlassTextPrimary, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Text(
                        "Confirmed bytes only count after independent remote verification.",
                        color = GlassTextSecondary,
                        fontSize = 11.sp
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetricChip("DL / UL Speed", "${fmtKb(flow.downloadBps)} / ${fmtKb(flow.uploadBps)}", GlassCyan, Modifier.weight(1f))
                        MetricChip("Peers / Workers", "${flow.activePeers}p • ${flow.activeDownloadWorkers}dl/${flow.activeUploadSlots}ul", GlassViolet, Modifier.weight(1f))
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetricChip("Sent vs Acked", "${fmtMb(flow.uploadBytesTransmitted)} / ${fmtMb(flow.uploadBytesAcked)}", GlassAmber, Modifier.weight(1f))
                        MetricChip("Confirmed Cloud", fmtMb(flow.uploadBytesConfirmed), GlassEmerald, Modifier.weight(1f))
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetricChip("Queue / Retries", "${flow.pendingUploadJobs}q • ${flow.retryCount}r • ${flow.errorCount}e", GlassRose, Modifier.weight(1f))
                        MetricChip(
                            "Free Storage",
                            if (flow.availableStorageBytes > 0L) String.format(Locale.US, "%.2f GB", flow.availableStorageBytes / (1024.0 * 1024.0 * 1024.0)) else "Pending",
                            GlassCyan,
                            Modifier.weight(1f)
                        )
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetricChip("DNS / Connect", "${flow.dnsAvgMs}ms / ${flow.connectAvgMs}ms", GlassCyan, Modifier.weight(1f))
                        MetricChip("Srv / Merge / Ver", "${flow.serverRespAvgMs}/${flow.mergeAvgMs}/${flow.verifyAvgMs}ms", GlassViolet, Modifier.weight(1f))
                    }
                }
            }
        }

        // Before/After Baseline Comparison
        item {
            LiquidGlassCard(cornerRadius = 18.dp, accentGlow = GlassCyan) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Before / After Comparison", color = GlassTextPrimary, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            Text(
                                if (baseline == null) "Save a baseline snapshot before tuning." else "Comparing live metrics vs saved baseline.",
                                color = GlassTextSecondary,
                                fontSize = 11.sp
                            )
                        }
                        Button(
                            onClick = onSaveBaseline,
                            colors = ButtonDefaults.buttonColors(containerColor = GlassCyan.copy(alpha = 0.22f), contentColor = GlassTextPrimary),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.height(48.dp)
                        ) {
                            Text(if (baseline == null) "Save Baseline" else "Reset", fontSize = 11.sp)
                        }
                    }
                    if (baseline != null) {
                        val ulDelta = (flow.uploadBps - baseline.uploadBps) / 1024L
                        val chunkDelta = flow.chunkAvgMs - baseline.chunkAvgMs
                        val retryDelta = flow.retryCount - baseline.retryCount
                        Text(
                            "UL delta: ${if (ulDelta >= 0) "+" else ""}${ulDelta} KB/s | Chunk avg: ${if (chunkDelta >= 0) "+" else ""}${chunkDelta}ms | Retries: ${if (retryDelta >= 0) "+" else ""}$retryDelta",
                            color = GlassCyan,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }
        }

        // Log Retention Cap
        item {
            LiquidGlassCard(cornerRadius = 18.dp) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Log Retention Cap", color = GlassTextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(5, 15, 30).forEach { mb ->
                            val active = mb == retentionMb
                            val shape = RoundedCornerShape(50)
                            Box(
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .clip(shape)
                                    .background(if (active) GlassEmerald.copy(alpha = 0.24f) else Color.White.copy(alpha = 0.06f), shape)
                                    .border(0.8.dp, if (active) GlassEmerald else Color.White.copy(alpha = 0.14f), shape)
                                    .clickable { onRetentionChange(mb) }
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("${mb}MB", color = if (active) GlassEmerald else GlassTextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        }

        // Interruption History
        item {
            Text(
                "System Interruptions (${interruptions.size})",
                color = GlassTextPrimary,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
                modifier = Modifier.padding(top = 4.dp, start = 2.dp)
            )
        }
        if (interruptions.isEmpty()) {
            item {
                LiquidGlassCard(cornerRadius = 16.dp) {
                    Text(
                        "No interruptions recorded in this session.",
                        color = GlassTextSecondary,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            }
        } else {
            items(interruptions.take(25), key = { it.id }) { rec ->
                val accent = when (rec.category) {
                    InterruptionCategory.ACTUAL_INTERRUPTION,
                    InterruptionCategory.NETWORK_DISCONNECTION,
                    InterruptionCategory.BACKGROUND_RESTRICTION -> GlassRose
                    else -> GlassAmber
                }
                LiquidGlassCard(cornerRadius = 14.dp, accentGlow = accent) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(rec.category.label, color = accent, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                            Text("${rec.durationMs}ms", color = GlassTextSecondary, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                        }
                        Text(
                            "${rec.subsystem} | ${rec.previousState} -> ${rec.newState} | op=${rec.operationId}",
                            color = GlassTextPrimary,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(
                            "Cause (${if (rec.isInferredCause) "inferred" else "measured"}): ${rec.rootCause}",
                            color = GlassTextSecondary,
                            fontSize = 11.sp
                        )
                        if (rec.recoveryAction.isNotBlank()) {
                            Text(
                                "Recovery: ${rec.recoveryAction} -> ${rec.recoveryResult}",
                                color = GlassEmerald,
                                fontSize = 10.5.sp
                            )
                        }
                    }
                }
            }
        }
    }
}

