package kz.kaznaru.fim.desktop.controller;

import kz.kaznaru.fim.application.BackgroundTaskService;
import kz.kaznaru.fim.application.FileMonitoringSnapshot;
import kz.kaznaru.fim.application.RootUpdatedEvent;
import kz.kaznaru.fim.database.FileEventRecord;
import kz.kaznaru.fim.desktop.bootstrap.DesktopServiceContext;
import kz.kaznaru.fim.desktop.navigation.DisposableScreenController;
import kz.kaznaru.fim.model.EventType;
import javafx.animation.Animation;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.collections.FXCollections;
import javafx.fxml.FXML;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.TableCell;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.Tooltip;
import javafx.util.Duration;

import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;

/** Displays and controls the application's shared file monitoring service. */
public final class FileMonitoringController implements DisposableScreenController {

    private static final int RECENT_EVENT_LIMIT = 25;
    private static final DateTimeFormatter EVENT_TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
                    .withZone(ZoneId.systemDefault());

    private final DesktopServiceContext serviceContext;
    private final Runnable monitoringStateChanged;
    private final Consumer<RootUpdatedEvent> rootUpdatedListener = this::onRootUpdated;
    private final Consumer<Throwable> monitoringErrorListener = this::onMonitoringError;

    @FXML
    private Label monitoredRootValue;
    @FXML
    private Label monitoringStateValue;
    @FXML
    private Label stateDescriptionValue;
    @FXML
    private Label processedFilesValue;
    @FXML
    private Label lastChangeValue;
    @FXML
    private Label errorLabel;
    @FXML
    private Label emptyStateLabel;
    @FXML
    private Label refreshStatusLabel;
    @FXML
    private Button startMonitoringButton;
    @FXML
    private Button stopMonitoringButton;
    @FXML
    private Button refreshButton;
    @FXML
    private ProgressIndicator monitoringProgress;
    @FXML
    private TableView<FileEventRecord> eventsTable;
    @FXML
    private TableColumn<FileEventRecord, String> filePathColumn;
    @FXML
    private TableColumn<FileEventRecord, EventType> eventTypeColumn;
    @FXML
    private TableColumn<FileEventRecord, String> eventTimeColumn;

    private Timeline refreshTimeline;
    private BackgroundTaskService.TaskHandle<FileMonitoringSnapshot> activeQueryTask;
    private BackgroundTaskService.TaskHandle<Void> activeMonitoringTask;
    private boolean queryInProgress;
    private boolean queryPending;
    private boolean monitoringOperationInProgress;
    private long queryGeneration;
    private String localErrorMessage;
    private volatile boolean disposed;

    public FileMonitoringController(
            DesktopServiceContext serviceContext,
            Runnable monitoringStateChanged) {
        this.serviceContext = Objects.requireNonNull(serviceContext, "serviceContext");
        this.monitoringStateChanged = Objects.requireNonNull(
                monitoringStateChanged, "monitoringStateChanged");
    }

    @FXML
    private void initialize() {
        String root = serviceContext.configuration().monitoredDirectory()
                .toAbsolutePath().normalize().toString();
        monitoredRootValue.setText(root);
        monitoredRootValue.setTooltip(new Tooltip(root));
        configureTable();
        setStatus(FileMonitoringSnapshot.Status.STOPPED);
        updateActionButtons();
        serviceContext.addRootUpdatedListener(rootUpdatedListener);
        serviceContext.addMonitoringErrorListener(monitoringErrorListener);

        refreshTimeline = new Timeline(new KeyFrame(
                Duration.seconds(2), event -> refresh()));
        refreshTimeline.setCycleCount(Animation.INDEFINITE);
        refreshTimeline.play();
        refresh();
    }

    @FXML
    private void startMonitoring() {
        changeMonitoringState(true);
    }

    @FXML
    private void stopMonitoring() {
        changeMonitoringState(false);
    }

