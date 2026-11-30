package kz.kaznaru.fim.desktop.controller;

import kz.kaznaru.fim.application.BackgroundTaskService;
import kz.kaznaru.fim.application.BaselineCreationResult;
import kz.kaznaru.fim.application.BaselineStatus;
import kz.kaznaru.fim.core.BaselineManager;
import kz.kaznaru.fim.desktop.bootstrap.DesktopServiceContext;
import kz.kaznaru.fim.desktop.navigation.DisposableScreenController;
import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.VBox;

import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/** Displays baseline status and supports safe initial baseline creation. */
public final class BaselineManagementController implements DisposableScreenController {

    private final DesktopServiceContext serviceContext;

    @FXML
    private Label statusBadge;
    @FXML
    private Label baselinePathValue;
    @FXML
    private Label backupStatusValue;
    @FXML
    private Label backupPathValue;
    @FXML
    private Label protectedFilesValue;
    @FXML
    private Label monitoredDirectoryValue;
    @FXML
    private Label recoveryInfo;
    @FXML
    private Label loadingLabel;
    @FXML
    private Label errorLabel;
    @FXML
    private ProgressIndicator loadingIndicator;
    @FXML
    private Button refreshButton;
    @FXML
    private Button createBaselineButton;
    @FXML
    private Label baselineExistsInfo;
    @FXML
    private Label creationInfo;
    @FXML
    private VBox statusDetails;

    private BackgroundTaskService.TaskHandle<BaselineStatus> activeTask;
    private BackgroundTaskService.TaskHandle<BaselineCreationResult> activeCreationTask;
    private long queryGeneration;
    private long creationGeneration;
    private boolean hasLoadedStatus;
    private boolean creationAllowed;
    private boolean creating;
    private volatile boolean disposed;

    public BaselineManagementController(DesktopServiceContext serviceContext) {
        this.serviceContext = Objects.requireNonNull(serviceContext, "serviceContext");
    }

    @FXML
    private void initialize() {
        createBaselineButton.setTooltip(new Tooltip(
                "Create Initial Baseline is available only when neither the primary baseline "
                        + "nor its backup exists. Existing baseline files are protected "
                        + "from overwrite."));
        refreshStatus();
    }

    @FXML
    private void refreshStatus() {
        if (disposed || creating) {
            return;
        }

        long generation = ++queryGeneration;
        if (activeTask != null && !activeTask.isDone()) {
            activeTask.cancel();
        }

        setLoading(true);
        errorLabel.setVisible(false);
        errorLabel.setManaged(false);
        creationInfo.setVisible(false);
        creationInfo.setManaged(false);
        activeTask = serviceContext.backgroundTaskService()
                .submit(serviceContext::baselineStatus);
        activeTask.completion().whenComplete((status, failure) ->
                runOnFxThread(() -> finishStatusQuery(generation, status, failure)));
    }

    @FXML
    private void createInitialBaseline() {
        if (disposed || creating) {
            return;
        }
        if (!creationAllowed) {
            showErrorMessage("A baseline or backup already exists. Refresh the status and "
                    + "resolve the existing baseline before creating another.");
            return;
        }

        Path monitoredDirectory = serviceContext.configuration().monitoredDirectory();
        Alert confirmation = new Alert(Alert.AlertType.CONFIRMATION);
        confirmation.setTitle("Create Initial Baseline");
        confirmation.setHeaderText("Create a trusted baseline?");
        confirmation.setContentText(
                "SHA-256 hashes will be recorded for files under:\n\n"
                        + monitoredDirectory.toAbsolutePath().normalize()
                        + "\n\nThis action is available only when neither the primary "
                        + "baseline nor its backup exists.");
        confirmation.getDialogPane().getStyleClass().add("confirmation-dialog");
        var stylesheet = BaselineManagementController.class.getResource(
                "/kz/kaznaru/fim/desktop/css/fim-sentinel.css");
        if (stylesheet != null) {
            confirmation.getDialogPane().getStylesheets().add(stylesheet.toExternalForm());
        }
        if (confirmation.showAndWait().filter(ButtonType.OK::equals).isEmpty()) {
            return;
        }

        creating = true;
        creationAllowed = false;
        long generation = ++creationGeneration;
        setLoading(true);
        errorLabel.setVisible(false);
        errorLabel.setManaged(false);
        creationInfo.setVisible(false);
        creationInfo.setManaged(false);
        activeCreationTask = serviceContext.createInitialBaselineAsync();
        activeCreationTask.completion().whenComplete((result, failure) ->
                runOnFxThread(() -> finishBaselineCreation(generation, result, failure)));
    }

