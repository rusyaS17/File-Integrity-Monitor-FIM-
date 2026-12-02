package kz.kaznaru.fim.desktop.bootstrap;

import kz.kaznaru.fim.application.ApplicationConfiguration;
import kz.kaznaru.fim.application.ApiQueryService;
import kz.kaznaru.fim.application.BaselineCreationResult;
import kz.kaznaru.fim.application.BaselineCreationService;
import kz.kaznaru.fim.application.BaselineUpdatePreview;
import kz.kaznaru.fim.application.BaselineUpdateResult;
import kz.kaznaru.fim.application.BaselineUpdateService;
import kz.kaznaru.fim.application.BaselineStatus;
import kz.kaznaru.fim.application.BaselineStatusQueryService;
import kz.kaznaru.fim.application.BackgroundTaskService;
import kz.kaznaru.fim.application.BaselineRuntimeCoordinator;
import kz.kaznaru.fim.application.BaselineIntegrityGuard;
import kz.kaznaru.fim.application.BackupService;
import kz.kaznaru.fim.application.BackupVerificationService;
import kz.kaznaru.fim.application.DashboardQueryService;
import kz.kaznaru.fim.application.DashboardSnapshot;
import kz.kaznaru.fim.application.EventProcessor;
import kz.kaznaru.fim.application.EventHistoryQueryService;
import kz.kaznaru.fim.application.FileScannerSnapshot;
import kz.kaznaru.fim.application.FileMonitoringQueryService;
import kz.kaznaru.fim.application.FileMonitoringSnapshot;
import kz.kaznaru.fim.application.MonitoringService;
import kz.kaznaru.fim.application.RootUpdatedEvent;
import kz.kaznaru.fim.application.RestoreService;
import kz.kaznaru.fim.application.ScanJobService;
import kz.kaznaru.fim.application.ScanPersistenceService;
import kz.kaznaru.fim.application.SettingsQueryService;
import kz.kaznaru.fim.core.BaselineFileTransaction;
import kz.kaznaru.fim.core.BaselineManager;
import kz.kaznaru.fim.core.BaselineSnapshot;
import kz.kaznaru.fim.core.DirectoryScanner;
import kz.kaznaru.fim.core.HashCalculator;
import kz.kaznaru.fim.database.DatabaseManager;
import kz.kaznaru.fim.database.EventRepository;
import kz.kaznaru.fim.database.FileRepository;
import kz.kaznaru.fim.database.MonitoredFileRecord;
import kz.kaznaru.fim.model.FileScanResult;
import kz.kaznaru.fim.model.FileStatus;
import kz.kaznaru.fim.model.EventType;
import kz.kaznaru.fim.model.BackupManifest;
import kz.kaznaru.fim.model.BackupSummary;
import kz.kaznaru.fim.model.BackupVerificationResult;
import kz.kaznaru.fim.model.RestoreResult;
import kz.kaznaru.fim.model.ScanReport;
import kz.kaznaru.fim.security.BaselineHmacService;
import kz.kaznaru.fim.security.BaselineKeyStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/** Creates and owns the services shared by the desktop presentation layer. */
public final class DesktopServiceContext implements AutoCloseable {

    private final ApplicationConfiguration configuration;
    private final DatabaseManager databaseManager;
    private final BaselineManager baselineManager;
    private final BaselineRuntimeCoordinator baselineRuntimeCoordinator;
    private final BaselineHmacService baselineHmacService;
    private final BaselineIntegrityGuard baselineIntegrityGuard;
    private final BaselineCreationService baselineCreationService;
    private final BaselineUpdateService baselineUpdateService;
    private final BaselineStatusQueryService baselineStatusQueryService;
    private final ApiQueryService apiQueryService;
    private final EventHistoryQueryService eventHistoryQueryService;
    private final BackupService backupService;
    private final BackupVerificationService backupVerificationService;
    private final RestoreService restoreService;
    private final FileMonitoringQueryService fileMonitoringQueryService;
    private final ScanJobService scanJobService;
    private final DirectoryScanner directoryScanner;
    private final FileRepository fileRepository;
    private final ScanPersistenceService persistenceService;
    private final DashboardQueryService dashboardQueryService;
    private final BackgroundTaskService backgroundTaskService;
    private final EventProcessor eventProcessor;
    private final MonitoringService monitoringService;
    private final SettingsQueryService settingsQueryService;
    private volatile int apiPort;
    private volatile boolean closed;

    public DesktopServiceContext() throws IOException, SQLException {
        this(ApplicationConfiguration.defaults());
    }

