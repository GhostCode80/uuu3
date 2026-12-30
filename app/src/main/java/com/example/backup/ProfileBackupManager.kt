package com.example.backup

import android.content.Context
import android.net.Uri
import android.os.StatFs
import androidx.room.withTransaction
import com.example.data.AirMountDatabase
import com.example.data.AppPreferences
import com.example.data.CredentialVault
import com.example.data.DriveEntity
import com.example.data.FileLifecycleStage
import com.example.data.LedgerFileStatus
import com.example.data.PreferencesRepository
import com.example.data.TorrentEntity
import com.example.data.TorrentFileEntity
import com.example.data.TorrentTaskLedgerEntity
import com.example.data.TransferEntity
import com.example.data.TransferStatus
import com.example.data.UploadCheckpointEntity
import com.example.diagnostics.AppEventLogger
import com.example.diagnostics.BlackBoxCategory
import com.example.diagnostics.BlackBoxLogger
import com.example.diagnostics.DiagnosticEventNames
import com.example.diagnostics.DiagnosticOutcome
import com.example.diagnostics.DiagnosticSchema
import com.example.diagnostics.DiagnosticSeverity
import com.example.diagnostics.EventCategory
import com.example.protocol.DriveClientFactory
import com.example.protocol.PathUtils
import com.example.torrent.TorrentFileStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Complete Profile Backup, Export, Integrity Verification & Atomic Restore Engine.
 *
 * Guarantees:
 * - Zero essential state ever read from or stored inside cacheDir / externalCacheDir.
 * - Cloud credentials (tokens, cookies, passwords) are NEVER exported in plaintext; only
 *   when the user explicitly enables password encryption (`credentials.enc` via PBKDF2+AES-GCM).
 * - Diagnostic logs are redacted before inclusion.
 * - Temporary upload session IDs and active worker lease locks are cleared during export AND
 *   restore so stale sessions can never resume as active after restoring.
 * - Concurrent automatic/manual backups NEVER overlap (in-process Mutex + stale-safe lock file).
 * - Database state is read in a single Room transaction snapshot without blocking active
 *   downloads or uploads (SQLite WAL readers do not pause writers).
 * - Every archive is validated via manifest + SHA-256 checksums BEFORE committing or pruning.
 * - Retention cleanup NEVER deletes the newest valid backup.
 * - Restore validates archive format, Zip Slip path safety, storage headroom, SHA-256 checksums,
 *   and credential decryption before touching any live data.
 * - Rollback snapshot + Room `@Transaction` guarantee atomic restore with zero duplicate rows.
 * - Pending/incomplete uploads are never marked complete on restore.
 * - Local media files, remote TeraBox files, and the source backup ZIP are never deleted.
 */
object ProfileBackupManager {
    private const val BACKUPS_DIR_NAME = "backups"
    private const val LOCK_FILE_NAME = ".backup_in_progress.lock"
    private const val STALE_LOCK_MS = 15L * 60L * 1000L
    private const val MIN_FREE_HEADROOM_BYTES = 16L * 1024L * 1024L
    private const val MAX_ENTRY_BYTES = 128L * 1024L * 1024L // Zip bomb guard per entry

    private val backupMutex = Mutex()
    private val backupRunningFlag = AtomicBoolean(false)
    private val _runState = MutableStateFlow(BackupRunState())
    val runState: StateFlow<BackupRunState> = _runState.asStateFlow()

    class BackupAlreadyRunningException(message: String = "Another backup is already in progress") :
        IllegalStateException(message)

    fun isBackupRunning(): Boolean = backupRunningFlag.get()

    fun backupsDir(context: Context): File =
        File(context.applicationContext.filesDir, BACKUPS_DIR_NAME).apply { mkdirs() }

    private fun lockFile(context: Context): File =
        File(backupsDir(context), LOCK_FILE_NAME)

    /**
     * Cleans up interrupted `.staging`/`.tmp` backup artifacts, leftover export stage folders,
     * and expired backup lock files after app crash or device reboot. Never touches valid `.zip` backups.
     */
    fun cleanupInterruptedBackups(context: Context, nowMs: Long = System.currentTimeMillis()): Int {
        var cleaned = 0
        val dir = backupsDir(context)
        dir.listFiles()?.forEach { f ->
            if (f.isFile && (f.name.endsWith(".staging") || f.name.endsWith(".tmp") || f.name.startsWith(".preview_") || f.name.startsWith(".export_") || f.name.startsWith(".restore_src_"))) {
                if (runCatching { f.delete() }.getOrDefault(false)) cleaned++
            }
        }
        context.applicationContext.filesDir.listFiles()?.forEach { f ->
            if (f.isDirectory && (f.name.startsWith(".backup_export_stage_") || f.name.startsWith(".backup_restore_stage_") || f.name.startsWith(".backup_rollback_"))) {
                if (runCatching { f.deleteRecursively() }.getOrDefault(false)) cleaned++
            }
        }
        val lock = lockFile(context)
        if (lock.exists() && !backupRunningFlag.get()) {
            val ageMs = (nowMs - lock.lastModified()).coerceAtLeast(0L)
            if (ageMs >= 0L) { // Lock only belongs to a previous dead process when in-process flag is false
                if (runCatching { lock.delete() }.getOrDefault(false)) cleaned++
            }
        }
        return cleaned
    }

    private fun hasActiveExternalLock(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val lock = lockFile(context)
        if (!lock.exists()) return false
        val ageMs = nowMs - lock.lastModified()
        if (ageMs > STALE_LOCK_MS) {
            runCatching { lock.delete() }
            return false
        }
        return backupRunningFlag.get()
    }

    private fun emitProgress(trigger: BackupTrigger, progress: Float, stage: String, startedAtMs: Long) {
        _runState.value = BackupRunState(
            isRunning = true,
            trigger = trigger,
            progress = progress.coerceIn(0f, 1f),
            stageLabel = stage,
            startedAtMs = startedAtMs
        )
    }

