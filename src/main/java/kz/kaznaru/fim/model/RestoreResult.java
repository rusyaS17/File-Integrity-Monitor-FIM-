package kz.kaznaru.fim.model;

/** Outcome of an attempted restore. A changed existing file requires explicit confirmation. */
public record RestoreResult(Outcome outcome, String originalPath, String message) {

    public enum Outcome {
        RESTORED,
        ALREADY_CURRENT,
        CONFIRMATION_REQUIRED
    }
}
