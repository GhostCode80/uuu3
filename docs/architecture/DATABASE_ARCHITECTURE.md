# Database Architecture — AirDrive Lite

> **Status:** `IMPLEMENTED` unless otherwise labeled. Verified directly against `AirMountDatabase.kt`, `DriveModels.kt`, `DriveDaos.kt`, `TorrentProgressModels.kt`, and `PreferencesRepository.kt`.

---

## 1. Storage Technology Split

| Store | Library / Mechanism | File / Name | Purpose |
|---|---|---|---|
| **Structured Relational Store** | Room `2.7.0` (SQLite) | `airmount_db` (v10) | Drives, transfers, logs, pinned files, torrents, torrent files, upload checkpoints, persistent completion ledger |
| **Preferences Store** | DataStore Preferences `1.1.7` | `airmount_prefs` | Engine profiles, caps, adaptive thresholds, stall detector, proxy, IP filter, remote server config & PBKDF2 PIN hash |
| **Encrypted Credentials** | `CredentialVault` (file: `CredentialVault.kt`) | encrypted strings in `drives.encryptedPassword` & `proxyEncPassword` | Drive passwords, TeraBox cookies/session bundles, proxy password |
| **Ring-Buffered Log Files** | Flat TSV / JSONL files | `app_events.log`, `download_speed_log.tsv`, `Torrents/.logs/*.jsonl` | High-frequency logs kept out of Room to avoid SQLite/eMMC 5.1 flash churn |
| **SharedPreferences (Diagnostics)** | `diag_prefs`, `dl_speed_prefs` | Android SharedPrefs | `last_recorded_exit_ts`, all-time peak DL/UL speed records |

- **Schema Export:** `exportSchema = false` (`AirMountDatabase.kt:24`). No JSON schema snapshot files are tracked in git.
- **Journal Mode:** Default Room `AUTOMATIC` (uses WAL on modern Android APIs); no explicit `setJournalMode(...)` or PRAGMA checkpointing is configured.
- **Fallback Policy:** No `fallbackToDestructiveMigration()` is configured (`AirMountDatabase.kt:202–220`).

---

## 2. Entity-Relationship Diagram

> **Important:** **Zero `@ForeignKey` constraints** are declared anywhere in `AirMountDatabase`. All relationships below are logical/application-managed via string identifiers.

```mermaid
erDiagram
    drives ||--o{ transfers : "targetDriveId / sourceDriveId (logical)"
    drives ||--o{ torrents : "targetDriveId (logical)"
    drives ||--o{ pinned_files : "driveId (logical)"
    torrents ||--o{ torrent_files : "torrentId (logical)"
    torrents ||--o{ torrent_task_ledger : "infoHash (logical)"
    torrent_files ||--o| upload_checkpoints : "fileRowId (logical)"
    torrent_files ||--o| torrent_task_ledger : "infoHash::fileIndex (logical)"
    drives ||--o{ connection_logs : "driveId (logical)"

    drives {
        string id PK
        string name
        string letter
        string protocol
        string hostUrl
        string basePath
        string encryptedPassword
        boolean isMounted
        boolean readOnly
        long totalSpaceBytes
        long usedSpaceBytes
        long lastConnectedMs
    }
    torrents {
        string id PK
        string name
        string infoHash
        string magnetOrUri
        string saveDir
        string state
        boolean downloadToCloud
        string targetDriveId
        string targetCloudPath
        boolean sequential
        string engineProfile
        long totalBytes
        long downloadedBytes
        long uploadedBytes
        string resumeDataPath
    }
    torrent_files {
        string id PK "torrentId::fileIndex"
        string torrentId IDX
        int fileIndex
        string fileName
        string relativePath
        long sizeBytes
        long downloadedBytes
        long uploadedBytes
        string priority
        string stage
        boolean cloudUploaded
        boolean localDeleted
        boolean isPadding
        boolean quarantined
        boolean remoteConflict
        int uploadFailures
        string remotePath
    }
    torrent_task_ledger {
        string id PK "infoHash::fileIndex"
        string infoHash IDX
        int fileIndex
        string relativePath
        long expectedSize
        string status
        string remotePath
        long updatedAtMs
    }
    upload_checkpoints {
        string fileRowId PK
        string driveId
        string remotePath
        string workingHost
        string uploadId
        string blockListJson
        long totalSizeBytes
        int chunkSizeBytes
        int nextPartSeq
        long uploadedBytes
        long updatedAtMs
    }
    transfers {
        string id PK
        string fileName
        string type
        string status
        string sourceDriveId
        string sourcePath
        string targetDriveId
        string targetPath
        long totalBytes
        long transferredBytes
        long speedBytesPerSec
        string errorMessage
        string workerLockOwner
        long lockTimestamp
        long lockExpiresAt
        long fencingToken
    }
    pinned_files {
        string id PK
        string driveId
        string remotePath
    }
    connection_logs {
        long id PK
        string driveId
        string message
        long timestampMs
    }
```

