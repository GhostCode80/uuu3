package com.example.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

enum class DriveProtocol(
    val displayName: String,
    val shortCode: String,
    val supportsWrite: Boolean,
    val defaultPort: Int,
    val defaultLetter: Char,
    val isBridgeCloud: Boolean = false
) {
    LOCAL("Local Drive", "LOCAL", true, 0, 'L'),
    SAF("Android Folder", "SAF", true, 0, 'S'),
    WEBDAV("WebDAV", "WDAV", true, 443, 'W'),
    S3("S3 Storage", "S3", true, 443, 'B'),
    FTP("FTP Server", "FTP", true, 21, 'F'),
    HTTP_INDEX("HTTP Index", "HTTP", false, 80, 'H'),
    GOOGLE_DRIVE("Google Drive", "GDRV", true, 443, 'G', isBridgeCloud = true),
    ONEDRIVE("OneDrive", "1DRV", true, 443, 'O', isBridgeCloud = true),
    DROPBOX("Dropbox", "DBOX", true, 443, 'D', isBridgeCloud = true),
    TERABOX("TeraBox", "TBOX", true, 443, 'T', isBridgeCloud = true),
    MEGA("MEGA", "MEGA", true, 443, 'M', isBridgeCloud = true),
    POOLED("Pooled Drive", "POOL", true, 0, 'P')
}

enum class TorrentState(val label: String) {
    QUEUED("Queued"),
    METADATA("Metadata"),
    DOWNLOADING("Downloading"),
    PAUSED_CAP("Buffer Wait"),
    UPLOADING("Uploading"),
    PAUSED("Paused"),
    COMPLETED("Cloud Done"),
    ERROR("Error")
}

enum class TorrentFilePriority(val label: String, val code: Int) {
    SKIP("Skip", 0),
    NORMAL("Normal", 4),
    HIGH("High", 6),
    MAX("Max", 7)
}

/**
 * Explicit per-file lifecycle state machine persisted in Room (v8).
 * Guarantees a file is never re-downloaded after reaching DOWNLOAD_COMPLETE or later,
 * and local deletion only occurs after REMOTE_VERIFIED -> LOCAL_DELETE_PENDING.
 */
enum class FileLifecycleStage(val label: String) {
    DISCOVERED("Waiting"),
    DOWNLOADING("Downloading"),
    DOWNLOAD_COMPLETE("Downloaded"),
    UPLOAD_QUEUED("Queued"),
    UPLOADING("Uploading"),
    REMOTE_VERIFICATION("Verifying"),
    REMOTE_VERIFIED("Verified"),
    LOCAL_DELETE_PENDING("Cleaning Up"),
    COMPLETED("Completed"),
    FAILED("Failed"),
    REMOTE_CONFLICT("Conflict");

    val isDownloadDoneOrLater: Boolean
        get() = this in setOf(
            DOWNLOAD_COMPLETE,
            UPLOAD_QUEUED,
            UPLOADING,
            REMOTE_VERIFICATION,
            REMOTE_VERIFIED,
            LOCAL_DELETE_PENDING,
            COMPLETED
        )

    val isUploadVerifiedOrLater: Boolean
        get() = this in setOf(
            REMOTE_VERIFIED,
            LOCAL_DELETE_PENDING,
            COMPLETED
        )
}

/**
 * Identifies BitTorrent v1/v2 padding files that carry no user payload.
 */
fun isBitTorrentPaddingFile(relativePath: String, fileName: String): Boolean {
    val normPath = relativePath.replace('\\', '/').lowercase()
    val normName = fileName.lowercase()
    return normPath.startsWith(".pad/") ||
        normPath.contains("/.pad/") ||
        normName.startsWith("_____padding_file_")
}

enum class CacheMode(val displayName: String, val description: String) {
    STREAM("Stream", "Direct read without retaining cache"),
    SMART_CACHE("Smart Cache", "Caches recently opened files locally"),
    OFFLINE_MIRROR("Offline Pin", "Prefers pinned offline copies")
}

