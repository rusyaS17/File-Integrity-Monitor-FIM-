package kz.kaznaru.fim.application;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/** Result of replacing a verified Baseline and its HMAC sidecar. */
public record BaselineUpdateResult(
        BaselineStatus status,
        Path recoveryArchive,
        List<String> cleanupWarnings) {

    public BaselineUpdateResult {
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(recoveryArchive, "recoveryArchive");
        cleanupWarnings = List.copyOf(cleanupWarnings);
    }
}
