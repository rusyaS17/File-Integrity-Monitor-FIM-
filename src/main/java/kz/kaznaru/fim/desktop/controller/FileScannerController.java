package kz.kaznaru.fim.desktop.controller;

import kz.kaznaru.fim.application.BackgroundTaskService;
import kz.kaznaru.fim.application.FileScannerSnapshot;
import kz.kaznaru.fim.desktop.bootstrap.DesktopServiceContext;
import kz.kaznaru.fim.desktop.navigation.DisposableScreenController;
import kz.kaznaru.fim.model.FileScanResult;
import kz.kaznaru.fim.model.FileStatus;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.collections.transformation.FilteredList;
import javafx.fxml.FXML;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.TableCell;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import javafx.scene.control.Tooltip;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/** Provides asynchronous scanning and filtering for the File Scanner screen. */
public final class FileScannerController implements DisposableScreenController {

    private static final String ALL_STATUSES = "All statuses";
    private static final DateTimeFormatter FILE_TIME_FORMAT =
            DateTimeFormatter.ofPattern("MMM d, yyyy HH:mm:ss", Locale.ENGLISH)
                    .withZone(ZoneId.systemDefault());

    private final DesktopServiceContext serviceContext;

    @FXML
    private Label monitoredRootValue;
    @FXML
    private Button scanNowButton;
    @FXML
    private Button refreshResultsButton;
    @FXML
    private TextField searchField;
    @FXML
    private ComboBox<String> statusFilter;
    @FXML
    private ProgressIndicator scanProgress;
    @FXML
    private Label scanStatusLabel;
    @FXML
    private Label scanErrorLabel;
    @FXML
    private Label resultsCountLabel;
    @FXML
    private Label emptyResultsLabel;
    @FXML
    private TableView<FileScanResult> resultsTable;
    @FXML
    private TableColumn<FileScanResult, String> fileNameColumn;
    @FXML
    private TableColumn<FileScanResult, String> fullPathColumn;
    @FXML
    private TableColumn<FileScanResult, String> sha256Column;
    @FXML
    private TableColumn<FileScanResult, FileStatus> statusColumn;
    @FXML
    private TableColumn<FileScanResult, String> lastModifiedColumn;

    private final ObservableList<FileScanResult> allResults =
            FXCollections.observableArrayList();
    private FilteredList<FileScanResult> filteredResults;
    private Map<java.nio.file.Path, Instant> lastModifiedTimes = Map.of();
    private Map<java.nio.file.Path, String> metadataErrors = Map.of();
    private BackgroundTaskService.TaskHandle<FileScannerSnapshot> activeTask;
    private long requestGeneration;
    private boolean requestInProgress;
    private volatile boolean disposed;

    public FileScannerController(DesktopServiceContext serviceContext) {
        this.serviceContext = Objects.requireNonNull(serviceContext, "serviceContext");
    }

    @FXML
    private void initialize() {
        String root = serviceContext.configuration().monitoredDirectory()
                .toAbsolutePath().normalize().toString();
        monitoredRootValue.setText(root);
        monitoredRootValue.setTooltip(new Tooltip(root));
        configureTable();
        statusFilter.setItems(FXCollections.observableArrayList(
                ALL_STATUSES,
                FileStatus.SAFE.name(),
                FileStatus.MODIFIED.name(),
                FileStatus.NEW.name(),
                FileStatus.DELETED.name(),
                FileStatus.ERROR.name()));
        statusFilter.setValue(ALL_STATUSES);
        filteredResults = new FilteredList<>(allResults, result -> true);
        resultsTable.setItems(filteredResults);
        searchField.textProperty().addListener((observable, oldValue, newValue) ->
                applyFilters());
        statusFilter.valueProperty().addListener((observable, oldValue, newValue) ->
                applyFilters());
        renderEmptyState();
        refreshResults();
    }

    @FXML
    private void scanNow() {
        requestResults(true);
    }

    @FXML
    private void refreshResults() {
        requestResults(false);
    }

