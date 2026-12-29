package com.example.protocol

import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

data class PrecreateSessionInfo(
    val uploadId: String,
    val workingHost: String,
    val returnType: Int,
    val missingBlockIndices: Set<Int>,
    val isRapidUploadHit: Boolean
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

    private val createdAtBySessionKey = ConcurrentHashMap<String, Long>()
    private const val MAX_TRACKED_SESSIONS = 256

    private fun key(driveId: String, remotePath: String, uploadId: String): String =
        "$driveId|${remotePath.lowercase()}|$uploadId"

    /**
     * Encodes the immutable `/api/precreate` creation timestamp into the checkpoint's
     * `workingHost` field as a URL fragment (`#precreate_ts=<epochMs>`).
     *
     * This keeps the original timestamp atomically persisted in the existing Room
     * `upload_checkpoints` row with zero schema migration, immune to chunk `updatedAtMs`
     * overwrites and surviving process death / device reboot.
     */
    fun encodeWorkingHostWithCreatedAt(rawHost: String, createdAtMs: Long): String {
        val cleanHost = stripSessionMetadata(rawHost)
        if (cleanHost.isBlank() || createdAtMs <= 0L) return cleanHost
        return "$cleanHost$PRECREATE_TS_MARKER$createdAtMs"
    }

    /**
     * Removes any embedded `#precreate_ts=<epochMs>` fragment before issuing HTTP requests.
     */
    fun stripSessionMetadata(workingHost: String): String {
        val idx = workingHost.indexOf(PRECREATE_TS_MARKER)
        return if (idx >= 0) workingHost.substring(0, idx) else workingHost
    }

    /**
     * Decodes the persisted `/api/precreate` creation timestamp from `workingHost`, or null
     * if this is a legacy checkpoint created before persistent tracking was added.
     */
    fun decodeSessionCreatedAtMs(workingHost: String): Long? {
        val idx = workingHost.indexOf(PRECREATE_TS_MARKER)
        if (idx < 0) return null
        val raw = workingHost.substring(idx + PRECREATE_TS_MARKER.length).substringBefore('#').trim()
        return raw.toLongOrNull()?.takeIf { it > 0L }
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
        val missing = if (isRapid) {
            emptySet()
        } else {
            val arr = preJson.optJSONArray("block_list")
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
            isRapidUploadHit = isRapid
        )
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
