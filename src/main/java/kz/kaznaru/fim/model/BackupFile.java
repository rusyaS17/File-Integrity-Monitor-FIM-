package kz.kaznaru.fim.model;

/** One protected file captured by a backup manifest. Paths are relative to their roots. */
public record BackupFile(
        String originalPath,
        String backupPath,
        String sha256,
        long fileSize) {
}
