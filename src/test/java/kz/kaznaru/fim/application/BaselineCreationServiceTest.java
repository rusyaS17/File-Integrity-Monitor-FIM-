package kz.kaznaru.fim.application;

import kz.kaznaru.fim.core.BaselineManager;
import kz.kaznaru.fim.core.BaselineSnapshot;
import kz.kaznaru.fim.core.HashCalculator;
import kz.kaznaru.fim.security.BaselineHmacService;
import kz.kaznaru.fim.security.BaselineKeyStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class BaselineCreationServiceTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void createsInitialBaselineAndReturnsCurrentStatus() throws Exception {
        ApplicationConfiguration configuration = configuration();
        Files.createDirectories(configuration.monitoredDirectory());
        Path monitoredFile = configuration.monitoredDirectory().resolve("sample.txt");
        Files.writeString(monitoredFile, "trusted content");
        BaselineManager manager = new BaselineManager();

        BaselineCreationResult result =
                service(configuration, manager).createInitialBaseline();

        assertEquals(BaselineStatus.State.ACTIVE, result.status().state());
        assertTrue(result.status().primaryFileExists());
        assertFalse(result.status().backupFileExists());
        assertEquals(1, result.status().entryCount());
        assertEquals(new HashCalculator().calculateSHA256(monitoredFile),
                manager.getBaselineEntries().get(monitoredFile.toAbsolutePath()
                        .normalize().toString()));
        assertTrue(Files.readString(configuration.baselineFile())
                .startsWith(BaselineManager.VERSION_HEADER + System.lineSeparator()));
        assertEquals(BaselineHmacService.State.VERIFIED,
                hmacService().verify(configuration.baselineFile()).state());
        assertTrue(result.cleanupWarnings().isEmpty());
    }

    @Test
    void refusesToOverwriteExistingPrimary() throws Exception {
        ApplicationConfiguration configuration = configuration();
        Files.createDirectories(configuration.monitoredDirectory());
        BaselineManager writer = new BaselineManager();
        writer.createBaseline(configuration.monitoredDirectory());
        writer.saveBaselineToFile(configuration.baselineFile());
        byte[] primaryBefore = Files.readAllBytes(configuration.baselineFile());

        IOException exception = assertThrows(IOException.class,
                () -> service(configuration, new BaselineManager())
                        .createInitialBaseline());

        assertTrue(exception.getMessage().contains(configuration.baselineFile().toString()));
        assertArrayEquals(primaryBefore, Files.readAllBytes(configuration.baselineFile()));
        assertFalse(Files.exists(configuration.baselineFile()
                .resolveSibling("baseline.txt.bak")));
    }

    @Test
    void refusesToCreatePrimaryWhenOnlyBackupExists() throws Exception {
        ApplicationConfiguration configuration = configuration();
        Files.createDirectories(configuration.monitoredDirectory());
        Path backupFile = configuration.baselineFile().resolveSibling("baseline.txt.bak");
        byte[] backupBytes = (BaselineManager.VERSION_HEADER + System.lineSeparator())
                .getBytes(StandardCharsets.UTF_8);
        Files.write(backupFile, backupBytes);

        IOException exception = assertThrows(IOException.class,
                () -> service(configuration, new BaselineManager())
                        .createInitialBaseline());

        assertTrue(exception.getMessage().contains(backupFile.toString()));
        assertFalse(Files.exists(configuration.baselineFile()));
        assertArrayEquals(backupBytes, Files.readAllBytes(backupFile));
    }

    @Test
    void preparationFailureLeavesManagerAndBaselineFilesUnchanged() throws Exception {
        ApplicationConfiguration configuration = configuration();
        Files.createDirectories(configuration.applicationDirectory());
        Files.writeString(configuration.monitoredDirectory(), "not a directory");
        BaselineManager manager = new BaselineManager();

        assertThrows(IOException.class,
                () -> service(configuration, manager)
                        .createInitialBaseline());

        assertTrue(manager.getBaselineEntries().isEmpty());
        assertFalse(Files.exists(configuration.baselineFile()));
        assertFalse(Files.exists(configuration.baselineFile()
                .resolveSibling("baseline.txt.bak")));
    }

    @Test
    void preparationFailureReopensTheRuntimeCoordinator() throws Exception {
        ApplicationConfiguration configuration = configuration();
        Files.createDirectories(configuration.applicationDirectory());
        Files.writeString(configuration.monitoredDirectory(), "not a directory");
        BaselineRuntimeCoordinator coordinator = new BaselineRuntimeCoordinator(
                new BaselineSnapshot(
                        configuration.monitoredDirectory(), java.util.Map.of()));
        BaselineCreationService service = new BaselineCreationService(
                configuration, new BaselineManager(), coordinator, null,
                hmacService(), null);

        assertThrows(IOException.class, service::createInitialBaseline);

        assertEquals(BaselineRuntimeCoordinator.MaintenanceState.OPEN,
                coordinator.maintenanceState());
        try (BaselineRuntimeCoordinator.OperationLease ignored =
                     coordinator.acquireOperation()) {
            assertEquals(1, coordinator.activeOperationCount());
        }
        assertEquals(0, coordinator.activeOperationCount());
    }

    private ApplicationConfiguration configuration() {
        return ApplicationConfiguration.forDirectory(temporaryDirectory.resolve("application"));
    }

    private BaselineCreationService service(
            ApplicationConfiguration configuration, BaselineManager manager) {
        return new BaselineCreationService(configuration, manager,
                new BaselineRuntimeCoordinator(new BaselineSnapshot(
                        configuration.monitoredDirectory(), java.util.Map.of())),
                null, hmacService(), null);
    }

    private BaselineHmacService hmacService() {
        return new BaselineHmacService(new BaselineKeyStore(
                temporaryDirectory.resolve("test-secrets").resolve("baseline-hmac.key")));
    }
}