enum class TransferType(val label: String) {
    UPLOAD("Upload"),
    DOWNLOAD("Download"),
    COPY("Copy"),
    MOVE("Move"),
    SYNC("Sync")
}

enum class TransferStatus(val label: String) {
    QUEUED("Queued"),
    RUNNING("Running"),
    WAITING_FOR_STAGING_SPACE("Waiting for staging storage"),
    WAITING_FOR_SOURCE_ACCESS("Waiting for source access"),
    COMPLETED("Completed"),
    FAILED("Failed"),
    CANCELLED("Cancelled");

    val isWaiting: Boolean
        get() = this == WAITING_FOR_STAGING_SPACE || this == WAITING_FOR_SOURCE_ACCESS
}

enum class FileSortOption(val label: String) {
    NAME_ASC("Name (A–Z)"),
    NAME_DESC("Name (Z–A)"),
    SIZE_DESC("Largest first"),
    DATE_DESC("Newest first"),
    TYPE("File type")
}

@Entity(tableName = "drives")
data class DriveEntity(
    @PrimaryKey val id: String,
    val name: String,
    val driveLetter: String,
    val protocol: String,
    val hostUrl: String = "",
    val port: Int = 0,
    val basePath: String = "/",
    val username: String = "",
    val encryptedPassword: String = "",
    val safTreeUri: String = "",
    val useTls: Boolean = true,
    val allowSelfSigned: Boolean = false,
    val anonymousFtp: Boolean = false,
    val isMounted: Boolean = true,
    val autoMountOnStartup: Boolean = true,
    val readOnly: Boolean = false,
    val cacheMode: String = CacheMode.SMART_CACHE.name,
    val cacheLimitMb: Int = 250,
    val accentIndex: Int = 0,
    val totalSpaceBytes: Long = -1L,
    val usedSpaceBytes: Long = -1L,
    val lastConnectedMs: Long = 0L,
    val lastError: String = "",
    val createdAtMs: Long = System.currentTimeMillis()
) {
    val protocolEnum: DriveProtocol
        get() = runCatching { DriveProtocol.valueOf(protocol) }.getOrDefault(DriveProtocol.LOCAL)

    val cacheModeEnum: CacheMode
        get() = runCatching { CacheMode.valueOf(cacheMode) }.getOrDefault(CacheMode.SMART_CACHE)

    val normalizedLetter: String
        get() = driveLetter.trim().uppercase().take(1).ifEmpty { "D" } + ":"
}

@Entity(tableName = "transfers")
data class TransferEntity(
    @PrimaryKey val id: String,
    val fileName: String,
    val type: String,
    val status: String,
    val sourceDriveId: String,
    val sourceDriveLabel: String,
    val sourcePath: String,
    val targetDriveId: String,
    val targetDriveLabel: String,
    val targetPath: String,
    val totalBytes: Long = 0L,
    val transferredBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val errorMessage: String = "",
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
    val workerLockOwner: String = "",
    val lockTimestamp: Long = 0L,
    val leaseExpiresAt: Long = 0L,
    val fencingToken: Long = 0L
) {
    val typeEnum: TransferType
        get() = runCatching { TransferType.valueOf(type) }.getOrDefault(TransferType.COPY)

    val statusEnum: TransferStatus
        get() = runCatching { TransferStatus.valueOf(status) }.getOrDefault(TransferStatus.QUEUED)

    val progressFraction: Float
        get() = if (totalBytes > 0L) (transferredBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else if (statusEnum == TransferStatus.COMPLETED) 1f else 0f
}

/**
 * Deduplicates transfer queue rows per logical file target so retrying a failed upload
 * never displays multiple duplicate FAILED cards in the UI or PC Remote dashboard.
 */
fun deduplicateTransfers(transfers: List<TransferEntity>): List<TransferEntity> {
    if (transfers.size <= 1) return transfers
    return transfers
        .groupBy { "${it.fileName}|${it.targetDriveId}|${it.targetPath}" }
        .values
        .map { group ->
            if (group.size == 1) {
                group.first()
            } else {
                group.sortedWith(
                    compareByDescending<TransferEntity> {
                        when (it.statusEnum) {
                            TransferStatus.RUNNING -> 3
                            TransferStatus.QUEUED -> 2
                            else -> 1
                        }
                    }
                        .thenByDescending { it.updatedAtMs }
                        .thenByDescending { it.createdAtMs }
                ).first()
            }
        }
        .sortedByDescending { it.createdAtMs }
}

@Entity(tableName = "connection_logs")
data class ConnectionLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val driveName: String,
    val protocol: String,
    val success: Boolean,
    val message: String,
    val latencyMs: Long = 0L,
    val timestampMs: Long = System.currentTimeMillis()
)