    @Override
    public void dispose() {
        if (disposed) {
            return;
        }
        disposed = true;
        queryGeneration++;
        if (activeTask != null && !activeTask.isDone()) {
            activeTask.cancel();
        }
        activeTask = null;
        creationGeneration++;
        activeCreationTask = null;
    }

    private void finishStatusQuery(
            long generation,
            BaselineStatus status,
            Throwable failure) {
        if (disposed || generation != queryGeneration) {
            return;
        }
        activeTask = null;
        setLoading(false);

        if (failure != null) {
            showError("Could not retrieve baseline status: ", failure);
            return;
        }

        render(status);
        hasLoadedStatus = true;
    }

    private void finishBaselineCreation(
            long generation,
            BaselineCreationResult result,
            Throwable failure) {
        if (disposed || generation != creationGeneration) {
            return;
        }
        activeCreationTask = null;
        creating = false;
        setLoading(false);

        if (failure != null) {
            showError("Could not create baseline: ", failure);
            errorLabel.setText(errorLabel.getText() + " Refresh status before retrying.");
            return;
        }

        render(result.status());
        hasLoadedStatus = true;
        if (result.cleanupWarnings().isEmpty()) {
            creationInfo.setText("Baseline created successfully.");
        } else {
            creationInfo.setText("Baseline created, but cleanup needs attention: "
                    + String.join("; ", result.cleanupWarnings()));
        }
        creationInfo.setVisible(true);
        creationInfo.setManaged(true);
    }

    private void render(BaselineStatus status) {
        statusBadge.setText(status.state().name());
        statusBadge.getStyleClass().removeAll(
                "baseline-status-loading",
                "baseline-status-not-created",
                "baseline-status-active",
                "baseline-status-recovered");
        statusBadge.getStyleClass().add(switch (status.state()) {
            case NOT_CREATED -> "baseline-status-not-created";
            case ACTIVE -> "baseline-status-active";
            case RECOVERED -> "baseline-status-recovered";
        });

        baselinePathValue.setText(status.baselineFile().toString());
        baselinePathValue.setTooltip(new Tooltip(status.baselineFile().toString()));
        backupStatusValue.setText(status.backupFileExists() ? "Present" : "Not present");
        Path backupFile = status.baselineFile().resolveSibling(
                status.baselineFile().getFileName() + BaselineManager.BACKUP_SUFFIX);
        backupPathValue.setText(backupFile.toString());
        backupPathValue.setTooltip(new Tooltip(backupFile.toString()));
        protectedFilesValue.setText(Integer.toString(status.entryCount()));
        monitoredDirectoryValue.setText(status.monitoredDirectory().toString());
        monitoredDirectoryValue.setTooltip(
                new Tooltip(status.monitoredDirectory().toString()));

        recoveryInfo.setVisible(status.recoveredFromBackup());
        recoveryInfo.setManaged(status.recoveredFromBackup());
        statusDetails.setVisible(true);
        statusDetails.setManaged(true);
        creationAllowed = status.state() == BaselineStatus.State.NOT_CREATED
                && !status.primaryFileExists()
                && !status.backupFileExists();
        boolean baselineArtifactExists = status.primaryFileExists()
                || status.backupFileExists();
        baselineExistsInfo.setVisible(baselineArtifactExists);
        baselineExistsInfo.setManaged(baselineArtifactExists);
        updateActionButtons();
    }

    private void showError(String prefix, Throwable failure) {
        showErrorMessage(prefix + describeFailure(failure));
    }

    private void showErrorMessage(String message) {
        errorLabel.setText(message);
        errorLabel.setVisible(true);
        errorLabel.setManaged(true);
        if (!hasLoadedStatus) {
            statusBadge.setText("Unavailable");
            statusBadge.getStyleClass().removeAll(
                    "baseline-status-loading",
                    "baseline-status-not-created",
                    "baseline-status-active",
                    "baseline-status-recovered");
            statusBadge.getStyleClass().add("baseline-status-loading");
        }
    }

    private void setLoading(boolean loading) {
        loadingIndicator.setVisible(loading);
        loadingIndicator.setManaged(loading);
        loadingLabel.setText(creating
                ? "Creating initial baseline..."
                : hasLoadedStatus
                        ? "Refreshing baseline status..."
                        : "Loading baseline status...");
        loadingLabel.setVisible(loading);
        loadingLabel.setManaged(loading);
        updateActionButtons(loading);
    }

    private void updateActionButtons() {
        updateActionButtons(false);
    }

    private void updateActionButtons(boolean loading) {
        refreshButton.setDisable(disposed || loading || creating);
        createBaselineButton.setDisable(
                disposed || loading || creating || !creationAllowed);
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
