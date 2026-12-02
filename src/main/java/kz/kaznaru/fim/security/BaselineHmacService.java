package kz.kaznaru.fim.security;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

/** Authenticates exact Baseline bytes with HMAC-SHA256 and a separate signature sidecar. */
public final class BaselineHmacService {

    private static final String SIGNATURE_HEADER = "FIM-HMAC-SHA256-V1:";
    private static final int MAC_BYTES = 32;

    public enum State {
        NO_BASELINE,
        VERIFIED,
        UNSIGNED,
        INVALID_SIGNATURE,
        INVALID_BASELINE,
        KEY_MISSING,
        KEY_INVALID,
        STORAGE_ERROR
    }

    public record Verification(State state, byte[] baselineBytes, String detail) {
        public Verification {
            Objects.requireNonNull(state, "state");
            baselineBytes = baselineBytes == null ? null : baselineBytes.clone();
            detail = detail == null ? "" : detail;
        }

        @Override
        public byte[] baselineBytes() {
            return baselineBytes == null ? null : baselineBytes.clone();
        }

        public boolean verified() {
            return state == State.VERIFIED;
        }
    }

    private final BaselineKeyStore keyStore;

    public BaselineHmacService(BaselineKeyStore keyStore) {
        this.keyStore = Objects.requireNonNull(keyStore, "keyStore");
    }

    public BaselineKeyStore keyStore() {
        return keyStore;
    }

    public Path signatureFile(Path baselineFile) {
        Path normalized = baselineFile.toAbsolutePath().normalize();
        return normalized.resolveSibling(normalized.getFileName() + ".hmac");
    }

    /** Reads and verifies the on-disk file without creating or repairing any artifact. */
    public Verification verify(Path baselineFile) {
        Path normalized = baselineFile.toAbsolutePath().normalize();
        Path signature = signatureFile(normalized);
        if (!Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
            return new Verification(State.NO_BASELINE, null, "Baseline file is absent");
        }
        if (Files.isSymbolicLink(normalized)
                || !Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS)) {
            return new Verification(State.INVALID_SIGNATURE, null,
                    "Baseline is not a regular file");
        }

        final byte[] baselineBytes;
        try {
            baselineBytes = Files.readAllBytes(normalized);
        } catch (IOException failure) {
            return new Verification(State.STORAGE_ERROR, null,
                    "Baseline could not be read");
        }

        if (!Files.exists(signature, LinkOption.NOFOLLOW_LINKS)) {
            try {
                byte[] existingKey = keyStore.loadKey();
                if (existingKey != null) {
                    Arrays.fill(existingKey, (byte) 0);
                    return new Verification(State.INVALID_SIGNATURE, baselineBytes,
                            "Baseline signature is missing while an HMAC key exists");
                }
            } catch (IOException failure) {
                return new Verification(State.KEY_INVALID, baselineBytes,
                        "Baseline HMAC key is unavailable or not safely readable");
            }
            return new Verification(State.UNSIGNED, baselineBytes,
                    "Baseline has no HMAC signature");
        }
        if (Files.isSymbolicLink(signature)
                || !Files.isRegularFile(signature, LinkOption.NOFOLLOW_LINKS)) {
            return new Verification(State.INVALID_SIGNATURE, baselineBytes,
                    "Baseline signature is not a regular file");
        }

        final byte[] key;
        try {
            key = keyStore.loadKey();
        } catch (IOException failure) {
            return new Verification(State.KEY_INVALID, baselineBytes,
                    "Baseline HMAC key is unavailable or not safely readable");
        }
        if (key == null) {
            return new Verification(State.KEY_MISSING, baselineBytes,
                    "Baseline HMAC key is missing");
        }

