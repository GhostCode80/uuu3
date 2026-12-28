package com.example.data

/**
 * Persistent dual download/upload progress metrics for a single torrent,
 * computed strictly from Room records (torrent_files, torrent_task_ledger, transfers)
 * so values never drop after local file deletion or app restarts.
 */
data class TorrentProgressMetrics(
    val torrentId: String,
    val totalEligibleFiles: Int = 0,
    val downloadedFiles: Int = 0,
    val uploadedFiles: Int = 0,
    val pendingFiles: Int = 0,
    val failedFiles: Int = 0,
    val conflictFiles: Int = 0,
    val totalEligibleBytes: Long = 0L,
    val downloadedBytes: Long = 0L,
    val uploadedBytes: Long = 0L,
    val dlFilePercent: Float = 0f,
    val dlBytePercent: Float = 0f,
    val ulFilePercent: Float = 0f,
    val ulBytePercent: Float = 0f,
    val activeFileName: String = "",
    val activeStage: FileLifecycleStage = FileLifecycleStage.DISCOVERED,
    val activeFileProgress: Float = 0f,
    val liveDownloadingFileName: String = "",
    val liveDownloadingProgress: Float = 0f,
    val liveUploadingFileName: String = "",
    val liveUploadingProgress: Float = 0f,
    val liveUploadingCount: Int = 0,
    val waitingUploadCount: Int = 0,
    val usesLedgerFallback: Boolean = false
) {
    val dlByteFraction: Float get() = (dlBytePercent / 100f).coerceIn(0f, 1f)
    val ulByteFraction: Float get() = (ulBytePercent / 100f).coerceIn(0f, 1f)
    val dlFileFraction: Float get() = (dlFilePercent / 100f).coerceIn(0f, 1f)
    val ulFileFraction: Float get() = (ulFilePercent / 100f).coerceIn(0f, 1f)
}

/**
 * Aggregated persistent progress across all torrents for the Dashboard and Active Task Banner.
 */
data class DashboardProgressSummary(
    val totalFiles: Int = 0,
    val downloadedFiles: Int = 0,
    val uploadedFiles: Int = 0,
    val pendingFiles: Int = 0,
    val failedFiles: Int = 0,
    val conflictFiles: Int = 0,
    val totalBytes: Long = 0L,
    val downloadedBytes: Long = 0L,
    val uploadedBytes: Long = 0L,
    val dlFilePercent: Float = 0f,
    val dlBytePercent: Float = 0f,
    val ulFilePercent: Float = 0f,
    val ulBytePercent: Float = 0f,
    val activeTorrentId: String = "",
    val activeTorrentName: String = "",
    val activeFileName: String = "",
    val activeStage: FileLifecycleStage = FileLifecycleStage.DISCOVERED,
    val activeFileProgress: Float = 0f,
    val activeTorrentOverallProgress: Float = 0f,
    val activeTaskCount: Int = 0,
    val waitingUploadCount: Int = 0,
    val liveDownloadingCount: Int = 0,
    val liveUploadingCount: Int = 0
) {
    val hasActiveTask: Boolean get() = activeTorrentId.isNotBlank()
    val dlByteFraction: Float get() = (dlBytePercent / 100f).coerceIn(0f, 1f)
    val ulByteFraction: Float get() = (ulBytePercent / 100f).coerceIn(0f, 1f)
}

/**
 * Computes exact, clamped (0..100%) download and upload metrics from Room state.
 * Excludes BitTorrent padding files and user-skipped files. Never double counts bytes
 * and handles 0 eligible files and zero-byte files safely.
 */