    public DesktopServiceContext(ApplicationConfiguration configuration)
            throws IOException, SQLException {
        this(configuration, BaselineKeyStore.forCurrentUser());
    }

    /** Allows tests and embedded deployments to provide an isolated per-user key location. */
    public DesktopServiceContext(
            ApplicationConfiguration configuration, BaselineKeyStore baselineKeyStore)
            throws IOException, SQLException {
        this.configuration = Objects.requireNonNull(configuration, "configuration");
        Objects.requireNonNull(baselineKeyStore, "baselineKeyStore");
        Path configuredKey = baselineKeyStore.keyFile();
        if (configuredKey.startsWith(configuration.applicationDirectory().toAbsolutePath()
                .normalize())) {
            throw new IOException("Baseline HMAC key must be stored outside the application directory");
        }
        apiPort = configuration.apiPort();
        Files.createDirectories(configuration.monitoredDirectory());

        BaselineFileTransaction transaction = new BaselineFileTransaction();
        BaselineFileTransaction.RecoveryInspection recovery =
                transaction.inspectRecovery(configuration.baselineFile());
        if (recovery.status() != BaselineFileTransaction.RecoveryStatus.NONE) {
            throw new IOException("Unfinished baseline transaction detected ("
                    + recovery.status() + "). " + recovery.detail()
                    + " Journal: " + recovery.journalFile()
                    + "; artifacts: " + recovery.artifacts()
                    + ". Preserve these files and invoke BaselineFileTransaction.recover() "
                    + "explicitly before restarting.");
        }

        DatabaseManager initializedDatabaseManager =
                new DatabaseManager(configuration.databaseFile());
        initializedDatabaseManager.initializeSchema();

        EventRepository initializedEventRepository =
                new EventRepository(initializedDatabaseManager);
        BaselineHmacService initializedBaselineHmacService =
                new BaselineHmacService(baselineKeyStore);
        BaselineManager initializedBaselineManager = new BaselineManager();
        Path baselineFile = configuration.baselineFile().toAbsolutePath().normalize();
        Path baselineBackup = baselineFile.resolveSibling(
                baselineFile.getFileName() + BaselineManager.BACKUP_SUFFIX);
        boolean baselineArtifactsExist = Files.exists(baselineFile, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                || Files.exists(baselineBackup, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                || Files.exists(initializedBaselineHmacService.signatureFile(baselineFile),
                        java.nio.file.LinkOption.NOFOLLOW_LINKS);
        BaselineHmacService.Verification initialVerification =
                initializedBaselineHmacService.verify(baselineFile);
        if (initialVerification.verified()) {
            try {
                initializedBaselineManager.loadBaselineBytes(
                        initialVerification.baselineBytes(), configuration.monitoredDirectory());
            } catch (IOException invalidFormat) {
                initialVerification = new BaselineHmacService.Verification(
                        BaselineHmacService.State.INVALID_BASELINE,
                        initialVerification.baselineBytes(),
                        "Authenticated Baseline has an invalid format");
            }
        }
        boolean initialIntegrityTrusted = !baselineArtifactsExist
                || initialVerification.verified();
        BaselineIntegrityGuard initializedBaselineIntegrityGuard =
                new BaselineIntegrityGuard(
                        initializedBaselineHmacService,
                        baselineFile,
                        configuration.monitoredDirectory(),
                        baselineArtifactsExist,
                        initializedEventRepository);
        if (!initialIntegrityTrusted) {
            initializedBaselineIntegrityGuard.recordStartupFailure(initialVerification);
        }
        BaselineRuntimeCoordinator initializedBaselineRuntimeCoordinator =
                new BaselineRuntimeCoordinator(new BaselineSnapshot(
                        configuration.monitoredDirectory(),
                        initializedBaselineManager.getBaselineEntries()),
                        initialIntegrityTrusted,
                        initializedBaselineIntegrityGuard::verifyBeforeOperation);
        if (!initialIntegrityTrusted) {
            initializedBaselineRuntimeCoordinator.blockForIntegrityFailure(
                    "Baseline integrity check failed (" + initialVerification.state() + "): "
                            + initialVerification.detail());
        }
        BaselineStatusQueryService initializedBaselineStatusQueryService =
                new BaselineStatusQueryService(configuration, initializedBaselineManager,
                        initializedBaselineHmacService, initializedBaselineRuntimeCoordinator);

        DirectoryScanner initializedDirectoryScanner = new DirectoryScanner();
        ScanPersistenceService initializedPersistenceService =
                new ScanPersistenceService(initializedDatabaseManager);
        DashboardQueryService initializedDashboardQueryService =
                new DashboardQueryService(initializedDatabaseManager);
        FileRepository initializedFileRepository =
                new FileRepository(initializedDatabaseManager);
        HashCalculator initializedHashCalculator = new HashCalculator();
        EventHistoryQueryService initializedEventHistoryQueryService =
                new EventHistoryQueryService(
                        configuration.monitoredDirectory(),
                        initializedBaselineRuntimeCoordinator,
                        initializedEventRepository);
        ApiQueryService initializedApiQueryService = new ApiQueryService(
                configuration.monitoredDirectory(),
                initializedBaselineRuntimeCoordinator,
                initializedDatabaseManager,
                initializedFileRepository,
                initializedEventRepository);
        EventProcessor initializedEventProcessor = new EventProcessor(
                configuration.monitoredDirectory(),
                initializedBaselineRuntimeCoordinator,
                initializedDirectoryScanner,
                initializedPersistenceService);
        MonitoringService initializedMonitoringService = new MonitoringService(
                configuration.monitoredDirectory(),
                initializedEventProcessor,
                configuration.watchDebounceDuration(),
                configuration.reconciliationInterval(),
                initializedBaselineRuntimeCoordinator);
        FileMonitoringQueryService initializedFileMonitoringQueryService =
                new FileMonitoringQueryService(
                        configuration.monitoredDirectory(),
                        initializedBaselineRuntimeCoordinator,
                        initializedMonitoringService,
                        initializedDatabaseManager,
                        initializedFileRepository,
                        initializedEventRepository);
        BackgroundTaskService initializedBackgroundTaskService =
                new BackgroundTaskService();
        ScanJobService initializedScanJobService = new ScanJobService(
                initializedBaselineRuntimeCoordinator,
                initializedBackgroundTaskService,
                initializedMonitoringService::scanManually);
        BaselineCreationService initializedBaselineCreationService =
                new BaselineCreationService(configuration, initializedBaselineManager,
                        initializedBaselineRuntimeCoordinator, initializedMonitoringService,
                        initializedBaselineHmacService, initializedBaselineIntegrityGuard);
        BaselineUpdateService initializedBaselineUpdateService =
                new BaselineUpdateService(configuration, initializedBaselineManager,
                        initializedBaselineRuntimeCoordinator, initializedMonitoringService,
                        initializedBaselineHmacService, initializedBaselineIntegrityGuard);
        BackupService initializedBackupService = new BackupService(
                configuration, initializedBaselineRuntimeCoordinator,
                initializedHashCalculator, initializedEventRepository);
        BackupVerificationService initializedBackupVerificationService =
                new BackupVerificationService(initializedBackupService,
                        initializedHashCalculator);
        RestoreService initializedRestoreService = new RestoreService(
                initializedBackupService, initializedBackupVerificationService,
                initializedBaselineRuntimeCoordinator, initializedHashCalculator);

        databaseManager = initializedDatabaseManager;
        baselineManager = initializedBaselineManager;
        baselineRuntimeCoordinator = initializedBaselineRuntimeCoordinator;
        baselineHmacService = initializedBaselineHmacService;
        baselineIntegrityGuard = initializedBaselineIntegrityGuard;
        baselineCreationService = initializedBaselineCreationService;
        baselineUpdateService = initializedBaselineUpdateService;
        baselineStatusQueryService = initializedBaselineStatusQueryService;
        apiQueryService = initializedApiQueryService;
        eventHistoryQueryService = initializedEventHistoryQueryService;
        backupService = initializedBackupService;
        backupVerificationService = initializedBackupVerificationService;
        restoreService = initializedRestoreService;
        fileMonitoringQueryService = initializedFileMonitoringQueryService;
        scanJobService = initializedScanJobService;
        directoryScanner = initializedDirectoryScanner;
        fileRepository = initializedFileRepository;
        persistenceService = initializedPersistenceService;
        dashboardQueryService = initializedDashboardQueryService;
        backgroundTaskService = initializedBackgroundTaskService;
        eventProcessor = initializedEventProcessor;
        monitoringService = initializedMonitoringService;
        settingsQueryService = new SettingsQueryService(
                configuration, initializedMonitoringService,
                initializedBaselineStatusQueryService, () -> apiPort);
    }

    public ApplicationConfiguration configuration() {
        return configuration;
    }

    public DatabaseManager databaseManager() {
        return databaseManager;
    }

    public BaselineManager baselineManager() {
        return baselineManager;
    }

    public BaselineRuntimeCoordinator baselineRuntimeCoordinator() {
        return baselineRuntimeCoordinator;
    }

    public BaselineHmacService baselineHmacService() {
        return baselineHmacService;
    }

    public BaselineStatusQueryService baselineStatusQueryService() {
        return baselineStatusQueryService;
    }

    public ApiQueryService apiQueryService() {
        return apiQueryService;
    }

    public EventHistoryQueryService eventHistoryQueryService() {
        return eventHistoryQueryService;
    }

    public BackupService backupService() {
        ensureOpen();
        return backupService;
    }

    public BackupVerificationService backupVerificationService() {
        ensureOpen();
        return backupVerificationService;
    }

    public RestoreService restoreService() {
        ensureOpen();
        return restoreService;
    }

    public FileMonitoringQueryService fileMonitoringQueryService() {
        return fileMonitoringQueryService;
    }

    public ScanJobService scanJobService() {
        return scanJobService;
    }

    public BaselineStatus baselineStatus() {
        ensureOpen();
        return baselineStatusQueryService.query();
    }

    public BackgroundTaskService.TaskHandle<BaselineCreationResult>
            createInitialBaselineAsync() {
        ensureOpen();
        return backgroundTaskService.submit(() -> {
            ensureOpen();
            return baselineCreationService.createInitialBaseline();
        });
    }

    public BackgroundTaskService.TaskHandle<BaselineCreationResult>
            migrateUnsignedBaselineAsync() {
        ensureOpen();
        return backgroundTaskService.submit(() -> {
            ensureOpen();
            return baselineCreationService.migrateUnsignedBaseline();
        });
    }

    public BackgroundTaskService.TaskHandle<BaselineUpdatePreview>
            prepareBaselineUpdateAsync() {
        ensureOpen();
        return backgroundTaskService.submit(() -> {
            ensureOpen();
            return baselineUpdateService.prepareReview();
        });
    }

    public BackgroundTaskService.TaskHandle<BaselineUpdateResult>
            updateBaselineAsync(BaselineUpdatePreview review) {
        ensureOpen();
        Objects.requireNonNull(review, "review");
        return backgroundTaskService.submit(() -> {
            ensureOpen();
            return baselineUpdateService.update(review);
        });
    }

    public DirectoryScanner directoryScanner() {
        return directoryScanner;
    }

    public ScanPersistenceService persistenceService() {
        return persistenceService;
    }

    public DashboardQueryService dashboardQueryService() {
        return dashboardQueryService;
    }

    public BackgroundTaskService backgroundTaskService() {
        return backgroundTaskService;
    }

    public EventProcessor eventProcessor() {
        return eventProcessor;
    }

    public MonitoringService monitoringService() {
        return monitoringService;
    }

    public SettingsQueryService settingsQueryService() {
        ensureOpen();
        return settingsQueryService;
    }

    /** Updates the bound API port after the existing server starts. */
    public void updateApiPort(int port) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Bound API port must be between 1 and 65535");
        }
        apiPort = port;
    }

