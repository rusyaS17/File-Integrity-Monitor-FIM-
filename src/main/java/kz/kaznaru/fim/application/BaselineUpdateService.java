package kz.kaznaru.fim.application;

import kz.kaznaru.fim.application.BaselineRuntimeCoordinator.MaintenanceToken;
import kz.kaznaru.fim.application.BaselineRuntimeCoordinator.OperationLease;
import kz.kaznaru.fim.core.BaselineFileTransaction;
import kz.kaznaru.fim.core.BaselineManager;
import kz.kaznaru.fim.core.BaselineSnapshot;
import kz.kaznaru.fim.core.HashCalculator;
import kz.kaznaru.fim.security.BaselineHmacService;
import kz.kaznaru.fim.security.BaselineHmacService.Verification;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

/** Explicitly updates an authenticated Baseline while preserving rollback artifacts. */
public final class BaselineUpdateService {

    private static final Duration MAINTENANCE_TIMEOUT = Duration.ofSeconds(30);
    private static final Object UPDATE_LOCK = new Object();

    private final ApplicationConfiguration configuration;
    private final BaselineManager baselineManager;
    private final BaselineRuntimeCoordinator coordinator;
    private final MonitoringService monitoringService;
    private final BaselineHmacService hmacService;
    private final BaselineIntegrityGuard integrityGuard;
    private final BaselineFileTransaction fileTransaction;
    private final BaselineStatusQueryService statusQueryService;
    private final HashCalculator hashCalculator = new HashCalculator();

    public BaselineUpdateService(
            ApplicationConfiguration configuration,
            BaselineManager baselineManager,
            BaselineRuntimeCoordinator coordinator,
            MonitoringService monitoringService,
            BaselineHmacService hmacService,
            BaselineIntegrityGuard integrityGuard) {
        this.configuration = Objects.requireNonNull(configuration, "configuration");
        this.baselineManager = Objects.requireNonNull(baselineManager, "baselineManager");
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
        this.monitoringService = monitoringService;
        this.hmacService = Objects.requireNonNull(hmacService, "hmacService");
        this.integrityGuard = integrityGuard;
        this.fileTransaction = new BaselineFileTransaction();
        this.statusQueryService = new BaselineStatusQueryService(
                configuration, baselineManager, hmacService, coordinator);
    }

    /**
     * Captures the current monitored tree for explicit review without writing anything.
     */
    public BaselineUpdatePreview prepareReview() throws IOException {
        try (OperationLease lease = coordinator.acquireOperation()) {
            requireMonitoredRoot(lease.snapshot().monitoredRoot());
            Verification current = requireVerifiedBaseline();
            BaselineManager parsed = parseAuthenticatedBaseline(current);
            if (!parsed.getBaselineEntries().equals(lease.snapshot().entries())) {
                throw new IOException(
                        "Authenticated Baseline differs from the active runtime snapshot");
            }
            byte[] signatureBytes = readRequiredRegularFile(
                    hmacService.signatureFile(configuration.baselineFile()));
            BaselineSnapshot snapshot = captureMonitoredTree();
            return new BaselineUpdatePreview(
                    snapshot,
                    sha256(current.baselineBytes()),
                    sha256(signatureBytes));
        }
    }