    @FXML
    private void refresh() {
        if (disposed) {
            return;
        }
        if (queryInProgress) {
            queryPending = true;
            return;
        }

        queryInProgress = true;
        queryPending = false;
        refreshButton.setDisable(true);
        monitoringProgress.setVisible(true);
        monitoringProgress.setManaged(true);
        refreshStatusLabel.setText("Refreshing monitoring data...");
        long generation = ++queryGeneration;
        activeQueryTask = serviceContext.queryFileMonitoringAsync(RECENT_EVENT_LIMIT);
        activeQueryTask.completion().whenComplete((snapshot, failure) ->
                runOnFxThread(() -> finishRefresh(generation, snapshot, failure)));
    }

    @Override
    public void dispose() {
        if (disposed) {
            return;
        }
        disposed = true;
        queryGeneration++;
        if (refreshTimeline != null) {
            refreshTimeline.stop();
            refreshTimeline = null;
        }
        serviceContext.removeRootUpdatedListener(rootUpdatedListener);
        serviceContext.removeMonitoringErrorListener(monitoringErrorListener);
        if (activeQueryTask != null && !activeQueryTask.isDone()) {
            activeQueryTask.cancel();
        }
        if (activeMonitoringTask != null && !activeMonitoringTask.isDone()) {
            activeMonitoringTask.cancel();
        }
        activeQueryTask = null;
        activeMonitoringTask = null;
    }

