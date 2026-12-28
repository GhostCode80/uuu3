# Application Master Overview — AirDrive Lite

> **Extraction Scope:** Read-only architecture extraction from actual repository source code on disk. No source code was modified during this extraction. All status labels reflect current verified implementation (`IMPLEMENTED`, `PARTIALLY IMPLEMENTED`, `PROPOSED`, `UNVERIFIED`, `UNKNOWN`).

---

## 1. Identity & Build Configuration

| Property | Value | Source |
|---|---|---|
| **App Name (Launcher)** | AirDrive Lite | `app/src/main/res/values/strings.xml`, `metadata.json` |
| **Namespace** | `com.example` | `app/build.gradle.kts` |
| **Application ID** | `com.aistudio.airdrivelite.vqmrtk` | `app/build.gradle.kts` |
| **Platform** | Android (Kotlin + Jetpack Compose + Material 3) | `app/build.gradle.kts`, `gradle/libs.versions.toml` |
| **SDK Levels** | `minSdk = 24`, `compileSdk = 37`, `targetSdk = 37` | `app/build.gradle.kts` |
| **AGP / Kotlin** | AGP `9.1.1`, Kotlin `2.4.21` | `gradle/libs.versions.toml` |
| **Codebase Footprint** | 77 main Kotlin source files (~38,577 lines), 24 resource files, 11 unit/Robolectric test files, 1 instrumented test template | `app/src/` inventory |
| **Target Hardware Profile** | Tuned primarily for low-RAM quad-core Android 11 devices (comment notes TECNO Pouvoir 4 / Helio A22, ~2.78 GB RAM, ~29.8 GB eMMC) with `ULTRA_LIGHT`, `BALANCED`, and `STANDARD` tiers | `DeviceProfile.kt:16–18, 91–95` |

### Key Dependencies (`gradle/libs.versions.toml` & `app/build.gradle.kts`)
- **BitTorrent Engine:** `libtorrent4j` `2.1.0-38` (all 4 native ABIs bundled: `arm`, `arm64`, `x86`, `x86_64`).
- **Database:** Room `2.7.0` (`airmount_db`, schema version `10`, `exportSchema = false`).
- **Preferences:** Jetpack DataStore Preferences `1.1.7` (`airmount_prefs`).
- **Background Work:** WorkManager `work-runtime-ktx` `2.10.0`.
- **Networking:** OkHttp `4.10.0` (used by `TeraBoxCloudProvider`, `WebDavDriveClient`, `S3CloudProvider`, `HttpIndexDriveClient`).
- **UI:** Jetpack Compose + Material 3 + `collectAsStateWithLifecycle`.
- **Legacy Branding Artifacts:** Internal identifiers still carry `AirMount*` (`AirMountApp`, `AirMountDatabase`, `AirMountViewModel`, `AirMountDocumentsProvider`) and some log/summary headers carry `"UK UPLOADER 2"` (`DiagnosticsAnalyzer.kt:571`, `BlackBoxLogger.kt:185`, `ServiceWatchdogWorker.kt:52` `"uk_uploader_service_watchdog"`).

---

## 2. Purpose & High-Level Architecture

AirDrive Lite is a dual-purpose Android application combining:
1. **Virtual Drive Mounting & File Management:** Mounts local vault, Android SAF, WebDAV, S3, FTP, HTTP Index, TeraBox, bridge-based cloud drives, and pooled drives; exposes mounted drives to Android via `AirMountDocumentsProvider` (`IMPLEMENTED`).
2. **Dual-Profile BitTorrent-to-Cloud Pipeline:** Downloads torrents directly to device **or** streams large torrents (>5 GB) through a bounded local `torrent_sandbox` (default 2 GB cap for large cloud torrents; user-configurable up to 6,656 MB / 6.5 GB cap bounded by free disk) to TeraBox via chunked resumable uploads, independent `/api/list` verification, shared-piece-safe local deletion, and persistent Room ledger tracking (`IMPLEMENTED`).
3. **Embedded PC Remote Control:** Zero-dependency HTTP/1.1 dashboard server (`RemoteControlServer`) running inside `TorrentCloudService` with PBKDF2 PIN auth and LAN/Tailscale/ZeroTier URL discovery (`IMPLEMENTED`).
4. **Black-Box Diagnostics & Telemetry:** Ring-buffered event logs, speed logs, structured JSONL black-box logs (15 MB cap), system telemetry monitoring, and automated bottleneck analyzer (`IMPLEMENTED`).

