package com.example.torrent

import com.example.data.TorrentFileEntity
import com.example.data.TorrentFilePriority
import com.example.protocol.TeraBoxCloudProvider
import org.libtorrent4j.Priority

/**
 * Pure, unit-testable file priority planner for the Traditional (Standard BitTorrent) profile.
 *
 * Unlike [SrtfScheduler] (which restricts active downloads to a tight sequential window),
 * [TraditionalScheduler] marks eligible unfinished files as [Priority.DEFAULT] so libtorrent4j
 * downloads multiple files and pieces concurrently using rarest-first selection (unless the user
 * explicitly selects sequential piece order in Traditional settings).
 *
 * When cloud upload + the large-torrent sandbox buffer cap are active AND [AdaptivePolicy.enabled]
 * is true, [TraditionalScheduler] imposes a temporary effective concurrency cap based on sandbox
 * utilization so individual files complete and upload before the sandbox fills:
 * - utilization < lowThreshold (default 60%): max lowLimit (default 6) active files
 * - utilization lowThreshold..highThreshold-ε (default 60–79%): max midLimit (default 2) active files
 * - utilization >= highThreshold (default 80%): max highLimit (default 1) active file
 *
 * The user's configured [Config.maxSimultaneousFiles] is never permanently overwritten; when
 * adaptive protection is disabled or not required by sandbox conditions, unlimited (0) / configured
 * Traditional behavior is preserved.
 *
 * Both profiles share the same hard safety guards:
 * - Padding files, SKIP files, quarantined files, remote-conflict files,
 *   already-downloaded/uploaded/ledger-uploaded files, and >3.95 GB cloud files are IGNORE.
 */
object TraditionalScheduler {

    enum class PressureTier(val label: String) {
        NONE("UNLIMITED"),
        NORMAL("LOW"),
        ELEVATED("MID"),
        HIGH("HIGH")
    }

    data class AdaptivePolicy(
        val enabled: Boolean = true,
        val lowThresholdRatio: Float = 0.60f,
        val highThresholdRatio: Float = 0.80f,
        val lowLimit: Int = 6,
        val midLimit: Int = 2,
        val highLimit: Int = 1
    ) {
        val safeLowThreshold: Float
            get() = lowThresholdRatio.coerceIn(0.10f, 0.90f)

        val safeHighThreshold: Float
            get() = highThresholdRatio.coerceIn(safeLowThreshold, 0.99f)

        val safeLowLimit: Int
            get() = lowLimit.coerceAtLeast(1)

        val safeMidLimit: Int
            get() = midLimit.coerceAtLeast(1)

        val safeHighLimit: Int
            get() = highLimit.coerceAtLeast(1)
    }

    data class EffectiveLimitResolution(
        val configuredMaxFiles: Int,
        val effectiveMaxFiles: Int,
        val adaptiveActive: Boolean,
        val pressureTier: PressureTier,
        val reason: String
    )

    data class Config(
        val maxSimultaneousFiles: Int = 0, // 0 = unlimited (all eligible files concurrently)
        val pieceSelection: PieceSelectionStrategy = PieceSelectionStrategy.RAREST_FIRST,
        val downloadToCloud: Boolean = true,
        val targetIsTeraBox: Boolean = true,
        val skipSidecarMetadata: Boolean = false,
        val isLargeCapActive: Boolean = false,
        val sandboxFillRatio: Float = 0f,
        val adaptivePolicy: AdaptivePolicy = AdaptivePolicy(enabled = false),
        val availableBudgetBytes: Long? = null,
        val hasCompletedUploadBacklog: Boolean = false
    )

