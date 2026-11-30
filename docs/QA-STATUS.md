# Quality Assurance Status

**Snapshot reviewed:** 2026-11-30
**Runtime:** Temurin JDK 25.0.5; compiler target `--release 17`
**Maven:** Wrapper and installed Maven 3.10.0

## Build and test results

- `mvn clean compile` passed when run outside the Windows filesystem sandbox. The sandboxed run failed before compilation because Maven Clean could not call `Path.toRealPath()` on `target/` (`AccessDeniedException`).
- `mvn clean test` passed once: **171 tests, 0 failures, 0 errors, 1 skipped**.
- `mvn package` ran the same 171 tests and failed once with **0 failures, 1 cleanup error, 1 skipped**. The error was JUnit `@TempDir` cleanup in `BaselineFileTransactionTest.cleanupFailureAfterCommitIsReturnedAsWarning` (`DirectoryNotEmptyException`).
- A focused group covering Baseline transactions, SQLite migration, Backup & Recovery services, REST API, desktop context, and JavaFX navigation ran **98 tests, 0 failures, 1 cleanup error, 1 skipped**. Test bodies completed without assertion failures.
- The targeted concurrent Baseline transaction test passed **5/5** isolated repetitions outside the sandbox. In the first five isolated runs of the full `BaselineFileTransactionTest` class, four passed and one reported three cleanup errors. A second five-run series under a FileSystemWatcher had one pass and four runs with cleanup errors (one, one, one, and three). Across those ten class runs, five were clean and five had cleanup errors; assertion failures remained zero and the failing methods varied.
- A sandboxed run produced `AccessDeniedException` from JUnit and Maven Clean at Windows `Path.toRealPath()`. This is a separate sandbox limitation from the `DirectoryNotEmptyException` seen in elevated runs.
- The Backup symlink test was skipped because this Windows environment did not permit creating a symbolic link. Path-traversal, manifest, hash-verification, backup, and restore tests ran.

Test cleanup remains enabled. No test was disabled, no assertions were removed or weakened, and no delays were added. Source review found transaction file streams/channels closed with try-with-resources; the concurrent test shuts down its executor and asserts termination. The cleanup failure occurred in different synchronous transaction scenarios, so no common project worker was identified. A short FileSystemWatcher trace recorded test file activity but cannot identify the process that caused the directory race. Windows ETW capture was denied by the environment. **The root writer and a code-level fix remain unconfirmed.**

## Backup & Recovery

- Temporary-data service tests cover backup creation, manifest contents and hashes, verification, corrupted/missing inputs, restore confirmation, deleted-file restore, and path traversal rejection.
- JavaFX navigation/FXML tests load the Backup & Recovery destination. Service workflows were exercised on temporary data; no live interactive desktop walkthrough was run.
- Backup creation correctly refuses files whose SHA-256 differs from the active Baseline. No real user Backup was created during this audit.
- The root `files/` symbolic-link check is present. Its dedicated test is conditionally skipped on this machine because symbolic-link creation is unavailable; runtime behavior for that case remains unverified here.

## SQLite Migration and user data

- Migration tests use separate `@TempDir` databases and pass **2/2**. They check migration, repeated initialization, event preservation, and database integrity.
- The live user database was opened read-only; no migration was run. It reported `integrity_check=ok`, `schema_version=10`, `user_version=1`, **4 monitored_files**, **22 file_events**, and root `C:\Users\Admin\FIM\monitored`.
- A read-only snapshot created earlier in this audit contained 18 events; the live database later contained 22. The additional persisted events were already present before the Maven test runs. This audit did not launch the application or run scans, backups, restores, or migrations against the live data. The source of the intervening data change is unknown.
- `baseline.txt` remained 264 bytes with its recorded SHA-256. No `.bak` or Backup archive was created. Two Baseline-protected files currently differ from their Baseline hashes; details are reported in the audit response. The app correctly refused Backup creation for the changed file.
- No code tests or build tasks targeted `monitored/`, `test.txt`, `baseline.txt`, or the live SQLite database.

## Wrapper, CI, and remaining release checks

- `mvnw.cmd --version` passed and reported Maven 3.10.0. The wrapper distribution is pinned in `.mvn/wrapper/maven-wrapper.properties`.
- The GitHub Actions workflow is configured for Windows and JDK 17. It was inspected but not run remotely.
- This machine has JDK 25, not JDK 17. JavaFX FXML/navigation tests pass, but a live GUI walkthrough and API port shutdown check were not performed.
- The Backup symbolic-link test needs rerunning on Windows with symlink privileges.
- The full suite has both a clean run and intermittent cleanup failures. Do not treat the intermittent JUnit cleanup issue as resolved.

## Release decision

**NOT READY FOR GITHUB.** The build compiles, and one full clean test run passed, but repeated Baseline transaction test runs and `mvn package` still show intermittent JUnit TempDir cleanup errors. The failing process/task has not been identified, and the Backup root-symlink test could not run on this host.
