package com.example.torrent

import java.util.Locale

enum class SandboxLimitMode {
    AUTOMATIC,
    MANUAL;

    companion object {
        fun fromStored(raw: String?): SandboxLimitMode = when (raw?.trim()?.uppercase(Locale.US)) {
            MANUAL.name -> MANUAL
            else -> AUTOMATIC
        }
    }
}

enum class SandboxPressureLevel(val label: String) {
    HEALTHY("Healthy"),
    ELEVATED("Moderate"),
    HIGH("Pressure"),
    CRITICAL("Critical")
}

data class SafeHeadroomValidation(
    val effectiveReserveBytes: Long,
    val isClampedToFloor: Boolean,
    val exceedsAvailablePhysicalStorage: Boolean,
    val exceedsTotalStorage: Boolean,
    val warningMessage: String? = null
)

/**
 * Real-time, unified view of sandbox storage consumption, physical device capacity,
 * user configuration, safety reserves, and effective scheduler budget.
 */
data class SandboxStorageSnapshot(
    val mode: SandboxLimitMode = SandboxLimitMode.MANUAL,
    val totalPhoneStorageBytes: Long = 0L,
    val availablePhysicalStorageBytes: Long = 0L,
    val currentSandboxUsageBytes: Long = 0L,
    val configuredLimitBytes: Long = SandboxStoragePolicy.DEFAULT_MANUAL_LIMIT_BYTES,
    val existingSafetyLimitBytes: Long = SandboxStoragePolicy.LARGE_TORRENT_DEFAULT_CAP_BYTES,
    val physicalStorageSafeLimitBytes: Long = 0L,
    val effectiveLimitBytes: Long = SandboxStoragePolicy.DEFAULT_MANUAL_LIMIT_BYTES,
    val protectedReserveBytes: Long = SandboxStoragePolicy.MIN_FLOOR_BYTES,
    val mandatorySafetyFloorBytes: Long = SandboxStoragePolicy.MIN_FLOOR_BYTES,
    val pendingPieceWriteBytes: Long = 0L,
    val selectedRemainingBytes: Long = 0L,
    val remainingSandboxCapacityBytes: Long = 0L,
    val pauseThresholdBytes: Long = SandboxStoragePolicy.LARGE_TORRENT_DEFAULT_CAP_BYTES,
    val resumeThresholdBytes: Long = SandboxStoragePolicy.LARGE_TORRENT_RESUME_BYTES,
    val isLargeTorrentCapActive: Boolean = false,
    val cappedBySafetyLimit: Boolean = false,
    val cappedByPhysicalStorage: Boolean = false,
    val isConfiguredLimitPhysicallySafe: Boolean = true,
    val isBelowCurrentUsage: Boolean = false,
    val pressureLevel: SandboxPressureLevel = SandboxPressureLevel.HEALTHY,
    val explanation: String = ""
) {
    val utilizationRatio: Float
        get() = if (effectiveLimitBytes > 0L) {
            (currentSandboxUsageBytes.toFloat() / effectiveLimitBytes.toFloat()).coerceIn(0f, 1f)
        } else 1f
}

/**
 * Pure, deterministic policy calculator shared by TorrentCloudService, ViewModel,
 * TraditionalScheduler, and unit tests.
 */
object SandboxStoragePolicy {
    const val GIB = 1024L * 1024L * 1024L
    const val MIB = 1024L * 1024L

    const val MIN_FLOOR_BYTES = 1L * GIB
    const val MIN_SAFE_HEADROOM_MB = 768
    const val MAX_SAFE_HEADROOM_MB = 20480
    const val MIN_MANUAL_LIMIT_MB = 1024
    const val MAX_MANUAL_LIMIT_MB = 20480
    const val DEFAULT_MANUAL_LIMIT_BYTES = 6656L * MIB // 6.5 GB general default
    const val LARGE_TORRENT_THRESHOLD_BYTES = 5L * GIB // 5 GB
    const val LARGE_TORRENT_DEFAULT_CAP_BYTES = 2L * GIB // 2 GB default soft cap for large cloud torrents
    const val LARGE_TORRENT_RESUME_BYTES = 1600L * MIB // ~1.6 GB (80% of 2 GB)

