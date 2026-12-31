package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.airMountPrefs: DataStore<Preferences> by preferencesDataStore(name = "airmount_prefs")

class PreferencesRepository(private val context: Context) {

    private object Keys {
        val WIFI_ONLY_REMOTE = booleanPreferencesKey("wifi_only_remote")
        val CONFIRM_DELETE = booleanPreferencesKey("confirm_delete")
        val DEFAULT_READ_ONLY = booleanPreferencesKey("default_read_only")
        val AUTO_MOUNT_STARTUP = booleanPreferencesKey("auto_mount_startup")
        val GLOBAL_CACHE_LIMIT_MB = intPreferencesKey("global_cache_limit_mb")
        val SANDBOX_LIMIT_MODE = stringPreferencesKey("sandbox_limit_mode")
        val TORRENT_SANDBOX_CAP_GB = intPreferencesKey("torrent_sandbox_cap_gb")
        val TORRENT_SANDBOX_CAP_MB = intPreferencesKey("torrent_sandbox_cap_mb")
        val SAFE_HEADROOM_MB = intPreferencesKey("safe_headroom_mb")
        val SRTF_WINDOW_SIZE = intPreferencesKey("srtf_window_size")
        val SKIP_SIDECAR_METADATA = booleanPreferencesKey("skip_sidecar_metadata")
        val DOWNLOAD_SUBTITLES_LAST = booleanPreferencesKey("download_subtitles_last")
        val WAKE_LOCK_ENABLED = booleanPreferencesKey("wake_lock_enabled")
        val ALWAYS_AWAKE_MODE = booleanPreferencesKey("always_awake_mode")
        val KEEP_TRANSFERS_ACTIVE = booleanPreferencesKey("keep_transfers_active")
        val AUTO_RESUME_AFTER_REBOOT = booleanPreferencesKey("auto_resume_after_reboot")
        val BOOT_RECOVERY_STATUS = stringPreferencesKey("boot_recovery_status")
        val BOOT_RECOVERY_NEEDS_USER_TAP = booleanPreferencesKey("boot_recovery_needs_user_tap")
        val BOOT_RECOVERY_TIMESTAMP_MS = androidx.datastore.preferences.core.longPreferencesKey("boot_recovery_timestamp_ms")
        val AUTO_RESTART_STALLED = booleanPreferencesKey("auto_restart_stalled")
        val STALL_MIN_SPEED_KBPS = intPreferencesKey("stall_min_speed_kbps")
        val STALL_CHECK_INTERVAL_SEC = intPreferencesKey("stall_check_interval_sec")
        val STALL_PAUSE_DURATION_SEC = intPreferencesKey("stall_pause_duration_sec")
        val STALL_GRACE_PERIOD_SEC = intPreferencesKey("stall_grace_period_sec")
        val AUTO_UPLOAD_ENABLED = booleanPreferencesKey("auto_upload_enabled")
        val AUTO_UPLOAD_SOURCE_URI = stringPreferencesKey("auto_upload_source_uri")
        val AUTO_UPLOAD_TARGET_DRIVE_ID = stringPreferencesKey("auto_upload_target_drive_id")
        val AUTO_UPLOAD_DELETE_AFTER = booleanPreferencesKey("auto_upload_delete_after")
        val MAX_DL_KBPS = intPreferencesKey("max_dl_kbps")
        val MAX_UL_KBPS = intPreferencesKey("max_ul_kbps")
        val MAX_CONCURRENT_UPLOADS = intPreferencesKey("max_concurrent_uploads")
        val UPLOAD_BANDWIDTH_LIMIT_KBPS = intPreferencesKey("upload_bandwidth_limit_kbps")
        val AUTO_REPLACE_INCOMPLETE_UPLOADS = booleanPreferencesKey("auto_replace_incomplete_uploads")
        val AUTO_VERIFY_IDENTICAL_REMOTE_FILES = booleanPreferencesKey("auto_verify_identical_remote_files")
        val SAF_STAGING_BUDGET_MB = intPreferencesKey("saf_staging_budget_mb")
        val SAVE_CREDS_SECURELY = booleanPreferencesKey("save_creds_securely")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val ANIMATIONS_ENABLED = booleanPreferencesKey("animations_enabled")
        val NOTIF_DOWNLOADS_ENABLED = booleanPreferencesKey("notif_downloads_enabled")
        val NOTIF_UPLOADS_ENABLED = booleanPreferencesKey("notif_uploads_enabled")
        val NOTIF_STORAGE_WARNINGS_ENABLED = booleanPreferencesKey("notif_storage_warnings_enabled")
        val NOTIF_RECOVERY_ENABLED = booleanPreferencesKey("notif_recovery_enabled")
        val UPLINK_GUARD_ENABLED = booleanPreferencesKey("uplink_guard_enabled")
        val LAST_TORRENT_ADD_MODE = stringPreferencesKey("last_torrent_add_mode")
        val TORRENT_ENGINE_PROFILE = stringPreferencesKey("torrent_engine_profile")
        val PENDING_TORRENT_ENGINE_PROFILE = stringPreferencesKey("pending_torrent_engine_profile")
        val TRAD_MAX_ACTIVE_TORRENTS = intPreferencesKey("trad_max_active_torrents")
        val TRAD_MAX_ACTIVE_DOWNLOADS = intPreferencesKey("trad_max_active_downloads")
        val TRAD_MAX_PER_TORRENT_CONN = intPreferencesKey("trad_max_per_torrent_conn")
        val TRAD_MAX_GLOBAL_CONN = intPreferencesKey("trad_max_global_conn")
        val TRAD_DL_LIMIT_KBPS = intPreferencesKey("trad_dl_limit_kbps")
        val TRAD_UL_LIMIT_KBPS = intPreferencesKey("trad_ul_limit_kbps")
        val TRAD_MAX_SIMULTANEOUS_FILES = intPreferencesKey("trad_max_simultaneous_files")
        val TRAD_ADAPTIVE_BUFFER_ENABLED = booleanPreferencesKey("trad_adaptive_buffer_enabled")
        val TRAD_ADAPTIVE_LOW_PCT = intPreferencesKey("trad_adaptive_low_pct")
        val TRAD_ADAPTIVE_HIGH_PCT = intPreferencesKey("trad_adaptive_high_pct")
        val TRAD_ADAPTIVE_LOW_LIMIT = intPreferencesKey("trad_adaptive_low_limit")
        val TRAD_ADAPTIVE_MID_LIMIT = intPreferencesKey("trad_adaptive_mid_limit")
        val TRAD_ADAPTIVE_HIGH_LIMIT = intPreferencesKey("trad_adaptive_high_limit")
        val TRAD_PIECE_SELECTION = stringPreferencesKey("trad_piece_selection")
        val TRAD_SEEDING_BEHAVIOR = stringPreferencesKey("trad_seeding_behavior")
        val TRAD_SEED_RATIO_LIMIT = stringPreferencesKey("trad_seed_ratio_limit")
        val REMOTE_SERVER_ENABLED = booleanPreferencesKey("remote_server_enabled")
        val REMOTE_SERVER_PORT = intPreferencesKey("remote_server_port")
        val REMOTE_SERVER_PIN_HASH = stringPreferencesKey("remote_server_pin_hash")
        val REMOTE_SERVER_PIN_SALT = stringPreferencesKey("remote_server_pin_salt")
        val ALT_MODE_ENABLED = booleanPreferencesKey("alt_mode_enabled")
        val ALT_DL_KBPS = intPreferencesKey("alt_dl_kbps")
        val ALT_UL_KBPS = intPreferencesKey("alt_ul_kbps")
        val SCHEDULE_ALT_LIMITS = booleanPreferencesKey("schedule_alt_limits")
        val SCHEDULE_FROM_HOUR = intPreferencesKey("schedule_from_hour")
        val SCHEDULE_FROM_MINUTE = intPreferencesKey("schedule_from_minute")
        val SCHEDULE_TO_HOUR = intPreferencesKey("schedule_to_hour")
        val SCHEDULE_TO_MINUTE = intPreferencesKey("schedule_to_minute")
        val SCHEDULE_DAYS = stringPreferencesKey("schedule_days")
        val RATE_LIMIT_UTP = booleanPreferencesKey("rate_limit_utp")
        val RATE_LIMIT_IP_OVERHEAD = booleanPreferencesKey("rate_limit_ip_overhead")
        val RATE_LIMIT_LAN = booleanPreferencesKey("rate_limit_lan")
        val PEER_PROTOCOL = stringPreferencesKey("peer_protocol")
        val LISTEN_PORT = intPreferencesKey("listen_port")
        val USE_UPNP_NATPMP = booleanPreferencesKey("use_upnp_natpmp")
        val MAX_GLOBAL_CONN_ENABLED = booleanPreferencesKey("max_global_conn_enabled")
        val MAX_GLOBAL_CONN = intPreferencesKey("max_global_conn")
        val MAX_PER_TORRENT_CONN_ENABLED = booleanPreferencesKey("max_per_torrent_conn_enabled")
        val MAX_PER_TORRENT_CONN = intPreferencesKey("max_per_torrent_conn")
        val MAX_GLOBAL_UL_SLOTS_ENABLED = booleanPreferencesKey("max_global_ul_slots_enabled")
        val MAX_GLOBAL_UL_SLOTS = intPreferencesKey("max_global_ul_slots")
        val MAX_PER_TORRENT_UL_SLOTS_ENABLED = booleanPreferencesKey("max_per_torrent_ul_slots_enabled")
        val MAX_PER_TORRENT_UL_SLOTS = intPreferencesKey("max_per_torrent_ul_slots")
        val PROXY_TYPE = stringPreferencesKey("proxy_type")
        val PROXY_HOST = stringPreferencesKey("proxy_host")
        val PROXY_PORT = intPreferencesKey("proxy_port")
        val PROXY_HOSTNAME_LOOKUP = booleanPreferencesKey("proxy_hostname_lookup")
        val PROXY_AUTH_ENABLED = booleanPreferencesKey("proxy_auth_enabled")
        val PROXY_USERNAME = stringPreferencesKey("proxy_username")
        val PROXY_ENC_PASSWORD = stringPreferencesKey("proxy_enc_password")
        val PROXY_FOR_BT = booleanPreferencesKey("proxy_for_bt")
        val PROXY_FOR_PEERS = booleanPreferencesKey("proxy_for_peers")
        val PROXY_FOR_RSS = booleanPreferencesKey("proxy_for_rss")
        val PROXY_FOR_GENERAL = booleanPreferencesKey("proxy_for_general")
        val IP_FILTER_ENABLED = booleanPreferencesKey("ip_filter_enabled")
        val IP_FILTER_PATH = stringPreferencesKey("ip_filter_path")
        val IP_FILTER_TRACKERS = booleanPreferencesKey("ip_filter_trackers")
        val BANNED_IPS_TEXT = stringPreferencesKey("banned_ips_text")
        val AUTO_BACKUP_ENABLED = booleanPreferencesKey("auto_backup_enabled")
        val AUTO_BACKUP_FREQUENCY = stringPreferencesKey("auto_backup_frequency")
        val AUTO_BACKUP_MAX_RETAINED = intPreferencesKey("auto_backup_max_retained")
        val AUTO_BACKUP_INCLUDE_DIAG = booleanPreferencesKey("auto_backup_include_diag")
        val AUTO_BACKUP_ENCRYPT = booleanPreferencesKey("auto_backup_encrypt")
        val AUTO_BACKUP_DEST_URI = stringPreferencesKey("auto_backup_dest_uri")
        val AUTO_BACKUP_CLOUD_DRIVE_ID = stringPreferencesKey("auto_backup_cloud_drive_id")
        val AUTO_BACKUP_CLOUD_FOLDER = stringPreferencesKey("auto_backup_cloud_folder")
        val LAST_BACKUP_TS_MS = androidx.datastore.preferences.core.longPreferencesKey("last_backup_ts_ms")
        val LAST_BACKUP_SIZE_BYTES = androidx.datastore.preferences.core.longPreferencesKey("last_backup_size_bytes")
        val LAST_BACKUP_STATUS = stringPreferencesKey("last_backup_status")
        val LAST_BACKUP_DEST_LABEL = stringPreferencesKey("last_backup_dest_label")
        val LAST_SAF_BACKUP_TS_MS = androidx.datastore.preferences.core.longPreferencesKey("last_saf_backup_ts_ms")
        val LAST_SAF_BACKUP_SIZE_BYTES = androidx.datastore.preferences.core.longPreferencesKey("last_saf_backup_size_bytes")
        val LAST_SAF_BACKUP_STATUS = stringPreferencesKey("last_saf_backup_status")
        val LAST_SAF_BACKUP_FILE_NAME = stringPreferencesKey("last_saf_backup_file_name")
        val LAST_SAF_BACKUP_VERIFIED = booleanPreferencesKey("last_saf_backup_verified")
        val NEXT_BACKUP_TS_MS = androidx.datastore.preferences.core.longPreferencesKey("next_backup_ts_ms")
        val LAST_RESTORE_RESULT = stringPreferencesKey("last_restore_result")
        val DIAG_LOGGING_ENABLED = booleanPreferencesKey("diag_logging_enabled")
        val DIAG_DETAIL_LEVEL = stringPreferencesKey("diag_detail_level")
        val DIAG_MAX_STORAGE_MB = intPreferencesKey("diag_max_storage_mb")
        val AUTO_SYNC_INTERVAL_SEC = intPreferencesKey("auto_sync_interval_sec")
        val OS_SAFETY_RESERVE_MB = intPreferencesKey("os_safety_reserve_mb")
        val DOWNLOAD_ALL_AT_ONCE_DEFAULT = booleanPreferencesKey("download_all_at_once_default")
        val LAUNCH_SANITIZATION_DONE_VERSION = intPreferencesKey("launch_sanitization_done_version")
    }