> **Note on BiglyBT:** BiglyBT / Outbox functionality was completely removed prior to this extraction. No active BiglyBT engine/outbox tab exists in current source (`IMPLEMENTED`).

### Layered Subsystem Diagram

```mermaid
flowchart TB
    subgraph UI["UI Layer (Jetpack Compose + M3)"]
        MA[MainActivity]
        VM[AirMountViewModel]
        SCR[Dashboard / Drives / Explorer / Torrents / Details / Transfers / Settings / BlackBox]
    end

    subgraph SVC["Foreground Engine Layer"]
        TCS["TorrentCloudService (4,151 lines)<br/>libtorrent4j SessionManager + WakeLock/WifiLock"]
        SRTF[SrtfScheduler]
        TRAD[TraditionalScheduler]
        STALL[StallDetector]
        MEM[MemoryPressureController]
        RCS[RemoteControlServer]
    end

    subgraph WORK["WorkManager Pipeline"]
        TFUW[TorrentFileUploadWorker]
        US[UploadScheduler]
        RW[ReconcileWorker]
        SWW[ServiceWatchdogWorker]
        AUW[AutoUploadWorker]
    end

    subgraph DATA["Persistence Layer"]
        DB["AirMountDatabase (Room v10, 8 entities)"]
        DS["PreferencesRepository (DataStore)"]
        CV[CredentialVault]
        FS["torrent_sandbox + .fastresume + .logs"]
    end

    subgraph CLOUD["Storage / Cloud Providers"]
        TB[TeraBoxCloudProvider]
        TBCH[TeraBoxCookieHelper]
        OTHER["Local / SAF / WebDAV / S3 / FTP / HTTP / Bridge / Pooled"]
        DP[AirMountDocumentsProvider]
    end

    MA --> VM
    SCR --> VM
    VM --> DB
    VM --> DS
    VM -->|Intents / StateFlow| TCS
    VM --> RW
    TCS --> SRTF
    TCS --> TRAD
    TCS --> STALL
    TCS --> MEM
    TCS --> RCS
    TCS --> DB
    TCS --> FS
    TCS -->|onFileReadyForUpload| US
    US --> TFUW
    TFUW --> TB
    TFUW --> DB
    TFUW -->|static helpers| TCS
    RW --> TB
    RW --> DB
    RW --> US
    SWW -->|ACTION_BOOT_RESUME| TCS
    AUW --> OTHER
    TB --> TBCH
    DP --> DB
    DP --> OTHER
```

---

## 3. Application Startup Sequence (`IMPLEMENTED`)

1. **`AirMountApp.onCreate()`** (`AirMountApp.kt`): Initializes `AppEventLogger`, `DownloadSpeedLogger`, `BlackBoxLogger`, imports `last_crash.txt` if present, records previous exit reason (`ApplicationExitInfo` on API 30+), registers uncaught exception handler writing synchronously to both `AppEventLogger` and `BlackBoxLogger`, configures `TeraBoxCloudProvider.tempCacheDir`, starts `SystemTelemetryMonitor`, and schedules `ServiceWatchdogWorker` (15-min periodic).
2. **`BootCompletedReceiver.onReceive()`** (`BootCompletedReceiver.kt:19–36`): Handles `BOOT_COMPLETED`, `LOCKED_BOOT_COMPLETED` (skipped while `!UserManager.isUserUnlocked`), and HTC/QuickBoot actions. Initializes `AppEventLogger`, schedules `ServiceWatchdogWorker`, and dispatches `TorrentCloudService.ACTION_BOOT_RESUME`.
3. **`MainActivity.onCreate()`** (`MainActivity.kt:94–105`): Enables edge-to-edge UI, captures incoming `magnet:` URI intent, renders `AirMountRoot` with `AirMountTheme`. Requests `POST_NOTIFICATIONS` on Android 13+ (`MainActivity.kt:170–174`). Tracks UI foreground state via `LifecycleEventObserver` (`ON_START`/`ON_STOP` -> `viewModel.setUiStarted`).

---

## 4. Complete 27-Step Torrent-to-Cloud Lifecycle

The following traces the verified runtime flow of a cloud-targeted torrent from user addition to verified cleanup:

1. User adds magnet URI, `.torrent` file, or remote HTTP `.torrent` URL via `TorrentsScreen` or `RemoteControlServer` (`POST /api/torrents/add` or `/api/torrents/upload`).
2. `TorrentFileStorage.cacheTorrentUri()` caches `.torrent` bytes locally (`25 MB` cap — note mismatch with `16 MB` cap in `TorrentCloudService.kt:3743`).
3. `AirMountViewModel.addTorrent()` inserts/updates `TorrentEntity` in Room (`torrents` table) and sends start Intent to `TorrentCloudService`.
4. `TorrentCloudService.ensureEngineStarted()` initializes `libtorrent4j` `SessionManager` with `DeviceProfile`-tuned `SettingsPack` and attaches `AlertListener`.
5. `TorrentCloudService.startTorrentById()` (`TorrentCloudService.kt:~1400–1520`) resolves `.torrent` bytes, cached metadata, or magnet URI, loads atomic `.fastresume` file if present, applies `AddTorrentParams`, and adds handle to session.
6. `BlackBoxLogger.recordDataFlow(TORRENT_ADDED)` records ingestion.
7. Public/custom trackers from `TorrentTrackers` are announced; DHT/LSD/UTP/NAT-PMP settings apply according to `AppPreferences`.
8. For magnets, libtorrent4j raises `MetadataReceivedAlert`; `TorrentCloudService` saves metadata bytes and invokes file discovery/sync.
9. `syncTorrentFilesToDb` writes `TorrentFileEntity` rows (`id = "$torrentId::$fileIndex"`) and `TorrentTaskLedgerEntity` rows (`id = "${infoHash}::$fileIndex"`), detecting padding files (`isBitTorrentPaddingFile`) and preserving existing completed/uploaded rows.
10. `TorrentCloudService` determines active engine profile (`SEQUENTIAL` vs `TRADITIONAL`).
11. Under `profileHandoverMutex`, either `SrtfScheduler` (Sequential) or `TraditionalScheduler` (Traditional, with optional adaptive concurrency for large cloud torrents) computes per-file priorities (`Priority.DEFAULT` vs `Priority.IGNORE`).
12. `TorrentCloudService.pollStatsAndGuardSandbox()` executes on a device-tier interval (`4s` ULTRA_LIGHT, `3s` BALANCED, `2s` STANDARD).
13. Each tick computes `sandboxBytes`, checks `freeDiskBytes` against hysteresis thresholds (`lowDiskFloorBytes` / `lowDiskResumeBytes`), and computes `effectiveBufferThresholds` (`2 GB` cap when `hasLargeCloudTorrent && downloadToCloud`, else user cap bounded by free space minus reserve).
14. `MemoryPressureController.evaluate()` samples free RAM and process PSS, stepping peer connection limits down/up with hysteresis.
15. `TeraBoxCloudProvider.updateBuiltInDownloadSpeed(totalDl)` feeds Uplink Guard (`>600 KB/s` DL caps upload stream at `200 KB/s` when enabled).
16. `StallDetector` monitors download progress and optionally triggers stall recovery/restart with grace period.
17. When a piece completes, libtorrent4j emits `PieceFinishedAlert`; when a file completes, libtorrent4j emits `FileCompletedAlert`.
18. `TorrentCloudService.handleFileCompleted(hash, fileIndex)` (`TorrentCloudService.kt:2369–2574`) acquires per-file `Mutex` (`fileCompletionLocks[fileRowId]`).
19. `handleFileCompleted()` verifies idempotency (`cloudUploaded` / `isUploadVerifiedOrLater`), **then** checks `TraditionalScheduler.isPhysicallyComplete()` (file exists & disk length matches `sizeBytes`) AND libtorrent handle progress (`fileProgress()`). If disk flush lags, it defers and retries on periodic sweep (`EventCategory.FILE_COMPLETION`).
20. Inside `app.database.withTransaction`, it commits `downloadedBytes = sizeBytes` and `stage = DOWNLOAD_COMPLETE`. Only **after** that does it set `Priority.IGNORE` and call `saveResumeData()`.
21. For `downloadToCloud == false`, it marks `COMPLETED`, checks seeding ratio/behavior, and stops seeding if configured. For `downloadToCloud == true`, under `profileHandoverMutex`, Traditional recomputes adaptive priorities and Sequential immediately advances `Priority.DEFAULT` to the next eligible file in strict `fileIndex` order.
22. `ensureTransferQueued()` creates a `TransferEntity` (`QUEUED`, `sourceDriveId = "torrent_sandbox"`), transitions file stage to `UPLOAD_QUEUED`, sets torrent state `UPLOADING`, and invokes `UploadScheduler.onFileReadyForUpload()`.
23. `TorrentFileUploadWorker.enqueueUnique()` schedules unique WorkManager work `"upload_${infoHash}_${fileIndex}"` with `ExistingWorkPolicy.KEEP` and exponential backoff (`15s`).
24. `TorrentFileUploadWorker.doWork()` acquires an adaptive concurrency slot from `UploadScheduler.tryAcquire()` (1–4, default 2; returns `Result.retry()` if busy) and claims a Room lease lock with monotonic fencing token (`claimLockWithFence`, 5-min lease, renewed every 30s).
25. `TeraBoxCloudProvider.uploadFromFileResumable()` runs: `ensureFolderExists()` (`rtype=0`) -> pre-upload `/api/list` duplicate check -> `/api/precreate` (3s global pacing gate) -> `locateupload` -> sequential zero-copy `RandomAccessFile` 4 MB slices to `/superfile2` with checkpoint after every chunk -> `/api/create` (`rtype=0`) -> **independent `/api/list` post-commit verification** (`findRemoteFile` checking exact size, plus MD5 for single-chunk files).
26. On verified match: `REMOTE_VERIFIED` -> Room transaction writes `TransferStatus.COMPLETED`, `LOCAL_DELETE_PENDING`, `cloudUploaded = true`, ledger `UPLOADED`, updates `uploadedBytes`, deletes duplicate failures, prunes history -> checks `TorrentCloudService.canSafelyDeleteLocalFile()` against all unfinished overlapping-piece files -> if safe and `autoUploadDeleteAfter == true`, deletes local file, prunes empty dirs, commits `COMPLETED` (`localDeleted = true`). Otherwise logs `DEFER_DELETE_SHARED_PIECE` and leaves file in `LOCAL_DELETE_PENDING`.
27. `TorrentCloudService.handleWorkerVerified()` (`TorrentCloudService.kt:2576–2614`) sweeps deferred deletions, refreshes sandbox usage, resumes paused buffer waiters if space opened, and marks the torrent `COMPLETED` once all wanted non-padding files reach `isUploadVerifiedOrLater` and no sibling worker is active.

