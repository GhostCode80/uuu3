# Android Reliability & Concurrency — AirDrive Lite

> **Status:** `IMPLEMENTED` unless noted. Verified against `AndroidManifest.xml`, `TorrentCloudService.kt`, `BootCompletedReceiver.kt`, `ServiceWatchdogWorker.kt`, `AutoUploadWorker.kt`, `TorrentFileUploadWorker.kt`, `SystemTelemetryMonitor.kt`, and `AirMountApp.kt`.

---

## 1. Process Survival & Background Execution Architecture

| Component | Type / Config | Purpose | Source |
|---|---|---|---|
| **`TorrentCloudService`** | Foreground Service (`dataSync`), returns `START_STICKY` (`:301, 342–482`) | Hosts libtorrent4j, `RemoteControlServer`, WakeLock/WifiLock, poll loop | `TorrentCloudService.kt` |
| **`BootCompletedReceiver`** | `BroadcastReceiver` | Restarts service on `BOOT_COMPLETED`, unlocked `LOCKED_BOOT_COMPLETED`, and HTC/QuickBoot intents | `BootCompletedReceiver.kt:17–46` |
| **`ServiceWatchdogWorker`** | WorkManager `PeriodicWorkRequest` (`15 min`) | Detects stopped `TorrentCloudService` (`!isServiceRunning`) when `alwaysAwakeMode`, incomplete torrents, or `remoteServerEnabled` is true -> sends `ACTION_BOOT_RESUME` | `ServiceWatchdogWorker.kt:24–71` |
| **`TorrentFileUploadWorker`** | WorkManager `OneTimeWorkRequest` (unique per file) | Durable upload queue surviving process death; exponential backoff (`15s`), network constraint | `TorrentFileUploadWorker.kt:44–503` |
| **`ReconcileWorker`** | WorkManager `OneTimeWorkRequest` | Startup/manual reconciliation of local sandbox vs TeraBox `/api/list` | `ReconcileWorker.kt:56–319` |
| **`AutoUploadWorker`** | WorkManager `PeriodicWorkRequest` (`15 min`) + expedited one-shot | SAF folder watcher uploading new files to `/AutoCloud` with `dataSync` `ForegroundInfo` | `AutoUploadWorker.kt:40–214` |

### WakeLock & WifiLock Strategy (`TorrentCloudService.kt:2639–2640, 2780–2783`)
- Holds `PARTIAL_WAKE_LOCK` and `WIFI_MODE_FULL_HIGH_PERF` whenever `hasActiveWork || remoteRunning || prefs.alwaysAwakeMode || prefs.wakeLockEnabled`.
- Releases locks during idle shutdown if neither remote server nor always-awake/wake-lock preference is active.

### Android 15/16+ Foreground Service Timeout (`TorrentCloudService.kt:3683`)
- Overrides `onTimeout(startId: Int, fgsType: Int)` to gracefully handle the Android `dataSync` 6-hour runtime limit (comment notes API 30 primary target device profile, while `targetSdk = 37`).

---

## 2. Manifest & Permissions Posture (`AndroidManifest.xml`)

- **`android:usesCleartextTraffic="true"`** (`AndroidManifest.xml:48`) — required for HTTP-only WebDAV/HTTP Index/PC Remote Control/LAN endpoints, but increases cleartext exposure risk.
- **`android:allowBackup="false"`** — prevents Android cloud backup of encrypted credentials/sandbox state.
- **`POST_NOTIFICATIONS`** requested at runtime on Android 13+ (`MainActivity.kt:170–174`).
- **`AirMountDocumentsProvider`** exposes mounted drives as Android SAF roots.

---

## 3. Concurrency Model, Dispatchers & Synchronization Primitives

```mermaid
flowchart LR
    subgraph Engine["TorrentCloudService (SupervisorJob + Dispatchers.IO)"]
        EL["engineLock (synchronized Any)"]
        PHM["profileHandoverMutex (Mutex)"]
        FCL["fileCompletionLocks[fileRowId] (CHM<String, Mutex>)"]
        POLL["pollStatsAndGuardSandbox() loop"]
    end

    subgraph Upload["Upload Pipeline"]
        US["UploadScheduler (@Synchronized)"]
        PM["TeraBox precreateMutex + folderCacheMutex + remotePathLocks"]
        WM["WorkManager CoroutineWorker pool"]
        ROOM["Room Lease Lock (fencingToken)"]
    end

    subgraph Telemetry["Diagnostics"]
        BBL["BlackBoxLogger Channel(2048) + fileLock"]
        AEL["AppEventLogger synchronized(lock)"]
        STM["SystemTelemetryMonitor (Dispatchers.IO)"]
    end

    POLL --> EL
    POLL --> PHM
    POLL --> FCL
    WM --> US
    WM --> ROOM
    WM --> PM
    WM -.->|UNSYNCHRONIZED activeSessionRef!| EL
```

### Synchronization Inventory

