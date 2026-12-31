package com.example.protocol

import org.json.JSONObject

/**
 * Explicit remote verification outcomes for TeraBox uploads and conflict checks.
 * Never conflates missing/obfuscated server metadata with a content mismatch, and never
 * claims [VERIFIED_IDENTICAL] based solely on matching byte sizes.
 */
enum class RemoteVerificationState {
    /** Exact size match AND valid 32-hex MD5 checksum match verified against local file. */
    VERIFIED_IDENTICAL,

    /** Upload/merge just completed with server errno=0 and exact size confirmed via /api/list (content MD5 unavailable from API). */
    VERIFIED_UPLOADED,

    /** Pre-existing remote file matches local byte size, but valid 32-hex MD5 is unavailable from /api/list. */
    SIZE_MATCH_ONLY,

    /** Both local and remote hashes are valid 32-hex MD5 values and they differ. */
    CHECKSUM_MISMATCH,

    /** Server omitted size/checksum, returned null/negative, returned non-hex hash, or returned size=0 for a non-zero local file. */
    METADATA_UNAVAILABLE,

    /** Remote file is not yet visible in /api/list (possible async indexing lag after merge/delete). */
    VERIFICATION_PENDING,

    /** Parent folder or remote file does not exist yet on TeraBox (errno=-9) — safe to create folder and upload. */
    REMOTE_NOT_FOUND,

    /** Remote list API failed or confirmed a non-zero size mismatch against local bytes. */
    VERIFICATION_FAILED
}

data class RemoteVerificationResult(
    val state: RemoteVerificationState,
    val reason: String,
    val serverSize: Long = -1L,
    val serverMd5: String = "",
    val canDeleteLocal: Boolean = false,
    val isConfirmedMatch: Boolean = false,
    val md5WasInvalidFormat: Boolean = false
)

/**
 * Strict, unit-testable parser and evaluator for TeraBox file size and MD5 metadata.
 */
object TeraBoxVerification {
    private val HEX_MD5_REGEX = Regex("^[0-9a-f]{32}$")
    const val EMPTY_FILE_MD5 = "d41d8cd98f00b204e9800998ecf8427e"

    /**
     * Returns true ONLY when [raw] is a conventional 32-character hexadecimal MD5 string.
     * Rejects TeraBox's obfuscated/non-hex hash representations (e.g. containing 'h' or other non-hex chars).
     */
    fun isValidMd5Hex(raw: String?): Boolean {
        if (raw.isNullOrBlank()) return false
        return HEX_MD5_REGEX.matches(raw.trim().lowercase())
    }

    /**
     * Returns normalized lowercase 32-hex MD5 or empty string if missing, null, or non-hex.
     */
    fun sanitizeMd5Hex(raw: String?): String {
        val norm = raw?.trim()?.lowercase().orEmpty()
        return if (HEX_MD5_REGEX.matches(norm)) norm else ""
    }

    /**
     * Parses a JSON byte-size field while distinguishing missing, null, malformed, and negative
     * values (all returned as `null`) from an explicit valid numeric `0` (returned as `0L`).
     */
    fun parseServerSize(json: JSONObject, key: String = "size"): Long? {
        if (!json.has(key) || json.isNull(key)) return null
        val raw = json.opt(key) ?: return null
        val parsed = when (raw) {
            is Number -> raw.toLong()
            is String -> raw.trim().toLongOrNull()
            else -> null
        } ?: return null
        return if (parsed >= 0L) parsed else null
    }

    /**
     * Extracts a valid 32-hex MD5 from TeraBox JSON metadata if present.
     * Checks `md5` and `content_md5`; never accepts undocumented/non-hex strings as MD5.
     */
    fun parseRemoteMd5(json: JSONObject): String {
        val primary = if (json.has("md5") && !json.isNull("md5")) json.optString("md5") else ""
        val validPrimary = sanitizeMd5Hex(primary)
        if (validPrimary.isNotEmpty()) return validPrimary
        val contentMd5 = if (json.has("content_md5") && !json.isNull("content_md5")) json.optString("content_md5") else ""
        return sanitizeMd5Hex(contentMd5)
    }

    /**
     * Evaluates whether a raw remote MD5 string was populated with a non-empty, non-hex hash format.
     */
    fun isInvalidNonHexHash(raw: String?): Boolean {
        val norm = raw?.trim()?.lowercase().orEmpty()
        return norm.isNotEmpty() && !HEX_MD5_REGEX.matches(norm)
    }

