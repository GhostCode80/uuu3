package com.example.data

import android.content.Context
import android.os.StatFs
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import java.io.File

@Database(
    entities = [
        DriveEntity::class,
        TransferEntity::class,
        ConnectionLogEntity::class,
        PinnedFileEntity::class,
        TorrentEntity::class,
        TorrentFileEntity::class,
        UploadCheckpointEntity::class,
        TorrentTaskLedgerEntity::class
    ],
    version = 10,
    exportSchema = false
)
abstract class AirMountDatabase : RoomDatabase() {
    abstract fun driveDao(): DriveDao
    abstract fun transferDao(): TransferDao
    abstract fun connectionLogDao(): ConnectionLogDao
    abstract fun pinnedFileDao(): PinnedFileDao
    abstract fun torrentDao(): TorrentDao
    abstract fun torrentFileDao(): TorrentFileDao
    abstract fun uploadCheckpointDao(): UploadCheckpointDao
    abstract fun torrentTaskLedgerDao(): TorrentTaskLedgerDao

    companion object {
        const val DEFAULT_LOCAL_DRIVE_ID = "local_vault_default"

        internal val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS upload_checkpoints (
                        fileRowId TEXT NOT NULL PRIMARY KEY,
                        driveId TEXT NOT NULL,
                        remotePath TEXT NOT NULL,
                        workingHost TEXT NOT NULL,
                        uploadId TEXT NOT NULL,
                        blockListJson TEXT NOT NULL,
                        totalSizeBytes INTEGER NOT NULL,
                        chunkSizeBytes INTEGER NOT NULL,
                        nextPartSeq INTEGER NOT NULL,
                        uploadedBytes INTEGER NOT NULL,
                        updatedAtMs INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL("ALTER TABLE torrent_files ADD COLUMN uploadFailures INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE torrent_files ADD COLUMN quarantined INTEGER NOT NULL DEFAULT 0")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_torrent_files_torrentId_fileIndex ON torrent_files(torrentId, fileIndex)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_torrent_files_torrentId_fileName ON torrent_files(torrentId, fileName)")
            }
        }

