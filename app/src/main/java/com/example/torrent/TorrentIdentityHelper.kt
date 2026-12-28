package com.example.torrent

import com.example.data.TransferEntity
import org.libtorrent4j.TorrentInfo

/**
 * Validates BitTorrent v1/v2/hybrid identities and transfer deduplication records.
 *
 * AirDrive Lite indexes tasks, resume data, ledger rows, and WorkManager unique work
 * by canonical 40-hex SHA-1 v1 infoHash. Pure BitTorrent v2 torrents (SHA-256 only,
 * `urn:btmh:1220...` without a v1 `urn:btih:`) are safely rejected rather than stored
 * under an all-zero or fabricated identifier.
 */
object TorrentIdentityHelper {

    private val V1_HEX_40 = Regex("^[A-Fa-f0-9]{40}$")
    private val V1_MAGNET_BTIH = Regex("xt=urn:btih:([A-Fa-z0-9]{32,40})", RegexOption.IGNORE_CASE)
    private val V2_MAGNET_BTMH = Regex("xt=urn:btmh:1220([A-Fa-f0-9]{64})", RegexOption.IGNORE_CASE)
    private const val ZERO_V1_HASH = "0000000000000000000000000000000000000000"

    sealed class MagnetCheckResult {
        data class Supported(val v1InfoHash: String, val isHybrid: Boolean) : MagnetCheckResult()
        data class UnsupportedV2Only(val v2HashPrefix: String) : MagnetCheckResult()
        data object Invalid : MagnetCheckResult()
    }

    fun inspectMagnetOrHash(input: String): MagnetCheckResult {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return MagnetCheckResult.Invalid
        if (V1_HEX_40.matches(trimmed)) {
            val lower = trimmed.lowercase()
            return if (lower == ZERO_V1_HASH) MagnetCheckResult.Invalid
            else MagnetCheckResult.Supported(lower, isHybrid = false)
        }
        val v1 = V1_MAGNET_BTIH.find(trimmed)?.groupValues?.get(1)?.lowercase().orEmpty()
        val v2 = V2_MAGNET_BTMH.find(trimmed)?.groupValues?.get(1)?.lowercase().orEmpty()
        return when {
            v1.isNotEmpty() && v1 != ZERO_V1_HASH -> MagnetCheckResult.Supported(v1, isHybrid = v2.isNotEmpty())
            v2.isNotEmpty() -> MagnetCheckResult.UnsupportedV2Only(v2.take(12))
            else -> MagnetCheckResult.Invalid
        }
    }

    fun isValidV1InfoHash(hash: String): Boolean {
        val lower = hash.trim().lowercase()
        return lower.length == 40 && V1_HEX_40.matches(lower) && lower != ZERO_V1_HASH
    }

    /**
     * Validates a parsed [TorrentInfo] before saving or queuing. Returns the verified
     * 40-char lowercase v1 SHA-1 infoHash, or null if the file is v2-only or corrupted.
     */
    fun extractSupportedV1Hash(ti: TorrentInfo): String? {
        val raw = runCatching { ti.infoHash()?.toHex()?.trim()?.lowercase().orEmpty() }.getOrDefault("")
        return raw.takeIf { isValidV1InfoHash(it) }
    }

    /**
     * Verifies that an existing [TransferEntity] returned by `findLatestActiveOrCompletedByTarget()`
     * truly represents the same torrent file transfer before reusing it to prevent cross-torrent
     * false deduplication or skipping uploads of different files with the same remote path.
     */
    fun isMatchingTorrentTransfer(
        existing: TransferEntity,
        expectedTransferId: String,
        expectedSourcePath: String,
        expectedTargetDriveId: String,
        expectedTargetPath: String,
        expectedSizeBytes: Long,
        expectedFileIndex: Int
    ): Boolean {
        if (existing.id == expectedTransferId) return true
        if (existing.targetDriveId != expectedTargetDriveId) return false
        if (existing.targetPath != expectedTargetPath) return false
        if (existing.sourceDriveId != "torrent_sandbox") return false
        // If existing is a torrent transfer ID (`tor_tx_<hash>_<idx>`), verify fileIndex matches
        if (existing.id.startsWith("tor_tx_")) {
            val suffixIdx = existing.id.substringAfterLast('_', missingDelimiterValue = "").toIntOrNull()
            if (suffixIdx != null && suffixIdx != expectedFileIndex) return false
        }
        // Verify source path identity matches (handles re-added torrents with same name)
        if (existing.sourcePath.isNotBlank() && expectedSourcePath.isNotBlank() &&
            existing.sourcePath != expectedSourcePath
        ) {
            return false
        }
        // Verify expected byte size matches when both are known (> 0)
        if (existing.totalBytes > 0L && expectedSizeBytes > 0L && existing.totalBytes != expectedSizeBytes) {
            return false
        }
        return true
    }
}
