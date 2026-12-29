package com.example.diagnostics

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * Canonical versioned schema, event taxonomy, correlation ID generator, salted privacy hasher,
 * secret/PII redactor, and separated transfer-metric counters for UK Uploader 2.
 *
 * Extends the existing [BlackBoxLogger] infrastructure — does NOT introduce a competing logger
 * or any Room schema changes.
 */
object DiagnosticSchema {
    const val EVENT_SCHEMA_VERSION = 2
    const val BUNDLE_SCHEMA_VERSION = 1
    const val ROOM_SCHEMA_VERSION = 10

    val ALLOWED_RETENTION_MB: List<Int> = listOf(15, 30, 50)
    const val DEFAULT_RETENTION_MB = 15
    const val MAX_SINGLE_LOG_FILE_BYTES = 2L * 1024L * 1024L // 2 MB rolled segments
}

enum class DiagnosticSeverity(val priority: Int, val tag: String) {
    DEBUG(10, "DEBUG"),
    INFO(20, "INFO"),
    WARN(30, "WARN"),
    ERROR(40, "ERROR"),
    CRITICAL(50, "CRITICAL");

    fun toBlackBoxLevel(): BlackBoxLevel = when (this) {
        DEBUG -> BlackBoxLevel.DEBUG
        INFO -> BlackBoxLevel.INFO
        WARN -> BlackBoxLevel.WARN
        ERROR -> BlackBoxLevel.ERROR
        CRITICAL -> BlackBoxLevel.CRASH
    }

    companion object {
        fun fromBlackBoxLevel(level: BlackBoxLevel): DiagnosticSeverity = when (level) {
            BlackBoxLevel.DEBUG -> DEBUG
            BlackBoxLevel.INFO -> INFO
            BlackBoxLevel.WARN -> WARN
            BlackBoxLevel.ERROR -> ERROR
            BlackBoxLevel.CRASH -> CRITICAL
        }

        fun fromStored(raw: String?): DiagnosticSeverity =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: INFO
    }
}

enum class DiagnosticOutcome(val tag: String) {
    STARTED("STARTED"),
    SUCCESS("SUCCESS"),
    FAILURE("FAILURE"),
    PAUSED("PAUSED"),
    RESUMED("RESUMED"),
    RETRY("RETRY"),
    SKIPPED("SKIPPED"),
    CANCELLED("CANCELLED"),
    BLOCKED("BLOCKED"),
    RECOVERED("RECOVERED"),
    UPDATED("UPDATED")
}

/**
 * Canonical event names across every subsystem of UK Uploader 2.
 */
object DiagnosticEventNames {
    // A. Application Lifecycle
    const val APP_PROCESS_STARTED = "APP_PROCESS_STARTED"
    const val APP_PROCESS_STOPPING = "APP_PROCESS_STOPPING"
    const val APP_FOREGROUND = "APP_FOREGROUND"
    const val APP_BACKGROUND = "APP_BACKGROUND"
    const val APP_RECOVERED_AFTER_CRASH = "APP_RECOVERED_AFTER_CRASH"
    const val APP_CONFIGURATION_LOADED = "APP_CONFIGURATION_LOADED"
    const val APP_CONFIGURATION_SAVE_FAILED = "APP_CONFIGURATION_SAVE_FAILED"
    const val APP_DATABASE_OPENED = "APP_DATABASE_OPENED"
    const val APP_DATABASE_ERROR = "APP_DATABASE_ERROR"
    const val APP_STORAGE_CHECK = "APP_STORAGE_CHECK"
    const val APP_PERMISSION_GRANTED = "APP_PERMISSION_GRANTED"
    const val APP_PERMISSION_DENIED = "APP_PERMISSION_DENIED"
    const val APP_PERMISSION_REVOKED = "APP_PERMISSION_REVOKED"
    const val APP_UNCAUGHT_EXCEPTION = "APP_UNCAUGHT_EXCEPTION"
    const val APP_MEMORY_TRIM = "APP_MEMORY_TRIM"
    const val APP_LOW_MEMORY_WARNING = "APP_LOW_MEMORY_WARNING"

