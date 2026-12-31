package com.example.workers

import com.example.data.TransferEntity
import com.example.data.TransferStatus
import java.security.MessageDigest

/**
 * Deterministic composite task keys and subfolder-aware display helpers for upload deduplication
 * without requiring any Room schema migration.
 */
object UploadTaskKey {
    private val TORRENT_TRANSFER_ID_REGEX = Regex("^([0-9a-fA-F]{40})::(\\d+)$")

    fun forTorrentFile(infoHash: String, fileIndex: Int): String =
        "torrent::${infoHash.trim().lowercase()}::$fileIndex"

    fun forNonTorrent(sourceUri: String, remoteFullPath: String): String {
        val normalized = "${sourceUri.trim()}|${remoteFullPath.trim().replace('\\', '/').lowercase()}"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(normalized.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(24)
        return "saf::$digest"
    }

    /**
     * Derives the strict deduplication key for any existing [TransferEntity]:
     * - Torrent sandbox files: `torrent::<infoHash>::<fileIndex>`
     * - SAF / Local Vault / other sources: `saf::<sha256(sourcePath|targetPath)>`
     */
    fun compositeDedupKey(transfer: TransferEntity): String {
        val idCandidate = transfer.id.removePrefix("tx_").removePrefix("up_")
        val match = TORRENT_TRANSFER_ID_REGEX.matchEntire(idCandidate)
        if (match != null) {
            return forTorrentFile(match.groupValues[1], match.groupValues[2].toIntOrNull() ?: -1)
        }
        if (transfer.sourceDriveId.startsWith("torrent") && transfer.sourcePath.isNotBlank() && transfer.targetPath.isNotBlank()) {
            return forNonTorrent(transfer.sourcePath, transfer.targetPath)
        }
        return forNonTorrent(
            sourceUri = transfer.sourcePath.ifBlank { transfer.id },
            remoteFullPath = transfer.targetPath.ifBlank { transfer.fileName }
        )
    }

    /**
     * Identifies stale false conflicts caused by TeraBox returning `errno = -9`
     * ("Folder does not exist yet on TeraBox") during `/api/list`.
     */
    fun isFalseErrnoMinus9Conflict(transfer: TransferEntity): Boolean {
        val msg = transfer.errorMessage
        if (msg.isBlank()) return false
        return msg.contains("errno -9", ignoreCase = true) ||
            msg.contains("errno=-9", ignoreCase = true) ||
            msg.contains("folder does not exist yet", ignoreCase = true)
    }

    /**
     * Deduplicates queued/failed/conflicted upload rows sharing the same composite key.
     * Keeps the single best survivor (RUNNING > QUEUED > highest progress > newest timestamp)
     * and returns the exact list of duplicate rows to remove.
     */
    fun selectDuplicateRowsToRemove(transfers: List<TransferEntity>): List<TransferEntity> {
        val candidates = transfers.filter {
            it.statusEnum in setOf(
                TransferStatus.QUEUED,
                TransferStatus.RUNNING,
                TransferStatus.FAILED,
                TransferStatus.WAITING_FOR_STAGING_SPACE,
                TransferStatus.WAITING_FOR_SOURCE_ACCESS
            )
        }
        val toRemove = mutableListOf<TransferEntity>()
        val grouped = candidates.groupBy { compositeDedupKey(it) }
        for ((_, group) in grouped) {
            if (group.size <= 1) continue
            val sorted = group.sortedWith(
                compareByDescending<TransferEntity> { statusPriority(it.statusEnum) }
                    .thenByDescending { it.transferredBytes }
                    .thenByDescending { it.updatedAtMs }
            )
            toRemove.addAll(sorted.drop(1))
        }
        return toRemove
    }

    private fun statusPriority(status: TransferStatus): Int = when (status) {
        TransferStatus.RUNNING -> 4
        TransferStatus.QUEUED -> 3
        TransferStatus.WAITING_FOR_STAGING_SPACE,
        TransferStatus.WAITING_FOR_SOURCE_ACCESS -> 2
        TransferStatus.FAILED -> 1
        else -> 0
    }

    /**
     * Formats an upload queue card label with immediate parent subfolder context so
     * identical filenames in different folders (e.g., `Crow/21.jpg` vs `Tiandao/21.jpg`)
     * remain unmistakably distinct in the Upload Queue.
     */
    fun formatDisplayLabel(transfer: TransferEntity): String {
        val rawPath = transfer.targetPath.ifBlank { transfer.sourcePath }.replace('\\', '/').trimEnd('/')
        if (rawPath.isBlank()) return transfer.fileName
        val segments = rawPath.split('/').filter { it.isNotBlank() }
        val fileName = transfer.fileName.ifBlank { segments.lastOrNull().orEmpty() }
        if (segments.size < 2) return fileName
        val parent = segments[segments.size - 2]
        if (parent.isBlank() || parent.equals(fileName, ignoreCase = true)) return fileName
        return "$parent / $fileName"
    }
}
