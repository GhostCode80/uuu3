# File Lifecycle & Safety — AirDrive Lite

> **Status:** `IMPLEMENTED`. Verified directly against `DriveModels.kt`, `TorrentCloudService.kt`, `TorrentFileUploadWorker.kt`, and `ReconcileWorker.kt`.

---

## 1. `FileLifecycleStage` State Machine

```mermaid
stateDiagram-v2
    [*] --> DISCOVERED : metadata synced
    DISCOVERED --> DOWNLOADING : scheduler sets Priority.DEFAULT
    DISCOVERED --> DOWNLOAD_COMPLETE : ReconcileWorker finds complete local file
    DOWNLOADING --> DOWNLOAD_COMPLETE : handleFileCompleted() verifies disk + handle
    DOWNLOAD_COMPLETE --> COMPLETED : Direct-to-Device mode (downloadToCloud=false)
    DOWNLOAD_COMPLETE --> UPLOAD_QUEUED : ensureTransferQueued() + WorkManager
    UPLOAD_QUEUED --> UPLOADING : TorrentFileUploadWorker claims lease & slot
    UPLOADING --> DOWNLOAD_COMPLETE : transient failure (strike 1-2, avoids re-download)
    UPLOADING --> REMOTE_VERIFICATION : /api/create commit or pre-check matched
    UPLOADING --> REMOTE_CONFLICT : RemotePathConflictException (quarantined)
    REMOTE_VERIFICATION --> REMOTE_VERIFIED : /api/list confirms exact size (+MD5 if <=4MB)
    REMOTE_VERIFIED --> LOCAL_DELETE_PENDING : Room TX marks cloudUploaded=true & Ledger=UPLOADED
    LOCAL_DELETE_PENDING --> COMPLETED : safe local delete confirmed (!file.exists())
    LOCAL_DELETE_PENDING --> LOCAL_DELETE_PENDING : DEFER_DELETE_SHARED_PIECE (wait sibling)
    REMOTE_CONFLICT --> [*] : retained locally for user review
    COMPLETED --> [*]
```

---

## 2. State Transition Table

| From Stage | To Stage | Trigger / Function | Guard / Invariant |
|---|---|---|---|
| *(new)* | `DISCOVERED` | `syncTorrentFilesToDb` (`TorrentCloudService.kt`) | Padding files detected via `isBitTorrentPaddingFile`; existing completed/uploaded rows preserved |
| `DISCOVERED` | `DOWNLOADING` | `SrtfScheduler` / `TraditionalScheduler` / `handleFileCompleted` advance (`TorrentCloudService.kt:2519`) | Eligible, not skipped/padding/quarantined/conflict, `<= 3.95 GB` for cloud |
| `DISCOVERED` / `DOWNLOADING` | `DOWNLOAD_COMPLETE` | `TorrentCloudService.handleFileCompleted()` (`:2369–2439`) or `ReconcileWorker` (`:168–178`) | **Physical check:** `exists && length == sizeBytes` + handle complete; Room TX commits BEFORE `Priority.IGNORE` |
| `DOWNLOAD_COMPLETE` | `UPLOAD_QUEUED` | `TorrentCloudService.handleFileCompleted()` (`:2541–2567`) or `ReconcileWorker` (`:179–195`) | Drive mounted & writable; `!quarantined && !remoteConflict`; unique WorkManager name `upload_${infoHash}_${fileIndex}` |
| `UPLOAD_QUEUED` | `UPLOADING` | `TorrentFileUploadWorker.doWork()` (`:188–203`) | `UploadScheduler.tryAcquire()` succeeded + `claimLockWithFence()` acquired |
| `UPLOADING` | `REMOTE_VERIFICATION` | `TeraBoxCloudProvider.uploadFromFileResumable()` (`:1140, 1291, 1657, 1704, 1734, 1779, 1803`) | Pre-upload check, `errno=-8`, `errno=31355` recovery, or post-commit `/api/create` |
| `REMOTE_VERIFICATION` | `REMOTE_VERIFIED` | `TorrentFileUploadWorker.doWork()` (`:288–289`) | `uploaded == expectedBytes` AND `/api/list` confirmed exact remote path & size |
| `REMOTE_VERIFIED` | `LOCAL_DELETE_PENDING` | `TorrentFileUploadWorker.doWork()` TX (`:292–319`) | Fence token still valid; persists `cloudUploaded=true` + `LedgerFileStatus.UPLOADED` **BEFORE** touching disk |
| `LOCAL_DELETE_PENDING` | `COMPLETED` | `TorrentFileUploadWorker.doWork()` (`:328–356`) or `sweepDeferredDeletions` | `autoUploadDeleteAfter == true`, `canSafelyDeleteLocalFile() == true`, and physical deletion confirmed (`!localFile.exists()`) |
| `UPLOADING` | `DOWNLOAD_COMPLETE` | `TorrentFileUploadWorker` catch (`:411–413`) | Upload strike `< 3`; keeps `DOWNLOAD_COMPLETE` so libtorrent never re-downloads |
| `UPLOADING` | `REMOTE_CONFLICT` | `TorrentFileUploadWorker` (`:372–399`) | Size or MD5 mismatch on existing remote path; sets `remoteConflict=true`, `quarantined=true`, ledger `FAILED` |
| `UPLOADING` | *(quarantined)* | `TorrentFileUploadWorker` (`:408–416`) | Upload failures `>= MAX_UPLOAD_STRIKES (3)`; sets `quarantined=true`, ledger `FAILED` |

