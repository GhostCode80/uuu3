package com.example.torrent

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.example.AirMountApp
import com.example.MainActivity
import com.example.R
import com.example.data.AppPreferences
import com.example.data.FileLifecycleStage
import com.example.data.LedgerFileStatus
import com.example.data.TorrentEntity
import com.example.data.TorrentFileEntity
import com.example.data.TorrentFilePriority
import com.example.data.TorrentState
import com.example.data.TorrentTaskLedgerEntity
import com.example.data.TorrentTrackerInfo
import com.example.data.TransferEntity
import com.example.data.TransferStatus
import com.example.data.TransferType
import com.example.data.isBitTorrentPaddingFile
import com.example.diagnostics.AppEventLogger
import com.example.diagnostics.BlackBoxLogger
import com.example.diagnostics.DeviceProfile
import com.example.diagnostics.DownloadSpeedLogger
import com.example.diagnostics.EventCategory
import com.example.diagnostics.EventLevel
import com.example.protocol.DriveClientFactory
import com.example.protocol.PathUtils
import com.example.protocol.TeraBoxCloudProvider
import com.example.protocol.guessMimeType
import com.example.remote.RemoteControlServer
import com.example.workers.TorrentFileUploadWorker
import com.example.workers.UploadScheduler
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.AlertListener
import org.libtorrent4j.AnnounceEntry
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.Sha1Hash
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.alerts.FileCompletedAlert
import org.libtorrent4j.alerts.MetadataReceivedAlert
import org.libtorrent4j.alerts.PieceFinishedAlert
import org.libtorrent4j.alerts.SaveResumeDataAlert
import org.libtorrent4j.alerts.SaveResumeDataFailedAlert
import org.libtorrent4j.alerts.TorrentErrorAlert
import org.libtorrent4j.alerts.TorrentFinishedAlert
import org.libtorrent4j.swig.settings_pack
import java.io.File
import java.io.FileInputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Full-featured BitTorrent engine & Sliding-Window Cloud Pipeline powered by libtorrent4j.
 * Supports BOTH:
 * - Direct-to-Device downloads (LibreTorrent / Flud style with Open/Share & seeding ratio)
 * - Low-Storage Cloud Stream mode (95% sandbox cap, verified cloud upload, auto-delete)
 */
class TorrentCloudService : Service() {

