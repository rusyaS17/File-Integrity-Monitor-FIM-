# Architecture

## Overview

FIM SENTINEL is a Java 17 desktop application built with JavaFX and FXML. The main composition root is `DesktopServiceContext`; it creates one shared set of application services and repositories for the JavaFX screens, and the API uses the same application services. The console entry point is a separate adapter over the same core and persistence components.

The code uses package boundaries rather than Maven submodules or a dependency-injection framework. Dependencies are wired explicitly in constructors. This keeps the build as one Maven artifact and makes the runtime graph visible in `DesktopServiceContext`.

```mermaid
flowchart TB
    subgraph Presentation
        Screens[JavaFX FXML screens and controllers]
        Console[Console Main]
        Router[API router]
    end

    subgraph Application
        Context[DesktopServiceContext]
        Services[Query, scan, monitoring, and baseline services]
        Coordinator[BaselineRuntimeCoordinator]
        Tasks[BackgroundTaskService]
    end

    subgraph Core
        Watcher[FileWatcher and WatchEventDebouncer]
        Processor[EventProcessor]
        Scanner[DirectoryScanner and IntegrityChecker]
        Hash[HashCalculator]
        Baseline[BaselineManager and BaselineFileTransaction]
    end

    subgraph Persistence
        FileRepo[FileRepository]
        EventRepo[EventRepository]
        DB[DatabaseManager]
        SQLite[(fim.db)]
    end

    Screens --> Context
    Context --> Services
    Console --> Services
    Router --> Services
    Services --> Coordinator
    Services --> Tasks
    Services --> Processor
    Processor --> Scanner
    Processor --> FileRepo
    Processor --> EventRepo
    Watcher --> Processor
    Scanner --> Hash
    Scanner --> Baseline
    Services --> Baseline
    FileRepo --> DB
    EventRepo --> DB
    DB --> SQLite
        Baseline --> BaselineFiles[baseline.txt, .hmac sidecar, .bak, transaction journal]
        Baseline --> HmacKey[Per-user HMAC key outside application data]
```

## Layer Responsibilities

### Presentation Layer

- `desktop/FimDesktopApplication` starts JavaFX, the shared service context, and the local API server.
- FXML resources under `src/main/resources/kz/kaznaru/fim/desktop/view/` define the screens; `fim-sentinel.css` holds the dark theme.
- Controllers request work from `DesktopServiceContext`, display immutable snapshots, and marshal asynchronous completions back to the JavaFX application thread.
- `ScreenNavigator` loads the destination FXML and disposes the previous controller. Controllers cancel pending UI tasks and unregister listeners when disposed.
- `console/Main` adapts command-line requests to scanning, monitoring, baseline creation, and SQLite persistence.

### Application Layer

The `application` package coordinates use cases without owning JavaFX widgets or SQL statements. It contains:

- `DashboardQueryService`, `EventHistoryQueryService`, `FileMonitoringQueryService`, and `SettingsQueryService` for read models.
- `MonitoringService` for watcher, debounce, reconciliation, and shutdown lifecycle.
- `EventProcessor` for reconciling watcher notifications with current filesystem state.
- `ScanPersistenceService` for atomic persistence of observed state and event transitions.
- `BaselineCreationService` for the protected initial-baseline workflow.
- `BaselineHmacService` and `BaselineIntegrityGuard` for Baseline authentication and fail-closed runtime checks.
- `BackupService`, `BackupVerificationService`, and `RestoreService` for manifest-backed copies of active Baseline files, integrity checks, and guarded restoration.
- `ScanJobService` for bounded asynchronous API scans and their in-memory status.
- `BackgroundTaskService` for a bounded executor used by desktop background operations.
- `BaselineRuntimeCoordinator` for operation leases and baseline maintenance coordination.

### Core Layer

The `core` package contains filesystem and baseline operations:

- `FileWatcher` registers the root and existing nested directories with `WatchService`, adds registrations for new directories, and forwards create/modify/delete/overflow/error notifications.
- `WatchEventDebouncer` coalesces rapid modify notifications by normalized path.
- `DirectoryScanner` walks the monitored tree and compares SHA-256 hashes with an immutable baseline snapshot.
- `HashCalculator` streams file bytes into the JDK SHA-256 `MessageDigest`; it does not load an entire file into memory.
- `BaselineManager` reads and validates the versioned baseline format. The desktop and console startup paths authenticate primary bytes before asking it to parse them; they do not load an unauthenticated `.bak` as a fallback.
- `BaselineFileTransaction` stages baseline writes, records a same-directory journal, preserves the prior primary as a backup during replacement, and exposes inspection and recovery operations.

### Persistence Layer

`DatabaseManager` opens short-lived SQLite JDBC connections, enables foreign keys, applies a 5-second busy timeout, initializes the schema, and provides transaction helpers. `FileRepository` stores the latest file state; `EventRepository` stores event history and aggregates UTC activity buckets. SQL values are parameterized. Backup and restore events use the same `file_events` history table and do not create synthetic rows in `monitored_files`.

Repositories are constructed once for the shared application context, but they do not retain a JDBC connection. A scan's state upserts and event inserts share one database transaction. File Monitoring reads its file count and recent events within one read transaction so the screen sees one SQLite snapshot. Dashboard panels issue separate repository queries, so a concurrent scan can cause a small cross-panel snapshot difference.

### API Layer

`LocalApiServer` uses the JDK HTTP server and binds to `127.0.0.1`. `ApiRouter` validates methods, query parameters, identifiers, and request body size, then calls `ApiQueryService` or `ScanJobService`. Response records in `ApiDtos` keep the JSON contract separate from repository records. See [API.md](API.md).

## Dependency Injection and Resource Ownership

There is no DI container. `FimDesktopApplication` creates `DesktopServiceContext`, and that context constructs the repositories and services once. `DesktopControllerFactory` injects the same context into each screen controller; screens do not create their own monitoring, database, or baseline services. The API server receives the context's existing API and scan-job services.

Resource lifetimes are explicit:

- JavaFX controllers dispose listeners, timelines, and outstanding UI task handles.
- `DesktopServiceContext.close()` stops monitoring and closes the background executor.
- `FimDesktopApplication.stop()` closes the API server, screen controllers, and context.
- `MonitoringService.close()` closes `FileWatcher` and the debounce scheduler, shuts down its watcher and reconciliation executors, and waits for termination.
- API, background, and scheduled worker pools have bounded queues or bounded worker counts and named threads.
- JDBC connections, statements, result sets, and file streams use try-with-resources.

## Watch Event Processing

```mermaid
sequenceDiagram
    participant FS as File system
    participant WS as FileWatcher / WatchService
    participant Mon as MonitoringService
    participant EP as EventProcessor
    participant DS as DirectoryScanner
    participant SP as ScanPersistenceService
    participant DB as SQLite repositories

    FS->>WS: create / modify / delete / overflow
    WS->>Mon: normalized path and event kind
    Mon->>Mon: debounce MODIFY, serialize processing
    Mon->>EP: process notification
    alt ordinary CREATE / MODIFY / DELETE
        EP->>DS: hash only the affected regular file
        DS-->>EP: current file status and hash
    else OVERFLOW
        EP->>DS: scan the full monitored tree
        DS-->>EP: current tree statuses and hashes
    end
    EP->>SP: persist scan report
    SP->>DB: read previous path state
    SP->>DB: upsert current state and append transitions in one transaction
    DB-->>SP: commit
    Note over Mon,DS: Periodic full reconciliation repairs missed watcher notifications.
```

