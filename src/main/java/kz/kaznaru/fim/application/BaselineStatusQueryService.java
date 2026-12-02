package kz.kaznaru.fim.application;

import kz.kaznaru.fim.core.BaselineManager;
import kz.kaznaru.fim.security.BaselineHmacService;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/** Reads baseline status without loading, repairing, or changing baseline files. */
public final class BaselineStatusQueryService {

    private final ApplicationConfiguration configuration;
    private final BaselineManager baselineManager;
    private final BaselineHmacService hmacService;
    private final BaselineRuntimeCoordinator baselineCoordinator;

    public BaselineStatusQueryService(
            ApplicationConfiguration configuration,
            BaselineManager baselineManager) {
        this(configuration, baselineManager, null, null);
    }

    public BaselineStatusQueryService(
            ApplicationConfiguration configuration,
            BaselineManager baselineManager,
            BaselineHmacService hmacService) {
        this(configuration, baselineManager, hmacService, null);
    }

    public BaselineStatusQueryService(
            ApplicationConfiguration configuration,
            BaselineManager baselineManager,
            BaselineHmacService hmacService,
            BaselineRuntimeCoordinator baselineCoordinator) {
        this.configuration = Objects.requireNonNull(configuration, "configuration");
        this.baselineManager = Objects.requireNonNull(baselineManager, "baselineManager");
        this.hmacService = hmacService;
        this.baselineCoordinator = baselineCoordinator;
    }

    public BaselineStatus query() {
        Path baselineFile = configuration.baselineFile().toAbsolutePath().normalize();
        Path backupFile = baselineFile.resolveSibling(
                baselineFile.getFileName() + BaselineManager.BACKUP_SUFFIX);
        boolean primaryExists = Files.isRegularFile(baselineFile);
        boolean backupExists = Files.isRegularFile(backupFile);
        boolean recoveredFromBackup = baselineManager.wasRecoveredFromBackup();

        BaselineStatus.State state;
        String integrityMessage = "";
        boolean unsignedFormatValid = false;
        if (hmacService == null) {
            state = !primaryExists
                    ? BaselineStatus.State.NOT_CREATED
                    : recoveredFromBackup
                            ? BaselineStatus.State.RECOVERED
                            : BaselineStatus.State.ACTIVE;
        } else if (!primaryExists && !backupExists) {
            state = BaselineStatus.State.NOT_CREATED;
        } else {
            BaselineHmacService.Verification verification = hmacService.verify(baselineFile);
            integrityMessage = verification.detail();
            if (verification.state() == BaselineHmacService.State.UNSIGNED) {
                try {
                    BaselineManager formatCheck = new BaselineManager();
                    formatCheck.loadBaselineBytes(
                            verification.baselineBytes(), configuration.monitoredDirectory());
                    unsignedFormatValid = true;
                } catch (java.io.IOException invalidFormat) {
                    integrityMessage = "Unsigned Baseline format is invalid; migration is blocked";
                }
            }
            state = switch (verification.state()) {
                case VERIFIED -> recoveredFromBackup
                        ? BaselineStatus.State.RECOVERED : BaselineStatus.State.ACTIVE;
                case UNSIGNED -> unsignedFormatValid
                        ? BaselineStatus.State.LEGACY_UNVERIFIED
                        : BaselineStatus.State.INTEGRITY_ERROR;
                case NO_BASELINE, INVALID_SIGNATURE, INVALID_BASELINE,
                        KEY_MISSING, KEY_INVALID, STORAGE_ERROR ->
                        BaselineStatus.State.INTEGRITY_ERROR;
            };
            if (baselineCoordinator != null && !baselineCoordinator.integrityTrusted()) {
                state = verification.state() == BaselineHmacService.State.UNSIGNED
                        && unsignedFormatValid
                        ? BaselineStatus.State.LEGACY_UNVERIFIED
                        : BaselineStatus.State.INTEGRITY_ERROR;
                if (!baselineCoordinator.integrityFailure().isBlank()) {
                    integrityMessage = baselineCoordinator.integrityFailure();
                }
            }
        }

        return new BaselineStatus(
                primaryExists,
                backupExists,
                baselineFile,
                configuration.monitoredDirectory(),
                baselineManager.getBaselineEntries().size(),
                recoveredFromBackup,
                state,
                integrityMessage);
    }
}
