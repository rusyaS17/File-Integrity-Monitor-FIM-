package kz.kaznaru.fim.application;

import kz.kaznaru.fim.core.BaselineFileTransaction;
import kz.kaznaru.fim.core.BaselineManager;
import kz.kaznaru.fim.core.BaselineSnapshot;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeoutException;

/** Creates the first baseline only when neither baseline artifact exists. */
public final class BaselineCreationService {

    private static final Object CREATION_LOCK = new Object();
    private static final Duration MAINTENANCE_TIMEOUT = Duration.ofSeconds(30);

    private final ApplicationConfiguration configuration;
    private final BaselineManager baselineManager;
    private final BaselineRuntimeCoordinator baselineCoordinator;
    private final MonitoringService monitoringService;
    private final BaselineStatusQueryService statusQueryService;
    private final BaselineFileTransaction fileTransaction;

    public BaselineCreationService(
            ApplicationConfiguration configuration,
            BaselineManager baselineManager) {
        this(configuration, baselineManager,
                new BaselineRuntimeCoordinator(new BaselineSnapshot(
                        configuration.monitoredDirectory(),
                        baselineManager.getBaselineEntries())),
                null);
    }

    public BaselineCreationService(
            ApplicationConfiguration configuration,
            BaselineManager baselineManager,
            BaselineRuntimeCoordinator baselineCoordinator,
            MonitoringService monitoringService) {
        this.configuration = Objects.requireNonNull(configuration, "configuration");
        this.baselineManager = Objects.requireNonNull(baselineManager, "baselineManager");
        this.baselineCoordinator = Objects.requireNonNull(
                baselineCoordinator, "baselineCoordinator");
        this.monitoringService = monitoringService;
        this.statusQueryService = new BaselineStatusQueryService(
                configuration, baselineManager);
        this.fileTransaction = new BaselineFileTransaction();
    }

    public BaselineCreationResult createInitialBaseline() throws IOException {
        synchronized (CREATION_LOCK) {
            Path baselineFile = configuration.baselineFile().toAbsolutePath().normalize();
            Path backupFile = backupFile(baselineFile);
            BaselineRuntimeCoordinator.MaintenanceToken token;
            try {
                token = baselineCoordinator.beginMaintenance(MAINTENANCE_TIMEOUT);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IOException(
                        "Interrupted while waiting for baseline operations to finish",
                        exception);
            } catch (TimeoutException exception) {
                throw new IOException(
                        "Timed out waiting for baseline operations to finish", exception);
            }

            boolean monitoringWasRunning =
                    monitoringService != null && monitoringService.isRunning();
            boolean diskCommitted = false;
            try {
                if (monitoringService != null) {
                    monitoringService.stopForMaintenance(token);
                }

                rejectExistingArtifacts(baselineFile, backupFile);
                BaselineSnapshot candidate = baselineManager.prepareBaseline(
                        configuration.monitoredDirectory());
                rejectExistingArtifacts(baselineFile, backupFile);

                BaselineFileTransaction.CommitResult commitResult =
                        fileTransaction.commit(candidate, baselineFile);
                diskCommitted = true;
                baselineManager.activateSnapshot(candidate);
                baselineCoordinator.publishSnapshot(token, candidate);
                baselineCoordinator.completeMaintenance(token);
                token = null;

                List<String> warnings = new ArrayList<>(commitResult.cleanupWarnings().stream()
                        .map(warning -> warning.path() + ": " + warning.message())
                        .toList());
                if (monitoringWasRunning) {
                    try {
                        monitoringService.start();
                    } catch (IOException | RuntimeException restartFailure) {
                        warnings.add("Baseline was committed, but monitoring could not restart: "
                                + restartFailure.getMessage());
                    }
                }
                return new BaselineCreationResult(statusQueryService.query(), warnings);
            } catch (BaselineFileTransaction.TransactionException exception) {
                finishFailedMaintenance(
                        token, exception.rollbackFailure() != null, diskCommitted,
                        monitoringWasRunning, exception);
                throw exception;
            } catch (java.sql.SQLException exception) {
                IOException failure = new IOException(
                        "Final monitoring reconciliation could not be persisted", exception);
                finishFailedMaintenance(
                        token, false, diskCommitted, monitoringWasRunning, failure);
                throw failure;
            } catch (IOException | RuntimeException exception) {
                finishFailedMaintenance(
                        token, false, diskCommitted, monitoringWasRunning, exception);
                throw exception;
            }
        }
    }

    private void finishFailedMaintenance(
            BaselineRuntimeCoordinator.MaintenanceToken token,
            boolean rollbackFailed,
            boolean diskCommitted,
            boolean monitoringWasRunning,
            Throwable operationFailure) {
        if (token == null) {
            return;
        }
        try {
            if (rollbackFailed || diskCommitted) {
                baselineCoordinator.requireRecovery(token);
                return;
            }
            baselineCoordinator.reopenAfterRollback(token);
            if (monitoringWasRunning) {
                try {
                    monitoringService.start();
                } catch (IOException | RuntimeException restartFailure) {
                    operationFailure.addSuppressed(restartFailure);
                }
            }
        } catch (RuntimeException stateFailure) {
            operationFailure.addSuppressed(stateFailure);
        }
    }

    private static void rejectExistingArtifacts(Path baselineFile, Path backupFile)
            throws IOException {
        boolean primaryExists = artifactExists(baselineFile);
        boolean backupExists = artifactExists(backupFile);
        if (primaryExists || backupExists) {
            StringBuilder message = new StringBuilder(
                    "Cannot create an initial baseline because ");
            if (primaryExists) {
                message.append("the primary file exists at ").append(baselineFile);
            }
            if (primaryExists && backupExists) {
                message.append(" and ");
            }
            if (backupExists) {
                message.append("the backup file exists at ").append(backupFile);
            }
            message.append(". Refresh the status and resolve the existing baseline first.");
            throw new IOException(message.toString());
        }
    }

    private static boolean artifactExists(Path path) throws IOException {
        try {
            Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return true;
        } catch (NoSuchFileException exception) {
            return false;
        }
    }

    private static Path backupFile(Path baselineFile) {
        return baselineFile.resolveSibling(
                baselineFile.getFileName() + BaselineManager.BACKUP_SUFFIX);
    }
}