    // B. Torrent Download Engine
    const val TORRENT_ADDED = "TORRENT_ADDED"
    const val TORRENT_METADATA_RECEIVED = "TORRENT_METADATA_RECEIVED"
    const val TORRENT_START_REQUESTED = "TORRENT_START_REQUESTED"
    const val TORRENT_STARTED = "TORRENT_STARTED"
    const val TORRENT_PAUSED = "TORRENT_PAUSED"
    const val TORRENT_RESUMED = "TORRENT_RESUMED"
    const val TORRENT_REMOVED = "TORRENT_REMOVED"
    const val TORRENT_COMPLETED = "TORRENT_COMPLETED"
    const val TORRENT_HASH_CHECK_STARTED = "TORRENT_HASH_CHECK_STARTED"
    const val TORRENT_HASH_CHECK_COMPLETED = "TORRENT_HASH_CHECK_COMPLETED"
    const val TORRENT_HASH_CHECK_FAILED = "TORRENT_HASH_CHECK_FAILED"
    const val TORRENT_STATE_CHANGED = "TORRENT_STATE_CHANGED"
    const val TORRENT_PEER_COUNT_CHANGED = "TORRENT_PEER_COUNT_CHANGED"
    const val TORRENT_SEED_COUNT_CHANGED = "TORRENT_SEED_COUNT_CHANGED"
    const val TORRENT_TRACKER_ANNOUNCE_STARTED = "TORRENT_TRACKER_ANNOUNCE_STARTED"
    const val TORRENT_TRACKER_ANNOUNCE_RESULT = "TORRENT_TRACKER_ANNOUNCE_RESULT"
    const val TORRENT_TRACKER_ERROR = "TORRENT_TRACKER_ERROR"
    const val TORRENT_DHT_STATUS = "TORRENT_DHT_STATUS"
    const val TORRENT_DOWNLOAD_RATE_CHANGED = "TORRENT_DOWNLOAD_RATE_CHANGED"
    const val TORRENT_UPLOAD_RATE_CHANGED = "TORRENT_UPLOAD_RATE_CHANGED"
    const val TORRENT_STALL_DETECTED = "TORRENT_STALL_DETECTED"
    const val TORRENT_WATCHDOG_RESTART = "TORRENT_WATCHDOG_RESTART"
    const val TORRENT_WATCHDOG_BACKOFF = "TORRENT_WATCHDOG_BACKOFF"
    const val TORRENT_FILE_PRIORITY_CHANGED = "TORRENT_FILE_PRIORITY_CHANGED"
    const val TORRENT_STORAGE_ERROR = "TORRENT_STORAGE_ERROR"

    // C. Torrent Resume & Recovery
    const val FASTRESUME_SAVE_STARTED = "FASTRESUME_SAVE_STARTED"
    const val FASTRESUME_SAVE_COMPLETED = "FASTRESUME_SAVE_COMPLETED"
    const val FASTRESUME_SAVE_FAILED = "FASTRESUME_SAVE_FAILED"
    const val FASTRESUME_LOAD_STARTED = "FASTRESUME_LOAD_STARTED"
    const val FASTRESUME_LOAD_COMPLETED = "FASTRESUME_LOAD_COMPLETED"
    const val FASTRESUME_LOAD_FAILED = "FASTRESUME_LOAD_FAILED"
    const val FASTRESUME_VALIDATION_FAILED = "FASTRESUME_VALIDATION_FAILED"
    const val FASTRESUME_BACKUP_RESTORED = "FASTRESUME_BACKUP_RESTORED"
    const val FASTRESUME_TEMP_FILE_CLEANED = "FASTRESUME_TEMP_FILE_CLEANED"
    const val TORRENT_TIMEOUT_DETECTED = "TORRENT_TIMEOUT_DETECTED"
    const val TORRENT_TIMEOUT_MARKER_PERSISTED = "TORRENT_TIMEOUT_MARKER_PERSISTED"
    const val TORRENT_TIMEOUT_RECOVERY_STARTED = "TORRENT_TIMEOUT_RECOVERY_STARTED"
    const val TORRENT_TIMEOUT_RECOVERY_COMPLETED = "TORRENT_TIMEOUT_RECOVERY_COMPLETED"
    const val TORRENT_RESUME_REQUIRES_USER_ACTION = "TORRENT_RESUME_REQUIRES_USER_ACTION"

    // D. Upload Scheduler
    const val UPLOAD_QUEUED = "UPLOAD_QUEUED"
    const val UPLOAD_DEQUEUED = "UPLOAD_DEQUEUED"
    const val UPLOAD_SLOT_REQUESTED = "UPLOAD_SLOT_REQUESTED"
    const val UPLOAD_SLOT_GRANTED = "UPLOAD_SLOT_GRANTED"
    const val UPLOAD_SLOT_DENIED = "UPLOAD_SLOT_DENIED"
    const val UPLOAD_SLOT_RELEASED = "UPLOAD_SLOT_RELEASED"
    const val UPLOAD_SLOT_LEAK_DETECTED = "UPLOAD_SLOT_LEAK_DETECTED"
    const val UPLOAD_LEASE_ACQUIRED = "UPLOAD_LEASE_ACQUIRED"
    const val UPLOAD_LEASE_RENEWED = "UPLOAD_LEASE_RENEWED"
    const val UPLOAD_LEASE_EXPIRED = "UPLOAD_LEASE_EXPIRED"
    const val UPLOAD_LEASE_REJECTED = "UPLOAD_LEASE_REJECTED"
    const val UPLOAD_LEASE_RELEASED = "UPLOAD_LEASE_RELEASED"
    const val UPLOAD_QUEUE_WAIT_STARTED = "UPLOAD_QUEUE_WAIT_STARTED"
    const val UPLOAD_QUEUE_WAIT_COMPLETED = "UPLOAD_QUEUE_WAIT_COMPLETED"
    const val UPLOAD_PRIORITY_CHANGED = "UPLOAD_PRIORITY_CHANGED"
    const val UPLOAD_CONCURRENCY_CHANGED = "UPLOAD_CONCURRENCY_CHANGED"
    const val UPLOAD_FAIRNESS_ADJUSTMENT = "UPLOAD_FAIRNESS_ADJUSTMENT"
    const val UPLOAD_WORKER_STARTED = "UPLOAD_WORKER_STARTED"
    const val UPLOAD_WORKER_STOPPED = "UPLOAD_WORKER_STOPPED"
    const val UPLOAD_WORKER_YIELDED = "UPLOAD_WORKER_YIELDED"
    const val UPLOAD_WORKER_RETRIED = "UPLOAD_WORKER_RETRIED"