    private void configureTable() {
        filePathColumn.setCellValueFactory(cell ->
                new ReadOnlyStringWrapper(cell.getValue().filePath()));
        filePathColumn.setCellFactory(column -> new TableCell<>() {
            @Override
            protected void updateItem(String filePath, boolean empty) {
                super.updateItem(filePath, empty);
                setText(empty ? null : filePath);
                setTooltip(empty || filePath == null ? null : new Tooltip(filePath));
            }
        });
        eventTypeColumn.setCellValueFactory(cell ->
                new ReadOnlyObjectWrapper<>(cell.getValue().eventType()));
        eventTypeColumn.setCellFactory(column -> new TableCell<>() {
            @Override
            protected void updateItem(EventType status, boolean empty) {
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
                setTooltip(new Tooltip(status.name()));
                getStyleClass().addAll(
                        "status-badge",
                        "status-" + status.name().toLowerCase(Locale.ROOT));
            }
        });
        eventTimeColumn.setCellValueFactory(cell ->
                new ReadOnlyStringWrapper(formatEventTime(
                        cell.getValue().occurredAtUtc())));
        eventsTable.setColumnResizePolicy(
                TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
    }

    private void changeMonitoringState(boolean start) {
        if (disposed || monitoringOperationInProgress) {
            return;
        }
        localErrorMessage = null;
        hideError();
        monitoringOperationInProgress = true;
        monitoringProgress.setVisible(true);
        monitoringProgress.setManaged(true);
        refreshStatusLabel.setText(start ? "Starting file monitoring..." : "Stopping file monitoring...");
        updateActionButtons();

        activeMonitoringTask = start
                ? serviceContext.startMonitoringAsync()
                : serviceContext.stopMonitoringAsync();
        activeMonitoringTask.completion().whenComplete((ignored, failure) ->
                runOnFxThread(() -> {
                    if (disposed) {
                        return;
                    }
                    activeMonitoringTask = null;
                    monitoringOperationInProgress = false;
                    if (failure != null) {
                        localErrorMessage = describeFailure(failure);
                        setStatus(FileMonitoringSnapshot.Status.ERROR);
                        showError("Monitoring operation failed: " + localErrorMessage);
                    }
                    updateActionButtons();
                    monitoringStateChanged.run();
                    refresh();
                }));
    }

    private void finishRefresh(
            long generation,
            FileMonitoringSnapshot snapshot,
            Throwable failure) {
        if (disposed || generation != queryGeneration) {
            return;
        }
        activeQueryTask = null;
        queryInProgress = false;
        refreshButton.setDisable(false);
        if (!monitoringOperationInProgress) {
            monitoringProgress.setVisible(false);
            monitoringProgress.setManaged(false);
        }

        if (failure != null) {
            localErrorMessage = describeFailure(failure);
            setStatus(FileMonitoringSnapshot.Status.ERROR);
            refreshStatusLabel.setText("Monitoring data could not be refreshed.");
            showError("Refresh failed: " + localErrorMessage);
        } else {
            renderSnapshot(snapshot);
        }
        updateActionButtons();
        if (queryPending) {
            refresh();
        }
    }

    private void renderSnapshot(FileMonitoringSnapshot snapshot) {
        setStatus(snapshot.status());
        processedFilesValue.setText(Long.toString(snapshot.processedFileCount()));
        List<FileEventRecord> events = snapshot.recentEvents();
        eventsTable.setItems(FXCollections.observableArrayList(events));
        boolean hasEvents = !events.isEmpty();
        eventsTable.setVisible(hasEvents);
        eventsTable.setManaged(hasEvents);
        emptyStateLabel.setVisible(!hasEvents);
        emptyStateLabel.setManaged(!hasEvents);
        if (!hasEvents) {
            emptyStateLabel.setText("No monitoring events have been recorded yet.");
            lastChangeValue.setText("No changes recorded yet");
        } else {
            FileEventRecord latest = events.get(0);
            lastChangeValue.setText(latest.eventType().name() + "  ·  "
                    + fileName(latest.filePath()) + "  ·  "
                    + formatEventTime(latest.occurredAtUtc()));
            emptyStateLabel.setText("");
        }
        if (snapshot.status() == FileMonitoringSnapshot.Status.ERROR) {
            localErrorMessage = nonBlank(snapshot.errorMessage(),
                    "The monitoring service reported an error.");
            showError("Monitoring error: " + localErrorMessage);
            refreshStatusLabel.setText("Monitoring needs attention.");
        } else {
            localErrorMessage = null;
            hideError();
            refreshStatusLabel.setText(snapshot.status() == FileMonitoringSnapshot.Status.RUNNING
                    ? "Monitoring is active. Recent events are read from SQLite."
                    : "Monitoring is stopped. Recent events are read from SQLite.");
        }
    }

    private void setStatus(FileMonitoringSnapshot.Status status) {
        monitoringStateValue.setText(status.name());
        monitoringStateValue.getStyleClass().removeAll(
                "monitoring-status-running",
                "monitoring-status-stopped",
                "monitoring-status-error");
        monitoringStateValue.getStyleClass().add(
                "monitoring-status-" + status.name().toLowerCase(Locale.ROOT));
        stateDescriptionValue.setText(switch (status) {
            case RUNNING -> "Watching the configured directory for file changes.";
            case STOPPED -> "File system monitoring is currently stopped.";
            case ERROR -> "Monitoring is unavailable or has reported an error.";
        });
    }

    private void updateActionButtons() {
        boolean running = serviceContext.monitoringService().isRunning();
        startMonitoringButton.setDisable(monitoringOperationInProgress || running);
        stopMonitoringButton.setDisable(monitoringOperationInProgress || !running);
    }

    private void onRootUpdated(RootUpdatedEvent event) {
        String root = serviceContext.configuration().monitoredDirectory()
                .toAbsolutePath().normalize().toString();
        if (event.monitorRoot().equals(root)) {
            runOnFxThread(this::refresh);
        }
    }

    private void onMonitoringError(Throwable failure) {
        runOnFxThread(() -> {
            localErrorMessage = describeFailure(failure);
            setStatus(FileMonitoringSnapshot.Status.ERROR);
            showError("Monitoring error: " + localErrorMessage);
            monitoringStateChanged.run();
            refresh();
        });
    }

    private void showError(String message) {
        errorLabel.setText(message);
        errorLabel.setVisible(true);
        errorLabel.setManaged(true);
    }

    private void hideError() {
        errorLabel.setText("");
        errorLabel.setVisible(false);
        errorLabel.setManaged(false);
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

    private static String formatEventTime(String timestamp) {
        if (timestamp == null || timestamp.isBlank()) {
            return "—";
        }
        try {
            return EVENT_TIME_FORMAT.format(Instant.parse(timestamp));
        } catch (DateTimeParseException exception) {
            return timestamp;
        }
    }

    private static String fileName(String filePath) {
        Path name = Path.of(filePath).getFileName();
        return name == null ? filePath : name.toString();
    }

    private static String nonBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String describeFailure(Throwable failure) {
        Throwable cause = failure;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException)
                && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return nonBlank(cause.getMessage(), cause.getClass().getSimpleName());
    }
}
