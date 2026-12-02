package kz.kaznaru.fim.application;

import kz.kaznaru.fim.database.EventRepository;
import kz.kaznaru.fim.security.BaselineHmacService;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/** Revalidates the persisted Baseline before each trusted runtime operation. */
public final class BaselineIntegrityGuard {

    private final BaselineHmacService hmacService;
    private final Path baselineFile;
    private final String monitoredRoot;
    private final EventRepository eventRepository;
    private final AtomicBoolean baselineRequired;
    private final AtomicBoolean incidentRecorded = new AtomicBoolean();

    public BaselineIntegrityGuard(
            BaselineHmacService hmacService,
            Path baselineFile,
            Path monitoredRoot,
            boolean baselineRequired,
            EventRepository eventRepository) {
        this.hmacService = Objects.requireNonNull(hmacService, "hmacService");
        this.baselineFile = Objects.requireNonNull(baselineFile, "baselineFile")
                .toAbsolutePath().normalize();
        this.monitoredRoot = Objects.requireNonNull(monitoredRoot, "monitoredRoot")
                .toAbsolutePath().normalize().toString();
        this.baselineRequired = new AtomicBoolean(baselineRequired);
        this.eventRepository = Objects.requireNonNull(eventRepository, "eventRepository");
    }

    public void verifyBeforeOperation() throws IOException {
        BaselineHmacService.Verification verification = hmacService.verify(baselineFile);
        if (!baselineRequired.get() && verification.state() == BaselineHmacService.State.NO_BASELINE) {
            return;
        }
        if (verification.verified()) {
            baselineRequired.set(true);
            incidentRecorded.set(false);
            return;
        }

        recordIncident(verification);
        throw new IOException("Baseline integrity validation failed ("
                + verification.state() + "): " + safeDetail(verification));
    }

    public void recordStartupFailure(BaselineHmacService.Verification verification)
            throws SQLException {
        if (baselineRequired.get() || verification.state() != BaselineHmacService.State.NO_BASELINE) {
            recordIncident(verification);
        }
    }

    public void baselineSignedAndVerified() {
        baselineRequired.set(true);
        incidentRecorded.set(false);
    }

    private void recordIncident(BaselineHmacService.Verification verification) {
        if (!incidentRecorded.compareAndSet(false, true)) {
            return;
        }
        try {
            eventRepository.saveBaselineSecurityEvent(
                    monitoredRoot,
                    baselineFile.toString(),
                    "Baseline authentication failed (" + verification.state() + "): "
                            + safeDetail(verification));
        } catch (SQLException failure) {
            incidentRecorded.set(false);
            throw new BaselineSecurityEventException(
                    "Could not persist the Baseline security event", failure);
        }
    }

    private static String safeDetail(BaselineHmacService.Verification verification) {
        return verification.detail().isBlank()
                ? "Baseline could not be authenticated"
                : verification.detail();
    }

    public static final class BaselineSecurityEventException extends RuntimeException {
        public BaselineSecurityEventException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
