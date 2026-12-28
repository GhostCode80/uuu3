# TeraBox Upload Pipeline — AirDrive Lite

> **Status:** `IMPLEMENTED`. Verified directly from `UploadScheduler.kt`, `TorrentFileUploadWorker.kt`, `GlobalUploadCoordinator.kt`, `ReconcileWorker.kt`, `TeraBoxCloudProvider.kt`, and `TeraBoxCookieHelper.kt`. All secrets/tokens/cookies are redacted.

---

## 1. Pipeline Components & Ownership

| Component | File | Role |
|---|---|---|
| **`UploadScheduler`** | `workers/UploadScheduler.kt` (742 lines) | Global singleton pool managing 1–4 concurrent file uploads (default `2`) with multi-signal adaptive latency/error/memory stepping & hysteresis |
| **`GlobalUploadCoordinator`** | `workers/GlobalUploadCoordinator.kt` (34 lines) | Compatibility facade delegating to `UploadScheduler` (still tested in `TargetedPerfReliabilityTest.kt`; unused import in `TorrentCloudService.kt:45`) |
| **`TorrentFileUploadWorker`** | `workers/TorrentFileUploadWorker.kt` (504 lines) | Canonical WorkManager `CoroutineWorker`; enforces unique work (`upload_${infoHash}_${fileIndex}`, `ExistingWorkPolicy.KEEP`) + Room lease fencing token |
| **`ReconcileWorker`** | `workers/ReconcileWorker.kt` (320 lines) | Startup/manual "Verify & Sync Files" reconciling local sandbox files and recursive TeraBox `/api/list` under `/Torrents/<TorrentName>/` |
| **`TeraBoxCloudProvider`** | `protocol/TeraBoxCloudProvider.kt` (2,055 lines) | Multi-mirror OkHttp client, token extractor, rate limiter (Uplink Guard), 4 MB resumable chunked uploader, strict response validators, independent `/api/list` verifier |
| **`TeraBoxCookieHelper`** | `protocol/TeraBoxCookieHelper.kt` (381 lines) | Universal session parser (raw `ndus`, `Cookie:` header, Cookie-Editor JSON, Netscape `cookies.txt`, Copy-as-cURL, session bundle JSON), merger, and sensitive clipboard helper (`EXTRA_IS_SENSITIVE` on API 33+) |

---

## 2. Authentication & Session Handling

- **Credential Format:** `TeraBoxSessionBundle` encodes `cookieHeader`, optional `jsToken`, `bdstoken`, and `hostUrl` as JSON (or raw cookie string). Stored encrypted inside `drives.encryptedPassword` via `CredentialVault`.
- **Priority Cookie Keys (`TeraBoxCookieHelper.kt:99–103`):** `ndus`, `ndut_fmt`, `BDUSS`, `STOKEN`, `browserid`, `TSID`, `csrfToken`, `SBOX_CSRF_TOKEN`, `PANPSC`, `pcsett`, `lang`, `BIDUPSID`, `BAIDUID`, `PSTM`, `BAIDUID_BFESS`. *(No actual values documented or stored here.)*
- **Token Auto-Extraction (`ensureTokens`, `TeraBoxCloudProvider.kt:551–597`):** Scrapes `jsToken` and `bdstoken` from `/main?category=all` HTML, falling back to `/api/home/info` for `bdstoken`. Refreshes on `errno 4000020`, `4000023`, `-6`, or `105`.
- **Mirror Failover (`TeraBoxCloudProvider.kt:499–513, 599–663`):** Tries up to `5` mirrors starting with `resolvedHost` across `1024terabox.com`, `terabox.com`, `1024tera.com`, `terabox.app`, `teraboxapp.com`, `dm.1024terabox.com`, `dm.terabox.com`, `freeterabox.com`, `nephobox.com`.

---

## 3. Adaptive Concurrency Controller (`UploadScheduler.kt`)

- **Slot Bounds:** `MIN_CONCURRENCY = 1`, `DEFAULT_MAX_CONCURRENCY = 2`, `MAX_CONCURRENCY = 4`.
- **Streams per File:** Strictly `1` sequential chunk stream per file (`DEFAULT_MAX_PARALLEL_UPLOAD_STREAMS = 1`) to bound heap/socket usage on low-RAM devices.
- **Signal Windows:** Bounded rolling `ArrayDeque` windows (`16` latency samples, `20` outcome samples) tracking separately:
  - Chunk transfer latency (`HIGH_LATENCY_THRESHOLD_MS = 5,000 ms`)
  - Server response latency / TTFB (`SERVER_RESPONSE_WARN_MS = 3,500 ms`)
  - Local storage read latency (`STORAGE_READ_WARN_MS = 1,500 ms`)
  - Merge create latency (`MERGE_LATENCY_WARN_MS = 8,000 ms`)
  - Session create (`PRECREATE`) latency
  - Timeout rate (`>= 20%` step down) & Retry rate (`>= 30%` step down)
- **Hysteresis & Cooldowns:**
  - `MIN_SAMPLES_FOR_LATENCY_DECISION = 4`, `HYSTERESIS_ELEVATED_STREAK = 2`, `RECOVERY_HEALTHY_CHUNKS = 6`
  - `ERROR_COOLDOWN_MS = 45s`, `SERVER_THROTTLE_HOLD_MS = 90s`, `MEMORY_COOLDOWN_MS = 60s`, `RECOVERY_STEP_COOLDOWN_MS = 20s`
  - `onTrimMemory()`: `RUNNING_CRITICAL` / `COMPLETE` hard-clamps to `1` slot; `RUNNING_LOW`/`MODERATE` steps down by `1`.
- **Refuses to Step Up** while any server-throttle hold, memory throttle, or network throttle window is active.

---

