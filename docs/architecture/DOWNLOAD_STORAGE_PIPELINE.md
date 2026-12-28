# Download & Storage Pipeline — AirDrive Lite

> **Status:** `IMPLEMENTED` unless noted. Verified against `TorrentCloudService.kt`, `DeviceProfile.kt`, `TorrentFileStorage.kt`, `TorrentTrackers.kt`, and `DriveClientFactory.kt`.

---

## 1. Peer-to-Disk Data Path

1. **libtorrent4j Native I/O:** Peer wire blocks are assembled into pieces, verified by SHA-1 hash inside native libtorrent4j threads (`aioThreads`: 1/2/4 per `DeviceProfile`), and written into `torrent_sandbox` inside app internal storage (`context.filesDir`).
2. **Sparse Allocation & Disk Queuing:** `maxQueuedDiskBytes` is strictly capped for low-RAM devices (`512 KB` ULTRA_LIGHT, `1 MB` BALANCED, `2 MB` STANDARD) and `filePoolSize` is capped (`6` / `8` / `12` open FDs).
3. **Resume Data Atomic Swap (`TorrentCloudService.kt:3073–3090`):**
   - Writes `.fastresume.tmp`, calls `flush()` + `fos.fd.sync()`, then renames atomically over `.fastresume` (falling back to `.fastresume.bak` swap if rename fails on filesystem).
4. **Metadata / `.torrent` Caching Size Cap Mismatch (Confirmed):**
   - `TorrentFileStorage.MAX_TORRENT_BYTES = 25 MB` (`TorrentFileStorage.kt:18`)
   - `TorrentTrackers.MAX_TORRENT_BYTES = 25 MB` (`TorrentTrackers.kt:15`)
   - `TorrentCloudService.MAX_TORRENT_FILE_BYTES = 16 MB` (`TorrentCloudService.kt:3743`)
   - *Impact:* A 17–25 MB `.torrent` file can be cached/downloaded successfully but rejected when `TorrentCloudService.startTorrentById()` attempts to load it.

---

## 2. Shared `torrent_sandbox` Accounting & Thresholds

`TorrentCloudService.pollStatsAndGuardSandbox()` (`TorrentCloudService.kt:2697–2777`) computes live storage pressure:

| Mechanism | Formula / Threshold | Source |
|---|---|---|
| **Sandbox Scan Cache** | TTL `30s` (ULTRA_LIGHT), `20s` (BALANCED), `10s` (STANDARD); force-reset to `0L` after worker upload verification | `DeviceProfile.kt`, `TorrentCloudService.kt:2583` |
| **Free Disk Source** | `applicationContext.filesDir.usableSpace` (Java/OS StatFs wrapper) | `TorrentCloudService.kt:2698` |
| **Low-Disk Pause Floor** | `768 MB` (ULTRA_LIGHT / BALANCED), `512 MB` (STANDARD) | `DeviceProfile.kt:133, 170, 207` |
| **Low-Disk Resume Threshold** | `1,280 MB` (ULTRA_LIGHT / BALANCED), `1,024 MB` (STANDARD) | `DeviceProfile.kt:134, 171, 208` |
| **Minimum Free Reserve** | `1,024 MB` (ULTRA_LIGHT / BALANCED), `768 MB` (STANDARD) | `DeviceProfile.kt:135, 172, 209` |
| **User Default Cap** | `6,656 MB` (`6.5 GB`), stored in `torrent_sandbox_cap_mb` | `PreferencesRepository.kt:118` |
| **Large Cloud Torrent Cap** | Strict **2 GB** local buffer when any active cloud torrent has `totalBytes > LARGE_TORRENT_THRESHOLD_BYTES` (`5 GB`) | `TorrentCloudService.kt:2715–2728` |
| **Pause Condition** | `shouldPauseForUploadBuffer(sandboxBytes, pauseThreshold, isLargeTorrentCapActive, hasCompletedPendingUploadOrCleanup)` | `TorrentCloudService.kt:2750–2755` |

### Why Hysteresis Exists
- Low-disk pause (`768 MB`) vs resume (`1,280 MB`) gives a **512 MB hysteresis band** to prevent rapid pause/resume thrashing on slow eMMC storage.
- Sandbox cap pause (`92%` or 2 GB large-torrent buffer full) vs `resumeThreshold` releases downloading only when space is actually freed by verified uploads/deletions.

