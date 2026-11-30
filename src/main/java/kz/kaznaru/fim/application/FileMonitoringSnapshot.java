package kz.kaznaru.fim.application;

import kz.kaznaru.fim.database.FileEventRecord;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/** Immutable view of monitoring runtime state and its persisted activity. */
public record FileMonitoringSnapshot(
        Status status,
        Path monitoredDirectory,
        long processedFileCount,
        List<FileEventRecord> recentEvents,
        String errorMessage) {

    public FileMonitoringSnapshot {
        Objects.requireNonNull(status, "status");
        monitoredDirectory = Objects.requireNonNull(
                monitoredDirectory, "monitoredDirectory").toAbsolutePath().normalize();
        if (processedFileCount < 0) {
            throw new IllegalArgumentException("processedFileCount must not be negative");
        }
        recentEvents = List.copyOf(Objects.requireNonNull(recentEvents, "recentEvents"));
    }

    public enum Status {
        RUNNING,
        STOPPED,
        ERROR
    }
}