    @Override
    public void dispose() {
        if (disposed) {
            return;
        }
        disposed = true;
        requestGeneration++;
        if (activeTask != null && !activeTask.isDone()) {
            activeTask.cancel();
        }
        activeTask = null;
    }

    private void configureTable() {
        fileNameColumn.setCellValueFactory(cell -> new ReadOnlyStringWrapper(
                fileName(cell.getValue())));
        fullPathColumn.setCellValueFactory(cell -> new ReadOnlyStringWrapper(
                cell.getValue().path().toAbsolutePath().normalize().toString()));
        fullPathColumn.setCellFactory(column -> new TableCell<>() {
            @Override
            protected void updateItem(String path, boolean empty) {
                super.updateItem(path, empty);
                setText(empty ? null : path);
                setTooltip(empty || path == null ? null : new Tooltip(path));
            }
        });
        sha256Column.setCellValueFactory(cell -> new ReadOnlyStringWrapper(
                displayHash(cell.getValue())));
        sha256Column.setCellFactory(column -> new TableCell<>() {
            @Override
            protected void updateItem(String hash, boolean empty) {
                super.updateItem(hash, empty);
                setText(empty ? null : hash);
                setTooltip(empty || hash == null ? null : new Tooltip(hash));
            }
        });
        statusColumn.setCellValueFactory(cell ->
                new ReadOnlyObjectWrapper<>(cell.getValue().status()));
        statusColumn.setCellFactory(column -> new TableCell<>() {
            @Override
            protected void updateItem(FileStatus status, boolean empty) {
                super.updateItem(status, empty);
                getStyleClass().removeAll(
                        "status-badge", "status-safe", "status-modified",
                        "status-new", "status-deleted", "status-error");
                if (empty || status == null) {
                    setText(null);
                    setTooltip(null);
                    return;
                }
                setText(status.name());
                setTooltip(new Tooltip(detailsFor(getTableRow().getItem())));
                getStyleClass().addAll(
                        "status-badge",
                        "status-" + status.name().toLowerCase(Locale.ROOT));
            }
        });
        lastModifiedColumn.setCellValueFactory(cell ->
                new ReadOnlyStringWrapper(lastModifiedText(cell.getValue())));
        lastModifiedColumn.setCellFactory(column -> new TableCell<>() {
            @Override
            protected void updateItem(String value, boolean empty) {
                super.updateItem(value, empty);
                setText(empty ? null : value);
                FileScanResult item = empty ? null : getTableRow().getItem();
                String error = item == null ? null : metadataErrors.get(normalizedPath(item));
                setTooltip(error == null ? null
                        : new Tooltip("Could not read last modified time: " + error));
            }
        });
        resultsTable.setColumnResizePolicy(
                TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
    }

    private void requestResults(boolean runScan) {
        if (disposed || requestInProgress) {
            return;
        }
        requestInProgress = true;
        setBusy(true);
        scanErrorLabel.setVisible(false);
        scanErrorLabel.setManaged(false);
        scanStatusLabel.setText(runScan
                ? "Scanning monitored directory..."
                : "Loading saved scan results...");

        long generation = ++requestGeneration;
        activeTask = runScan
                ? serviceContext.scanFileResultsAsync()
                : serviceContext.refreshFileResultsAsync();
        activeTask.completion().whenComplete((snapshot, failure) ->
                runOnFxThread(() -> finishRequest(generation, runScan, snapshot, failure)));
    }

    private void finishRequest(
            long generation,
            boolean scanRun,
            FileScannerSnapshot snapshot,
            Throwable failure) {
        if (disposed || generation != requestGeneration) {
            return;
        }
        activeTask = null;
        requestInProgress = false;
        setBusy(false);
        if (failure != null) {
            if (!serviceContext.baselineRuntimeCoordinator().integrityTrusted()) {
                allResults.clear();
                lastModifiedTimes = java.util.Map.of();
                metadataErrors = java.util.Map.of();
                resultsCountLabel.setText("0 file results");
                renderEmptyState();
            }
            scanStatusLabel.setText("Results were not updated.");
            scanErrorLabel.setText((scanRun ? "Scan failed: " : "Refresh failed: ")
                    + describeFailure(failure));
            scanErrorLabel.setVisible(true);
            scanErrorLabel.setManaged(true);
            return;
        }

        lastModifiedTimes = snapshot.lastModifiedTimes();
        metadataErrors = snapshot.metadataErrors();
        allResults.setAll(snapshot.report().results());
        scanStatusLabel.setText(scanRun
                ? "Scan complete."
                : "Saved results refreshed.");
        resultsCountLabel.setText(allResults.size() + " file results");
        applyFilters();
    }

    private void applyFilters() {
        if (filteredResults == null) {
            return;
        }
        String query = searchField.getText() == null
                ? ""
                : searchField.getText().strip().toLowerCase(Locale.ROOT);
        String selectedStatus = statusFilter.getValue();
        filteredResults.setPredicate(result -> {
            boolean matchesText = query.isEmpty()
                    || fileName(result).toLowerCase(Locale.ROOT).contains(query)
                    || result.path().toAbsolutePath().normalize().toString()
                            .toLowerCase(Locale.ROOT).contains(query);
            boolean matchesStatus = selectedStatus == null
                    || ALL_STATUSES.equals(selectedStatus)
                    || result.status().name().equals(selectedStatus);
            return matchesText && matchesStatus;
        });
        renderEmptyState();
    }

    private void renderEmptyState() {
        if (filteredResults == null || !filteredResults.isEmpty()) {
            emptyResultsLabel.setVisible(false);
            emptyResultsLabel.setManaged(false);
            return;
        }
        boolean hasResults = !allResults.isEmpty();
        emptyResultsLabel.setText(hasResults
                ? "No files match the selected search and status filters."
                : "No saved results yet. Select Scan Now to inspect monitored files.");
        emptyResultsLabel.setVisible(true);
        emptyResultsLabel.setManaged(true);
    }

    private void setBusy(boolean busy) {
        scanNowButton.setDisable(busy);
        refreshResultsButton.setDisable(busy);
        scanProgress.setVisible(busy);
        scanProgress.setManaged(busy);
    }

    private String lastModifiedText(FileScanResult result) {
        java.nio.file.Path path = normalizedPath(result);
        Instant modified = lastModifiedTimes.get(path);
        if (modified != null) {
            return FILE_TIME_FORMAT.format(modified);
        }
        return result.status() == FileStatus.DELETED ? "Deleted" : "Unavailable";
    }

    private String detailsFor(FileScanResult result) {
        return result == null || result.details() == null
                ? ""
                : result.details();
    }

    private static String displayHash(FileScanResult result) {
        if (result.status() == FileStatus.DELETED || result.status() == FileStatus.ERROR) {
            return "Unavailable";
        }
        if (result.sha256Hash() != null) {
            return result.sha256Hash();
        }
        return "Unavailable";
    }

    private static String fileName(FileScanResult result) {
        java.nio.file.Path name = result.path().getFileName();
        return name == null ? result.path().toString() : name.toString();
    }

    private static java.nio.file.Path normalizedPath(FileScanResult result) {
        return result.path().toAbsolutePath().normalize();
    }

    private void runOnFxThread(Runnable action) {
        if (disposed) {
            return;
        }
        if (Platform.isFxApplicationThread()) {
            action.run();
            return;
        }
        try {
            Platform.runLater(() -> {
                if (!disposed) {
                    action.run();
                }
            });
        } catch (IllegalStateException exception) {
            if (!disposed) {
                throw exception;
            }
        }
    }

    private static String describeFailure(Throwable failure) {
        Throwable cause = failure;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException)
                && cause.getCause() != null) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        return message == null || message.isBlank()
                ? cause.getClass().getSimpleName()
                : message;
    }
}
