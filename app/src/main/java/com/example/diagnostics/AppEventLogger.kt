package com.example.diagnostics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

enum class EventLevel(val tag: String) {
    INFO("INFO"),
    WARN("WARN"),
    ERROR("ERROR")
}

enum class EventCategory(val label: String) {
    SYSTEM("System"),
    MEMORY("Memory"),
    STORAGE("Storage"),
    TORRENT("Torrent"),
    TORRENT_WATCHDOG("TORRENT_WATCHDOG"),
    SEQUENTIAL_ENGINE("SEQUENTIAL_ENGINE"),
    TRADITIONAL_ENGINE("TRADITIONAL_ENGINE"),
    ADAPTIVE_SCHEDULER("ADAPTIVE_SCHEDULER"),
    SANDBOX_PRESSURE("SANDBOX_PRESSURE"),
    FILE_SELECTION("FILE_SELECTION"),
    PROFILE_SWITCH("PROFILE_SWITCH"),
    FILE_COMPLETION("FILE_COMPLETION"),
    UPLOAD_SCHEDULER("UPLOAD_SCHEDULER"),
    SANDBOX_STORAGE("SANDBOX_STORAGE"),
    REMOTE_VERIFY("REMOTE_VERIFY"),
    SAFE_DELETE("SAFE_DELETE"),
    CLOUD("Cloud"),
    SAF_STAGING("SAF_STAGING"),
    CHECKPOINT("CHECKPOINT"),
    BACKUP("BACKUP"),
    NETWORK("NETWORK"),
    UI_ACTION("UI_ACTION"),
    CRASH("Crash"),
    EXIT("Exit")
}

data class AppEvent(
    val id: Long,
    val timestampMs: Long,
    val level: EventLevel,
    val category: EventCategory,
    val message: String
) {
    fun formattedLine(): String {
        val ts = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date(timestampMs))
        return "[$ts] [${level.tag}] [${category.label.uppercase(Locale.US)}] $message"
    }
}

/**
 * Ultra-lightweight, ring-buffered, file-backed event log (no Room/SQLite churn on eMMC 5.1 flash).
 * Keeps strictly the newest 240 events (~64 KB max) and never logs credentials, cookies, or tokens.
 */
object AppEventLogger {
    private const val FILE_NAME = "app_events.log"
    private const val LAST_EXIT_TS_PREF = "diag_prefs"
    private const val KEY_LAST_EXIT_TS = "last_recorded_exit_ts"
    private const val MAX_EVENTS = 240
    private const val FIELD_SEP = "\t"

    private val lock = Any()
    private val idCounter = AtomicLong(1L)
    private var logFile: File? = null
    private var initialized = false
    private var lastLowMemLogMs = 0L

    private val _events = MutableStateFlow<List<AppEvent>>(emptyList())
    val events: StateFlow<List<AppEvent>> = _events.asStateFlow()

    fun init(context: Context) {
        synchronized(lock) {
            if (initialized) return
            initialized = true
            val file = File(context.applicationContext.filesDir, FILE_NAME)
            logFile = file
            val loaded = loadFromDisk(file)
            val maxId = loaded.maxOfOrNull { it.id } ?: 0L
            idCounter.set(maxId + 1L)
            _events.value = loaded
        }
    }

    fun log(level: EventLevel, category: EventCategory, message: String) {
        val redacted = BlackBoxLogger.redactSecrets(message)
        val cleanMsg = redacted.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ').trim().take(280)
        if (cleanMsg.isEmpty()) return
        val entry = AppEvent(
            id = idCounter.getAndIncrement(),
            timestampMs = System.currentTimeMillis(),
            level = level,
            category = category,
            message = cleanMsg
        )
        synchronized(lock) {
            val current = _events.value
            val updated = ArrayList<AppEvent>(minOf(current.size + 1, MAX_EVENTS))
            updated.add(entry)
            val copyCount = minOf(current.size, MAX_EVENTS - 1)
            for (i in 0 until copyCount) {
                updated.add(current[i])
            }
            _events.value = updated
            writeToDisk(updated)
        }
    }

    fun info(category: EventCategory, message: String) = log(EventLevel.INFO, category, message)
    fun warn(category: EventCategory, message: String) = log(EventLevel.WARN, category, message)
    fun error(category: EventCategory, message: String) = log(EventLevel.ERROR, category, message)

    fun logMemoryThrottled(level: EventLevel, message: String, minIntervalMs: Long = 30_000L) {
        val now = System.currentTimeMillis()
        if (now - lastLowMemLogMs < minIntervalMs) return
        lastLowMemLogMs = now
        log(level, EventCategory.MEMORY, message)
    }

    fun logCrashSync(context: Context, threadName: String, throwable: Throwable) {
        runCatching {
            if (logFile == null) {
                logFile = File(context.applicationContext.filesDir, FILE_NAME)
            }
            val msg = "Uncaught on $threadName: ${throwable::class.java.simpleName}: ${throwable.message ?: "no message"}"
            log(EventLevel.ERROR, EventCategory.CRASH, msg)
        }
    }

