package com.example

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.AirMountDatabase
import com.example.data.DriveEntity
import com.example.data.DriveProtocol
import com.example.data.FileLifecycleStage
import com.example.data.TorrentEntity
import com.example.data.TorrentFileEntity
import com.example.data.TorrentState
import com.example.diagnostics.AppEventLogger
import com.example.diagnostics.EventCategory
import com.example.diagnostics.EventLevel
import com.example.protocol.WebDavDriveClient
import com.example.torrent.TorrentCloudService
import com.example.torrent.TorrentEngineProfile
import com.example.torrent.TraditionalScheduler
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OptimizationReliabilityTest {

    @Test
    fun setEngineProfileForAllActive_updatesAllActiveStatesAndSkipsCompletedAndError() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AirMountDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val states = listOf(
                TorrentState.QUEUED,
                TorrentState.METADATA,
                TorrentState.DOWNLOADING,
                TorrentState.PAUSED_CAP,
                TorrentState.UPLOADING,
                TorrentState.PAUSED,
                TorrentState.COMPLETED,
                TorrentState.ERROR
            )
            states.forEachIndexed { idx, state ->
                db.torrentDao().upsert(
                    TorrentEntity(
                        id = "t_$idx",
                        name = "Torrent $idx",
                        infoHash = idx.toString().padStart(40, 'a'),
                        magnetOrUri = "magnet:?xt=urn:btih:${idx.toString().padStart(40, 'a')}",
                        targetDriveId = "tbox_1",
                        state = state.name,
                        engineProfile = TorrentEngineProfile.SEQUENTIAL.name
                    )
                )
            }

            db.torrentDao().setEngineProfileForAllActive(TorrentEngineProfile.TRADITIONAL.name)

            val all = db.torrentDao().getAllSync().associateBy { it.state }
            for (active in listOf(
                TorrentState.QUEUED,
                TorrentState.METADATA,
                TorrentState.DOWNLOADING,
                TorrentState.PAUSED_CAP,
                TorrentState.UPLOADING,
                TorrentState.PAUSED
            )) {
                assertEquals(
                    "Active state ${active.name} must switch to TRADITIONAL",
                    TorrentEngineProfile.TRADITIONAL.name,
                    all[active.name]?.engineProfile
                )
            }
            assertEquals(TorrentEngineProfile.SEQUENTIAL.name, all[TorrentState.COMPLETED.name]?.engineProfile)
            assertEquals(TorrentEngineProfile.SEQUENTIAL.name, all[TorrentState.ERROR.name]?.engineProfile)
        } finally {
            db.close()
        }
    }

    @Test
    fun canSafelyDeleteLocalFile_failsSafeWhenEngineOfflineAndUnfinishedExist() {
        val validHash = "0123456789abcdef0123456789abcdef01234567"
        // No unfinished siblings -> safe to delete even when engine is offline
        assertTrue(TorrentCloudService.canSafelyDeleteLocalFile(validHash, 0, emptySet()))
        // Unfinished siblings + offline session -> MUST fail-safe (false)
        assertFalse(TorrentCloudService.canSafelyDeleteLocalFile(validHash, 0, setOf(1)))
        // Unfinished siblings + invalid hash -> MUST fail-safe (false)
        assertFalse(TorrentCloudService.canSafelyDeleteLocalFile("short", 0, setOf(1)))
    }

    @Test
    fun webDavDriveClient_doesNotBypassTlsEvenWhenLegacyFlagSet() {
        val drive = DriveEntity(
            id = "wd_1",
            name = "NAS",
            driveLetter = "W",
            protocol = DriveProtocol.WEBDAV.name,
            hostUrl = "https://example.com",
            useTls = true,
            allowSelfSigned = true
        )
        val client = WebDavDriveClient(drive, "secret")
        val okClient = client.client
        // Default OkHostnameVerifier must reject a mismatched hostname even with legacy allowSelfSigned=true
        assertNotNull(okClient.hostnameVerifier)
        assertTrue(
            "Default OkHttp hostname verifier must be preserved (no wildcard bypass)",
            okClient.hostnameVerifier.javaClass.name.contains("OkHostnameVerifier")
        )
    }

    @Test
    fun appEventLogger_redactsSecretsBeforeStoring() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        AppEventLogger.init(context)
        AppEventLogger.clear()
        AppEventLogger.log(
            EventLevel.WARN,
            EventCategory.CLOUD,
            "Request failed Authorization: Bearer super_secret_token_123&bdstoken=abc999"
        )
        val latest = AppEventLogger.events.value.firstOrNull()
        assertNotNull(latest)
        val msg = latest!!.message
        assertFalse("Bearer token must be redacted: $msg", msg.contains("super_secret_token_123"))
        assertFalse("bdstoken must be redacted: $msg", msg.contains("abc999"))
        assertTrue("Expected [REDACTED] marker: $msg", msg.contains("[REDACTED]"))
    }

    @Test
    fun traditionalScheduler_reportsStorageBlockedWhenNoFileFitsBudget() {
        val mb = 1024L * 1024L
        val files = listOf(
            TorrentFileEntity(
                id = "t::0",
                torrentId = "t",
                fileIndex = 0,
                relativePath = "ep1.mkv",
                fileName = "ep1.mkv",
                sizeBytes = 500L * mb,
                downloadedBytes = 100L * mb, // 400 MB remaining
                stage = FileLifecycleStage.DOWNLOADING.name
            ),
            TorrentFileEntity(
                id = "t::1",
                torrentId = "t",
                fileIndex = 1,
                relativePath = "ep2.mkv",
                fileName = "ep2.mkv",
                sizeBytes = 350L * mb,
                downloadedBytes = 0L, // 350 MB remaining
                stage = FileLifecycleStage.DISCOVERED.name
            )
        )

        val blockedPlan = TraditionalScheduler.plan(
            files = files,
            uploadedLedgerIndices = emptySet(),
            config = TraditionalScheduler.Config(
                maxSimultaneousFiles = 0,
                downloadToCloud = true,
                targetIsTeraBox = true,
                isLargeCapActive = true,
                sandboxFillRatio = 0.90f,
                adaptivePolicy = TraditionalScheduler.AdaptivePolicy(enabled = true),
                availableBudgetBytes = 200L * mb // smaller than smallest remaining (350 MB)
            )
        )
        assertTrue(blockedPlan.storageBlocked)
        assertTrue(blockedPlan.storageBlockedReason.contains("STORAGE_BLOCKED"))
        assertTrue(blockedPlan.selectionReason.contains("STORAGE_BLOCKED"))
        // Still prefers started file so in-flight progress is never abandoned
        assertEquals(setOf(0), blockedPlan.activeFileIndices)

        val fittingPlan = TraditionalScheduler.plan(
            files = files,
            uploadedLedgerIndices = emptySet(),
            config = TraditionalScheduler.Config(
                maxSimultaneousFiles = 0,
                downloadToCloud = true,
                targetIsTeraBox = true,
                isLargeCapActive = true,
                sandboxFillRatio = 0.82f,
                adaptivePolicy = TraditionalScheduler.AdaptivePolicy(enabled = true),
                availableBudgetBytes = 360L * mb
            )
        )
        assertFalse(fittingPlan.storageBlocked)
        assertEquals("", fittingPlan.storageBlockedReason)
    }

    @Test
    fun roomMigrations_4Through10_preserveDataAndApplySchemaUpdates() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "migration_test_${System.nanoTime()}.db"
        val callback = object : SupportSQLiteOpenHelper.Callback(4) {
            override fun onCreate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE torrents (
                        id TEXT NOT NULL PRIMARY KEY,
                        name TEXT NOT NULL,
                        infoHash TEXT NOT NULL,
                        magnetOrUri TEXT NOT NULL,
                        state TEXT NOT NULL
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
                        cloudUploaded INTEGER NOT NULL,
                        localDeleted INTEGER NOT NULL,
                        isInActiveWindow INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE transfers (
                        id TEXT NOT NULL PRIMARY KEY,
                        fileName TEXT NOT NULL,
                        status TEXT NOT NULL
                    )
                    """.trimIndent()
                )
            }

            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
        }

        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(callback)
                .build()
        )
        try {
            val db = helper.writableDatabase
            // Seed v4 rows
            db.execSQL("INSERT INTO torrents (id, name, infoHash, magnetOrUri, state) VALUES ('t1', 'Show', 'aaaa', 'magnet:', 'DOWNLOADING')")
            db.execSQL("INSERT INTO torrent_files (id, torrentId, fileIndex, relativePath, fileName, sizeBytes, downloadedBytes, cloudUploaded, localDeleted, isInActiveWindow) VALUES ('t1::0', 't1', 0, 'ep1.mkv', 'ep1.mkv', 1000, 1000, 1, 1, 0)")
            db.execSQL("INSERT INTO torrent_files (id, torrentId, fileIndex, relativePath, fileName, sizeBytes, downloadedBytes, cloudUploaded, localDeleted, isInActiveWindow) VALUES ('t1::1', 't1', 1, 'ep2.mkv', 'ep2.mkv', 2000, 2000, 0, 0, 0)")
            db.execSQL("INSERT INTO transfers (id, fileName, status) VALUES ('tx1', 'ep1.mkv', 'COMPLETED')")

            AirMountDatabase.MIGRATION_4_5.migrate(db)
            AirMountDatabase.MIGRATION_5_6.migrate(db)
            AirMountDatabase.MIGRATION_6_7.migrate(db)

            // Seed duplicate ledger rows before MIGRATION_7_8 to verify dedup keeps UPLOADED
            db.execSQL("INSERT INTO torrent_task_ledger (id, infoHash, torrentName, fileIndex, relativePath, fileName, sizeBytes, status, remotePath, updatedAtMs) VALUES ('l_old', 'aaaa', 'Show', 0, 'ep1.mkv', 'ep1.mkv', 1000, 'PENDING', '/Torrents/Show/ep1.mkv', 100)")
            db.execSQL("INSERT INTO torrent_task_ledger (id, infoHash, torrentName, fileIndex, relativePath, fileName, sizeBytes, status, remotePath, updatedAtMs) VALUES ('l_new', 'aaaa', 'Show', 0, 'ep1.mkv', 'ep1.mkv', 1000, 'UPLOADED', '/Torrents/Show/ep1.mkv', 200)")

            AirMountDatabase.MIGRATION_7_8.migrate(db)
            AirMountDatabase.MIGRATION_8_9.migrate(db)
            AirMountDatabase.MIGRATION_9_10.migrate(db)

            // Verify torrent engineProfile default preserved
            db.query("SELECT id, engineProfile FROM torrents WHERE id = 't1'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("SEQUENTIAL", c.getString(1))
            }
            // Verify torrent_files stage backfill preserved
            db.query("SELECT stage, uploadedBytes FROM torrent_files WHERE id = 't1::0'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("COMPLETED", c.getString(0))
                assertEquals(1000L, c.getLong(1))
            }
            db.query("SELECT stage, uploadedBytes FROM torrent_files WHERE id = 't1::1'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("DOWNLOAD_COMPLETE", c.getString(0))
                assertEquals(0L, c.getLong(1))
            }
            // Verify ledger dedup kept UPLOADED row
            db.query("SELECT COUNT(*), MAX(status) FROM torrent_task_ledger WHERE infoHash = 'aaaa' AND fileIndex = 0").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(1, c.getInt(0))
                assertEquals("UPLOADED", c.getString(1))
            }
            // Verify transfers lease columns exist
            db.query("SELECT workerLockOwner, leaseExpiresAt, fencingToken FROM transfers WHERE id = 'tx1'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("", c.getString(0))
                assertEquals(0L, c.getLong(1))
                assertEquals(0L, c.getLong(2))
            }
        } finally {
            helper.close()
            context.deleteDatabase(dbName)
        }
    }
}
