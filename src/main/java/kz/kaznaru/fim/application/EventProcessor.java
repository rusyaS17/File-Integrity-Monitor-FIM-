package kz.kaznaru.fim.application;

import kz.kaznaru.fim.core.DirectoryScanner;
import kz.kaznaru.fim.core.FileWatchEvent;
import kz.kaznaru.fim.core.BaselineSnapshot;
import kz.kaznaru.fim.model.FileScanResult;
import kz.kaznaru.fim.model.FileStatus;
import kz.kaznaru.fim.model.ScanReport;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Map;
import java.util.Objects;

/** Reconciles watcher notifications against the immutable trusted baseline. */
public class EventProcessor {

    private final Path monitoredRoot;
    private final Map<String, String> baseline;
    private final BaselineRuntimeCoordinator baselineCoordinator;
    private final DirectoryScanner directoryScanner;
    private final ScanPersistenceService persistenceService;

    public EventProcessor(
            Path monitoredRoot,
            Map<String, String> baseline,
            DirectoryScanner directoryScanner,
            ScanPersistenceService persistenceService) {
        this(monitoredRoot, baseline, null, directoryScanner, persistenceService);
    }

    public EventProcessor(
            Path monitoredRoot,
            BaselineRuntimeCoordinator baselineCoordinator,
            DirectoryScanner directoryScanner,
            ScanPersistenceService persistenceService) {
        this(monitoredRoot, Map.of(),
                Objects.requireNonNull(baselineCoordinator, "baselineCoordinator"),
                directoryScanner, persistenceService);
    }

    private EventProcessor(
            Path monitoredRoot,
            Map<String, String> baseline,
            BaselineRuntimeCoordinator baselineCoordinator,
            DirectoryScanner directoryScanner,
            ScanPersistenceService persistenceService) {
        this.monitoredRoot = Objects.requireNonNull(monitoredRoot, "monitoredRoot")
                .toAbsolutePath().normalize();
        this.baseline = Map.copyOf(Objects.requireNonNull(baseline, "baseline"));
        this.baselineCoordinator = baselineCoordinator;
        if (baselineCoordinator != null
                && !this.monitoredRoot.equals(
                        baselineCoordinator.snapshot().monitoredRoot())) {
            throw new IllegalArgumentException(
                    "Baseline snapshot root does not match the EventProcessor root");
        }
        this.directoryScanner = Objects.requireNonNull(directoryScanner, "directoryScanner");
        this.persistenceService = Objects.requireNonNull(
                persistenceService, "persistenceService");
    }

    public synchronized void process(FileWatchEvent event) throws IOException, SQLException {
        Objects.requireNonNull(event, "event");
        if (baselineCoordinator == null) {
            process(event, baseline);
            return;
        }
        try (BaselineRuntimeCoordinator.OperationLease lease =
                     baselineCoordinator.acquireOperation()) {
            process(event, lease.snapshot().entries());
        }
    }

    private void process(FileWatchEvent event, Map<String, String> activeBaseline)
            throws IOException, SQLException {
        switch (event.kind()) {
            case OVERFLOW -> reconcile(activeBaseline);
            case ERROR -> {
                Path path = normalizeEventPath(event.path());
                persistenceService.persistObservation(monitoredRoot,
                        new FileScanResult(path, FileStatus.ERROR, event.details(), null,
                                activeBaseline.get(path.toString())));
            }
            case CREATE, MODIFY, DELETE -> {
                Path path = normalizeEventPath(event.path());
                var observation = directoryScanner.scanFile(
                        monitoredRoot, path, activeBaseline);
                if (observation.isPresent()) {
                    persistenceService.persistObservation(monitoredRoot,
                            observation.orElseThrow());
                }
            }
        }
    }

    public synchronized void reconcile() throws IOException, SQLException {
        if (baselineCoordinator == null) {
            reconcile(baseline);
            return;
        }
        try (BaselineRuntimeCoordinator.OperationLease lease =
                     baselineCoordinator.acquireOperation()) {
            reconcile(lease.snapshot().entries());
        }
    }

    synchronized ScanReport reconcile(BaselineRuntimeCoordinator.OperationLease lease)
            throws IOException, SQLException {
        BaselineSnapshot snapshot = lease.snapshot();
        validateSnapshotRoot(snapshot);
        return reconcile(snapshot.entries());
    }

    synchronized void reconcileDuringMaintenance(BaselineRuntimeCoordinator.MaintenanceToken token)
            throws IOException, SQLException {
        if (baselineCoordinator == null) {
            throw new IllegalStateException(
                    "Maintenance reconciliation requires a runtime coordinator");
        }
        BaselineSnapshot snapshot = baselineCoordinator.snapshotForMaintenance(token);
        validateSnapshotRoot(snapshot);
        reconcile(snapshot.entries());
    }

    private ScanReport reconcile(Map<String, String> activeBaseline)
            throws IOException, SQLException {
        ScanReport report = directoryScanner.scan(monitoredRoot, activeBaseline);
        persistenceService.persist(monitoredRoot, report);
        return report;
    }

    private Path normalizeEventPath(Path path) {
        Path normalized = Objects.requireNonNull(path, "event.path")
                .toAbsolutePath().normalize();
        if (!normalized.startsWith(monitoredRoot)) {
            throw new IllegalArgumentException(
                    "Changed path is outside the monitored root: " + normalized);
        }
        return normalized;
    }

    private void validateSnapshotRoot(BaselineSnapshot snapshot) {
        if (!monitoredRoot.equals(snapshot.monitoredRoot())) {
            throw new IllegalArgumentException(
                    "Baseline snapshot root does not match the EventProcessor root");
        }
    }

    public Path monitoredRoot() {
        return monitoredRoot;
    }
}
