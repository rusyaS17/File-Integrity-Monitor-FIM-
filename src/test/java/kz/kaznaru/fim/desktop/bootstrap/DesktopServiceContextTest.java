package kz.kaznaru.fim.desktop.bootstrap;

import kz.kaznaru.fim.application.ApplicationConfiguration;
import kz.kaznaru.fim.application.BaselineRuntimeCoordinator;
import kz.kaznaru.fim.application.BaselineStatus;
import kz.kaznaru.fim.application.RootUpdatedEvent;
import kz.kaznaru.fim.application.DashboardSnapshot;
import kz.kaznaru.fim.core.BaselineManager;
import kz.kaznaru.fim.database.DatabaseManager;
import kz.kaznaru.fim.database.FileRepository;
import kz.kaznaru.fim.desktop.controller.MainShellController;
import kz.kaznaru.fim.desktop.controller.BackupRecoveryController;
import kz.kaznaru.fim.model.FileStatus;
import javafx.fxml.FXML;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.parsers.DocumentBuilderFactory;

import static org.junit.jupiter.api.Assertions.*;

class DesktopServiceContextTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void initializesExistingServicesAndDatabaseWithoutCreatingBaseline() throws Exception {
        ApplicationConfiguration configuration = configuration();

        DesktopServiceContext context = new DesktopServiceContext(configuration);
        try {
            assertEquals(configuration, context.configuration());
            assertTrue(Files.isDirectory(configuration.monitoredDirectory()));
            assertTrue(Files.isRegularFile(configuration.databaseFile()));
            assertFalse(Files.exists(configuration.baselineFile()));
            assertFalse(context.monitoringService().isRunning());
            assertNotNull(context.directoryScanner());
            assertNotNull(context.eventProcessor());

            boolean monitoredFilesTableExists =
                    context.databaseManager().withConnection(connection -> {
                        try (var statement = connection.prepareStatement(
                                "SELECT name FROM sqlite_master WHERE type = 'table' "
                                        + "AND name = 'monitored_files'");
                             var resultSet = statement.executeQuery()) {
                            return resultSet.next();
                        }
                    });
            assertTrue(monitoredFilesTableExists);
        } finally {
            context.close();
            context.close();
        }
    }

    @Test
    void loadsExistingBaselineWithoutChangingItsContents() throws Exception {
        ApplicationConfiguration configuration = configuration();
        Files.createDirectories(configuration.monitoredDirectory());
        Path monitoredFile = configuration.monitoredDirectory().resolve("sample.txt");
        Files.writeString(monitoredFile, "trusted");

        BaselineManager baselineManager = new BaselineManager();
        baselineManager.createBaseline(configuration.monitoredDirectory());
        baselineManager.saveBaselineToFile(configuration.baselineFile());
        byte[] baselineBefore = Files.readAllBytes(configuration.baselineFile());

        try (DesktopServiceContext context = new DesktopServiceContext(configuration)) {
            assertEquals(baselineManager.getBaselineEntries(),
                    context.baselineManager().getBaselineEntries());
            assertEquals(baselineManager.getBaselineEntries(),
                    context.baselineRuntimeCoordinator().snapshot().entries());
            assertArrayEquals(baselineBefore,
                    Files.readAllBytes(configuration.baselineFile()));
        }
    }

    @Test
    void restoresBackupWhenPrimaryBaselineIsMissing() throws Exception {
        ApplicationConfiguration configuration = configuration();
        Files.createDirectories(configuration.monitoredDirectory());
        Files.writeString(configuration.monitoredDirectory().resolve("sample.txt"), "trusted");
        BaselineManager manager = new BaselineManager();
        manager.createBaseline(configuration.monitoredDirectory());
        manager.saveBaselineToFile(configuration.baselineFile());
        manager.createBaseline(configuration.monitoredDirectory());
        manager.saveBaselineToFile(configuration.baselineFile());
        Path backupFile = configuration.baselineFile().resolveSibling("baseline.txt.bak");
        byte[] backupBefore = Files.readAllBytes(backupFile);
        Files.delete(configuration.baselineFile());

        try (DesktopServiceContext context = new DesktopServiceContext(configuration)) {
            assertEquals(manager.getBaselineEntries(),
                    context.baselineManager().getBaselineEntries());
            assertEquals(manager.getBaselineEntries(),
                    context.baselineRuntimeCoordinator().snapshot().entries());
            assertTrue(context.baselineManager().wasRecoveredFromBackup());
            assertArrayEquals(backupBefore,
                    Files.readAllBytes(configuration.baselineFile()));
            assertArrayEquals(backupBefore, Files.readAllBytes(backupFile));
        }
    }

    @Test
    void closesAnActiveMonitoringService() throws Exception {
        DesktopServiceContext context = new DesktopServiceContext(configuration());
        context.monitoringService().start();

        context.close();

        assertFalse(context.monitoringService().isRunning());
    }

    @Test
    void runsScansDashboardQueriesAndMonitoringLifecycleAsynchronously() throws Exception {
        ApplicationConfiguration configuration = configuration();
        Files.createDirectories(configuration.monitoredDirectory());
        Files.writeString(configuration.monitoredDirectory().resolve("sample.txt"), "new file");
        try (DesktopServiceContext context = new DesktopServiceContext(configuration)) {
            var updates = new CopyOnWriteArrayList<RootUpdatedEvent>();
            context.addRootUpdatedListener(updates::add);

            var scan = context.scanAsync();
            var report = scan.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(1, report.count(FileStatus.NEW));
            assertEquals(1, updates.size());

            DashboardSnapshot snapshot = context.queryDashboardAsync(
                            Instant.EPOCH,
                            Instant.now().plus(Duration.ofDays(1)),
                            Duration.ofHours(1),
                            10)
                    .completion()
                    .toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);
            assertEquals(1, snapshot.fileStatusCounts().count(FileStatus.NEW));
            assertEquals(1, snapshot.recentEvents().size());
            assertEquals(1, snapshot.activityBuckets().stream()
                    .mapToLong(bucket -> bucket.totalEvents())
                    .sum());

            context.startMonitoringAsync().completion()
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertTrue(context.monitoringService().isRunning());
            context.stopMonitoringAsync().completion()
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertFalse(context.monitoringService().isRunning());
        }
    }

    @Test
    void fileScannerAsyncResultsIncludePersistedStatusesHashesAndModificationTimes()
            throws Exception {
        ApplicationConfiguration configuration = configuration();
        Files.createDirectories(configuration.monitoredDirectory());
        Path safe = configuration.monitoredDirectory().resolve("safe.txt");
        Path modified = configuration.monitoredDirectory().resolve("modified.txt");
        Path deleted = configuration.monitoredDirectory().resolve("deleted.txt");
        Files.writeString(safe, "trusted");
        Files.writeString(modified, "original");
        Files.writeString(deleted, "removed");
        BaselineManager baseline = new BaselineManager();
        baseline.createBaseline(configuration.monitoredDirectory());
        baseline.saveBaselineToFile(configuration.baselineFile());
        Files.writeString(modified, "changed");
        Files.delete(deleted);
        Path created = configuration.monitoredDirectory().resolve("new.txt");
        Files.writeString(created, "new");

        try (DesktopServiceContext context = new DesktopServiceContext(configuration)) {
            var scan = context.scanFileResultsAsync().completion()
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);

            assertEquals(4, scan.report().totalFiles());
            assertEquals(1, scan.report().count(FileStatus.SAFE));
            assertEquals(1, scan.report().count(FileStatus.MODIFIED));
            assertEquals(1, scan.report().count(FileStatus.NEW));
            assertEquals(1, scan.report().count(FileStatus.DELETED));
            assertTrue(scan.report().results().stream()
                    .filter(result -> result.status() != FileStatus.DELETED)
                    .allMatch(result -> result.sha256Hash() != null
                            && result.sha256Hash().matches("[0-9a-f]{64}")));
            assertTrue(scan.lastModifiedTimes().containsKey(safe.toAbsolutePath().normalize()));
            assertFalse(scan.lastModifiedTimes().containsKey(
                    deleted.toAbsolutePath().normalize()));

            var refreshed = context.refreshFileResultsAsync().completion()
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(scan.report().results(), refreshed.report().results());
        }
    }

    @Test
    void manualScanIsRejectedWhileBaselineMaintenanceIsActive() throws Exception {
        try (DesktopServiceContext context = new DesktopServiceContext(configuration())) {
            var token = context.baselineRuntimeCoordinator()
                    .beginMaintenance(Duration.ofSeconds(1));
            try {
                var scan = context.scanAsync();
                var failure = assertThrows(
                        ExecutionException.class,
                        () -> scan.completion().toCompletableFuture()
                                .get(5, TimeUnit.SECONDS));
                assertInstanceOf(
                        BaselineRuntimeCoordinator.OperationRejectedException.class,
                        failure.getCause());
                assertEquals(0, context.baselineRuntimeCoordinator().activeOperationCount());
            } finally {
                context.baselineRuntimeCoordinator().reopenAfterRollback(token);
            }
        }
    }

    @Test
    void createsInitialBaselineThroughBackgroundTask() throws Exception {
        ApplicationConfiguration configuration = configuration();
        Files.createDirectories(configuration.monitoredDirectory());
        Files.writeString(
                configuration.monitoredDirectory().resolve("sample.txt"), "trusted");

        try (DesktopServiceContext context = new DesktopServiceContext(configuration)) {
            var creation = context.createInitialBaselineAsync()
                    .completion()
                    .toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);

            assertEquals(BaselineStatus.State.ACTIVE, creation.status().state());
            assertEquals(1, creation.status().entryCount());
            assertTrue(Files.isRegularFile(configuration.baselineFile()));
            assertFalse(Files.exists(configuration.baselineFile()
                    .resolveSibling("baseline.txt.bak")));
            assertEquals(1, context.baselineManager().getBaselineEntries().size());
        }
    }

    @Test
    void creatingBaselineWhileMonitoringPublishesSnapshotAndRestartsMonitoring()
            throws Exception {
        ApplicationConfiguration configuration = configuration();
        Files.createDirectories(configuration.monitoredDirectory());
        Path monitoredFile = configuration.monitoredDirectory().resolve("sample.txt");
        Files.writeString(monitoredFile, "trusted");

        try (DesktopServiceContext context = new DesktopServiceContext(configuration)) {
            context.startMonitoringAsync().completion()
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            awaitStatus(context, monitoredFile, FileStatus.NEW);

            var result = context.createInitialBaselineAsync().completion()
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);

            assertEquals(BaselineStatus.State.ACTIVE, result.status().state());
            assertTrue(context.monitoringService().isRunning());
            assertEquals(context.baselineManager().getBaselineEntries(),
                    context.baselineRuntimeCoordinator().snapshot().entries());
            awaitStatus(context, monitoredFile, FileStatus.SAFE);
            assertNull(context.monitoringService().lastFailure());
        }
    }

    @Test
    void allDesktopScreenFxmlFilesContainExpectedContentAndControllerBindings()
            throws Exception {
        assertScreenFxml(
                "/kz/kaznaru/fim/desktop/view/main-shell.fxml",
                MainShellController.class,
                "FIM SENTINEL",
                "fx:id=\"contentHost\"");
        assertScreenFxml(
                "/kz/kaznaru/fim/desktop/view/dashboard.fxml",
                kz.kaznaru.fim.desktop.controller.DashboardController.class,
                "Dashboard",
                "fx:id=\"totalFilesValue\"");
        assertScreenFxml(
                "/kz/kaznaru/fim/desktop/view/file-scanner.fxml",
                kz.kaznaru.fim.desktop.controller.FileScannerController.class,
                "File Scanner",
                "fx:id=\"monitoredRootValue\"");
        assertScreenFxml(
                "/kz/kaznaru/fim/desktop/view/file-monitoring.fxml",
                kz.kaznaru.fim.desktop.controller.FileMonitoringController.class,
                "File Monitoring",
                "fx:id=\"monitoringStateValue\"");
        assertScreenFxml(
                "/kz/kaznaru/fim/desktop/view/baseline-management.fxml",
                kz.kaznaru.fim.desktop.controller.BaselineManagementController.class,
                "Baseline Management",
                "fx:id=\"baselinePathValue\"");
        assertScreenFxml(
                "/kz/kaznaru/fim/desktop/view/backup-recovery.fxml",
                BackupRecoveryController.class,
                "Backup &amp; Recovery",
                "fx:id=\"backupsTable\"",
                "fx:id=\"filesTable\"");
        assertNotNull(getClass().getResource(
                "/kz/kaznaru/fim/desktop/css/fim-sentinel.css"));
    }

    private void assertScreenFxml(
            String resourcePath,
            Class<?> controllerType,
            String... expectedContent) throws Exception {
        var resource = getClass().getResource(resourcePath);
        assertNotNull(resource, resourcePath);
        String fxml = Files.readString(Path.of(resource.toURI()));
        for (String expected : expectedContent) {
            assertTrue(fxml.contains(expected), resourcePath + " missing " + expected);
        }
        assertTrue(fxml.contains("fx:controller=\"" + controllerType.getName() + "\""));
        assertControllerBindings(fxml, controllerType);
        try (var input = resource.openStream()) {
            DocumentBuilderFactory.newInstance()
                    .newDocumentBuilder()
                    .parse(input);
        }
    }

    private void assertControllerBindings(String fxml, Class<?> controllerType)
            throws Exception {
        Matcher idMatcher = Pattern.compile("fx:id=\"([^\"]+)\"").matcher(fxml);
        while (idMatcher.find()) {
            Field field = controllerType.getDeclaredField(idMatcher.group(1));
            assertTrue(field.isAnnotationPresent(FXML.class),
                    () -> "FXML field is missing @FXML: " + field.getName());
        }

        Matcher actionMatcher = Pattern.compile("onAction=\"#([^\"]+)\"").matcher(fxml);
        while (actionMatcher.find()) {
            Method method = controllerType.getDeclaredMethod(actionMatcher.group(1));
            assertTrue(method.isAnnotationPresent(FXML.class),
                    () -> "FXML handler is missing @FXML: " + method.getName());
        }
    }

    private void awaitStatus(
            DesktopServiceContext context, Path file, FileStatus expected) throws Exception {
        FileRepository repository = new FileRepository(context.databaseManager());
        String root = context.configuration().monitoredDirectory().toString();
        String filePath = file.toAbsolutePath().normalize().toString();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            var record = repository.findByPath(root, filePath);
            if (record.isPresent() && record.get().status() == expected) {
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Interrupted while awaiting file status");
            }
        }
        assertEquals(expected,
                repository.findByPath(root, filePath).orElseThrow().status());
    }

    private ApplicationConfiguration configuration() {
        return ApplicationConfiguration.forDirectory(
                temporaryDirectory, Duration.ofMillis(100), Duration.ofSeconds(5));
    }
}