    private val crashHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable !is CancellationException) {
            AppEventLogger.error(EventCategory.TORRENT, "Service recovered: ${throwable::class.java.simpleName}: ${throwable.message ?: "error"}")
            _serviceStatus.value = "Recovered: ${throwable.message?.take(60) ?: throwable::class.java.simpleName}"
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + crashHandler)
    private val engineLock: Any
        get() = sessionLock
    private lateinit var app: AirMountApp
    private lateinit var profile: DeviceProfile
    private var session: SessionManager? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var lastWakeLockRenewMs = 0L
    private var lastSandboxScanMs = 0L
    private var cachedSandboxBytes = 0L
    private var lastNotifTitle = ""
    private var lastNotifText = ""
    private var pausedForLowDisk = false
    private var pausedForCap = false
    private var pollTickCount = 0L
    private val uploadingKeys = ConcurrentHashMap.newKeySet<String>()
    private val queuedTransferIds = ConcurrentHashMap<String, String>()
    private val seedingStoppedTorrentIds = ConcurrentHashMap.newKeySet<String>()
    private var uploadSemaphore = Semaphore(1)
    private val uploadRetryAttempts = ConcurrentHashMap<String, Int>()
    private val uploadNextRetryMs = ConcurrentHashMap<String, Long>()
    private val srtfScheduler = SrtfScheduler()
    private val traditionalScheduler = TraditionalScheduler
    private val lastTraditionalSigByTorrent = ConcurrentHashMap<String, Int>()
    private val lastTraditionalActiveIndicesByTorrent = ConcurrentHashMap<String, Set<Int>>()
    private val lastTraditionalTierByTorrent = ConcurrentHashMap<String, String>()
    private val lastAdaptiveLogMsByTorrent = ConcurrentHashMap<String, Long>()
    private val lastFileSelectionLogMsByTorrent = ConcurrentHashMap<String, Long>()
    private val lastStorageBlockedLogMsByTorrent = ConcurrentHashMap<String, Long>()
    private val lastCompletionDeferLogMs = ConcurrentHashMap<String, Long>()
    private var lastSandboxPressureLogMs = 0L
    private var lastSandboxPressureSummary = ""
    private val profileHandoverMutex = Mutex()
    private val profileHandoverGeneration = AtomicLong(0L)
    private val fileCompletionLocks = ConcurrentHashMap<String, Mutex>()
    @Volatile
    private var explicitProfileSwitchRequested = false
    private var lastAppliedProfile: TorrentEngineProfile? = null
    private var lastAppliedTradActiveLimit = -1
    private var lastAppliedTradActiveDownloads = -1
    private var lastAppliedTradPerTorrentConn = -1
    private var engineReady = false
    private var engineError: String? = null
    private var lastDlCapKbps = -1
    private var lastUlCapKbps = -1
    private var lastResumeSaveMs = 0L
    private var ramGuardApplied = false
    private val memoryController: com.example.diagnostics.MemoryPressureController by lazy {
        com.example.diagnostics.MemoryPressureController(
            baseConnectionsLimit = profile.connectionsLimit,
            floorConnectionsLimit = profile.ramGuardConnectionsLimit,
            lowFreeRamBytes = profile.lowRamTrimBytes
        )
    }
    @Volatile
    private var lastAppliedConnLimit = 0
    @Volatile
    private var lastObservedActivePeers = 0
    @Volatile
    private var pausedTorrentsForUploadRam = false
    private val torrentsPausedForUploadRam = ConcurrentHashMap.newKeySet<String>()
    private val torrentsAutoManagedBeforePause = ConcurrentHashMap.newKeySet<String>()
    private val pendingResumeSaves = java.util.concurrent.atomic.AtomicInteger(0)
    private val knownTorrentMetaByHash = ConcurrentHashMap<String, Pair<String, String>>()
    @Volatile
    private var timedOutByOs = false
    @Volatile
    private var lastUrgentCheckpointLogMs = 0L
    private var lastCapBytes = 6656L * 1024L * 1024L
    private var lastPauseThresholdBytes = (6656L * 1024L * 1024L * 0.92).toLong()
    private var lastResumeThresholdBytes = (6656L * 1024L * 1024L * 0.80).toLong()
    private var lastLargeCapActive = false
    private val engineStartMutex = Mutex()
    @Volatile
    private var hasActiveBuiltInTorrents = false
    @Volatile
    private var idleSinceMs = 0L
    private val lastUploadSpeedSampleMs = ConcurrentHashMap<String, Long>()
    private val lastUploadBytesSample = ConcurrentHashMap<String, Long>()
    private lateinit var remoteServer: RemoteControlServer

    private data class HandleStatusSnapshot(
        val name: String,
        val totalWanted: Long,
        val totalWantedDone: Long,
        val totalDone: Long,
        val totalPayloadDownload: Long,
        val totalPayloadUpload: Long,
        val downloadRate: Long,
        val uploadRate: Long,
        val numPeers: Int,
        val numSeeds: Int,
        val progress: Float,
        val isFinished: Boolean,
        val hasMetadata: Boolean,
        val ltState: org.libtorrent4j.TorrentStatus.State
    )

    private class TorrentStallState(
        var lastProgressBytes: Long,
        var lastPayloadDownload: Long = 0L,
        var lastActiveMs: Long,
        var startedAtMs: Long = lastActiveMs,
        var lowSpeedSinceMs: Long = 0L,
        var consecutiveRestarts: Int = 0,
        var lastRestartMs: Long = 0L,
        var softRecoveryAttempted: Boolean = false,
        var lastNoPeerAnnounceMs: Long = 0L,
        var badgeClearAtMs: Long = 0L
    )

    private class UploadStallState(
        val hash: String,
        val fileIndex: Int,
        val fileName: String,
        val transferId: String,
        var lastUploadedBytes: Long,
        var lastActiveMs: Long,
        var badgeClearAtMs: Long = 0L
    )

    private val torrentStallStates = ConcurrentHashMap<String, TorrentStallState>()
    private val lastPieceReceivedMsByHash = ConcurrentHashMap<String, Long>()
    private val uploadStallStates = ConcurrentHashMap<String, UploadStallState>()
    private val activeUploadJobs = ConcurrentHashMap<String, kotlinx.coroutines.Job>()
    private val stallCancelledFileIds = ConcurrentHashMap.newKeySet<String>()
    private var watchdogJob: kotlinx.coroutines.Job? = null
    private var lastBlackBoxSpeedLogMs: Long = 0L

    val sandboxDir: File by lazy { File(applicationContext.filesDir, "torrent_sandbox").apply { mkdirs() } }
    val sandboxTorrentsDir: File by lazy { File(sandboxDir, "Torrents").apply { mkdirs() } }
    val localVaultTorrentsDir: File by lazy {
        File(applicationContext.filesDir, "mounts/${com.example.data.AirMountDatabase.DEFAULT_LOCAL_DRIVE_ID}/Torrents").apply { mkdirs() }
    }
    val deviceDir: File by lazy { localVaultTorrentsDir }
    val resumeDataDir: File by lazy { File(applicationContext.filesDir, "torrent_resume").apply { mkdirs() } }
    val torrentMetadataDir: File by lazy { File(applicationContext.filesDir, "torrent_metadata").apply { mkdirs() } }
    private val lastGuardLogSignatureMs = ConcurrentHashMap<String, Pair<String, Long>>()
    private val fastResumeStore: FastResumeStore by lazy {
        FastResumeStore(
            resumeDir = resumeDataDir,
            logger = { isError, msg ->
                if (isError) AppEventLogger.warn(EventCategory.TORRENT, msg)
                else AppEventLogger.info(EventCategory.TORRENT, msg)
            }
        )
    }
    private val lastGuardRecoveryMsByTorrent = ConcurrentHashMap<String, Long>()

    private fun persistTorrentMetadata(infoHash: String, bytes: ByteArray) {
        if (bytes.isEmpty() || infoHash.length != 40) return
        runCatching {
            torrentMetadataDir.mkdirs()
            val dest = File(torrentMetadataDir, "${infoHash.lowercase()}.torrent")
            val tmp = File(torrentMetadataDir, "${infoHash.lowercase()}.torrent.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(dest)) {
                dest.writeBytes(bytes)
                tmp.delete()
            }
        }
    }

    private fun sanitizeFolderSegment(raw: String): String {
        return raw.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trim('.')
            .take(120)
            .ifBlank { "Torrent" }
    }

    private fun resolveTorrentRemotePath(t: TorrentEntity, dbFile: TorrentFileEntity): String {
        val base = PathUtils.fixedTorrentsBasePath(t.targetCloudPath)
        val rel = PathUtils.sanitizeRelativePath(dbFile.relativePath.ifBlank { dbFile.fileName }).trimStart('/')
        val safeTorrentName = sanitizeFolderSegment(t.name)
        val relFirst = rel.substringBefore('/', "")
        val structuredRel = if (relFirst.isNotBlank() && (relFirst.equals(t.name, ignoreCase = true) || relFirst.equals(safeTorrentName, ignoreCase = true))) {
            rel
        } else {
            "$safeTorrentName/$rel"
        }
        return PathUtils.join(base, structuredRel)
    }

    private fun pruneEmptySubfolders(deletedFile: File, stopAtDir: File) {
        val stopCanonical = runCatching { stopAtDir.canonicalPath }.getOrNull() ?: return
        var parent = deletedFile.parentFile
        while (parent != null) {
            val parentCanonical = runCatching { parent.canonicalPath }.getOrNull() ?: break
            if (parentCanonical == stopCanonical || !parentCanonical.startsWith("$stopCanonical${File.separator}")) {
                break
            }
            if (parent.isDirectory && parent.list().isNullOrEmpty()) {
                val next = parent.parentFile
                if (!runCatching { parent.delete() }.getOrDefault(false)) break
                BlackBoxLogger.logFileOp("PRUNE_EMPTY_DIR", parent.absolutePath)
                parent = next
            } else {
                break
            }
        }
    }

    private suspend fun deleteTorrentFilesAndPruneEmptyDirs(t: TorrentEntity) {
        val saveRoot = if (t.saveDir.isNotBlank()) File(t.saveDir) else return
        val files = app.database.torrentFileDao().getForTorrentSync(t.id)
        if (files.isNotEmpty()) {
            for (f in files) {
                val rel = PathUtils.sanitizeRelativePath(f.relativePath.ifBlank { f.fileName })
                val local = File(saveRoot, rel)
                if (local.exists() && local.isFile) {
                    runCatching { local.delete() }
                }
                pruneEmptySubfolders(local, saveRoot)
            }
        } else if (saveRoot != sandboxTorrentsDir && saveRoot != localVaultTorrentsDir && saveRoot != sandboxDir) {
            runCatching { saveRoot.deleteRecursively() }
        }
        // Keep the fixed /Torrents/ base directory intact even after all files are cleaned up
        runCatching {
            if (!saveRoot.exists() && (saveRoot == sandboxTorrentsDir || saveRoot == localVaultTorrentsDir)) {
                saveRoot.mkdirs()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isServiceRunning = true
        app = application as AirMountApp
        profile = app.deviceProfile
        // Android 11+ requires startForeground() immediately (<5s) after startForegroundService()
        // before any slow disk, logger, or database initialization.
        createNotificationChannel()
        startForegroundCompat("Water Drive Live Engine", "${profile.tier.label} • Ready")
        AppEventLogger.init(this)
        BlackBoxLogger.init(this)
        DownloadSpeedLogger.init(this)
        BlackBoxLogger.activeTorrentsSnapshotProvider = {
            torrentStallStates.keys.take(15).toList()
        }
        BlackBoxLogger.activeUploadsSnapshotProvider = {
            uploadStallStates.values.map { it.fileName }.take(15)
        }
        uploadSemaphore = Semaphore(profile.maxConcurrentUploads)
        remoteServer = RemoteControlServer(
            app = app,
            statusProvider = { _serviceStatus.value },
            sandboxUsedProvider = { _sandboxUsedBytes.value },
            sandboxCapProvider = { lastCapBytes }
        )
        scope.launch {
            remoteServer.isRunning.collect { _remoteServerRunning.value = it }
        }
        scope.launch {
            remoteServer.boundPort.collect { _remoteServerPort.value = it }
        }
        scope.launch {
            remoteServer.localUrls.collect { _remoteServerUrls.value = it }
        }
        scope.launch {
            remoteServer.lastError.collect { _remoteServerError.value = it }
        }
        AppEventLogger.info(EventCategory.TORRENT, "Engine service started (${profile.tier.label}, ${profile.cpuCores}c, RAM ${profile.totalRamGbText})")
        initEngineAndLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_ADD_MAGNET -> intent.getStringExtra(EXTRA_TORRENT_ID)?.let { id -> scope.launch { startTorrentById(id) } }
            ACTION_PAUSE -> intent.getStringExtra(EXTRA_TORRENT_ID)?.let { id -> scope.launch { pauseTorrentById(id) } }
            ACTION_RESUME -> intent.getStringExtra(EXTRA_TORRENT_ID)?.let { id -> scope.launch { resumeTorrentById(id) } }
            ACTION_PAUSE_ALL -> scope.launch { pauseAll() }
            ACTION_RESUME_ALL -> scope.launch { resumeAll() }
            ACTION_RECHECK -> intent.getStringExtra(EXTRA_TORRENT_ID)?.let { id -> scope.launch { recheckTorrent(id) } }
            ACTION_TOGGLE_SEQ -> {
                val id = intent.getStringExtra(EXTRA_TORRENT_ID) ?: return START_STICKY
                val seq = intent.getBooleanExtra(EXTRA_BOOL, true)
                scope.launch { setSequential(id, seq) }
            }
            ACTION_TOGGLE_FASTEST_FIRST -> {
                val id = intent.getStringExtra(EXTRA_TORRENT_ID) ?: return START_STICKY
                val enabled = intent.getBooleanExtra(EXTRA_BOOL, true)
                scope.launch { setFastestFirst(id, enabled) }
            }
            ACTION_ADD_TRACKER -> {
                val id = intent.getStringExtra(EXTRA_TORRENT_ID) ?: return START_STICKY
                val url = intent.getStringExtra(EXTRA_TRACKER_URL) ?: return START_STICKY
                scope.launch { addTracker(id, url) }
            }
            ACTION_BOOST_TRACKERS -> {
                val id = intent.getStringExtra(EXTRA_TORRENT_ID)
                scope.launch { boostTrackers(id) }
            }
            ACTION_REMOVE -> {
                val id = intent.getStringExtra(EXTRA_TORRENT_ID) ?: return START_STICKY
                val deleteTemp = intent.getBooleanExtra(EXTRA_DELETE_TEMP, true)
                scope.launch { removeTorrentById(id, deleteTemp) }
            }
            ACTION_APPLY_PRIORITIES -> intent.getStringExtra(EXTRA_TORRENT_ID)?.let { id -> scope.launch { applyFilePriorities(id) } }
            ACTION_APPLY_LIMITS -> scope.launch { applySpeedLimits(force = true) }
            ACTION_APPLY_STORAGE_POLICY -> scope.launch {
                val prefs = app.preferencesRepository.preferences.first()
                applyStoragePolicyNow(prefs)
            }
            ACTION_APPLY_NETWORK_SETTINGS -> scope.launch {
                val prefs = app.preferencesRepository.preferences.first()
                applyNetworkAndSpeedSettings(prefs, force = true)
            }
            ACTION_RELOAD_IP_FILTER -> scope.launch {
                val prefs = app.preferencesRepository.preferences.first()
                applyIpFilter(prefs)
            }
            ACTION_FORCE_START -> intent.getStringExtra(EXTRA_TORRENT_ID)?.let { id -> scope.launch { forceStartTorrentById(id) } }
            ACTION_FORCE_REANNOUNCE -> intent.getStringExtra(EXTRA_TORRENT_ID)?.let { id -> scope.launch { forceReannounceTorrent(id) } }
            ACTION_SET_LOCATION -> {
                val id = intent.getStringExtra(EXTRA_TORRENT_ID) ?: return START_STICKY
                val newPath = intent.getStringExtra(EXTRA_TEXT_1) ?: return START_STICKY
                scope.launch { setTorrentLocation(id, newPath) }
            }
            ACTION_RENAME_TORRENT -> {
                val id = intent.getStringExtra(EXTRA_TORRENT_ID) ?: return START_STICKY
                val newName = intent.getStringExtra(EXTRA_TEXT_1) ?: return START_STICKY
                scope.launch { renameTorrentDisplayAndFolder(id, newName) }
            }
            ACTION_REPLACE_TRACKERS -> {
                val id = intent.getStringExtra(EXTRA_TORRENT_ID) ?: return START_STICKY
                val trackersText = intent.getStringExtra(EXTRA_TEXT_1).orEmpty()
                scope.launch { replaceTorrentTrackers(id, trackersText) }
            }
            ACTION_TOGGLE_FIRST_LAST_PIECES -> {
                val id = intent.getStringExtra(EXTRA_TORRENT_ID) ?: return START_STICKY
                val enabled = intent.getBooleanExtra(EXTRA_BOOL, false)
                scope.launch { setFirstLastPiecesFirst(id, enabled) }
            }
            ACTION_SET_TORRENT_OPTIONS -> {
                val id = intent.getStringExtra(EXTRA_TORRENT_ID) ?: return START_STICKY
                val dlKbps = intent.getIntExtra(EXTRA_INT_1, 0)
                val ulKbps = intent.getIntExtra(EXTRA_INT_2, 0)
                val ratio = intent.getFloatExtra(EXTRA_FLOAT_1, 0f)
                scope.launch { setTorrentOptions(id, dlKbps, ulKbps, ratio) }
            }
            ACTION_UPDATE_CATEGORY_TAGS -> {
                val id = intent.getStringExtra(EXTRA_TORRENT_ID) ?: return START_STICKY
                val category = intent.getStringExtra(EXTRA_TEXT_1).orEmpty()
                val tags = intent.getStringExtra(EXTRA_TEXT_2).orEmpty()
                val autoManage = intent.getBooleanExtra(EXTRA_BOOL, false)
                scope.launch { updateTorrentCategoryAndTags(id, category, tags, autoManage) }
            }
            ACTION_CLEAR_SANDBOX_TEMP -> scope.launch { clearOrphanedSandboxTemp() }
            ACTION_RETRY_QUARANTINED -> {
                val id = intent.getStringExtra(EXTRA_TORRENT_ID) ?: return START_STICKY
                val fileIdx = intent.getIntExtra(EXTRA_FILE_INDEX, -1)
                scope.launch { retryQuarantinedFile(id, fileIdx) }
            }
            ACTION_RETRY_TORRENT_UPLOADS -> {
                val id = intent.getStringExtra(EXTRA_TORRENT_ID) ?: return START_STICKY
                scope.launch { retryAllUploadsForTorrent(id) }
            }
            ACTION_WORKER_VERIFIED -> {
                val id = intent.getStringExtra(EXTRA_TORRENT_ID) ?: return START_STICKY
                scope.launch { handleWorkerVerified(id) }
            }
            ACTION_PAUSE_LOW_REAL_STORAGE -> scope.launch {
                val torrents = app.database.torrentDao().getAllSync()
                val snap = StorageCapacityMonitor.snapshot.value
                val reserveLabel = StorageCapacityMonitor.formatGb(snap.osSafetyReserveBytes)
                for (t in torrents) {
                    if (t.stateEnum in listOf(TorrentState.DOWNLOADING, TorrentState.METADATA, TorrentState.QUEUED)) {
                        synchronized(engineLock) { findHandleUnsafe(t.infoHash.lowercase())?.let { runCatching { it.pause() } } }
                        app.database.torrentDao().updateState(
                            t.id,
                            TorrentState.PAUSED_CAP.name,
                            "Paused: Low Phone Storage (<$reserveLabel free) — freeing space"
                        )
                    }
                }
                com.example.workers.AutoSyncCoordinator.triggerSoon(app)
            }
            ACTION_RESUME_LOW_REAL_STORAGE -> scope.launch {
                val torrents = app.database.torrentDao().getAllSync()
                for (t in torrents) {
                    if (t.stateEnum == TorrentState.PAUSED_CAP &&
                        t.errorMessage.contains("Low Phone Storage", ignoreCase = true)
                    ) {
                        synchronized(engineLock) { findHandleUnsafe(t.infoHash.lowercase())?.let { runCatching { it.resume() } } }
                        app.database.torrentDao().updateState(t.id, TorrentState.DOWNLOADING.name, "")
                    }
                }
            }
            ACTION_REMOTE_START -> scope.launch {
                val prefs = app.preferencesRepository.preferences.first()
                remoteServer.start(prefs.remoteServerPort)
                updatePowerAndWifiLocks(
                    enableWakeLock = true,
                    enableWifiLock = true
                )
                refreshIdleNotification()
            }
            ACTION_REMOTE_STOP -> scope.launch {
                remoteServer.stop()
                if (!hasActiveBuiltInTorrents) {
                    updatePowerAndWifiLocks(enableWakeLock = false, enableWifiLock = false)
                }
            }
            ACTION_REMOTE_INVALIDATE_SESSIONS -> scope.launch {
                remoteServer.invalidateSessions()
            }
            ACTION_SWITCH_PROFILE -> {
                val raw = intent.getStringExtra(EXTRA_PROFILE) ?: intent.getStringExtra(EXTRA_TEXT_1)
                val target = TorrentEngineProfile.fromStored(raw)
                explicitProfileSwitchRequested = true
                scope.launch { switchEngineProfile(target) }
            }
            ACTION_BOOT_RESUME -> scope.launch {
                val prefs = app.preferencesRepository.preferences.first()
                if (prefs.remoteServerEnabled && !remoteServer.isRunning.value) {
                    remoteServer.start(prefs.remoteServerPort)
                }
                val activeTorrents = app.database.torrentDao().getAllSync().filter {
                    it.stateEnum !in listOf(TorrentState.COMPLETED, TorrentState.PAUSED)
                }
                hasActiveBuiltInTorrents = activeTorrents.isNotEmpty()
                if (activeTorrents.isNotEmpty()) {
                    val mgr = ensureEngineStarted(prefs)
                    if (mgr != null) {
                        for (t in activeTorrents) {
                            startTorrentById(t.id)
                        }
                    }
                }
                val keepAwake = BootRecoveryPolicy.shouldAcquireTransferLocks(
                    keepTransfersActive = prefs.keepTransfersActive,
                    legacyWakeLockEnabled = prefs.wakeLockEnabled,
                    hasActiveWork = activeTorrents.isNotEmpty(),
                    remoteServerRunning = remoteServer.isRunning.value
                )
                updatePowerAndWifiLocks(enableWakeLock = keepAwake, enableWifiLock = keepAwake)
                BootRecoveryPolicy.clearTapToResumeNotification(applicationContext)
                app.preferencesRepository.setBootRecoveryState(
                    status = if (activeTorrents.isNotEmpty()) {
                        "Active — resumed ${activeTorrents.size} torrent(s)"
                    } else {
                        "Ready — no pending downloads"
                    },
                    needsUserTap = false
                )
                refreshIdleNotification()
                AppEventLogger.info(EventCategory.TORRENT, "Boot/recovery resume complete (${activeTorrents.size} active torrent(s))")
            }
            ACTION_STOP_SERVICE -> stopSelf()
        }
        return START_STICKY
    }

    private fun initEngineAndLoop() {
        scope.launch {
            runCatching {
                val prefs = app.preferencesRepository.preferences.first()
                if (prefs.remoteServerEnabled) {
                    remoteServer.start(prefs.remoteServerPort)
                }
                val keepAwake = BootRecoveryPolicy.shouldAcquireTransferLocks(
                    keepTransfersActive = prefs.keepTransfersActive,
                    legacyWakeLockEnabled = prefs.wakeLockEnabled,
                    hasActiveWork = hasActiveBuiltInTorrents,
                    remoteServerRunning = remoteServer.isRunning.value
                )
                updatePowerAndWifiLocks(
                    enableWakeLock = keepAwake,
                    enableWifiLock = keepAwake
                )
                // Recover cleanly if a previous profile handover was interrupted by process death
                val confirmedProfile = profileHandoverMutex.withLock {
                    if (explicitProfileSwitchRequested) {
                        _activeEngineProfile.value
                    } else {
                        val stored = TorrentEngineProfile.fromStored(prefs.torrentEngineProfile)
                        if (prefs.pendingTorrentEngineProfile.isNotBlank()) {
                            val interrupted = prefs.pendingTorrentEngineProfile
                            app.preferencesRepository.setPendingTorrentEngineProfile("")
                            AppEventLogger.warn(
                                EventCategory.PROFILE_SWITCH,
                                "Recovered interrupted switch (pending=$interrupted) — restored confirmed profile ${stored.label}"
                            )
                        }
                        _activeEngineProfile.value = stored
                        _profileSwitchState.value = ProfileSwitchState.Active(stored)
                        lastAppliedProfile = stored
                        stored
                    }
                }

                val existing = app.database.torrentDao().getAllSync()
                val activeExisting = existing.filter {
                    it.stateEnum !in listOf(TorrentState.COMPLETED, TorrentState.PAUSED)
                }
                hasActiveBuiltInTorrents = activeExisting.isNotEmpty()

                if (activeExisting.isNotEmpty()) {
                    val mgr = ensureEngineStarted(prefs)
                    if (mgr != null) {
                        for (t in activeExisting) {
                            startTorrentById(t.id)
                        }
                        reconcileActiveProfileLive(confirmedProfile, prefs)
                    }
                } else {
                    idleSinceMs = System.currentTimeMillis()
                    _serviceStatus.value = "Idle (${confirmedProfile.label} profile • libtorrent4j standby)"
                    AppEventLogger.info(
                        EventCategory.TORRENT,
                        "Lazy-standby: 0 active torrents — skipped libtorrent4j startup to save RAM (profile=${confirmedProfile.name})"
                    )
                }
                reconcileInterruptedUploads(prefs)
                app.database.transferDao().pruneCompletedHistory(CompletionNotifier.MAX_COMPLETED_HISTORY)
            }.onFailure { e ->
                AppEventLogger.error(EventCategory.TORRENT, "Service init error: ${e.message ?: e::class.java.simpleName}")
            }

            startStallWatchdogLoop()

            while (isActive) {
                try {
                    pollStatsAndGuardSandbox()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    val errText = "Engine loop recovered: ${e::class.java.simpleName}: ${e.message?.take(80) ?: "unknown"}"
                    AppEventLogger.warn(EventCategory.TORRENT, errText)
                    _serviceStatus.value = "Engine recovered: ${e.message?.take(60) ?: e::class.java.simpleName}"
                }
                delay(profile.pollIntervalMs)
            }
        }
    }

    private fun startStallWatchdogLoop() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            while (isActive) {
                delay(WATCHDOG_POLL_INTERVAL_MS)
                try {
                    runStallWatchdogTick()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    AppEventLogger.warn(EventCategory.TORRENT_WATCHDOG, "Watchdog recovered: ${e.message?.take(80) ?: e::class.java.simpleName}")
                }
            }
        }
    }

    private suspend fun runStallWatchdogTick() {
        val activeUploadCount = activeWorkerUploadKeys.size
        if (!hasActiveBuiltInTorrents && activeUploadCount == 0 && uploadingKeys.isEmpty()) {
            if (torrentStallStates.isNotEmpty()) torrentStallStates.clear()
            if (uploadStallStates.isNotEmpty()) uploadStallStates.clear()
            if (_stalledTorrentIds.value.isNotEmpty()) _stalledTorrentIds.value = emptySet()
            if (_stalledTransferIds.value.isNotEmpty()) _stalledTransferIds.value = emptySet()
            return
        }
        val prefs = app.preferencesRepository.preferences.first()
        if (!prefs.autoRestartStalled) {
            if (_stalledTorrentIds.value.isNotEmpty()) _stalledTorrentIds.value = emptySet()
            if (_stalledTransferIds.value.isNotEmpty()) _stalledTransferIds.value = emptySet()
            return
        }

        val now = System.currentTimeMillis()
        val minSpeedThresholdBps = prefs.stallMinSpeedKbps.coerceIn(10, 500) * 1024L
        val lowSpeedDurationMs = prefs.stallCheckIntervalSec.coerceIn(5, 300) * 1000L
        val gracePeriodMs = prefs.stallGracePeriodSec.coerceIn(5, 600) * 1000L
        val pauseDurationMs = prefs.stallPauseDurationSec.coerceIn(1, 60) * 1000L

        // 1. Low-Speed Auto-Restart watchdog on active DOWNLOADING torrents (progress < 100%, metadata synced)
        if (session != null) {
            val torrents = app.database.torrentDao().getAllSync()
            val liveIds = HashSet<String>(torrents.size)
            for (t in torrents) {
                liveIds.add(t.id)
                val state = t.stateEnum
                if (state in listOf(TorrentState.PAUSED, TorrentState.PAUSED_CAP, TorrentState.COMPLETED, TorrentState.ERROR, TorrentState.UPLOADING)) {
                    torrentStallStates.remove(t.id)
                    removeStalledTorrentBadge(t.id)
                    continue
                }
                val hash = t.infoHash.lowercase()
                val snap = synchronized(engineLock) {
                    findHandleUnsafe(hash)?.let { extractStatusUnsafe(it) }
                } ?: continue
                val isChecking = snap.ltState == org.libtorrent4j.TorrentStatus.State.CHECKING_FILES ||
                    snap.ltState == org.libtorrent4j.TorrentStatus.State.CHECKING_RESUME_DATA
                if (isChecking) {
                    torrentStallStates.remove(t.id)
                    removeStalledTorrentBadge(t.id)
                    continue
                }
                val isComplete = snap.isFinished || snap.progress >= 1.0f ||
                    (snap.totalWanted > 0L && snap.totalWantedDone >= snap.totalWanted)
                val isActivelyDownloading = state == TorrentState.DOWNLOADING

                val entry = torrentStallStates.getOrPut(t.id) {
                    TorrentStallState(
                        lastProgressBytes = snap.totalWantedDone,
                        lastPayloadDownload = snap.totalPayloadDownload,
                        lastActiveMs = now,
                        startedAtMs = now
                    )
                }
                val wd = StallDetector.evaluateLowSpeedWatchdog(
                    StallDetector.LowSpeedWatchdogInput(
                        isDownloading = isActivelyDownloading,
                        isComplete = isComplete,
                        hasMetadata = snap.hasMetadata,
                        dlBps = snap.downloadRate,
                        nowMs = now,
                        startedAtMs = entry.startedAtMs,
                        lowSpeedSinceMs = entry.lowSpeedSinceMs,
                        gracePeriodMs = gracePeriodMs,
                        minSpeedThresholdBps = minSpeedThresholdBps,
                        lowSpeedDurationMs = lowSpeedDurationMs,
                        numPeers = snap.numPeers,
                        numSeeds = snap.numSeeds,
                        consecutiveRestarts = entry.consecutiveRestarts,
                        lastRestartMs = entry.lastRestartMs
                    )
                )
                entry.lowSpeedSinceMs = wd.updatedLowSpeedSinceMs
                entry.lastProgressBytes = snap.totalWantedDone
                entry.lastPayloadDownload = maxOf(entry.lastPayloadDownload, snap.totalPayloadDownload)
                if (snap.downloadRate >= minSpeedThresholdBps) {
                    entry.lastActiveMs = now
                    entry.consecutiveRestarts = 0
                    entry.lastRestartMs = 0L
                    if (entry.badgeClearAtMs > 0L && now >= entry.badgeClearAtMs) {
                        entry.badgeClearAtMs = 0L
                        removeStalledTorrentBadge(t.id)
                    } else if (entry.badgeClearAtMs == 0L) {
                        removeStalledTorrentBadge(t.id)
                    }
                } else if (entry.badgeClearAtMs > 0L && now >= entry.badgeClearAtMs) {
                    entry.badgeClearAtMs = 0L
                    removeStalledTorrentBadge(t.id)
                }

                val threshKb = prefs.stallMinSpeedKbps.coerceIn(10, 500)
                val durationSec = prefs.stallCheckIntervalSec.coerceIn(5, 300)
                val pauseSec = prefs.stallPauseDurationSec.coerceIn(1, 60)
                val graceSec = (gracePeriodMs / 1000L).toInt()
                val backoffSec = (wd.backoffCooldownMs / 1000L).toInt()

                if (wd.shouldReannounceOnly) {
                    synchronized(engineLock) {
                        findHandleUnsafe(hash)?.let { h ->
                            runCatching {
                                h.forceReannounce(0, -1)
                                h.forceDHTAnnounce()
                            }
                        }
                    }
                    entry.lastNoPeerAnnounceMs = now
                    entry.lowSpeedSinceMs = 0L
                    AppEventLogger.info(
                        EventCategory.TORRENT_WATCHDOG,
                        "Low speed (${snap.downloadRate / 1024L} KB/s < ${threshKb} KB/s for ${durationSec}s, grace=${graceSec}s, peers=${snap.numPeers}, seeds=${snap.numSeeds}) — reannouncing tracker/DHT without pause/resume: ${t.name}"
                    )
                } else if (wd.shouldRestart) {
                    val dlKb = snap.downloadRate / 1024L
                    addStalledTorrentBadge(t.id)
                    val msg = "Low speed (${dlKb} KB/s < ${threshKb} KB/s for ${durationSec}s, grace=${graceSec}s, peers=${snap.numPeers}, seeds=${snap.numSeeds}, backoff=${backoffSec}s) — pausing ${pauseSec}s then resuming for fresh peers: ${t.name}"
                    AppEventLogger.warn(EventCategory.TORRENT_WATCHDOG, msg)
                    BlackBoxLogger.logTorrentState(
                        torrentName = t.name,
                        state = "STALL_RESTART",
                        detail = msg,
                        meta = mapOf(
                            "dl_bps" to snap.downloadRate,
                            "threshold_kbps" to threshKb,
                            "duration_sec" to durationSec,
                            "grace_sec" to graceSec,
                            "pause_cooldown_sec" to pauseSec,
                            "backoff_sec" to backoffSec,
                            "peers" to snap.numPeers,
                            "seeds" to snap.numSeeds,
                            "wanted_done" to snap.totalWantedDone
                        )
                    )
                    BlackBoxLogger.logStructured(
                        eventName = com.example.diagnostics.DiagnosticEventNames.TORRENT_WATCHDOG_RESTART,
                        severity = com.example.diagnostics.DiagnosticSeverity.WARN,
                        category = com.example.diagnostics.BlackBoxCategory.TORRENT_STATE,
                        component = "TORRENT_WATCHDOG",
                        message = "Torrent watchdog restart (${dlKb}KB/s < ${threshKb}KB/s for ${durationSec}s, peers=${snap.numPeers}, seeds=${snap.numSeeds})",
                        operation = "stall_restart",
                        outcome = com.example.diagnostics.DiagnosticOutcome.RETRY,
                        reasonCode = "low_speed_stall",
                        torrentIdRaw = hash,
                        meta = mapOf(
                            "dl_bps" to snap.downloadRate,
                            "threshold_kbps" to threshKb,
                            "peers" to snap.numPeers,
                            "seeds" to snap.numSeeds,
                            "backoff_sec" to backoffSec
                        )
                    )
                    // Pause ONLY the torrent handle — never delete downloaded pieces or interrupt TeraBox uploads
                    synchronized(engineLock) {
                        findHandleUnsafe(hash)?.let { h -> runCatching { h.pause() } }
                    }
                    delay(pauseDurationMs)
                    synchronized(engineLock) {
                        findHandleUnsafe(hash)?.let { h ->
                            runCatching {
                                h.resume()
                                h.forceReannounce(0, -1)
                                h.forceDHTAnnounce()
                            }
                        }
                    }
                    val postRestartMs = System.currentTimeMillis()
                    entry.lastActiveMs = postRestartMs
                    entry.startedAtMs = postRestartMs // Fresh initial grace period after resume
                    entry.lowSpeedSinceMs = 0L
                    entry.softRecoveryAttempted = false
                    entry.badgeClearAtMs = postRestartMs + STALL_BADGE_DWELL_MS
                    entry.lastRestartMs = postRestartMs
                    entry.consecutiveRestarts++
                    if (entry.consecutiveRestarts >= MAX_CONSECUTIVE_STALL_RESTARTS) {
                        entry.consecutiveRestarts = 0
                        reinitSessionDhtAndTrackers(t.name)
                    }
                }
            }
            val staleKeys = torrentStallStates.keys.filter { it !in liveIds }
            for (k in staleKeys) {
                torrentStallStates.remove(k)
                removeStalledTorrentBadge(k)
            }
        }

        // 2. Check active TeraBox cloud uploads (2.5-minute stall rule)
        val uploadEntries = uploadStallStates.entries.toList()
        for ((fileRowId, entry) in uploadEntries) {
            if (!uploadingKeys.contains(fileRowId) && !activeWorkerUploadKeys.contains(fileRowId)) {
                uploadStallStates.remove(fileRowId)
                removeStalledTransferBadge(entry.transferId)
                continue
            }
            if (now - entry.lastActiveMs >= STALL_THRESHOLD_MS) {
                addStalledTransferBadge(entry.transferId)
                AppEventLogger.warn(
                    EventCategory.CLOUD,
                    "Upload stalled for 2m 30s — cancelling hung socket and resuming from last verified chunk: ${entry.fileName}"
                )
                BlackBoxLogger.logCloudApi(
                    operation = "UPLOAD_STALL",
                    path = entry.fileName,
                    httpStatus = 0,
                    latencyMs = now - entry.lastActiveMs,
                    detail = "stall watchdog cancelled hung socket"
                )
                entry.lastActiveMs = now
                entry.badgeClearAtMs = now + STALL_BADGE_DWELL_MS
                stallCancelledFileIds.add(fileRowId)
                TeraBoxCloudProvider.cancelActiveCalls(fileRowId)
                activeUploadJobs[fileRowId]?.cancel()
                val retryHash = entry.hash
                val retryIdx = entry.fileIndex
                val retryTransferId = entry.transferId
                scope.launch {
                    delay(5_000L)
                    if (!uploadingKeys.contains(fileRowId)) {
                        handleFileCompleted(retryHash, retryIdx)
                    }
                    delay(STALL_BADGE_DWELL_MS)
                    removeStalledTransferBadge(retryTransferId)
                }
            } else if (entry.badgeClearAtMs > 0L && now >= entry.badgeClearAtMs) {
                entry.badgeClearAtMs = 0L
                removeStalledTransferBadge(entry.transferId)
            }
        }
    }

    private suspend fun reinitSessionDhtAndTrackers(triggerName: String) {
        AppEventLogger.warn(
            EventCategory.TORRENT,
            "3 consecutive stalls on $triggerName — re-initializing session DHT & trackers (keeping active uploads alive)"
        )
        val mgr = synchronized(engineLock) { session } ?: return
        runCatching { synchronized(engineLock) { mgr.stopDht() } }
        delay(1_500L)
        synchronized(engineLock) {
            runCatching { mgr.startDht() }
            runCatching { mgr.reopenNetworkSockets() }
            runCatching { mgr.postDhtStats() }
        }
        val activeTorrents = app.database.torrentDao().getAllSync().filter {
            it.stateEnum in listOf(TorrentState.DOWNLOADING, TorrentState.METADATA, TorrentState.QUEUED)
        }
        for (at in activeTorrents) {
            synchronized(engineLock) {
                findHandleUnsafe(at.infoHash)?.let { h ->
                    runCatching {
                        TorrentTrackers.boostHandle(h)
                        h.forceDHTAnnounce()
                    }
                }
            }
        }
    }

    private fun addStalledTorrentBadge(id: String) {
        val cur = _stalledTorrentIds.value
        if (id !in cur) _stalledTorrentIds.value = cur + id
    }

    private fun removeStalledTorrentBadge(id: String) {
        val cur = _stalledTorrentIds.value
        if (id in cur) _stalledTorrentIds.value = cur - id
    }

    private fun addStalledTransferBadge(id: String) {
        val cur = _stalledTransferIds.value
        if (id !in cur) _stalledTransferIds.value = cur + id
    }

    private fun removeStalledTransferBadge(id: String) {
        val cur = _stalledTransferIds.value
        if (id in cur) _stalledTransferIds.value = cur - id
    }

    private suspend fun ensureEngineStarted(prefs: AppPreferences): SessionManager? =
        withContext(Dispatchers.IO) {
            engineStartMutex.withLock {
                session?.let { return@withLock it }
                return@withLock runCatching {
                    val mgr = SessionManager(false)
                mgr.addListener(object : AlertListener {
                    override fun types(): IntArray = intArrayOf(
                        AlertType.METADATA_RECEIVED.swig(),
                        AlertType.PIECE_FINISHED.swig(),
                        AlertType.FILE_COMPLETED.swig(),
                        AlertType.TORRENT_FINISHED.swig(),
                        AlertType.SAVE_RESUME_DATA.swig(),
                        AlertType.SAVE_RESUME_DATA_FAILED.swig(),
                        AlertType.TORRENT_ERROR.swig()
                    )

                    override fun alert(alert: Alert<*>?) {
                        try {
                            // Never pass alert.handle() across coroutine boundaries — extract primitives only!
                            when (alert) {
                                is MetadataReceivedAlert -> {
                                    val hash = runCatching { alert.handle().infoHash().toHex().lowercase() }.getOrNull() ?: return
                                    scope.launch { syncTorrentFilesToDb(hash) }
                                }
                                is PieceFinishedAlert -> {
                                    val hash = runCatching { alert.handle().infoHash().toHex().lowercase() }.getOrNull() ?: return
                                    lastPieceReceivedMsByHash[hash] = System.currentTimeMillis()
                                }
                                is FileCompletedAlert -> {
                                    val hash = runCatching { alert.handle().infoHash().toHex().lowercase() }.getOrNull() ?: return
                                    val idx = alert.index()
                                    scope.launch { handleFileCompleted(hash, idx) }
                                }
                                is TorrentFinishedAlert -> {
                                    val hash = runCatching { alert.handle().infoHash().toHex().lowercase() }.getOrNull() ?: return
                                    scope.launch { handleTorrentFinished(hash) }
                                }
                                is SaveResumeDataAlert -> {
                                    val hash = runCatching { alert.handle().infoHash().toHex().lowercase() }.getOrNull()
                                    val buf = runCatching { AddTorrentParams.writeResumeDataBuf(alert.params()) }.getOrNull()
                                    if (hash == null || buf == null) {
                                        pendingResumeSaves.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
                                        return
                                    }
                                    val persistScope = if (::app.isInitialized) app.appScope else scope
                                    persistScope.launch {
                                        try {
                                            persistResumeData(hash, buf)
                                        } finally {
                                            pendingResumeSaves.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
                                        }
                                    }
                                }
                                is SaveResumeDataFailedAlert -> {
                                    pendingResumeSaves.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
                                    val hash = runCatching { alert.handle().infoHash().toHex().lowercase() }.getOrNull().orEmpty()
                                    val errMsg = runCatching { alert.error()?.message }.getOrNull().orEmpty()
                                    if (errMsg.isNotBlank()) {
                                        AppEventLogger.warn(
                                            EventCategory.TORRENT,
                                            "[FASTRESUME_SYNC] Save failed hash=${hash.take(8)} reason=$errMsg"
                                        )
                                    }
                                }
                                is TorrentErrorAlert -> {
                                    val hash = runCatching { alert.handle().infoHash().toHex().lowercase() }.getOrNull()
                                    val msg = runCatching { alert.error()?.message }.getOrNull()
                                        ?.takeIf { it.isNotBlank() } ?: runCatching { alert.message() }.getOrDefault("Torrent error")
                                    if (!hash.isNullOrBlank()) {
                                        scope.launch {
                                            app.database.torrentDao().getByHash(hash)?.let { t ->
                                                val lower = msg.lowercase()
                                                val isTransient = lower.contains("no such file or directory") ||
                                                    lower.contains("enoent") ||
                                                    lower.contains("try again") ||
                                                    lower.contains("eagain") ||
                                                    lower.contains("resource temporarily unavailable")
                                                if (isTransient) {
                                                    AppEventLogger.warn(EventCategory.TORRENT, "Transient notice [${t.name}]: $msg")
                                                } else {
                                                    AppEventLogger.error(EventCategory.TORRENT, "Torrent error [${t.name}]: $msg")
                                                    app.database.torrentDao().updateState(t.id, TorrentState.ERROR.name, msg)
                                                }
                                            }
                                        }
                                    }
                                }
                                else -> Unit
                            }
                        } catch (_: Throwable) {
                            // Never allow an exception to escape onto libtorrent's native alert thread
                        }
                    }
                })

                val pack = SettingsPack()
                pack.setBoolean(settings_pack.bool_types.enable_dht.swigValue(), true)
                pack.setBoolean(settings_pack.bool_types.enable_lsd.swigValue(), true)
                pack.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), true)
                pack.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), true)
                pack.setBoolean(settings_pack.bool_types.enable_incoming_utp.swigValue(), true)
                pack.setBoolean(settings_pack.bool_types.enable_outgoing_utp.swigValue(), true)
                pack.setBoolean(settings_pack.bool_types.enable_incoming_tcp.swigValue(), true)
                pack.setBoolean(settings_pack.bool_types.enable_outgoing_tcp.swigValue(), true)
                pack.setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), true)
                pack.setBoolean(settings_pack.bool_types.announce_to_all_trackers.swigValue(), true)
                pack.setBoolean(settings_pack.bool_types.prefer_rc4.swigValue(), false)
                // qBittorrent-grade finishing speed: end-game duplicates & finish partial pieces first
                pack.setBoolean(settings_pack.bool_types.strict_end_game_mode.swigValue(), true)
                pack.setBoolean(settings_pack.bool_types.prioritize_partial_pieces.swigValue(), true)
                pack.setString(settings_pack.string_types.dht_bootstrap_nodes.swigValue(), TorrentTrackers.DHT_BOOTSTRAP_NODES)
                pack.setInteger(settings_pack.int_types.auto_manage_interval.swigValue(), 15)
                    // Full multi-episode swarm defaults, capped to 150 peers on ULTRA_LIGHT (<3 GB RAM)
                    pack.setInteger(settings_pack.int_types.aio_threads.swigValue(), profile.aioThreads)
                    pack.setInteger(settings_pack.int_types.connections_limit.swigValue(), profile.connectionsLimit)
                    pack.setInteger(settings_pack.int_types.unchoke_slots_limit.swigValue(), profile.unchokeSlotsLimit)
                    pack.setInteger(settings_pack.int_types.connection_speed.swigValue(), profile.connectionSpeed)
                    pack.setInteger(settings_pack.int_types.torrent_connect_boost.swigValue(), 15)
                    pack.setInteger(settings_pack.int_types.mixed_mode_algorithm.swigValue(), 0) // prefer_tcp
                    pack.setInteger(settings_pack.int_types.peer_connect_timeout.swigValue(), 10)
                    pack.setInteger(settings_pack.int_types.handshake_timeout.swigValue(), 10)
                    pack.setInteger(settings_pack.int_types.max_out_request_queue.swigValue(), profile.maxOutRequestQueue)
                    pack.setInteger(settings_pack.int_types.max_allowed_in_request_queue.swigValue(), profile.maxAllowedInRequestQueue)
                    pack.setInteger(settings_pack.int_types.active_downloads.swigValue(), profile.activeDownloads)
                    pack.setInteger(settings_pack.int_types.active_seeds.swigValue(), profile.activeSeeds)
                    pack.setInteger(settings_pack.int_types.active_limit.swigValue(), profile.activeLimit)
                    pack.setInteger(settings_pack.int_types.file_pool_size.swigValue(), profile.filePoolSize)
                    pack.setInteger(settings_pack.int_types.max_queued_disk_bytes.swigValue(), profile.maxQueuedDiskBytes)
                    pack.setInteger(settings_pack.int_types.send_buffer_watermark.swigValue(), profile.sendBufferWatermark)
                    pack.setInteger(settings_pack.int_types.send_buffer_low_watermark.swigValue(), profile.sendBufferLowWatermark)
                    pack.setInteger(settings_pack.int_types.stop_tracker_timeout.swigValue(), profile.stopTrackerTimeout)
                    pack.setInteger(settings_pack.int_types.close_file_interval.swigValue(), 30)
                    pack.setInteger(settings_pack.int_types.download_rate_limit.swigValue(), prefs.maxDownloadKbps * 1024)
                    pack.setInteger(settings_pack.int_types.upload_rate_limit.swigValue(), prefs.maxUploadKbps * 1024)
                    lastDlCapKbps = prefs.maxDownloadKbps
                    lastUlCapKbps = prefs.maxUploadKbps

                    // CRITICAL for Android 11 low-RAM / 32-bit ARM / large torrents:
                    // Switch libtorrent 2.x from mmap disk I/O to POSIX pread/pwrite (sparse storage on Linux).
                    val params = SessionParams(pack)
                    params.setPosixDiskIO()
                    mgr.start(params)
                    synchronized(engineLock) {
                        session = mgr
                        activeSessionRef = mgr
                    }
                    applyNetworkAndSpeedSettings(prefs, force = true)
                    engineReady = true
                    engineError = null
                    ramGuardApplied = false
                    idleSinceMs = 0L
                    com.example.diagnostics.SystemTelemetryMonitor.engineMetricsProvider = {
                        com.example.diagnostics.EngineMemorySnapshot(
                            activePeers = lastObservedActivePeers,
                            currentConnectionLimit = lastAppliedConnLimit.takeIf { it > 0 } ?: memoryController.currentLimit,
                            uploadBufferBytes = com.example.workers.UploadScheduler.activeCount().toLong() * 64L * 1024L,
                            downloadBufferBytes = profile.maxQueuedDiskBytes.toLong()
                        )
                    }
                    AppEventLogger.info(
                        EventCategory.TORRENT,
                        "libtorrent4j lazy-started (${profile.tier.label}, POSIX sparse): conn=${memoryController.currentLimit} (cfg=${prefs.maxGlobalConnections}) port=${prefs.listenPort}"
                    )
                    mgr
                }.onFailure { e ->
                    engineReady = false
                    val rootCause = generateSequence(e.cause) { it.cause }.lastOrNull()?.message
                    val abis = Build.SUPPORTED_ABIS.joinToString(", ")
                    val detail = buildString {
                        append("libtorrent4j unavailable: ")
                        append(rootCause ?: e.message ?: e::class.java.simpleName)
                        append(" (ABI: ").append(abis).append(", API ").append(Build.VERSION.SDK_INT).append(")")
                    }
                    engineError = detail
                    _serviceStatus.value = detail
                    AppEventLogger.error(EventCategory.TORRENT, detail)
                }.getOrNull()
            }
        }

    private suspend fun shutdownEngineSession(reason: String) = withContext(Dispatchers.IO) {
        engineStartMutex.withLock {
            val mgr = synchronized(engineLock) { session } ?: return@withLock
            flushResumeDataBeforeStop(timeoutMs = 1_500L)
            synchronized(engineLock) {
                runCatching { mgr.pause() }
                runCatching { mgr.stop() }
                session = null
                activeSessionRef = null
            }
            engineReady = false
            ramGuardApplied = false
            _trackersByTorrent.value = emptyMap()
            _speedHistory.value = emptyList()
            TeraBoxCloudProvider.updateBuiltInDownloadSpeed(0L)
            _serviceStatus.value = "Idle (libtorrent4j stopped • RAM freed)"
            AppEventLogger.info(EventCategory.MEMORY, reason)
        }
    }

    private fun isAltScheduleActiveNow(prefs: AppPreferences): Boolean {
        if (!prefs.scheduleAltLimits) return false
        val cal = java.util.Calendar.getInstance()
        val dow = cal.get(java.util.Calendar.DAY_OF_WEEK) // 1=Sun..7=Sat
        val dayMatch = when (prefs.scheduleDays) {
            "EVERY_DAY" -> true
            "WEEKDAYS" -> dow in java.util.Calendar.MONDAY..java.util.Calendar.FRIDAY
            "WEEKENDS" -> dow == java.util.Calendar.SATURDAY || dow == java.util.Calendar.SUNDAY
            else -> prefs.scheduleDays.split(',').mapNotNull { it.trim().toIntOrNull() }.contains(dow)
        }
        if (!dayMatch) return false
        val nowMin = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
        val fromMin = prefs.scheduleFromHour * 60 + prefs.scheduleFromMinute
        val toMin = prefs.scheduleToHour * 60 + prefs.scheduleToMinute
        return if (fromMin <= toMin) {
            nowMin in fromMin until toMin
        } else {
            nowMin >= fromMin || nowMin < toMin
        }
    }

    private suspend fun applySpeedLimits(force: Boolean = false) {
        val mgr = synchronized(engineLock) { session } ?: return
        val prefs = app.preferencesRepository.preferences.first()
        val activeProfile = _activeEngineProfile.value
        val useAlt = prefs.altModeEnabled || isAltScheduleActiveNow(prefs)
        _altLimitsActive.value = useAlt
        val effDl = when {
            useAlt -> prefs.altDownloadKbps
            activeProfile == TorrentEngineProfile.TRADITIONAL -> prefs.traditionalDownloadLimitKbps
            else -> prefs.maxDownloadKbps
        }
        val effUl = when {
            useAlt -> prefs.altUploadKbps
            activeProfile == TorrentEngineProfile.TRADITIONAL -> prefs.traditionalUploadLimitKbps
            else -> prefs.maxUploadKbps
        }
        val tradActiveLimit = if (activeProfile == TorrentEngineProfile.TRADITIONAL) prefs.traditionalMaxActiveTorrents else profile.activeLimit
        val tradActiveDownloads = if (activeProfile == TorrentEngineProfile.TRADITIONAL) prefs.traditionalMaxActiveDownloads else profile.activeDownloads
        val tradPerTorrentConn = if (activeProfile == TorrentEngineProfile.TRADITIONAL) prefs.traditionalMaxPerTorrentConnections else 0
        val profileChanged = lastAppliedProfile != activeProfile
        if (!force && !profileChanged && effDl == lastDlCapKbps && effUl == lastUlCapKbps &&
            tradActiveLimit == lastAppliedTradActiveLimit &&
            tradActiveDownloads == lastAppliedTradActiveDownloads &&
            tradPerTorrentConn == lastAppliedTradPerTorrentConn
        ) return

        val pack = SettingsPack()
        pack.setInteger(settings_pack.int_types.download_rate_limit.swigValue(), effDl * 1024)
        pack.setInteger(settings_pack.int_types.upload_rate_limit.swigValue(), effUl * 1024)
        pack.setBoolean(settings_pack.bool_types.rate_limit_ip_overhead.swigValue(), prefs.rateLimitIpOverhead)
        pack.setInteger(settings_pack.int_types.mixed_mode_algorithm.swigValue(), if (prefs.rateLimitUtp) 1 else 0)
        pack.setInteger(settings_pack.int_types.active_limit.swigValue(), tradActiveLimit)
        pack.setInteger(settings_pack.int_types.active_downloads.swigValue(), tradActiveDownloads)
        if (activeProfile == TorrentEngineProfile.TRADITIONAL) {
            val targetGlobalConn = if (memoryController.isReduced) {
                minOf(prefs.traditionalMaxGlobalConnections, memoryController.currentLimit)
            } else {
                minOf(
                    prefs.traditionalMaxGlobalConnections,
                    memoryController.currentLimit.coerceAtLeast(prefs.traditionalMaxGlobalConnections.coerceAtMost(profile.connectionsLimit * 2))
                )
            }
            pack.setInteger(settings_pack.int_types.connections_limit.swigValue(), targetGlobalConn)
            lastAppliedConnLimit = targetGlobalConn
        } else if (profileChanged) {
            val seqGlobalConn = if (prefs.maxGlobalConnectionsEnabled) {
                minOf(prefs.maxGlobalConnections, profile.connectionsLimit)
            } else {
                profile.connectionsLimit
            }
            val effectiveSeqConn = minOf(seqGlobalConn, memoryController.currentLimit)
            pack.setInteger(settings_pack.int_types.connections_limit.swigValue(), effectiveSeqConn)
            lastAppliedConnLimit = effectiveSeqConn
        }
        synchronized(engineLock) {
            runCatching { mgr.applySettings(pack) }
            if (activeProfile == TorrentEngineProfile.TRADITIONAL && prefs.traditionalMaxPerTorrentConnections > 0) {
                mgr.swig()?.get_torrents()?.let { vec ->
                    for (i in 0 until vec.size) {
                        val h = TorrentHandle(vec.get(i))
                        if (h.isValid) runCatching { h.swig().set_max_connections(prefs.traditionalMaxPerTorrentConnections) }
                    }
                }
            }
        }
        lastDlCapKbps = effDl
        lastUlCapKbps = effUl
        lastAppliedProfile = activeProfile
        lastAppliedTradActiveLimit = tradActiveLimit
        lastAppliedTradActiveDownloads = tradActiveDownloads
        lastAppliedTradPerTorrentConn = tradPerTorrentConn
    }

    private suspend fun applyNetworkAndSpeedSettings(prefs: AppPreferences, force: Boolean = false) {
        val mgr = synchronized(engineLock) { session } ?: return
        val pack = SettingsPack()
        // Speed & Rate Limits
        val useAlt = prefs.altModeEnabled || isAltScheduleActiveNow(prefs)
        _altLimitsActive.value = useAlt
        val effDl = if (useAlt) prefs.altDownloadKbps else prefs.maxDownloadKbps
        val effUl = if (useAlt) prefs.altUploadKbps else prefs.maxUploadKbps
        pack.setInteger(settings_pack.int_types.download_rate_limit.swigValue(), effDl * 1024)
        pack.setInteger(settings_pack.int_types.upload_rate_limit.swigValue(), effUl * 1024)
        pack.setBoolean(settings_pack.bool_types.rate_limit_ip_overhead.swigValue(), prefs.rateLimitIpOverhead)
        pack.setInteger(settings_pack.int_types.mixed_mode_algorithm.swigValue(), if (prefs.rateLimitUtp) 1 else 0)
        lastDlCapKbps = effDl
        lastUlCapKbps = effUl

        // Peer Connection Protocol
        val enableTcp = prefs.peerProtocol == "TCP_AND_UTP" || prefs.peerProtocol == "TCP"
        val enableUtp = prefs.peerProtocol == "TCP_AND_UTP" || prefs.peerProtocol == "UTP"
        pack.setBoolean(settings_pack.bool_types.enable_incoming_tcp.swigValue(), enableTcp)
        pack.setBoolean(settings_pack.bool_types.enable_outgoing_tcp.swigValue(), enableTcp)
        pack.setBoolean(settings_pack.bool_types.enable_incoming_utp.swigValue(), enableUtp)
        pack.setBoolean(settings_pack.bool_types.enable_outgoing_utp.swigValue(), enableUtp)

        // Listening Port + UPnP / NAT-PMP
        val port = prefs.listenPort.coerceIn(1024, 65535)
        pack.setString(settings_pack.string_types.listen_interfaces.swigValue(), "0.0.0.0:$port,[::]:$port")
        pack.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), prefs.useUpnpNatPmp)
        pack.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), prefs.useUpnpNatPmp)

        // Connections & Upload Slots (gradually managed by MemoryPressureController, bounded by DeviceProfile)
        val globalConn = if (prefs.maxGlobalConnectionsEnabled) {
            minOf(prefs.maxGlobalConnections, profile.connectionsLimit)
        } else {
            profile.connectionsLimit
        }
        val effectiveConn = minOf(globalConn, memoryController.currentLimit)
        val globalSlots = if (prefs.maxGlobalUploadSlotsEnabled) {
            minOf(prefs.maxGlobalUploadSlots, profile.unchokeSlotsLimit)
        } else {
            profile.unchokeSlotsLimit
        }
        lastAppliedConnLimit = effectiveConn
        pack.setInteger(settings_pack.int_types.connections_limit.swigValue(), effectiveConn)
        pack.setInteger(settings_pack.int_types.unchoke_slots_limit.swigValue(), globalSlots)

        // Proxy Server
        val pType = when (prefs.proxyType) {
            "SOCKS5" -> if (prefs.proxyAuthEnabled && prefs.proxyUsername.isNotBlank()) {
                settings_pack.proxy_type_t.socks5_pw
            } else settings_pack.proxy_type_t.socks5
            "SOCKS4" -> settings_pack.proxy_type_t.socks4
            "HTTP" -> if (prefs.proxyAuthEnabled && prefs.proxyUsername.isNotBlank()) {
                settings_pack.proxy_type_t.http_pw
            } else settings_pack.proxy_type_t.http
            else -> settings_pack.proxy_type_t.none
        }
        pack.setInteger(settings_pack.int_types.proxy_type.swigValue(), pType.swigValue())
        if (pType != settings_pack.proxy_type_t.none && prefs.proxyHost.isNotBlank()) {
            pack.setString(settings_pack.string_types.proxy_hostname.swigValue(), prefs.proxyHost.trim())
            pack.setInteger(settings_pack.int_types.proxy_port.swigValue(), prefs.proxyPort.coerceIn(1, 65535))
            pack.setBoolean(settings_pack.bool_types.proxy_hostnames.swigValue(), prefs.proxyHostnameLookup)
            pack.setBoolean(settings_pack.bool_types.proxy_peer_connections.swigValue(), prefs.proxyForBitTorrent || prefs.proxyForPeers)
            pack.setBoolean(settings_pack.bool_types.proxy_tracker_connections.swigValue(), prefs.proxyForBitTorrent || prefs.proxyForGeneral)
            pack.setBoolean(settings_pack.bool_types.proxy_send_host_in_connect.swigValue(), prefs.proxyForGeneral)
            if (prefs.proxyAuthEnabled) {
                val pw = runCatching {
                    if (prefs.proxyEncryptedPassword.isNotBlank()) com.example.data.CredentialVault.decrypt(prefs.proxyEncryptedPassword) else ""
                }.getOrDefault("")
                pack.setString(settings_pack.string_types.proxy_username.swigValue(), prefs.proxyUsername)
                pack.setString(settings_pack.string_types.proxy_password.swigValue(), pw)
            }
        }
        pack.setBoolean(settings_pack.bool_types.apply_ip_filter_to_trackers.swigValue(), prefs.ipFilterApplyToTrackers)

        synchronized(engineLock) {
            runCatching { mgr.applySettings(pack) }
            // Apply LAN rate-limit peer class filter
            runCatching {
                val peerClassFilter = org.libtorrent4j.swig.ip_filter()
                if (!prefs.rateLimitLan) {
                    val ec = org.libtorrent4j.swig.error_code()
                    listOf(
                        "10.0.0.0" to "10.255.255.255",
                        "172.16.0.0" to "172.31.255.255",
                        "192.168.0.0" to "192.168.255.255",
                        "127.0.0.0" to "127.255.255.255"
                    ).forEach { (s, e) ->
                        val a1 = org.libtorrent4j.swig.address.from_string(s, ec)
                        val a2 = org.libtorrent4j.swig.address.from_string(e, ec)
                        peerClassFilter.add_rule(a1, a2, 2L)
                    }
                }
                mgr.swig().set_peer_class_filter(peerClassFilter)
            }
            if (force) {
                runCatching { mgr.reopenNetworkSockets() }
            }
        }

        // Apply per-torrent connection/slot caps & speed limits
        val perConn = if (prefs.maxPerTorrentConnectionsEnabled) prefs.maxPerTorrentConnections else 500
        val perSlots = if (prefs.maxPerTorrentUploadSlotsEnabled) prefs.maxPerTorrentUploadSlots else 100
        val all = app.database.torrentDao().getAllSync()
        synchronized(engineLock) {
            for (t in all) {
                findHandleUnsafe(t.infoHash)?.let { h ->
                    runCatching {
                        h.swig().set_max_connections(perConn)
                        h.swig().set_max_uploads(perSlots)
                        if (t.maxDlLimitKbps > 0) h.setDownloadLimit(t.maxDlLimitKbps * 1024) else h.setDownloadLimit(-1)
                        if (t.maxUlLimitKbps > 0) h.setUploadLimit(t.maxUlLimitKbps * 1024) else h.setUploadLimit(-1)
                    }
                }
            }
        }
        applyIpFilter(prefs)
    }

    private suspend fun applyIpFilter(prefs: AppPreferences) {
        val mgr = synchronized(engineLock) { session } ?: return
        if (!prefs.ipFilterEnabled && prefs.bannedIpsText.isBlank()) {
            synchronized(engineLock) {
                runCatching { mgr.swig().set_ip_filter(org.libtorrent4j.swig.ip_filter()) }
            }
            return
        }
        val (filter, count) = withContext(Dispatchers.IO) {
            IpFilterParser.buildFilter(
                blocklistPath = if (prefs.ipFilterEnabled) prefs.ipFilterPath else "",
                manualBannedIps = prefs.bannedIpsText
            )
        }
        synchronized(engineLock) {
            runCatching { mgr.swig().set_ip_filter(filter) }
        }
        AppEventLogger.info(EventCategory.TORRENT, "IP filter applied ($count blocked rule(s))")
    }

    private suspend fun forceStartTorrentById(id: String) {
        val t = app.database.torrentDao().getById(id) ?: return
        val prefs = app.preferencesRepository.preferences.first()
        ensureEngineStarted(prefs)
        synchronized(engineLock) {
            findHandleUnsafe(t.infoHash)?.let { h ->
                runCatching {
                    h.unsetFlags(TorrentFlags.AUTO_MANAGED)
                    h.resume()
                    h.forceReannounce(0, -1)
                }
            }
        }
        app.database.torrentDao().setForceStarted(id, true)
        app.database.torrentDao().updateState(id, TorrentState.DOWNLOADING.name, "")
        AppEventLogger.info(EventCategory.TORRENT, "Force started: ${t.name}")
    }

    private suspend fun forceReannounceTorrent(id: String) {
        val t = app.database.torrentDao().getById(id) ?: return
        synchronized(engineLock) {
            findHandleUnsafe(t.infoHash)?.let { h ->
                runCatching {
                    h.forceReannounce(0, -1)
                    h.forceDHTAnnounce()
                }
            }
        }
        AppEventLogger.info(EventCategory.TORRENT, "Forced tracker + DHT reannounce: ${t.name}")
    }

    private suspend fun setTorrentLocation(id: String, newPath: String) {
        val t = app.database.torrentDao().getById(id) ?: return
        val clean = newPath.trim()
        if (clean.isEmpty()) return
        val destDir = File(clean).apply { mkdirs() }
        synchronized(engineLock) {
            findHandleUnsafe(t.infoHash)?.let { h ->
                runCatching { h.moveStorage(destDir.absolutePath) }
            }
        }
        app.database.torrentDao().updateSaveDir(id, destDir.absolutePath)
        AppEventLogger.info(EventCategory.STORAGE, "Moved storage for ${t.name} -> ${destDir.absolutePath}")
    }

    private suspend fun renameTorrentDisplayAndFolder(id: String, newName: String) {
        val t = app.database.torrentDao().getById(id) ?: return
        val clean = newName.trim().replace('/', '_').replace('\\', '_')
        if (clean.isEmpty()) return
        app.database.torrentDao().renameTorrent(id, clean)
        AppEventLogger.info(EventCategory.TORRENT, "Renamed torrent '${t.name}' -> '$clean'")
    }

    private suspend fun replaceTorrentTrackers(id: String, trackersText: String) {
        val t = app.database.torrentDao().getById(id) ?: return
        val entries = trackersText.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("http://", true) || it.startsWith("https://", true) || it.startsWith("udp://", true) }
            .distinct()
            .mapIndexed { idx, url ->
                AnnounceEntry(url).apply { tier((idx / 2).toShort()) }
            }
            .toList()
        synchronized(engineLock) {
            findHandleUnsafe(t.infoHash)?.let { h ->
                runCatching {
                    h.replaceTrackers(entries)
                    h.forceReannounce(0, -1)
                }
            }
        }
        AppEventLogger.info(EventCategory.TORRENT, "Updated ${entries.size} tracker(s) for ${t.name}")
    }

    private suspend fun setFirstLastPiecesFirst(id: String, enabled: Boolean) {
        val t = app.database.torrentDao().getById(id) ?: return
        app.database.torrentDao().setFirstLastPiecesFirst(id, enabled)
        synchronized(engineLock) {
            findHandleUnsafe(t.infoHash)?.let { h ->
                val ti = runCatching { h.torrentFile() }.getOrNull() ?: return@let
                val numPieces = ti.numPieces()
                if (numPieces <= 0) return@let
                val edgeCount = (numPieces * 0.05).toInt().coerceAtLeast(1).coerceAtMost(numPieces)
                val targetPrio = if (enabled) Priority.TOP_PRIORITY else Priority.DEFAULT
                for (i in 0 until edgeCount) {
                    runCatching {
                        h.piecePriority(i, targetPrio)
                        if (enabled) h.setPieceDeadline(i, 500 + i * 50)
                    }
                }
                for (i in (numPieces - edgeCount) until numPieces) {
                    runCatching {
                        h.piecePriority(i, targetPrio)
                        if (enabled) h.setPieceDeadline(i, 800 + (numPieces - i) * 50)
                    }
                }
            }
        }
        AppEventLogger.info(EventCategory.TORRENT, "First/last 5% pieces priority ${if (enabled) "ON" else "OFF"}: ${t.name}")
    }

    private suspend fun setTorrentOptions(id: String, maxDlKbps: Int, maxUlKbps: Int, shareRatioLimit: Float) {
        val t = app.database.torrentDao().getById(id) ?: return
        val dl = maxDlKbps.coerceAtLeast(0)
        val ul = maxUlKbps.coerceAtLeast(0)
        val ratio = shareRatioLimit.coerceAtLeast(0f)
        app.database.torrentDao().updateTorrentOptions(id, dl, ul, ratio)
        synchronized(engineLock) {
            findHandleUnsafe(t.infoHash)?.let { h ->
                runCatching {
                    h.setDownloadLimit(if (dl > 0) dl * 1024 else -1)
                    h.setUploadLimit(if (ul > 0) ul * 1024 else -1)
                }
            }
        }
        AppEventLogger.info(EventCategory.TORRENT, "Updated options for ${t.name} (DL=${dl}K, UL=${ul}K, Ratio=${ratio})")
    }

    private suspend fun updateTorrentCategoryAndTags(id: String, category: String, tags: String, autoManage: Boolean) {
        val t = app.database.torrentDao().getById(id) ?: return
        val cleanCat = category.trim().replace('/', '_').replace('\\', '_')
        app.database.torrentDao().updateCategoryAndTags(id, cleanCat, tags.trim(), autoManage)
        if (autoManage && cleanCat.isNotEmpty()) {
            val newCloudBase = PathUtils.join("/Torrents", cleanCat)
            app.database.torrentDao().updateTargetCloudPath(id, newCloudBase)
            val baseRoot = if (t.downloadToCloud) sandboxTorrentsDir else localVaultTorrentsDir
            val catDir = File(baseRoot, cleanCat).apply { mkdirs() }
            if (catDir.absolutePath != t.saveDir) {
                synchronized(engineLock) {
                    findHandleUnsafe(t.infoHash)?.let { h -> runCatching { h.moveStorage(catDir.absolutePath) } }
                }
                app.database.torrentDao().updateSaveDir(id, catDir.absolutePath)
            }
        }
        AppEventLogger.info(EventCategory.TORRENT, "Category='$cleanCat' Tags='$tags' AutoManage=$autoManage for ${t.name}")
    }

    private suspend fun startTorrentById(id: String) {
        val t = app.database.torrentDao().getById(id) ?: return
        val prefs = app.preferencesRepository.preferences.first()
        val mgr = synchronized(engineLock) { session } ?: ensureEngineStarted(prefs)
        if (!engineReady || mgr == null) {
            app.database.torrentDao().updateState(id, TorrentState.ERROR.name, engineError ?: "Engine not ready")
            return
        }
        hasActiveBuiltInTorrents = true
        idleSinceMs = 0L
        // Always preserve exact nested hierarchy under the fixed /Torrents/ root
        val saveDir = if (t.saveDir.isNotBlank()) {
            File(t.saveDir)
        } else if (t.downloadToCloud) {
            sandboxTorrentsDir
        } else {
            localVaultTorrentsDir
        }.apply { mkdirs() }
        val normalizedCloudBase = PathUtils.fixedTorrentsBasePath(t.targetCloudPath)
        app.database.torrentDao().upsert(
            t.copy(
                saveDir = saveDir.absolutePath,
                targetCloudPath = normalizedCloudBase,
                state = TorrentState.METADATA.name
            )
        )

        runCatching {
            val activeProfile = _activeEngineProfile.value
            val useSeqFlag = if (activeProfile == TorrentEngineProfile.TRADITIONAL) {
                prefs.traditionalPieceSelectionEnum.usesSequentialFlag
            } else {
                t.sequential
            }
            val flags = if (useSeqFlag) TorrentFlags.SEQUENTIAL_DOWNLOAD else TorrentFlags.AUTO_MANAGED
            if (t.magnetOrUri.startsWith("content://", true) || t.magnetOrUri.startsWith("file://", true)) {
                val cachedFile = TorrentFileStorage.cachedFileForTorrent(applicationContext, t.id)
                val uriBytes: ByteArray? = when {
                    cachedFile.exists() && cachedFile.length() in 1L..MAX_TORRENT_FILE_BYTES -> cachedFile.readBytes()
                    cachedFile.exists() && cachedFile.length() > MAX_TORRENT_FILE_BYTES ->
                        throw IllegalStateException(".torrent file is too large (over 25 MB).")
                    t.magnetOrUri.startsWith("file://", true) -> {
                        val f = Uri.parse(t.magnetOrUri).path?.let { File(it) }
                        when {
                            f == null || !f.exists() || f.length() <= 0L -> null
                            f.length() > MAX_TORRENT_FILE_BYTES ->
                                throw IllegalStateException(".torrent file is too large (over 25 MB).")
                            else -> f.readBytes()
                        }
                    }
                    else -> try {
                        contentResolver.openInputStream(Uri.parse(t.magnetOrUri))?.use { readBytesCapped(it, MAX_TORRENT_FILE_BYTES) }
                    } catch (_: SecurityException) {
                        null
                    }
                }

                if (uriBytes != null && uriBytes.isNotEmpty()) {
                    val persistedFile = if (cachedFile.exists() && cachedFile.length() > 0L) cachedFile
                        else TorrentFileStorage.writeCachedBytes(applicationContext, t.id, uriBytes)
                    val ti = TorrentInfo(uriBytes)
                    val hash = TorrentIdentityHelper.extractSupportedV1Hash(ti)
                        ?: throw IllegalStateException("Pure BitTorrent v2 (.torrent without SHA-1 v1 hash) is not yet supported.")
                    persistTorrentMetadata(hash, uriBytes)
                    val persistedUri = persistedFile?.toURI()?.toString() ?: t.magnetOrUri
                    app.database.torrentDao().upsert(
                        t.copy(
                            infoHash = hash,
                            name = ti.name().ifBlank { t.name },
                            magnetOrUri = persistedUri,
                            saveDir = saveDir.absolutePath,
                            state = TorrentState.DOWNLOADING.name,
                            errorMessage = ""
                        )
                    )
                    val resumeFile = resumeFileFor(t)
                    val existingHandle = synchronized(engineLock) {
                        if (hash.length == 40) findHandleUnsafe(hash) else null
                    }
                    synchronized(engineLock) {
                        if (existingHandle != null) {
                            if (useSeqFlag) existingHandle.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                            else existingHandle.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                            existingHandle.resume()
                        } else {
                            mgr.download(ti, saveDir, resumeFile, null, null, flags)
                        }
                    }
                    syncTorrentFilesToDb(hash)
                } else if (TorrentFileStorage.isRealInfoHash(t.infoHash)) {
                    // Auto-recover legacy torrents whose external content:// grant expired
                    // by resuming via magnet URI using the saved real SHA-1 infoHash.
                    val hash = t.infoHash.lowercase()
                    val encodedName = java.net.URLEncoder.encode(t.name.ifBlank { hash }, "UTF-8")
                    val magnetUri = TorrentTrackers.appendDefaultTrackers("magnet:?xt=urn:btih:$hash&dn=$encodedName")
                    app.database.torrentDao().upsert(
                        t.copy(
                            magnetOrUri = magnetUri,
                            saveDir = saveDir.absolutePath,
                            state = TorrentState.METADATA.name,
                            errorMessage = ""
                        )
                    )
                    synchronized(engineLock) {
                        mgr.download(magnetUri, saveDir, flags)
                        findHandleUnsafe(hash)?.let {
                            TorrentTrackers.boostHandle(it)
                            val wantSeq = if (_activeEngineProfile.value == TorrentEngineProfile.TRADITIONAL) {
                                prefs.traditionalPieceSelectionEnum.usesSequentialFlag
                            } else {
                                t.sequential
                            }
                            if (wantSeq) it.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                            else it.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                        }
                    }
                } else {
                    throw IllegalStateException(
                        "Permission to this .torrent file expired. Delete this item and pick the .torrent file again."
                    )
                }
            } else if (TorrentTrackers.isRemoteTorrentUrl(t.magnetOrUri)) {
                val bytes = TorrentTrackers.downloadRemoteTorrent(t.magnetOrUri)
                if (bytes.size.toLong() > MAX_TORRENT_FILE_BYTES) {
                    throw IllegalStateException("Remote .torrent file is too large (over 25 MB).")
                }
                val persistedFile = TorrentFileStorage.writeCachedBytes(applicationContext, t.id, bytes)
                val ti = TorrentInfo(bytes)
                val hash = TorrentIdentityHelper.extractSupportedV1Hash(ti)
                    ?: throw IllegalStateException("Pure BitTorrent v2 (.torrent without SHA-1 v1 hash) is not yet supported.")
                persistTorrentMetadata(hash, bytes)
                val persistedUri = persistedFile?.toURI()?.toString() ?: t.magnetOrUri
                app.database.torrentDao().upsert(
                    t.copy(
                        infoHash = hash,
                        name = ti.name().ifBlank { t.name },
                        magnetOrUri = persistedUri,
                        saveDir = saveDir.absolutePath,
                        state = TorrentState.DOWNLOADING.name,
                        errorMessage = ""
                    )
                )
                val resumeFile = resumeFileFor(t)
                val existingHandle = synchronized(engineLock) {
                    if (hash.length == 40) findHandleUnsafe(hash) else null
                }
                synchronized(engineLock) {
                    if (existingHandle != null) {
                        if (useSeqFlag) existingHandle.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                        else existingHandle.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                        existingHandle.resume()
                        TorrentTrackers.boostHandle(existingHandle)
                    } else {
                        mgr.download(ti, saveDir, resumeFile, null, null, flags)
                        findHandleUnsafe(hash)?.let { TorrentTrackers.boostHandle(it) }
                    }
                }
                syncTorrentFilesToDb(hash)
            } else {
                val hash = extractInfoHash(t.magnetOrUri).lowercase()
                val rawMagnet = if (t.magnetOrUri.startsWith("magnet:", true)) t.magnetOrUri
                else "magnet:?xt=urn:btih:$hash&dn=${java.net.URLEncoder.encode(t.name, "UTF-8")}"
                val magnetUri = TorrentTrackers.appendDefaultTrackers(rawMagnet)
                val existingHandle = synchronized(engineLock) {
                    if (hash.length == 40) findHandleUnsafe(hash) else null
                }
                if (existingHandle != null) {
                    synchronized(engineLock) {
                        findHandleUnsafe(hash)?.let { h ->
                            runCatching {
                                TorrentTrackers.boostHandle(h)
                                val wantSeq = if (_activeEngineProfile.value == TorrentEngineProfile.TRADITIONAL) {
                                    prefs.traditionalPieceSelectionEnum.usesSequentialFlag
                                } else {
                                    t.sequential
                                }
                                if (wantSeq) h.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                                else h.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                                if (!t.forceStarted) h.setFlags(TorrentFlags.AUTO_MANAGED)
                                h.resume()
                            }
                        }
                    }
                } else {
                    synchronized(engineLock) {
                        mgr.download(magnetUri, saveDir, flags)
                        if (hash.length == 40) {
                            findHandleUnsafe(hash)?.let {
                                TorrentTrackers.boostHandle(it)
                                val wantSeq = if (_activeEngineProfile.value == TorrentEngineProfile.TRADITIONAL) {
                                    prefs.traditionalPieceSelectionEnum.usesSequentialFlag
                                } else {
                                    t.sequential
                                }
                                if (wantSeq) it.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                                else it.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                            }
                        }
                    }
                }
            }
        }.onFailure { e ->
            app.database.torrentDao().updateState(id, TorrentState.ERROR.name, e.message ?: "Failed to start torrent")
        }
    }

    private suspend fun pauseTorrentById(id: String) {
        val t = app.database.torrentDao().getById(id) ?: return
        synchronized(engineLock) {
            findHandle(t)?.let {
                runCatching {
                    if (it.isValid) {
                        it.saveResumeData()
                        it.pause()
                    }
                }
            }
        }
        app.database.torrentDao().updateState(id, TorrentState.PAUSED.name)
        torrentStallStates.remove(id)
        removeStalledTorrentBadge(id)
        com.example.workers.AutoSyncCoordinator.triggerSoon(app)
    }

    private suspend fun resumeTorrentById(id: String) {
        val t = app.database.torrentDao().getById(id) ?: return
        torrentStallStates.remove(id) // Grant fresh 15s grace period on manual resume
        val resumed = synchronized(engineLock) {
            val h = findHandle(t)
            if (h != null && runCatching { h.isValid }.getOrDefault(false)) {
                runCatching { h.resume() }.isSuccess
            } else false
        }
        if (resumed) {
            app.database.torrentDao().updateState(id, TorrentState.DOWNLOADING.name)
        } else {
            startTorrentById(id)
        }
    }

    private suspend fun pauseAll() {
        app.database.torrentDao().getAllSync().forEach { t ->
            if (t.stateEnum !in listOf(TorrentState.COMPLETED, TorrentState.PAUSED)) {
                synchronized(engineLock) {
                    findHandle(t)?.let {
                        runCatching {
                            if (it.isValid) {
                                it.saveResumeData()
                                it.pause()
                            }
                        }
                    }
                }
                app.database.torrentDao().updateState(t.id, TorrentState.PAUSED.name)
            }
        }
    }

    private suspend fun resumeAll() {
        app.database.torrentDao().getAllSync().forEach { t ->
            if (t.stateEnum in listOf(TorrentState.PAUSED, TorrentState.PAUSED_CAP, TorrentState.ERROR)) {
                resumeTorrentById(t.id)
            }
        }
    }

    private suspend fun recheckTorrent(id: String) {
        val t = app.database.torrentDao().getById(id) ?: return
        synchronized(engineLock) {
            findHandle(t)?.let { runCatching { if (it.isValid) it.forceRecheck() } }
        }
    }

    private suspend fun setSequential(id: String, sequential: Boolean) {
        val t = app.database.torrentDao().getById(id) ?: return
        app.database.torrentDao().setSequential(id, sequential)
        synchronized(engineLock) {
            findHandle(t)?.let { h ->
                runCatching {
                    if (h.isValid) {
                        if (sequential) h.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                        else h.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                    }
                }
            }
        }
    }

    private suspend fun setFastestFirst(id: String, enabled: Boolean) {
        val t = app.database.torrentDao().getById(id) ?: return
        app.database.torrentDao().setFastestFirst(id, enabled)
        srtfScheduler.invalidatePriorityCache(id)
        val prefs = app.preferencesRepository.preferences.first()
        val snap = snapshotStatus(t.infoHash) ?: return
        if (snap.hasMetadata) {
            runSrtfTickForTorrent(
                t.copy(fastestFirst = enabled),
                snap.downloadRate,
                snap.numSeeds,
                snap.numPeers,
                prefs.srtfWindowSize
            )
        }
    }

    private suspend fun addTracker(id: String, url: String) {
        val t = app.database.torrentDao().getById(id) ?: return
        val clean = url.trim()
        if (clean.isEmpty()) return
        synchronized(engineLock) {
            findHandleUnsafe(t.infoHash)?.let { h ->
                runCatching {
                    h.addTracker(AnnounceEntry(clean))
                    h.forceReannounce(0, -1)
                }
            }
        }
    }

    private suspend fun boostTrackers(id: String?) {
        val targets = if (id.isNullOrBlank()) {
            app.database.torrentDao().getAllSync().filter {
                it.stateEnum !in listOf(TorrentState.COMPLETED, TorrentState.PAUSED)
            }
        } else {
            listOfNotNull(app.database.torrentDao().getById(id))
        }
        var totalAdded = 0
        for (t in targets) {
            totalAdded += synchronized(engineLock) {
                findHandleUnsafe(t.infoHash)?.let { h ->
                    runCatching { TorrentTrackers.boostHandle(h) }.getOrDefault(0)
                } ?: 0
            }
        }
        _serviceStatus.value = "Boosted ${targets.size} torrent(s) (+$totalAdded trackers)"
        AppEventLogger.info(EventCategory.TORRENT, "Boosted ${targets.size} torrent(s) (+$totalAdded trackers)")
    }

    private suspend fun removeTorrentById(id: String, deleteTemp: Boolean) {
        val prefix = "$id::"
        // Cancel any in-flight uploads, WorkManager tasks, and HTTP calls BEFORE deleting local files or DB rows
        TorrentFileUploadWorker.cancelForTorrent(applicationContext, id)
        TeraBoxCloudProvider.cancelActiveCallsForPrefix(prefix)
        activeUploadJobs.entries.toList().forEach { (key, job) ->
            if (key.startsWith(prefix)) {
                job.cancel()
                activeUploadJobs.remove(key)
            }
        }
        uploadStallStates.entries.toList().forEach { (key, st) ->
            if (key.startsWith(prefix)) {
                removeStalledTransferBadge(st.transferId)
                uploadStallStates.remove(key)
            }
        }
        stallCancelledFileIds.removeIf { it.startsWith(prefix) }
        torrentStallStates.remove(id)
        removeStalledTorrentBadge(id)

        val t = app.database.torrentDao().getById(id)
        if (t != null) {
            synchronized(engineLock) {
                findHandleUnsafe(t.infoHash)?.let { h ->
                    runCatching { session?.remove(h) }
                }
            }
            if (deleteTemp && t.saveDir.isNotBlank()) {
                deleteTorrentFilesAndPruneEmptyDirs(t)
            }
            lastSandboxScanMs = 0L
        }
        TorrentFileStorage.deleteCachedFile(applicationContext, id)
        uploadRetryAttempts.keys.removeIf { it.startsWith(prefix) }
        uploadNextRetryMs.keys.removeIf { it.startsWith(prefix) }
        queuedTransferIds.keys.removeIf { it.startsWith(prefix) }
        seedingStoppedTorrentIds.remove(id)
        srtfScheduler.clearTorrent(id)
        lastTraditionalSigByTorrent.remove(id)
        lastTraditionalActiveIndicesByTorrent.remove(id)
        lastTraditionalTierByTorrent.remove(id)
        lastAdaptiveLogMsByTorrent.remove(id)
        lastFileSelectionLogMsByTorrent.remove(id)
        fileCompletionLocks.keys.removeIf { it.startsWith(prefix) }
        lastCompletionDeferLogMs.keys.removeIf { it.startsWith(prefix) }
        lastGuardRecoveryMsByTorrent.remove(id)
        fastResumeStore.deleteForTorrent(t?.infoHash.orEmpty(), id)
        fastResumeStore.clearMutex(t?.infoHash.orEmpty())
        app.database.uploadCheckpointDao().deleteForTorrentPrefix(prefix)
        app.database.torrentFileDao().deleteForTorrent(id)
        app.database.torrentDao().deleteById(id)
        AppEventLogger.info(EventCategory.TORRENT, "Removed torrent: ${t?.name ?: id}")
    }

    private suspend fun applyFilePriorities(torrentId: String) {
        val t = app.database.torrentDao().getById(torrentId) ?: return
        srtfScheduler.invalidatePriorityCache(torrentId)
        lastTraditionalSigByTorrent.remove(torrentId)
        lastTraditionalTierByTorrent.remove(torrentId)
        val prefs = app.preferencesRepository.preferences.first()
        val snap = snapshotStatus(t.infoHash) ?: return
        if (snap.hasMetadata) {
            val sandboxBytes = computeSandboxBytes()
            val fillRatio = if (lastCapBytes > 0L) (sandboxBytes.toFloat() / lastCapBytes.toFloat()).coerceIn(0f, 1f) else 0f
            if (_activeEngineProfile.value == TorrentEngineProfile.TRADITIONAL) {
                applyTraditionalPrioritiesForTorrent(
                    t = t,
                    prefs = prefs,
                    force = true,
                    sandboxFillRatio = fillRatio,
                    isLargeCapActive = lastLargeCapActive,
                    dlSpeedBps = snap.downloadRate
                )
            } else {
                runSrtfTickForTorrent(
                    t = t,
                    dlSpeedBps = snap.downloadRate,
                    seeds = snap.numSeeds,
                    peers = snap.numPeers,
                    windowSize = prefs.srtfWindowSize,
                    sandboxFillRatio = fillRatio,
                    skipSidecarMetadata = prefs.skipSidecarMetadata,
                    downloadSubtitlesLast = prefs.downloadSubtitlesLast
                )
            }
            return
        }
        val dbFiles = app.database.torrentFileDao().getForTorrentSync(torrentId)
        val uploadedIndices = app.database.torrentTaskLedgerDao().getUploadedIndices(t.infoHash.lowercase()).toSet()
        val priorities = Array(dbFiles.size) { Priority.DEFAULT }
        dbFiles.forEach { f ->
            if (f.fileIndex in priorities.indices) {
                priorities[f.fileIndex] = if (f.fileIndex in uploadedIndices || f.cloudUploaded) {
                    Priority.IGNORE
                } else {
                    when (f.priorityEnum) {
                        TorrentFilePriority.SKIP -> Priority.IGNORE
                        TorrentFilePriority.NORMAL -> Priority.DEFAULT
                        TorrentFilePriority.HIGH -> Priority.SIX
                        TorrentFilePriority.MAX -> Priority.TOP_PRIORITY
                    }
                }
            }
        }
        synchronized(engineLock) {
            findHandleUnsafe(t.infoHash)?.let { h ->
                runCatching {
                    h.prioritizeFiles(priorities)
                    h.saveResumeData()
                }
            }
        }
    }

    private suspend fun runSrtfTickForTorrent(
        t: TorrentEntity,
        dlSpeedBps: Long,
        seeds: Int,
        peers: Int,
        windowSize: Int,
        sandboxFillRatio: Float = 0f,
        skipSidecarMetadata: Boolean = true,
        downloadSubtitlesLast: Boolean = true
    ) {
        val dbFiles = app.database.torrentFileDao().getForTorrentSync(t.id)
        if (dbFiles.isEmpty()) return
        val fileProg = synchronized(engineLock) {
            findHandleUnsafe(t.infoHash)?.let { h ->
                runCatching { h.fileProgress() }.getOrNull()
            }
        }
        val targetDrive = if (t.downloadToCloud && t.targetDriveId.isNotBlank()) {
            app.database.driveDao().getById(t.targetDriveId)
        } else null
        val isTeraBox = targetDrive?.protocolEnum == com.example.data.DriveProtocol.TERABOX

        val uploadedLedgerIndices = app.database.torrentTaskLedgerDao().getUploadedIndices(t.infoHash.lowercase()).toSet()
        val enforcedFiles = if (uploadedLedgerIndices.isEmpty()) dbFiles else dbFiles.map { f ->
            if (f.fileIndex in uploadedLedgerIndices) f.copy(cloudUploaded = true, priority = TorrentFilePriority.SKIP.name) else f
        }

        val isLargeSequentialCloud = t.downloadToCloud && t.totalBytes > LARGE_TORRENT_THRESHOLD_BYTES
        val result = srtfScheduler.rankAndPlan(
            torrentId = t.id,
            files = enforcedFiles,
            fileProgress = fileProg,
            totalDownloadSpeedBps = dlSpeedBps,
            seeds = seeds,
            peers = peers,
            windowSize = if (isLargeSequentialCloud) 1 else windowSize.coerceAtMost(profile.srtfWindowCap.coerceAtLeast(3)),
            fastestFirstEnabled = if (isLargeSequentialCloud) false else t.fastestFirst,
            sandboxFillRatio = sandboxFillRatio,
            isTeraBoxTarget = isTeraBox,
            skipSidecarMetadata = skipSidecarMetadata,
            downloadSubtitlesLast = downloadSubtitlesLast
        )
        // Hard-lock Priority.IGNORE on every file marked UPLOADED in ledger OR already DOWNLOAD_COMPLETE/later
        val finalPriorities = result.priorityArray.copyOf()
        for (f in enforcedFiles) {
            if (f.fileIndex in finalPriorities.indices && (f.fileIndex in uploadedLedgerIndices || f.isDownloadDoneOrLater || f.isEffectivePadding)) {
                finalPriorities[f.fileIndex] = Priority.IGNORE
            }
        }
        if (srtfScheduler.shouldApplyPriorities(t.id, finalPriorities)) {
            synchronized(engineLock) {
                findHandleUnsafe(t.infoHash)?.let { h ->
                    runCatching {
                        h.prioritizeFiles(finalPriorities)
                        h.saveResumeData()
                    }
                }
            }
        }
        emitConveyorStatus {
            it.copy(
                activeDownloadName = result.activeDownloadFile?.fileName.orEmpty(),
                activeDownloadSpeedBps = result.activeDownloadSpeedBps,
                activeDownloadEtaSeconds = result.activeDownloadEtaSeconds,
                modeLabel = if (ramGuardApplied) "RAM GUARD" else result.windowDecision.modeLabel
            )
        }
        // Only write changed rows and batch them in ONE Room transaction to stop SQLite/Compose storms
        val existingById = dbFiles.associateBy { it.id }
        val changed = result.plans.filter { plan ->
            val prev = existingById[plan.fileId] ?: return@filter true
            prev.downloadedBytes != plan.downloadedBytes ||
                prev.speedBytesPerSec != plan.speedBytesPerSec ||
                prev.etaSeconds != plan.etaSeconds ||
                prev.isInActiveWindow != plan.isInActiveWindow ||
                prev.isFastestNext != plan.isFastestNext ||
                prev.isStalled != plan.isStalled
        }
        if (changed.isNotEmpty()) {
            val fileDao = app.database.torrentFileDao()
            app.database.withTransaction {
                changed.forEach { plan ->
                    fileDao.updateSrtfTelemetry(
                        id = plan.fileId,
                        downloaded = plan.downloadedBytes,
                        speedBps = plan.speedBytesPerSec,
                        etaSeconds = plan.etaSeconds,
                        etaScore = plan.etaScore,
                        inWindow = plan.isInActiveWindow,
                        isFastest = plan.isFastestNext,
                        isStalled = plan.isStalled
                    )
                }
            }
        }
    }

    /**
     * Serialized, zero-interruption live handover between [TorrentEngineProfile.SEQUENTIAL]
     * and [TorrentEngineProfile.TRADITIONAL].
     *
     * Guarantees:
     * - NEVER stops, pauses, restarts, removes, or re-adds torrents.
     * - NEVER recreates the libtorrent4j session or calls reopenNetworkSockets().
     * - NEVER resets downloaded pieces/progress or interrupts active TeraBox uploads.
     * - Persists `pendingTorrentEngineProfile` before handover and clears it after confirmation
     *   so process death recovers the last confirmed profile cleanly.
     */
    private suspend fun switchEngineProfile(target: TorrentEngineProfile) = profileHandoverMutex.withLock {
        val current = _activeEngineProfile.value
        if (current == target && _profileSwitchState.value is ProfileSwitchState.Active) {
            return@withLock
        }
        _profileSwitchState.value = ProfileSwitchState.Switching(from = current, to = target)
        AppEventLogger.info(
            EventCategory.PROFILE_SWITCH,
            "Starting live handover ${current.label} -> ${target.label} (no stop/restart)"
        )
        runCatching {
            // Persist pending marker first for crash recovery
            app.preferencesRepository.setPendingTorrentEngineProfile(target.name)
            val prefs = app.preferencesRepository.preferences.first()

            // Advance handover generation so any in-flight priority computation from the old profile is ignored
            profileHandoverGeneration.incrementAndGet()

            // Invalidate opposite scheduler caches so fresh priorities apply immediately
            val torrents = app.database.torrentDao().getAllSync()
            for (t in torrents) {
                srtfScheduler.invalidatePriorityCache(t.id)
                lastTraditionalSigByTorrent.remove(t.id)
                lastTraditionalTierByTorrent.remove(t.id)
                lastStorageBlockedLogMsByTorrent.remove(t.id)
            }

            // Apply live priorities & piece-selection flags WITHOUT pausing/stopping/removing torrents
            reconcileActiveProfileLive(target, prefs)

            // Update active profile & apply profile-specific limits without reopening sockets
            _activeEngineProfile.value = target
            applySpeedLimits(force = true)

            // Persist confirmed profile & Room engineProfile metadata
            app.database.torrentDao().setEngineProfileForAllActive(target.name)
            app.preferencesRepository.setTorrentEngineProfile(target.name)
            app.preferencesRepository.setPendingTorrentEngineProfile("")

            _profileSwitchState.value = ProfileSwitchState.Active(target)
            AppEventLogger.info(
                EventCategory.PROFILE_SWITCH,
                "Handover complete: ${target.label} Active (${torrents.count { it.stateEnum != TorrentState.COMPLETED }} torrent(s) live)"
            )
            emitConveyorStatus(force = true) {
                it.copy(
                    modeLabel = if (target == TorrentEngineProfile.TRADITIONAL) "TRADITIONAL • RAREST-FIRST" else "SEQUENTIAL"
                )
            }
        }.onFailure { err ->
            // Roll back pending marker & retain previous confirmed active profile
            runCatching { app.preferencesRepository.setPendingTorrentEngineProfile("") }
            _activeEngineProfile.value = current
            _profileSwitchState.value = ProfileSwitchState.Failed(
                retainedProfile = current,
                attemptedProfile = target,
                reason = err.message?.take(120) ?: err::class.java.simpleName
            )
            AppEventLogger.error(
                EventCategory.PROFILE_SWITCH,
                "Handover ${current.label} -> ${target.label} failed, retained ${current.label}: ${err.message ?: err::class.java.simpleName}"
            )
        }
    }

    private suspend fun reconcileActiveProfileLive(target: TorrentEngineProfile, prefs: AppPreferences) {
        val torrents = app.database.torrentDao().getAllSync()
        val sandboxBytes = computeSandboxBytes()
        val fillRatio = if (lastCapBytes > 0L) (sandboxBytes.toFloat() / lastCapBytes.toFloat()).coerceIn(0f, 1f) else 0f

        for (t in torrents) {
            if (t.stateEnum == TorrentState.COMPLETED || t.stateEnum == TorrentState.ERROR) continue
            val snap = snapshotStatus(t.infoHash) ?: continue
            if (!snap.hasMetadata) continue
            if (target == TorrentEngineProfile.TRADITIONAL) {
                applyTraditionalPrioritiesForTorrent(
                    t = t,
                    prefs = prefs,
                    force = true,
                    sandboxFillRatio = fillRatio,
                    isLargeCapActive = lastLargeCapActive,
                    dlSpeedBps = snap.downloadRate
                )
            } else {
                // Restore Sequential flag & SRTF window live on the existing TorrentHandle
                synchronized(engineLock) {
                    findHandleUnsafe(t.infoHash)?.let { h ->
                        runCatching {
                            if (t.sequential) h.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                            else h.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                        }
                    }
                }
                srtfScheduler.invalidatePriorityCache(t.id)
                runSrtfTickForTorrent(
                    t = t,
                    dlSpeedBps = snap.downloadRate,
                    seeds = snap.numSeeds,
                    peers = snap.numPeers,
                    windowSize = prefs.srtfWindowSize,
                    sandboxFillRatio = fillRatio,
                    skipSidecarMetadata = prefs.skipSidecarMetadata,
                    downloadSubtitlesLast = prefs.downloadSubtitlesLast
                )
            }
        }
    }

    private suspend fun applyTraditionalPrioritiesForTorrent(
        t: TorrentEntity,
        prefs: AppPreferences,
        force: Boolean = false,
        sandboxFillRatio: Float? = null,
        isLargeCapActive: Boolean = lastLargeCapActive,
        dlSpeedBps: Long? = null
    ) {
        val expectedGen = profileHandoverGeneration.get()
        val dbFiles = app.database.torrentFileDao().getForTorrentSync(t.id)
        if (dbFiles.isEmpty()) return
        val targetDrive = if (t.downloadToCloud && t.targetDriveId.isNotBlank()) {
            app.database.driveDao().getById(t.targetDriveId)
        } else null
        val isTeraBox = targetDrive?.protocolEnum == com.example.data.DriveProtocol.TERABOX
        val uploadedLedgerIndices = app.database.torrentTaskLedgerDao().getUploadedIndices(t.infoHash.lowercase()).toSet()
        val liveSnap = if (dlSpeedBps == null) snapshotStatus(t.infoHash) else null
        val effectiveDlSpeed = dlSpeedBps ?: liveSnap?.downloadRate ?: 0L
        val currentSandboxBytes = computeSandboxBytes()
        val freeDiskBytes = runCatching { applicationContext.filesDir.usableSpace }.getOrDefault(Long.MAX_VALUE)
        val hasCompletedUploadBacklog = t.downloadToCloud && dbFiles.any {
            !it.isEffectivePadding &&
                it.priorityEnum != TorrentFilePriority.SKIP &&
                !it.localDeleted &&
                (it.isDownloadDoneOrLater || (it.sizeBytes > 0L && it.downloadedBytes >= it.sizeBytes))
        }
        val capFillRatio = sandboxFillRatio ?: run {
            if (lastCapBytes > 0L) (currentSandboxBytes.toFloat() / lastCapBytes.toFloat()).coerceIn(0f, 1f) else 0f
        }
        val effectiveCapForBudget = if (lastCapBytes > 0L) {
            lastCapBytes
        } else {
            prefs.torrentSandboxCapMb.toLong() * 1024L * 1024L
        }
        val effectiveSafeHeadroomBytes = SandboxStoragePolicy.resolveProtectedReserveBytes(
            configuredSafeHeadroomMb = prefs.safeHeadroomMb,
            mandatoryFloorBytes = profile.minFreeReserveBytes
        )
        val availableBudgetBytes = if (t.downloadToCloud && effectiveCapForBudget > 0L) {
            TraditionalScheduler.computeAvailableBudgetBytes(
                capBytes = effectiveCapForBudget,
                sandboxBytes = currentSandboxBytes,
                freeDiskBytes = freeDiskBytes,
                minFreeReserveBytes = effectiveSafeHeadroomBytes,
                pendingPieceWriteBytes = profile.maxQueuedDiskBytes.toLong()
            )
        } else null
        // Elevate perceived fill ratio if physical disk space nears configured Safe Headroom
        val diskFillRatio = if (freeDiskBytes == Long.MAX_VALUE || effectiveCapForBudget <= 0L) {
            0f
        } else {
            val usableBudget = (freeDiskBytes - effectiveSafeHeadroomBytes).coerceAtLeast(0L)
            (1f - (usableBudget.toFloat() / effectiveCapForBudget.toFloat())).coerceIn(0f, 1f)
        }
        val resolvedFillRatio = maxOf(capFillRatio, diskFillRatio)
        val fileProg = synchronized(engineLock) {
            findHandleUnsafe(t.infoHash)?.let { h ->
                runCatching { h.fileProgress() }.getOrNull()
            }
        }
        if (expectedGen != profileHandoverGeneration.get()) return
        val mergedFiles = if (fileProg == null) dbFiles else dbFiles.map { f ->
            val liveBytes = if (f.fileIndex in fileProg.indices) maxOf(f.downloadedBytes, fileProg[f.fileIndex]) else f.downloadedBytes
            if (liveBytes != f.downloadedBytes) f.copy(downloadedBytes = liveBytes) else f
        }

        val previousActive = lastTraditionalActiveIndicesByTorrent[t.id] ?: emptySet()
        val plan = traditionalScheduler.plan(
            files = mergedFiles,
            uploadedLedgerIndices = uploadedLedgerIndices,
            config = TraditionalScheduler.Config(
                maxSimultaneousFiles = prefs.traditionalMaxSimultaneousFiles,
                pieceSelection = prefs.traditionalPieceSelectionEnum,
                downloadToCloud = t.downloadToCloud,
                targetIsTeraBox = isTeraBox,
                skipSidecarMetadata = prefs.skipSidecarMetadata,
                isLargeCapActive = isLargeCapActive,
                sandboxFillRatio = resolvedFillRatio,
                adaptivePolicy = prefs.traditionalAdaptivePolicy,
                availableBudgetBytes = availableBudgetBytes,
                hasCompletedUploadBacklog = hasCompletedUploadBacklog
            ),
            previousActiveIndices = previousActive
        )
        if (expectedGen != profileHandoverGeneration.get()) return
        lastTraditionalActiveIndicesByTorrent[t.id] = plan.activeFileIndices

        val nowMs = System.currentTimeMillis()
        if (plan.storageBlocked) {
            val lastBlockedLog = lastStorageBlockedLogMsByTorrent[t.id] ?: 0L
            if (nowMs - lastBlockedLog >= 30_000L) {
                lastStorageBlockedLogMsByTorrent[t.id] = nowMs
                AppEventLogger.warn(
                    EventCategory.SANDBOX_PRESSURE,
                    "${t.name}: ${plan.storageBlockedReason}"
                )
            }
            if (hasCompletedUploadBacklog && t.stateEnum != TorrentState.PAUSED_CAP) {
                app.database.torrentDao().updateState(t.id, TorrentState.PAUSED_CAP.name, STATUS_WAITING_FOR_UPLOAD_BUFFER)
            }
        }
        val prevSig = lastTraditionalSigByTorrent[t.id]
        if (force || prevSig != plan.prioritySignature) {
            lastTraditionalSigByTorrent[t.id] = plan.prioritySignature
            synchronized(engineLock) {
                findHandleUnsafe(t.infoHash)?.let { h ->
                    runCatching {
                        if (plan.useSequentialFlag) h.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                        else h.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                        h.prioritizeFiles(plan.priorities)
                    }
                }
            }
            AppEventLogger.info(
                EventCategory.TRADITIONAL_ENGINE,
                "${t.name}: prioritized=${plan.activeFileIndices.size}/${plan.eligibleRemainingCount} files (limit=${if (plan.effectiveMaxFiles == 0) "ALL" else plan.effectiveMaxFiles}), ignored=${plan.ignoredFileIndices.size}, mode=${if (plan.useSequentialFlag) "SEQ" else "RAREST_FIRST"}"
            )
        }

        // Throttled [ADAPTIVE_SCHEDULER] telemetry
        val tierKey = "${plan.adaptiveActive}:${plan.pressureTier.name}:${plan.effectiveMaxFiles}:${plan.configuredMaxFiles}:${plan.storageBlocked}"
        val prevTierKey = lastTraditionalTierByTorrent[t.id]
        val lastAdaptLog = lastAdaptiveLogMsByTorrent[t.id] ?: 0L
        if (prevTierKey != tierKey || (plan.adaptiveActive && nowMs - lastAdaptLog >= 30_000L)) {
            lastTraditionalTierByTorrent[t.id] = tierKey
            lastAdaptiveLogMsByTorrent[t.id] = nowMs
            AppEventLogger.info(
                EventCategory.ADAPTIVE_SCHEDULER,
                "${t.name}: ${plan.selectionReason} (active=${plan.activeFileIndices.size}/${plan.eligibleRemainingCount}, cfg=${if (plan.configuredMaxFiles == 0) "ALL" else plan.configuredMaxFiles}, eff=${if (plan.effectiveMaxFiles == 0) "ALL" else plan.effectiveMaxFiles})"
            )
        }

        // Throttled [FILE_SELECTION] telemetry when active set changes
        if (plan.selectionChanged && previousActive != plan.activeFileIndices) {
            val lastSelLog = lastFileSelectionLogMsByTorrent[t.id] ?: 0L
            if (nowMs - lastSelLog >= 10_000L) {
                lastFileSelectionLogMsByTorrent[t.id] = nowMs
                val addedPreview = plan.addedActiveIndices.sorted().take(6).joinToString(",")
                val removedPreview = plan.deselectedActiveIndices.sorted().take(6).joinToString(",")
                AppEventLogger.info(
                    EventCategory.FILE_SELECTION,
                    "${t.name}: active=[${plan.activeFileIndices.size}] +[${plan.addedActiveIndices.size}:$addedPreview] -[${plan.deselectedActiveIndices.size}:$removedPreview] (${plan.selectionReason})"
                )
            }
        }

        val activeDownloadLabel = when (plan.activeFileIndices.size) {
            0 -> ""
            1 -> {
                val onlyIdx = plan.activeFileIndices.first()
                mergedFiles.firstOrNull { it.fileIndex == onlyIdx }?.fileName ?: "1 prioritized file"
            }
            else -> "${plan.activeFileIndices.size} prioritized files"
        }
        val activeEtaSeconds = TraditionalScheduler.calculateEtaSeconds(
            remainingBytes = plan.remainingActiveBytes,
            downloadSpeedBps = effectiveDlSpeed
        )
        val modeText = when {
            plan.adaptiveActive && plan.pressureTier != TraditionalScheduler.PressureTier.NORMAL ->
                "TRAD • ADAPTIVE ${plan.effectiveMaxFiles}F"
            plan.useSequentialFlag -> "TRADITIONAL • SEQ"
            else -> "TRADITIONAL • RAREST-FIRST"
        }
        emitConveyorStatus {
            it.copy(
                activeDownloadName = activeDownloadLabel,
                activeDownloadSpeedBps = effectiveDlSpeed,
                activeDownloadEtaSeconds = activeEtaSeconds,
                modeLabel = if (ramGuardApplied) "RAM GUARD" else modeText
            )
        }

        // Batch only changed progress / activeWindow flags to avoid SQLite churn
        val fileDao = app.database.torrentFileDao()
        val existingById = dbFiles.associateBy { it.id }
        val changed = mergedFiles.filter { f ->
            val prev = existingById[f.id] ?: return@filter true
            val nowActive = f.fileIndex in plan.activeFileIndices
            prev.downloadedBytes != f.downloadedBytes || prev.isInActiveWindow != nowActive
        }
        if (changed.isNotEmpty()) {
            app.database.withTransaction {
                for (f in changed) {
                    fileDao.updateSrtfTelemetry(
                        id = f.id,
                        downloaded = f.downloadedBytes,
                        speedBps = f.speedBytesPerSec,
                        etaSeconds = f.etaSeconds,
                        etaScore = f.etaScore,
                        inWindow = f.fileIndex in plan.activeFileIndices,
                        isFastest = f.fileIndex in plan.activeFileIndices,
                        isStalled = false
                    )
                }
            }
        }
    }

    private suspend fun syncTorrentFilesToDb(hash: String) {
        val t = app.database.torrentDao().getByHash(hash) ?: return
        val metadataSnapshot = synchronized(engineLock) {
            runCatching {
                val handle = findHandleUnsafe(hash) ?: return@runCatching null
                TorrentTrackers.boostHandle(handle)
                val ti = handle.torrentFile() ?: return@runCatching null
                val fs = ti.files()
                val numFiles = fs.numFiles()
                val rows = ArrayList<TorrentFileEntity>(numFiles)
                for (idx in 0 until numFiles) {
                    val rel = PathUtils.sanitizeRelativePath(fs.filePath(idx))
                    val fName = File(rel).name
                    val isPad = isBitTorrentPaddingFile(rel, fName)
                    if (!isPad && t.saveDir.isNotBlank() && rel.isNotBlank()) {
                        runCatching { File(t.saveDir, rel).parentFile?.mkdirs() }
                    }
                    rows.add(
                        TorrentFileEntity(
                            id = "${t.id}::$idx",
                            torrentId = t.id,
                            fileIndex = idx,
                            relativePath = rel,
                            fileName = fName,
                            sizeBytes = fs.fileSize(idx),
                            priority = if (isPad) TorrentFilePriority.SKIP.name else TorrentFilePriority.NORMAL.name,
                            stage = FileLifecycleStage.DISCOVERED.name,
                            isPaddingFile = isPad
                        )
                    )
                }
                val snap = extractStatusUnsafe(handle) ?: return@runCatching null
                val resolvedTitle = resolveBestTorrentTitle(
                    currentName = t.name,
                    metadataName = ti.name().orEmpty(),
                    filePaths = rows.map { it.relativePath }
                )
                Triple(rows, resolvedTitle to ti.totalSize(), snap)
            }.getOrNull()
        } ?: return

        val (rows, nameAndSize, snap) = metadataSnapshot
        val lowerHash = hash.lowercase()
        val ledgerDao = app.database.torrentTaskLedgerDao()
        val fileDao = app.database.torrentFileDao()
        val existingLedger = ledgerDao.getForHashSync(lowerHash).associateBy { it.fileIndex }
        val existingFiles = fileDao.getForTorrentSync(t.id).associateBy { it.fileIndex }
        val uploadedIndices = existingLedger.values
            .filter { it.statusEnum == LedgerFileStatus.UPLOADED }
            .map { it.fileIndex }
            .toSet()

        // Reconcile torrent_files against persistent ledger AND existing lifecycle state so
        // COMPLETED/UPLOADED/DOWNLOAD_COMPLETE files are NEVER reset to DISCOVERED or re-downloaded!
        val reconciledRows = rows.map { r ->
            val prevFile = existingFiles[r.fileIndex]
            val prevLedger = existingLedger[r.fileIndex]
            when {
                r.fileIndex in uploadedIndices || prevFile?.cloudUploaded == true -> {
                    val isDeleted = prevFile?.localDeleted ?: (prevFile == null)
                    r.copy(
                        cloudUploaded = true,
                        localDeleted = isDeleted,
                        downloadedBytes = r.sizeBytes,
                        uploadedBytes = r.sizeBytes,
                        remotePath = prevFile?.remotePath.orEmpty().ifBlank { prevLedger?.remotePath.orEmpty() },
                        priority = TorrentFilePriority.SKIP.name,
                        stage = if (isDeleted) FileLifecycleStage.COMPLETED.name else FileLifecycleStage.LOCAL_DELETE_PENDING.name
                    )
                }
                prevFile != null && (prevFile.isDownloadDoneOrLater || prevFile.remoteConflict || prevFile.quarantined) -> {
                    prevFile.copy(
                        relativePath = r.relativePath,
                        fileName = r.fileName,
                        sizeBytes = r.sizeBytes,
                        isPaddingFile = r.isPaddingFile
                    )
                }
                prevFile != null -> {
                    prevFile.copy(
                        relativePath = r.relativePath,
                        fileName = r.fileName,
                        sizeBytes = r.sizeBytes,
                        isPaddingFile = r.isPaddingFile
                    )
                }
                else -> r
            }
        }
        val ledgerRowsToInsert = rows.filter { !it.isPaddingFile }.map { r ->
            TorrentTaskLedgerEntity(
                id = "${lowerHash}::${r.fileIndex}",
                infoHash = lowerHash,
                torrentName = nameAndSize.first,
                fileIndex = r.fileIndex,
                relativePath = r.relativePath,
                fileName = r.fileName,
                sizeBytes = r.sizeBytes,
                status = LedgerFileStatus.PENDING.name,
                remotePath = ""
            )
        }
        if (ledgerRowsToInsert.isNotEmpty()) {
            // IGNORE conflict strategy guarantees existing UPLOADED/FAILED ledger rows are NEVER overwritten!
            ledgerRowsToInsert.chunked(200).forEach { chunk ->
                ledgerDao.insertIgnoreAll(chunk)
            }
        }
        val ignoreIndices = reconciledRows
            .filter { it.fileIndex in uploadedIndices || it.isDownloadDoneOrLater || it.isEffectivePadding }
            .map { it.fileIndex }
        if (ignoreIndices.isNotEmpty()) {
            synchronized(engineLock) {
                findHandleUnsafe(hash)?.let { h ->
                    for (idx in ignoreIndices) {
                        runCatching { h.filePriority(idx, Priority.IGNORE) }
                    }
                    runCatching { h.saveResumeData() }
                }
            }
            BlackBoxLogger.logTorrentState(
                nameAndSize.first,
                "LEDGER_DEDUP",
                "Locked ${ignoreIndices.size} completed/uploaded/padding file(s) with Priority.IGNORE"
            )
        }

        // Chunked inserts keep SQLite bind count & heap allocation bounded on huge torrents
        reconciledRows.chunked(200).forEach { chunk ->
            fileDao.upsertAll(chunk)
        }
        app.database.torrentDao().updateStats(
            id = t.id,
            state = TorrentState.DOWNLOADING.name,
            name = nameAndSize.first,
            total = nameAndSize.second,
            downloaded = snap.totalDone,
            uploaded = snap.totalPayloadUpload,
            dlSpeed = snap.downloadRate,
            ulSpeed = snap.uploadRate,
            peers = snap.numPeers,
            seeds = snap.numSeeds,
            progress = snap.progress
        )
        BlackBoxLogger.logTorrentState(
            nameAndSize.first,
            "METADATA_SYNCED",
            "files=${rows.size} uploaded_in_ledger=${uploadedIndices.size} total=${nameAndSize.second}B"
        )
        DownloadSpeedLogger.recordEvent(
            torrentName = nameAndSize.first,
            note = "STARTED",
            dlBps = snap.downloadRate,
            ulBps = snap.uploadRate,
            peers = snap.numPeers,
            seeds = snap.numSeeds,
            downloadedBytes = snap.totalDone,
            totalBytes = nameAndSize.second
        )
    }

    private fun pauseSeedingForCloudTorrent(t: TorrentEntity, hash: String) {
        if (!seedingStoppedTorrentIds.add(t.id)) return
        synchronized(engineLock) {
            findHandleUnsafe(hash)?.let { h ->
                runCatching {
                    h.unsetFlags(TorrentFlags.AUTO_MANAGED)
                    h.pause()
                    h.flushCache()
                }
            }
        }
        AppEventLogger.info(
            EventCategory.TORRENT,
            "[TORRENT_COMPLETION_GUARD] hash=$hash torrent=${t.name} action=PAUSE_SEEDING reason=all_eligible_files_verified_on_disk"
        )
    }

    private suspend fun restoreIncompleteFilesAndResume(
        t: TorrentEntity,
        hash: String,
        incomplete: List<FileValidationDetail>,
        logTag: String,
        triggerWindowRecalc: Boolean = true
    ) {
        if (incomplete.isEmpty()) return
        val lowerHash = hash.trim().lowercase()
        val wasSeedingStopped = seedingStoppedTorrentIds.remove(t.id)
        val priorityChanges = mutableListOf<String>()

        // Update Room status back to DOWNLOADING only for stranded files (never touch cloud-verified)
        for (detail in incomplete) {
            if (detail.previousStage in setOf(
                    FileLifecycleStage.DOWNLOAD_COMPLETE,
                    FileLifecycleStage.UPLOAD_QUEUED,
                    FileLifecycleStage.FAILED
                )
            ) {
                app.database.torrentFileDao().updateStage(detail.fileId, FileLifecycleStage.DOWNLOADING.name)
            }
            // Ensure progress reflects actual disk bytes if previously over-reported
            if (detail.diskExists && detail.actualDiskBytes >= 0L && detail.actualDiskBytes < detail.expectedBytes) {
                app.database.torrentFileDao().updateProgress(detail.fileId, detail.actualDiskBytes)
            }
        }

        // Restore libtorrent priorities & resume handle
        synchronized(engineLock) {
            findHandleUnsafe(lowerHash)?.let { h ->
                runCatching {
                    for (detail in incomplete) {
                        val prevPrio = runCatching { h.filePriority(detail.fileIndex) }.getOrNull()
                        if (prevPrio == null || prevPrio == Priority.IGNORE) {
                            h.filePriority(detail.fileIndex, Priority.DEFAULT)
                            priorityChanges.add(
                                "#${detail.fileIndex}(${detail.fileName}) disk=${detail.actualDiskBytes}/${detail.expectedBytes}B " +
                                    "stage=${detail.previousStage.name}->DOWNLOADING prio=${prevPrio?.name ?: "UNKNOWN"}->DEFAULT"
                            )
                        } else {
                            priorityChanges.add(
                                "#${detail.fileIndex}(${detail.fileName}) disk=${detail.actualDiskBytes}/${detail.expectedBytes}B " +
                                    "stage=${detail.previousStage.name}->DOWNLOADING prio=${prevPrio.name}"
                            )
                        }
                    }
                    h.setFlags(TorrentFlags.AUTO_MANAGED)
                    h.resume()
                    h.saveResumeData()
                }
            }
        }

        // Keep torrent visible & active in Downloads tab
        if (t.stateEnum !in listOf(TorrentState.PAUSED, TorrentState.PAUSED_CAP, TorrentState.ERROR)) {
            app.database.torrentDao().updateState(t.id, TorrentState.DOWNLOADING.name, "")
        }

        if (triggerWindowRecalc && t.stateEnum !in listOf(TorrentState.PAUSED, TorrentState.PAUSED_CAP, TorrentState.ERROR)) {
            val prefs = app.preferencesRepository.preferences.first()
            profileHandoverMutex.withLock {
                if (_activeEngineProfile.value == TorrentEngineProfile.TRADITIONAL) {
                    lastTraditionalSigByTorrent.remove(t.id)
                    applyTraditionalPrioritiesForTorrent(t = t, prefs = prefs)
                } else {
                    srtfScheduler.invalidatePriorityCache(t.id)
                    val snap = snapshotStatus(lowerHash)
                    if (snap != null && snap.hasMetadata) {
                        val sandboxBytes = computeSandboxBytes()
                        val fillRatio = if (lastCapBytes > 0L) (sandboxBytes.toFloat() / lastCapBytes.toFloat()).coerceIn(0f, 1f) else 0f
                        runSrtfTickForTorrent(
                            t = t,
                            dlSpeedBps = snap.downloadRate,
                            seeds = snap.numSeeds,
                            peers = snap.numPeers,
                            windowSize = prefs.srtfWindowSize,
                            sandboxFillRatio = fillRatio,
                            skipSidecarMetadata = prefs.skipSidecarMetadata,
                            downloadSubtitlesLast = prefs.downloadSubtitlesLast
                        )
                    }
                }
            }
        }

        val sample = priorityChanges.take(5).joinToString("; ")
        val extra = if (priorityChanges.size > 5) " +${priorityChanges.size - 5} more" else ""
        val sig = "$lowerHash:${incomplete.map { it.fileIndex }.sorted().joinToString(",")}:${t.stateEnum.name}"
        val nowLogMs = System.currentTimeMillis()
        val prevLog = lastGuardLogSignatureMs[t.id]
        if (prevLog == null || prevLog.first != sig || (nowLogMs - prevLog.second) >= 60_000L) {
            lastGuardLogSignatureMs[t.id] = sig to nowLogMs
            val msg = "$logTag hash=$lowerHash torrent=${t.name} incomplete=${incomplete.size} " +
                "prevState=${t.stateEnum.name} newState=DOWNLOADING seedingCleared=$wasSeedingStopped files=[$sample$extra]"
            AppEventLogger.warn(EventCategory.FILE_COMPLETION, msg)
            BlackBoxLogger.logTorrentState(t.name, logTag.trim('[', ']'), msg)
        }
    }

    private suspend fun ensureTransferQueued(
        t: TorrentEntity,
        dbFile: TorrentFileEntity,
        localFile: File
    ): String? {
        if (!t.downloadToCloud || dbFile.cloudUploaded || dbFile.quarantined || dbFile.priorityEnum == TorrentFilePriority.SKIP) {
            return null
        }
        val existingId = queuedTransferIds[dbFile.id]
        if (existingId != null) return existingId
        val drive = app.database.driveDao().getById(t.targetDriveId) ?: return null
        if (!drive.isMounted || drive.readOnly) return null
        val remotePath = resolveTorrentRemotePath(t, dbFile)
        val deterministicId = UploadCompletionDeduplicator.deterministicTransferId(t.infoHash, dbFile.fileIndex)
        val txResult = app.database.withTransaction {
            val existingById = app.database.transferDao().getById(deterministicId)
            val existingLegacy = existingById ?: app.database.transferDao().findLatestActiveOrCompletedByTarget(drive.id, remotePath)?.takeIf {
                TorrentIdentityHelper.isMatchingTorrentTransfer(
                    existing = it,
                    expectedTransferId = deterministicId,
                    expectedSourcePath = localFile.absolutePath,
                    expectedTargetDriveId = drive.id,
                    expectedTargetPath = remotePath,
                    expectedSizeBytes = localFile.length().coerceAtLeast(dbFile.sizeBytes),
                    expectedFileIndex = dbFile.fileIndex
                )
            }
            if (existingLegacy != null) {
                return@withTransaction existingLegacy.id
            }
            app.database.transferDao().upsert(
                TransferEntity(
                    id = deterministicId,
                    fileName = dbFile.fileName,
                    type = TransferType.UPLOAD.name,
                    status = TransferStatus.QUEUED.name,
                    sourceDriveId = "torrent_sandbox",
                    sourceDriveLabel = "Torrent Sandbox",
                    sourcePath = localFile.absolutePath,
                    targetDriveId = drive.id,
                    targetDriveLabel = "${drive.normalizedLetter} ${drive.name}",
                    targetPath = remotePath,
                    totalBytes = localFile.length().coerceAtLeast(dbFile.sizeBytes)
                )
            )
            app.database.transferDao().deleteDuplicateFailures(drive.id, remotePath, deterministicId)
            deterministicId
        }
        queuedTransferIds[dbFile.id] = txResult
        return txResult
    }

    private suspend fun handleTorrentFinished(hash: String) {
        val lowerHash = hash.trim().lowercase()
        val t = app.database.torrentDao().getByHash(lowerHash) ?: return
        val allFiles = app.database.torrentFileDao().getForTorrentSync(t.id)
        if (allFiles.isEmpty()) {
            AppEventLogger.warn(
                EventCategory.FILE_COMPLETION,
                "[TORRENT_COMPLETION_GUARD] hash=$lowerHash torrent=${t.name} event=TorrentFinishedAlert deferred=no_db_files_yet"
            )
            return
        }

        // CRITICAL: Never treat libtorrent's TorrentFinishedAlert as proof every app-managed file
        // is downloaded (files temporarily set to Priority.IGNORE trigger early TorrentFinishedAlert).
        val verdict = TorrentCompletionGuard.evaluate(
            downloadToCloud = t.downloadToCloud,
            allFiles = allFiles,
            saveDir = t.saveDir
        )

        if (verdict.hasIncompleteFiles) {
            restoreIncompleteFilesAndResume(
                t = t,
                hash = lowerHash,
                incomplete = verdict.incompleteFiles,
                logTag = "[TORRENT_COMPLETION_GUARD]"
            )
            return
        }

        if (!t.downloadToCloud) {
            if (verdict.status == TorrentCompletionStatus.ALL_DIRECT_COMPLETE) {
                val prefs = app.preferencesRepository.preferences.first()
                val snap = snapshotStatus(lowerHash)
                val shareRatio = if (snap != null && snap.totalDone > 0L) {
                    snap.totalPayloadUpload.toFloat() / snap.totalDone.toFloat()
                } else 0f
                val shouldStop = _activeEngineProfile.value != TorrentEngineProfile.TRADITIONAL ||
                    TraditionalScheduler.shouldStopSeedingAfterComplete(
                        behavior = prefs.traditionalSeedingBehaviorEnum,
                        shareRatio = shareRatio,
                        ratioLimit = prefs.traditionalSeedRatioLimit
                    )
                if (shouldStop) {
                    pauseSeedingForCloudTorrent(t, lowerHash)
                }
                app.database.torrentDao().updateState(t.id, TorrentState.COMPLETED.name, "")
                AppEventLogger.info(
                    EventCategory.TORRENT,
                    "[TORRENT_COMPLETION_GUARD] hash=$lowerHash torrent=${t.name} event=DIRECT_COMPLETE ${verdict.summary()}"
                )
            }
            return
        }

        // Cloud mode: all eligible files are validated complete on disk (or already cloud-verified).
        if (verdict.status == TorrentCompletionStatus.ALL_CLOUD_VERIFIED) {
            pauseSeedingForCloudTorrent(t, lowerHash)
            app.database.torrentDao().updateState(t.id, TorrentState.COMPLETED.name, "")
            AppEventLogger.info(
                EventCategory.TORRENT,
                "[TORRENT_COMPLETION_GUARD] hash=$lowerHash torrent=${t.name} event=ALL_CLOUD_VERIFIED ${verdict.summary()}"
            )
            com.example.workers.AutoSyncCoordinator.triggerSoon(app)
            return
        }

        com.example.workers.AutoSyncCoordinator.triggerSoon(app)

        pauseSeedingForCloudTorrent(t, lowerHash)
        val orderedReady = verdict.readyFiles.sortedWith { a, b ->
            com.example.data.naturalPathCompare(
                a.relativePath.ifBlank { a.fileName },
                b.relativePath.ifBlank { b.fileName }
            )
        }
        if (orderedReady.isNotEmpty()) {
            app.database.torrentDao().updateState(t.id, TorrentState.UPLOADING.name, "")
            for (f in orderedReady) {
                if (f.cloudUploaded || f.isUploadVerifiedOrLater || f.quarantined || f.remoteConflict) continue
                if (f.stageEnum in TorrentCompletionGuard.ALREADY_QUEUED_OR_DONE_STAGES) continue
                if (!activeWorkerUploadKeys.contains(f.id)) {
                    scope.launch { handleFileCompleted(lowerHash, f.fileIndex) }
                }
            }
        }
    }

    private suspend fun handleFileCompleted(hash: String, fileIndex: Int) {
        val lowerHash = hash.trim().lowercase()
        val t = app.database.torrentDao().getByHash(lowerHash) ?: return
        val fileRowId = "${t.id}::$fileIndex"
        val fileLock = fileCompletionLocks.getOrPut(fileRowId) { Mutex() }
        fileLock.withLock {
            val dbFile = app.database.torrentFileDao().getById(fileRowId) ?: return@withLock
            if (dbFile.isEffectivePadding || dbFile.priorityEnum == TorrentFilePriority.SKIP) return@withLock

            // Fast-path idempotency guard before touching disk or libtorrent
            if (dbFile.cloudUploaded || dbFile.isUploadVerifiedOrLater) {
                synchronized(engineLock) {
                    findHandleUnsafe(lowerHash)?.let { h ->
                        runCatching { h.filePriority(fileIndex, Priority.IGNORE) }
                    }
                }
                return@withLock
            }
            if (t.downloadToCloud && dbFile.stageEnum in TorrentCompletionGuard.ALREADY_QUEUED_OR_DONE_STAGES) {
                AppEventLogger.info(
                    EventCategory.FILE_COMPLETION,
                    "[UPLOAD_DEDUP] hash=$lowerHash file=#$fileIndex(${dbFile.fileName}) skipped=true stage=${dbFile.stageEnum.name} reason=already_queued_or_active"
                )
                return@withLock
            }

            // CRITICAL ORDERING: Verify physical file existence, EXACT length, and handle completion
            // BEFORE committing DOWNLOAD_COMPLETE or locking Priority.IGNORE.
            val localFile = File(t.saveDir, dbFile.relativePath)
            val diskExists = localFile.exists() && localFile.isFile
            val actualLen = if (diskExists) localFile.length() else -1L
            val physicallyComplete = TorrentCompletionGuard.isFilePhysicallyComplete(
                actualDiskBytes = actualLen,
                expectedBytes = dbFile.sizeBytes,
                diskExists = diskExists
            )
            val handleBytes = synchronized(engineLock) {
                findHandleUnsafe(lowerHash)?.let { h ->
                    runCatching {
                        val prog = h.fileProgress()
                        if (fileIndex in prog.indices) prog[fileIndex] else -1L
                    }.getOrDefault(-1L)
                } ?: -1L
            }
            val handleComplete = dbFile.sizeBytes == 0L || handleBytes < 0L || handleBytes >= dbFile.sizeBytes
            if (!physicallyComplete || !handleComplete) {
                val nowMs = System.currentTimeMillis()
                val lastDefer = lastCompletionDeferLogMs[fileRowId] ?: 0L
                if (nowMs - lastDefer >= 15_000L) {
                    lastCompletionDeferLogMs[fileRowId] = nowMs
                    AppEventLogger.warn(
                        EventCategory.FILE_COMPLETION,
                        "[TORRENT_COMPLETION_GUARD] Deferred hash=$lowerHash #$fileIndex(${dbFile.fileName}) " +
                            "stage=${dbFile.stageEnum.name} exists=$diskExists disk=$actualLen/${dbFile.sizeBytes}B handle=$handleBytes"
                    )
                }
                return@withLock
            }
            lastCompletionDeferLogMs.remove(fileRowId)

            val drive = if (t.downloadToCloud) app.database.driveDao().getById(t.targetDriveId) else null
            val driveReady = drive != null && drive.isMounted && !drive.readOnly
            val remotePath = if (driveReady && t.downloadToCloud) resolveTorrentRemotePath(t, dbFile) else null

            // Atomic Room @Transaction claim: guarantees only ONE upload job per file completion
            // even under simultaneous FileCompletedAlert, TorrentFinishedAlert, and sweep callbacks.
            val claim = UploadCompletionDeduplicator.claimCompletionAndQueueAtomically(
                db = app.database,
                torrent = t,
                fileRowId = fileRowId,
                localFilePath = localFile.absolutePath,
                actualDiskBytes = actualLen,
                targetDriveId = drive?.id,
                targetDriveLabel = drive?.let { "${it.normalizedLetter} ${it.name}" },
                remotePath = remotePath,
                shouldQueueUpload = t.downloadToCloud && driveReady
            )

            when (claim) {
                is CompletionClaimResult.NotFound -> return@withLock
                is CompletionClaimResult.AlreadyProcessed -> {
                    if (claim.cloudUploaded) {
                        synchronized(engineLock) {
                            findHandleUnsafe(lowerHash)?.let { h ->
                                runCatching { h.filePriority(fileIndex, Priority.IGNORE) }
                            }
                        }
                    } else if (claim.reason == "drive_unavailable_saved_download_complete") {
                        AppEventLogger.warn(
                            EventCategory.UPLOAD_SCHEDULER,
                            "[TORRENT_COMPLETION_GUARD] hash=$lowerHash #$fileIndex(${dbFile.fileName}) saved DOWNLOAD_COMPLETE; drive=${drive?.name ?: "missing"} mounted=${drive?.isMounted} readOnly=${drive?.readOnly}"
                        )
                    } else {
                        AppEventLogger.info(
                            EventCategory.FILE_COMPLETION,
                            "[UPLOAD_DEDUP] hash=$lowerHash file=#$fileIndex(${dbFile.fileName}) skipped=true stage=${claim.stage.name} reason=${claim.reason}"
                        )
                    }
                    return@withLock
                }
                is CompletionClaimResult.ClaimedDirectComplete -> {
                    synchronized(engineLock) {
                        findHandleUnsafe(lowerHash)?.let { h ->
                            runCatching {
                                h.filePriority(fileIndex, Priority.IGNORE)
                                h.saveResumeData()
                            }
                        }
                    }
                    val allFilesNow = app.database.torrentFileDao().getForTorrentSync(t.id)
                    val verdict = TorrentCompletionGuard.evaluate(
                        downloadToCloud = false,
                        allFiles = allFilesNow,
                        saveDir = t.saveDir
                    )
                    if (verdict.status == TorrentCompletionStatus.ALL_DIRECT_COMPLETE) {
                        val prefs = app.preferencesRepository.preferences.first()
                        val snap = snapshotStatus(lowerHash)
                        val shareRatio = if (snap != null && snap.totalDone > 0L) {
                            snap.totalPayloadUpload.toFloat() / snap.totalDone.toFloat()
                        } else 0f
                        val shouldStop = _activeEngineProfile.value != TorrentEngineProfile.TRADITIONAL ||
                            TraditionalScheduler.shouldStopSeedingAfterComplete(
                                behavior = prefs.traditionalSeedingBehaviorEnum,
                                shareRatio = shareRatio,
                                ratioLimit = prefs.traditionalSeedRatioLimit
                            )
                        if (shouldStop) {
                            pauseSeedingForCloudTorrent(t, lowerHash)
                        }
                        app.database.torrentDao().updateState(t.id, TorrentState.COMPLETED.name, "")
                        DownloadSpeedLogger.recordEvent(
                            torrentName = t.name,
                            note = "COMPLETED",
                            downloadedBytes = t.downloadedBytes,
                            totalBytes = t.totalBytes
                        )
                    } else if (verdict.hasIncompleteFiles) {
                        AppEventLogger.info(
                            EventCategory.FILE_COMPLETION,
                            "[TORRENT_COMPLETION_GUARD] hash=$lowerHash direct file #$fileIndex complete; remaining=${verdict.incompleteFiles.size}"
                        )
                    }
                    return@withLock
                }
                is CompletionClaimResult.ClaimedForUpload -> {
                    queuedTransferIds[fileRowId] = claim.transferId
                    synchronized(engineLock) {
                        findHandleUnsafe(lowerHash)?.let { h ->
                            runCatching {
                                h.filePriority(fileIndex, Priority.IGNORE)
                                h.saveResumeData()
                            }
                        }
                    }

                    // Validate ALL eligible files on disk before stopping seeding!
                    val allFilesNow = app.database.torrentFileDao().getForTorrentSync(t.id)
                    val verdict = TorrentCompletionGuard.evaluate(
                        downloadToCloud = true,
                        allFiles = allFilesNow,
                        saveDir = t.saveDir
                    )
                    if (!verdict.hasIncompleteFiles) {
                        pauseSeedingForCloudTorrent(t, lowerHash)
                    }

                    val prefs = app.preferencesRepository.preferences.first()
                    profileHandoverMutex.withLock {
                        if (_activeEngineProfile.value == TorrentEngineProfile.TRADITIONAL) {
                            applyTraditionalPrioritiesForTorrent(t = t, prefs = prefs)
                            AppEventLogger.info(
                                EventCategory.FILE_COMPLETION,
                                "Traditional completed #$fileIndex (${dbFile.fileName}, ${actualLen}B verified); queuing upload tx=${claim.transferId}"
                            )
                        } else {
                            // IMMEDIATELY advance Priority.DEFAULT to the next eligible file in strict
                            // sequential fileIndex order so torrent downloading NEVER pauses while files upload.
                            val nextSequentialFile = allFilesNow
                                .sortedBy { it.fileIndex }
                                .firstOrNull { f ->
                                    f.fileIndex != fileIndex &&
                                        !f.isEffectivePadding &&
                                        !f.isDownloadDoneOrLater &&
                                        !f.isUploadVerifiedOrLater &&
                                        !f.quarantined &&
                                        !f.remoteConflict &&
                                        f.priorityEnum != TorrentFilePriority.SKIP &&
                                        (!t.downloadToCloud || f.sizeBytes <= TeraBoxCloudProvider.MAX_SINGLE_FILE_BYTES)
                                }
                            if (nextSequentialFile != null) {
                                app.database.torrentFileDao().updateStage(nextSequentialFile.id, FileLifecycleStage.DOWNLOADING.name)
                                synchronized(engineLock) {
                                    findHandleUnsafe(lowerHash)?.let { h ->
                                        runCatching {
                                            h.filePriority(nextSequentialFile.fileIndex, Priority.DEFAULT)
                                            h.resume()
                                        }
                                    }
                                }
                                BlackBoxLogger.logFileOp("ADVANCE_SEQ_DL", nextSequentialFile.fileName, "index=${nextSequentialFile.fileIndex} decoupled from upload of #$fileIndex")
                            }
                            AppEventLogger.info(
                                EventCategory.FILE_COMPLETION,
                                "Sequential completed #$fileIndex (${dbFile.fileName}); tx=${claim.transferId} created=${claim.transferCreated}"
                            )
                        }
                    }

                    app.database.torrentDao().updateState(t.id, TorrentState.UPLOADING.name, "")
                    UploadScheduler.onFileReadyForUpload(
                        context = applicationContext,
                        infoHash = lowerHash,
                        fileIndex = fileIndex,
                        torrentId = t.id,
                        transferId = claim.transferId,
                        driveId = drive!!.id,
                        remotePath = remotePath!!,
                        localPath = localFile.absolutePath,
                        requiresWifi = prefs.wifiOnlyRemote
                    )
                    AppEventLogger.info(
                        EventCategory.UPLOAD_SCHEDULER,
                        "[UPLOAD_DEDUP] hash=$lowerHash file=#$fileIndex(${dbFile.fileName}) stage=${claim.previousStage.name}->${claim.newStage.name} tx=${claim.transferId} created=${claim.transferCreated} path=$remotePath"
                    )
                    BlackBoxLogger.logFileOp("ENQUEUE_UNIQUE_UPLOAD", remotePath, "work=${TorrentFileUploadWorker.uniqueWorkName(lowerHash, fileIndex)}")
                }
            }
        }
    }

    private suspend fun handleWorkerVerified(torrentId: String) {
        val t = app.database.torrentDao().getById(torrentId) ?: return
        val prefs = app.preferencesRepository.preferences.first()
        val hash = t.infoHash.lowercase()
        if (prefs.autoUploadDeleteAfter && hash.length == 40) {
            sweepDeferredDeletions(t, hash)
        }
        lastSandboxScanMs = 0L
        val freshBytes = computeSandboxBytes()
        _sandboxUsedBytes.value = freshBytes
        val resumedCount = instantResumeIfSpaceAvailable(freshBytes)
        if (resumedCount > 0 && t.downloadToCloud) {
            runCatching { applyFilePriorities(t.id) }
        }

        // Check if ALL non-padding wanted files are verified uploaded (and no sibling upload is active)
        val hasSiblingUpload = activeWorkerUploadKeys.any { it.startsWith("${t.id}::") }
        val wantedFiles = app.database.torrentFileDao().getForTorrentSync(t.id)
            .filter { !it.isEffectivePadding && it.priorityEnum != TorrentFilePriority.SKIP }
        if (!hasSiblingUpload && wantedFiles.isNotEmpty() && wantedFiles.all { it.isUploadVerifiedOrLater }) {
            pauseSeedingForCloudTorrent(t, hash)
            synchronized(engineLock) {
                findHandleUnsafe(hash)?.let { h -> runCatching { h.saveResumeData() } }
            }
            // Mark COMPLETED instead of deleting torrent_files/ledger rows so persistent dual
            // progress stays 100% accurate even after local deletion and app restarts!
            app.database.torrentDao().updateState(t.id, TorrentState.COMPLETED.name, "")
            srtfScheduler.clearTorrent(t.id)
            torrentStallStates.remove(t.id)
            removeStalledTorrentBadge(t.id)
            AppEventLogger.info(EventCategory.TORRENT, "All files verified & completed (CLOUD DONE): ${t.name}")
            DownloadSpeedLogger.recordEvent(
                torrentName = t.name,
                note = "COMPLETED",
                downloadedBytes = t.totalBytes,
                totalBytes = t.totalBytes
            )
        }
    }

    private suspend fun pollStatsAndGuardSandbox() {
        pollTickCount++
        val doHeavyWork = pollTickCount % profile.heavyTickEvery == 0L
        val prefs = app.preferencesRepository.preferences.first()
        TeraBoxCloudProvider.uplinkGuardEnabled = prefs.uplinkGuardEnabled

        val torrents = app.database.torrentDao().getAllSync()
        for (t in torrents) {
            val h = t.infoHash.trim().lowercase()
            if (h.length == 40) {
                knownTorrentMetaByHash[h] = t.id to t.name
            }
        }
        val hasActiveWork = torrents.any {
            it.stateEnum !in listOf(TorrentState.COMPLETED, TorrentState.PAUSED)
        } || uploadingKeys.isNotEmpty() || activeWorkerUploadKeys.isNotEmpty()
        hasActiveBuiltInTorrents = hasActiveWork

        val remoteRunning = remoteServer.isRunning.value
        if (remoteRunning && pollTickCount % 5L == 0L) {
            remoteServer.refreshUrls()
        }

        if (!hasActiveWork) {
            val nowIdle = System.currentTimeMillis()
            if (idleSinceMs == 0L) idleSinceMs = nowIdle
            if (session != null && nowIdle - idleSinceMs >= IDLE_ENGINE_SHUTDOWN_MS) {
                shutdownEngineSession("Stopped idle libtorrent4j after 30s to free RAM")
            }
            val keepIdleAwake = BootRecoveryPolicy.shouldAcquireTransferLocks(
                keepTransfersActive = prefs.keepTransfersActive,
                legacyWakeLockEnabled = prefs.wakeLockEnabled,
                hasActiveWork = false,
                remoteServerRunning = remoteRunning
            )
            updatePowerAndWifiLocks(enableWakeLock = keepIdleAwake, enableWifiLock = keepIdleAwake)
            if (remoteRunning) {
                refreshIdleNotification()
            }
            TeraBoxCloudProvider.updateBuiltInDownloadSpeed(0L)
            return
        }
        idleSinceMs = 0L
        if (session == null) {
            // Active built-in torrent exists but session isn't running yet
            ensureEngineStarted(prefs) ?: return
        }

        applySpeedLimits()

        // Dynamic RAM pressure management: gradual stepped peer reduction/recovery validated against PSS & free RAM
        val liveMem = runCatching {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return@runCatching null
            ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        }.getOrNull()
        val livePssBytes = if (liveMem != null) com.example.diagnostics.SystemTelemetryMonitor.readProcessPssBytes() else -1L
        val lowRamNow = (liveMem != null && (liveMem.lowMemory || liveMem.availMem < profile.lowRamTrimBytes)) || memoryController.isReduced
        val hasAnyActiveUpload = uploadingKeys.isNotEmpty() || activeWorkerUploadKeys.isNotEmpty()
        if (pausedTorrentsForUploadRam && !hasAnyActiveUpload) {
            resumeTorrentsAfterUploadIfNeeded()
        }
        if (liveMem != null && !pausedTorrentsForUploadRam) {
            val decision = memoryController.evaluate(
                availRamBytes = liveMem.availMem,
                pssBytes = livePssBytes,
                totalRamBytes = liveMem.totalMem,
                isSystemLowMem = liveMem.lowMemory
            )
            if (decision.changed) {
                ramGuardApplied = memoryController.isReduced
                applyConnectionsLimit(decision.newLimit)
                lastAppliedConnLimit = decision.newLimit
                if (decision.newLimit < decision.previousLimit) {
                    _speedHistory.value = _speedHistory.value.takeLast(6)
                    srtfScheduler.trimIdleStates()
                    TeraBoxCloudProvider.clearDisposableCaches()
                    TeraBoxCloudProvider.evictIdleConnections()
                    AppEventLogger.logMemoryThrottled(
                        EventLevel.WARN,
                        "RAM guard (${decision.reason}, free=${liveMem.availMem / (1024L * 1024L)}MB, pss=${if (livePssBytes > 0) "${livePssBytes / (1024L * 1024L)}MB" else "n/a"}) — stepped peers ${decision.previousLimit}→${decision.newLimit}"
                    )
                } else {
                    AppEventLogger.info(
                        EventCategory.MEMORY,
                        "RAM recovered (${decision.reason}, free=${liveMem.availMem / (1024L * 1024L)}MB) — stepped peers ${decision.previousLimit}→${decision.newLimit}"
                    )
                }
            } else {
                ramGuardApplied = memoryController.isReduced
            }
        }

        val sandboxBytes = computeSandboxBytes()
        val sandboxDir = File(applicationContext.filesDir, "torrents")
        val configuredCapBytes = prefs.torrentSandboxCapMb.toLong().coerceAtLeast(1024L) * 1024L * 1024L
        val realStorageSnap = StorageCapacityMonitor.refresh(
            sandboxDir = sandboxDir,
            sandboxCapBytes = configuredCapBytes,
            osSafetyReserveMb = prefs.osSafetyReserveMb,
            measuredSandboxUsedBytes = sandboxBytes
        )
        val freeDiskBytes = realStorageSnap.realDeviceFreeBytes.takeIf { it > 0L }
            ?: runCatching { applicationContext.filesDir.usableSpace }.getOrDefault(Long.MAX_VALUE)
        // Hysteresis prevents rapid pause/resume thrashing using the configurable OS Safety Reserve + 512 MB
        val wasLowDisk = pausedForLowDisk
        pausedForLowDisk = realStorageSnap.isLowRealStoragePaused ||
            StorageCapacityMonitor.shouldPauseForLowRealStorage(
                realDeviceFreeBytes = freeDiskBytes,
                osSafetyReserveBytes = maxOf(profile.lowDiskFloorBytes, realStorageSnap.osSafetyReserveBytes),
                currentlyPaused = pausedForLowDisk
            )
        val criticallyLowDisk = pausedForLowDisk
        if (criticallyLowDisk && !wasLowDisk) {
            AppEventLogger.warn(
                EventCategory.STORAGE,
                "[PAUSE_LOW_REAL_STORAGE] free=${StorageCapacityMonitor.formatGb(freeDiskBytes)} reserve=${StorageCapacityMonitor.formatGb(realStorageSnap.osSafetyReserveBytes)} — pausing piece downloads & prioritizing cleanup"
            )
            DownloadSpeedLogger.recordEvent(torrentName = "Engine (low storage)", note = "PAUSED")
            com.example.workers.AutoSyncCoordinator.triggerSoon(app)
        } else if (!criticallyLowDisk && wasLowDisk) {
            AppEventLogger.info(
                EventCategory.STORAGE,
                "[RESUME_LOW_REAL_STORAGE] free=${StorageCapacityMonitor.formatGb(freeDiskBytes)} — resuming downloads"
            )
        }

        // Dynamic effective cap: default 6.5 GB (6656 MB), bounded safely by actual free space.
        // For large cloud torrents (>5 GB), enforce a strict 2 GB local sequential streaming buffer.
        val hasLargeCloudTorrent = torrents.any {
            it.downloadToCloud &&
                it.totalBytes > LARGE_TORRENT_THRESHOLD_BYTES &&
                it.stateEnum !in listOf(TorrentState.COMPLETED, TorrentState.ERROR, TorrentState.PAUSED)
        }
        val selectedRemainingBytes = computeSelectedRemainingBytes(torrents)
        val totalPhoneStorageBytes = runCatching {
            android.os.StatFs(applicationContext.filesDir.absolutePath).totalBytes
        }.getOrDefault(profile.totalStorageBytes)
        val effectiveSafeHeadroomBytes = SandboxStoragePolicy.resolveProtectedReserveBytes(
            configuredSafeHeadroomMb = prefs.safeHeadroomMb,
            mandatoryFloorBytes = profile.minFreeReserveBytes
        )
        val storageSnapshot = SandboxStoragePolicy.computeSnapshot(
            mode = prefs.sandboxLimitModeEnum,
            manualLimitMb = prefs.torrentSandboxCapMb,
            totalPhoneStorageBytes = totalPhoneStorageBytes,
            availablePhysicalStorageBytes = freeDiskBytes,
            currentSandboxUsageBytes = sandboxBytes,
            protectedReserveBytes = effectiveSafeHeadroomBytes,
            pendingPieceWriteBytes = profile.maxQueuedDiskBytes.toLong(),
            selectedRemainingBytes = selectedRemainingBytes,
            hasLargeCloudTorrent = hasLargeCloudTorrent,
            mandatorySafetyFloorBytes = profile.minFreeReserveBytes
        )
        _sandboxStorageSnapshot.value = storageSnapshot
        val capBytes = storageSnapshot.effectiveLimitBytes
        val pauseThreshold = storageSnapshot.pauseThresholdBytes
        val resumeThreshold = storageSnapshot.resumeThresholdBytes
        val isLargeCapActive = storageSnapshot.isLargeTorrentCapActive
        lastCapBytes = capBytes
        lastPauseThresholdBytes = pauseThreshold
        lastResumeThresholdBytes = resumeThreshold
        lastLargeCapActive = isLargeCapActive
        val fillRatio = storageSnapshot.utilizationRatio
        _sandboxUsedBytes.value = sandboxBytes

        val wasCap = pausedForCap
        var anyWaitingForUploadBuffer = false
        val anyBacklogForBuffer = torrents.any { t ->
            if (!t.downloadToCloud || t.stateEnum in listOf(TorrentState.COMPLETED, TorrentState.ERROR, TorrentState.PAUSED)) {
                false
            } else {
                val files = app.database.torrentFileDao().getForTorrentSync(t.id)
                files.any { !it.isEffectivePadding && it.priorityEnum != TorrentFilePriority.SKIP && !it.localDeleted && (it.isDownloadDoneOrLater || (it.sizeBytes > 0L && it.downloadedBytes >= it.sizeBytes)) }
            }
        }
        pausedForCap = shouldPauseForUploadBuffer(
            sandboxBytes = sandboxBytes,
            pauseThreshold = pauseThreshold,
            isLargeTorrentCapActive = isLargeCapActive,
            hasCompletedPendingUploadOrCleanup = anyBacklogForBuffer
        )
        if (pausedForCap && !wasCap) {
            val capLabelMb = capBytes / (1024L * 1024L)
            val reason = if (isLargeCapActive) "2 GB large-torrent buffer full" else "Sandbox reached 92% cap"
            AppEventLogger.warn(EventCategory.SANDBOX_PRESSURE, "$reason (${sandboxBytes / (1024L * 1024L)} / $capLabelMb MB, free=${freeDiskBytes / (1024L * 1024L)} MB) — $STATUS_WAITING_FOR_UPLOAD_BUFFER")
            DownloadSpeedLogger.recordEvent(torrentName = "Sandbox (buffer wait)", note = "PAUSED")
        } else if (!pausedForCap && wasCap && sandboxBytes <= resumeThreshold) {
            AppEventLogger.info(EventCategory.SANDBOX_PRESSURE, "Upload buffer freed space (${sandboxBytes / (1024L * 1024L)} MB, free=${freeDiskBytes / (1024L * 1024L)} MB) — resuming downloads")
        } else {
            val pressurePct = (fillRatio * 100f).toInt()
            val summary = "${pressurePct / 10 * 10}%:${isLargeCapActive}:$anyBacklogForBuffer:$criticallyLowDisk"
            val nowPressureMs = System.currentTimeMillis()
            if (pressurePct >= 60 && (summary != lastSandboxPressureSummary || nowPressureMs - lastSandboxPressureLogMs >= 30_000L)) {
                lastSandboxPressureSummary = summary
                lastSandboxPressureLogMs = nowPressureMs
                val capLabelMb = capBytes / (1024L * 1024L)
                val backlogNote = if (anyBacklogForBuffer) "backlog=yes" else "backlog=0 (draining active file)"
                AppEventLogger.info(
                    EventCategory.SANDBOX_PRESSURE,
                    "sandbox=${sandboxBytes / (1024L * 1024L)}/$capLabelMb MB (${pressurePct}%), free=${freeDiskBytes / (1024L * 1024L)} MB, $backlogNote, lowDisk=$criticallyLowDisk"
                )
            }
        }

        // Hold PARTIAL_WAKE_LOCK and WIFI_MODE_FULL_HIGH_PERF ONLY while transfers or LAN remote server are legitimately active
        val shouldHoldLocks = BootRecoveryPolicy.shouldAcquireTransferLocks(
            keepTransfersActive = prefs.keepTransfersActive,
            legacyWakeLockEnabled = prefs.wakeLockEnabled,
            hasActiveWork = hasActiveWork,
            remoteServerRunning = remoteRunning
        )
        updatePowerAndWifiLocks(
            enableWakeLock = shouldHoldLocks,
            enableWifiLock = shouldHoldLocks
        )

        var totalDl = 0L
        var totalUl = 0L
        var topSpeed = -1L
        var topName = "Active queue"
        var topPeers = 0
        var topSeeds = 0
        var topDone = 0L
        var topTotal = 0L
        val trackerSnapshot = if (doHeavyWork && !lowRamNow) mutableMapOf<String, List<TorrentTrackerInfo>>() else null
        val nowMs = System.currentTimeMillis()
        var queuedSweepUploads = 0

        for (t in torrents) {
            val hash = t.infoHash.lowercase()
            val snapAndTrackers = synchronized(engineLock) {
                val h = findHandleUnsafe(hash) ?: return@synchronized null
                val snap = extractStatusUnsafe(h) ?: return@synchronized null
                val trackers = if (trackerSnapshot != null) {
                    runCatching {
                        h.trackers().map { tr -> TorrentTrackerInfo(tr.url(), tr.tier(), tr.source()) }
                    }.getOrDefault(emptyList())
                } else null
                snap to trackers
            } ?: continue

            val snap = snapAndTrackers.first
            val trackers = snapAndTrackers.second
            val dl = snap.downloadRate
            val ul = snap.uploadRate
            totalDl += dl
            totalUl += ul
            if (dl + ul > topSpeed) {
                topSpeed = dl + ul
                topName = snap.name.ifBlank { t.name }
                topPeers = snap.numPeers
                topSeeds = snap.numSeeds
                topDone = snap.totalDone
                topTotal = snap.totalWanted.coerceAtLeast(t.totalBytes)
            }
            lastObservedActivePeers = maxOf(topPeers, snap.numPeers)

            if (trackerSnapshot != null && trackers != null) {
                trackerSnapshot[t.id] = trackers
            }

            val shouldLoadFiles = snap.hasMetadata && (
                doHeavyWork || snap.isFinished || t.stateEnum in listOf(TorrentState.UPLOADING, TorrentState.PAUSED_CAP)
            )
            val allDbFiles = if (shouldLoadFiles) {
                app.database.torrentFileDao().getForTorrentSync(t.id)
            } else emptyList()
            val activeDbFiles = if (t.downloadToCloud) {
                allDbFiles.filter { !it.isEffectivePadding && it.priorityEnum != TorrentFilePriority.SKIP }
            } else emptyList()
            // ULTRA-LIGHT I/O guard: only stat() every file on doHeavyWork ticks or when libtorrent
            // claims snap.isFinished (prevents hundreds of eMMC stat() syscalls per second on TECNO LC7).
            val shouldRunFullDiskValidation = allDbFiles.isNotEmpty() && (doHeavyWork || snap.isFinished)
            val completionVerdict = if (shouldRunFullDiskValidation) {
                TorrentCompletionGuard.evaluate(
                    downloadToCloud = t.downloadToCloud,
                    allFiles = allDbFiles,
                    saveDir = t.saveDir
                )
            } else null
            val hasIncompleteEligibleFiles = completionVerdict?.hasIncompleteFiles == true
            val allCloudUploaded = completionVerdict?.status == TorrentCompletionStatus.ALL_CLOUD_VERIFIED ||
                (activeDbFiles.isNotEmpty() && activeDbFiles.all { it.isUploadVerifiedOrLater })
            val allDirectVerifiedComplete = completionVerdict?.status == TorrentCompletionStatus.ALL_DIRECT_COMPLETE
            val hasPendingCloudUpload = t.downloadToCloud && !allCloudUploaded && (
                uploadingKeys.any { it.startsWith("${t.id}::") } ||
                    activeWorkerUploadKeys.any { it.startsWith("${t.id}::") } ||
                    (completionVerdict != null && completionVerdict.readyFiles.isNotEmpty() && !hasIncompleteEligibleFiles)
                )

            // Guard against premature libtorrent snap.isFinished when sequential files are temporarily IGNORE
            if (snap.isFinished && hasIncompleteEligibleFiles &&
                t.stateEnum !in listOf(TorrentState.PAUSED, TorrentState.PAUSED_CAP, TorrentState.ERROR, TorrentState.COMPLETED)
            ) {
                val lastGuardMs = lastGuardRecoveryMsByTorrent[t.id] ?: 0L
                if (nowMs - lastGuardMs >= 15_000L) {
                    lastGuardRecoveryMsByTorrent[t.id] = nowMs
                    restoreIncompleteFilesAndResume(
                        t = t,
                        hash = hash,
                        incomplete = completionVerdict!!.incompleteFiles,
                        logTag = "[TORRENT_COMPLETION_GUARD]",
                        triggerWindowRecalc = false
                    )
                }
            } else if (t.downloadToCloud && !allCloudUploaded && completionVerdict != null &&
                !hasIncompleteEligibleFiles && completionVerdict.readyFiles.isNotEmpty()
            ) {
                pauseSeedingForCloudTorrent(t, hash)
            }

            val hasTorrentBacklog = t.downloadToCloud && activeDbFiles.any {
                !it.localDeleted && (it.isDownloadDoneOrLater || (it.sizeBytes > 0L && it.downloadedBytes >= it.sizeBytes))
            }
            val shouldPauseThisForBuffer = t.downloadToCloud && (!snap.isFinished || hasIncompleteEligibleFiles) && shouldPauseForUploadBuffer(
                sandboxBytes = sandboxBytes,
                pauseThreshold = pauseThreshold,
                isLargeTorrentCapActive = isLargeCapActive,
                hasCompletedPendingUploadOrCleanup = hasTorrentBacklog
            )
            if (shouldPauseThisForBuffer) {
                anyWaitingForUploadBuffer = true
            }

            val nextState = when {
                t.stateEnum == TorrentState.COMPLETED -> TorrentState.COMPLETED
                t.stateEnum == TorrentState.PAUSED -> TorrentState.PAUSED
                t.stateEnum == TorrentState.ERROR -> TorrentState.ERROR
                criticallyLowDisk && t.stateEnum != TorrentState.PAUSED_CAP -> {
                    synchronized(engineLock) { findHandleUnsafe(hash)?.let { runCatching { it.pause() } } }
                    val floorMb = profile.lowDiskFloorBytes / (1024L * 1024L)
                    app.database.torrentDao().updateState(t.id, TorrentState.PAUSED_CAP.name, "Low phone storage (<$floorMb MB free) — paused safely")
                    TorrentState.PAUSED_CAP
                }
                shouldPauseThisForBuffer && t.stateEnum != TorrentState.PAUSED_CAP -> {
                    synchronized(engineLock) { findHandleUnsafe(hash)?.let { runCatching { it.pause() } } }
                    app.database.torrentDao().updateState(t.id, TorrentState.PAUSED_CAP.name, STATUS_WAITING_FOR_UPLOAD_BUFFER)
                    TorrentState.PAUSED_CAP
                }
                t.stateEnum == TorrentState.PAUSED_CAP &&
                    SandboxStoragePolicy.canResumeFromPausedCap(
                        snapshot = storageSnapshot,
                        criticallyLowDisk = criticallyLowDisk,
                        hasRamHold = pausedTorrentsForUploadRam && uploadingKeys.isNotEmpty(),
                        freeDiskBytesAvailable = freeDiskBytes
                    ) -> {
                    synchronized(engineLock) { findHandleUnsafe(hash)?.let { runCatching { it.resume() } } }
                    app.database.torrentDao().updateState(t.id, TorrentState.DOWNLOADING.name, "")
                    TorrentState.DOWNLOADING
                }
                t.stateEnum == TorrentState.PAUSED_CAP -> {
                    if (!criticallyLowDisk && t.errorMessage != STATUS_WAITING_FOR_UPLOAD_BUFFER && t.downloadToCloud) {
                        app.database.torrentDao().updateState(t.id, TorrentState.PAUSED_CAP.name, STATUS_WAITING_FOR_UPLOAD_BUFFER)
                    }
                    TorrentState.PAUSED_CAP
                }
                hasPendingCloudUpload -> TorrentState.UPLOADING
                t.downloadToCloud && allCloudUploaded -> TorrentState.COMPLETED
                !t.downloadToCloud && allDirectVerifiedComplete -> TorrentState.COMPLETED
                snap.hasMetadata || activeDbFiles.isNotEmpty() -> TorrentState.DOWNLOADING
                else -> TorrentState.METADATA
            }

            val resolvedTitle = resolveBestTorrentTitle(
                currentName = t.name,
                metadataName = snap.name,
                filePaths = activeDbFiles.map { it.relativePath }
            )
            app.database.torrentDao().updateStats(
                id = t.id,
                state = nextState.name,
                name = resolvedTitle,
                total = snap.totalWanted.coerceAtLeast(t.totalBytes),
                downloaded = snap.totalDone,
                uploaded = snap.totalPayloadUpload,
                dlSpeed = dl,
                ulSpeed = ul,
                peers = snap.numPeers,
                seeds = snap.numSeeds,
                progress = snap.progress
            )

            // Queue & sweep downloaded-but-not-yet-uploaded files in structured folder-tree order
            if (t.downloadToCloud && snap.hasMetadata && nextState !in listOf(TorrentState.PAUSED, TorrentState.COMPLETED, TorrentState.ERROR)) {
                UploadScheduler.setConfiguredMaxConcurrency(prefs.maxConcurrentUploads)
                UploadScheduler.tickRecovery(nowMs)
                val globalUploadCap = UploadScheduler.getEffectiveMaxConcurrency(nowMs)
                val orderedDbFiles = activeDbFiles.sortedWith { a, b ->
                    com.example.data.naturalPathCompare(
                        a.relativePath.ifBlank { a.fileName },
                        b.relativePath.ifBlank { b.fileName }
                    )
                }
                var waitingForUpload = 0
                for (dbFile in orderedDbFiles) {
                    if (dbFile.isUploadVerifiedOrLater || dbFile.quarantined || dbFile.remoteConflict) continue
                    // Fast DB filter BEFORE hitting filesystem stat() — preserves eMMC I/O & battery
                    val candidateStageDone = dbFile.stageEnum.isDownloadDoneOrLater ||
                        (dbFile.sizeBytes > 0L && dbFile.downloadedBytes >= dbFile.sizeBytes)
                    if (!candidateStageDone) continue
                    if (dbFile.stageEnum in TorrentCompletionGuard.ALREADY_QUEUED_OR_DONE_STAGES) {
                        if (!activeWorkerUploadKeys.contains(dbFile.id)) waitingForUpload++
                        continue
                    }
                    val localFile = File(t.saveDir, dbFile.relativePath)
                    val diskExists = localFile.exists() && localFile.isFile
                    val actualDiskLen = if (diskExists) localFile.length() else -1L
                    // NEVER trust bare snap.isFinished — require exact physical byte match!
                    val isCompleteOnDisk = TorrentCompletionGuard.isFilePhysicallyComplete(
                        actualDiskBytes = actualDiskLen,
                        expectedBytes = dbFile.sizeBytes,
                        diskExists = diskExists
                    )
                    if (isCompleteOnDisk) {
                        if (!activeWorkerUploadKeys.contains(dbFile.id)) waitingForUpload++
                        val liveUploads = maxOf(activeWorkerUploadKeys.size, UploadScheduler.activeCount())
                        if (!lowRamNow && !activeWorkerUploadKeys.contains(dbFile.id) && liveUploads + queuedSweepUploads < globalUploadCap) {
                            val nextRetry = uploadNextRetryMs[dbFile.id] ?: 0L
                            if (nowMs >= nextRetry) {
                                queuedSweepUploads++
                                scope.launch { handleFileCompleted(hash, dbFile.fileIndex) }
                            }
                        }
                    }
                }
                UploadScheduler.updateWaitingCount(waitingForUpload)
            }

            // Profile-aware priority scheduling tick serialized against live profile handover
            if (doHeavyWork && !lowRamNow && snap.hasMetadata && nextState !in listOf(TorrentState.PAUSED, TorrentState.PAUSED_CAP, TorrentState.COMPLETED, TorrentState.ERROR)) {
                profileHandoverMutex.withLock {
                    if (_activeEngineProfile.value == TorrentEngineProfile.TRADITIONAL) {
                        applyTraditionalPrioritiesForTorrent(
                            t = t,
                            prefs = prefs,
                            sandboxFillRatio = fillRatio,
                            isLargeCapActive = isLargeCapActive,
                            dlSpeedBps = dl
                        )
                    } else {
                        runSrtfTickForTorrent(
                            t = t,
                            dlSpeedBps = dl,
                            seeds = snap.numSeeds,
                            peers = snap.numPeers,
                            windowSize = prefs.srtfWindowSize,
                            sandboxFillRatio = fillRatio,
                            skipSidecarMetadata = prefs.skipSidecarMetadata,
                            downloadSubtitlesLast = prefs.downloadSubtitlesLast
                        )
                    }
                }
            } else if (nextState == TorrentState.COMPLETED) {
                srtfScheduler.clearTorrent(t.id)
                lastTraditionalSigByTorrent.remove(t.id)
                lastTraditionalActiveIndicesByTorrent.remove(t.id)
                lastTraditionalTierByTorrent.remove(t.id)
                lastAdaptiveLogMsByTorrent.remove(t.id)
                lastFileSelectionLogMsByTorrent.remove(t.id)
            }
        }
        if (trackerSnapshot != null) {
            _trackersByTorrent.value = trackerSnapshot
        }

        // Periodic .fastresume save every 30s (accelerates to every 10s when within 5 min of
        // Android 15+ 6-hour dataSync limit) so progress, priorities, trackers & peers survive timeout.
        val urgentCheckpoint = DataSyncQuotaTracker.shouldCheckpointUrgently(nowMs)
        val resumeIntervalMs = if (urgentCheckpoint) URGENT_FAST_RESUME_INTERVAL_MS else FAST_RESUME_INTERVAL_MS
        if (urgentCheckpoint && nowMs - lastUrgentCheckpointLogMs >= 60_000L) {
            lastUrgentCheckpointLogMs = nowMs
            val snap = DataSyncQuotaTracker.snapshot(nowMs)
            AppEventLogger.warn(
                EventCategory.TORRENT,
                "Approaching Android dataSync 6h limit (remaining=${DataSyncQuotaTracker.formatDurationCompact(snap.remainingBudgetMs)}) — accelerating .fastresume checkpoints to 10s"
            )
        }
        if (nowMs - lastResumeSaveMs >= resumeIntervalMs) {
            lastResumeSaveMs = nowMs
            requestSaveResumeDataForAll()
        }

        TeraBoxCloudProvider.updateBuiltInDownloadSpeed(totalDl)
        val quarantinedTotal = runCatching { app.database.torrentFileDao().countQuarantinedTotal() }.getOrDefault(0)
        emitConveyorStatus(force = (pausedForCap != wasCap || ramGuardApplied)) {
            it.copy(
                sandboxUsedBytes = sandboxBytes,
                sandboxCapBytes = capBytes,
                ramGuardActive = ramGuardApplied,
                uplinkGuardActive = TeraBoxCloudProvider.isUplinkGuardThrottling(),
                quarantinedCount = quarantinedTotal,
                modeLabel = when {
                    ramGuardApplied -> "RAM GUARD"
                    pausedForCap || anyWaitingForUploadBuffer -> STATUS_WAITING_FOR_UPLOAD_BUFFER
                    else -> it.modeLabel
                }
            )
        }

        val hist = _speedHistory.value.toMutableList()
        hist.add(SpeedSample(totalDl, totalUl))
        while (hist.size > profile.maxSpeedHistory) hist.removeAt(0)
        _speedHistory.value = hist

        if (totalDl > 0L || totalUl > 0L) {
            DownloadSpeedLogger.recordSample(
                torrentName = topName,
                dlBps = totalDl,
                ulBps = totalUl,
                peers = topPeers,
                seeds = topSeeds,
                downloadedBytes = topDone,
                totalBytes = topTotal
            )
        }
        if (nowMs - lastBlackBoxSpeedLogMs >= 60_000L) {
            lastBlackBoxSpeedLogMs = nowMs
            val dhtNodes = synchronized(engineLock) {
                runCatching { session?.stats()?.dhtNodes()?.toInt() ?: 0 }.getOrDefault(0)
            }
            BlackBoxLogger.logSpeedSample(
                dlBps = totalDl,
                ulBps = totalUl,
                activePeers = topPeers,
                connectedSeeds = topSeeds,
                dhtNodes = dhtNodes,
                queuePos = torrents.size,
                torrentName = topName
            )
        }
        BlackBoxLogger.updateLiveFlowRates(
            downloadBps = totalDl,
            uploadBps = totalUl,
            activePeers = lastObservedActivePeers,
            activeDownloadWorkers = torrents.count { it.stateEnum == TorrentState.DOWNLOADING },
            activeUploadSlots = com.example.workers.UploadScheduler.activeCount(),
            pendingUploadJobs = com.example.workers.UploadScheduler.state.value.waitingCount,
            availableStorageBytes = if (freeDiskBytes == Long.MAX_VALUE) -1L else freeDiskBytes
        )

        val statusLine = "↓ ${formatRate(totalDl)}  •  ↑ ${formatRate(totalUl)}"
        val capPercent = if (capBytes > 0L) ((sandboxBytes * 100L) / capBytes).toInt().coerceIn(0, 100) else 0
        val effectiveCapGb = String.format("%.1f", capBytes / (1024f * 1024f * 1024f))
        val conveyor = _conveyorStatus.value
        val activeUploadLine = if (conveyor.activeUploadName.isNotBlank()) {
            "Uploading ${(conveyor.activeUploadProgress * 100f).toInt()}% • ${conveyor.activeUploadName}"
        } else null
        _serviceStatus.value = when {
            criticallyLowDisk -> "Paused: low phone storage (<${profile.lowDiskFloorBytes / (1024L * 1024L)} MB free)"
            pausedForCap || anyWaitingForUploadBuffer -> if (activeUploadLine != null) "$STATUS_WAITING_FOR_UPLOAD_BUFFER • $activeUploadLine" else STATUS_WAITING_FOR_UPLOAD_BUFFER
            activeUploadLine != null -> activeUploadLine
            lowRamNow -> "RAM guard • $statusLine"
            else -> statusLine
        }
        val notifTitle = when {
            pausedTorrentsForUploadRam && uploadingKeys.isNotEmpty() -> "Priority Cloud Upload (${(conveyor.activeUploadProgress * 100f).toInt()}%)"
            pausedForCap || anyWaitingForUploadBuffer -> STATUS_WAITING_FOR_UPLOAD_BUFFER
            activeUploadLine != null -> "Uploading to Cloud (${(conveyor.activeUploadProgress * 100f).toInt()}%)"
            else -> statusLine
        }
        val notifBody = when {
            pausedTorrentsForUploadRam && uploadingKeys.isNotEmpty() -> "Paused torrent peers for RAM • ${activeUploadLine ?: "Finishing upload"}"
            pausedForCap || anyWaitingForUploadBuffer -> activeUploadLine ?: "Buffer: $capPercent% of $effectiveCapGb GB — uploading to free space"
            else -> activeUploadLine ?: "${conveyor.modeLabel} • Sandbox: $capPercent% of $effectiveCapGb GB"
        }
        updateNotification(notifTitle, notifBody)
    }

    private suspend fun resumeFileFor(t: TorrentEntity): File? {
        return fastResumeStore.readExisting(t.infoHash, t.id, t.resumeDataPath)
    }

    private suspend fun persistResumeData(infoHash: String, bytes: ByteArray) {
        if (bytes.isEmpty()) return
        val normHash = infoHash.trim().lowercase()
        // Prefer in-memory cache so timeout/shutdown checkpoints succeed without needing a Room lookup
        val cachedMeta = knownTorrentMetaByHash[normHash]
        val dbEntity = if (cachedMeta == null) app.database.torrentDao().getByHash(normHash) else null
        val torrentId = cachedMeta?.first ?: dbEntity?.id ?: return
        val torrentName = cachedMeta?.second ?: dbEntity?.name ?: normHash.take(8)
        if (dbEntity != null) {
            knownTorrentMetaByHash[normHash] = torrentId to torrentName
        }
        val result = fastResumeStore.persist(
            infoHash = normHash,
            torrentId = torrentId,
            torrentName = torrentName,
            bytes = bytes
        )
        if (result.success && (dbEntity == null || dbEntity.resumeDataPath != result.targetPath)) {
            runCatching { app.database.torrentDao().updateResumeDataPath(torrentId, result.targetPath) }
        }
    }

    private fun requestSaveResumeDataForAll(): Int {
        var requested = 0
        synchronized(engineLock) {
            val mgr = session ?: return 0
            runCatching {
                val handles = mgr.swig()?.get_torrents() ?: return@runCatching
                for (i in 0 until handles.size) {
                    val h = TorrentHandle(handles.get(i))
                    if (h.isValid && h.status().hasMetadata()) {
                        if (runCatching { h.saveResumeData() }.isSuccess) {
                            pendingResumeSaves.incrementAndGet()
                            requested++
                        }
                    }
                }
            }
        }
        return requested
    }

    private suspend fun flushResumeDataBeforeStop(timeoutMs: Long) {
        val count = requestSaveResumeDataForAll()
        if (count <= 0) return
        val deadline = System.currentTimeMillis() + timeoutMs
        while (pendingResumeSaves.get() > 0 && System.currentTimeMillis() < deadline) {
            delay(50L)
        }
    }

    private suspend fun reconcileInterruptedUploads(prefs: AppPreferences) {
        val torrents = app.database.torrentDao().getAllSync()
        for (t in torrents) {
            val lowerHash = t.infoHash.lowercase()
            val uploadedLedger = if (t.downloadToCloud && lowerHash.length == 40) {
                app.database.torrentTaskLedgerDao().getUploadedIndices(lowerHash).toSet()
            } else emptySet()
            val dbFiles = app.database.torrentFileDao().getForTorrentSync(t.id)
            var reconciledCount = 0
            if (t.downloadToCloud) {
                for (f in dbFiles) {
                    if (f.fileIndex in uploadedLedger && !f.cloudUploaded) {
                        app.database.torrentFileDao().markUploadedAndDeleted(f.id, deleted = false)
                        reconciledCount++
                    }
                }
                if (reconciledCount > 0) {
                    AppEventLogger.info(EventCategory.CLOUD, "[FILE_RECONCILIATION] Reconciled $reconciledCount verified file(s) from ledger for ${t.name}")
                }
                if (prefs.autoUploadDeleteAfter && lowerHash.length == 40) {
                    sweepDeferredDeletions(t, lowerHash)
                }
            }

            // Detect stranded partial files on startup (never delete or truncate partial files;
            // restore priority and keep torrent active in Downloads; skip cloud-verified files).
            val refreshedFiles = app.database.torrentFileDao().getForTorrentSync(t.id)
            if (refreshedFiles.isNotEmpty() && t.stateEnum !in listOf(TorrentState.PAUSED, TorrentState.ERROR)) {
                val verdict = TorrentCompletionGuard.evaluate(
                    downloadToCloud = t.downloadToCloud,
                    allFiles = refreshedFiles,
                    saveDir = t.saveDir
                )
                val stranded = verdict.incompleteFiles.filter { detail ->
                    val entity = refreshedFiles.firstOrNull { it.id == detail.fileId }
                    entity != null && TorrentCompletionGuard.isStrandedPartial(
                        file = entity,
                        diskExists = detail.diskExists,
                        actualDiskBytes = detail.actualDiskBytes,
                        downloadToCloud = t.downloadToCloud
                    )
                }
                if (stranded.isNotEmpty() && (t.stateEnum == TorrentState.COMPLETED || t.stateEnum == TorrentState.UPLOADING || stranded.any { it.previousStage in setOf(FileLifecycleStage.DOWNLOAD_COMPLETE, FileLifecycleStage.UPLOAD_QUEUED) })) {
                    restoreIncompleteFilesAndResume(
                        t = t,
                        hash = lowerHash,
                        incomplete = stranded,
                        logTag = "[FILE_RECONCILIATION]"
                    )
                }
            }
        }
    }

    private fun applyConnectionsLimit(limit: Int) {
        lastAppliedConnLimit = limit
        synchronized(engineLock) {
            val mgr = session ?: return
            runCatching {
                val pack = SettingsPack()
                pack.setInteger(settings_pack.int_types.connections_limit.swigValue(), limit)
                mgr.applySettings(pack)
            }
        }
    }

    private fun sharesPieceWithUnfinishedUnsafe(hash: String, fileIndex: Int, unfinishedIndices: Set<Int>): Boolean {
        if (unfinishedIndices.isEmpty()) return false
        return synchronized(engineLock) {
            runCatching {
                val h = findHandleUnsafe(hash) ?: return@runCatching true // Fail-safe: handle offline
                val ti = h.torrentFile() ?: return@runCatching true // Fail-safe: metadata unavailable
                val fs = ti.files()
                val fSize = fs.fileSize(fileIndex)
                if (fSize <= 0L) return@runCatching false
                // Inspect the FULL piece range [firstPiece..lastPiece] for interval overlap
                // against every incomplete sibling file (not just endpoints or < 5 MB files).
                val firstPiece = fs.mapFile(fileIndex, 0L, 1).piece()
                val lastPiece = fs.mapFile(fileIndex, (fSize - 1L).coerceAtLeast(0L), 1).piece()
                unfinishedIndices.any { other ->
                    val otherSize = fs.fileSize(other)
                    if (otherSize <= 0L) return@any false
                    val oFirst = fs.mapFile(other, 0L, 1).piece()
                    val oLast = fs.mapFile(other, (otherSize - 1L).coerceAtLeast(0L), 1).piece()
                    firstPiece <= oLast && oFirst <= lastPiece
                }
            }.getOrDefault(true) // Fail-safe: defer deletion if piece overlap check throws
        }
    }

    private suspend fun sweepDeferredDeletions(t: TorrentEntity, hash: String) {
        val all = app.database.torrentFileDao().getForTorrentSync(t.id)
        val unfinishedIndices = all
            .filter { !it.cloudUploaded && !it.quarantined && it.priorityEnum != TorrentFilePriority.SKIP && it.downloadedBytes < it.sizeBytes }
            .map { it.fileIndex }
            .toSet()
        var freedBytes = 0L
        var deletedCount = 0
        for (f in all) {
            if (!f.cloudUploaded || f.localDeleted) continue
            val localFile = File(t.saveDir, f.relativePath)
            if (!localFile.exists()) {
                app.database.torrentFileDao().markUploadedAndDeleted(f.id, true)
                continue
            }
            if (!sharesPieceWithUnfinishedUnsafe(hash, f.fileIndex, unfinishedIndices)) {
                val fileSize = localFile.length()
                synchronized(engineLock) {
                    findHandleUnsafe(hash)?.let { h ->
                        runCatching {
                            h.filePriority(f.fileIndex, Priority.IGNORE)
                            h.flushCache()
                        }
                    }
                }
                if (localFile.delete() || !localFile.exists()) {
                    freedBytes += fileSize
                    deletedCount++
                    lastSandboxScanMs = 0L
                    if (t.saveDir.isNotBlank()) {
                        pruneEmptySubfolders(localFile, File(t.saveDir))
                    }
                    app.database.torrentFileDao().markUploadedAndDeleted(
                        id = f.id,
                        deleted = true,
                        stage = FileLifecycleStage.COMPLETED.name,
                        remotePath = f.remotePath
                    )
                    synchronized(engineLock) {
                        findHandleUnsafe(hash)?.let { h -> runCatching { h.saveResumeData() } }
                    }
                }
            }
        }
        if (deletedCount > 0) {
            val freedMb = freedBytes / (1024L * 1024L)
            AppEventLogger.info(
                EventCategory.SAFE_DELETE,
                "${t.name}: deleted $deletedCount verified file(s), freed ${freedMb} MB"
            )
            AppEventLogger.info(
                EventCategory.SANDBOX_PRESSURE,
                "${t.name}: reclaimed ${freedMb} MB after remote verification"
            )
        }
    }

    private suspend fun computeSelectedRemainingBytes(torrents: List<TorrentEntity>): Long {
        var total = 0L
        for (t in torrents) {
            if (!t.downloadToCloud || t.stateEnum in listOf(TorrentState.COMPLETED, TorrentState.ERROR, TorrentState.PAUSED)) {
                continue
            }
            val files = app.database.torrentFileDao().getForTorrentSync(t.id)
            for (f in files) {
                if (f.isEffectivePadding || f.priorityEnum == TorrentFilePriority.SKIP || f.cloudUploaded || f.localDeleted) continue
                val rem = (f.sizeBytes - f.downloadedBytes).coerceAtLeast(0L)
                total += rem
            }
        }
        return total
    }

    private suspend fun applyStoragePolicyNow(prefs: AppPreferences) {
        val sandboxBytes = computeSandboxBytes()
        val freeDiskBytes = runCatching { applicationContext.filesDir.usableSpace }.getOrDefault(Long.MAX_VALUE)
        val totalPhoneStorageBytes = runCatching {
            android.os.StatFs(applicationContext.filesDir.absolutePath).totalBytes
        }.getOrDefault(profile.totalStorageBytes)
        val torrents = app.database.torrentDao().getAllSync()
        val hasLargeCloudTorrent = torrents.any {
            it.downloadToCloud &&
                it.totalBytes > LARGE_TORRENT_THRESHOLD_BYTES &&
                it.stateEnum !in listOf(TorrentState.COMPLETED, TorrentState.ERROR, TorrentState.PAUSED)
        }
        val selectedRemainingBytes = computeSelectedRemainingBytes(torrents)
        val effectiveSafeHeadroomBytes = SandboxStoragePolicy.resolveProtectedReserveBytes(
            configuredSafeHeadroomMb = prefs.safeHeadroomMb,
            mandatoryFloorBytes = profile.minFreeReserveBytes
        )
        val snapshot = SandboxStoragePolicy.computeSnapshot(
            mode = prefs.sandboxLimitModeEnum,
            manualLimitMb = prefs.torrentSandboxCapMb,
            totalPhoneStorageBytes = totalPhoneStorageBytes,
            availablePhysicalStorageBytes = freeDiskBytes,
            currentSandboxUsageBytes = sandboxBytes,
            protectedReserveBytes = effectiveSafeHeadroomBytes,
            pendingPieceWriteBytes = profile.maxQueuedDiskBytes.toLong(),
            selectedRemainingBytes = selectedRemainingBytes,
            hasLargeCloudTorrent = hasLargeCloudTorrent,
            mandatorySafetyFloorBytes = profile.minFreeReserveBytes
        )
        _sandboxStorageSnapshot.value = snapshot
        lastCapBytes = snapshot.effectiveLimitBytes
        lastPauseThresholdBytes = snapshot.pauseThresholdBytes
        lastResumeThresholdBytes = snapshot.resumeThresholdBytes
        lastLargeCapActive = snapshot.isLargeTorrentCapActive
        val belowSafeHeadroom = freeDiskBytes != Long.MAX_VALUE && freeDiskBytes < snapshot.protectedReserveBytes
        pausedForCap = belowSafeHeadroom ||
            snapshot.remainingSandboxCapacityBytes == 0L ||
            (snapshot.currentSandboxUsageBytes >= snapshot.pauseThresholdBytes && snapshot.pauseThresholdBytes > 0L)
        emitConveyorStatus(force = true) {
            it.copy(
                sandboxUsedBytes = sandboxBytes,
                sandboxCapBytes = snapshot.effectiveLimitBytes
            )
        }
        // Increasing the limit or lowering Safe Headroom allows safe resume immediately;
        // decreasing allocation or raising Safe Headroom never deletes or truncates files.
        instantResumeIfSpaceAvailable(sandboxBytes)
        AppEventLogger.info(
            EventCategory.SANDBOX_STORAGE,
            "Policy applied: mode=${snapshot.mode.name}, configured=${SandboxStoragePolicy.formatGb(snapshot.configuredLimitBytes)}, effective=${SandboxStoragePolicy.formatGb(snapshot.effectiveLimitBytes)}, safeHeadroom=${SandboxStoragePolicy.formatGb(snapshot.protectedReserveBytes)}, remaining=${SandboxStoragePolicy.formatGb(snapshot.remainingSandboxCapacityBytes)}"
        )
    }

    private suspend fun instantResumeIfSpaceAvailable(sandboxBytes: Long): Int {
        if (pausedForLowDisk) return 0
        val prefs = app.preferencesRepository.preferences.first()
        val freeDiskBytes = runCatching { applicationContext.filesDir.usableSpace }.getOrDefault(Long.MAX_VALUE)
        val totalPhoneStorageBytes = runCatching {
            android.os.StatFs(applicationContext.filesDir.absolutePath).totalBytes
        }.getOrDefault(profile.totalStorageBytes)
        val torrents = app.database.torrentDao().getAllSync()
        val hasLargeCloudTorrent = torrents.any {
            it.downloadToCloud &&
                it.totalBytes > LARGE_TORRENT_THRESHOLD_BYTES &&
                it.stateEnum !in listOf(TorrentState.COMPLETED, TorrentState.ERROR, TorrentState.PAUSED)
        }
        val effectiveSafeHeadroomBytes = SandboxStoragePolicy.resolveProtectedReserveBytes(
            configuredSafeHeadroomMb = prefs.safeHeadroomMb,
            mandatoryFloorBytes = profile.minFreeReserveBytes
        )
        val snapshot = SandboxStoragePolicy.computeSnapshot(
            mode = prefs.sandboxLimitModeEnum,
            manualLimitMb = prefs.torrentSandboxCapMb,
            totalPhoneStorageBytes = totalPhoneStorageBytes,
            availablePhysicalStorageBytes = freeDiskBytes,
            currentSandboxUsageBytes = sandboxBytes,
            protectedReserveBytes = effectiveSafeHeadroomBytes,
            pendingPieceWriteBytes = profile.maxQueuedDiskBytes.toLong(),
            selectedRemainingBytes = computeSelectedRemainingBytes(torrents),
            hasLargeCloudTorrent = hasLargeCloudTorrent,
            mandatorySafetyFloorBytes = profile.minFreeReserveBytes
        )
        _sandboxStorageSnapshot.value = snapshot
        lastCapBytes = snapshot.effectiveLimitBytes
        lastPauseThresholdBytes = snapshot.pauseThresholdBytes
        lastResumeThresholdBytes = snapshot.resumeThresholdBytes
        lastLargeCapActive = snapshot.isLargeTorrentCapActive

        val paused = torrents.filter { it.stateEnum == TorrentState.PAUSED_CAP }
        val canResume = SandboxStoragePolicy.canResumeFromPausedCap(
            snapshot = snapshot,
            criticallyLowDisk = pausedForLowDisk,
            hasRamHold = pausedTorrentsForUploadRam && uploadingKeys.isNotEmpty(),
            freeDiskBytesAvailable = freeDiskBytes
        )
        if (!canResume) {
            return 0
        }
        pausedForCap = false
        if (paused.isEmpty()) return 0
        var resumedCount = 0
        for (t in paused) {
            synchronized(engineLock) { findHandleUnsafe(t.infoHash)?.let { runCatching { it.resume() } } }
            app.database.torrentDao().updateState(t.id, TorrentState.DOWNLOADING.name, "")
            resumedCount++
        }
        if (resumedCount > 0) {
            val thresholdMb = snapshot.resumeThresholdBytes / (1024L * 1024L)
            val currentMb = sandboxBytes / (1024L * 1024L)
            AppEventLogger.info(
                EventCategory.SANDBOX_PRESSURE,
                "Buffer recovered (${currentMb} MB, resume<=${thresholdMb} MB, free=${freeDiskBytes / (1024L * 1024L)} MB) — resumed $resumedCount torrent(s)"
            )
        }
        return resumedCount
    }

    private suspend fun clearOrphanedSandboxTemp() {
        val protectedPaths = HashSet<String>()
        val protectedSaveDirs = HashSet<String>()
        val torrents = app.database.torrentDao().getAllSync()
        val fileDao = app.database.torrentFileDao()
        for (t in torrents) {
            val files = fileDao.getForTorrentSync(t.id)
            if (files.isEmpty()) {
                // Torrent metadata not yet synced — protect its entire saveDir if distinct from root
                if (t.saveDir.isNotBlank()) {
                    val dir = File(t.saveDir)
                    if (dir != sandboxDir && dir != sandboxTorrentsDir && dir != localVaultTorrentsDir) {
                        protectedSaveDirs.add(runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath))
                    }
                }
            } else {
                for (f in files) {
                    val isSafeToDelete = f.cloudUploaded && f.localDeleted && !uploadingKeys.contains(f.id)
                    if (!isSafeToDelete && t.saveDir.isNotBlank()) {
                        val rel = PathUtils.sanitizeRelativePath(f.relativePath.ifBlank { f.fileName })
                        val local = File(t.saveDir, rel)
                        protectedPaths.add(runCatching { local.canonicalPath }.getOrDefault(local.absolutePath))
                    }
                }
            }
        }
        var freedBytes = 0L
        var skippedProtected = 0
        if (sandboxDir.exists()) {
            sandboxDir.walkBottomUp().forEach { f ->
                if (f.isFile) {
                    val canon = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)
                    val isProtected = canon in protectedPaths ||
                        protectedSaveDirs.any { dir -> canon.startsWith("$dir${File.separator}") }
                    if (isProtected) {
                        skippedProtected++
                    } else {
                        val len = f.length()
                        if (runCatching { f.delete() }.getOrDefault(false)) {
                            freedBytes += len
                        }
                    }
                } else if (f.isDirectory && f != sandboxDir && f != sandboxTorrentsDir && f.list().isNullOrEmpty()) {
                    runCatching { f.delete() }
                }
            }
        }
        lastSandboxScanMs = 0L
        val afterBytes = computeSandboxBytes()
        _sandboxUsedBytes.value = afterBytes
        emitConveyorStatus(force = true) { it.copy(sandboxUsedBytes = afterBytes) }
        val freedMb = freedBytes / (1024L * 1024L)
        AppEventLogger.info(EventCategory.STORAGE, "Cleared sandbox temp: freed ${freedMb} MB (kept $skippedProtected active/queued file(s))")
        _serviceStatus.value = "Cleared ${freedMb} MB orphan temp files"
        instantResumeIfSpaceAvailable(afterBytes)
    }

    private suspend fun retryQuarantinedFile(torrentId: String, fileIndex: Int) {
        val rowId = "$torrentId::$fileIndex"
        uploadRetryAttempts.remove(rowId)
        uploadNextRetryMs.remove(rowId)
        app.database.torrentFileDao().resetQuarantine(rowId)
        val t = app.database.torrentDao().getById(torrentId) ?: return
        AppEventLogger.info(EventCategory.CLOUD, "Reset quarantine for file #$fileIndex in ${t.name}")
        scope.launch { handleFileCompleted(t.infoHash.lowercase(), fileIndex) }
    }

    private suspend fun retryAllUploadsForTorrent(torrentId: String) {
        val t = app.database.torrentDao().getById(torrentId) ?: return
        val prefix = "$torrentId::"
        uploadRetryAttempts.keys.removeIf { it.startsWith(prefix) }
        uploadNextRetryMs.keys.removeIf { it.startsWith(prefix) }
        app.database.torrentFileDao().resetQuarantineForTorrent(torrentId)
        val files = app.database.torrentFileDao().getForTorrentSync(torrentId)
            .filter { !it.cloudUploaded && it.priorityEnum != TorrentFilePriority.SKIP }
            .sortedWith { a, b ->
                com.example.data.naturalPathCompare(
                    a.relativePath.ifBlank { a.fileName },
                    b.relativePath.ifBlank { b.fileName }
                )
            }
        if (files.isEmpty()) return
        app.database.torrentDao().updateState(t.id, TorrentState.UPLOADING.name, "")
        for (f in files) {
            val localFile = File(t.saveDir, f.relativePath)
            if (localFile.exists() && (localFile.length() > 0L || f.sizeBytes == 0L)) {
                ensureTransferQueued(t, f, localFile)
                scope.launch { handleFileCompleted(t.infoHash.lowercase(), f.fileIndex) }
            }
        }
        AppEventLogger.info(EventCategory.CLOUD, "Retried cloud upload for ${files.size} file(s) in ${t.name}")
    }

    private fun refreshIdleNotification() {
        val url = remoteServer.localUrls.value.firstOrNull()
        if (remoteServer.isRunning.value && url != null) {
            updateNotification("PC Remote Control Active", "Open $url on your PC browser")
        }
    }

    /** Caller MUST hold engineLock. Never store or leak the returned TorrentHandle outside engineLock! */
    private fun findHandleUnsafe(infoHash: String): TorrentHandle? {
        val hash = infoHash.lowercase()
        val mgr = session ?: return null
        if (hash.length != 40) return null
        return runCatching {
            mgr.find(Sha1Hash.parseHex(hash))?.takeIf { it.isValid }
        }.getOrNull()
    }

    /** Caller MUST hold engineLock. Copies all primitive fields out so no SWIG object escapes. */
    private fun extractStatusUnsafe(handle: TorrentHandle): HandleStatusSnapshot? = runCatching {
        if (!handle.isValid) return@runCatching null
        val st = handle.status() ?: return@runCatching null
        HandleStatusSnapshot(
            name = st.name().orEmpty(),
            totalWanted = st.totalWanted(),
            totalWantedDone = st.totalWantedDone(),
            totalDone = st.totalDone(),
            totalPayloadDownload = st.totalPayloadDownload(),
            totalPayloadUpload = st.totalPayloadUpload(),
            downloadRate = st.downloadRate().toLong(),
            uploadRate = st.uploadRate().toLong(),
            numPeers = st.numPeers(),
            numSeeds = st.numSeeds(),
            progress = st.progress(),
            isFinished = st.isFinished,
            hasMetadata = st.hasMetadata(),
            ltState = st.state() ?: org.libtorrent4j.TorrentStatus.State.UNKNOWN
        )
    }.getOrNull()

    private fun snapshotStatus(infoHash: String): HandleStatusSnapshot? = synchronized(engineLock) {
        findHandleUnsafe(infoHash)?.let { extractStatusUnsafe(it) }
    }

    private fun findHandle(t: TorrentEntity): TorrentHandle? = synchronized(engineLock) {
        findHandleUnsafe(t.infoHash)
    }

    private fun computeSandboxBytes(): Long {
        val now = System.currentTimeMillis()
        val nearCap = lastCapBytes > 0L && cachedSandboxBytes >= lastResumeThresholdBytes
        val effectiveTtl = if (nearCap) minOf(profile.sandboxScanTtlMs, 3_000L) else profile.sandboxScanTtlMs
        if (now - lastSandboxScanMs < effectiveTtl && lastSandboxScanMs > 0L) return cachedSandboxBytes
        if (!sandboxDir.exists()) {
            cachedSandboxBytes = 0L
            lastSandboxScanMs = now
            return 0L
        }
        val bytes = runCatching {
            sandboxDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }.getOrDefault(cachedSandboxBytes)
        cachedSandboxBytes = bytes
        lastSandboxScanMs = now
        return bytes
    }

    private fun readBytesCapped(input: java.io.InputStream, maxBytes: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            total += read
            if (total > maxBytes) {
                throw IllegalStateException(".torrent file is too large (over 16 MB).")
            }
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    private fun updateWakeLock(enable: Boolean) = updatePowerAndWifiLocks(enableWakeLock = enable, enableWifiLock = enable)

    @Suppress("DEPRECATION")
    private fun updatePowerAndWifiLocks(enableWakeLock: Boolean, enableWifiLock: Boolean) {
        val now = System.currentTimeMillis()
        if (enableWakeLock) {
            if (wakeLock == null || (now - lastWakeLockRenewMs >= 30 * 60 * 1000L)) {
                runCatching {
                    val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return@runCatching
                    val lock = wakeLock ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GaliiAirDriw::TorrentCloudLock").apply {
                        setReferenceCounted(false)
                    }
                    // Renew for 60 minutes so multi-hour transfers & PC remote server stay responsive
                    lock.acquire(60 * 60 * 1000L)
                    wakeLock = lock
                    lastWakeLockRenewMs = now
                }
            }
        } else {
            runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
            wakeLock = null
            lastWakeLockRenewMs = 0L
        }
        if (enableWifiLock) {
            if (wifiLock == null) {
                runCatching {
                    val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return@runCatching
                    wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "GaliiAirDriw::TorrentWifiLock").apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                }
            }
        } else {
            runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
            wifiLock = null
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                val nm = getSystemService(NotificationManager::class.java) ?: return
                val channel = NotificationChannel(CHANNEL_ID, "Water Drive Live Torrent Engine", NotificationManager.IMPORTANCE_LOW)
                nm.createNotificationChannel(channel)
            }
        }
    }

    private fun buildNotification(title: String, text: String): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_torrent)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun startForegroundCompat(title: String, text: String) {
        val notif = buildNotification(title, text)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            DataSyncQuotaTracker.onSessionStarted(DataSyncComponent.TORRENT_ENGINE)
        }.onFailure { err ->
            val reason = "${err::class.java.simpleName}: ${err.message.orEmpty()}"
            DataSyncQuotaTracker.onForegroundStartRejected(DataSyncComponent.TORRENT_ENGINE, reason)
            AppEventLogger.warn(
                EventCategory.TORRENT,
                "Foreground promotion rejected/deferred by OS: $reason"
            )
            if (BootRecoveryPolicy.isForegroundServiceRestrictionError(err)) {
                isServiceRunning = false
                BootRecoveryPolicy.persistTimeoutMarkerSync(
                    applicationContext,
                    "Android prevented background foreground-service start — open app to resume transfers."
                )
                BootRecoveryPolicy.postTapToResumeNotification(
                    context = applicationContext,
                    title = "Water Drive Live — Tap to resume",
                    body = "Android prevented starting transfers from the background. Open the app to resume."
                )
                stopSelf()
            }
        }
    }

    private fun updateNotification(title: String, text: String) {
        if (title == lastNotifTitle && text == lastNotifText) return
        lastNotifTitle = title
        lastNotifText = text
        runCatching { getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, buildNotification(title, text)) }
    }

    private fun formatRate(bps: Long): String = when {
        bps >= 1024 * 1024 -> String.format("%.1f MB/s", bps / (1024f * 1024f))
        bps >= 1024 -> String.format("%.0f KB/s", bps / 1024f)
        else -> "$bps B/s"
    }

    private fun pauseTorrentsForUploadPriority(reason: String) {
        if (uploadingKeys.isEmpty()) return
        val pausedNow = mutableListOf<String>()
        synchronized(engineLock) {
            val mgr = session ?: return
            runCatching {
                val handles = mgr.swig()?.get_torrents()
                if (handles != null) {
                    for (i in 0 until handles.size) {
                        runCatching {
                            val h = TorrentHandle(handles.get(i))
                            if (!h.isValid) return@runCatching
                            val st = h.status()
                            val alreadyPaused = st.flags().and_(TorrentFlags.PAUSED).non_zero()
                            if (!st.isFinished && !alreadyPaused) {
                                val hash = h.infoHash().toHex().lowercase()
                                val wasAutoManaged = st.flags().and_(TorrentFlags.AUTO_MANAGED).non_zero()
                                if (wasAutoManaged) {
                                    torrentsAutoManagedBeforePause.add(hash)
                                }
                                h.unsetFlags(TorrentFlags.AUTO_MANAGED)
                                h.pause()
                                torrentsPausedForUploadRam.add(hash)
                                pausedNow.add(hash)
                            }
                        }
                    }
                }
                val sp = SettingsPack().setInteger(settings_pack.int_types.connections_limit.swigValue(), 0)
                mgr.applySettings(sp)
            }
        }
        pausedTorrentsForUploadRam = true
        ramGuardApplied = true
        _speedHistory.value = _speedHistory.value.takeLast(4)
        srtfScheduler.trimIdleStates()
        _trackersByTorrent.value = emptyMap()
        if (pausedNow.isNotEmpty()) {
            AppEventLogger.logMemoryThrottled(
                EventLevel.WARN,
                "$reason — paused ${pausedNow.size} active torrent(s) to give cloud upload priority RAM"
            )
        }
        updateNotification("Priority Cloud Upload", "Paused torrent peers for RAM while uploading")
    }

    private fun resumeTorrentsAfterUploadIfNeeded() {
        if (!pausedTorrentsForUploadRam || uploadingKeys.isNotEmpty()) return
        val toResume = torrentsPausedForUploadRam.toList()
        val restoreAuto = torrentsAutoManagedBeforePause.toSet()
        torrentsPausedForUploadRam.clear()
        torrentsAutoManagedBeforePause.clear()
        pausedTorrentsForUploadRam = false
        synchronized(engineLock) {
            val mgr = session
            if (mgr != null) {
                if (!pausedForLowDisk && !pausedForCap) {
                    for (hash in toResume) {
                        findHandleUnsafe(hash)?.let { h ->
                            runCatching {
                                if (hash in restoreAuto) {
                                    h.setFlags(TorrentFlags.AUTO_MANAGED)
                                }
                                h.resume()
                            }
                        }
                    }
                }
                runCatching {
                    val targetLimit = memoryController.currentLimit
                    lastAppliedConnLimit = targetLimit
                    val sp = SettingsPack().setInteger(settings_pack.int_types.connections_limit.swigValue(), targetLimit)
                    mgr.applySettings(sp)
                }
            }
        }
        if (toResume.isNotEmpty()) {
            AppEventLogger.info(EventCategory.MEMORY, "Cloud upload finished — resumed ${toResume.size} torrent(s) paused for RAM")
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level == TRIM_MEMORY_UI_HIDDEN) {
            // Normal background transition when user leaves the app — do not log as an error
            return
        }
        when (level) {
            TRIM_MEMORY_RUNNING_CRITICAL, TRIM_MEMORY_COMPLETE -> {
                // Shed disposable caches & idle sockets cleanly — NEVER pause or restart healthy
                // downloading torrents or discard active upload checkpoints on trim callbacks.
                _speedHistory.value = _speedHistory.value.takeLast(4)
                srtfScheduler.trimIdleStates()
                _trackersByTorrent.value = emptyMap()
                TeraBoxCloudProvider.clearDisposableCaches()
                TeraBoxCloudProvider.evictIdleConnections()
                UploadScheduler.onMemoryTrim(level)
                if (session != null) {
                    val decision = memoryController.onTrim(isCritical = true)
                    ramGuardApplied = memoryController.isReduced
                    if (decision.changed) {
                        applyConnectionsLimit(decision.newLimit)
                    }
                }
                if (session != null && !hasActiveBuiltInTorrents && activeWorkerUploadKeys.isEmpty()) {
                    // Release idle native libtorrent4j asynchronously — never block Main thread
                    scope.launch {
                        shutdownEngineSession("Critical memory trim (level=$level) — stopped idle libtorrent4j")
                    }
                }
                AppEventLogger.logMemoryThrottled(EventLevel.ERROR, "Engine critical memory trim (level=$level) — caches cleared, active downloads kept running (peers=${memoryController.currentLimit})")
            }
            TRIM_MEMORY_RUNNING_LOW, TRIM_MEMORY_MODERATE -> {
                _speedHistory.value = _speedHistory.value.takeLast(6)
                srtfScheduler.trimIdleStates()
                TeraBoxCloudProvider.clearDisposableCaches()
                TeraBoxCloudProvider.evictIdleConnections()
                UploadScheduler.onMemoryTrim(level)
                if (session != null && level >= TRIM_MEMORY_RUNNING_LOW) {
                    val decision = memoryController.onTrim(isCritical = false)
                    ramGuardApplied = memoryController.isReduced
                    if (decision.changed) {
                        applyConnectionsLimit(decision.newLimit)
                    }
                }
                AppEventLogger.logMemoryThrottled(EventLevel.WARN, "Engine low memory trim (level=$level, peers=${memoryController.currentLimit})")
            }
            TRIM_MEMORY_BACKGROUND -> {
                _trackersByTorrent.value = emptyMap()
                TeraBoxCloudProvider.clearDisposableCaches()
                TeraBoxCloudProvider.evictIdleConnections()
            }
        }
    }

    // Android 15/16+ (targetSdk 35+) requires dataSync FGS to stop cleanly within a few seconds
    // when onTimeout() fires to prevent fatal RemoteServiceException.
    // This handler MUST stay minimal and non-blocking: NO Thread.sleep loops, NO Room queries,
    // NO blocking network calls, and NEVER cancels unrelated WorkManager cloud uploads.
    // Essential timeout recovery state is committed synchronously via SharedPreferences BEFORE
    // stopSelf() so immediate process kill cannot drop it; appScope is strictly best-effort.
    override fun onTimeout(startId: Int, fgsType: Int) {
        timedOutByOs = true
        isServiceRunning = false
        val msg = BootRecoveryPolicy.DATA_SYNC_TIMEOUT_PAUSE_MESSAGE
        val nowMs = System.currentTimeMillis()
        val quotaSnap = DataSyncQuotaTracker.onTimeoutReceived(nowMs)
        updatePowerAndWifiLocks(enableWakeLock = false, enableWifiLock = false)
        BootRecoveryPolicy.persistTimeoutMarkerSync(applicationContext, msg, nowMs)
        BlackBoxLogger.logStructured(
            eventName = com.example.diagnostics.DiagnosticEventNames.TORRENT_TIMEOUT_MARKER_PERSISTED,
            severity = com.example.diagnostics.DiagnosticSeverity.WARN,
            category = com.example.diagnostics.BlackBoxCategory.SYSTEM,
            component = "TORRENT_SERVICE",
            message = "Authoritative OS onTimeout received (fgsType=$fgsType); timeout marker persisted synchronously",
            operation = "on_timeout",
            outcome = com.example.diagnostics.DiagnosticOutcome.PAUSED,
            reasonCode = "os_datasync_timeout",
            meta = mapOf("fgs_type" to fgsType, "used_shared_ms" to quotaSnap.usedSharedMs)
        )
        // Post honest actionable notification immediately via lightweight system IPC
        BootRecoveryPolicy.postTapToResumeNotification(
            context = applicationContext,
            title = "Water Drive Live — Downloads paused",
            body = msg
        )
        // Best-effort mirror to DataStore, remote server shutdown, and event log on appScope
        if (::app.isInitialized) {
            val remoteRef = if (::remoteServer.isInitialized) remoteServer else null
            val usedText = DataSyncQuotaTracker.formatDurationCompact(quotaSnap.usedSharedMs)
            app.appScope.launch {
                runCatching { remoteRef?.stop() }
                runCatching {
                    app.preferencesRepository.setBootRecoveryState(msg, needsUserTap = true)
                }
                AppEventLogger.warn(
                    EventCategory.TORRENT,
                    "Authoritative OS onTimeout (type=$fgsType, estSharedDataSyncUsed=$usedText) — stopped cleanly; .fastresume preserved; WorkManager cloud uploads unaffected"
                )
            }
        }
        stopSelf(startId)
    }

    override fun onDestroy() {
        isServiceRunning = false
        DataSyncQuotaTracker.onSessionStopped(DataSyncComponent.TORRENT_ENGINE)
        AppEventLogger.info(EventCategory.TORRENT, "Engine service destroyed (timedOutByOs=$timedOutByOs)")
        if (::remoteServer.isInitialized) runCatching { remoteServer.stop() }
        watchdogJob?.cancel()
        if (!timedOutByOs) {
            val reqCount = requestSaveResumeDataForAll()
            if (reqCount > 0) {
                val deadline = System.currentTimeMillis() + 500L
                while (pendingResumeSaves.get() > 0 && System.currentTimeMillis() < deadline) {
                    runCatching { Thread.sleep(25L) }
                }
            }
        }
        synchronized(engineLock) {
            runCatching { session?.stop() }
            session = null
            activeSessionRef = null
        }
        updatePowerAndWifiLocks(enableWakeLock = false, enableWifiLock = false)
        scope.cancel()
        super.onDestroy()
    }

    data class SpeedSample(val dlBps: Long, val ulBps: Long)

    data class ConveyorStatus(
        val activeDownloadName: String = "",
        val activeDownloadSpeedBps: Long = 0L,
        val activeDownloadEtaSeconds: Long = -1L,
        val activeUploadName: String = "",
        val activeUploadSpeedBps: Long = 0L,
        val activeUploadProgress: Float = 0f,
        val activeUploadResumed: Boolean = false,
        val sandboxUsedBytes: Long = 0L,
        val sandboxCapBytes: Long = 6656L * 1024L * 1024L,
        val modeLabel: String = "4× PARALLEL",
        val ramGuardActive: Boolean = false,
        val uplinkGuardActive: Boolean = false,
        val quarantinedCount: Int = 0
    )

    companion object {
        const val CHANNEL_ID = "airmount_torrent_cloud"
        const val NOTIF_ID = 4401
        private const val MAX_TORRENT_FILE_BYTES = 25L * 1024L * 1024L
        private const val FAST_RESUME_INTERVAL_MS = 30_000L
        private const val URGENT_FAST_RESUME_INTERVAL_MS = 10_000L
        private const val MAX_UPLOAD_STRIKES = 3
        private const val IDLE_ENGINE_SHUTDOWN_MS = 30_000L
        private const val UI_STATUS_THROTTLE_MS = 2_000L
        private const val WATCHDOG_POLL_INTERVAL_MS = 5_000L
        private const val STALL_THRESHOLD_MS = 150_000L
        private const val MIN_PROGRESS_DELTA_BYTES = 1024L
        private const val MAX_CONSECUTIVE_STALL_RESTARTS = 3
        private const val STALL_BADGE_DWELL_MS = 30_000L

        const val LARGE_TORRENT_THRESHOLD_BYTES = 5L * 1024L * 1024L * 1024L     // 5 GB
        const val LARGE_TORRENT_MAX_BUFFER_BYTES = 2L * 1024L * 1024L * 1024L    // 2 GB
        const val LARGE_TORRENT_RESUME_BUFFER_BYTES = 1600L * 1024L * 1024L      // ~1.6 GB
        const val STATUS_WAITING_FOR_UPLOAD_BUFFER = "Waiting for Upload Buffer to Free Space"

        data class BufferThresholds(
            val capBytes: Long,
            val pauseThreshold: Long,
            val resumeThreshold: Long,
            val isLargeTorrentCapActive: Boolean
        )

        fun computeEffectiveBufferThresholds(
            hasLargeCloudTorrent: Boolean,
            userCapBytes: Long,
            freeDiskBytes: Long,
            sandboxBytes: Long,
            minFreeReserveBytes: Long,
            manualOverrideLargeCap: Boolean = false
        ): BufferThresholds {
            val dynamicCapBytes = if (freeDiskBytes == Long.MAX_VALUE) userCapBytes
            else (freeDiskBytes + sandboxBytes - minFreeReserveBytes).coerceAtLeast(1024L * 1024L * 1024L)
            val baseCap = minOf(userCapBytes, dynamicCapBytes)
            val enforceDefaultLargeCap = hasLargeCloudTorrent && !manualOverrideLargeCap
            return if (enforceDefaultLargeCap && baseCap > LARGE_TORRENT_MAX_BUFFER_BYTES) {
                BufferThresholds(
                    capBytes = LARGE_TORRENT_MAX_BUFFER_BYTES,
                    pauseThreshold = LARGE_TORRENT_MAX_BUFFER_BYTES,
                    resumeThreshold = LARGE_TORRENT_RESUME_BUFFER_BYTES,
                    isLargeTorrentCapActive = true
                )
            } else {
                val effectiveCap = if (enforceDefaultLargeCap) minOf(baseCap, LARGE_TORRENT_MAX_BUFFER_BYTES) else baseCap
                BufferThresholds(
                    capBytes = effectiveCap,
                    pauseThreshold = if (hasLargeCloudTorrent) effectiveCap else (effectiveCap * 0.92).toLong(),
                    resumeThreshold = if (enforceDefaultLargeCap) {
                        minOf(LARGE_TORRENT_RESUME_BUFFER_BYTES, (effectiveCap * 0.80).toLong())
                    } else {
                        (effectiveCap * 0.80).toLong()
                    },
                    isLargeTorrentCapActive = hasLargeCloudTorrent
                )
            }
        }

        fun shouldPauseForUploadBuffer(
            sandboxBytes: Long,
            pauseThreshold: Long,
            isLargeTorrentCapActive: Boolean,
            hasCompletedPendingUploadOrCleanup: Boolean
        ): Boolean {
            if (sandboxBytes < pauseThreshold) return false
            return if (isLargeTorrentCapActive) hasCompletedPendingUploadOrCleanup else true
        }
        const val ACTION_ADD_MAGNET = "com.example.torrent.ADD_MAGNET"
        const val ACTION_PAUSE = "com.example.torrent.PAUSE"
        const val ACTION_RESUME = "com.example.torrent.RESUME"
        const val ACTION_PAUSE_ALL = "com.example.torrent.PAUSE_ALL"
        const val ACTION_RESUME_ALL = "com.example.torrent.RESUME_ALL"
        const val ACTION_RECHECK = "com.example.torrent.RECHECK"
        const val ACTION_TOGGLE_SEQ = "com.example.torrent.TOGGLE_SEQ"
        const val ACTION_TOGGLE_FASTEST_FIRST = "com.example.torrent.TOGGLE_FASTEST_FIRST"
        const val ACTION_ADD_TRACKER = "com.example.torrent.ADD_TRACKER"
        const val ACTION_BOOST_TRACKERS = "com.example.torrent.BOOST_TRACKERS"
        const val ACTION_APPLY_LIMITS = "com.example.torrent.APPLY_LIMITS"
        const val ACTION_APPLY_STORAGE_POLICY = "com.example.torrent.APPLY_STORAGE_POLICY"
        const val ACTION_APPLY_NETWORK_SETTINGS = "com.example.torrent.APPLY_NETWORK_SETTINGS"
        const val ACTION_RELOAD_IP_FILTER = "com.example.torrent.RELOAD_IP_FILTER"
        const val ACTION_FORCE_START = "com.example.torrent.FORCE_START"
        const val ACTION_FORCE_REANNOUNCE = "com.example.torrent.FORCE_REANNOUNCE"
        const val ACTION_SET_LOCATION = "com.example.torrent.SET_LOCATION"
        const val ACTION_RENAME_TORRENT = "com.example.torrent.RENAME_TORRENT"
        const val ACTION_REPLACE_TRACKERS = "com.example.torrent.REPLACE_TRACKERS"
        const val ACTION_TOGGLE_FIRST_LAST_PIECES = "com.example.torrent.TOGGLE_FIRST_LAST_PIECES"
        const val ACTION_SET_TORRENT_OPTIONS = "com.example.torrent.SET_TORRENT_OPTIONS"
        const val ACTION_UPDATE_CATEGORY_TAGS = "com.example.torrent.UPDATE_CATEGORY_TAGS"
        const val ACTION_REMOVE = "com.example.torrent.REMOVE"
        const val ACTION_APPLY_PRIORITIES = "com.example.torrent.APPLY_PRIORITIES"
        const val ACTION_CLEAR_SANDBOX_TEMP = "com.example.torrent.CLEAR_SANDBOX_TEMP"
        const val ACTION_RETRY_QUARANTINED = "com.example.torrent.RETRY_QUARANTINED"
        const val ACTION_RETRY_TORRENT_UPLOADS = "com.example.torrent.RETRY_TORRENT_UPLOADS"
        const val ACTION_REMOTE_START = "com.example.torrent.REMOTE_START"
        const val ACTION_REMOTE_STOP = "com.example.torrent.REMOTE_STOP"
        const val ACTION_REMOTE_INVALIDATE_SESSIONS = "com.example.torrent.REMOTE_INVALIDATE_SESSIONS"
        const val ACTION_BOOT_RESUME = "com.example.torrent.BOOT_RESUME"
        const val ACTION_SWITCH_PROFILE = "com.example.torrent.SWITCH_PROFILE"
        const val ACTION_PAUSE_LOW_REAL_STORAGE = "com.example.torrent.PAUSE_LOW_REAL_STORAGE"
        const val ACTION_RESUME_LOW_REAL_STORAGE = "com.example.torrent.RESUME_LOW_REAL_STORAGE"
        const val ACTION_STOP_SERVICE = "com.example.torrent.STOP"

        private val PLACEHOLDER_TORRENT_NAME_REGEX = Regex("^(?:Torrent|Magnet)\\s+[0-9a-fA-F]{6,}$", RegexOption.IGNORE_CASE)

        internal fun isPlaceholderTorrentName(name: String): Boolean {
            val trimmed = name.trim()
            return trimmed.isBlank() ||
                PLACEHOLDER_TORRENT_NAME_REGEX.matches(trimmed) ||
                trimmed.equals("Metadata pending", ignoreCase = true)
        }

        /**
         * Resolves the best display title once magnet metadata arrives.
         * Always replaces placeholder names (e.g., `Torrent b262b203`) with `metadataName`
         * or the top-level folder / filename from `filePaths`, and never regresses a real title.
         */
        internal fun resolveBestTorrentTitle(
            currentName: String,
            metadataName: String,
            filePaths: List<String> = emptyList()
        ): String {
            val metaClean = metadataName.trim()
            if (!isPlaceholderTorrentName(metaClean)) return metaClean
            val derived = filePaths.firstOrNull { it.isNotBlank() }?.let { first ->
                val norm = first.replace('\\', '/').trim('/')
                val top = norm.substringBefore('/')
                top.trim()
            }.orEmpty()
            if (!isPlaceholderTorrentName(derived)) return derived
            return if (currentName.isNotBlank()) currentName else metaClean
        }

        internal val sessionLock = Any()
        @Volatile
        var isServiceRunning: Boolean = false
        @Volatile
        var isUiInForeground: Boolean = false
        @Volatile
        private var activeSessionRef: SessionManager? = null

        fun isHandleActive(infoHash: String): Boolean = synchronized(sessionLock) {
            val mgr = activeSessionRef ?: return false
            val clean = infoHash.trim().lowercase()
            if (clean.length != 40) return false
            runCatching { mgr.find(Sha1Hash.parseHex(clean))?.isValid == true }.getOrDefault(false)
        }

        /**
         * Attempts to start TorrentCloudService for recovery and honestly reports whether
         * Android allowed the foreground-service launch. Never bypasses OS restrictions.
         */
        fun startForRecovery(context: Context): Boolean {
            val intent = Intent(context, TorrentCloudService::class.java).apply {
                action = ACTION_BOOT_RESUME
            }
            return runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
                else context.startService(intent)
                true
            }.onFailure { err ->
                val reason = "${err::class.java.simpleName}: ${err.message.orEmpty()}"
                if (BootRecoveryPolicy.isForegroundServiceRestrictionError(err)) {
                    DataSyncQuotaTracker.onForegroundStartRejected(DataSyncComponent.TORRENT_ENGINE, reason)
                }
                AppEventLogger.warn(
                    EventCategory.TORRENT,
                    "Recovery FGS start restricted by OS: $reason"
                )
            }.getOrDefault(false)
        }

        const val EXTRA_TORRENT_ID = "torrent_id"
        const val EXTRA_FILE_INDEX = "file_index"
        const val EXTRA_DELETE_TEMP = "delete_temp"
        const val EXTRA_BOOL = "extra_bool"
        const val EXTRA_TRACKER_URL = "extra_tracker_url"
        const val EXTRA_PROFILE = "extra_profile"
        const val EXTRA_TEXT_1 = "extra_text_1"
        const val EXTRA_TEXT_2 = "extra_text_2"
        const val EXTRA_INT_1 = "extra_int_1"
        const val EXTRA_INT_2 = "extra_int_2"
        const val EXTRA_FLOAT_1 = "extra_float_1"

        private val _activeEngineProfile = MutableStateFlow(TorrentEngineProfile.SEQUENTIAL)
        val activeEngineProfile: StateFlow<TorrentEngineProfile> = _activeEngineProfile.asStateFlow()

        private val _profileSwitchState = MutableStateFlow<ProfileSwitchState>(ProfileSwitchState.Idle)
        val profileSwitchState: StateFlow<ProfileSwitchState> = _profileSwitchState.asStateFlow()

        fun seedInitialProfile(profile: TorrentEngineProfile) {
            if (_profileSwitchState.value is ProfileSwitchState.Idle) {
                _activeEngineProfile.value = profile
                _profileSwitchState.value = ProfileSwitchState.Active(profile)
            }
        }

        private val _speedHistory = MutableStateFlow<List<SpeedSample>>(emptyList())
        val speedHistory: StateFlow<List<SpeedSample>> = _speedHistory.asStateFlow()

        private val _sandboxUsedBytes = MutableStateFlow(0L)
        val sandboxUsedBytes: StateFlow<Long> = _sandboxUsedBytes.asStateFlow()

        private val _sandboxStorageSnapshot = MutableStateFlow(SandboxStorageSnapshot())
        val sandboxStorageSnapshot: StateFlow<SandboxStorageSnapshot> = _sandboxStorageSnapshot.asStateFlow()

        private val _serviceStatus = MutableStateFlow("Idle")
        val serviceStatus: StateFlow<String> = _serviceStatus.asStateFlow()

        private val _conveyorStatus = MutableStateFlow(ConveyorStatus())
        val conveyorStatus: StateFlow<ConveyorStatus> = _conveyorStatus.asStateFlow()

        @Volatile
        private var lastConveyorEmitMs = 0L

        private fun emitConveyorStatus(force: Boolean = false, transform: (ConveyorStatus) -> ConveyorStatus) {
            val current = _conveyorStatus.value
            val next = transform(current)
            if (next == current) return
            val now = System.currentTimeMillis()
            if (!force && (now - lastConveyorEmitMs) < UI_STATUS_THROTTLE_MS) return
            lastConveyorEmitMs = now
            _conveyorStatus.value = next
        }

        private val _trackersByTorrent = MutableStateFlow<Map<String, List<TorrentTrackerInfo>>>(emptyMap())
        val trackersByTorrent: StateFlow<Map<String, List<TorrentTrackerInfo>>> = _trackersByTorrent.asStateFlow()

        private val _remoteServerRunning = MutableStateFlow(false)
        val remoteServerRunning: StateFlow<Boolean> = _remoteServerRunning.asStateFlow()

        private val _remoteServerPort = MutableStateFlow(8080)
        val remoteServerPort: StateFlow<Int> = _remoteServerPort.asStateFlow()

        private val _remoteServerUrls = MutableStateFlow<List<String>>(emptyList())
        val remoteServerUrls: StateFlow<List<String>> = _remoteServerUrls.asStateFlow()

        private val _remoteServerError = MutableStateFlow("")
        val remoteServerError: StateFlow<String> = _remoteServerError.asStateFlow()

        private val _stalledTorrentIds = MutableStateFlow<Set<String>>(emptySet())
        val stalledTorrentIds: StateFlow<Set<String>> = _stalledTorrentIds.asStateFlow()

        private val _stalledTransferIds = MutableStateFlow<Set<String>>(emptySet())
        val stalledTransferIds: StateFlow<Set<String>> = _stalledTransferIds.asStateFlow()

        private val _altLimitsActive = MutableStateFlow(false)
        val altLimitsActive: StateFlow<Boolean> = _altLimitsActive.asStateFlow()

        fun exportTorrentBytes(infoHash: String): ByteArray? = synchronized(sessionLock) {
            val mgr = activeSessionRef ?: return null
            val cleanHash = infoHash.trim().lowercase()
            if (cleanHash.length != 40) return null
            return runCatching {
                val h = mgr.find(Sha1Hash.parseHex(cleanHash))?.takeIf { it.isValid } ?: return null
                val ti = h.torrentFile() ?: return null
                val atp = org.libtorrent4j.swig.add_torrent_params()
                atp.set_ti(ti.swig())
                val trackers = org.libtorrent4j.swig.string_vector()
                h.trackers().forEach { trackers.add(it.url()) }
                atp.setTrackers(trackers)
                org.libtorrent4j.Vectors.byte_vector2bytes(org.libtorrent4j.swig.libtorrent.write_torrent_file_buf_ex(atp))
            }.getOrNull()
        }

        fun getLiveMagnetUri(infoHash: String): String? = synchronized(sessionLock) {
            val mgr = activeSessionRef ?: return null
            val cleanHash = infoHash.trim().lowercase()
            if (cleanHash.length != 40) return null
            return runCatching {
                mgr.find(Sha1Hash.parseHex(cleanHash))?.takeIf { it.isValid }?.makeMagnetUri()
            }.getOrNull()
        }

        fun extractInfoHash(magnetOrHash: String): String {
            return when (val check = TorrentIdentityHelper.inspectMagnetOrHash(magnetOrHash)) {
                is TorrentIdentityHelper.MagnetCheckResult.Supported -> check.v1InfoHash
                is TorrentIdentityHelper.MagnetCheckResult.UnsupportedV2Only -> ""
                TorrentIdentityHelper.MagnetCheckResult.Invalid -> ""
            }
        }

        const val ACTION_WORKER_VERIFIED = "com.example.torrent.WORKER_VERIFIED"

        private val activeWorkerUploadKeys = ConcurrentHashMap.newKeySet<String>()

        fun markWorkerUploadStarted(fileRowId: String, infoHash: String, fileIndex: Int, fileName: String, transferId: String) {
            activeWorkerUploadKeys.add(fileRowId)
            emitConveyorStatus(force = true) {
                it.copy(
                    activeUploadName = fileName,
                    activeUploadSpeedBps = 0L,
                    activeUploadProgress = 0f,
                    activeUploadResumed = false
                )
            }
        }

        fun reportWorkerUploadProgress(
            fileRowId: String,
            fileName: String,
            done: Long,
            total: Long,
            speedBps: Long,
            resumed: Boolean
        ) {
            val pct = if (total > 0L) (done.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
            emitConveyorStatus {
                it.copy(
                    activeUploadName = fileName,
                    activeUploadSpeedBps = if (speedBps > 0L) speedBps else it.activeUploadSpeedBps,
                    activeUploadProgress = pct,
                    activeUploadResumed = resumed
                )
            }
        }

        fun markWorkerUploadFinished(fileRowId: String, infoHash: String, fileIndex: Int) {
            activeWorkerUploadKeys.remove(fileRowId)
            if (activeWorkerUploadKeys.isEmpty()) {
                emitConveyorStatus(force = true) {
                    it.copy(
                        activeUploadName = "",
                        activeUploadSpeedBps = 0L,
                        activeUploadProgress = 0f,
                        activeUploadResumed = false
                    )
                }
            }
        }

        /**
         * Full piece-interval overlap check used by [TorrentFileUploadWorker] before deleting
         * any local file. Returns false if deleting [fileIndex] would invalidate any piece shared
         * with an incomplete sibling file on resume/recheck/restart.
         */
        fun canSafelyDeleteLocalFile(infoHash: String, fileIndex: Int, unfinishedIndices: Set<Int>): Boolean {
            if (unfinishedIndices.isEmpty()) return true
            val cleanHash = infoHash.trim().lowercase()
            if (cleanHash.length != 40) return false // Fail-safe: cannot prove no piece overlap
            return synchronized(sessionLock) {
                val mgr = activeSessionRef ?: return@synchronized false // Fail-safe: engine offline, cannot verify overlap
                runCatching {
                    val h = mgr.find(Sha1Hash.parseHex(cleanHash))?.takeIf { it.isValid } ?: return@runCatching false
                    val ti = h.torrentFile() ?: return@runCatching false
                    val fs = ti.files()
                    val fSize = fs.fileSize(fileIndex)
                    if (fSize <= 0L) return@runCatching true
                    val firstPiece = fs.mapFile(fileIndex, 0L, 1).piece()
                    val lastPiece = fs.mapFile(fileIndex, (fSize - 1L).coerceAtLeast(0L), 1).piece()
                    unfinishedIndices.none { other ->
                        val otherSize = fs.fileSize(other)
                        if (otherSize <= 0L) return@none false
                        val oFirst = fs.mapFile(other, 0L, 1).piece()
                        val oLast = fs.mapFile(other, (otherSize - 1L).coerceAtLeast(0L), 1).piece()
                        firstPiece <= oLast && oFirst <= lastPiece
                    }
                }.getOrDefault(false) // Fail-safe: retain local file on error rather than risking shared-piece loss
            }
        }

        fun setFilePriorityIgnore(infoHash: String, fileIndex: Int) {
            synchronized(sessionLock) {
                val mgr = activeSessionRef ?: return
                val cleanHash = infoHash.trim().lowercase()
                if (cleanHash.length != 40) return
                runCatching {
                    val h = mgr.find(Sha1Hash.parseHex(cleanHash))?.takeIf { it.isValid } ?: return
                    h.filePriority(fileIndex, Priority.IGNORE)
                    h.saveResumeData()
                }
            }
        }

        /**
         * Restores a stranded partial file's libtorrent priority to DEFAULT and resumes its handle.
         * Returns the previous priority name if changed, or null if the handle was unavailable.
         */
        fun restoreFilePriorityAndResume(infoHash: String, fileIndex: Int): String? {
            synchronized(sessionLock) {
                val mgr = activeSessionRef ?: return null
                val cleanHash = infoHash.trim().lowercase()
                if (cleanHash.length != 40) return null
                return runCatching {
                    val h = mgr.find(Sha1Hash.parseHex(cleanHash))?.takeIf { it.isValid } ?: return@runCatching null
                    val prev = runCatching { h.filePriority(fileIndex) }.getOrNull()
                    if (prev == null || prev == Priority.IGNORE) {
                        h.filePriority(fileIndex, Priority.DEFAULT)
                    }
                    h.setFlags(TorrentFlags.AUTO_MANAGED)
                    h.resume()
                    h.saveResumeData()
                    prev?.name ?: "UNKNOWN"
                }.getOrNull()
            }
        }

        /**
         * Lightweight snapshot of live libtorrent4j byte progress for the 1-second UI ticker.
         * Returns map of infoHash -> (dlSpeedBps, ulSpeedBps, perFileDownloadedBytesArray).
         */
        data class LiveTorrentProgress(
            val dlSpeedBps: Long,
            val ulSpeedBps: Long,
            val fileProgress: LongArray
        )

        fun snapshotLiveFileProgress(infoHashes: List<String>): Map<String, LiveTorrentProgress> = synchronized(sessionLock) {
            val mgr = activeSessionRef ?: return emptyMap()
            val out = LinkedHashMap<String, LiveTorrentProgress>(infoHashes.size)
            for (raw in infoHashes) {
                val clean = raw.trim().lowercase()
                if (clean.length != 40) continue
                runCatching {
                    val h = mgr.find(Sha1Hash.parseHex(clean))?.takeIf { it.isValid } ?: return@runCatching
                    val st = h.status() ?: return@runCatching
                    if (!st.hasMetadata()) return@runCatching
                    val fp = h.fileProgress() ?: LongArray(0)
                    out[clean] = LiveTorrentProgress(
                        dlSpeedBps = st.downloadRate().toLong(),
                        ulSpeedBps = st.uploadRate().toLong(),
                        fileProgress = fp
                    )
                }
            }
            return out
        }

        fun prepareHandleForLocalDelete(infoHash: String, fileIndex: Int) {
            synchronized(sessionLock) {
                val mgr = activeSessionRef ?: return
                val cleanHash = infoHash.lowercase()
                if (cleanHash.length != 40) return
                runCatching {
                    mgr.find(Sha1Hash.parseHex(cleanHash))?.takeIf { it.isValid }?.let { h ->
                        h.filePriority(fileIndex, Priority.IGNORE)
                        h.flushCache()
                        h.saveResumeData()
                    }
                }
            }
        }

        fun pruneEmptySubfoldersStatic(deletedFile: File, stopAtDir: File) {
            val stopCanonical = runCatching { stopAtDir.canonicalPath }.getOrNull() ?: return
            var parent = deletedFile.parentFile
            while (parent != null) {
                val parentCanonical = runCatching { parent.canonicalPath }.getOrNull() ?: break
                if (parentCanonical == stopCanonical || !parentCanonical.startsWith("$stopCanonical${File.separator}")) {
                    break
                }
                if (parent.isDirectory && parent.list().isNullOrEmpty()) {
                    val next = parent.parentFile
                    if (!runCatching { parent.delete() }.getOrDefault(false)) break
                    BlackBoxLogger.logFileOp("PRUNE_EMPTY_DIR", parent.absolutePath)
                    parent = next
                } else {
                    break
                }
            }
        }

        fun onWorkerUploadVerified(torrentId: String, infoHash: String, fileIndex: Int, deleted: Boolean) {
            synchronized(sessionLock) {
                val mgr = activeSessionRef
                if (mgr != null && infoHash.length == 40) {
                    runCatching {
                        mgr.find(Sha1Hash.parseHex(infoHash.lowercase()))?.takeIf { it.isValid }?.saveResumeData()
                    }
                }
            }
        }

        fun sendAction(
            context: Context,
            action: String,
            torrentId: String? = null,
            deleteTemp: Boolean = true,
            boolVal: Boolean = false,
            trackerUrl: String? = null,
            fileIndex: Int = -1,
            text1: String? = null,
            text2: String? = null,
            int1: Int = 0,
            int2: Int = 0,
            float1: Float = 0f
        ) {
            val intent = Intent(context, TorrentCloudService::class.java).apply {
                this.action = action
                if (torrentId != null) putExtra(EXTRA_TORRENT_ID, torrentId)
                if (fileIndex >= 0) putExtra(EXTRA_FILE_INDEX, fileIndex)
                putExtra(EXTRA_DELETE_TEMP, deleteTemp)
                putExtra(EXTRA_BOOL, boolVal)
                if (trackerUrl != null) putExtra(EXTRA_TRACKER_URL, trackerUrl)
                if (text1 != null) putExtra(EXTRA_TEXT_1, text1)
                if (text2 != null) putExtra(EXTRA_TEXT_2, text2)
                putExtra(EXTRA_INT_1, int1)
                putExtra(EXTRA_INT_2, int2)
                putExtra(EXTRA_FLOAT_1, float1)
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
                else context.startService(intent)
            }.onFailure { err ->
                val reason = "${err::class.java.simpleName}: ${err.message.orEmpty()}"
                AppEventLogger.warn(EventCategory.TORRENT, "startForegroundService failed for $action: $reason")
                if (BootRecoveryPolicy.isForegroundServiceRestrictionError(err)) {
                    DataSyncQuotaTracker.onForegroundStartRejected(DataSyncComponent.TORRENT_ENGINE, reason)
                    BootRecoveryPolicy.postTapToResumeNotification(
                        context = context,
                        title = "Water Drive Live — Tap to resume",
                        body = "Android prevented starting transfers from the background. Tap to open and resume."
                    )
                } else {
                    runCatching { context.startService(intent) }.onFailure { fallbackErr ->
                        AppEventLogger.error(EventCategory.TORRENT, "startService fallback failed for $action: ${fallbackErr::class.java.simpleName}: ${fallbackErr.message}")
                    }
                }
            }
        }
    }
}
