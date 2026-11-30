package kz.kaznaru.fim.application;

import kz.kaznaru.fim.application.BaselineRuntimeCoordinator.OperationLease;
import kz.kaznaru.fim.core.HashCalculator;
import kz.kaznaru.fim.model.BackupFile;
import kz.kaznaru.fim.model.BackupManifest;
import kz.kaznaru.fim.model.EventType;
import kz.kaznaru.fim.model.RestoreResult;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.SQLException;
import java.util.Objects;

/** Restores a verified backup file after enforcing the monitored-root boundary. */
public final class RestoreService {

    private final BackupService backupService;
    private final BackupVerificationService verificationService;
    private final BaselineRuntimeCoordinator baselineCoordinator;
    private final HashCalculator hashCalculator;

    public RestoreService(
            BackupService backupService,
            BackupVerificationService verificationService,
            BaselineRuntimeCoordinator baselineCoordinator,
            HashCalculator hashCalculator) {
        this.backupService = Objects.requireNonNull(backupService, "backupService");
        this.verificationService = Objects.requireNonNull(
                verificationService, "verificationService");
        this.baselineCoordinator = Objects.requireNonNull(
                baselineCoordinator, "baselineCoordinator");
        this.hashCalculator = Objects.requireNonNull(hashCalculator, "hashCalculator");
    }

    /**
     * Restores a missing file immediately. A changed existing file is left untouched until
     * {@code overwriteConfirmed} is true, which the UI obtains from a confirmation dialog.
     */
    public RestoreResult restoreFile(
            String backupId, String originalPath, boolean overwriteConfirmed)
            throws IOException, SQLException {
        String eventPath = originalPath == null ? backupId : originalPath;
        OperationLease acquiredLease;
        try {
            acquiredLease = baselineCoordinator.acquireOperation();
        } catch (RuntimeException failure) {
            try {
                backupService.recordOperationEvent(EventType.RESTORE_FAILED,
                        eventPath, null, null,
                        "Restore from " + backupId + " failed: " + safeMessage(failure));
            } catch (SQLException loggingFailure) {
                failure.addSuppressed(loggingFailure);
            }
            throw failure;
        }
        try (OperationLease ignored = acquiredLease) {
            try {
                BackupManifest manifest = backupService.getBackup(backupId);
                BackupFile file = manifest.files().stream()
                        .filter(item -> item.originalPath().equals(originalPath))
                        .findFirst()
                        .orElseThrow(() -> new IOException(
                                "The selected file is not listed in this backup"));
                verificationService.verifyStoredFile(backupId, file);

                Path target = backupService.resolveMonitoredFile(file.originalPath());
                Path monitoredRoot = backupService.monitoredRoot();
                if (Files.isSymbolicLink(monitoredRoot)) {
                    throw new IOException("The monitored directory must not be a symbolic link");
                }

                boolean targetExists = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
                String oldHash = null;
                if (targetExists) {
                    if (Files.isSymbolicLink(target)
                            || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                        throw new IOException("Restore target is not a regular file: " + target);
                    }
                    oldHash = hashCalculator.calculateSHA256(target);
                    if (oldHash.equalsIgnoreCase(file.sha256())) {
                        return new RestoreResult(RestoreResult.Outcome.ALREADY_CURRENT,
                                target.toString(), "The file already matches this backup.");
                    }
                    if (!overwriteConfirmed) {
                        return new RestoreResult(
                                RestoreResult.Outcome.CONFIRMATION_REQUIRED,
                                target.toString(),
                                "The existing file differs from the selected backup.");
                    }
                }

                prepareSafeParent(target, monitoredRoot);
                Path storedFile = backupService.resolveBackupFile(backupId, file);
                Path temporaryFile = Files.createTempFile(
                        backupService.backupsDirectory(), ".restore-", ".tmp");
                try {
                    Files.copy(storedFile, temporaryFile, StandardCopyOption.REPLACE_EXISTING);
                    String temporaryHash = hashCalculator.calculateSHA256(temporaryFile);
                    if (!temporaryHash.equalsIgnoreCase(file.sha256())) {
                        throw new IOException("Staged restore SHA-256 verification failed");
                    }
                    moveIntoPlace(temporaryFile, target, targetExists);
                } finally {
                    Files.deleteIfExists(temporaryFile);
                }

                String restoredHash = hashCalculator.calculateSHA256(target);
                if (!restoredHash.equalsIgnoreCase(file.sha256())) {
                    throw new IOException("Restored file SHA-256 verification failed");
                }
                backupService.recordOperationEvent(EventType.FILE_RESTORED,
                        target.toString(), oldHash, restoredHash,
                        "Restored from backup " + backupId);
                return new RestoreResult(RestoreResult.Outcome.RESTORED,
                        target.toString(), "File restored and SHA-256 verified.");
            } catch (IOException | SQLException | RuntimeException failure) {
                try {
                    backupService.recordOperationEvent(EventType.RESTORE_FAILED,
                            eventPath, null, null,
                            "Restore from " + backupId + " failed: " + safeMessage(failure));
                } catch (SQLException loggingFailure) {
                    failure.addSuppressed(loggingFailure);
                }
                throw failure;
            }
        }
    }

    private void prepareSafeParent(Path target, Path monitoredRoot) throws IOException {
        Files.createDirectories(monitoredRoot);
        Path normalizedRoot = monitoredRoot.toAbsolutePath().normalize();
        Path normalizedTarget = target.toAbsolutePath().normalize();
        if (!normalizedTarget.startsWith(normalizedRoot)
                || normalizedTarget.equals(normalizedRoot)) {
            throw new IOException("Restore target is outside the monitored directory");
        }
        Path relative = normalizedRoot.relativize(normalizedTarget);
        Path current = normalizedRoot;
        for (int index = 0; index < relative.getNameCount() - 1; index++) {
            current = current.resolve(relative.getName(index));
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(current)
                        || !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Unsafe restore parent directory: " + current);
                }
            } else {
                Files.createDirectory(current);
            }
        }
        Path realRoot = normalizedRoot.toRealPath();
        Path realParent = normalizedTarget.getParent().toRealPath();
        if (!realParent.startsWith(realRoot)) {
            throw new IOException("Restore parent resolves outside monitored");
        }
    }

    private void moveIntoPlace(Path temporaryFile, Path target, boolean replacing)
            throws IOException {
        if (!replacing) {
            Files.move(temporaryFile, target);
            return;
        }
        try {
            Files.move(temporaryFile, target,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(temporaryFile, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private String safeMessage(Throwable failure) {
        return failure.getMessage() == null || failure.getMessage().isBlank()
                ? failure.getClass().getSimpleName() : failure.getMessage();
    }
}
