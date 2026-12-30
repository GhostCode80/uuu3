package com.example.diagnostics

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

data class SpeedLogEntry(
    val id: Long,
    val timestampMs: Long,
    val torrentName: String,
    val dlBps: Long,
    val ulBps: Long,
    val peers: Int,
    val seeds: Int,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val note: String
) {
    fun formattedLine(): String {
        val ts = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date(timestampMs))
        val tag = if (note.isNotBlank()) " [$note]" else ""
        return "[$ts]$tag $torrentName | ↓ ${formatSpeed(dlBps)} | ↑ ${formatSpeed(ulBps)} | S:$seeds P:$peers"
    }

    companion object {
        fun formatSpeed(bps: Long): String = when {
            bps >= 1024L * 1024L -> String.format(Locale.US, "%.2f MB/s", bps / (1024.0 * 1024.0))
            bps >= 1024L -> String.format(Locale.US, "%.0f KB/s", bps / 1024.0)
            else -> "$bps B/s"
        }
    }
}

data class SpeedRecordSummary(
    val peakDlBps: Long = 0L,
    val peakDlTimeMs: Long = 0L,
    val peakDlTorrent: String = "",
    val peakUlBps: Long = 0L,
    val peakUlTimeMs: Long = 0L,
    val avgDlBps: Long = 0L,
    val avgUlBps: Long = 0L,
    val sampleCount: Int = 0
)

/**
 * Lightweight file-backed Download & Speed Recorder (no Room/SQLite churn).
 * Persists the newest 120 speed samples plus all-time peak download/upload speed records.
 */
object DownloadSpeedLogger {
    private const val FILE_NAME = "download_speed_log.tsv"
    private const val PREF_NAME = "dl_speed_prefs"
    private const val KEY_PEAK_DL = "peak_dl_bps"
    private const val KEY_PEAK_DL_TS = "peak_dl_ts"
    private const val KEY_PEAK_DL_NAME = "peak_dl_name"
    private const val KEY_PEAK_UL = "peak_ul_bps"
    private const val KEY_PEAK_UL_TS = "peak_ul_ts"
    private const val MAX_ENTRIES = 120
    private const val SAMPLE_INTERVAL_MS = 12_000L
    private const val SEP = "\t"

    private val lock = Any()
    private val idCounter = AtomicLong(1L)
    private var logFile: File? = null
    private var appContext: Context? = null
    private var initialized = false
    private var lastSampleMs = 0L

    private val _entries = MutableStateFlow<List<SpeedLogEntry>>(emptyList())
    val entries: StateFlow<List<SpeedLogEntry>> = _entries.asStateFlow()

    private val _summary = MutableStateFlow(SpeedRecordSummary())
    val summary: StateFlow<SpeedRecordSummary> = _summary.asStateFlow()

    fun init(context: Context) {
        synchronized(lock) {
            if (initialized) return
            initialized = true
            val ctx = context.applicationContext
            appContext = ctx
            val file = File(ctx.filesDir, FILE_NAME)
            logFile = file
            val loaded = loadFromDisk(file)
            val maxId = loaded.maxOfOrNull { it.id } ?: 0L
            idCounter.set(maxId + 1L)
            _entries.value = loaded
            _summary.value = recomputeSummaryLocked(loaded)
        }
    }

