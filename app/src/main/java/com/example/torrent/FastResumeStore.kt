package com.example.torrent

import android.os.Build
import com.example.diagnostics.AppEventLogger
import com.example.diagnostics.BlackBoxCategory
import com.example.diagnostics.BlackBoxLogger
import com.example.diagnostics.DiagnosticEventNames
import com.example.diagnostics.DiagnosticOutcome
import com.example.diagnostics.DiagnosticSeverity
import com.example.diagnostics.EventCategory
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

enum class FastResumePersistMethod {
    ATOMIC_MOVE,
    RENAME_TO,
    BACKUP_RENAME_SWAP,
    VERIFIED_COPY_FALLBACK,
    FAILED
}

data class FastResumePersistResult(
    val success: Boolean,
    val method: FastResumePersistMethod,
    val targetPath: String,
    val bytesWritten: Int,
    val previousCopyPreserved: Boolean,
    val reason: String
)

/**
 * Serialized, crash-safe persistence layer for libtorrent `.fastresume` files.
 *
 * - Serializes all reads, writes, swaps, and deletes per normalized infoHash via a dedicated [Mutex].
 * - Writes to a `.tmp` file first with `flush()` + `fd.sync()`, then verifies exact length before replacing.
 * - Prefers atomic `Files.move(ATOMIC_MOVE, REPLACE_EXISTING)` on API 26+ (Android 8–11+), falling back
 *   to `renameTo`, backup-then-rename swap, and finally a verified backup + copy fallback.
 * - Never deletes the previous valid `.fastresume` before confirming replacement is complete and valid.
 */
