package kz.kaznaru.fim.desktop.controller;

import kz.kaznaru.fim.application.ApplicationConfiguration;
import kz.kaznaru.fim.core.BaselineManager;
import kz.kaznaru.fim.desktop.bootstrap.DesktopServiceContext;
import kz.kaznaru.fim.desktop.navigation.JavaFxPlatformExtension;
import kz.kaznaru.fim.testutil.TestHmacSupport;
import javafx.application.Platform;
import javafx.fxml.FXMLLoader;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressIndicator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

@ExtendWith(JavaFxPlatformExtension.class)
class BackupRecoveryControllerTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void displaysIntegrityMismatchAndStatesThatNoBackupWasCreated() throws Exception {
        ApplicationConfiguration configuration = ApplicationConfiguration.forDirectory(
                temporaryDirectory.resolve("application"),
                Duration.ofMillis(100), Duration.ofSeconds(5));
        Files.createDirectories(configuration.monitoredDirectory());
        Path protectedFile = configuration.monitoredDirectory().resolve("document.txt");
        Files.writeString(protectedFile, "trusted baseline content");
        BaselineManager manager = new BaselineManager();
        manager.createBaseline(configuration.monitoredDirectory());
        manager.saveBaselineToFile(configuration.baselineFile());
        TestHmacSupport.signBaseline(temporaryDirectory, configuration.baselineFile());

        try (DesktopServiceContext context = new DesktopServiceContext(
                configuration, TestHmacSupport.keyStore(temporaryDirectory))) {
            BackupScreen screen = loadScreen(context);
            try {
                awaitInitialRefresh(screen);
                Files.writeString(protectedFile, "changed after baseline creation");

                CountDownLatch failureDisplayed = new CountDownLatch(1);
                runOnFxThread(() -> {
                    screen.message().textProperty().addListener((observable, oldValue, value) -> {
                        if (value.startsWith("Backup blocked")) {
                            failureDisplayed.countDown();
                        }
                    });
                    screen.createButton().fire();
                    return null;
                });

                assertTrue(failureDisplayed.await(5, TimeUnit.SECONDS),
                        "The Backup screen did not display the integrity failure");
                String message = runOnFxThread(screen.message()::getText);
                assertTrue(runOnFxThread(screen.message()::isVisible));
                assertTrue(runOnFxThread(() -> screen.message().getStyleClass()
                        .contains("error-banner")));
                assertTrue(message.contains("does not match the authenticated Baseline"));
                assertTrue(message.contains("No backup was created"));
                assertTrue(message.contains(protectedFile.toString()));
                assertTrue(context.backupService().listBackups().isEmpty(),
                        "A rejected operation must not publish a backup");
            } finally {
                runOnFxThread(() -> {
                    screen.controller().dispose();
                    return null;
                });
            }
        }
    }

    @Test
    void displaysAuthenticationFailureWhenBaselineSignatureBecomesInvalid() throws Exception {
        ApplicationConfiguration configuration = ApplicationConfiguration.forDirectory(
                temporaryDirectory.resolve("application"),
                Duration.ofMillis(100), Duration.ofSeconds(5));
        Files.createDirectories(configuration.monitoredDirectory());
        Files.writeString(configuration.monitoredDirectory().resolve("document.txt"), "trusted");
        BaselineManager manager = new BaselineManager();
        manager.createBaseline(configuration.monitoredDirectory());
        manager.saveBaselineToFile(configuration.baselineFile());
        TestHmacSupport.signBaseline(temporaryDirectory, configuration.baselineFile());

        try (DesktopServiceContext context = new DesktopServiceContext(
                configuration, TestHmacSupport.keyStore(temporaryDirectory))) {
            BackupScreen screen = loadScreen(context);
            try {
                awaitInitialRefresh(screen);
                Files.writeString(configuration.baselineFile(),
                        Files.readString(configuration.baselineFile()) + "# changed\n");

                CountDownLatch failureDisplayed = new CountDownLatch(1);
                runOnFxThread(() -> {
                    screen.message().textProperty().addListener((observable, oldValue, value) -> {
                        if (value.startsWith("Backup blocked")) {
                            failureDisplayed.countDown();
                        }
                    });
                    screen.createButton().fire();
                    return null;
                });

                assertTrue(failureDisplayed.await(5, TimeUnit.SECONDS),
                        "The Backup screen did not display the HMAC failure. Current message: "
                                + runOnFxThread(screen.message()::getText));
                String message = runOnFxThread(screen.message()::getText);
                assertTrue(runOnFxThread(screen.message()::isVisible));
                assertTrue(runOnFxThread(() -> screen.message().getStyleClass()
                        .contains("error-banner")));
                assertTrue(message.contains("Baseline authentication failed"));
                assertTrue(message.contains("No backup was created"));
                assertTrue(message.contains("Baseline HMAC signature does not match"), message);
                assertTrue(context.backupService().listBackups().isEmpty(),
                        "An unauthenticated Baseline must not produce a backup");
            } finally {
                runOnFxThread(() -> {
                    screen.controller().dispose();
                    return null;
                });
            }
        }
    }

    private BackupScreen loadScreen(DesktopServiceContext context) throws Exception {
        return runOnFxThread(() -> {
            FXMLLoader loader = new FXMLLoader(getClass().getResource(
                    "/kz/kaznaru/fim/desktop/view/backup-recovery.fxml"));
            loader.setControllerFactory(type -> {
                if (type == BackupRecoveryController.class) {
                    return new BackupRecoveryController(context);
                }
                throw new IllegalArgumentException("Unexpected controller " + type);
            });
            loader.load();
            BackupRecoveryController controller = loader.getController();
            return new BackupScreen(
                    controller,
                    (Button) controllerField(controller, "createBackupButton"),
                    (Label) controllerField(controller, "operationMessageLabel"),
                    (ProgressIndicator) controllerField(controller, "loadingIndicator"));
        });
    }

    private static void awaitInitialRefresh(BackupScreen screen) throws Exception {
        CountDownLatch refreshCompleted = new CountDownLatch(1);
        runOnFxThread(() -> {
            if (!screen.loadingIndicator().isVisible()) {
                refreshCompleted.countDown();
            } else {
                screen.loadingIndicator().visibleProperty().addListener(
                        (observable, oldValue, visible) -> {
                            if (!visible) {
                                refreshCompleted.countDown();
                            }
                        });
            }
            return null;
        });
        assertTrue(refreshCompleted.await(5, TimeUnit.SECONDS),
                "Initial Backup History refresh did not finish");
    }

    private static <T> T runOnFxThread(Callable<T> action) throws Exception {
        if (Platform.isFxApplicationThread()) {
            return action.call();
        }
        FutureTask<T> task = new FutureTask<>(action);
        Platform.runLater(task);
        return task.get(10, TimeUnit.SECONDS);
    }

    private static Object controllerField(Object controller, String name) throws Exception {
        var field = controller.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(controller);
    }

    private record BackupScreen(
            BackupRecoveryController controller,
            Button createButton,
            Label message,
            ProgressIndicator loadingIndicator) {
    }
}
