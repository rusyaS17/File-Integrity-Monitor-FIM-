package kz.kaznaru.fim.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class BaselineHmacServiceTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void signsAndRepeatedlyVerifiesExactBaselineBytes() throws Exception {
        Path baseline = baseline("#FIM_BASELINE_V2\nentry-a|aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\n");
        BaselineHmacService service = service("primary-key");

        assertEquals(BaselineHmacService.State.VERIFIED,
                service.signNewBaseline(baseline).state());
        assertEquals(BaselineHmacService.State.VERIFIED, service.verify(baseline).state());
        assertEquals(BaselineHmacService.State.VERIFIED, service.verify(baseline).state());
        assertTrue(Files.isRegularFile(service.signatureFile(baseline)));
        assertFalse(Files.readString(baseline).contains("HMAC"));
    }

    @Test
    void rejectsChangedBaselineBytesAndEntryOrdering() throws Exception {
        Path baseline = baseline("#FIM_BASELINE_V2\nfirst|aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\n"
                + "second|bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\n");
        BaselineHmacService service = service("ordering-key");
        service.signNewBaseline(baseline);

        Files.writeString(baseline, "#FIM_BASELINE_V2\nsecond|bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\n"
                + "first|aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\n");

        assertEquals(BaselineHmacService.State.INVALID_SIGNATURE,
                service.verify(baseline).state());
    }

    @Test
    void rejectsWrongKey() throws Exception {
        Path baseline = baseline("baseline bytes\n");
        BaselineHmacService signingService = service("original-key");
        signingService.signNewBaseline(baseline);
        BaselineHmacService verificationService = service("different-key");
        verificationService.keyStore().loadOrCreateKey();

        assertEquals(BaselineHmacService.State.INVALID_SIGNATURE,
                verificationService.verify(baseline).state());
    }

    @Test
    void reportsMissingKeyWithoutGeneratingOne() throws Exception {
        Path baseline = baseline("baseline bytes\n");
        BaselineHmacService service = service("missing-key");
        service.signNewBaseline(baseline);
        Files.delete(service.keyStore().keyFile());

        assertEquals(BaselineHmacService.State.KEY_MISSING, service.verify(baseline).state());
        assertThrows(Exception.class, () -> service.migrateUnsignedBaseline(baseline));
        assertFalse(Files.exists(service.keyStore().keyFile()));
    }

    @Test
    void rejectsMalformedSignatureWithoutReplacingItOrGeneratingKey() throws Exception {
        Path baseline = baseline("baseline bytes\n");
        BaselineHmacService service = service("corrupt-signature");
        service.signNewBaseline(baseline);
        Path signature = service.signatureFile(baseline);
        Files.writeString(signature, "tampered");
        byte[] malformedSignature = Files.readAllBytes(signature);

        assertEquals(BaselineHmacService.State.INVALID_SIGNATURE, service.verify(baseline).state());
        assertArrayEquals(malformedSignature, Files.readAllBytes(signature));
        assertThrows(Exception.class, () -> service.migrateUnsignedBaseline(baseline));
        assertArrayEquals(malformedSignature, Files.readAllBytes(signature));
    }

    @Test
    void rejectsMissingSignatureWhenKeyAlreadyExists() throws Exception {
        Path baseline = baseline("baseline bytes\\n");
        BaselineHmacService service = service("missing-signature");
        service.signNewBaseline(baseline);
        Path signature = service.signatureFile(baseline);
        Files.delete(signature);

        assertEquals(BaselineHmacService.State.INVALID_SIGNATURE,
                service.verify(baseline).state());
        assertThrows(Exception.class, () -> service.migrateUnsignedBaseline(baseline));
        assertFalse(Files.exists(signature));
        assertTrue(Files.exists(service.keyStore().keyFile()));
    }

    @Test
    void explicitLegacyMigrationSignsWithoutRewritingBaseline() throws Exception {
        byte[] legacyBytes = ("#FIM_BASELINE_V2\nlegacy|"
                + "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef\n")
                .getBytes(StandardCharsets.UTF_8);
        Path baseline = temporaryDirectory.resolve("legacy-baseline.txt");
        Files.write(baseline, legacyBytes);
        BaselineHmacService service = service("migration-key");

        assertEquals(BaselineHmacService.State.UNSIGNED, service.verify(baseline).state());
        assertEquals(BaselineHmacService.State.VERIFIED,
                service.migrateUnsignedBaseline(baseline).state());
        assertArrayEquals(legacyBytes, Files.readAllBytes(baseline));
        assertThrows(Exception.class, () -> service.migrateUnsignedBaseline(baseline));
        assertArrayEquals(legacyBytes, Files.readAllBytes(baseline));
    }

    @Test
    void reportsUnsignedBaselineWithoutCreatingAKey() throws Exception {
        Path baseline = baseline("legacy\n");
        BaselineHmacService service = service("no-auto-key");

        assertEquals(BaselineHmacService.State.UNSIGNED, service.verify(baseline).state());
        assertFalse(Files.exists(service.keyStore().keyFile()));
    }

    private Path baseline(String value) throws Exception {
        Path baseline = temporaryDirectory.resolve("baseline.txt");
        Files.writeString(baseline, value, StandardCharsets.UTF_8);
        return baseline;
    }

    private BaselineHmacService service(String keyDirectoryName) {
        Path keyFile = temporaryDirectory.resolve(keyDirectoryName)
                .resolve("baseline-hmac.key");
        return new BaselineHmacService(new BaselineKeyStore(keyFile));
    }
}