For ordinary `CREATE`, `MODIFY`, and `DELETE` notifications, `EventProcessor` normalizes and validates the path, rejects directories and paths outside the monitored root, then hashes only that file if it still exists. A file that disappears before processing is reconciled as a deletion using its prior SQLite observation. Repeated notifications for unchanged content do not append duplicate change events. A `WatchService` `OVERFLOW` triggers a full tree scan because notifications may have been lost. Startup, manual scans, and periodic reconciliation also use a full scan. `MonitoringService` serializes event, scheduled, and manual scan processing through one lock. Periodic reconciliation runs every configured interval (30 seconds by default).

### Event Type and File Status

These fields answer different questions:

- `FileStatus` is assigned by `DirectoryScanner` relative to the trusted baseline: `SAFE`, `MODIFIED`, `NEW`, `DELETED`, or `ERROR`.
- `EventType` is assigned by `ScanPersistenceService` relative to the previous SQLite observation: a first observation or a reappearing deleted path is `NEW`; a changed SHA-256 for a known path is `MODIFIED`; disappearance is `DELETED`; changed error state can be `ERROR`.

For example, a file absent from the baseline can have `EventType.MODIFIED` and `FileStatus.NEW` after its content changes: the first value describes the transition since the last database observation, while the second still describes its relationship to the baseline. A repeated observation with the same SHA-256 updates last-seen state but does not append a duplicate change event.

`ScanPersistenceService` normalizes the monitored root and absolute file paths, loads prior rows for the root inside the transaction, upserts using the `(monitor_root, file_path)` unique key, and appends event rows only when a transition is detected. Files missing from the current report but present in prior observations are persisted as `DELETED`, including files that were not part of the baseline. Normal scans retain the database row and event history.

## SHA-256 and Baseline Format

`DirectoryScanner` obtains the baseline hash for each normalized path, reads the current file through `HashCalculator`, and returns a scan result. Missing baseline paths become `DELETED`; paths absent from the baseline become `NEW`; matching hashes become `SAFE`; mismatches become `MODIFIED`; read failures become `ERROR`.

The baseline remains a local, versioned text file (`#FIM_BASELINE_V2`) containing normalized absolute paths and SHA-256 hashes. `BaselineHmacService` authenticates the exact on-disk byte sequence with JDK `Mac` using `HmacSHA256`. The lowercase 32-byte MAC is stored separately in `baseline.txt.hmac` with a version marker; the signature is not inserted into or used to rewrite the Baseline. The verifier rejects missing, malformed, unreadable, or mismatching signatures and compares MAC bytes with `MessageDigest.isEqual`.

The HMAC key is 256 random bits and is not stored under the project, application data, or monitored directory. The default per-user locations are `%LOCALAPPDATA%/FIM SENTINEL/baseline-hmac.key` on Windows, `~/Library/Application Support/FIM SENTINEL/baseline-hmac.key` on macOS, and `$XDG_CONFIG_HOME/fim-sentinel/baseline-hmac.key` or `~/.config/fim-sentinel/baseline-hmac.key` on Linux. The key directory and file are restricted to the current owner with Windows ACLs or POSIX owner-only permissions (`700` directory and `600` file). If a filesystem cannot enforce or validate these permissions, key use fails closed. An existing key with invalid data or broad permissions is not silently replaced or repaired.

The key is a protected per-user file, not a native hardware-backed or operating-system secret-store entry. HMAC detects a changed Baseline only while an attacker cannot read or replace the key. It does not encrypt the file or protect against an administrator, malware running as the same user, or another process with equivalent rights that can read the key and replace both Baseline and signature. The mechanism does not authenticate SQLite, Backup manifests, or the monitored files; SHA-256 comparisons still determine whether those files match the authenticated Baseline.

`BaselineIntegrityGuard` rechecks the on-disk signature before ordinary runtime leases are granted. `BaselineRuntimeCoordinator` blocks operations after a failed check. That gate covers manual, periodic, and WatchService scans, Dashboard and current-file status queries, API file queries, Backup creation, and Restore. History reads remain available so the security incident can be reviewed. Invalid or missing authentication is recorded as an existing standalone `ERROR` event whose details start with `SECURITY:`; the SQLite schema and prior event rows are unchanged. When authentication fails, cached file-state views are cleared or rejected so they do not present old `SAFE` states as current.

