# Performance & Diagnostics — AirDrive Lite

> **Status:** `IMPLEMENTED`. Verified directly from `AppEventLogger.kt`, `BlackBoxLogger.kt`, `DownloadSpeedLogger.kt`, `SystemTelemetryMonitor.kt`, `DiagnosticsAnalyzer.kt`, and `DeviceProfile.kt`.

---

## 1. Diagnostics Subsystem Inventory

| Component | Storage | Retention / Cap | Purpose |
|---|---|---|---|
| **`AppEventLogger`** (`diagnostics/AppEventLogger.kt`, 250 lines) | `filesDir/app_events.log` (TSV) | `240` newest events *(comment at line 59 still says 160)* | Human-readable live operational events, crash imports, `ApplicationExitInfo` |
| **`BlackBoxLogger`** (`diagnostics/BlackBoxLogger.kt`, 1,037 lines) | `Torrents/.logs/uk_uploader_session_YYYYMMDD.jsonl` | `15 MB` default cap (user `5–50 MB`), `400` in-RAM UI events, `100` interruptions | Structured JSONL flight recorder with secret redaction, data-flow counters, interruption tracking, export via `FileProvider` |
| **`DownloadSpeedLogger`** (`diagnostics/DownloadSpeedLogger.kt`, 298 lines) | `filesDir/download_speed_log.tsv` + `dl_speed_prefs` | `120` samples (sampled every `12s` or new peak) | All-time peak DL/UL speed records and recent throughput history |
| **`SystemTelemetryMonitor`** (`diagnostics/SystemTelemetryMonitor.kt`, 466 lines) | Writes to `BlackBoxLogger` | Every `60s` + event-driven broadcasts | RAM (`avail`, `PSS`, `RSS`, Java heap, native heap, direct buffers reflection), CPU%, battery, thermal, Doze, Power Save, network drops, `bg_restricted`, standby bucket |
| **`DiagnosticsAnalyzer`** (`diagnostics/DiagnosticsAnalyzer.kt`, 604 lines) | Streams newest `2` JSONL files -> `diagnostics_summary.txt` | On-demand | Automated evidence-backed bottleneck advisor across 8 domains |
| **`DeviceProfile`** (`diagnostics/DeviceProfile.kt`, 240 lines) | Computed at startup | Static snapshot + live reader | Tunes libtorrent4j & poll intervals for `ULTRA_LIGHT`, `BALANCED`, `STANDARD` |

---

## 2. Log Categories & Data-Flow Stages

### `EventCategory` (`AppEventLogger.kt:22–42`)
`SYSTEM`, `MEMORY`, `STORAGE`, `TORRENT`, `TORRENT_WATCHDOG`, `SEQUENTIAL_ENGINE`, `TRADITIONAL_ENGINE`, `ADAPTIVE_SCHEDULER`, `SANDBOX_PRESSURE`, `FILE_SELECTION`, `PROFILE_SWITCH`, `FILE_COMPLETION`, `UPLOAD_SCHEDULER`, `SANDBOX_STORAGE`, `REMOTE_VERIFY`, `SAFE_DELETE`, `CLOUD`, `CRASH`, `EXIT`.

### `BlackBoxCategory` (`BlackBoxLogger.kt:29–37`)
`UI_ERROR`, `CRASH`, `TORRENT_STATE`, `SPEED_LOG`, `CLOUD_API`, `FILE_OP`, `SYSTEM`.

### `DataFlowStage` (`BlackBoxLogger.kt:58–75`)
`TORRENT_ADDED` -> `METADATA_READY` -> `PEER_DISCOVERY` -> `PIECE_DOWNLOAD` -> `DISK_WRITE` -> `PIECE_VERIFY` -> `DOWNLOAD_COMPLETE` -> `UPLOAD_QUEUED` -> `SESSION_CREATE` -> `STORAGE_READ` -> `NET_TRANSMIT` -> `SERVER_ACK` -> `MERGE_CREATE` -> `REMOTE_VERIFY` -> `UPLOAD_COMPLETE` -> `LOCAL_CLEANUP`.

> **Key Integrity Metric:** Only after independent TeraBox `/api/list` verification succeeds does `BlackBoxLogger.recordDataFlow(UPLOAD_COMPLETE)` increment `uploadBytesConfirmed` (`TeraBoxCloudProvider.kt:1692–1700`).

### `InterruptionCategory` (`BlackBoxLogger.kt:47–56`)
`ACTUAL_INTERRUPTION`, `TEMPORARY_SLOWDOWN`, `SERVER_DELAY`, `NETWORK_DISCONNECTION`, `BACKGROUND_RESTRICTION`, `MEMORY_THROTTLING`, `STORAGE_DELAY`, `SCHEDULING_DELAY`.

