package com.example.protocol

import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

data class PrecreateSessionInfo(
    val uploadId: String,
    val workingHost: String,
    val returnType: Int,
    val missingBlockIndices: Set<Int>,
    val isRapidUploadHit: Boolean,
    val hasExplicitBlockList: Boolean = false
) {
    /**
     * Returns true when `/api/precreate` reports that ALL chunks are already cached on TeraBox
     * (either `return_type == 2` or an explicitly empty `block_list` array with `errno == 0`).
     */
    fun canSkipChunkUploads(): Boolean = isRapidUploadHit
}

/**
 * Tracks the true creation timestamp of TeraBox `/api/precreate` upload sessions independently
 * of chunk `updatedAtMs` timestamps.
 *
 * Why: Chunk checkpoints overwrite `updatedAtMs` on every chunk, so a slow >10-minute upload
 * would falsely look "fresh" and send an expired `uploadid` to `MERGE_CREATE`, causing `errno=31355`.
 */
object TeraBoxSessionTracker {
    const val DEFAULT_MAX_SESSION_AGE_MS = 10 * 60 * 1000L
    private const val PRECREATE_TS_MARKER = "#precreate_ts="
    private const val SOURCE_FP_MARKER = "#src_fp="
    private const val ACK_CHUNKS_MARKER = "#ack="

    private val createdAtBySessionKey = ConcurrentHashMap<String, Long>()
    private const val MAX_TRACKED_SESSIONS = 256

    private fun key(driveId: String, remotePath: String, uploadId: String): String =
        "$driveId|${remotePath.lowercase()}|$uploadId"

    /**
     * Encodes immutable `/api/precreate` creation timestamp, optional SAF source identity
     * fingerprint (`#src_fp=<hex>`), and optional confirmed server-acknowledged chunk indices
     * (`#ack=<ranges>`) into `UploadCheckpointEntity.workingHost` as URL fragments.
     *
     * Keeps all recovery metadata atomically persisted in Room with zero schema migration,
     * immune to chunk `updatedAtMs` overwrites and surviving process death / device reboot.
     */
    fun encodeWorkingHostMetadata(
        rawHost: String,
        createdAtMs: Long,
        sourceFingerprint: String = "",
        acknowledgedChunks: Set<Int> = emptySet()
    ): String {
        val cleanHost = stripSessionMetadata(rawHost)
        if (cleanHost.isBlank()) return cleanHost
        val sb = StringBuilder(cleanHost)
        if (createdAtMs > 0L) {
            sb.append(PRECREATE_TS_MARKER).append(createdAtMs)
        }
        val normFp = sourceFingerprint.trim().lowercase()
        if (normFp.isNotEmpty()) {
            sb.append(SOURCE_FP_MARKER).append(normFp)
        }
        if (acknowledgedChunks.isNotEmpty()) {
            sb.append(ACK_CHUNKS_MARKER).append(encodeChunkRanges(acknowledgedChunks))
        }
        return sb.toString()
    }

    /**
     * Backwards-compatible wrapper that encodes only the `/api/precreate` creation timestamp.
     */
    fun encodeWorkingHostWithCreatedAt(rawHost: String, createdAtMs: Long): String =
        encodeWorkingHostMetadata(rawHost = rawHost, createdAtMs = createdAtMs)

    /**
     * Removes any embedded `#...` session/source/ack metadata fragments before HTTP requests.
     */
    fun stripSessionMetadata(workingHost: String): String {
        val idx = workingHost.indexOf('#')
        return if (idx >= 0) workingHost.substring(0, idx) else workingHost
    }

    /**
     * Decodes the persisted `/api/precreate` creation timestamp from `workingHost`, or null
     * if this is a legacy checkpoint created before persistent tracking was added.
     */
    fun decodeSessionCreatedAtMs(workingHost: String): Long? {
        val raw = extractFragmentValue(workingHost, PRECREATE_TS_MARKER) ?: return null
        return raw.toLongOrNull()?.takeIf { it > 0L }
    }

    /**
     * Decodes the persisted source document identity fingerprint (`#src_fp=`), or empty string
     * if missing or malformed (must be 8–64 lowercase hex characters).
     */
    fun decodeSourceFingerprint(workingHost: String): String {
        val raw = extractFragmentValue(workingHost, SOURCE_FP_MARKER)?.lowercase() ?: return ""
        return if (HEX_FP_REGEX.matches(raw)) raw else ""
    }