    val preferences: Flow<AppPreferences> = context.airMountPrefs.data.map { prefs ->
        AppPreferences(
            wifiOnlyRemote = prefs[Keys.WIFI_ONLY_REMOTE] ?: false,
            confirmBeforeDelete = prefs[Keys.CONFIRM_DELETE] ?: true,
            defaultReadOnly = prefs[Keys.DEFAULT_READ_ONLY] ?: false,
            autoMountOnStartup = prefs[Keys.AUTO_MOUNT_STARTUP] ?: true,
            globalCacheLimitMb = prefs[Keys.GLOBAL_CACHE_LIMIT_MB] ?: 512,
            sandboxLimitMode = prefs[Keys.SANDBOX_LIMIT_MODE] ?: "MANUAL",
            torrentSandboxCapGb = (prefs[Keys.TORRENT_SANDBOX_CAP_MB]?.let { it / 1024 } ?: prefs[Keys.TORRENT_SANDBOX_CAP_GB] ?: 6),
            torrentSandboxCapMb = prefs[Keys.TORRENT_SANDBOX_CAP_MB] ?: 6656,
            safeHeadroomMb = (prefs[Keys.SAFE_HEADROOM_MB] ?: 0).coerceIn(
                0,
                com.example.torrent.SandboxStoragePolicy.MAX_SAFE_HEADROOM_MB
            ),
            srtfWindowSize = prefs[Keys.SRTF_WINDOW_SIZE] ?: 4,
            skipSidecarMetadata = prefs[Keys.SKIP_SIDECAR_METADATA] ?: true,
            downloadSubtitlesLast = prefs[Keys.DOWNLOAD_SUBTITLES_LAST] ?: true,
            uplinkGuardEnabled = prefs[Keys.UPLINK_GUARD_ENABLED] ?: true,
            lastTorrentAddMode = prefs[Keys.LAST_TORRENT_ADD_MODE] ?: "CLOUD",
            torrentEngineProfile = prefs[Keys.TORRENT_ENGINE_PROFILE] ?: "SEQUENTIAL",
            pendingTorrentEngineProfile = prefs[Keys.PENDING_TORRENT_ENGINE_PROFILE] ?: "",
            traditionalMaxActiveTorrents = (prefs[Keys.TRAD_MAX_ACTIVE_TORRENTS] ?: 3).coerceIn(1, 20),
            traditionalMaxActiveDownloads = (prefs[Keys.TRAD_MAX_ACTIVE_DOWNLOADS] ?: 2).coerceIn(1, 20),
            traditionalMaxPerTorrentConnections = (prefs[Keys.TRAD_MAX_PER_TORRENT_CONN] ?: 60).coerceIn(10, 500),
            traditionalMaxGlobalConnections = (prefs[Keys.TRAD_MAX_GLOBAL_CONN] ?: 120).coerceIn(20, 2000),
            traditionalDownloadLimitKbps = (prefs[Keys.TRAD_DL_LIMIT_KBPS] ?: 0).coerceAtLeast(0),
            traditionalUploadLimitKbps = (prefs[Keys.TRAD_UL_LIMIT_KBPS] ?: 0).coerceAtLeast(0),
            traditionalMaxSimultaneousFiles = (prefs[Keys.TRAD_MAX_SIMULTANEOUS_FILES] ?: 0).coerceIn(0, 100),
            traditionalAdaptiveBufferEnabled = prefs[Keys.TRAD_ADAPTIVE_BUFFER_ENABLED] ?: true,
            traditionalAdaptiveLowThresholdPct = (prefs[Keys.TRAD_ADAPTIVE_LOW_PCT] ?: 60).coerceIn(10, 90),
            traditionalAdaptiveHighThresholdPct = (prefs[Keys.TRAD_ADAPTIVE_HIGH_PCT] ?: 80).coerceIn(
                ((prefs[Keys.TRAD_ADAPTIVE_LOW_PCT] ?: 60).coerceIn(10, 90) + 5).coerceAtMost(99),
                99
            ),
            traditionalAdaptiveLowLimit = (prefs[Keys.TRAD_ADAPTIVE_LOW_LIMIT] ?: 6).coerceIn(1, 50),
            traditionalAdaptiveMidLimit = (prefs[Keys.TRAD_ADAPTIVE_MID_LIMIT] ?: 2).coerceIn(1, 50),
            traditionalAdaptiveHighLimit = (prefs[Keys.TRAD_ADAPTIVE_HIGH_LIMIT] ?: 1).coerceIn(1, 50),
            traditionalPieceSelection = prefs[Keys.TRAD_PIECE_SELECTION] ?: "RAREST_FIRST",
            traditionalSeedingBehavior = prefs[Keys.TRAD_SEEDING_BEHAVIOR] ?: "STOP_AFTER_COMPLETE",
            traditionalSeedRatioLimit = (prefs[Keys.TRAD_SEED_RATIO_LIMIT]?.toFloatOrNull() ?: 1.0f).coerceIn(0f, 100f),
            wakeLockEnabled = prefs[Keys.WAKE_LOCK_ENABLED] ?: false,
            alwaysAwakeMode = prefs[Keys.ALWAYS_AWAKE_MODE] ?: true,
            keepTransfersActive = prefs[Keys.KEEP_TRANSFERS_ACTIVE] ?: (prefs[Keys.ALWAYS_AWAKE_MODE] ?: true),
            autoResumeAfterReboot = prefs[Keys.AUTO_RESUME_AFTER_REBOOT] ?: true,
            bootRecoveryStatus = prefs[Keys.BOOT_RECOVERY_STATUS] ?: "",
            bootRecoveryNeedsUserTap = prefs[Keys.BOOT_RECOVERY_NEEDS_USER_TAP] ?: false,
            bootRecoveryTimestampMs = prefs[Keys.BOOT_RECOVERY_TIMESTAMP_MS] ?: 0L,
            autoRestartStalled = prefs[Keys.AUTO_RESTART_STALLED] ?: true,
            stallMinSpeedKbps = (prefs[Keys.STALL_MIN_SPEED_KBPS] ?: 30).coerceIn(10, 500),
            stallCheckIntervalSec = (prefs[Keys.STALL_CHECK_INTERVAL_SEC] ?: 20).coerceIn(5, 300),
            stallPauseDurationSec = (prefs[Keys.STALL_PAUSE_DURATION_SEC] ?: 3).coerceIn(1, 60),
            stallGracePeriodSec = (prefs[Keys.STALL_GRACE_PERIOD_SEC] ?: 15).coerceIn(5, 600),
            autoUploadEnabled = prefs[Keys.AUTO_UPLOAD_ENABLED] ?: false,
            autoUploadSourceUri = prefs[Keys.AUTO_UPLOAD_SOURCE_URI] ?: "",
            autoUploadTargetDriveId = prefs[Keys.AUTO_UPLOAD_TARGET_DRIVE_ID] ?: "",
            autoUploadDeleteAfter = prefs[Keys.AUTO_UPLOAD_DELETE_AFTER] ?: true,
            maxDownloadKbps = prefs[Keys.MAX_DL_KBPS] ?: 0,
            maxUploadKbps = prefs[Keys.MAX_UL_KBPS] ?: 0,
            maxConcurrentUploads = (prefs[Keys.MAX_CONCURRENT_UPLOADS] ?: 2).coerceIn(1, 4),
            uploadBandwidthLimitKbps = (prefs[Keys.UPLOAD_BANDWIDTH_LIMIT_KBPS] ?: 0).coerceAtLeast(0),
            autoReplaceIncompleteUploads = prefs[Keys.AUTO_REPLACE_INCOMPLETE_UPLOADS] ?: true,
            autoVerifyIdenticalRemoteFiles = prefs[Keys.AUTO_VERIFY_IDENTICAL_REMOTE_FILES] ?: true,
            safStagingBudgetMb = (prefs[Keys.SAF_STAGING_BUDGET_MB] ?: 1024).coerceIn(1024, 16384),
            saveCredentialsSecurely = prefs[Keys.SAVE_CREDS_SECURELY] ?: true,
            themeMode = prefs[Keys.THEME_MODE] ?: "DARK",
            animationsEnabled = prefs[Keys.ANIMATIONS_ENABLED] ?: true,
            notifDownloadsEnabled = prefs[Keys.NOTIF_DOWNLOADS_ENABLED] ?: true,
            notifUploadsEnabled = prefs[Keys.NOTIF_UPLOADS_ENABLED] ?: true,
            notifStorageWarningsEnabled = prefs[Keys.NOTIF_STORAGE_WARNINGS_ENABLED] ?: true,
            notifRecoveryEnabled = prefs[Keys.NOTIF_RECOVERY_ENABLED] ?: true,
            remoteServerEnabled = prefs[Keys.REMOTE_SERVER_ENABLED] ?: false,
            remoteServerPort = (prefs[Keys.REMOTE_SERVER_PORT] ?: 8080).coerceIn(1024, 65535),
            remoteServerPinHash = prefs[Keys.REMOTE_SERVER_PIN_HASH] ?: "",
            remoteServerPinSalt = prefs[Keys.REMOTE_SERVER_PIN_SALT] ?: "",
            altModeEnabled = prefs[Keys.ALT_MODE_ENABLED] ?: false,
            altDownloadKbps = prefs[Keys.ALT_DL_KBPS] ?: 2274,
            altUploadKbps = prefs[Keys.ALT_UL_KBPS] ?: 10,
            scheduleAltLimits = prefs[Keys.SCHEDULE_ALT_LIMITS] ?: false,
            scheduleFromHour = (prefs[Keys.SCHEDULE_FROM_HOUR] ?: 8).coerceIn(0, 23),
            scheduleFromMinute = (prefs[Keys.SCHEDULE_FROM_MINUTE] ?: 0).coerceIn(0, 59),
            scheduleToHour = (prefs[Keys.SCHEDULE_TO_HOUR] ?: 20).coerceIn(0, 23),
            scheduleToMinute = (prefs[Keys.SCHEDULE_TO_MINUTE] ?: 0).coerceIn(0, 59),
            scheduleDays = prefs[Keys.SCHEDULE_DAYS] ?: "EVERY_DAY",
            rateLimitUtp = prefs[Keys.RATE_LIMIT_UTP] ?: true,
            rateLimitIpOverhead = prefs[Keys.RATE_LIMIT_IP_OVERHEAD] ?: false,
            rateLimitLan = prefs[Keys.RATE_LIMIT_LAN] ?: false,
            peerProtocol = prefs[Keys.PEER_PROTOCOL] ?: "TCP_AND_UTP",
            listenPort = (prefs[Keys.LISTEN_PORT] ?: 64219).coerceIn(1024, 65535),
            useUpnpNatPmp = prefs[Keys.USE_UPNP_NATPMP] ?: true,
            maxGlobalConnectionsEnabled = prefs[Keys.MAX_GLOBAL_CONN_ENABLED] ?: true,
            maxGlobalConnections = (prefs[Keys.MAX_GLOBAL_CONN] ?: 120).coerceIn(10, 2000),
            maxPerTorrentConnectionsEnabled = prefs[Keys.MAX_PER_TORRENT_CONN_ENABLED] ?: true,
            maxPerTorrentConnections = (prefs[Keys.MAX_PER_TORRENT_CONN] ?: 60).coerceIn(5, 500),
            maxGlobalUploadSlotsEnabled = prefs[Keys.MAX_GLOBAL_UL_SLOTS_ENABLED] ?: true,
            maxGlobalUploadSlots = (prefs[Keys.MAX_GLOBAL_UL_SLOTS] ?: 20).coerceIn(1, 200),
            maxPerTorrentUploadSlotsEnabled = prefs[Keys.MAX_PER_TORRENT_UL_SLOTS_ENABLED] ?: true,
            maxPerTorrentUploadSlots = (prefs[Keys.MAX_PER_TORRENT_UL_SLOTS] ?: 4).coerceIn(1, 100),
            proxyType = prefs[Keys.PROXY_TYPE] ?: "NONE",
            proxyHost = prefs[Keys.PROXY_HOST] ?: "",
            proxyPort = (prefs[Keys.PROXY_PORT] ?: 8080).coerceIn(1, 65535),
            proxyHostnameLookup = prefs[Keys.PROXY_HOSTNAME_LOOKUP] ?: true,
            proxyAuthEnabled = prefs[Keys.PROXY_AUTH_ENABLED] ?: false,
            proxyUsername = prefs[Keys.PROXY_USERNAME] ?: "",
            proxyEncryptedPassword = prefs[Keys.PROXY_ENC_PASSWORD] ?: "",
            proxyForBitTorrent = prefs[Keys.PROXY_FOR_BT] ?: true,
            proxyForPeers = prefs[Keys.PROXY_FOR_PEERS] ?: true,
            proxyForRss = prefs[Keys.PROXY_FOR_RSS] ?: false,
            proxyForGeneral = prefs[Keys.PROXY_FOR_GENERAL] ?: false,
            ipFilterEnabled = prefs[Keys.IP_FILTER_ENABLED] ?: false,
            ipFilterPath = prefs[Keys.IP_FILTER_PATH] ?: "",
            ipFilterApplyToTrackers = prefs[Keys.IP_FILTER_TRACKERS] ?: true,
            bannedIpsText = prefs[Keys.BANNED_IPS_TEXT] ?: "",
            autoBackupEnabled = prefs[Keys.AUTO_BACKUP_ENABLED] ?: true,
            autoBackupFrequency = prefs[Keys.AUTO_BACKUP_FREQUENCY] ?: "EVERY_6_HOURS",
            autoBackupMaxRetained = (prefs[Keys.AUTO_BACKUP_MAX_RETAINED] ?: 10).coerceIn(1, 30),
            autoBackupIncludeDiagnostics = prefs[Keys.AUTO_BACKUP_INCLUDE_DIAG] ?: true,
            autoBackupEncrypt = prefs[Keys.AUTO_BACKUP_ENCRYPT] ?: false,
            autoBackupDestinationUri = prefs[Keys.AUTO_BACKUP_DEST_URI] ?: "",
            autoBackupCloudDriveId = prefs[Keys.AUTO_BACKUP_CLOUD_DRIVE_ID] ?: "",
            autoBackupCloudFolderPath = prefs[Keys.AUTO_BACKUP_CLOUD_FOLDER] ?: "/Backups/WaterDriveLive",
            lastBackupTimestampMs = prefs[Keys.LAST_BACKUP_TS_MS] ?: 0L,
            lastBackupSizeBytes = prefs[Keys.LAST_BACKUP_SIZE_BYTES] ?: 0L,
            lastBackupStatus = prefs[Keys.LAST_BACKUP_STATUS] ?: "",
            lastBackupDestinationLabel = prefs[Keys.LAST_BACKUP_DEST_LABEL] ?: "",
            lastSafBackupTimestampMs = prefs[Keys.LAST_SAF_BACKUP_TS_MS] ?: 0L,
            lastSafBackupSizeBytes = prefs[Keys.LAST_SAF_BACKUP_SIZE_BYTES] ?: 0L,
            lastSafBackupStatus = prefs[Keys.LAST_SAF_BACKUP_STATUS] ?: "",
            lastSafBackupFileName = prefs[Keys.LAST_SAF_BACKUP_FILE_NAME] ?: "",
            lastSafBackupVerified = prefs[Keys.LAST_SAF_BACKUP_VERIFIED] ?: false,
            nextBackupTimestampMs = prefs[Keys.NEXT_BACKUP_TS_MS] ?: 0L,
            lastRestoreResult = prefs[Keys.LAST_RESTORE_RESULT] ?: "",
            diagLoggingEnabled = prefs[Keys.DIAG_LOGGING_ENABLED] ?: true,
            diagDetailLevel = prefs[Keys.DIAG_DETAIL_LEVEL] ?: "INFO",
            diagMaxStorageMb = (prefs[Keys.DIAG_MAX_STORAGE_MB] ?: 15).coerceIn(15, 50),
            autoSyncIntervalSeconds = (prefs[Keys.AUTO_SYNC_INTERVAL_SEC] ?: 60).let {
                if (it in setOf(0, 30, 60, 300)) it else 60
            },
            osSafetyReserveMb = com.example.torrent.StorageCapacityMonitor.normalizeReserveMb(
                prefs[Keys.OS_SAFETY_RESERVE_MB]
                    ?: com.example.torrent.StorageCapacityMonitor.DEFAULT_OS_SAFETY_RESERVE_MB
            ),
            downloadAllAtOnceDefault = prefs[Keys.DOWNLOAD_ALL_AT_ONCE_DEFAULT] ?: false,
            launchSanitizationDoneVersion = prefs[Keys.LAUNCH_SANITIZATION_DONE_VERSION] ?: 0
        )
    }

