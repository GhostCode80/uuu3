package com.example.protocol

import com.example.data.RemoteFile

/**
 * Classification of a remote TeraBox path collision discovered before upload,
 * during precreate/commit (errno=-8), or during a user-triggered Retry.
 */
enum class RemoteConflictKind(val label: String) {
    /** Confirmed remote file exists with 0 < remoteSize < localSize (partial/incomplete upload). */
    INCOMPLETE("Incomplete Remote"),

    /** Confirmed remote file exists with remoteSize == localSize (and matching or unavailable MD5). */
    IDENTICAL("Identical Remote"),

    /** Confirmed remote file exists and is larger than local or has a confirmed MD5 mismatch. */
    DIFFERENT("Different File"),

    /** Remote metadata could not be reliably determined (API/network/auth error or invalid size). */
    UNCERTAIN("Uncertain Conflict");

    val isEligibleForAutoReplace: Boolean
        get() = this == INCOMPLETE
}

/**
 * Active in-flight action phase displayed inline on a conflicted/failed upload card.
 */
enum class ConflictActionPhase(val loadingLabel: String) {
    IDLE(""),
    RESOLVING("Resolving Conflict..."),
    DELETING_REMOTE("Deleting Remote File..."),
    RETRYING("Retrying Upload..."),
    SKIPPING_VERIFY("Verifying Remote File...")
}

/**
 * Structured metadata describing a remote duplicate or conflict without requiring a Room schema migration.
 */
