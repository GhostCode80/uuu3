package com.example.torrent

import android.os.StatFs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * Live real-device storage snapshot combining Android [StatFs] physical free bytes on the
 * partition backing the Torrent Sandbox with actual Sandbox disk consumption and the
 * user-configurable OS safety reserve.
 */
data class RealStorageSnapshot(
    val realDeviceFreeBytes: Long = 0L,
    val realDeviceTotalBytes: Long = 0L,
    val sandboxUsedBytes: Long = 0L,
    val sandboxCapBytes: Long = 0L,
    val osSafetyReserveBytes: Long = StorageCapacityMonitor.DEFAULT_OS_SAFETY_RESERVE_BYTES,
    val effectiveSandboxLimitBytes: Long = 0L,
    val realUsableBudgetBytes: Long = 0L,
    val isCappedByDeviceStorage: Boolean = false,
    val isLowRealStoragePaused: Boolean = false,
    val measuredAtMs: Long = 0L
) {
    val osSafetyReserveMb: Int
        get() = (osSafetyReserveBytes / (1024L * 1024L)).toInt()

    val resumeThresholdBytes: Long
        get() = osSafetyReserveBytes + StorageCapacityMonitor.RESUME_HYSTERESIS_BYTES
}

/**
 * Unified real mobile storage enforcer (`StatFs` + Sandbox).
 *
 * Formulas:
 * - `realUsableBudgetBytes = minOf(maxOf(0L, sandboxCapBytes - sandboxUsedBytes), maxOf(0L, realDeviceFreeBytes - osSafetyReserveBytes))`
 * - Pause downloads (`PAUSE_LOW_REAL_STORAGE`) when `realDeviceFreeBytes <= osSafetyReserveBytes`.
 * - Resume downloads automatically once `realDeviceFreeBytes >= osSafetyReserveBytes + 512 MB`.
 */
object StorageCapacityMonitor {
    const val DEFAULT_OS_SAFETY_RESERVE_MB: Int = 1536 // 1.5 GB
    const val DEFAULT_OS_SAFETY_RESERVE_BYTES: Long = DEFAULT_OS_SAFETY_RESERVE_MB * 1024L * 1024L
    const val RESUME_HYSTERESIS_BYTES: Long = 512L * 1024L * 1024L
    val OS_SAFETY_RESERVE_PRESETS_MB: List<Int> = listOf(1024, 1536, 2048, 3072)

    private val _snapshot = MutableStateFlow(RealStorageSnapshot())
    val snapshot: StateFlow<RealStorageSnapshot> = _snapshot.asStateFlow()

    @Volatile
    private var lowRealStoragePaused: Boolean = false

    fun normalizeReserveMb(rawMb: Int): Int {
        return rawMb.coerceIn(512, 8192)
    }

    /**
     * Pure calculation helper so budget clamping and hysteresis can be verified directly
     * in unit tests without requiring a live Android [StatFs] instance.
     */
    fun computeSnapshot(
        realDeviceFreeBytes: Long,
        realDeviceTotalBytes: Long = 0L,
        sandboxUsedBytes: Long,
        sandboxCapBytes: Long,
        osSafetyReserveBytes: Long,
        currentlyPausedForLowRealStorage: Boolean = lowRealStoragePaused,
        measuredAtMs: Long = System.currentTimeMillis()
    ): RealStorageSnapshot {
        val safeFree = realDeviceFreeBytes.coerceAtLeast(0L)
        val safeTotal = realDeviceTotalBytes.coerceAtLeast(safeFree)
        val safeUsed = sandboxUsedBytes.coerceAtLeast(0L)
        val safeCap = sandboxCapBytes.coerceAtLeast(0L)
        val safeReserve = osSafetyReserveBytes.coerceAtLeast(0L)

        val sandboxHeadroom = (safeCap - safeUsed).coerceAtLeast(0L)
        val deviceHeadroom = (safeFree - safeReserve).coerceAtLeast(0L)
        val realUsableBudget = minOf(sandboxHeadroom, deviceHeadroom)
        val effectiveSandboxLimit = minOf(safeCap, safeUsed + deviceHeadroom)
        val cappedByDevice = deviceHeadroom < sandboxHeadroom

        val shouldPause = shouldPauseForLowRealStorage(
            realDeviceFreeBytes = safeFree,
            osSafetyReserveBytes = safeReserve,
            currentlyPaused = currentlyPausedForLowRealStorage
        )

        return RealStorageSnapshot(
            realDeviceFreeBytes = safeFree,
            realDeviceTotalBytes = safeTotal,
            sandboxUsedBytes = safeUsed,
            sandboxCapBytes = safeCap,
            osSafetyReserveBytes = safeReserve,
            effectiveSandboxLimitBytes = effectiveSandboxLimit,
            realUsableBudgetBytes = realUsableBudget,
            isCappedByDeviceStorage = cappedByDevice,
            isLowRealStoragePaused = shouldPause,
            measuredAtMs = measuredAtMs
        )
    }