    suspend fun setWifiOnlyRemote(enabled: Boolean) {
        context.airMountPrefs.edit { it[Keys.WIFI_ONLY_REMOTE] = enabled }
    }

    suspend fun setConfirmBeforeDelete(enabled: Boolean) {
        context.airMountPrefs.edit { it[Keys.CONFIRM_DELETE] = enabled }
    }

    suspend fun setDefaultReadOnly(enabled: Boolean) {
        context.airMountPrefs.edit { it[Keys.DEFAULT_READ_ONLY] = enabled }
    }

    suspend fun setAutoMountStartup(enabled: Boolean) {
        context.airMountPrefs.edit { it[Keys.AUTO_MOUNT_STARTUP] = enabled }
    }

    suspend fun setGlobalCacheLimitMb(limitMb: Int) {
        context.airMountPrefs.edit { it[Keys.GLOBAL_CACHE_LIMIT_MB] = limitMb.coerceIn(256, 10240) }
    }

    suspend fun setTorrentSandboxCapGb(capGb: Int) {
        val clamped = capGb.coerceIn(1, 25)
        context.airMountPrefs.edit {
            it[Keys.TORRENT_SANDBOX_CAP_GB] = clamped
            it[Keys.TORRENT_SANDBOX_CAP_MB] = clamped * 1024
        }
    }

