package kz.kaznaru.fim.application;

import kz.kaznaru.fim.database.DatabaseManager;
import kz.kaznaru.fim.database.EventRepository;
import kz.kaznaru.fim.database.FileEventRecord;
import kz.kaznaru.fim.database.FileRepository;
import kz.kaznaru.fim.database.MonitoredFileRecord;
import kz.kaznaru.fim.model.FileStatus;
import kz.kaznaru.fim.model.EventType;

import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Provides read-only API queries through the application's repositories. */
public final class ApiQueryService {

    private static final String VERSION_FALLBACK = "1.0.0-SNAPSHOT";

    private final String monitoredRoot;
    private final BaselineRuntimeCoordinator baselineCoordinator;
    private final DatabaseManager databaseManager;
    private final FileRepository fileRepository;
    private final EventRepository eventRepository;
    private final String version;

    public ApiQueryService(
            Path monitoredDirectory,
            BaselineRuntimeCoordinator baselineCoordinator,
            DatabaseManager databaseManager,
            FileRepository fileRepository,
            EventRepository eventRepository) {
        this.monitoredRoot = Objects.requireNonNull(monitoredDirectory, "monitoredDirectory")
                .toAbsolutePath().normalize().toString();
        this.baselineCoordinator = Objects.requireNonNull(
                baselineCoordinator, "baselineCoordinator");
        this.databaseManager = Objects.requireNonNull(databaseManager, "databaseManager");
        this.fileRepository = Objects.requireNonNull(fileRepository, "fileRepository");
        this.eventRepository = Objects.requireNonNull(eventRepository, "eventRepository");
        this.version = applicationVersion();
    }

    public List<MonitoredFileRecord> files(
            int limit, int offset, Optional<FileStatus> statusFilter) throws SQLException {
        try (BaselineRuntimeCoordinator.OperationLease ignored =
                     baselineCoordinator.acquireOperation()) {
            return fileRepository.findByRoot(monitoredRoot, limit, offset, statusFilter);
        }
    }

    public Optional<MonitoredFileRecord> file(long id) throws SQLException {
        try (BaselineRuntimeCoordinator.OperationLease ignored =
                     baselineCoordinator.acquireOperation()) {
            return fileRepository.findById(id, monitoredRoot);
        }
    }

    public List<FileEventRecord> events(
            int limit, int offset, Optional<EventType> eventTypeFilter) throws SQLException {
        try (BaselineRuntimeCoordinator.OperationLease ignored =
                     baselineCoordinator.acquireOperation()) {
            return eventRepository.findRecentByRoot(
                    monitoredRoot, limit, offset, eventTypeFilter);
        }
    }

    public HealthSnapshot health() {
        boolean databaseAvailable;
        try {
            databaseAvailable = databaseManager.withConnection(connection -> {
                try (PreparedStatement statement = connection.prepareStatement("""
                        SELECT COUNT(*)
                        FROM sqlite_master
                        WHERE type = 'table'
                          AND name IN ('monitored_files', 'file_events')
                        """);
                     ResultSet resultSet = statement.executeQuery()) {
                    return resultSet.next() && resultSet.getInt(1) == 2;
                }
            });
        } catch (SQLException exception) {
            databaseAvailable = false;
        }
        return new HealthSnapshot(
                databaseAvailable,
                baselineCoordinator.maintenanceState(),
                version);
    }

    private static String applicationVersion() {
        String implementationVersion =
                ApiQueryService.class.getPackage().getImplementationVersion();
        return implementationVersion == null || implementationVersion.isBlank()
                ? VERSION_FALLBACK
                : implementationVersion;
    }

    public record HealthSnapshot(
            boolean databaseAvailable,
            BaselineRuntimeCoordinator.MaintenanceState baselineState,
            String version) {
    }
}