data class RemoteConflictInfo(
    val kind: RemoteConflictKind,
    val remotePath: String,
    val localSize: Long,
    val remoteSize: Long,
    val localMd5: String = "",
    val remoteMd5: String = "",
    val reason: String = "",
    val canDeleteRemote: Boolean = kind != RemoteConflictKind.UNCERTAIN,
    val detectedAtMs: Long = System.currentTimeMillis()
) {
    /**
     * True ONLY when remote and local byte sizes match AND both hashes are valid
     * 32-character hexadecimal MD5 checksums that match exactly.
     * SIZE_MATCH_ONLY, missing MD5, invalid MD5, or mismatches ALWAYS return false.
     */
    val isAuthoritativelyVerifiedIdentical: Boolean
        get() {
            if (kind != RemoteConflictKind.IDENTICAL) return false
            if (localSize < 0L || remoteSize < 0L || localSize != remoteSize) return false
            val validLocal = TeraBoxVerification.sanitizeMd5Hex(localMd5)
            val validRemote = TeraBoxVerification.sanitizeMd5Hex(remoteMd5)
            return validLocal.isNotEmpty() && validRemote.isNotEmpty() && validLocal == validRemote
        }
    /**
     * Encodes a human-readable summary plus a compact machine-parseable suffix so conflict details
     * persist inside existing `transfers.errorMessage` across app restarts and process death.
     */
    fun toErrorMessage(): String {
        val safePath = remotePath.replace("|", "_").replace("]", "_")
        val summary = reason.ifBlank {
            when (kind) {
                RemoteConflictKind.INCOMPLETE -> "Incomplete remote file detected (remote ${remoteSize}B < local ${localSize}B)"
                RemoteConflictKind.IDENTICAL -> "Remote file matches local size (${remoteSize}B) — choose Replace or Skip & Verify"
                RemoteConflictKind.DIFFERENT -> if (remoteSize > localSize) {
                    "Different remote file is larger (remote ${remoteSize}B > local ${localSize}B)"
                } else {
                    "Different remote file checksum (MD5 mismatch)"
                }
                RemoteConflictKind.UNCERTAIN -> "Unable to verify remote metadata reliably — tap Retry to re-check"
            }
        }
        val deleteFlag = if (canDeleteRemote) "1" else "0"
        return "$summary [CONFLICT:${kind.name}|local=$localSize|remote=$remoteSize|del=$deleteFlag|lmd5=$localMd5|rmd5=$remoteMd5|path=$safePath]"
    }

    companion object {
        private val MARKER_REGEX = Regex("""\[CONFLICT:([A-Z_]+)\|([^]]*)]""")

        fun classify(
            remotePath: String,
            localSize: Long,
            remoteSize: Long,
            localMd5: String = "",
            remoteMd5: String = "",
            metadataError: String? = null,
            remoteConfirmedPresent: Boolean = true,
            reasonOverride: String = ""
        ): RemoteConflictInfo {
            if (!metadataError.isNullOrBlank() || !remoteConfirmedPresent) {
                return RemoteConflictInfo(
                    kind = RemoteConflictKind.UNCERTAIN,
                    remotePath = remotePath,
                    localSize = localSize,
                    remoteSize = remoteSize,
                    localMd5 = localMd5,
                    remoteMd5 = remoteMd5,
                    reason = reasonOverride.ifBlank { metadataError ?: "Remote metadata unavailable" },
                    canDeleteRemote = remoteConfirmedPresent
                )
            }
            if (remoteSize < 0L || (remoteSize == 0L && localSize > 0L)) {
                return RemoteConflictInfo(
                    kind = RemoteConflictKind.UNCERTAIN,
                    remotePath = remotePath,
                    localSize = localSize,
                    remoteSize = remoteSize,
                    localMd5 = localMd5,
                    remoteMd5 = remoteMd5,
                    reason = reasonOverride.ifBlank {
                        "Remote file size is unreliable (${remoteSize}B vs local ${localSize}B) — refusing to auto-delete"
                    },
                    canDeleteRemote = true
                )
            }
            if (remoteSize < localSize) {
                return RemoteConflictInfo(
                    kind = RemoteConflictKind.INCOMPLETE,
                    remotePath = remotePath,
                    localSize = localSize,
                    remoteSize = remoteSize,
                    localMd5 = localMd5,
                    remoteMd5 = remoteMd5,
                    reason = reasonOverride.ifBlank {
                        "Incomplete remote file (${remoteSize}B of ${localSize}B)"
                    },
                    canDeleteRemote = true
                )
            }
            if (remoteSize > localSize) {
                return RemoteConflictInfo(
                    kind = RemoteConflictKind.DIFFERENT,
                    remotePath = remotePath,
                    localSize = localSize,
                    remoteSize = remoteSize,
                    localMd5 = localMd5,
                    remoteMd5 = remoteMd5,
                    reason = reasonOverride.ifBlank {
                        "Different remote file is larger (remote ${remoteSize}B > local ${localSize}B)"
                    },
                    canDeleteRemote = true
                )
            }
            // remoteSize == localSize
            val normLocalMd5 = TeraBoxVerification.sanitizeMd5Hex(localMd5)
            val normRemoteMd5 = TeraBoxVerification.sanitizeMd5Hex(remoteMd5)
            val remoteHashInvalid = TeraBoxVerification.isInvalidNonHexHash(remoteMd5)
            return if (normLocalMd5.isNotEmpty() && normRemoteMd5.isNotEmpty() && normLocalMd5 != normRemoteMd5) {
                RemoteConflictInfo(
                    kind = RemoteConflictKind.DIFFERENT,
                    remotePath = remotePath,
                    localSize = localSize,
                    remoteSize = remoteSize,
                    localMd5 = normLocalMd5,
                    remoteMd5 = normRemoteMd5,
                    reason = reasonOverride.ifBlank {
                        "Same size (${remoteSize}B) but checksum differs (local=$normLocalMd5, remote=$normRemoteMd5)"
                    },
                    canDeleteRemote = true
                )
            } else {
                val matchNote = when {
                    normLocalMd5.isNotEmpty() && normRemoteMd5.isNotEmpty() ->
                        "VERIFIED_IDENTICAL: Exact size and valid MD5 match (${remoteSize}B) — choose Skip & Verify or Replace"
                    remoteHashInvalid ->
                        "SIZE_MATCH_ONLY: Exact size match (${remoteSize}B; server hash is non-MD5 format) — choose Skip & Verify or Replace"
                    else ->
                        "SIZE_MATCH_ONLY: Exact size match (${remoteSize}B; MD5 unavailable) — choose Skip & Verify or Replace"
                }
                RemoteConflictInfo(
                    kind = RemoteConflictKind.IDENTICAL,
                    remotePath = remotePath,
                    localSize = localSize,
                    remoteSize = remoteSize,
                    localMd5 = normLocalMd5,
                    remoteMd5 = normRemoteMd5,
                    reason = reasonOverride.ifBlank { matchNote },
                    canDeleteRemote = true
                )
            }
        }

        fun parseFromErrorMessage(
            errorMessage: String,
            fallbackRemotePath: String = "",
            fallbackLocalSize: Long = 0L
        ): RemoteConflictInfo? {
            if (errorMessage.isBlank()) return null
            val match = MARKER_REGEX.find(errorMessage)
            if (match != null) {
                val kind = runCatching { RemoteConflictKind.valueOf(match.groupValues[1]) }.getOrNull()
                    ?: return null
                val fields = match.groupValues[2]
                    .split('|')
                    .mapNotNull { entry ->
                        val idx = entry.indexOf('=')
                        if (idx <= 0) null else entry.substring(0, idx) to entry.substring(idx + 1)
                    }
                    .toMap()
                val summary = errorMessage.substringBefore(" [CONFLICT:").trim()
                val localSize = fields["local"]?.toLongOrNull() ?: fallbackLocalSize
                val remoteSize = fields["remote"]?.toLongOrNull() ?: -1L
                val canDelete = fields["del"]?.let { it == "1" } ?: (kind != RemoteConflictKind.UNCERTAIN)
                val path = fields["path"]?.takeIf { it.isNotBlank() } ?: fallbackRemotePath
                return RemoteConflictInfo(
                    kind = kind,
                    remotePath = path,
                    localSize = localSize,
                    remoteSize = remoteSize,
                    localMd5 = fields["lmd5"].orEmpty(),
                    remoteMd5 = fields["rmd5"].orEmpty(),
                    reason = summary,
                    canDeleteRemote = canDelete
                )
            }
            // Backwards compatibility for pre-existing REMOTE_CONFLICT error strings already stored in Room
            val lower = errorMessage.lowercase()
            if (lower.contains("remote path conflict") || lower.contains("remote md5 conflict") || lower.contains("errno=-8")) {
                val sizeMatch = Regex("""local=(\d+)B?,\s*remote=(-?\d+)B?""", RegexOption.IGNORE_CASE).find(errorMessage)
                val localSz = sizeMatch?.groupValues?.get(1)?.toLongOrNull() ?: fallbackLocalSize
                val remoteSz = sizeMatch?.groupValues?.get(2)?.toLongOrNull() ?: -1L
                val kind = when {
                    lower.contains("md5 conflict") -> RemoteConflictKind.DIFFERENT
                    remoteSz < 0L -> RemoteConflictKind.UNCERTAIN
                    localSz > 0L && remoteSz == 0L -> RemoteConflictKind.UNCERTAIN
                    remoteSz < localSz -> RemoteConflictKind.INCOMPLETE
                    remoteSz > localSz -> RemoteConflictKind.DIFFERENT
                    else -> RemoteConflictKind.IDENTICAL
                }
                return RemoteConflictInfo(
                    kind = kind,
                    remotePath = fallbackRemotePath,
                    localSize = localSz,
                    remoteSize = remoteSz,
                    reason = errorMessage,
                    canDeleteRemote = true
                )
            }
            return null
        }

        fun stripMarker(errorMessage: String): String {
            return errorMessage.replace(MARKER_REGEX, "").trim()
        }

        /**
         * Returns true ONLY when a failed/conflicted upload task has authoritative
         * VERIFIED_IDENTICAL metadata (exact size + matching valid 32-hex MD5).
         * Excludes SIZE_MATCH_ONLY, checksum mismatches, incomplete, and uncertain tasks.
         */
        fun isEligibleForBulkIdenticalVerify(
            status: com.example.data.TransferStatus,
            errorMessage: String,
            targetPath: String,
            totalBytes: Long,
            uiConflict: RemoteConflictInfo? = null
        ): Boolean {
            if (status != com.example.data.TransferStatus.FAILED) return false
            val info = uiConflict ?: parseFromErrorMessage(errorMessage, targetPath, totalBytes)
                ?: return false
            return info.isAuthoritativelyVerifiedIdentical
        }
    }
}