    suspend fun setTorrentSandboxCapMb(capMb: Int) {
        val clamped = capMb.coerceIn(1024, 20480)
        context.airMountPrefs.edit {
            it[Keys.TORRENT_SANDBOX_CAP_MB] = clamped
            it[Keys.TORRENT_SANDBOX_CAP_GB] = (clamped / 1024).coerceAtLeast(1)
        }
    }

    suspend fun setSandboxLimitMode(mode: String) {
        val normalized = com.example.torrent.SandboxLimitMode.fromStored(mode).name
        context.airMountPrefs.edit {
            it[Keys.SANDBOX_LIMIT_MODE] = normalized
        }
    }

    suspend fun applySandboxStoragePolicy(mode: String, manualLimitMb: Int) {
        val normalized = com.example.torrent.SandboxLimitMode.fromStored(mode).name
        val clamped = manualLimitMb.coerceIn(
            com.example.torrent.SandboxStoragePolicy.MIN_MANUAL_LIMIT_MB,
            com.example.torrent.SandboxStoragePolicy.MAX_MANUAL_LIMIT_MB
        )
        context.airMountPrefs.edit {
            it[Keys.SANDBOX_LIMIT_MODE] = normalized
            it[Keys.TORRENT_SANDBOX_CAP_MB] = clamped
            it[Keys.TORRENT_SANDBOX_CAP_GB] = (clamped / 1024).coerceAtLeast(1)
        }
    }

