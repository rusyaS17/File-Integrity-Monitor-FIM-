package kz.kaznaru.fim.application;

import kz.kaznaru.fim.application.BaselineRuntimeCoordinator.OperationLease;
import kz.kaznaru.fim.database.DatabaseManager;
import kz.kaznaru.fim.database.EventRepository;
import kz.kaznaru.fim.database.FileRepository;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;

/** Reads monitoring status and persisted activity for the configured root. */
public final class FileMonitoringQueryService {

    public static final int MAX_RECENT_EVENTS = 100;

    private final Path monitoredDirectory;
    private final BaselineRuntimeCoordinator baselineCoordinator;
    private final MonitoringService monitoringService;
    private final DatabaseManager databaseManager;
    private final FileRepository fileRepository;
    private final EventRepository eventRepository;

    public FileMonitoringQueryService(
            Path monitoredDirectory,
            BaselineRuntimeCoordinator baselineCoordinator,
            MonitoringService monitoringService,
            DatabaseManager databaseManager,
            FileRepository fileRepository,
            EventRepository eventRepository) {
        this.monitoredDirectory = Objects.requireNonNull(
                monitoredDirectory, "monitoredDirectory").toAbsolutePath().normalize();
        this.baselineCoordinator = Objects.requireNonNull(
                baselineCoordinator, "baselineCoordinator");
        this.monitoringService = Objects.requireNonNull(
                monitoringService, "monitoringService");
        this.databaseManager = Objects.requireNonNull(databaseManager, "databaseManager");
        this.fileRepository = Objects.requireNonNull(fileRepository, "fileRepository");
        this.eventRepository = Objects.requireNonNull(eventRepository, "eventRepository");
    }

    public FileMonitoringSnapshot query(int recentEventLimit) throws SQLException {
        if (recentEventLimit < 1 || recentEventLimit > MAX_RECENT_EVENTS) {
            throw new IllegalArgumentException(
                    "Recent event limit must be between 1 and " + MAX_RECENT_EVENTS);
        }

        String monitoredRoot = monitoredDirectory.toString();
        try (OperationLease ignored = baselineCoordinator.acquireOperation()) {
            return databaseManager.inTransaction(connection -> {
                var fileCounts = fileRepository.getStatusCountsByRoot(
                        connection, monitoredRoot);
                var recentEvents = eventRepository.findRecentIntegrityByRoot(
                        connection, monitoredRoot, recentEventLimit);
                Throwable failure = monitoringService.lastFailure();
                FileMonitoringSnapshot.Status status = failure != null
                        ? FileMonitoringSnapshot.Status.ERROR
                        : monitoringService.isRunning()
                                ? FileMonitoringSnapshot.Status.RUNNING
                                : FileMonitoringSnapshot.Status.STOPPED;
                return new FileMonitoringSnapshot(
                        status,
                        monitoredDirectory,
                        fileCounts.totalFiles(),
                        recentEvents,
                        failure == null ? null : failure.getMessage());
            });
        }
    }
}