---

## 3. Secret Redaction (`BlackBoxLogger.kt:381–400, 443–457`)

Automatically redacts before writing to disk or displaying in UI:
- Headers: `Cookie:`, `Set-Cookie:`, `Authorization:`
- Auth schemes: `Bearer ...`, `Basic ...`
- Query/form params: `ndus`, `bduss`, `stoken`, `jsToken`, `bdstoken`, `password`, `passwd`, `access_token`, `auth_token`, `api_key`, `uploadid`, `cookie`
- JSON `meta` keys matching `SENSITIVE_KEY_REGEX`

> **Gap:** `AppEventLogger` does **not** run `BlackBoxLogger.redactSecrets()`, relying on callers not to pass secrets.

---

## 4. Automated Bottleneck Domains (`DiagnosticsAnalyzer.kt:290–449`)

1. **Memory Pressure:** Flags when `trim >= 3`, `criticalTrim >= 1`, `<350 MB` RAM samples `>= 3`, or `processRestartEvents >= 1`; avoids blind `200 -> 120` advice by inspecting active peer cap & PSS/native heap.
2. **Upload Session / Merge:** Flags `errno == 31355 >= 1`, `mergeP95 > 8s`, or `precreateP95 > 6s`.
3. **TeraBox Server:** Flags `HTTP 429/5xx >= 2` or `serverRespP95 > 3.5s`.
4. **Network:** Flags `socketTimeouts >= 2`, `networkDrops >= 2`, or `transferP95 > 5s`.
5. **Local Storage I/O:** Flags `storageReadP95 > 1.5s` per 4 MB slice.
6. **Torrent Engine:** Flags `stallTriggers >= 3` or speed efficiency `< 35%` of peak.
7. **CPU / Power / Background:** Flags battery saver, `THERMAL_STATUS_SEVERE+`, `bg_restricted == true`, or `avgCpu >= 75%`.
8. **Scheduling / Contention:** Flags `maxQueueWaitMs >= 30s` or `concurrencyChanges >= 4`.

---

## 5. Known Performance Bottlenecks & Troubleshooting Playbooks

### Playbook 1: Downloading Fast, Uploader Idle, Sandbox Filling
1. Filter `AppEventLogger` for `ADAPTIVE_SCHEDULER`, `SANDBOX_PRESSURE`, `FILE_COMPLETION`, and `UPLOAD_SCHEDULER`.
2. Check if active profile is Traditional and whether `traditionalAdaptiveBufferEnabled` is `true` and `isLargeCapActive` is `true` (active files should drop from `6` -> `2` -> `1` as utilization rises).
3. If files are finishing on disk but `FILE_COMPLETION` logs `"Deferred #..."`, check disk flush lag vs `handleBytes`.
4. If `UPLOAD_SCHEDULER` logs `"Skipped enqueue..."`, check `drive.isMounted`, `drive.readOnly`, `quarantined`, or `remoteConflict`.
5. Remember: **Uplink Guard caps upload at 200 KB/s (does NOT pause or idle it)** while DL > 600 KB/s.

### Playbook 2: Repeated `errno=31355` at Merge Time
1. Filter `BlackBoxLogScreen` for `CLOUD_API` / `TERABOX_UPLOAD`.
2. Check `precreateP95` and `mergeP95` plus whether `PRECREATE_SESSION_EXPIRED` discarded a checkpoint older than `10 min`.
3. Verify `/api/list` post-31355 checks (`REMOTE_MATCH_VERIFIED`) — prevents wasteful full re-uploads when TeraBox actually committed the file server-side.

### Playbook 3: Silent App Kills on Low-RAM OEM Devices (Tecno / HiOS / Xiaomi)
1. Check `EXIT` category in `AppEventLogger` (`REASON_LOW_MEMORY`, `REASON_SIGNALED 9`, PSS/RSS).
2. Confirm `ServiceWatchdogWorker` is scheduled and battery optimization is disabled (`BatteryOptimizationHelper.kt`).
3. Confirm `MemoryPressureController` is stepping peer limits down and `UploadScheduler` clamps to `1` slot on `TRIM_MEMORY_RUNNING_CRITICAL`.

### Playbook 4: Duplicate Log/Flush Overhead
- `AppEventLogger.writeToDisk()` rewrites the entire `app_events.log` file synchronously on every single log event (up to 240 lines) inside `synchronized(lock)`. On slow eMMC 5.1 flash during burst logging (e.g., 148-file completion bursts), this can introduce noticeable I/O latency.
- `DownloadSpeedLogger.writeToDisk()` similarly rewrites all 120 TSV lines on every append.
