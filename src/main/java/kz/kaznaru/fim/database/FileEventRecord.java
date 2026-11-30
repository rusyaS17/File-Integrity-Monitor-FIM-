package kz.kaznaru.fim.database;

import kz.kaznaru.fim.model.EventType;

public record FileEventRecord(
        long id,
        Long monitoredFileId,
        String monitorRoot,
        String filePath,
        EventType eventType,
        String oldHash,
        String newHash,
        String details,
        String occurredAtUtc) {

}
