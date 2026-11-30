package kz.kaznaru.fim.model;

/** Integrity and availability state for a stored backup. */
public enum BackupStatus {
    AVAILABLE,
    VERIFIED,
    CORRUPTED,
    NOT_AVAILABLE,
    RESTORED
}
