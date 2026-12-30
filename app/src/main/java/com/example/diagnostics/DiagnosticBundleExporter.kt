package com.example.diagnostics

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import com.example.BuildConfig
import com.example.data.AppPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class DiagnosticBundleResult(
    val fileName: String,
    val sizeBytes: Long,
    val entryCount: Int,
    val logFileCount: Int,
    val manifestSha256: String,
    val summaryPreview: String
)

/**
 * Offline, user-initiated Diagnostic Bundle ZIP exporter.
 *
 * Packages ONLY redacted logs, summary, safe environment metadata, non-secret configuration,
 * separated metrics, error/recovery summaries, manifest.json, and integrity/sha256.json.
 * Never includes media files, torrent payloads, credentials, passwords, URIs, or account IDs.
 */
object DiagnosticBundleExporter {

    fun suggestedFileName(nowMs: Long = System.currentTimeMillis()): String {
        val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.US).format(Date(nowMs))
        return "UKUploader2_Diagnostics_$stamp.zip"
    }

    suspend fun buildPreviewSummary(context: Context, prefs: AppPreferences): DiagnosticsReport =
        DiagnosticsAnalyzer.analyze(context, prefs)

    suspend fun exportToUri(
        context: Context,
        prefs: AppPreferences,
        destUri: Uri
    ): Result<DiagnosticBundleResult> = withContext(Dispatchers.IO) {
        runCatching {
            val out = context.contentResolver.openOutputStream(destUri)
                ?: throw IllegalStateException("Unable to open destination file for writing")
            out.use { stream ->
                writeBundleToStream(context, prefs, stream, suggestedFileName())
            }
        }
    }

    suspend fun exportToFile(
        context: Context,
        prefs: AppPreferences,
        targetZip: File
    ): Result<DiagnosticBundleResult> = withContext(Dispatchers.IO) {
        runCatching {
            targetZip.parentFile?.mkdirs()
            val staging = File(targetZip.parentFile ?: context.filesDir, "${targetZip.name}.staging")
            try {
                val res = FileOutputStream(staging).use { fos ->
                    writeBundleToStream(context, prefs, fos, targetZip.name)
                }
                if (targetZip.exists()) targetZip.delete()
                if (!staging.renameTo(targetZip)) {
                    staging.copyTo(targetZip, overwrite = true)
                    staging.delete()
                }
                res
            } catch (e: Exception) {
                runCatching { staging.delete() }
                throw e
            }
        }
    }

    internal suspend fun writeBundleToStream(
        context: Context,
        prefs: AppPreferences,
        outputStream: OutputStream,
        fileName: String,
        extraLogFiles: List<File> = emptyList()
    ): DiagnosticBundleResult {
        val nowMs = System.currentTimeMillis()
        val report = DiagnosticsAnalyzer.analyze(context, prefs)
        val stats = BlackBoxLogger.statsSnapshot(context)
        val checksums = linkedMapOf<String, String>()
        val entriesWritten = ArrayList<String>()

        var bytesWrittenCount = 0L
        val countingStream = object : OutputStream() {
            override fun write(b: Int) {
                outputStream.write(b)
                bytesWrittenCount++
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                outputStream.write(b, off, len)
                bytesWrittenCount += len.toLong()
            }
            override fun flush() = outputStream.flush()
            override fun close() = outputStream.close()
        }

        ZipOutputStream(BufferedOutputStream(countingStream)).use { zos ->
            fun putBytes(entryPath: String, bytes: ByteArray) {
                val safePath = entryPath.trimStart('/').replace('\\', '/')
                require(!safePath.contains("..")) { "Invalid zip entry path" }
                zos.putNextEntry(ZipEntry(safePath))
                zos.write(bytes)
                zos.closeEntry()
                checksums[safePath] = sha256Hex(bytes)
                entriesWritten.add(safePath)
            }

            fun putTextRedacted(entryPath: String, text: String) {
                putBytes(entryPath, DiagnosticRedactor.redact(text).toByteArray(Charsets.UTF_8))
            }

            // 1. Redacted JSONL log files (re-redacted line by line for defense-in-depth)
            val logFiles = (BlackBoxLogger.getAllSessionFiles(context) + extraLogFiles)
                .distinctBy { it.name }
                .sortedByDescending { it.lastModified() }
                .take(8)
            var logFileCount = 0
            for (lf in logFiles) {
                if (!lf.exists() || !lf.isFile) continue
                val sanitizedContent = runCatching {
                    val sb = StringBuilder()
                    lf.bufferedReader(Charsets.UTF_8).useLines { lines ->
                        lines.forEach { line ->
                            if (line.isNotBlank()) {
                                sb.append(DiagnosticRedactor.redact(line)).append('\n')
                            }
                        }
                    }
                    sb.toString()
                }.getOrDefault("")
                putBytes("logs/${lf.name}", sanitizedContent.toByteArray(Charsets.UTF_8))
                logFileCount++
            }

            // Also include tail of compact app_events.log if present
            val appEventsFile = File(context.filesDir, "app_events.log")
            if (appEventsFile.exists() && appEventsFile.isFile) {
                val tail = runCatching {
                    appEventsFile.readLines().takeLast(240).joinToString("\n")
                }.getOrDefault("")
                putTextRedacted("logs/app_events.log", tail)
            }

            // 2. Human-readable diagnostic summary
            putTextRedacted("summary/diagnostics_summary.txt", report.summaryText)

            // 3. Structured environment metadata (NO unique device IDs)
            val envJson = JSONObject().apply {
                put("app_name", "UK Uploader 2")
                put("version_name", resolveAppVersion(context))
                put("build_type", if (BuildConfig.DEBUG) "debug" else "release")
                put("android_sdk", Build.VERSION.SDK_INT)
                put("android_release", Build.VERSION.RELEASE ?: "unknown")
                put("device_manufacturer", Build.MANUFACTURER ?: "unknown")
                put("device_model", Build.MODEL ?: "unknown")
                put("supported_abis", JSONArray(Build.SUPPORTED_ABIS?.toList() ?: emptyList<String>()))
                put("room_schema_version", DiagnosticSchema.ROOM_SCHEMA_VERSION)
                put("event_schema_version", DiagnosticSchema.EVENT_SCHEMA_VERSION)
                put("bundle_schema_version", DiagnosticSchema.BUNDLE_SCHEMA_VERSION)
                put("session_id", DiagnosticCorrelation.processSessionId)
                put("exported_at_utc", DiagnosticCorrelation.utcIsoString(nowMs))
            }
            putBytes("metadata/environment.json", envJson.toString(2).toByteArray(Charsets.UTF_8))

            // 4. Non-secret configuration snapshot (NO passwords, cookies, URIs, or proxy auth)
            val cfgJson = JSONObject().apply {
                put("event_schema_version", DiagnosticSchema.EVENT_SCHEMA_VERSION)
                put("room_schema_version", DiagnosticSchema.ROOM_SCHEMA_VERSION)
                put("logging", JSONObject().apply {
                    put("enabled", prefs.diagLoggingEnabled)
                    put("detail_level", prefs.diagDetailLevel)
                    put("retention_limit_mb", prefs.diagMaxStorageMb)
                })
                put("upload_scheduler", JSONObject().apply {
                    put("max_concurrent_uploads", prefs.maxConcurrentUploads)
                    put("upload_bandwidth_limit_kbps", prefs.uploadBandwidthLimitKbps)
                    put("auto_replace_incomplete_uploads", prefs.autoReplaceIncompleteUploads)
                    put("auto_verify_identical_remote_files", prefs.autoVerifyIdenticalRemoteFiles)
                    put("saf_staging_budget_mb", prefs.safStagingBudgetMb)
                })
                put("torrent_watchdog", JSONObject().apply {
                    put("engine_profile", prefs.torrentEngineProfile)
                    put("auto_restart_stalled", prefs.autoRestartStalled)
                    put("stall_min_speed_kbps", prefs.stallMinSpeedKbps)
                    put("stall_check_interval_sec", prefs.stallCheckIntervalSec)
                    put("stall_pause_duration_sec", prefs.stallPauseDurationSec)
                    put("stall_grace_period_sec", prefs.stallGracePeriodSec)
                    put("sandbox_limit_mode", prefs.sandboxLimitMode)
                    put("torrent_sandbox_cap_mb", prefs.torrentSandboxCapMb)
                })
                put("backup", JSONObject().apply {
                    put("auto_backup_enabled", prefs.autoBackupEnabled)
                    put("auto_backup_frequency", prefs.autoBackupFrequency)
                    put("auto_backup_max_retained", prefs.autoBackupMaxRetained)
                    put("auto_backup_include_diagnostics", prefs.autoBackupIncludeDiagnostics)
                    put("auto_backup_encrypt", prefs.autoBackupEncrypt)
                    put("has_saf_destination_configured", prefs.autoBackupDestinationUri.isNotBlank())
                })
            }
            putBytes("metadata/config.json", cfgJson.toString(2).toByteArray(Charsets.UTF_8))

            // 5. Safe storage, memory & separated 7-metric byte counters
            val rt = Runtime.getRuntime()
            val freeStorageMb = runCatching { context.filesDir.usableSpace / (1024L * 1024L) }.getOrDefault(-1L)
            val metricsJson = JSONObject().apply {
                put("java_heap_used_mb", (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L))
                put("java_heap_max_mb", rt.maxMemory() / (1024L * 1024L))
                put("free_storage_mb", freeStorageMb)
                put("logs_folder_bytes", stats.storageUsedBytes)
                put("logger_stats", JSONObject().apply {
                    put("total_recorded", stats.totalRecorded)
                    put("warnings", stats.warningCount)
                    put("errors", stats.errorCount)
                    put("critical", stats.criticalCount)
                    put("dropped_events", stats.droppedEvents)
                    put("dropped_debug_events", stats.droppedDebugEvents)
                    put("corrupted_lines_recovered", stats.corruptedLinesRecovered)
                })
                put("separated_transfer_metrics", report.separatedMetrics.toJson())
                put("performance", JSONObject().apply {
                    put("avg_download_bps", report.avgDownloadBps)
                    put("peak_download_bps", report.peakDownloadBps)
                    put("avg_upload_bps", report.avgUploadBps)
                    put("peak_upload_bps", report.peakUploadBps)
                    put("transfer_p95_ms", report.transferP95Ms)
                    put("server_resp_p95_ms", report.serverRespP95Ms)
                    put("storage_read_p95_ms", report.storageReadP95Ms)
                    put("merge_p95_ms", report.mergeP95Ms)
                    put("session_create_p95_ms", report.sessionCreateP95Ms)
                    put("max_queue_wait_ms", report.maxQueueWaitMs)
                    put("retry_count", report.retryCount)
                })
            }
            putBytes("metadata/metrics.json", metricsJson.toString(2).toByteArray(Charsets.UTF_8))

            // 6. Recent error & recovery summary
            val errSummary = JSONObject().apply {
                put("total_events_scanned", report.totalEventsScanned)
                put("warning_count", report.warningCount)
                put("error_count", report.errorCount)
                put("critical_count", report.criticalCount)
                put("session_failure_count", report.sessionFailureCount)
                put("saf_staging_failure_count", report.safStagingFailureCount)
                put("checkpoint_recovery_count", report.checkpointRecoveryCount)
                put("errno_31355_count", report.errno31355Count)
                put("http_429_or_5xx_count", report.http429Or5xxCount)
                put("socket_timeout_count", report.socketTimeoutCount)
                put("top_error_categories", JSONObject().apply {
                    report.topErrorCategories.forEach { (k, v) -> put(k, v) }
                })
                put("recent_failures", JSONArray(report.recentFailures.map { DiagnosticRedactor.redact(it) }))
                put("recent_interruptions", JSONArray().apply {
                    BlackBoxLogger.interruptions.value.take(25).forEach { rec ->
                        put(JSONObject().apply {
                            put("category", rec.category.name)
                            put("subsystem", rec.subsystem)
                            put("prev_state", rec.previousState)
                            put("new_state", rec.newState)
                            put("root_cause", DiagnosticRedactor.redact(rec.rootCause))
                            put("recovery_action", rec.recoveryAction)
                            put("recovery_result", rec.recoveryResult)
                            put("duration_ms", rec.durationMs)
                        })
                    }
                })
            }
            putBytes("summary/errors_and_recoveries.json", errSummary.toString(2).toByteArray(Charsets.UTF_8))

            // 7. SHA-256 checksums for every content file
            val shaJson = JSONObject()
            checksums.forEach { (k, v) -> shaJson.put(k, v) }
            val shaBytes = shaJson.toString(2).toByteArray(Charsets.UTF_8)
            zos.putNextEntry(ZipEntry("integrity/sha256.json"))
            zos.write(shaBytes)
            zos.closeEntry()
            val shaEntryHash = sha256Hex(shaBytes)
            checksums["integrity/sha256.json"] = shaEntryHash
            entriesWritten.add("integrity/sha256.json")

            // 8. Export manifest
            val manifestJson = JSONObject().apply {
                put("bundle_schema_version", DiagnosticSchema.BUNDLE_SCHEMA_VERSION)
                put("event_schema_version", DiagnosticSchema.EVENT_SCHEMA_VERSION)
                put("room_schema_version", DiagnosticSchema.ROOM_SCHEMA_VERSION)
                put("exported_at_utc", DiagnosticCorrelation.utcIsoString(nowMs))
                put("file_name", fileName)
                put("log_file_count", logFileCount)
                put("entry_count", entriesWritten.size + 1)
                put("sha256_index_hash", shaEntryHash)
                put("entries", JSONArray(entriesWritten))
                put("privacy_redacted", true)
            }
            val manifestBytes = manifestJson.toString(2).toByteArray(Charsets.UTF_8)
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write(manifestBytes)
            zos.closeEntry()
            val manifestHash = sha256Hex(manifestBytes)

            Triple(entriesWritten.size + 1, logFileCount, manifestHash)
        }.let { (entryCount, logFileCount, manifestHash) ->
            return DiagnosticBundleResult(
                fileName = fileName,
                sizeBytes = bytesWrittenCount,
                entryCount = entryCount,
                logFileCount = logFileCount,
                manifestSha256 = manifestHash,
                summaryPreview = report.summaryText
            )
        }
    }

    private fun resolveAppVersion(context: Context): String {
        return runCatching {
            val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            pi.versionName ?: "1.0"
        }.getOrDefault("1.0")
    }

    internal fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append(String.format(Locale.US, "%02x", b))
        return sb.toString()
    }
}
