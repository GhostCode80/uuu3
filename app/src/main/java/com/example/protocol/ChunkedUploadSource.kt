package com.example.protocol

import android.content.ContentResolver
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.provider.DocumentsContract
import android.system.ErrnoException
import android.system.OsConstants
import com.example.diagnostics.BlackBoxCategory
import com.example.diagnostics.BlackBoxLevel
import com.example.diagnostics.BlackBoxLogger
import org.json.JSONArray
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Thrown when a SAF source document changes (size, lastModified, identity fingerprint, or
 * per-chunk SHA-256 content hash) between an interrupted upload checkpoint and a subsequent
 * resume or commit attempt. Forces checkpoint invalidation and a clean restart instead of
 * mixing chunks from two file versions.
 */
class SourceDocumentModifiedException(message: String) : IllegalStateException(message)

/**
 * Thrown when forward skipping or durable staging for a non-seekable SAF source stops early
 * due to WorkManager cancellation or cooperative execution budget exhaustion.
 */
class SourceSkipAbortedException(
    message: String,
    val offsetReachedBytes: Long = -1L,
    val rereadBytes: Long = -1L,
    val elapsedMs: Long = -1L,
    val duringStaging: Boolean = false
) : IllegalStateException(message)

/**
 * Quantitative reread/staging telemetry for non-seekable SAF uploads.
 * Keeps source rereading, staging bytes, network-upload bytes, and remote acknowledged bytes
 * strictly separate.
 */
data class SafRereadStats(
    val rereadBytesTotal: Long = 0L,
    val rereadOperations: Int = 0,
    val stagingBytesWritten: Long = 0L,
    val stagedToDisk: Boolean = false,
    val stagedFilePath: String = "",
    val stagingFallbackReason: String = ""
)

/**
 * Outcome of attempting durable persistent staging for a non-seekable SAF source.
 */
sealed class NonSeekableStagingResult {
    data class Staged(
        val stagedFile: File,
        val blockListJson: String,
        val totalChunks: Int,
        val chunkSha256ByIndex: Map<Int, String>,
        val stagingBytesWritten: Long = stagedFile.length()
    ) : NonSeekableStagingResult()

    data class Skipped(val reason: String) : NonSeekableStagingResult()
}

/**
 * Durable persistent stager used ONLY for non-seekable SAF providers when BOTH:
 * 1. Persistent app storage (`filesDir`, NEVER `cacheDir`) has enough free capacity
 *    (`fileSize + reserveBytes`), AND
 * 2. Adding this file stays within the configured global staging budget
 *    (`maxTotalStagingBytes`, default 1 GiB — strictly independent of the 2 GiB Torrent Sandbox).
 *
 * Streams the remote SAF document once using a 64 KB buffer while computing both the TeraBox MD5
 * `block_list` and every 4 MB chunk's SHA-256 fingerprint in the exact same pass. Subsequent
 * WorkManager executions then resume via O(1) `RandomAccessFile.seek()` with 0 reread bytes.
 */
