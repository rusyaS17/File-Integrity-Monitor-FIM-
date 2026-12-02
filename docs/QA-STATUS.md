# Quality Assurance Status

**Snapshot reviewed:** 2026-12-01
**Local environment:** Windows, Temurin JDK 25.0.5, Maven 3.10.0
**Compiler target:** Java 17 (`--release 17`)

## Build and test results

- `mvn clean compile` — **PASS**. Main sources compiled with `--release 17`.
- `mvn clean test` — **WARNING**. The latest run executed 196 tests with 0 assertion failures, 1 error, and 2 skipped. The error was JUnit `@TempDir` cleanup in `BaselineFileTransactionTest.desktopStartupDetectsPendingRecoveryBeforeLoadingApplicationServices` (`DirectoryNotEmptyException`). Earlier full runs reported cleanup errors in different synchronous transaction and desktop-context tests.
- `mvn package` — **PASS** after the latest test addition: 196 tests, 0 failures, 0 errors, and 2 skipped; the JAR was built and Maven exited normally.
- The two transaction methods reported by an earlier full run and the desktop-context method were rerun individually; all three passed. The failing temporary directories were absent after the failed full run. These results establish an intermittent cleanup race, but not its writer or root cause.
- Targeted HMAC, migration, tamper-blocking, incremental monitoring, JavaFX navigation, and Backup & Recovery tests passed. The test that tampers with a signed Baseline verifies that Scanner, Backup creation, and Restore are rejected; the monitored test file remains unchanged.
- The conditional symbolic-link tests were skipped on this Windows host because symlink creation is unavailable. Path traversal, manifest validation, hash verification, backup, and restore tests ran.
- `git diff --check` — **PASS** at the time of the final audit.

Test cleanup remains enabled. No test was disabled, no assertion was removed or weakened, and no cleanup error was hidden. The `DirectoryNotEmptyException` can appear in different tests during a full run and disappear in isolated runs; a confirmed project-owned background writer has not been identified.

## Security and file integrity

- HMAC tests cover signing and repeated verification, Baseline byte and record-order tampering, wrong and missing keys, malformed or missing signatures, downgrade rejection, and explicit migration of an unsigned legacy Baseline without rewriting it.
- Runtime integration tests use temporary application directories and confirm fail-closed behavior for Scanner, Backup, and Restore after Baseline authentication fails. Legacy migration is explicit and preserves the original Baseline bytes.
- No real Baseline was signed or migrated during this audit. No real application instance was launched against user data.
- HMAC authenticates Baseline bytes only. The key is a per-user OS-protected file, not a hardware-backed secret store; same-user malware or an administrator can read it. SQLite and Backup manifests are not authenticated by this mechanism.

## Incremental monitoring, JavaFX, and Backup & Recovery

- Incremental processing tests verify that ordinary file events hash only the affected file and cover CREATE, MODIFY, DELETE, duplicate notifications, outside-root paths, and temporary file unavailability. OVERFLOW and manual scans exercise full scans. Symlink behavior could not be fully tested on this host.
- JavaFX navigation and lifecycle tests pass. The shared toolkit is shut down once by the root test extension, and the Maven process exited normally after the passing `mvn package` run. A live interactive desktop walkthrough was not performed.
- Backup & Recovery service tests ran on temporary directories. They cover backup creation, manifest and SHA-256 verification, traversal rejection, confirmation-gated restore, and preservation of changed files. No real Backup or restore operation was performed.

## Workflow and documentation

- `.github/workflows/ci.yml` parses as YAML and defines one Windows, one Ubuntu, and one macOS matrix entry. Each uses Temurin JDK 17, Maven Wrapper, dependency caching, and `clean verify`; Ubuntu uses `xvfb-run` for JavaFX tests. The project compiles with `--release 17`.
- The workflow was not executed on GitHub for these unpushed changes. Ubuntu and macOS were not available for local verification.
- README and ARCHITECTURE describe incremental ordinary events and full scans for startup, manual/periodic reconciliation, and OVERFLOW. DEMO-GUIDE creates a unique temporary `FIM_BASE_DIR` and does not use the repository Baseline or monitored directory.
- This audit did not open or modify the user SQLite database, Baseline, Backup files, `monitored/`, or `test.txt`.

## Release decision

**NOT READY FOR DEMO.** `mvn package` passed, but the required `mvn clean test` still produced an intermittent `@TempDir` cleanup error. The root cause is unconfirmed, and the security-sensitive symlink tests and non-Windows CI jobs have not run in this environment. Re-run the full suite on the target demo machine and verify the Ubuntu/macOS workflow jobs before treating the release as stable.