enum class IdenticalResolveTrigger(val tag: String) {
    AUTO_PRE_UPLOAD("auto_pre_upload"),
    AUTO_COMMIT_CONFLICT("auto_commit_conflict"),
    AUTO_RETRY("auto_retry"),
    MANUAL("manual"),
    BULK("bulk")
}

enum class IdenticalSourceType(val tag: String) {
    TORRENT_SANDBOX("TORRENT_SANDBOX"),
    LOCAL_VAULT("LOCAL_VAULT"),
    OTHER_SOURCE("OTHER_SOURCE")
}

sealed class SandboxCleanupOutcome {
    data class Deleted(val freedBytes: Long) : SandboxCleanupOutcome()
    data object Deferred : SandboxCleanupOutcome()
    data object NotApplicable : SandboxCleanupOutcome()
    data class Failed(val reason: String) : SandboxCleanupOutcome()
}

data class BulkVerifySummary(
    val verifiedCount: Int,
    val manualRequiredCount: Int,
    val cleanupFailedCount: Int,
    val freedSandboxBytes: Long,
    val localVaultCompletedCount: Int,
    val failedCount: Int
) {
    fun toUserSummary(): String {
        val freedMb = freedSandboxBytes / (1024L * 1024L)
        return when {
            verifiedCount == 0 && manualRequiredCount > 0 ->
                "0 files auto-verified. $manualRequiredCount require manual verification."
            verifiedCount == 0 && failedCount > 0 ->
                "Verification failed for $failedCount file${if (failedCount == 1) "" else "s"}."
            cleanupFailedCount > 0 ->
                "Verified $verifiedCount file${if (verifiedCount == 1) "" else "s"}. $cleanupFailedCount cleanup operation${if (cleanupFailedCount == 1) "" else "s"} failed."
            manualRequiredCount > 0 ->
                "Verified $verifiedCount file${if (verifiedCount == 1) "" else "s"}. $manualRequiredCount require manual verification."
            freedSandboxBytes > 0L -> {
                val spaceLabel = if (freedMb > 0L) "$freedMb MB" else "${freedSandboxBytes} B"
                "Verified $verifiedCount identical file${if (verifiedCount == 1) "" else "s"} & freed $spaceLabel of sandbox space"
            }
            else ->
                "Verified $verifiedCount identical file${if (verifiedCount == 1) "" else "s"}"
        }
    }
}