    public void addRootUpdatedListener(Consumer<RootUpdatedEvent> listener) {
        ensureOpen();
        persistenceService.addRootUpdatedListener(listener);
    }

    public boolean removeRootUpdatedListener(Consumer<RootUpdatedEvent> listener) {
        return persistenceService.removeRootUpdatedListener(listener);
    }

    public void addMonitoringErrorListener(Consumer<Throwable> listener) {
        ensureOpen();
        monitoringService.addErrorListener(listener);
    }

    public boolean removeMonitoringErrorListener(Consumer<Throwable> listener) {
        return monitoringService.removeErrorListener(listener);
    }

    public BackgroundTaskService.TaskHandle<DashboardSnapshot> queryDashboardAsync(
            Instant fromInclusive,
            Instant toExclusive,
            Duration bucketSize,
            int recentEventLimit) {
        ensureOpen();
        return backgroundTaskService.submit(() -> {
            ensureOpen();
            try (BaselineRuntimeCoordinator.OperationLease ignored =
                         baselineRuntimeCoordinator.acquireOperation()) {
                return dashboardQueryService.query(
                        configuration.monitoredDirectory(),
                        fromInclusive,
                        toExclusive,
                        bucketSize,
                        recentEventLimit);
            }
        });
    }

    public BackgroundTaskService.TaskHandle<EventHistoryQueryService.EventHistoryPage>
            queryEventHistoryAsync(
                    int limit,
                    int offset,
                    Optional<EventType> eventTypeFilter,
                    Optional<String> filePathQuery) {
        ensureOpen();
        return backgroundTaskService.submit(() -> {
            ensureOpen();
            return eventHistoryQueryService.query(
                    limit, offset, eventTypeFilter, filePathQuery);
        });
    }

