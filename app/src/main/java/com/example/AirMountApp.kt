package com.example

import android.app.Application
import com.example.data.AirMountDatabase
import com.example.data.PreferencesRepository
import com.example.diagnostics.AppEventLogger
import com.example.diagnostics.BlackBoxCategory
import com.example.diagnostics.BlackBoxLogger
import com.example.diagnostics.DeviceProfile
import com.example.diagnostics.DiagnosticEventNames
import com.example.diagnostics.DiagnosticOutcome
import com.example.diagnostics.DiagnosticSeverity
import com.example.diagnostics.DownloadSpeedLogger
import com.example.diagnostics.EventCategory
import com.example.diagnostics.EventLevel
import com.example.diagnostics.SystemTelemetryMonitor
import com.example.protocol.LruStreamingCache
import com.example.protocol.OfflineCacheManager
import com.example.protocol.TransferEngine
import com.example.workers.ServiceWatchdogWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class AirMountApp : Application() {
    val deviceProfile: DeviceProfile by lazy { DeviceProfile.detect(this) }
    val database: AirMountDatabase by lazy { AirMountDatabase.getInstance(this) }
    val preferencesRepository: PreferencesRepository by lazy { PreferencesRepository(this) }
    val cacheManager: OfflineCacheManager by lazy { OfflineCacheManager(this) }
    @Volatile
    private var lruCacheInitialized = false

    val lruStreamingCache: LruStreamingCache by lazy {
        lruCacheInitialized = true
        LruStreamingCache(this)
    }
    val transferEngine: TransferEngine by lazy {
        TransferEngine(this, database.driveDao(), database.transferDao(), cacheManager)
    }

    @Volatile
    var uiCacheTrimCallback: (() -> Unit)? = null

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        AppEventLogger.init(this)
        BlackBoxLogger.init(this)
        DownloadSpeedLogger.init(this)
        com.example.torrent.DataSyncQuotaTracker.init(this)
        SystemTelemetryMonitor.start(this)
        com.example.protocol.TeraBoxCloudProvider.tempCacheDir = cacheDir
        ServiceWatchdogWorker.schedule(this)
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                BlackBoxLogger.logCrashSync(this, thread.name, throwable)
                AppEventLogger.logCrashSync(this, thread.name, throwable)
                val crashFile = java.io.File(filesDir, "last_crash.txt")
                val sw = java.io.StringWriter()
                throwable.printStackTrace(java.io.PrintWriter(sw))
                val entry = "[${java.util.Date()}] thread=${thread.name}\n${sw.toString().take(12_000)}\n"
                crashFile.writeText(entry)
            }
            defaultHandler?.uncaughtException(thread, throwable)
        }
        appScope.launch {
            com.example.protocol.TeraBoxCloudProvider.cleanupStaleTempFiles()
            runCatching {
                val cutoff = System.currentTimeMillis() - 5 * 60 * 1000L
                cacheDir.listFiles()?.forEach { f ->
                    if (f.isFile && f.name.startsWith("airmount_xfer_") && f.name.endsWith(".tmp") && f.lastModified() < cutoff) {
                        f.delete()
                    }
                }
            }
            AppEventLogger.importLastCrashFileIfPresent(this@AirMountApp)
            AppEventLogger.recordPreviousExitReason(this@AirMountApp)
            val live = DeviceProfile.readLiveStats(this@AirMountApp)
            val freeRamMb = live.availRamBytes / (1024L * 1024L)
            val freeDiskGb = String.format(java.util.Locale.US, "%.1f", live.freeStorageBytes / (1024.0 * 1024.0 * 1024.0))
            val primaryAbi = android.os.Build.SUPPORTED_ABIS.joinToString(",")
            AppEventLogger.info(
                EventCategory.SYSTEM,
                "App started: ${deviceProfile.summaryLine()} | ABI=$primaryAbi | freeRAM=${freeRamMb}MB freeDisk=${freeDiskGb}GB"
            )
            BlackBoxLogger.logStructured(
                eventName = DiagnosticEventNames.APP_PROCESS_STARTED,
                severity = DiagnosticSeverity.INFO,
                category = BlackBoxCategory.SYSTEM,
                component = "APP_LIFECYCLE",
                operation = "process_start",
                outcome = DiagnosticOutcome.SUCCESS,
                message = "Process started sdk=${android.os.Build.VERSION.SDK_INT} abi=$primaryAbi freeRam=${freeRamMb}MB freeDisk=${freeDiskGb}GB",
                meta = mapOf(
                    "sdk" to android.os.Build.VERSION.SDK_INT,
                    "free_ram_mb" to freeRamMb,
                    "free_disk_gb" to freeDiskGb,
                    "tier" to deviceProfile.tier.name
                )
            )
            com.example.backup.ProfileBackupManager.cleanupInterruptedBackups(this@AirMountApp)
            runCatching {
                com.example.workers.AutoSyncCoordinator.runLaunchSanitizationIfNeeded(this@AirMountApp)
            }
            runCatching {
                val prefs = preferencesRepository.preferences.first()
                BlackBoxLogger.applyConfig(
                    enabled = prefs.diagLoggingEnabled,
                    detailLevel = DiagnosticSeverity.fromStored(prefs.diagDetailLevel),
                    retentionMb = prefs.diagMaxStorageMb
                )
                BlackBoxLogger.logStructured(
                    eventName = DiagnosticEventNames.APP_CONFIGURATION_LOADED,
                    severity = DiagnosticSeverity.INFO,
                    category = BlackBoxCategory.SYSTEM,
                    component = "APP_LIFECYCLE",
                    operation = "load_config",
                    outcome = DiagnosticOutcome.SUCCESS,
                    message = "Config loaded: diagEnabled=${prefs.diagLoggingEnabled} level=${prefs.diagDetailLevel} maxMb=${prefs.diagMaxStorageMb}",
                    meta = mapOf(
                        "diag_enabled" to prefs.diagLoggingEnabled,
                        "diag_level" to prefs.diagDetailLevel,
                        "diag_max_mb" to prefs.diagMaxStorageMb,
                        "max_concurrent_uploads" to prefs.maxConcurrentUploads,
                        "auto_backup" to prefs.autoBackupEnabled
                    )
                )
                val freq = com.example.backup.BackupFrequency.fromStored(prefs.autoBackupFrequency)
                com.example.backup.BackupWorker.ensureScheduled(this@AirMountApp, prefs.autoBackupEnabled, freq)
                if (prefs.autoBackupEnabled && prefs.nextBackupTimestampMs <= 0L) {
                    preferencesRepository.setNextBackupTimestampMs(
                        com.example.backup.BackupWorker.computeNextEstimateMs(System.currentTimeMillis(), freq)
                    )
                }
            }.onFailure { err ->
                BlackBoxLogger.logStructured(
                    eventName = DiagnosticEventNames.APP_CONFIGURATION_SAVE_FAILED,
                    severity = DiagnosticSeverity.WARN,
                    category = BlackBoxCategory.SYSTEM,
                    component = "APP_LIFECYCLE",
                    operation = "load_config",
                    outcome = DiagnosticOutcome.FAILURE,
                    errorClass = err::class.java.simpleName,
                    message = "Failed loading preferences: ${err::class.java.simpleName}"
                )
            }
            AirMountDatabase.seedDefaultDriveIfEmpty(this@AirMountApp, database)
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level != TRIM_MEMORY_UI_HIDDEN) {
            SystemTelemetryMonitor.logTrimMemory(this, level)
        }
        val liveMem = runCatching {
            val live = DeviceProfile.readLiveStats(this)
            val pssBytes = SystemTelemetryMonitor.readProcessPssBytes()
            val pssMb = if (pssBytes > 0L) pssBytes / (1024L * 1024L) else -1L
            val availMb = live.availRamBytes / (1024L * 1024L)
            val totalMb = live.totalRamBytes / (1024L * 1024L)
            val nativeMb = android.os.Debug.getNativeHeapAllocatedSize() / (1024L * 1024L)
            Triple(availMb, pssMb, Pair(totalMb, nativeMb))
        }.getOrNull()
        val availMb = liveMem?.first ?: -1L
        val pssMb = liveMem?.second ?: -1L
        val totalMb = liveMem?.third?.first ?: -1L
        val nativeMb = liveMem?.third?.second ?: -1L
        val genuinePressure = availMb in 1L..349L || pssMb >= 400L

        // TRIM_MEMORY_UI_HIDDEN (20) is normal when pressing Home or switching apps — not a low-RAM error!
        when (level) {
            TRIM_MEMORY_RUNNING_CRITICAL, TRIM_MEMORY_COMPLETE -> {
                // Lightweight immediate UI cache drop; never block the main thread
                runCatching { uiCacheTrimCallback?.invoke() }
                com.example.protocol.TeraBoxCloudProvider.clearDisposableCaches()
                com.example.protocol.TeraBoxCloudProvider.evictIdleConnections()
                com.example.workers.UploadScheduler.onMemoryTrim(
                    level = level,
                    availRamMb = availMb,
                    pssMb = pssMb,
                    nativeHeapMb = nativeMb,
                    totalRamMb = totalMb
                )
                val logLevel = if (genuinePressure) EventLevel.ERROR else EventLevel.WARN
                AppEventLogger.logMemoryThrottled(
                    logLevel,
                    "System memory trim (level=$level, avail=${availMb}MB, pss=${pssMb}MB, native=${nativeMb}MB, pressure=$genuinePressure)"
                )
                if (lruCacheInitialized) {
                    appScope.launch { runCatching { lruStreamingCache.clear() } }
                }
            }
            TRIM_MEMORY_RUNNING_LOW, TRIM_MEMORY_MODERATE -> {
                runCatching { uiCacheTrimCallback?.invoke() }
                com.example.protocol.TeraBoxCloudProvider.clearDisposableCaches()
                com.example.protocol.TeraBoxCloudProvider.evictIdleConnections()
                com.example.workers.UploadScheduler.onMemoryTrim(
                    level = level,
                    availRamMb = availMb,
                    pssMb = pssMb,
                    nativeHeapMb = nativeMb,
                    totalRamMb = totalMb
                )
                val logLevel = if (genuinePressure) EventLevel.WARN else EventLevel.INFO
                AppEventLogger.logMemoryThrottled(
                    logLevel,
                    "System low memory trim (level=$level, avail=${availMb}MB, pss=${pssMb}MB, native=${nativeMb}MB)"
                )
                if (lruCacheInitialized) {
                    appScope.launch { runCatching { lruStreamingCache.evictIfOverLimit(32L * 1024L * 1024L) } }
                }
            }
            TRIM_MEMORY_BACKGROUND -> {
                runCatching { uiCacheTrimCallback?.invoke() }
                com.example.protocol.TeraBoxCloudProvider.clearDisposableCaches()
                com.example.protocol.TeraBoxCloudProvider.evictIdleConnections()
                if (lruCacheInitialized) {
                    appScope.launch { runCatching { lruStreamingCache.clear() } }
                }
            }
        }
    }
}