    // E. Cloud Upload Lifecycle
    const val CLOUD_UPLOAD_REQUESTED = "CLOUD_UPLOAD_REQUESTED"
    const val CLOUD_UPLOAD_VALIDATION_STARTED = "CLOUD_UPLOAD_VALIDATION_STARTED"
    const val CLOUD_UPLOAD_VALIDATION_COMPLETED = "CLOUD_UPLOAD_VALIDATION_COMPLETED"
    const val CLOUD_UPLOAD_STARTED = "CLOUD_UPLOAD_STARTED"
    const val CLOUD_UPLOAD_PAUSED = "CLOUD_UPLOAD_PAUSED"
    const val CLOUD_UPLOAD_RESUMED = "CLOUD_UPLOAD_RESUMED"
    const val CLOUD_UPLOAD_YIELDED = "CLOUD_UPLOAD_YIELDED"
    const val CLOUD_UPLOAD_RETRY_STARTED = "CLOUD_UPLOAD_RETRY_STARTED"
    const val CLOUD_UPLOAD_RETRY_COMPLETED = "CLOUD_UPLOAD_RETRY_COMPLETED"
    const val CLOUD_UPLOAD_FAILED = "CLOUD_UPLOAD_FAILED"
    const val CLOUD_UPLOAD_COMPLETED = "CLOUD_UPLOAD_COMPLETED"
    const val CLOUD_UPLOAD_CANCELLED = "CLOUD_UPLOAD_CANCELLED"
    const val CLOUD_UPLOAD_SOURCE_CHANGED = "CLOUD_UPLOAD_SOURCE_CHANGED"
    const val CLOUD_UPLOAD_SOURCE_UNAVAILABLE = "CLOUD_UPLOAD_SOURCE_UNAVAILABLE"
    const val CLOUD_UPLOAD_PERMISSION_ERROR = "CLOUD_UPLOAD_PERMISSION_ERROR"

    // F. TeraBox API & Session Management
    const val TERABOX_PRECHECK_STARTED = "TERABOX_PRECHECK_STARTED"
    const val TERABOX_PRECHECK_RESULT = "TERABOX_PRECHECK_RESULT"
    const val TERABOX_PRECREATE_STARTED = "TERABOX_PRECREATE_STARTED"
    const val TERABOX_PRECREATE_RESULT = "TERABOX_PRECREATE_RESULT"
    const val TERABOX_SESSION_CREATED = "TERABOX_SESSION_CREATED"
    const val TERABOX_SESSION_REUSED = "TERABOX_SESSION_REUSED"
    const val TERABOX_SESSION_EXPIRED = "TERABOX_SESSION_EXPIRED"
    const val TERABOX_SESSION_REFRESH_STARTED = "TERABOX_SESSION_REFRESH_STARTED"
    const val TERABOX_SESSION_REFRESH_COMPLETED = "TERABOX_SESSION_REFRESH_COMPLETED"
    const val TERABOX_SESSION_REFRESH_FAILED = "TERABOX_SESSION_REFRESH_FAILED"
    const val TERABOX_CHUNK_UPLOAD_STARTED = "TERABOX_CHUNK_UPLOAD_STARTED"
    const val TERABOX_CHUNK_UPLOAD_COMPLETED = "TERABOX_CHUNK_UPLOAD_COMPLETED"
    const val TERABOX_CHUNK_UPLOAD_FAILED = "TERABOX_CHUNK_UPLOAD_FAILED"
    const val TERABOX_CHUNK_ACK_RECEIVED = "TERABOX_CHUNK_ACK_RECEIVED"
    const val TERABOX_CHUNK_ACK_AMBIGUOUS = "TERABOX_CHUNK_ACK_AMBIGUOUS"
    const val TERABOX_CHUNK_RECONCILIATION_STARTED = "TERABOX_CHUNK_RECONCILIATION_STARTED"
    const val TERABOX_CHUNK_RECONCILIATION_RESULT = "TERABOX_CHUNK_RECONCILIATION_RESULT"
    const val TERABOX_CHUNK_RETRANSMITTED = "TERABOX_CHUNK_RETRANSMITTED"
    const val TERABOX_MERGE_STARTED = "TERABOX_MERGE_STARTED"
    const val TERABOX_MERGE_COMPLETED = "TERABOX_MERGE_COMPLETED"
    const val TERABOX_MERGE_FAILED = "TERABOX_MERGE_FAILED"
    const val TERABOX_POST_MERGE_VERIFICATION = "TERABOX_POST_MERGE_VERIFICATION"
    const val TERABOX_IDENTICAL_REMOTE_DETECTED = "TERABOX_IDENTICAL_REMOTE_DETECTED"
    const val TERABOX_ERRNO_RECEIVED = "TERABOX_ERRNO_RECEIVED"
    const val TERABOX_RATE_LIMIT_DETECTED = "TERABOX_RATE_LIMIT_DETECTED"
    const val TERABOX_NETWORK_TIMEOUT = "TERABOX_NETWORK_TIMEOUT"

