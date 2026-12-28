# Architectural Risks & Open Questions — AirDrive Lite

> **Severity Legend:** `CRITICAL` (data loss / security / broken core behavior), `HIGH` (reliability / deadlock / race), `MEDIUM` (consistency / performance / maintainability), `LOW` (docs / dead code / branding drift). Every entry cites verified evidence from current disk source.

---

## 1. Confirmed Bugs & Security Risks

### R-01 [`HIGH`] `TorrentDao.setEngineProfileForAllActive()` Uses Obsolete `TorrentState` Literals
- **Status:** `CONFIRMED` (`IMPLEMENTED` bug in current source)
- **File / Line:** `app/src/main/java/com/example/data/DriveDaos.kt:350–351` (called from `TorrentCloudService.kt:1916`)
- **Evidence:** SQL filters `WHERE state IN ('QUEUED', 'FETCHING_METADATA', 'DOWNLOADING', 'WAITING_SPACE', 'PAUSED', 'PAUSED_BUFFER', 'SEEDING')`. Actual `TorrentState` enum values (`DriveModels.kt:29–38`) are `QUEUED`, `METADATA`, `DOWNLOADING`, `PAUSED_CAP`, `UPLOADING`, `PAUSED`, `COMPLETED`, `ERROR`.
- **Consequence:** Active torrents in `METADATA`, `PAUSED_CAP`, and `UPLOADING` are silently NOT updated when switching engine profiles.
- **Repro:** Have a torrent in `PAUSED_CAP` or `UPLOADING` and switch between Sequential and Traditional; inspect `torrents.engineProfile` in Room.

### R-02 [`HIGH`] `canSafelyDeleteLocalFile()` Bypasses `engineLock` and Fails Open When Session Is Null
- **Status:** `CONFIRMED`
- **File / Line:** `app/src/main/java/com/example/torrent/TorrentCloudService.kt:4007–4028` (vs locked instance twin `sharesPieceWithUnfinishedUnsafe()` at `:3176–3198`)
- **Evidence:** Static companion helper reads `activeSessionRef` without holding `engineLock` and returns **`true`** if `activeSessionRef == null` (while exceptions return `false`).
- **Consequence:** (1) Potential SWIG/native handle race if `shutdownEngineSession()` or `onDestroy()` executes concurrently with `TorrentFileUploadWorker` or `ReconcileWorker`. (2) If the engine session is idle/stopped, deletion proceeds without checking shared-piece overlap, risking partial corruption of an unfinished sibling file.

### R-03 [`HIGH`] Unsynchronized Companion Reads of `activeSessionRef`
- **Status:** `CONFIRMED`
- **File / Lines:** `TorrentCloudService.kt:3921` (`exportTorrentBytes`), `:3937` (`getLiveMagnetUri`), `:4030` (`setFilePriorityIgnore`), `:4051` (`snapshotLiveFileProgress`), `:4072` (`prepareHandleForLocalDelete`), `:4104` (`onWorkerUploadVerified`)
- **Consequence:** Concurrent native handle access during session teardown (`IDLE_ENGINE_SHUTDOWN_MS = 30s` or `onDestroy`) risks native crash / invalid handle exception.

### R-04 [`HIGH`] `WebDavDriveClient` Installs a `trustAll` `X509TrustManager`
- **Status:** `CONFIRMED` (security finding)
- **File / Lines:** `app/src/main/java/com/example/protocol/WebDavDriveClient.kt:53–60`
- **Evidence:** Creates an `X509TrustManager` accepting all certificates and wires it to OkHttp `sslSocketFactory`.
- **Consequence:** Disables TLS certificate verification for WebDAV drives (and `BridgeCloudProvider` which delegates to `WebDavDriveClient`), exposing credentials and file contents to MitM attacks.

### R-05 [`MEDIUM`] `MAX_TORRENT_FILE_BYTES` Cap Mismatch (`16 MB` vs `25 MB`)
- **Status:** `CONFIRMED`
- **File / Lines:** `TorrentCloudService.kt:3743` (`16 MB`) vs `TorrentFileStorage.kt:18` (`25 MB`) and `TorrentTrackers.kt:15` (`25 MB`).
- **Consequence:** `.torrent` files between 16 MB and 25 MB are accepted and cached/fetched cleanly, then rejected when starting the torrent in `TorrentCloudService.startTorrentById()`.

