package kz.kaznaru.fim.model;

import java.util.List;

/** Result of checking every file captured by a backup. */
public record BackupVerificationResult(
        String backupId,
        BackupStatus status,
        int verifiedFiles,
        List<String> errors) {

    public BackupVerificationResult {
        errors = errors == null ? List.of() : List.copyOf(errors);
    }
}
