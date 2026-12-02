package kz.kaznaru.fim.application;

import kz.kaznaru.fim.core.BaselineManager;
import kz.kaznaru.fim.core.BaselineSnapshot;
import kz.kaznaru.fim.core.HashCalculator;
import kz.kaznaru.fim.security.BaselineHmacService;
import kz.kaznaru.fim.security.BaselineKeyStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class BaselineUpdateServiceTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void updatesOnlyAfterReviewAndPreservesPreviousSignedBaseline() throws Exception {
        Fixture fixture = signedFixture();
        Path baseline = fixture.configuration().baselineFile();
        byte[] previousBaseline = Files.readAllBytes(baseline);
        byte[] previousSignature = Files.readAllBytes(
                fixture.hmacService().signatureFile(baseline));

        Files.writeString(fixture.monitored().resolve("trusted.txt"), "reviewed update");
        Files.writeString(fixture.monitored().resolve("second.txt"), "new trusted file");
        BaselineUpdateService service = fixture.service();
        BaselineUpdatePreview preview = service.prepareReview();
        assertEquals(2, preview.snapshot().entryCount());
        assertEquals(new HashCalculator().calculateSHA256(
                        fixture.monitored().resolve("trusted.txt")),
                preview.snapshot().entries().get(
                        fixture.monitored().resolve("trusted.txt").toAbsolutePath()
                                .normalize().toString()));

        BaselineUpdateResult result = service.update(preview);

        assertEquals(BaselineStatus.State.ACTIVE, result.status().state());
        assertEquals(2, result.status().entryCount());
        assertTrue(result.cleanupWarnings().isEmpty());
        assertEquals(BaselineHmacService.State.VERIFIED,
                fixture.hmacService().verify(baseline).state());
        assertEquals(preview.snapshot().entries(), fixture.manager().getBaselineEntries());
        assertEquals(preview.snapshot(), fixture.coordinator().snapshot());
        assertFalse(Arrays.equals(previousBaseline, Files.readAllBytes(baseline)));

        Path baselineBackup = baseline.resolveSibling(
                baseline.getFileName() + BaselineManager.BACKUP_SUFFIX);
        Path signatureBackup = fixture.hmacService().signatureFile(baselineBackup);
        assertArrayEquals(previousBaseline, Files.readAllBytes(baselineBackup));
        assertArrayEquals(previousSignature, Files.readAllBytes(signatureBackup));
        assertEquals(BaselineHmacService.State.VERIFIED,
                fixture.hmacService().verify(baselineBackup).state());
        assertArrayEquals(previousBaseline,
                Files.readAllBytes(result.recoveryArchive().resolve("baseline.txt")));
        assertArrayEquals(previousSignature,
                Files.readAllBytes(result.recoveryArchive().resolve("baseline.txt.hmac")));
        assertEquals(BaselineRuntimeCoordinator.MaintenanceState.OPEN,
                fixture.coordinator().maintenanceState());
    }

    @Test
    void refusesStaleReviewedFilesWithoutChangingSignedBaseline() throws Exception {
        Fixture fixture = signedFixture();
        BaselineUpdateService service = fixture.service();
        BaselineUpdatePreview preview = service.prepareReview();
        byte[] baselineBefore = Files.readAllBytes(fixture.configuration().baselineFile());
        byte[] signatureBefore = Files.readAllBytes(
                fixture.hmacService().signatureFile(fixture.configuration().baselineFile()));
        Files.writeString(fixture.monitored().resolve("trusted.txt"), "changed after review");

        IOException failure = assertThrows(IOException.class, () -> service.update(preview));

        assertTrue(failure.getMessage().contains("changed after review"));
        assertArrayEquals(baselineBefore,
                Files.readAllBytes(fixture.configuration().baselineFile()));
        assertArrayEquals(signatureBefore, Files.readAllBytes(
                fixture.hmacService().signatureFile(fixture.configuration().baselineFile())));
        assertEquals(BaselineHmacService.State.VERIFIED,
                fixture.hmacService().verify(fixture.configuration().baselineFile()).state());
        assertEquals(BaselineRuntimeCoordinator.MaintenanceState.OPEN,
                fixture.coordinator().maintenanceState());
        assertFalse(Files.exists(fixture.configuration().baselineFile()
                .resolveSibling("baseline.txt.bak")));
    }

    @Test
    void refusesInvalidExistingSignatureAndDoesNotRegenerateKey() throws Exception {
        Fixture fixture = signedFixture();
        Path key = fixture.keyStore().keyFile();
        byte[] keyBefore = Files.readAllBytes(key);
        Path signature = fixture.hmacService().signatureFile(
                fixture.configuration().baselineFile());
        Files.writeString(signature, "FIM-HMAC-SHA256-V1:" + "0".repeat(64) + "\n");
        byte[] invalidSignature = Files.readAllBytes(signature);

        IOException failure = assertThrows(IOException.class,
                () -> fixture.service().prepareReview());

        assertTrue(failure.getMessage().contains("valid existing HMAC signature"));
        assertArrayEquals(invalidSignature, Files.readAllBytes(signature));
        assertArrayEquals(keyBefore, Files.readAllBytes(key));
        assertEquals(BaselineRuntimeCoordinator.MaintenanceState.OPEN,
                fixture.coordinator().maintenanceState());
        assertFalse(Files.exists(fixture.configuration().baselineFile()
                .resolveSibling("baseline.txt.bak")));
    }

    private Fixture signedFixture() throws Exception {
        ApplicationConfiguration configuration = ApplicationConfiguration.forDirectory(
                temporaryDirectory.resolve("application"));
        Path monitored = Files.createDirectories(configuration.monitoredDirectory());
        Path file = monitored.resolve("trusted.txt");
        Files.writeString(file, "original trusted content");

        BaselineManager manager = new BaselineManager();
        manager.createBaseline(monitored);
        manager.saveBaselineToFile(configuration.baselineFile());
        BaselineKeyStore keyStore = new BaselineKeyStore(
                temporaryDirectory.resolve("secrets").resolve("baseline-hmac.key"));
        BaselineHmacService hmacService = new BaselineHmacService(keyStore);
        hmacService.signNewBaseline(configuration.baselineFile());
        BaselineSnapshot initial = new BaselineSnapshot(monitored,
                manager.getBaselineEntries());
        BaselineRuntimeCoordinator coordinator = new BaselineRuntimeCoordinator(initial);
        return new Fixture(configuration, monitored, manager, keyStore, hmacService,
                coordinator);
    }

    private record Fixture(
            ApplicationConfiguration configuration,
            Path monitored,
            BaselineManager manager,
            BaselineKeyStore keyStore,
            BaselineHmacService hmacService,
            BaselineRuntimeCoordinator coordinator) {

        private BaselineUpdateService service() {
            return new BaselineUpdateService(configuration, manager, coordinator,
                    null, hmacService, null);
        }
    }
}