    /**
     * Replaces the signed Baseline only when the exact reviewed files and old signed pair
     * are still present. The previous Baseline and signature remain recoverable.
     */
    public BaselineUpdateResult update(BaselineUpdatePreview review)
            throws IOException, java.sql.SQLException {
        Objects.requireNonNull(review, "review");
        // One process may own more than one desktop context for the same Baseline.
        // Serialize the full review-to-commit transaction across those instances.
        synchronized (UPDATE_LOCK) {
            try (OperationLease ignored = coordinator.acquireOperation()) {
                // Reauthenticate immediately before entering maintenance.
            }
            MaintenanceToken token = beginMaintenance();
            boolean monitoringWasRunning =
                    monitoringService != null && monitoringService.isRunning();
            boolean diskCommitCompleted = false;
            boolean recoveryRequired = false;
            boolean snapshotPublished = false;
            PriorBaselineState priorState = null;
            BaselineSnapshot previousRuntimeSnapshot = coordinator.snapshot();
            byte[] candidateBytes = null;

            try {
                if (!previousRuntimeSnapshot.monitoredRoot()
                        .equals(configuration.monitoredDirectory().toAbsolutePath().normalize())) {
                    throw new IOException("Active Baseline belongs to a different monitored root");
                }
                if (monitoringService != null) {
                    monitoringService.stopForMaintenance(token);
                }

                Verification current = requireVerifiedBaseline();
                byte[] previousBaselineBytes = current.baselineBytes();
                Path signatureFile = hmacService.signatureFile(configuration.baselineFile());
                byte[] previousSignatureBytes = readRequiredRegularFile(signatureFile);
                if (!sha256(previousBaselineBytes).equalsIgnoreCase(
                            review.currentBaselineSha256())
                        || !sha256(previousSignatureBytes).equalsIgnoreCase(
                            review.currentSignatureSha256())) {
                    throw new IOException(
                            "The signed Baseline changed after it was reviewed; refresh and review it again");
                }

                BaselineSnapshot reviewedSnapshot = review.snapshot();
                requireMonitoredRoot(reviewedSnapshot.monitoredRoot());
                BaselineSnapshot currentTree = captureMonitoredTree();
                if (!currentTree.equals(reviewedSnapshot)) {
                    throw new IOException(
                            "Monitored files changed after review; no Baseline update was committed");
                }
                candidateBytes = BaselineManager.serializeSnapshot(reviewedSnapshot);
                byte[] candidateSignature = hmacService.createSignatureBytes(candidateBytes);

                priorState = preservePriorState(
                        previousBaselineBytes, previousSignatureBytes);

                BaselineFileTransaction.CommitResult transactionResult =
                        fileTransaction.commit(reviewedSnapshot, configuration.baselineFile());
                diskCommitCompleted = true;
                if (fileTransaction.inspectRecovery(configuration.baselineFile()).status()
                        == BaselineFileTransaction.RecoveryStatus.COMMIT_FINALIZATION_REQUIRED) {
                    BaselineFileTransaction.RecoveryResult finalized =
                            fileTransaction.recover(configuration.baselineFile());
                    if (finalized.outcome()
                            != BaselineFileTransaction.RecoveryOutcome.COMMIT_FINALIZED) {
                        throw new IOException(
                                "Committed Baseline transaction could not be finalized");
                    }
                }
                if (fileTransaction.inspectRecovery(configuration.baselineFile()).status()
                        != BaselineFileTransaction.RecoveryStatus.NONE) {
                    throw new IOException(
                            "Baseline transaction artifacts remain after commit; recovery is required");
                }
                if (!java.util.Arrays.equals(candidateBytes,
                        Files.readAllBytes(configuration.baselineFile()))) {
                    throw new IOException("Committed Baseline bytes differ from the reviewed snapshot");
                }
                BaselineSnapshot afterCommit = captureMonitoredTree();
                if (!afterCommit.equals(reviewedSnapshot)) {
                    throw new IOException(
                            "Monitored files changed during the Baseline update; rolling back");
                }

                Path baselineBackup = backupFile(configuration.baselineFile());
                if (!Files.isRegularFile(baselineBackup, LinkOption.NOFOLLOW_LINKS)
                        || !java.util.Arrays.equals(previousBaselineBytes,
                                Files.readAllBytes(baselineBackup))) {
                    throw new IOException("Previous Baseline backup did not verify after commit");
                }
                writeFileAtomically(
                        hmacService.signatureFile(baselineBackup), previousSignatureBytes);
                if (!hmacService.verify(baselineBackup).verified()) {
                    throw new IOException("Archived Baseline backup HMAC did not verify");
                }

                Verification updated = hmacService.replaceSignatureAfterBaselineUpdate(
                        configuration.baselineFile(), candidateSignature, previousSignatureBytes);
                BaselineManager verifiedManager = parseAuthenticatedBaseline(updated);
                if (!verifiedManager.getBaselineEntries().equals(reviewedSnapshot.entries())) {
                    throw new IOException("Authenticated Baseline differs from the reviewed snapshot");
                }
                if (!captureMonitoredTree().equals(reviewedSnapshot)) {
                    throw new IOException(
                            "Monitored files changed while the Baseline signature was being committed");
                }

                baselineManager.activateSnapshot(reviewedSnapshot);
                coordinator.publishSnapshot(token, reviewedSnapshot);
                snapshotPublished = true;
                if (integrityGuard != null) {
                    integrityGuard.baselineSignedAndVerified();
                }
                coordinator.completeMaintenance(token);
                token = null;

                List<String> warnings = new ArrayList<>();
                transactionResult.cleanupWarnings().forEach(warning -> warnings.add(
                        warning.path() + ": " + warning.message()));
                if (monitoringWasRunning) {
                    try {
                        monitoringService.start();
                    } catch (IOException | RuntimeException restartFailure) {
                        warnings.add("Baseline was updated, but monitoring could not restart: "
                                + restartFailure.getMessage());
                    }
                }
                return new BaselineUpdateResult(
                        statusQueryService.query(), priorState.archiveDirectory(), warnings);
            } catch (IOException | java.sql.SQLException | RuntimeException failure) {
                if (isHmacFailure(failure)) {
                    blockForIntegrityFailure(failure);
                    recoveryRequired = true;
                }
                if (diskCommitCompleted && priorState != null) {
                    try {
                        rollback(priorState, candidateBytes);
                        baselineManager.activateSnapshot(previousRuntimeSnapshot);
                    } catch (IOException | RuntimeException rollbackFailure) {
                        failure.addSuppressed(rollbackFailure);
                        recoveryRequired = true;
                    }
                } else if (failure instanceof BaselineFileTransaction.TransactionException transactionFailure
                        && transactionFailure.rollbackFailure() != null) {
                    recoveryRequired = true;
                }

                if (snapshotPublished) {
                    recoveryRequired = true;
                }
                if (token != null) {
                    try {
                        if (recoveryRequired) {
                            coordinator.requireRecovery(token);
                        } else {
                            coordinator.reopenAfterRollback(token);
                        }
                        token = null;
                    } catch (RuntimeException stateFailure) {
                        failure.addSuppressed(stateFailure);
                        recoveryRequired = true;
                    }
                }
                if (!recoveryRequired && monitoringWasRunning && monitoringService != null) {
                    try {
                        monitoringService.start();
                    } catch (IOException | RuntimeException restartFailure) {
                        failure.addSuppressed(restartFailure);
                    }
                }
                if (recoveryRequired) {
                    throw new IOException("Baseline update requires explicit recovery. "
                            + "Preserve baseline transaction artifacts and the recovery archive.",
                            failure);
                }
                if (failure instanceof IOException ioFailure) {
                    throw ioFailure;
                }
                if (failure instanceof java.sql.SQLException sqlFailure) {
                    throw sqlFailure;
                }
                throw failure;
            }
        }
    }

