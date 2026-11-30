package kz.kaznaru.fim.application;

import java.nio.file.Path;
import java.util.Objects;

/** Immutable, read-only summary of application settings and runtime status. */
public record SettingsSnapshot(
        Path monitoredDirectory,
        Path baselinePath,
        Path backupPath,
        Path databasePath,
        String apiAddress,
        int apiPort,
        String javaVersion,
        String applicationVersion,
        MonitoringStatus monitoringStatus,
        BaselineStatus baselineStatus) {

    public SettingsSnapshot {
        monitoredDirectory = normalize(monitoredDirectory, "monitoredDirectory");
        baselinePath = normalize(baselinePath, "baselinePath");
        backupPath = normalize(backupPath, "backupPath");
        databasePath = normalize(databasePath, "databasePath");
        apiAddress = Objects.requireNonNull(apiAddress, "apiAddress");
        javaVersion = Objects.requireNonNull(javaVersion, "javaVersion");
        applicationVersion = Objects.requireNonNull(applicationVersion, "applicationVersion");
        monitoringStatus = Objects.requireNonNull(monitoringStatus, "monitoringStatus");
        baselineStatus = Objects.requireNonNull(baselineStatus, "baselineStatus");
        if (apiPort < 0 || apiPort > 65535) {
            throw new IllegalArgumentException("API port must be between 0 and 65535");
        }
    }

    private static Path normalize(Path path, String name) {
        return Objects.requireNonNull(path, name).toAbsolutePath().normalize();
    }

    public enum MonitoringStatus { RUNNING, STOPPED, ERROR }
}