        internal val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE torrents ADD COLUMN category TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE torrents ADD COLUMN tags TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE torrents ADD COLUMN autoManage INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE torrents ADD COLUMN firstLastPiecesFirst INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE torrents ADD COLUMN maxDlLimitKbps INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE torrents ADD COLUMN maxUlLimitKbps INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE torrents ADD COLUMN shareRatioLimit REAL NOT NULL DEFAULT 0.0")
                db.execSQL("ALTER TABLE torrents ADD COLUMN forceStarted INTEGER NOT NULL DEFAULT 0")
            }
        }

        internal val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS torrent_task_ledger (
                        id TEXT NOT NULL PRIMARY KEY,
                        infoHash TEXT NOT NULL,
                        torrentName TEXT NOT NULL,
                        fileIndex INTEGER NOT NULL,
                        relativePath TEXT NOT NULL,
                        fileName TEXT NOT NULL,
                        sizeBytes INTEGER NOT NULL,
                        status TEXT NOT NULL,
                        remotePath TEXT NOT NULL,
                        updatedAtMs INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_torrent_task_ledger_infoHash ON torrent_task_ledger(infoHash)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_torrent_task_ledger_infoHash_status ON torrent_task_ledger(infoHash, status)")
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 1. Safely reconcile any duplicate (infoHash, fileIndex) rows in torrent_task_ledger
                //    before creating the UNIQUE index (keep UPLOADED first, then FAILED, DOWNLOADING, PENDING, newest updatedAtMs).
                db.execSQL(
                    """
                    DELETE FROM torrent_task_ledger
                    WHERE EXISTS (
                        SELECT 1 FROM torrent_task_ledger AS keep
                        WHERE keep.infoHash = torrent_task_ledger.infoHash
                          AND keep.fileIndex = torrent_task_ledger.fileIndex
                          AND (
                              (CASE keep.status
                                  WHEN 'UPLOADED' THEN 0
                                  WHEN 'FAILED' THEN 1
                                  WHEN 'DOWNLOADING' THEN 2
                                  ELSE 3
                              END) < (CASE torrent_task_ledger.status
                                  WHEN 'UPLOADED' THEN 0
                                  WHEN 'FAILED' THEN 1
                                  WHEN 'DOWNLOADING' THEN 2
                                  ELSE 3
                              END)
                              OR (
                                  (CASE keep.status
                                      WHEN 'UPLOADED' THEN 0
                                      WHEN 'FAILED' THEN 1
                                      WHEN 'DOWNLOADING' THEN 2
                                      ELSE 3
                                  END) = (CASE torrent_task_ledger.status
                                      WHEN 'UPLOADED' THEN 0
                                      WHEN 'FAILED' THEN 1
                                      WHEN 'DOWNLOADING' THEN 2
                                      ELSE 3
                                  END)
                                  AND (keep.updatedAtMs > torrent_task_ledger.updatedAtMs
                                      OR (keep.updatedAtMs = torrent_task_ledger.updatedAtMs AND keep.id < torrent_task_ledger.id))
                              )
                          )
                    )
                    """.trimIndent()
                )
                // Android API < 30 SQLite may lack window functions on older devices; recreate cleanly only if index fails
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS index_torrent_task_ledger_infoHash_fileIndex ON torrent_task_ledger(infoHash, fileIndex)"
                )

                // 2. Add explicit lifecycle & upload tracking columns to torrent_files with safe defaults
                db.execSQL("ALTER TABLE torrent_files ADD COLUMN stage TEXT NOT NULL DEFAULT 'DISCOVERED'")
                db.execSQL("ALTER TABLE torrent_files ADD COLUMN uploadedBytes INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE torrent_files ADD COLUMN remotePath TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE torrent_files ADD COLUMN remoteConflict INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE torrent_files ADD COLUMN isPaddingFile INTEGER NOT NULL DEFAULT 0")

                // Backfill existing rows cleanly without losing progress
                db.execSQL(
                    """
                    UPDATE torrent_files
                    SET stage = CASE
                        WHEN cloudUploaded = 1 AND localDeleted = 1 THEN 'COMPLETED'
                        WHEN cloudUploaded = 1 THEN 'LOCAL_DELETE_PENDING'
                        WHEN quarantined = 1 THEN 'FAILED'
                        WHEN sizeBytes > 0 AND downloadedBytes >= sizeBytes THEN 'DOWNLOAD_COMPLETE'
                        WHEN isInActiveWindow = 1 THEN 'DOWNLOADING'
                        ELSE 'DISCOVERED'
                    END,
                    uploadedBytes = CASE WHEN cloudUploaded = 1 THEN sizeBytes ELSE 0 END
                    """.trimIndent()
                )

                // 3. Add cross-worker lease lock columns to transfers
                db.execSQL("ALTER TABLE transfers ADD COLUMN workerLockOwner TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE transfers ADD COLUMN lockTimestamp INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE transfers ADD COLUMN leaseExpiresAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE transfers ADD COLUMN fencingToken INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    """
                    UPDATE transfers
                    SET leaseExpiresAt = CASE
                        WHEN workerLockOwner != '' AND lockTimestamp > 0 THEN lockTimestamp + 300000
                        ELSE 0
                    END
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE torrents ADD COLUMN engineProfile TEXT NOT NULL DEFAULT 'SEQUENTIAL'")
            }
        }

        @Volatile
        private var INSTANCE: AirMountDatabase? = null

        fun getInstance(context: Context): AirMountDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AirMountDatabase::class.java,
                    "airmount_db"
                )
                    .addMigrations(
                        MIGRATION_4_5,
                        MIGRATION_5_6,
                        MIGRATION_6_7,
                        MIGRATION_7_8,
                        MIGRATION_8_9,
                        MIGRATION_9_10
                    )
                    .build()
                    .also { INSTANCE = it }
            }
        }

        suspend fun seedDefaultDriveIfEmpty(context: Context, db: AirMountDatabase) {
            if (db.driveDao().count() > 0) return

            val root = File(context.filesDir, "mounts/$DEFAULT_LOCAL_DRIVE_ID").apply {
                mkdirs()
                File(this, "Documents").mkdirs()
                File(this, "Backups").mkdirs()
                File(this, "Photos").mkdirs()
                File(this, "Workspace").mkdirs()
            }

            val readme = File(root, "Welcome_AirMount.md")
            if (!readme.exists()) {
                readme.writeText(
                    """
                    # Welcome to AirMount

                    This is a real mounted local disk (**L:\\**) stored in your device's private storage.
                    Every folder and file here is real — edit this file, save it back in place, or copy it straight to a WebDAV or FTP drive!

                    ## Supported Drive Engines (100% Free)
                    - **WebDAV / Nextcloud / ownCloud / Koofr / Synology NAS**
                    - **FTP Server** (passive binary streaming & full file ops)
                    - **HTTP Directory Index** (Apache / nginx / Python file servers)
                    - **Android Folder (SAF)** (mount SD cards, Downloads, USB OTG, or cloud providers)
                    - **Local Vault Drives** (fast offline staging & mirror workspace)

                    ## Android System Integration
                    Mounted drives are exposed through Android's **Storage Access Framework (`DocumentsProvider`)** so they appear right inside the system **Files** app and third-party apps.
                    """.trimIndent()
                )
            }

            val notes = File(root, "Documents/quick_notes.txt")
            if (!notes.exists()) {
                notes.writeText("AirMount checklist:\n1. Tap '+' on Drives to connect WebDAV, FTP, or an Android folder.\n2. Use Compare & Sync in Transfers to mirror two mounted folders.\n3. Edit .txt, .md, .json, and code files directly in place.\n")
            }

            val config = File(root, "Workspace/mount_config.json")
            if (!config.exists()) {
                config.writeText(
                    """
                    {
                      "app": "AirMount",
                      "driveLetter": "L:",
                      "cacheMode": "SMART_CACHE",
                      "encryption": "AES-256-GCM (Android Keystore)"
                    }
                    """.trimIndent()
                )
            }

            val stat = runCatching { StatFs(root.absolutePath) }.getOrNull()
            val total = stat?.totalBytes ?: -1L
            val free = stat?.availableBytes ?: 0L
            val used = if (total > 0L) (total - free).coerceAtLeast(0L) else -1L

            db.driveDao().upsert(
                DriveEntity(
                    id = DEFAULT_LOCAL_DRIVE_ID,
                    name = "Local Vault",
                    driveLetter = "L",
                    protocol = DriveProtocol.LOCAL.name,
                    basePath = "/",
                    isMounted = true,
                    autoMountOnStartup = true,
                    readOnly = false,
                    cacheMode = CacheMode.OFFLINE_MIRROR.name,
                    cacheLimitMb = 500,
                    accentIndex = 0,
                    totalSpaceBytes = total,
                    usedSpaceBytes = used,
                    lastConnectedMs = System.currentTimeMillis()
                )
            )
            db.connectionLogDao().insert(
                ConnectionLogEntity(
                    driveName = "Local Vault (L:)",
                    protocol = DriveProtocol.LOCAL.shortCode,
                    success = true,
                    message = "Default local disk initialized and mounted",
                    latencyMs = 1L
                )
            )
        }
    }
}