    private MaintenanceToken beginMaintenance() throws IOException {
        try {
            return coordinator.beginMaintenance(MAINTENANCE_TIMEOUT);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting to update the Baseline", interrupted);
        } catch (TimeoutException timeout) {
            throw new IOException("Timed out waiting for Baseline operations to finish", timeout);
        }
    }

    private Verification requireVerifiedBaseline() throws IOException {
        Verification verification = hmacService.verify(configuration.baselineFile());
        if (!verification.verified()) {
            throw new IOException("Baseline update requires a valid existing HMAC signature: "
                    + verification.state() + " (" + verification.detail() + ")");
        }
        return verification;
    }

    private boolean isHmacFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null && cause.getCause() != cause;
                cause = cause.getCause()) {
            if (cause.getMessage() != null
                    && cause.getMessage().startsWith(
                            "Baseline update requires a valid existing HMAC signature:")) {
                return true;
            }
        }
        return false;
    }

    private void blockForIntegrityFailure(Throwable failure) {
        String reason = failure.getMessage() == null
                ? "Baseline authentication failed during update"
                : failure.getMessage();
        if (integrityGuard != null) {
            try {
                integrityGuard.verifyBeforeOperation();
            } catch (IOException authenticationFailure) {
                reason = authenticationFailure.getMessage();
            }
        }
        coordinator.blockForIntegrityFailure(reason);
    }

    private BaselineManager parseAuthenticatedBaseline(Verification verification)
            throws IOException {
        BaselineManager parsed = new BaselineManager();
        parsed.loadBaselineBytes(verification.baselineBytes(),
                configuration.monitoredDirectory());
        return parsed;
    }

    private BaselineSnapshot captureMonitoredTree() throws IOException {
        Path root = configuration.monitoredDirectory().toAbsolutePath().normalize();
        if (Files.isSymbolicLink(root)
                || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Monitored root is missing or unsafe: " + root);
        }
        Map<String, String> entries = new LinkedHashMap<>();
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : paths.toList()) {
                if (Files.isSymbolicLink(path)) {
                    throw new IOException("Symbolic links cannot be added to a trusted Baseline: "
                            + path);
                }
                BasicFileAttributes attributes = Files.readAttributes(
                        path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attributes.isRegularFile()) {
                    entries.put(path.toAbsolutePath().normalize().toString(),
                            hashCalculator.calculateSHA256(path));
                }
            }
        } catch (UncheckedIOException failure) {
            throw failure.getCause();
        }
        return new BaselineSnapshot(root, entries);
    }

    private PriorBaselineState preservePriorState(
            byte[] baselineBytes, byte[] signatureBytes) throws IOException {
        Path baseline = configuration.baselineFile().toAbsolutePath().normalize();
        Path baselineBackup = backupFile(baseline);
        Path backupSignature = hmacService.signatureFile(baselineBackup);
        byte[] previousBackupBytes = readOptionalRegularFile(baselineBackup);
        byte[] previousBackupSignature = readOptionalRegularFile(backupSignature);

        Path backupsDirectory = configuration.backupsDirectory().toAbsolutePath().normalize();
        validateArchiveRoot(backupsDirectory);
        Files.createDirectories(backupsDirectory);
        validateArchiveRoot(backupsDirectory);
        Path archive = Files.createTempDirectory(backupsDirectory, ".baseline-update-");
        writeArchiveFile(archive.resolve("baseline.txt"), baselineBytes);
        writeArchiveFile(archive.resolve("baseline.txt.hmac"), signatureBytes);
        if (previousBackupBytes != null) {
            writeArchiveFile(archive.resolve("baseline.txt.bak"), previousBackupBytes);
        }
        if (previousBackupSignature != null) {
            writeArchiveFile(archive.resolve("baseline.txt.bak.hmac"), previousBackupSignature);
        }
        return new PriorBaselineState(
                archive, baselineBytes, signatureBytes,
                previousBackupBytes, previousBackupSignature);
    }

    private void validateArchiveRoot(Path backupsDirectory) throws IOException {
        Path monitored = configuration.monitoredDirectory().toAbsolutePath().normalize();
        if (backupsDirectory.startsWith(monitored)) {
            throw new IOException("Baseline recovery archives must be outside monitored");
        }
        if (Files.exists(backupsDirectory, LinkOption.NOFOLLOW_LINKS)
                && (Files.isSymbolicLink(backupsDirectory)
                        || !Files.isDirectory(backupsDirectory, LinkOption.NOFOLLOW_LINKS))) {
            throw new IOException("Backup storage is not a safe directory: " + backupsDirectory);
        }
        Path realMonitored = monitored.toRealPath();
        if (Files.exists(backupsDirectory, LinkOption.NOFOLLOW_LINKS)
                && Files.exists(monitored, LinkOption.NOFOLLOW_LINKS)
                && backupsDirectory.toRealPath().startsWith(realMonitored)) {
            throw new IOException("Backup storage resolves inside monitored");
        }
    }

    private void writeArchiveFile(Path path, byte[] bytes) throws IOException {
        Files.write(path, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }

    private void rollback(PriorBaselineState prior, byte[] candidateBytes) throws IOException {
        Path baseline = configuration.baselineFile().toAbsolutePath().normalize();
        Path mainSignature = hmacService.signatureFile(baseline);
        fileTransaction.commitBytes(prior.baselineBytes(), baseline);
        byte[] currentSignature = readOptionalRegularFile(mainSignature);
        hmacService.replaceSignatureAfterBaselineUpdate(
                baseline, prior.signatureBytes(), currentSignature);

        Path baselineBackup = backupFile(baseline);
        Path backupSignature = hmacService.signatureFile(baselineBackup);
        restoreOptionalArtifact(
                baselineBackup, prior.backupBytes(), candidateBytes);
        restoreOptionalArtifact(
                backupSignature, prior.backupSignatureBytes(), prior.signatureBytes());
    }

    private void restoreOptionalArtifact(Path path, byte[] originalBytes, byte[] generatedBytes)
            throws IOException {
        if (originalBytes != null) {
            writeFileAtomically(path, originalBytes);
            return;
        }
        byte[] current = readOptionalRegularFile(path);
        if (current == null) {
            return;
        }
        if (generatedBytes == null || !java.util.Arrays.equals(current, generatedBytes)) {
            throw new IOException("Refusing to remove an unexpected recovery artifact: " + path);
        }
        Files.delete(path);
    }

    private void writeFileAtomically(Path target, byte[] bytes) throws IOException {
        if (Files.isSymbolicLink(target)) {
            throw new IOException("Refusing to replace a symbolic link: " + target);
        }
        Path parent = target.toAbsolutePath().normalize().getParent();
        Path temporary = Files.createTempFile(parent,
                target.getFileName().toString() + ".fim-update-", ".tmp");
        try {
            Files.write(temporary, bytes,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            try {
                Files.move(temporary, target,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private byte[] readRequiredRegularFile(Path path) throws IOException {
        byte[] bytes = readOptionalRegularFile(path);
        if (bytes == null) {
            throw new IOException("Required Baseline artifact is missing: " + path);
        }
        return bytes;
    }

    private byte[] readOptionalRegularFile(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        if (Files.isSymbolicLink(path)
                || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Baseline artifact is not a regular file: " + path);
        }
        return Files.readAllBytes(path);
    }

    private Path backupFile(Path baseline) {
        return baseline.resolveSibling(baseline.getFileName() + BaselineManager.BACKUP_SUFFIX);
    }

    private void requireMonitoredRoot(Path root) throws IOException {
        if (!configuration.monitoredDirectory().toAbsolutePath().normalize()
                .equals(root.toAbsolutePath().normalize())) {
            throw new IOException("Baseline review belongs to a different monitored root");
        }
    }

    private static String sha256(byte[] bytes) throws IOException {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException failure) {
            throw new IOException("SHA-256 is unavailable", failure);
        }
    }

    private record PriorBaselineState(
            Path archiveDirectory,
            byte[] baselineBytes,
            byte[] signatureBytes,
            byte[] backupBytes,
            byte[] backupSignatureBytes) {

        private PriorBaselineState {
            baselineBytes = baselineBytes.clone();
            signatureBytes = signatureBytes.clone();
            backupBytes = backupBytes == null ? null : backupBytes.clone();
            backupSignatureBytes = backupSignatureBytes == null
                    ? null : backupSignatureBytes.clone();
        }

        @Override
        public byte[] baselineBytes() {
            return baselineBytes.clone();
        }

        @Override
        public byte[] signatureBytes() {
            return signatureBytes.clone();
        }

        @Override
        public byte[] backupBytes() {
            return backupBytes == null ? null : backupBytes.clone();
        }

        @Override
        public byte[] backupSignatureBytes() {
            return backupSignatureBytes == null ? null : backupSignatureBytes.clone();
        }
    }
}
