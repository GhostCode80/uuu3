package com.example

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import com.example.data.AirMountDatabase
import com.example.data.FileLifecycleStage
import com.example.data.LedgerFileStatus
import com.example.data.RemoteFile
import com.example.data.TorrentEntity
import com.example.data.TorrentFileEntity
import com.example.data.TorrentFilePriority
import com.example.data.TorrentState
import com.example.data.TorrentTaskLedgerEntity
import com.example.data.TransferEntity
import com.example.data.TransferStatus
import com.example.data.TransferType
import com.example.data.computeDashboardProgressSummary
import com.example.data.computeTorrentProgressMetrics
import com.example.data.isBitTorrentPaddingFile
import com.example.protocol.RemotePathConflictException
import com.example.protocol.TeraBoxCloudProvider
import com.example.torrent.SrtfScheduler
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.Priority
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36]) // Pinned to API 36 for Robolectric 4.16.1
class SequentialReliabilityV8Test {

    @Test
    fun srtfScheduler_strictSequentialSelectsExactlyOneFileByFileIndex() {
        val scheduler = SrtfScheduler()
        val files = listOf(
            TorrentFileEntity(
                id = "t1::0",
                torrentId = "t1",
                fileIndex = 0,
                relativePath = "Show/.pad/128",
                fileName = "128",
                sizeBytes = 1024L,
                isPaddingFile = true
            ),
            TorrentFileEntity(
                id = "t1::1",
                torrentId = "t1",
                fileIndex = 1,
                relativePath = "Show/ep01.mkv",
                fileName = "ep01.mkv",
                sizeBytes = 100_000_000L,
                downloadedBytes = 100_000_000L,
                stage = FileLifecycleStage.DOWNLOAD_COMPLETE.name
            ),
            TorrentFileEntity(
                id = "t1::2",
                torrentId = "t1",
                fileIndex = 2,
                relativePath = "Show/ep02.mkv",
                fileName = "ep02.mkv",
                sizeBytes = 100_000_000L,
                downloadedBytes = 100_000_000L,
                stage = FileLifecycleStage.UPLOAD_QUEUED.name
            ),
            TorrentFileEntity(
                id = "t1::3",
                torrentId = "t1",
                fileIndex = 3,
                relativePath = "Show/ep03.mkv",
                fileName = "ep03.mkv",
                sizeBytes = 100_000_000L,
                downloadedBytes = 25_000_000L,
                stage = FileLifecycleStage.DOWNLOADING.name
            ),
            TorrentFileEntity(
                id = "t1::4",
                torrentId = "t1",
                fileIndex = 4,
                relativePath = "Show/ep04.mkv",
                fileName = "ep04.mkv",
                sizeBytes = 50_000_000L,
                downloadedBytes = 0L,
                stage = FileLifecycleStage.DISCOVERED.name
            )
        )

        val result = scheduler.rankAndPlan(
            torrentId = "t1",
            files = files,
            fileProgress = null,
            totalDownloadSpeedBps = 1_000_000L,
            seeds = 5,
            peers = 10,
            windowSize = 4,
            fastestFirstEnabled = false,
            isTeraBoxTarget = true
        )

        assertEquals("1× SEQUENTIAL", result.windowDecision.modeLabel)
        assertEquals(Priority.IGNORE, result.priorityArray[0]) // padding
        assertEquals(Priority.IGNORE, result.priorityArray[1]) // DOWNLOAD_COMPLETE
        assertEquals(Priority.IGNORE, result.priorityArray[2]) // UPLOAD_QUEUED
        assertTrue(result.priorityArray[3] != Priority.IGNORE) // first eligible incomplete by fileIndex ASC
        assertEquals(Priority.IGNORE, result.priorityArray[4]) // queued behind fileIndex 3
        assertEquals(3, result.activeDownloadFile?.fileIndex)
    }

