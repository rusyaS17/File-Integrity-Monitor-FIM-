package kz.kaznaru.fim.model;

import java.util.List;

/** Immutable manifest describing the contents and creation time of one backup. */
public record BackupManifest(
        String backupId,
        String createdAt,
        int totalFiles,
        List<BackupFile> files) {

    public BackupManifest {
        files = files == null ? List.of() : List.copyOf(files);
    }
}