    /**
     * Persists user-configured Safe Headroom (MB). Passing 0 resets to the existing
     * device-profile default reserve (profile.minFreeReserveBytes).
     */
    suspend fun setSafeHeadroomMb(headroomMb: Int) {
        val clamped = if (headroomMb <= 0) {
            0
        } else {
            headroomMb.coerceIn(
                com.example.torrent.SandboxStoragePolicy.MIN_SAFE_HEADROOM_MB,
                com.example.torrent.SandboxStoragePolicy.MAX_SAFE_HEADROOM_MB
            )
        }
        context.airMountPrefs.edit {
            it[Keys.SAFE_HEADROOM_MB] = clamped
        }
    }

    suspend fun setSrtfWindowSize(size: Int) {
        context.airMountPrefs.edit { it[Keys.SRTF_WINDOW_SIZE] = size.coerceIn(1, 16) }
    }

    suspend fun setSkipSidecarMetadata(enabled: Boolean) {
        context.airMountPrefs.edit { it[Keys.SKIP_SIDECAR_METADATA] = enabled }
    }

    suspend fun setDownloadSubtitlesLast(enabled: Boolean) {
        context.airMountPrefs.edit { it[Keys.DOWNLOAD_SUBTITLES_LAST] = enabled }
    }

    suspend fun setWakeLockEnabled(enabled: Boolean) {
        context.airMountPrefs.edit { it[Keys.WAKE_LOCK_ENABLED] = enabled }
    }

