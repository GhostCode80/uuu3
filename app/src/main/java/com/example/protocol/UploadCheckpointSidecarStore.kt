package com.example.protocol

import android.content.Context
import com.example.diagnostics.BlackBoxCategory
import com.example.diagnostics.BlackBoxLevel
import com.example.diagnostics.BlackBoxLogger
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Thrown when a file's chunk integrity metadata cannot be safely represented or persisted
 * within the configured sidecar limits. Prevents starting an upload that cannot be safely
 * checkpointed or verified without silent truncation.
 */
class SidecarCapacityExceededException(message: String) : IllegalStateException(message)

/**
 * Outcome of reconciling a Room `upload_checkpoints` row with its persistent sidecar store.
 */
enum class SidecarReconcileStatus {
    NO_METADATA,
    MATCHED_COMMITTED,
    ROLLED_FORWARD_PENDING,
    ROLLED_BACK_PENDING,
    SESSION_MISMATCH_STALE_SIDECAR,
    ORPHANED_SIDECAR_CLEANED,
    CORRUPT_SIDECAR_CLEANED
}

data class SidecarReconcileResult(
    val status: SidecarReconcileStatus,
    val sidecar: UploadCheckpointSidecar? = null,
    val detail: String = ""
)

/**
 * Versioned, integrity-protected sidecar metadata for a single upload checkpoint row.
 *
 * Schema v2 stores per-chunk SHA-256 fingerprints in segmented binary files (32 raw bytes/chunk,
 * 4,096 chunks per ~128 KiB segment) so arbitrarily large files up to [MAX_SUPPORTED_CHUNKS]
 * (65,536 chunks = 256 GiB at 4 MiB chunks) never hit the 512 KiB manifest cap and never silently
 * truncate fingerprints.
 *
 * Preserves read compatibility with schema v1 JSON sidecars and legacy `workingHost` fragments.
 */
data class UploadCheckpointSidecar(
    val schemaVersion: Int = UploadCheckpointSidecarStore.SCHEMA_VERSION_V2,
    val fileRowId: String,
    val cleanWorkingHost: String,
    val sessionCreatedAtMs: Long = 0L,
    val sourceFingerprint: String = "",
    val sourceLastModifiedMs: Long = -1L,
    val acknowledgedChunks: Set<Int> = emptySet(),
    val chunkSha256ByIndex: Map<Int, String> = emptyMap(),
    val stagedFilePath: String = "",
    val rereadBytesTotal: Long = 0L,
    val stagingBytesWritten: Long = 0L,
    val networkBytesUploaded: Long = 0L,
    val remoteAcknowledgedBytes: Long = 0L,
    val updatedAtMs: Long = System.currentTimeMillis(),
    val generation: Long = 1L,
    val txId: String = "",
    val committed: Boolean = true,
    val expectedUploadId: String = "",
    val totalChunks: Int = 0,
    val nextPartSeq: Int = 0,
    val uploadedBytes: Long = 0L
)

/**
 * Represents one exported backup file entry (manifest JSON or binary `.seg` segment).
 */
data class SidecarBackupEntry(
    val relativeName: String,
    val bytes: ByteArray
)

