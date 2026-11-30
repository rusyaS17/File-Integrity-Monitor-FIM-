package kz.kaznaru.fim.model;

/** Describes a filesystem event independently from a file's baseline status. */
public enum EventType {
    SAFE,
    MODIFIED,
    NEW,
    DELETED,
    ERROR,
    BACKUP_CREATED,
    BACKUP_VERIFIED,
    BACKUP_FAILED,
    FILE_RESTORED,
    RESTORE_FAILED
}