    /**
     * Evaluates remote verification strictly using actual API metadata capabilities.
     */
    fun evaluate(
        expectedLocalSize: Long,
        localMd5: String,
        serverSizePresent: Boolean,
        serverSize: Long,
        serverMd5Raw: String,
        remoteEntryExists: Boolean = true,
        listErrno: Int = 0,
        isFreshPostUpload: Boolean = false
    ): RemoteVerificationResult {
        val invalidHash = isInvalidNonHexHash(serverMd5Raw)
        val validServerMd5 = sanitizeMd5Hex(serverMd5Raw)
        val validLocalMd5 = sanitizeMd5Hex(localMd5)

        if (listErrno == -9) {
            return RemoteVerificationResult(
                state = RemoteVerificationState.REMOTE_NOT_FOUND,
                reason = "Folder does not exist yet on TeraBox (errno=-9) — safe to create and upload",
                serverSize = -1L,
                serverMd5 = "",
                canDeleteLocal = false,
                isConfirmedMatch = false,
                md5WasInvalidFormat = false
            )
        }

        if (listErrno != 0) {
            return RemoteVerificationResult(
                state = RemoteVerificationState.VERIFICATION_FAILED,
                reason = "Remote /api/list failed (errno=$listErrno)",
                serverSize = serverSize,
                serverMd5 = validServerMd5,
                canDeleteLocal = false,
                isConfirmedMatch = false,
                md5WasInvalidFormat = invalidHash
            )
        }

        if (!remoteEntryExists) {
            return RemoteVerificationResult(
                state = RemoteVerificationState.VERIFICATION_PENDING,
                reason = "Remote entry not yet visible in /api/list",
                serverSize = -1L,
                serverMd5 = validServerMd5,
                canDeleteLocal = false,
                isConfirmedMatch = false,
                md5WasInvalidFormat = invalidHash
            )
        }

        // Missing, null, negative, or suspicious zero size for a non-zero local file -> METADATA_UNAVAILABLE (NOT mismatch!)
        if (!serverSizePresent || serverSize < 0L || (serverSize == 0L && expectedLocalSize > 0L)) {
            return RemoteVerificationResult(
                state = RemoteVerificationState.METADATA_UNAVAILABLE,
                reason = when {
                    !serverSizePresent -> "Remote size field missing or null (local=${expectedLocalSize}B)"
                    serverSize == 0L && expectedLocalSize > 0L -> "Remote reported size=0 for non-zero local file (${expectedLocalSize}B) — metadata unavailable"
                    else -> "Remote size invalid (${serverSize}B vs local=${expectedLocalSize}B)"
                },
                serverSize = serverSize,
                serverMd5 = validServerMd5,
                canDeleteLocal = false,
                isConfirmedMatch = false,
                md5WasInvalidFormat = invalidHash
            )
        }

        // Non-zero size mismatch
        if (serverSize != expectedLocalSize) {
            return RemoteVerificationResult(
                state = RemoteVerificationState.VERIFICATION_FAILED,
                reason = "Remote size mismatch (server=${serverSize}B local=${expectedLocalSize}B)",
                serverSize = serverSize,
                serverMd5 = validServerMd5,
                canDeleteLocal = false,
                isConfirmedMatch = false,
                md5WasInvalidFormat = invalidHash
            )
        }

        // Exact size match (including valid 0-byte local == 0-byte remote!)
        if (validLocalMd5.isNotEmpty() && validServerMd5.isNotEmpty()) {
            return if (validLocalMd5 == validServerMd5) {
                RemoteVerificationResult(
                    state = RemoteVerificationState.VERIFIED_IDENTICAL,
                    reason = "Exact size (${serverSize}B) and valid MD5 match ($validServerMd5)",
                    serverSize = serverSize,
                    serverMd5 = validServerMd5,
                    canDeleteLocal = true,
                    isConfirmedMatch = true,
                    md5WasInvalidFormat = false
                )
            } else {
                RemoteVerificationResult(
                    state = RemoteVerificationState.CHECKSUM_MISMATCH,
                    reason = "MD5 mismatch (server=$validServerMd5 local=$validLocalMd5)",
                    serverSize = serverSize,
                    serverMd5 = validServerMd5,
                    canDeleteLocal = false,
                    isConfirmedMatch = false,
                    md5WasInvalidFormat = false
                )
            }
        }

        // Exact size match without reliable 32-hex MD5 comparison
        val hashNote = if (invalidHash) {
            "server hash is non-MD5 format — ignored"
        } else {
            "valid MD5 unavailable from /api/list"
        }
        return if (isFreshPostUpload) {
            RemoteVerificationResult(
                state = RemoteVerificationState.VERIFIED_UPLOADED,
                reason = "Fresh upload confirmed at ${serverSize}B via /api/list ($hashNote)",
                serverSize = serverSize,
                serverMd5 = validServerMd5,
                canDeleteLocal = true,
                isConfirmedMatch = true,
                md5WasInvalidFormat = invalidHash
            )
        } else {
            RemoteVerificationResult(
                state = RemoteVerificationState.SIZE_MATCH_ONLY,
                reason = "Size matches (${serverSize}B) only — content identity unverified ($hashNote)",
                serverSize = serverSize,
                serverMd5 = validServerMd5,
                canDeleteLocal = false,
                isConfirmedMatch = false,
                md5WasInvalidFormat = invalidHash
            )
        }
    }
}
