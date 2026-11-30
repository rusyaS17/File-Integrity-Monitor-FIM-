package kz.kaznaru.fim.desktop.controller;

import kz.kaznaru.fim.application.BaselineStatus;
import kz.kaznaru.fim.application.SettingsSnapshot;
import kz.kaznaru.fim.desktop.bootstrap.DesktopServiceContext;
import javafx.fxml.FXML;
import javafx.scene.control.Label;

import java.util.Objects;

/** Presents a read-only view of configured paths and current runtime state. */
public final class SettingsController {

    private final DesktopServiceContext serviceContext;

    @FXML private Label monitoredDirectoryValue;
    @FXML private Label baselinePathValue;
    @FXML private Label backupPathValue;
    @FXML private Label databasePathValue;
    @FXML private Label apiAddressValue;
    @FXML private Label apiPortValue;
    @FXML private Label javaVersionValue;
    @FXML private Label applicationVersionValue;
    @FXML private Label monitoringStatusValue;
    @FXML private Label baselineStatusValue;
    @FXML private Label baselineDetailValue;

    public SettingsController(DesktopServiceContext serviceContext) {
        this.serviceContext = Objects.requireNonNull(serviceContext, "serviceContext");
    }

    @FXML
    private void initialize() {
        refresh();
    }

    @FXML
    private void refresh() {
        SettingsSnapshot settings = serviceContext.settingsQueryService().query();
        monitoredDirectoryValue.setText(settings.monitoredDirectory().toString());
        baselinePathValue.setText(settings.baselinePath().toString());
        backupPathValue.setText(settings.backupPath().toString());
        databasePathValue.setText(settings.databasePath().toString());
        apiAddressValue.setText(settings.apiAddress());
        apiPortValue.setText(Integer.toString(settings.apiPort()));
        javaVersionValue.setText(settings.javaVersion());
        applicationVersionValue.setText(settings.applicationVersion());
        monitoringStatusValue.setText(settings.monitoringStatus().name());
        BaselineStatus baseline = settings.baselineStatus();
        baselineStatusValue.setText(baseline.state().name());
        baselineDetailValue.setText(baseline.entryCount() + " entries · backup "
                + (baseline.backupFileExists() ? "available" : "not present"));
        monitoringStatusValue.getStyleClass().removeAll(
                "settings-state-running", "settings-state-stopped", "settings-state-error");
        monitoringStatusValue.getStyleClass().add(switch (settings.monitoringStatus()) {
            case RUNNING -> "settings-state-running";
            case STOPPED -> "settings-state-stopped";
            case ERROR -> "settings-state-error";
        });
    }
}
