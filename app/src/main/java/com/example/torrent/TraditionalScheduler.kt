package com.example.torrent

import com.example.data.FileLifecycleStage
import com.example.data.TorrentFileEntity
import com.example.data.TorrentFilePriority
import com.example.protocol.TeraBoxCloudProvider
import org.libtorrent4j.Priority

/**
 * Pure, unit-testable file priority planner for the Traditional (Standard BitTorrent) profile.
 *
 * Unlike [SrtfScheduler] (which restricts active downloads to a tight sequential window),
 * [TraditionalScheduler] marks all eligible unfinished files as [Priority.DEFAULT] so libtorrent4j
 * downloads multiple files and pieces concurrently using rarest-first selection (unless the user
 * explicitly selects sequential piece order in Traditional settings).
 *
 * When [maxSimultaneousFiles] > 0, it caps active simultaneous files to that limit, always
 * keeping already-partially-downloaded files active first so live profile switches never abandon
 * in-flight progress.
 *
 * Both profiles share the same hard safety guards:
 * - Padding files, SKIP files, quarantined files, remote-conflict files,
 *   already-downloaded/uploaded/ledger-uploaded files, and >3.95 GB cloud files are IGNORE.
 */
object TraditionalScheduler {

    data class Config(
        val maxSimultaneousFiles: Int = 0, // 0 = unlimited (all eligible files concurrently)
        val pieceSelection: PieceSelectionStrategy = PieceSelectionStrategy.RAREST_FIRST,
        val downloadToCloud: Boolean = true,
        val targetIsTeraBox: Boolean = true,
        val skipSidecarMetadata: Boolean = false
    )

    data class Plan(
        val priorities: Array<Priority>,
        val activeFileIndices: Set<Int>,
        val ignoredFileIndices: Set<Int>,
        val eligibleRemainingCount: Int,
        val useSequentialFlag: Boolean,
        val prioritySignature: Int
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Plan) return false
            return priorities.contentEquals(other.priorities) &&
                activeFileIndices == other.activeFileIndices &&
                ignoredFileIndices == other.ignoredFileIndices &&
                eligibleRemainingCount == other.eligibleRemainingCount &&
                useSequentialFlag == other.useSequentialFlag &&
                prioritySignature == other.prioritySignature
        }

        override fun hashCode(): Int = prioritySignature
    }

    /**
     * Computes file priorities for [files] using standard multi-file BitTorrent semantics.
     */
    fun plan(
        files: List<TorrentFileEntity>,
        uploadedLedgerIndices: Set<Int>,
        config: Config
    ): Plan {
        if (files.isEmpty()) {
            return Plan(
                priorities = emptyArray(),
                activeFileIndices = emptySet(),
                ignoredFileIndices = emptySet(),
                eligibleRemainingCount = 0,
                useSequentialFlag = config.pieceSelection.usesSequentialFlag,
                prioritySignature = 0
            )
        }

        val maxIndex = files.maxOf { it.fileIndex }.coerceAtLeast(files.size - 1)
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

        val activeIndices = LinkedHashSet<Int>()
        val selected: List<TorrentFileEntity> = if (config.maxSimultaneousFiles <= 0 || eligible.size <= config.maxSimultaneousFiles) {
            eligible
        } else {
            // Preserve in-flight progress first (highest downloaded bytes / progress ratio), then fileIndex.
            eligible.sortedWith(
                compareByDescending<TorrentFileEntity> { it.downloadedBytes > 0L }
                    .thenByDescending { if (it.sizeBytes > 0L) it.downloadedBytes.toDouble() / it.sizeBytes.toDouble() else 0.0 }
                    .thenByDescending { it.priorityEnum == TorrentFilePriority.HIGH }
                    .thenBy { it.fileIndex }
            ).take(config.maxSimultaneousFiles)
        }

        for (f in selected) {
            val idx = f.fileIndex
            if (idx in priorities.indices) {
                priorities[idx] = when (f.priorityEnum) {
                    TorrentFilePriority.MAX -> Priority.TOP_PRIORITY
                    TorrentFilePriority.HIGH -> Priority.SIX
                    else -> Priority.DEFAULT
                }
                activeIndices.add(idx)
            }
        }

        for (f in eligible) {
            if (f.fileIndex !in activeIndices && f.fileIndex in priorities.indices) {
                priorities[f.fileIndex] = Priority.IGNORE
                ignored.add(f.fileIndex)
            }
        }

        var sig = if (config.pieceSelection.usesSequentialFlag) 17 else 31
        for (p in priorities) {
            sig = 31 * sig + p.swig()
        }

        return Plan(
            priorities = priorities,
            activeFileIndices = activeIndices,
            ignoredFileIndices = ignored,
            eligibleRemainingCount = eligible.size,
            useSequentialFlag = config.pieceSelection.usesSequentialFlag,
            prioritySignature = sig
        )
    }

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
