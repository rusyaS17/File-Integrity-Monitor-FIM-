package kz.kaznaru.fim.testutil;

import kz.kaznaru.fim.security.BaselineHmacService;
import kz.kaznaru.fim.security.BaselineKeyStore;

import java.io.IOException;
import java.nio.file.Path;

/** Per-test isolated HMAC key fixtures; never touches the developer's user profile. */
public final class TestHmacSupport {

    private TestHmacSupport() {
    }

    public static BaselineKeyStore keyStore(Path temporaryDirectory) {
        return new BaselineKeyStore(temporaryDirectory.resolve("test-secrets")
                .resolve("baseline-hmac.key"));
    }

    public static BaselineHmacService service(Path temporaryDirectory) {
        return new BaselineHmacService(keyStore(temporaryDirectory));
    }

    public static void signBaseline(Path temporaryDirectory, Path baselineFile)
            throws IOException {
        service(temporaryDirectory).signNewBaseline(baselineFile);
    }
}