    @Test
    fun srtfScheduler_ignoresAllCompletedAndVerifiedStagesAndOversizeTeraBoxFiles() {
        val scheduler = SrtfScheduler()
        val files = listOf(
            TorrentFileEntity("t2::0", "t2", 0, "a.mkv", "a.mkv", 100L, 100L, stage = FileLifecycleStage.UPLOADING.name),
            TorrentFileEntity("t2::1", "t2", 1, "b.mkv", "b.mkv", 100L, 100L, stage = FileLifecycleStage.REMOTE_VERIFIED.name),
            TorrentFileEntity("t2::2", "t2", 2, "c.mkv", "c.mkv", 100L, 100L, stage = FileLifecycleStage.LOCAL_DELETE_PENDING.name),
            TorrentFileEntity("t2::3", "t2", 3, "d.mkv", "d.mkv", 100L, 100L, cloudUploaded = true, localDeleted = true, stage = FileLifecycleStage.COMPLETED.name),
            TorrentFileEntity("t2::4", "t2", 4, "huge.mkv", "huge.mkv", TeraBoxCloudProvider.MAX_SINGLE_FILE_BYTES + 10L, 0L, stage = FileLifecycleStage.DISCOVERED.name),
            TorrentFileEntity("t2::5", "t2", 5, "conflict.mkv", "conflict.mkv", 100L, 100L, remoteConflict = true, stage = FileLifecycleStage.REMOTE_CONFLICT.name)
        )

        val result = scheduler.rankAndPlan(
            torrentId = "t2",
            files = files,
            fileProgress = null,
            totalDownloadSpeedBps = 500_000L,
            seeds = 2,
            peers = 4,
            windowSize = 3,
            fastestFirstEnabled = false,
            isTeraBoxTarget = true
        )

        for (i in 0..5) {
            assertEquals("File index $i must stay Priority.IGNORE", Priority.IGNORE, result.priorityArray[i])
        }
        assertEquals(null, result.activeDownloadFile)
    }

    @Test
    fun progressMetrics_handlesDualCountersZeroBytePaddingSkipAndPostDeletePersistence() {
        val torrent = TorrentEntity(
            id = "tor_p1",
            infoHash = "0123456789abcdef0123456789abcdef01234567",
            name = "Season",
            magnetOrUri = "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567",
            targetDriveId = "tbox_1",
            downloadToCloud = true,
            state = TorrentState.UPLOADING.name
        )
        val files = listOf(
            // Padding file (excluded)
            TorrentFileEntity("tor_p1::0", "tor_p1", 0, "Season/.pad/10", "10", sizeBytes = 500L, isPaddingFile = true),
            // User-skipped file (excluded)
            TorrentFileEntity("tor_p1::1", "tor_p1", 1, "Season/extras.mkv", "extras.mkv", sizeBytes = 500L, priority = TorrentFilePriority.SKIP.name),
            // Verified & locally deleted (counts as both DL & UL done)
            TorrentFileEntity("tor_p1::2", "tor_p1", 2, "Season/ep1.mkv", "ep1.mkv", sizeBytes = 100L, downloadedBytes = 100L, uploadedBytes = 100L, cloudUploaded = true, localDeleted = true, stage = FileLifecycleStage.COMPLETED.name),
            // Currently uploading (counts as DL done, NOT UL verified yet, partial UL bytes included)
            TorrentFileEntity("tor_p1::3", "tor_p1", 3, "Season/ep2.mkv", "ep2.mkv", sizeBytes = 100L, downloadedBytes = 100L, uploadedBytes = 50L, stage = FileLifecycleStage.UPLOADING.name),
            // Zero-byte eligible file (DL done, UL not verified)
            TorrentFileEntity("tor_p1::4", "tor_p1", 4, "Season/empty.flag", "empty.flag", sizeBytes = 0L, downloadedBytes = 0L, stage = FileLifecycleStage.DOWNLOAD_COMPLETE.name),
            // Incomplete download
            TorrentFileEntity("tor_p1::5", "tor_p1", 5, "Season/ep3.mkv", "ep3.mkv", sizeBytes = 200L, downloadedBytes = 50L, stage = FileLifecycleStage.DOWNLOADING.name)
        )

        val m = computeTorrentProgressMetrics(torrent, files)
        assertEquals(4, m.totalEligibleFiles) // indices 2,3,4,5
        assertEquals(3, m.downloadedFiles)    // indices 2,3,4
        assertEquals(1, m.uploadedFiles)      // only index 2
        assertEquals(400L, m.totalEligibleBytes)
        assertEquals(250L, m.downloadedBytes) // 100 + 100 + 0 + 50
        assertEquals(150L, m.uploadedBytes)   // 100 + 50 + 0 + 0
        assertEquals(75f, m.dlFilePercent, 0.01f)
        assertEquals(62.5f, m.dlBytePercent, 0.01f)
        assertEquals(25f, m.ulFilePercent, 0.01f)
        assertEquals(37.5f, m.ulBytePercent, 0.01f)
        assertEquals("ep2.mkv", m.activeFileName)
        assertEquals(FileLifecycleStage.UPLOADING, m.activeStage)

        // Empty files edge case (no NaN)
        val emptyMetrics = computeTorrentProgressMetrics(torrent, emptyList(), emptyList())
        assertFalse(emptyMetrics.dlBytePercent.isNaN())
        assertFalse(emptyMetrics.ulBytePercent.isNaN())

        // Dashboard aggregation
        val dash = computeDashboardProgressSummary(listOf(torrent), mapOf(torrent.id to m))
        assertEquals(4, dash.totalFiles)
        assertEquals(1, dash.uploadedFiles)
        assertTrue(dash.hasActiveTask)
        assertEquals("ep2.mkv", dash.activeFileName)
    }

