# FIM SENTINEL

FIM SENTINEL is a JavaFX desktop application for monitoring file integrity. It records SHA-256 hashes in a local baseline, detects changes under a configured directory, and keeps scan state and event history in SQLite. A small REST API is available on the local loopback interface for status and scan requests.

The application is a desktop program, not a web application. Its API does not serve the JavaFX interface.

## Project Overview

The desktop application provides a Dashboard, File Monitoring, File Scanner, Event History, Baseline Management, Backup & Recovery, and Settings. The console entry point remains available for `scan`, `monitor`, and initial `init` operations.

Monitoring is based on Java NIO `WatchService`. Ordinary `CREATE`, `MODIFY`, and `DELETE` events hash only the affected file. `OVERFLOW`, startup, manual scans, and periodic reconciliation scan the full tree to recover from missed or coalesced notifications. The trusted baseline is not silently updated by ordinary scans.

## Key Features

- Calculate file SHA-256 hashes using streaming reads.
- Compare files with a versioned baseline and report `SAFE`, `MODIFIED`, `NEW`, `DELETED`, or `ERROR` file status.
- Record transition events separately from integrity status in SQLite.
- Monitor nested directories, debounce rapid modifications, and reconcile periodically.
- Show persisted Dashboard metrics, 24 hourly activity buckets, recent events, scanner results, and paginated event history.
- Protect an existing initial baseline from overwrite in the desktop flow and the console `init` command.
- Use a journaled file transaction for baseline replacement and recovery operations.
- Create manifest-backed copies of Baseline files, verify their SHA-256 values, and restore individual files with overwrite confirmation.
- Expose a loopback REST API for health, file and event queries, and asynchronous scan jobs.

## Architecture

```mermaid
flowchart LR
    UI[JavaFX FXML screens] --> Context[DesktopServiceContext]
    CLI[Console Main] --> App[Application services]
    Context --> App
    API[Loopback HTTP API] --> App
    App --> Core[Core scanner, hashing, watcher, baseline]
    App --> Repos[FileRepository and EventRepository]
    Core --> Baseline[Baseline files and transaction journal]
    Repos --> DB[(SQLite database)]
    App --> Backup[Backups outside monitored]
```

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for layer responsibilities, event flow, baseline lifecycle, and persistence details. See [docs/QA-STATUS.md](docs/QA-STATUS.md) for the current verification status and release gate.

## Technology Stack

| Area | Technology |
| --- | --- |
| Language/runtime target | Java 17 (`--release 17`) |
| Desktop UI | JavaFX 21, FXML |
| Build | Maven |
| Local persistence | SQLite via SQLite JDBC |
| HTTP API | JDK `com.sun.net.httpserver.HttpServer` |
| JSON | Jackson Databind |
| Hashing | JDK `MessageDigest` with SHA-256 |
| Tests | JUnit Jupiter 5 |

## Project Structure

```text
src/main/java/kz/kaznaru/fim/
  api/             HTTP server, routing, and response DTOs
  application/     configuration, use cases, orchestration, and snapshots
  console/         console entry point
  core/            scanning, hashing, WatchService, baseline transactions
  database/        SQLite connection management and repositories
  desktop/         JavaFX application, controllers, navigation, and view models
  model/           file status, event type, backup, and scan result models
src/main/resources/kz/kaznaru/fim/desktop/
  view/            FXML screens
  css/             dark desktop theme
src/test/java/     application, core, persistence, API, and UI tests
docs/              API, architecture, and demonstration guides
```

## Database

By default, the application uses `<base directory>/fim.db`. The database has two main tables:

- `monitored_files` stores the latest known state for each `(monitor_root, file_path)` pair. That pair is unique.
- `file_events` stores integrity and Backup & Recovery events. Integrity events reference a monitored file row; backup and restore operation events use a nullable file reference instead of inserting synthetic file-state rows.

