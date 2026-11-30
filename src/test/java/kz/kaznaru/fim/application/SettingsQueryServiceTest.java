package kz.kaznaru.fim.application;

import kz.kaznaru.fim.desktop.bootstrap.DesktopServiceContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class SettingsQueryServiceTest {

    @TempDir Path temporaryDirectory;

    @Test
    void reportsConfiguredPathsRuntimeVersionsAndReadOnlyStatuses() throws Exception {
        ApplicationConfiguration configuration = ApplicationConfiguration.forDirectory(
                temporaryDirectory, Duration.ofMillis(100), Duration.ofSeconds(5), 0);
        try (DesktopServiceContext context = new DesktopServiceContext(configuration)) {
            SettingsSnapshot settings = context.settingsQueryService().query();

            assertEquals(configuration.monitoredDirectory(), settings.monitoredDirectory());
            assertEquals(configuration.baselineFile(), settings.baselinePath());
            assertEquals(configuration.baselineFile().resolveSibling(
                    configuration.baselineFile().getFileName()
                            + kz.kaznaru.fim.core.BaselineManager.BACKUP_SUFFIX),
                    settings.backupPath());
            assertEquals(configuration.databaseFile(), settings.databasePath());
            assertEquals("127.0.0.1", settings.apiAddress());
            assertEquals(0, settings.apiPort());
            assertEquals(System.getProperty("java.version"), settings.javaVersion());
            assertEquals("1.0.0-SNAPSHOT", settings.applicationVersion());
            assertEquals(SettingsSnapshot.MonitoringStatus.STOPPED,
                    settings.monitoringStatus());
            assertEquals(BaselineStatus.State.NOT_CREATED,
                    settings.baselineStatus().state());
        }
    }
}
