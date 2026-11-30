package kz.kaznaru.fim.desktop.controller;

import kz.kaznaru.fim.application.BackgroundTaskService;
import kz.kaznaru.fim.application.EventHistoryQueryService.EventHistoryPage;
import kz.kaznaru.fim.database.FileEventRecord;
import kz.kaznaru.fim.desktop.bootstrap.DesktopServiceContext;
import kz.kaznaru.fim.desktop.navigation.DisposableScreenController;
import kz.kaznaru.fim.model.EventType;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.collections.FXCollections;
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
import javafx.util.Duration;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/** Displays persisted event history with asynchronous paging and filters. */
public final class EventHistoryController implements DisposableScreenController {

    private static final String ALL_EVENT_TYPES = "All event types";
    private static final int PAGE_SIZE = 50;
    private static final DateTimeFormatter LOCAL_DATE_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
                    .withZone(ZoneId.systemDefault());

    private final DesktopServiceContext serviceContext;
    private final PauseTransition searchDebounce =
            new PauseTransition(Duration.millis(250));

    @FXML
    private TextField pathSearchField;
    @FXML
    private ComboBox<String> eventTypeFilter;
    @FXML
    private Button refreshButton;
    @FXML
    private Button previousPageButton;
    @FXML
    private Button nextPageButton;
    @FXML
    private ProgressIndicator loadingIndicator;
    @FXML
    private Label loadingStatusLabel;
    @FXML
    private Label errorLabel;
    @FXML
    private Label pageStatusLabel;
    @FXML
    private Label emptyStateLabel;
    @FXML
    private TableView<FileEventRecord> eventsTable;
    @FXML
    private TableColumn<FileEventRecord, Long> idColumn;
    @FXML
    private TableColumn<FileEventRecord, String> dateTimeColumn;
    @FXML
    private TableColumn<FileEventRecord, String> filePathColumn;
    @FXML
    private TableColumn<FileEventRecord, EventType> eventTypeColumn;
    @FXML
    private TableColumn<FileEventRecord, String> oldHashColumn;
    @FXML
    private TableColumn<FileEventRecord, String> newHashColumn;
    @FXML
    private TableColumn<FileEventRecord, String> detailsColumn;

    private BackgroundTaskService.TaskHandle<EventHistoryPage> activeTask;
    private int offset;
    private boolean hasNext;
    private boolean requestInProgress;
    private long requestGeneration;
    private volatile boolean disposed;

    public EventHistoryController(DesktopServiceContext serviceContext) {
        this.serviceContext = Objects.requireNonNull(serviceContext, "serviceContext");
    }

    @FXML
    private void initialize() {
        configureTable();
        eventTypeFilter.setItems(FXCollections.observableArrayList(
                java.util.stream.Stream.concat(
                        java.util.stream.Stream.of(ALL_EVENT_TYPES),
                        java.util.Arrays.stream(EventType.values()).map(Enum::name))
                        .toList()));
        eventTypeFilter.setValue(ALL_EVENT_TYPES);
        pathSearchField.textProperty().addListener((observable, oldValue, newValue) -> {
            offset = 0;
            searchDebounce.playFromStart();
        });
        eventTypeFilter.valueProperty().addListener((observable, oldValue, newValue) -> {
            offset = 0;
            loadPage();
        });
        searchDebounce.setOnFinished(event -> loadPage());
        updatePageControls();
        loadPage();
    }

    @FXML
    private void refresh() {
        loadPage();
    }

    @FXML
    private void previousPage() {
        if (!requestInProgress && offset >= PAGE_SIZE) {
            offset -= PAGE_SIZE;
            loadPage();
        }
    }

    @FXML
    private void nextPage() {
        if (!requestInProgress && hasNext) {
            offset += PAGE_SIZE;
            loadPage();
        }
    }

    @Override
    public void dispose() {
        if (disposed) {
            return;
        }
        disposed = true;
        requestGeneration++;
        searchDebounce.stop();
        if (activeTask != null && !activeTask.isDone()) {
            activeTask.cancel();
        }
        activeTask = null;
    }

