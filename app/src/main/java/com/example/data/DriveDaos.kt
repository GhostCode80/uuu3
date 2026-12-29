package com.example.data

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface DriveDao {
    @Query("SELECT * FROM drives ORDER BY isMounted DESC, driveLetter ASC, createdAtMs ASC")
    fun observeAll(): Flow<List<DriveEntity>>

    @Query("SELECT * FROM drives WHERE isMounted = 1 ORDER BY driveLetter ASC")
    fun observeMounted(): Flow<List<DriveEntity>>

    @Query("SELECT * FROM drives WHERE isMounted = 1 ORDER BY driveLetter ASC")
    suspend fun getMountedSync(): List<DriveEntity>

    @Query("SELECT * FROM drives ORDER BY createdAtMs ASC")
    suspend fun getAllSync(): List<DriveEntity>

    @Query("SELECT * FROM drives WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): DriveEntity?

    @Query("SELECT COUNT(*) FROM drives")
    suspend fun count(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(drive: DriveEntity)

    @Update
    suspend fun update(drive: DriveEntity)

    @Query("UPDATE drives SET isMounted = :mounted WHERE id = :id")
    suspend fun setMounted(id: String, mounted: Boolean)

    @Query("UPDATE drives SET totalSpaceBytes = :totalBytes, usedSpaceBytes = :usedBytes, lastConnectedMs = :timestampMs, lastError = '' WHERE id = :id")
    suspend fun updateQuotaAndConnected(id: String, totalBytes: Long, usedBytes: Long, timestampMs: Long)

    @Query("UPDATE drives SET lastError = :error WHERE id = :id")
    suspend fun updateError(id: String, error: String)

    @Query("DELETE FROM drives WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Dao
interface TransferDao {
    @Query("SELECT * FROM transfers ORDER BY createdAtMs DESC LIMIT 200")
    fun observeAll(): Flow<List<TransferEntity>>

    @Query("SELECT * FROM transfers ORDER BY createdAtMs ASC")
    suspend fun getAllSync(): List<TransferEntity>

    @Query("SELECT * FROM transfers WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): TransferEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(transfer: TransferEntity)

    @Query("UPDATE transfers SET status = :status, transferredBytes = :transferred, totalBytes = :total, speedBytesPerSec = :speed, errorMessage = :error, updatedAtMs = :updatedAt WHERE id = :id")
    suspend fun updateProgress(
        id: String,
        status: String,
        transferred: Long,
        total: Long,
        speed: Long,
        error: String = "",
        updatedAt: Long = System.currentTimeMillis()
    )

    @Query(
        """
        SELECT * FROM transfers
        WHERE targetDriveId = :targetDriveId
          AND targetPath = :targetPath
          AND status IN ('QUEUED', 'RUNNING', 'COMPLETED')
        ORDER BY updatedAtMs DESC
        LIMIT 1
        """
    )
    suspend fun findLatestActiveOrCompletedByTarget(targetDriveId: String, targetPath: String): TransferEntity?

    @Query("DELETE FROM transfers WHERE targetDriveId = :targetDriveId AND targetPath = :targetPath AND status IN ('FAILED', 'CANCELLED') AND id != :keepId")
    suspend fun deleteDuplicateFailures(targetDriveId: String, targetPath: String, keepId: String)

    @Query("DELETE FROM transfers WHERE targetDriveId = :targetDriveId AND targetPath = :targetPath AND status = 'FAILED'")
    suspend fun deleteFailedForTarget(targetDriveId: String, targetPath: String)

    @Query("DELETE FROM transfers WHERE status IN ('COMPLETED', 'CANCELLED', 'FAILED')")
    suspend fun clearFinished()

    @Query("DELETE FROM transfers WHERE status = 'COMPLETED'")
    suspend fun clearCompletedHistory()

    @Query(
        """
        DELETE FROM transfers
        WHERE status = 'COMPLETED'
          AND id NOT IN (
            SELECT id FROM transfers
            WHERE status = 'COMPLETED'
            ORDER BY updatedAtMs DESC
            LIMIT :keepCount
          )
        """
    )
    suspend fun pruneCompletedHistory(keepCount: Int = 5)

    @Query(
        """
        UPDATE transfers
        SET workerLockOwner = :owner,
            lockTimestamp = :nowMs,
            leaseExpiresAt = :leaseExpiresAt,
            fencingToken = fencingToken + 1,
            updatedAtMs = :nowMs
        WHERE id = :id
          AND (workerLockOwner = '' OR leaseExpiresAt < :nowMs OR lockTimestamp < :staleBeforeMs OR workerLockOwner = :owner)
        """
    )
    suspend fun tryAcquireLock(
        id: String,
        owner: String,
        nowMs: Long,
        staleBeforeMs: Long,
        leaseExpiresAt: Long = nowMs + 5L * 60L * 1000L
    ): Int

    @Transaction
    suspend fun claimLock(
        id: String,
        owner: String,
        nowMs: Long = System.currentTimeMillis(),
        leaseDurationMs: Long = 5L * 60L * 1000L
    ): Boolean {
        val staleBefore = nowMs - leaseDurationMs
        val expiresAt = nowMs + leaseDurationMs
        return tryAcquireLock(id, owner, nowMs, staleBefore, expiresAt) > 0
    }

    @Transaction
    suspend fun claimLockWithFence(
        id: String,
        owner: String,
        nowMs: Long = System.currentTimeMillis(),
        leaseDurationMs: Long = 5L * 60L * 1000L
    ): Long? {
        val staleBefore = nowMs - leaseDurationMs
        val expiresAt = nowMs + leaseDurationMs
        val updated = tryAcquireLock(id, owner, nowMs, staleBefore, expiresAt)
        if (updated <= 0) return null
        val row = getById(id) ?: return null
        return if (row.workerLockOwner == owner) row.fencingToken else null
    }

    @Query(
        """
        UPDATE transfers
        SET workerLockOwner = :owner, lockTimestamp = :nowMs, leaseExpiresAt = :leaseExpiresAt, updatedAtMs = :nowMs
        WHERE id = :id AND workerLockOwner = :owner
        """
    )
    suspend fun renewLock(
        id: String,
        owner: String,
        nowMs: Long = System.currentTimeMillis(),
        leaseExpiresAt: Long = nowMs + 5L * 60L * 1000L
    ): Int

    @Query(
        """
        UPDATE transfers
        SET workerLockOwner = :owner, lockTimestamp = :nowMs, leaseExpiresAt = :leaseExpiresAt, updatedAtMs = :nowMs
        WHERE id = :id AND workerLockOwner = :owner AND fencingToken = :fencingToken
        """
    )
    suspend fun renewLockWithFence(
        id: String,
        owner: String,
        fencingToken: Long,
        nowMs: Long = System.currentTimeMillis(),
        leaseExpiresAt: Long = nowMs + 5L * 60L * 1000L
    ): Int

    @Query(
        """
        UPDATE transfers
        SET workerLockOwner = '', lockTimestamp = 0, leaseExpiresAt = 0, updatedAtMs = :nowMs
        WHERE id = :id AND workerLockOwner = :owner
        """
    )
    suspend fun releaseLock(id: String, owner: String, nowMs: Long = System.currentTimeMillis()): Int

    @Query(
        """
        UPDATE transfers
        SET workerLockOwner = '', lockTimestamp = 0, leaseExpiresAt = 0, updatedAtMs = :nowMs
        WHERE id = :id AND workerLockOwner = :owner AND fencingToken = :fencingToken
        """
    )
    suspend fun releaseLockWithFence(
        id: String,
        owner: String,
        fencingToken: Long,
        nowMs: Long = System.currentTimeMillis()
    ): Int

    @Query(
        """
        UPDATE transfers
        SET status = :status, transferredBytes = :transferred, totalBytes = :total,
            speedBytesPerSec = :speed, errorMessage = :error, updatedAtMs = :updatedAt
        WHERE id = :id AND (workerLockOwner = '' OR workerLockOwner = :owner)
        """
    )
    suspend fun updateProgressIfOwner(
        id: String,
        owner: String,
        status: String,
        transferred: Long,
        total: Long,
        speed: Long,
        error: String = "",
        updatedAt: Long = System.currentTimeMillis()
    ): Int

    @Query(
        """
        UPDATE transfers
        SET status = :status, transferredBytes = :transferred, totalBytes = :total,
            speedBytesPerSec = :speed, errorMessage = :error, updatedAtMs = :updatedAt
        WHERE id = :id AND workerLockOwner = :owner AND fencingToken = :fencingToken
        """
    )
    suspend fun updateProgressWithFence(
        id: String,
        owner: String,
        fencingToken: Long,
        status: String,
        transferred: Long,
        total: Long,
        speed: Long,
        error: String = "",
        updatedAt: Long = System.currentTimeMillis()
    ): Int

    @Delete
    suspend fun delete(transfer: TransferEntity)
}

@Dao
interface ConnectionLogDao {
    @Query("SELECT * FROM connection_logs ORDER BY timestampMs DESC LIMIT 80")
    fun observeAll(): Flow<List<ConnectionLogEntity>>

    @Insert
    suspend fun insert(log: ConnectionLogEntity)

    @Query("DELETE FROM connection_logs")
    suspend fun clear()
}

@Dao
interface PinnedFileDao {
    @Query("SELECT * FROM pinned_files WHERE driveId = :driveId")
    fun observeForDrive(driveId: String): Flow<List<PinnedFileEntity>>

    @Query("SELECT * FROM pinned_files")
    fun observeAll(): Flow<List<PinnedFileEntity>>

    @Query("SELECT * FROM pinned_files WHERE cacheKey = :key LIMIT 1")
    suspend fun getByKey(key: String): PinnedFileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(pin: PinnedFileEntity)

    @Query("DELETE FROM pinned_files WHERE cacheKey = :key")
    suspend fun deleteByKey(key: String)

    @Query("DELETE FROM pinned_files WHERE driveId = :driveId")
    suspend fun deleteForDrive(driveId: String)

    @Query("DELETE FROM pinned_files")
    suspend fun clearAll()
}

@Dao
interface TorrentDao {
    @Query("SELECT * FROM torrents ORDER BY createdAtMs DESC")
    fun observeAll(): Flow<List<TorrentEntity>>

    @Query("SELECT * FROM torrents")
    suspend fun getAllSync(): List<TorrentEntity>

    @Query("SELECT * FROM torrents WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): TorrentEntity?

    @Query("SELECT * FROM torrents WHERE infoHash = :hash LIMIT 1")
    suspend fun getByHash(hash: String): TorrentEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(torrent: TorrentEntity)

    @Query("UPDATE torrents SET state = :state, errorMessage = :error WHERE id = :id")
    suspend fun updateState(id: String, state: String, error: String = "")

    @Query(
        "UPDATE torrents SET state = :state, name = :name, totalBytes = :total, downloadedBytes = :downloaded, " +
            "uploadedBytes = :uploaded, downloadSpeedBps = :dlSpeed, uploadSpeedBps = :ulSpeed, peers = :peers, seeds = :seeds, " +
            "progress = :progress, errorMessage = :error WHERE id = :id"
    )
    suspend fun updateStats(
        id: String,
        state: String,
        name: String,
        total: Long,
        downloaded: Long,
        uploaded: Long = 0L,
        dlSpeed: Long,
        ulSpeed: Long,
        peers: Int,
        seeds: Int,
        progress: Float,
        error: String = ""
    )

    @Query("UPDATE torrents SET uploadedToCloudBytes = uploadedToCloudBytes + :bytes WHERE id = :id")
    suspend fun addUploadedBytes(id: String, bytes: Long)

    @Query("UPDATE torrents SET sequential = :sequential WHERE id = :id")
    suspend fun setSequential(id: String, sequential: Boolean)

    @Query("UPDATE torrents SET fastestFirst = :fastestFirst WHERE id = :id")
    suspend fun setFastestFirst(id: String, fastestFirst: Boolean)

    @Query("UPDATE torrents SET resumeDataPath = :path WHERE id = :id")
    suspend fun updateResumeDataPath(id: String, path: String)

    @Query("UPDATE torrents SET name = :newName WHERE id = :id")
    suspend fun renameTorrent(id: String, newName: String)

    @Query("UPDATE torrents SET saveDir = :newSaveDir WHERE id = :id")
    suspend fun updateSaveDir(id: String, newSaveDir: String)

    @Query("UPDATE torrents SET targetCloudPath = :newCloudPath WHERE id = :id")
    suspend fun updateTargetCloudPath(id: String, newCloudPath: String)

    @Query("UPDATE torrents SET category = :category, tags = :tags, autoManage = :autoManage WHERE id = :id")
    suspend fun updateCategoryAndTags(id: String, category: String, tags: String, autoManage: Boolean)

    @Query("UPDATE torrents SET maxDlLimitKbps = :maxDlKbps, maxUlLimitKbps = :maxUlKbps, shareRatioLimit = :ratioLimit WHERE id = :id")
    suspend fun updateTorrentOptions(id: String, maxDlKbps: Int, maxUlKbps: Int, ratioLimit: Float)

    @Query("UPDATE torrents SET firstLastPiecesFirst = :enabled WHERE id = :id")
    suspend fun setFirstLastPiecesFirst(id: String, enabled: Boolean)

    @Query("UPDATE torrents SET forceStarted = :enabled WHERE id = :id")
    suspend fun setForceStarted(id: String, enabled: Boolean)

    @Query("UPDATE torrents SET engineProfile = :profile WHERE id = :id")
    suspend fun setEngineProfile(id: String, profile: String)

    @Query("UPDATE torrents SET engineProfile = :profile WHERE state IN ('QUEUED', 'METADATA', 'DOWNLOADING', 'PAUSED_CAP', 'UPLOADING', 'PAUSED')")
    suspend fun setEngineProfileForAllActive(profile: String)

    @Query("DELETE FROM torrents WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Dao
interface TorrentFileDao {
    @Query("SELECT * FROM torrent_files ORDER BY torrentId ASC, fileIndex ASC")
    fun observeAll(): Flow<List<TorrentFileEntity>>

    @Query("SELECT * FROM torrent_files WHERE torrentId = :torrentId ORDER BY fileIndex ASC")
    fun observeForTorrent(torrentId: String): Flow<List<TorrentFileEntity>>

    @Query("SELECT * FROM torrent_files WHERE stage IN ('DOWNLOADING', 'UPLOADING', 'REMOTE_VERIFICATION') ORDER BY torrentId ASC, fileIndex ASC")
    fun observeActiveTransferRows(): Flow<List<TorrentFileEntity>>

    @Query("SELECT COUNT(*) FROM torrent_files WHERE torrentId = :torrentId AND (cloudUploaded = 1 OR stage IN ('REMOTE_VERIFIED', 'LOCAL_DELETE_PENDING', 'COMPLETED'))")
    suspend fun countVerifiedForTorrent(torrentId: String): Int

    @Query("SELECT * FROM torrent_files WHERE stage IN ('DOWNLOAD_COMPLETE', 'UPLOAD_QUEUED') AND cloudUploaded = 0 AND quarantined = 0 AND remoteConflict = 0 AND priority != 'SKIP' ORDER BY torrentId ASC, fileIndex ASC")
    suspend fun getWaitingForUploadSync(): List<TorrentFileEntity>

    @Query("SELECT * FROM torrent_files WHERE torrentId = :torrentId ORDER BY fileIndex ASC LIMIT :limit OFFSET :offset")
    suspend fun getForTorrentPaged(torrentId: String, limit: Int, offset: Int): List<TorrentFileEntity>

    @Query(
        """
        SELECT * FROM torrent_files
        WHERE torrentId = :torrentId
          AND (:search = '' OR LOWER(fileName) LIKE '%' || LOWER(:search) || '%')
          AND (
            :filter = 'ALL'
            OR (:filter = 'DONE' AND (cloudUploaded = 1 OR (sizeBytes > 0 AND downloadedBytes >= sizeBytes)))
            OR (:filter = 'SKIPPED' AND (priority = 'SKIP' OR quarantined = 1))
            OR (:filter = 'DOWNLOADING' AND isInActiveWindow = 1 AND cloudUploaded = 0 AND downloadedBytes < sizeBytes AND priority != 'SKIP' AND quarantined = 0)
            OR (:filter = 'QUEUED' AND isInActiveWindow = 0 AND cloudUploaded = 0 AND downloadedBytes < sizeBytes AND priority != 'SKIP' AND quarantined = 0)
            OR (:filter = 'UPLOADING' AND cloudUploaded = 0 AND sizeBytes > 0 AND downloadedBytes >= sizeBytes AND priority != 'SKIP' AND quarantined = 0)
          )
        ORDER BY isFastestNext DESC, isInActiveWindow DESC, etaScore ASC, fileIndex ASC
        LIMIT :limit OFFSET :offset
        """
    )
    suspend fun queryFilesPaged(
        torrentId: String,
        search: String,
        filter: String,
        limit: Int,
        offset: Int
    ): List<TorrentFileEntity>

    @Query(
        """
        SELECT COUNT(*) FROM torrent_files
        WHERE torrentId = :torrentId
          AND (:search = '' OR LOWER(fileName) LIKE '%' || LOWER(:search) || '%')
          AND (
            :filter = 'ALL'
            OR (:filter = 'DONE' AND (cloudUploaded = 1 OR (sizeBytes > 0 AND downloadedBytes >= sizeBytes)))
            OR (:filter = 'SKIPPED' AND (priority = 'SKIP' OR quarantined = 1))
            OR (:filter = 'DOWNLOADING' AND isInActiveWindow = 1 AND cloudUploaded = 0 AND downloadedBytes < sizeBytes AND priority != 'SKIP' AND quarantined = 0)
            OR (:filter = 'QUEUED' AND isInActiveWindow = 0 AND cloudUploaded = 0 AND downloadedBytes < sizeBytes AND priority != 'SKIP' AND quarantined = 0)
            OR (:filter = 'UPLOADING' AND cloudUploaded = 0 AND sizeBytes > 0 AND downloadedBytes >= sizeBytes AND priority != 'SKIP' AND quarantined = 0)
          )
        """
    )
    suspend fun countFilteredFiles(torrentId: String, search: String, filter: String): Int

    @Query("SELECT COUNT(*) FROM torrent_files WHERE torrentId = :torrentId")
    suspend fun countForTorrent(torrentId: String): Int

    @Query("SELECT COUNT(*) FROM torrent_files WHERE quarantined = 1")
    suspend fun countQuarantinedTotal(): Int

    @Query("SELECT * FROM torrent_files WHERE torrentId = :torrentId ORDER BY fileIndex ASC")
    suspend fun getForTorrentSync(torrentId: String): List<TorrentFileEntity>

    @Query("SELECT * FROM torrent_files WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): TorrentFileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(files: List<TorrentFileEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnoreAll(files: List<TorrentFileEntity>)

    @Query("UPDATE torrent_files SET priority = :priority WHERE id = :id")
    suspend fun updatePriority(id: String, priority: String)

    @Query("UPDATE torrent_files SET downloadedBytes = :downloaded WHERE id = :id")
    suspend fun updateProgress(id: String, downloaded: Long)

    @Query("UPDATE torrent_files SET stage = :stage WHERE id = :id")
    suspend fun updateStage(id: String, stage: String)

    @Query("UPDATE torrent_files SET uploadedBytes = :uploadedBytes WHERE id = :id")
    suspend fun updateUploadedBytes(id: String, uploadedBytes: Long)

    @Query("UPDATE torrent_files SET stage = :stage, remotePath = CASE WHEN :remotePath != '' THEN :remotePath ELSE remotePath END, remoteConflict = :conflict, quarantined = :quarantined WHERE id = :id")
    suspend fun updateRemoteStatus(id: String, stage: String, remotePath: String, conflict: Boolean, quarantined: Boolean)

    @Query(
        "UPDATE torrent_files SET downloadedBytes = :downloaded, speedBytesPerSec = :speedBps, " +
            "etaSeconds = :etaSeconds, etaScore = :etaScore, isInActiveWindow = :inWindow, " +
            "isFastestNext = :isFastest, isStalled = :isStalled WHERE id = :id"
    )
    suspend fun updateSrtfTelemetry(
        id: String,
        downloaded: Long,
        speedBps: Long,
        etaSeconds: Long,
        etaScore: Double,
        inWindow: Boolean,
        isFastest: Boolean,
        isStalled: Boolean
    )

    @Query("UPDATE torrent_files SET uploadFailures = :failures, quarantined = :quarantined, stage = CASE WHEN :quarantined = 1 THEN 'FAILED' ELSE stage END WHERE id = :id")
    suspend fun recordUploadFailure(id: String, failures: Int, quarantined: Boolean)

    @Query("UPDATE torrent_files SET uploadFailures = 0, quarantined = 0, remoteConflict = 0, stage = CASE WHEN cloudUploaded = 1 THEN stage ELSE 'DOWNLOAD_COMPLETE' END WHERE id = :id")
    suspend fun resetQuarantine(id: String)

    @Query("UPDATE torrent_files SET uploadFailures = 0, quarantined = 0, remoteConflict = 0 WHERE torrentId = :torrentId AND cloudUploaded = 0")
    suspend fun resetQuarantineForTorrent(torrentId: String)

    @Query("UPDATE torrent_files SET cloudUploaded = 1, localDeleted = :deleted, stage = :stage, uploadedBytes = sizeBytes, remotePath = CASE WHEN :remotePath != '' THEN :remotePath ELSE remotePath END, uploadFailures = 0, quarantined = 0, remoteConflict = 0 WHERE id = :id")
    suspend fun markUploadedAndDeleted(
        id: String,
        deleted: Boolean,
        stage: String = if (deleted) FileLifecycleStage.COMPLETED.name else FileLifecycleStage.LOCAL_DELETE_PENDING.name,
        remotePath: String = ""
    )

    @Query("DELETE FROM torrent_files WHERE torrentId = :torrentId")
    suspend fun deleteForTorrent(torrentId: String)
}

@Dao
interface UploadCheckpointDao {
    @Query("SELECT * FROM upload_checkpoints WHERE fileRowId = :fileRowId LIMIT 1")
    suspend fun getById(fileRowId: String): UploadCheckpointEntity?

    @Query("SELECT * FROM upload_checkpoints")
    suspend fun getAllSync(): List<UploadCheckpointEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(checkpoint: UploadCheckpointEntity)

    @Query("DELETE FROM upload_checkpoints WHERE fileRowId = :fileRowId")
    suspend fun deleteById(fileRowId: String)

    @Query("DELETE FROM upload_checkpoints WHERE fileRowId LIKE :prefix || '%'")
    suspend fun deleteForTorrentPrefix(prefix: String)
}

@Dao
interface TorrentTaskLedgerDao {
    @Query("SELECT * FROM torrent_task_ledger")
    fun observeAll(): Flow<List<TorrentTaskLedgerEntity>>

    @Query("SELECT * FROM torrent_task_ledger WHERE infoHash = :infoHash ORDER BY fileIndex ASC")
    fun observeForHash(infoHash: String): Flow<List<TorrentTaskLedgerEntity>>

    @Query("SELECT * FROM torrent_task_ledger WHERE infoHash = :infoHash ORDER BY fileIndex ASC")
    suspend fun getForHashSync(infoHash: String): List<TorrentTaskLedgerEntity>

    @Query("SELECT * FROM torrent_task_ledger ORDER BY infoHash ASC, fileIndex ASC")
    suspend fun getAllSync(): List<TorrentTaskLedgerEntity>

    @Query("SELECT * FROM torrent_task_ledger WHERE infoHash = :infoHash AND fileIndex = :fileIndex LIMIT 1")
    suspend fun getByHashAndIndex(infoHash: String, fileIndex: Int): TorrentTaskLedgerEntity?

    @Query("SELECT fileIndex FROM torrent_task_ledger WHERE infoHash = :infoHash AND status = 'UPLOADED'")
    suspend fun getUploadedIndices(infoHash: String): List<Int>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnoreAll(entries: List<TorrentTaskLedgerEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entries: List<TorrentTaskLedgerEntity>)

    @Query(
        """
        UPDATE torrent_task_ledger
        SET status = CASE
            WHEN status = 'UPLOADED' AND :status != 'UPLOADED' THEN status
            ELSE :status
        END,
        remotePath = CASE WHEN :remotePath != '' THEN :remotePath ELSE remotePath END,
        updatedAtMs = :nowMs
        WHERE id = :id
        """
    )
    suspend fun updateStatus(id: String, status: String, remotePath: String = "", nowMs: Long = System.currentTimeMillis())

    @Query("UPDATE torrent_task_ledger SET status = 'PENDING', updatedAtMs = :nowMs WHERE infoHash = :infoHash AND status = 'DOWNLOADING'")
    suspend fun resetDownloadingToPending(infoHash: String, nowMs: Long = System.currentTimeMillis())

    @Query("DELETE FROM torrent_task_ledger WHERE infoHash = :infoHash")
    suspend fun deleteForHash(infoHash: String)
}
