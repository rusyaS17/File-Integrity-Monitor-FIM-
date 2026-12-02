package kz.kaznaru.fim.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import kz.kaznaru.fim.core.BaselineManager;
import kz.kaznaru.fim.core.BaselineSnapshot;
import kz.kaznaru.fim.core.HashCalculator;
import kz.kaznaru.fim.database.DatabaseManager;
import kz.kaznaru.fim.database.EventRepository;
import kz.kaznaru.fim.database.FileEventRecord;
import kz.kaznaru.fim.model.BackupFile;
import kz.kaznaru.fim.model.BackupManifest;
import kz.kaznaru.fim.model.BackupStatus;
import kz.kaznaru.fim.model.EventType;
import kz.kaznaru.fim.model.RestoreResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BackupRecoveryServiceTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void createsMultiFileBackupWithManifestHashesAndHistoryEvents() throws Exception {
        Fixture fixture = fixture("important-document.txt", "nested/system-config.txt");

        BackupManifest manifest = fixture.backupService().createBackup();

        assertEquals(2, manifest.totalFiles());
        assertEquals(2, manifest.files().size());
        assertTrue(Files.isDirectory(fixture.configuration().backupsDirectory()));
        assertFalse(fixture.configuration().backupsDirectory().startsWith(
                fixture.configuration().monitoredDirectory()));
        Path backupDirectory = fixture.configuration().backupsDirectory()
                .resolve(manifest.backupId());
        assertTrue(Files.isRegularFile(backupDirectory.resolve("manifest.json")));
        for (BackupFile file : manifest.files()) {
            assertTrue(file.originalPath().startsWith("monitored/"));
            assertTrue(file.backupPath().startsWith("files/"));
            Path stored = backupDirectory.resolve(file.backupPath());
            assertEquals(Files.readString(fixture.configuration().monitoredDirectory()
                            .resolve(file.originalPath().substring("monitored/".length()))),
                    Files.readString(stored));
            assertEquals(new HashCalculator().calculateSHA256(stored), file.sha256());
            assertEquals(Files.size(stored), file.fileSize());
        }

        List<FileEventRecord> history = fixture.eventRepository().findRecentByRoot(
                fixture.configuration().monitoredDirectory().toString(), 20, 0);
        assertEquals(2, history.stream()
                .filter(event -> event.eventType() == EventType.BACKUP_CREATED).count());
        assertTrue(history.stream().filter(event -> event.eventType() == EventType.BACKUP_CREATED)
                .allMatch(event -> event.monitoredFileId() == null));
    }

    @Test
    void verifiesBackupAndDetectsChangedStoredFile() throws Exception {
        Fixture fixture = fixture("document.txt");
        BackupManifest manifest = fixture.backupService().createBackup();

        assertEquals(BackupStatus.VERIFIED,
                fixture.verificationService().verifyBackup(manifest.backupId()).status());

        BackupFile file = manifest.files().get(0);
        Files.writeString(fixture.configuration().backupsDirectory()
                .resolve(manifest.backupId()).resolve(file.backupPath()), "tampered archive");
        var verification = fixture.verificationService().verifyBackup(manifest.backupId());

        assertEquals(BackupStatus.CORRUPTED, verification.status());
        assertEquals(0, verification.verifiedFiles());
        assertTrue(fixture.eventTypes().contains(EventType.BACKUP_VERIFIED));
        assertTrue(fixture.eventTypes().contains(EventType.BACKUP_FAILED));
    }

    @Test
    void refusesToCreateBackupWhenProtectedFileDiffersFromBaseline() throws Exception {
        Fixture fixture = fixture("document.txt");
        Path monitoredFile = fixture.configuration().monitoredDirectory().resolve("document.txt");
        Files.writeString(monitoredFile, "changed after baseline creation");

        IOException failure = assertThrows(IOException.class,
                () -> fixture.backupService().createBackup());

        assertTrue(failure.getMessage().startsWith("Protected file differs from Baseline:"));
        assertTrue(failure.getMessage().contains(monitoredFile.toString()));
        assertTrue(fixture.backupService().listBackups().isEmpty(),
                "A rejected backup must not be published in Backup History");
        assertTrue(fixture.eventTypes().contains(EventType.BACKUP_FAILED));
        assertEquals("changed after baseline creation", Files.readString(monitoredFile),
                "Backup validation must not modify the monitored file");
    }

    @Test
    void restoresChangedFileOnlyAfterConfirmationAndRecordsHistory() throws Exception {
        Fixture fixture = fixture("document.txt");
        BackupManifest manifest = fixture.backupService().createBackup();
        Path original = fixture.configuration().monitoredDirectory().resolve("document.txt");
        Files.writeString(original, "changed content");

        RestoreResult confirmation = fixture.restoreService().restoreFile(
                manifest.backupId(), manifest.files().get(0).originalPath(), false);

        assertEquals(RestoreResult.Outcome.CONFIRMATION_REQUIRED, confirmation.outcome());
        assertEquals("changed content", Files.readString(original));
        assertFalse(fixture.eventTypes().contains(EventType.FILE_RESTORED));

        RestoreResult restored = fixture.restoreService().restoreFile(
                manifest.backupId(), manifest.files().get(0).originalPath(), true);

        assertEquals(RestoreResult.Outcome.RESTORED, restored.outcome());
        assertEquals("trusted:document.txt", Files.readString(original));
        assertTrue(fixture.eventTypes().contains(EventType.FILE_RESTORED));
    }

    @Test
    void restoresDeletedFileAndCreatesMissingParentDirectories() throws Exception {
        Fixture fixture = fixture("nested/deep/document.txt");
        BackupManifest manifest = fixture.backupService().createBackup();
        Path original = fixture.configuration().monitoredDirectory()
                .resolve("nested/deep/document.txt");
        Files.delete(original);
        Files.delete(original.getParent());
        Files.delete(original.getParent().getParent());

        RestoreResult result = fixture.restoreService().restoreFile(
                manifest.backupId(), manifest.files().get(0).originalPath(), false);

        assertEquals(RestoreResult.Outcome.RESTORED, result.outcome());
        assertEquals("trusted:nested/deep/document.txt", Files.readString(original));
        assertTrue(fixture.eventTypes().contains(EventType.FILE_RESTORED));
    }

    @Test
    void refusesRestoreWhenArchivedHashDoesNotMatchManifest() throws Exception {
        Fixture fixture = fixture("document.txt");
        BackupManifest manifest = fixture.backupService().createBackup();
        BackupFile file = manifest.files().get(0);
        Path archivedFile = fixture.configuration().backupsDirectory()
                .resolve(manifest.backupId()).resolve(file.backupPath());
        Files.writeString(archivedFile, "corrupt");
        Path original = fixture.configuration().monitoredDirectory().resolve("document.txt");
        Files.writeString(original, "keep current version");

        assertThrows(IOException.class, () -> fixture.restoreService().restoreFile(
                manifest.backupId(), file.originalPath(), true));
        assertEquals("keep current version", Files.readString(original));
        assertTrue(fixture.eventTypes().contains(EventType.RESTORE_FAILED));
    }

    @Test
    void reportsMissingBackupAndMissingStoredFile() throws Exception {
        Fixture fixture = fixture("document.txt");
        String missingId = "backup-20200101-000000-00000000";

        var missing = fixture.verificationService().verifyBackup(missingId);

        assertEquals(BackupStatus.NOT_AVAILABLE, missing.status());
        assertTrue(fixture.eventTypes().contains(EventType.BACKUP_FAILED));

        BackupManifest manifest = fixture.backupService().createBackup();
        BackupFile file = manifest.files().get(0);
        Files.delete(fixture.configuration().backupsDirectory()
                .resolve(manifest.backupId()).resolve(file.backupPath()));
        var incomplete = fixture.verificationService().verifyBackup(manifest.backupId());
        assertEquals(BackupStatus.CORRUPTED, incomplete.status());
        assertThrows(IOException.class, () -> fixture.restoreService().restoreFile(
                manifest.backupId(), file.originalPath(), false));
    }

    @Test
    void rejectsManifestPathTraversalWithoutWritingOutsideMonitored() throws Exception {
        Fixture fixture = fixture("document.txt");
        BackupManifest manifest = fixture.backupService().createBackup();
        Path manifestFile = fixture.configuration().backupsDirectory()
                .resolve(manifest.backupId()).resolve("manifest.json");
        String originalPath = manifest.files().get(0).originalPath();
        String tampered = Files.readString(manifestFile)
                .replace(originalPath, "monitored/../../escape.txt");
        Files.writeString(manifestFile, tampered);

        assertEquals(BackupStatus.CORRUPTED,
                fixture.verificationService().verifyBackup(manifest.backupId()).status());
        assertThrows(IOException.class, () -> fixture.restoreService().restoreFile(
                manifest.backupId(), "monitored/../../escape.txt", true));
        assertFalse(Files.exists(temporaryDirectory.resolve("escape.txt")));
        assertFalse(Files.exists(fixture.configuration().applicationDirectory()
                .resolve("escape.txt")));
    }

    @Test
    void rejectsBackupFilesDirectorySymlinkOutsideArchive() throws Exception {
        Fixture fixture = fixture("document.txt");
        BackupManifest manifest = fixture.backupService().createBackup();
        Path backupDirectory = fixture.configuration().backupsDirectory()
                .resolve(manifest.backupId());
        Path filesDirectory = backupDirectory.resolve("files");
        Path originalFilesDirectory = backupDirectory.resolve("files-original");
        Path externalDirectory = temporaryDirectory.resolve("external-archive-files");
        Files.move(filesDirectory, originalFilesDirectory);
        Files.createDirectory(externalDirectory);
        Files.copy(originalFilesDirectory.resolve("document.txt"),
                externalDirectory.resolve("document.txt"));

        try {
            Files.createSymbolicLink(filesDirectory, externalDirectory);
        } catch (UnsupportedOperationException | IOException exception) {
            Assumptions.abort("Directory symbolic links are unavailable: "
                    + exception.getMessage());
        }

        assertEquals(BackupStatus.CORRUPTED,
                fixture.verificationService().verifyBackup(manifest.backupId()).status());
        assertThrows(IOException.class, () -> fixture.restoreService().restoreFile(
                manifest.backupId(), manifest.files().get(0).originalPath(), false));
    }

    @Test
    void requiresAnExistingBaselineAndDoesNotCreateOneAutomatically() throws Exception {
        Fixture fixture = fixtureWithoutBaseline("document.txt");

        assertThrows(IOException.class, () -> fixture.backupService().createBackup());
        assertFalse(Files.exists(fixture.configuration().baselineFile()));
        assertTrue(fixture.eventTypes().contains(EventType.BACKUP_FAILED));
    }

    private Fixture fixture(String... relativeFiles) throws Exception {
        Fixture fixture = fixtureWithoutBaseline(relativeFiles);
        BaselineManager manager = new BaselineManager();
        manager.createBaseline(fixture.configuration().monitoredDirectory());
        manager.saveBaselineToFile(fixture.configuration().baselineFile());
        return fixture.withBaseline(manager);
    }

    private Fixture fixtureWithoutBaseline(String... relativeFiles) throws Exception {
        Path applicationDirectory = temporaryDirectory.resolve("app");
        ApplicationConfiguration configuration = ApplicationConfiguration.forDirectory(
                applicationDirectory, Duration.ofMillis(100), Duration.ofSeconds(5));
        Files.createDirectories(configuration.monitoredDirectory());
        for (String relativeFile : relativeFiles) {
            Path file = configuration.monitoredDirectory().resolve(relativeFile);
            Files.createDirectories(file.getParent());
            Files.writeString(file, "trusted:" + relativeFile);
        }

        DatabaseManager databaseManager = new DatabaseManager(configuration.databaseFile());
        databaseManager.initializeSchema();
        EventRepository eventRepository = new EventRepository(databaseManager);
        BaselineRuntimeCoordinator emptyCoordinator = new BaselineRuntimeCoordinator(
                new BaselineSnapshot(configuration.monitoredDirectory(), Map.of()));
        BackupService backupService = new BackupService(
                configuration, emptyCoordinator, new HashCalculator(), eventRepository);
        BackupVerificationService verificationService = new BackupVerificationService(
                backupService, new HashCalculator());
        RestoreService restoreService = new RestoreService(
                backupService, verificationService, emptyCoordinator, new HashCalculator());
        return new Fixture(configuration, databaseManager, eventRepository,
                backupService, verificationService, restoreService, emptyCoordinator);
    }

    private record Fixture(
            ApplicationConfiguration configuration,
            DatabaseManager databaseManager,
            EventRepository eventRepository,
            BackupService backupService,
            BackupVerificationService verificationService,
            RestoreService restoreService,
            BaselineRuntimeCoordinator coordinator) {

        private Fixture withBaseline(BaselineManager manager) {
            BaselineRuntimeCoordinator activeCoordinator = new BaselineRuntimeCoordinator(
                    new BaselineSnapshot(configuration.monitoredDirectory(),
                            manager.getBaselineEntries()));
            BackupService activeBackupService = new BackupService(
                    configuration, activeCoordinator, new HashCalculator(), eventRepository);
            BackupVerificationService activeVerificationService =
                    new BackupVerificationService(activeBackupService, new HashCalculator());
            RestoreService activeRestoreService = new RestoreService(
                    activeBackupService, activeVerificationService,
                    activeCoordinator, new HashCalculator());
            return new Fixture(configuration, databaseManager, eventRepository,
                    activeBackupService, activeVerificationService,
                    activeRestoreService, activeCoordinator);
        }

        private List<EventType> eventTypes() throws Exception {
            return eventRepository.findRecentByRoot(
                            configuration.monitoredDirectory().toString(), 100, 0)
                    .stream().map(FileEventRecord::eventType).toList();
        }
    }
}
