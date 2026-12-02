package kz.kaznaru.fim.desktop.navigation;

import kz.kaznaru.fim.application.ApplicationConfiguration;
import kz.kaznaru.fim.core.BaselineManager;
import kz.kaznaru.fim.model.FileScanResult;
import kz.kaznaru.fim.model.FileStatus;
import kz.kaznaru.fim.model.EventType;
import kz.kaznaru.fim.testutil.TestHmacSupport;
import kz.kaznaru.fim.desktop.bootstrap.DesktopServiceContext;
import kz.kaznaru.fim.desktop.controller.BaselineManagementController;
import kz.kaznaru.fim.desktop.controller.BackupRecoveryController;
import kz.kaznaru.fim.desktop.controller.DashboardController;
import kz.kaznaru.fim.desktop.controller.EventHistoryController;
import kz.kaznaru.fim.desktop.controller.FileMonitoringController;
import kz.kaznaru.fim.desktop.controller.FileScannerController;
import kz.kaznaru.fim.desktop.controller.MainShellController;
import kz.kaznaru.fim.desktop.controller.SettingsController;
import kz.kaznaru.fim.database.FileEventRecord;
import javafx.application.Platform;
import javafx.fxml.FXMLLoader;
import javafx.scene.Parent;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import javafx.scene.layout.StackPane;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.extension.ExtendWith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.nio.file.attribute.FileTime;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(JavaFxPlatformExtension.class)
class DesktopScreenNavigationTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void loadsDashboardAndSwitchesContentBetweenAllEnabledDestinations()
            throws Exception {
        ApplicationConfiguration configuration = ApplicationConfiguration.forDirectory(
                temporaryDirectory.resolve("application"),
                Duration.ofMillis(100), Duration.ofSeconds(5));
        Files.createDirectories(configuration.monitoredDirectory());
        Files.writeString(configuration.monitoredDirectory().resolve("sample.txt"), "scanned");
        try (DesktopServiceContext context = newContext(configuration)) {
            context.scanAsync().completion().toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);
            CountDownLatch dashboardDataLoaded = new CountDownLatch(1);
            ShellHandles handles = runOnFxThread(() -> {
                FXMLLoader shellLoader = new FXMLLoader(getClass().getResource(
                        "/kz/kaznaru/fim/desktop/view/main-shell.fxml"));
                shellLoader.setControllerFactory(type -> {
                    if (type == MainShellController.class) {
                        return new MainShellController(context);
                    }
                    throw new IllegalArgumentException("Unexpected shell controller " + type);
                });
                shellLoader.load();
                MainShellController shellController = shellLoader.getController();
                StackPane contentHost =
                        (StackPane) shellLoader.getNamespace().get("contentHost");

                assertEquals(NavigationDestination.DASHBOARD,
                        shellController.activeDestination());
                assertEquals(NavigationDestination.DASHBOARD,
                        shellController.navigationState().activeDestination());
                DashboardController dashboardController = assertInstanceOf(
                        DashboardController.class, shellController.activeScreenController());
                assertEquals(1, contentHost.getChildren().size());
                Parent dashboardRoot = (Parent) contentHost.getChildren().get(0);
                javafx.scene.control.Label totalFilesLabel =
                        (javafx.scene.control.Label)
                                controllerField(dashboardController, "totalFilesValue");
                totalFilesLabel.textProperty().addListener((observable, oldValue, newValue) -> {
                    if ("1".equals(newValue)) {
                        dashboardDataLoaded.countDown();
                    }
                });
                if ("1".equals(totalFilesLabel.getText())) {
                    dashboardDataLoaded.countDown();
                }
                assertNotNull(controllerField(dashboardController, "recentEventsTable"));
                return new ShellHandles(shellLoader, shellController, contentHost);
            });

            assertTrue(dashboardDataLoaded.await(5, TimeUnit.SECONDS),
                    "Dashboard did not render the persisted scan result");
            runOnFxThread(() -> {
                FXMLLoader shellLoader = handles.loader();
                MainShellController shellController = handles.controller();
                StackPane contentHost = handles.contentHost();
                Object databaseManager = context.databaseManager();
                DashboardController dashboardController = assertInstanceOf(
                        DashboardController.class, shellController.activeScreenController());
                assertEquals("1", ((javafx.scene.control.Label)
                        controllerField(dashboardController, "totalFilesValue")).getText());
                assertEquals("1", ((javafx.scene.control.Label)
                        controllerField(dashboardController, "newFilesValue")).getText());
                Parent dashboardRoot = (Parent) contentHost.getChildren().get(0);

                Button scannerButton =
                        (Button) shellLoader.getNamespace().get("scannerButton");
                scannerButton.fire();
                assertEquals(NavigationDestination.FILE_SCANNER,
                        shellController.activeDestination());
                assertEquals(NavigationDestination.FILE_SCANNER,
                        shellController.navigationState().activeDestination());
                FileScannerController scannerController = assertInstanceOf(
                        FileScannerController.class, shellController.activeScreenController());
                assertEquals(1, contentHost.getChildren().size());
                Parent scannerRoot = (Parent) contentHost.getChildren().get(0);
                assertNotSame(dashboardRoot, scannerRoot);
                assertEquals(
                        configuration.monitoredDirectory().toAbsolutePath().normalize().toString(),
                        ((javafx.scene.control.Label)
                                controllerField(scannerController, "monitoredRootValue")).getText());

                Button monitoringButton =
                        (Button) shellLoader.getNamespace().get("monitoringButton");
                assertFalse(monitoringButton.isDisabled());
                monitoringButton.fire();
                assertEquals(NavigationDestination.FILE_MONITORING,
                        shellController.activeDestination());
                assertInstanceOf(FileMonitoringController.class,
                        shellController.activeScreenController());
                Parent monitoringRoot = (Parent) contentHost.getChildren().get(0);
                assertNotSame(scannerRoot, monitoringRoot);

                Button historyButton =
                        (Button) shellLoader.getNamespace().get("historyButton");
                historyButton.fire();
                assertEquals(NavigationDestination.EVENT_HISTORY,
                        shellController.activeDestination());
                assertEquals(NavigationDestination.EVENT_HISTORY,
                        shellController.navigationState().activeDestination());
                EventHistoryController historyController = assertInstanceOf(
                        EventHistoryController.class, shellController.activeScreenController());
                Parent historyRoot = (Parent) contentHost.getChildren().get(0);
                assertNotSame(monitoringRoot, historyRoot);
                assertNotNull(controllerField(historyController, "eventsTable"));

                Button baselineButton =
                        (Button) shellLoader.getNamespace().get("baselineButton");
                baselineButton.fire();
                assertEquals(NavigationDestination.BASELINE_MANAGEMENT,
                        shellController.activeDestination());
                assertEquals(NavigationDestination.BASELINE_MANAGEMENT,
                        shellController.navigationState().activeDestination());
                BaselineManagementController baselineController = assertInstanceOf(
                        BaselineManagementController.class,
                        shellController.activeScreenController());
                assertEquals(1, contentHost.getChildren().size());
                Parent baselineRoot = (Parent) contentHost.getChildren().get(0);
                assertNotSame(historyRoot, baselineRoot);
                assertNotNull(baselineController);

                Button backupRecoveryButton = (Button) shellLoader.getNamespace()
                        .get("backupRecoveryButton");
                assertFalse(backupRecoveryButton.isDisabled());
                backupRecoveryButton.fire();
                assertEquals(NavigationDestination.BACKUP_RECOVERY,
                        shellController.activeDestination());
                assertEquals(NavigationDestination.BACKUP_RECOVERY,
                        shellController.navigationState().activeDestination());
                BackupRecoveryController backupRecoveryController = assertInstanceOf(
                        BackupRecoveryController.class,
                        shellController.activeScreenController());
                Parent backupRecoveryRoot = (Parent) contentHost.getChildren().get(0);
                assertNotSame(baselineRoot, backupRecoveryRoot);
                assertNotNull(controllerField(backupRecoveryController, "backupsTable"));
                assertTrue(((Button) controllerField(
                        backupRecoveryController, "createBackupButton")).isDisabled());
                assertTrue(((Label) controllerField(
                        backupRecoveryController, "baselineNoticeLabel")).isVisible());

                Button settingsButton =
                        (Button) shellLoader.getNamespace().get("settingsButton");
                assertFalse(settingsButton.isDisabled());
                settingsButton.fire();
                assertEquals(NavigationDestination.SETTINGS,
                        shellController.activeDestination());
                SettingsController settingsController = assertInstanceOf(
                        SettingsController.class, shellController.activeScreenController());
                assertNotNull(settingsController);
                Parent settingsRoot = (Parent) contentHost.getChildren().get(0);
                assertNotSame(backupRecoveryRoot, settingsRoot);
                assertEquals(configuration.monitoredDirectory().toString(),
                        ((Label) controllerField(settingsController,
                                "monitoredDirectoryValue")).getText());

                ((Button) shellLoader.getNamespace().get("dashboardButton")).fire();
                assertEquals(NavigationDestination.DASHBOARD,
                        shellController.activeDestination());
                assertEquals(NavigationDestination.DASHBOARD,
                        shellController.navigationState().activeDestination());
                assertInstanceOf(DashboardController.class,
                        shellController.activeScreenController());
                assertEquals(1, contentHost.getChildren().size());
                assertNotSame(settingsRoot, contentHost.getChildren().get(0));
                assertSame(databaseManager, context.databaseManager());
                ((ScrollPane) contentHost.getChildren().get(0)).setVvalue(1.0);
                return null;
            });
            runOnFxThread(() -> {
                ScrollPane dashboardScrollPane =
                        (ScrollPane) handles.contentHost().getChildren().get(0);
                assertEquals(dashboardScrollPane.getVmin(), dashboardScrollPane.getVvalue(),
                        "A newly navigated Dashboard must open at the top");
                handles.controller().dispose();
                return null;
            });
        }
    }

    @Test
    void baselineScreenRendersNotCreatedAndRefreshesOnTheFxThread() throws Exception {
        ApplicationConfiguration configuration = configuration();
        try (DesktopServiceContext context = newContext(configuration)) {
            BaselineScreenHandles handles = loadBaselineScreen(context);
            try {
                awaitText(handles.statusBadge(), "NOT_CREATED");
                runOnFxThread(() -> {
                    assertTrue(handles.statusBadge().getStyleClass()
                            .contains("baseline-status-not-created"));
                    assertEquals("Not present", handles.backupStatusValue().getText());
                    assertEquals(configuration.baselineFile().resolveSibling(
                                    "baseline.txt.bak").toAbsolutePath().normalize().toString(),
                            handles.backupPathValue().getText());
                    assertEquals("0", handles.protectedFilesValue().getText());
                    assertFalse(handles.createBaselineButton().isDisabled());
                    assertFalse(handles.updateBaselineButton().isVisible());
                    assertEquals("Create Initial Baseline",
                            handles.createBaselineButton().getText());
                    assertFalse(handles.baselineExistsInfo().isVisible());
                    assertFalse(handles.baselineExistsInfo().isManaged());
                    assertTrue(handles.createBaselineButton().getTooltip().getText()
                            .contains("protected from overwrite"));
                    assertEquals(
                            configuration.baselineFile().toAbsolutePath().normalize().toString(),
                            handles.baselinePathValue().getText());
                    assertEquals(configuration.monitoredDirectory()
                                    .toAbsolutePath().normalize().toString(),
                            handles.monitoredDirectoryValue().getText());
                    return null;
                });

                AtomicBoolean fxThreadOnly = new AtomicBoolean(true);
                CountDownLatch refreshFinished = new CountDownLatch(1);
                AtomicBoolean loadingObserved = new AtomicBoolean();
                runOnFxThread(() -> {
                    handles.statusBadge().textProperty().addListener((observable, oldValue, value) ->
                            fxThreadOnly.compareAndSet(
                                    true, Platform.isFxApplicationThread()));
                    handles.loadingIndicator().visibleProperty().addListener(
                            (observable, oldValue, visible) -> {
                                fxThreadOnly.compareAndSet(
                                        true, Platform.isFxApplicationThread());
                                if (visible) {
                                    loadingObserved.set(true);
                                } else if (loadingObserved.get()) {
                                    refreshFinished.countDown();
                                }
                            });
                    handles.refreshButton().fire();
                    return null;
                });

                assertTrue(refreshFinished.await(5, TimeUnit.SECONDS),
                        "Refresh did not complete");
                runOnFxThread(() -> {
                    assertTrue(fxThreadOnly.get(),
                            "Baseline UI changed outside the FX thread");
                    assertEquals("NOT_CREATED", handles.statusBadge().getText());
                    return null;
                });
                assertFalse(Files.exists(configuration.baselineFile()));
                assertFalse(Files.exists(configuration.baselineFile()
                        .resolveSibling("baseline.txt.bak")));
            } finally {
                dispose(handles);
            }
        }
    }

    @Test
    void fileMonitoringScreenControlsExistingServiceAndShowsPersistedChanges()
            throws Exception {
        ApplicationConfiguration configuration = configuration();
        try (DesktopServiceContext context = newContext(configuration)) {
            FileMonitoringScreenHandles handles = loadFileMonitoringScreen(context);
            try {
                awaitText(handles.statusValue(), "STOPPED");
                runOnFxThread(() -> {
                    assertEquals(configuration.monitoredDirectory().toAbsolutePath()
                                    .normalize().toString(),
                            handles.rootValue().getText());
                    assertEquals("0", handles.processedFilesValue().getText());
                    assertTrue(handles.emptyStateLabel().isVisible());
                    assertFalse(handles.startButton().isDisabled());
                    assertTrue(handles.stopButton().isDisabled());
                    return null;
                });

                Files.delete(configuration.monitoredDirectory());
                runOnFxThread(() -> {
                    handles.startButton().fire();
                    return null;
                });
                awaitText(handles.statusValue(), "ERROR");
                awaitVisible(handles.errorLabel());
                runOnFxThread(() -> {
                    assertTrue(handles.errorLabel().getText()
                            .contains("Monitored root is not a directory"));
                    return null;
                });

                Files.createDirectories(configuration.monitoredDirectory());
                runOnFxThread(() -> {
                    handles.startButton().fire();
                    return null;
                });
                awaitText(handles.statusValue(), "RUNNING");
                assertTrue(context.monitoringService().isRunning(),
                        "The screen must control the shared MonitoringService");

                Path createdFile = configuration.monitoredDirectory().resolve("observed.txt");
                Files.writeString(createdFile, "observed");
                awaitCondition(() -> runOnFxThread(() ->
                                handles.eventsTable().getItems().stream().anyMatch(event ->
                                        event.filePath().equals(createdFile.toAbsolutePath()
                                                        .normalize().toString())
                                                && event.eventType() == EventType.NEW)),
                        Duration.ofSeconds(5),
                        "New monitoring event was not rendered from SQLite");
                runOnFxThread(() -> {
                    assertEquals("1", handles.processedFilesValue().getText());
                    assertTrue(handles.lastChangeValue().getText().contains("observed.txt"));
                    assertTrue(handles.eventsTable().getItems().stream()
                            .allMatch(event -> !event.occurredAtUtc().isBlank()));
                    return null;
                });

                CountDownLatch refreshCompleted = new CountDownLatch(1);
                AtomicBoolean refreshStarted = new AtomicBoolean();
                runOnFxThread(() -> {
                    handles.progress().visibleProperty().addListener(
                            (observable, oldValue, visible) -> {
                                if (visible) {
                                    refreshStarted.set(true);
                                } else if (refreshStarted.get()) {
                                    refreshCompleted.countDown();
                                }
                            });
                    handles.refreshButton().fire();
                    return null;
                });
                assertTrue(refreshCompleted.await(5, TimeUnit.SECONDS),
                        "Manual monitoring refresh did not complete");

                runOnFxThread(() -> {
                    handles.stopButton().fire();
                    return null;
                });
                awaitText(handles.statusValue(), "STOPPED");
                assertFalse(context.monitoringService().isRunning());
            } finally {
                runOnFxThread(() -> {
                    handles.controller().dispose();
                    return null;
                });
            }
        }
    }

    @Test
    void baselineScreenRendersActiveStatusAndBackupAvailability() throws Exception {
        ApplicationConfiguration configuration = configuration();
        createMonitoredFile(configuration);
        BaselineManager manager = new BaselineManager();
        manager.createBaseline(configuration.monitoredDirectory());
        manager.saveBaselineToFile(configuration.baselineFile());
        TestHmacSupport.signBaseline(temporaryDirectory, configuration.baselineFile());
        try (DesktopServiceContext context = newContext(configuration)) {
            BaselineScreenHandles handles = loadBaselineScreen(context);
            try {
                awaitText(handles.statusBadge(), "ACTIVE");
                runOnFxThread(() -> {
                    assertTrue(handles.statusBadge().getStyleClass()
                            .contains("baseline-status-active"));
                    assertEquals("Not present", handles.backupStatusValue().getText());
                    assertEquals("1", handles.protectedFilesValue().getText());
                    assertTrue(handles.createBaselineButton().isDisabled());
                    assertTrue(handles.updateBaselineButton().isVisible());
                    assertFalse(handles.updateBaselineButton().isDisabled());
                    assertTrue(handles.updateBaselineButton().getTooltip().getText()
                            .contains("review"));
                    assertEquals("Create Initial Baseline",
                            handles.createBaselineButton().getText());
                    assertTrue(handles.baselineExistsInfo().isVisible());
                    assertTrue(handles.baselineExistsInfo().isManaged());
                    assertEquals(
                            "Baseline already exists. Existing baseline is protected from overwrite.",
                            handles.baselineExistsInfo().getText());
                    assertTrue(handles.createBaselineButton().getTooltip().getText()
                            .contains("protected from overwrite"));
                    assertEquals(configuration.baselineFile().resolveSibling(
                                    "baseline.txt.bak").toAbsolutePath().normalize().toString(),
                            handles.backupPathValue().getText());
                    return null;
                });
                assertTrue(handles.updatesOnFxThread().get(),
                        "Baseline status was rendered outside the FX thread");
                assertTrue(Files.isRegularFile(configuration.baselineFile()));
                assertFalse(Files.exists(configuration.baselineFile()
                        .resolveSibling("baseline.txt.bak")));
            } finally {
                dispose(handles);
            }
        }
    }

    @Test
    void baselineScreenOffersExplicitMigrationForUnsignedLegacyBaseline() throws Exception {
        ApplicationConfiguration configuration = configuration();
        createMonitoredFile(configuration);
        BaselineManager manager = new BaselineManager();
        manager.createBaseline(configuration.monitoredDirectory());
        manager.saveBaselineToFile(configuration.baselineFile());

        try (DesktopServiceContext context = newContext(configuration)) {
            BaselineScreenHandles handles = loadBaselineScreen(context);
            try {
                awaitText(handles.statusBadge(), "LEGACY_UNVERIFIED");
                runOnFxThread(() -> {
                    assertTrue(handles.migrateBaselineButton().isVisible());
                    assertFalse(handles.migrateBaselineButton().isDisabled());
                    assertTrue(handles.createBaselineButton().isDisabled());
                    assertTrue(handles.integrityInfo().isVisible());
                    assertTrue(handles.integrityInfo().getText().contains("blocked"));
                    return null;
                });
            } finally {
                dispose(handles);
            }
        }
    }

    @Test
    void baselineScreenRendersRecoveredStatusWithoutChangingBaselineFilesOnRefresh()
            throws Exception {
        ApplicationConfiguration configuration = configuration();
        createBaselineWithBackup(configuration);
        Files.writeString(configuration.baselineFile(), "invalid baseline data");

        try (DesktopServiceContext context = newContext(configuration)) {
            Path baselineFile = configuration.baselineFile();
            Path backupFile = baselineFile.resolveSibling("baseline.txt.bak");
            byte[] baselineBytes = Files.readAllBytes(baselineFile);
            byte[] backupBytes = Files.readAllBytes(backupFile);
            FileTime baselineModified = Files.getLastModifiedTime(baselineFile);
            FileTime backupModified = Files.getLastModifiedTime(backupFile);

            BaselineScreenHandles handles = loadBaselineScreen(context);
            try {
                awaitText(handles.statusBadge(), "INTEGRITY_ERROR");
                runOnFxThread(() -> {
                    assertTrue(handles.statusBadge().getStyleClass()
                            .contains("baseline-status-integrity-error"));
                    assertFalse(handles.recoveryInfo().isVisible());
                    assertEquals("Present", handles.backupStatusValue().getText());
                    assertEquals("0", handles.protectedFilesValue().getText());
                    return null;
                });
                assertTrue(handles.updatesOnFxThread().get(),
                        "Recovered status was rendered outside the FX thread");

                refreshAndAwait(handles);

                runOnFxThread(() -> {
                    assertEquals("INTEGRITY_ERROR", handles.statusBadge().getText());
                    return null;
                });
                assertArrayEquals(baselineBytes, Files.readAllBytes(baselineFile));
                assertArrayEquals(backupBytes, Files.readAllBytes(backupFile));
                assertEquals(baselineModified, Files.getLastModifiedTime(baselineFile));
                assertEquals(backupModified, Files.getLastModifiedTime(backupFile));
            } finally {
                dispose(handles);
            }
        }
    }

    @Test
    void baselineScreenShowsQueryErrorsAndCanBeRefreshed() throws Exception {
        DesktopServiceContext context = newContext(configuration());
        BaselineScreenHandles handles = loadBaselineScreen(context);
        try {
            awaitText(handles.statusBadge(), "NOT_CREATED");
            context.close();

            runOnFxThread(() -> {
                handles.refreshButton().fire();
                return null;
            });

            awaitVisible(handles.errorLabel());
            runOnFxThread(() -> {
                assertTrue(handles.errorLabel().getText()
                        .startsWith("Could not retrieve baseline status:"));
                assertEquals("NOT_CREATED", handles.statusBadge().getText());
                return null;
            });
        } finally {
            dispose(handles);
            context.close();
        }
    }

    @Test
    void fileScannerRunsAsyncRefreshesSavedResultsAndFiltersRows() throws Exception {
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
        TestHmacSupport.signBaseline(temporaryDirectory, configuration.baselineFile());
        Files.writeString(modified, "changed");
        Files.delete(deleted);
        Files.writeString(configuration.monitoredDirectory().resolve("new.txt"), "new");

        try (DesktopServiceContext context = newContext(configuration)) {
            FileScannerScreenHandles handles = loadFileScannerScreen(context);
            AtomicBoolean progressShown = new AtomicBoolean();
            try {
                awaitText(handles.statusLabel(), "Saved results refreshed.");
                runOnFxThread(() -> {
                    handles.progress().visibleProperty().addListener(
                            (observable, oldValue, visible) -> {
                                if (visible) {
                                    progressShown.set(true);
                                }
                            });
                    handles.scanNowButton().fire();
                    assertEquals("Scanning monitored directory...",
                            handles.statusLabel().getText());
                    return null;
                });
                awaitText(handles.statusLabel(), "Scan complete.");

                runOnFxThread(() -> {
                    assertTrue(progressShown.get(), "Scan progress was never shown");
                    assertFalse(handles.progress().isVisible());
                    assertEquals(4, handles.resultsTable().getItems().size());
                    assertEquals(1, countStatus(handles.resultsTable(), FileStatus.SAFE));
                    assertEquals(1, countStatus(handles.resultsTable(), FileStatus.MODIFIED));
                    assertEquals(1, countStatus(handles.resultsTable(), FileStatus.NEW));
                    assertEquals(1, countStatus(handles.resultsTable(), FileStatus.DELETED));
                    assertEquals(6, handles.statusFilter().getItems().size());

                    handles.searchField().setText("monitored");
                    assertEquals(4, handles.resultsTable().getItems().size());
                    handles.searchField().setText("modified.txt");
                    assertEquals(1, handles.resultsTable().getItems().size());
                    assertEquals(FileStatus.MODIFIED,
                            handles.resultsTable().getItems().get(0).status());
                    handles.searchField().clear();
                    handles.statusFilter().setValue(FileStatus.SAFE.name());
                    assertEquals(1, handles.resultsTable().getItems().size());
                    assertEquals(FileStatus.SAFE,
                            handles.resultsTable().getItems().get(0).status());
                    handles.statusFilter().setValue("All statuses");
                    return null;
                });

                runOnFxThread(() -> {
                    handles.refreshResultsButton().fire();
                    assertEquals("Loading saved scan results...",
                            handles.statusLabel().getText());
                    return null;
                });
                awaitText(handles.statusLabel(), "Saved results refreshed.");
                runOnFxThread(() -> {
                    assertEquals(4, handles.resultsTable().getItems().size());
                    return null;
                });
            } finally {
                runOnFxThread(() -> {
                    handles.controller().dispose();
                    return null;
                });
            }
        }
    }

    @Test
    void fileScannerDisplaysMissingDirectoryErrors() throws Exception {
        ApplicationConfiguration configuration = configuration();
        try (DesktopServiceContext context = newContext(configuration)) {
            FileScannerScreenHandles handles = loadFileScannerScreen(context);
            try {
                awaitText(handles.statusLabel(), "Saved results refreshed.");
                Files.delete(configuration.monitoredDirectory());
                runOnFxThread(() -> {
                    handles.scanNowButton().fire();
                    return null;
                });
                awaitVisible(handles.errorLabel());
                runOnFxThread(() -> {
                    assertTrue(handles.errorLabel().getText().startsWith("Scan failed:"));
                    assertTrue(handles.errorLabel().getText()
                            .contains("Monitored folder does not exist"));
                    return null;
                });
            } finally {
                runOnFxThread(() -> {
                    handles.controller().dispose();
                    return null;
                });
            }
        }
    }

    @SuppressWarnings("unchecked")
    private FileScannerScreenHandles loadFileScannerScreen(DesktopServiceContext context)
            throws Exception {
        return runOnFxThread(() -> {
            FXMLLoader loader = new FXMLLoader(getClass().getResource(
                    "/kz/kaznaru/fim/desktop/view/file-scanner.fxml"));
            loader.setControllerFactory(type -> {
                if (type == FileScannerController.class) {
                    return new FileScannerController(context);
                }
                throw new IllegalArgumentException("Unexpected controller " + type);
            });
            loader.load();
            FileScannerController controller = loader.getController();
            TableView<FileScanResult> table =
                    (TableView<FileScanResult>) controllerField(controller, "resultsTable");
            return new FileScannerScreenHandles(
                    controller,
                    (Button) controllerField(controller, "scanNowButton"),
                    (Button) controllerField(controller, "refreshResultsButton"),
                    (TextField) controllerField(controller, "searchField"),
                    (ComboBox<String>) controllerField(controller, "statusFilter"),
                    table,
                    (Label) controllerField(controller, "scanStatusLabel"),
                    (Label) controllerField(controller, "scanErrorLabel"),
                    (ProgressIndicator) controllerField(controller, "scanProgress"));
        });
    }

    @SuppressWarnings("unchecked")
    private FileMonitoringScreenHandles loadFileMonitoringScreen(
            DesktopServiceContext context) throws Exception {
        return runOnFxThread(() -> {
            FXMLLoader loader = new FXMLLoader(getClass().getResource(
                    "/kz/kaznaru/fim/desktop/view/file-monitoring.fxml"));
            loader.setControllerFactory(type -> {
                if (type == FileMonitoringController.class) {
                    return new FileMonitoringController(context, () -> { });
                }
                throw new IllegalArgumentException("Unexpected controller " + type);
            });
            loader.load();
            FileMonitoringController controller = loader.getController();
            return new FileMonitoringScreenHandles(
                    controller,
                    (Label) controllerField(controller, "monitoringStateValue"),
                    (Label) controllerField(controller, "monitoredRootValue"),
                    (Label) controllerField(controller, "processedFilesValue"),
                    (Label) controllerField(controller, "lastChangeValue"),
                    (Label) controllerField(controller, "errorLabel"),
                    (Label) controllerField(controller, "emptyStateLabel"),
                    (Button) controllerField(controller, "startMonitoringButton"),
                    (Button) controllerField(controller, "stopMonitoringButton"),
                    (Button) controllerField(controller, "refreshButton"),
                    (ProgressIndicator) controllerField(controller, "monitoringProgress"),
                    (TableView<FileEventRecord>) controllerField(controller, "eventsTable"));
        });
    }

    private static long countStatus(TableView<FileScanResult> table, FileStatus status) {
        return table.getItems().stream()
                .filter(result -> result.status() == status)
                .count();
    }

    private BaselineScreenHandles loadBaselineScreen(DesktopServiceContext context)
            throws Exception {
        return runOnFxThread(() -> {
            FXMLLoader loader = new FXMLLoader(getClass().getResource(
                    "/kz/kaznaru/fim/desktop/view/baseline-management.fxml"));
            loader.setControllerFactory(type -> {
                if (type == BaselineManagementController.class) {
                    return new BaselineManagementController(context);
                }
                throw new IllegalArgumentException("Unexpected controller " + type);
            });
            Parent root = loader.load();
            BaselineManagementController controller = loader.getController();
            AtomicBoolean updatesOnFxThread = new AtomicBoolean(true);
            Label statusBadge = (Label) controllerField(controller, "statusBadge");
            Label baselinePathValue = (Label) controllerField(controller, "baselinePathValue");
            Label backupStatusValue = (Label) controllerField(controller, "backupStatusValue");
            Label backupPathValue = (Label) controllerField(controller, "backupPathValue");
            Label protectedFilesValue =
                    (Label) controllerField(controller, "protectedFilesValue");
            Label monitoredDirectoryValue =
                    (Label) controllerField(controller, "monitoredDirectoryValue");
            Label recoveryInfo = (Label) controllerField(controller, "recoveryInfo");
            Label errorLabel = (Label) controllerField(controller, "errorLabel");
            Label baselineExistsInfo =
                    (Label) controllerField(controller, "baselineExistsInfo");
            Label integrityInfo = (Label) controllerField(controller, "integrityInfo");
            Button migrateBaselineButton =
                    (Button) controllerField(controller, "migrateBaselineButton");
            Button updateBaselineButton =
                    (Button) controllerField(controller, "updateBaselineButton");
            for (Label label : new Label[] {
                    statusBadge,
                    baselinePathValue,
                    backupStatusValue,
                    backupPathValue,
                    protectedFilesValue,
                    monitoredDirectoryValue,
                    recoveryInfo,
                    errorLabel,
                    baselineExistsInfo,
                    integrityInfo}) {
                watchFxThreadUpdates(label, updatesOnFxThread);
            }
            ProgressIndicator loadingIndicator =
                    (ProgressIndicator) controllerField(controller, "loadingIndicator");
            loadingIndicator.visibleProperty().addListener(
                    (observable, oldValue, visible) -> updatesOnFxThread.compareAndSet(
                            true, Platform.isFxApplicationThread()));
            return new BaselineScreenHandles(
                    controller,
                    statusBadge,
                    baselinePathValue,
                    backupStatusValue,
                    backupPathValue,
                    protectedFilesValue,
                    monitoredDirectoryValue,
                    recoveryInfo,
                    errorLabel,
                    baselineExistsInfo,
                    integrityInfo,
                    loadingIndicator,
                    (Button) controllerField(controller, "refreshButton"),
                    (Button) controllerField(controller, "createBaselineButton"),
                    migrateBaselineButton,
                    updateBaselineButton,
                    updatesOnFxThread);
        });
    }

    private static void watchFxThreadUpdates(Label label, AtomicBoolean updatesOnFxThread) {
        label.textProperty().addListener((observable, oldValue, newValue) ->
                updatesOnFxThread.compareAndSet(
                        true, Platform.isFxApplicationThread()));
        label.visibleProperty().addListener((observable, oldValue, visible) ->
                updatesOnFxThread.compareAndSet(
                        true, Platform.isFxApplicationThread()));
    }

    private static void awaitText(Label label, String expected) throws Exception {
        CountDownLatch changed = new CountDownLatch(1);
        runOnFxThread(() -> {
            if (expected.equals(label.getText())) {
                changed.countDown();
            } else {
                label.textProperty().addListener((observable, oldValue, value) -> {
                    if (expected.equals(value)) {
                        changed.countDown();
                    }
                });
            }
            return null;
        });
        boolean updated = changed.await(5, TimeUnit.SECONDS);
        String actual = runOnFxThread(label::getText);
        assertTrue(updated, "Expected label text: " + expected + ", got: " + actual);
        runOnFxThread(() -> null);
    }

    private static void awaitVisible(Label label) throws Exception {
        CountDownLatch visible = new CountDownLatch(1);
        runOnFxThread(() -> {
            if (label.isVisible()) {
                visible.countDown();
            } else {
                label.visibleProperty().addListener((observable, oldValue, newValue) -> {
                    if (newValue) {
                        visible.countDown();
                    }
                });
            }
            return null;
        });
        assertTrue(visible.await(5, TimeUnit.SECONDS), "Expected error state to be visible");
        runOnFxThread(() -> null);
    }

    private static void awaitCondition(
            Callable<Boolean> condition, Duration timeout, String failureMessage)
            throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.call()) {
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Interrupted while awaiting screen update");
            }
        }
        assertTrue(condition.call(), failureMessage);
    }

    private static void refreshAndAwait(BaselineScreenHandles handles) throws Exception {
        CountDownLatch completed = new CountDownLatch(1);
        AtomicBoolean loadingObserved = new AtomicBoolean();
        runOnFxThread(() -> {
            handles.loadingIndicator().visibleProperty().addListener(
                    (observable, oldValue, visible) -> {
                        if (visible) {
                            loadingObserved.set(true);
                        } else if (loadingObserved.get()) {
                            completed.countDown();
                        }
                    });
            handles.refreshButton().fire();
            return null;
        });
        assertTrue(completed.await(5, TimeUnit.SECONDS), "Refresh did not complete");
        runOnFxThread(() -> null);
    }

    private static void dispose(BaselineScreenHandles handles) throws Exception {
        runOnFxThread(() -> {
            handles.controller().dispose();
            return null;
        });
    }

    private ApplicationConfiguration configuration() {
        return ApplicationConfiguration.forDirectory(
                temporaryDirectory.resolve("application"),
                Duration.ofMillis(100), Duration.ofSeconds(5));
    }

    private DesktopServiceContext newContext(ApplicationConfiguration configuration)
            throws Exception {
        return new DesktopServiceContext(
                configuration, TestHmacSupport.keyStore(temporaryDirectory));
    }

    private void createMonitoredFile(ApplicationConfiguration configuration)
            throws Exception {
        Files.createDirectories(configuration.monitoredDirectory());
        Files.writeString(configuration.monitoredDirectory().resolve("sample.txt"), "trusted");
    }

    private void createBaselineWithBackup(ApplicationConfiguration configuration)
            throws Exception {
        createMonitoredFile(configuration);
        BaselineManager manager = new BaselineManager();
        manager.createBaseline(configuration.monitoredDirectory());
        manager.saveBaselineToFile(configuration.baselineFile());
        TestHmacSupport.signBaseline(temporaryDirectory, configuration.baselineFile());
        Files.writeString(configuration.monitoredDirectory().resolve("sample.txt"), "updated");
        manager.createBaseline(configuration.monitoredDirectory());
        manager.saveBaselineToFile(configuration.baselineFile());
    }

    private record BaselineScreenHandles(
            BaselineManagementController controller,
            Label statusBadge,
            Label baselinePathValue,
            Label backupStatusValue,
            Label backupPathValue,
            Label protectedFilesValue,
            Label monitoredDirectoryValue,
            Label recoveryInfo,
            Label errorLabel,
            Label baselineExistsInfo,
            Label integrityInfo,
            ProgressIndicator loadingIndicator,
            Button refreshButton,
            Button createBaselineButton,
            Button migrateBaselineButton,
            Button updateBaselineButton,
            AtomicBoolean updatesOnFxThread) {
    }

    private record FileScannerScreenHandles(
            FileScannerController controller,
            Button scanNowButton,
            Button refreshResultsButton,
            TextField searchField,
            ComboBox<String> statusFilter,
            TableView<FileScanResult> resultsTable,
            Label statusLabel,
            Label errorLabel,
            ProgressIndicator progress) {
    }

    private record FileMonitoringScreenHandles(
            FileMonitoringController controller,
            Label statusValue,
            Label rootValue,
            Label processedFilesValue,
            Label lastChangeValue,
            Label errorLabel,
            Label emptyStateLabel,
            Button startButton,
            Button stopButton,
            Button refreshButton,
            ProgressIndicator progress,
            TableView<FileEventRecord> eventsTable) {
    }

    private record ShellHandles(
            FXMLLoader loader,
            MainShellController controller,
            StackPane contentHost) {
    }

    private static <T> T runOnFxThread(Callable<T> operation) throws Exception {
        FutureTask<T> task = new FutureTask<>(operation);
        Platform.runLater(task);
        return task.get(15, TimeUnit.SECONDS);
    }

    private static Object controllerField(Object controller, String name) throws Exception {
        var field = controller.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(controller);
    }
}
