package com.example.diagnostics

import android.content.Context
import android.os.PowerManager
import com.example.data.AppPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class InsightSeverity(val label: String) {
    CRITICAL("CRITICAL"),
    WARNING("WARNING"),
    OPTIMAL("OPTIMAL")
}

data class DiagnosticInsight(
    val title: String,
    val severity: InsightSeverity,
    val category: String,
    val recommendation: String
)

data class DiagnosticsReport(
    val generatedAtMs: Long = System.currentTimeMillis(),
    val totalEventsScanned: Int = 0,
    val errorCount: Int = 0,
    val crashCount: Int = 0,
    val trimMemoryCount: Int = 0,
    val criticalTrimCount: Int = 0,
    val lowRamSamples: Int = 0,
    val minFreeRamMb: Long = -1L,
    val peakPssMb: Long = -1L,
    val peakRssMb: Long = -1L,
    val peakNativeHeapMb: Long = -1L,
    val avgCpuPercent: Float = -1f,
    val peakCpuPercent: Float = -1f,
    val stallWatchdogTriggers: Int = 0,
    val errno31355Count: Int = 0,
    val socketTimeoutCount: Int = 0,
    val http429Or5xxCount: Int = 0,
    val retryCount: Int = 0,
    val transferP95Ms: Long = 0L,
    val serverRespP95Ms: Long = 0L,
    val storageReadP95Ms: Long = 0L,
    val mergeP95Ms: Long = 0L,
    val sessionCreateP95Ms: Long = 0L,
    val maxQueueWaitMs: Long = 0L,
    val concurrencyChanges: Int = 0,
    val backgroundRestrictedEvents: Int = 0,
    val processRestartEvents: Int = 0,
    val avgDownloadBps: Long = 0L,
    val peakDownloadBps: Long = 0L,
    val avgUploadBps: Long = 0L,
    val peakUploadBps: Long = 0L,
    val overheadRatioPercent: Float = 0f,
    val idleMinutes: Int = 0,
    val batterySaverEvents: Int = 0,
    val overheatEvents: Int = 0,
    val networkDropEvents: Int = 0,
    val logsFolderBytes: Long = 0L,
    val retentionLimitMb: Int = DiagnosticSchema.DEFAULT_RETENTION_MB,
    val eventSchemaVersion: Int = DiagnosticSchema.EVENT_SCHEMA_VERSION,
    val warningCount: Int = 0,
    val criticalCount: Int = 0,
    val corruptedLinesSkipped: Int = 0,
    val sessionFailureCount: Int = 0,
    val safStagingFailureCount: Int = 0,
    val checkpointRecoveryCount: Int = 0,
    val duplicateRetransmitBytes: Long = 0L,
    val remoteAckReusedBytes: Long = 0L,
    val topErrorCategories: Map<String, Int> = emptyMap(),
    val recentFailures: List<String> = emptyList(),
    val separatedMetrics: SeparatedTransferMetrics = SeparatedTransferMetrics(),
    val insights: List<DiagnosticInsight> = emptyList(),
    val summaryText: String = ""
)

/**
 * Automated System Efficiency & Bottleneck Advisor.
 * Streams JSONL session logs line-by-line on Dispatchers.IO so RAM stays minimal on low-RAM devices.
 * Generates evidence-backed insights across all 8 bottleneck domains:
 *   1. Network
 *   2. TeraBox Server
 *   3. Upload Session Handling
 *   4. Torrent Engine
 *   5. Local Storage
 *   6. Memory Pressure (PSS / RSS / Native Heap / Free RAM — no blind 200->120 rules)
 *   7. CPU / Thermal / Power
 *   8. Scheduling / Worker Contention
 */
object DiagnosticsAnalyzer {
    suspend fun analyze(context: Context, prefs: AppPreferences): DiagnosticsReport = withContext(Dispatchers.IO) {
        val sessionFiles = BlackBoxLogger.getAllSessionFiles(context).take(2)
        val logsBytes = BlackBoxLogger.getLogsFolderBytes(context)
        val profile = runCatching { DeviceProfile.detect(context) }.getOrNull()
        val report = analyzeFiles(
            files = sessionFiles,
            prefs = prefs,
            logsBytes = logsBytes,
            effectiveProfileConnLimit = profile?.connectionsLimit ?: prefs.maxGlobalConnections,
            tierLabel = profile?.tier?.label ?: "UNKNOWN"
        )
        BlackBoxLogger.writeSummaryFile(context, report.summaryText)
        report
    }

