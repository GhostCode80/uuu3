package com.example

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.UserManager
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.BackoffPolicy
import androidx.work.Configuration
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.backup.BackupExportOptions
import com.example.backup.BackupFrequency
import com.example.backup.BackupHistoryStatus
import com.example.backup.BackupHistoryStore
import com.example.backup.BackupRestoreResult
import com.example.backup.BackupRestoreSelection
import com.example.backup.BackupTrigger
import com.example.backup.BackupWorker
import com.example.backup.ProfileBackupManager
import com.example.data.AirMountDatabase
import com.example.data.AppPreferences
import com.example.data.DriveEntity
import com.example.data.DriveProtocol
import com.example.data.PreferencesRepository
import com.example.data.TorrentEntity
import com.example.data.TorrentState
import com.example.data.TransferEntity
import com.example.data.TransferStatus
import com.example.receiver.BootCompletedReceiver
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SixHourBackupAuditTest {

    private lateinit var ctx: Context
    private lateinit var db: AirMountDatabase
    private lateinit var prefsRepo: PreferencesRepository

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        if (!WorkManager.isInitialized()) {
            WorkManager.initialize(
                ctx,
                Configuration.Builder()
                    .setExecutor(java.util.concurrent.Executors.newSingleThreadExecutor())
                    .setTaskExecutor(java.util.concurrent.Executors.newSingleThreadExecutor())
                    .build()
            )
        }
        WorkManager.getInstance(ctx).cancelAllWork().result.get(5, TimeUnit.SECONDS)
        db = Room.inMemoryDatabaseBuilder(ctx, AirMountDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        prefsRepo = PreferencesRepository(ctx)
        File(ctx.filesDir, "backups").deleteRecursively()
        File(ctx.filesDir, "torrent_metadata").deleteRecursively()
        File(ctx.filesDir, "torrent_resume").deleteRecursively()
        BackupHistoryStore.clear(ctx)
    }

    @After
    fun tearDown() {
        if (WorkManager.isInitialized()) {
            runCatching { WorkManager.getInstance(ctx).cancelAllWork() }
        }
        if (::db.isInitialized) db.close()
        File(ctx.filesDir, "backups").deleteRecursively()
        File(ctx.filesDir, "torrent_metadata").deleteRecursively()
        File(ctx.filesDir, "torrent_resume").deleteRecursively()
        BackupHistoryStore.clear(ctx)
    }

    private suspend fun seedSampleData(count: Int = 1) {
        db.driveDao().upsert(
            DriveEntity(
                id = "terabox_main",
                name = "Main TeraBox",
                driveLetter = "T",
                protocol = DriveProtocol.TERABOX.name,
                basePath = "/Torrents",
                username = "tester"
            )
        )
        for (i in 1..count) {
            val h = i.toString().padStart(40, 'a')
            db.torrentDao().upsert(
                TorrentEntity(
                    id = "t_$i",
                    name = "Torrent $i",
                    infoHash = h,
                    magnetOrUri = "magnet:?xt=urn:btih:$h",
                    saveDir = File(ctx.filesDir, "dl_$i").absolutePath,
                    targetDriveId = "terabox_main",
                    state = TorrentState.DOWNLOADING.name,
                    totalBytes = 10_000_000L,
                    downloadedBytes = 2_500_000L
                )
            )
            File(ctx.filesDir, "torrent_metadata").apply { mkdirs() }
                .let { File(it, "$h.torrent").writeBytes("TORRENT_META_$i".toByteArray()) }
            File(ctx.filesDir, "torrent_resume").apply { mkdirs() }
                .let { File(it, "$h.fastresume").writeBytes("RESUME_DATA_$i".toByteArray()) }
            db.transferDao().upsert(
                TransferEntity(
                    id = "tx_$i",
                    type = "UPLOAD",
                    fileName = "file_$i.bin",
                    sourceDriveId = "local",
                    sourceDriveLabel = "Local",
                    sourcePath = File(ctx.filesDir, "dl_$i/file_$i.bin").absolutePath,
                    targetDriveId = "terabox_main",
                    targetDriveLabel = "Main TeraBox",
                    targetPath = "/Torrents/file_$i.bin",
                    status = TransferStatus.RUNNING.name,
                    totalBytes = 10_000_000L
                )
            )
        }
    }

    @Test
    fun `1 defaults are auto ON, 6 hours, 10 retained, diagnostics ON`() {
        val defaults = AppPreferences()
        assertTrue(defaults.autoBackupEnabled)
        assertEquals("EVERY_6_HOURS", defaults.autoBackupFrequency)
        assertEquals(6L, BackupFrequency.fromStored(defaults.autoBackupFrequency).intervalHours)
        assertEquals(10, defaults.autoBackupMaxRetained)
        assertTrue(defaults.autoBackupIncludeDiagnostics)
        assertEquals(6L, BackupWorker.DEFAULT_INTERVAL_HOURS)
    }

    @Test
    fun `2 WorkManager periodic request has exact 6h interval, NOT_REQUIRED network, and exponential backoff`() {
        val req = BackupWorker.buildPeriodicRequest(BackupFrequency.EVERY_6_HOURS)
        val spec = req.workSpec
        assertEquals(TimeUnit.HOURS.toMillis(6), spec.intervalDuration)
        assertEquals(NetworkType.NOT_REQUIRED, spec.constraints.requiredNetworkType)
        assertEquals(BackoffPolicy.EXPONENTIAL, spec.backoffPolicy)
        assertTrue(req.tags.contains(BackupWorker.WORK_TAG))
    }

    @Test
    fun `3 WorkManager schedules unique periodic work, prevents duplicates, updates interval, and cancels cleanly`() {
        val wm = WorkManager.getInstance(ctx)

        // Schedule 6h
        BackupWorker.schedule(ctx, enabled = true, frequency = BackupFrequency.EVERY_6_HOURS, updateExisting = true)
        val infos1 = wm.getWorkInfosForUniqueWork(BackupWorker.UNIQUE_WORK_NAME).get(5, TimeUnit.SECONDS)
        assertEquals("Must register exactly one unique periodic worker", 1, infos1.size)
        assertTrue(infos1[0].state in setOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING))
        val id1 = infos1[0].id

        // ensureScheduled (KEEP) must NOT replace existing schedule
        BackupWorker.ensureScheduled(ctx, enabled = true, frequency = BackupFrequency.DAILY)
        val infosKeep = wm.getWorkInfosForUniqueWork(BackupWorker.UNIQUE_WORK_NAME).get(5, TimeUnit.SECONDS)
        assertEquals(1, infosKeep.size)
        assertEquals(id1, infosKeep[0].id)

        // User changing interval (UPDATE) keeps single worker entry
        BackupWorker.schedule(ctx, enabled = true, frequency = BackupFrequency.EVERY_12_HOURS, updateExisting = true)
        val infosUpdated = wm.getWorkInfosForUniqueWork(BackupWorker.UNIQUE_WORK_NAME).get(5, TimeUnit.SECONDS)
        assertEquals(1, infosUpdated.size)
        assertTrue(infosUpdated[0].state in setOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING))

        // Disable cancels the scheduled worker
        BackupWorker.schedule(ctx, enabled = false, frequency = BackupFrequency.EVERY_12_HOURS)
        val infosCancelled = wm.getWorkInfosForUniqueWork(BackupWorker.UNIQUE_WORK_NAME).get(5, TimeUnit.SECONDS)
        assertTrue(infosCancelled.all { it.state == WorkInfo.State.CANCELLED })

        // Re-enable registers again cleanly
        BackupWorker.schedule(ctx, enabled = true, frequency = BackupFrequency.EVERY_6_HOURS)
        val infosReenabled = wm.getWorkInfosForUniqueWork(BackupWorker.UNIQUE_WORK_NAME).get(5, TimeUnit.SECONDS)
        assertEquals(1, infosReenabled.size)
        assertTrue(infosReenabled[0].state in setOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING))
    }

    @Test
    fun `4 manual backup creates verified ZIP, never overwrites previous, and records history`() = runBlocking {
        seedSampleData(2)
        val first = ProfileBackupManager.exportToInternalBackup(
            ctx, db, prefsRepo,
            options = BackupExportOptions(includeDiagnostics = true, trigger = BackupTrigger.MANUAL),
            maxRetained = 10
        ).getOrThrow()
        assertTrue(first.integrityOk)
        assertTrue(first.file.exists())
        assertTrue(ProfileBackupManager.previewFromFile(first.file).getOrThrow().integrityVerified)

        val second = ProfileBackupManager.exportToInternalBackup(
            ctx, db, prefsRepo,
            options = BackupExportOptions(includeDiagnostics = true, trigger = BackupTrigger.MANUAL),
            maxRetained = 10
        ).getOrThrow()
        assertTrue(second.integrityOk)
        assertNotEquals("Manual backups must never overwrite prior valid backup", first.file.name, second.file.name)
        assertTrue(first.file.exists())
        assertTrue(second.file.exists())

        val history = BackupHistoryStore.load(ctx)
        assertEquals(2, history.size)
        assertTrue(history.all { it.status == BackupHistoryStatus.SUCCESS && it.verified && it.trigger == BackupTrigger.MANUAL })
    }

    @Test
    fun `5 failed backup due to insufficient storage preserves last successful backup timestamp and files`() = runBlocking {
        seedSampleData(1)
        val good = ProfileBackupManager.exportToInternalBackup(
            ctx, db, prefsRepo,
            options = BackupExportOptions(trigger = BackupTrigger.AUTO),
            maxRetained = 10
        ).getOrThrow()
        val goodTs = good.manifest.createdAtMs
        val goodSize = good.sizeBytes

        // Trigger failing backup with 1 KB free space
        val failRes = ProfileBackupManager.exportToInternalBackup(
            ctx, db, prefsRepo,
            options = BackupExportOptions(trigger = BackupTrigger.AUTO),
            maxRetained = 10,
            availableSpaceBytesOverride = 1024L
        )
        assertTrue(failRes.isFailure)
        assertTrue(good.file.exists())

        // Last valid backup archive & history entries remain intact
        assertTrue(good.file.exists())
        assertEquals(goodSize, good.file.length())
        assertFalse(ProfileBackupManager.isBackupRunning())
        val history = BackupHistoryStore.load(ctx)
        assertEquals(BackupHistoryStatus.FAILED, history.first().status)
        assertEquals(BackupHistoryStatus.SUCCESS, history.last().status)
        assertTrue(goodTs > 0L)
    }

    @Test
    fun `6 interrupted backup staging files and stale locks are cleaned without touching valid archives`() = runBlocking {
        seedSampleData(1)
        val valid = ProfileBackupManager.exportToInternalBackup(ctx, db, prefsRepo).getOrThrow()
        val backupsDir = ProfileBackupManager.backupsDir(ctx)
        val staging = File(backupsDir, "UKUploader2_AutoBackup_2026-12-29_01-00.zip.staging").apply { writeText("partial") }
        val tmp = File(backupsDir, ".export_12345.tmp").apply { writeText("tmp") }
        val lock = File(backupsDir, ".backup_in_progress.lock").apply { writeText("dead_pid") }
        val stageDir = File(ctx.filesDir, ".backup_export_stage_999").apply { mkdirs(); File(this, "a.json").writeText("{}") }

        val cleaned = ProfileBackupManager.cleanupInterruptedBackups(ctx)
        assertTrue(cleaned >= 4)
        assertFalse(staging.exists())
        assertFalse(tmp.exists())
        assertFalse(lock.exists())
        assertFalse(stageDir.exists())
        assertTrue("Valid backup archive must remain intact", valid.file.exists())
    }

    @Test
    fun `7 unavailable or revoked SAF folder returns clear error without cache fallback`() = runBlocking {
        seedSampleData(1)
        val valid = ProfileBackupManager.exportToInternalBackup(ctx, db, prefsRepo).getOrThrow()
        val fakeTree = "content://com.android.externalstorage.documents/tree/primary%3ABackups"
        val (status, msg) = ProfileBackupManager.checkSafFolderAccess(ctx, fakeTree)
        assertEquals(ProfileBackupManager.SafFolderStatus.PERMISSION_MISSING, status)
        assertTrue(msg.contains("revoked", ignoreCase = true) || msg.contains("permission", ignoreCase = true))

        val mirrorRes = ProfileBackupManager.mirrorToSafFolder(ctx, valid.file, fakeTree, enforcePersistedPermission = true)
        assertTrue(mirrorRes.isFailure)
        assertTrue(valid.file.exists())
        assertTrue("Must not silently fall back into cacheDir", ctx.cacheDir.listFiles()?.none { it.name.endsWith(".zip") } ?: true)
    }

    @Test
    fun `8 simultaneous DB writes during backup keep archive verified and non-blocking`() = runBlocking {
        seedSampleData(3)
        val backupDeferred = async {
            ProfileBackupManager.exportToInternalBackup(
                ctx, db, prefsRepo,
                options = BackupExportOptions(trigger = BackupTrigger.AUTO, includeDiagnostics = true)
            )
        }
        val writerDeferred = async {
            repeat(15) { step ->
                val cur = db.torrentDao().getById("t_1")
                if (cur != null) {
                    db.torrentDao().upsert(cur.copy(downloadedBytes = cur.downloadedBytes + 50_000L, downloadSpeedBps = 500_000L))
                }
                delay(2)
            }
        }
        writerDeferred.await()
        val backupRes = backupDeferred.await()
        assertTrue(backupRes.isSuccess)
        val preview = ProfileBackupManager.previewFromFile(backupRes.getOrThrow().file).getOrThrow()
        assertTrue(preview.integrityVerified)
        assertEquals(3, preview.manifest.torrentCount)
    }

    @Test
    fun `9 retention keeps latest 10 and never deletes newest valid backup even if corrupt file is newer`() = runBlocking {
        seedSampleData(1)
        val created = mutableListOf<File>()
        repeat(12) { idx ->
            val r = ProfileBackupManager.exportToInternalBackup(
                ctx, db, prefsRepo,
                options = BackupExportOptions(trigger = BackupTrigger.AUTO),
                maxRetained = 20 // don't prune yet
            ).getOrThrow()
            r.file.setLastModified(1_700_000_000_000L + idx * 10_000L)
            created.add(r.file)
        }
        assertEquals(12, ProfileBackupManager.listStoredBackups(ctx).size)

        val pruned = ProfileBackupManager.pruneOldBackups(ctx, 10)
        assertEquals(2, pruned)
        val remaining = ProfileBackupManager.listStoredBackups(ctx)
        assertEquals(10, remaining.size)
        assertTrue("Newest valid backup must remain", remaining.any { it.file == created.last() })

        // Place a newer corrupted file and prune to 1 — newest valid backup MUST still survive!
        val corruptNewer = File(ProfileBackupManager.backupsDir(ctx), "UKUploader2_AutoBackup_corrupt.zip").apply {
            writeBytes("NOT_A_ZIP".toByteArray())
            setLastModified(1_800_000_000_000L)
        }
        ProfileBackupManager.pruneOldBackups(ctx, 1)
        assertTrue("Newest valid backup must NEVER be deleted", created.last().exists())
        assertTrue(corruptNewer.exists() || ProfileBackupManager.listStoredBackups(ctx).any { it.file == created.last() })
    }

    @Test
    fun `10 restore from automatically created backup restores metadata, resume, drives, and queues without duplicates`() = runBlocking {
        seedSampleData(2)
        val autoBackup = ProfileBackupManager.exportToInternalBackup(
            ctx, db, prefsRepo,
            options = BackupExportOptions(trigger = BackupTrigger.AUTO, includeDiagnostics = true)
        ).getOrThrow()
        val preview = ProfileBackupManager.previewFromFile(autoBackup.file).getOrThrow()
        assertEquals(BackupTrigger.AUTO.name, preview.manifest.trigger)
        assertTrue(preview.integrityVerified)

        val freshDb = Room.inMemoryDatabaseBuilder(ctx, AirMountDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            File(ctx.filesDir, "torrent_metadata").deleteRecursively()
            File(ctx.filesDir, "torrent_resume").deleteRecursively()

            val res = ProfileBackupManager.restoreFromFile(
                ctx, freshDb, prefsRepo, autoBackup.file,
                selection = BackupRestoreSelection()
            )
            assertTrue(res is BackupRestoreResult.Success)
            val ok = res as BackupRestoreResult.Success
            assertEquals(2, ok.restoredTorrents)
            assertEquals(1, ok.restoredDrives)
            assertEquals(2, ok.restoredResumeFiles)
            assertEquals(2, ok.restoredMetadataFiles)
            assertEquals(2, freshDb.torrentDao().getAllSync().size)
        } finally {
            freshDb.close()
        }
    }

    @Test
    fun `11 boot receiver cleans interrupted artifacts without crashing`() {
        val um = ctx.getSystemService(Context.USER_SERVICE) as UserManager
        Shadows.shadowOf(um).setUserUnlocked(true)
        val stale = File(ProfileBackupManager.backupsDir(ctx), "interrupted.zip.staging").apply { writeText("partial") }

        BootCompletedReceiver().onReceive(ctx, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertFalse("Boot receiver must clean interrupted staging files", stale.exists())
        assertTrue(Build.VERSION.SDK_INT >= 24)
    }

    @Test
    fun `12 verify persisted last backup metadata is preserved after failed run`() = runBlocking {
        seedSampleData(1)
        val good = ProfileBackupManager.exportToInternalBackup(
            ctx, db, prefsRepo,
            options = BackupExportOptions(trigger = BackupTrigger.MANUAL)
        ).getOrThrow()
        // Wait for prefs edit and check
        assertNotNull(good.file)
        val beforeFail = kotlinx.coroutines.withTimeout(5000L) {
            with(prefsRepo.preferences) {
                var result: AppPreferences? = null
                try {
                    collect {
                        if (it.lastBackupTimestampMs > 0L) {
                            result = it
                            throw kotlinx.coroutines.CancellationException("found")
                        }
                    }
                } catch (_: kotlinx.coroutines.CancellationException) {
                    // collected expected value
                }
                result ?: error("lastBackupTimestampMs was not updated")
            }
        }
        val savedTs = beforeFail.lastBackupTimestampMs
        val savedSize = beforeFail.lastBackupSizeBytes

        // Now fail with low storage
        val failed = ProfileBackupManager.exportToInternalBackup(
            ctx, db, prefsRepo,
            availableSpaceBytesOverride = 512L
        )
        assertTrue(failed.isFailure)

        val afterFail = kotlinx.coroutines.withTimeout(5000L) {
            with(prefsRepo.preferences) {
                var result: AppPreferences? = null
                try {
                    collect {
                        if (it.lastBackupStatus.startsWith("FAILED")) {
                            result = it
                            throw kotlinx.coroutines.CancellationException("found")
                        }
                    }
                } catch (_: kotlinx.coroutines.CancellationException) {
                    // collected expected value
                }
                result ?: error("lastBackupStatus was not updated to FAILED")
            }
        }
        assertEquals("Failed backup must NOT overwrite last successful timestamp", savedTs, afterFail.lastBackupTimestampMs)
        assertEquals("Failed backup must NOT overwrite last successful size", savedSize, afterFail.lastBackupSizeBytes)
        assertTrue(afterFail.lastBackupStatus.startsWith("FAILED"))
    }

    @Test
    fun `13 SAF mirror failure sets verified false without erasing last verified external metadata`() = runBlocking {
        prefsRepo.setLastSafBackupInfo(
            timestampMs = 1_750_000_000_000L,
            sizeBytes = 65_536L,
            fileName = "UKUploader2_AutoBackup_ok.zip",
            status = "Verified • SHA-256 OK",
            verified = true
        )
        prefsRepo.recordSafBackupFailure("FAILED: Folder permission revoked")
        val after = kotlinx.coroutines.withTimeout(5000L) {
            with(prefsRepo.preferences) {
                var result: AppPreferences? = null
                try {
                    collect {
                        if (it.lastSafBackupStatus.startsWith("FAILED")) {
                            result = it
                            throw kotlinx.coroutines.CancellationException("found")
                        }
                    }
                } catch (_: kotlinx.coroutines.CancellationException) {
                }
                result ?: error("SAF failure status not persisted")
            }
        }
        assertFalse(after.lastSafBackupVerified)
        assertEquals(1_750_000_000_000L, after.lastSafBackupTimestampMs)
        assertEquals(65_536L, after.lastSafBackupSizeBytes)
        assertEquals("UKUploader2_AutoBackup_ok.zip", after.lastSafBackupFileName)
        assertTrue(after.lastSafBackupStatus.contains("revoked"))

        // Android 11 (API 30) allows boot dataSync FGS; Android 15/16 (API 35+) prohibits it
        assertTrue(com.example.torrent.BootRecoveryPolicy.canStartDataSyncFgsFromBoot(30))
        assertFalse(com.example.torrent.BootRecoveryPolicy.canStartDataSyncFgsFromBoot(35))
        assertFalse(com.example.torrent.BootRecoveryPolicy.canStartDataSyncFgsFromBoot(36))
    }
}