## 4. Uplink Guard & Token-Bucket Rate Limiter (`TeraBoxCloudProvider.kt:56–173`)

| Constant | Value | Meaning |
|---|---|---|
| `UPLINK_GUARD_DL_THRESHOLD_BPS` | `600 KB/s` | Active built-in torrent download speed threshold triggering Uplink Guard |
| `UPLINK_GUARD_CAP_BPS` | `200 KB/s` | Maximum aggregate upload bandwidth when Uplink Guard triggers |
| `uplinkGuardEnabled` | default `true` | Controlled by `prefs.uplinkGuardEnabled` |
| `userUploadLimitKbps` | default `0` (unlimited) | User cap; effective limit = `min(userBps, guardBps)` when both active |

**Key Clarification (vs Previous Investigation):** Uplink Guard **does NOT pause uploads** and **does NOT prevent `UploadScheduler` from acquiring slots**. It smoothly throttles `RandomAccessSliceRequestBody.writeTo()` (`TeraBoxCloudProvider.kt:1003–1009`) down to **200 KB/s** via a thread-safe token bucket while torrent download speed exceeds 600 KB/s. If the uploader appears completely idle while downloading, the cause is NOT Uplink Guard — it is either zero files reaching `DOWNLOAD_COMPLETE`, unmounted/read-only drive, quarantined/conflict flags, or WorkManager backoff/retry queue.

---

## 5. Resumable Chunked Upload Protocol (`uploadFromFileResumable`, lines 1046–1849)

1. **Guards:** Rejects read-only drives, blank cookie header, missing files, and files `> MAX_SINGLE_FILE_BYTES` (`4,241,280,204 B` / `3.95 GB`).
2. **Remote Path Layout:** `/Torrents/<SanitizedTorrentName>/<NormalizedRelativePath>` (`ReconcileWorker.buildTorrentRootRemotePath`).
3. **Folder Preparation (`ensureFolderExists`, lines 868–957):** Checks `/api/list` per segment with in-memory `verifiedFolderCache` + `folderCacheMutex`; creates missing directories strictly with **`rtype=0`** (never auto-renames with `_YYYYMMDD_HHMMSS`).
4. **In-Process Path Mutex:** `lockForRemotePath(drive.id, fullPath)` serializes concurrent upload/merge of the same remote path.
5. **Pre-Upload Duplicate Check:** `findRemoteFile()` scans up to 50 pages (50,000 entries) at `/api/list`. If found with mismatched size (or mismatched MD5 for `<= 4 MB`), throws `RemotePathConflictException` (never overwrites or renames).
6. **Checkpoint Reuse (`isUploadSessionReusable`, lines 142–159):** Reuses Room `upload_checkpoints` row only if `driveId`, `remotePath`, `totalSizeBytes`, `chunkSizeBytes` match, `uploadId` is non-blank, and age `<= DEFAULT_MAX_UPLOAD_SESSION_AGE_MS` (`10 minutes`).
7. **Precreate Pacing:** Global `precreateMutex` enforces `PRECREATE_MIN_INTERVAL_MS = 3,000 ms` between `/api/precreate` calls (`rtype=0`, `autoinit=1`, `block_list` MD5 JSON).
8. **Dynamic Upload Host Discovery:** Calls `/rest/2.0/pcs/file?method=locateupload` (fallback: `c-jp.terabox.com`, `c-all.terabox.com`).
9. **Zero-Copy Streaming Chunks:** Uploads sequential **4 MB** slices via `RandomAccessSliceRequestBody` (`64 KB` socket buffer; `<1 MB` heap). Up to 3 attempts per chunk rotating across `uploadHosts`. Strict `validateChunkResponse()` rejects non-JSON HTTP 200 HTML bodies, non-zero `errno`, `31355`, `429`, `5xx`, and MD5 mismatches. Persists `UploadCheckpointEntity` after every chunk and calls `beforeChunk` (`verifyOrRenewLockOrThrow()`).
10. **Commit & Independent Verify (`/api/create`, lines 1615–1789):**
    - `validateMergeCreateResponse()` checks valid JSON, `errno == 0`, size, and single-chunk MD5.
    - **Mandatory `/api/list` Verification:** Calls `findRemoteFile()` at exact remote parent path and confirms exact byte size (+ MD5 if single-chunk) before returning `confirmedSize` and clearing the checkpoint.
    - Handles `errno = 31355` (up to `MAX_SESSION_31355_RETRIES = 3`), `errno = -8` (already exists -> verify metadata), transient `429`/`5xx`/timeouts (always re-checks `/api/list` before restarting to prevent duplicate commits!).

---

## 6. Worker Retries, Quarantine & Finalization (`TorrentFileUploadWorker.kt`)

- **WorkManager Policy:** `BackoffPolicy.EXPONENTIAL`, initial delay `15s`, network constraint `UNMETERED` if `prefs.wifiOnlyRemote` else `CONNECTED`.
- **Lease Lock:** `LEASE_DURATION_MS = 5 min`, renewed every `LOCK_RENEW_INTERVAL_MS = 30s`. On `UploadLockLostException`, worker aborts cleanly (`Result.success()`) without overwriting DB state or checkpoint.
- **Strike / Quarantine Policy:** `MAX_UPLOAD_STRIKES = 3`.
  - Strikes `1–2`: Keeps file stage at **`DOWNLOAD_COMPLETE`** (so libtorrent never re-downloads it!), marks transfer `FAILED` with retry message, returns `Result.retry()`.
  - Strike `3`: Marks `quarantined = true`, sets ledger status `FAILED`, returns `Result.failure()`.
- **`RemotePathConflictException`:** Immediately marks `stage = REMOTE_CONFLICT`, `remoteConflict = true`, `quarantined = true`, ledger `FAILED`, retains local file, returns `Result.failure()`.