    suspend fun setAlwaysAwakeMode(enabled: Boolean) {
        context.airMountPrefs.edit {
            it[Keys.ALWAYS_AWAKE_MODE] = enabled
            it[Keys.KEEP_TRANSFERS_ACTIVE] = enabled
        }
    }

    suspend fun setKeepTransfersActive(enabled: Boolean) {
        context.airMountPrefs.edit {
            it[Keys.KEEP_TRANSFERS_ACTIVE] = enabled
            it[Keys.ALWAYS_AWAKE_MODE] = enabled
        }
    }

    suspend fun setAutoResumeAfterReboot(enabled: Boolean) {
        context.airMountPrefs.edit {
            it[Keys.AUTO_RESUME_AFTER_REBOOT] = enabled
            if (!enabled) {
                it[Keys.BOOT_RECOVERY_NEEDS_USER_TAP] = false
                it[Keys.BOOT_RECOVERY_STATUS] = "Auto-resume disabled"
                it[Keys.BOOT_RECOVERY_TIMESTAMP_MS] = System.currentTimeMillis()
            }
        }
    }

    suspend fun setBootRecoveryState(
        status: String,
        needsUserTap: Boolean,
        timestampMs: Long = System.currentTimeMillis()
    ) {
        context.airMountPrefs.edit {
            it[Keys.BOOT_RECOVERY_STATUS] = status
            it[Keys.BOOT_RECOVERY_NEEDS_USER_TAP] = needsUserTap
            it[Keys.BOOT_RECOVERY_TIMESTAMP_MS] = timestampMs
        }
    }

    suspend fun setAutoRestartStalled(enabled: Boolean) {
        context.airMountPrefs.edit { it[Keys.AUTO_RESTART_STALLED] = enabled }
    }

    suspend fun setAutoUploadConfig(enabled: Boolean, sourceUri: String, targetDriveId: String, deleteAfter: Boolean) {
        context.airMountPrefs.edit {
            it[Keys.AUTO_UPLOAD_ENABLED] = enabled
            it[Keys.AUTO_UPLOAD_SOURCE_URI] = sourceUri
            it[Keys.AUTO_UPLOAD_TARGET_DRIVE_ID] = targetDriveId
            it[Keys.AUTO_UPLOAD_DELETE_AFTER] = deleteAfter
        }
    }

    suspend fun setSaveCredentialsSecurely(enabled: Boolean) {
        context.airMountPrefs.edit { it[Keys.SAVE_CREDS_SECURELY] = enabled }
    }

    suspend fun setSpeedLimits(dlKbps: Int, ulKbps: Int) {
        context.airMountPrefs.edit {
            it[Keys.MAX_DL_KBPS] = dlKbps.coerceAtLeast(0)
            it[Keys.MAX_UL_KBPS] = ulKbps.coerceAtLeast(0)
        }
    }

    suspend fun setMaxConcurrentUploads(count: Int) {
        context.airMountPrefs.edit {
            it[Keys.MAX_CONCURRENT_UPLOADS] = count.coerceIn(1, 4)
        }
    }

    suspend fun setUploadBandwidthLimitKbps(kbps: Int) {
        context.airMountPrefs.edit {
            it[Keys.UPLOAD_BANDWIDTH_LIMIT_KBPS] = kbps.coerceAtLeast(0)
        }
    }

    suspend fun setAutoReplaceIncompleteUploads(enabled: Boolean) {
        context.airMountPrefs.edit {
            it[Keys.AUTO_REPLACE_INCOMPLETE_UPLOADS] = enabled
        }
    }

    suspend fun setAutoVerifyIdenticalRemoteFiles(enabled: Boolean) {
        context.airMountPrefs.edit {
            it[Keys.AUTO_VERIFY_IDENTICAL_REMOTE_FILES] = enabled
        }
    }

    suspend fun setSafStagingBudgetMb(mb: Int) {
        context.airMountPrefs.edit {
            it[Keys.SAF_STAGING_BUDGET_MB] = mb.coerceIn(1024, 16384)
        }
    }

    suspend fun setThemeMode(mode: String) {
        context.airMountPrefs.edit { it[Keys.THEME_MODE] = mode }
    }

    suspend fun setAnimationsEnabled(enabled: Boolean) {
        context.airMountPrefs.edit { it[Keys.ANIMATIONS_ENABLED] = enabled }
    }

    suspend fun setNotificationPreferences(
        downloads: Boolean,
        uploads: Boolean,
        storageWarnings: Boolean,
        recovery: Boolean
    ) {
        context.airMountPrefs.edit {
            it[Keys.NOTIF_DOWNLOADS_ENABLED] = downloads
            it[Keys.NOTIF_UPLOADS_ENABLED] = uploads
            it[Keys.NOTIF_STORAGE_WARNINGS_ENABLED] = storageWarnings
            it[Keys.NOTIF_RECOVERY_ENABLED] = recovery
        }
    }

    suspend fun setUplinkGuardEnabled(enabled: Boolean) {
        context.airMountPrefs.edit { it[Keys.UPLINK_GUARD_ENABLED] = enabled }
    }

    suspend fun setLastTorrentAddMode(mode: String) {
        context.airMountPrefs.edit { it[Keys.LAST_TORRENT_ADD_MODE] = mode }
    }

    suspend fun setTorrentEngineProfile(profile: String) {
        context.airMountPrefs.edit { it[Keys.TORRENT_ENGINE_PROFILE] = profile }
    }

    suspend fun setPendingTorrentEngineProfile(profile: String) {
        context.airMountPrefs.edit { it[Keys.PENDING_TORRENT_ENGINE_PROFILE] = profile }
    }