### R-06 [`MEDIUM`] Legacy Recovery Re-applies `SEQUENTIAL_DOWNLOAD` Flag in Traditional Mode
- **Status:** `CONFIRMED`
- **File / Lines:** `TorrentCloudService.kt:1461, 1507, 1519`
- **Evidence:** During magnet/legacy recovery inside `startTorrentById()`, `TorrentFlags.SEQUENTIAL_DOWNLOAD` is applied when `t.sequential` is true even if the active global profile is `TRADITIONAL` with `RAREST_FIRST`.
- **Consequence:** Recovered torrents can silently run sequential piece order while UI reports Traditional `RAREST_FIRST`.

### R-07 [`MEDIUM`] Missing Room Migrations `1_2`, `2_3`, `3_4`
- **Status:** `CONFIRMED`
- **File / Line:** `AirMountDatabase.kt:202–220`
- **Evidence:** Only `MIGRATION_4_5` through `MIGRATION_9_10` are registered; no `fallbackToDestructiveMigration()` is set.
- **Consequence:** Upgrading an install from DB v1–v3 crashes at startup.

### R-08 [`MEDIUM`] `android:usesCleartextTraffic="true"` Enabled Globally
- **Status:** `CONFIRMED`
- **File / Line:** `app/src/main/AndroidManifest.xml:48`
- **Consequence:** Allows unencrypted HTTP app-wide. While needed for local LAN `RemoteControlServer` and optional HTTP/WebDAV servers, a `network_security_config` scoping cleartext to LAN/user domains would reduce exposure.

---

## 2. Performance, Reliability & Concurrency Risks

### R-09 [`MEDIUM`] Full-File Synchronous Rewrite on Every Log Event
- **File / Lines:** `AppEventLogger.kt:235–248`, `DownloadSpeedLogger.kt:278–296`
- **Evidence:** Writes up to 240 TSV lines (`AppEventLogger`) or 120 TSV lines (`DownloadSpeedLogger`) via `file.writeText(...)` on the caller's thread inside a `synchronized(lock)` block.
- **Consequence:** On budget eMMC 5.1 flash during completion/alert bursts, can stall callers or inflate latency.

### R-10 [`MEDIUM`] `runBlocking` Inside `TorrentFileUploadWorker` Progress & Stage Callbacks
- **File / Lines:** `TorrentFileUploadWorker.kt:225, 265`
- **Consequence:** Blocks `Dispatchers.IO` threads during Room writes inside OkHttp upload streaming loops; risks thread contention when multiple uploads run concurrently alongside Room transactions.

### R-11 [`MEDIUM`] Zero `@ForeignKey` Constraints in Room
- **File / Lines:** `AirMountDatabase.kt`, `DriveModels.kt`
- **Consequence:** Orphaned `torrent_files`, `upload_checkpoints`, `transfers`, or `connection_logs` rows if any deletion path misses manual child cleanup.

### R-12 [`MEDIUM`] `memoryController` Floor/Ceiling Interaction on Traditional Profile Switch
- **File / Line:** `TorrentCloudService.kt:1058`
- **Evidence:** Combines `prefs.traditionalMaxGlobalConnections` with `memoryController.currentLimit` via `minOf(...)`.
- **Consequence:** Needs verification on low-RAM devices that Traditional switching never temporarily exceeds `DeviceProfile` RAM ceilings or prevents recovery.

### R-13 [`LOW`] `AppEventLogger` Does Not Run Secret Redaction
- **File / Line:** `AppEventLogger.kt:90–111`
- **Consequence:** Unlike `BlackBoxLogger`, relies on callers never logging tokens/cookies/passwords.

### R-14 [`LOW`] `BlackBoxLogger.writeChannel.trySend()` Drops Silently Under Extreme Burst
- **File / Line:** `BlackBoxLogger.kt:212, 488`
- **Consequence:** Bounded channel (`2048`) drops events without a dropped-event counter if disk flushing falls behind.

### R-15 [`LOW`] Monolithic God-Service (`TorrentCloudService.kt`: 4,151 lines)
- **Consequence:** High cognitive load, tight coupling, harder unit testing, and risk of unintended side effects across libtorrent4j, dual schedulers, upload triggers, and remote server.

