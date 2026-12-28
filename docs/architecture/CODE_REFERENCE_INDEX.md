# Code Reference Index — AirDrive Lite

> **Inventory Scope:** 77 main Kotlin source files (~38,577 lines), 11 unit/Robolectric test files, 1 instrumented test template. Inspection depth is marked explicitly per file (`FULL`, `PARTIAL`, `LISTED/SKIMMED`).

---

## 1. Core App & Root

| Component | File Path | Responsibility | Lines | Inspected |
|---|---|---|---|---|
| `AirMountApp` | `app/src/main/java/com/example/AirMountApp.kt` | Application bootstrap, crash handler, logger init, watchdog schedule, `tempCacheDir`, `lruStreamingCache` lazy | 127 | `FULL` |
| `MainActivity` | `app/src/main/java/com/example/MainActivity.kt` | Edge-to-edge Compose host, magnet intent ingestion, permission prompt, navigation & dialogs | 717 | `PARTIAL` (lines 1–250) |

## 2. Data Layer (`com.example.data`)

| Component | File Path | Responsibility | Lines | Inspected |
|---|---|---|---|---|
| `AirMountDatabase` | `data/AirMountDatabase.kt` | Room DB v10 (`airmount_db`), 8 entities, migrations `4_5`..`9_10` | 308 | `FULL` |
| `CredentialVault` | `data/CredentialVault.kt` | Encryption/decryption for drive credentials & proxy password | 68 | `FULL` |
| `DriveDaos` | `data/DriveDaos.kt` | All Room DAOs including lease-fenced `TransferDao` & `TorrentDao` | 546 | `FULL` |
| `DriveModels` | `data/DriveModels.kt` | Entities, enums (`TorrentState`, `FileLifecycleStage`, `LedgerFileStatus`, etc.), `AppPreferences` | 667 | `FULL` |
| `PreferencesRepository` | `data/PreferencesRepository.kt` | DataStore (`airmount_prefs`) persistence + validation bounds | 483 | `PARTIAL` (lines 1–160 + adaptive edits) |
| `TorrentProgressModels` | `data/TorrentProgressModels.kt` | Dual progress aggregation & dashboard/file UI models | 441 | `FULL` |

## 3. Torrent Engine (`com.example.torrent`)

| Component | File Path | Responsibility | Lines | Inspected |
|---|---|---|---|---|
| `TorrentCloudService` | `torrent/TorrentCloudService.kt` | God-service: libtorrent4j session, alert handler, dual schedulers, stall watchdog, RAM guard, sandbox cap, notifications, WakeLock/WifiLock, `RemoteControlServer`, static companion helpers | 4,151 | `PARTIAL` (nearly full; minor gaps in lines 120–230, 1695–2080, 2800–3015) |
| `TorrentEngineProfile` | `torrent/TorrentEngineProfile.kt` | `SEQUENTIAL` / `TRADITIONAL` profile enums, piece selection & seeding behavior | 70 | `FULL` |
| `SrtfScheduler` | `torrent/SrtfScheduler.kt` | Sequential/SRTF file priority scheduler + `computeAdaptiveWindow()` | 438 | `FULL` |
| `TraditionalScheduler` | `torrent/TraditionalScheduler.kt` | Traditional swarm scheduler + adaptive sandbox buffering (`6/2/1`) + `isPhysicallyComplete()` | 382 | `FULL` |
| `StallDetector` | `torrent/StallDetector.kt` | Low-speed & stall detection with grace period | 253 | `FULL` |
| `TorrentFileStorage` | `torrent/TorrentFileStorage.kt` | Local `.torrent` caching (`25 MB` cap) | 134 | `FULL` |
| `TorrentTrackers` | `torrent/TorrentTrackers.kt` | Public trackers + remote `.torrent` download (`25 MB` cap) | 109 | `FULL` |
| `LibreTorrentBridge` | `torrent/LibreTorrentBridge.kt` | Magnet builder (`buildMagnetFromInfoHash`, used by `AirMountViewModel.kt:1324`) | 108 | `FULL` |
| `IpFilterParser` | `torrent/IpFilterParser.kt` | IP filter blocklist parsing | 98 | `FULL` |
| `CompletionNotifier` | `torrent/CompletionNotifier.kt` | Completion notifications & history cap constant | 120 | `FULL` |

## 4. Workers (`com.example.workers`)