    // G. Chunk Integrity & Checkpoint System
    const val CHUNK_SOURCE_READ_STARTED = "CHUNK_SOURCE_READ_STARTED"
    const val CHUNK_SOURCE_READ_COMPLETED = "CHUNK_SOURCE_READ_COMPLETED"
    const val CHUNK_SOURCE_HASH_STARTED = "CHUNK_SOURCE_HASH_STARTED"
    const val CHUNK_SOURCE_HASH_COMPLETED = "CHUNK_SOURCE_HASH_COMPLETED"
    const val CHUNK_HASH_MISMATCH = "CHUNK_HASH_MISMATCH"
    const val CHUNK_UPLOAD_CHECKPOINT_PREPARED = "CHUNK_UPLOAD_CHECKPOINT_PREPARED"
    const val CHUNK_ROOM_CHECKPOINT_UPDATED = "CHUNK_ROOM_CHECKPOINT_UPDATED"
    const val CHUNK_SIDECAR_COMMITTED = "CHUNK_SIDECAR_COMMITTED"
    const val CHUNK_CHECKPOINT_RECONCILED = "CHUNK_CHECKPOINT_RECONCILED"
    const val CHUNK_CHECKPOINT_ROLLED_BACK = "CHUNK_CHECKPOINT_ROLLED_BACK"
    const val CHUNK_CHECKPOINT_ROLLED_FORWARD = "CHUNK_CHECKPOINT_ROLLED_FORWARD"
    const val CHUNK_CHECKPOINT_CORRUPTED = "CHUNK_CHECKPOINT_CORRUPTED"
    const val CHUNK_REMOTE_ACK_CONFIRMED = "CHUNK_REMOTE_ACK_CONFIRMED"
    const val CHUNK_REMOTE_ACK_MISSING = "CHUNK_REMOTE_ACK_MISSING"
    const val CHUNK_REMOTE_ACK_REUSED = "CHUNK_REMOTE_ACK_REUSED"

    // H. SAF Source & Staging
    const val SAF_SOURCE_OPEN_STARTED = "SAF_SOURCE_OPEN_STARTED"
    const val SAF_SOURCE_OPEN_COMPLETED = "SAF_SOURCE_OPEN_COMPLETED"
    const val SAF_SOURCE_OPEN_FAILED = "SAF_SOURCE_OPEN_FAILED"
    const val SAF_RANDOM_ACCESS_PROBE = "SAF_RANDOM_ACCESS_PROBE"
    const val SAF_SEEK_SUPPORTED = "SAF_SEEK_SUPPORTED"
    const val SAF_SEEK_UNSUPPORTED = "SAF_SEEK_UNSUPPORTED"
    const val SAF_SOURCE_PERMISSION_REVOKED = "SAF_SOURCE_PERMISSION_REVOKED"
    const val SAF_SOURCE_MODIFIED = "SAF_SOURCE_MODIFIED"
    const val SAF_SOURCE_READ_FAILED = "SAF_SOURCE_READ_FAILED"
    const val SAF_SOURCE_SIZE_UNKNOWN = "SAF_SOURCE_SIZE_UNKNOWN"
    const val SAF_STAGING_PREFLIGHT_STARTED = "SAF_STAGING_PREFLIGHT_STARTED"
    const val SAF_STAGING_PREFLIGHT_PASSED = "SAF_STAGING_PREFLIGHT_PASSED"
    const val SAF_STAGING_PREFLIGHT_BLOCKED = "SAF_STAGING_PREFLIGHT_BLOCKED"
    const val SAF_STAGING_RESERVATION_CREATED = "SAF_STAGING_RESERVATION_CREATED"
    const val SAF_STAGING_RESERVATION_RELEASED = "SAF_STAGING_RESERVATION_RELEASED"
    const val SAF_STAGING_STARTED = "SAF_STAGING_STARTED"
    const val SAF_STAGING_PROGRESS = "SAF_STAGING_PROGRESS"
    const val SAF_STAGING_COMPLETED = "SAF_STAGING_COMPLETED"
    const val SAF_STAGING_FAILED = "SAF_STAGING_FAILED"
    const val SAF_STAGING_INTERRUPTED = "SAF_STAGING_INTERRUPTED"
    const val SAF_STAGING_RECOVERED = "SAF_STAGING_RECOVERED"
    const val SAF_STAGING_CLEANUP_COMPLETED = "SAF_STAGING_CLEANUP_COMPLETED"
    const val SAF_STAGING_CAPACITY_EXCEEDED = "SAF_STAGING_CAPACITY_EXCEEDED"
    const val SAF_SOURCE_WAITING = "SAF_SOURCE_WAITING"
    const val SAF_SOURCE_RESTORED = "SAF_SOURCE_RESTORED"