    /**
     * Applies pause/resume hysteresis:
     * - Pause when `realDeviceFreeBytes <= osSafetyReserveBytes`.
     * - Resume only when `realDeviceFreeBytes >= osSafetyReserveBytes + 512 MB`.
     */
    fun shouldPauseForLowRealStorage(
        realDeviceFreeBytes: Long,
        osSafetyReserveBytes: Long,
        currentlyPaused: Boolean
    ): Boolean {
        val safeFree = realDeviceFreeBytes.coerceAtLeast(0L)
        val safeReserve = osSafetyReserveBytes.coerceAtLeast(0L)
        return if (currentlyPaused) {
            safeFree < (safeReserve + RESUME_HYSTERESIS_BYTES)
        } else {
            safeFree <= safeReserve
        }
    }

    /**
     * Refreshes the live [snapshot] from Android [StatFs] and actual files under [sandboxDir].
     */
    fun refresh(
        sandboxDir: File,
        sandboxCapBytes: Long,
        osSafetyReserveMb: Int,
        measuredSandboxUsedBytes: Long? = null
    ): RealStorageSnapshot {
        val statPath = when {
            sandboxDir.exists() -> sandboxDir.absolutePath
            sandboxDir.parentFile?.exists() == true -> sandboxDir.parentFile!!.absolutePath
            else -> sandboxDir.absolutePath
        }
        val (freeBytes, totalBytes) = runCatching {
            val st = StatFs(statPath)
            st.availableBytes to st.totalBytes
        }.getOrDefault(0L to 0L)
        val usedBytes = measuredSandboxUsedBytes ?: computeDirSizeBytes(sandboxDir)
        val reserveBytes = normalizeReserveMb(osSafetyReserveMb) * 1024L * 1024L
        val next = computeSnapshot(
            realDeviceFreeBytes = freeBytes,
            realDeviceTotalBytes = totalBytes,
            sandboxUsedBytes = usedBytes,
            sandboxCapBytes = sandboxCapBytes,
            osSafetyReserveBytes = reserveBytes,
            currentlyPausedForLowRealStorage = lowRealStoragePaused
        )
        lowRealStoragePaused = next.isLowRealStoragePaused
        _snapshot.value = next
        return next
    }

    fun isLowRealStoragePaused(): Boolean = lowRealStoragePaused

    fun setLowRealStoragePausedForTest(paused: Boolean) {
        lowRealStoragePaused = paused
    }

    fun computeDirSizeBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        var total = 0L
        dir.walkTopDown().forEach { f ->
            if (f.isFile) {
                total += f.length().coerceAtLeast(0L)
            }
        }
        return total
    }

    fun formatGb(bytes: Long): String {
        val gb = bytes.coerceAtLeast(0L).toDouble() / (1024.0 * 1024.0 * 1024.0)
        return if (gb >= 10.0) String.format("%.1f GB", gb) else String.format("%.2f GB", gb)
    }
}
