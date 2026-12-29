package com.example.backup

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Durable JSON history log for automatic and manual backup attempts (including failures & skips).
 * Stored inside app-private `filesDir/backups/backup_history.json` (never in cacheDir).
 */
object BackupHistoryStore {
    private const val FILE_NAME = "backup_history.json"
    private const val MAX_ENTRIES = 50
    private val lock = Any()

    private fun historyFile(context: Context): File =
        File(File(context.applicationContext.filesDir, "backups").apply { mkdirs() }, FILE_NAME)

    fun load(context: Context): List<BackupHistoryEntry> = synchronized(lock) {
        val f = historyFile(context)
        if (!f.exists() || f.length() == 0L) return emptyList()
        runCatching {
            val arr = JSONArray(f.readText())
            val out = mutableListOf<BackupHistoryEntry>()
            for (i in 0 until arr.length()) {
                val j = arr.optJSONObject(i) ?: continue
                out.add(
                    BackupHistoryEntry(
                        id = j.optString("id", UUID.randomUUID().toString()),
                        timestampMs = j.optLong("timestampMs", 0L),
                        trigger = runCatching {
                            BackupTrigger.valueOf(j.optString("trigger", BackupTrigger.MANUAL.name))
                        }.getOrDefault(BackupTrigger.MANUAL),
                        status = runCatching {
                            BackupHistoryStatus.valueOf(j.optString("status", BackupHistoryStatus.FAILED.name))
                        }.getOrDefault(BackupHistoryStatus.FAILED),
                        fileName = j.optString("fileName", ""),
                        sizeBytes = j.optLong("sizeBytes", 0L),
                        destination = j.optString("destination", ""),
                        verified = j.optBoolean("verified", false),
                        message = j.optString("message", "")
                    )
                )
            }
            out.sortedByDescending { it.timestampMs }
        }.getOrDefault(emptyList())
    }

    fun append(context: Context, entry: BackupHistoryEntry) = synchronized(lock) {
        val current = load(context).toMutableList()
        current.add(0, entry)
        val trimmed = current.take(MAX_ENTRIES)
        val arr = JSONArray()
        for (item in trimmed) {
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("timestampMs", item.timestampMs)
                    put("trigger", item.trigger.name)
                    put("status", item.status.name)
                    put("fileName", item.fileName)
                    put("sizeBytes", item.sizeBytes)
                    put("destination", item.destination)
                    put("verified", item.verified)
                    put("message", item.message)
                }
            )
        }
        val f = historyFile(context)
        val tmp = File(f.parentFile, "$FILE_NAME.tmp")
        runCatching {
            tmp.writeText(arr.toString(2))
            if (!tmp.renameTo(f)) {
                tmp.copyTo(f, overwrite = true)
                tmp.delete()
            }
        }.onFailure {
            runCatching { tmp.delete() }
        }
    }

    fun clear(context: Context) = synchronized(lock) {
        runCatching { historyFile(context).delete() }
    }
}
