package kz.kaznaru.fim.application;

import kz.kaznaru.fim.core.BaselineSnapshot;

import java.util.Objects;

/** Immutable reviewed file snapshot plus fingerprints preventing a stale approval. */
public record BaselineUpdatePreview(
        BaselineSnapshot snapshot,
        String currentBaselineSha256,
        String currentSignatureSha256) {

    public BaselineUpdatePreview {
        Objects.requireNonNull(snapshot, "snapshot");
        requireSha256(currentBaselineSha256, "currentBaselineSha256");
        requireSha256(currentSignatureSha256, "currentSignatureSha256");
    }

    private static void requireSha256(String value, String name) {
        if (value == null || !value.matches("(?i)[0-9a-f]{64}")) {
            throw new IllegalArgumentException(name + " must be a SHA-256 value");
        }
    }
}
