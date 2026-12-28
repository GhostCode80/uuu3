package com.example

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.AirMountDatabase
import com.example.data.AppPreferences
import com.example.data.FileLifecycleStage
import com.example.data.TorrentEntity
import com.example.data.TorrentFileEntity
import com.example.data.TorrentFilePriority
import com.example.diagnostics.AppEvent
import com.example.diagnostics.EventCategory
import com.example.diagnostics.EventLevel
import com.example.protocol.TeraBoxCloudProvider
import com.example.torrent.PieceSelectionStrategy
import com.example.torrent.ProfileSwitchState
import com.example.torrent.SrtfScheduler
import com.example.torrent.TorrentEngineProfile
import com.example.torrent.TraditionalScheduler
import com.example.torrent.TraditionalSeedingBehavior
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.Priority
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DualProfileEngineTest {

    private fun sampleFile(
        index: Int,
        name: String = "video_$index.mkv",
        sizeBytes: Long = 500L * 1024L * 1024L,
        downloadedBytes: Long = 0L,
        priority: TorrentFilePriority = TorrentFilePriority.NORMAL,
        stage: FileLifecycleStage = FileLifecycleStage.DISCOVERED,
        cloudUploaded: Boolean = false,
        quarantined: Boolean = false,
        remoteConflict: Boolean = false,
        isPaddingFile: Boolean = false
    ) = TorrentFileEntity(
        id = "t1::$index",
        torrentId = "t1",
        fileIndex = index,
        relativePath = name,
        fileName = name,
        sizeBytes = sizeBytes,
        downloadedBytes = downloadedBytes,
        priority = priority.name,
        cloudUploaded = cloudUploaded,
        quarantined = quarantined,
        remoteConflict = remoteConflict,
        isPaddingFile = isPaddingFile,
        stage = stage.name
    )

    // --- Profile Models & Defaults ---

    @Test
    fun profileEnumsRoundTripAndFallbackSafely() {
        assertEquals(TorrentEngineProfile.SEQUENTIAL, TorrentEngineProfile.fromStored("SEQUENTIAL"))
        assertEquals(TorrentEngineProfile.TRADITIONAL, TorrentEngineProfile.fromStored("traditional"))
        assertEquals(TorrentEngineProfile.SEQUENTIAL, TorrentEngineProfile.fromStored(null))
        assertEquals(TorrentEngineProfile.SEQUENTIAL, TorrentEngineProfile.fromStored("UNKNOWN"))
        assertEquals("SEQ", TorrentEngineProfile.SEQUENTIAL.shortLabel)
        assertEquals("TRAD", TorrentEngineProfile.TRADITIONAL.shortLabel)

        assertEquals(PieceSelectionStrategy.RAREST_FIRST, PieceSelectionStrategy.fromStored(null))
        assertFalse(PieceSelectionStrategy.RAREST_FIRST.usesSequentialFlag)
        assertTrue(PieceSelectionStrategy.SEQUENTIAL.usesSequentialFlag)

        assertEquals(TraditionalSeedingBehavior.STOP_AFTER_COMPLETE, TraditionalSeedingBehavior.fromStored(null))
        assertEquals(TraditionalSeedingBehavior.SEED_TO_RATIO, TraditionalSeedingBehavior.fromStored("SEED_TO_RATIO"))
        assertEquals(TraditionalSeedingBehavior.KEEP_SEEDING, TraditionalSeedingBehavior.fromStored("keep_seeding"))
    }

    @Test
    fun profileSwitchStateHoldsExpectedProfilesAndReasons() {
        val switching = ProfileSwitchState.Switching(
            from = TorrentEngineProfile.SEQUENTIAL,
            to = TorrentEngineProfile.TRADITIONAL
        )
        assertEquals(TorrentEngineProfile.SEQUENTIAL, switching.from)
        assertEquals(TorrentEngineProfile.TRADITIONAL, switching.to)

        val active = ProfileSwitchState.Active(profile = TorrentEngineProfile.TRADITIONAL, confirmedAtMs = 1234L)
        assertEquals(TorrentEngineProfile.TRADITIONAL, active.profile)
        assertEquals(1234L, active.confirmedAtMs)

        val failed = ProfileSwitchState.Failed(
            retainedProfile = TorrentEngineProfile.SEQUENTIAL,
            attemptedProfile = TorrentEngineProfile.TRADITIONAL,
            reason = "Service unavailable"
        )
        assertEquals(TorrentEngineProfile.SEQUENTIAL, failed.retainedProfile)
        assertEquals(TorrentEngineProfile.TRADITIONAL, failed.attemptedProfile)
        assertEquals("Service unavailable", failed.reason)
    }

    @Test
    fun appPreferencesDefaultsPreserveSequentialAndAddTraditionalLimits() {
        val prefs = AppPreferences()
        assertEquals("SEQUENTIAL", prefs.torrentEngineProfile)
        assertEquals("", prefs.pendingTorrentEngineProfile)
        assertTrue(prefs.maxGlobalConnections <= 80)
        assertEquals(120, prefs.traditionalMaxGlobalConnections)
        assertEquals(60, prefs.traditionalMaxPerTorrentConnections)
        assertEquals(3, prefs.traditionalMaxActiveTorrents)
        assertEquals(2, prefs.traditionalMaxActiveDownloads)
        assertEquals(0, prefs.traditionalMaxSimultaneousFiles)
        assertEquals("RAREST_FIRST", prefs.traditionalPieceSelection)
        assertEquals("STOP_AFTER_COMPLETE", prefs.traditionalSeedingBehavior)
        assertEquals(1.0f, prefs.traditionalSeedRatioLimit, 0.001f)
    }

    @Test
    fun torrentEntityDefaultsToSequentialProfile() {
        val entity = TorrentEntity(
            id = "t1",
            infoHash = "abc",
            name = "Sample",
            magnetOrUri = "magnet:?xt=urn:btih:abc",
            targetDriveId = "drive1"
        )
        assertEquals("SEQUENTIAL", entity.engineProfile)
        assertEquals(TorrentEngineProfile.SEQUENTIAL, entity.engineProfileEnum)
        assertEquals(TorrentEngineProfile.TRADITIONAL, entity.copy(engineProfile = "TRADITIONAL").engineProfileEnum)
    }

    // --- Traditional Scheduler ---

    @Test
    fun traditionalPlannerEnablesAllEligibleFilesWithRarestFirstByDefault() {
        val files = listOf(
            sampleFile(0),
            sampleFile(1, priority = TorrentFilePriority.HIGH),
            sampleFile(2),
            sampleFile(3, stage = FileLifecycleStage.DOWNLOAD_COMPLETE),
            sampleFile(4, cloudUploaded = true),
            sampleFile(5, isPaddingFile = true),
            sampleFile(6, priority = TorrentFilePriority.SKIP),
            sampleFile(7, quarantined = true),
            sampleFile(8, remoteConflict = true),
            sampleFile(9, sizeBytes = TeraBoxCloudProvider.MAX_SINGLE_FILE_BYTES + 1L),
            sampleFile(10, name = "release.nfo")
        )

        val plan = TraditionalScheduler.plan(
            files = files,
            uploadedLedgerIndices = setOf(2),
            config = TraditionalScheduler.Config(
                maxSimultaneousFiles = 0,
                pieceSelection = PieceSelectionStrategy.RAREST_FIRST,
                downloadToCloud = true,
                targetIsTeraBox = true,
                skipSidecarMetadata = true
            )
        )

        assertFalse(plan.useSequentialFlag)
        assertEquals(setOf(0, 1), plan.activeFileIndices)
        assertEquals(Priority.DEFAULT, plan.priorities[0])
        assertEquals(Priority.SEVEN, plan.priorities[1])
        for (ignoredIdx in 2..10) {
            assertEquals("Expected file $ignoredIdx to be IGNORE", Priority.IGNORE, plan.priorities[ignoredIdx])
            assertTrue("Expected file $ignoredIdx in ignored set", ignoredIdx in plan.ignoredFileIndices)
        }
        assertEquals(2, plan.eligibleRemainingCount)
    }

    @Test
    fun traditionalPlannerRespectsMaxSimultaneousFilesAndPreservesInFlightProgress() {
        val files = listOf(
            sampleFile(0, downloadedBytes = 0L),
            sampleFile(1, downloadedBytes = 250L * 1024L * 1024L),
            sampleFile(2, downloadedBytes = 100L * 1024L * 1024L),
            sampleFile(3, downloadedBytes = 0L)
        )

        val plan = TraditionalScheduler.plan(
            files = files,
            uploadedLedgerIndices = emptySet(),
            config = TraditionalScheduler.Config(
                maxSimultaneousFiles = 2,
                pieceSelection = PieceSelectionStrategy.RAREST_FIRST
            )
        )

        assertEquals(setOf(1, 2), plan.activeFileIndices)
        assertEquals(Priority.DEFAULT, plan.priorities[1])
        assertEquals(Priority.DEFAULT, plan.priorities[2])
        assertEquals(Priority.IGNORE, plan.priorities[0])
        assertEquals(Priority.IGNORE, plan.priorities[3])
        assertEquals(4, plan.eligibleRemainingCount)
    }

    @Test
    fun traditionalPlannerSupportsSequentialPieceStrategyToggle() {
        val files = listOf(sampleFile(0), sampleFile(1))
        val rarest = TraditionalScheduler.plan(
            files = files,
            uploadedLedgerIndices = emptySet(),
            config = TraditionalScheduler.Config(pieceSelection = PieceSelectionStrategy.RAREST_FIRST)
        )
        val seq = TraditionalScheduler.plan(
            files = files,
            uploadedLedgerIndices = emptySet(),
            config = TraditionalScheduler.Config(pieceSelection = PieceSelectionStrategy.SEQUENTIAL)
        )
        assertFalse(rarest.useSequentialFlag)
        assertTrue(seq.useSequentialFlag)
        assertNotEquals(rarest.prioritySignature, seq.prioritySignature)
    }

    @Test
    fun traditionalFileUploadEligibilityEnforcesAllSafetyGuards() {
        assertTrue(TraditionalScheduler.isFileEligibleForCloudUpload(sampleFile(0), downloadToCloud = true, targetIsTeraBox = true))
        assertFalse(TraditionalScheduler.isFileEligibleForCloudUpload(sampleFile(0), downloadToCloud = false, targetIsTeraBox = true))
        assertFalse(TraditionalScheduler.isFileEligibleForCloudUpload(sampleFile(0, isPaddingFile = true), downloadToCloud = true, targetIsTeraBox = true))
        assertFalse(TraditionalScheduler.isFileEligibleForCloudUpload(sampleFile(0, priority = TorrentFilePriority.SKIP), downloadToCloud = true, targetIsTeraBox = true))
        assertFalse(TraditionalScheduler.isFileEligibleForCloudUpload(sampleFile(0, cloudUploaded = true), downloadToCloud = true, targetIsTeraBox = true))
        assertFalse(TraditionalScheduler.isFileEligibleForCloudUpload(sampleFile(0, quarantined = true), downloadToCloud = true, targetIsTeraBox = true))
        assertFalse(TraditionalScheduler.isFileEligibleForCloudUpload(sampleFile(0, remoteConflict = true), downloadToCloud = true, targetIsTeraBox = true))
        assertFalse(TraditionalScheduler.isFileEligibleForCloudUpload(sampleFile(0, stage = FileLifecycleStage.UPLOAD_VERIFIED), downloadToCloud = true, targetIsTeraBox = true))
        assertFalse(
            TraditionalScheduler.isFileEligibleForCloudUpload(
                sampleFile(0, sizeBytes = TeraBoxCloudProvider.MAX_SINGLE_FILE_BYTES + 1L),
                downloadToCloud = true,
                targetIsTeraBox = true
            )
        )
        // Non-TeraBox target allows files > 3.95 GB
        assertTrue(
            TraditionalScheduler.isFileEligibleForCloudUpload(
                sampleFile(0, sizeBytes = TeraBoxCloudProvider.MAX_SINGLE_FILE_BYTES + 1L),
                downloadToCloud = true,
                targetIsTeraBox = false
            )
        )
    }

    @Test
    fun traditionalSeedingBehaviorEvaluatesProperly() {
        assertTrue(TraditionalScheduler.shouldStopSeedingAfterComplete(TraditionalSeedingBehavior.STOP_AFTER_COMPLETE, shareRatio = 0f, ratioLimit = 2.0f))
        assertFalse(TraditionalScheduler.shouldStopSeedingAfterComplete(TraditionalSeedingBehavior.KEEP_SEEDING, shareRatio = 10.0f, ratioLimit = 1.0f))
        assertFalse(TraditionalScheduler.shouldStopSeedingAfterComplete(TraditionalSeedingBehavior.SEED_TO_RATIO, shareRatio = 0.8f, ratioLimit = 1.0f))
        assertTrue(TraditionalScheduler.shouldStopSeedingAfterComplete(TraditionalSeedingBehavior.SEED_TO_RATIO, shareRatio = 1.0f, ratioLimit = 1.0f))
        assertFalse(TraditionalScheduler.shouldStopSeedingAfterComplete(TraditionalSeedingBehavior.SEED_TO_RATIO, shareRatio = 2.0f, ratioLimit = 0f))
    }

    // --- Sequential Regression Check ---

    @Test
    fun sequentialSchedulerRemainsSingleFileWindowUnderStrictConfig() {
        val scheduler = SrtfScheduler()
        val files = listOf(
            sampleFile(0, sizeBytes = 500L * 1024L * 1024L),
            sampleFile(1, sizeBytes = 500L * 1024L * 1024L),
            sampleFile(2, sizeBytes = 500L * 1024L * 1024L)
        )
        val result = scheduler.rankAndPlan(
            torrentId = "seq1",
            files = files,
            fileProgress = longArrayOf(0L, 0L, 0L),
            totalDownloadSpeedBps = 2_000_000L,
            seeds = 5,
            peers = 10,
            windowSize = 1,
            fastestFirstEnabled = false,
            sandboxFillRatio = 0.2f,
            isTeraBoxTarget = true,
            skipSidecarMetadata = true,
            downloadSubtitlesLast = true,
            nowMs = 10_000L
        )
        assertEquals(1, result.windowDecision.effectiveWindow)
        assertTrue(result.priorityArray[0].swig() > Priority.IGNORE.swig())
        assertEquals(Priority.IGNORE, result.priorityArray[1])
        assertEquals(Priority.IGNORE, result.priorityArray[2])
    }

    // --- Room Migration 9 -> 10 ---

    @Test
    fun migration9To10PreservesExistingTorrentsWithSequentialDefault() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dbName = "test_migration_9_10_${System.nanoTime()}.db"
        val factory = FrameworkSQLiteOpenHelperFactory()
        val helper = factory.create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(9) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            """
                            CREATE TABLE IF NOT EXISTS torrents (
                                id TEXT NOT NULL PRIMARY KEY,
                                infoHash TEXT NOT NULL,
                                name TEXT NOT NULL,
                                magnetOrUri TEXT NOT NULL,
                                state TEXT NOT NULL,
                                targetDriveId TEXT NOT NULL
                            )
                            """.trimIndent()
                        )
                        db.execSQL(
                            "INSERT INTO torrents (id, infoHash, name, magnetOrUri, state, targetDriveId) VALUES ('t_legacy', 'hash123', 'Legacy Pack', 'magnet:?xt=urn:btih:hash123', 'DOWNLOADING', 'drive1')"
                        )
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        try {
            val db = helper.writableDatabase
            AirMountDatabase.MIGRATION_9_10.migrate(db)
            db.query("SELECT id, name, engineProfile FROM torrents WHERE id = 't_legacy'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("t_legacy", cursor.getString(0))
                assertEquals("Legacy Pack", cursor.getString(1))
                assertEquals("SEQUENTIAL", cursor.getString(2))
            }
        } finally {
            helper.close()
            context.deleteDatabase(dbName)
        }
    }

    // --- Structured Diagnostics Log Tags ---

    @Test
    fun eventLoggerIncludesAllEightRequiredStructuredTags() {
        val required = listOf(
            EventCategory.SEQUENTIAL_ENGINE to "SEQUENTIAL_ENGINE",
            EventCategory.TRADITIONAL_ENGINE to "TRADITIONAL_ENGINE",
            EventCategory.PROFILE_SWITCH to "PROFILE_SWITCH",
            EventCategory.FILE_COMPLETION to "FILE_COMPLETION",
            EventCategory.UPLOAD_SCHEDULER to "UPLOAD_SCHEDULER",
            EventCategory.SANDBOX_STORAGE to "SANDBOX_STORAGE",
            EventCategory.REMOTE_VERIFY to "REMOTE_VERIFY",
            EventCategory.SAFE_DELETE to "SAFE_DELETE"
        )
        for ((category, expectedTag) in required) {
            val line = AppEvent(
                id = 1L,
                timestampMs = 1_700_000_000_000L,
                level = EventLevel.INFO,
                category = category,
                message = "test event"
            ).formattedLine()
            assertTrue("Expected [$expectedTag] in '$line'", line.contains("[$expectedTag]"))
        }
    }
}
