package kz.kaznaru.fim.application;

import kz.kaznaru.fim.model.ScanReport;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/** Persisted scanner results with filesystem modification-time metadata. */
public record FileScannerSnapshot(
        ScanReport report,
        Map<Path, Instant> lastModifiedTimes,
        Map<Path, String> metadataErrors) {

    public FileScannerSnapshot {
        report = Objects.requireNonNull(report, "report");
        lastModifiedTimes = Map.copyOf(lastModifiedTimes);
        metadataErrors = Map.copyOf(metadataErrors);
    }
}