---

## 3. Temporary Upload Buffer & Cache Directories

| Directory | Manager | Limit / Cleanup |
|---|---|---|
| `filesDir/.../torrent_sandbox` | `TorrentCloudService` + `TorrentFileUploadWorker` | Dynamic cap (2 GB large cloud / up to user cap); deleted post-verify if safe |
| `filesDir/.../resume_data/*.fastresume` | `TorrentCloudService.persistResumeData()` | Atomic `.tmp` -> `.bak` -> `.fastresume` swap |
| `cacheDir/drive_cache` & `cacheDir/shared` | `OfflineCacheManager` (`DriveClientFactory.kt:30–80`) | `pruneToLimit(limitBytes)` oldest-first; pref default `512 MB` |
| `tempCacheDir` (`tb_up_*.tmp`) | `TeraBoxCloudProvider` (`TeraBoxCloudProvider.kt:340–352, 1861–1894`) | Only used for `uploadFromStream()` (NOT `uploadFromFileResumable()`, which streams zero-copy); `100 MB` min free reserve; stale temp files >5 min deleted |
| `filesDir/mounts/<localId>/Torrents/.logs` | `BlackBoxLogger` | `15 MB` default cap (user range `5–50 MB`), deletes oldest `.jsonl` first |

---

## 4. Cleanup Sweeper & Recovery

1. **Immediate Cleanup:** Inside `TorrentFileUploadWorker.doWork()` (`TorrentFileUploadWorker.kt:322–359`) after `REMOTE_VERIFIED` + `LOCAL_DELETE_PENDING` transaction commits.
2. **Deferred Sweeper:** `TorrentCloudService.handleWorkerVerified()` calls `sweepDeferredDeletions(t, hash)` (`TorrentCloudService.kt:2580–2582`) whenever a sibling upload completes, unblocking files previously held by `DEFER_DELETE_SHARED_PIECE`.
3. **Empty Folder Pruning:** `TorrentCloudService.pruneEmptySubfoldersStatic(localFile, saveDir)` walks up parents inside `saveDir` removing empty directories and logging `PRUNE_EMPTY_DIR`.
4. **Startup Reconciliation:** `ReconcileWorker` (`ReconcileWorker.kt:127–139`) checks TeraBox `/api/list` and safely deletes matching local copies if `autoUploadDeleteAfter` is enabled and no unfinished sibling shares overlapping pieces.

---

## 5. Deadlock & Sandbox Saturation Analysis

### Scenario A — Multi-File Partial Saturation (Historically Reported in Traditional Mode)
- **Root Cause (Historical):** `maxSimultaneousFiles = 0` distributed pieces across all 148 files concurrently, filling the 2 GB sandbox before any single file reached 100%, leaving the TeraBox uploader completely idle (`0` eligible completed files).
- **Current Source Status:** **Mitigated (`IMPLEMENTED`)** via `TraditionalScheduler` adaptive buffering (`6` / `2` / `1` active files at `<60%` / `60–79%` / `>=80%` utilization) AND `handleFileCompleted()` physical completion verification.
- **Residual Risk:** If a single file is larger than 2 GB (up to 3.95 GB TeraBox limit), or if shared pieces pin several large completed files in `LOCAL_DELETE_PENDING`, the sandbox can still exceed 2 GB until all overlapping unfinished files finish and upload.

### Scenario B — Sandbox Full With Zero Completed Backlog
- `shouldPauseForUploadBuffer()` explicitly takes `hasCompletedPendingUploadOrCleanup` (`TorrentCloudService.kt:2742–2755`). When `backlog == 0`, the engine intentionally drains active in-progress files instead of deadlocking forever.
- Telemetry logs `SANDBOX_PRESSURE` with `backlog=0 (draining active file)` (`TorrentCloudService.kt:2771`).

### Scenario C — Unreleased File Handles on Android
- `pauseSeedingForCloudTorrent()` (`TorrentCloudService.kt:2293–2305`) unsets `AUTO_MANAGED`, pauses the handle, and calls `flushCache()` as soon as all wanted files complete so libtorrent4j releases open file descriptors for cloud upload & deletion.
- `prepareHandleForLocalDelete(infoHash, fileIndex)` is called before deleting each local file in `TorrentFileUploadWorker.kt:333` and `ReconcileWorker.kt:130`.
