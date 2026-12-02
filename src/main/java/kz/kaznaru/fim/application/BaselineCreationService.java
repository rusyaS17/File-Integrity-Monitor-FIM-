package kz.kaznaru.fim.application;

import kz.kaznaru.fim.core.BaselineFileTransaction;
import kz.kaznaru.fim.core.BaselineManager;
import kz.kaznaru.fim.core.BaselineSnapshot;
import kz.kaznaru.fim.security.BaselineHmacService;
import kz.kaznaru.fim.security.BaselineKeyStore;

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
    private final BaselineHmacService hmacService;
    private final BaselineIntegrityGuard integrityGuard;

    public BaselineCreationService(
            ApplicationConfiguration configuration,
            BaselineManager baselineManager) {
        this(configuration, baselineManager,
                new BaselineHmacService(BaselineKeyStore.forCurrentUser()));
    }

    public BaselineCreationService(
            ApplicationConfiguration configuration,
            BaselineManager baselineManager,
            BaselineHmacService hmacService) {
        this(configuration, baselineManager,
                new BaselineRuntimeCoordinator(new BaselineSnapshot(
                        configuration.monitoredDirectory(),
                        baselineManager.getBaselineEntries())),
                null,
                hmacService,
                null);
    }

    public BaselineCreationService(
            ApplicationConfiguration configuration,
            BaselineManager baselineManager,
            BaselineRuntimeCoordinator baselineCoordinator,
            MonitoringService monitoringService) {
        this(configuration, baselineManager, baselineCoordinator, monitoringService,
                new BaselineHmacService(BaselineKeyStore.forCurrentUser()), null);
    }

    public BaselineCreationService(
            ApplicationConfiguration configuration,
            BaselineManager baselineManager,
            BaselineRuntimeCoordinator baselineCoordinator,
            MonitoringService monitoringService,
            BaselineHmacService hmacService,
            BaselineIntegrityGuard integrityGuard) {
        this.configuration = Objects.requireNonNull(configuration, "configuration");
        this.baselineManager = Objects.requireNonNull(baselineManager, "baselineManager");
        this.baselineCoordinator = Objects.requireNonNull(
                baselineCoordinator, "baselineCoordinator");
        this.monitoringService = monitoringService;
        this.statusQueryService = new BaselineStatusQueryService(
                configuration, baselineManager, Objects.requireNonNull(
                        hmacService, "hmacService"));
        this.fileTransaction = new BaselineFileTransaction();
        this.hmacService = hmacService;
        this.integrityGuard = integrityGuard;
        if (hmacService.keyStore().keyFile().startsWith(
                configuration.applicationDirectory().toAbsolutePath().normalize())) {
            throw new IllegalArgumentException(
                    "Baseline HMAC key must be stored outside the application directory");
        }
    }

    public BaselineCreationResult createInitialBaseline() throws IOException {
        synchronized (CREATION_LOCK) {
            Path baselineFile = configuration.baselineFile().toAbsolutePath().normalize();
            Path backupFile = backupFile(baselineFile);
            Path signatureFile = hmacService.signatureFile(baselineFile);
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

                rejectExistingArtifacts(baselineFile, backupFile, signatureFile);
                BaselineSnapshot candidate = baselineManager.prepareBaseline(
                        configuration.monitoredDirectory());
                rejectExistingArtifacts(baselineFile, backupFile, signatureFile);

                BaselineFileTransaction.CommitResult commitResult =
                        fileTransaction.commit(candidate, baselineFile);
                diskCommitted = true;
                BaselineHmacService.Verification verification =
                        hmacService.signNewBaseline(baselineFile);
                BaselineManager verifiedManager = new BaselineManager();
                verifiedManager.loadBaselineBytes(
                        verification.baselineBytes(), configuration.monitoredDirectory());
                if (!verifiedManager.getBaselineEntries().equals(candidate.entries())) {
                    throw new IOException(
                            "Authenticated Baseline does not match the prepared snapshot");
                }
                baselineManager.activateSnapshot(candidate);
                if (integrityGuard != null) {
                    integrityGuard.baselineSignedAndVerified();
                }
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

    /** Signs an existing unsigned Baseline after an explicit user confirmation. */
    public BaselineCreationResult migrateUnsignedBaseline() throws IOException, java.sql.SQLException {
        synchronized (CREATION_LOCK) {
            Path baselineFile = configuration.baselineFile().toAbsolutePath().normalize();
            BaselineRuntimeCoordinator.MaintenanceToken token;
            try {
                token = baselineCoordinator.beginMaintenance(MAINTENANCE_TIMEOUT);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IOException(
                        "Interrupted while waiting to authenticate the Baseline", exception);
            } catch (TimeoutException exception) {
                throw new IOException(
                        "Timed out waiting for baseline operations to finish", exception);
            }

            boolean monitoringWasRunning =
                    monitoringService != null && monitoringService.isRunning();
            boolean signatureCommitted = false;
            try {
                if (monitoringService != null) {
                    monitoringService.stopForMaintenance(token);
                }
                BaselineHmacService.Verification unsigned = hmacService.verify(baselineFile);
                if (unsigned.state() != BaselineHmacService.State.UNSIGNED) {
                    throw new IOException("Only an unsigned legacy Baseline can be migrated; "
                            + "current state is " + unsigned.state());
                }
                BaselineManager formatCheck = new BaselineManager();
                formatCheck.loadBaselineBytes(
                        unsigned.baselineBytes(), configuration.monitoredDirectory());
                BaselineHmacService.Verification verification =
                        hmacService.migrateUnsignedBaseline(
                                baselineFile, unsigned.baselineBytes());
                signatureCommitted = true;
                if (!java.util.Arrays.equals(
                        unsigned.baselineBytes(), verification.baselineBytes())) {
                    throw new IOException("Baseline changed during authentication");
                }

                BaselineManager verifiedManager = new BaselineManager();
                verifiedManager.loadBaselineBytes(
                        verification.baselineBytes(), configuration.monitoredDirectory());
                BaselineSnapshot authenticatedSnapshot = new BaselineSnapshot(
                        configuration.monitoredDirectory(),
                        verifiedManager.getBaselineEntries());
                baselineManager.activateSnapshot(authenticatedSnapshot);
                if (integrityGuard != null) {
                    integrityGuard.baselineSignedAndVerified();
                }
                baselineCoordinator.completeIntegrityMigration(token, authenticatedSnapshot);
                token = null;

                List<String> warnings = new ArrayList<>();
                if (monitoringWasRunning) {
                    try {
                        monitoringService.start();
                    } catch (IOException | RuntimeException restartFailure) {
                        warnings.add("Baseline was authenticated, but monitoring could not restart: "
                                + restartFailure.getMessage());
                    }
                }
                return new BaselineCreationResult(statusQueryService.query(), warnings);
            } catch (IOException | java.sql.SQLException | RuntimeException exception) {
                finishFailedMaintenance(token, signatureCommitted, signatureCommitted,
                        monitoringWasRunning, exception);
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

    private static void rejectExistingArtifacts(
            Path baselineFile, Path backupFile, Path signatureFile)
            throws IOException {
        boolean primaryExists = artifactExists(baselineFile);
        boolean backupExists = artifactExists(backupFile);
        boolean signatureExists = artifactExists(signatureFile);
        if (primaryExists || backupExists || signatureExists) {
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
            if (signatureExists) {
                if (primaryExists || backupExists) {
                    message.append(" and ");
                }
                message.append("the Baseline signature exists at ").append(signatureFile);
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