    // I. No-Progress Protection
    const val SKIP_PROGRESS_STARTED = "SKIP_PROGRESS_STARTED"
    const val SKIP_PROGRESS_ADVANCED = "SKIP_PROGRESS_ADVANCED"
    const val SKIP_PROGRESS_NO_ADVANCE = "SKIP_PROGRESS_NO_ADVANCE"
    const val SKIP_PROGRESS_GUARD_TRIGGERED = "SKIP_PROGRESS_GUARD_TRIGGERED"
    const val SKIP_PROGRESS_STALL_COUNT_CHANGED = "SKIP_PROGRESS_STALL_COUNT_CHANGED"
    const val SKIP_PROGRESS_PAUSED_FOR_SOURCE = "SKIP_PROGRESS_PAUSED_FOR_SOURCE"
    const val SKIP_PROGRESS_PAUSED_FOR_STAGING = "SKIP_PROGRESS_PAUSED_FOR_STAGING"
    const val SKIP_PROGRESS_RETRY_REQUESTED = "SKIP_PROGRESS_RETRY_REQUESTED"
    const val SKIP_PROGRESS_RECOVERED = "SKIP_PROGRESS_RECOVERED"

    // J. Conflict Resolution & Safe Deletion
    const val REMOTE_CONFLICT_DETECTED = "REMOTE_CONFLICT_DETECTED"
    const val REMOTE_CONFLICT_IDENTICAL = "REMOTE_CONFLICT_IDENTICAL"
    const val REMOTE_CONFLICT_PARTIAL = "REMOTE_CONFLICT_PARTIAL"
    const val REMOTE_CONFLICT_MISMATCH = "REMOTE_CONFLICT_MISMATCH"
    const val REMOTE_CONFLICT_REPLACE_STARTED = "REMOTE_CONFLICT_REPLACE_STARTED"
    const val REMOTE_CONFLICT_REPLACE_COMPLETED = "REMOTE_CONFLICT_REPLACE_COMPLETED"
    const val REMOTE_CONFLICT_DELETE_STARTED = "REMOTE_CONFLICT_DELETE_STARTED"
    const val REMOTE_CONFLICT_DELETE_VERIFIED = "REMOTE_CONFLICT_DELETE_VERIFIED"
    const val REMOTE_CONFLICT_DELETE_FAILED = "REMOTE_CONFLICT_DELETE_FAILED"
    const val REMOTE_IDENTICAL_AUTO_VERIFY_STARTED = "REMOTE_IDENTICAL_AUTO_VERIFY_STARTED"
    const val REMOTE_IDENTICAL_AUTO_VERIFY_COMPLETED = "REMOTE_IDENTICAL_AUTO_VERIFY_COMPLETED"
    const val REMOTE_IDENTICAL_MANUAL_VERIFY = "REMOTE_IDENTICAL_MANUAL_VERIFY"
    const val REMOTE_IDENTICAL_BULK_VERIFY = "REMOTE_IDENTICAL_BULK_VERIFY"
    const val SAFE_DELETE_STARTED = "SAFE_DELETE_STARTED"
    const val SAFE_DELETE_COMPLETED = "SAFE_DELETE_COMPLETED"
    const val SAFE_DELETE_FAILED = "SAFE_DELETE_FAILED"
    const val LOCAL_VAULT_PROTECTED = "LOCAL_VAULT_PROTECTED"