## Baseline Lifecycle and Backup Recovery

1. Desktop and console startup inspect transaction-journal artifacts before using a Baseline. If a transaction is unfinished or orphaned, startup stops and preserves the artifacts for explicit recovery.
2. If the primary file has a valid HMAC, its authenticated bytes are parsed into `BaselineManager` and the immutable snapshot is published through `BaselineRuntimeCoordinator`. A missing or invalid signature, missing key, invalid key, or invalid authenticated format leaves the manager empty and trusted operations blocked.
3. A legacy Baseline without a signature is shown as `LEGACY_UNVERIFIED`; it is never loaded for trusted scanning. The UI offers **Sign Existing Baseline** only for this unsigned state. After confirmation, the service validates the existing format, signs the exact reviewed bytes, checks the saved signature, and publishes the snapshot. `baseline.txt` is not rewritten. The confirmation is an explicit user attestation that the existing contents are trusted; HMAC cannot determine whether the file was tampered with before migration.
4. A signature mismatch or missing key does not expose a migration action and never generates a replacement key. Restore the trusted key and Baseline from a known-good source. A `.bak` without its own authenticated signature is not automatically accepted or restored. Baseline transaction journal recovery remains separate and must be resolved explicitly.
5. `BaselineCreationService` creates only an initial Baseline. It rejects existing primary, backup, or signature artifacts, prepares the snapshot, commits `baseline.txt`, creates the key only if necessary, writes `baseline.txt.hmac`, verifies it, and only then publishes the snapshot. Ordinary scans do not rewrite either file.

The transaction implementation can preserve the previous primary as `.bak` during an authorized replacement transaction. The current desktop workflow is initial-only and therefore does not create a backup during normal scanning or initial creation. `BaselineFileTransaction` does not itself authenticate `.bak`; production startup therefore refuses automatic fallback to an unsigned backup. The console uses the same authenticated initial-baseline service and verifies the HMAC before scanning or monitoring.

Journal recovery is intentionally distinct from loading `.bak`: `BaselineFileTransaction.inspectRecovery()` reports pending journal state, while `recover()` resolves a recorded transaction. The desktop UI and REST API do not expose a recovery action; this currently requires an explicit application-level recovery invocation.

## SQLite Persistence

The default database is `<base directory>/fim.db`. `monitored_files` has a unique `(monitor_root, file_path)` constraint and stores latest hashes, status, details, and last-seen time. `file_events` stores event type, old/new hashes, details, and UTC time. Activity queries group file-integrity event rows by UTC time bucket and event type; operational backup events remain visible in Event History but are excluded from Dashboard file-activity totals. The Dashboard mapper creates the complete 24-hour presentation series and inserts zero values only in memory.

`DatabaseManager` tracks the application schema with `PRAGMA user_version`. Migration version 1 rebuilds only `file_events` to allow the five Backup & Recovery event types and a nullable `monitored_file_id` for operation records. It copies every existing event row and preserves IDs, hashes, details, timestamps, and file references in one SQLite transaction. It does not change or delete `monitored_files` rows. Databases with a newer unsupported version are rejected at startup. The event table retains its cascading foreign key for integrity events; normal application services do not physically delete monitored-file rows and keep `DELETED` state instead.

## Configuration and Data Locations

| Setting | System property | Environment variable | Default |
| --- | --- | --- | --- |
| Base directory | `fim.base-dir` | `FIM_BASE_DIR` | Project directory when found from the working directory, otherwise the current directory |
| Watch debounce | `fim.watch-debounce-ms` | `FIM_WATCH_DEBOUNCE_MS` | 250 ms |
| Reconciliation interval | `fim.reconciliation-interval-ms` | `FIM_RECONCILIATION_INTERVAL_MS` | 30,000 ms |
| API port | `fim.api.port` | `FIM_API_PORT` | 8080 |
| HMAC key file | `fim.baseline-key-file` | — | Per-user OS configuration directory |