fun computeTorrentProgressMetrics(
    torrent: TorrentEntity,
    files: List<TorrentFileEntity>,
    ledgerRows: List<TorrentTaskLedgerEntity> = emptyList(),
    transfers: List<TransferEntity> = emptyList()
): TorrentProgressMetrics {
    val ledgerByIdx = ledgerRows.associateBy { it.fileIndex }
    val activeTransfersBySourceName = transfers
        .filter { it.statusEnum == TransferStatus.RUNNING || it.statusEnum == TransferStatus.QUEUED }
        .associateBy { it.sourcePath }

    // If torrent_files are missing (e.g., before re-sync after restart) fall back to durable ledger rows.
    if (files.isEmpty()) {
        val eligibleLedger = ledgerRows.filterNot {
            isBitTorrentPaddingFile(it.relativePath, it.relativePath.substringAfterLast('/'))
        }
        if (eligibleLedger.isEmpty()) {
            val fallbackDlFrac = torrent.progress.coerceIn(0f, 1f)
            val fallbackDlBytes = if (torrent.totalBytes > 0L) {
                torrent.downloadedBytes.coerceIn(0L, torrent.totalBytes)
            } else 0L
            val fallbackUlFrac = if (torrent.downloadToCloud && torrent.stateEnum == TorrentState.COMPLETED) {
                1f
            } else if (torrent.totalBytes > 0L) {
                (torrent.uploadedToCloudBytes.toFloat() / torrent.totalBytes.toFloat()).coerceIn(0f, 1f)
            } else 0f
            return TorrentProgressMetrics(
                torrentId = torrent.id,
                totalEligibleBytes = torrent.totalBytes.coerceAtLeast(0L),
                downloadedBytes = fallbackDlBytes,
                uploadedBytes = torrent.uploadedToCloudBytes.coerceIn(0L, torrent.totalBytes.coerceAtLeast(0L)),
                dlBytePercent = fallbackDlFrac * 100f,
                ulBytePercent = fallbackUlFrac * 100f,
                activeFileName = if (torrent.stateEnum == TorrentState.METADATA) "Fetching metadata…" else "",
                activeStage = when (torrent.stateEnum) {
                    TorrentState.DOWNLOADING -> FileLifecycleStage.DOWNLOADING
                    TorrentState.UPLOADING -> FileLifecycleStage.UPLOADING
                    TorrentState.COMPLETED -> FileLifecycleStage.COMPLETED
                    TorrentState.ERROR -> FileLifecycleStage.FAILED
                    else -> FileLifecycleStage.DISCOVERED
                },
                activeFileProgress = fallbackDlFrac,
                usesLedgerFallback = false
            )
        }

        val totalFiles = eligibleLedger.size
        var dlFiles = 0
        var ulFiles = 0
        var failedFiles = 0
        var totalBytes = 0L
        var dlBytes = 0L
        var ulBytes = 0L

        for (row in eligibleLedger) {
            val sz = row.sizeBytes.coerceAtLeast(0L)
            totalBytes += sz
            when (row.statusEnum) {
                LedgerFileStatus.UPLOADED -> {
                    dlFiles++
                    ulFiles++
                    dlBytes += sz
                    ulBytes += sz
                }
                LedgerFileStatus.FAILED -> failedFiles++
                LedgerFileStatus.DOWNLOADING, LedgerFileStatus.PENDING -> Unit
            }
        }
        val pendingFiles = (totalFiles - ulFiles - failedFiles).coerceAtLeast(0)
        val dlFilePct = if (totalFiles > 0) (dlFiles * 100f / totalFiles).coerceIn(0f, 100f) else 0f
        val ulFilePct = if (totalFiles > 0) (ulFiles * 100f / totalFiles).coerceIn(0f, 100f) else 0f
        val dlBytePct = if (totalBytes > 0L) (dlBytes * 100f / totalBytes).coerceIn(0f, 100f) else dlFilePct
        val ulBytePct = if (totalBytes > 0L) (ulBytes * 100f / totalBytes).coerceIn(0f, 100f) else ulFilePct

        return TorrentProgressMetrics(
            torrentId = torrent.id,
            totalEligibleFiles = totalFiles,
            downloadedFiles = dlFiles,
            uploadedFiles = ulFiles,
            pendingFiles = pendingFiles,
            failedFiles = failedFiles,
            totalEligibleBytes = totalBytes,
            downloadedBytes = dlBytes,
            uploadedBytes = ulBytes,
            dlFilePercent = dlFilePct,
            dlBytePercent = dlBytePct,
            ulFilePercent = ulFilePct,
            ulBytePercent = ulBytePct,
            activeStage = if (ulFiles == totalFiles) FileLifecycleStage.COMPLETED else FileLifecycleStage.DISCOVERED,
            usesLedgerFallback = true
        )
    }

    // Merge durable ledger rows whose fileIndex might be absent from torrent_files
    val fileIndices = files.map { it.fileIndex }.toSet()
    val orphanUploadedLedger = ledgerRows.filter { row ->
        row.fileIndex !in fileIndices &&
            row.statusEnum == LedgerFileStatus.UPLOADED &&
            !isBitTorrentPaddingFile(row.relativePath, row.relativePath.substringAfterLast('/'))
    }

    val eligibleFiles = files.filterNot {
        it.isEffectivePadding || it.priorityEnum == TorrentFilePriority.SKIP
    }

    val totalFiles = eligibleFiles.size + orphanUploadedLedger.size
    var dlFiles = orphanUploadedLedger.size
    var ulFiles = orphanUploadedLedger.size
    var failedFiles = 0
    var conflictFiles = 0
    var waitingUploadCount = 0
    var liveUploadingCount = 0
    var liveDlFile: TorrentFileEntity? = null
    var liveDlProgress = 0f
    var liveUlFile: TorrentFileEntity? = null
    var liveUlProgress = 0f
    var totalBytes = orphanUploadedLedger.sumOf { it.sizeBytes.coerceAtLeast(0L) }
    var dlBytes = totalBytes
    var ulBytes = totalBytes

    // Track best active file candidate for the Active Task Banner
    var bestFile: TorrentFileEntity? = null
    var bestStage: FileLifecycleStage = FileLifecycleStage.DISCOVERED
    var bestPriority = Int.MAX_VALUE
    var bestProgress = 0f

    val saveDirNorm = torrent.saveDir.trimEnd('/', '\\')

    for (f in eligibleFiles) {
        val sz = f.sizeBytes.coerceAtLeast(0L)
        totalBytes += sz
        val ledgerRow = ledgerByIdx[f.fileIndex]
        val ledgerUploaded = ledgerRow?.statusEnum == LedgerFileStatus.UPLOADED
        val effectiveStage = when {
            ledgerUploaded && !f.stageEnum.isUploadVerifiedOrLater -> FileLifecycleStage.COMPLETED
            else -> f.stageEnum
        }

        val isDlDone = ledgerUploaded || f.isDownloadDoneOrLater
        val isUlVerified = ledgerUploaded ||
            f.isUploadVerifiedOrLater ||
            effectiveStage == FileLifecycleStage.REMOTE_VERIFIED ||
            effectiveStage == FileLifecycleStage.LOCAL_DELETE_PENDING ||
            effectiveStage == FileLifecycleStage.COMPLETED

        if (isDlDone) {
            dlFiles++
            dlBytes += sz
        } else {
            dlBytes += f.downloadedBytes.coerceIn(0L, sz)
        }

        val expectedLocalPath = if (saveDirNorm.isNotBlank() && f.relativePath.isNotBlank()) {
            "$saveDirNorm/${f.relativePath.trimStart('/', '\\')}"
        } else ""
        val liveTransferBytes = if (expectedLocalPath.isNotBlank()) {
            activeTransfersBySourceName[expectedLocalPath]?.transferredBytes ?: 0L
        } else 0L

        val fileUlBytes = when {
            isUlVerified -> sz
            else -> maxOf(f.uploadedBytes, liveTransferBytes).coerceIn(0L, sz)
        }
        if (isUlVerified) {
            ulFiles++
        }
        ulBytes += fileUlBytes

        if (effectiveStage == FileLifecycleStage.REMOTE_CONFLICT || f.remoteConflict) {
            conflictFiles++
        } else if (effectiveStage == FileLifecycleStage.FAILED || f.quarantined) {
            failedFiles++
        }

        if (!isUlVerified && !f.quarantined && !f.remoteConflict && isDlDone &&
            (effectiveStage == FileLifecycleStage.DOWNLOAD_COMPLETE || effectiveStage == FileLifecycleStage.UPLOAD_QUEUED)
        ) {
            waitingUploadCount++
        }
        if (!isUlVerified && (effectiveStage == FileLifecycleStage.UPLOADING || effectiveStage == FileLifecycleStage.REMOTE_VERIFICATION)) {
            liveUploadingCount++
            if (liveUlFile == null) {
                liveUlFile = f
                liveUlProgress = if (sz > 0L) (fileUlBytes.toFloat() / sz.toFloat()).coerceIn(0f, 1f) else 0f
            }
        }
        if (!isDlDone && (effectiveStage == FileLifecycleStage.DOWNLOADING || f.isInActiveWindow)) {
            if (liveDlFile == null) {
                liveDlFile = f
                liveDlProgress = f.progress.coerceIn(0f, 1f)
            }
        }

        // Strict active status ranking: never promote completed/verified files as active
        val rank = when (effectiveStage) {
            FileLifecycleStage.REMOTE_VERIFICATION -> 0
            FileLifecycleStage.UPLOADING -> 1
            FileLifecycleStage.DOWNLOADING -> 2
            FileLifecycleStage.LOCAL_DELETE_PENDING -> 3
            FileLifecycleStage.UPLOAD_QUEUED -> 4
            FileLifecycleStage.DOWNLOAD_COMPLETE -> 5
            FileLifecycleStage.REMOTE_CONFLICT -> 6
            FileLifecycleStage.FAILED -> 7
            FileLifecycleStage.DISCOVERED -> if (f.isFastestNext || f.isInActiveWindow) 2 else 8
            FileLifecycleStage.REMOTE_VERIFIED, FileLifecycleStage.COMPLETED -> 99
        }
        if (rank < bestPriority && rank < 99) {
            bestPriority = rank
            bestFile = f
            bestStage = effectiveStage
            bestProgress = when (effectiveStage) {
                FileLifecycleStage.UPLOADING,
                FileLifecycleStage.REMOTE_VERIFICATION,
                FileLifecycleStage.REMOTE_VERIFIED,
                FileLifecycleStage.LOCAL_DELETE_PENDING,
                FileLifecycleStage.COMPLETED -> if (sz > 0L) (fileUlBytes.toFloat() / sz.toFloat()).coerceIn(0f, 1f) else if (isUlVerified) 1f else 0f
                else -> f.progress.coerceIn(0f, 1f)
            }
        }
    }

    val pendingFiles = if (torrent.downloadToCloud) {
        (totalFiles - ulFiles - failedFiles - conflictFiles).coerceAtLeast(0)
    } else {
        (totalFiles - dlFiles - failedFiles - conflictFiles).coerceAtLeast(0)
    }

    val dlFilePct = if (totalFiles > 0) (dlFiles * 100f / totalFiles).coerceIn(0f, 100f) else 0f
    val ulFilePct = if (totalFiles > 0) (ulFiles * 100f / totalFiles).coerceIn(0f, 100f) else 0f
    val dlBytePct = if (totalBytes > 0L) (dlBytes * 100f / totalBytes).coerceIn(0f, 100f) else dlFilePct
    val ulBytePct = if (totalBytes > 0L) (ulBytes * 100f / totalBytes).coerceIn(0f, 100f) else ulFilePct

    return TorrentProgressMetrics(
        torrentId = torrent.id,
        totalEligibleFiles = totalFiles,
        downloadedFiles = dlFiles,
        uploadedFiles = ulFiles,
        pendingFiles = pendingFiles,
        failedFiles = failedFiles,
        conflictFiles = conflictFiles,
        totalEligibleBytes = totalBytes,
        downloadedBytes = dlBytes.coerceIn(0L, totalBytes),
        uploadedBytes = ulBytes.coerceIn(0L, totalBytes),
        dlFilePercent = dlFilePct,
        dlBytePercent = dlBytePct,
        ulFilePercent = ulFilePct,
        ulBytePercent = ulBytePct,
        activeFileName = bestFile?.fileName.orEmpty(),
        activeStage = if (bestFile == null && totalFiles > 0 && ulFiles == totalFiles) {
            FileLifecycleStage.COMPLETED
        } else bestStage,
        activeFileProgress = bestProgress.coerceIn(0f, 1f),
        liveDownloadingFileName = liveDlFile?.fileName.orEmpty(),
        liveDownloadingProgress = liveDlProgress,
        liveUploadingFileName = liveUlFile?.fileName.orEmpty(),
        liveUploadingProgress = liveUlProgress,
        liveUploadingCount = liveUploadingCount,
        waitingUploadCount = waitingUploadCount,
        usesLedgerFallback = false
    )
}