---

## 3. Room Entities (All 8 Tables)

Verified from `AirMountDatabase.kt:12–23` and `DriveModels.kt`.

1. **`drives`** (`DriveEntity`): Virtual mounted drive definitions. `encryptedPassword` stores encrypted credentials / TeraBox session bundle JSON (never plaintext).
2. **`transfers`** (`TransferEntity`): Upload/download/sync transfer records. Added lease-fencing columns (`workerLockOwner`, `lockTimestamp`, `lockExpiresAt`, `fencingToken`) for multi-worker exclusion across `TorrentFileUploadWorker` instances.
3. **`connection_logs`** (`ConnectionLogEntity`): Historical drive connection event log.
4. **`pinned_files`** (`PinnedFileEntity`): Offline-pinned files from mounted drives.
5. **`torrents`** (`TorrentEntity`): Core torrent record. Key fields include `infoHash` (40-char lowercase hex once metadata resolves), `downloadToCloud`, `targetDriveId`, `targetCloudPath`, `sequential`, `engineProfile` (`SEQUENTIAL` / `TRADITIONAL`), `state` (`TorrentState`), `saveDir`, `resumeDataPath`, byte counters, speeds, peer/seed counts.
6. **`torrent_files`** (`TorrentFileEntity`): Per-file state keyed by composite string `id = "$torrentId::$fileIndex"`. Tracks `stage` (`FileLifecycleStage`), `priority` (`TorrentFilePriority`), `cloudUploaded`, `localDeleted`, `isPadding`, `quarantined`, `remoteConflict`, `uploadFailures`, `remotePath`, `downloadedBytes`, `uploadedBytes`.
7. **`upload_checkpoints`** (`UploadCheckpointEntity`): Resumable TeraBox chunk upload state keyed by `fileRowId`. Stores `workingHost`, `uploadId`, `blockListJson` (array of 4 MB slice MD5s), `chunkSizeBytes`, `nextPartSeq`, `uploadedBytes`, `updatedAtMs`. **Redaction note:** `uploadId` is a sensitive server session token and is redacted by `BlackBoxLogger`.
8. **`torrent_task_ledger`** (`TorrentTaskLedgerEntity`): Durable cross-delete/cross-re-add completion ledger keyed by `id = "${infoHash}::$fileIndex"`. Status enum `LedgerFileStatus` (`PENDING`, `DOWNLOADED`, `UPLOADED`, `FAILED` — verify exact values in `DriveModels.kt` when auditing specific queries).

---

## 4. Database Migrations (`AirMountDatabase.kt`)

| Migration | Status | Notes |
|---|---|---|
| `1 -> 2`, `2 -> 3`, `3 -> 4` | **MISSING** | Upgrades from schema versions 1–3 will throw `IllegalStateException` (no migrations and no destructive fallback). |
| `MIGRATION_4_5` | `IMPLEMENTED` | Registered in `Room.databaseBuilder().addMigrations(...)`. |
| `MIGRATION_5_6` | `IMPLEMENTED` | Registered. |
| `MIGRATION_6_7` | `IMPLEMENTED` | Registered. |
| `MIGRATION_7_8` | `IMPLEMENTED` | Registered. |
| `MIGRATION_8_9` | `IMPLEMENTED` | Registered. |
| `MIGRATION_9_10` | `IMPLEMENTED` | Added `engineProfile` (and related dual-profile columns). |

---

## 5. Key DAOs & Atomic Operations (`DriveDaos.kt`)