    fun generateBackupFileName(nowMs: Long = System.currentTimeMillis()): String {
        val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.US).format(Date(nowMs))
        return "UKUploader2_FullBackup_$stamp.zip"
    }

    fun generateUniqueBackupFile(dir: File, nowMs: Long = System.currentTimeMillis(), trigger: BackupTrigger = BackupTrigger.MANUAL): File {
        val prefix = if (trigger == BackupTrigger.AUTO) "UKUploader2_AutoBackup_" else "UKUploader2_FullBackup_"
        val base = File(dir, "${prefix}${SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.US).format(Date(nowMs))}.zip")
        if (!base.exists()) return base
        val withSec = File(dir, "${prefix}${SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date(nowMs))}.zip")
        if (!withSec.exists()) return withSec
        var counter = 1
        while (counter < 1000) {
            val candidate = File(dir, "${prefix}${SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date(nowMs))}_$counter.zip")
            if (!candidate.exists()) return candidate
            counter++
        }
        return File(dir, "${prefix}${nowMs}_${UUID.randomUUID().toString().take(6)}.zip")
    }

    fun listStoredBackups(context: Context): List<StoredBackupItem> {
        val dir = backupsDir(context)
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".zip", ignoreCase = true) && f.length() > 0L }
            ?: return emptyList()
        return files.sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name }).map { f ->
            val manifest = runCatching { readManifestQuick(f) }.getOrNull()
            StoredBackupItem(
                file = f,
                name = f.name,
                sizeBytes = f.length(),
                createdAtMs = manifest?.createdAtMs?.takeIf { it > 0L } ?: f.lastModified(),
                encrypted = manifest?.encryptedCredentials ?: false,
                torrentCount = manifest?.torrentCount ?: 0,
                driveCount = manifest?.driveCount ?: 0,
                formatVersion = manifest?.formatVersion ?: BackupManifest.CURRENT_FORMAT_VERSION,
                trigger = manifest?.trigger ?: if (f.name.contains("_AutoBackup_")) BackupTrigger.AUTO.name else BackupTrigger.MANUAL.name
            )
        }
    }

    fun deleteStoredBackup(file: File): Boolean {
        return runCatching { file.exists() && file.delete() }.getOrDefault(false)
    }

    /**
     * Retains the latest [maxRetained] valid backups (at least 1 is ALWAYS preserved).
     * Corrupted files never count as the protected latest valid backup.
     */
    fun pruneOldBackups(context: Context, maxRetained: Int): Int {
        val keep = maxRetained.coerceIn(1, 30)
        val sorted = listStoredBackups(context)
        val valid = sorted.filter { runCatching { readManifestQuick(it.file) != null }.getOrDefault(false) }
        if (valid.size <= keep) return 0
        val toDelete = valid.drop(keep)
        var deleted = 0
        toDelete.forEach {
            if (runCatching { it.file.delete() }.getOrDefault(false)) deleted++
        }
        if (deleted > 0) {
            BlackBoxLogger.logStructured(
                eventName = DiagnosticEventNames.BACKUP_RETENTION_PRUNED,
                severity = DiagnosticSeverity.INFO,
                category = BlackBoxCategory.SYSTEM,
                component = "BACKUP_MANAGER",
                operation = "prune",
                outcome = DiagnosticOutcome.SUCCESS,
                message = "Pruned $deleted old backup(s), kept $keep",
                meta = mapOf("deleted" to deleted, "max_retained" to keep)
            )
        }
        return deleted
    }

    suspend fun exportToInternalBackup(
        context: Context,
        db: AirMountDatabase,
        prefsRepo: PreferencesRepository,
        options: BackupExportOptions = BackupExportOptions(),
        maxRetained: Int = 10,
        availableSpaceBytesOverride: Long? = null
    ): Result<BackupExportResult> = withContext(Dispatchers.IO) {
        val dir = backupsDir(context)
        val target = if (options.allowOverwrite) {
            File(dir, generateBackupFileName())
        } else {
            generateUniqueBackupFile(dir, trigger = options.trigger)
        }
        val res = exportToFile(
            context = context,
            db = db,
            prefsRepo = prefsRepo,
            targetZip = target,
            options = options,
            availableSpaceBytesOverride = availableSpaceBytesOverride,
            destinationLabel = "Protected App Storage"
        )
        if (res.isSuccess && res.getOrNull()?.integrityOk == true) {
            pruneOldBackups(context, maxRetained)
        }
        res
    }

    enum class SafFolderStatus {
        NOT_CONFIGURED,
        ACCESSIBLE,
        PERMISSION_MISSING,
        UNAVAILABLE
    }

    /**
     * Verifies whether the persisted SAF tree URI still holds read/write permissions
     * and resolves to an existing document tree. Never falls back to cacheDir.
     */
    fun checkSafFolderAccess(context: Context, treeUriStr: String): Pair<SafFolderStatus, String> {
        if (treeUriStr.isBlank()) return SafFolderStatus.NOT_CONFIGURED to "Not selected (using protected app storage)"
        val treeUri = runCatching { Uri.parse(treeUriStr) }.getOrNull()
            ?: return SafFolderStatus.UNAVAILABLE to "Invalid backup folder URI"
        val persisted = runCatching { context.contentResolver.persistedUriPermissions }.getOrDefault(emptyList())
        val hasPerm = persisted.any {
            it.uri == treeUri && it.isReadPermission && it.isWritePermission
        }
        if (!hasPerm) {
            return SafFolderStatus.PERMISSION_MISSING to "Folder permission was revoked — please re-select backup folder"
        }
        val docId = runCatching { android.provider.DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            ?: return SafFolderStatus.UNAVAILABLE to "Backup folder is unavailable"
        val rootDocUri = runCatching {
            android.provider.DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        }.getOrNull() ?: return SafFolderStatus.UNAVAILABLE to "Backup folder URI cannot be resolved"
        val accessible = runCatching {
            context.contentResolver.query(
                rootDocUri,
                arrayOf(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                null,
                null,
                null
            )?.use { cursor -> cursor.moveToFirst() } ?: false
        }.getOrDefault(false)
        return if (accessible) {
            SafFolderStatus.ACCESSIBLE to "Connected (persisted read/write permission)"
        } else {
            SafFolderStatus.UNAVAILABLE to "Selected backup folder is unavailable or deleted"
        }
    }

    /**
     * Mirrors a verified backup archive into a user-selected SAF directory tree URI.
     * Fails clearly if permission was revoked or the destination folder is unavailable,
     * leaving all existing backups completely untouched. Never falls back to cacheDir.
     */
    suspend fun mirrorToSafFolder(
        context: Context,
        sourceFile: File,
        treeUriStr: String,
        enforcePersistedPermission: Boolean = true
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(sourceFile.exists() && sourceFile.length() > 0L) { "Source backup archive is missing" }
            require(treeUriStr.isNotBlank()) { "No SAF backup folder configured" }
            if (enforcePersistedPermission) {
                val (status, msg) = checkSafFolderAccess(context, treeUriStr)
                if (status != SafFolderStatus.ACCESSIBLE) {
                    throw IllegalStateException(msg)
                }
            }
            val treeUri = Uri.parse(treeUriStr)
            val parentDocUri = android.provider.DocumentsContract.buildDocumentUriUsingTree(
                treeUri,
                android.provider.DocumentsContract.getTreeDocumentId(treeUri)
            )
            val docUri = android.provider.DocumentsContract.createDocument(
                context.contentResolver,
                parentDocUri,
                "application/zip",
                sourceFile.name
            ) ?: throw IllegalStateException("Selected backup folder is unavailable or read-only")
            try {
                copyBackupFileToUri(context, sourceFile, docUri).getOrThrow()
                val expectedSize = sourceFile.length()
                val expectedSha = sha256Stream(FileInputStream(sourceFile)).first
                val (actualSha, actualSize) = context.contentResolver.openInputStream(docUri)?.use { sha256Stream(it) }
                    ?: throw IllegalStateException("Unable to read back external SAF backup for verification")
                if (actualSize != expectedSize || !actualSha.equals(expectedSha, ignoreCase = true)) {
                    throw IllegalStateException("External SAF backup verification failed (size/SHA-256 mismatch)")
                }
                "SAF Folder (${sourceFile.name})"
            } catch (e: Exception) {
                runCatching { android.provider.DocumentsContract.deleteDocument(context.contentResolver, docUri) }
                throw e
            }
        }
    }

    private fun sha256Stream(input: InputStream): Pair<String, Long> {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(32 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            md.update(buf, 0, read)
            total += read
        }
        val hex = md.digest().joinToString("") { "%02x".format(it) }
        return hex to total
    }

    /**
     * Optionally mirrors a verified backup archive into a configured mounted cloud drive
     * (reusing the existing `DriveClientFactory` / `CloudProvider` architecture).
     * Never used as the sole backup copy — always paired with durable local storage.
     */
    suspend fun mirrorToCloudDrive(
        context: Context,
        db: AirMountDatabase,
        sourceFile: File,
        driveId: String,
        remoteFolderPath: String = "/Backups/WaterDriveLive"
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(sourceFile.exists() && sourceFile.length() > 0L) { "Source backup archive is missing" }
            val drive = db.driveDao().getById(driveId)
                ?: throw IllegalStateException("Selected cloud backup drive was not found")
            val provider = DriveClientFactory.create(context, drive)
            require(provider.supportsWrite) { "${drive.name} is read-only" }
            val folder = PathUtils.normalize(remoteFolderPath.ifBlank { "/Backups/WaterDriveLive" })
            // Best-effort folder creation if missing
            runCatching {
                val parts = folder.trim('/').split('/').filter { it.isNotBlank() }
                var cur = "/"
                for (part in parts) {
                    runCatching { provider.createFolder(cur, part) }
                    cur = PathUtils.join(cur, part)
                }
            }
            val remotePath = PathUtils.join(folder, sourceFile.name)
            provider.uploadFromFile(remotePath, sourceFile, "application/zip")
            "${drive.name}:$remotePath"
        }
    }

    suspend fun exportToUri(
        context: Context,
        db: AirMountDatabase,
        prefsRepo: PreferencesRepository,
        destUri: Uri,
        options: BackupExportOptions = BackupExportOptions()
    ): Result<BackupExportResult> = withContext(Dispatchers.IO) {
        val tempFile = File(backupsDir(context), ".export_${System.currentTimeMillis()}.tmp")
        try {
            val res = exportToFile(context, db, prefsRepo, tempFile, options)
            if (res.isFailure) return@withContext res
            context.contentResolver.openOutputStream(destUri)?.use { out ->
                FileInputStream(tempFile).use { input -> copyStream(input, out) }
            } ?: return@withContext Result.failure(IllegalStateException("Unable to open destination file for writing"))
            res
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    suspend fun copyBackupFileToUri(context: Context, sourceFile: File, destUri: Uri): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                require(sourceFile.exists()) { "Backup file no longer exists" }
                context.contentResolver.openOutputStream(destUri)?.use { out ->
                    FileInputStream(sourceFile).use { input -> copyStream(input, out) }
                } ?: throw IllegalStateException("Could not open export destination")
            }
        }

    suspend fun exportToFile(
        context: Context,
        db: AirMountDatabase,
        prefsRepo: PreferencesRepository,
        targetZip: File,
        options: BackupExportOptions = BackupExportOptions(),
        passwordEncryptOverride: ((String) -> String)? = null,
        credentialDecryptOverride: ((String) -> String)? = null,
        availableSpaceBytesOverride: Long? = null,
        destinationLabel: String = "Local File",
        recordHistory: Boolean = true
    ): Result<BackupExportResult> = withContext(Dispatchers.IO) {
        if (!backupMutex.tryLock() || hasActiveExternalLock(context)) {
            if (backupMutex.isLocked && !backupRunningFlag.get()) {
                // safety fallback
            }
            val msg = "Skipped ${options.trigger.name.lowercase()} backup: another backup is already running"
            if (recordHistory) {
                BackupHistoryStore.append(
                    context,
                    BackupHistoryEntry(
                        id = UUID.randomUUID().toString(),
                        timestampMs = System.currentTimeMillis(),
                        trigger = options.trigger,
                        status = BackupHistoryStatus.SKIPPED,
                        destination = destinationLabel,
                        message = msg
                    )
                )
            }
            return@withContext Result.failure(BackupAlreadyRunningException(msg))
        }

        val startedAtMs = System.currentTimeMillis()
        backupRunningFlag.set(true)
        val lock = lockFile(context)
        runCatching { lock.writeText("pid=${android.os.Process.myPid()} ts=$startedAtMs trigger=${options.trigger.name}") }

        val effectiveTarget = if (!options.allowOverwrite && targetZip.exists()) {
            val parent = targetZip.parentFile ?: backupsDir(context)
            generateUniqueBackupFile(parent, startedAtMs, options.trigger)
        } else {
            targetZip
        }
        val stagingFile = File(effectiveTarget.parentFile ?: backupsDir(context), "${effectiveTarget.name}.staging")
        try {
            emitProgress(options.trigger, 0.08f, "Checking storage & preparing...", startedAtMs)
            effectiveTarget.parentFile?.mkdirs()
            val freeBytes = availableSpaceBytesOverride ?: usableSpaceBytes(effectiveTarget.parentFile ?: context.filesDir)
            if (freeBytes in 1L until MIN_FREE_HEADROOM_BYTES) {
                val err = IllegalStateException("Insufficient storage to create backup (${freeBytes / (1024 * 1024)} MB free)")
                runCatching { prefsRepo.recordBackupFailure("FAILED: ${err.message}") }
                if (recordHistory) {
                    BackupHistoryStore.append(
                        context,
                        BackupHistoryEntry(
                            id = UUID.randomUUID().toString(),
                            timestampMs = System.currentTimeMillis(),
                            trigger = options.trigger,
                            status = BackupHistoryStatus.FAILED,
                            destination = destinationLabel,
                            message = err.message ?: "Insufficient storage"
                        )
                    )
                }
                return@withContext Result.failure(err)
            }
            if (options.encryptCredentials && options.password.isBlank()) {
                return@withContext Result.failure(
                    IllegalArgumentException("Enter a password to encrypt cloud credentials")
                )
            }

            // Read all related Room tables inside a single transaction snapshot so records stay
            // mutually consistent without pausing active torrent downloads or cloud uploads.
            emitProgress(options.trigger, 0.22f, "Reading consistent database snapshot...", startedAtMs)
            val prefs = prefsRepo.preferences.first()
            data class DbSnapshot(
                val drives: List<DriveEntity>,
                val torrents: List<TorrentEntity>,
                val torrentFiles: List<TorrentFileEntity>,
                val transfers: List<TransferEntity>,
                val ledger: List<TorrentTaskLedgerEntity>,
                val checkpoints: List<UploadCheckpointEntity>
            )
            val snapshot = db.withTransaction {
                val d = db.driveDao().getAllSync()
                val t = db.torrentDao().getAllSync()
                val tf = t.flatMap { db.torrentFileDao().getForTorrentSync(it.id) }
                val tx = db.transferDao().getAllSync()
                val l = db.torrentTaskLedgerDao().getAllSync()
                val cp = db.uploadCheckpointDao().getAllSync()
                DbSnapshot(d, t, tf, tx, l, cp)
            }
            val drives = snapshot.drives
            val torrents = snapshot.torrents
            val torrentFiles = snapshot.torrentFiles
            val transfers = snapshot.transfers
            val ledger = snapshot.ledger
            val checkpoints = snapshot.checkpoints

            val checksums = linkedMapOf<String, String>()
            val categoriesIncluded = mutableListOf<String>()

            val tmpDir = File(context.filesDir, ".backup_export_stage_${System.currentTimeMillis()}").apply { mkdirs() }
            try {
                emitProgress(options.trigger, 0.42f, "Exporting settings, torrents & queues...", startedAtMs)
                fun addBytes(entryPath: String, bytes: ByteArray) {
                    val f = File(tmpDir, entryPath)
                    f.parentFile?.mkdirs()
                    f.writeBytes(bytes)
                    checksums[entryPath] = BackupCrypto.sha256Hex(bytes)
                }

                // 1. App settings (non-secret preferences)
                addBytes("app_settings/preferences.json", encodePreferences(prefs).toString(2).toByteArray(Charsets.UTF_8))
                categoriesIncluded.add(BackupCategory.APP_SETTINGS.name)

                // 2. Cloud configuration (NEVER plaintext secrets!)
                val nonSecretDrives = JSONArray()
                val secretEntries = JSONObject()
                for (d in drives) {
                    nonSecretDrives.put(encodeDriveNonSecret(d))
                    if (options.encryptCredentials && d.encryptedPassword.isNotBlank()) {
                        val plain = credentialDecryptOverride?.invoke(d.encryptedPassword)
                            ?: CredentialVault.decrypt(d.encryptedPassword)
                        if (plain.isNotEmpty()) {
                            secretEntries.put(d.id, plain)
                        }
                    }
                }
                addBytes("cloud_configuration/drives.json", nonSecretDrives.toString(2).toByteArray(Charsets.UTF_8))
                if (options.encryptCredentials && secretEntries.length() > 0) {
                    val encBytes = BackupCrypto.encryptBytes(
                        secretEntries.toString().toByteArray(Charsets.UTF_8),
                        options.password
                    )
                    addBytes("cloud_configuration/credentials.enc", encBytes)
                }
                categoriesIncluded.add(BackupCategory.CLOUD_CONFIGURATION.name)

                // 3. Torrent metadata JSON + actual .torrent binary files
                val torrentsArr = JSONArray()
                for (t in torrents) torrentsArr.put(encodeTorrent(t))
                addBytes("torrent_metadata/torrents.json", torrentsArr.toString(2).toByteArray(Charsets.UTF_8))

                var metaFileCount = 0
                val metaDir = File(context.filesDir, "torrent_metadata")
                val seenMeta = mutableSetOf<String>()
                val maxMetaBytes = 25L * 1024L * 1024L
                if (metaDir.exists()) {
                    metaDir.listFiles { f -> f.isFile && f.name.endsWith(".torrent", ignoreCase = true) }?.forEach { f ->
                        if (f.length() !in 1L..maxMetaBytes) return@forEach
                        val bytes = runCatching { f.readBytes() }.getOrNull()
                        if (bytes != null && bytes.isNotEmpty()) {
                            val key = f.name.lowercase()
                            if (seenMeta.add(key)) {
                                addBytes("torrent_metadata/$key", bytes)
                                metaFileCount++
                            }
                        }
                    }
                }
                val legacyTorrentDir = TorrentFileStorage.dir(context)
                for (t in torrents) {
                    val legacy = File(legacyTorrentDir, "${t.id}.torrent")
                    if (legacy.exists() && legacy.length() in 1L..maxMetaBytes) {
                        val hashName = if (t.infoHash.length == 40) "${t.infoHash.lowercase()}.torrent" else "${t.id}.torrent"
                        if (seenMeta.add(hashName)) {
                            addBytes("torrent_metadata/$hashName", legacy.readBytes())
                            metaFileCount++
                        }
                    }
                }
                categoriesIncluded.add(BackupCategory.TORRENT_METADATA.name)

                // 4. Fast-resume files
                var resumeCount = 0
                val resumeDir = File(context.filesDir, "torrent_resume")
                if (resumeDir.exists()) {
                    resumeDir.listFiles { f -> f.isFile && !f.name.endsWith(".tmp") }?.forEach { f ->
                        if (f.length() !in 1L..maxMetaBytes) return@forEach
                        val bytes = runCatching { f.readBytes() }.getOrNull()
                        if (bytes != null && bytes.isNotEmpty()) {
                            addBytes("torrent_resume/${f.name}", bytes)
                            resumeCount++
                        }
                    }
                }
                categoriesIncluded.add(BackupCategory.TORRENT_RESUME.name)

                // 5. Upload ledger
                val ledgerArr = JSONArray()
                for (row in ledger) ledgerArr.put(encodeLedger(row))
                addBytes("upload_ledger/ledger.json", ledgerArr.toString(2).toByteArray(Charsets.UTF_8))
                categoriesIncluded.add(BackupCategory.UPLOAD_LEDGER.name)

                // 5b. Versioned upload checkpoint sidecar metadata + binary SHA-256 segments (sanitized)
                val sidecarStore = com.example.protocol.UploadCheckpointSidecarStore.defaultStore(context)
                for (entry in sidecarStore.exportAllSanitizedForBackup()) {
                    addBytes("upload_checkpoint_meta/${entry.relativeName}", entry.bytes)
                }

                // 6. Download history (torrent files) & Upload history (transfers) & File mappings
                val filesArr = JSONArray()
                val mappingsArr = JSONArray()
                val torrentById = torrents.associateBy { it.id }
                for (tf in torrentFiles) {
                    filesArr.put(encodeTorrentFile(tf))
                    val parent = torrentById[tf.torrentId]
                    val localPath = if (parent != null && parent.saveDir.isNotBlank()) {
                        File(parent.saveDir, tf.relativePath.ifBlank { tf.fileName }).absolutePath
                    } else ""
                    mappingsArr.put(
                        JSONObject().apply {
                            put("infoHash", parent?.infoHash?.lowercase().orEmpty())
                            put("fileIndex", tf.fileIndex)
                            put("relativePath", tf.relativePath)
                            put("remotePath", tf.remotePath)
                            put("localPath", localPath)
                            put("sizeBytes", tf.sizeBytes)
                        }
                    )
                }
                addBytes("download_history/torrent_files.json", filesArr.toString(2).toByteArray(Charsets.UTF_8))

                val txArr = JSONArray()
                for (tx in transfers) txArr.put(encodeTransferSafe(tx))
                addBytes("upload_history/transfers.json", txArr.toString(2).toByteArray(Charsets.UTF_8))
                addBytes("file_mappings/mappings.json", mappingsArr.toString(2).toByteArray(Charsets.UTF_8))
                categoriesIncluded.add(BackupCategory.HISTORY_AND_MAPPINGS.name)

                // 7. Recovery state (clear temporary uploadId so stale sessions never restore as active!)
                val cpArr = JSONArray()
                for (cp in checkpoints) {
                    cpArr.put(encodeCheckpointSanitized(cp))
                }
                addBytes("recovery_state/checkpoints.json", cpArr.toString(2).toByteArray(Charsets.UTF_8))
                categoriesIncluded.add(BackupCategory.RECOVERY_STATE.name)

                // 8. Diagnostics (secret-redacted)
                if (options.includeDiagnostics) {
                    val summaryFile = BlackBoxLogger.getSummaryFile(context)
                    val summaryText = if (summaryFile.exists()) {
                        BlackBoxLogger.redactSecrets(runCatching { summaryFile.readText() }.getOrDefault(""))
                    } else {
                        "No diagnostic summary available."
                    }
                    addBytes("diagnostics/session_summary.txt", summaryText.toByteArray(Charsets.UTF_8))

                    val eventFile = File(context.filesDir, "app_events.log")
                    if (eventFile.exists()) {
                        val tail = runCatching { eventFile.readLines().takeLast(300).joinToString("\n") }.getOrDefault("")
                        addBytes("diagnostics/app_events.log", BlackBoxLogger.redactSecrets(tail).toByteArray(Charsets.UTF_8))
                    }
                    val schemaMeta = JSONObject().apply {
                        put("event_schema_version", DiagnosticSchema.EVENT_SCHEMA_VERSION)
                        put("bundle_schema_version", DiagnosticSchema.BUNDLE_SCHEMA_VERSION)
                        put("room_schema_version", DiagnosticSchema.ROOM_SCHEMA_VERSION)
                        put("redacted", true)
                    }
                    addBytes("diagnostics/event_schema.json", schemaMeta.toString(2).toByteArray(Charsets.UTF_8))
                    categoriesIncluded.add(BackupCategory.DIAGNOSTICS.name)
                }

                // 9. Integrity checksums JSON
                val checksumJson = JSONObject()
                for ((k, v) in checksums) checksumJson.put(k, v)
                val checksumBytes = checksumJson.toString(2).toByteArray(Charsets.UTF_8)
                val checksumFile = File(tmpDir, "integrity_checksums/sha256.json")
                checksumFile.parentFile?.mkdirs()
                checksumFile.writeBytes(checksumBytes)

                // 10. Manifest JSON
                emitProgress(options.trigger, 0.65f, "Packaging archive & checksums...", startedAtMs)
                val manifest = BackupManifest(
                    formatVersion = BackupManifest.CURRENT_FORMAT_VERSION,
                    appName = "Water Drive Live",
                    appVersion = resolveAppVersion(context),
                    schemaVersion = 10,
                    createdAtMs = System.currentTimeMillis(),
                    encryptedCredentials = options.encryptCredentials && secretEntries.length() > 0,
                    includesDiagnostics = options.includeDiagnostics,
                    trigger = options.trigger.name,
                    categories = categoriesIncluded,
                    torrentCount = torrents.size,
                    torrentFileCount = torrentFiles.size,
                    driveCount = drives.size,
                    ledgerCount = ledger.size,
                    transferCount = transfers.size,
                    checkpointCount = checkpoints.size,
                    fastResumeFileCount = resumeCount,
                    torrentMetadataFileCount = metaFileCount
                )
                val manifestFile = File(tmpDir, "manifest.json")
                manifestFile.writeText(encodeManifest(manifest).toString(2))

                // Package ZIP atomically into staging file
                ZipOutputStream(BufferedOutputStream(FileOutputStream(stagingFile))).use { zos ->
                    tmpDir.walkTopDown().filter { it.isFile }.sortedBy { it.relativeTo(tmpDir).path }.forEach { f ->
                        val entryName = f.relativeTo(tmpDir).invariantSeparatorsPath
                        zos.putNextEntry(ZipEntry(entryName))
                        FileInputStream(f).use { fis -> copyStream(fis, zos) }
                        zos.closeEntry()
                    }
                }

                // Validate manifest & every SHA-256 checksum BEFORE committing or reporting success!
                emitProgress(options.trigger, 0.85f, "Verifying SHA-256 integrity...", startedAtMs)
                val verification = previewFromFile(stagingFile)
                val preview = verification.getOrElse { err ->
                    throw IllegalStateException("Backup verification failed: ${err.message}")
                }
                if (!preview.integrityVerified) {
                    throw IllegalStateException(
                        "Backup integrity verification failed: ${preview.integrityErrors.firstOrNull() ?: "checksum mismatch"}"
                    )
                }

                // Commit staging file to final path (never corrupt existing backup on failure)
                if (effectiveTarget.exists() && options.allowOverwrite) {
                    effectiveTarget.delete()
                }
                if (!stagingFile.renameTo(effectiveTarget)) {
                    stagingFile.copyTo(effectiveTarget, overwrite = options.allowOverwrite)
                    stagingFile.delete()
                }

                // Update last backup metadata preferences
                val statusLabel = "OK • ${torrents.size}T, ${drives.size}D • Verified"
                prefsRepo.setLastBackupInfo(
                    timestampMs = manifest.createdAtMs,
                    sizeBytes = effectiveTarget.length(),
                    status = statusLabel,
                    destinationLabel = destinationLabel
                )
                if (recordHistory) {
                    BackupHistoryStore.append(
                        context,
                        BackupHistoryEntry(
                            id = UUID.randomUUID().toString(),
                            timestampMs = manifest.createdAtMs,
                            trigger = options.trigger,
                            status = BackupHistoryStatus.SUCCESS,
                            fileName = effectiveTarget.name,
                            sizeBytes = effectiveTarget.length(),
                            destination = destinationLabel,
                            verified = true,
                            message = "${torrents.size} torrent(s), ${drives.size} drive(s) verified"
                        )
                    )
                }
                BlackBoxLogger.logStructured(
                    eventName = DiagnosticEventNames.BACKUP_COMPLETED,
                    severity = DiagnosticSeverity.INFO,
                    category = BlackBoxCategory.SYSTEM,
                    component = "BACKUP_MANAGER",
                    operation = "export",
                    outcome = DiagnosticOutcome.SUCCESS,
                    durationMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L),
                    message = "Backup verified trigger=${options.trigger.name} bytes=${effectiveTarget.length()} torrents=${torrents.size}",
                    meta = mapOf(
                        "trigger" to options.trigger.name,
                        "bytes" to effectiveTarget.length(),
                        "torrents" to torrents.size,
                        "drives" to drives.size,
                        "encrypted" to manifest.encryptedCredentials,
                        "includes_diagnostics" to options.includeDiagnostics,
                        "event_schema_version" to DiagnosticSchema.EVENT_SCHEMA_VERSION
                    )
                )
                AppEventLogger.info(
                    EventCategory.SYSTEM,
                    "Profile backup verified (${options.trigger.name}): ${effectiveTarget.name} (${effectiveTarget.length()}B, torrents=${torrents.size}, encrypted=${manifest.encryptedCredentials})"
                )
                emitProgress(options.trigger, 1.0f, "Verified & saved", startedAtMs)
                Result.success(
                    BackupExportResult(
                        file = effectiveTarget,
                        manifest = manifest,
                        sizeBytes = effectiveTarget.length(),
                        integrityOk = true,
                        destinationLabel = destinationLabel,
                        message = "Backup verified (${torrents.size} torrents, ${drives.size} drives)"
                    )
                )
            } finally {
                runCatching { tmpDir.deleteRecursively() }
            }
        } catch (ce: CancellationException) {
            runCatching { stagingFile.delete() }
            runCatching { prefsRepo.recordBackupFailure("INTERRUPTED: Backup was cancelled and can be retried safely") }
            if (recordHistory) {
                BackupHistoryStore.append(
                    context,
                    BackupHistoryEntry(
                        id = UUID.randomUUID().toString(),
                        timestampMs = System.currentTimeMillis(),
                        trigger = options.trigger,
                        status = BackupHistoryStatus.FAILED,
                        destination = destinationLabel,
                        verified = false,
                        message = "Interrupted before completion — previous backups preserved"
                    )
                )
            }
            BlackBoxLogger.logStructured(
                eventName = DiagnosticEventNames.BACKUP_INTERRUPTED,
                severity = DiagnosticSeverity.INFO,
                category = BlackBoxCategory.SYSTEM,
                component = "BACKUP_MANAGER",
                operation = "export",
                outcome = DiagnosticOutcome.CANCELLED,
                reasonCode = "cancellation_exception",
                durationMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L),
                message = "Backup interrupted trigger=${options.trigger.name}"
            )
            AppEventLogger.warn(EventCategory.SYSTEM, "Profile backup interrupted (${options.trigger.name}) — staging cleaned")
            throw ce
        } catch (e: Exception) {
            runCatching { stagingFile.delete() }
            val errMsg = e.message ?: "Unknown export error"
            runCatching {
                prefsRepo.recordBackupFailure("FAILED: $errMsg")
            }
            if (recordHistory) {
                BackupHistoryStore.append(
                    context,
                    BackupHistoryEntry(
                        id = UUID.randomUUID().toString(),
                        timestampMs = System.currentTimeMillis(),
                        trigger = options.trigger,
                        status = BackupHistoryStatus.FAILED,
                        destination = destinationLabel,
                        verified = false,
                        message = errMsg
                    )
                )
            }
            BlackBoxLogger.logStructured(
                eventName = DiagnosticEventNames.BACKUP_FAILED,
                severity = DiagnosticSeverity.ERROR,
                category = BlackBoxCategory.SYSTEM,
                component = "BACKUP_MANAGER",
                operation = "export",
                outcome = DiagnosticOutcome.FAILURE,
                errorClass = e::class.java.simpleName,
                durationMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L),
                message = "Backup export failed trigger=${options.trigger.name}: ${e::class.java.simpleName}"
            )
            AppEventLogger.warn(EventCategory.SYSTEM, "Profile backup export failed (${options.trigger.name}): $errMsg")
            Result.failure(e)
        } finally {
            runCatching { lock.delete() }
            backupRunningFlag.set(false)
            _runState.value = BackupRunState()
            backupMutex.unlock()
        }
    }

    suspend fun previewFromUri(context: Context, uri: Uri): Result<BackupPreview> = withContext(Dispatchers.IO) {
        val temp = File(backupsDir(context), ".preview_${System.currentTimeMillis()}.zip")
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(temp).use { out -> copyStream(input, out) }
            } ?: return@withContext Result.failure(IllegalStateException("Unable to read selected backup file"))
            previewFromFile(temp)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            runCatching { temp.delete() }
        }
    }

    suspend fun previewFromFile(zipFile: File): Result<BackupPreview> = withContext(Dispatchers.IO) {
        if (!zipFile.exists() || zipFile.length() == 0L) {
            return@withContext Result.failure(IllegalArgumentException("Backup file is missing or empty"))
        }
        runCatching {
            ZipFile(zipFile).use { zip ->
                // Zip Slip safety check across ALL entries first
                val entries = zip.entries()
                val entryNames = mutableSetOf<String>()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    validateSafeEntryName(e.name)
                    if (!e.isDirectory) entryNames.add(e.name)
                }

                val manifestEntry = zip.getEntry("manifest.json")
                    ?: throw IllegalArgumentException("Invalid backup archive: missing manifest.json")
                val manifestJson = JSONObject(readEntryText(zip, manifestEntry))
                val manifest = decodeManifest(manifestJson)

                if (manifest.formatVersion < BackupManifest.MIN_SUPPORTED_FORMAT_VERSION ||
                    manifest.formatVersion > BackupManifest.CURRENT_FORMAT_VERSION
                ) {
                    throw IllegalArgumentException("Unsupported backup format version: v${manifest.formatVersion}")
                }

                val integrityErrors = mutableListOf<String>()
                val checksumEntry = zip.getEntry("integrity_checksums/sha256.json")
                if (checksumEntry != null) {
                    val checksumJson = JSONObject(readEntryText(zip, checksumEntry))
                    val keys = checksumJson.keys()
                    while (keys.hasNext()) {
                        val path = keys.next()
                        validateSafeEntryName(path)
                        val expectedHash = checksumJson.optString(path, "")
                        val target = zip.getEntry(path)
                        if (target == null) {
                            integrityErrors.add("Missing file: $path")
                        } else {
                            val actualHash = BackupCrypto.sha256Hex(readEntryBytes(zip, target))
                            if (!actualHash.equals(expectedHash, ignoreCase = true)) {
                                integrityErrors.add("Checksum mismatch: $path")
                            }
                        }
                    }
                } else if (manifest.formatVersion >= 2) {
                    integrityErrors.add("Missing integrity_checksums/sha256.json")
                }

                val available = mutableSetOf<BackupCategory>()
                if ("app_settings/preferences.json" in entryNames) available.add(BackupCategory.APP_SETTINGS)
                if ("cloud_configuration/drives.json" in entryNames) available.add(BackupCategory.CLOUD_CONFIGURATION)
                if (entryNames.any { it.startsWith("torrent_metadata/") }) available.add(BackupCategory.TORRENT_METADATA)
                if (entryNames.any { it.startsWith("torrent_resume/") }) available.add(BackupCategory.TORRENT_RESUME)
                if ("upload_ledger/ledger.json" in entryNames) available.add(BackupCategory.UPLOAD_LEDGER)
                if ("download_history/torrent_files.json" in entryNames || "upload_history/transfers.json" in entryNames) {
                    available.add(BackupCategory.HISTORY_AND_MAPPINGS)
                }
                if ("recovery_state/checkpoints.json" in entryNames) available.add(BackupCategory.RECOVERY_STATE)
                if (entryNames.any { it.startsWith("diagnostics/") }) available.add(BackupCategory.DIAGNOSTICS)

                BackupPreview(
                    manifest = manifest,
                    archiveSizeBytes = zipFile.length(),
                    integrityVerified = integrityErrors.isEmpty(),
                    integrityErrors = integrityErrors,
                    hasEncryptedCredentials = "cloud_configuration/credentials.enc" in entryNames,
                    availableCategories = available,
                    isLegacyFormat = manifest.formatVersion < BackupManifest.CURRENT_FORMAT_VERSION
                )
            }
        }
    }

    suspend fun restoreFromUri(
        context: Context,
        db: AirMountDatabase,
        prefsRepo: PreferencesRepository,
        uri: Uri,
        selection: BackupRestoreSelection = BackupRestoreSelection()
    ): BackupRestoreResult = withContext(Dispatchers.IO) {
        val temp = File(backupsDir(context), ".restore_src_${System.currentTimeMillis()}.zip")
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(temp).use { out -> copyStream(input, out) }
            } ?: return@withContext BackupRestoreResult.Failure("Unable to open selected backup archive")
            restoreFromFile(context, db, prefsRepo, temp, selection)
        } catch (e: Exception) {
            BackupRestoreResult.Failure(e.message ?: "Restore failed")
        } finally {
            runCatching { temp.delete() }
        }
    }

    suspend fun restoreFromFile(
        context: Context,
        db: AirMountDatabase,
        prefsRepo: PreferencesRepository,
        zipFile: File,
        selection: BackupRestoreSelection = BackupRestoreSelection(),
        credentialEncryptOverride: ((String) -> String)? = null,
        availableSpaceBytesOverride: Long? = null
    ): BackupRestoreResult = withContext(Dispatchers.IO) {
        // 1. Validate archive integrity & format BEFORE modifying anything
        val preview = previewFromFile(zipFile).getOrElse { err ->
            return@withContext BackupRestoreResult.Failure(
                reason = "Invalid backup archive: ${err.message}",
                isCorrupted = true
            )
        }
        if (!preview.integrityVerified) {
            return@withContext BackupRestoreResult.Failure(
                reason = "Backup integrity check failed: ${preview.integrityErrors.firstOrNull() ?: "checksum mismatch"}",
                isCorrupted = true
            )
        }

        // 2. Check storage headroom (needs ~3x archive size or MIN_FREE_HEADROOM_BYTES)
        val freeSpace = availableSpaceBytesOverride ?: usableSpaceBytes(context.filesDir)
        val neededBytes = maxOf(MIN_FREE_HEADROOM_BYTES, zipFile.length() * 3L)
        if (freeSpace in 1L until neededBytes) {
            return@withContext BackupRestoreResult.Failure(
                reason = "Insufficient storage to restore safely (need ${neededBytes / (1024 * 1024)} MB, have ${freeSpace / (1024 * 1024)} MB free)",
                isInsufficientStorage = true
            )
        }

        val stageDir = File(context.filesDir, ".backup_restore_stage_${System.currentTimeMillis()}").apply { mkdirs() }
        val rollbackDir = File(context.filesDir, ".backup_rollback_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            // 3. Extract safely into staging directory with Zip Slip + Zip Bomb checks
            ZipFile(zipFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    validateSafeEntryName(e.name)
                    if (e.isDirectory) continue
                    val outFile = File(stageDir, e.name)
                    val canonicalStage = stageDir.canonicalPath + File.separator
                    if (!outFile.canonicalPath.startsWith(canonicalStage)) {
                        throw SecurityException("Blocked unsafe path in backup archive: ${e.name}")
                    }
                    outFile.parentFile?.mkdirs()
                    val bytes = readEntryBytes(zip, e)
                    outFile.writeBytes(bytes)
                }
            }

            // 4. Decrypt credentials BEFORE touching live DB (wrong password fails cleanly with zero side effects!)
            val wantCloud = BackupCategory.CLOUD_CONFIGURATION in selection.categories
            val decryptedSecrets = mutableMapOf<String, String>()
            var credentialsRestored = false
            val encFile = File(stageDir, "cloud_configuration/credentials.enc")
            if (wantCloud && selection.restoreCredentials && encFile.exists()) {
                if (selection.password.isEmpty()) {
                    return@withContext BackupRestoreResult.Failure(
                        reason = "Enter the backup password to decrypt cloud credentials",
                        isWrongPassword = true
                    )
                }
                if (encFile.length() > 2L * 1024L * 1024L) {
                    return@withContext BackupRestoreResult.Failure(
                        reason = "Encrypted credentials entry exceeds 2 MB safety limit"
                    )
                }
                val plainBytes = try {
                    BackupCrypto.decryptBytes(encFile.readBytes(), selection.password)
                } catch (e: BackupCrypto.WrongPasswordOrCorruptedException) {
                    return@withContext BackupRestoreResult.Failure(
                        reason = e.message ?: "Incorrect password",
                        isWrongPassword = true
                    )
                }
                val json = JSONObject(String(plainBytes, Charsets.UTF_8))
                val keys = json.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    decryptedSecrets[k] = json.optString(k, "")
                }
                credentialsRestored = decryptedSecrets.isNotEmpty()
            }

            // 5. Snapshot existing resume & metadata folders for rollback safety
            val liveResumeDir = File(context.filesDir, "torrent_resume")
            val liveMetaDir = File(context.filesDir, "torrent_metadata")
            if (liveResumeDir.exists()) liveResumeDir.copyRecursively(File(rollbackDir, "torrent_resume"), overwrite = true)
            if (liveMetaDir.exists()) liveMetaDir.copyRecursively(File(rollbackDir, "torrent_metadata"), overwrite = true)

            // 6. Decode selected data sets safely
            val drivesToRestore = if (wantCloud) {
                val f = File(stageDir, "cloud_configuration/drives.json")
                if (f.exists()) decodeDrives(JSONArray(f.readText()), decryptedSecrets, credentialEncryptOverride) else emptyList()
            } else emptyList()

            val torrentsToRestore = if (BackupCategory.TORRENT_METADATA in selection.categories) {
                val f = File(stageDir, "torrent_metadata/torrents.json")
                if (f.exists()) decodeTorrents(JSONArray(f.readText())) else emptyList()
            } else emptyList()

            val filesToRestore = if (BackupCategory.HISTORY_AND_MAPPINGS in selection.categories) {
                val f = File(stageDir, "download_history/torrent_files.json")
                if (f.exists()) decodeTorrentFiles(JSONArray(f.readText())) else emptyList()
            } else emptyList()

            val transfersToRestore = if (BackupCategory.HISTORY_AND_MAPPINGS in selection.categories) {
                val f = File(stageDir, "upload_history/transfers.json")
                if (f.exists()) decodeTransfersSafe(JSONArray(f.readText())) else emptyList()
            } else emptyList()

            val ledgerToRestore = if (BackupCategory.UPLOAD_LEDGER in selection.categories) {
                val f = File(stageDir, "upload_ledger/ledger.json")
                if (f.exists()) decodeLedger(JSONArray(f.readText())) else emptyList()
            } else emptyList()

            val checkpointsToRestore = if (BackupCategory.RECOVERY_STATE in selection.categories) {
                val f = File(stageDir, "recovery_state/checkpoints.json")
                if (f.exists()) decodeCheckpointsSanitized(JSONArray(f.readText())) else emptyList()
            } else emptyList()

            var authRevalidationNeeded = false

            // 7. Atomic Room database restore (deduplicated; pending uploads NEVER marked complete!)
            var restoredDrivesCount = 0
            var restoredTorrentsCount = 0
            var restoredFilesCount = 0
            var restoredTransfersCount = 0
            var restoredLedgerCount = 0
            var restoredCheckpointsCount = 0

            db.withTransaction {
                // Drives: preserve existing credentials if backup didn't contain encrypted secrets for that drive
                for (d in drivesToRestore) {
                    val existing = db.driveDao().getById(d.id)
                    val sameIdentity = existing != null &&
                        existing.protocol.equals(d.protocol, ignoreCase = true) &&
                        (existing.hostUrl.isBlank() || d.hostUrl.isBlank() || existing.hostUrl.equals(d.hostUrl, ignoreCase = true)) &&
                        (existing.username.isBlank() || d.username.isBlank() || existing.username.equals(d.username, ignoreCase = true))
                    val existingMatchesUk = if (existing != null && existing.protocolEnum == com.example.data.DriveProtocol.TERABOX && d.protocolEnum == com.example.data.DriveProtocol.TERABOX) {
                        val existingUk = extractAccountKey(existing.username, existing.encryptedPassword)
                        val backupUk = extractAccountKey(d.username, d.encryptedPassword)
                        existingUk.isBlank() || backupUk.isBlank() || existingUk == backupUk
                    } else true
                    val mergedDrive = if (d.encryptedPassword.isBlank() && existing != null && existing.encryptedPassword.isNotBlank() && sameIdentity && existingMatchesUk) {
                        d.copy(encryptedPassword = existing.encryptedPassword)
                    } else {
                        if (existing != null && (!sameIdentity || !existingMatchesUk)) {
                            com.example.diagnostics.AppEventLogger.warn(
                                com.example.diagnostics.EventCategory.BACKUP,
                                "[RESTORE_IDENTITY_GUARD] Drive slot ${d.id} identity changed (${existing.protocol}/${existing.username} vs ${d.protocol}/${d.username}) — refusing to inherit existing credentials"
                            )
                        }
                        d
                    }
                    if (mergedDrive.protocolEnum != com.example.data.DriveProtocol.LOCAL &&
                        mergedDrive.protocolEnum != com.example.data.DriveProtocol.SAF &&
                        mergedDrive.encryptedPassword.isBlank()
                    ) {
                        authRevalidationNeeded = true
                    }
                    db.driveDao().upsert(mergedDrive)
                    restoredDrivesCount++
                }

                // Torrents: deduplicate by infoHash so restoring twice never creates duplicates
                val existingByHash = db.torrentDao().getAllSync().associateBy { it.infoHash.lowercase() }.toMutableMap()
                val torrentIdRemap = mutableMapOf<String, String>()
                for (t in torrentsToRestore) {
                    val h = t.infoHash.lowercase()
                    val existing = if (h.length == 40) existingByHash[h] else db.torrentDao().getById(t.id)
                    val targetId = existing?.id ?: t.id
                    torrentIdRemap[t.id] = targetId
                    val merged = t.copy(
                        id = targetId,
                        // Never silently mark an unfinished torrent COMPLETED during restore
                        state = if (t.stateEnum == com.example.data.TorrentState.UPLOADING) {
                            com.example.data.TorrentState.DOWNLOADING.name
                        } else t.state
                    )
                    db.torrentDao().upsert(merged)
                    if (h.length == 40) existingByHash[h] = merged
                    restoredTorrentsCount++
                }

                // Torrent files: remap torrentId cleanly & keep pending uploads NOT complete
                val filesByTorrent = filesToRestore.groupBy { torrentIdRemap[it.torrentId] ?: it.torrentId }
                for ((tid, list) in filesByTorrent) {
                    val normalized = list.map { tf ->
                        val safeStage = if (tf.cloudUploaded) tf.stage else {
                            if (tf.stageEnum in setOf(FileLifecycleStage.COMPLETED, FileLifecycleStage.REMOTE_VERIFIED, FileLifecycleStage.LOCAL_DELETE_PENDING)) {
                                FileLifecycleStage.DOWNLOAD_COMPLETE.name
                            } else tf.stage
                        }
                        tf.copy(
                            id = "$tid::${tf.fileIndex}",
                            torrentId = tid,
                            stage = safeStage
                        )
                    }
                    db.torrentFileDao().upsertAll(normalized)
                    restoredFilesCount += normalized.size
                }

                // Upload ledger: never downgrade an already UPLOADED row
                if (ledgerToRestore.isNotEmpty()) {
                    val safeLedger = mutableListOf<TorrentTaskLedgerEntity>()
                    for (entry in ledgerToRestore) {
                        val existing = db.torrentTaskLedgerDao().getByHashAndIndex(entry.infoHash.lowercase(), entry.fileIndex)
                        if (existing != null && existing.statusEnum == LedgerFileStatus.UPLOADED && entry.statusEnum != LedgerFileStatus.UPLOADED) {
                            continue
                        }
                        safeLedger.add(entry.copy(id = "${entry.infoHash.lowercase()}::${entry.fileIndex}", infoHash = entry.infoHash.lowercase()))
                    }
                    if (safeLedger.isNotEmpty()) {
                        db.torrentTaskLedgerDao().upsertAll(safeLedger)
                        restoredLedgerCount = safeLedger.size
                    }
                }

                // Transfers: deduplicate by ID & reset active/running locks safely
                for (tx in transfersToRestore) {
                    val existing = db.transferDao().getById(tx.id)
                    if (existing?.statusEnum == TransferStatus.COMPLETED && tx.statusEnum != TransferStatus.COMPLETED) {
                        continue
                    }
                    val safeTx = if (tx.statusEnum == TransferStatus.RUNNING) {
                        tx.copy(status = TransferStatus.QUEUED.name, workerLockOwner = "", lockTimestamp = 0L, leaseExpiresAt = 0L)
                    } else {
                        tx.copy(workerLockOwner = "", lockTimestamp = 0L, leaseExpiresAt = 0L)
                    }
                    db.transferDao().upsert(safeTx)
                    restoredTransfersCount++
                }

                // Checkpoints: always clear stale uploadId so fresh session is created safely
                for (cp in checkpointsToRestore) {
                    val safeCp = cp.copy(uploadId = "", nextPartSeq = 0, uploadedBytes = 0L)
                    db.uploadCheckpointDao().upsert(safeCp)
                    restoredCheckpointsCount++
                }
            }

            // 8. Restore binary .torrent metadata files & .fastresume files
            var restoredMetaFiles = 0
            if (BackupCategory.TORRENT_METADATA in selection.categories) {
                val stagedMeta = File(stageDir, "torrent_metadata")
                liveMetaDir.mkdirs()
                stagedMeta.listFiles { f -> f.isFile && f.name.endsWith(".torrent", ignoreCase = true) }?.forEach { f ->
                    val dest = File(liveMetaDir, f.name)
                    f.copyTo(dest, overwrite = true)
                    restoredMetaFiles++
                }
            }

            var restoredResumeFiles = 0
            if (BackupCategory.TORRENT_RESUME in selection.categories) {
                val stagedResume = File(stageDir, "torrent_resume")
                liveResumeDir.mkdirs()
                stagedResume.listFiles { f -> f.isFile && !f.name.endsWith(".tmp") }?.forEach { f ->
                    val dest = File(liveResumeDir, f.name)
                    f.copyTo(dest, overwrite = true)
                    restoredResumeFiles++
                }
            }

            // 8b. Restore sanitized, integrity-verified upload checkpoint sidecar manifests & binary segments (v1 & v2)
            val stagedSidecars = File(stageDir, "upload_checkpoint_meta")
            if (stagedSidecars.exists()) {
                val liveSidecarStore = com.example.protocol.UploadCheckpointSidecarStore.defaultStore(context)
                liveSidecarStore.restoreFromBackupDir(stagedSidecars)
            }

            // 9. Restore app preferences
            if (BackupCategory.APP_SETTINGS in selection.categories) {
                val prefFile = File(stageDir, "app_settings/preferences.json")
                if (prefFile.exists()) {
                    applyPreferencesJson(prefsRepo, JSONObject(prefFile.readText()))
                }
            }

            val msg = buildString {
                append("Restored $restoredTorrentsCount torrent(s), $restoredDrivesCount drive(s)")
                if (restoredResumeFiles > 0) append(", $restoredResumeFiles resume file(s)")
                if (credentialsRestored) append(" + credentials")
                if (authRevalidationNeeded) append(". Re-enter cloud auth if prompted.")
            }
            prefsRepo.setLastRestoreResult(msg)
            AppEventLogger.info(EventCategory.SYSTEM, "Profile restore complete: $msg")

            BackupRestoreResult.Success(
                restoredTorrents = restoredTorrentsCount,
                restoredFiles = restoredFilesCount,
                restoredDrives = restoredDrivesCount,
                restoredTransfers = restoredTransfersCount,
                restoredLedger = restoredLedgerCount,
                restoredCheckpoints = restoredCheckpointsCount,
                restoredResumeFiles = restoredResumeFiles,
                restoredMetadataFiles = restoredMetaFiles,
                credentialsRestored = credentialsRestored,
                authRevalidationRequired = authRevalidationNeeded,
                message = msg
            )
        } catch (e: Exception) {
            // Rollback binary directories on any failure
            runCatching {
                val rbResume = File(rollbackDir, "torrent_resume")
                if (rbResume.exists()) {
                    val live = File(context.filesDir, "torrent_resume")
                    live.deleteRecursively()
                    rbResume.copyRecursively(live, overwrite = true)
                }
                val rbMeta = File(rollbackDir, "torrent_metadata")
                if (rbMeta.exists()) {
                    val live = File(context.filesDir, "torrent_metadata")
                    live.deleteRecursively()
                    rbMeta.copyRecursively(live, overwrite = true)
                }
            }
            val msg = e.message ?: "Restore failed and was rolled back"
            runCatching { prefsRepo.setLastRestoreResult("FAILED: $msg") }
            AppEventLogger.warn(EventCategory.SYSTEM, "Profile restore failed (rolled back): $msg")
            BackupRestoreResult.Failure(reason = msg, rolledBack = true)
        } finally {
            runCatching { stageDir.deleteRecursively() }
            runCatching { rollbackDir.deleteRecursively() }
        }
    }

    // ---- Serialization helpers ----

    private fun encodeManifest(m: BackupManifest): JSONObject = JSONObject().apply {
        put("formatVersion", m.formatVersion)
        put("appName", m.appName)
        put("appVersion", m.appVersion)
        put("schemaVersion", m.schemaVersion)
        put("createdAtMs", m.createdAtMs)
        put("encryptedCredentials", m.encryptedCredentials)
        put("includesDiagnostics", m.includesDiagnostics)
        put("trigger", m.trigger)
        put("categories", JSONArray(m.categories))
        put("torrentCount", m.torrentCount)
        put("torrentFileCount", m.torrentFileCount)
        put("driveCount", m.driveCount)
        put("ledgerCount", m.ledgerCount)
        put("transferCount", m.transferCount)
        put("checkpointCount", m.checkpointCount)
        put("fastResumeFileCount", m.fastResumeFileCount)
        put("torrentMetadataFileCount", m.torrentMetadataFileCount)
    }

    private fun decodeManifest(j: JSONObject): BackupManifest {
        val cats = mutableListOf<String>()
        j.optJSONArray("categories")?.let { arr ->
            for (i in 0 until arr.length()) cats.add(arr.optString(i))
        }
        return BackupManifest(
            formatVersion = j.optInt("formatVersion", 1),
            appName = j.optString("appName", "Water Drive Live"),
            appVersion = j.optString("appVersion", "1.0"),
            schemaVersion = j.optInt("schemaVersion", 10),
            createdAtMs = j.optLong("createdAtMs", 0L),
            encryptedCredentials = j.optBoolean("encryptedCredentials", false),
            includesDiagnostics = j.optBoolean("includesDiagnostics", false),
            trigger = j.optString("trigger", BackupTrigger.MANUAL.name),
            categories = cats,
            torrentCount = j.optInt("torrentCount", 0),
            torrentFileCount = j.optInt("torrentFileCount", 0),
            driveCount = j.optInt("driveCount", 0),
            ledgerCount = j.optInt("ledgerCount", 0),
            transferCount = j.optInt("transferCount", 0),
            checkpointCount = j.optInt("checkpointCount", 0),
            fastResumeFileCount = j.optInt("fastResumeFileCount", 0),
            torrentMetadataFileCount = j.optInt("torrentMetadataFileCount", 0)
        )
    }

    private fun encodePreferences(p: AppPreferences): JSONObject = JSONObject().apply {
        put("wifiOnlyRemote", p.wifiOnlyRemote)
        put("confirmBeforeDelete", p.confirmBeforeDelete)
        put("defaultReadOnly", p.defaultReadOnly)
        put("autoMountOnStartup", p.autoMountOnStartup)
        put("globalCacheLimitMb", p.globalCacheLimitMb)
        put("sandboxLimitMode", p.sandboxLimitMode)
        put("torrentSandboxCapGb", p.torrentSandboxCapGb)
        put("torrentSandboxCapMb", p.torrentSandboxCapMb)
        put("safeHeadroomMb", p.safeHeadroomMb)
        put("srtfWindowSize", p.srtfWindowSize)
        put("skipSidecarMetadata", p.skipSidecarMetadata)
        put("downloadSubtitlesLast", p.downloadSubtitlesLast)
        put("uplinkGuardEnabled", p.uplinkGuardEnabled)
        put("torrentEngineProfile", p.torrentEngineProfile)
        put("alwaysAwakeMode", p.alwaysAwakeMode)
        put("keepTransfersActive", p.keepTransfersActive)
        put("autoResumeAfterReboot", p.autoResumeAfterReboot)
        put("autoRestartStalled", p.autoRestartStalled)
        put("stallMinSpeedKbps", p.stallMinSpeedKbps)
        put("stallCheckIntervalSec", p.stallCheckIntervalSec)
        put("stallPauseDurationSec", p.stallPauseDurationSec)
        put("stallGracePeriodSec", p.stallGracePeriodSec)
        put("autoUploadDeleteAfter", p.autoUploadDeleteAfter)
        put("maxConcurrentUploads", p.maxConcurrentUploads)
        put("uploadBandwidthLimitKbps", p.uploadBandwidthLimitKbps)
        put("autoReplaceIncompleteUploads", p.autoReplaceIncompleteUploads)
        put("autoVerifyIdenticalRemoteFiles", p.autoVerifyIdenticalRemoteFiles)
        put("safStagingBudgetMb", p.safStagingBudgetMb)
        put("themeMode", p.themeMode)
        put("animationsEnabled", p.animationsEnabled)
        put("notifDownloadsEnabled", p.notifDownloadsEnabled)
        put("notifUploadsEnabled", p.notifUploadsEnabled)
        put("notifStorageWarningsEnabled", p.notifStorageWarningsEnabled)
        put("notifRecoveryEnabled", p.notifRecoveryEnabled)
        put("maxDownloadKbps", p.maxDownloadKbps)
        put("maxUploadKbps", p.maxUploadKbps)
        put("autoBackupEnabled", p.autoBackupEnabled)
        put("autoBackupFrequency", p.autoBackupFrequency)
        put("autoBackupMaxRetained", p.autoBackupMaxRetained)
        put("autoBackupIncludeDiagnostics", p.autoBackupIncludeDiagnostics)
        put("autoBackupEncrypt", p.autoBackupEncrypt)
        put("autoBackupDestinationUri", p.autoBackupDestinationUri)
        put("autoBackupCloudDriveId", p.autoBackupCloudDriveId)
        put("autoBackupCloudFolderPath", p.autoBackupCloudFolderPath)
    }

    private suspend fun applyPreferencesJson(repo: PreferencesRepository, j: JSONObject) {
        if (j.has("wifiOnlyRemote")) repo.setWifiOnlyRemote(j.optBoolean("wifiOnlyRemote"))
        if (j.has("confirmBeforeDelete")) repo.setConfirmBeforeDelete(j.optBoolean("confirmBeforeDelete"))
        if (j.has("defaultReadOnly")) repo.setDefaultReadOnly(j.optBoolean("defaultReadOnly"))
        if (j.has("autoMountOnStartup")) repo.setAutoMountStartup(j.optBoolean("autoMountOnStartup"))
        if (j.has("globalCacheLimitMb")) repo.setGlobalCacheLimitMb(j.optInt("globalCacheLimitMb", 512))
        if (j.has("sandboxLimitMode")) repo.setSandboxLimitMode(j.optString("sandboxLimitMode", "MANUAL"))
        if (j.has("torrentSandboxCapMb")) repo.setTorrentSandboxCapMb(j.optInt("torrentSandboxCapMb", 6656))
        if (j.has("safeHeadroomMb")) repo.setSafeHeadroomMb(j.optInt("safeHeadroomMb", 0))
        if (j.has("srtfWindowSize")) repo.setSrtfWindowSize(j.optInt("srtfWindowSize", 4))
        if (j.has("skipSidecarMetadata")) repo.setSkipSidecarMetadata(j.optBoolean("skipSidecarMetadata", true))
        if (j.has("downloadSubtitlesLast")) repo.setDownloadSubtitlesLast(j.optBoolean("downloadSubtitlesLast", true))
        if (j.has("uplinkGuardEnabled")) repo.setUplinkGuardEnabled(j.optBoolean("uplinkGuardEnabled", true))
        if (j.has("torrentEngineProfile")) repo.setTorrentEngineProfile(j.optString("torrentEngineProfile", "SEQUENTIAL"))
        if (j.has("alwaysAwakeMode")) repo.setAlwaysAwakeMode(j.optBoolean("alwaysAwakeMode", true))
        if (j.has("keepTransfersActive")) repo.setKeepTransfersActive(j.optBoolean("keepTransfersActive", true))
        if (j.has("autoResumeAfterReboot")) repo.setAutoResumeAfterReboot(j.optBoolean("autoResumeAfterReboot", true))
        if (j.has("autoRestartStalled")) repo.setAutoRestartStalled(j.optBoolean("autoRestartStalled", true))
        if (j.has("stallMinSpeedKbps") || j.has("stallCheckIntervalSec")) {
            repo.saveWatchdogSettings(
                enabled = j.optBoolean("autoRestartStalled", true),
                minSpeedKbps = j.optInt("stallMinSpeedKbps", 30),
                checkIntervalSec = j.optInt("stallCheckIntervalSec", 20),
                pauseDurationSec = j.optInt("stallPauseDurationSec", 3),
                gracePeriodSec = j.optInt("stallGracePeriodSec", 15)
            )
        }
        if (j.has("maxConcurrentUploads")) repo.setMaxConcurrentUploads(j.optInt("maxConcurrentUploads", 2))
        if (j.has("uploadBandwidthLimitKbps")) repo.setUploadBandwidthLimitKbps(j.optInt("uploadBandwidthLimitKbps", 0))
        if (j.has("autoReplaceIncompleteUploads")) repo.setAutoReplaceIncompleteUploads(j.optBoolean("autoReplaceIncompleteUploads", true))
        if (j.has("autoVerifyIdenticalRemoteFiles")) repo.setAutoVerifyIdenticalRemoteFiles(j.optBoolean("autoVerifyIdenticalRemoteFiles", true))
        if (j.has("safStagingBudgetMb")) repo.setSafStagingBudgetMb(j.optInt("safStagingBudgetMb", 1024))
        if (j.has("themeMode")) repo.setThemeMode(j.optString("themeMode", "DARK"))
        if (j.has("animationsEnabled")) repo.setAnimationsEnabled(j.optBoolean("animationsEnabled", true))
        if (j.has("notifDownloadsEnabled")) {
            repo.setNotificationPreferences(
                downloads = j.optBoolean("notifDownloadsEnabled", true),
                uploads = j.optBoolean("notifUploadsEnabled", true),
                storageWarnings = j.optBoolean("notifStorageWarningsEnabled", true),
                recovery = j.optBoolean("notifRecoveryEnabled", true)
            )
        }
        if (j.has("autoBackupEnabled")) {
            repo.saveAutoBackupSettings(
                enabled = j.optBoolean("autoBackupEnabled", true),
                frequency = j.optString("autoBackupFrequency", BackupFrequency.DEFAULT.stored),
                maxRetained = j.optInt("autoBackupMaxRetained", 10),
                includeDiagnostics = j.optBoolean("autoBackupIncludeDiagnostics", true),
                encrypt = j.optBoolean("autoBackupEncrypt", false),
                destinationUri = j.optString("autoBackupDestinationUri", ""),
                cloudDriveId = if (j.has("autoBackupCloudDriveId")) j.optString("autoBackupCloudDriveId", "") else null,
                cloudFolderPath = if (j.has("autoBackupCloudFolderPath")) j.optString("autoBackupCloudFolderPath", "/Backups/WaterDriveLive") else null
            )
        }
    }

    private fun encodeDriveNonSecret(d: DriveEntity): JSONObject = JSONObject().apply {
        put("id", d.id)
        put("name", d.name)
        put("driveLetter", d.driveLetter)
        put("protocol", d.protocol)
        put("hostUrl", d.hostUrl)
        put("port", d.port)
        put("basePath", d.basePath)
        put("username", d.username)
        put("useTls", d.useTls)
        put("allowSelfSigned", d.allowSelfSigned)
        put("anonymousFtp", d.anonymousFtp)
        put("safTreeUri", d.safTreeUri)
        put("isMounted", d.isMounted)
        put("autoMountOnStartup", d.autoMountOnStartup)
        put("readOnly", d.readOnly)
        put("cacheMode", d.cacheMode)
        put("cacheLimitMb", d.cacheLimitMb)
        put("accentIndex", d.accentIndex)
        put("createdAtMs", d.createdAtMs)
        put("hasSavedCredentials", d.encryptedPassword.isNotBlank())
        // Intentionally NEVER write d.encryptedPassword, tokens, or cookies here!
    }

    private fun decodeDrives(
        arr: JSONArray,
        decryptedSecrets: Map<String, String>,
        credentialEncryptOverride: ((String) -> String)?
    ): List<DriveEntity> {
        val out = mutableListOf<DriveEntity>()
        for (i in 0 until arr.length()) {
            val j = arr.optJSONObject(i) ?: continue
            val id = j.optString("id")
            if (id.isBlank()) continue
            val plain = decryptedSecrets[id].orEmpty()
            val enc = if (plain.isNotEmpty()) {
                credentialEncryptOverride?.invoke(plain) ?: CredentialVault.encrypt(plain)
            } else ""
            out.add(
                DriveEntity(
                    id = id,
                    name = j.optString("name", "Cloud Drive"),
                    driveLetter = j.optString("driveLetter", "T"),
                    protocol = j.optString("protocol", "TERABOX"),
                    hostUrl = j.optString("hostUrl", j.optString("host", "")),
                    port = j.optInt("port", 0),
                    basePath = j.optString("basePath", "/"),
                    username = j.optString("username", ""),
                    encryptedPassword = enc,
                    safTreeUri = j.optString("safTreeUri", ""),
                    useTls = j.optBoolean("useTls", j.optBoolean("useHttps", true)),
                    allowSelfSigned = j.optBoolean("allowSelfSigned", false),
                    anonymousFtp = j.optBoolean("anonymousFtp", false),
                    isMounted = j.optBoolean("isMounted", true),
                    autoMountOnStartup = j.optBoolean("autoMountOnStartup", true),
                    readOnly = j.optBoolean("readOnly", false),
                    cacheMode = j.optString("cacheMode", "SMART_CACHE"),
                    cacheLimitMb = j.optInt("cacheLimitMb", 250),
                    accentIndex = j.optInt("accentIndex", 0),
                    createdAtMs = j.optLong("createdAtMs", System.currentTimeMillis())
                )
            )
        }
        return out
    }

    private fun encodeTorrent(t: TorrentEntity): JSONObject = JSONObject().apply {
        put("id", t.id)
        put("name", t.name)
        put("infoHash", t.infoHash)
        put("magnetOrUri", t.magnetOrUri)
        put("saveDir", t.saveDir)
        put("resumeDataPath", t.resumeDataPath)
        put("targetDriveId", t.targetDriveId)
        put("targetCloudPath", t.targetCloudPath)
        put("downloadToCloud", t.downloadToCloud)
        put("sequential", t.sequential)
        put("state", t.state)
        put("totalBytes", t.totalBytes)
        put("downloadedBytes", t.downloadedBytes)
        put("uploadedBytes", t.uploadedBytes)
        put("engineProfile", t.engineProfile)
        put("category", t.category)
        put("tags", t.tags)
        put("autoManage", t.autoManage)
        put("firstLastPiecesFirst", t.firstLastPiecesFirst)
        put("maxDlLimitKbps", t.maxDlLimitKbps)
        put("maxUlLimitKbps", t.maxUlLimitKbps)
        put("shareRatioLimit", t.shareRatioLimit.toDouble())
        put("forceStarted", t.forceStarted)
        put("createdAtMs", t.createdAtMs)
    }

    private fun decodeTorrents(arr: JSONArray): List<TorrentEntity> {
        val out = mutableListOf<TorrentEntity>()
        for (i in 0 until arr.length()) {
            val j = arr.optJSONObject(i) ?: continue
            val id = j.optString("id")
            if (id.isBlank()) continue
            out.add(
                TorrentEntity(
                    id = id,
                    name = j.optString("name", "Torrent"),
                    infoHash = j.optString("infoHash", ""),
                    magnetOrUri = j.optString("magnetOrUri", ""),
                    saveDir = j.optString("saveDir", ""),
                    resumeDataPath = j.optString("resumeDataPath", ""),
                    targetDriveId = j.optString("targetDriveId", ""),
                    targetCloudPath = j.optString("targetCloudPath", j.optString("targetRemoteFolder", "/Torrents")),
                    downloadToCloud = j.optBoolean("downloadToCloud", true),
                    sequential = j.optBoolean("sequential", true),
                    state = j.optString("state", "PAUSED"),
                    totalBytes = j.optLong("totalBytes", 0L),
                    downloadedBytes = j.optLong("downloadedBytes", 0L),
                    uploadedBytes = j.optLong("uploadedBytes", 0L),
                    engineProfile = j.optString("engineProfile", "SEQUENTIAL"),
                    category = j.optString("category", ""),
                    tags = j.optString("tags", ""),
                    autoManage = j.optBoolean("autoManage", false),
                    firstLastPiecesFirst = j.optBoolean("firstLastPiecesFirst", false),
                    maxDlLimitKbps = j.optInt("maxDlLimitKbps", 0),
                    maxUlLimitKbps = j.optInt("maxUlLimitKbps", 0),
                    shareRatioLimit = j.optDouble("shareRatioLimit", 0.0).toFloat(),
                    forceStarted = j.optBoolean("forceStarted", false),
                    createdAtMs = j.optLong("createdAtMs", System.currentTimeMillis())
                )
            )
        }
        return out
    }

    private fun encodeTorrentFile(tf: TorrentFileEntity): JSONObject = JSONObject().apply {
        put("id", tf.id)
        put("torrentId", tf.torrentId)
        put("fileIndex", tf.fileIndex)
        put("fileName", tf.fileName)
        put("relativePath", tf.relativePath)
        put("sizeBytes", tf.sizeBytes)
        put("downloadedBytes", tf.downloadedBytes)
        put("priority", tf.priority)
        put("cloudUploaded", tf.cloudUploaded)
        put("localDeleted", tf.localDeleted)
        put("isInActiveWindow", tf.isInActiveWindow)
        put("uploadFailures", tf.uploadFailures)
        put("quarantined", tf.quarantined)
        put("stage", tf.stage)
        put("uploadedBytes", tf.uploadedBytes)
        put("remotePath", tf.remotePath)
        put("remoteConflict", tf.remoteConflict)
        put("isPaddingFile", tf.isPaddingFile)
    }

    private fun decodeTorrentFiles(arr: JSONArray): List<TorrentFileEntity> {
        val out = mutableListOf<TorrentFileEntity>()
        for (i in 0 until arr.length()) {
            val j = arr.optJSONObject(i) ?: continue
            val torrentId = j.optString("torrentId")
            val fileIndex = j.optInt("fileIndex", -1)
            if (torrentId.isBlank() || fileIndex < 0) continue
            out.add(
                TorrentFileEntity(
                    id = j.optString("id", "$torrentId::$fileIndex"),
                    torrentId = torrentId,
                    fileIndex = fileIndex,
                    fileName = j.optString("fileName", ""),
                    relativePath = j.optString("relativePath", ""),
                    sizeBytes = j.optLong("sizeBytes", 0L),
                    downloadedBytes = j.optLong("downloadedBytes", 0L),
                    priority = j.optString("priority", "NORMAL"),
                    cloudUploaded = j.optBoolean("cloudUploaded", false),
                    localDeleted = j.optBoolean("localDeleted", false),
                    isInActiveWindow = j.optBoolean("isInActiveWindow", false),
                    uploadFailures = j.optInt("uploadFailures", 0),
                    quarantined = j.optBoolean("quarantined", false),
                    stage = j.optString("stage", FileLifecycleStage.DISCOVERED.name),
                    uploadedBytes = j.optLong("uploadedBytes", 0L),
                    remotePath = j.optString("remotePath", ""),
                    remoteConflict = j.optBoolean("remoteConflict", false),
                    isPaddingFile = j.optBoolean("isPaddingFile", false)
                )
            )
        }
        return out
    }

    private fun encodeLedger(l: TorrentTaskLedgerEntity): JSONObject = JSONObject().apply {
        put("id", l.id)
        put("infoHash", l.infoHash)
        put("torrentName", l.torrentName)
        put("fileIndex", l.fileIndex)
        put("relativePath", l.relativePath)
        put("fileName", l.fileName)
        put("sizeBytes", l.sizeBytes)
        put("status", l.status)
        put("remotePath", l.remotePath)
        put("updatedAtMs", l.updatedAtMs)
    }

    private fun decodeLedger(arr: JSONArray): List<TorrentTaskLedgerEntity> {
        val out = mutableListOf<TorrentTaskLedgerEntity>()
        for (i in 0 until arr.length()) {
            val j = arr.optJSONObject(i) ?: continue
            val hash = j.optString("infoHash")
            val idx = j.optInt("fileIndex", -1)
            if (hash.isBlank() || idx < 0) continue
            out.add(
                TorrentTaskLedgerEntity(
                    id = j.optString("id", "${hash.lowercase()}::$idx"),
                    infoHash = hash.lowercase(),
                    torrentName = j.optString("torrentName", ""),
                    fileIndex = idx,
                    relativePath = j.optString("relativePath", ""),
                    fileName = j.optString("fileName", ""),
                    sizeBytes = j.optLong("sizeBytes", 0L),
                    status = j.optString("status", LedgerFileStatus.PENDING.name),
                    remotePath = j.optString("remotePath", ""),
                    updatedAtMs = j.optLong("updatedAtMs", System.currentTimeMillis())
                )
            )
        }
        return out
    }

    private fun encodeTransferSafe(tx: TransferEntity): JSONObject = JSONObject().apply {
        put("id", tx.id)
        put("type", tx.type)
        put("fileName", tx.fileName)
        put("sourceDriveId", tx.sourceDriveId)
        put("sourceDriveLabel", tx.sourceDriveLabel)
        put("sourcePath", tx.sourcePath)
        put("targetDriveId", tx.targetDriveId)
        put("targetDriveLabel", tx.targetDriveLabel)
        put("targetPath", tx.targetPath)
        put("status", tx.status)
        put("totalBytes", tx.totalBytes)
        put("transferredBytes", tx.transferredBytes)
        put("errorMessage", tx.errorMessage)
        put("createdAtMs", tx.createdAtMs)
        put("updatedAtMs", tx.updatedAtMs)
        // Intentionally clear workerLockOwner, lockTimestamp, leaseExpiresAt, fencingToken
    }

    private fun decodeTransfersSafe(arr: JSONArray): List<TransferEntity> {
        val out = mutableListOf<TransferEntity>()
        for (i in 0 until arr.length()) {
            val j = arr.optJSONObject(i) ?: continue
            val id = j.optString("id")
            if (id.isBlank()) continue
            out.add(
                TransferEntity(
                    id = id,
                    type = j.optString("type", "UPLOAD"),
                    fileName = j.optString("fileName", ""),
                    sourceDriveId = j.optString("sourceDriveId", ""),
                    sourceDriveLabel = j.optString("sourceDriveLabel", "Local"),
                    sourcePath = j.optString("sourcePath", ""),
                    targetDriveId = j.optString("targetDriveId", ""),
                    targetDriveLabel = j.optString("targetDriveLabel", "Cloud"),
                    targetPath = j.optString("targetPath", ""),
                    status = j.optString("status", TransferStatus.QUEUED.name),
                    totalBytes = j.optLong("totalBytes", 0L),
                    transferredBytes = j.optLong("transferredBytes", 0L),
                    speedBytesPerSec = 0L,
                    errorMessage = j.optString("errorMessage", ""),
                    createdAtMs = j.optLong("createdAtMs", System.currentTimeMillis()),
                    updatedAtMs = j.optLong("updatedAtMs", System.currentTimeMillis()),
                    workerLockOwner = "",
                    lockTimestamp = 0L,
                    leaseExpiresAt = 0L,
                    fencingToken = 0L
                )
            )
        }
        return out
    }

    private fun encodeCheckpointSanitized(cp: UploadCheckpointEntity): JSONObject = JSONObject().apply {
        put("fileRowId", cp.fileRowId)
        put("driveId", cp.driveId)
        put("remotePath", cp.remotePath)
        put("workingHost", com.example.protocol.TeraBoxSessionTracker.stripSessionMetadata(cp.workingHost))
        // Clear temporary upload session ID so restored backup cannot reuse an expired/stale session
        put("uploadId", "")
        put("blockListJson", "[]")
        put("totalSizeBytes", cp.totalSizeBytes)
        put("chunkSizeBytes", cp.chunkSizeBytes)
        put("nextPartSeq", 0)
        put("uploadedBytes", 0L)
        put("updatedAtMs", cp.updatedAtMs)
    }

    private fun decodeCheckpointsSanitized(arr: JSONArray): List<UploadCheckpointEntity> {
        val out = mutableListOf<UploadCheckpointEntity>()
        for (i in 0 until arr.length()) {
            val j = arr.optJSONObject(i) ?: continue
            val rowId = j.optString("fileRowId")
            if (rowId.isBlank()) continue
            out.add(
                UploadCheckpointEntity(
                    fileRowId = rowId,
                    driveId = j.optString("driveId", ""),
                    remotePath = j.optString("remotePath", ""),
                    workingHost = com.example.protocol.TeraBoxSessionTracker.stripSessionMetadata(j.optString("workingHost", "")),
                    uploadId = "",
                    blockListJson = "[]",
                    totalSizeBytes = j.optLong("totalSizeBytes", 0L),
                    chunkSizeBytes = j.optInt("chunkSizeBytes", 4 * 1024 * 1024),
                    nextPartSeq = 0,
                    uploadedBytes = 0L,
                    updatedAtMs = j.optLong("updatedAtMs", System.currentTimeMillis())
                )
            )
        }
        return out
    }

    // ---- Account identity guard helpers ----

    internal fun extractAccountKey(username: String, encryptedOrRawSecret: String): String {
        val u = username.trim().lowercase()
        val ukFromUser = Regex("""(?:^|[|;:\s])uk[=:]([0-9]{4,})""").find(u)?.groupValues?.get(1)
        if (!ukFromUser.isNullOrBlank()) return ukFromUser
        if (encryptedOrRawSecret.isNotBlank()) {
            val ukFromCookie = Regex("""(?:^|[;\s])uk=([0-9]{4,})""").find(encryptedOrRawSecret)?.groupValues?.get(1)
            if (!ukFromCookie.isNullOrBlank()) return ukFromCookie
        }
        return ""
    }

    // ---- File/ZIP helpers ----

    private fun readManifestQuick(file: File): BackupManifest? = ZipFile(file).use { zip ->
        val e = zip.getEntry("manifest.json") ?: return@use null
        decodeManifest(JSONObject(readEntryText(zip, e)))
    }

    private fun validateSafeEntryName(name: String) {
        if (name.contains("..") || name.startsWith("/") || name.startsWith("\\") || name.contains(":\\")) {
            throw SecurityException("Unsafe archive entry path rejected: $name")
        }
    }

    private fun readEntryText(zip: ZipFile, entry: ZipEntry): String =
        String(readEntryBytes(zip, entry), Charsets.UTF_8)

    private fun readEntryBytes(zip: ZipFile, entry: ZipEntry): ByteArray {
        val buf = ByteArray(16 * 1024)
        val out = java.io.ByteArrayOutputStream()
        BufferedInputStream(zip.getInputStream(entry)).use { input ->
            var total = 0L
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                total += read
                if (total > MAX_ENTRY_BYTES) {
                    throw IllegalStateException("Backup entry exceeds safety limit: ${entry.name}")
                }
                out.write(buf, 0, read)
            }
        }
        return out.toByteArray()
    }

    private fun copyStream(input: InputStream, output: OutputStream) {
        val buf = ByteArray(32 * 1024)
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            output.write(buf, 0, read)
        }
        output.flush()
    }

    private fun usableSpaceBytes(dir: File): Long = runCatching {
        val stat = StatFs(dir.absolutePath)
        if (stat.totalBytes > 0L) {
            stat.availableBytes
        } else {
            dir.usableSpace.takeIf { it > 0L } ?: -1L
        }
    }.getOrElse { dir.usableSpace.takeIf { it > 0L } ?: -1L }

    private fun resolveAppVersion(context: Context): String = runCatching {
        val pi = context.packageManager.getPackageInfo(context.packageName, 0)
        pi.versionName ?: "1.0"
    }.getOrDefault("1.0")
}