    data class Plan(
        val priorities: Array<Priority>,
        val activeFileIndices: Set<Int>,
        val ignoredFileIndices: Set<Int>,
        val eligibleRemainingCount: Int,
        val useSequentialFlag: Boolean,
        val prioritySignature: Int,
        val configuredMaxFiles: Int = 0,
        val effectiveMaxFiles: Int = 0,
        val adaptiveActive: Boolean = false,
        val pressureTier: PressureTier = PressureTier.NONE,
        val sandboxFillRatio: Float = 0f,
        val remainingActiveBytes: Long = 0L,
        val addedActiveIndices: Set<Int> = emptySet(),
        val deselectedActiveIndices: Set<Int> = emptySet(),
        val selectionChanged: Boolean = false,
        val selectionReason: String = "",
        val storageBlocked: Boolean = false,
        val storageBlockedReason: String = ""
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Plan) return false
            return priorities.contentEquals(other.priorities) &&
                activeFileIndices == other.activeFileIndices &&
                ignoredFileIndices == other.ignoredFileIndices &&
                eligibleRemainingCount == other.eligibleRemainingCount &&
                useSequentialFlag == other.useSequentialFlag &&
                prioritySignature == other.prioritySignature &&
                configuredMaxFiles == other.configuredMaxFiles &&
                effectiveMaxFiles == other.effectiveMaxFiles &&
                adaptiveActive == other.adaptiveActive &&
                pressureTier == other.pressureTier &&
                remainingActiveBytes == other.remainingActiveBytes &&
                storageBlocked == other.storageBlocked &&
                storageBlockedReason == other.storageBlockedReason
        }

        override fun hashCode(): Int = prioritySignature
    }

    /**
     * Resolves the temporary effective max simultaneous file count without mutating user settings.
     * Adaptive limiting activates only when cloud upload + large-torrent sandbox cap are active
     * and [policy.enabled] is true.
     */
    fun resolveEffectiveMaxFiles(
        configuredMaxFiles: Int,
        downloadToCloud: Boolean,
        isLargeCapActive: Boolean,
        sandboxFillRatio: Float,
        policy: AdaptivePolicy
    ): EffectiveLimitResolution {
        val cleanConfigured = configuredMaxFiles.coerceAtLeast(0)
        // Treat non-finite fill ratios conservatively as full (1.0f) to prevent runaway concurrency
        val clampedFill = if (sandboxFillRatio.isFinite()) sandboxFillRatio.coerceIn(0f, 1f) else 1f
        if (!policy.enabled || !downloadToCloud || !isLargeCapActive) {
            val reason = when {
                !policy.enabled -> "adaptive disabled"
                !downloadToCloud -> "device-only torrent"
                else -> "sandbox cap inactive"
            }
            return EffectiveLimitResolution(
                configuredMaxFiles = cleanConfigured,
                effectiveMaxFiles = cleanConfigured,
                adaptiveActive = false,
                pressureTier = PressureTier.NONE,
                reason = reason
            )
        }

        val low = policy.safeLowThreshold
        val high = policy.safeHighThreshold
        val (tier, tierLimit) = when {
            clampedFill >= high -> PressureTier.HIGH to policy.safeHighLimit
            clampedFill >= low -> PressureTier.ELEVATED to policy.safeMidLimit
            else -> PressureTier.NORMAL to policy.safeLowLimit
        }

        val effective = if (cleanConfigured > 0) minOf(cleanConfigured, tierLimit) else tierLimit
        val pct = (clampedFill * 100f).toInt()
        val reason = if (cleanConfigured in 1 until tierLimit) {
            "user limit=$cleanConfigured stricter than adaptive ${tier.label}=$tierLimit (${pct}%)"
        } else {
            "adaptive ${tier.label} tier (${pct}%) -> max $effective file(s)"
        }

        return EffectiveLimitResolution(
            configuredMaxFiles = cleanConfigured,
            effectiveMaxFiles = effective,
            adaptiveActive = true,
            pressureTier = tier,
            reason = reason
        )
    }

    /**
     * Computes conservative remaining sandbox budget taking into account:
     * 1. Remaining logical sandbox cap headroom (capBytes - sandboxBytes).
     * 2. Physical filesystem headroom above the OS/app reserve (freeDiskBytes - minFreeReserveBytes).
     * 3. Outstanding in-flight piece write buffer reservation (pendingPieceWriteBytes).
     */
    fun computeAvailableBudgetBytes(
        capBytes: Long,
        sandboxBytes: Long,
        freeDiskBytes: Long,
        minFreeReserveBytes: Long,
        pendingPieceWriteBytes: Long
    ): Long {
        val capHeadroom = (capBytes - sandboxBytes.coerceAtLeast(0L)).coerceAtLeast(0L)
        val diskHeadroom = if (freeDiskBytes == Long.MAX_VALUE) {
            capHeadroom
        } else {
            (freeDiskBytes - minFreeReserveBytes.coerceAtLeast(0L)).coerceAtLeast(0L)
        }
        val safePending = pendingPieceWriteBytes.coerceAtLeast(0L)
        return (minOf(capHeadroom, diskHeadroom) - safePending).coerceAtLeast(0L)
    }

    /**
     * Computes a safe ETA in seconds from remaining bytes and download rate.
     * Returns -1L when speed or remaining bytes do not support a meaningful estimate.
     */
    fun calculateEtaSeconds(remainingBytes: Long, downloadSpeedBps: Long): Long {
        if (remainingBytes <= 0L || downloadSpeedBps <= 0L) return -1L
        return ((remainingBytes + downloadSpeedBps - 1L) / downloadSpeedBps).coerceAtLeast(1L)
    }

    /**
     * Verifies physical file completeness on disk before committing DOWNLOAD_COMPLETE.
     * Explicitly handles 0-byte files.
     */
    fun isPhysicallyComplete(
        exists: Boolean,
        actualLengthBytes: Long,
        expectedSizeBytes: Long
    ): Boolean {
        if (!exists) return false
        return if (expectedSizeBytes == 0L) {
            actualLengthBytes == 0L
        } else {
            actualLengthBytes >= expectedSizeBytes
        }
    }

    /**
     * Computes file priorities for [files] using standard multi-file BitTorrent semantics
     * plus optional adaptive concurrency protection under sandbox pressure.
     */
    fun plan(
        files: List<TorrentFileEntity>,
        uploadedLedgerIndices: Set<Int>,
        config: Config,
        previousActiveIndices: Set<Int> = emptySet()
    ): Plan {
        val clampedFill = if (config.sandboxFillRatio.isFinite()) config.sandboxFillRatio.coerceIn(0f, 1f) else 1f
        val resolution = resolveEffectiveMaxFiles(
            configuredMaxFiles = config.maxSimultaneousFiles,
            downloadToCloud = config.downloadToCloud,
            isLargeCapActive = config.isLargeCapActive,
            sandboxFillRatio = clampedFill,
            policy = config.adaptivePolicy
        )

        if (files.isEmpty()) {
            return Plan(
                priorities = emptyArray(),
                activeFileIndices = emptySet(),
                ignoredFileIndices = emptySet(),
                eligibleRemainingCount = 0,
                useSequentialFlag = config.pieceSelection.usesSequentialFlag,
                prioritySignature = 0,
                configuredMaxFiles = resolution.configuredMaxFiles,
                effectiveMaxFiles = resolution.effectiveMaxFiles,
                adaptiveActive = resolution.adaptiveActive,
                pressureTier = resolution.pressureTier,
                sandboxFillRatio = clampedFill,
                remainingActiveBytes = 0L,
                selectionReason = resolution.reason
            )
        }

        val maxIndex = files.maxOf { it.fileIndex }.coerceIn(0, 100_000).coerceAtLeast((files.size - 1).coerceIn(0, 100_000))
        val priorities = Array(maxIndex + 1) { Priority.IGNORE }
        val eligible = ArrayList<TorrentFileEntity>(files.size)
        val ignored = LinkedHashSet<Int>()

        for (f in files) {
            val idx = f.fileIndex
            if (idx !in priorities.indices) continue
            val stage = f.stageEnum
            val alreadyDone =
                f.cloudUploaded ||
                    idx in uploadedLedgerIndices ||
                    stage.isDownloadDoneOrLater ||
                    (f.sizeBytes > 0L && f.downloadedBytes >= f.sizeBytes)
            val blockedBySafety =
                f.isEffectivePadding ||
                    f.priorityEnum == TorrentFilePriority.SKIP ||
                    f.quarantined ||
                    f.remoteConflict ||
                    (config.downloadToCloud && config.targetIsTeraBox && f.sizeBytes > TeraBoxCloudProvider.MAX_SINGLE_FILE_BYTES) ||
                    (config.skipSidecarMetadata && SrtfScheduler.isSidecarMetadataFile(f.fileName))

            if (alreadyDone || blockedBySafety) {
                priorities[idx] = Priority.IGNORE
                ignored.add(idx)
            } else {
                eligible.add(f)
            }
        }

        val budget = config.availableBudgetBytes?.coerceAtLeast(0L)
        val smallestRemaining = eligible.minOfOrNull { remainingBytes(it) } ?: 0L
        val storageBlocked =
            resolution.adaptiveActive &&
                budget != null &&
                eligible.isNotEmpty() &&
                smallestRemaining > budget

        val effectiveLimit = resolution.effectiveMaxFiles
        val activeIndices = LinkedHashSet<Int>()
        val selected: List<TorrentFileEntity> = when {
            // Genuine recovery path: when no remaining file fits and completed files are waiting
            // to upload/verify/delete, pause selecting new files so uploader drains sandbox space.
            storageBlocked && config.hasCompletedUploadBacklog -> emptyList()
            storageBlocked -> {
                // No completed upload backlog to drain; keep only the single best started/smallest
                // candidate marked so the caller can surface STORAGE_BLOCKED without silently stalling.
                eligible.sortedWith(
                    compareByDescending<TorrentFileEntity> { it.downloadedBytes > 0L }
                        .thenByDescending { it.fileIndex in previousActiveIndices }
                        .thenBy { remainingBytes(it) }
                        .thenByDescending { priorityRank(it.priorityEnum) }
                        .thenBy { it.fileIndex }
                ).take(1)
            }
            effectiveLimit <= 0 || (eligible.size <= effectiveLimit && !(resolution.adaptiveActive && budget != null)) -> eligible
            else -> {
                // Stable selection priority to finish in-flight files and prevent per-tick rotation:
                // 1. Files with downloaded bytes > 0 (never abandon partial progress)
                // 2. Previously active files (prevents unnecessary thrashing when ratios are close)
                // 3. Highest completion ratio (closest to finishing)
                // 4. Smallest remaining bytes (frees sandbox faster)
                // 5. Higher user priority (MAX > HIGH > NORMAL/LOW)
                // 6. fileIndex ascending (deterministic tie-breaker)
                val ranked = eligible.sortedWith(
                    compareByDescending<TorrentFileEntity> { it.downloadedBytes > 0L }
                        .thenByDescending { it.fileIndex in previousActiveIndices }
                        .thenByDescending { completionRatio(it) }
                        .thenBy { remainingBytes(it) }
                        .thenByDescending { priorityRank(it.priorityEnum) }
                        .thenBy { it.fileIndex }
                )
                if (resolution.adaptiveActive && budget != null) {
                    // Proactively reduce concurrency before sandbox exhaustion: only add additional
                    // files beyond the first while their combined remaining bytes stay within budget.
                    val cap = if (effectiveLimit > 0) minOf(effectiveLimit, ranked.size) else ranked.size
                    val picked = ArrayList<TorrentFileEntity>(cap)
                    var reservedBytes = 0L
                    for (candidate in ranked) {
                        if (picked.size >= cap) break
                        val need = remainingBytes(candidate)
                        if (picked.isEmpty() || reservedBytes + need <= budget) {
                            picked.add(candidate)
                            reservedBytes += need
                        }
                    }
                    picked
                } else {
                    ranked.take(effectiveLimit)
                }
            }
        }

        var remainingActiveBytes = 0L
        for (f in selected) {
            val idx = f.fileIndex
            if (idx in priorities.indices) {
                priorities[idx] = when (f.priorityEnum) {
                    TorrentFilePriority.MAX -> Priority.TOP_PRIORITY
                    TorrentFilePriority.HIGH -> Priority.SIX
                    else -> Priority.DEFAULT
                }
                activeIndices.add(idx)
                remainingActiveBytes += remainingBytes(f)
            }
        }

        for (f in eligible) {
            if (f.fileIndex !in activeIndices && f.fileIndex in priorities.indices) {
                priorities[f.fileIndex] = Priority.IGNORE
                ignored.add(f.fileIndex)
            }
        }

        val eligibleIndices = eligible.mapTo(HashSet()) { it.fileIndex }
        val addedIndices = activeIndices - previousActiveIndices
        val deselectedIndices = (previousActiveIndices - activeIndices).intersect(eligibleIndices)
        val selectionChanged = addedIndices.isNotEmpty() || deselectedIndices.isNotEmpty()

        val storageBlockedReason = if (storageBlocked) {
            val needMb = (smallestRemaining + 1024L * 1024L - 1L) / (1024L * 1024L)
            val freeMb = budget / (1024L * 1024L)
            if (config.hasCompletedUploadBacklog) {
                "STORAGE_BLOCKED: smallest remaining file needs ${needMb} MB, ${freeMb} MB available — draining upload backlog"
            } else {
                "STORAGE_BLOCKED: smallest remaining file needs ${needMb} MB, ${freeMb} MB available — no upload backlog to drain (free storage or adjust cap)"
            }
        } else {
            ""
        }

        val finalReason = if (storageBlocked) {
            "${resolution.reason}; $storageBlockedReason"
        } else {
            resolution.reason
        }

        var sig = if (config.pieceSelection.usesSequentialFlag) 17 else 31
        for (p in priorities) {
            sig = 31 * sig + p.swig()
        }

        val effectiveMaxOut = when {
            storageBlocked && config.hasCompletedUploadBacklog -> 0
            storageBlocked -> 1
            resolution.adaptiveActive && budget != null && selected.size < effectiveLimit && eligible.size > selected.size -> selected.size.coerceAtLeast(1)
            else -> resolution.effectiveMaxFiles
        }

        return Plan(
            priorities = priorities,
            activeFileIndices = activeIndices,
            ignoredFileIndices = ignored,
            eligibleRemainingCount = eligible.size,
            useSequentialFlag = config.pieceSelection.usesSequentialFlag,
            prioritySignature = sig,
            configuredMaxFiles = resolution.configuredMaxFiles,
            effectiveMaxFiles = effectiveMaxOut,
            adaptiveActive = resolution.adaptiveActive,
            pressureTier = resolution.pressureTier,
            sandboxFillRatio = clampedFill,
            remainingActiveBytes = remainingActiveBytes,
            addedActiveIndices = addedIndices,
            deselectedActiveIndices = deselectedIndices,
            selectionChanged = selectionChanged,
            selectionReason = finalReason,
            storageBlocked = storageBlocked,
            storageBlockedReason = storageBlockedReason
        )
    }

    private fun completionRatio(file: TorrentFileEntity): Double {
        if (file.sizeBytes <= 0L) return 0.0
        return (file.downloadedBytes.toDouble() / file.sizeBytes.toDouble()).coerceIn(0.0, 1.0)
    }

    private fun remainingBytes(file: TorrentFileEntity): Long {
        if (file.sizeBytes <= 0L) return 0L
        return (file.sizeBytes - file.downloadedBytes).coerceAtLeast(0L)
    }

    private fun priorityRank(priority: TorrentFilePriority): Int = priority.code

    /**
     * Checks whether a single file is eligible to be marked complete and immediately queued for upload
     * in Traditional mode. Note: enforces the same TeraBox >3.95 GB check as Sequential mode.
     */
    fun isFileEligibleForCloudUpload(
        file: TorrentFileEntity,
        downloadToCloud: Boolean,
        targetIsTeraBox: Boolean
    ): Boolean {
        if (!downloadToCloud) return false
        if (file.isEffectivePadding) return false
        if (file.priorityEnum == TorrentFilePriority.SKIP) return false
        if (file.cloudUploaded || file.quarantined || file.remoteConflict) return false
        if (file.stageEnum.isUploadVerifiedOrLater) return false
        if (targetIsTeraBox && file.sizeBytes > TeraBoxCloudProvider.MAX_SINGLE_FILE_BYTES) return false
        return true
    }

    /**
     * Decides whether a completed torrent in Traditional mode should keep seeding or stop.
     */
    fun shouldStopSeedingAfterComplete(
        behavior: TraditionalSeedingBehavior,
        shareRatio: Float,
        ratioLimit: Float
    ): Boolean = when (behavior) {
        TraditionalSeedingBehavior.STOP_AFTER_COMPLETE -> true
        TraditionalSeedingBehavior.SEED_TO_RATIO -> ratioLimit > 0f && shareRatio >= ratioLimit
        TraditionalSeedingBehavior.KEEP_SEEDING -> false
    }
}