@Entity(tableName = "pinned_files")
data class PinnedFileEntity(
    @PrimaryKey val cacheKey: String,
    val driveId: String,
    val remotePath: String,
    val fileName: String,
    val sizeBytes: Long,
    val localCachePath: String,
    val pinnedAtMs: Long = System.currentTimeMillis()
)

data class FolderStats(
    val totalBytes: Long,
    val fileCount: Int
)

/**
 * Natural alphanumeric comparator so "Episode 1", "Episode 2", "Episode 10"
 * and "Season 1", "Season 2", "Season 10" sort in human order.
 */
fun naturalCompare(a: String, b: String): Int {
    var i = 0
    var j = 0
    val lenA = a.length
    val lenB = b.length
    while (i < lenA && j < lenB) {
        val ca = a[i]
        val cb = b[j]
        if (ca.isDigit() && cb.isDigit()) {
            val startA = i
            while (i < lenA && a[i].isDigit()) i++
            val startB = j
            while (j < lenB && b[j].isDigit()) j++
            val numA = a.substring(startA, i).trimStart('0').ifEmpty { "0" }
            val numB = b.substring(startB, j).trimStart('0').ifEmpty { "0" }
            val cmp = when {
                numA.length != numB.length -> numA.length.compareTo(numB.length)
                else -> numA.compareTo(numB)
            }
            if (cmp != 0) return cmp
            // Tie-break by leading zero count so order stays deterministic
            val rawCmp = (i - startA).compareTo(j - startB)
            if (rawCmp != 0) return rawCmp
        } else {
            val cmp = ca.lowercaseChar().compareTo(cb.lowercaseChar())
            if (cmp != 0) return cmp
            i++
            j++
        }
    }
    return (lenA - i).compareTo(lenB - j)
}

/**
 * Compares two relative file paths in folder-tree natural order:
 * subfolders before sibling files, sorted naturally at every level.
 */
fun naturalPathCompare(a: String, b: String): Int {
    val segsA = a.replace('\\', '/').trim('/').split('/').filter { it.isNotEmpty() }
    val segsB = b.replace('\\', '/').trim('/').split('/').filter { it.isNotEmpty() }
    val minLen = minOf(segsA.size, segsB.size)
    for (idx in 0 until minLen) {
        val isLastA = idx == segsA.lastIndex
        val isLastB = idx == segsB.lastIndex
        // Keep folders grouped ahead of files at the same directory level
        if (isLastA != isLastB) {
            return if (!isLastA) -1 else 1
        }
        val cmp = naturalCompare(segsA[idx], segsB[idx])
        if (cmp != 0) return cmp
    }
    return segsA.size.compareTo(segsB.size)
}