    /**
     * Records a periodic speed sample while transferring (every 12s), or immediately if a new
     * all-time peak download/upload speed record is reached.
     */
    fun recordSample(
        torrentName: String,
        dlBps: Long,
        ulBps: Long,
        peers: Int,
        seeds: Int,
        downloadedBytes: Long,
        totalBytes: Long
    ) {
        if (dlBps <= 0L && ulBps <= 0L) return
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val cur = _summary.value
            val isNewPeakDl = dlBps > cur.peakDlBps && dlBps >= 1024L
            val isNewPeakUl = ulBps > cur.peakUlBps && ulBps >= 1024L
            val duePeriodic = now - lastSampleMs >= SAMPLE_INTERVAL_MS
            if (!duePeriodic && !isNewPeakDl && !isNewPeakUl) return

            lastSampleMs = now
            if (isNewPeakDl || isNewPeakUl) {
                savePeaksLocked(
                    peakDl = if (isNewPeakDl) dlBps else cur.peakDlBps,
                    peakDlTs = if (isNewPeakDl) now else cur.peakDlTimeMs,
                    peakDlName = if (isNewPeakDl) sanitize(torrentName) else cur.peakDlTorrent,
                    peakUl = if (isNewPeakUl) ulBps else cur.peakUlBps,
                    peakUlTs = if (isNewPeakUl) now else cur.peakUlTimeMs
                )
            }
            val note = when {
                isNewPeakDl -> "PEAK DL"
                isNewPeakUl -> "PEAK UL"
                else -> ""
            }
            appendLocked(
                SpeedLogEntry(
                    id = idCounter.getAndIncrement(),
                    timestampMs = now,
                    torrentName = sanitize(torrentName),
                    dlBps = dlBps,
                    ulBps = ulBps,
                    peers = peers,
                    seeds = seeds,
                    downloadedBytes = downloadedBytes,
                    totalBytes = totalBytes,
                    note = note
                )
            )
        }
    }

    fun recordEvent(
        torrentName: String,
        note: String,
        dlBps: Long = 0L,
        ulBps: Long = 0L,
        peers: Int = 0,
        seeds: Int = 0,
        downloadedBytes: Long = 0L,
        totalBytes: Long = 0L
    ) {
        synchronized(lock) {
            appendLocked(
                SpeedLogEntry(
                    id = idCounter.getAndIncrement(),
                    timestampMs = System.currentTimeMillis(),
                    torrentName = sanitize(torrentName),
                    dlBps = dlBps,
                    ulBps = ulBps,
                    peers = peers,
                    seeds = seeds,
                    downloadedBytes = downloadedBytes,
                    totalBytes = totalBytes,
                    note = sanitize(note).take(24)
                )
            )
        }
    }

    fun clearEntries() {
        synchronized(lock) {
            _entries.value = emptyList()
            runCatching { logFile?.writeText("") }
            _summary.value = recomputeSummaryLocked(emptyList())
        }
    }

    fun resetAllRecords() {
        synchronized(lock) {
            _entries.value = emptyList()
            runCatching { logFile?.writeText("") }
            appContext?.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)?.edit()?.clear()?.apply()
            _summary.value = SpeedRecordSummary()
        }
    }

    fun formatForExport(): String = buildString {
        val s = _summary.value
        appendLine("Water Drive Live Download & Speed Log")
        appendLine("Peak DL: ${SpeedLogEntry.formatSpeed(s.peakDlBps)}${if (s.peakDlTorrent.isNotBlank()) " (${s.peakDlTorrent})" else ""}")
        appendLine("Peak UL: ${SpeedLogEntry.formatSpeed(s.peakUlBps)}")
        appendLine("Avg DL: ${SpeedLogEntry.formatSpeed(s.avgDlBps)} | Avg UL: ${SpeedLogEntry.formatSpeed(s.avgUlBps)} | Samples: ${s.sampleCount}")
        appendLine("----------------------------------------")
        val list = _entries.value
        if (list.isEmpty()) {
            appendLine("(no download speed records yet)")
        } else {
            list.forEach { appendLine(it.formattedLine()) }
        }
    }

    private fun appendLocked(entry: SpeedLogEntry) {
        val current = _entries.value
        val updated = ArrayList<SpeedLogEntry>(minOf(current.size + 1, MAX_ENTRIES))
        updated.add(entry)
        val copyCount = minOf(current.size, MAX_ENTRIES - 1)
        for (i in 0 until copyCount) {
            updated.add(current[i])
        }
        _entries.value = updated
        _summary.value = recomputeSummaryLocked(updated)
        writeToDisk(updated)
    }

    private fun recomputeSummaryLocked(list: List<SpeedLogEntry>): SpeedRecordSummary {
        val prefs = appContext?.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val dlSamples = list.filter { it.dlBps > 0L }
        val ulSamples = list.filter { it.ulBps > 0L }
        val avgDl = if (dlSamples.isNotEmpty()) dlSamples.sumOf { it.dlBps } / dlSamples.size else 0L
        val avgUl = if (ulSamples.isNotEmpty()) ulSamples.sumOf { it.ulBps } / ulSamples.size else 0L
        return SpeedRecordSummary(
            peakDlBps = prefs?.getLong(KEY_PEAK_DL, 0L) ?: (dlSamples.maxOfOrNull { it.dlBps } ?: 0L),
            peakDlTimeMs = prefs?.getLong(KEY_PEAK_DL_TS, 0L) ?: 0L,
            peakDlTorrent = prefs?.getString(KEY_PEAK_DL_NAME, "").orEmpty(),
            peakUlBps = prefs?.getLong(KEY_PEAK_UL, 0L) ?: (ulSamples.maxOfOrNull { it.ulBps } ?: 0L),
            peakUlTimeMs = prefs?.getLong(KEY_PEAK_UL_TS, 0L) ?: 0L,
            avgDlBps = avgDl,
            avgUlBps = avgUl,
            sampleCount = list.size
        )
    }

    private fun savePeaksLocked(peakDl: Long, peakDlTs: Long, peakDlName: String, peakUl: Long, peakUlTs: Long) {
        val safeName = sanitize(peakDlName)
        appContext?.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)?.edit()
            ?.putLong(KEY_PEAK_DL, peakDl)
            ?.putLong(KEY_PEAK_DL_TS, peakDlTs)
            ?.putString(KEY_PEAK_DL_NAME, safeName)
            ?.putLong(KEY_PEAK_UL, peakUl)
            ?.putLong(KEY_PEAK_UL_TS, peakUlTs)
            ?.apply()
    }

    private fun sanitize(input: String): String =
        BlackBoxLogger.redactSecrets(
            input.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ').trim()
        ).ifBlank { "Torrent" }.take(64)

    private fun loadFromDisk(file: File): List<SpeedLogEntry> {
        if (!file.exists()) return emptyList()
        return runCatching {
            file.readLines()
                .mapNotNull { line ->
                    val p = line.split(SEP, limit = 10)
                    if (p.size < 10) return@mapNotNull null
                    SpeedLogEntry(
                        id = p[0].toLongOrNull() ?: return@mapNotNull null,
                        timestampMs = p[1].toLongOrNull() ?: return@mapNotNull null,
                        torrentName = p[2],
                        dlBps = p[3].toLongOrNull() ?: 0L,
                        ulBps = p[4].toLongOrNull() ?: 0L,
                        peers = p[5].toIntOrNull() ?: 0,
                        seeds = p[6].toIntOrNull() ?: 0,
                        downloadedBytes = p[7].toLongOrNull() ?: 0L,
                        totalBytes = p[8].toLongOrNull() ?: 0L,
                        note = p[9]
                    )
                }
                .take(MAX_ENTRIES)
        }.getOrDefault(emptyList())
    }

    private fun writeToDisk(list: List<SpeedLogEntry>) {
        val file = logFile ?: return
        runCatching {
            val sb = StringBuilder(list.size * 96)
            for (e in list) {
                sb.append(e.id).append(SEP)
                    .append(e.timestampMs).append(SEP)
                    .append(e.torrentName).append(SEP)
                    .append(e.dlBps).append(SEP)
                    .append(e.ulBps).append(SEP)
                    .append(e.peers).append(SEP)
                    .append(e.seeds).append(SEP)
                    .append(e.downloadedBytes).append(SEP)
                    .append(e.totalBytes).append(SEP)
                    .append(e.note).append('\n')
            }
            file.writeText(sb.toString())
        }
    }
}
