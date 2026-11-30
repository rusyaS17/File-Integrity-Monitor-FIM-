package kz.kaznaru.fim.application;

import kz.kaznaru.fim.model.BackupFile;
import kz.kaznaru.fim.model.BackupManifest;
import kz.kaznaru.fim.model.BackupStatus;
import kz.kaznaru.fim.model.BackupVerificationResult;
import kz.kaznaru.fim.model.EventType;
import kz.kaznaru.fim.core.HashCalculator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Verifies backup manifests and every stored file against its recorded SHA-256. */
public final class BackupVerificationService {

    private final BackupService backupService;
    private final HashCalculator hashCalculator;

    public BackupVerificationService(BackupService backupService, HashCalculator hashCalculator) {
        this.backupService = Objects.requireNonNull(backupService, "backupService");
        this.hashCalculator = Objects.requireNonNull(hashCalculator, "hashCalculator");
    }

    public BackupVerificationResult verifyBackup(String backupId) throws SQLException {
        BackupManifest manifest;
        try {
            manifest = backupService.getBackup(backupId);
        } catch (IOException | RuntimeException exception) {
            BackupStatus status = backupService.backupDirectoryPresent(backupId)
                    ? BackupStatus.CORRUPTED : BackupStatus.NOT_AVAILABLE;
            String error = safeMessage(exception);
            backupService.recordOperationEvent(EventType.BACKUP_FAILED, backupId,
                    null, null, "Backup verification failed: " + error);
            return new BackupVerificationResult(backupId, status, 0, List.of(error));
        }

        List<String> errors = new ArrayList<>();
        int verifiedFiles = 0;
        for (BackupFile file : manifest.files()) {
            try {
                verifyStoredFile(backupId, file);
                verifiedFiles++;
            } catch (IOException | RuntimeException exception) {
                errors.add(file.originalPath() + ": " + safeMessage(exception));
            }
        }

        BackupStatus status = errors.isEmpty()
                ? BackupStatus.VERIFIED : BackupStatus.CORRUPTED;
        if (status == BackupStatus.VERIFIED) {
            backupService.recordFileEvents(
                    EventType.BACKUP_VERIFIED, backupId, manifest.files());
        } else {
            backupService.recordOperationEvent(EventType.BACKUP_FAILED, backupId,
                    null, null, "Backup verification failed: " + String.join("; ", errors));
        }
        return new BackupVerificationResult(backupId, status, verifiedFiles, errors);
    }

    void verifyStoredFile(String backupId, BackupFile file) throws IOException {
        Path storedFile = backupService.resolveBackupFile(backupId, file);
        if (!Files.isRegularFile(storedFile, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(storedFile)) {
            throw new IOException("Backup file is missing or is not a regular file");
        }
        if (Files.size(storedFile) != file.fileSize()) {
            throw new IOException("Backup file size does not match its manifest");
        }
        String hash = hashCalculator.calculateSHA256(storedFile);
        if (!hash.equalsIgnoreCase(file.sha256())) {
            throw new IOException("Backup SHA-256 does not match its manifest");
        }
    }

    private String safeMessage(Throwable failure) {
        return failure.getMessage() == null || failure.getMessage().isBlank()
                ? failure.getClass().getSimpleName() : failure.getMessage();
    }
}