    /**
     * Decodes persisted server-acknowledged chunk indices (`#ack=0-3,5`).
     * Rejects malformed, negative, reversed, or oversized ranges safely (returns empty set).
     */
    fun decodeAcknowledgedChunks(workingHost: String): Set<Int> {
        val raw = extractFragmentValue(workingHost, ACK_CHUNKS_MARKER).orEmpty()
        return decodeChunkRanges(raw)
    }

    private val HEX_FP_REGEX = Regex("^[0-9a-f]{8,64}$")

    private fun extractFragmentValue(workingHost: String, marker: String): String? {
        val idx = workingHost.indexOf(marker)
        if (idx < 0) return null
        return workingHost.substring(idx + marker.length).substringBefore('#').trim().takeIf { it.isNotEmpty() }
    }

    internal fun encodeChunkRanges(indices: Set<Int>): String {
        val sorted = indices
            .filter { it in 0 until UploadCheckpointSidecarStore.LEGACY_V1_MAX_CHUNKS }
            .sorted()
        if (sorted.isEmpty()) return ""
        val parts = mutableListOf<String>()
        var rangeStart = sorted[0]
        var rangeEnd = sorted[0]
        for (i in 1 until sorted.size) {
            val v = sorted[i]
            if (v == rangeEnd + 1) {
                rangeEnd = v
            } else {
                parts.add(if (rangeStart == rangeEnd) "$rangeStart" else "$rangeStart-$rangeEnd")
                rangeStart = v
                rangeEnd = v
            }
        }
        parts.add(if (rangeStart == rangeEnd) "$rangeStart" else "$rangeStart-$rangeEnd")
        return parts.joinToString(",")
    }

    internal fun decodeChunkRanges(raw: String): Set<Int> {
        if (raw.isBlank() || raw.length > 16_384) return emptySet()
        val result = linkedSetOf<Int>()
        for (part in raw.split(',')) {
            val trimmed = part.trim()
            if (trimmed.isEmpty()) return emptySet() // malformed trailing/double comma
            val dash = trimmed.indexOf('-')
            if (dash > 0) {
                val startStr = trimmed.substring(0, dash)
                val endStr = trimmed.substring(dash + 1)
                val start = startStr.toIntOrNull() ?: return emptySet()
                val end = endStr.toIntOrNull() ?: return emptySet()
                if (start < 0 || end < start || end >= UploadCheckpointSidecarStore.LEGACY_V1_MAX_CHUNKS) {
                    return emptySet()
                }
                for (idx in start..end) {
                    result.add(idx)
                    if (result.size > UploadCheckpointSidecarStore.LEGACY_V1_MAX_CHUNKS) return emptySet()
                }
            } else {
                val idx = trimmed.toIntOrNull() ?: return emptySet()
                if (idx !in 0 until UploadCheckpointSidecarStore.LEGACY_V1_MAX_CHUNKS) return emptySet()
                result.add(idx)
                if (result.size > UploadCheckpointSidecarStore.LEGACY_V1_MAX_CHUNKS) return emptySet()
            }
        }
        return result
    }

    /**
     * Resolves the authoritative `/api/precreate` creation timestamp for a checkpoint row:
     * 1. In-memory tracker (fastest path within the same process)
     * 2. Persisted `#precreate_ts=` fragment from `UploadCheckpointEntity.workingHost` (survives kill/reboot)
     * 3. Legacy fallback to `updatedAtMs` only when neither (1) nor (2) exists.
     */
    fun resolveCheckpointSessionCreatedAtMs(
        workingHost: String,
        driveId: String,
        remotePath: String,
        uploadId: String,
        fallbackUpdatedAtMs: Long? = null
    ): Long? {
        val inMemory = getSessionCreatedAtMs(driveId, remotePath, uploadId)
        if (inMemory != null && inMemory > 0L) return inMemory
        val persisted = decodeSessionCreatedAtMs(workingHost)
        if (persisted != null && persisted > 0L) {
            recordSessionCreated(driveId, remotePath, uploadId, persisted)
            return persisted
        }
        return fallbackUpdatedAtMs?.takeIf { it > 0L }
    }

