package kz.kaznaru.fim.model;

/** Row displayed in Backup & Recovery history. */
public record BackupSummary(
        String backupId,
        String createdAt,
        int totalFiles,
        BackupStatus status) {
}