    suspend fun saveTraditionalSettings(
        maxActiveTorrents: Int,
        maxActiveDownloads: Int,
        maxPerTorrentConnections: Int,
        maxGlobalConnections: Int,
        downloadLimitKbps: Int,
        uploadLimitKbps: Int,
        maxSimultaneousFiles: Int,
        pieceSelection: String,
        seedingBehavior: String,
        seedRatioLimit: Float,
        adaptiveBufferEnabled: Boolean = true,
        adaptiveLowThresholdPct: Int = 60,
        adaptiveHighThresholdPct: Int = 80,
        adaptiveLowLimit: Int = 6,
        adaptiveMidLimit: Int = 2,
        adaptiveHighLimit: Int = 1
    ) {
        val safeLowPct = adaptiveLowThresholdPct.coerceIn(10, 90)
        val safeHighPct = adaptiveHighThresholdPct.coerceIn((safeLowPct + 5).coerceAtMost(99), 99)
        context.airMountPrefs.edit {
            it[Keys.TRAD_MAX_ACTIVE_TORRENTS] = maxActiveTorrents.coerceIn(1, 20)
            it[Keys.TRAD_MAX_ACTIVE_DOWNLOADS] = maxActiveDownloads.coerceIn(1, 20)
            it[Keys.TRAD_MAX_PER_TORRENT_CONN] = maxPerTorrentConnections.coerceIn(10, 500)
            it[Keys.TRAD_MAX_GLOBAL_CONN] = maxGlobalConnections.coerceIn(20, 2000)
            it[Keys.TRAD_DL_LIMIT_KBPS] = downloadLimitKbps.coerceAtLeast(0)
            it[Keys.TRAD_UL_LIMIT_KBPS] = uploadLimitKbps.coerceAtLeast(0)
            it[Keys.TRAD_MAX_SIMULTANEOUS_FILES] = maxSimultaneousFiles.coerceIn(0, 100)
            it[Keys.TRAD_ADAPTIVE_BUFFER_ENABLED] = adaptiveBufferEnabled
            it[Keys.TRAD_ADAPTIVE_LOW_PCT] = safeLowPct
            it[Keys.TRAD_ADAPTIVE_HIGH_PCT] = safeHighPct
            it[Keys.TRAD_ADAPTIVE_LOW_LIMIT] = adaptiveLowLimit.coerceIn(1, 50)
            it[Keys.TRAD_ADAPTIVE_MID_LIMIT] = adaptiveMidLimit.coerceIn(1, 50)
            it[Keys.TRAD_ADAPTIVE_HIGH_LIMIT] = adaptiveHighLimit.coerceIn(1, 50)
            it[Keys.TRAD_PIECE_SELECTION] = pieceSelection
            it[Keys.TRAD_SEEDING_BEHAVIOR] = seedingBehavior
            it[Keys.TRAD_SEED_RATIO_LIMIT] = seedRatioLimit.coerceIn(0f, 100f).toString()
        }
    }

    suspend fun setRemoteServerEnabled(enabled: Boolean) {
        context.airMountPrefs.edit { it[Keys.REMOTE_SERVER_ENABLED] = enabled }
    }

    suspend fun setRemoteServerPort(port: Int) {
        context.airMountPrefs.edit { it[Keys.REMOTE_SERVER_PORT] = port.coerceIn(1024, 65535) }
    }

    suspend fun setRemoteServerPin(hashBase64: String, saltBase64: String) {
        context.airMountPrefs.edit {
            it[Keys.REMOTE_SERVER_PIN_HASH] = hashBase64
            it[Keys.REMOTE_SERVER_PIN_SALT] = saltBase64
        }
    }

    suspend fun setAltModeEnabled(enabled: Boolean) {
        context.airMountPrefs.edit { it[Keys.ALT_MODE_ENABLED] = enabled }
    }

    suspend fun saveSpeedSettings(
        globalDlKbps: Int,
        globalUlKbps: Int,
        altDlKbps: Int,
        altUlKbps: Int,
        scheduleEnabled: Boolean,
        fromHour: Int,
        fromMinute: Int,
        toHour: Int,
        toMinute: Int,
        scheduleDays: String,
        rateLimitUtp: Boolean,
        rateLimitIpOverhead: Boolean,
        rateLimitLan: Boolean
    ) {
        context.airMountPrefs.edit {
            it[Keys.MAX_DL_KBPS] = globalDlKbps.coerceAtLeast(0)
            it[Keys.MAX_UL_KBPS] = globalUlKbps.coerceAtLeast(0)
            it[Keys.ALT_DL_KBPS] = altDlKbps.coerceAtLeast(0)
            it[Keys.ALT_UL_KBPS] = altUlKbps.coerceAtLeast(0)
            it[Keys.SCHEDULE_ALT_LIMITS] = scheduleEnabled
            it[Keys.SCHEDULE_FROM_HOUR] = fromHour.coerceIn(0, 23)
            it[Keys.SCHEDULE_FROM_MINUTE] = fromMinute.coerceIn(0, 59)
            it[Keys.SCHEDULE_TO_HOUR] = toHour.coerceIn(0, 23)
            it[Keys.SCHEDULE_TO_MINUTE] = toMinute.coerceIn(0, 59)
            it[Keys.SCHEDULE_DAYS] = scheduleDays
            it[Keys.RATE_LIMIT_UTP] = rateLimitUtp
            it[Keys.RATE_LIMIT_IP_OVERHEAD] = rateLimitIpOverhead
            it[Keys.RATE_LIMIT_LAN] = rateLimitLan
        }
    }

    suspend fun saveConnectionSettings(
        peerProtocol: String,
        listenPort: Int,
        useUpnpNatPmp: Boolean,
        maxGlobalConnEnabled: Boolean,
        maxGlobalConn: Int,
        maxPerTorrentConnEnabled: Boolean,
        maxPerTorrentConn: Int,
        maxGlobalUlSlotsEnabled: Boolean,
        maxGlobalUlSlots: Int,
        maxPerTorrentUlSlotsEnabled: Boolean,
        maxPerTorrentUlSlots: Int,
        proxyType: String,
        proxyHost: String,
        proxyPort: Int,
        proxyHostnameLookup: Boolean,
        proxyAuthEnabled: Boolean,
        proxyUsername: String,
        proxyEncryptedPassword: String,
        proxyForBt: Boolean,
        proxyForPeers: Boolean,
        proxyForRss: Boolean,
        proxyForGeneral: Boolean,
        ipFilterEnabled: Boolean,
        ipFilterPath: String,
        ipFilterTrackers: Boolean,
        bannedIpsText: String
    ) {
        context.airMountPrefs.edit {
            it[Keys.PEER_PROTOCOL] = peerProtocol
            it[Keys.LISTEN_PORT] = listenPort.coerceIn(1024, 65535)
            it[Keys.USE_UPNP_NATPMP] = useUpnpNatPmp
            it[Keys.MAX_GLOBAL_CONN_ENABLED] = maxGlobalConnEnabled
            it[Keys.MAX_GLOBAL_CONN] = maxGlobalConn.coerceIn(10, 2000)
            it[Keys.MAX_PER_TORRENT_CONN_ENABLED] = maxPerTorrentConnEnabled
            it[Keys.MAX_PER_TORRENT_CONN] = maxPerTorrentConn.coerceIn(5, 500)
            it[Keys.MAX_GLOBAL_UL_SLOTS_ENABLED] = maxGlobalUlSlotsEnabled
            it[Keys.MAX_GLOBAL_UL_SLOTS] = maxGlobalUlSlots.coerceIn(1, 200)
            it[Keys.MAX_PER_TORRENT_UL_SLOTS_ENABLED] = maxPerTorrentUlSlotsEnabled
            it[Keys.MAX_PER_TORRENT_UL_SLOTS] = maxPerTorrentUlSlots.coerceIn(1, 100)
            it[Keys.PROXY_TYPE] = proxyType
            it[Keys.PROXY_HOST] = proxyHost.trim()
            it[Keys.PROXY_PORT] = proxyPort.coerceIn(1, 65535)
            it[Keys.PROXY_HOSTNAME_LOOKUP] = proxyHostnameLookup
            it[Keys.PROXY_AUTH_ENABLED] = proxyAuthEnabled
            it[Keys.PROXY_USERNAME] = proxyUsername.trim()
            it[Keys.PROXY_ENC_PASSWORD] = proxyEncryptedPassword
            it[Keys.PROXY_FOR_BT] = proxyForBt
            it[Keys.PROXY_FOR_PEERS] = proxyForPeers
            it[Keys.PROXY_FOR_RSS] = proxyForRss
            it[Keys.PROXY_FOR_GENERAL] = proxyForGeneral
            it[Keys.IP_FILTER_ENABLED] = ipFilterEnabled
            it[Keys.IP_FILTER_PATH] = ipFilterPath
            it[Keys.IP_FILTER_TRACKERS] = ipFilterTrackers
            it[Keys.BANNED_IPS_TEXT] = bannedIpsText
        }
    }

