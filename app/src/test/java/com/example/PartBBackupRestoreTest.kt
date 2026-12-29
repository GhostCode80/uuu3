package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.backup.BackupCategory
import com.example.backup.BackupCrypto
import com.example.backup.BackupExportOptions
import com.example.backup.BackupRestoreResult
import com.example.backup.BackupRestoreSelection
import com.example.backup.ProfileBackupManager
import com.example.data.AirMountDatabase
import com.example.data.DriveEntity
import com.example.data.DriveProtocol
import com.example.data.FileLifecycleStage
import com.example.data.LedgerFileStatus
import com.example.data.PreferencesRepository
import com.example.data.TorrentEntity
import com.example.data.TorrentFileEntity
import com.example.data.TorrentState
import com.example.data.TorrentTaskLedgerEntity
import com.example.data.TransferEntity
import com.example.data.TransferStatus
import com.example.data.UploadCheckpointEntity
import com.example.protocol.LruStreamingCache
import com.example.protocol.OfflineCacheManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PartBBackupRestoreTest {

    private lateinit var ctx: Context
    private lateinit var db: AirMountDatabase
    private lateinit var prefsRepo: PreferencesRepository
    private lateinit var backupsFolder: File

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(ctx, AirMountDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        prefsRepo = PreferencesRepository(ctx)
        backupsFolder = File(ctx.filesDir, "test_backups_${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        db.close()
        backupsFolder.deleteRecursively()
        File(ctx.filesDir, "torrent_resume").deleteRecursively()
        File(ctx.filesDir, "torrent_metadata").deleteRecursively()
    }

    private suspend fun seedSampleProfile(): Pair<String, String> {
        val h1 = "1".repeat(40)
        val h2 = "2".repeat(40)

        db.driveDao().upsert(
            DriveEntity(
                id = "terabox_1",
                name = "My TeraBox",
                driveLetter = "T",
                protocol = DriveProtocol.TERABOX.name,
                basePath = "/UK2",
                username = "user@example.com",
                encryptedPassword = "ENC_COOKIE_SECRET_VALUE"
            )
        )
        db.torrentDao().upsert(
            TorrentEntity(
                id = "tor_1",
                name = "Alpha Pack",
                infoHash = h1,
                magnetOrUri = "magnet:?xt=urn:btih:$h1",
                saveDir = "/data/sandbox/alpha",
                targetDriveId = "terabox_1",
                state = TorrentState.DOWNLOADING.name,
                totalBytes = 1000L
            )
        )
        db.torrentDao().upsert(
            TorrentEntity(
                id = "tor_2",
                name = "Beta Pack",
                infoHash = h2,
                magnetOrUri = "magnet:?xt=urn:btih:$h2",
                saveDir = "/data/sandbox/beta",
                targetDriveId = "terabox_1",
                state = TorrentState.COMPLETED.name,
                totalBytes = 2000L
            )
        )
        db.torrentFileDao().upsertAll(
            listOf(
                TorrentFileEntity(
                    id = "tor_1::0",
                    torrentId = "tor_1",
                    fileIndex = 0,
                    fileName = "ep01.mp4",
                    relativePath = "ep01.mp4",
                    sizeBytes = 1000L,
                    downloadedBytes = 1000L,
                    cloudUploaded = false,
                    stage = FileLifecycleStage.DOWNLOAD_COMPLETE.name,
                    remotePath = "/UK2/ep01.mp4"
                ),
                TorrentFileEntity(
                    id = "tor_2::0",
                    torrentId = "tor_2",
                    fileIndex = 0,
                    fileName = "ep02.mp4",
                    relativePath = "ep02.mp4",
                    sizeBytes = 2000L,
                    downloadedBytes = 2000L,
                    cloudUploaded = true,
                    stage = FileLifecycleStage.COMPLETED.name,
                    remotePath = "/UK2/ep02.mp4"
                )
            )
        )
        db.torrentTaskLedgerDao().upsertAll(
            listOf(
                TorrentTaskLedgerEntity(id = "$h1::0", infoHash = h1, torrentName = "Alpha Pack", fileIndex = 0, relativePath = "ep01.mp4", fileName = "ep01.mp4", sizeBytes = 1000L, status = LedgerFileStatus.PENDING.name, remotePath = "/UK2/ep01.mp4"),
                TorrentTaskLedgerEntity(id = "$h2::0", infoHash = h2, torrentName = "Beta Pack", fileIndex = 0, relativePath = "ep02.mp4", fileName = "ep02.mp4", sizeBytes = 2000L, status = LedgerFileStatus.UPLOADED.name, remotePath = "/UK2/ep02.mp4")
            )
        )
        db.transferDao().upsert(
            TransferEntity(
                id = "tor_tx_${h1}_0",
                type = "UPLOAD",
                fileName = "ep01.mp4",
                sourceDriveId = "local",
                sourceDriveLabel = "Local",
                sourcePath = "/data/sandbox/alpha/ep01.mp4",
                targetDriveId = "terabox_1",
                targetDriveLabel = "My TeraBox",
                targetPath = "/UK2/ep01.mp4",
                status = TransferStatus.RUNNING.name,
                totalBytes = 1000L,
                workerLockOwner = "stale_worker_99",
                lockTimestamp = 123456L
            )
        )
        db.uploadCheckpointDao().upsert(
            UploadCheckpointEntity(
                fileRowId = "tor_1::0",
                driveId = "terabox_1",
                remotePath = "/UK2/ep01.mp4",
                workingHost = "data.terabox.app",
                uploadId = "STALE_UPLOAD_SESSION_ID",
                blockListJson = "[\"abc\"]",
                totalSizeBytes = 1000L,
                chunkSizeBytes = 4 * 1024 * 1024,
                nextPartSeq = 1,
                uploadedBytes = 500L,
                updatedAtMs = System.currentTimeMillis()
            )
        )
        // Persist binary .torrent metadata and .fastresume in filesDir (NEVER cacheDir!)
        File(ctx.filesDir, "torrent_metadata").apply { mkdirs() }
            .let { File(it, "$h1.torrent").writeBytes("FAKE_TORRENT_BYTES_$h1".toByteArray()) }
        File(ctx.filesDir, "torrent_resume").apply { mkdirs() }
            .let { File(it, "$h1.fastresume").writeBytes("FAKE_FASTRESUME_BYTES_$h1".toByteArray()) }
        prefsRepo.setTorrentSandboxCapMb(7168)
        prefsRepo.saveWatchdogSettings(true, 180, 12, 4, 20)
        return h1 to h2
    }

    @Test
    fun `1 cache clear leaves persistent state intact and caches recreate cleanly`() = runBlocking {
        val (h1, _) = seedSampleProfile()
        val lru = LruStreamingCache(ctx)
        val offline = OfflineCacheManager(ctx)
        val tempCacheFile = File(ctx.cacheDir, "temp_chunk.tmp").apply {
            parentFile?.mkdirs()
            writeText("cache")
        }
        assertTrue(tempCacheFile.exists())
        // Wipe entire cacheDir
        ctx.cacheDir.deleteRecursively()
        assertFalse(tempCacheFile.exists())
        assertTrue(ctx.cacheDir.listFiles()?.isEmpty() ?: true)

        // Persistent metadata & fastresume & Room remain intact
        assertTrue(File(ctx.filesDir, "torrent_metadata/$h1.torrent").exists())
        assertTrue(File(ctx.filesDir, "torrent_resume/$h1.fastresume").exists())
        assertEquals(2, db.torrentDao().getAllSync().size)

        // Cache managers recover cleanly on next access
        assertTrue(offline.getCacheFile("d1", "/a/b.txt").parentFile!!.exists())
        assertEquals(0L, lru.totalChunkBytes())
    }

    @Test
    fun `2-3 multi-torrent export never exposes plaintext secrets and clears stale upload session IDs`() = runBlocking {
        val (h1, _) = seedSampleProfile()
        val outZip = File(backupsFolder, ProfileBackupManager.generateBackupFileName())
        val export = ProfileBackupManager.exportToFile(
            context = ctx,
            db = db,
            prefsRepo = prefsRepo,
            targetZip = outZip,
            options = BackupExportOptions(includeDiagnostics = true, encryptCredentials = true, password = "StrongPassword123!"),
            credentialDecryptOverride = { "PLAIN_NDUS_COOKIE_TOKEN" }
        )
        assertTrue(export.isSuccess)
        assertTrue(outZip.exists())

        ZipFile(outZip).use { zip ->
            val drivesJson = String(zip.getInputStream(zip.getEntry("cloud_configuration/drives.json")).readBytes())
            assertFalse("Plaintext token must NEVER appear in drives.json", drivesJson.contains("PLAIN_NDUS_COOKIE_TOKEN"))
            assertFalse("Encrypted DB token must NEVER appear in drives.json", drivesJson.contains("ENC_COOKIE_SECRET_VALUE"))
            assertNotNull(zip.getEntry("cloud_configuration/credentials.enc"))
            assertNotNull(zip.getEntry("integrity_checksums/sha256.json"))
            assertNotNull(zip.getEntry("torrent_metadata/$h1.torrent"))
            assertNotNull(zip.getEntry("torrent_resume/$h1.fastresume"))
            val cpJson = String(zip.getInputStream(zip.getEntry("recovery_state/checkpoints.json")).readBytes())
            assertFalse("Stale upload session ID must be cleared", cpJson.contains("STALE_UPLOAD_SESSION_ID"))
        }
    }

    @Test
    fun `4-8 full restore after data reset restores metadata resume cloud configs ledger and keeps pending NOT complete`() = runBlocking {
        val (h1, h2) = seedSampleProfile()
        val outZip = File(backupsFolder, "full_restore_test.zip")
        val export = ProfileBackupManager.exportToFile(
            context = ctx,
            db = db,
            prefsRepo = prefsRepo,
            targetZip = outZip,
            options = BackupExportOptions(includeDiagnostics = true, encryptCredentials = true, password = "MySecretPass"),
            credentialDecryptOverride = { "TERABOX_NDUS_XYZ" }
        )
        assertTrue(export.isSuccess)

        // Simulate full app data reset (fresh DB + delete filesDir metadata & resume)
        val freshDb = Room.inMemoryDatabaseBuilder(ctx, AirMountDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            File(ctx.filesDir, "torrent_metadata").deleteRecursively()
            File(ctx.filesDir, "torrent_resume").deleteRecursively()

            val res = ProfileBackupManager.restoreFromFile(
                context = ctx,
                db = freshDb,
                prefsRepo = prefsRepo,
                zipFile = outZip,
                selection = BackupRestoreSelection(password = "MySecretPass"),
                credentialEncryptOverride = { "REENCRYPTED:$it" }
            )
            assertTrue(res is BackupRestoreResult.Success)
            val ok = res as BackupRestoreResult.Success
            assertEquals(2, ok.restoredTorrents)
            assertEquals(1, ok.restoredDrives)
            assertTrue(ok.credentialsRestored)
            assertTrue(File(ctx.filesDir, "torrent_metadata/$h1.torrent").exists())
            assertTrue(File(ctx.filesDir, "torrent_resume/$h1.fastresume").exists())

            val drive = freshDb.driveDao().getById("terabox_1")
            assertNotNull(drive)
            assertEquals("REENCRYPTED:TERABOX_NDUS_XYZ", drive!!.encryptedPassword)

            // Pending upload MUST stay NOT complete and active locks/uploadId cleared
            val pendingFile = freshDb.torrentFileDao().getById("tor_1::0")!!
            assertFalse(pendingFile.cloudUploaded)
            val pendingLedger = freshDb.torrentTaskLedgerDao().getByHashAndIndex(h1, 0)!!
            assertEquals(LedgerFileStatus.PENDING, pendingLedger.statusEnum)
            val doneLedger = freshDb.torrentTaskLedgerDao().getByHashAndIndex(h2, 0)!!
            assertEquals(LedgerFileStatus.UPLOADED, doneLedger.statusEnum)

            val tx = freshDb.transferDao().getById("tor_tx_${h1}_0")!!
            assertEquals(TransferStatus.QUEUED, tx.statusEnum)
            assertEquals("", tx.workerLockOwner)

            val cp = freshDb.uploadCheckpointDao().getById("tor_1::0")!!
            assertEquals("", cp.uploadId)
            assertEquals(0, cp.nextPartSeq)

            // Original backup file MUST remain intact
            assertTrue(outZip.exists())

            // Restoring a second time creates ZERO duplicate torrents/ledger/transfers
            val res2 = ProfileBackupManager.restoreFromFile(
                context = ctx,
                db = freshDb,
                prefsRepo = prefsRepo,
                zipFile = outZip,
                selection = BackupRestoreSelection(password = "MySecretPass"),
                credentialEncryptOverride = { "REENCRYPTED:$it" }
            )
            assertTrue(res2 is BackupRestoreResult.Success)
            assertEquals(2, freshDb.torrentDao().getAllSync().size)
            assertEquals(2, freshDb.torrentTaskLedgerDao().getAllSync().size)
            assertEquals(1, freshDb.transferDao().getAllSync().size)
        } finally {
            freshDb.close()
        }
    }

    @Test
    fun `9 wrong password fails cleanly with zero mutation`() = runBlocking {
        seedSampleProfile()
        val outZip = File(backupsFolder, "enc_backup.zip")
        assertTrue(
            ProfileBackupManager.exportToFile(
                context = ctx,
                db = db,
                prefsRepo = prefsRepo,
                targetZip = outZip,
                options = BackupExportOptions(encryptCredentials = true, password = "CorrectPassword"),
                credentialDecryptOverride = { "TOP_SECRET" }
            ).isSuccess
        )
        val freshDb = Room.inMemoryDatabaseBuilder(ctx, AirMountDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val res = ProfileBackupManager.restoreFromFile(
                context = ctx,
                db = freshDb,
                prefsRepo = prefsRepo,
                zipFile = outZip,
                selection = BackupRestoreSelection(password = "WrongPassword")
            )
            assertTrue(res is BackupRestoreResult.Failure)
            assertTrue((res as BackupRestoreResult.Failure).isWrongPassword)
            assertEquals(0, freshDb.torrentDao().getAllSync().size)
        } finally {
            freshDb.close()
        }
    }

    @Test
    fun `10 corrupted archive fails SHA-256 integrity verification`() = runBlocking {
        seedSampleProfile()
        val outZip = File(backupsFolder, "good.zip")
        assertTrue(ProfileBackupManager.exportToFile(ctx, db, prefsRepo, outZip).isSuccess)

        val tampered = File(backupsFolder, "tampered.zip")
        ZipFile(outZip).use { src ->
            ZipOutputStream(FileOutputStream(tampered)).use { zos ->
                val entries = src.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    val data = src.getInputStream(e).readBytes()
                    zos.putNextEntry(ZipEntry(e.name))
                    if (e.name == "app_settings/preferences.json") {
                        zos.write((String(data) + " ").toByteArray())
                    } else {
                        zos.write(data)
                    }
                    zos.closeEntry()
                }
            }
        }
        val preview = ProfileBackupManager.previewFromFile(tampered).getOrThrow()
        assertFalse(preview.integrityVerified)
        val restoreRes = ProfileBackupManager.restoreFromFile(ctx, db, prefsRepo, tampered)
        assertTrue(restoreRes is BackupRestoreResult.Failure)
        assertTrue((restoreRes as BackupRestoreResult.Failure).isCorrupted)
    }

    @Test
    fun `11 older v1 format backup without checksums restores cleanly`() = runBlocking {
        val v1Zip = File(backupsFolder, "legacy_v1.zip")
        val h = "a".repeat(40)
        ZipOutputStream(FileOutputStream(v1Zip)).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write(JSONObject().put("formatVersion", 1).put("torrentCount", 1).toString().toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("torrent_metadata/torrents.json"))
            zos.write("""[{"id":"leg1","name":"Legacy","infoHash":"$h","magnetOrUri":"magnet:?xt=urn:btih:$h","saveDir":"/tmp","targetDriveId":"terabox_1","state":"PAUSED","totalBytes":500}]""".toByteArray())
            zos.closeEntry()
        }
        val preview = ProfileBackupManager.previewFromFile(v1Zip).getOrThrow()
        assertTrue(preview.isLegacyFormat)
        assertTrue(preview.integrityVerified)
        val res = ProfileBackupManager.restoreFromFile(
            ctx, db, prefsRepo, v1Zip,
            selection = BackupRestoreSelection(categories = setOf(BackupCategory.TORRENT_METADATA))
        )
        assertTrue(res is BackupRestoreResult.Success)
        assertNotNull(db.torrentDao().getByHash(h))
    }

    @Test
    fun `12 insufficient storage fails cleanly before modifying DB`() = runBlocking {
        seedSampleProfile()
        val outZip = File(backupsFolder, "space_test.zip")
        assertTrue(ProfileBackupManager.exportToFile(ctx, db, prefsRepo, outZip).isSuccess)
        val res = ProfileBackupManager.restoreFromFile(
            context = ctx,
            db = db,
            prefsRepo = prefsRepo,
            zipFile = outZip,
            availableSpaceBytesOverride = 1024L // 1 KB free!
        )
        assertTrue(res is BackupRestoreResult.Failure)
        assertTrue((res as BackupRestoreResult.Failure).isInsufficientStorage)
    }

    @Test
    fun `13 missing cloud credentials flags authRevalidationRequired`() = runBlocking {
        seedSampleProfile()
        val outZip = File(backupsFolder, "no_creds.zip")
        assertTrue(
            ProfileBackupManager.exportToFile(
                ctx, db, prefsRepo, outZip,
                options = BackupExportOptions(encryptCredentials = false)
            ).isSuccess
        )
        val freshDb = Room.inMemoryDatabaseBuilder(ctx, AirMountDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val res = ProfileBackupManager.restoreFromFile(ctx, freshDb, prefsRepo, outZip)
            assertTrue(res is BackupRestoreResult.Success)
            assertTrue((res as BackupRestoreResult.Success).authRevalidationRequired)
        } finally {
            freshDb.close()
        }
    }

    @Test
    fun `14 Zip Slip path traversal entry is blocked securely`() = runBlocking {
        val evilZip = File(backupsFolder, "evil.zip")
        ZipOutputStream(FileOutputStream(evilZip)).use { zos ->
            zos.putNextEntry(ZipEntry("../../etc/passwd"))
            zos.write("nope".toByteArray())
            zos.closeEntry()
        }
        val preview = ProfileBackupManager.previewFromFile(evilZip)
        assertTrue(preview.isFailure)
    }

    @Test
    fun `15 BackupCrypto round-trips and detects tampering`() {
        val secret = "ndus=super_secret_terabox_cookie_12345".toByteArray()
        val enc = BackupCrypto.encryptBytes(secret, "Pass@2026")
        assertEquals(String(secret), String(BackupCrypto.decryptBytes(enc, "Pass@2026")))
        enc[enc.lastIndex] = (enc[enc.lastIndex].toInt() xor 0xFF).toByte()
        var threw = false
        try {
            BackupCrypto.decryptBytes(enc, "Pass@2026")
        } catch (_: BackupCrypto.WrongPasswordOrCorruptedException) {
            threw = true
        }
        assertTrue(threw)
    }
}