    private void configureTable() {
        idColumn.setCellValueFactory(cell ->
                new ReadOnlyObjectWrapper<>(cell.getValue().id()));
        dateTimeColumn.setCellValueFactory(cell ->
                new ReadOnlyStringWrapper(formatDateTime(cell.getValue().occurredAtUtc())));
        filePathColumn.setCellValueFactory(cell ->
                new ReadOnlyStringWrapper(cell.getValue().filePath()));
        eventTypeColumn.setCellValueFactory(cell ->
                new ReadOnlyObjectWrapper<>(cell.getValue().eventType()));
        eventTypeColumn.setCellFactory(column -> new TableCell<>() {
            @Override
            protected void updateItem(EventType status, boolean empty) {
                super.updateItem(status, empty);
                getStyleClass().removeAll(
                        "status-badge", "status-safe", "status-modified",
                        "status-new", "status-deleted", "status-error",
                        "status-backup_created", "status-backup_verified",
                        "status-backup_failed", "status-file_restored",
                        "status-restore_failed");
                if (empty || status == null) {
                    setText(null);
                    setTooltip(null);
                    return;
                }
                setText(status.name());
                setStyle("-fx-alignment: CENTER;");
                getStyleClass().addAll(
                        "status-badge",
                        "status-" + status.name().toLowerCase(Locale.ROOT));
            }
        });
        oldHashColumn.setCellValueFactory(cell ->
                new ReadOnlyStringWrapper(displayValue(cell.getValue().oldHash())));
        newHashColumn.setCellValueFactory(cell ->
                new ReadOnlyStringWrapper(displayValue(cell.getValue().newHash())));
        detailsColumn.setCellValueFactory(cell ->
                new ReadOnlyStringWrapper(displayValue(cell.getValue().details())));
        filePathColumn.setCellFactory(column -> tooltipCell());
        oldHashColumn.setCellFactory(column -> tooltipCell());
        newHashColumn.setCellFactory(column -> tooltipCell());
        detailsColumn.setCellFactory(column -> tooltipCell());
        eventsTable.setColumnResizePolicy(
                TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
    }

    private void loadPage() {
        if (disposed || requestInProgress) {
            return;
        }
        requestInProgress = true;
        setBusy(true);
        errorLabel.setVisible(false);
        errorLabel.setManaged(false);
        loadingStatusLabel.setText("Loading persisted event history...");

        long generation = ++requestGeneration;
        Optional<EventType> typeFilter = Optional.ofNullable(eventTypeFilter.getValue())
                .filter(value -> !ALL_EVENT_TYPES.equals(value))
                .map(EventType::valueOf);
        Optional<String> pathQuery = Optional.ofNullable(pathSearchField.getText());
        activeTask = serviceContext.queryEventHistoryAsync(
                PAGE_SIZE, offset, typeFilter, pathQuery);
        activeTask.completion().whenComplete((page, failure) ->
                runOnFxThread(() -> finishLoad(generation, page, failure)));
    }

    private void finishLoad(long generation, EventHistoryPage page, Throwable failure) {
        if (disposed || generation != requestGeneration) {
            return;
        }
        activeTask = null;
        requestInProgress = false;
        setBusy(false);
        if (failure != null) {
            loadingStatusLabel.setText("Event history could not be loaded.");
            errorLabel.setText("Refresh failed: " + describeFailure(failure));
            errorLabel.setVisible(true);
            errorLabel.setManaged(true);
            eventsTable.setItems(FXCollections.observableArrayList());
            showEmptyState(false);
            updatePageControls();
            return;
        }

        eventsTable.setItems(FXCollections.observableArrayList(page.events()));
        hasNext = page.hasNext();
        loadingStatusLabel.setText("Persisted events for the configured monitored directory.");
        pageStatusLabel.setText("Page " + (offset / PAGE_SIZE + 1)
                + " · " + page.events().size() + " events");
        showEmptyState(page.events().isEmpty());
        updatePageControls();
    }

    private void showEmptyState(boolean empty) {
        emptyStateLabel.setVisible(empty);
        emptyStateLabel.setManaged(empty);
        eventsTable.setVisible(!empty);
        eventsTable.setManaged(!empty);
        if (!empty) {
            return;
        }
        boolean hasFilter = eventTypeFilter.getValue() != null
                && !ALL_EVENT_TYPES.equals(eventTypeFilter.getValue())
                || pathSearchField.getText() != null
                && !pathSearchField.getText().isBlank();
        emptyStateLabel.setText(hasFilter
                ? "No events match the current filters."
                : "No events have been recorded for this monitored directory yet.");
    }

    private void setBusy(boolean busy) {
        refreshButton.setDisable(busy);
        previousPageButton.setDisable(busy || offset == 0);
        nextPageButton.setDisable(busy || !hasNext);
        eventTypeFilter.setDisable(busy);
        pathSearchField.setDisable(busy);
        loadingIndicator.setVisible(busy);
        loadingIndicator.setManaged(busy);
    }

    private void updatePageControls() {
        previousPageButton.setDisable(requestInProgress || offset == 0);
        nextPageButton.setDisable(requestInProgress || !hasNext);
    }

    private static TableCell<FileEventRecord, String> tooltipCell() {
        return new TableCell<>() {
            @Override
            protected void updateItem(String value, boolean empty) {
                super.updateItem(value, empty);
                setText(empty ? null : value);
                setTooltip(empty || value == null ? null : new Tooltip(value));
            }
        };
    }

    private static String displayValue(String value) {
        return value == null || value.isBlank() ? "—" : value;
    }

    private static String formatDateTime(String timestamp) {
        if (timestamp == null || timestamp.isBlank()) {
            return "—";
        }
        try {
            return LOCAL_DATE_TIME.format(Instant.parse(timestamp));
        } catch (DateTimeParseException exception) {
            return timestamp;
        }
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