class UploadCheckpointSidecarStore(
    val sidecarDir: File
) {
    init {
        sidecarDir.mkdirs()
    }

    private val locks = ConcurrentHashMap<String, Any>()

    private fun lockFor(fileRowId: String): Any = locks.getOrPut(fileRowId) { Any() }

    private fun keyPrefix(fileRowId: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val hex = md.digest(fileRowId.toByteArray(Charsets.UTF_8))
            .take(16)
            .joinToString("") { "%02x".format(it) }
        return "cp_$hex"
    }

    fun fileNameFor(fileRowId: String): String = "${keyPrefix(fileRowId)}.json"

    fun fileFor(fileRowId: String): File = File(sidecarDir, fileNameFor(fileRowId))

    fun pendingFileFor(fileRowId: String): File = File(sidecarDir, "${keyPrefix(fileRowId)}.pending.json")

    fun prevFileFor(fileRowId: String): File = File(sidecarDir, "${keyPrefix(fileRowId)}.prev.json")

    fun segmentFileNameFor(fileRowId: String, generation: Long, segmentIndex: Int): String =
        "${keyPrefix(fileRowId)}.g${generation}.s${segmentIndex}.seg"

    fun segmentFileFor(fileRowId: String, generation: Long, segmentIndex: Int): File =
        File(sidecarDir, segmentFileNameFor(fileRowId, generation, segmentIndex))

    private fun fsyncParentDirQuietly(dir: File) {
        runCatching {
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { ch ->
                ch.force(true)
            }
        }
    }

    private fun writeBytesAtomically(target: File, bytes: ByteArray): Boolean {
        sidecarDir.mkdirs()
        val tmp = File(sidecarDir, "${target.name}.tmp")
        return runCatching {
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (tmp.length() != bytes.size.toLong() || tmp.length() <= 0L) {
                runCatching { tmp.delete() }
                return@runCatching false
            }
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    runCatching { tmp.delete() }
                }
            } catch (_: Throwable) {
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    runCatching { tmp.delete() }
                }
            }
            fsyncParentDirQuietly(sidecarDir)
            target.exists() && target.length() == bytes.size.toLong()
        }.getOrElse {
            runCatching { tmp.delete() }
            false
        }
    }

    private fun validateMetadataOrThrow(meta: UploadCheckpointSidecar) {
        if (meta.totalChunks > MAX_SUPPORTED_CHUNKS) {
            throw SidecarCapacityExceededException(
                "File requires ${meta.totalChunks} chunks, exceeding maximum checkpointable limit of $MAX_SUPPORTED_CHUNKS chunks"
            )
        }
        val maxAck = meta.acknowledgedChunks.maxOrNull() ?: -1
        if (maxAck >= MAX_SUPPORTED_CHUNKS || meta.acknowledgedChunks.any { it < 0 }) {
            throw SidecarCapacityExceededException(
                "Acknowledged chunk index out of supported range [0, ${MAX_SUPPORTED_CHUNKS - 1}] (max=$maxAck)"
            )
        }
        if (meta.chunkSha256ByIndex.size > MAX_SUPPORTED_CHUNKS) {
            throw SidecarCapacityExceededException(
                "Chunk SHA-256 fingerprint count (${meta.chunkSha256ByIndex.size}) exceeds max $MAX_SUPPORTED_CHUNKS"
            )
        }
        for ((idx, hash) in meta.chunkSha256ByIndex) {
            if (idx !in 0 until MAX_SUPPORTED_CHUNKS) {
                throw SidecarCapacityExceededException(
                    "Chunk SHA-256 index #$idx outside supported range [0, ${MAX_SUPPORTED_CHUNKS - 1}]"
                )
            }
            if (!isValidSha256Hex(hash)) {
                throw SidecarCapacityExceededException(
                    "Invalid SHA-256 fingerprint format for chunk #$idx"
                )
            }
        }
    }

    /**
     * Phase 1 of the two-phase crash-consistent checkpoint update protocol.
     * Writes immutable generation-scoped binary SHA-256 segments and a `.pending.json` manifest
     * (`committed = false`) WITHOUT modifying the previously committed generation.
     *
     * @throws SidecarCapacityExceededException if metadata cannot be persisted safely without truncation.
     */
    fun preparePendingWrite(meta: UploadCheckpointSidecar): UploadCheckpointSidecar {
        synchronized(lockFor(meta.fileRowId)) {
            sidecarDir.mkdirs()
            validateMetadataOrThrow(meta)
            val prev = readCommittedManifestOnlyLocked(meta.fileRowId)
            val nextGen = maxOf(meta.generation, (prev?.generation ?: 0L) + 1L)
            val txId = meta.txId.ifBlank { UUID.randomUUID().toString() }
            val cleanMeta = meta.copy(
                schemaVersion = SCHEMA_VERSION_V2,
                cleanWorkingHost = TeraBoxSessionTracker.stripSessionMetadata(meta.cleanWorkingHost),
                acknowledgedChunks = meta.acknowledgedChunks.toSortedSet(),
                chunkSha256ByIndex = meta.chunkSha256ByIndex.toSortedMap()
                    .mapValues { (_, v) -> v.trim().lowercase() },
                rereadBytesTotal = meta.rereadBytesTotal.coerceAtLeast(0L),
                stagingBytesWritten = meta.stagingBytesWritten.coerceAtLeast(0L),
                networkBytesUploaded = meta.networkBytesUploaded.coerceAtLeast(0L),
                remoteAcknowledgedBytes = meta.remoteAcknowledgedBytes.coerceAtLeast(0L),
                generation = nextGen,
                txId = txId,
                committed = false
            )

            // Write immutable binary SHA-256 segments for this generation
            val segmentDigests = writeBinarySegments(cleanMeta.fileRowId, nextGen, cleanMeta.chunkSha256ByIndex)
            val manifestBytes = serializeV2Manifest(cleanMeta, segmentDigests).toByteArray(Charsets.UTF_8)
            if (manifestBytes.size.toLong() > MAX_MANIFEST_BYTES) {
                deleteSegmentsForGenerationLocked(cleanMeta.fileRowId, nextGen)
                throw SidecarCapacityExceededException(
                    "Checkpoint manifest size (${manifestBytes.size} B) exceeds limit ($MAX_MANIFEST_BYTES B)"
                )
            }
            val pendingTarget = pendingFileFor(cleanMeta.fileRowId)
            if (!writeBytesAtomically(pendingTarget, manifestBytes)) {
                deleteSegmentsForGenerationLocked(cleanMeta.fileRowId, nextGen)
                throw SidecarCapacityExceededException(
                    "Failed to atomically persist pending checkpoint sidecar for ${cleanMeta.fileRowId}"
                )
            }
            return cleanMeta
        }
    }

    /**
     * Phase 2 of the two-phase protocol — invoked ONLY after the corresponding Room
     * `upload_checkpoints` row has been durably updated.
     *
     * Promotes the prepared generation to `committed = true`, preserves `.prev.json` for audit
     * safety, removes `.pending.json`, and deletes obsolete older generation segment files.
     */
    fun commitPendingWrite(fileRowId: String, generation: Long, txId: String): Boolean {
        synchronized(lockFor(fileRowId)) {
            val pendingFile = pendingFileFor(fileRowId)
            if (!pendingFile.exists() || pendingFile.length() !in 1L..MAX_MANIFEST_BYTES) return false
            val raw = runCatching { pendingFile.readText(Charsets.UTF_8) }.getOrNull() ?: return false
            val (pendingMeta, segmentDigests) = parseManifestEnvelope(raw) ?: return false
            if (pendingMeta.fileRowId != fileRowId || pendingMeta.generation != generation || pendingMeta.txId != txId) {
                return false
            }
            // Confirm all referenced binary segments are still intact before committing
            if (!verifyBinarySegmentsExistAndMatch(fileRowId, generation, segmentDigests)) {
                return false
            }

            // Preserve previous committed manifest before replacing
            val target = fileFor(fileRowId)
            val prevFile = prevFileFor(fileRowId)
            if (target.exists() && target.length() in 1L..MAX_SIDECAR_BYTES) {
                runCatching {
                    val prevBytes = target.readBytes()
                    writeBytesAtomically(prevFile, prevBytes)
                }
            }

            val committedMeta = pendingMeta.copy(committed = true)
            val committedBytes = serializeV2Manifest(committedMeta, segmentDigests).toByteArray(Charsets.UTF_8)
            if (!writeBytesAtomically(target, committedBytes)) return false

            runCatching { pendingFile.delete() }
            cleanupObsoleteSegmentsLocked(fileRowId, keepGenerations = setOf(generation))
            return true
        }
    }

    /**
     * Convenience single-store atomic write (prepares and immediately commits a v2 generation
     * atomically under the per-key lock). Never silently truncates; returns `false` on failure.
     */
    fun write(meta: UploadCheckpointSidecar): Boolean {
        return synchronized(lockFor(meta.fileRowId)) {
            try {
                val prepared = preparePendingWrite(meta)
                commitPendingWrite(prepared.fileRowId, prepared.generation, prepared.txId)
            } catch (_: SidecarCapacityExceededException) {
                false
            } catch (_: Exception) {
                false
            }
        }
    }

    /**
     * Strict variant of [write] that throws [SidecarCapacityExceededException] if the metadata
     * exceeds checkpointable limits or fails atomic persistence.
     */
    fun writeOrThrow(meta: UploadCheckpointSidecar): UploadCheckpointSidecar =
        synchronized(lockFor(meta.fileRowId)) {
            val prepared = preparePendingWrite(meta)
            val ok = commitPendingWrite(prepared.fileRowId, prepared.generation, prepared.txId)
            if (!ok) {
                throw SidecarCapacityExceededException(
                    "Failed to commit checkpoint sidecar generation ${prepared.generation} for ${meta.fileRowId}"
                )
            }
            prepared.copy(committed = true)
        }

    /**
     * Reconciles a Room checkpoint row with the sidecar store after restart or crash at any point
     * during the two-phase update protocol.
     *
     * Rules:
     * - Orphaned sidecar (`roomUploadId == null`): never trusted, cleaned up safely.
     * - Pending generation exists:
     *   - If Room already reflects the pending update (same `uploadId`, `nextPartSeq >= pending.nextPartSeq`,
     *     `uploadedBytes >= pending.uploadedBytes`), **rolls forward** and commits pending.
     *   - Otherwise **rolls back** the pending generation and preserves the previously committed
     *     generation (never discarding previously valid acknowledged chunks).
     * - Session mismatch (`roomUploadId != sidecar.expectedUploadId` when both are non-blank):
     *   treats the sidecar as stale for this session and refuses to trust its acknowledgments.
     */
    fun reconcile(
        fileRowId: String,
        roomUploadId: String?,
        roomNextPartSeq: Int = 0,
        roomUploadedBytes: Long = 0L
    ): SidecarReconcileResult {
        synchronized(lockFor(fileRowId)) {
            cleanupTempFilesLocked(fileRowId)
            val target = fileFor(fileRowId)
            val pendingFile = pendingFileFor(fileRowId)

            if (roomUploadId == null) {
                val hadAny = target.exists() || pendingFile.exists() || prevFileFor(fileRowId).exists() ||
                    hasAnySegmentLocked(fileRowId)
                if (hadAny) {
                    deleteAllFilesLocked(fileRowId)
                    BlackBoxLogger.logStructured(
                        eventName = com.example.diagnostics.DiagnosticEventNames.CHUNK_CHECKPOINT_CORRUPTED,
                        severity = com.example.diagnostics.DiagnosticSeverity.WARN,
                        category = BlackBoxCategory.FILE_OP,
                        component = "SIDECAR",
                        operation = "reconcile",
                        outcome = com.example.diagnostics.DiagnosticOutcome.RECOVERED,
                        reasonCode = "orphaned_sidecar_cleaned",
                        transferIdRaw = fileRowId,
                        safeMessage = "Cleaned orphaned checkpoint sidecar (no matching Room checkpoint)"
                    )
                    return SidecarReconcileResult(
                        status = SidecarReconcileStatus.ORPHANED_SIDECAR_CLEANED,
                        sidecar = null,
                        detail = "Cleaned orphaned sidecar with no Room checkpoint row"
                    )
                }
                return SidecarReconcileResult(SidecarReconcileStatus.NO_METADATA)
            }

            // Handle any interrupted pending generation first
            if (pendingFile.exists()) {
                val rawPending = runCatching { pendingFile.readText(Charsets.UTF_8) }.getOrNull()
                val parsedPending = rawPending?.let { parseManifestEnvelope(it) }
                if (parsedPending != null && parsedPending.first.fileRowId == fileRowId) {
                    val (pendingMeta, pendingDigests) = parsedPending
                    val segmentsOk = verifyBinarySegmentsExistAndMatch(fileRowId, pendingMeta.generation, pendingDigests)
                    val roomMatchesPending = segmentsOk &&
                        roomUploadId.isNotBlank() &&
                        (pendingMeta.expectedUploadId.isBlank() || pendingMeta.expectedUploadId == roomUploadId) &&
                        roomNextPartSeq >= pendingMeta.nextPartSeq &&
                        roomUploadedBytes >= pendingMeta.uploadedBytes
                    if (roomMatchesPending) {
                        val committed = commitPendingWrite(fileRowId, pendingMeta.generation, pendingMeta.txId)
                        if (committed) {
                            val recovered = readLocked(fileRowId)
                            BlackBoxLogger.logStructured(
                                eventName = com.example.diagnostics.DiagnosticEventNames.CHUNK_CHECKPOINT_ROLLED_FORWARD,
                                severity = com.example.diagnostics.DiagnosticSeverity.INFO,
                                category = BlackBoxCategory.FILE_OP,
                                component = "SIDECAR",
                                operation = "reconcile",
                                outcome = com.example.diagnostics.DiagnosticOutcome.RECOVERED,
                                reasonCode = "pending_matched_room",
                                transferIdRaw = fileRowId,
                                safeMessage = "Rolled forward pending checkpoint sidecar gen=${pendingMeta.generation}",
                                metadata = mapOf("generation" to pendingMeta.generation)
                            )
                            return SidecarReconcileResult(
                                status = SidecarReconcileStatus.ROLLED_FORWARD_PENDING,
                                sidecar = recovered,
                                detail = "Rolled forward pending generation ${pendingMeta.generation} matching Room"
                            )
                        }
                    }
                    // Roll back incomplete pending generation while keeping committed sidecar intact
                    runCatching { pendingFile.delete() }
                    deleteSegmentsForGenerationLocked(fileRowId, pendingMeta.generation)
                    val committed = readLocked(fileRowId)
                    if (committed != null &&
                        (committed.expectedUploadId.isBlank() || committed.expectedUploadId == roomUploadId)
                    ) {
                        BlackBoxLogger.logStructured(
                            eventName = com.example.diagnostics.DiagnosticEventNames.CHUNK_CHECKPOINT_ROLLED_BACK,
                            severity = com.example.diagnostics.DiagnosticSeverity.WARN,
                            category = BlackBoxCategory.FILE_OP,
                            component = "SIDECAR",
                            operation = "reconcile",
                            outcome = com.example.diagnostics.DiagnosticOutcome.RECOVERED,
                            reasonCode = "incomplete_pending_discarded",
                            transferIdRaw = fileRowId,
                            safeMessage = "Rolled back incomplete pending sidecar gen=${pendingMeta.generation}, kept gen=${committed.generation}",
                            metadata = mapOf("discarded_gen" to pendingMeta.generation, "kept_gen" to committed.generation)
                        )
                        return SidecarReconcileResult(
                            status = SidecarReconcileStatus.ROLLED_BACK_PENDING,
                            sidecar = committed,
                            detail = "Rolled back incomplete pending generation ${pendingMeta.generation}; preserved committed generation ${committed.generation}"
                        )
                    }
                } else {
                    runCatching { pendingFile.delete() }
                }
            }

            // No valid pending roll-forward; read committed generation (or fall back to .prev if corrupt)
            val committed = readLocked(fileRowId)
            if (committed == null) {
                val prevFallback = readFromFileLocked(fileRowId, prevFileFor(fileRowId))
                if (prevFallback != null &&
                    (prevFallback.expectedUploadId.isBlank() || prevFallback.expectedUploadId == roomUploadId)
                ) {
                    BlackBoxLogger.logStructured(
                        eventName = com.example.diagnostics.DiagnosticEventNames.CHUNK_CHECKPOINT_RECONCILED,
                        severity = com.example.diagnostics.DiagnosticSeverity.WARN,
                        category = BlackBoxCategory.FILE_OP,
                        component = "SIDECAR",
                        operation = "reconcile",
                        outcome = com.example.diagnostics.DiagnosticOutcome.RECOVERED,
                        reasonCode = "prev_fallback_after_corrupt_primary",
                        transferIdRaw = fileRowId,
                        safeMessage = "Recovered previous committed sidecar gen=${prevFallback.generation} after primary corruption",
                        metadata = mapOf("kept_gen" to prevFallback.generation)
                    )
                    return SidecarReconcileResult(
                        status = SidecarReconcileStatus.ROLLED_BACK_PENDING,
                        sidecar = prevFallback,
                        detail = "Recovered previous committed generation ${prevFallback.generation} after corrupted primary manifest"
                    )
                }
                if (target.exists()) {
                    deleteAllFilesLocked(fileRowId)
                    return SidecarReconcileResult(
                        status = SidecarReconcileStatus.CORRUPT_SIDECAR_CLEANED,
                        sidecar = null,
                        detail = "Removed corrupt sidecar manifest"
                    )
                }
                return SidecarReconcileResult(SidecarReconcileStatus.NO_METADATA)
            }

            if (committed.expectedUploadId.isNotBlank() &&
                roomUploadId.isNotBlank() &&
                committed.expectedUploadId != roomUploadId
            ) {
                return SidecarReconcileResult(
                    status = SidecarReconcileStatus.SESSION_MISMATCH_STALE_SIDECAR,
                    sidecar = null,
                    detail = "Sidecar uploadId=${committed.expectedUploadId.take(10)} does not match Room uploadId=${roomUploadId.take(10)}"
                )
            }

            return SidecarReconcileResult(
                status = SidecarReconcileStatus.MATCHED_COMMITTED,
                sidecar = committed,
                detail = "Matched committed generation ${committed.generation}"
            )
        }
    }

    fun read(fileRowId: String): UploadCheckpointSidecar? {
        synchronized(lockFor(fileRowId)) {
            cleanupTempFilesLocked(fileRowId)
            return readLocked(fileRowId)
        }
    }

    private fun readCommittedManifestOnlyLocked(fileRowId: String): UploadCheckpointSidecar? {
        val target = fileFor(fileRowId)
        if (!target.exists() || !target.isFile || target.length() !in 1L..MAX_SIDECAR_BYTES) return null
        val raw = runCatching { target.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        val (meta, _) = parseManifestEnvelope(raw) ?: return null
        return if (meta.fileRowId == fileRowId) meta else null
    }

    private fun readLocked(fileRowId: String): UploadCheckpointSidecar? =
        readFromFileLocked(fileRowId, fileFor(fileRowId))

    private fun readFromFileLocked(fileRowId: String, file: File): UploadCheckpointSidecar? {
        if (!file.exists() || !file.isFile || file.length() <= 0L || file.length() > MAX_SIDECAR_BYTES) {
            return null
        }
        val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        val (meta, segmentDigests) = parseManifestEnvelope(raw) ?: return null
        if (meta.fileRowId != fileRowId) return null
        if (meta.schemaVersion == SCHEMA_VERSION_V1) return meta
        // Schema v2: load and integrity-verify every binary SHA-256 segment
        val loadedHashes = loadBinarySegments(fileRowId, meta.generation, segmentDigests) ?: return null
        return meta.copy(chunkSha256ByIndex = loadedHashes)
    }

    fun delete(fileRowId: String) {
        synchronized(lockFor(fileRowId)) {
            deleteAllFilesLocked(fileRowId)
        }
    }

    private fun cleanupTempFilesLocked(fileRowId: String) {
        val prefix = keyPrefix(fileRowId)
        sidecarDir.listFiles { f -> f.isFile && f.name.startsWith(prefix) && f.name.endsWith(".tmp") }
            ?.forEach { runCatching { it.delete() } }
    }

    private fun hasAnySegmentLocked(fileRowId: String): Boolean {
        val prefix = keyPrefix(fileRowId)
        return sidecarDir.listFiles { f -> f.isFile && f.name.startsWith("$prefix.g") && f.name.endsWith(".seg") }
            ?.isNotEmpty() == true
    }

    private fun deleteSegmentsForGenerationLocked(fileRowId: String, generation: Long) {
        val prefix = "${keyPrefix(fileRowId)}.g$generation."
        sidecarDir.listFiles { f -> f.isFile && f.name.startsWith(prefix) && f.name.endsWith(".seg") }
            ?.forEach { runCatching { it.delete() } }
    }

    private fun cleanupObsoleteSegmentsLocked(fileRowId: String, keepGenerations: Set<Long>) {
        val prefix = "${keyPrefix(fileRowId)}.g"
        sidecarDir.listFiles { f -> f.isFile && f.name.startsWith(prefix) && f.name.endsWith(".seg") }
            ?.forEach { f ->
                val genStr = f.name.removePrefix(prefix).substringBefore('.')
                val gen = genStr.toLongOrNull()
                if (gen == null || gen !in keepGenerations) {
                    runCatching { f.delete() }
                }
            }
    }

    private fun deleteAllFilesLocked(fileRowId: String) {
        val prefix = keyPrefix(fileRowId)
        sidecarDir.listFiles { f -> f.isFile && f.name.startsWith(prefix) }
            ?.forEach { runCatching { it.delete() } }
    }

    /**
     * Sweeps orphaned sidecar manifests, `.tmp` fragments, and `.seg` files whose `fileRowId`
     * is not present in [activeRoomFileRowIds]. Never deletes files belonging to active rows.
     */
    fun cleanupOrphanedSidecars(activeRoomFileRowIds: Set<String>): Int {
        val activePrefixes = activeRoomFileRowIds.mapTo(hashSetOf()) { keyPrefix(it) }
        val files = sidecarDir.listFiles { f -> f.isFile && f.name.startsWith("cp_") } ?: return 0
        var removed = 0
        for (f in files) {
            val prefix = f.name.substringBefore('.')
            if (prefix !in activePrefixes) {
                if (runCatching { f.delete() }.getOrDefault(false)) removed++
            }
        }
        return removed
    }

    fun listAllValid(): List<UploadCheckpointSidecar> {
        val files = sidecarDir.listFiles { f ->
            f.isFile && f.name.endsWith(".json") &&
                !f.name.endsWith(".pending.json") &&
                !f.name.endsWith(".prev.json") &&
                f.length() in 1L..MAX_SIDECAR_BYTES
        } ?: return emptyList()
        return files.mapNotNull { f ->
            val raw = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: return@mapNotNull null
            val (meta, _) = parseManifestEnvelope(raw) ?: return@mapNotNull null
            read(meta.fileRowId)
        }
    }

    /**
     * Exports sanitized backup entries for all valid committed sidecars: both manifest JSON
     * and every referenced binary `.seg` segment (preserving chunk SHA-256 integrity across
     * backup/restore while clearing ephemeral session IDs and staging paths).
     */
    fun exportAllSanitizedForBackup(): List<SidecarBackupEntry> {
        val out = mutableListOf<SidecarBackupEntry>()
        for (meta in listAllValid()) {
            val sanitized = sanitizeForBackup(meta)
            val entries = exportSanitizedBundle(sanitized)
            out.addAll(entries)
        }
        return out
    }

    fun exportSanitizedBundle(meta: UploadCheckpointSidecar): List<SidecarBackupEntry> {
        val sanitized = sanitizeForBackup(meta)
        val gen = 1L
        val entries = mutableListOf<SidecarBackupEntry>()
        val segmentBytesMap = encodeBinarySegmentsToBytes(sanitized.chunkSha256ByIndex)
        val digests = mutableMapOf<Int, String>()
        for ((segIdx, segBytes) in segmentBytesMap.toSortedMap()) {
            val digest = sha256HexBytes(segBytes)
            digests[segIdx] = digest
            entries.add(SidecarBackupEntry(segmentFileNameFor(sanitized.fileRowId, gen, segIdx), segBytes))
        }
        val manifestMeta = sanitized.copy(schemaVersion = SCHEMA_VERSION_V2, generation = gen, committed = true)
        val manifestBytes = serializeV2Manifest(manifestMeta, digests).toByteArray(Charsets.UTF_8)
        entries.add(SidecarBackupEntry(fileNameFor(sanitized.fileRowId), manifestBytes))
        return entries
    }

    /**
     * Restores a directory of exported sidecar manifests (both v1 and v2) and `.seg` segments.
     * Verifies every integrity digest, re-sanitizes ephemeral session state, and writes atomically.
     */
    fun restoreFromBackupDir(stagedDir: File): Int {
        if (!stagedDir.exists() || !stagedDir.isDirectory) return 0
        val manifests = stagedDir.listFiles { f ->
            f.isFile && f.name.endsWith(".json") &&
                !f.name.endsWith(".pending.json") &&
                !f.name.endsWith(".prev.json") &&
                f.length() in 1L..MAX_SIDECAR_BYTES
        } ?: return 0

        var restored = 0
        for (manifestFile in manifests) {
            val raw = runCatching { manifestFile.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            val (parsed, segmentDigests) = parseManifestEnvelope(raw) ?: continue
            val fullMeta = if (parsed.schemaVersion == SCHEMA_VERSION_V1) {
                parsed
            } else {
                val loadedHashes = loadBinarySegmentsFromDir(stagedDir, parsed.fileRowId, parsed.generation, segmentDigests)
                    ?: continue
                parsed.copy(chunkSha256ByIndex = loadedHashes)
            }
            val sanitized = sanitizeForBackup(fullMeta)
            if (write(sanitized)) restored++
        }
        return restored
    }

    private fun writeBinarySegments(
        fileRowId: String,
        generation: Long,
        hashes: Map<Int, String>
    ): Map<Int, String> {
        val segmentBytes = encodeBinarySegmentsToBytes(hashes)
        val digests = linkedMapOf<Int, String>()
        for ((segIdx, bytes) in segmentBytes.toSortedMap()) {
            if (bytes.size.toLong() > MAX_SEGMENT_BYTES) {
                deleteSegmentsForGenerationLocked(fileRowId, generation)
                throw SidecarCapacityExceededException(
                    "Binary hash segment #$segIdx size (${bytes.size} B) exceeds limit ($MAX_SEGMENT_BYTES B)"
                )
            }
            val segFile = segmentFileFor(fileRowId, generation, segIdx)
            if (!writeBytesAtomically(segFile, bytes)) {
                deleteSegmentsForGenerationLocked(fileRowId, generation)
                throw SidecarCapacityExceededException(
                    "Failed to atomically persist hash segment #$segIdx for $fileRowId"
                )
            }
            digests[segIdx] = sha256HexBytes(bytes)
        }
        return digests
    }

    private fun verifyBinarySegmentsExistAndMatch(
        fileRowId: String,
        generation: Long,
        expectedDigests: Map<Int, String>
    ): Boolean {
        for ((segIdx, expectedHex) in expectedDigests) {
            val f = segmentFileFor(fileRowId, generation, segIdx)
            if (!f.exists() || !f.isFile || f.length() !in 1L..MAX_SEGMENT_BYTES) return false
            val bytes = runCatching { f.readBytes() }.getOrNull() ?: return false
            if (!sha256HexBytes(bytes).equals(expectedHex, ignoreCase = true)) return false
            if (decodeBinarySegment(bytes, segIdx) == null) return false
        }
        return true
    }

    private fun loadBinarySegments(
        fileRowId: String,
        generation: Long,
        expectedDigests: Map<Int, String>
    ): Map<Int, String>? = loadBinarySegmentsFromDir(sidecarDir, fileRowId, generation, expectedDigests)

    private fun loadBinarySegmentsFromDir(
        dir: File,
        fileRowId: String,
        generation: Long,
        expectedDigests: Map<Int, String>
    ): Map<Int, String>? {
        val result = linkedMapOf<Int, String>()
        for ((segIdx, expectedHex) in expectedDigests.toSortedMap()) {
            val segFile = File(dir, segmentFileNameFor(fileRowId, generation, segIdx))
            if (!segFile.exists() || !segFile.isFile || segFile.length() !in 1L..MAX_SEGMENT_BYTES) return null
            val bytes = runCatching { segFile.readBytes() }.getOrNull() ?: return null
            if (!sha256HexBytes(bytes).equals(expectedHex, ignoreCase = true)) return null
            val decoded = decodeBinarySegment(bytes, segIdx) ?: return null
            result.putAll(decoded)
        }
        return result
    }

    companion object {
        const val DIR_NAME = "upload_checkpoint_meta"
        const val SCHEMA_VERSION = 2
        const val SCHEMA_VERSION_V1 = 1
        const val SCHEMA_VERSION_V2 = 2

        /** 4,096 chunks × 32 raw bytes = 128 KiB per segment (plus 48 B framing/trailer). */
        const val CHUNKS_PER_SEGMENT = 4096

        /** 65,536 chunks × 4 MiB = 256 GiB max safely checkpointable file size (16 segments). */
        const val MAX_SUPPORTED_CHUNKS = 65_536

        /** Legacy v1 single-JSON bound kept for backwards-compatible reading. */
        const val LEGACY_V1_MAX_CHUNKS = 2048

        /** Hard per-manifest byte cap (v2 manifests store run-length ranges + segment digests). */
        const val MAX_MANIFEST_BYTES = 256L * 1024L

        /** Hard per-segment byte cap (256 KiB comfortably fits 4,096 × 32-byte hashes). */
        const val MAX_SEGMENT_BYTES = 256L * 1024L

        /** Maximum size of any single sidecar JSON file (retains 512 KiB bound for v1 compat). */
        const val MAX_SIDECAR_BYTES = 512L * 1024L

        private val SEGMENT_MAGIC = byteArrayOf('T'.code.toByte(), 'B'.code.toByte(), 'S'.code.toByte(), 'H'.code.toByte())
        private const val SEGMENT_FORMAT_VERSION = 1
        private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")

        fun defaultStore(context: Context): UploadCheckpointSidecarStore =
            UploadCheckpointSidecarStore(File(context.applicationContext.filesDir, DIR_NAME))

        fun isValidSha256Hex(raw: String?): Boolean {
            if (raw.isNullOrBlank()) return false
            return SHA256_REGEX.matches(raw.trim().lowercase())
        }

        /**
         * Theoretical storage bytes required for binary SHA-256 fingerprints per GiB of file data
         * (256 × 4 MiB chunks × 32 raw bytes = 8,192 B / GiB, excluding small segment headers).
         */
        fun fingerprintBytesPerGiB(chunkSizeBytes: Int): Long {
            if (chunkSizeBytes <= 0) return 0L
            val chunksPerGiB = ((1024L * 1024L * 1024L) + chunkSizeBytes - 1) / chunkSizeBytes
            return chunksPerGiB * 32L
        }

        /**
         * Validates that a file of [fileSizeBytes] with [chunkSizeBytes] chunks can be safely
         * checkpointed without exceeding [MAX_SUPPORTED_CHUNKS].
         */
        fun validateCheckpointCapacityOrThrow(fileSizeBytes: Long, chunkSizeBytes: Int) {
            require(chunkSizeBytes > 0) { "chunkSizeBytes must be > 0" }
            if (fileSizeBytes <= 0L) return
            val totalChunks = (fileSizeBytes + chunkSizeBytes - 1L) / chunkSizeBytes
            if (totalChunks > MAX_SUPPORTED_CHUNKS.toLong()) {
                throw SidecarCapacityExceededException(
                    "File size ${fileSizeBytes}B requires $totalChunks chunks (chunk=${chunkSizeBytes}B), " +
                        "exceeding maximum checkpointable limit of $MAX_SUPPORTED_CHUNKS chunks"
                )
            }
        }

        private fun sha256Hex(input: String): String = sha256HexBytes(input.toByteArray(Charsets.UTF_8))

        private fun sha256HexBytes(bytes: ByteArray): String {
            val md = MessageDigest.getInstance("SHA-256")
            return md.digest(bytes).joinToString("") { "%02x".format(it) }
        }

        private fun hexToBytes32(hex: String): ByteArray {
            val clean = hex.trim().lowercase()
            val out = ByteArray(32)
            for (i in 0 until 32) {
                out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            return out
        }

        private fun bytes32ToHex(bytes: ByteArray): String =
            bytes.joinToString("") { "%02x".format(it) }

        internal fun encodeBinarySegmentsToBytes(hashes: Map<Int, String>): Map<Int, ByteArray> {
            if (hashes.isEmpty()) return emptyMap()
            val grouped = linkedMapOf<Int, MutableList<Pair<Int, String>>>()
            for ((idx, hash) in hashes.toSortedMap()) {
                if (idx !in 0 until MAX_SUPPORTED_CHUNKS || !isValidSha256Hex(hash)) {
                    throw SidecarCapacityExceededException("Invalid chunk fingerprint entry #$idx")
                }
                val segIdx = idx / CHUNKS_PER_SEGMENT
                grouped.getOrPut(segIdx) { mutableListOf() }.add(idx to hash.trim().lowercase())
            }
            val result = linkedMapOf<Int, ByteArray>()
            for ((segIdx, entries) in grouped) {
                val bodyOut = ByteArrayOutputStream(16 + entries.size * 36)
                DataOutputStream(bodyOut).use { dos ->
                    dos.write(SEGMENT_MAGIC)
                    dos.writeInt(SEGMENT_FORMAT_VERSION)
                    dos.writeInt(segIdx)
                    dos.writeInt(entries.size)
                    for ((chunkIdx, hex) in entries) {
                        dos.writeInt(chunkIdx)
                        dos.write(hexToBytes32(hex))
                    }
                }
                val bodyBytes = bodyOut.toByteArray()
                val trailer = MessageDigest.getInstance("SHA-256").digest(bodyBytes)
                val full = ByteArray(bodyBytes.size + trailer.size)
                System.arraycopy(bodyBytes, 0, full, 0, bodyBytes.size)
                System.arraycopy(trailer, 0, full, bodyBytes.size, trailer.size)
                result[segIdx] = full
            }
            return result
        }

        internal fun decodeBinarySegment(bytes: ByteArray, expectedSegIdx: Int): Map<Int, String>? {
            if (bytes.size < 16 + 32 || bytes.size.toLong() > MAX_SEGMENT_BYTES) return null
            val bodyLen = bytes.size - 32
            val bodyBytes = bytes.copyOfRange(0, bodyLen)
            val expectedTrailer = bytes.copyOfRange(bodyLen, bytes.size)
            val actualTrailer = MessageDigest.getInstance("SHA-256").digest(bodyBytes)
            if (!MessageDigest.isEqual(expectedTrailer, actualTrailer)) return null

            return runCatching {
                val out = linkedMapOf<Int, String>()
                DataInputStream(bodyBytes.inputStream()).use { dis ->
                    val magic = ByteArray(4)
                    dis.readFully(magic)
                    if (!magic.contentEquals(SEGMENT_MAGIC)) return null
                    val version = dis.readInt()
                    if (version != SEGMENT_FORMAT_VERSION) return null
                    val segIdx = dis.readInt()
                    if (segIdx != expectedSegIdx) return null
                    val count = dis.readInt()
                    if (count !in 0..CHUNKS_PER_SEGMENT) return null
                    if (bodyLen != 16 + count * 36) return null
                    val hashBuf = ByteArray(32)
                    for (i in 0 until count) {
                        val chunkIdx = dis.readInt()
                        if (chunkIdx !in 0 until MAX_SUPPORTED_CHUNKS || chunkIdx / CHUNKS_PER_SEGMENT != segIdx) {
                            return null
                        }
                        dis.readFully(hashBuf)
                        out[chunkIdx] = bytes32ToHex(hashBuf)
                    }
                }
                out
            }.getOrNull()
        }

        private fun encodeCompactRanges(indices: Set<Int>): String {
            val sorted = indices.filter { it in 0 until MAX_SUPPORTED_CHUNKS }.sorted()
            if (sorted.isEmpty()) return ""
            val parts = mutableListOf<String>()
            var start = sorted[0]
            var end = sorted[0]
            for (i in 1 until sorted.size) {
                val v = sorted[i]
                if (v == end + 1) {
                    end = v
                } else {
                    parts.add(if (start == end) "$start" else "$start-$end")
                    start = v
                    end = v
                }
            }
            parts.add(if (start == end) "$start" else "$start-$end")
            return parts.joinToString(",")
        }

        private fun decodeCompactRanges(raw: String): Set<Int>? {
            if (raw.isBlank()) return emptySet()
            if (raw.length > 65_536) return null
            val out = linkedSetOf<Int>()
            for (part in raw.split(',')) {
                val trimmed = part.trim()
                if (trimmed.isEmpty()) return null
                val dash = trimmed.indexOf('-')
                if (dash > 0) {
                    val start = trimmed.substring(0, dash).toIntOrNull() ?: return null
                    val end = trimmed.substring(dash + 1).toIntOrNull() ?: return null
                    if (start < 0 || end < start || end >= MAX_SUPPORTED_CHUNKS) return null
                    for (i in start..end) {
                        out.add(i)
                        if (out.size > MAX_SUPPORTED_CHUNKS) return null
                    }
                } else {
                    val idx = trimmed.toIntOrNull() ?: return null
                    if (idx !in 0 until MAX_SUPPORTED_CHUNKS) return null
                    out.add(idx)
                    if (out.size > MAX_SUPPORTED_CHUNKS) return null
                }
            }
            return out
        }

        private fun buildV2Payload(
            meta: UploadCheckpointSidecar,
            segmentDigests: Map<Int, String>
        ): JSONObject = JSONObject().apply {
            put("schemaVersion", SCHEMA_VERSION_V2)
            put("fileRowId", meta.fileRowId)
            put("cleanWorkingHost", TeraBoxSessionTracker.stripSessionMetadata(meta.cleanWorkingHost))
            put("sessionCreatedAtMs", meta.sessionCreatedAtMs.coerceAtLeast(0L))
            put("sourceFingerprint", meta.sourceFingerprint.trim().lowercase())
            put("sourceLastModifiedMs", meta.sourceLastModifiedMs)
            put("acknowledgedRanges", encodeCompactRanges(meta.acknowledgedChunks))
            val segObj = JSONObject()
            for ((segIdx, digest) in segmentDigests.toSortedMap()) {
                segObj.put(segIdx.toString(), digest.trim().lowercase())
            }
            put("segmentDigests", segObj)
            put("stagedFilePath", meta.stagedFilePath)
            put("rereadBytesTotal", meta.rereadBytesTotal.coerceAtLeast(0L))
            put("stagingBytesWritten", meta.stagingBytesWritten.coerceAtLeast(0L))
            put("networkBytesUploaded", meta.networkBytesUploaded.coerceAtLeast(0L))
            put("remoteAcknowledgedBytes", meta.remoteAcknowledgedBytes.coerceAtLeast(0L))
            put("updatedAtMs", meta.updatedAtMs.coerceAtLeast(0L))
            put("generation", meta.generation.coerceAtLeast(1L))
            put("txId", meta.txId)
            put("committed", meta.committed)
            put("expectedUploadId", meta.expectedUploadId)
            put("totalChunks", meta.totalChunks.coerceAtLeast(0))
            put("nextPartSeq", meta.nextPartSeq.coerceAtLeast(0))
            put("uploadedBytes", meta.uploadedBytes.coerceAtLeast(0L))
        }

        private fun serializeV2Manifest(
            meta: UploadCheckpointSidecar,
            segmentDigests: Map<Int, String>
        ): String {
            val payload = buildV2Payload(meta, segmentDigests)
            val digest = sha256Hex(payload.toString())
            return JSONObject().apply {
                put("payload", payload)
                put("integritySha256", digest)
            }.toString()
        }

        /**
         * Serializes a v1 self-contained JSON payload with integrity hash (retained for backwards
         * compatibility and small unit tests). Throws [SidecarCapacityExceededException] if the
         * serialized payload exceeds [MAX_SIDECAR_BYTES].
         */
        fun serializeWithIntegrity(meta: UploadCheckpointSidecar): String {
            val payload = JSONObject().apply {
                put("schemaVersion", SCHEMA_VERSION_V1)
                put("fileRowId", meta.fileRowId)
                put("cleanWorkingHost", TeraBoxSessionTracker.stripSessionMetadata(meta.cleanWorkingHost))
                put("sessionCreatedAtMs", meta.sessionCreatedAtMs.coerceAtLeast(0L))
                put("sourceFingerprint", meta.sourceFingerprint.trim().lowercase())
                put("sourceLastModifiedMs", meta.sourceLastModifiedMs)
                val ackArr = JSONArray()
                meta.acknowledgedChunks.filter { it in 0 until MAX_SUPPORTED_CHUNKS }.sorted().forEach {
                    ackArr.put(it)
                }
                put("acknowledgedChunks", ackArr)
                val hashObj = JSONObject()
                meta.chunkSha256ByIndex.toSortedMap().forEach { (idx, hash) ->
                    if (idx in 0 until MAX_SUPPORTED_CHUNKS && isValidSha256Hex(hash)) {
                        hashObj.put(idx.toString(), hash.trim().lowercase())
                    }
                }
                put("chunkSha256ByIndex", hashObj)
                put("stagedFilePath", meta.stagedFilePath)
                put("rereadBytesTotal", meta.rereadBytesTotal.coerceAtLeast(0L))
                put("stagingBytesWritten", meta.stagingBytesWritten.coerceAtLeast(0L))
                put("networkBytesUploaded", meta.networkBytesUploaded.coerceAtLeast(0L))
                put("remoteAcknowledgedBytes", meta.remoteAcknowledgedBytes.coerceAtLeast(0L))
                put("updatedAtMs", meta.updatedAtMs.coerceAtLeast(0L))
                put("generation", meta.generation.coerceAtLeast(1L))
                put("txId", meta.txId)
                put("committed", meta.committed)
                put("expectedUploadId", meta.expectedUploadId)
                put("totalChunks", meta.totalChunks.coerceAtLeast(0))
                put("nextPartSeq", meta.nextPartSeq.coerceAtLeast(0))
                put("uploadedBytes", meta.uploadedBytes.coerceAtLeast(0L))
            }
            val digest = sha256Hex(payload.toString())
            val out = JSONObject().apply {
                put("payload", payload)
                put("integritySha256", digest)
            }.toString()
            if (out.toByteArray(Charsets.UTF_8).size.toLong() > MAX_SIDECAR_BYTES) {
                throw SidecarCapacityExceededException(
                    "V1 sidecar payload (${out.length} B) exceeds 512 KiB limit; use v2 segmented store instead"
                )
            }
            return out
        }

        internal fun parseManifestEnvelope(rawJson: String): Pair<UploadCheckpointSidecar, Map<Int, String>>? {
            if (rawJson.isBlank() || rawJson.length > MAX_SIDECAR_BYTES) return null
            val wrapper = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
            val payload = wrapper.optJSONObject("payload") ?: return null
            val expectedDigest = wrapper.optString("integritySha256").trim().lowercase()
            if (!isValidSha256Hex(expectedDigest)) return null
            val actualDigest = sha256Hex(payload.toString())
            if (actualDigest != expectedDigest) return null

            val schemaVersion = payload.optInt("schemaVersion", -1)
            val fileRowId = payload.optString("fileRowId").trim()
            if (fileRowId.isBlank()) return null

            return when (schemaVersion) {
                SCHEMA_VERSION_V1 -> {
                    val v1 = parseV1Payload(fileRowId, payload) ?: return null
                    v1 to emptyMap()
                }
                SCHEMA_VERSION_V2 -> parseV2Payload(fileRowId, payload)
                else -> null
            }
        }

        private fun parseV1Payload(fileRowId: String, payload: JSONObject): UploadCheckpointSidecar? {
            val ackSet = linkedSetOf<Int>()
            val ackArr = payload.optJSONArray("acknowledgedChunks")
            if (ackArr != null) {
                if (ackArr.length() > LEGACY_V1_MAX_CHUNKS) return null
                for (i in 0 until ackArr.length()) {
                    val idx = ackArr.optInt(i, -1)
                    if (idx !in 0 until LEGACY_V1_MAX_CHUNKS) return null
                    ackSet.add(idx)
                }
            }
            val hashes = linkedMapOf<Int, String>()
            val hashObj = payload.optJSONObject("chunkSha256ByIndex")
            if (hashObj != null) {
                val keys = hashObj.keys()
                var count = 0
                while (keys.hasNext()) {
                    if (++count > LEGACY_V1_MAX_CHUNKS) return null
                    val k = keys.next()
                    val idx = k.toIntOrNull() ?: return null
                    if (idx !in 0 until LEGACY_V1_MAX_CHUNKS) return null
                    val v = hashObj.optString(k).trim().lowercase()
                    if (!isValidSha256Hex(v)) return null
                    hashes[idx] = v
                }
            }
            return UploadCheckpointSidecar(
                schemaVersion = SCHEMA_VERSION_V1,
                fileRowId = fileRowId,
                cleanWorkingHost = TeraBoxSessionTracker.stripSessionMetadata(payload.optString("cleanWorkingHost")),
                sessionCreatedAtMs = payload.optLong("sessionCreatedAtMs", 0L).coerceAtLeast(0L),
                sourceFingerprint = payload.optString("sourceFingerprint").trim().lowercase(),
                sourceLastModifiedMs = payload.optLong("sourceLastModifiedMs", -1L),
                acknowledgedChunks = ackSet,
                chunkSha256ByIndex = hashes,
                stagedFilePath = payload.optString("stagedFilePath"),
                rereadBytesTotal = payload.optLong("rereadBytesTotal", 0L).coerceAtLeast(0L),
                stagingBytesWritten = payload.optLong("stagingBytesWritten", 0L).coerceAtLeast(0L),
                networkBytesUploaded = payload.optLong("networkBytesUploaded", 0L).coerceAtLeast(0L),
                remoteAcknowledgedBytes = payload.optLong("remoteAcknowledgedBytes", 0L).coerceAtLeast(0L),
                updatedAtMs = payload.optLong("updatedAtMs", 0L).coerceAtLeast(0L),
                generation = payload.optLong("generation", 1L).coerceAtLeast(1L),
                txId = payload.optString("txId"),
                committed = payload.optBoolean("committed", true),
                expectedUploadId = payload.optString("expectedUploadId"),
                totalChunks = payload.optInt("totalChunks", 0).coerceAtLeast(0),
                nextPartSeq = payload.optInt("nextPartSeq", 0).coerceAtLeast(0),
                uploadedBytes = payload.optLong("uploadedBytes", 0L).coerceAtLeast(0L)
            )
        }

        private fun parseV2Payload(
            fileRowId: String,
            payload: JSONObject
        ): Pair<UploadCheckpointSidecar, Map<Int, String>>? {
            val ackSet = decodeCompactRanges(payload.optString("acknowledgedRanges")) ?: return null
            val segDigests = linkedMapOf<Int, String>()
            val segObj = payload.optJSONObject("segmentDigests")
            val maxSegments = (MAX_SUPPORTED_CHUNKS + CHUNKS_PER_SEGMENT - 1) / CHUNKS_PER_SEGMENT
            if (segObj != null) {
                val keys = segObj.keys()
                var count = 0
                while (keys.hasNext()) {
                    if (++count > maxSegments) return null
                    val k = keys.next()
                    val segIdx = k.toIntOrNull() ?: return null
                    if (segIdx !in 0 until maxSegments) return null
                    val digest = segObj.optString(k).trim().lowercase()
                    if (!isValidSha256Hex(digest)) return null
                    segDigests[segIdx] = digest
                }
            }
            val meta = UploadCheckpointSidecar(
                schemaVersion = SCHEMA_VERSION_V2,
                fileRowId = fileRowId,
                cleanWorkingHost = TeraBoxSessionTracker.stripSessionMetadata(payload.optString("cleanWorkingHost")),
                sessionCreatedAtMs = payload.optLong("sessionCreatedAtMs", 0L).coerceAtLeast(0L),
                sourceFingerprint = payload.optString("sourceFingerprint").trim().lowercase(),
                sourceLastModifiedMs = payload.optLong("sourceLastModifiedMs", -1L),
                acknowledgedChunks = ackSet,
                chunkSha256ByIndex = emptyMap(),
                stagedFilePath = payload.optString("stagedFilePath"),
                rereadBytesTotal = payload.optLong("rereadBytesTotal", 0L).coerceAtLeast(0L),
                stagingBytesWritten = payload.optLong("stagingBytesWritten", 0L).coerceAtLeast(0L),
                networkBytesUploaded = payload.optLong("networkBytesUploaded", 0L).coerceAtLeast(0L),
                remoteAcknowledgedBytes = payload.optLong("remoteAcknowledgedBytes", 0L).coerceAtLeast(0L),
                updatedAtMs = payload.optLong("updatedAtMs", 0L).coerceAtLeast(0L),
                generation = payload.optLong("generation", 1L).coerceAtLeast(1L),
                txId = payload.optString("txId"),
                committed = payload.optBoolean("committed", true),
                expectedUploadId = payload.optString("expectedUploadId"),
                totalChunks = payload.optInt("totalChunks", 0).coerceAtLeast(0),
                nextPartSeq = payload.optInt("nextPartSeq", 0).coerceAtLeast(0),
                uploadedBytes = payload.optLong("uploadedBytes", 0L).coerceAtLeast(0L)
            )
            return meta to segDigests
        }

        fun parseAndVerify(rawJson: String): UploadCheckpointSidecar? =
            parseManifestEnvelope(rawJson)?.first

        /**
         * Clears ephemeral session/staging state for safe profile backup export & restore
         * while retaining clean host and verified source chunk SHA-256 fingerprints.
         */
        fun sanitizeForBackup(meta: UploadCheckpointSidecar): UploadCheckpointSidecar = meta.copy(
            cleanWorkingHost = TeraBoxSessionTracker.stripSessionMetadata(meta.cleanWorkingHost),
            sessionCreatedAtMs = 0L,
            acknowledgedChunks = emptySet(),
            stagedFilePath = "",
            expectedUploadId = "",
            nextPartSeq = 0,
            uploadedBytes = 0L,
            committed = true
        )
    }
}
