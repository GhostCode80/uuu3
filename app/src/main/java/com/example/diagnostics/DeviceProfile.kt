package com.example.diagnostics

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import java.util.Locale

enum class DeviceTier(val label: String) {
    ULTRA_LIGHT("ULTRA-LIGHT"),
    BALANCED("BALANCED"),
    STANDARD("STANDARD")
}

/**
 * Runtime hardware profile tuned specifically for budget quad-core Android 11 devices
 * such as TECNO Pouvoir 4 (TECNO-LC7, MediaTek Helio A22, 4 cores, 2.78 GB RAM, 29.8 GB eMMC).
 */
data class DeviceProfile(
    val tier: DeviceTier,
    val manufacturer: String,
    val model: String,
    val cpuCores: Int,
    val totalRamBytes: Long,
    val totalStorageBytes: Long,
    val sdkInt: Int,
    val isSystemLowRam: Boolean,
    // Libtorrent 2.x tuning
    val aioThreads: Int,
    val connectionsLimit: Int,
    val ramGuardConnectionsLimit: Int,
    val unchokeSlotsLimit: Int,
    val connectionSpeed: Int,
    val maxOutRequestQueue: Int,
    val maxAllowedInRequestQueue: Int,
    val activeDownloads: Int,
    val activeSeeds: Int,
    val activeLimit: Int,
    val filePoolSize: Int,
    val maxQueuedDiskBytes: Int,
    val sendBufferWatermark: Int,
    val sendBufferLowWatermark: Int,
    val stopTrackerTimeout: Int,
    // Service & UI pressure tuning
    val maxConcurrentUploads: Int,
    val pollIntervalMs: Long,
    val heavyTickEvery: Long,
    val progressThrottleMs: Long,
    val sandboxScanTtlMs: Long,
    val maxSpeedHistory: Int,
    val srtfWindowCap: Int,
    val lowRamTrimBytes: Long,
    val lowDiskFloorBytes: Long,
    val lowDiskResumeBytes: Long,
    val minFreeReserveBytes: Long
) {
    val totalRamGbText: String
        get() = String.format(Locale.US, "%.2f GB", totalRamBytes / (1024.0 * 1024.0 * 1024.0))

    val isAggressiveOem: Boolean
        get() {
            val m = manufacturer.lowercase(Locale.US)
            return m.contains("tecno") || m.contains("infinix") || m.contains("itel") ||
                m.contains("transsion") || m.contains("xiaomi") || m.contains("redmi") ||
                m.contains("poco") || m.contains("oppo") || m.contains("realme") ||
                m.contains("vivo") || m.contains("huawei") || m.contains("honor")
        }

    val isTecnoFamily: Boolean
        get() {
            val m = manufacturer.lowercase(Locale.US)
            return m.contains("tecno") || m.contains("infinix") || m.contains("itel") || m.contains("transsion")
        }

    fun summaryLine(): String =
        "${tier.label} | $manufacturer $model | API $sdkInt | ${cpuCores}c | RAM $totalRamGbText | aio=$aioThreads conn=$connectionsLimit dl=$activeDownloads ul=$maxConcurrentUploads"

    companion object {
        fun detect(context: Context): DeviceProfile {
            val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            val am = runCatching { context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager }.getOrNull()
            val memInfo = ActivityManager.MemoryInfo()
            runCatching { am?.getMemoryInfo(memInfo) }
            val totalRam = if (memInfo.totalMem > 0L) memInfo.totalMem else 3L * 1024L * 1024L * 1024L
            val isSysLowRam = runCatching { am?.isLowRamDevice ?: false }.getOrDefault(false)
            val totalStorage = runCatching {
                val stat = StatFs(context.filesDir.absolutePath)
                stat.totalBytes
            }.getOrDefault(32L * 1024L * 1024L * 1024L)

            val tier = when {
                isSysLowRam || cores <= 4 || totalRam <= 3_400_000_000L -> DeviceTier.ULTRA_LIGHT
                totalRam <= 4_600_000_000L -> DeviceTier.BALANCED
                else -> DeviceTier.STANDARD
            }

            val mfg = Build.MANUFACTURER.orEmpty().ifBlank { "Android" }
            val model = Build.MODEL.orEmpty().ifBlank { Build.DEVICE.orEmpty() }

            return when (tier) {
                DeviceTier.ULTRA_LIGHT -> DeviceProfile(
                    tier = tier,
                    manufacturer = mfg,
                    model = model,
                    cpuCores = cores,
                    totalRamBytes = totalRam,
                    totalStorageBytes = totalStorage,
                    sdkInt = Build.VERSION.SDK_INT,
                    isSystemLowRam = isSysLowRam,
                    aioThreads = 1,
                    connectionsLimit = 60,
                    ramGuardConnectionsLimit = 35,
                    unchokeSlotsLimit = 8,
                    connectionSpeed = 20,
                    maxOutRequestQueue = 80,
                    maxAllowedInRequestQueue = 160,
                    activeDownloads = 1,
                    activeSeeds = 1,
                    activeLimit = 2,
                    filePoolSize = 6,
                    maxQueuedDiskBytes = 512 * 1024,
                    sendBufferWatermark = 64 * 1024,
                    sendBufferLowWatermark = 16 * 1024,
                    stopTrackerTimeout = 1,
                    maxConcurrentUploads = 1,
                    pollIntervalMs = 4000L,
                    heavyTickEvery = 2L,
                    progressThrottleMs = 2000L,
                    sandboxScanTtlMs = 30_000L,
                    maxSpeedHistory = 12,
                    srtfWindowCap = 4,
                    lowRamTrimBytes = 220L * 1024L * 1024L,
                    lowDiskFloorBytes = 768L * 1024L * 1024L,
                    lowDiskResumeBytes = 1280L * 1024L * 1024L,
                    minFreeReserveBytes = 1024L * 1024L * 1024L
                )

                DeviceTier.BALANCED -> DeviceProfile(
                    tier = tier,
                    manufacturer = mfg,
                    model = model,
                    cpuCores = cores,
                    totalRamBytes = totalRam,
                    totalStorageBytes = totalStorage,
                    sdkInt = Build.VERSION.SDK_INT,
                    isSystemLowRam = isSysLowRam,
                    aioThreads = 2,
                    connectionsLimit = 80,
                    ramGuardConnectionsLimit = 45,
                    unchokeSlotsLimit = 10,
                    connectionSpeed = 25,
                    maxOutRequestQueue = 150,
                    maxAllowedInRequestQueue = 300,
                    activeDownloads = 2,
                    activeSeeds = 1,
                    activeLimit = 4,
                    filePoolSize = 8,
                    maxQueuedDiskBytes = 1 * 1024 * 1024,
                    sendBufferWatermark = 128 * 1024,
                    sendBufferLowWatermark = 32 * 1024,
                    stopTrackerTimeout = 1,
                    maxConcurrentUploads = 1,
                    pollIntervalMs = 3000L,
                    heavyTickEvery = 2L,
                    progressThrottleMs = 1000L,
                    sandboxScanTtlMs = 20_000L,
                    maxSpeedHistory = 16,
                    srtfWindowCap = 6,
                    lowRamTrimBytes = 280L * 1024L * 1024L,
                    lowDiskFloorBytes = 768L * 1024L * 1024L,
                    lowDiskResumeBytes = 1280L * 1024L * 1024L,
                    minFreeReserveBytes = 1024L * 1024L * 1024L
                )

                DeviceTier.STANDARD -> DeviceProfile(
                    tier = tier,
                    manufacturer = mfg,
                    model = model,
                    cpuCores = cores,
                    totalRamBytes = totalRam,
                    totalStorageBytes = totalStorage,
                    sdkInt = Build.VERSION.SDK_INT,
                    isSystemLowRam = isSysLowRam,
                    aioThreads = 4,
                    connectionsLimit = 120,
                    ramGuardConnectionsLimit = 60,
                    unchokeSlotsLimit = 12,
                    connectionSpeed = 30,
                    maxOutRequestQueue = 250,
                    maxAllowedInRequestQueue = 500,
                    activeDownloads = 3,
                    activeSeeds = 1,
                    activeLimit = 6,
                    filePoolSize = 12,
                    maxQueuedDiskBytes = 2 * 1024 * 1024,
                    sendBufferWatermark = 256 * 1024,
                    sendBufferLowWatermark = 64 * 1024,
                    stopTrackerTimeout = 2,
                    maxConcurrentUploads = 1,
                    pollIntervalMs = 2000L,
                    heavyTickEvery = 1L,
                    progressThrottleMs = 500L,
                    sandboxScanTtlMs = 10_000L,
                    maxSpeedHistory = 36,
                    srtfWindowCap = 16,
                    lowRamTrimBytes = 350L * 1024L * 1024L,
                    lowDiskFloorBytes = 512L * 1024L * 1024L,
                    lowDiskResumeBytes = 1024L * 1024L * 1024L,
                    minFreeReserveBytes = 768L * 1024L * 1024L
                )
            }
        }

        data class LiveStats(
            val availRamBytes: Long,
            val totalRamBytes: Long,
            val isLowMemory: Boolean,
            val freeStorageBytes: Long,
            val totalStorageBytes: Long
        )

        fun readLiveStats(context: Context): LiveStats {
            val am = runCatching { context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager }.getOrNull()
            val memInfo = ActivityManager.MemoryInfo()
            runCatching { am?.getMemoryInfo(memInfo) }
            val freeDisk = runCatching { context.filesDir.usableSpace }.getOrDefault(0L)
            val totalDisk = runCatching {
                StatFs(context.filesDir.absolutePath).totalBytes
            }.getOrDefault(0L)
            return LiveStats(
                availRamBytes = memInfo.availMem,
                totalRamBytes = memInfo.totalMem,
                isLowMemory = memInfo.lowMemory,
                freeStorageBytes = freeDisk,
                totalStorageBytes = totalDisk
            )
        }
    }
}
