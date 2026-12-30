package com.example.backup

import java.io.File

enum class BackupCategory(val label: String, val description: String) {
    APP_SETTINGS("App Settings", "Storage limits, engine profiles, watchdog & UI preferences"),
    CLOUD_CONFIGURATION("Cloud Configuration", "Mounted drives, folder paths & encrypted credentials"),
    TORRENT_METADATA("Torrent Metadata", "Torrents list & persisted .torrent metadata files"),
    TORRENT_RESUME("Fast-Resume State", "Saved piece bitfields & progress (.fastresume)"),
    UPLOAD_LEDGER("Upload Ledger", "Verified upload status ledger preventing duplicates"),
    HISTORY_AND_MAPPINGS("History & File Mappings", "File states, transfer queue & local/remote mappings"),
    RECOVERY_STATE("Recovery Checkpoints", "Safe chunk progress without stale active session IDs"),
    DIAGNOSTICS("Diagnostics (Redacted)", "Secret-redacted event summary & logs")
}

enum class BackupFrequency(val stored: String, val label: String, val intervalHours: Long) {
    EVERY_6_HOURS("EVERY_6_HOURS", "6 Hours", 6L),
    EVERY_12_HOURS("EVERY_12_HOURS", "12 Hours", 12L),
    DAILY("DAILY", "Daily", 24L),
    EVERY_3_DAYS("EVERY_3_DAYS", "3 Days", 72L),
    WEEKLY("WEEKLY", "Weekly", 168L);

    companion object {
        val DEFAULT = EVERY_6_HOURS

        fun fromStored(value: String): BackupFrequency =
            entries.firstOrNull { it.stored.equals(value, ignoreCase = true) } ?: DEFAULT
    }
}

enum class BackupTrigger {
    AUTO,
    MANUAL
}

enum class BackupHistoryStatus {
    SUCCESS,
    FAILED,
    SKIPPED
}

data class BackupHistoryEntry(
    val id: String,
    val timestampMs: Long,
    val trigger: BackupTrigger,
    val status: BackupHistoryStatus,
    val fileName: String = "",
    val sizeBytes: Long = 0L,
    val destination: String = "",
    val verified: Boolean = false,
    val message: String = ""
)

data class BackupRunState(
    val isRunning: Boolean = false,
    val trigger: BackupTrigger? = null,
    val progress: Float = 0f,
    val stageLabel: String = "",
    val startedAtMs: Long = 0L
)

data class BackupManifest(
    val formatVersion: Int = CURRENT_FORMAT_VERSION,
    val appName: String = "Water Drive Live",
    val appVersion: String = "1.0",
    val schemaVersion: Int = 10,
    val createdAtMs: Long = System.currentTimeMillis(),
    val encryptedCredentials: Boolean = false,
    val includesDiagnostics: Boolean = true,
    val trigger: String = BackupTrigger.MANUAL.name,
    val categories: List<String> = emptyList(),
    val torrentCount: Int = 0,
    val torrentFileCount: Int = 0,
    val driveCount: Int = 0,
    val ledgerCount: Int = 0,
    val transferCount: Int = 0,
    val checkpointCount: Int = 0,
    val fastResumeFileCount: Int = 0,
    val torrentMetadataFileCount: Int = 0
) {
    companion object {
        const val CURRENT_FORMAT_VERSION = 2
        const val MIN_SUPPORTED_FORMAT_VERSION = 1
    }
}

data class BackupExportOptions(
    val includeDiagnostics: Boolean = true,
    val encryptCredentials: Boolean = false,
    val password: String = "",
    val trigger: BackupTrigger = BackupTrigger.MANUAL,
    val allowOverwrite: Boolean = false
)

data class BackupExportResult(
    val file: File,
    val manifest: BackupManifest,
    val sizeBytes: Long,
    val integrityOk: Boolean,
    val destinationLabel: String = "",
    val mirrorWarning: String? = null,
    val message: String
)

data class BackupPreview(
    val manifest: BackupManifest,
    val archiveSizeBytes: Long,
    val integrityVerified: Boolean,
    val integrityErrors: List<String> = emptyList(),
    val hasEncryptedCredentials: Boolean = false,
    val availableCategories: Set<BackupCategory> = emptySet(),
    val isLegacyFormat: Boolean = false
)

data class BackupRestoreSelection(
    val categories: Set<BackupCategory> = BackupCategory.entries.toSet(),
    val password: String = "",
    val restoreCredentials: Boolean = true
)

sealed class BackupRestoreResult {
    data class Success(
        val restoredTorrents: Int,
        val restoredFiles: Int,
        val restoredDrives: Int,
        val restoredTransfers: Int,
        val restoredLedger: Int,
        val restoredCheckpoints: Int,
        val restoredResumeFiles: Int,
        val restoredMetadataFiles: Int,
        val credentialsRestored: Boolean,
        val authRevalidationRequired: Boolean,
        val message: String
    ) : BackupRestoreResult()

    data class Failure(
        val reason: String,
        val rolledBack: Boolean = false,
        val isWrongPassword: Boolean = false,
        val isCorrupted: Boolean = false,
        val isInsufficientStorage: Boolean = false
    ) : BackupRestoreResult()
}

data class StoredBackupItem(
    val file: File,
    val name: String,
    val sizeBytes: Long,
    val createdAtMs: Long,
    val encrypted: Boolean = false,
    val torrentCount: Int = 0,
    val driveCount: Int = 0,
    val formatVersion: Int = BackupManifest.CURRENT_FORMAT_VERSION,
    val trigger: String = BackupTrigger.MANUAL.name
)