    /**
     * Dynamically calculates a safe Automatic sandbox limit from phone storage & reserves.
     * Reserves physical headroom for OS/app stability and defaults large cloud torrents
     * to the proven 2 GB streaming buffer.
     */
    fun computeAutoLimitBytes(
        totalPhoneStorageBytes: Long,
        availablePhysicalStorageBytes: Long,
        currentSandboxUsageBytes: Long,
        protectedReserveBytes: Long,
        hasLargeCloudTorrent: Boolean
    ): Long {
        val safeReserve = protectedReserveBytes.coerceAtLeast(0L)
        val safeSandbox = currentSandboxUsageBytes.coerceAtLeast(0L)
        val physicalPool = if (availablePhysicalStorageBytes == Long.MAX_VALUE) {
            if (totalPhoneStorageBytes > 0L) {
                (totalPhoneStorageBytes / 3L).coerceIn(MIN_FLOOR_BYTES, MAX_MANUAL_LIMIT_MB.toLong() * MIB)
            } else {
                DEFAULT_MANUAL_LIMIT_BYTES
            }
        } else {
            (availablePhysicalStorageBytes.coerceAtLeast(0L) + safeSandbox - safeReserve).coerceAtLeast(0L)
        }
        val dynamicTarget = if (physicalPool <= MIN_FLOOR_BYTES) {
            physicalPool
        } else {
            // Use up to 60% of the safe disposable pool so users retain comfortable free space
            (physicalPool * 60L / 100L)
                .coerceAtLeast(minOf(MIN_FLOOR_BYTES, physicalPool))
                .coerceAtMost(MAX_MANUAL_LIMIT_MB.toLong() * MIB)
        }
        return if (hasLargeCloudTorrent) {
            minOf(dynamicTarget, LARGE_TORRENT_DEFAULT_CAP_BYTES)
        } else {
            dynamicTarget
        }
    }

    /**
     * Resolves the active Safe Headroom (protected reserve) in bytes.
     * - When [configuredSafeHeadroomMb] <= 0 (unset/default), returns the existing
     *   mandatory device-profile reserve untouched.
     * - When set by the user, enforces [mandatoryFloorBytes] as an unbreakable floor so
     *   the user setting can never disable physical storage protection.
     */
    fun resolveProtectedReserveBytes(
        configuredSafeHeadroomMb: Int,
        mandatoryFloorBytes: Long = MIN_FLOOR_BYTES
    ): Long {
        val safeFloor = mandatoryFloorBytes.coerceAtLeast(0L)
        if (configuredSafeHeadroomMb <= 0) return safeFloor
        val requestedBytes = configuredSafeHeadroomMb.toLong()
            .coerceAtMost(MAX_SAFE_HEADROOM_MB.toLong()) * MIB
        return maxOf(requestedBytes, safeFloor)
    }

    /**
     * Validates a requested Safe Headroom value (MB) against the mandatory physical
     * safety floor and current phone storage capacity.
     */
    fun validateSafeHeadroom(
        configuredSafeHeadroomMb: Int,
        mandatoryFloorBytes: Long,
        availablePhysicalStorageBytes: Long,
        totalPhoneStorageBytes: Long = 0L
    ): SafeHeadroomValidation {
        val safeFloor = mandatoryFloorBytes.coerceAtLeast(0L)
        val isDefault = configuredSafeHeadroomMb <= 0
        val requestedBytes = if (isDefault) safeFloor else configuredSafeHeadroomMb.toLong().coerceAtMost(MAX_SAFE_HEADROOM_MB.toLong()) * MIB
        val isClampedToFloor = !isDefault && requestedBytes < safeFloor
        val effectiveReserve = maxOf(requestedBytes, safeFloor)
        val exceedsTotal = totalPhoneStorageBytes > 0L && effectiveReserve >= totalPhoneStorageBytes
        val exceedsFree = availablePhysicalStorageBytes != Long.MAX_VALUE &&
            availablePhysicalStorageBytes > 0L &&
            effectiveReserve > availablePhysicalStorageBytes
        val warning = when {
            isClampedToFloor ->
                "Minimum mandatory safety floor enforced (${formatGbTrim(safeFloor)})."
            exceedsTotal ->
                "Safe Headroom exceeds total phone storage (${formatGb(totalPhoneStorageBytes)})."
            exceedsFree ->
                "Exceeds current free phone storage (${formatGb(availablePhysicalStorageBytes)}). Downloads will pause safely until space is freed."
            else -> null
        }
        return SafeHeadroomValidation(
            effectiveReserveBytes = effectiveReserve,
            isClampedToFloor = isClampedToFloor,
            exceedsAvailablePhysicalStorage = exceedsFree,
            exceedsTotalStorage = exceedsTotal,
            warningMessage = warning
        )
    }