### Sequence Diagram — File Completion to Verified Deletion

```mermaid
sequenceDiagram
    participant LT as libtorrent4j
    participant TCS as TorrentCloudService
    participant DB as Room (airmount_db)
    participant US as UploadScheduler
    participant WM as TorrentFileUploadWorker
    participant TB as TeraBoxCloudProvider

    LT->>TCS: FileCompletedAlert(hash, fileIndex)
    TCS->>TCS: acquire fileCompletionLocks[fileRowId]
    TCS->>TCS: verify exists & length == sizeBytes & handle progress
    TCS->>DB: TX: updateProgress + stage=DOWNLOAD_COMPLETE
    TCS->>LT: filePriority(IGNORE) + saveResumeData()
    TCS->>TCS: profileHandoverMutex: advance next file(s)
    TCS->>DB: ensureTransferQueued() + stage=UPLOAD_QUEUED
    TCS->>US: onFileReadyForUpload()
    US->>WM: enqueueUnique(upload_hash_idx, KEEP)
    WM->>US: tryAcquire() [1..4 adaptive]
    WM->>DB: claimLockWithFence() [5m lease]
    WM->>TB: uploadFromFileResumable()
    TB->>TB: ensureFolderExists (rtype=0) + pre-check /api/list
    TB->>TB: /api/precreate (3s paced) -> locateupload
    loop Each 4 MB chunk (1 stream/file)
        TB->>TB: RandomAccessFile -> /superfile2
        TB->>DB: upsert UploadCheckpointEntity
    end
    TB->>TB: /api/create (rtype=0)
    TB->>TB: findRemoteFile(/api/list) verify size (+MD5 if <=4MB)
    WM->>DB: stage=REMOTE_VERIFIED
    WM->>DB: TX: Transfer=COMPLETED + LOCAL_DELETE_PENDING + Ledger=UPLOADED
    WM->>TCS: canSafelyDeleteLocalFile(hash, idx, unfinished)
    alt Safe & autoUploadDeleteAfter
        WM->>TCS: prepareHandleForLocalDelete()
        WM->>WM: delete local file + prune empty dirs
        WM->>DB: markUploadedAndDeleted(deleted=true, stage=COMPLETED)
    else Shared piece with unfinished file
        WM->>WM: log DEFER_DELETE_SHARED_PIECE (stay LOCAL_DELETE_PENDING)
    end
    WM->>TCS: ACTION_WORKER_VERIFIED
    TCS->>TCS: sweepDeferredDeletions + resume buffer if free
```