    @Test
    fun paddingHelper_andRemoteConflictModels() {
        assertTrue(isBitTorrentPaddingFile("Show/.pad/1024", "1024"))
        assertTrue(isBitTorrentPaddingFile("Show/_____padding_file_0_test____", "_____padding_file_0_test____"))
        assertFalse(isBitTorrentPaddingFile("Show/Season 1/ep01.mkv", "ep01.mkv"))

        val ex = RemotePathConflictException(
            remotePath = "/Torrents/Show/ep01.mkv",
            localSize = 100L,
            remoteSize = 90L,
            message = "Remote conflict: size mismatch"
        )
        assertEquals("/Torrents/Show/ep01.mkv", ex.remotePath)
        assertTrue(ex.message!!.contains("Remote conflict"))

        val rf = RemoteFile(name = "ep01.mkv", path = "/Torrents/Show/ep01.mkv", isDirectory = false, sizeBytes = 42L, md5 = "abc123")
        assertEquals("abc123", rf.md5)
    }

    @Test
    fun sharedPieceIntervalOverlap_detectsInteriorAndEdgeOverlap() {
        fun overlaps(aStart: Int, aEnd: Int, bStart: Int, bEnd: Int): Boolean {
            return aStart <= bEnd && bStart <= aEnd
        }
        // Interior overlap: file A is strictly inside file B's piece range
        assertTrue(overlaps(5, 6, 1, 10))
        // Reverse interior overlap
        assertTrue(overlaps(1, 10, 5, 6))
        // Single boundary shared piece
        assertTrue(overlaps(1, 5, 5, 9))
        // Completely disjoint
        assertFalse(overlaps(1, 4, 5, 9))
    }