| Component | File Path | Responsibility | Lines | Inspected |
|---|---|---|---|---|
| `UploadScheduler` | `workers/UploadScheduler.kt` | Global singleton upload pool (1–4, default 2) with multi-signal adaptive stepping | 741 | `FULL` |
| `TorrentFileUploadWorker` | `workers/TorrentFileUploadWorker.kt` | Unique WorkManager uploader with Room fencing lease, strikes, conflict & safe delete | 503 | `FULL` |
| `GlobalUploadCoordinator` | `workers/GlobalUploadCoordinator.kt` | Compatibility facade delegating to `UploadScheduler` | 33 | `FULL` |
| `ReconcileWorker` | `workers/ReconcileWorker.kt` | Local sandbox & TeraBox `/api/list` reconciliation worker | 319 | `FULL` |
| `ServiceWatchdogWorker` | `workers/ServiceWatchdogWorker.kt` | 15-min periodic service health watchdog (`uk_uploader_service_watchdog`) | 71 | `FULL` |
| `AutoUploadWorker` | `workers/AutoUploadWorker.kt` | 15-min SAF folder watcher uploading to `/AutoCloud` | 214 | `FULL` |

## 5. Cloud & Storage Protocols (`com.example.protocol`)

| Component | File Path | Responsibility | Lines | Inspected |
|---|---|---|---|---|
| `TeraBoxCloudProvider` | `protocol/TeraBoxCloudProvider.kt` | Multi-mirror TeraBox client, Uplink Guard, 4 MB resumable upload, strict validators | 2,054 | `FULL` |
| `TeraBoxCookieHelper` | `protocol/TeraBoxCookieHelper.kt` | Universal cookie/bundle parser, merger, sensitive clipboard helper | 380 | `FULL` |
| `CloudProvider` | `protocol/CloudProvider.kt` | `CloudProvider` interface, `ClientAdapter`, `BridgeCloudProvider` | 79 | `FULL` |
| `DriveClientFactory` | `protocol/DriveClientFactory.kt` | Factory for all protocols + `OfflineCacheManager` | 80 | `FULL` |
| `DriveClient` | `protocol/DriveClient.kt` | Base `DriveClient` interface & `PathUtils` | 139 | `LISTED` |
| `LocalDriveClient` | `protocol/LocalDriveClient.kt` | App-internal local vault drive client | 199 | `LISTED` |
| `SafDriveClient` | `protocol/SafDriveClient.kt` | Android SAF DocumentFile drive client | 288 | `LISTED` |
| `WebDavDriveClient` | `protocol/WebDavDriveClient.kt` | WebDAV client *(NOTE: contains `trustAll` `X509TrustManager` at `:53`)* | 434 | `GREPPED` |
| `S3CloudProvider` | `protocol/S3CloudProvider.kt` | S3-compatible object storage client | 253 | `LISTED` |
| `FtpDriveClient` | `protocol/FtpDriveClient.kt` | FTP socket client | 338 | `LISTED` |
| `HttpIndexDriveClient` | `protocol/HttpIndexDriveClient.kt` | HTTP directory index read-only client | 153 | `LISTED` |
| `PooledCloudProvider` | `protocol/PooledCloudProvider.kt` | Virtual pooled drive aggregator | 120 | `LISTED` |
| `LruStreamingCache` | `protocol/LruStreamingCache.kt` | LRU streaming cache (lazy-init in `AirMountApp`) | 78 | `LISTED` |
| `TransferEngine` | `protocol/TransferEngine.kt` | Generic drive-to-drive transfer runner | 377 | `LISTED` |

## 6. Diagnostics (`com.example.diagnostics`)

| Component | File Path | Responsibility | Lines | Inspected |
|---|---|---|---|---|
| `AppEventLogger` | `diagnostics/AppEventLogger.kt` | Ring-buffered TSV event log (`240` events) + `ApplicationExitInfo` | 249 | `FULL` |
| `BlackBoxLogger` | `diagnostics/BlackBoxLogger.kt` | Structured JSONL flight recorder (15 MB cap), redaction, data-flow & interruptions | 1,036 | `FULL` |
| `DeviceProfile` | `diagnostics/DeviceProfile.kt` | `ULTRA_LIGHT` / `BALANCED` / `STANDARD` hardware profiles | 239 | `FULL` |
| `DiagnosticsAnalyzer` | `diagnostics/DiagnosticsAnalyzer.kt` | 8-domain JSONL streaming bottleneck analyzer | 603 | `FULL` |
| `DownloadSpeedLogger` | `diagnostics/DownloadSpeedLogger.kt` | Peak DL/UL & 120-sample speed recorder | 297 | `FULL` |
| `SystemTelemetryMonitor` | `diagnostics/SystemTelemetryMonitor.kt` | `MemoryPressureController` + battery/thermal/network/PSS/CPU monitor | 465 | `FULL` |

## 7. System Integration & PC Remote (`provider/`, `receiver/`, `remote/`)