    suspend fun saveWatchdogSettings(
        enabled: Boolean,
        minSpeedKbps: Int,
        checkIntervalSec: Int,
        pauseDurationSec: Int,
        gracePeriodSec: Int
    ) {
        context.airMountPrefs.edit {
            it[Keys.AUTO_RESTART_STALLED] = enabled
            it[Keys.STALL_MIN_SPEED_KBPS] = minSpeedKbps.coerceIn(10, 500)
            it[Keys.STALL_CHECK_INTERVAL_SEC] = checkIntervalSec.coerceIn(5, 300)
            it[Keys.STALL_PAUSE_DURATION_SEC] = pauseDurationSec.coerceIn(1, 60)
            it[Keys.STALL_GRACE_PERIOD_SEC] = gracePeriodSec.coerceIn(5, 600)
        }
    }

    suspend fun saveAutoBackupSettings(
        enabled: Boolean,
        frequency: String,
        maxRetained: Int,
        includeDiagnostics: Boolean,
        encrypt: Boolean,
        destinationUri: String,
        cloudDriveId: String? = null,
        cloudFolderPath: String? = null
    ) {
        context.airMountPrefs.edit {
            it[Keys.AUTO_BACKUP_ENABLED] = enabled
            it[Keys.AUTO_BACKUP_FREQUENCY] = frequency
            it[Keys.AUTO_BACKUP_MAX_RETAINED] = maxRetained.coerceIn(1, 30)
            it[Keys.AUTO_BACKUP_INCLUDE_DIAG] = includeDiagnostics
            it[Keys.AUTO_BACKUP_ENCRYPT] = encrypt
            it[Keys.AUTO_BACKUP_DEST_URI] = destinationUri
            if (cloudDriveId != null) {
                it[Keys.AUTO_BACKUP_CLOUD_DRIVE_ID] = cloudDriveId
            }
            if (cloudFolderPath != null) {
                it[Keys.AUTO_BACKUP_CLOUD_FOLDER] = cloudFolderPath.trim().ifBlank { "/Backups/WaterDriveLive" }
            }
        }
    }

    suspend fun setLastBackupInfo(
        timestampMs: Long,
        sizeBytes: Long,
        status: String,
        destinationLabel: String = ""
    ) {
        context.airMountPrefs.edit {
            it[Keys.LAST_BACKUP_TS_MS] = timestampMs
            it[Keys.LAST_BACKUP_SIZE_BYTES] = sizeBytes
            it[Keys.LAST_BACKUP_STATUS] = status
            if (destinationLabel.isNotBlank()) {
                it[Keys.LAST_BACKUP_DEST_LABEL] = destinationLabel
            }
        }
    }

    /**
     * Records a failed backup status WITHOUT overwriting lastBackupTimestampMs or lastBackupSizeBytes
     * so the last successful backup metadata remains accurate.
     */
    suspend fun recordBackupFailure(status: String) {
        context.airMountPrefs.edit {
            it[Keys.LAST_BACKUP_STATUS] = status
        }
    }

    suspend fun setLastSafBackupInfo(
        timestampMs: Long,
        sizeBytes: Long,
        fileName: String,
        status: String,
        verified: Boolean
    ) {
        context.airMountPrefs.edit {
            it[Keys.LAST_SAF_BACKUP_TS_MS] = timestampMs
            it[Keys.LAST_SAF_BACKUP_SIZE_BYTES] = sizeBytes
            it[Keys.LAST_SAF_BACKUP_FILE_NAME] = fileName
            it[Keys.LAST_SAF_BACKUP_STATUS] = status
            it[Keys.LAST_SAF_BACKUP_VERIFIED] = verified
        }
    }

    /**
     * Records a SAF mirror failure WITHOUT overwriting lastSafBackupTimestampMs, size, or fileName
     * so prior verified external backup metadata remains accurate.
     */
    suspend fun recordSafBackupFailure(status: String) {
        context.airMountPrefs.edit {
            it[Keys.LAST_SAF_BACKUP_STATUS] = status
            it[Keys.LAST_SAF_BACKUP_VERIFIED] = false
        }
    }

    suspend fun setNextBackupTimestampMs(timestampMs: Long) {
        context.airMountPrefs.edit {
            it[Keys.NEXT_BACKUP_TS_MS] = timestampMs
        }
    }

    suspend fun setLastRestoreResult(status: String) {
        context.airMountPrefs.edit {
            it[Keys.LAST_RESTORE_RESULT] = status
        }
    }

    suspend fun setDiagLoggingEnabled(enabled: Boolean) {
        context.airMountPrefs.edit {
            it[Keys.DIAG_LOGGING_ENABLED] = enabled
        }
    }

    suspend fun setDiagDetailLevel(level: String) {
        val normalized = com.example.diagnostics.DiagnosticSeverity.fromStored(level).name
        context.airMountPrefs.edit {
            it[Keys.DIAG_DETAIL_LEVEL] = normalized
        }
    }

    suspend fun setDiagMaxStorageMb(mb: Int) {
        val normalized = when {
            mb >= 50 -> 50
            mb >= 30 -> 30
            else -> 15
        }
        context.airMountPrefs.edit {
            it[Keys.DIAG_MAX_STORAGE_MB] = normalized
        }
    }

    suspend fun setAutoSyncIntervalSeconds(seconds: Int) {
        val allowed = if (seconds in setOf(0, 30, 60, 300)) seconds else 60
        context.airMountPrefs.edit {
            it[Keys.AUTO_SYNC_INTERVAL_SEC] = allowed
        }
    }

    suspend fun setOsSafetyReserveMb(mb: Int) {
        val normalized = com.example.torrent.StorageCapacityMonitor.normalizeReserveMb(mb)
        context.airMountPrefs.edit {
            it[Keys.OS_SAFETY_RESERVE_MB] = normalized
        }
    }

    suspend fun setDownloadAllAtOnceDefault(enabled: Boolean) {
        context.airMountPrefs.edit {
            it[Keys.DOWNLOAD_ALL_AT_ONCE_DEFAULT] = enabled
        }
    }

    suspend fun setLaunchSanitizationDoneVersion(version: Int) {
        context.airMountPrefs.edit {
            it[Keys.LAUNCH_SANITIZATION_DONE_VERSION] = version
        }
    }
}