> **Skip/Padding Note:** `TorrentFilePriority.SKIP` and `isEffectivePadding == true` are excluded from completion, upload, and unfinished-piece-overlap checks (`TorrentFileUploadWorker.kt:324`, `ReconcileWorker.kt:109`).

---

## 3. `LedgerFileStatus` Invariants

Stored in `torrent_task_ledger` keyed by `"${infoHash}::$fileIndex"` so completion survives torrent removal/re-addition and app restarts.

- **Never Downgrade `UPLOADED`:** Both `TorrentFileUploadWorker.kt:73` and `TorrentCloudService.handleFileCompleted():2378` treat `ledgerRow.statusEnum == LedgerFileStatus.UPLOADED` as terminal and refuse to re-upload or re-download.
- **Written Atomically Before Local Delete:** `TorrentFileUploadWorker.kt:292–319` commits `LedgerFileStatus.UPLOADED` inside the same Room transaction as `LOCAL_DELETE_PENDING` and `cloudUploaded = true`.
- **Conflict / Permanent Failure:** `RemotePathConflictException` and 3-strike quarantine update ledger status to `FAILED` (`TorrentFileUploadWorker.kt:382–386, 415`).

---

## 4. Shared-Piece Safety & Safe Local Deletion

BitTorrent pieces often span across file boundaries. Deleting a verified uploaded file while an unfinished neighboring file shares its boundary piece would corrupt or force re-downloading that piece.

### How Overlap Is Checked (Confirmed Duplicate Implementation!)
1. **Instance method:** `TorrentCloudService.sharesPieceWithUnfinishedUnsafe()` (`TorrentCloudService.kt:3176–3198`) — runs **inside `engineLock`**.
2. **Companion static helper:** `TorrentCloudService.canSafelyDeleteLocalFile(infoHash, fileIndex, unfinishedIndices)` (`TorrentCloudService.kt:4007–4028`) — called by `TorrentFileUploadWorker.kt:329` and `ReconcileWorker.kt:128`.
   - **CONFIRMED RISK:** Does **NOT** acquire `engineLock` when reading `activeSessionRef`.
   - **CONFIRMED RISK:** Returns **`true`** (fail-open!) if `activeSessionRef == null` (i.e., when engine session is shut down), whereas exceptions fall back to `.getOrDefault(false)` (fail-safe).

### Deferred Deletion Recovery
- If `canSafelyDeleteLocalFile()` returns `false`, `TorrentFileUploadWorker.kt:357–359` logs `DEFER_DELETE_SHARED_PIECE` and keeps the file at `LOCAL_DELETE_PENDING` on disk.
- Whenever any sibling file finishes uploading, `TorrentCloudService.handleWorkerVerified()` (`TorrentCloudService.kt:2580–2582`) invokes `sweepDeferredDeletions(t, hash)` to re-evaluate and delete previously deferred files.

---

## 5. Crash-Safe Deletion Ordering Guarantee

The mandatory ordering in `TorrentFileUploadWorker.kt:286–356` ensures zero silent data loss on crash/LMK kill:
1. Remote `/api/list` verifies exact remote file existence and size (+ MD5 if `<= 4 MB`).
2. `stage = REMOTE_VERIFIED` persisted to Room.
3. Single Room `@Transaction` commits `TransferStatus.COMPLETED`, `stage = LOCAL_DELETE_PENDING`, `cloudUploaded = true`, `LedgerFileStatus.UPLOADED`, and torrent `uploadedBytes`.
4. `prepareHandleForLocalDelete()` prepares libtorrent handle.
5. `localFile.delete()` executes and `!localFile.exists()` is verified.
6. Empty parent subfolders pruned inside `saveDir`.
7. `stage = COMPLETED` and `localDeleted = true` persisted **only after** physical disappearance is confirmed.

If the process is killed between steps 3 and 7, the next startup/reconcile sees `cloudUploaded = true` + `LOCAL_DELETE_PENDING`, never re-uploads, and cleans up the local copy once shared-piece safety permits.

---

## 6. Quarantine & Manual Recovery

- **Quarantine Triggers:**
  - `3` consecutive upload failures (`MAX_UPLOAD_STRIKES = 3`).
  - `RemotePathConflictException` (remote file exists with mismatched size or MD5).
- **Quarantine Effects:** Skipped by `SrtfScheduler`, `TraditionalScheduler`, `handleFileCompleted()`, and `TorrentFileUploadWorker`. Local file is retained untouched.
- **Manual Recovery:** User can trigger "Verify & Sync Files" (`ReconcileWorker.enqueue(context, torrentId)`) or retry a quarantined file via `AirMountViewModel.retryQuarantinedFile()` (`MainActivity.kt:248`).