class NonSeekableSafStager(
    val stagingDir: File,
    private val reserveBytes: Long = MIN_STAGING_FREE_RESERVE_BYTES,
    @Volatile var maxTotalStagingBytes: Long = DEFAULT_MAX_TOTAL_STAGING_BYTES,
    private val availableSpaceProvider: (File) -> Long = { dir -> dir.usableSpace }
) {
    init {
        val lowerPath = stagingDir.absolutePath.lowercase()
        require(!lowerPath.contains("/cache/") && !lowerPath.endsWith("/cache")) {
            "Non-seekable SAF staging MUST live in persistent storage, never cacheDir: ${stagingDir.absolutePath}"
        }
        require(maxTotalStagingBytes > 0L) { "maxTotalStagingBytes must be > 0" }
        stagingDir.mkdirs()
    }

    private val budgetLock = Any()
    private val reservedBytesByKey = linkedMapOf<String, Long>()
    private val activeStageHashes: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private var peakReservedBytesInternal: Long = 0L

    fun stageFileFor(key: String): File = File(stagingDir, "${safeHashKey(key)}.stage")

    fun partFileFor(key: String): File = File(stagingDir, "${safeHashKey(key)}.stage.part")

    private fun safeHashKey(key: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(key.toByteArray(Charsets.UTF_8))
            .take(16)
            .joinToString("") { "%02x".format(it) }
    }

    fun registerActiveStage(key: String) {
        activeStageHashes.add(safeHashKey(key))
    }

    fun unregisterActiveStage(key: String) {
        activeStageHashes.remove(safeHashKey(key))
    }

    /**
     * Returns the finalized `.stage` file ONLY if it exists, is not a `.stage.part`, and matches
     * [expectedSize] exactly. Never returns an interrupted partial stage.
     */
    fun resolveCompletedStage(key: String, expectedSize: Long): File? {
        if (expectedSize <= 0L) return null
        val target = stageFileFor(key)
        return if (target.exists() && target.isFile && target.length() == expectedSize) target else null
    }

    fun currentStagingUsageBytes(): Long {
        val files = stagingDir.listFiles { f ->
            f.isFile && (f.name.endsWith(".stage") || f.name.endsWith(".stage.part"))
        } ?: return 0L
        return files.sumOf { it.length().coerceAtLeast(0L) }
    }

    private fun onDiskBytesForHash(keyHash: String): Long {
        val stage = File(stagingDir, "$keyHash.stage")
        val part = File(stagingDir, "$keyHash.stage.part")
        return (if (stage.isFile) stage.length().coerceAtLeast(0L) else 0L) +
            (if (part.isFile) part.length().coerceAtLeast(0L) else 0L)
    }

    /**
     * Unwritten portion of active reservations (prevents double-counting bytes already flushed
     * to `.stage.part` or finalized `.stage` files while still reserving full remaining capacity).
     */
    private fun outstandingReservedOtherBytesLocked(excludeKeyHash: String): Long =
        reservedBytesByKey.entries
            .filter { it.key != excludeKeyHash }
            .sumOf { (hash, reserved) -> (reserved - onDiskBytesForHash(hash)).coerceAtLeast(0L) }

    private data class StagingUsageSnapshot(
        val diskTotalBytes: Long,
        val unwrittenOtherReservedBytes: Long,
        val committedTotalBytes: Long
    )

    /**
     * Single-pass snapshot of on-disk staging files and active reservations while holding
     * [budgetLock]. Uses max(reserved, onDisk) for every other reserved key so concurrent
     * writes or `.stage.part` -> `.stage` renames can never fall between two separate stat calls
     * and allow more uploads than [maxTotalStagingBytes].
     */
    private fun snapshotUsageAndReservedLocked(excludeKeyHash: String): StagingUsageSnapshot {
        val files = stagingDir.listFiles { f ->
            f.isFile && (f.name.endsWith(".stage") || f.name.endsWith(".stage.part"))
        } ?: emptyArray()
        var diskTotal = 0L
        var nonReservedDisk = 0L
        val reservedOnDisk = hashMapOf<String, Long>()
        for (f in files) {
            val len = f.length().coerceAtLeast(0L)
            diskTotal += len
            val name = f.name
            val hash = when {
                name.endsWith(".stage.part") -> name.removeSuffix(".stage.part")
                name.endsWith(".stage") -> name.removeSuffix(".stage")
                else -> ""
            }
            if (hash.isNotEmpty() && hash in reservedBytesByKey) {
                reservedOnDisk[hash] = (reservedOnDisk[hash] ?: 0L) + len
            } else {
                nonReservedDisk += len
            }
        }
        var unwrittenOther = 0L
        var worstCaseReservedOther = 0L
        for ((hash, reserved) in reservedBytesByKey) {
            if (hash == excludeKeyHash) continue
            val onDisk = reservedOnDisk[hash] ?: 0L
            unwrittenOther += (reserved - onDisk).coerceAtLeast(0L)
            worstCaseReservedOther += maxOf(reserved, onDisk)
        }
        val selfOnDisk = reservedOnDisk[excludeKeyHash] ?: 0L
        return StagingUsageSnapshot(
            diskTotalBytes = diskTotal,
            unwrittenOtherReservedBytes = unwrittenOther,
            committedTotalBytes = nonReservedDisk + worstCaseReservedOther + selfOnDisk
        )
    }

    fun updateMaxTotalStagingBytes(budgetBytes: Long) {
        synchronized(budgetLock) {
            maxTotalStagingBytes = budgetBytes.coerceIn(
                DEFAULT_MAX_TOTAL_STAGING_BYTES,
                MAX_CONFIGURABLE_STAGING_BYTES
            )
        }
    }

    /**
     * Preflights a SAF source's random-access capability and staging storage/budget capacity
     * BEFORE creating a remote upload session or starting sequential rereading.
     *
     * Never uses `cacheDir`, never deletes active staging files, and preserves the safety reserve.
     */
    fun preflightCheck(
        key: String,
        source: SafChunkedUploadSource,
        chunkSizeBytes: Int
    ): StagingPreflightResult {
        val expectedBytes = source.sizeBytes
        if (expectedBytes < 0L) {
            return StagingPreflightResult.SourceAccessUnavailable(
                "Source file size unavailable for ${source.displayName}"
            )
        }
        val completed = resolveCompletedStage(key, expectedBytes)
        if (completed != null) {
            return StagingPreflightResult.ExistingStageReady(completed)
        }
        val seekable = try {
            source.probeRandomAccess()
        } catch (e: SecurityException) {
            return StagingPreflightResult.SourceAccessUnavailable(
                e.message ?: "SAF permission revoked for ${source.displayName}"
            )
        } catch (e: IOException) {
            return StagingPreflightResult.SourceAccessUnavailable(
                e.message ?: "SAF source temporarily unavailable for ${source.displayName}"
            )
        }
        if (seekable || expectedBytes <= chunkSizeBytes.toLong()) {
            return StagingPreflightResult.SeekableNoStagingNeeded
        }
        val keyHash = safeHashKey(key)
        val result = synchronized(budgetLock) {
            val snap = snapshotUsageAndReservedLocked(keyHash)
            val usedBytes = snap.diskTotalBytes
            val otherReserved = snap.unwrittenOtherReservedBytes
            val freeBytes = availableSpaceProvider(stagingDir)
            val effectiveFree = (freeBytes - otherReserved).coerceAtLeast(0L)
            val projectedTotal = snap.committedTotalBytes + expectedBytes
            val requiredFree = expectedBytes + reserveBytes
            when {
                projectedTotal > maxTotalStagingBytes -> StagingPreflightResult.InsufficientStagingCapacity(
                    requiredBytes = expectedBytes,
                    availableFreeBytes = effectiveFree,
                    budgetBytes = maxTotalStagingBytes,
                    usedBytes = usedBytes,
                    reservedBytes = otherReserved,
                    reason = "Staging storage budget exceeded (need=${SkipProgressGuard.formatStorageMb(expectedBytes)}, budget=${SkipProgressGuard.formatStorageMb(maxTotalStagingBytes)}, used=${SkipProgressGuard.formatStorageMb(usedBytes)}, reserved=${SkipProgressGuard.formatStorageMb(otherReserved)})"
                )
                effectiveFree < requiredFree -> StagingPreflightResult.InsufficientStagingCapacity(
                    requiredBytes = requiredFree,
                    availableFreeBytes = effectiveFree,
                    budgetBytes = maxTotalStagingBytes,
                    usedBytes = usedBytes,
                    reservedBytes = otherReserved,
                    reason = "Insufficient persistent storage for staging (need=${SkipProgressGuard.formatStorageMb(requiredFree)}, free=${SkipProgressGuard.formatStorageMb(effectiveFree)} including 32 MiB reserve)"
                )
                else -> StagingPreflightResult.StagingCanProceed(
                    requiredBytes = expectedBytes,
                    availableFreeBytes = effectiveFree,
                    budgetBytes = maxTotalStagingBytes,
                    usedBytes = usedBytes,
                    reservedBytes = otherReserved
                )
            }
        }
        when (result) {
            is StagingPreflightResult.InsufficientStagingCapacity -> BlackBoxLogger.logStructured(
                eventName = com.example.diagnostics.DiagnosticEventNames.SAF_STAGING_PREFLIGHT_BLOCKED,
                severity = com.example.diagnostics.DiagnosticSeverity.WARN,
                category = BlackBoxCategory.FILE_OP,
                component = "SAF_STAGING",
                message = "SAF_PREFLIGHT_DENIED: ${result.reason}",
                operation = "preflight",
                outcome = com.example.diagnostics.DiagnosticOutcome.BLOCKED,
                reasonCode = "insufficient_staging_capacity",
                transferIdRaw = keyHash,
                meta = mapOf(
                    "required_bytes" to result.requiredBytes,
                    "free_bytes" to result.availableFreeBytes,
                    "budget_bytes" to result.budgetBytes,
                    "used_bytes" to result.usedBytes,
                    "reserved_bytes" to result.reservedBytes
                )
            )
            is StagingPreflightResult.StagingCanProceed -> BlackBoxLogger.logStructured(
                eventName = com.example.diagnostics.DiagnosticEventNames.SAF_STAGING_PREFLIGHT_PASSED,
                severity = com.example.diagnostics.DiagnosticSeverity.INFO,
                category = BlackBoxCategory.FILE_OP,
                component = "SAF_STAGING",
                message = "SAF staging preflight passed (${com.example.diagnostics.DiagnosticCorrelation.fileSizeBucket(result.requiredBytes)})",
                operation = "preflight",
                outcome = com.example.diagnostics.DiagnosticOutcome.SUCCESS,
                reasonCode = "capacity_available",
                transferIdRaw = keyHash,
                meta = mapOf(
                    "size_bucket" to com.example.diagnostics.DiagnosticCorrelation.fileSizeBucket(result.requiredBytes),
                    "required_bytes" to result.requiredBytes,
                    "free_bytes" to result.availableFreeBytes,
                    "budget_bytes" to result.budgetBytes
                )
            )
            else -> Unit
        }
        return result
    }

    fun currentReservedBytes(): Long = synchronized(budgetLock) {
        reservedBytesByKey.values.sum()
    }

    fun peakReservedBytes(): Long = synchronized(budgetLock) {
        peakReservedBytesInternal
    }

    fun currentOutstandingReservedBytes(): Long = synchronized(budgetLock) {
        outstandingReservedOtherBytesLocked("")
    }

    fun capacitySnapshot(): StagingCapacitySnapshot = synchronized(budgetLock) {
        val snap = snapshotUsageAndReservedLocked("")
        val usedBytes = snap.diskTotalBytes
        val reservedTotal = reservedBytesByKey.values.sum()
        val unwrittenReserved = snap.unwrittenOtherReservedBytes
        val freeBytes = runCatching { availableSpaceProvider(stagingDir) }.getOrDefault(0L)
        StagingCapacitySnapshot(
            usageBytes = usedBytes,
            reservedBytes = reservedTotal,
            unwrittenReservedBytes = unwrittenReserved,
            peakReservedBytes = peakReservedBytesInternal,
            budgetBytes = maxTotalStagingBytes,
            availableFreeBytes = freeBytes,
            reserveBytes = reserveBytes,
            activeStageCount = activeStageHashes.size
        )
    }

    private fun tryReserveSpace(keyHash: String, expectedBytes: Long): String? = synchronized(budgetLock) {
        val snap = snapshotUsageAndReservedLocked(keyHash)
        val existingDiskUsage = snap.diskTotalBytes
        val otherReserved = snap.unwrittenOtherReservedBytes
        val projectedTotal = snap.committedTotalBytes + expectedBytes
        if (projectedTotal > maxTotalStagingBytes) {
            return "Staging storage budget exceeded (used=${existingDiskUsage / (1024L * 1024L)}MB reserved=${otherReserved / (1024L * 1024L)}MB need=${expectedBytes / (1024L * 1024L)}MB budget=${maxTotalStagingBytes / (1024L * 1024L)}MB)"
        }
        val freeBytes = availableSpaceProvider(stagingDir)
        val effectiveFree = (freeBytes - otherReserved).coerceAtLeast(0L)
        val requiredFree = expectedBytes + reserveBytes
        if (effectiveFree < requiredFree) {
            return "Insufficient persistent storage for staging (free=${effectiveFree / (1024L * 1024L)}MB need=${requiredFree / (1024L * 1024L)}MB)"
        }
        reservedBytesByKey[keyHash] = expectedBytes
        activeStageHashes.add(keyHash)
        if (projectedTotal > peakReservedBytesInternal) {
            peakReservedBytesInternal = projectedTotal
        }
        null
    }

    private fun releaseReservation(keyHash: String, keepActive: Boolean) = synchronized(budgetLock) {
        reservedBytesByKey.remove(keyHash)
        if (!keepActive) activeStageHashes.remove(keyHash)
    }

    private fun fsyncParentDirQuietly() {
        runCatching {
            FileChannel.open(stagingDir.toPath(), StandardOpenOption.READ).use { ch ->
                ch.force(true)
            }
        }
    }

    fun stageIfCapacityAvailable(
        key: String,
        source: ChunkedUploadSource,
        chunkSize: Int,
        bufferSizeBytes: Int = FileChunkedUploadSource.DEFAULT_BUFFER_SIZE_BYTES,
        shouldAbort: (() -> Boolean)? = null
    ): NonSeekableStagingResult {
        stagingDir.mkdirs()
        val expectedBytes = source.sizeBytes
        if (expectedBytes <= 0L) {
            return NonSeekableStagingResult.Skipped("Unknown or zero source size")
        }
        val keyHash = safeHashKey(key)
        val denyReason = tryReserveSpace(keyHash, expectedBytes)
        if (denyReason != null) {
            return NonSeekableStagingResult.Skipped(denyReason)
        }

        val target = stageFileFor(key)
        val part = partFileFor(key)
        val blockMd5s = mutableListOf<String>()
        val chunkSha256s = linkedMapOf<Int, String>()
        var stagedSuccessfully = false

        return try {
            val buf = ByteArray(bufferSizeBytes)
            val md5 = MessageDigest.getInstance("MD5")
            val sha256 = MessageDigest.getInstance("SHA-256")
            var chunkIndex = 0
            var chunkBytes = 0
            var totalWritten = 0L
            val stageStartMs = System.currentTimeMillis()

            FileOutputStream(part).use { out ->
                source.openSliceReader(0L, expectedBytes).use { reader ->
                    while (true) {
                        if (shouldAbort?.invoke() == true) {
                            val elapsed = (System.currentTimeMillis() - stageStartMs).coerceAtLeast(0L)
                            throw SourceSkipAbortedException(
                                message = "Staging aborted at $totalWritten/$expectedBytes bytes due to cancellation or execution budget",
                                offsetReachedBytes = totalWritten,
                                rereadBytes = totalWritten,
                                elapsedMs = elapsed,
                                duringStaging = true
                            )
                        }
                        val read = reader.read(buf, 0, buf.size)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                        totalWritten += read

                        var off = 0
                        while (off < read) {
                            val remainInChunk = chunkSize - chunkBytes
                            val take = minOf(remainInChunk, read - off)
                            md5.update(buf, off, take)
                            sha256.update(buf, off, take)
                            chunkBytes += take
                            off += take
                            if (chunkBytes == chunkSize) {
                                blockMd5s.add(md5.digest().joinToString("") { "%02x".format(it) })
                                chunkSha256s[chunkIndex] = sha256.digest().joinToString("") { "%02x".format(it) }
                                md5.reset()
                                sha256.reset()
                                chunkBytes = 0
                                chunkIndex++
                            }
                        }
                    }
                }
                if (chunkBytes > 0) {
                    blockMd5s.add(md5.digest().joinToString("") { "%02x".format(it) })
                    chunkSha256s[chunkIndex] = sha256.digest().joinToString("") { "%02x".format(it) }
                }
                out.flush()
                runCatching { out.fd.sync() }
            }

            if (totalWritten != expectedBytes) {
                runCatching { part.delete() }
                throw SourceDocumentModifiedException(
                    "SAF source length changed while staging ${source.displayName} (read=$totalWritten expected=$expectedBytes)"
                )
            }

            if (blockMd5s.isEmpty()) {
                blockMd5s.add(TeraBoxVerification.EMPTY_FILE_MD5)
            }

            try {
                Files.move(
                    part.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                if (!part.renameTo(target)) {
                    part.copyTo(target, overwrite = true)
                    runCatching { part.delete() }
                }
            }
            fsyncParentDirQuietly()
            stagedSuccessfully = target.exists() && target.length() == expectedBytes
            if (!stagedSuccessfully) {
                runCatching { part.delete() }
                return NonSeekableStagingResult.Skipped("Staging finalization did not produce expected file size")
            }

            val stageElapsedMs = (System.currentTimeMillis() - stageStartMs).coerceAtLeast(1L)
            BlackBoxLogger.recordSeparatedBytes(stagingWritten = totalWritten)
            BlackBoxLogger.logStructured(
                eventName = com.example.diagnostics.DiagnosticEventNames.SAF_STAGING_COMPLETED,
                severity = com.example.diagnostics.DiagnosticSeverity.INFO,
                category = BlackBoxCategory.FILE_OP,
                component = "SAF_STAGING",
                message = "SAF staging completed (${com.example.diagnostics.DiagnosticCorrelation.fileSizeBucket(totalWritten)}, chunks=${blockMd5s.size})",
                operation = "stage_copy",
                outcome = com.example.diagnostics.DiagnosticOutcome.SUCCESS,
                reasonCode = "staged_verified",
                transferIdRaw = keyHash,
                durationMs = stageElapsedMs,
                meta = mapOf(
                    "bytes" to totalWritten,
                    "size_bucket" to com.example.diagnostics.DiagnosticCorrelation.fileSizeBucket(totalWritten),
                    "chunks" to blockMd5s.size,
                    "elapsed_ms" to stageElapsedMs
                )
            )
            NonSeekableStagingResult.Staged(
                stagedFile = target,
                blockListJson = JSONArray(blockMd5s).toString(),
                totalChunks = blockMd5s.size,
                chunkSha256ByIndex = chunkSha256s,
                stagingBytesWritten = totalWritten
            )
        } catch (e: SecurityException) {
            runCatching { part.delete() }
            BlackBoxLogger.logStructured(
                eventName = com.example.diagnostics.DiagnosticEventNames.SAF_SOURCE_PERMISSION_REVOKED,
                severity = com.example.diagnostics.DiagnosticSeverity.WARN,
                category = BlackBoxCategory.FILE_OP,
                component = "SAF_STAGING",
                message = "SAF permission revoked during staging",
                operation = "stage_copy",
                outcome = com.example.diagnostics.DiagnosticOutcome.BLOCKED,
                reasonCode = "permission_revoked",
                transferIdRaw = keyHash,
                errorClass = e::class.java.simpleName
            )
            throw SecurityException("SAF permission revoked while staging ${source.displayName}", e)
        } catch (e: SourceSkipAbortedException) {
            runCatching { part.delete() }
            BlackBoxLogger.recordSeparatedBytes(sourceReread = e.rereadBytes)
            BlackBoxLogger.logStructured(
                eventName = com.example.diagnostics.DiagnosticEventNames.SAF_STAGING_INTERRUPTED,
                severity = com.example.diagnostics.DiagnosticSeverity.WARN,
                category = BlackBoxCategory.FILE_OP,
                component = "SAF_STAGING",
                message = "SAF staging interrupted at offset=${e.offsetReachedBytes}",
                operation = "stage_copy",
                outcome = com.example.diagnostics.DiagnosticOutcome.PAUSED,
                reasonCode = "budget_or_cancel",
                transferIdRaw = keyHash,
                durationMs = e.elapsedMs,
                meta = mapOf("offset_bytes" to e.offsetReachedBytes, "elapsed_ms" to e.elapsedMs)
            )
            throw e
        } catch (e: SourceDocumentModifiedException) {
            runCatching { part.delete() }
            BlackBoxLogger.logStructured(
                eventName = com.example.diagnostics.DiagnosticEventNames.SAF_SOURCE_MODIFIED,
                severity = com.example.diagnostics.DiagnosticSeverity.WARN,
                category = BlackBoxCategory.FILE_OP,
                component = "SAF_STAGING",
                message = "SAF source length changed while staging",
                operation = "stage_copy",
                outcome = com.example.diagnostics.DiagnosticOutcome.FAILURE,
                reasonCode = "source_modified",
                transferIdRaw = keyHash,
                errorClass = e::class.java.simpleName
            )
            throw e
        } catch (e: Exception) {
            runCatching { part.delete() }
            val reason = e.message ?: e::class.java.simpleName
            BlackBoxLogger.logStructured(
                eventName = com.example.diagnostics.DiagnosticEventNames.SAF_STAGING_FAILED,
                severity = com.example.diagnostics.DiagnosticSeverity.WARN,
                category = BlackBoxCategory.FILE_OP,
                component = "SAF_STAGING",
                message = "SAF staging failed: ${com.example.diagnostics.DiagnosticRedactor.redact(reason)}",
                operation = "stage_copy",
                outcome = com.example.diagnostics.DiagnosticOutcome.FAILURE,
                reasonCode = e::class.java.simpleName,
                transferIdRaw = keyHash,
                errorClass = e::class.java.simpleName
            )
            NonSeekableStagingResult.Skipped("Staging failed: $reason")
        } finally {
            releaseReservation(keyHash, keepActive = stagedSuccessfully)
        }
    }

    /**
     * Deletes completed and partial stage files for [key] ONLY if [key] is not actively reserved.
     */
    fun cleanupStage(key: String, force: Boolean = false): Boolean {
        val keyHash = safeHashKey(key)
        synchronized(budgetLock) {
            if (!force && keyHash in reservedBytesByKey) return false
            activeStageHashes.remove(keyHash)
        }
        val d1 = runCatching { stageFileFor(key).delete() }.getOrDefault(false)
        val d2 = runCatching { partFileFor(key).delete() }.getOrDefault(false)
        return d1 || d2
    }

    /**
     * Restart cleanup: removes interrupted `.stage.part` files and abandoned `.stage` files that
     * are NOT in [retainedKeys] and NOT currently active/reserved.
     */
    fun cleanupAbandonedStages(retainedKeys: Set<String> = emptySet()): Int {
        val retainedHashes = retainedKeys.mapTo(hashSetOf()) { safeHashKey(it) }
        val files = stagingDir.listFiles { f ->
            f.isFile && (f.name.endsWith(".stage") || f.name.endsWith(".stage.part"))
        } ?: return 0
        var removed = 0
        for (f in files) {
            val hash = f.name.substringBefore('.')
            val isActive = synchronized(budgetLock) {
                hash in reservedBytesByKey || hash in activeStageHashes
            }
            if (isActive) continue
            val isPart = f.name.endsWith(".stage.part")
            if (isPart || hash !in retainedHashes) {
                if (runCatching { f.delete() }.getOrDefault(false)) removed++
            }
        }
        if (removed > 0) {
            BlackBoxLogger.logStructured(
                eventName = com.example.diagnostics.DiagnosticEventNames.SAF_STAGING_CLEANUP_COMPLETED,
                severity = com.example.diagnostics.DiagnosticSeverity.INFO,
                category = BlackBoxCategory.FILE_OP,
                component = "SAF_STAGING",
                message = "SAF staging cleanup removed=$removed retained=${retainedHashes.size}",
                operation = "cleanup_abandoned",
                outcome = com.example.diagnostics.DiagnosticOutcome.SUCCESS,
                reasonCode = "abandoned_stages_removed",
                meta = mapOf("removed" to removed, "retained" to retainedHashes.size)
            )
        }
        return removed
    }

    companion object {
        const val DIR_NAME = "saf_upload_stage"
        const val MIN_STAGING_FREE_RESERVE_BYTES = 32L * 1024L * 1024L // 32 MB safety reserve
        /** Default 1 GiB global non-seekable staging cap (independent of the 2 GiB Torrent Sandbox). */
        const val DEFAULT_MAX_TOTAL_STAGING_BYTES = 1024L * 1024L * 1024L
        /** Upper bound for user-configured staging budget (16 GiB). */
        const val MAX_CONFIGURABLE_STAGING_BYTES = 16L * 1024L * 1024L * 1024L

        @Volatile
        private var sharedInstance: NonSeekableSafStager? = null

        /**
         * Process-wide shared stager ensuring ALL concurrent `AutoUploadWorker` executions
         * coordinate reservations under a single global lock. Dynamically reflects user budget
         * changes without restarting the app.
         */
        fun sharedFor(
            context: Context,
            configuredBudgetBytes: Long = DEFAULT_MAX_TOTAL_STAGING_BYTES
        ): NonSeekableSafStager {
            val safeBudget = configuredBudgetBytes.coerceIn(
                DEFAULT_MAX_TOTAL_STAGING_BYTES,
                MAX_CONFIGURABLE_STAGING_BYTES
            )
            val existing = sharedInstance
            if (existing != null) {
                existing.updateMaxTotalStagingBytes(safeBudget)
                return existing
            }
            return synchronized(this) {
                sharedInstance?.also { it.updateMaxTotalStagingBytes(safeBudget) }
                    ?: NonSeekableSafStager(
                        stagingDir = File(context.applicationContext.filesDir, DIR_NAME),
                        maxTotalStagingBytes = safeBudget
                    ).also { sharedInstance = it }
            }
        }

        fun defaultStager(context: Context): NonSeekableSafStager =
            sharedFor(context, DEFAULT_MAX_TOTAL_STAGING_BYTES)

        /**
         * Exact worst-case sequential reread bytes when resuming a non-seekable SAF source of
         * [totalChunks] chunks of [chunkSizeBytes] each after every single chunk from byte 0:
         * `C × N(N − 1) / 2`.
         *
         * Example: C = 4 MiB, N = 256 (1 GiB file) → 136,902,082,560 bytes = 127.5 GiB.
         */
        fun worstCaseSequentialRereadBytes(chunkSizeBytes: Long, totalChunks: Int): Long {
            if (chunkSizeBytes <= 0L || totalChunks <= 1) return 0L
            val n = totalChunks.toLong()
            return chunkSizeBytes * (n * (n - 1L) / 2L)
        }
    }
}

/**
 * Identity metadata for an Android Storage Access Framework (SAF) document.
 * Note: URI, size, and lastModified are NEVER treated as proof of content identity on their own —
 * per-chunk SHA-256 fingerprints are recorded and verified on resume and before final merge.
 */
data class SafSourceIdentity(
    val docUri: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val displayName: String,
    val contentFingerprint: String = ""
) {
    /**
     * Returns true when `lastModified` metadata is missing/null/unavailable (`<= 0L`).
     */
    val hasReliableLastModified: Boolean
        get() = lastModifiedMs > 0L

    /**
     * Produces a compact, stable 24-hex SHA-256 token of the document's metadata identity.
     * Used alongside (never instead of) per-chunk SHA-256 content hashes.
     */
    fun identityToken(): String {
        val raw = "$docUri|$sizeBytes|$lastModifiedMs|$contentFingerprint"
        val md = MessageDigest.getInstance("SHA-256")
        val digest = md.digest(raw.toByteArray(Charsets.UTF_8))
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }

    fun isCompatibleWith(persistedToken: String): Boolean {
        if (persistedToken.isBlank()) return false
        return identityToken() == persistedToken
    }
}

/**
 * Bounded slice reader over a [ChunkedUploadSource] range `[offset, offset + length)`.
 */
interface SliceReader : Closeable {
    fun read(buffer: ByteArray, off: Int, maxLen: Int): Int
}

/**
 * Unified, memory-bounded upload source shared by local files (`TorrentFileUploadWorker`)
 * and Android SAF documents (`AutoUploadWorker`).
 */
interface ChunkedUploadSource : Closeable {
    val displayName: String
    val sizeBytes: Long
    val identityToken: String
    val supportsRandomAccess: Boolean
    val lastModifiedMs: Long get() = -1L

    fun openSliceReader(offset: Long, length: Long): SliceReader
    fun openSliceReaderWithControl(
        offset: Long,
        length: Long,
        shouldAbort: (() -> Boolean)? = null
    ): SliceReader = openSliceReader(offset, length)

    fun computeFullMd5IfSingleChunk(chunkSize: Int): String
    fun computeBlockListMd5s(chunkSize: Int): Pair<String, Int>
    fun computeBlockListAndChunkSha256s(
        chunkSize: Int,
        shouldAbort: (() -> Boolean)? = null
    ): Pair<String, Map<Int, String>>

    fun computeChunkSha256(
        chunkIndex: Int,
        chunkSize: Int,
        shouldAbort: (() -> Boolean)? = null
    ): String {
        val offset = chunkIndex.toLong() * chunkSize.toLong()
        val sliceLen = minOf(chunkSize.toLong(), (sizeBytes - offset).coerceAtLeast(0L))
        if (sliceLen <= 0L) return EMPTY_SHA256
        val sha = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(FileChunkedUploadSource.DEFAULT_BUFFER_SIZE_BYTES)
        openSliceReaderWithControl(offset, sliceLen, shouldAbort).use { reader ->
            while (true) {
                if (shouldAbort?.invoke() == true) {
                    throw SourceSkipAbortedException(
                        message = "Chunk SHA-256 verification aborted for $displayName chunk #$chunkIndex",
                        offsetReachedBytes = offset
                    )
                }
                val n = reader.read(buf, 0, buf.size)
                if (n <= 0) break
                sha.update(buf, 0, n)
            }
        }
        return sha.digest().joinToString("") { "%02x".format(it) }
    }

    fun verifyChunkSha256(
        chunkIndex: Int,
        chunkSize: Int,
        expectedSha256Hex: String,
        shouldAbort: (() -> Boolean)? = null
    ): Boolean {
        if (!UploadCheckpointSidecarStore.isValidSha256Hex(expectedSha256Hex)) return false
        val actual = computeChunkSha256(chunkIndex, chunkSize, shouldAbort)
        return actual.equals(expectedSha256Hex.trim(), ignoreCase = true)
    }

    fun rereadStats(): SafRereadStats = SafRereadStats()
    fun verifySourceStillValid(): Boolean
    override fun close() {}

    companion object {
        const val EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    }
}

/**
 * Zero-copy local file source backed by [RandomAccessFile].
 */
class FileChunkedUploadSource(
    private val file: File,
    private val bufferSizeBytes: Int = DEFAULT_BUFFER_SIZE_BYTES,
    override val identityToken: String = ""
) : ChunkedUploadSource {
    override val displayName: String get() = file.name
    override val sizeBytes: Long get() = file.length()
    override val supportsRandomAccess: Boolean = true
    override val lastModifiedMs: Long get() = file.lastModified()

    override fun openSliceReader(offset: Long, length: Long): SliceReader {
        val raf = RandomAccessFile(file, "r")
        raf.seek(offset)
        return object : SliceReader {
            private var remaining = length
            override fun read(buffer: ByteArray, off: Int, maxLen: Int): Int {
                if (remaining <= 0L) return -1
                val toRead = minOf(maxLen.toLong(), remaining).toInt()
                val n = raf.read(buffer, off, toRead)
                if (n > 0) remaining -= n
                return n
            }

            override fun close() {
                runCatching { raf.close() }
            }
        }
    }

    override fun computeFullMd5IfSingleChunk(chunkSize: Int): String {
        if (sizeBytes > chunkSize) return ""
        return runCatching {
            val md = MessageDigest.getInstance("MD5")
            FileInputStream(file).use { fis ->
                val buf = ByteArray(bufferSizeBytes)
                while (true) {
                    val read = fis.read(buf)
                    if (read <= 0) break
                    md.update(buf, 0, read)
                }
            }
            md.digest().joinToString("") { "%02x".format(it) }
        }.getOrDefault("")
    }

    override fun computeBlockListMd5s(chunkSize: Int): Pair<String, Int> {
        FileInputStream(file).use { fis ->
            return computeBlockListFromStream(fis, chunkSize, bufferSizeBytes)
        }
    }

    override fun computeBlockListAndChunkSha256s(
        chunkSize: Int,
        shouldAbort: (() -> Boolean)?
    ): Pair<String, Map<Int, String>> {
        FileInputStream(file).use { fis ->
            return computeBlockListAndSha256FromStream(fis, chunkSize, bufferSizeBytes, shouldAbort)
        }
    }

    override fun verifySourceStillValid(): Boolean = file.exists() && file.length() == sizeBytes

    companion object {
        const val DEFAULT_BUFFER_SIZE_BYTES = 64 * 1024
    }
}

/**
 * Memory-bounded Android SAF document source supporting BOTH seekable local document providers
 * and non-seekable remote/pipe document providers.
 *
 * - Never loads the entire file into RAM.
 * - Uses [FileChannel.position] when the provider exposes a truly seekable descriptor (no temp copy!).
 * - For non-seekable providers, falls back to bounded sequential reading (`skipExactlyBounded`)
 *   with cancellation/budget checks on every 64 KB iteration and exact reread-byte accounting.
 * - Can be promoted seamlessly to a persistent [NonSeekableSafStager] file (outside `cacheDir`)
 *   so subsequent WorkManager resumes read in O(1) with 0 reread bytes from the remote provider.
 */
class SafChunkedUploadSource(
    private val contentResolver: ContentResolver?,
    private val uri: Uri?,
    private val initialIdentity: SafSourceIdentity,
    private val bufferSizeBytes: Int = FileChunkedUploadSource.DEFAULT_BUFFER_SIZE_BYTES,
    private val streamOpener: (() -> InputStream?)? = null,
    private val seekableDescriptorOpener: (() -> AssetFileDescriptor?)? = null,
    private val metadataVerifier: ((SafSourceIdentity) -> Boolean)? = null
) : ChunkedUploadSource {

    override val displayName: String get() = initialIdentity.displayName
    override val sizeBytes: Long get() = initialIdentity.sizeBytes
    override val identityToken: String = initialIdentity.identityToken()
    override val lastModifiedMs: Long get() = initialIdentity.lastModifiedMs

    @Volatile
    private var detectedRandomAccess: Boolean? = null

    @Volatile
    private var attachedStagedFile: File? = null

    @Volatile
    private var stagingFallbackReason: String = ""

    private val rereadBytesCounter = AtomicLong(0L)
    private val rereadOpsCounter = AtomicInteger(0)
    private val stagingBytesCounter = AtomicLong(0L)

    // Cached forward sequential reader for consecutive chunks within ONE worker run
    private var cachedSeqStream: InputStream? = null
    private var cachedSeqPosition: Long = -1L

    override val supportsRandomAccess: Boolean
        get() = (attachedStagedFile?.exists() == true) || (detectedRandomAccess == true)

    private fun isPermanentNonSeekableError(error: Throwable): Boolean {
        var cur: Throwable? = error
        while (cur != null) {
            if (cur is UnsupportedOperationException || cur is IllegalArgumentException) return true
            if (cur is ErrnoException && cur.errno == OsConstants.ESPIPE) return true
            val msg = cur.message.orEmpty()
            if (msg.contains("ESPIPE", ignoreCase = true) || msg.contains("Illegal seek", ignoreCase = true)) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    fun probeRandomAccess(): Boolean {
        if (attachedStagedFile?.exists() == true) return true
        if (detectedRandomAccess != null) return detectedRandomAccess!!
        val afd = try {
            if (seekableDescriptorOpener != null) {
                seekableDescriptorOpener.invoke()
            } else {
                val cr = contentResolver ?: return false.also { detectedRandomAccess = false }
                val u = uri ?: return false.also { detectedRandomAccess = false }
                cr.openAssetFileDescriptor(u, "r")
            }
        } catch (_: SecurityException) {
            BlackBoxLogger.logStructured(
                eventName = com.example.diagnostics.DiagnosticEventNames.SAF_SOURCE_PERMISSION_REVOKED,
                severity = com.example.diagnostics.DiagnosticSeverity.WARN,
                category = BlackBoxCategory.FILE_OP,
                component = "SAF_PROBE",
                message = "SAF_PROBE_PERMISSION_REVOKED: SAF permission revoked during random-access probe",
                operation = "random_access_probe",
                outcome = com.example.diagnostics.DiagnosticOutcome.BLOCKED,
                reasonCode = "permission_revoked"
            )
            throw SecurityException("Permission revoked for SAF document ${initialIdentity.displayName}")
        } catch (e: Exception) {
            if (isPermanentNonSeekableError(e)) {
                detectedRandomAccess = false
                BlackBoxLogger.logStructured(
                    eventName = com.example.diagnostics.DiagnosticEventNames.SAF_SEEK_UNSUPPORTED,
                    severity = com.example.diagnostics.DiagnosticSeverity.INFO,
                    category = BlackBoxCategory.FILE_OP,
                    component = "SAF_PROBE",
                    message = "SAF_PROBE_NON_SEEKABLE: SAF provider reported non-seekable descriptor",
                    operation = "random_access_probe",
                    outcome = com.example.diagnostics.DiagnosticOutcome.UPDATED,
                    reasonCode = e::class.java.simpleName
                )
                return false
            }
            // Transient FileNotFoundException / IOException: do NOT permanently cache non-seekable!
            BlackBoxLogger.logStructured(
                eventName = com.example.diagnostics.DiagnosticEventNames.SAF_SOURCE_OPEN_FAILED,
                severity = com.example.diagnostics.DiagnosticSeverity.WARN,
                category = BlackBoxCategory.FILE_OP,
                component = "SAF_PROBE",
                message = "SAF_PROBE_TRANSIENT_ERROR: SAF probe transient error (not cached as non-seekable)",
                operation = "random_access_probe",
                outcome = com.example.diagnostics.DiagnosticOutcome.RETRY,
                reasonCode = "transient_io_error",
                errorClass = e::class.java.simpleName
            )
            if (e is IOException) throw e
            throw IOException("SAF source temporarily unavailable for ${initialIdentity.displayName}: ${e.message}", e)
        } ?: run {
            detectedRandomAccess = false
            BlackBoxLogger.logStructured(
                eventName = com.example.diagnostics.DiagnosticEventNames.SAF_SEEK_UNSUPPORTED,
                severity = com.example.diagnostics.DiagnosticSeverity.INFO,
                category = BlackBoxCategory.FILE_OP,
                component = "SAF_PROBE",
                message = "SAF_PROBE_NON_SEEKABLE: SAF provider returned null descriptor (non-seekable)",
                operation = "random_access_probe",
                outcome = com.example.diagnostics.DiagnosticOutcome.UPDATED,
                reasonCode = "null_afd"
            )
            return false
        }
        return try {
            afd.createInputStream().use { fis ->
                val ch = fis.channel
                val startOffset = afd.startOffset.coerceAtLeast(0L)
                ch.position(startOffset)
                detectedRandomAccess = true
                BlackBoxLogger.logStructured(
                    eventName = com.example.diagnostics.DiagnosticEventNames.SAF_SEEK_SUPPORTED,
                    severity = com.example.diagnostics.DiagnosticSeverity.INFO,
                    category = BlackBoxCategory.FILE_OP,
                    component = "SAF_PROBE",
                    message = "SAF provider supports reliable random access",
                    operation = "random_access_probe",
                    outcome = com.example.diagnostics.DiagnosticOutcome.SUCCESS,
                    reasonCode = "channel_seek_ok"
                )
                true
            }
        } catch (e: Exception) {
            if (isPermanentNonSeekableError(e)) {
                detectedRandomAccess = false
                BlackBoxLogger.logStructured(
                    eventName = com.example.diagnostics.DiagnosticEventNames.SAF_SEEK_UNSUPPORTED,
                    severity = com.example.diagnostics.DiagnosticSeverity.INFO,
                    category = BlackBoxCategory.FILE_OP,
                    component = "SAF_PROBE",
                    message = "SAF_PROBE_NON_SEEKABLE: SAF channel seek unsupported (non-seekable)",
                    operation = "random_access_probe",
                    outcome = com.example.diagnostics.DiagnosticOutcome.UPDATED,
                    reasonCode = e::class.java.simpleName
                )
                false
            } else {
                if (e is IOException) {
                    BlackBoxLogger.logStructured(
                        eventName = com.example.diagnostics.DiagnosticEventNames.SAF_SOURCE_OPEN_FAILED,
                        severity = com.example.diagnostics.DiagnosticSeverity.WARN,
                        category = BlackBoxCategory.FILE_OP,
                        component = "SAF_PROBE",
                        message = "SAF_PROBE_TRANSIENT_ERROR: SAF probe transient IO error (not cached)",
                        operation = "random_access_probe",
                        outcome = com.example.diagnostics.DiagnosticOutcome.RETRY,
                        reasonCode = "transient_io_error",
                        errorClass = e::class.java.simpleName
                    )
                    throw e
                }
                detectedRandomAccess = false
                false
            }
        } finally {
            runCatching { afd.close() }
        }
    }

    @Synchronized
    fun attachStagedFile(file: File, bytesWrittenThisRun: Long = 0L) {
        if (file.exists() && file.length() == sizeBytes) {
            closeCachedSequentialLocked()
            attachedStagedFile = file
            detectedRandomAccess = true
            stagingFallbackReason = ""
            if (bytesWrittenThisRun > 0L) {
                stagingBytesCounter.addAndGet(bytesWrittenThisRun)
            }
        }
    }

    fun recordStagingFallback(reason: String) {
        stagingFallbackReason = reason
    }

    override fun rereadStats(): SafRereadStats = SafRereadStats(
        rereadBytesTotal = rereadBytesCounter.get(),
        rereadOperations = rereadOpsCounter.get(),
        stagingBytesWritten = stagingBytesCounter.get(),
        stagedToDisk = attachedStagedFile?.exists() == true,
        stagedFilePath = attachedStagedFile?.absolutePath.orEmpty(),
        stagingFallbackReason = stagingFallbackReason
    )

    private fun openFreshInputStream(): InputStream {
        val stream = if (streamOpener != null) {
            streamOpener.invoke()
        } else {
            val cr = contentResolver ?: throw IOException("ContentResolver unavailable for ${initialIdentity.docUri}")
            val u = uri ?: throw IOException("URI unavailable for ${initialIdentity.docUri}")
            cr.openInputStream(u)
        }
        return stream ?: throw IOException("SAF provider returned null InputStream for ${initialIdentity.displayName}")
    }

    private fun tryOpenSeekableChannel(offset: Long, length: Long): SliceReader? {
        attachedStagedFile?.takeIf { it.exists() && it.length() == sizeBytes }?.let { staged ->
            val raf = RandomAccessFile(staged, "r")
            raf.seek(offset)
            return object : SliceReader {
                private var remaining = length
                override fun read(buffer: ByteArray, off: Int, maxLen: Int): Int {
                    if (remaining <= 0L) return -1
                    val toRead = minOf(maxLen.toLong(), remaining).toInt()
                    val n = raf.read(buffer, off, toRead)
                    if (n > 0) remaining -= n
                    return n
                }

                override fun close() {
                    runCatching { raf.close() }
                }
            }
        }
        if (detectedRandomAccess == false) return null
        val afd = try {
            if (seekableDescriptorOpener != null) {
                seekableDescriptorOpener.invoke()
            } else {
                val cr = contentResolver ?: return null
                val u = uri ?: return null
                cr.openAssetFileDescriptor(u, "r")
            }
        } catch (_: SecurityException) {
            throw SecurityException("Permission revoked for SAF document ${initialIdentity.displayName}")
        } catch (e: Exception) {
            if (isPermanentNonSeekableError(e)) {
                detectedRandomAccess = false
                return null
            }
            if (e is IOException) throw e
            detectedRandomAccess = false
            return null
        } ?: run {
            detectedRandomAccess = false
            return null
        }

        return try {
            val fis = afd.createInputStream()
            val channel: FileChannel = fis.channel
            val startOffset = afd.startOffset.coerceAtLeast(0L)
            channel.position(startOffset + offset)
            detectedRandomAccess = true
            object : SliceReader {
                private var remaining = length
                override fun read(buffer: ByteArray, off: Int, maxLen: Int): Int {
                    if (remaining <= 0L) return -1
                    val toRead = minOf(maxLen.toLong(), remaining).toInt()
                    val byteBuf = ByteBuffer.wrap(buffer, off, toRead)
                    val n = channel.read(byteBuf)
                    if (n > 0) remaining -= n
                    return n
                }

                override fun close() {
                    runCatching { channel.close() }
                    runCatching { fis.close() }
                    runCatching { afd.close() }
                }
            }
        } catch (e: Exception) {
            runCatching { afd.close() }
            if (isPermanentNonSeekableError(e)) {
                detectedRandomAccess = false
                null
            } else {
                if (e is IOException) throw e
                detectedRandomAccess = false
                null
            }
        }
    }

    @Synchronized
    private fun closeCachedSequentialLocked() {
        runCatching { cachedSeqStream?.close() }
        cachedSeqStream = null
        cachedSeqPosition = -1L
    }

    @Synchronized
    private fun openSequentialSliceReader(
        offset: Long,
        length: Long,
        shouldAbort: (() -> Boolean)?
    ): SliceReader {
        val reuseExisting = cachedSeqStream != null && cachedSeqPosition in 0L..offset
        val stream = if (reuseExisting) {
            cachedSeqStream!!
        } else {
            closeCachedSequentialLocked()
            val fresh = openFreshInputStream()
            cachedSeqStream = fresh
            cachedSeqPosition = 0L
            fresh
        }

        val toSkip = offset - cachedSeqPosition
        if (toSkip > 0L) {
            rereadOpsCounter.incrementAndGet()
            val skipBuf = ByteArray(bufferSizeBytes)
            val skipped = try {
                skipExactlyBounded(
                    input = stream,
                    bytesToSkip = toSkip,
                    scratchBuffer = skipBuf,
                    onBytesSkipped = { delta -> rereadBytesCounter.addAndGet(delta) },
                    shouldAbort = shouldAbort
                )
            } catch (e: Exception) {
                closeCachedSequentialLocked()
                throw e
            }
            if (skipped < toSkip) {
                closeCachedSequentialLocked()
                throw SourceDocumentModifiedException(
                    "SAF source shorter than expected while seeking ${initialIdentity.displayName} (skipped=$skipped/$toSkip)"
                )
            }
            cachedSeqPosition += skipped
        }

        return object : SliceReader {
            private var remaining = length
            private var consumedBytes = 0L
            private var closed = false
            private var errored = false

            override fun read(buffer: ByteArray, off: Int, maxLen: Int): Int {
                if (remaining <= 0L) return -1
                if (shouldAbort?.invoke() == true) {
                    errored = true
                    throw SourceSkipAbortedException(
                        message = "SAF stream read aborted for ${initialIdentity.displayName}",
                        offsetReachedBytes = (cachedSeqPosition.coerceAtLeast(0L) + consumedBytes),
                        rereadBytes = rereadBytesCounter.get()
                    )
                }
                val toRead = minOf(maxLen.toLong(), remaining).toInt()
                return try {
                    val n = stream.read(buffer, off, toRead)
                    if (n > 0) {
                        remaining -= n
                        consumedBytes += n
                    }
                    n
                } catch (e: Exception) {
                    errored = true
                    throw e
                }
            }

            override fun close() {
                if (closed) return
                closed = true
                synchronized(this@SafChunkedUploadSource) {
                    if (errored) {
                        closeCachedSequentialLocked()
                    } else if (cachedSeqStream === stream) {
                        cachedSeqPosition += consumedBytes
                    }
                }
            }
        }
    }

    override fun openSliceReader(offset: Long, length: Long): SliceReader =
        openSliceReaderWithControl(offset, length, shouldAbort = null)

    override fun openSliceReaderWithControl(
        offset: Long,
        length: Long,
        shouldAbort: (() -> Boolean)?
    ): SliceReader {
        val seekable = tryOpenSeekableChannel(offset, length)
        if (seekable != null) return seekable
        return openSequentialSliceReader(offset, length, shouldAbort)
    }

    override fun computeFullMd5IfSingleChunk(chunkSize: Int): String {
        if (sizeBytes > chunkSize) return ""
        return runCatching {
            val md = MessageDigest.getInstance("MD5")
            val input = attachedStagedFile?.takeIf { it.exists() }?.let { FileInputStream(it) }
                ?: openFreshInputStream()
            input.use { stream ->
                val buf = ByteArray(bufferSizeBytes)
                while (true) {
                    val read = stream.read(buf)
                    if (read <= 0) break
                    md.update(buf, 0, read)
                }
            }
            md.digest().joinToString("") { "%02x".format(it) }
        }.getOrDefault("")
    }

    override fun computeBlockListMd5s(chunkSize: Int): Pair<String, Int> {
        val input = attachedStagedFile?.takeIf { it.exists() }?.let { FileInputStream(it) }
            ?: openFreshInputStream()
        input.use { stream ->
            return computeBlockListFromStream(stream, chunkSize, bufferSizeBytes)
        }
    }

    override fun computeBlockListAndChunkSha256s(
        chunkSize: Int,
        shouldAbort: (() -> Boolean)?
    ): Pair<String, Map<Int, String>> {
        val input = attachedStagedFile?.takeIf { it.exists() }?.let { FileInputStream(it) }
            ?: openFreshInputStream()
        input.use { stream ->
            return computeBlockListAndSha256FromStream(stream, chunkSize, bufferSizeBytes, shouldAbort)
        }
    }

    override fun verifySourceStillValid(): Boolean {
        if (metadataVerifier != null) {
            return metadataVerifier.invoke(initialIdentity)
        }
        val cr = contentResolver ?: return false
        val u = uri ?: return false
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        return cr.query(u, projection, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use false
            val currentSize = if (cursor.isNull(0)) -1L else cursor.getLong(0)
            val currentLastMod = if (cursor.isNull(1)) -1L else cursor.getLong(1)
            val sizeMatches = initialIdentity.sizeBytes < 0L || currentSize == initialIdentity.sizeBytes
            val modMatches = !initialIdentity.hasReliableLastModified || currentLastMod == initialIdentity.lastModifiedMs
            sizeMatches && modMatches
        } ?: false
    }

    @Synchronized
    override fun close() {
        closeCachedSequentialLocked()
    }
}

internal fun computeBlockListFromStream(
    input: InputStream,
    chunkSize: Int,
    bufferSizeBytes: Int = FileChunkedUploadSource.DEFAULT_BUFFER_SIZE_BYTES
): Pair<String, Int> {
    val (json, shaMap) = computeBlockListAndSha256FromStream(input, chunkSize, bufferSizeBytes, null)
    return json to shaMap.size.coerceAtLeast(1)
}

/**
 * Single-pass 64 KB streaming computation of BOTH TeraBox MD5 `block_list` AND per-chunk
 * SHA-256 content fingerprints. Never loads the full file into memory.
 */
internal fun computeBlockListAndSha256FromStream(
    input: InputStream,
    chunkSize: Int,
    bufferSizeBytes: Int = FileChunkedUploadSource.DEFAULT_BUFFER_SIZE_BYTES,
    shouldAbort: (() -> Boolean)? = null
): Pair<String, Map<Int, String>> {
    val blockMd5s = mutableListOf<String>()
    val chunkSha256s = linkedMapOf<Int, String>()
    val buf = ByteArray(bufferSizeBytes)
    val md5 = MessageDigest.getInstance("MD5")
    val sha256 = MessageDigest.getInstance("SHA-256")
    var chunkIndex = 0
    var chunkBytes = 0
    var totalHashed = 0L
    val hashStartMs = System.currentTimeMillis()
    while (true) {
        if (shouldAbort?.invoke() == true) {
            throw SourceSkipAbortedException(
                message = "Block list hashing aborted due to cancellation or budget",
                offsetReachedBytes = totalHashed,
                rereadBytes = totalHashed,
                elapsedMs = (System.currentTimeMillis() - hashStartMs).coerceAtLeast(0L)
            )
        }
        val read = input.read(buf)
        if (read <= 0) break
        totalHashed += read
        var off = 0
        while (off < read) {
            val remainInChunk = chunkSize - chunkBytes
            val take = minOf(remainInChunk, read - off)
            md5.update(buf, off, take)
            sha256.update(buf, off, take)
            chunkBytes += take
            off += take
            if (chunkBytes == chunkSize) {
                blockMd5s.add(md5.digest().joinToString("") { "%02x".format(it) })
                chunkSha256s[chunkIndex] = sha256.digest().joinToString("") { "%02x".format(it) }
                md5.reset()
                sha256.reset()
                chunkBytes = 0
                chunkIndex++
            }
        }
    }
    if (chunkBytes > 0) {
        blockMd5s.add(md5.digest().joinToString("") { "%02x".format(it) })
        chunkSha256s[chunkIndex] = sha256.digest().joinToString("") { "%02x".format(it) }
    }
    if (blockMd5s.isEmpty()) {
        blockMd5s.add(TeraBoxVerification.EMPTY_FILE_MD5)
        chunkSha256s[0] = ChunkedUploadSource.EMPTY_SHA256
    }
    return JSONArray(blockMd5s).toString() to chunkSha256s
}

/**
 * Safely advances a potentially non-seekable [InputStream] by [bytesToSkip] bytes using bounded
 * reads into a small reusable [scratchBuffer].
 *
 * - Never trusts `InputStream.skip()` to advance the full distance.
 * - Never retains skipped bytes in memory.
 * - Checks [shouldAbort] on EVERY read iteration so cancellation or budget exhaustion aborts
 *   immediately instead of spending an entire WorkManager window skipping gigabytes.
 * - Reports exact skipped byte counts to [onBytesSkipped] for reread-cost accounting.
 */
fun skipExactlyBounded(
    input: InputStream,
    bytesToSkip: Long,
    scratchBuffer: ByteArray = ByteArray(FileChunkedUploadSource.DEFAULT_BUFFER_SIZE_BYTES),
    onBytesSkipped: ((Long) -> Unit)? = null,
    shouldAbort: (() -> Boolean)? = null
): Long {
    var remaining = bytesToSkip.coerceAtLeast(0L)
    var skippedTotal = 0L
    val skipStartMs = System.currentTimeMillis()
    while (remaining > 0L) {
        if (shouldAbort?.invoke() == true) {
            throw SourceSkipAbortedException(
                message = "Forward skip aborted at $skippedTotal/$bytesToSkip bytes",
                offsetReachedBytes = skippedTotal,
                rereadBytes = skippedTotal,
                elapsedMs = (System.currentTimeMillis() - skipStartMs).coerceAtLeast(0L)
            )
        }
        val toRead = minOf(remaining, scratchBuffer.size.toLong()).toInt()
        val read = input.read(scratchBuffer, 0, toRead)
        if (read <= 0) break
        remaining -= read
        skippedTotal += read
        onBytesSkipped?.invoke(read.toLong())
    }
    return skippedTotal
}