    public BackgroundTaskService.TaskHandle<List<BackupSummary>> listBackupsAsync() {
        ensureOpen();
        return backgroundTaskService.submit(() -> {
            ensureOpen();
            return backupService.listBackups();
        });
    }

    public BackgroundTaskService.TaskHandle<BackupManifest> getBackupAsync(String backupId) {
        ensureOpen();
        return backgroundTaskService.submit(() -> {
            ensureOpen();
            return backupService.getBackup(backupId);
        });
    }

    public BackgroundTaskService.TaskHandle<BackupManifest> createBackupAsync() {
        ensureOpen();
        return backgroundTaskService.submit(() -> {
            ensureOpen();
            return backupService.createBackup();
        });
    }

    public BackgroundTaskService.TaskHandle<BackupVerificationResult> verifyBackupAsync(
            String backupId) {
        ensureOpen();
        return backgroundTaskService.submit(() -> {
            ensureOpen();
            return backupVerificationService.verifyBackup(backupId);
        });
    }

    public BackgroundTaskService.TaskHandle<RestoreResult> restoreFileAsync(
            String backupId, String originalPath, boolean overwriteConfirmed) {
        ensureOpen();
        return backgroundTaskService.submit(() -> {
            ensureOpen();
            return restoreService.restoreFile(backupId, originalPath, overwriteConfirmed);
        });
    }

