# Torrent Engine Architecture — AirDrive Lite

> **Status:** Verified from `TorrentCloudService.kt`, `TorrentEngineProfile.kt`, `SrtfScheduler.kt`, `TraditionalScheduler.kt`, `StallDetector.kt`, `TorrentFileStorage.kt`, `TorrentTrackers.kt`, `LibreTorrentBridge.kt`, and `IpFilterParser.kt`.

---

## 1. Engine Core (`libtorrent4j 2.1.0-38`)

AirDrive Lite runs a single embedded `libtorrent4j` `SessionManager` owned by `TorrentCloudService` (`TorrentCloudService.kt:110`).

- **All 4 ABIs bundled** (`arm`, `arm64`, `x86`, `x86_64`) via `gradle/libs.versions.toml` / `app/build.gradle.kts`.
- **Hardware-tiered `SettingsPack`** driven by `DeviceProfile.detect(context)` (`DeviceProfile.kt:79–212`):

| Tier | Condition | `aioThreads` | `connectionsLimit` | `ramGuardLimit` | `activeDownloads` | `filePoolSize` | `maxQueuedDiskBytes` | `pollInterval` |
|---|---|---|---|---|---|---|---|---|
| **ULTRA_LIGHT** | `isLowRamDevice` or `<=4` cores or `<=3.4 GB` RAM | 1 | 60 | 35 | 1 | 6 | 512 KB | 4,000 ms |
| **BALANCED** | `<=4.6 GB` RAM | 2 | 80 | 45 | 2 | 8 | 1 MB | 3,000 ms |
| **STANDARD** | `>4.6 GB` RAM | 4 | 120 | 60 | 3 | 12 | 2 MB | 2,000 ms |

- **Idle Shutdown:** When `hasActiveWork == false` for `IDLE_ENGINE_SHUTDOWN_MS = 30_000L` (`TorrentCloudService.kt:2636, 3747`), `shutdownEngineSession()` tears down libtorrent4j to free native RAM.
- **Session Locking:** `engineLock` (`TorrentCloudService.kt:107`) guards instance `session` access. However, **several companion static helpers access `activeSessionRef` WITHOUT holding `engineLock`** (see Risks doc).

---

## 2. Dual Torrent Engine Profiles (`IMPLEMENTED`)

Defined in `TorrentEngineProfile.kt` (`71` lines) and persisted in DataStore (`torrent_engine_profile`, default `"SEQUENTIAL"`).

| Aspect | Sequential (`SEQUENTIAL`) | Traditional (`TRADITIONAL`) |
|---|---|---|
| **Scheduler Class** | `SrtfScheduler` (`SrtfScheduler.kt`, 439 lines) | `TraditionalScheduler` (`TraditionalScheduler.kt`, 383 lines) |
| **Core Strategy** | Strict sequential file-by-file / small SRTF window ordering for streaming-to-cloud | Swarm-oriented multi-file BitTorrent downloading (`RAREST_FIRST` or `SEQUENTIAL_SWARM`) |
| **Shared Infrastructure** | Same `SessionManager`, `torrent_sandbox`, Room DB, `UploadScheduler`, `TeraBoxCloudProvider`, safe deletion | Same |
| **Adaptive File Concurrency** | `computeAdaptiveWindow()` shrinks/expands window based on sandbox pressure | **IMPLEMENTED:** `6`/`2`/`1` active files at `<60%` / `60–79%` / `>=80%` utilization (configurable via `AppPreferences` & `TraditionalSettingsSection.kt`) |
| **Seeding Behavior** | Stops seeding on cloud torrents when download hits 100% (`pauseSeedingForCloudTorrent`) | Configurable `STOP_AFTER_COMPLETE`, ratio limit, etc. for direct-to-device torrents (`shouldStopSeedingAfterComplete`) |

---

## 3. Sequential Scheduler (`SrtfScheduler.kt`)

- Selects eligible files excluding padding files (`isBitTorrentPaddingFile`), `SKIP`, already downloaded/uploaded, quarantined/conflict, and files exceeding TeraBox's 3.95 GB single-file limit (`MAX_SINGLE_FILE_BYTES`) when `downloadToCloud == true`.
- Optional prefs: `skipSidecarMetadata` (default `true`), `downloadSubtitlesLast` (default `true`), `srtfWindowSize` (default `4`).
- **KDoc vs Code Discrepancy (Confirmed):**
  - Comments at `SrtfScheduler.kt:45–50` describe `<35%` / `<50%` / `3x PARALLEL`.
  - Actual implementation in `computeAdaptiveWindow()` (`SrtfScheduler.kt:415–436`) uses `<55%` / `55–79%` / `>=80%` / `>=92%` and caps concurrency up to `min(4, userWindow)`.