Repository operations use prepared statements. A scan persists file-state updates and event inserts in one SQLite transaction. The normal scan lifecycle marks a missing file `DELETED`; it does not physically delete its row or its event history. The REST API exposes no file or history deletion endpoint. The low-level repository has a deletion helper used by persistence tests; invoking it directly would cascade-delete that file's event rows, so application services do not use it.

SQLite connections enable foreign keys and a 5-second busy timeout. The application opens and closes a connection for each repository operation; it does not maintain a connection pool.

## REST API

The API binds to `127.0.0.1:8080` by default. Endpoint details, response examples, status codes, and PowerShell commands are in [docs/API.md](docs/API.md).

Implemented endpoints:

- `GET /api/health`
- `GET /api/files` and `GET /api/files/{id}`
- `GET /api/events`
- `POST /api/scans` and `GET /api/scans/{id}`

## Installation

Requirements:

- JDK 17 or newer.
- A supported JavaFX desktop environment. Maven resolves the JavaFX dependencies.

The repository includes Maven Wrapper scripts pinned to Maven 3.10.0. The wrapper downloads Maven on its first run, so network access to Maven Central is needed unless that distribution is already cached. The Maven compiler is configured with `release 17`; the CI workflow builds and tests with JDK 17.

## How to Run

Run the desktop application:

```powershell
$env:FIM_BASE_DIR = Join-Path $env:TEMP 'fim-sentinel-data'
.\mvnw.cmd javafx:run
```

On macOS or Linux, run `./mvnw javafx:run`.

The base directory contains `monitored/`, `baseline.txt`, its separate `baseline.txt.hmac` signature, `baseline.txt.bak` when one is created by a baseline transaction, `fim.db`, and `backups/` after the first user-created backup. The HMAC key is stored outside this directory in the current user's configuration area. Set `FIM_BASE_DIR` to an isolated location if you do not want the application to use the repository directory.

The REST API starts with the desktop application and stops when it closes. The default port is `8080`.

Run console commands against the configured base directory:

```powershell
$env:FIM_BASE_DIR = Join-Path $env:TEMP 'fim-sentinel-data'
.\mvnw.cmd exec:java '-Dexec.args=scan'
.\mvnw.cmd exec:java '-Dexec.args=monitor'
.\mvnw.cmd exec:java '-Dexec.args=init'
```

`scan` and `monitor` create an initial baseline only when neither the primary baseline nor its backup exists. `init` also creates only the initial baseline and fails if either artifact already exists. It never replaces an existing baseline.

## How to Use

1. Choose an isolated data directory with `FIM_BASE_DIR` before launch.
2. Place trusted files in the configured `monitored/` directory.
3. In Baseline Management, create the initial baseline. The button is disabled once a baseline or backup exists.
   An existing unsigned Baseline is blocked from trusted scanning. Review it against a trusted source before using the explicit **Sign Existing Baseline** migration action.
4. Start monitoring in Dashboard or File Monitoring.
5. Review current file status in File Scanner and transitions in Event History.
6. In Backup & Recovery, create and verify copies of files whose current hashes still match the Baseline. Restore a selected file only after checking the backup; the UI asks before replacing a different existing file.
7. Use Settings to inspect the configured paths, API address and port, Java version, application version, and runtime status.

The application detects changes; it does not prevent writes to monitored files or restore arbitrary changed files. See [docs/DEMO-GUIDE.md](docs/DEMO-GUIDE.md) for a safe demonstration using a separate temporary data directory.

## Security Design

