package kz.kaznaru.fim.console;

import kz.kaznaru.fim.application.ApplicationConfiguration;
import kz.kaznaru.fim.core.BaselineManager;
import kz.kaznaru.fim.security.BaselineHmacService;
import kz.kaznaru.fim.security.BaselineKeyStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class MainTest {

    @TempDir
    Path temporaryDirectory;

    private String previousBaseDirectory;
    private String previousKeyFile;
    private Path testKeyDirectory;
    private PrintStream previousOut;
    private PrintStream previousErr;

    @AfterEach
    void restoreGlobalState() {
        if (previousBaseDirectory == null) {
            System.clearProperty(ApplicationConfiguration.BASE_DIRECTORY_PROPERTY);
        } else {
            System.setProperty(
                    ApplicationConfiguration.BASE_DIRECTORY_PROPERTY, previousBaseDirectory);
        }
        if (previousKeyFile == null) {
            System.clearProperty(BaselineKeyStore.KEY_FILE_PROPERTY);
        } else {
            System.setProperty(BaselineKeyStore.KEY_FILE_PROPERTY, previousKeyFile);
        }
        if (testKeyDirectory != null && Files.exists(testKeyDirectory)) {
            try (var paths = Files.walk(testKeyDirectory)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            } catch (java.io.IOException exception) {
                throw new IllegalStateException("Could not remove temporary HMAC test key", exception);
            }
        }
        if (previousOut != null) {
            System.setOut(previousOut);
        }
        if (previousErr != null) {
            System.setErr(previousErr);
        }
    }

    @Test
    void scanBlocksUnauthenticatedBackupRecoveryWhenPrimaryIsMissing()
            throws Exception {
        Path monitored = Files.createDirectories(temporaryDirectory.resolve("monitored"));
        Files.writeString(monitored.resolve("sample.txt"), "trusted");
        Path baselineFile = temporaryDirectory.resolve("baseline.txt");
        BaselineManager manager = new BaselineManager();
        manager.createBaseline(monitored);
        manager.saveBaselineToFile(baselineFile);
        manager.createBaseline(monitored);
        manager.saveBaselineToFile(baselineFile);
        Path backupFile = baselineFile.resolveSibling("baseline.txt.bak");
        byte[] trustedBackup = Files.readAllBytes(backupFile);
        Files.delete(baselineFile);
        ByteArrayOutputStream output = captureConsole(temporaryDirectory);

        assertThrows(IllegalStateException.class, () -> Main.main(new String[] {"scan"}));

        assertFalse(Files.exists(baselineFile));
        assertArrayEquals(trustedBackup, Files.readAllBytes(backupFile));
        assertTrue(output.toString(StandardCharsets.UTF_8)
                .contains("Baseline is not authenticated"));
        assertFalse(output.toString(StandardCharsets.UTF_8)
                .contains("A new baseline has been created."));
    }

    @Test
    void scanDoesNotCreateBaselineWhenExistingBackupIsCorrupt() throws Exception {
        Path monitored = Files.createDirectories(temporaryDirectory.resolve("monitored"));
        Files.writeString(monitored.resolve("sample.txt"), "untrusted");
        Path baselineFile = temporaryDirectory.resolve("baseline.txt");
        Path backupFile = baselineFile.resolveSibling("baseline.txt.bak");
        byte[] damagedBackup = "damaged backup".getBytes(StandardCharsets.UTF_8);
        Files.write(backupFile, damagedBackup);
        ByteArrayOutputStream errors = captureConsole(temporaryDirectory);

        assertThrows(IllegalStateException.class, () -> Main.main(new String[] {"scan"}));

        assertFalse(Files.exists(baselineFile));
        assertArrayEquals(damagedBackup, Files.readAllBytes(backupFile));
        assertTrue(errors.toString(StandardCharsets.UTF_8)
                .contains("Baseline is not authenticated"));
    }

    @Test
    void scanCreatesInitialBaselineWhenBothBaselineFilesAreAbsent() throws Exception {
        Path monitored = Files.createDirectories(temporaryDirectory.resolve("monitored"));
        Files.writeString(monitored.resolve("sample.txt"), "initial");
        ByteArrayOutputStream output = captureConsole(temporaryDirectory);

        Main.main(new String[] {"scan"});

        assertTrue(Files.isRegularFile(temporaryDirectory.resolve("baseline.txt")));
        assertTrue(Files.isRegularFile(temporaryDirectory.resolve("baseline.txt.hmac")));
        assertFalse(Files.exists(temporaryDirectory.resolve("baseline.txt.bak")));
        assertEquals(BaselineHmacService.State.VERIFIED,
                new BaselineHmacService(BaselineKeyStore.forCurrentUser())
                        .verify(temporaryDirectory.resolve("baseline.txt")).state());
        assertTrue(output.toString(StandardCharsets.UTF_8)
                .contains("A new baseline has been created."));
    }

    @Test
    void initRefusesToOverwriteExistingBaselineOrBackup() throws Exception {
        Files.createDirectories(temporaryDirectory.resolve("monitored"));
        Path baseline = temporaryDirectory.resolve("baseline.txt");
        Path backup = temporaryDirectory.resolve("baseline.txt.bak");
        byte[] baselineBytes = "protected baseline bytes".getBytes(StandardCharsets.UTF_8);
        byte[] backupBytes = "protected backup bytes".getBytes(StandardCharsets.UTF_8);
        Files.write(baseline, baselineBytes);
        Files.write(backup, backupBytes);
        ByteArrayOutputStream output = captureConsole(temporaryDirectory);

        assertThrows(IllegalStateException.class, () -> Main.main(new String[] {"init"}));

        assertArrayEquals(baselineBytes, Files.readAllBytes(baseline));
        assertArrayEquals(backupBytes, Files.readAllBytes(backup));
        assertTrue(output.toString(StandardCharsets.UTF_8)
                .contains("Cannot create an initial baseline"));
    }

    @Test
    void initDoesNotRestoreOrReplaceBackupOnlyBaselineArtifact() throws Exception {
        Files.createDirectories(temporaryDirectory.resolve("monitored"));
        Path baseline = temporaryDirectory.resolve("baseline.txt");
        Path backup = temporaryDirectory.resolve("baseline.txt.bak");
        byte[] backupBytes = "protected backup bytes".getBytes(StandardCharsets.UTF_8);
        Files.write(backup, backupBytes);
        ByteArrayOutputStream output = captureConsole(temporaryDirectory);

        assertThrows(IllegalStateException.class, () -> Main.main(new String[] {"init"}));

        assertFalse(Files.exists(baseline));
        assertArrayEquals(backupBytes, Files.readAllBytes(backup));
        assertTrue(output.toString(StandardCharsets.UTF_8)
                .contains("Cannot create an initial baseline"));
    }

    @Test
    void unknownCommandIsReportedAsProcessFailure() throws Exception {
        ByteArrayOutputStream output = captureConsole(temporaryDirectory);

        assertThrows(IllegalStateException.class,
                () -> Main.main(new String[] {"unsupported"}));

        assertTrue(output.toString(StandardCharsets.UTF_8)
                .contains("Unknown command. Use: init, scan, or monitor"));
    }

    @Test
    void unfinishedBaselineTransactionStopsConsoleBeforeCreatingRuntimeData()
            throws Exception {
        Path baseline = temporaryDirectory.resolve("baseline.txt");
        Path journal = baseline.resolveSibling(
                baseline.getFileName() + ".fim-transaction.journal");
        byte[] journalBytes = "unfinished transaction".getBytes(StandardCharsets.UTF_8);
        Files.write(journal, journalBytes);
        ByteArrayOutputStream output = captureConsole(temporaryDirectory);

        assertThrows(IllegalStateException.class, () -> Main.main(new String[] {"scan"}));

        assertArrayEquals(journalBytes, Files.readAllBytes(journal));
        assertFalse(Files.exists(baseline));
        assertFalse(Files.exists(temporaryDirectory.resolve("fim.db")));
        assertFalse(Files.exists(temporaryDirectory.resolve("monitored")));
        assertTrue(output.toString(StandardCharsets.UTF_8)
                .contains("Unfinished baseline transaction detected"));
    }

    private ByteArrayOutputStream captureConsole(Path applicationDirectory) {
        previousBaseDirectory =
                System.getProperty(ApplicationConfiguration.BASE_DIRECTORY_PROPERTY);
        previousKeyFile = System.getProperty(BaselineKeyStore.KEY_FILE_PROPERTY);
        previousOut = System.out;
        previousErr = System.err;
        System.setProperty(ApplicationConfiguration.BASE_DIRECTORY_PROPERTY,
                applicationDirectory.toString());
        testKeyDirectory = temporaryDirectory.resolveSibling(
                temporaryDirectory.getFileName() + ".fim-test-secrets");
        System.setProperty(BaselineKeyStore.KEY_FILE_PROPERTY,
                testKeyDirectory.resolve("baseline-hmac.key").toString());
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PrintStream stream = new PrintStream(output, true, StandardCharsets.UTF_8);
        System.setOut(stream);
        System.setErr(stream);
        return output;
    }
}