| Component | File Path | Responsibility | Lines | Inspected |
|---|---|---|---|---|
| `AirMountDocumentsProvider` | `provider/AirMountDocumentsProvider.kt` | Android SAF `DocumentsProvider` exposing mounted drives | 233 | `FULL` |
| `BootCompletedReceiver` | `receiver/BootCompletedReceiver.kt` | Auto-resume on device boot & quickboot | 46 | `FULL` |
| `RemoteAuthHelper` | `remote/RemoteAuthHelper.kt` | PBKDF2-HMAC-SHA256 PIN hashing (100k iter), session token, LAN/VPN IPv4 listing | 113 | `FULL` |
| `RemoteControlServer` | `remote/RemoteControlServer.kt` | Embedded HTTP/1.1 server (`/api/status`, `/api/watchdog`, `/api/torrents/*`, `/api/transfers/action`) | 889 | `PARTIAL` (lines 1–250 + route grep) |
| `RemoteControlWebUi` | `remote/RemoteControlWebUi.kt` | Embedded single-page HTML/JS dashboard | 1,687 | `LISTED` |

## 8. UI Layer (`ui/viewmodel/`, `ui/components/`, `ui/screens/`, `ui/theme/`)

Not fully audited line-by-line during this backend architecture extraction:
- **ViewModel:** `AirMountViewModel.kt` (1,854 lines) — `PARTIAL` (function index via grep).
- **Theme (3 files):** `Color.kt` (75), `Theme.kt` (91), `Type.kt` (94) — `LISTED`.
- **Components (7 files):** `BatteryOptimizationHelper.kt` (123), `EngineProfileToggle.kt` (227), `HelpInfo.kt` (372), `LiquidGlass.kt` (506), `SharedComponents.kt` (300), `TorrentActionSheet.kt` (754), `TorrentFolderTree.kt` (414) — `LISTED`.
- **Screens (17 files):** `AddEditDriveSheet.kt` (610), `BlackBoxLogScreen.kt` (885), `ConveyorStatusCard.kt` (348, partially read), `DashboardScreen.kt` (657), `DownloadLogSection.kt` (445), `DrivesScreen.kt` (703), `EngineSettingsDialogs.kt` (971), `EventLogSection.kt` (465), `ExplorerScreen.kt` (952), `PcRemoteControlCard.kt` (305), `SettingsScreen.kt` (1,188), `TeraBoxLoginSheet.kt` (965), `TeraBoxWebBrowserDialog.kt` (298), `TorrentDetailsScreen.kt` (702), `TorrentsScreen.kt` (1,431), `TraditionalSettingsSection.kt` (355, `FULL`), `TransfersScreen.kt` (557).

## 9. Tests (`app/src/test/` & `app/src/androidTest/`)

Unit/Robolectric suites (11 files, `LISTED` unless noted): `AdaptiveTraditionalSchedulerTest.kt` (`FULL`), `AdvancedDiagnosticsAndReliabilityTest.kt`, `ConcurrentUploadAndReconcileTest.kt`, `DualProfileEngineTest.kt` (`FULL`), `ExampleRobolectricTest.kt`, `ExampleUnitTest.kt`, `LargeTorrentStreamingAndRetryTest.kt` (`FULL`), `LowSpeedWatchdogTest.kt`, `ReliabilityPatchTest.kt`, `SequentialReliabilityV8Test.kt`, `TargetedPerfReliabilityTest.kt`.
Instrumented template (1 file, `LISTED`): `ExampleInstrumentedTest.kt`.

## 10. Dead Code, Unused Imports, Duplicates & Tight Coupling

- **Unused Constants:** `TorrentCloudService.IMMEDIATE_DELETE_MIN_BYTES` (`:3744`), `TorrentCloudService.WATCHDOG_INTERVAL_MS` (`:3749`).
- **Unused Import:** `TorrentCloudService.kt:45` imports `GlobalUploadCoordinator` but never references it.
- **Duplicate Logic:** Shared-piece check duplicated between `sharesPieceWithUnfinishedUnsafe()` (`:3176–3198`, locked) and `canSafelyDeleteLocalFile()` (`:4007–4028`, unlocked & fail-open).
- **God-Class / Single Point of Failure:** `TorrentCloudService.kt` (**4,151 lines**, 102 functions) couples libtorrent4j native lifecycle, alert dispatch, dual schedulers, stall watchdog, RAM guard, sandbox accounting, `RemoteControlServer`, notifications, WakeLock/WifiLock, and static companion methods.
- **Secondary Monoliths:** `TeraBoxCloudProvider.kt` (2,054 lines), `AirMountViewModel.kt` (1,854 lines), `RemoteControlWebUi.kt` (1,687 lines), `TorrentsScreen.kt` (1,431 lines).
