package kz.kaznaru.fim.desktop.controller;

import kz.kaznaru.fim.application.BackgroundTaskService;
import kz.kaznaru.fim.application.BaselineCreationResult;
import kz.kaznaru.fim.application.BaselineStatus;
import kz.kaznaru.fim.application.BaselineUpdatePreview;
import kz.kaznaru.fim.application.BaselineUpdateResult;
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
    private Button migrateBaselineButton;
    @FXML
    private Button updateBaselineButton;
    @FXML
    private Label baselineExistsInfo;
    @FXML
    private Label creationInfo;
    @FXML
    private Label integrityInfo;
    @FXML
    private VBox statusDetails;

    private BackgroundTaskService.TaskHandle<BaselineStatus> activeTask;
    private BackgroundTaskService.TaskHandle<BaselineCreationResult> activeCreationTask;
    private BackgroundTaskService.TaskHandle<BaselineCreationResult> activeMigrationTask;
    private BackgroundTaskService.TaskHandle<BaselineUpdatePreview> activePreviewTask;
    private BackgroundTaskService.TaskHandle<BaselineUpdateResult> activeUpdateTask;
    private long queryGeneration;
    private long creationGeneration;
    private boolean hasLoadedStatus;
    private boolean creationAllowed;
    private boolean creating;
    private boolean migrating;
    private boolean updating;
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
        migrateBaselineButton.setTooltip(new Tooltip(
                "Sign an existing unsigned Baseline only after independently confirming that "
                        + "its contents are trusted."));
        updateBaselineButton.setTooltip(new Tooltip(
                "Replace the verified Baseline with the current files under monitored/. "
                        + "The complete file list and SHA-256 values are shown for review first. "
                        + "The existing Baseline and signature are preserved for recovery."));
        refreshStatus();
    }

    @FXML
    private void refreshStatus() {
        if (disposed || creating || migrating || updating) {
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

    @FXML
    private void migrateUnsignedBaseline() {
        if (disposed || creating || migrating || !migrateBaselineButton.isVisible()) {
            return;
        }
        Alert confirmation = new Alert(Alert.AlertType.CONFIRMATION);
        confirmation.setTitle("Authenticate Existing Baseline");
        confirmation.setHeaderText("Sign the current Baseline without changing it?");
        confirmation.setContentText(
                "The current baseline.txt bytes will be authenticated as they are. Signing "
                        + "cannot establish whether its hashes were already changed. Proceed "
                        + "only after independently confirming that this Baseline is trusted.\n\n"
                        + serviceContext.configuration().baselineFile());
        confirmation.getDialogPane().getStyleClass().add("confirmation-dialog");
        var stylesheet = BaselineManagementController.class.getResource(
                "/kz/kaznaru/fim/desktop/css/fim-sentinel.css");
        if (stylesheet != null) {
            confirmation.getDialogPane().getStylesheets().add(stylesheet.toExternalForm());
        }
        if (confirmation.showAndWait().filter(ButtonType.OK::equals).isEmpty()) {
            return;
        }

        migrating = true;
        creationAllowed = false;
        long generation = ++creationGeneration;
        setLoading(true);
        errorLabel.setVisible(false);
        errorLabel.setManaged(false);
        creationInfo.setVisible(false);
        creationInfo.setManaged(false);
        activeMigrationTask = serviceContext.migrateUnsignedBaselineAsync();
        activeMigrationTask.completion().whenComplete((result, failure) ->
                runOnFxThread(() -> finishBaselineMigration(generation, result, failure)));
    }

    @FXML
    private void updateTrustedBaseline() {
        if (disposed || creating || migrating || updating
                || !updateBaselineButton.isVisible()) {
            return;
        }
        updating = true;
        setLoading(true);
        errorLabel.setVisible(false);
        errorLabel.setManaged(false);
        creationInfo.setVisible(false);
        creationInfo.setManaged(false);
        activePreviewTask = serviceContext.prepareBaselineUpdateAsync();
        activePreviewTask.completion().whenComplete((review, failure) ->
                runOnFxThread(() -> finishBaselineUpdatePreview(review, failure)));
    }

    private void finishBaselineUpdatePreview(BaselineUpdatePreview review, Throwable failure) {
        activePreviewTask = null;
        if (disposed) {
            updating = false;
            return;
        }
        if (failure != null) {
            updating = false;
            setLoading(false);
            showError("Could not prepare Baseline review: ", failure);
            return;
        }

        StringBuilder reviewText = new StringBuilder(
                "The following current files and SHA-256 hashes will become trusted. "
                        + "This replaces the existing signed Baseline after preserving its "
                        + "Baseline and HMAC files for recovery.\n\n");
        review.snapshot().entries().entrySet().stream()
                .sorted(java.util.Map.Entry.comparingByKey(String.CASE_INSENSITIVE_ORDER))
                .forEach(entry -> reviewText.append(entry.getKey())
                        .append("\nSHA-256: ").append(entry.getValue()).append("\n\n"));
        if (review.snapshot().entries().isEmpty()) {
            reviewText.append("No regular files were found under the monitored directory.\n\n");
        }
        reviewText.append("Monitored directory: ")
                .append(review.snapshot().monitoredRoot())
                .append("\nFiles: ").append(review.snapshot().entryCount());

        Alert confirmation = new Alert(Alert.AlertType.CONFIRMATION);
        confirmation.setTitle("Update Trusted Baseline");
        confirmation.setHeaderText("Review the complete Baseline replacement");
        confirmation.setContentText(reviewText.toString());
        confirmation.getDialogPane().getStyleClass().add("confirmation-dialog");
        confirmation.getDialogPane().setPrefWidth(760.0);
        var stylesheet = BaselineManagementController.class.getResource(
                "/kz/kaznaru/fim/desktop/css/fim-sentinel.css");
        if (stylesheet != null) {
            confirmation.getDialogPane().getStylesheets().add(stylesheet.toExternalForm());
        }
        if (confirmation.showAndWait().filter(ButtonType.OK::equals).isEmpty()) {
            updating = false;
            setLoading(false);
            return;
        }

        loadingLabel.setText("Updating and signing Baseline...");
        activeUpdateTask = serviceContext.updateBaselineAsync(review);
        activeUpdateTask.completion().whenComplete((result, updateFailure) ->
                runOnFxThread(() -> finishBaselineUpdate(result, updateFailure)));
    }

    private void finishBaselineUpdate(BaselineUpdateResult result, Throwable failure) {
        activeUpdateTask = null;
        if (disposed) {
            updating = false;
            return;
        }
        updating = false;
        setLoading(false);
        if (failure != null) {
            showError("Could not update the signed Baseline: ", failure);
            return;
        }

        render(result.status());
        hasLoadedStatus = true;
        String message = "Baseline updated and HMAC verified. Previous signed state preserved at: "
                + result.recoveryArchive();
        if (!result.cleanupWarnings().isEmpty()) {
            message += " Attention: " + String.join("; ", result.cleanupWarnings());
        }
        creationInfo.setText(message);
        creationInfo.setVisible(true);
        creationInfo.setManaged(true);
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
        if (activeMigrationTask != null && !activeMigrationTask.isDone()) {
            activeMigrationTask.cancel();
        }
        activeMigrationTask = null;
        if (activePreviewTask != null && !activePreviewTask.isDone()) {
            activePreviewTask.cancel();
        }
        activePreviewTask = null;
        // An approved update is a transaction and must be allowed to finish if the screen closes.
        activeUpdateTask = null;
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

    private void finishBaselineMigration(
            long generation,
            BaselineCreationResult result,
            Throwable failure) {
        if (disposed || generation != creationGeneration) {
            return;
        }
        activeMigrationTask = null;
        migrating = false;
        setLoading(false);
        if (failure != null) {
            showError("Could not authenticate the existing Baseline: ", failure);
            return;
        }

        render(result.status());
        hasLoadedStatus = true;
        creationInfo.setText(result.cleanupWarnings().isEmpty()
                ? "Baseline authenticated; baseline.txt was not changed."
                : "Baseline authenticated, but cleanup needs attention: "
                        + String.join("; ", result.cleanupWarnings()));
        creationInfo.setVisible(true);
        creationInfo.setManaged(true);
    }

    private void render(BaselineStatus status) {
        statusBadge.setText(status.state().name());
        statusBadge.getStyleClass().removeAll(
                "baseline-status-loading",
                "baseline-status-not-created",
                "baseline-status-active",
                "baseline-status-recovered",
                "baseline-status-legacy-unverified",
                "baseline-status-integrity-error");
        statusBadge.getStyleClass().add(switch (status.state()) {
            case NOT_CREATED -> "baseline-status-not-created";
            case ACTIVE -> "baseline-status-active";
            case RECOVERED -> "baseline-status-recovered";
            case LEGACY_UNVERIFIED -> "baseline-status-legacy-unverified";
            case INTEGRITY_ERROR -> "baseline-status-integrity-error";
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
        boolean integrityIssue = status.state() == BaselineStatus.State.LEGACY_UNVERIFIED
                || status.state() == BaselineStatus.State.INTEGRITY_ERROR;
        integrityInfo.setText(status.integrityMessage().isBlank()
                ? "Baseline authentication has not been verified. Trusted file checks are blocked."
                : status.integrityMessage() + " Trusted file checks are blocked.");
        integrityInfo.setVisible(integrityIssue);
        integrityInfo.setManaged(integrityIssue);
        statusDetails.setVisible(true);
        statusDetails.setManaged(true);
        creationAllowed = status.state() == BaselineStatus.State.NOT_CREATED
                && !status.primaryFileExists()
                && !status.backupFileExists();
        boolean baselineArtifactExists = status.primaryFileExists()
                || status.backupFileExists();
        baselineExistsInfo.setVisible(baselineArtifactExists);
        baselineExistsInfo.setManaged(baselineArtifactExists);
        boolean legacyUnsigned = status.state() == BaselineStatus.State.LEGACY_UNVERIFIED;
        migrateBaselineButton.setVisible(legacyUnsigned);
        migrateBaselineButton.setManaged(legacyUnsigned);
        boolean authenticatedBaseline = status.state() == BaselineStatus.State.ACTIVE;
        updateBaselineButton.setVisible(authenticatedBaseline);
        updateBaselineButton.setManaged(authenticatedBaseline);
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
                    "baseline-status-recovered",
                    "baseline-status-legacy-unverified",
                    "baseline-status-integrity-error");
            statusBadge.getStyleClass().add("baseline-status-loading");
        }
    }

    private void setLoading(boolean loading) {
        loadingIndicator.setVisible(loading);
        loadingIndicator.setManaged(loading);
        loadingLabel.setText(updating
                ? "Reviewing or updating Baseline..."
                : creating
                ? "Creating initial baseline..."
                : migrating
                        ? "Authenticating existing baseline..."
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
        refreshButton.setDisable(disposed || loading || creating || migrating || updating);
        createBaselineButton.setDisable(
                disposed || loading || creating || migrating || updating || !creationAllowed);
        migrateBaselineButton.setDisable(
                disposed || loading || creating || migrating || updating
                        || !migrateBaselineButton.isVisible());
        updateBaselineButton.setDisable(
                disposed || loading || creating || migrating || updating
                        || !updateBaselineButton.isVisible());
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