    // K. Backup & Restore
    const val BACKUP_SCHEDULED = "BACKUP_SCHEDULED"
    const val BACKUP_WORKER_STARTED = "BACKUP_WORKER_STARTED"
    const val BACKUP_STARTED = "BACKUP_STARTED"
    const val BACKUP_PROGRESS = "BACKUP_PROGRESS"
    const val BACKUP_COMPLETED = "BACKUP_COMPLETED"
    const val BACKUP_FAILED = "BACKUP_FAILED"
    const val BACKUP_INTERRUPTED = "BACKUP_INTERRUPTED"
    const val BACKUP_CHECKSUM_VERIFIED = "BACKUP_CHECKSUM_VERIFIED"
    const val BACKUP_RETENTION_PRUNED = "BACKUP_RETENTION_PRUNED"
    const val BACKUP_SAF_MIRROR_STARTED = "BACKUP_SAF_MIRROR_STARTED"
    const val BACKUP_SAF_MIRROR_COMPLETED = "BACKUP_SAF_MIRROR_COMPLETED"
    const val BACKUP_SAF_MIRROR_FAILED = "BACKUP_SAF_MIRROR_FAILED"
    const val BACKUP_CLOUD_MIRROR_RESULT = "BACKUP_CLOUD_MIRROR_RESULT"
    const val RESTORE_PREVIEW_STARTED = "RESTORE_PREVIEW_STARTED"
    const val RESTORE_VALIDATION_COMPLETED = "RESTORE_VALIDATION_COMPLETED"
    const val RESTORE_STARTED = "RESTORE_STARTED"
    const val RESTORE_COMPLETED = "RESTORE_COMPLETED"
    const val RESTORE_FAILED = "RESTORE_FAILED"
    const val RESTORE_ROLLBACK = "RESTORE_ROLLBACK"
    const val BACKUP_PERMISSION_REVOKED = "BACKUP_PERMISSION_REVOKED"

    // L. Android Lifecycle & Execution Restrictions
    const val WORKMANAGER_ENQUEUED = "WORKMANAGER_ENQUEUED"
    const val WORKMANAGER_STARTED = "WORKMANAGER_STARTED"
    const val WORKMANAGER_STOPPED = "WORKMANAGER_STOPPED"
    const val WORKMANAGER_RETRY = "WORKMANAGER_RETRY"
    const val WORKMANAGER_COMPLETED = "WORKMANAGER_COMPLETED"
    const val WORKMANAGER_CANCELLED = "WORKMANAGER_CANCELLED"
    const val WORKMANAGER_STOP_REASON = "WORKMANAGER_STOP_REASON"
    const val FGS_START_REQUESTED = "FGS_START_REQUESTED"
    const val FGS_START_REJECTED = "FGS_START_REJECTED"
    const val FGS_STARTED = "FGS_STARTED"
    const val FGS_STOPPED = "FGS_STOPPED"
    const val FGS_TIMEOUT_OBSERVED = "FGS_TIMEOUT_OBSERVED"
    const val DATASYNC_QUOTA_ESTIMATE_UPDATED = "DATASYNC_QUOTA_ESTIMATE_UPDATED"
    const val DATASYNC_QUOTA_WARNING = "DATASYNC_QUOTA_WARNING"
    const val DATASYNC_TIMEOUT_MARKER_WRITTEN = "DATASYNC_TIMEOUT_MARKER_WRITTEN"
    const val DEVICE_BOOT_RECOVERY = "DEVICE_BOOT_RECOVERY"
    const val DOZE_RESTRICTION_OBSERVED = "DOZE_RESTRICTION_OBSERVED"
    const val APP_STANDBY_RESTRICTION_OBSERVED = "APP_STANDBY_RESTRICTION_OBSERVED"
    const val BATTERY_OPTIMIZATION_SETTINGS_OPENED = "BATTERY_OPTIMIZATION_SETTINGS_OPENED"

    // M. Performance Snapshot
    const val PERF_SNAPSHOT = "PERF_SNAPSHOT"
}

/**
 * Separated byte counters so source reads, staging writes, network transmissions,
 * remote acknowledgments, reused chunks, duplicate retransmits, and deleted sandbox bytes
 * are NEVER conflated into a single metric.
 */
data class SeparatedTransferMetrics(
    val sourceBytesRead: Long = 0L,
    val stagingBytesWritten: Long = 0L,
    val networkBytesTransmitted: Long = 0L,
    val remoteBytesAcked: Long = 0L,
    val remoteBytesReused: Long = 0L,
    val duplicateBytesRetransmitted: Long = 0L,
    val sandboxBytesDeleted: Long = 0L,
    val sourceRereadBytes: Long = 0L
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("source_bytes_read", sourceBytesRead)
        put("staging_bytes_written", stagingBytesWritten)
        put("network_bytes_transmitted", networkBytesTransmitted)
        put("remote_bytes_acked", remoteBytesAcked)
        put("remote_bytes_reused", remoteBytesReused)
        put("duplicate_bytes_retransmitted", duplicateBytesRetransmitted)
        put("sandbox_bytes_deleted", sandboxBytesDeleted)
        put("source_reread_bytes", sourceRereadBytes)
    }
}

/**
 * Lightweight, privacy-preserving correlation & salted hashing helper.
 *
 * Uses a persistent installation-local random salt so the same identifier hashes deterministically
 * within one installation without revealing the original filename, URI, path, account ID,
 * upload ID, or torrent infohash.
 */
object DiagnosticCorrelation {
    private const val SALT_PREF_NAME = "galii_diag_privacy"
    private const val SALT_KEY = "install_salt_hex"