    fun importLastCrashFileIfPresent(context: Context) {
        runCatching {
            val crashFile = File(context.filesDir, "last_crash.txt")
            if (!crashFile.exists() || crashFile.length() == 0L) return
            val content = crashFile.readText().take(2400)
            val firstLine = content.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
            val secondLine = content.lineSequence().drop(1).firstOrNull { it.isNotBlank() }.orEmpty()
            val summary = listOf(firstLine, secondLine).filter { it.isNotBlank() }.joinToString(" | ")
            if (summary.isNotBlank()) {
                error(EventCategory.CRASH, "Previous crash: $summary")
            }
            crashFile.delete()
        }
    }

    /**
     * On Android 11 (API 30+), reads why the OS terminated our process last time
     * (e.g., REASON_LOW_MEMORY, REASON_CRASH_NATIVE, REASON_ANR, REASON_USER_REQUESTED).
     */
    fun recordPreviousExitReason(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val prefs = context.getSharedPreferences(LAST_EXIT_TS_PREF, Context.MODE_PRIVATE)
            val lastSeenTs = prefs.getLong(KEY_LAST_EXIT_TS, 0L)
            val reasons = am.getHistoricalProcessExitReasons(context.packageName, 0, 5)
            val newest = reasons.maxByOrNull { it.timestamp } ?: return
            if (newest.timestamp <= lastSeenTs) return
            prefs.edit().putLong(KEY_LAST_EXIT_TS, newest.timestamp).apply()

            val reasonLabel = when (newest.reason) {
                ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY (Android LMK killed app)"
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE (native engine fault)"
                ApplicationExitInfo.REASON_CRASH -> "CRASH (unhandled exception)"
                ApplicationExitInfo.REASON_ANR -> "ANR (app unresponsive)"
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
                ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED (swiped/closed)"
                ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
                ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
                ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED (${newest.status})"
                ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
                ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INIT_FAILURE"
                else -> "OTHER (${newest.reason})"
            }
            val pssMb = newest.pss / 1024L
            val rssMb = newest.rss / 1024L
            val desc = newest.description?.take(100).orEmpty()
            val detail = buildString {
                append("Last exit: ").append(reasonLabel)
                if (pssMb > 0L || rssMb > 0L) append(" | PSS=${pssMb}MB RSS=${rssMb}MB")
                if (desc.isNotBlank()) append(" | ").append(desc)
            }
            val level = when (newest.reason) {
                ApplicationExitInfo.REASON_LOW_MEMORY,
                ApplicationExitInfo.REASON_CRASH_NATIVE,
                ApplicationExitInfo.REASON_CRASH,
                ApplicationExitInfo.REASON_ANR,
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> EventLevel.ERROR
                ApplicationExitInfo.REASON_SIGNALED -> EventLevel.WARN
                else -> EventLevel.INFO
            }
            log(level, EventCategory.EXIT, detail)
        }
    }

    fun clear() {
        synchronized(lock) {
            _events.value = emptyList()
            runCatching { logFile?.writeText("") }
        }
    }

    fun formatAllForExport(deviceSummary: String): String = buildString {
        appendLine("Water Drive Live Event Log")
        appendLine(deviceSummary)
        appendLine("----------------------------------------")
        val list = _events.value
        if (list.isEmpty()) {
            appendLine("(no events recorded)")
        } else {
            list.forEach { appendLine(it.formattedLine()) }
        }
    }

    private fun loadFromDisk(file: File): List<AppEvent> {
        if (!file.exists()) return emptyList()
        return runCatching {
            file.readLines()
                .mapNotNull { line ->
                    val parts = line.split(FIELD_SEP, limit = 5)
                    if (parts.size < 5) return@mapNotNull null
                    val id = parts[0].toLongOrNull() ?: return@mapNotNull null
                    val ts = parts[1].toLongOrNull() ?: return@mapNotNull null
                    val lvl = runCatching { EventLevel.valueOf(parts[2]) }.getOrDefault(EventLevel.INFO)
                    val cat = runCatching { EventCategory.valueOf(parts[3]) }.getOrDefault(EventCategory.SYSTEM)
                    AppEvent(id, ts, lvl, cat, parts[4])
                }
                .take(MAX_EVENTS)
        }.getOrDefault(emptyList())
    }

    private fun writeToDisk(events: List<AppEvent>) {
        val file = logFile ?: return
        runCatching {
            val sb = StringBuilder(events.size * 96)
            for (e in events) {
                sb.append(e.id).append(FIELD_SEP)
                    .append(e.timestampMs).append(FIELD_SEP)
                    .append(e.level.name).append(FIELD_SEP)
                    .append(e.category.name).append(FIELD_SEP)
                    .append(e.message).append('\n')
            }
            file.writeText(sb.toString())
        }
    }
}
