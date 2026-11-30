package kz.kaznaru.fim.application;

import kz.kaznaru.fim.api.LocalApiServer;

import java.util.Objects;
import java.util.function.IntSupplier;

/** Reads configured paths and current runtime state without changing either. */
public final class SettingsQueryService {

    private final ApplicationConfiguration configuration;
    private final MonitoringService monitoringService;
    private final BaselineStatusQueryService baselineStatusQueryService;
    private final IntSupplier apiPort;

    public SettingsQueryService(
            ApplicationConfiguration configuration,
            MonitoringService monitoringService,
            BaselineStatusQueryService baselineStatusQueryService,
            IntSupplier apiPort) {
        this.configuration = Objects.requireNonNull(configuration, "configuration");
        this.monitoringService = Objects.requireNonNull(monitoringService, "monitoringService");
        this.baselineStatusQueryService = Objects.requireNonNull(
                baselineStatusQueryService, "baselineStatusQueryService");
        this.apiPort = Objects.requireNonNull(apiPort, "apiPort");
    }

    public SettingsSnapshot query() {
        SettingsSnapshot.MonitoringStatus status = monitoringService.lastFailure() != null
                ? SettingsSnapshot.MonitoringStatus.ERROR
                : monitoringService.isRunning()
                        ? SettingsSnapshot.MonitoringStatus.RUNNING
                        : SettingsSnapshot.MonitoringStatus.STOPPED;
        String version = SettingsQueryService.class.getPackage().getImplementationVersion();
        if (version == null || version.isBlank()) {
            version = "1.0.0-SNAPSHOT";
        }
        return new SettingsSnapshot(
                configuration.monitoredDirectory(),
                configuration.baselineFile(),
                configuration.baselineFile().resolveSibling(
                        configuration.baselineFile().getFileName()
                                + kz.kaznaru.fim.core.BaselineManager.BACKUP_SUFFIX),
                configuration.databaseFile(),
                LocalApiServer.LOOPBACK_ADDRESS,
                apiPort.getAsInt(),
                System.getProperty("java.version"),
                version,
                status,
                baselineStatusQueryService.query());
    }
}
