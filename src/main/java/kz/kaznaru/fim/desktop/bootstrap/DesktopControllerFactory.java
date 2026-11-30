package kz.kaznaru.fim.desktop.bootstrap;

import kz.kaznaru.fim.desktop.controller.BaselineManagementController;
import kz.kaznaru.fim.desktop.controller.BackupRecoveryController;
import kz.kaznaru.fim.desktop.controller.DashboardController;
import kz.kaznaru.fim.desktop.controller.EventHistoryController;
import kz.kaznaru.fim.desktop.controller.FileMonitoringController;
import kz.kaznaru.fim.desktop.controller.FileScannerController;
import kz.kaznaru.fim.desktop.controller.SettingsController;

import java.util.Objects;

/** Creates FXML screen controllers with the shared desktop service context. */
public final class DesktopControllerFactory {

    private final DesktopServiceContext serviceContext;
    private final Runnable monitoringStateChanged;

    public DesktopControllerFactory(
            DesktopServiceContext serviceContext,
            Runnable monitoringStateChanged) {
        this.serviceContext = Objects.requireNonNull(serviceContext, "serviceContext");
        this.monitoringStateChanged = Objects.requireNonNull(
                monitoringStateChanged, "monitoringStateChanged");
    }

    public Object create(Class<?> controllerType) {
        Objects.requireNonNull(controllerType, "controllerType");
        if (controllerType == DashboardController.class) {
            return new DashboardController(serviceContext, monitoringStateChanged);
        }
        if (controllerType == FileScannerController.class) {
            return new FileScannerController(serviceContext);
        }
        if (controllerType == FileMonitoringController.class) {
            return new FileMonitoringController(serviceContext, monitoringStateChanged);
        }
        if (controllerType == EventHistoryController.class) {
            return new EventHistoryController(serviceContext);
        }
        if (controllerType == BaselineManagementController.class) {
            return new BaselineManagementController(serviceContext);
        }
        if (controllerType == BackupRecoveryController.class) {
            return new BackupRecoveryController(serviceContext);
        }
        if (controllerType == SettingsController.class) {
            return new SettingsController(serviceContext);
        }
        throw new IllegalArgumentException(
                "Unsupported desktop screen controller: " + controllerType.getName());
    }
}