/**
 * Live per-transfer conflict UI state kept in memory and exposed via StateFlow.
 */
data class ConflictTaskUiState(
    val transferId: String,
    val phase: ConflictActionPhase = ConflictActionPhase.IDLE,
    val conflict: RemoteConflictInfo? = null,
    val feedbackMessage: String = "",
    val feedbackIsError: Boolean = false,
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    val isBusy: Boolean get() = phase != ConflictActionPhase.IDLE
}

/**
 * Result of deleting a remote file on an asynchronous cloud endpoint (TeraBox async=2)
 * followed by independent `/api/list` disappearance verification.
 */
sealed class RemoteDeleteVerification {
    data object ConfirmedDeleted : RemoteDeleteVerification()
    data object StillPresent : RemoteDeleteVerification()
    data class Failed(
        val errno: Int? = null,
        val message: String,
        val isAuthError: Boolean = false
    ) : RemoteDeleteVerification()
}

/**
 * Result returned by the conflict resolution coordinator to UI / tests.
 */
sealed class ConflictResolutionResult {
    data class ReplacedAndQueued(val message: String) : ConflictResolutionResult()
    data class RemoteDeleted(val message: String) : ConflictResolutionResult()
    data class SkippedAndVerified(
        val message: String,
        val freedBytes: Long = 0L,
        val sourceType: String = "",
        val verificationState: String = "",
        val cleanupResult: String = "",
        val cleanupFailed: Boolean = false,
        val alreadyCompleted: Boolean = false
    ) : ConflictResolutionResult()
    data class RetryQueued(val message: String) : ConflictResolutionResult()
    data class ConflictDetected(val info: RemoteConflictInfo) : ConflictResolutionResult()
    data class Error(val message: String, val isAuthError: Boolean = false) : ConflictResolutionResult()
}

/**
 * Abstraction over TeraBox's remote conflict operations so both production code and
 * deterministic JVM/Robolectric tests share the exact same resolution workflow.
 */
interface RemoteConflictOperations {
    suspend fun lookupRemoteFile(fullPath: String): Pair<Int, RemoteFile?>
    suspend fun deleteRemoteFileAndVerify(
        fullPath: String,
        maxPolls: Int = 5,
        initialDelayMs: Long = 350L
    ): RemoteDeleteVerification
    suspend fun invalidateCachesForFile(fullPath: String)
    fun describeError(errno: Int): String = "Cloud API error (errno=$errno)"
    fun isAuthErrno(errno: Int): Boolean = errno == -6 || errno == 101 || errno == 102 || errno == 103
}