    /**
     * Computes the authoritative [SandboxStorageSnapshot] enforcing:
     * `effectiveLimit = min(userLimit, existingSafetyLimit, physicalStorageSafeLimit)`
     * while preserving existing 2 GB large-torrent defaults in Automatic mode and allowing
     * explicit Manual user configuration to remain strictly fixed regardless of phone free space.
     */
    fun computeSnapshot(
        mode: SandboxLimitMode,
        manualLimitMb: Int,
        totalPhoneStorageBytes: Long,
        availablePhysicalStorageBytes: Long,
        currentSandboxUsageBytes: Long,
        protectedReserveBytes: Long,
        pendingPieceWriteBytes: Long = 0L,
        selectedRemainingBytes: Long = 0L,
        hasLargeCloudTorrent: Boolean = false,
        mandatorySafetyFloorBytes: Long = MIN_FLOOR_BYTES
    ): SandboxStorageSnapshot {
        val safeSandbox = currentSandboxUsageBytes.coerceAtLeast(0L)
        val safeFloor = mandatorySafetyFloorBytes.coerceAtLeast(0L)
        val safeReserve = maxOf(protectedReserveBytes.coerceAtLeast(0L), 0L)
        val safePending = pendingPieceWriteBytes.coerceAtLeast(0L)
        val safeSelectedRemaining = selectedRemainingBytes.coerceAtLeast(0L)
        val safeTotal = totalPhoneStorageBytes.coerceAtLeast(0L)

        val physicalStorageSafeLimit = if (availablePhysicalStorageBytes == Long.MAX_VALUE) {
            MAX_MANUAL_LIMIT_MB.toLong() * MIB
        } else {
            (availablePhysicalStorageBytes.coerceAtLeast(0L) + safeSandbox - safeReserve).coerceAtLeast(0L)
        }

        val maxAllowedSoftCap = MAX_MANUAL_LIMIT_MB.toLong() * MIB
        val manualBytes = manualLimitMb.coerceIn(MIN_MANUAL_LIMIT_MB, MAX_MANUAL_LIMIT_MB).toLong() * MIB

        val userLimitBytes = when (mode) {
            SandboxLimitMode.AUTOMATIC -> computeAutoLimitBytes(
                totalPhoneStorageBytes = safeTotal,
                availablePhysicalStorageBytes = availablePhysicalStorageBytes,
                currentSandboxUsageBytes = safeSandbox,
                protectedReserveBytes = safeReserve,
                hasLargeCloudTorrent = hasLargeCloudTorrent
            )
            SandboxLimitMode.MANUAL -> manualBytes
        }

        // Preserve 2 GB large-torrent default in Automatic mode; allow explicit Manual configuration
        // to adjust the soft cap while remaining bounded by physical storage and reserves.
        val existingSafetyLimit = when {
            hasLargeCloudTorrent && mode == SandboxLimitMode.AUTOMATIC -> LARGE_TORRENT_DEFAULT_CAP_BYTES
            else -> maxAllowedSoftCap
        }

        val effectiveLimit = minOf(userLimitBytes, existingSafetyLimit, physicalStorageSafeLimit).coerceAtLeast(0L)
        val cappedBySafety = hasLargeCloudTorrent && mode == SandboxLimitMode.AUTOMATIC &&
            existingSafetyLimit < userLimitBytes && existingSafetyLimit <= physicalStorageSafeLimit
        val cappedByPhysical = availablePhysicalStorageBytes != Long.MAX_VALUE &&
            physicalStorageSafeLimit < minOf(userLimitBytes, existingSafetyLimit)

        val isLargeCapActive = hasLargeCloudTorrent
        val pauseThreshold = when {
            effectiveLimit <= 0L -> 0L
            isLargeCapActive -> effectiveLimit
            else -> (effectiveLimit * 92L) / 100L
        }
        val resumeThreshold = when {
            effectiveLimit <= 0L -> 0L
            isLargeCapActive && effectiveLimit == LARGE_TORRENT_DEFAULT_CAP_BYTES -> LARGE_TORRENT_RESUME_BYTES
            else -> (effectiveLimit * 80L) / 100L
        }

        val logicalRemaining = (effectiveLimit - safeSandbox).coerceAtLeast(0L)
        val physicalRemaining = if (availablePhysicalStorageBytes == Long.MAX_VALUE) {
            logicalRemaining
        } else {
            (availablePhysicalStorageBytes.coerceAtLeast(0L) - safeReserve).coerceAtLeast(0L)
        }
        val remainingCapacity = (minOf(logicalRemaining, physicalRemaining) - safePending).coerceAtLeast(0L)

        val ratio = if (effectiveLimit > 0L) (safeSandbox.toFloat() / effectiveLimit.toFloat()) else 1f
        val diskCriticallyLow = availablePhysicalStorageBytes != Long.MAX_VALUE &&
            availablePhysicalStorageBytes < safeReserve
        val isConfiguredSafe = !cappedByPhysical && !diskCriticallyLow
        val pressure = when {
            diskCriticallyLow || remainingCapacity == 0L || (effectiveLimit > 0L && safeSandbox >= effectiveLimit) ->
                SandboxPressureLevel.CRITICAL
            ratio >= 0.85f || (isLargeCapActive && pauseThreshold > 0L && safeSandbox >= pauseThreshold) ->
                SandboxPressureLevel.HIGH
            ratio >= 0.65f -> SandboxPressureLevel.ELEVATED
            else -> SandboxPressureLevel.HEALTHY
        }

        val belowCurrentUsage = effectiveLimit < safeSandbox
        val explanation = when {
            diskCriticallyLow ->
                "Free phone storage is below Safe Headroom (${formatGb(safeReserve)}). Saved limit (${formatGb(userLimitBytes)}) is kept; downloads pause safely."
            cappedByPhysical ->
                "Saved limit (${formatGb(userLimitBytes)}) is kept, but effective limit is temporarily reduced to ${formatGb(effectiveLimit)} to protect ${formatGb(safeReserve)} Safe Headroom."
            cappedBySafety ->
                "Automatic mode applies the 2.0 GB large-torrent streaming buffer to keep uploads moving."
            belowCurrentUsage ->
                "Current usage exceeds the new limit. Existing and partial downloads are kept intact; new downloads wait for space."
            mode == SandboxLimitMode.AUTOMATIC ->
                "Automatically scaled from available phone storage while keeping ${formatGb(safeReserve)} reserved."
            hasLargeCloudTorrent && effectiveLimit > LARGE_TORRENT_DEFAULT_CAP_BYTES ->
                "Fixed manual allocation (${formatGb(userLimitBytes)}) active with ${formatGb(safeReserve)} Safe Headroom."
            else ->
                "Fixed manual allocation (${formatGb(userLimitBytes)}) active with ${formatGb(safeReserve)} Safe Headroom."
        }

        return SandboxStorageSnapshot(
            mode = mode,
            totalPhoneStorageBytes = safeTotal,
            availablePhysicalStorageBytes = if (availablePhysicalStorageBytes == Long.MAX_VALUE) 0L else availablePhysicalStorageBytes.coerceAtLeast(0L),
            currentSandboxUsageBytes = safeSandbox,
            configuredLimitBytes = userLimitBytes,
            existingSafetyLimitBytes = existingSafetyLimit,
            physicalStorageSafeLimitBytes = physicalStorageSafeLimit,
            effectiveLimitBytes = effectiveLimit,
            protectedReserveBytes = safeReserve,
            mandatorySafetyFloorBytes = safeFloor,
            pendingPieceWriteBytes = safePending,
            selectedRemainingBytes = safeSelectedRemaining,
            remainingSandboxCapacityBytes = remainingCapacity,
            pauseThresholdBytes = pauseThreshold,
            resumeThresholdBytes = resumeThreshold,
            isLargeTorrentCapActive = isLargeCapActive,
            cappedBySafetyLimit = cappedBySafety,
            cappedByPhysicalStorage = cappedByPhysical,
            isConfiguredLimitPhysicallySafe = isConfiguredSafe,
            isBelowCurrentUsage = belowCurrentUsage,
            pressureLevel = pressure,
            explanation = explanation
        )
    }