- **`TransferDao` (Lease Locking & Fencing):**
  - `claimLockWithFence(id, owner, nowMs, leaseDurationMs): Long?` — Room `@Transaction` conditional UPDATE incrementing monotonic `fencingToken` when unlocked or expired.
  - `renewLockWithFence(id, owner, fencingToken, nowMs, leaseExpiresAt): Int` — Returns `0` if another worker superseded the lease.
  - `updateProgressWithFence(...)`: Guards every progress/completion write against stale workers.
  - `releaseLockWithFence(id, owner, fencingToken)` — Safe conditional release in `finally`.
  - `deleteDuplicateFailures(driveId, remotePath, keepId)` & `pruneCompletedHistory(max)`.
- **`TorrentDao`:**
  - `getAllSync()`, `getById(id)`, `getByHash(hash)`, `updateState(id, state, errorMsg)`, `addUploadedBytes(id, delta)`.
  - **`setEngineProfileForAllActive(profile)` (`DriveDaos.kt:350–351`) — CONFIRMED BUG:**
    ```sql
    WHERE state IN ('QUEUED', 'FETCHING_METADATA', 'DOWNLOADING', 'WAITING_SPACE', 'PAUSED', 'PAUSED_BUFFER', 'SEEDING')
    ```
    Actual `TorrentState` enum values (`DriveModels.kt:29–38`) are `QUEUED`, `METADATA`, `DOWNLOADING`, `PAUSED_CAP`, `UPLOADING`, `PAUSED`, `COMPLETED`, `ERROR`. Thus `METADATA`, `PAUSED_CAP`, and `UPLOADING` rows are silently skipped during global profile switch!
- **`TorrentFileDao`:**
  - `getForTorrentSync(torrentId)`, `getById(id)`, `updateProgress(id, bytes)`, `updateUploadedBytes(id, bytes)`, `updateStage(id, stage)`, `markUploadedAndDeleted(id, deleted, stage, remotePath)`, `updateRemoteStatus(id, stage, remotePath, conflict, quarantined)`, `recordUploadFailure(id, attempts, quarantine)`.
- **`TorrentTaskLedgerDao`:**
  - `getByHashAndIndex(infoHash, fileIndex)`, `updateStatus(id, status, remotePath)`.
- **`UploadCheckpointDao`:**
  - `getById(fileRowId)`, `upsert(entity)`, `deleteById(fileRowId)`.

---

## 6. Authoritative vs Derived State

| Fact | Authoritative Source | Derived / Cached Mirror |
|---|---|---|
| Local file download completion | Physical disk (`localFile.exists() && length == sizeBytes`) + `libtorrent4j` `fileProgress()` | `torrent_files.downloadedBytes`, `torrent_files.stage` |
| Cloud upload completion | TeraBox `/api/list` exact path + byte size (+ MD5 if `<= 4 MB`) | `torrent_files.cloudUploaded`, `torrent_task_ledger.status = UPLOADED`, `transfers.status = COMPLETED` |
| Active upload worker ownership | `transfers` lease (`workerLockOwner`, `fencingToken`, `lockExpiresAt`) | `UploadScheduler.activeSlotMap` (in-memory), `TorrentCloudService.activeWorkerUploadKeys` |
| Active engine profile | `airmount_prefs` (`torrent_engine_profile`) | `TorrentCloudService._activeEngineProfile`, `torrents.engineProfile` |
| Sandbox disk usage | Recursive scan of `torrent_sandbox` | `TorrentCloudService.cachedSandboxBytes`, `_sandboxUsedBytes` |

---

## 7. Known Race Conditions & Integrity Risks

1. **No Foreign Keys:** Deleting a `torrents` row does not cascade-delete `torrent_files`, `upload_checkpoints`, or `transfers` at the SQLite level; cleanup relies solely on Kotlin callers.
2. **Dual-Write Consistency:** `TorrentCloudService.pollStatsAndGuardSandbox()` / `syncTorrentFilesToDb` and `TorrentFileUploadWorker` both update `torrent_files.stage`; protection relies on monotonic stage checks and `fileCompletionLocks` (in-process only) + Room transactions.
3. **Blocking `runBlocking` in `onProgress`:** `TorrentFileUploadWorker.kt:225` and `265` execute `runBlocking { db... }` inside synchronous OkHttp/callback lambdas on `Dispatchers.IO`, which can starve IO threads if Room locks briefly under heavy eMMC writes.
4. **Inconsistent `engineProfile` SQL update:** See confirmed bug in `TorrentDao.setEngineProfileForAllActive` above.
5. **Missing Migrations `1–4`:** Legacy installs below v4 cannot migrate cleanly.