| Primitive | Location | Protects | Risk Note |
|---|---|---|---|
| `engineLock` (`Any`) | `TorrentCloudService.kt:107` | Instance `session` & handle operations | **Bypassed** by companion helpers reading `activeSessionRef` (`:3921, 3937, 4007, 4030, 4051, 4072, 4104`) |
| `profileHandoverMutex` (`Mutex`) | `TorrentCloudService.kt` | Atomic Sequential <-> Traditional profile switch & priority scheduling | Clean coroutine lock |
| `fileCompletionLocks` (`ConcurrentHashMap<String, Mutex>`) | `TorrentCloudService.kt:2372` | Per-file serialization of `handleFileCompleted()` | Prevents duplicate alert + ticker races within same process |
| `queuedTransferIds` (`ConcurrentHashMap`) | `TorrentCloudService.kt:2315–2321` | Deduplicates transfer UUID creation per `fileRowId` | In-memory; DB dedup backs cross-restart |
| `activeWorkerUploadKeys` (`Set`) | `TorrentCloudService.kt` | Tracks in-flight workers so torrent isn't marked `COMPLETED` prematurely | Cleared in `TorrentFileUploadWorker` `finally` |
| `@Synchronized` on `UploadScheduler` | `UploadScheduler.kt` | Slot map, rolling metric windows, adaptive cap | Fast in-memory operations |
| `precreateMutex`, `folderCacheMutex`, `remotePathLocks` | `TeraBoxCloudProvider.kt:174–187` | 3s `/api/precreate` pacing, folder cache, same-path upload serialization | In-process only; Room lease covers cross-worker |
| `connSemaphore` | `RemoteControlServer.kt:55` | Caps concurrent PC remote HTTP socket handlers | Prevents DoS/thread exhaustion |
| `writeChannel` (`Channel(2048)`) | `BlackBoxLogger.kt:212` | Asynchronous non-blocking JSONL log writes | `trySend()` drops silently if channel fills |

---

## 4. Memory Pressure Handling (`onTrimMemory` & `MemoryPressureController`)

1. **`SystemTelemetryMonitor.MemoryPressureController`** (`SystemTelemetryMonitor.kt:38–138`):
   - Evaluates `availRamBytes`, `pssBytes / totalRamBytes`, and `isSystemLowMem`.
   - Builds 4-step ladder (`base`, `80%`, `60%`, `floor`).
   - Critical RAM (`isSystemLowMem` or `< 75% * lowFreeRamBytes` or `PSS >= 30%`) steps down faster; healthy RAM (`>= 140% * lowFreeRamBytes` and `PSS <= 16%`) requires `4` consecutive healthy ticks + `30s` cooldown to recover.
2. **`TorrentCloudService.onTrimMemory(level)`** (`TorrentCloudService.kt:3627`):
   - Logs trim via `SystemTelemetryMonitor.logTrimMemory()`.
   - Calls `UploadScheduler.onMemoryTrim(level)` (`RUNNING_CRITICAL`/`COMPLETE` -> clamp to `1` slot; `RUNNING_LOW`/`MODERATE` -> step down `1`).
   - Clears disposable `TeraBoxCloudProvider` caches (`folderStatsCache`, `verifiedFolderCache`) and evicts idle OkHttp sockets.
   - Trims `_speedHistory` and idle `srtfScheduler` state during poll loop pressure (`TorrentCloudService.kt:2678–2681`).
3. **Upload-RAM Pause Guard (`TorrentCloudService.kt:2662–2666`):** Tracks `pausedTorrentsForUploadRam` and automatically resumes once active uploads finish.

---

## 5. Process Death, Crash & Reboot Recovery

- **Uncaught Exceptions:** `AirMountApp` installs default handler writing synchronously to `AppEventLogger.logCrashSync()` and `BlackBoxLogger.logCrashSync()` before process exit.
- **OS Kill Diagnostics:** On next launch (API 30+), `AppEventLogger.recordPreviousExitReason()` and `SystemTelemetryMonitor.recordPreviousExitReason()` inspect `ApplicationExitInfo` (`REASON_LOW_MEMORY`, `REASON_CRASH_NATIVE`, `REASON_ANR`, `REASON_SIGNALED`, etc.) with PSS/RSS snapshot.
- **Torrent Recovery:** `.fastresume` files swapped atomically; Room `torrents` and `torrent_files` persist state; `ServiceWatchdogWorker` restarts `TorrentCloudService` within ~15 min if OS kills it.
- **Upload Recovery:** WorkManager persists `TorrentFileUploadWorker` requests across kills/reboots; expired Room lease locks (`5 min`) allow a replacement worker to claim with a higher `fencingToken`; TeraBox `upload_checkpoints` resume at the exact 4 MB chunk if `< 10 min` old, else verify via `/api/list` and start clean.
- **Note on `runBlocking`:** Used in `TorrentFileUploadWorker.kt:225, 265` and `AirMountDocumentsProvider.kt:56, 108, 126, 155, 169, 185, 196, 222` (necessary in synchronous `DocumentsProvider` binder methods; suboptimal inside `CoroutineWorker` callbacks).