    @Test
    fun migration7To8_deduplicatesLedgerAndBackfillsColumns() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_migration_7_8.db"
        context.deleteDatabase(dbName)

        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(7) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            """
                            CREATE TABLE torrent_task_ledger (
                                id TEXT NOT NULL PRIMARY KEY,
                                infoHash TEXT NOT NULL,
                                fileIndex INTEGER NOT NULL,
                                relativePath TEXT NOT NULL,
                                sizeBytes INTEGER NOT NULL,
                                status TEXT NOT NULL,
                                remotePath TEXT NOT NULL,
                                updatedAtMs INTEGER NOT NULL
                            )
                            """.trimIndent()
                        )
                        db.execSQL(
                            """
                            CREATE TABLE torrent_files (
                                id TEXT NOT NULL PRIMARY KEY,
                                torrentId TEXT NOT NULL,
                                fileIndex INTEGER NOT NULL,
                                relativePath TEXT NOT NULL,
                                fileName TEXT NOT NULL,
                                sizeBytes INTEGER NOT NULL,
                                downloadedBytes INTEGER NOT NULL,
                                priority TEXT NOT NULL,
                                cloudUploaded INTEGER NOT NULL,
                                localDeleted INTEGER NOT NULL,
                                speedBytesPerSec INTEGER NOT NULL,
                                etaSeconds INTEGER NOT NULL,
                                etaScore REAL NOT NULL,
                                isInActiveWindow INTEGER NOT NULL,
                                isFastestNext INTEGER NOT NULL,
                                isStalled INTEGER NOT NULL,
                                uploadFailures INTEGER NOT NULL,
                                quarantined INTEGER NOT NULL
                            )
                            """.trimIndent()
                        )
                        db.execSQL(
                            """
                            CREATE TABLE transfers (
                                id TEXT NOT NULL PRIMARY KEY,
                                type TEXT NOT NULL,
                                fileName TEXT NOT NULL,
                                sourceDriveId TEXT NOT NULL,
                                sourcePath TEXT NOT NULL,
                                targetDriveId TEXT NOT NULL,
                                targetPath TEXT NOT NULL,
                                totalBytes INTEGER NOT NULL,
                                transferredBytes INTEGER NOT NULL,
                                speedBytesPerSec INTEGER NOT NULL,
                                status TEXT NOT NULL,
                                errorMessage TEXT NOT NULL,
                                createdAtMs INTEGER NOT NULL
                            )
                            """.trimIndent()
                        )
                        // Insert duplicate ledger rows (UPLOADED must survive over PENDING)
                        db.execSQL("INSERT INTO torrent_task_ledger VALUES ('a1', 'hash1', 0, 'ep1.mkv', 100, 'PENDING', '', 1000)")
                        db.execSQL("INSERT INTO torrent_task_ledger VALUES ('a2', 'hash1', 0, 'ep1.mkv', 100, 'UPLOADED', '/Torrents/ep1.mkv', 900)")
                        // Insert legacy torrent_files rows
                        db.execSQL("INSERT INTO torrent_files VALUES ('t::0','t',0,'ep1.mkv','ep1.mkv',100,100,'NORMAL',1,1,0,0,0.0,0,0,0,0,0)")
                        db.execSQL("INSERT INTO torrent_files VALUES ('t::1','t',1,'ep2.mkv','ep2.mkv',200,200,'NORMAL',0,0,0,0,0.0,0,0,0,0,0)")
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )

        val db = helper.writableDatabase
        AirMountDatabase.MIGRATION_7_8.migrate(db)

        // Verify dedup kept exactly 1 row with UPLOADED status
        db.query("SELECT status, remotePath FROM torrent_task_ledger WHERE infoHash='hash1' AND fileIndex=0").use { c ->
            assertEquals(1, c.count)
            assertTrue(c.moveToFirst())
            assertEquals("UPLOADED", c.getString(0))
            assertEquals("/Torrents/ep1.mkv", c.getString(1))
        }

        // Verify UNIQUE constraint rejects duplicate (infoHash, fileIndex)
        var duplicateRejected = false
        try {
            db.execSQL("INSERT INTO torrent_task_ledger VALUES ('a3', 'hash1', 0, 'ep1.mkv', 100, 'PENDING', '', 2000)")
        } catch (_: android.database.sqlite.SQLiteConstraintException) {
            duplicateRejected = true
        }
        assertTrue("UNIQUE index on (infoHash, fileIndex) must reject duplicates", duplicateRejected)

        // Verify torrent_files stage & uploadedBytes backfill
        db.query("SELECT stage, uploadedBytes FROM torrent_files WHERE id='t::0'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("COMPLETED", c.getString(0))
            assertEquals(100L, c.getLong(1))
        }
        db.query("SELECT stage, uploadedBytes FROM torrent_files WHERE id='t::1'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("DOWNLOAD_COMPLETE", c.getString(0))
            assertEquals(0L, c.getLong(1))
        }

        // Verify transfers lock columns exist
        db.query("SELECT workerLockOwner, lockTimestamp FROM transfers").use { c ->
            assertNotNull(c)
            assertEquals(2, c.columnCount)
        }

        helper.close()
        context.deleteDatabase(dbName)
    }

    @Test
    fun roomV8_claimLockIsAtomicAndLedgerNeverDowngradesUploaded() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AirMountDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val transfer = TransferEntity(
                id = "tx_1",
                type = TransferType.UPLOAD.name,
                fileName = "ep1.mkv",
                sourceDriveId = "local",
                sourceDriveLabel = "L: Local",
                sourcePath = "/tmp/ep1.mkv",
                targetDriveId = "tbox",
                targetDriveLabel = "T: TeraBox",
                targetPath = "/Torrents/Show/ep1.mkv",
                totalBytes = 1000L,
                status = TransferStatus.QUEUED.name
            )
            db.transferDao().upsert(transfer)

            val now = 10_000L
            val leaseDurationMs = 5_000L
            assertTrue(db.transferDao().claimLock("tx_1", "workerA", now, leaseDurationMs))
            // Second worker cannot steal fresh lock
            assertFalse(db.transferDao().claimLock("tx_1", "workerB", now + 100L, leaseDurationMs))
            // After lock expires (> 5,000ms), workerB can acquire
            assertTrue(db.transferDao().claimLock("tx_1", "workerB", now + 6_000L, leaseDurationMs))
            // WorkerA cannot release WorkerB's lock
            db.transferDao().releaseLock("tx_1", "workerA")
            assertEquals("workerB", db.transferDao().getById("tx_1")?.workerLockOwner)
            db.transferDao().releaseLock("tx_1", "workerB")
            assertEquals("", db.transferDao().getById("tx_1")?.workerLockOwner)

            // Ledger non-downgrade check
            val ledger = TorrentTaskLedgerEntity(
                id = "h::0",
                infoHash = "h",
                torrentName = "Show",
                fileIndex = 0,
                relativePath = "Show/ep1.mkv",
                fileName = "ep1.mkv",
                sizeBytes = 1000L,
                status = LedgerFileStatus.UPLOADED.name,
                remotePath = "/Torrents/Show/ep1.mkv"
            )
            db.torrentTaskLedgerDao().upsertAll(listOf(ledger))
            db.torrentTaskLedgerDao().updateStatus("h::0", LedgerFileStatus.FAILED.name)
            assertEquals(LedgerFileStatus.UPLOADED.name, db.torrentTaskLedgerDao().getByHashAndIndex("h", 0)?.status)
        } finally {
            db.close()
        }
    }
}
