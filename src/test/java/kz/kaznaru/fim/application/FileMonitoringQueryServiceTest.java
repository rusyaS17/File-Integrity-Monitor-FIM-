package kz.kaznaru.fim.application;

import kz.kaznaru.fim.database.FileEventRecord;
import kz.kaznaru.fim.desktop.bootstrap.DesktopServiceContext;
import kz.kaznaru.fim.model.FileStatus;
import kz.kaznaru.fim.model.EventType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class FileMonitoringQueryServiceTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void returnsConfiguredRootCurrentFileCountAndPersistedRecentEvents() throws Exception {
        ApplicationConfiguration configuration = configuration();
        Files.createDirectories(configuration.monitoredDirectory());
        Files.writeString(configuration.monitoredDirectory().resolve("sample.txt"), "content");

        try (DesktopServiceContext context = new DesktopServiceContext(configuration)) {
            context.scanAsync().completion().toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);

            FileMonitoringSnapshot snapshot = context.queryFileMonitoringAsync(10)
                    .completion().toCompletableFuture().get(5, TimeUnit.SECONDS);

            assertEquals(FileMonitoringSnapshot.Status.STOPPED, snapshot.status());
            assertEquals(configuration.monitoredDirectory().toAbsolutePath().normalize(),
                    snapshot.monitoredDirectory());
            assertEquals(1, snapshot.processedFileCount());
            assertEquals(1, snapshot.recentEvents().size());
            FileEventRecord event = snapshot.recentEvents().get(0);
            assertEquals(EventType.NEW, event.eventType());
            assertTrue(event.filePath().endsWith("sample.txt"));
        }
    }

    @Test
    void reportsRunningAndStoppedFromTheExistingMonitoringService() throws Exception {
        ApplicationConfiguration configuration = configuration();
        try (DesktopServiceContext context = new DesktopServiceContext(configuration)) {
            context.startMonitoringAsync().completion().toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);

            FileMonitoringSnapshot running = context.queryFileMonitoringAsync(10)
                    .completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(FileMonitoringSnapshot.Status.RUNNING, running.status());

            context.stopMonitoringAsync().completion().toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);
            FileMonitoringSnapshot stopped = context.queryFileMonitoringAsync(10)
                    .completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(FileMonitoringSnapshot.Status.STOPPED, stopped.status());
        }
    }

    private ApplicationConfiguration configuration() {
        return ApplicationConfiguration.forDirectory(
                temporaryDirectory, Duration.ofMillis(80), Duration.ofSeconds(5));
    }
}
