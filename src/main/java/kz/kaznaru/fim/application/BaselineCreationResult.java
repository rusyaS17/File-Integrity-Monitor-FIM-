package kz.kaznaru.fim.application;

import java.util.List;
import java.util.Objects;

/** Result of creating an initial baseline, including non-fatal cleanup warnings. */
public record BaselineCreationResult(BaselineStatus status, List<String> cleanupWarnings) {

    public BaselineCreationResult {
        status = Objects.requireNonNull(status, "status");
        cleanupWarnings = List.copyOf(cleanupWarnings);
    }
}