data class RemoteFile(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val sizeBytes: Long = 0L,
    val lastModifiedMs: Long = 0L,
    val mimeType: String = "application/octet-stream",
    val isPinnedOffline: Boolean = false,
    val childFileCount: Int? = null,
    val folderSizeCalculated: Boolean = false,
    val md5: String = ""
) {
    val extension: String
        get() = name.substringAfterLast('.', "").lowercase()

    val isEditableText: Boolean
        get() = !isDirectory && extension in setOf(
            "txt", "md", "markdown", "json", "xml", "csv", "tsv", "log",
            "kt", "java", "py", "js", "ts", "html", "css", "yml", "yaml",
            "ini", "conf", "cfg", "properties", "sh", "sql", "gradle", "env"
        )

    val isImage: Boolean
        get() = !isDirectory && (mimeType.startsWith("image/") || extension in setOf(
            "jpg", "jpeg", "png", "webp", "gif", "bmp"
        ))
}

data class StorageQuota(
    val totalBytes: Long,
    val usedBytes: Long
)

data class ConnectionTestResult(
    val success: Boolean,
    val message: String,
    val latencyMs: Long,
    val quota: StorageQuota? = null
)

data class ClipboardItem(
    val sourceDriveId: String,
    val sourceDriveLabel: String,
    val files: List<RemoteFile>,
    val isMove: Boolean
)

enum class SyncDiffStatus { ONLY_IN_SOURCE, ONLY_IN_TARGET, SOURCE_NEWER, TARGET_NEWER, SAME }

data class SyncDiffItem(
    val fileName: String,
    val sourceFile: RemoteFile?,
    val targetFile: RemoteFile?,
    val status: SyncDiffStatus
)

@Entity(tableName = "torrents")
data class TorrentEntity(
    @PrimaryKey val id: String,
    val infoHash: String,
    val name: String,
    val magnetOrUri: String,
    val state: String = TorrentState.QUEUED.name,
    val targetDriveId: String,
    val targetCloudPath: String = "/Torrents",
    val downloadToCloud: Boolean = true,
    val sequential: Boolean = true,
    val fastestFirst: Boolean = true,
    val totalBytes: Long = 0L,
    val downloadedBytes: Long = 0L,
    val uploadedBytes: Long = 0L,
    val uploadedToCloudBytes: Long = 0L,
    val downloadSpeedBps: Long = 0L,
    val uploadSpeedBps: Long = 0L,
    val peers: Int = 0,
    val seeds: Int = 0,
    val progress: Float = 0f,
    val errorMessage: String = "",
    val saveDir: String = "",
    val resumeDataPath: String = "",
    val createdAtMs: Long = System.currentTimeMillis(),
    val category: String = "",
    val tags: String = "",
    val autoManage: Boolean = false,
    val firstLastPiecesFirst: Boolean = false,
    val maxDlLimitKbps: Int = 0,
    val maxUlLimitKbps: Int = 0,
    val shareRatioLimit: Float = 0f,
    val forceStarted: Boolean = false,
    val engineProfile: String = "SEQUENTIAL"
) {
    val stateEnum: TorrentState
        get() = runCatching { TorrentState.valueOf(state) }.getOrDefault(TorrentState.QUEUED)

    val engineProfileEnum: com.example.torrent.TorrentEngineProfile
        get() = com.example.torrent.TorrentEngineProfile.fromStored(engineProfile)

    val shareRatio: Float
        get() = if (downloadedBytes > 0L) (uploadedBytes.toFloat() / downloadedBytes.toFloat()) else 0f

    val etaSeconds: Long
        get() {
            val remaining = (totalBytes - downloadedBytes).coerceAtLeast(0L)
            return if (downloadSpeedBps > 0L && remaining > 0L) remaining / downloadSpeedBps else -1L
        }
}

data class TorrentTrackerInfo(
    val url: String,
    val tier: Int,
    val source: Int
)