The API address is fixed at `127.0.0.1`. Port `0` can be configured to let the operating system select an available port; Settings displays the bound port.

For base directory `<base>`:

- monitored root: `<base>/monitored/`
- primary baseline: `<base>/baseline.txt`
- HMAC signature: `<base>/baseline.txt.hmac`
- backup: `<base>/baseline.txt.bak`
- SQLite: `<base>/fim.db`
- file backups: `<base>/backups/backup-<UTC timestamp>-<unique suffix>/`

If `fim.baseline-key-file` is set, the path must remain outside `<base>` and point to a file whose containing directory and key are restricted to the current owner. The application refuses to use a key under the application data directory.

## Backup & Recovery

`BackupService` obtains the active immutable Baseline snapshot through `BaselineRuntimeCoordinator`. It copies only listed files, requires each current file hash to match its Baseline hash, retains paths under `files/`, and writes a Jackson `manifest.json` with the original monitored-relative path, stored path, SHA-256, size, backup ID, and UTC creation time. A backup is staged under `<base>/backups/` and published only after the copied files and manifest are written. The storage directory is checked to remain outside the configured monitored root.

`BackupVerificationService` validates the manifest identity and paths, then checks every stored file's type, size, and SHA-256. A missing backup reports `NOT AVAILABLE`; an invalid manifest or mismatching file reports `CORRUPTED`; only a full successful check reports `VERIFIED`.

`RestoreService` accepts only a file entry present in a valid manifest, verifies the stored copy again before use, and confines the destination to the monitored root. It rejects path traversal and symbolic links in restore paths, creates missing parent directories, stages the restore under `backups/` so WatchService does not observe a temporary monitored file, verifies the staged hash, and then installs the file. A changed existing file is left untouched until the UI confirmation is accepted. A deleted file can be restored without overwrite confirmation. The Baseline is never rewritten by backup or restore.

Create, verify, and restore operations append their event types to the existing `file_events` table. The event rows use a null `monitored_file_id` instead of inventing file-state records. Backup manifests and hashes are local and unsigned; this protects against accidental corruption, not an attacker who can edit both backup files and their manifest. Backups are not encrypted and have no automatic pruning policy.

## Error Handling and Known Boundaries

- File read failures are represented as `ERROR` scan results. Directory traversal failures can fail a whole scan; the service surfaces the failure and the next periodic reconciliation retries.
- SQLite busy waits are bounded at five seconds. Persistence errors roll back the scan transaction and are reported through monitoring/application error state.
- API validation errors return structured JSON. Unexpected request failures are logged and mapped to a generic `500` response.
- API scan job status is held in memory, has a bounded registry, and is not restored after process restart.
- Baseline transaction locking uses a JVM-local lock. It serializes transaction operations in one process but is not cross-process coordination.
- Activity buckets are UTC-hour buckets with labels formatted in the operating system's local zone. A daylight-saving fall-back zone can produce repeated local hour labels.
- On Windows, JUnit `@TempDir` cleanup intermittently reports `DirectoryNotEmptyException` in different synchronous `BaselineFileTransactionTest` methods. The concurrent transaction test waits for both futures and asserts that its executor terminates; a separate audit found its streams and channels use try-with-resources. The exact writer causing the directory race has not been identified. One full `mvn clean test` run executed 171 tests with zero failures, zero errors, and one symlink-test skip; a later `mvn package` run reported one cleanup error, and repeated runs of the transaction test class also reproduced cleanup errors with zero assertion failures. In the restricted shell, JUnit and Maven Clean additionally fail at `Path.toRealPath()` with `AccessDeniedException`; an elevated clean compile passed. ETW tracing was unavailable because Windows denied trace access. Cleanup remains enabled; no assertions were weakened.
