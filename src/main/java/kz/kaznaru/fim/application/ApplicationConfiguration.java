package kz.kaznaru.fim.application;

import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;

/** Centralized locations used by the console application. */
public final class ApplicationConfiguration {

    public static final String BASE_DIRECTORY_PROPERTY = "fim.base-dir";
    public static final String BASE_DIRECTORY_ENVIRONMENT = "FIM_BASE_DIR";
    public static final String WATCH_DEBOUNCE_PROPERTY = "fim.watch-debounce-ms";
    public static final String WATCH_DEBOUNCE_ENVIRONMENT = "FIM_WATCH_DEBOUNCE_MS";
    public static final String RECONCILIATION_INTERVAL_PROPERTY =
            "fim.reconciliation-interval-ms";
    public static final String RECONCILIATION_INTERVAL_ENVIRONMENT =
            "FIM_RECONCILIATION_INTERVAL_MS";
    public static final String API_PORT_PROPERTY = "fim.api.port";
    public static final String API_PORT_ENVIRONMENT = "FIM_API_PORT";
    public static final int DEFAULT_API_PORT = 8080;
    public static final Duration DEFAULT_WATCH_DEBOUNCE = Duration.ofMillis(250);
    public static final Duration DEFAULT_RECONCILIATION_INTERVAL = Duration.ofSeconds(30);

    private final Path applicationDirectory;
    private final Path monitoredDirectory;
    private final Path baselineFile;
    private final Path databaseFile;
    private final Path backupsDirectory;
    private final Duration watchDebounceDuration;
    private final Duration reconciliationInterval;
    private final int apiPort;

    private ApplicationConfiguration(
            Path applicationDirectory,
            Duration watchDebounceDuration,
            Duration reconciliationInterval,
            int apiPort) {
        this.applicationDirectory = applicationDirectory.toAbsolutePath().normalize();
        this.monitoredDirectory = this.applicationDirectory.resolve("monitored").normalize();
        this.baselineFile = this.applicationDirectory.resolve("baseline.txt").normalize();
        this.databaseFile = this.applicationDirectory.resolve("fim.db").normalize();
        this.backupsDirectory = this.applicationDirectory.resolve("backups").normalize();
        this.watchDebounceDuration = watchDebounceDuration;
        this.reconciliationInterval = reconciliationInterval;
        this.apiPort = apiPort;
    }

    public static ApplicationConfiguration forDirectory(Path directory) {
        return forDirectory(directory,
                configuredDuration(WATCH_DEBOUNCE_PROPERTY, WATCH_DEBOUNCE_ENVIRONMENT,
                        DEFAULT_WATCH_DEBOUNCE),
                configuredDuration(RECONCILIATION_INTERVAL_PROPERTY,
                        RECONCILIATION_INTERVAL_ENVIRONMENT,
                        DEFAULT_RECONCILIATION_INTERVAL),
                configuredPort());
    }

    public static ApplicationConfiguration forDirectory(
            Path directory,
            Duration watchDebounceDuration,
            Duration reconciliationInterval) {
        return forDirectory(directory, watchDebounceDuration, reconciliationInterval,
                configuredPort());
    }

    public static ApplicationConfiguration forDirectory(
            Path directory,
            Duration watchDebounceDuration,
            Duration reconciliationInterval,
            int apiPort) {
        if (directory == null) {
            throw new IllegalArgumentException("Application directory must not be null");
        }
        if (watchDebounceDuration == null || watchDebounceDuration.isNegative()) {
            throw new IllegalArgumentException("Watch debounce duration must not be negative");
        }
        if (reconciliationInterval == null
                || reconciliationInterval.isZero()
                || reconciliationInterval.isNegative()) {
            throw new IllegalArgumentException("Reconciliation interval must be positive");
        }
        if (apiPort < 0 || apiPort > 65535) {
            throw new IllegalArgumentException("API port must be between 0 and 65535");
        }
        return new ApplicationConfiguration(
                directory, watchDebounceDuration, reconciliationInterval, apiPort);
    }

    public static ApplicationConfiguration defaults() {
        String propertyDirectory = System.getProperty(BASE_DIRECTORY_PROPERTY);
        if (propertyDirectory != null && !propertyDirectory.isBlank()) {
            return forDirectory(Path.of(propertyDirectory).toAbsolutePath());
        }

        String environmentDirectory = System.getenv(BASE_DIRECTORY_ENVIRONMENT);
        if (environmentDirectory != null && !environmentDirectory.isBlank()) {
            return forDirectory(Path.of(environmentDirectory).toAbsolutePath());
        }

        Path currentDirectory = Path.of("").toAbsolutePath().normalize();
        Path projectDirectory = findProjectDirectory(currentDirectory);
        if (projectDirectory != null) {
            return forDirectory(projectDirectory);
        }

        projectDirectory = findProjectDirectoryFromCodeSource();
        if (projectDirectory != null) {
            return forDirectory(projectDirectory);
        }

        return forDirectory(currentDirectory);
    }

    public Path applicationDirectory() {
        return applicationDirectory;
    }

    public Path monitoredDirectory() {
        return monitoredDirectory;
    }

    public Path baselineFile() {
        return baselineFile;
    }

    public Path databaseFile() {
        return databaseFile;
    }

    public Path backupsDirectory() {
        return backupsDirectory;
    }

    public Duration watchDebounceDuration() {
        return watchDebounceDuration;
    }

    public Duration reconciliationInterval() {
        return reconciliationInterval;
    }

    public int apiPort() {
        return apiPort;
    }

    private static int configuredPort() {
        String value = System.getProperty(API_PORT_PROPERTY);
        if (value == null || value.isBlank()) {
            value = System.getenv(API_PORT_ENVIRONMENT);
        }
        if (value == null || value.isBlank()) {
            return DEFAULT_API_PORT;
        }
        try {
            int port = Integer.parseInt(value);
            if (port < 0 || port > 65535) {
                throw new IllegalArgumentException(
                        "API port must be between 0 and 65535: " + value);
            }
            return port;
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException(
                    "Invalid port value for " + API_PORT_PROPERTY + ": " + value,
                    exception);
        }
    }

    private static Duration configuredDuration(
            String propertyName, String environmentName, Duration defaultValue) {
        String value = System.getProperty(propertyName);
        if (value == null || value.isBlank()) {
            value = System.getenv(environmentName);
        }
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        try {
            long milliseconds = Long.parseLong(value);
            return Duration.ofMillis(milliseconds);
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException(
                    "Invalid millisecond value for " + propertyName + ": " + value,
                    exception);
        }
    }

    private static Path findProjectDirectory(Path start) {
        Path candidate = start.toAbsolutePath().normalize();
        for (int depth = 0; candidate != null && depth < 10; depth++) {
            if (Files.isRegularFile(candidate.resolve("pom.xml"))) {
                return candidate;
            }
            candidate = candidate.getParent();
        }
        return null;
    }

    private static Path findProjectDirectoryFromCodeSource() {
        try {
            Path codeLocation = Paths.get(ApplicationConfiguration.class
                    .getProtectionDomain()
                    .getCodeSource()
                    .getLocation()
                    .toURI())
                    .toAbsolutePath()
                    .normalize();

            Path candidate = Files.isRegularFile(codeLocation) ? codeLocation.getParent() : codeLocation;
            for (int depth = 0; candidate != null && depth < 10; depth++) {
                Path projectDirectory = findProjectDirectory(candidate);
                if (projectDirectory != null) {
                    return projectDirectory;
                }
                candidate = candidate.getParent();
            }
            return null;
        } catch (URISyntaxException | SecurityException exception) {
            return null;
        }
    }
}