    fun recordSessionCreated(
        driveId: String,
        remotePath: String,
        uploadId: String,
        createdAtMs: Long = System.currentTimeMillis()
    ) {
        if (uploadId.isBlank() || createdAtMs <= 0L) return
        if (createdAtBySessionKey.size >= MAX_TRACKED_SESSIONS) {
            val cutoff = createdAtMs - (60 * 60 * 1000L)
            createdAtBySessionKey.entries.removeIf { it.value < cutoff }
        }
        createdAtBySessionKey[key(driveId, remotePath, uploadId)] = createdAtMs
    }

    fun getSessionCreatedAtMs(
        driveId: String,
        remotePath: String,
        uploadId: String
    ): Long? {
        if (uploadId.isBlank()) return null
        return createdAtBySessionKey[key(driveId, remotePath, uploadId)]
    }

    fun removeSession(driveId: String, remotePath: String, uploadId: String) {
        if (uploadId.isBlank()) return
        createdAtBySessionKey.remove(key(driveId, remotePath, uploadId))
    }

    /**
     * Invalidates every tracked upload session for a given `(driveId, remotePath)` pair
     * (used during Replace so stale sessions can never merge into a replacement file).
     */
    fun invalidatePath(driveId: String, remotePath: String) {
        val prefix = "$driveId|${remotePath.lowercase()}|"
        createdAtBySessionKey.keys.removeIf { it.startsWith(prefix) }
    }

    fun clearAllForTests() {
        createdAtBySessionKey.clear()
    }

    fun sessionAgeMs(sessionCreatedAtMs: Long, nowMs: Long = System.currentTimeMillis()): Long =
        (nowMs - sessionCreatedAtMs).coerceAtLeast(0L)

    fun isSessionValidForMerge(
        sessionCreatedAtMs: Long?,
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = DEFAULT_MAX_SESSION_AGE_MS
    ): Boolean {
        if (maxAgeMs <= 0L) return false
        if (sessionCreatedAtMs == null || sessionCreatedAtMs <= 0L) return false
        val age = nowMs - sessionCreatedAtMs
        return age in 0L..maxAgeMs
    }

    /**
     * Parses `/api/precreate` JSON response for `return_type == 2` (rapid upload hit) and
     * `block_list` (server-reported missing chunk indices requiring upload).
     *
     * Note: If the response omits `block_list` entirely, all chunks `[0 until totalChunks]`
     * are conservatively treated as missing unless `return_type == 2`.
     */
    fun parsePrecreateSessionInfo(
        preJson: JSONObject,
        workingHost: String,
        totalChunks: Int
    ): PrecreateSessionInfo {
        val uploadId = preJson.optString("uploadid")
        val returnType = preJson.optInt("return_type", 1)
        val isRapid = returnType == 2
        val arr = preJson.optJSONArray("block_list")
        val hasExplicit = isRapid || arr != null
        val missing = if (isRapid) {
            emptySet()
        } else {
            if (arr == null) {
                (0 until totalChunks).toSet()
            } else {
                buildSet {
                    for (i in 0 until arr.length()) {
                        val idx = arr.optInt(i, -1)
                        if (idx in 0 until totalChunks) add(idx)
                    }
                }
            }
        }
        return PrecreateSessionInfo(
            uploadId = uploadId,
            workingHost = workingHost,
            returnType = returnType,
            missingBlockIndices = missing,
            isRapidUploadHit = isRapid,
            hasExplicitBlockList = hasExplicit
        )
    }

    /**
     * Returns true ONLY when the server explicitly returned a `block_list` (or `return_type == 2`)
     * confirming that [chunkIndex] is already stored on the server. Never guesses on omitted lists.
     */
    fun isChunkConfirmedOnServer(
        chunkIndex: Int,
        sessionInfo: PrecreateSessionInfo?
    ): Boolean {
        if (sessionInfo == null) return false
        if (sessionInfo.isRapidUploadHit) return true
        return sessionInfo.hasExplicitBlockList && chunkIndex !in sessionInfo.missingBlockIndices
    }

    /**
     * Returns true when a server `block_list` array explicitly identifies which chunks to upload
     * (either empty for all-cached, or a subset of `0 until totalChunks`).
     */
    fun shouldUploadChunk(
        chunkIndex: Int,
        sessionInfo: PrecreateSessionInfo?
    ): Boolean {
        if (sessionInfo == null) return true
        if (sessionInfo.isRapidUploadHit) return false
        return chunkIndex in sessionInfo.missingBlockIndices
    }
}