/**
 * Aggregates per-torrent metrics into a single Dashboard summary plus the primary active task.
 */
fun computeDashboardProgressSummary(
    torrents: List<TorrentEntity>,
    metricsByTorrent: Map<String, TorrentProgressMetrics>
): DashboardProgressSummary {
    if (torrents.isEmpty()) return DashboardProgressSummary()

    var totalFiles = 0
    var dlFiles = 0
    var ulFiles = 0
    var pendingFiles = 0
    var failedFiles = 0
    var conflictFiles = 0
    var totalBytes = 0L
    var dlBytes = 0L
    var ulBytes = 0L
    var activeTaskCount = 0
    var waitingUploadCount = 0
    var liveDownloadingCount = 0
    var liveUploadingCount = 0

    var bestTorrent: TorrentEntity? = null
    var bestMetric: TorrentProgressMetrics? = null
    var bestRank = Int.MAX_VALUE

    for (t in torrents) {
        val m = metricsByTorrent[t.id] ?: continue
        totalFiles += m.totalEligibleFiles
        dlFiles += m.downloadedFiles
        ulFiles += m.uploadedFiles
        pendingFiles += m.pendingFiles
        failedFiles += m.failedFiles
        conflictFiles += m.conflictFiles
        totalBytes += m.totalEligibleBytes
        dlBytes += m.downloadedBytes
        ulBytes += m.uploadedBytes
        waitingUploadCount += m.waitingUploadCount
        liveUploadingCount += m.liveUploadingCount
        if (m.liveDownloadingFileName.isNotBlank() && t.stateEnum != TorrentState.PAUSED) {
            liveDownloadingCount++
        }

        if (t.stateEnum != TorrentState.COMPLETED) {
            activeTaskCount++
        }

        val rank = when {
            m.activeStage == FileLifecycleStage.REMOTE_VERIFICATION -> 0
            m.activeStage == FileLifecycleStage.UPLOADING -> 1
            m.activeStage == FileLifecycleStage.DOWNLOADING && t.stateEnum != TorrentState.PAUSED -> 2
            m.activeStage == FileLifecycleStage.LOCAL_DELETE_PENDING -> 3
            m.activeStage == FileLifecycleStage.UPLOAD_QUEUED -> 4
            t.stateEnum == TorrentState.DOWNLOADING || t.stateEnum == TorrentState.UPLOADING -> 5
            m.activeStage == FileLifecycleStage.REMOTE_CONFLICT -> 6
            m.activeStage == FileLifecycleStage.FAILED -> 7
            t.stateEnum != TorrentState.COMPLETED -> 8
            else -> 99
        }
        if (rank < bestRank && (m.activeFileName.isNotBlank() || t.stateEnum != TorrentState.COMPLETED)) {
            bestRank = rank
            bestTorrent = t
            bestMetric = m
        }
    }

    val dlFilePct = if (totalFiles > 0) (dlFiles * 100f / totalFiles).coerceIn(0f, 100f) else 0f
    val ulFilePct = if (totalFiles > 0) (ulFiles * 100f / totalFiles).coerceIn(0f, 100f) else 0f
    val dlBytePct = if (totalBytes > 0L) (dlBytes * 100f / totalBytes).coerceIn(0f, 100f) else dlFilePct
    val ulBytePct = if (totalBytes > 0L) (ulBytes * 100f / totalBytes).coerceIn(0f, 100f) else ulFilePct

    val activeOverall = bestMetric?.let { m ->
        if (bestTorrent?.downloadToCloud == true) m.ulByteFraction else m.dlByteFraction
    } ?: 0f

    return DashboardProgressSummary(
        totalFiles = totalFiles,
        downloadedFiles = dlFiles,
        uploadedFiles = ulFiles,
        pendingFiles = pendingFiles,
        failedFiles = failedFiles,
        conflictFiles = conflictFiles,
        totalBytes = totalBytes,
        downloadedBytes = dlBytes.coerceIn(0L, totalBytes),
        uploadedBytes = ulBytes.coerceIn(0L, totalBytes),
        dlFilePercent = dlFilePct,
        dlBytePercent = dlBytePct,
        ulFilePercent = ulFilePct,
        ulBytePercent = ulBytePct,
        activeTorrentId = bestTorrent?.id.orEmpty(),
        activeTorrentName = bestTorrent?.name.orEmpty(),
        activeFileName = bestMetric?.activeFileName.orEmpty(),
        activeStage = bestMetric?.activeStage ?: FileLifecycleStage.DISCOVERED,
        activeFileProgress = bestMetric?.activeFileProgress ?: 0f,
        activeTorrentOverallProgress = activeOverall,
        activeTaskCount = activeTaskCount,
        waitingUploadCount = waitingUploadCount,
        liveDownloadingCount = liveDownloadingCount,
        liveUploadingCount = liveUploadingCount
    )
}