    public BackgroundTaskService.TaskHandle<FileMonitoringSnapshot> queryFileMonitoringAsync(
            int recentEventLimit) {
        ensureOpen();
        return backgroundTaskService.submit(() -> {
            ensureOpen();
            return fileMonitoringQueryService.query(recentEventLimit);
        });
    }

    public BackgroundTaskService.TaskHandle<ScanReport> scanAsync() {
        ensureOpen();
        return backgroundTaskService.submit(() -> {
            ensureOpen();
            try (BaselineRuntimeCoordinator.OperationLease lease =
                         baselineRuntimeCoordinator.acquireOperation()) {
                return scanAndPersist(lease);
            }
        });
    }

    public BackgroundTaskService.TaskHandle<FileScannerSnapshot> scanFileResultsAsync() {
        ensureOpen();
        return backgroundTaskService.submit(() -> {
            ensureOpen();
            try (BaselineRuntimeCoordinator.OperationLease lease =
                         baselineRuntimeCoordinator.acquireOperation()) {
                scanAndPersist(lease);
                return loadFileScannerSnapshot();
            }
        });
    }

    public BackgroundTaskService.TaskHandle<FileScannerSnapshot> refreshFileResultsAsync() {
        ensureOpen();
        return backgroundTaskService.submit(() -> {
            ensureOpen();
            try (BaselineRuntimeCoordinator.OperationLease ignored =
                         baselineRuntimeCoordinator.acquireOperation()) {
                return loadFileScannerSnapshot();
            }
        });
    }

    private ScanReport scanAndPersist(BaselineRuntimeCoordinator.OperationLease lease)
            throws IOException, SQLException {
        return monitoringService.scanManually(lease);
    }

    private FileScannerSnapshot loadFileScannerSnapshot() throws SQLException {
        Path root = configuration.monitoredDirectory();
        List<FileScanResult> results = new ArrayList<>();
        Map<Path, Instant> lastModifiedTimes = new LinkedHashMap<>();
        Map<Path, String> metadataErrors = new LinkedHashMap<>();

        for (MonitoredFileRecord record : fileRepository.findByRoot(root.toString())) {
            Path file = Path.of(record.filePath()).toAbsolutePath().normalize();
            results.add(new FileScanResult(
                    file, record.status(), record.details(), record.sha256Hash()));
            if (record.status() == FileStatus.DELETED) {
                continue;
            }
            try {
                lastModifiedTimes.put(file, Files.getLastModifiedTime(file).toInstant());
            } catch (IOException | SecurityException exception) {
                metadataErrors.put(file, exception.getMessage() == null
                        ? exception.getClass().getSimpleName()
                        : exception.getMessage());
            }
        }
        return new FileScannerSnapshot(
                new ScanReport(List.copyOf(results)), lastModifiedTimes, metadataErrors);
    }

    public BackgroundTaskService.TaskHandle<Void> startMonitoringAsync() {
        ensureOpen();
        return backgroundTaskService.submit(() -> {
            ensureOpen();
            monitoringService.start();
            return null;
        });
    }

    public BackgroundTaskService.TaskHandle<Void> stopMonitoringAsync() {
        ensureOpen();
        return backgroundTaskService.submit(monitoringService::stop);
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        monitoringService.close();
        backgroundTaskService.close();
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("Desktop service context is closed");
        }
    }
}