    /**
     * Strict PAUSED_CAP recovery rule: NEVER resumes solely because the upload backlog is empty.
     * Always verifies recalculated sandbox headroom AND physical free storage above the
     * protected reserve plus pending piece-write buffer.
     */
    fun canResumeFromPausedCap(
        snapshot: SandboxStorageSnapshot,
        criticallyLowDisk: Boolean,
        hasRamHold: Boolean,
        freeDiskBytesAvailable: Long = snapshot.availablePhysicalStorageBytes
    ): Boolean {
        if (criticallyLowDisk || hasRamHold) return false
        if (snapshot.effectiveLimitBytes <= 0L) return false
        val physicalSafe = freeDiskBytesAvailable == Long.MAX_VALUE ||
            freeDiskBytesAvailable >= (snapshot.protectedReserveBytes + snapshot.pendingPieceWriteBytes)
        if (!physicalSafe) return false
        return snapshot.currentSandboxUsageBytes <= snapshot.resumeThresholdBytes
    }

    fun formatGb(bytes: Long): String {
        val gb = bytes.coerceAtLeast(0L).toDouble() / GIB.toDouble()
        return String.format(Locale.US, "%.2f GB", gb)
    }

    fun formatGbTrim(bytes: Long): String {
        val gb = bytes.coerceAtLeast(0L).toDouble() / GIB.toDouble()
        val formatted = String.format(Locale.US, "%.2f", gb).trimEnd('0').trimEnd('.')
        return "$formatted GB"
    }
}