class FastResumeStore(
    private val resumeDir: File,
    private val logger: (isError: Boolean, message: String) -> Unit = { isError, msg ->
        if (isError) AppEventLogger.warn(EventCategory.TORRENT, msg)
        else AppEventLogger.info(EventCategory.TORRENT, msg)
    },
    private val atomicMover: ((source: File, target: File) -> Unit)? = null,
    private val fallbackRenamer: ((source: File, target: File) -> Boolean)? = null,
    private val copyVerifier: ((source: File, target: File, expectedLen: Long) -> Boolean)? = null
) {
    private val mutexes = ConcurrentHashMap<String, Mutex>()

    private fun mutexFor(infoHash: String): Mutex {
        val key = infoHash.trim().lowercase().ifBlank { "_unknown_" }
        return mutexes.getOrPut(key) { Mutex() }
    }

    fun resumeFileFor(torrentId: String, explicitPath: String = ""): File {
        return if (explicitPath.isNotBlank()) File(explicitPath)
        else File(resumeDir, "$torrentId.fastresume")
    }

    suspend fun readExisting(infoHash: String, torrentId: String, explicitPath: String = ""): File? {
        val normHash = infoHash.trim().lowercase()
        return mutexFor(normHash).withLock {
            val f = resumeFileFor(torrentId, explicitPath)
            val tmp = File(f.parentFile ?: resumeDir, "$torrentId.fastresume.tmp")
            val bak = File(f.parentFile ?: resumeDir, "$torrentId.fastresume.bak")
            // Clean up any orphaned partial .tmp left behind by a mid-write process kill
            if (tmp.exists()) {
                safeDelete(tmp)
                BlackBoxLogger.logStructured(
                    eventName = DiagnosticEventNames.FASTRESUME_TEMP_FILE_CLEANED,
                    severity = DiagnosticSeverity.INFO,
                    category = BlackBoxCategory.TORRENT_STATE,
                    component = "FASTRESUME",
                    operation = "read_existing",
                    outcome = DiagnosticOutcome.RECOVERED,
                    torrentIdRaw = normHash,
                    message = "Cleaned orphaned fastresume temp file"
                )
            }
            if (f.exists() && f.isFile && f.length() > 0L) {
                if (bak.exists()) safeDelete(bak)
                return@withLock f
            }
            // Recover from verified .bak if the app crashed mid-swap between out->bak and tmp->out
            if (bak.exists() && bak.isFile && bak.length() > 0L) {
                val renameFn = fallbackRenamer ?: { src, dst -> src.renameTo(dst) }
                val restored = restoreFromBackup(bak, f, bak.length(), renameFn)
                BlackBoxLogger.logStructured(
                    eventName = if (restored) DiagnosticEventNames.FASTRESUME_BACKUP_RESTORED else DiagnosticEventNames.FASTRESUME_LOAD_FAILED,
                    severity = if (restored) DiagnosticSeverity.WARN else DiagnosticSeverity.ERROR,
                    category = BlackBoxCategory.TORRENT_STATE,
                    component = "FASTRESUME",
                    operation = "bak_restore",
                    outcome = if (restored) DiagnosticOutcome.RECOVERED else DiagnosticOutcome.FAILURE,
                    torrentIdRaw = normHash,
                    message = "Fastresume backup restore restored=$restored bytes=${f.length()}",
                    meta = mapOf("bytes" to f.length())
                )
                logger(
                    !restored,
                    "[FASTRESUME_SYNC] hash=$normHash torrentId=$torrentId recovery=BAK_RESTORE restored=$restored bytes=${f.length()}"
                )
                if (restored) {
                    safeDelete(bak)
                    return@withLock f
                }
            }
            null
        }
    }

    suspend fun deleteForTorrent(infoHash: String, torrentId: String) {
        mutexFor(infoHash).withLock {
            runCatching { File(resumeDir, "$torrentId.fastresume").delete() }
            runCatching { File(resumeDir, "$torrentId.fastresume.tmp").delete() }
            runCatching { File(resumeDir, "$torrentId.fastresume.bak").delete() }
        }
    }

    fun clearMutex(infoHash: String) {
        val key = infoHash.trim().lowercase()
        if (key.isNotBlank()) mutexes.remove(key)
    }

    suspend fun persist(
        infoHash: String,
        torrentId: String,
        torrentName: String,
        bytes: ByteArray
    ): FastResumePersistResult {
        if (bytes.isEmpty()) {
            return FastResumePersistResult(
                success = false,
                method = FastResumePersistMethod.FAILED,
                targetPath = File(resumeDir, "$torrentId.fastresume").absolutePath,
                bytesWritten = 0,
                previousCopyPreserved = true,
                reason = "empty resume payload"
            )
        }
        val normHash = infoHash.trim().lowercase()
        return mutexFor(normHash).withLock {
            val out = File(resumeDir, "$torrentId.fastresume")
            val tmp = File(resumeDir, "$torrentId.fastresume.tmp")
            val bak = File(resumeDir, "$torrentId.fastresume.bak")
            val expectedLen = bytes.size.toLong()
            val hadPreviousValid = out.exists() && out.isFile && out.length() > 0L
            val previousLen = if (hadPreviousValid) out.length() else 0L
            val failureReasons = mutableListOf<String>()

            try {
                if (!resumeDir.exists() && !resumeDir.mkdirs()) {
                    val reason = "failed to create resumeDir=${resumeDir.absolutePath} (canWrite=${resumeDir.parentFile?.canWrite()})"
                    logger(true, "[FASTRESUME_SYNC] hash=$normHash torrent=$torrentName result=FAILED reason=$reason")
                    return@withLock FastResumePersistResult(false, FastResumePersistMethod.FAILED, out.absolutePath, 0, hadPreviousValid, reason)
                }

                // Step 1: Write completely to .tmp with flush() + fd.sync()
                FileOutputStream(tmp, false).use { fos ->
                    fos.write(bytes)
                    fos.flush()
                    runCatching { fos.fd.sync() }
                }

                // Step 2: Validate .tmp completeness before touching existing .fastresume
                if (!tmp.exists() || !tmp.isFile || tmp.length() != expectedLen) {
                    val reason = "tmp validation failed exists=${tmp.exists()} tmpLen=${tmp.length()} expected=$expectedLen"
                    safeDelete(tmp)
                    logger(true, "[FASTRESUME_SYNC] hash=$normHash torrent=$torrentName result=FAILED prevPreserved=$hadPreviousValid reason=$reason")
                    return@withLock FastResumePersistResult(false, FastResumePersistMethod.FAILED, out.absolutePath, 0, hadPreviousValid, reason)
                }

                // Step 3: Attempt atomic move (API 26+ or injected test hook)
                val atomicOk = try {
                    when {
                        atomicMover != null -> {
                            atomicMover.invoke(tmp, out)
                            validateFile(out, expectedLen)
                        }
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> {
                            Files.move(
                                tmp.toPath(),
                                out.toPath(),
                                StandardCopyOption.ATOMIC_MOVE,
                                StandardCopyOption.REPLACE_EXISTING
                            )
                            validateFile(out, expectedLen)
                        }
                        else -> false
                    }
                } catch (e: AtomicMoveNotSupportedException) {
                    failureReasons.add("atomic_move_unsupported: ${e.message ?: "fs unsupported"}")
                    false
                } catch (e: Exception) {
                    failureReasons.add("atomic_move_failed: ${e::class.java.simpleName}: ${e.message}")
                    false
                }

                if (atomicOk) {
                    safeDelete(bak)
                    safeDelete(tmp)
                    BlackBoxLogger.logStructured(
                        eventName = DiagnosticEventNames.FASTRESUME_SAVE_COMPLETED,
                        severity = DiagnosticSeverity.DEBUG,
                        category = BlackBoxCategory.TORRENT_STATE,
                        component = "FASTRESUME",
                        operation = "persist",
                        outcome = DiagnosticOutcome.SUCCESS,
                        reasonCode = "atomic_move",
                        torrentIdRaw = normHash,
                        message = "Saved fastresume bytes=${bytes.size} method=ATOMIC_MOVE",
                        meta = mapOf("bytes" to bytes.size, "method" to "ATOMIC_MOVE")
                    )
                    return@withLock FastResumePersistResult(
                        success = true,
                        method = FastResumePersistMethod.ATOMIC_MOVE,
                        targetPath = out.absolutePath,
                        bytesWritten = bytes.size,
                        previousCopyPreserved = false,
                        reason = "ok"
                    )
                }

                // Step 4: Fallback to renameTo (works on same-mount POSIX filesystems when ATOMIC_MOVE isn't supported)
                val renameFn = fallbackRenamer ?: { src, dst -> src.renameTo(dst) }
                if (tmp.exists() && runCatching { renameFn(tmp, out) }.getOrDefault(false) && validateFile(out, expectedLen)) {
                    safeDelete(bak)
                    safeDelete(tmp)
                    return@withLock FastResumePersistResult(
                        success = true,
                        method = FastResumePersistMethod.RENAME_TO,
                        targetPath = out.absolutePath,
                        bytesWritten = bytes.size,
                        previousCopyPreserved = false,
                        reason = if (failureReasons.isEmpty()) "ok" else failureReasons.joinToString("; ")
                    )
                } else {
                    failureReasons.add("rename_to_failed(tmpExists=${tmp.exists()},outExists=${out.exists()},dirWritable=${resumeDir.canWrite()})")
                }

                // Step 5: Backup-then-rename swap (never delete previous valid file without verified backup)
                var backedUp = false
                if (hadPreviousValid) {
                    safeDelete(bak)
                    backedUp = copyFileVerified(out, bak, previousLen)
                    if (!backedUp) {
                        failureReasons.add("backup_copy_failed(prevLen=$previousLen,bakLen=${bak.length()})")
                    }
                }

                if (tmp.exists() && (!hadPreviousValid || backedUp)) {
                    val movedOutToBak = if (hadPreviousValid) {
                        val bakRenameOk = runCatching { renameFn(out, bak) }.getOrDefault(false) && validateFile(bak, previousLen)
                        if (!bakRenameOk) {
                            failureReasons.add("swap_out_to_bak_rename_failed")
                            // Recreate verified backup copy before attempting swap only if out still valid
                            if (validateFile(out, previousLen) && !validateFile(bak, previousLen)) {
                                copyFileVerified(out, bak, previousLen)
                            }
                        }
                        bakRenameOk
                    } else true

                    if (movedOutToBak && runCatching { renameFn(tmp, out) }.getOrDefault(false) && validateFile(out, expectedLen)) {
                        safeDelete(bak)
                        safeDelete(tmp)
                        logger(
                            false,
                            "[FASTRESUME_SYNC] hash=$normHash torrent=$torrentName method=BACKUP_RENAME_SWAP bytes=$expectedLen prevErr=${failureReasons.joinToString("; ")}"
                        )
                        return@withLock FastResumePersistResult(
                            success = true,
                            method = FastResumePersistMethod.BACKUP_RENAME_SWAP,
                            targetPath = out.absolutePath,
                            bytesWritten = bytes.size,
                            previousCopyPreserved = false,
                            reason = failureReasons.joinToString("; ")
                        )
                    } else if (hadPreviousValid && !validateFile(out, previousLen) && validateFile(bak, previousLen)) {
                        // Restore previous valid file immediately!
                        restoreFromBackup(bak, out, previousLen, renameFn)
                    }
                }

                // Step 6: Safe verified copy fallback (for Android storage/locking quirks where renameTo fails)
                if (tmp.exists() && (!hadPreviousValid || validateFile(bak, previousLen))) {
                    val copyFn = copyVerifier ?: { src, dst, len -> copyFileVerified(src, dst, len) }
                    val copyOk = runCatching { copyFn(tmp, out, expectedLen) }.getOrDefault(false) && validateFile(out, expectedLen)
                    if (copyOk) {
                        safeDelete(bak)
                        safeDelete(tmp)
                        logger(
                            false,
                            "[FASTRESUME_SYNC] hash=$normHash torrent=$torrentName method=VERIFIED_COPY_FALLBACK bytes=$expectedLen priorIssues=${failureReasons.joinToString("; ")}"
                        )
                        return@withLock FastResumePersistResult(
                            success = true,
                            method = FastResumePersistMethod.VERIFIED_COPY_FALLBACK,
                            targetPath = out.absolutePath,
                            bytesWritten = bytes.size,
                            previousCopyPreserved = false,
                            reason = failureReasons.joinToString("; ")
                        )
                    } else {
                        failureReasons.add("verified_copy_fallback_failed")
                        if (hadPreviousValid && !validateFile(out, previousLen) && validateFile(bak, previousLen)) {
                            val restored = restoreFromBackup(bak, out, previousLen, renameFn)
                            failureReasons.add("restored_previous_backup=$restored")
                        }
                    }
                }

                val previousIntact = !hadPreviousValid || validateFile(out, previousLen)
                safeDelete(tmp)
                if (previousIntact) safeDelete(bak)
                val fullReason = failureReasons.joinToString("; ").ifBlank { "unknown swap failure" }
                BlackBoxLogger.logStructured(
                    eventName = DiagnosticEventNames.FASTRESUME_SAVE_FAILED,
                    severity = DiagnosticSeverity.ERROR,
                    category = BlackBoxCategory.TORRENT_STATE,
                    component = "FASTRESUME",
                    operation = "persist",
                    outcome = DiagnosticOutcome.FAILURE,
                    reasonCode = "swap_failed",
                    torrentIdRaw = normHash,
                    message = "Fastresume persist failed prevPreserved=$previousIntact",
                    meta = mapOf("bytes" to expectedLen, "prev_preserved" to previousIntact)
                )
                logger(
                    true,
                    "[FASTRESUME_SYNC] hash=$normHash torrent=$torrentName result=FAILED bytes=$expectedLen prevLen=$previousLen prevPreserved=$previousIntact reason=$fullReason"
                )
                return@withLock FastResumePersistResult(
                    success = false,
                    method = FastResumePersistMethod.FAILED,
                    targetPath = out.absolutePath,
                    bytesWritten = 0,
                    previousCopyPreserved = previousIntact,
                    reason = fullReason
                )
            } catch (e: IOException) {
                val renameFn = fallbackRenamer ?: { src, dst -> src.renameTo(dst) }
                var restoredBak: Boolean? = null
                if (hadPreviousValid && !validateFile(out, previousLen) && validateFile(bak, previousLen)) {
                    restoredBak = restoreFromBackup(bak, out, previousLen, renameFn)
                }
                val previousIntact = !hadPreviousValid || validateFile(out, previousLen)
                safeDelete(tmp)
                if (previousIntact) safeDelete(bak)
                val reason = "${e::class.java.simpleName}: ${e.message ?: "io error"}" +
                    (restoredBak?.let { " restoredBackup=$it" } ?: "")
                logger(
                    true,
                    "[FASTRESUME_SYNC] hash=$normHash torrent=$torrentName result=FAILED bytes=$expectedLen prevPreserved=$previousIntact reason=$reason"
                )
                return@withLock FastResumePersistResult(
                    success = false,
                    method = FastResumePersistMethod.FAILED,
                    targetPath = out.absolutePath,
                    bytesWritten = 0,
                    previousCopyPreserved = previousIntact,
                    reason = reason
                )
            } catch (e: Exception) {
                val renameFn = fallbackRenamer ?: { src, dst -> src.renameTo(dst) }
                var restoredBak: Boolean? = null
                if (hadPreviousValid && !validateFile(out, previousLen) && validateFile(bak, previousLen)) {
                    restoredBak = restoreFromBackup(bak, out, previousLen, renameFn)
                }
                val previousIntact = !hadPreviousValid || validateFile(out, previousLen)
                safeDelete(tmp)
                if (previousIntact) safeDelete(bak)
                val reason = "${e::class.java.simpleName}: ${e.message ?: "unexpected error"}" +
                    (restoredBak?.let { " restoredBackup=$it" } ?: "")
                logger(
                    true,
                    "[FASTRESUME_SYNC] hash=$normHash torrent=$torrentName result=FAILED bytes=$expectedLen prevPreserved=$previousIntact reason=$reason"
                )
                return@withLock FastResumePersistResult(
                    success = false,
                    method = FastResumePersistMethod.FAILED,
                    targetPath = out.absolutePath,
                    bytesWritten = 0,
                    previousCopyPreserved = previousIntact,
                    reason = reason
                )
            }
        }
    }

    private fun restoreFromBackup(
        bak: File,
        out: File,
        expectedLen: Long,
        renameFn: (File, File) -> Boolean
    ): Boolean {
        if (runCatching { renameFn(bak, out) }.getOrDefault(false) && validateFile(out, expectedLen)) {
            return true
        }
        return copyFileVerified(bak, out, expectedLen)
    }

    private fun validateFile(file: File, expectedLen: Long): Boolean {
        return file.exists() && file.isFile && file.length() == expectedLen
    }

    private fun copyFileVerified(source: File, target: File, expectedLen: Long): Boolean {
        return runCatching {
            val buf = ByteArray(16 * 1024)
            var total = 0L
            FileInputStream(source).use { fis ->
                FileOutputStream(target, false).use { fos ->
                    while (true) {
                        val read = fis.read(buf)
                        if (read <= 0) break
                        fos.write(buf, 0, read)
                        total += read
                    }
                    fos.flush()
                    runCatching { fos.fd.sync() }
                }
            }
            total == expectedLen && validateFile(target, expectedLen)
        }.getOrDefault(false)
    }

    private fun safeDelete(file: File) {
        runCatching { if (file.exists()) file.delete() }
    }
}