@Entity(
    tableName = "torrent_files",
    indices = [
        Index(value = ["torrentId", "fileIndex"]),
        Index(value = ["torrentId", "fileName"])
    ]
)
data class TorrentFileEntity(
    @PrimaryKey val id: String, // "$torrentId::$fileIndex"
    val torrentId: String,
    val fileIndex: Int,
    val relativePath: String,
    val fileName: String,
    val sizeBytes: Long = 0L,
    val downloadedBytes: Long = 0L,
    val priority: String = TorrentFilePriority.NORMAL.name,
    val cloudUploaded: Boolean = false,
    val localDeleted: Boolean = false,
    val speedBytesPerSec: Long = 0L,
    val etaSeconds: Long = -1L,
    val etaScore: Double = 0.0,
    val isInActiveWindow: Boolean = false,
    val isFastestNext: Boolean = false,
    val isStalled: Boolean = false,
    val uploadFailures: Int = 0,
    val quarantined: Boolean = false,
    val stage: String = FileLifecycleStage.DISCOVERED.name,
    val uploadedBytes: Long = 0L,
    val remotePath: String = "",
    val remoteConflict: Boolean = false,
    val isPaddingFile: Boolean = false
) {
    val priorityEnum: TorrentFilePriority
        get() = runCatching { TorrentFilePriority.valueOf(priority) }.getOrDefault(TorrentFilePriority.NORMAL)

    val stageEnum: FileLifecycleStage
        get() {
            val parsed = runCatching { FileLifecycleStage.valueOf(stage) }.getOrNull()
            return when {
                parsed != null && parsed != FileLifecycleStage.DISCOVERED -> parsed
                remoteConflict -> FileLifecycleStage.REMOTE_CONFLICT
                cloudUploaded && localDeleted -> FileLifecycleStage.COMPLETED
                cloudUploaded -> FileLifecycleStage.LOCAL_DELETE_PENDING
                quarantined -> FileLifecycleStage.FAILED
                sizeBytes > 0L && downloadedBytes >= sizeBytes -> FileLifecycleStage.DOWNLOAD_COMPLETE
                isInActiveWindow -> FileLifecycleStage.DOWNLOADING
                else -> parsed ?: FileLifecycleStage.DISCOVERED
            }
        }

    val isEffectivePadding: Boolean
        get() = isPaddingFile || isBitTorrentPaddingFile(relativePath, fileName)

    val isDownloadDoneOrLater: Boolean
        get() = cloudUploaded || stageEnum.isDownloadDoneOrLater || (sizeBytes > 0L && downloadedBytes >= sizeBytes)

    val isUploadVerifiedOrLater: Boolean
        get() = cloudUploaded || stageEnum.isUploadVerifiedOrLater

    val progress: Float
        get() = if (sizeBytes > 0L) (downloadedBytes.toFloat() / sizeBytes.toFloat()).coerceIn(0f, 1f) else if (isDownloadDoneOrLater) 1f else 0f

    val uploadProgress: Float
        get() = when {
            isUploadVerifiedOrLater -> 1f
            sizeBytes > 0L -> (uploadedBytes.toFloat() / sizeBytes.toFloat()).coerceIn(0f, 1f)
            else -> 0f
        }
}

@Entity(tableName = "upload_checkpoints")
data class UploadCheckpointEntity(
    @PrimaryKey val fileRowId: String,
    val driveId: String,
    val remotePath: String,
    val workingHost: String,
    val uploadId: String,
    val blockListJson: String,
    val totalSizeBytes: Long,
    val chunkSizeBytes: Int,
    val nextPartSeq: Int,
    val uploadedBytes: Long,
    val updatedAtMs: Long = System.currentTimeMillis()
)

enum class LedgerFileStatus {
    PENDING,
    DOWNLOADING,
    UPLOADED,
    FAILED
}

/**
 * Persistent task ledger keyed by torrent infoHash + fileIndex.
 * Survives app kills, restarts, and local file deletion so UPLOADED files are NEVER re-downloaded
 * and overall progress remains accurate even when local storage is cleared.
 */
