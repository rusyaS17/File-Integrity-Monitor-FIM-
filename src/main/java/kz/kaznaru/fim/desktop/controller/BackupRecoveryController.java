package kz.kaznaru.fim.desktop.controller;

import kz.kaznaru.fim.application.BackgroundTaskService;
import kz.kaznaru.fim.desktop.bootstrap.DesktopServiceContext;
import kz.kaznaru.fim.desktop.navigation.DisposableScreenController;
import kz.kaznaru.fim.model.BackupFile;
import kz.kaznaru.fim.model.BackupManifest;
import kz.kaznaru.fim.model.BackupStatus;
import kz.kaznaru.fim.model.BackupSummary;
import kz.kaznaru.fim.model.BackupVerificationResult;
import kz.kaznaru.fim.model.RestoreResult;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.collections.FXCollections;
import javafx.fxml.FXML;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.TableCell;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.Tooltip;

import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.function.BiConsumer;

/** Presents backup creation, integrity verification, and guarded restore actions. */
public final class BackupRecoveryController implements DisposableScreenController {

    private static final DateTimeFormatter LOCAL_DATE_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
                    .withZone(ZoneId.systemDefault());

    private final DesktopServiceContext serviceContext;

    @FXML private Label totalBackupsValue;
    @FXML private Label protectedFilesValue;
    @FXML private Label lastBackupValue;
    @FXML private Label backupStatusValue;
    @FXML private Label baselineNoticeLabel;
    @FXML private Label operationMessageLabel;
    @FXML private Label loadingStatusLabel;
    @FXML private ProgressIndicator loadingIndicator;
    @FXML private Button createBackupButton;
    @FXML private Button refreshButton;
    @FXML private Button viewFilesButton;
    @FXML private Button verifyBackupButton;
    @FXML private Button restoreFileButton;
    @FXML private TableView<BackupSummary> backupsTable;
    @FXML private TableColumn<BackupSummary, String> backupIdColumn;
    @FXML private TableColumn<BackupSummary, String> createdAtColumn;
    @FXML private TableColumn<BackupSummary, Integer> filesCountColumn;
    @FXML private TableColumn<BackupSummary, BackupStatus> backupStatusColumn;
    @FXML private TableColumn<BackupSummary, Void> actionsColumn;
    @FXML private TableView<BackupFile> filesTable;
    @FXML private TableColumn<BackupFile, String> filePathColumn;
    @FXML private TableColumn<BackupFile, Long> fileSizeColumn;
    @FXML private TableColumn<BackupFile, String> fileHashColumn;

    private BackgroundTaskService.TaskHandle<?> activeTask;
    private boolean baselineAvailable;
    private boolean busy;
    private boolean disposed;
    private long requestGeneration;

    public BackupRecoveryController(DesktopServiceContext serviceContext) {
        this.serviceContext = Objects.requireNonNull(serviceContext, "serviceContext");
    }

    @FXML
    private void initialize() {
        configureTables();
        var baselineStatus = serviceContext.baselineStatus();
        baselineAvailable = baselineStatus.primaryFileExists()
                && baselineStatus.state() != kz.kaznaru.fim.application.BaselineStatus.State.NOT_CREATED;
        baselineNoticeLabel.setVisible(!baselineAvailable);
        baselineNoticeLabel.setManaged(!baselineAvailable);
        refreshBackups();
        updateButtons();
    }

    @FXML
    private void createBackup() {
        if (busy || !baselineAvailable) {
            return;
        }
        operationMessageLabel.setText("");
        runTask(serviceContext.createBackupAsync(), "Creating and verifying backup files...",
                (manifest, failure) -> {
                    if (failure != null) {
                        showError(describeBackupCreationFailure(failure));
                        return;
                    }
                    refreshBackups();
                    showSuccess("Backup created: " + manifest.backupId()
                            + " (" + manifest.totalFiles() + " files). SHA-256 values verified.");
                });
    }

    @FXML
    private void refreshBackups() {
        if (busy) {
            return;
        }
        operationMessageLabel.setText("");
        runTask(serviceContext.listBackupsAsync(), "Loading backup history...",
                (backups, failure) -> {
                    if (failure != null) {
                        loadingStatusLabel.setText("Backup history could not be loaded.");
                        showError("Refresh failed: " + describeFailure(failure));
                        return;
                    }
                    renderBackups(backups);
                });
    }

    @FXML
    private void viewSelectedFiles() {
        BackupSummary selected = backupsTable.getSelectionModel().getSelectedItem();
        if (selected != null && !busy) {
            loadFiles(selected.backupId());
        }
    }