    val processSessionId: String = "sess_" + UUID.randomUUID().toString().replace("-", "").take(12)
    private val seqCounter = AtomicLong(1L)

    @Volatile
    private var cachedSalt: String? = null

    fun nextSequenceNumber(): Long = seqCounter.getAndIncrement()

    fun newCorrelationId(prefix: String = "tr"): String {
        val rand = UUID.randomUUID().toString().replace("-", "").take(10)
        return "${prefix}_$rand"
    }

    fun initSalt(context: Context) {
        if (cachedSalt != null) return
        synchronized(this) {
            if (cachedSalt != null) return
            val sp = context.applicationContext.getSharedPreferences(SALT_PREF_NAME, Context.MODE_PRIVATE)
            val existing = sp.getString(SALT_KEY, null)
            if (!existing.isNullOrBlank() && existing.length >= 32) {
                cachedSalt = existing
                return
            }
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            val created = bytes.joinToString("") { "%02x".format(it) }
            sp.edit().putString(SALT_KEY, created).apply()
            cachedSalt = created
        }
    }

    private fun currentSalt(): String {
        cachedSalt?.let { return it }
        synchronized(this) {
            cachedSalt?.let { return it }
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }.also { cachedSalt = it }
        }
    }

    /**
     * Returns a short (12-hex-char) installation-salted SHA-256 hash of [rawValue].
     * Never exposes the raw value; returns empty string when [rawValue] is blank.
     */
    fun hashId(namespace: String, rawValue: String?): String {
        if (rawValue.isNullOrBlank()) return ""
        val input = "${currentSalt()}|$namespace|${rawValue.trim().lowercase(Locale.US)}"
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(12)
        for (i in 0 until 6) {
            sb.append(String.format(Locale.US, "%02x", digest[i]))
        }
        return "${namespace}_$sb"
    }

    fun fileSizeBucket(bytes: Long): String = when {
        bytes <= 0L -> "unknown"
        bytes < 1L * 1024L * 1024L -> "<1MB"
        bytes < 16L * 1024L * 1024L -> "1-16MB"
        bytes < 128L * 1024L * 1024L -> "16-128MB"
        bytes < 512L * 1024L * 1024L -> "128-512MB"
        bytes < 2L * 1024L * 1024L * 1024L -> "512MB-2GB"
        else -> ">2GB"
    }

    fun utcIsoString(timestampMs: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date(timestampMs))
    }

    fun safeElapsedRealtimeMs(): Long = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(-1L)

    /**
     * Ensures [CancellationException] is never misclassified as an ERROR.
     */
    fun severityForThrowable(throwable: Throwable, defaultSeverity: DiagnosticSeverity = DiagnosticSeverity.ERROR): DiagnosticSeverity {
        return if (throwable is CancellationException) DiagnosticSeverity.INFO else defaultSeverity
    }

    fun resetSaltForTests(fixedSalt: String) {
        synchronized(this) {
            cachedSalt = fixedSalt
        }
    }

    fun resetSequenceForTests() {
        seqCounter.set(1L)
    }
}

/**
 * Comprehensive privacy & secret redactor for logs, exception messages, and diagnostic exports.
 * Preserves compatibility with [BlackBoxLogger.redactSecrets] while extending protection to:
 * - query strings on URLs
 * - content:// document URIs
 * - absolute filesystem paths (/data/..., /storage/..., /sdcard/..., /Users/..., C:\...)
 * - peer IPv4/IPv6 addresses
 * - full 64-char hex cryptographic hashes (SHA-256 fingerprints)
 * - magnet query tokens & private tracker passkeys
 * - backup passwords, cookies, BDUSS, NDUS, bd/js/stoken, uploadid, auth headers, credentials
 */