    /**
     * Pure file-based analysis entry point (also directly unit-testable with synthetic JSONL files).
     */
    internal fun analyzeFiles(
        files: List<File>,
        prefs: AppPreferences,
        logsBytes: Long = 0L,
        effectiveProfileConnLimit: Int = prefs.maxGlobalConnections,
        tierLabel: String = "STANDARD"
    ): DiagnosticsReport {
        var totalEvents = 0
        var warningCount = 0
        var errorCount = 0
        var crashCount = 0
        var corruptedLines = 0
        var sessionFailures = 0
        var safStagingFailures = 0
        var checkpointRecoveries = 0
        val errorByCategory = HashMap<String, Int>()
        val recentFailures = ArrayDeque<String>(24)
        var trimCount = 0
        var criticalTrimCount = 0
        var lowRamSamples = 0
        var minFreeRam = Long.MAX_VALUE
        var peakPssMb = -1L
        var peakRssMb = -1L
        var peakNativeHeapMb = -1L
        var cpuSum = 0.0
        var cpuSamples = 0
        var peakCpu = -1f
        var stallTriggers = 0
        var errno31355 = 0
        var socketTimeouts = 0
        var http429Or5xx = 0
        var retryCount = 0
        var maxQueueWaitMs = 0L
        var concurrencyChanges = 0
        var bgRestrictedEvents = 0
        var processRestartEvents = 0
        var speedSamples = 0
        var sumDl = 0L
        var peakDl = 0L
        var sumUl = 0L
        var peakUl = 0L
        var sumOverhead = 0L
        var idleSamples = 0
        var batterySaverEvents = 0
        var overheatEvents = 0
        var networkDropEvents = 0
        val chunkSizesSeen = HashMap<Int, Int>()

        val transferLats = ArrayList<Long>(64)
        val serverRespLats = ArrayList<Long>(64)
        val storageReadLats = ArrayList<Long>(64)
        val mergeLats = ArrayList<Long>(32)
        val sessionCreateLats = ArrayList<Long>(32)
        val observedConnLimits = ArrayList<Int>(16)

        for (file in files) {
            runCatching {
                BufferedReader(FileReader(file), 8 * 1024).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isBlank()) continue
                        val obj = runCatching { JSONObject(line) }.getOrNull()
                        if (obj == null) {
                            corruptedLines++
                            continue
                        }
                        totalEvents++
                        val lvl = obj.optString("level")
                        val sev = obj.optString("sev", lvl)
                        val cat = obj.optString("cat")
                        val eventName = obj.optString("event", "")
                        val msg = obj.optString("msg")
                        val meta = obj.optJSONObject("meta")

                        if (sev == "CRITICAL" || lvl == "CRASH" || cat == "CRASH") {
                            crashCount++
                            errorByCategory[cat.ifBlank { "CRASH" }] = (errorByCategory[cat.ifBlank { "CRASH" }] ?: 0) + 1
                            if (recentFailures.size >= 20) recentFailures.removeFirst()
                            recentFailures.addLast("[CRITICAL] ${eventName.ifBlank { cat }}: ${BlackBoxLogger.redactSecrets(msg).take(140)}")
                        } else if (sev == "ERROR" || lvl == "ERROR") {
                            errorCount++
                            errorByCategory[cat.ifBlank { "ERROR" }] = (errorByCategory[cat.ifBlank { "ERROR" }] ?: 0) + 1
                            if (recentFailures.size >= 20) recentFailures.removeFirst()
                            recentFailures.addLast("[ERROR] ${eventName.ifBlank { cat }}: ${BlackBoxLogger.redactSecrets(msg).take(140)}")
                        } else if (sev == "WARN" || lvl == "WARN") {
                            warningCount++
                        }

                        when (eventName) {
                            DiagnosticEventNames.TERABOX_SESSION_EXPIRED,
                            DiagnosticEventNames.TERABOX_SESSION_REFRESH_FAILED -> sessionFailures++
                            DiagnosticEventNames.SAF_STAGING_FAILED,
                            DiagnosticEventNames.SAF_STAGING_PREFLIGHT_BLOCKED,
                            DiagnosticEventNames.SAF_STAGING_CAPACITY_EXCEEDED -> safStagingFailures++
                            DiagnosticEventNames.CHUNK_CHECKPOINT_RECONCILED,
                            DiagnosticEventNames.CHUNK_CHECKPOINT_ROLLED_BACK,
                            DiagnosticEventNames.CHUNK_CHECKPOINT_ROLLED_FORWARD,
                            DiagnosticEventNames.FASTRESUME_BACKUP_RESTORED -> checkpointRecoveries++
                        }

                        when (cat) {
                            "SYSTEM" -> {
                                if (meta != null) {
                                    val op = meta.optString("op", "")
                                    if (op == "CONCURRENCY_CHANGE") concurrencyChanges++
                                    if (op == "PROCESS_EXIT_REASON") processRestartEvents++

                                    val trim = meta.optInt("trim_level", -1)
                                    if (trim in 5..80 && trim != 20) {
                                        trimCount++
                                        if (trim >= 15) criticalTrimCount++
                                    }
                                    val ram = meta.optLong("avail_ram_mb", -1L)
                                    if (ram > 0L) {
                                        if (ram < minFreeRam) minFreeRam = ram
                                        if (ram < 350L) lowRamSamples++
                                    }
                                    val pss = meta.optLong("pss_mb", -1L)
                                    if (pss > peakPssMb) peakPssMb = pss
                                    val rss = meta.optLong("rss_mb", -1L)
                                    if (rss > peakRssMb) peakRssMb = rss
                                    val nat = meta.optLong("native_heap_mb", -1L)
                                    if (nat > peakNativeHeapMb) peakNativeHeapMb = nat
                                    val cpu = meta.optDouble("cpu_pct", -1.0)
                                    if (cpu >= 0.0) {
                                        cpuSum += cpu
                                        cpuSamples++
                                        if (cpu.toFloat() > peakCpu) peakCpu = cpu.toFloat()
                                    }
                                    val connLim = meta.optInt("conn_limit", 0)
                                    if (connLim > 0) observedConnLimits.add(connLim)
                                    if (meta.optBoolean("bg_restricted", false)) bgRestrictedEvents++
                                    if (meta.optBoolean("power_save", false)) batterySaverEvents++
                                    val thermal = meta.optInt("thermal", -1)
                                    if (thermal >= PowerManager.THERMAL_STATUS_SEVERE) overheatEvents++
                                    val net = meta.optString("network", "")
                                    if (net.contains("LOST", true) || net.contains("DROP", true) || net.contains("OFFLINE", true)) {
                                        networkDropEvents++
                                    }
                                }
                            }
                            "TORRENT_STATE" -> {
                                if (msg.contains("STALL", true) || msg.contains("auto-restart", true)) {
                                    stallTriggers++
                                }
                            }
                            "SPEED_LOG" -> {
                                if (meta != null) {
                                    val dl = meta.optLong("dl_bps", 0L)
                                    val ul = meta.optLong("ul_bps", 0L)
                                    val oh = meta.optLong("overhead_bps", 0L)
                                    speedSamples++
                                    sumDl += dl
                                    sumUl += ul
                                    sumOverhead += oh
                                    if (dl > peakDl) peakDl = dl
                                    if (ul > peakUl) peakUl = ul
                                    if (dl < 2048L && ul < 2048L) idleSamples++
                                }
                            }
                            "FILE_OP" -> {
                                if (meta != null) {
                                    val wait = meta.optLong("queue_wait_ms", -1L)
                                    if (wait > maxQueueWaitMs) maxQueueWaitMs = wait
                                }
                            }
                            "CLOUD_API" -> {
                                if (meta != null) {
                                    val op = meta.optString("op", "")
                                    val errno = meta.optInt("errno", 0)
                                    val http = meta.optInt("http", 0)
                                    if (errno == 31355) {
                                        errno31355++
                                        val csz = meta.optInt("chunk_bytes", 0)
                                        if (csz > 0) chunkSizesSeen[csz] = (chunkSizesSeen[csz] ?: 0) + 1
                                    }
                                    if (http == 429 || http in 500..599) http429Or5xx++
                                    if (meta.optInt("retry", 0) > 0) retryCount++
                                    val xfer = meta.optLong("transfer_ms", -1L)
                                    if (xfer >= 0L) transferLats.add(xfer)
                                    val srv = meta.optLong("server_resp_ms", -1L)
                                    if (srv >= 0L) serverRespLats.add(srv)
                                    val io = meta.optLong("storage_read_ms", -1L)
                                    if (io >= 0L) storageReadLats.add(io)
                                    val merge = meta.optLong("merge_ms", -1L)
                                    if (merge >= 0L) mergeLats.add(merge)
                                    val sess = meta.optLong("session_create_ms", -1L)
                                    if (sess >= 0L) sessionCreateLats.add(sess)
                                    if (op == "PRECREATE" && sess < 0L) {
                                        val lat = meta.optLong("latency_ms", -1L)
                                        if (lat >= 0L) sessionCreateLats.add(lat)
                                    }
                                    if (op == "MERGE_CREATE" && merge < 0L) {
                                        val lat = meta.optLong("latency_ms", -1L)
                                        if (lat >= 0L) mergeLats.add(lat)
                                    }
                                    if (meta.optString("error_class") == "TIMEOUT") socketTimeouts++
                                }
                                if (msg.contains("timeout", true)) socketTimeouts++
                                if (msg.contains("stall", true)) stallTriggers++
                            }
                        }
                    }
                }
            }
        }

        val avgDl = if (speedSamples > 0) sumDl / speedSamples else 0L
        val avgUl = if (speedSamples > 0) sumUl / speedSamples else 0L
        val totalPayload = (sumDl + sumUl).coerceAtLeast(1L)
        val overheadPct = ((sumOverhead.toFloat() / totalPayload.toFloat()) * 100f).coerceIn(0f, 100f)
        val minRamValue = if (minFreeRam == Long.MAX_VALUE) -1L else minFreeRam
        val avgCpu = if (cpuSamples > 0) (cpuSum / cpuSamples).toFloat() else -1f

        val transferP95 = percentile95(transferLats)
        val serverRespP95 = percentile95(serverRespLats)
        val storageReadP95 = percentile95(storageReadLats)
        val mergeP95 = percentile95(mergeLats)
        val sessionCreateP95 = percentile95(sessionCreateLats)
        val actualConnCap = observedConnLimits.maxOrNull() ?: minOf(prefs.maxGlobalConnections, effectiveProfileConnLimit)

        val insights = ArrayList<DiagnosticInsight>()

        // 1. MEMORY PRESSURE (distinguish isolated trim callbacks from genuine low RAM / high PSS)
        val hasRealMemoryPressure = lowRamSamples >= 3 || processRestartEvents >= 1 || peakPssMb >= 400L || (minRamValue in 1L..349L)
        if (hasRealMemoryPressure || criticalTrimCount >= 2 || trimCount >= 5) {
            val memDetail = buildString {
                append("tier=$tierLabel, activeCap=$actualConnCap (pref=${prefs.maxGlobalConnections}), ")
                append("trim=$trimCount (critical=$criticalTrimCount), <350MB=$lowRamSamples")
                if (minRamValue > 0L) append(", minFree=${minRamValue}MB")
                if (peakPssMb > 0L) append(", peakPSS=${peakPssMb}MB")
                if (peakRssMb > 0L) append(", peakRSS=${peakRssMb}MB")
                if (peakNativeHeapMb > 0L) append(", peakNative=${peakNativeHeapMb}MB")
            }
            val action = when {
                actualConnCap > 80 -> "Step peers down gradually from $actualConnCap toward ${(actualConnCap * 0.75f).toInt()} and inspect peak native heap/PSS before lowering further."
                actualConnCap > 45 -> "Already constrained to $actualConnCap peers on $tierLabel; reduce concurrent uploads or background apps instead of cutting torrent peers aggressively."
                else -> "Already at minimum safe peer ceiling ($actualConnCap on $tierLabel). Keep 1 active upload slot during critical RAM trims and close background apps."
            }
            insights.add(
                DiagnosticInsight(
                    title = if (hasRealMemoryPressure) "Memory Pressure Detected" else "Frequent OS Trim Callbacks (RAM Healthy)",
                    severity = if (hasRealMemoryPressure) InsightSeverity.CRITICAL else InsightSeverity.WARNING,
                    category = "MEMORY",
                    recommendation = "$memDetail. $action"
                )
            )
        } else {
            insights.add(
                DiagnosticInsight(
                    title = "Memory Headroom Healthy",
                    severity = InsightSeverity.OPTIMAL,
                    category = "MEMORY",
                    recommendation = buildString {
                        append("activeCap=$actualConnCap ($tierLabel), trim=$trimCount")
                        if (minRamValue > 0L) append(", minFree=${minRamValue}MB")
                        if (peakPssMb > 0L) append(", peakPSS=${peakPssMb}MB")
                        if (peakNativeHeapMb > 0L) append(", peakNative=${peakNativeHeapMb}MB")
                        append(".")
                    }
                )
            )
        }

        // 2. UPLOAD SESSION HANDLING (errno 31355 / PRECREATE / MERGE)
        if (errno31355 >= 1 || mergeP95 > 8_000L || sessionCreateP95 > 6_000L) {
            val topChunk = chunkSizesSeen.maxByOrNull { it.value }?.key ?: (4 * 1024 * 1024)
            val mb = (topChunk / (1024 * 1024)).coerceAtLeast(1)
            insights.add(
                DiagnosticInsight(
                    title = if (errno31355 >= 1) "Upload Session Refreshes (errno 31355)" else "Upload Session / Merge Delay",
                    severity = InsightSeverity.WARNING,
                    category = "UPLOAD SESSION",
                    recommendation = "errno31355=$errno31355 (${mb}MB chunks), precreateP95=${sessionCreateP95}ms, mergeP95=${mergeP95}ms. Session expiry is isolated from global server throttling; /api/list verification and block_list chunk reuse handle recovery safely."
                )
            )
        } else {
            insights.add(
                DiagnosticInsight(
                    title = "Upload Sessions Healthy",
                    severity = InsightSeverity.OPTIMAL,
                    category = "UPLOAD SESSION",
                    recommendation = "0 errno 31355 events; precreateP95=${sessionCreateP95}ms, mergeP95=${mergeP95}ms."
                )
            )
        }

        // 3. TERABOX SERVER vs 4. NETWORK CONGESTION
        if (http429Or5xx >= 2 || serverRespP95 > 3_500L) {
            insights.add(
                DiagnosticInsight(
                    title = "TeraBox Server Throttling / Delay",
                    severity = InsightSeverity.WARNING,
                    category = "TERABOX SERVER",
                    recommendation = "serverRespP95=${serverRespP95}ms, HTTP 429/5xx=$http429Or5xx. Adaptive controller holds concurrency down until server latency recovers."
                )
            )
        }
        if (socketTimeouts >= 2 || networkDropEvents >= 2 || transferP95 > 5_000L) {
            insights.add(
                DiagnosticInsight(
                    title = "Network Latency / Instability",
                    severity = if (networkDropEvents >= 2 || socketTimeouts >= 4) InsightSeverity.WARNING else InsightSeverity.OPTIMAL,
                    category = "NETWORK",
                    recommendation = "chunkTransferP95=${transferP95}ms, timeouts=$socketTimeouts, drops=$networkDropEvents, retries=$retryCount."
                )
            )
        }

        // 5. LOCAL STORAGE I/O
        if (storageReadP95 > 1_500L) {
            insights.add(
                DiagnosticInsight(
                    title = "Slow Local Storage Reads",
                    severity = InsightSeverity.WARNING,
                    category = "STORAGE",
                    recommendation = "storageReadP95=${storageReadP95}ms per 4 MB slice. Slow eMMC/flash I/O can stall chunk streaming; keep sequential 1-stream reads per file."
                )
            )
        }

        // 6. TORRENT ENGINE & SPEED
        if (stallTriggers >= 3) {
            val cfgThreshKb = prefs.stallMinSpeedKbps.coerceIn(10, 500)
            val cfgDurSec = prefs.stallCheckIntervalSec.coerceIn(5, 300)
            val cfgGraceSec = prefs.stallGracePeriodSec.coerceIn(5, 120)
            insights.add(
                DiagnosticInsight(
                    title = "Torrent Engine Stalls Detected",
                    severity = InsightSeverity.WARNING,
                    category = "TORRENT ENGINE",
                    recommendation = "Watchdog triggered $stallTriggers time(s) under active config: Min Speed=${cfgThreshKb} KB/s, Low-Speed Duration=${cfgDurSec}s, Grace=${cfgGraceSec}s. Check peer/seed counts before lowering threshold further."
                )
            )
        }
        if (speedSamples >= 3) {
            val effPct = if (peakDl > 0) ((avgDl.toFloat() / peakDl.toFloat()) * 100f).toInt() else 0
            val sev = if (effPct < 35 && peakDl > 50_000L) InsightSeverity.WARNING else InsightSeverity.OPTIMAL
            insights.add(
                DiagnosticInsight(
                    title = "Torrent Speed Efficiency: $effPct% of Peak",
                    severity = sev,
                    category = "TORRENT ENGINE",
                    recommendation = "Avg DL ${avgDl / 1024} KB/s (peak ${peakDl / 1024}) | Avg UL ${avgUl / 1024} KB/s (peak ${peakUl / 1024}) | Overhead ${String.format(Locale.US, "%.1f", overheadPct)}% | Idle ${idleSamples} min."
                )
            )
        }

        // 7. CPU / THERMAL / POWER / BACKGROUND RESTRICTIONS
        if (batterySaverEvents > 0 || overheatEvents > 0 || bgRestrictedEvents > 0 || (avgCpu >= 75f)) {
            insights.add(
                DiagnosticInsight(
                    title = "CPU / Power / Background Constraints",
                    severity = InsightSeverity.WARNING,
                    category = "CPU / DEVICE",
                    recommendation = buildString {
                        if (avgCpu >= 0f) append("avgCPU=${String.format(Locale.US, "%.1f", avgCpu)}% (peak ${String.format(Locale.US, "%.1f", peakCpu)}%). ")
                        if (overheatEvents > 0) append("Severe thermal events=$overheatEvents. ")
                        if (batterySaverEvents > 0) append("Battery Saver active=$batterySaverEvents×. ")
                        if (bgRestrictedEvents > 0) append("Android background restriction ENABLED — allow unrestricted battery usage. ")
                    }.trim()
                )
            )
        }

        // 8. SCHEDULING / WORKER CONTENTION
        if (maxQueueWaitMs >= 30_000L || concurrencyChanges >= 4) {
            insights.add(
                DiagnosticInsight(
                    title = "Worker Queue / Concurrency Churn",
                    severity = InsightSeverity.WARNING,
                    category = "SCHEDULING",
                    recommendation = "maxQueueWait=${maxQueueWaitMs / 1000L}s, concurrencyChanges=$concurrencyChanges. Hysteresis prevents single-spike thrashing; check whether server throttling or memory trims drove step-downs."
                )
            )
        }

        if (crashCount > 0) {
            insights.add(
                DiagnosticInsight(
                    title = "$crashCount Uncaught Crash(es) Recorded",
                    severity = InsightSeverity.CRITICAL,
                    category = "CRASH",
                    recommendation = "Check the ERRORS & CRASHES filter and export the diagnostic report for full stack traces."
                )
            )
        }

        val retentionMb = (BlackBoxLogger.maxLogsDirBytes / (1024L * 1024L)).toInt().coerceAtLeast(15)
        val sepMetrics = BlackBoxLogger.separatedMetrics.value
        val sortedErrorCats = errorByCategory.entries
            .sortedByDescending { it.value }
            .associate { it.key to it.value }

        val summary = buildSummaryText(
            totalEvents = totalEvents,
            warningCount = warningCount,
            errorCount = errorCount,
            crashCount = crashCount,
            corruptedLines = corruptedLines,
            sessionFailures = sessionFailures,
            safStagingFailures = safStagingFailures,
            checkpointRecoveries = checkpointRecoveries,
            trimCount = trimCount,
            criticalTrimCount = criticalTrimCount,
            lowRamSamples = lowRamSamples,
            minFreeRamMb = minRamValue,
            peakPssMb = peakPssMb,
            peakRssMb = peakRssMb,
            peakNativeHeapMb = peakNativeHeapMb,
            avgCpu = avgCpu,
            stallTriggers = stallTriggers,
            errno31355 = errno31355,
            socketTimeouts = socketTimeouts,
            http429Or5xx = http429Or5xx,
            retryCount = retryCount,
            transferP95 = transferP95,
            serverRespP95 = serverRespP95,
            storageReadP95 = storageReadP95,
            mergeP95 = mergeP95,
            sessionCreateP95 = sessionCreateP95,
            maxQueueWaitMs = maxQueueWaitMs,
            concurrencyChanges = concurrencyChanges,
            avgDl = avgDl,
            peakDl = peakDl,
            avgUl = avgUl,
            peakUl = peakUl,
            overheadPct = overheadPct,
            idleSamples = idleSamples,
            logsBytes = logsBytes,
            retentionMb = retentionMb,
            sepMetrics = sepMetrics,
            topErrorCategories = sortedErrorCats,
            insights = insights
        )

        return DiagnosticsReport(
            generatedAtMs = System.currentTimeMillis(),
            totalEventsScanned = totalEvents,
            errorCount = errorCount,
            crashCount = crashCount,
            trimMemoryCount = trimCount,
            criticalTrimCount = criticalTrimCount,
            lowRamSamples = lowRamSamples,
            minFreeRamMb = minRamValue,
            peakPssMb = peakPssMb,
            peakRssMb = peakRssMb,
            peakNativeHeapMb = peakNativeHeapMb,
            avgCpuPercent = avgCpu,
            peakCpuPercent = peakCpu,
            stallWatchdogTriggers = stallTriggers,
            errno31355Count = errno31355,
            socketTimeoutCount = socketTimeouts,
            http429Or5xxCount = http429Or5xx,
            retryCount = retryCount,
            transferP95Ms = transferP95,
            serverRespP95Ms = serverRespP95,
            storageReadP95Ms = storageReadP95,
            mergeP95Ms = mergeP95,
            sessionCreateP95Ms = sessionCreateP95,
            maxQueueWaitMs = maxQueueWaitMs,
            concurrencyChanges = concurrencyChanges,
            backgroundRestrictedEvents = bgRestrictedEvents,
            processRestartEvents = processRestartEvents,
            avgDownloadBps = avgDl,
            peakDownloadBps = peakDl,
            avgUploadBps = avgUl,
            peakUploadBps = peakUl,
            overheadRatioPercent = overheadPct,
            idleMinutes = idleSamples,
            batterySaverEvents = batterySaverEvents,
            overheatEvents = overheatEvents,
            networkDropEvents = networkDropEvents,
            logsFolderBytes = logsBytes,
            retentionLimitMb = retentionMb,
            eventSchemaVersion = DiagnosticSchema.EVENT_SCHEMA_VERSION,
            warningCount = warningCount,
            criticalCount = crashCount,
            corruptedLinesSkipped = corruptedLines,
            sessionFailureCount = sessionFailures,
            safStagingFailureCount = safStagingFailures,
            checkpointRecoveryCount = checkpointRecoveries,
            duplicateRetransmitBytes = sepMetrics.duplicateBytesRetransmitted,
            remoteAckReusedBytes = sepMetrics.remoteBytesReused,
            topErrorCategories = sortedErrorCats,
            recentFailures = recentFailures.toList(),
            separatedMetrics = sepMetrics,
            insights = insights,
            summaryText = summary
        )
    }

    private fun percentile95(values: List<Long>): Long {
        if (values.isEmpty()) return 0L
        val sorted = values.toLongArray()
        sorted.sort()
        val idx = (((sorted.size - 1) * 0.95).toInt()).coerceIn(0, sorted.size - 1)
        return sorted[idx]
    }

    private fun buildSummaryText(
        totalEvents: Int,
        warningCount: Int,
        errorCount: Int,
        crashCount: Int,
        corruptedLines: Int,
        sessionFailures: Int,
        safStagingFailures: Int,
        checkpointRecoveries: Int,
        trimCount: Int,
        criticalTrimCount: Int,
        lowRamSamples: Int,
        minFreeRamMb: Long,
        peakPssMb: Long,
        peakRssMb: Long,
        peakNativeHeapMb: Long,
        avgCpu: Float,
        stallTriggers: Int,
        errno31355: Int,
        socketTimeouts: Int,
        http429Or5xx: Int,
        retryCount: Int,
        transferP95: Long,
        serverRespP95: Long,
        storageReadP95: Long,
        mergeP95: Long,
        sessionCreateP95: Long,
        maxQueueWaitMs: Long,
        concurrencyChanges: Int,
        avgDl: Long,
        peakDl: Long,
        avgUl: Long,
        peakUl: Long,
        overheadPct: Float,
        idleSamples: Int,
        logsBytes: Long,
        retentionMb: Int,
        sepMetrics: SeparatedTransferMetrics,
        topErrorCategories: Map<String, Int>,
        insights: List<DiagnosticInsight>
    ): String = buildString {
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        appendLine("==============================================")
        appendLine("  UK UPLOADER 2 — DIAGNOSTICS SUMMARY REPORT")
        appendLine("  Event Schema: v${DiagnosticSchema.EVENT_SCHEMA_VERSION} | Generated: $ts")
        appendLine("==============================================")
        appendLine("Events scanned     : $totalEvents (corrupted skipped: $corruptedLines)")
        appendLine("Warn/Err/Critical  : $warningCount / $errorCount / $crashCount")
        appendLine("Session failures   : $sessionFailures | SAF staging blocks/fails: $safStagingFailures | Checkpoint recoveries: $checkpointRecoveries")
        appendLine("Memory trim alerts : $trimCount (critical: $criticalTrimCount, minFree: ${if (minFreeRamMb > 0) "${minFreeRamMb} MB" else "n/a"}, <350MB: $lowRamSamples)")
        if (peakPssMb > 0 || peakRssMb > 0 || peakNativeHeapMb > 0) {
            appendLine("Peak process memory: PSS=${if (peakPssMb > 0) "${peakPssMb}MB" else "n/a"} RSS=${if (peakRssMb > 0) "${peakRssMb}MB" else "n/a"} NativeHeap=${if (peakNativeHeapMb > 0) "${peakNativeHeapMb}MB" else "n/a"}")
        }
        if (avgCpu >= 0f) appendLine("CPU avg            : ${String.format(Locale.US, "%.1f", avgCpu)}%")
        appendLine("Stall restarts     : $stallTriggers")
        appendLine("TeraBox errno 31355: $errno31355 | HTTP 429/5xx: $http429Or5xx | Timeouts: $socketTimeouts | Retries: $retryCount")
        appendLine("Upload p95 latency : xfer=${transferP95}ms srv=${serverRespP95}ms io=${storageReadP95}ms precreate=${sessionCreateP95}ms merge=${mergeP95}ms")
        appendLine("Scheduling         : maxQueueWait=${maxQueueWaitMs}ms | concurrencyChanges=$concurrencyChanges")
        appendLine("Download avg / peak: ${avgDl / 1024} KB/s / ${peakDl / 1024} KB/s")
        appendLine("Upload avg / peak  : ${avgUl / 1024} KB/s / ${peakUl / 1024} KB/s")
        appendLine("Separated bytes    : read=${sepMetrics.sourceBytesRead} stage=${sepMetrics.stagingBytesWritten} net=${sepMetrics.networkBytesTransmitted} ack=${sepMetrics.remoteBytesAcked} reused=${sepMetrics.remoteBytesReused} dup=${sepMetrics.duplicateBytesRetransmitted} del=${sepMetrics.sandboxBytesDeleted}")
        appendLine("Protocol overhead  : ${String.format(Locale.US, "%.1f", overheadPct)}%")
        appendLine("Idle time (~1m ea) : $idleSamples min")
        appendLine("Log folder usage   : ${String.format(Locale.US, "%.2f", logsBytes / (1024.0 * 1024.0))} MB / $retentionMb.00 MB cap")
        if (topErrorCategories.isNotEmpty()) {
            appendLine("Top error cats     : ${topErrorCategories.entries.take(5).joinToString(", ") { "${it.key}=${it.value}" }}")
        }
        appendLine()
        appendLine("OPTIMIZATION INSIGHTS:")
        insights.forEachIndexed { idx, ins ->
            appendLine("${idx + 1}. [${ins.severity.label}] [${ins.category}] ${ins.title}")
            appendLine("   ${ins.recommendation}")
        }
        appendLine()
        appendLine("Recent 30 Critical/Error/Warning Events:")
        BlackBoxLogger.events.value
            .filter { it.level == BlackBoxLevel.ERROR || it.level == BlackBoxLevel.CRASH || it.level == BlackBoxLevel.WARN }
            .take(30)
            .forEach { appendLine("  ${it.formatTerminalLine()}") }
    }
}