    @FXML
    private void verifySelectedBackup() {
        BackupSummary selected = backupsTable.getSelectionModel().getSelectedItem();
        if (selected == null || busy) {
            return;
        }
        operationMessageLabel.setText("");
        runTask(serviceContext.verifyBackupAsync(selected.backupId()),
                "Verifying manifest and stored SHA-256 values...",
                (result, failure) -> {
                    if (failure != null) {
                        showError("Backup verification failed: " + describeFailure(failure));
                        return;
                    }
                    updateBackupStatus(result.backupId(), result.status());
                    if (result.status() == BackupStatus.VERIFIED) {
                        showSuccess("Backup verified: " + result.verifiedFiles()
                                + " files match their SHA-256 values.");
                    } else {
                        String detail = result.errors().isEmpty()
                                ? result.status().name() : result.errors().get(0);
                        showError("Backup is " + result.status() + ": " + detail);
                    }
                });
    }

    @FXML
    private void restoreSelectedFile() {
        BackupSummary backup = backupsTable.getSelectionModel().getSelectedItem();
        BackupFile file = filesTable.getSelectionModel().getSelectedItem();
        if (backup == null || file == null || busy) {
            return;
        }
        operationMessageLabel.setText("");
        attemptRestore(backup.backupId(), file.originalPath(), false);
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

    private void configureTables() {
        backupIdColumn.setCellValueFactory(cell ->
                new ReadOnlyStringWrapper(cell.getValue().backupId()));
        createdAtColumn.setCellValueFactory(cell ->
                new ReadOnlyStringWrapper(formatDateTime(cell.getValue().createdAt())));
        filesCountColumn.setCellValueFactory(cell ->
                new ReadOnlyObjectWrapper<>(cell.getValue().totalFiles()));
        backupStatusColumn.setCellValueFactory(cell ->
                new ReadOnlyObjectWrapper<>(cell.getValue().status()));
        backupStatusColumn.setCellFactory(column -> new TableCell<>() {
            @Override
            protected void updateItem(BackupStatus status, boolean empty) {
                super.updateItem(status, empty);
                getStyleClass().removeAll("backup-status", "backup-status-available",
                        "backup-status-verified", "backup-status-corrupted",
                        "backup-status-not-available", "backup-status-restored");
                if (empty || status == null) {
                    setText(null);
                    setTooltip(null);
                    return;
                }
                setText(status.name().replace('_', ' '));
                getStyleClass().addAll("backup-status",
                        "backup-status-" + status.name().toLowerCase(Locale.ROOT).replace('_', '-'));
            }
        });
        actionsColumn.setCellFactory(column -> new TableCell<>() {
            private final Button viewButton = new Button("View Files");

            {
                viewButton.getStyleClass().addAll("action-button", "secondary-action");
                viewButton.setOnAction(event -> {
                    BackupSummary item = getTableView().getItems().get(getIndex());
                    getTableView().getSelectionModel().select(item);
                    loadFiles(item.backupId());
                });
            }

            @Override
            protected void updateItem(Void item, boolean empty) {
                super.updateItem(item, empty);
                setGraphic(empty ? null : viewButton);
            }
        });
        filePathColumn.setCellValueFactory(cell ->
                new ReadOnlyStringWrapper(displayOriginalPath(cell.getValue().originalPath())));
        fileSizeColumn.setCellValueFactory(cell ->
                new ReadOnlyObjectWrapper<>(cell.getValue().fileSize()));
        fileHashColumn.setCellValueFactory(cell ->
                new ReadOnlyStringWrapper(cell.getValue().sha256()));
        filePathColumn.setCellFactory(column -> tooltipCell());
        fileHashColumn.setCellFactory(column -> tooltipCell());

        backupsTable.getSelectionModel().selectedItemProperty().addListener(
                (observable, oldValue, newValue) -> {
                    if (newValue == null) {
                        filesTable.setItems(FXCollections.observableArrayList());
                        updateButtons();
                    } else if (!busy) {
                        loadFiles(newValue.backupId());
                    }
                });
        filesTable.getSelectionModel().selectedItemProperty().addListener(
                (observable, oldValue, newValue) -> updateButtons());
        backupsTable.setColumnResizePolicy(
                TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
        filesTable.setColumnResizePolicy(
                TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
    }

    private <T> TableCell<BackupFile, T> tooltipCell() {
        return new TableCell<>() {
            @Override
            protected void updateItem(T item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? null : item.toString());
                setTooltip(empty || item == null ? null : new Tooltip(item.toString()));
            }
        };
    }

    private void loadFiles(String backupId) {
        if (busy || disposed) {
            return;
        }
        runTask(serviceContext.getBackupAsync(backupId), "Loading files from " + backupId + "...",
                (manifest, failure) -> {
                    if (failure != null) {
                        filesTable.setItems(FXCollections.observableArrayList());
                        showError("Backup files could not be loaded: "
                                + describeFailure(failure));
                        return;
                    }
                    filesTable.setItems(FXCollections.observableArrayList(manifest.files()));
                    loadingStatusLabel.setText("Loaded " + manifest.files().size()
                            + " protected files from " + backupId + ".");
                    updateButtons();
                });
    }

    private void attemptRestore(String backupId, String originalPath, boolean confirmed) {
        runTask(serviceContext.restoreFileAsync(backupId, originalPath, confirmed),
                "Checking backup integrity and restoring file...",
                (result, failure) -> {
                    if (failure != null) {
                        showError("Restore failed: " + describeFailure(failure));
                        return;
                    }
                    if (result.outcome() == RestoreResult.Outcome.CONFIRMATION_REQUIRED) {
                        confirmOverwrite(backupId, originalPath, result.originalPath());
                    } else if (result.outcome() == RestoreResult.Outcome.ALREADY_CURRENT) {
                        showSuccess(result.message());
                    } else {
                        updateBackupStatus(backupId, BackupStatus.RESTORED);
                        refreshBackups();
                        showSuccess(result.message());
                    }
                });
    }

    private void confirmOverwrite(String backupId, String originalPath, String displayPath) {
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION,
                "The existing file differs from this backup. Replace it with the verified "
                        + "backup copy?\n\n" + displayPath,
                ButtonType.YES, ButtonType.NO);
        alert.setTitle("Confirm file restore");
        alert.setHeaderText("The existing file will be overwritten");
        alert.getDialogPane().getStyleClass().add("confirmation-dialog");
        if (alert.showAndWait().orElse(ButtonType.NO) == ButtonType.YES) {
            attemptRestore(backupId, originalPath, true);
        } else {
            showSuccess("Restore cancelled. The existing file was not changed.");
        }
    }

    private void renderBackups(List<BackupSummary> backups) {
        Map<String, BackupStatus> previousStatuses = new HashMap<>();
        for (BackupSummary backup : backupsTable.getItems()) {
            previousStatuses.put(backup.backupId(), backup.status());
        }
        List<BackupSummary> rendered = new ArrayList<>(backups.size());
        for (BackupSummary backup : backups) {
            BackupStatus previous = previousStatuses.get(backup.backupId());
            BackupStatus status = previous == BackupStatus.VERIFIED
                    || previous == BackupStatus.CORRUPTED
                    || previous == BackupStatus.RESTORED ? previous : backup.status();
            rendered.add(new BackupSummary(
                    backup.backupId(), backup.createdAt(), backup.totalFiles(), status));
        }
        String selectedId = backupsTable.getSelectionModel().getSelectedItem() == null
                ? null : backupsTable.getSelectionModel().getSelectedItem().backupId();
        backupsTable.setItems(FXCollections.observableArrayList(rendered));
        totalBackupsValue.setText(Integer.toString(rendered.size()));
        protectedFilesValue.setText(Integer.toString(
                serviceContext.backupService().protectedFileCount()));
        lastBackupValue.setText(rendered.isEmpty()
                ? "Never" : formatDateTime(rendered.get(0).createdAt()));
        backupStatusValue.setText(overallStatus(rendered));
        loadingStatusLabel.setText("Loaded " + rendered.size() + " backups from "
                + serviceContext.backupService().backupsDirectory() + ".");
        if (selectedId != null) {
            rendered.stream().filter(item -> item.backupId().equals(selectedId))
                    .findFirst().ifPresent(item -> backupsTable.getSelectionModel().select(item));
        }
        updateButtons();
    }

    private String overallStatus(List<BackupSummary> backups) {
        if (backups.stream().anyMatch(item -> item.status() == BackupStatus.CORRUPTED)) {
            return "ATTENTION";
        }
        return backups.isEmpty() ? "NO BACKUPS" : backups.get(0).status().name();
    }

    private void updateBackupStatus(String backupId, BackupStatus status) {
        for (int index = 0; index < backupsTable.getItems().size(); index++) {
            BackupSummary item = backupsTable.getItems().get(index);
            if (item.backupId().equals(backupId)) {
                backupsTable.getItems().set(index,
                        new BackupSummary(item.backupId(), item.createdAt(),
                                item.totalFiles(), status));
                break;
            }
        }
        backupStatusValue.setText(overallStatus(backupsTable.getItems()));
    }

    private <T> void runTask(
            BackgroundTaskService.TaskHandle<T> task,
            String busyMessage,
            BiConsumer<T, Throwable> completion) {
        long generation = ++requestGeneration;
        activeTask = task;
        setBusy(true, busyMessage);
        task.completion().whenComplete((result, failure) -> runOnFxThread(() -> {
            if (disposed || generation != requestGeneration) {
                return;
            }
            activeTask = null;
            setBusy(false, "");
            completion.accept(result, unwrap(failure));
        }));
    }

    private void setBusy(boolean value, String message) {
        busy = value;
        loadingIndicator.setVisible(value);
        loadingIndicator.setManaged(value);
        if (value) {
            loadingStatusLabel.setText(message);
        }
        refreshButton.setDisable(value);
        backupsTable.setDisable(value);
        filesTable.setDisable(value);
        updateButtons();
    }

    private void updateButtons() {
        if (createBackupButton == null) {
            return;
        }
        boolean backupSelected = backupsTable.getSelectionModel().getSelectedItem() != null;
        boolean fileSelected = filesTable.getSelectionModel().getSelectedItem() != null;
        createBackupButton.setDisable(busy || !baselineAvailable);
        viewFilesButton.setDisable(busy || !backupSelected);
        verifyBackupButton.setDisable(busy || !backupSelected);
        restoreFileButton.setDisable(busy || !backupSelected || !fileSelected);
    }

    private String displayOriginalPath(String originalPath) {
        String relative = originalPath.startsWith("monitored/")
                ? originalPath.substring("monitored/".length()) : originalPath;
        Path path = serviceContext.configuration().monitoredDirectory()
                .resolve(relative.replace('/', java.io.File.separatorChar));
        return path.toString();
    }

    private String formatDateTime(String value) {
        if (value == null || value.isBlank()) {
            return "—";
        }
        try {
            return LOCAL_DATE_TIME.format(Instant.parse(value));
        } catch (RuntimeException exception) {
            return value;
        }
    }

    private void showSuccess(String message) {
        operationMessageLabel.getStyleClass().remove("error-banner");
        operationMessageLabel.getStyleClass().add("success-banner");
        operationMessageLabel.setText(message);
        operationMessageLabel.setVisible(true);
        operationMessageLabel.setManaged(true);
    }

    private void showError(String message) {
        operationMessageLabel.getStyleClass().remove("success-banner");
        operationMessageLabel.getStyleClass().add("error-banner");
        operationMessageLabel.setText(message);
        operationMessageLabel.setVisible(true);
        operationMessageLabel.setManaged(true);
    }

    private Throwable unwrap(Throwable failure) {
        Throwable result = failure;
        while ((result instanceof CompletionException || result instanceof ExecutionException)
                && result.getCause() != null) {
            result = result.getCause();
        }
        return result;
    }

    private String describeFailure(Throwable failure) {
        if (failure == null) {
            return "Unknown error";
        }
        return failure.getMessage() == null || failure.getMessage().isBlank()
                ? failure.getClass().getSimpleName() : failure.getMessage();
    }

    private String describeBackupCreationFailure(Throwable failure) {
        String detail = describeFailure(failure);
        if (detail.startsWith("Protected file differs from Baseline:")) {
            String filePath = detail.substring("Protected file differs from Baseline:".length())
                    .trim();
            return "Backup blocked: a protected file does not match the authenticated Baseline. "
                    + "No backup was created. Restore the file from a verified Backup or review "
                    + "the change before retrying. File: " + filePath;
        }
        if (detail.startsWith("Baseline integrity validation failed")
                || detail.startsWith("Trusted Baseline operations are blocked")) {
            return "Backup blocked because Baseline authentication failed. No backup was created. "
                    + "Check the Baseline signature and key before retrying. Details: "
                    + describeFailure(rootCause(failure));
        }
        return "Backup creation failed: " + detail;
    }

    private Throwable rootCause(Throwable failure) {
        Throwable cause = failure;
        while (cause != null && cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause;
    }

    private void runOnFxThread(Runnable action) {
        if (disposed) {
            return;
        }
        if (Platform.isFxApplicationThread()) {
            action.run();
        } else {
            try {
                Platform.runLater(() -> {
                    if (!disposed) {
                        action.run();
                    }
                });
            } catch (IllegalStateException exception) {
                // JavaFX is shutting down; the disposed view no longer needs updates.
            }
        }
    }
}