object DiagnosticRedactor {
    private val COOKIE_HEADER_REGEX = Regex("(?i)(Cookie|Set-Cookie|Authorization|Proxy-Authorization)\\s*:\\s*[^\\r\\n]+")
    private val BEARER_REGEX = Regex("(?i)(Bearer|Basic)\\s+[A-Za-z0-9._~+/=-]+")
    private val JSON_SECRET_REGEX = Regex(
        "(?i)\"(password|passwd|pwd|backup[_-]?password|proxy[_-]?password|secret|token|access_token|auth_token|api[_-]?key|cookie|set-cookie|authorization|ndus|ndut[_-]?fmt|bduss|stoken|jsToken|bdstoken|uploadid|session[_-]?cookie|sig|sign|passkey|private[_-]?key|credential|uri|document[_-]?uri|saf[_-]?uri)\"\\s*:\\s*\"[^\"]*\""
    )
    private val SENSITIVE_PARAM_REGEX = Regex(
        "(?i)(ndus|ndut[_-]?fmt|bduss|stoken|jsToken|bdstoken|password|passwd|pwd|backup[_-]?password|proxy[_-]?password|secret|token|access_token|auth_token|api[_-]?key|uploadid|cookie|session[_-]?cookie|sig|sign|passkey|auth|key)=([^&\\s;\"']+)"
    )
    private val URL_WITH_QUERY_REGEX = Regex("(?i)(https?|ftp|ftps|rtmp)://([^\\s?#\"']+?)\\?([^\\s#\"']+)")
    private val URL_USERINFO_REGEX = Regex("(?i)(https?|ftp|ftps)://([^\\s/@]+):([^\\s/@]+)@")
    private val MAGNET_URI_REGEX = Regex("(?i)magnet:\\?[^\\s\"']+")
    private val CONTENT_URI_REGEX = Regex("(?i)content://[^\\s\"'\\])]+")
    private val LOCAL_PATH_REGEX = Regex(
        "(?i)(/(?:data|storage|sdcard|mnt|proc/self/fd|Users|home|var|tmp)/[^\\s\"'\\]),;]+|[A-Za-z]:\\\\[^\\s\"'\\]),;]+)"
    )
    private val IPV4_REGEX = Regex("\\b(?:(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)(?::\\d{1,5})?\\b")
    private val IPV6_REGEX = Regex("(?i)\\[(?:[0-9a-f]{0,4}:){2,7}[0-9a-f]{0,4}](?::\\d{1,5})?")
    private val FULL_SHA256_REGEX = Regex("(?i)\\b[0-9a-f]{64}\\b")
    private val SENSITIVE_KEY_REGEX = Regex(
        "(?i)^(password|passwd|pwd|backup[_-]?password|proxy[_-]?password|secret|token|auth|authorization|cookie|set-cookie|ndus|ndut[_-]?fmt|bduss|stoken|jstoken|bdstoken|api[_-]?key|pin|credential|session[_-]?cookie|sig|sign|uploadid|upload[_-]?id|passkey|peer[_-]?ip|ip|tracker[_-]?url|magnet|document[_-]?uri|saf[_-]?uri|file[_-]?path|local[_-]?path|source[_-]?path|source[_-]?uri|sha256|source[_-]?fingerprint|fingerprint)$"
    )
    private val ALLOWLISTED_META_KEY_REGEX = Regex("^[a-zA-Z0-9_.-]{1,48}$")

    fun redact(raw: String): String {
        if (raw.isBlank()) return raw
        var out = COOKIE_HEADER_REGEX.replace(raw) { m -> "${m.groupValues[1]}: [REDACTED]" }
        out = BEARER_REGEX.replace(out) { m -> "${m.groupValues[1]} [REDACTED]" }
        out = JSON_SECRET_REGEX.replace(out) { m -> "\"${m.groupValues[1]}\":\"[REDACTED]\"" }
        out = URL_USERINFO_REGEX.replace(out) { m -> "${m.groupValues[1]}://[REDACTED]:[REDACTED]@" }
        out = MAGNET_URI_REGEX.replace(out, "magnet:?[REDACTED]")
        out = URL_WITH_QUERY_REGEX.replace(out) { m -> "${m.groupValues[1]}://${m.groupValues[2]}?[QUERY_REDACTED]" }
        out = SENSITIVE_PARAM_REGEX.replace(out) { m -> "${m.groupValues[1]}=[REDACTED]" }
        out = CONTENT_URI_REGEX.replace(out, "content://[URI_REDACTED]")
        out = LOCAL_PATH_REGEX.replace(out, "[PATH_REDACTED]")
        out = IPV6_REGEX.replace(out, "[IP_REDACTED]")
        out = IPV4_REGEX.replace(out) { m ->
            val v = m.value
            // Preserve non-routable loopback/version-like zero address in diagnostics unless it has a port
            if (v == "127.0.0.1" || v == "0.0.0.0") v else "[IP_REDACTED]"
        }
        out = FULL_SHA256_REGEX.replace(out, "[HASH_REDACTED]")
        return out
    }

    fun isSensitiveKey(key: String): Boolean = SENSITIVE_KEY_REGEX.matches(key)

    fun sanitizeThrowableMessage(throwable: Throwable, maxChars: Int = 220): String {
        val cls = throwable::class.java.simpleName.ifBlank { "Exception" }
        val msg = redact(throwable.message.orEmpty().replace('\r', ' ').replace('\n', ' ').trim()).take(maxChars)
        return if (msg.isNotBlank()) "$cls: $msg" else cls
    }

    fun sanitizeMetadata(meta: Map<String, Any?>): JSONObject {
        val obj = JSONObject()
        meta.forEach { (k, v) ->
            if (v == null) return@forEach
            val key = k.trim()
            if (!ALLOWLISTED_META_KEY_REGEX.matches(key)) return@forEach
            when {
                isSensitiveKey(key) -> obj.put(key, "[REDACTED]")
                v is String -> obj.put(key, redact(v).take(320))
                v is Number || v is Boolean -> obj.put(key, v)
                else -> obj.put(key, redact(v.toString()).take(160))
            }
        }
        return obj
    }
}