---

## 3. Code / Comment / UI Conflicts & Dead Code

| Item | Location | Conflict / Issue |
|---|---|---|
| **`SrtfScheduler` KDoc vs Code** | `SrtfScheduler.kt:45–50` vs `:415–436` | KDoc claims `<35%` / `<50%` / `3x PARALLEL`; actual code uses `<55%` / `55–79%` / `>=80%` / `>=92%` and `min(4, userWindow)` |
| **`AppEventLogger` KDoc vs Constant** | `AppEventLogger.kt:59` vs `:65` | Comment says `160` newest events; `MAX_EVENTS = 240` |
| **Unused Constants** | `TorrentCloudService.kt:3744, 3749` | `IMMEDIATE_DELETE_MIN_BYTES`, `WATCHDOG_INTERVAL_MS` never referenced |
| **Unused Import** | `TorrentCloudService.kt:45` | `GlobalUploadCoordinator` imported but unused |
| **Legacy Branding Drift** | `DiagnosticsAnalyzer.kt:571`, `BlackBoxLogger.kt:185`, `ServiceWatchdogWorker.kt:52` | Still emit `"UK UPLOADER 2"` / `"uk_uploader_service_watchdog"` while app is branded **AirDrive Lite** |

---

## 4. Status of Previously Reported Traditional Mode Sandbox Pressure Issue

- **Reported Symptom:** Active Traditional download (2.8 MB/s, 148 files, 1.79 / 2.0 GB sandbox = 89%) with idle TeraBox uploader and Uplink Guard active.
- **Verified Current Source State:**
  - `TraditionalScheduler` adaptive buffering IS **`IMPLEMENTED`** (`6` / `2` / `1` active files at `<60%` / `60–79%` / `>=80%`, enabled by default for large cloud torrents).
  - `TorrentCloudService.handleFileCompleted()` (`:2369–2574`) IS fixed to verify physical existence + byte length + handle progress before committing `DOWNLOAD_COMPLETE` and setting `Priority.IGNORE`.
  - **Uplink Guard** (`TeraBoxCloudProvider.kt:56–57, 89, 172`) ONLY throttles upload to `200 KB/s` when DL `> 600 KB/s`; it does **NOT** pause or idle uploads.
- **Residual Risk (`UNVERIFIED` on device):** Even with adaptive `1`-file clamping at `>=80%`, if a single file is `> 2 GB` (up to `3.95 GB`) or shared pieces hold several large files in `LOCAL_DELETE_PENDING`, sandbox usage can temporarily exceed 2 GB until all overlapping pieces complete and upload. **No on-device/emulator test has been executed in this cloud environment.**

---

## 5. Open Questions for Future Engineering Review

1. **Single-File > 2 GB Buffer Strategy:** When `isLargeCapActive` enforces a 2 GB cap on a torrent containing a 3.5 GB file (still `< 3.95 GB` TeraBox limit), what should the hard stop vs drain behavior be?
2. **`canSafelyDeleteLocalFile()` Offline Policy:** Should deletion fail-safe (`return false`) when `activeSessionRef == null` instead of failing open (`return true`), deferring cleanup until the engine loads piece maps?
3. **TeraBox `uploadid` TTL:** `DEFAULT_MAX_UPLOAD_SESSION_AGE_MS = 10 min` is a conservative guess because TeraBox does not expose an authoritative TTL — can telemetry tune this empirically?
4. **TLS Verification in `WebDavDriveClient`:** Should self-signed certificates require explicit per-drive opt-in / pinning rather than global `trustAll`?
5. **Uninspected Files:** `AirMountViewModel.kt`, most UI screens (`TorrentsScreen.kt`, `TorrentDetailsScreen.kt`, `ExplorerScreen.kt`, `SettingsScreen.kt`, etc.), `RemoteControlWebUi.kt`, and secondary protocol clients (`Local`, `SAF`, `S3`, `FTP`, `HTTP_INDEX`, `Pooled`, `TransferEngine`) were only listed or grepped, not read line-by-line; subtle UI/state bugs may exist there.
6. **Runtime Verification:** All findings are based on static source inspection. Previous session reported `compile_applet` and `./gradlew :app:testDebugUnitTest` exited `0`, but **no physical device or Android emulator testing** was possible in this environment.