- On file completion (`TorrentCloudService.kt:2504–2529`), immediately advances `Priority.DEFAULT` to the next eligible file in strict `fileIndex` order so downloading never waits for cloud upload to finish.

---

## 4. Traditional Scheduler (`TraditionalScheduler.kt`) — Adaptive Buffering (`IMPLEMENTED`)

- Previously, `maxSimultaneousFiles = 0` gave ALL unfinished eligible files `Priority.DEFAULT`, causing 100+ file torrents to spread pieces across the whole torrent and saturate the 2 GB sandbox before individual files completed.
- Current implementation introduces `AdaptiveBufferPolicy` driven by `AppPreferences`:
  - `traditionalAdaptiveBufferEnabled` (default `true`)
  - `traditionalAdaptiveLowThresholdPct` (default `60%`) -> `traditionalAdaptiveLowLimit` (default `6` active files)
  - `traditionalAdaptiveMidLimit` (default `2` active files for `60–79%`)
  - `traditionalAdaptiveHighThresholdPct` (default `80%`) -> `traditionalAdaptiveHighLimit` (default `1` active file for `>=80%`)
- **Activation Gate:** Adaptive clamping applies **only** when `policy.enabled && downloadToCloud && isLargeCapActive`. When disabled or in direct-to-device mode, `traditionalMaxSimultaneousFiles` (`0` = unlimited) governs concurrency.
- **Physical Completion Guard:** `TraditionalScheduler.isPhysicallyComplete(exists, actualLengthBytes, expectedSizeBytes)` verifies disk existence and exact byte length before `TorrentCloudService.handleFileCompleted()` commits `DOWNLOAD_COMPLETE`.
- **Priority Mapping:** Sets `Priority.DEFAULT` on selected active files and `Priority.IGNORE` on unselected/completed/padding files (`priority.code`).

---

## 5. Zero-Interruption Live Profile Switching (`IMPLEMENTED` with Caveats)

- Managed via `profileHandoverMutex` in `TorrentCloudService` (`TorrentCloudService.kt:~1900–1940, 2496`).
- Switching profiles does **not** remove/re-add torrents, recreate the libtorrent4j session, delete sandbox files, or interrupt active TeraBox uploads.
- Atomically records the new profile, transfers scheduling ownership under `profileHandoverMutex`, recalculates file priorities from Room + live libtorrent state, and applies `filePriority()` updates in place.
- **Known Caveats:**
  1. `TorrentDao.setEngineProfileForAllActive()` (`DriveDaos.kt:350–351`) uses stale state literals (`FETCHING_METADATA`, `WAITING_SPACE`, `PAUSED_BUFFER`, `SEEDING`), so active `METADATA`, `PAUSED_CAP`, and `UPLOADING` rows in Room aren't updated on switch.
  2. `TorrentCloudService.kt:1461, 1507, 1519` during magnet/legacy recovery unconditionally applies `TorrentFlags.SEQUENTIAL_DOWNLOAD` when `t.sequential == true`, even if the active profile is `TRADITIONAL` with `RAREST_FIRST`.
  3. `TorrentCloudService.kt:1058` blends `prefs.traditionalMaxGlobalConnections` with `memoryController.currentLimit`, which can alter the expected memory floor/ceiling behavior on switch.

---

## 6. Trackers, Peers, DHT & Stall Detection

- **`TorrentTrackers.kt`:** Public tracker list injection + remote `.torrent` HTTP fetch (`MAX_TORRENT_BYTES = 25 MB`).
- **`IpFilterParser.kt`:** Parses IP filter blocklists for `SettingsPack` / session IP filtering.
- **`StallDetector.kt` (254 lines):** Evaluates low-speed/stall conditions using configurable preferences:
  - `autoRestartStalled` (default `true`)
  - `stallMinSpeedKbps` (default `30 KB/s`, range `10–500`)
  - `stallCheckIntervalSec` (default `20s`, range `5–300`)
  - `stallPauseDurationSec` (default `3s`, range `1–60`)
  - `stallGracePeriodSec` (default `15s`, range `5–600`)
- **`LibreTorrentBridge.kt` (109 lines):** Retained utility — actively used by `AirMountViewModel.kt:1324` (`buildMagnetFromInfoHash`).