- The REST server binds only to IPv4 loopback (`127.0.0.1`); there is no option to bind it to a public interface.
- The API has no authentication. It is intended as a local companion to a single-user desktop application, not as a remotely accessible service. Loopback binding reduces network exposure but does not isolate the API from other local processes or all browser-originated requests.
- File and event responses include configured absolute local paths; event details may also contain local paths. Treat API access as access to local monitoring metadata.
- The API has read endpoints and a scan-submission endpoint. It does not accept caller-supplied paths or file contents and has no `PUT` or `DELETE` endpoint for changing protected files or editing history.
- A scan request can update the database with observed state and events; it cannot update the trusted baseline.
- Baseline replacement uses same-directory staged files and a transaction journal. Recovery artifacts are retained when recovery cannot be completed safely.
- `baseline.txt` retains its V2 path-and-SHA-256 format. A separate `baseline.txt.hmac` file authenticates its exact bytes with HMAC-SHA256. The application verifies this signature at startup and before trusted scans, monitoring, API file queries, Backup creation, and Restore operations. A missing or invalid signature blocks those operations and records a `SECURITY:` `ERROR` event in the existing SQLite history table; the database schema is unchanged.
- The 256-bit HMAC key is generated only when creating a new initial Baseline or after an explicit, confirmed migration of an unsigned Baseline. It is not generated to replace a missing key or repair an invalid signature. The application stores it outside the project and data directory: `%LOCALAPPDATA%\FIM SENTINEL\baseline-hmac.key` on Windows, `~/Library/Application Support/FIM SENTINEL/baseline-hmac.key` on macOS, and `${XDG_CONFIG_HOME:-~/.config}/fim-sentinel/baseline-hmac.key` on Linux. The key directory and file are restricted to the current owner using Windows ACLs or POSIX owner-only permissions (`700` directory, `600` file). If those protections cannot be applied or an existing key has broader access, key use fails closed.
- HMAC detects Baseline changes when the key remains protected. It does not encrypt the Baseline and does not protect against an administrator or an attacker running as the same user who can read the key and replace both Baseline and signature. Operating-system permissions are a local access barrier, not a hardware-backed secret store.
- Signing an old Baseline authenticates its current bytes; it does not prove that its hashes were trustworthy before migration or that monitored files still match them. The migration action requires explicit confirmation after independent review and does not rewrite `baseline.txt`. An invalid signature or a missing key cannot be migrated this way; restore the trusted key or Baseline from a known-good source.
- The SQLite database and Backup manifests are not cryptographically authenticated. The HMAC protects Baseline data only. Backup verification still checks manifest paths, sizes, and SHA-256 values, but does not prove who created a Backup.
- Backup creation copies only files listed by the active Baseline and stops if a source file no longer matches its Baseline hash. Backups are stored under `<base directory>/backups/`, outside `monitored/`.

## Testing

Run the test suite and build:

```powershell
.\mvnw.cmd clean test
.\mvnw.cmd package
```

GitHub Actions runs `clean verify` with the Maven Wrapper on Windows, Ubuntu, and macOS using Temurin JDK 17. The local environment in this checkout is Windows with JDK 25 and Maven 3.10.0; compile compatibility remains Java 17 (`--release 17`). The CI matrix has not been executed remotely for unpushed changes.


## Limitations

- `WatchService` notifications are platform-dependent and may be coalesced or overflow. Periodic reconciliation provides eventual detection, not a guarantee of instantaneous notification.
- Startup, manual scans, periodic reconciliation, and WatchService overflow hash the monitored tree; these full scans can be expensive for large trees. Ordinary file events hash only the affected file.
- The API is unauthenticated and should not be exposed beyond the local machine.
- The project does not include a native installer.
- The intermittent JUnit temporary-directory cleanup issue remains unresolved even though one full clean test run passed. FXML loading and navigation, including Backup & Recovery, passed in the temporary-data navigation test; service-level Backup creation, verification, and restore tests passed. A live desktop walkthrough, JDK 17 CI run, and runtime symlink test remain unverified.

## Future Improvements

- Add cross-process coordination for baseline creation and recovery.
- Add authentication and origin protections if the API ever needs browser clients or network access.
- Add a packaged desktop installer.
- Measure reconciliation cost on large trees and make traversal limits or scheduling configurable.
- Reproduce the Windows temporary-directory cleanup failure under JDK 17 and capture the concurrent directory writer.