@Entity(
    tableName = "torrent_task_ledger",
    indices = [
        Index(value = ["infoHash"]),
        Index(value = ["infoHash", "status"]),
        Index(value = ["infoHash", "fileIndex"], unique = true)
    ]
)
data class TorrentTaskLedgerEntity(
    @PrimaryKey val id: String, // "${infoHash.lowercase()}::$fileIndex"
    val infoHash: String,
    val torrentName: String,
    val fileIndex: Int,
    val relativePath: String,
    val fileName: String,
    val sizeBytes: Long,
    val status: String = LedgerFileStatus.PENDING.name,
    val remotePath: String = "",
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    val statusEnum: LedgerFileStatus
        get() = runCatching { LedgerFileStatus.valueOf(status) }.getOrDefault(LedgerFileStatus.PENDING)
}

data class AppPreferences(
    val wifiOnlyRemote: Boolean = false,
    val confirmBeforeDelete: Boolean = true,
    val defaultReadOnly: Boolean = false,
    val autoMountOnStartup: Boolean = true,
    val globalCacheLimitMb: Int = 512,
    val sandboxLimitMode: String = "MANUAL", // MANUAL (fixed allocation) or AUTOMATIC
    val torrentSandboxCapGb: Int = 6,
    val torrentSandboxCapMb: Int = 6656, // 6.5 GB default fixed working-storage allocation
    val safeHeadroomMb: Int = 0, // 0 = use existing device-profile default (minFreeReserveBytes)
    val srtfWindowSize: Int = 4, // 4-episode parallel window for <1 GB files when <55% full
    val skipSidecarMetadata: Boolean = true, // Built-in engine: skip .nfo / .txt clutter
    val downloadSubtitlesLast: Boolean = true, // Built-in engine: download .ass / .srt LAST
    val uplinkGuardEnabled: Boolean = true, // Cap TeraBox upload to 1 stream / 200 KB/s when DL > 600 KB/s
    val lastTorrentAddMode: String = "CLOUD",
    // Dual Torrent Engine Profile System (Sequential + Traditional)
    val torrentEngineProfile: String = "SEQUENTIAL",
    val pendingTorrentEngineProfile: String = "",
    // Traditional (Standard BitTorrent) Profile Settings
    val traditionalMaxActiveTorrents: Int = 3,
    val traditionalMaxActiveDownloads: Int = 2,
    val traditionalMaxPerTorrentConnections: Int = 60,
    val traditionalMaxGlobalConnections: Int = 120,
    val traditionalDownloadLimitKbps: Int = 0, // 0 = Unlimited
    val traditionalUploadLimitKbps: Int = 0,   // 0 = Unlimited
    val traditionalMaxSimultaneousFiles: Int = 0, // 0 = All eligible files simultaneously
    val traditionalAdaptiveBufferEnabled: Boolean = true,
    val traditionalAdaptiveLowThresholdPct: Int = 60,
    val traditionalAdaptiveHighThresholdPct: Int = 80,
    val traditionalAdaptiveLowLimit: Int = 6,
    val traditionalAdaptiveMidLimit: Int = 2,
    val traditionalAdaptiveHighLimit: Int = 1,
    val traditionalPieceSelection: String = "RAREST_FIRST", // RAREST_FIRST or SEQUENTIAL
    val traditionalSeedingBehavior: String = "STOP_AFTER_COMPLETE", // STOP_AFTER_COMPLETE, SEED_TO_RATIO, KEEP_SEEDING
    val traditionalSeedRatioLimit: Float = 1.0f,
    val wakeLockEnabled: Boolean = false,
    val alwaysAwakeMode: Boolean = true,
    val keepTransfersActive: Boolean = true,
    val autoResumeAfterReboot: Boolean = true,
    val bootRecoveryStatus: String = "",
    val bootRecoveryNeedsUserTap: Boolean = false,
    val bootRecoveryTimestampMs: Long = 0L,
    val autoRestartStalled: Boolean = true,
    val stallMinSpeedKbps: Int = 30,       // Adjustable threshold (10–500 KB/s, default 30)
    val stallCheckIntervalSec: Int = 20,   // Low-speed duration before restart (seconds)
    val stallPauseDurationSec: Int = 3,    // Pause cooldown before restarting (seconds)
    val stallGracePeriodSec: Int = 15,     // Initial seconds after start/resume to skip checks
    val autoUploadEnabled: Boolean = false,
    val autoUploadSourceUri: String = "",
    val autoUploadTargetDriveId: String = "",
    val autoUploadDeleteAfter: Boolean = true,
    val maxDownloadKbps: Int = 0, // 0 = Unlimited
    val maxUploadKbps: Int = 0,   // 0 = Unlimited
    val maxConcurrentUploads: Int = 2, // 1..4 concurrent TeraBox file uploads (default 2)
    val uploadBandwidthLimitKbps: Int = 0, // 0 = Unlimited cloud upload rate limit (KB/s)
    val autoReplaceIncompleteUploads: Boolean = true, // Confirmed Phase 1 default: ON for smaller/incomplete remote files only
    val autoVerifyIdenticalRemoteFiles: Boolean = true, // Default ON: auto-resolve authoritatively verified IDENTICAL remote files
    val safStagingBudgetMb: Int = 1024, // Default 1 GiB global non-seekable SAF staging cap (independent of 2 GiB Torrent Sandbox)
    val saveCredentialsSecurely: Boolean = true,
    val themeMode: String = "DARK", // DARK, LIGHT, or SYSTEM
    val animationsEnabled: Boolean = true,
    val notifDownloadsEnabled: Boolean = true,
    val notifUploadsEnabled: Boolean = true,
    val notifStorageWarningsEnabled: Boolean = true,
    val notifRecoveryEnabled: Boolean = true,
    val remoteServerEnabled: Boolean = false,
    val remoteServerPort: Int = 8080,
    val remoteServerPinHash: String = "",
    val remoteServerPinSalt: String = "",
    // Speed & Rate Limits (qBittorrent-style)
    val altModeEnabled: Boolean = false,
    val altDownloadKbps: Int = 2274,
    val altUploadKbps: Int = 10,
    val scheduleAltLimits: Boolean = false,
    val scheduleFromHour: Int = 8,
    val scheduleFromMinute: Int = 0,
    val scheduleToHour: Int = 20,
    val scheduleToMinute: Int = 0,
    val scheduleDays: String = "EVERY_DAY",
    val rateLimitUtp: Boolean = true,
    val rateLimitIpOverhead: Boolean = false,
    val rateLimitLan: Boolean = false,
    // Connection & Network (qBittorrent-style)
    val peerProtocol: String = "TCP_AND_UTP",
    val listenPort: Int = 64219,
    val useUpnpNatPmp: Boolean = true,
    val maxGlobalConnectionsEnabled: Boolean = true,
    val maxGlobalConnections: Int = 60,
    val maxPerTorrentConnectionsEnabled: Boolean = true,
    val maxPerTorrentConnections: Int = 30,
    val maxGlobalUploadSlotsEnabled: Boolean = true,
    val maxGlobalUploadSlots: Int = 8,
    val maxPerTorrentUploadSlotsEnabled: Boolean = true,
    val maxPerTorrentUploadSlots: Int = 4,
    // Proxy Server
    val proxyType: String = "NONE",
    val proxyHost: String = "",
    val proxyPort: Int = 8080,
    val proxyHostnameLookup: Boolean = true,
    val proxyAuthEnabled: Boolean = false,
    val proxyUsername: String = "",
    val proxyEncryptedPassword: String = "",
    val proxyForBitTorrent: Boolean = true,
    val proxyForPeers: Boolean = true,
    val proxyForRss: Boolean = false,
    val proxyForGeneral: Boolean = false,
    // IP Filtering
    val ipFilterEnabled: Boolean = false,
    val ipFilterPath: String = "",
    val ipFilterApplyToTrackers: Boolean = true,
    val bannedIpsText: String = "",
    // Complete Profile Backup & Restore
    val autoBackupEnabled: Boolean = true,
    val autoBackupFrequency: String = "EVERY_6_HOURS", // EVERY_6_HOURS, EVERY_12_HOURS, DAILY, EVERY_3_DAYS, WEEKLY
    val autoBackupMaxRetained: Int = 10,
    val autoBackupIncludeDiagnostics: Boolean = true,
    val autoBackupEncrypt: Boolean = false,
    val autoBackupDestinationUri: String = "",
    val autoBackupCloudDriveId: String = "",
    val autoBackupCloudFolderPath: String = "/Backups/WaterDriveLive",
    val lastBackupTimestampMs: Long = 0L,
    val lastBackupSizeBytes: Long = 0L,
    val lastBackupStatus: String = "",
    val lastBackupDestinationLabel: String = "",
    val lastSafBackupTimestampMs: Long = 0L,
    val lastSafBackupSizeBytes: Long = 0L,
    val lastSafBackupStatus: String = "",
    val lastSafBackupFileName: String = "",
    val lastSafBackupVerified: Boolean = false,
    val nextBackupTimestampMs: Long = 0L,
    val lastRestoreResult: String = "",
    // Diagnostics & Event Logging (DataStore only — zero Room schema changes)
    val diagLoggingEnabled: Boolean = true,
    val diagDetailLevel: String = "INFO",
    val diagMaxStorageMb: Int = 15,
    // Automated Download-to-Cloud Sync Engine (0 = Off/Manual, 30, 60, 300 seconds)
    val autoSyncIntervalSeconds: Int = 60,
    // Real mobile storage OS safety reserve (presets: 1024, 1536, 2048, 3072 MB)
    val osSafetyReserveMb: Int = com.example.torrent.StorageCapacityMonitor.DEFAULT_OS_SAFETY_RESERVE_MB,
    // Optional qBittorrent-style "Download All at Once" default (Sequential remains default)
    val downloadAllAtOnceDefault: Boolean = false,
    // Tracks one-time launch sanitization (duplicate queue cleanup & false errno -9 clearing)
    val launchSanitizationDoneVersion: Int = 0
) {
    val hasRemoteServerPin: Boolean
        get() = remoteServerPinHash.isNotBlank() && remoteServerPinSalt.isNotBlank()

    val effectiveSandboxCapGbFloat: Float
        get() = torrentSandboxCapMb / 1024f

    val sandboxLimitModeEnum: com.example.torrent.SandboxLimitMode
        get() = com.example.torrent.SandboxLimitMode.fromStored(sandboxLimitMode)

    val torrentEngineProfileEnum: com.example.torrent.TorrentEngineProfile
        get() = com.example.torrent.TorrentEngineProfile.fromStored(torrentEngineProfile)

    val traditionalPieceSelectionEnum: com.example.torrent.PieceSelectionStrategy
        get() = com.example.torrent.PieceSelectionStrategy.fromStored(traditionalPieceSelection)

    val traditionalSeedingBehaviorEnum: com.example.torrent.TraditionalSeedingBehavior
        get() = com.example.torrent.TraditionalSeedingBehavior.fromStored(traditionalSeedingBehavior)

    val traditionalAdaptivePolicy: com.example.torrent.TraditionalScheduler.AdaptivePolicy
        get() = com.example.torrent.TraditionalScheduler.AdaptivePolicy(
            enabled = traditionalAdaptiveBufferEnabled,
            lowThresholdRatio = (traditionalAdaptiveLowThresholdPct / 100f).coerceIn(0.10f, 0.90f),
            highThresholdRatio = (traditionalAdaptiveHighThresholdPct / 100f).coerceIn(
                ((traditionalAdaptiveLowThresholdPct + 5).coerceAtMost(99)) / 100f,
                0.99f
            ),
            lowLimit = traditionalAdaptiveLowLimit.coerceIn(1, 50),
            midLimit = traditionalAdaptiveMidLimit.coerceIn(1, 50),
            highLimit = traditionalAdaptiveHighLimit.coerceIn(1, 50)
        )
}