        try {
            byte[] expected = parseSignature(Files.readString(signature, StandardCharsets.US_ASCII));
            byte[] actual = calculateMac(key, baselineBytes);
            if (MessageDigest.isEqual(actual, expected)) {
                return new Verification(State.VERIFIED, baselineBytes,
                        "Baseline HMAC signature is valid");
            }
            return new Verification(State.INVALID_SIGNATURE, baselineBytes,
                    "Baseline HMAC signature does not match");
        } catch (IOException | IllegalArgumentException failure) {
            return new Verification(State.INVALID_SIGNATURE, baselineBytes,
                    "Baseline signature is malformed or unreadable");
        } catch (GeneralSecurityException failure) {
            return new Verification(State.STORAGE_ERROR, baselineBytes,
                    "HMAC-SHA256 is unavailable");
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    /** Signs a newly committed baseline; existing signatures are never replaced. */
    public Verification signNewBaseline(Path baselineFile) throws IOException {
        Path normalized = requireRegularBaseline(baselineFile);
        Path signature = signatureFile(normalized);
        if (Files.exists(signature, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileAlreadyExistsException(signature.toString());
        }
        byte[] bytes = Files.readAllBytes(normalized);
        writeNewSignature(signature, bytes, keyStore.loadOrCreateKey());
        Verification verification = verify(normalized);
        if (!verification.verified()) {
            throw new IOException("Saved Baseline signature did not verify: "
                    + verification.state());
        }
        return verification;
    }

    /**
     * Prepares a signature using an existing key without creating or replacing any file.
     */
    public byte[] createSignatureBytes(byte[] baselineBytes) throws IOException {
        Objects.requireNonNull(baselineBytes, "baselineBytes");
        byte[] key = keyStore.loadKey();
        if (key == null) {
            throw new IOException("Baseline HMAC key is missing; it was not regenerated");
        }
        try {
            byte[] mac = calculateMac(key, baselineBytes);
            return (SIGNATURE_HEADER + HexFormat.of().formatHex(mac) + "\n")
                    .getBytes(StandardCharsets.US_ASCII);
        } catch (GeneralSecurityException failure) {
            throw new IOException("HMAC-SHA256 is unavailable", failure);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    /**
     * Atomically replaces an existing signature as part of an explicitly approved
     * Baseline update. The replacement must authenticate the current Baseline bytes,
     * and the previous sidecar must still match the bytes captured before the update.
     */
    public Verification replaceSignatureAfterBaselineUpdate(
            Path baselineFile,
            byte[] replacementSignature,
            byte[] expectedPreviousSignature) throws IOException {
        Path normalized = requireRegularBaseline(baselineFile);
        Objects.requireNonNull(replacementSignature, "replacementSignature");
        Path signature = signatureFile(normalized);
        if (Files.isSymbolicLink(signature)) {
            throw new IOException("Baseline signature path is unsafe");
        }
        boolean currentSignatureExists = Files.exists(signature, LinkOption.NOFOLLOW_LINKS);
        if (expectedPreviousSignature == null) {
            if (currentSignatureExists) {
                throw new IOException("Baseline signature appeared during the approved update");
            }
        } else {
            if (!currentSignatureExists
                    || !Files.isRegularFile(signature, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Existing Baseline signature is missing or unsafe");
            }
            byte[] currentSignature = Files.readAllBytes(signature);
            if (!Arrays.equals(currentSignature, expectedPreviousSignature)) {
                throw new IOException("Baseline signature changed during the approved update");
            }
        }

        byte[] key = keyStore.loadKey();
        if (key == null) {
            throw new IOException("Baseline HMAC key is missing; it was not regenerated");
        }
        try {
            byte[] requestedMac = parseSignature(
                    new String(replacementSignature, StandardCharsets.US_ASCII));
            byte[] actualMac = calculateMac(key, Files.readAllBytes(normalized));
            if (!MessageDigest.isEqual(actualMac, requestedMac)) {
                throw new IOException(
                        "Replacement Baseline signature does not authenticate current bytes");
            }
        } catch (GeneralSecurityException failure) {
            throw new IOException("HMAC-SHA256 is unavailable", failure);
        } finally {
            Arrays.fill(key, (byte) 0);
        }

        replaceFileAtomically(signature, replacementSignature);
        Verification verification = verify(normalized);
        if (!verification.verified()) {
            throw new IOException("Updated Baseline signature did not verify: "
                    + verification.state() + " (" + verification.detail() + ")");
        }
        return verification;
    }

    /**
     * Explicitly authenticates an unsigned legacy Baseline without rewriting it.
     * Callers must obtain user confirmation before invoking this method.
     */
    public Verification migrateUnsignedBaseline(Path baselineFile) throws IOException {
        Verification current = verify(baselineFile);
        if (current.state() != State.UNSIGNED) {
            throw new IOException("Only an unsigned legacy Baseline can be migrated; current "
                    + "state is " + current.state());
        }
        return migrateUnsignedBaseline(baselineFile, current.baselineBytes());
    }

    /** Signs only the exact legacy bytes the caller explicitly reviewed. */
    public Verification migrateUnsignedBaseline(Path baselineFile, byte[] expectedBytes)
            throws IOException {
        Path normalized = requireRegularBaseline(baselineFile);
        Verification before = verify(normalized);
        if (before.state() != State.UNSIGNED) {
            throw new IOException("Only an unsigned legacy Baseline can be migrated; current "
                    + "state is " + before.state());
        }
        byte[] bytes = before.baselineBytes();
        if (!Arrays.equals(Objects.requireNonNull(expectedBytes, "expectedBytes"), bytes)) {
            throw new IOException("Baseline changed after it was reviewed for migration");
        }
        writeNewSignature(signatureFile(normalized), bytes, keyStore.loadOrCreateKey());
        Verification after = verify(normalized);
        if (!after.verified() || !Arrays.equals(bytes, after.baselineBytes())) {
            throw new IOException("Baseline changed during migration or its signature failed");
        }
        return after;
    }

    private Path requireRegularBaseline(Path baselineFile) throws IOException {
        Path normalized = Objects.requireNonNull(baselineFile, "baselineFile")
                .toAbsolutePath().normalize();
        if (Files.isSymbolicLink(normalized)
                || !Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Baseline is missing or is not a regular file: " + normalized);
        }
        return normalized;
    }

    private void writeNewSignature(Path signatureFile, byte[] baselineBytes, byte[] key)
            throws IOException {
        byte[] mac;
        try {
            mac = calculateMac(key, baselineBytes);
        } catch (GeneralSecurityException failure) {
            throw new IOException("HMAC-SHA256 is unavailable", failure);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
        byte[] serialized = (SIGNATURE_HEADER + HexFormat.of().formatHex(mac) + "\n")
                .getBytes(StandardCharsets.US_ASCII);
        try {
            Files.write(signatureFile, serialized,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (FileAlreadyExistsException alreadyExists) {
            throw alreadyExists;
        }
    }

    private void replaceFileAtomically(Path target, byte[] bytes) throws IOException {
        Path parent = target.getParent();
        Path temporary = Files.createTempFile(parent,
                target.getFileName().toString() + ".fim-update-", ".tmp");
        try {
            Files.write(temporary, bytes,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            try {
                Files.move(temporary, target,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private byte[] parseSignature(String serialized) throws IOException {
        String value = serialized.endsWith("\n")
                ? serialized.substring(0, serialized.length() - 1)
                : serialized;
        if (!value.startsWith(SIGNATURE_HEADER)) {
            throw new IOException("Invalid signature header");
        }
        String encoded = value.substring(SIGNATURE_HEADER.length());
        if (!encoded.matches("(?i)[0-9a-f]{64}")) {
            throw new IOException("Invalid signature value");
        }
        byte[] mac = HexFormat.of().parseHex(encoded);
        if (mac.length != MAC_BYTES) {
            throw new IOException("Invalid signature length");
        }
        return mac;
    }

    private byte[] calculateMac(byte[] key, byte[] data) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }
}
