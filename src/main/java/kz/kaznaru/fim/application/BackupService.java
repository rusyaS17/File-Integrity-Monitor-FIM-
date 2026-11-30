package kz.kaznaru.fim.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import kz.kaznaru.fim.application.BaselineRuntimeCoordinator.OperationLease;
import kz.kaznaru.fim.core.HashCalculator;
import kz.kaznaru.fim.database.EventRepository;
import kz.kaznaru.fim.database.FileEventRecord;
import kz.kaznaru.fim.model.BackupFile;
import kz.kaznaru.fim.model.BackupManifest;
import kz.kaznaru.fim.model.BackupStatus;
import kz.kaznaru.fim.model.BackupSummary;
import kz.kaznaru.fim.model.EventType;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Creates, enumerates, and safely resolves backups of the active Baseline files. */
public final class BackupService {

    private static final Pattern BACKUP_ID =
            Pattern.compile("backup-[0-9]{8}-[0-9]{6}-[a-f0-9]{8}");
    private static final DateTimeFormatter BACKUP_ID_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT)
                    .withZone(ZoneOffset.UTC);
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private final Path monitoredRoot;
    private final Path baselineFile;
    private final Path backupsDirectory;
    private final BaselineRuntimeCoordinator baselineCoordinator;
    private final HashCalculator hashCalculator;
    private final EventRepository eventRepository;
    private final Clock clock;

    public BackupService(
            ApplicationConfiguration configuration,
            BaselineRuntimeCoordinator baselineCoordinator,
            HashCalculator hashCalculator,
            EventRepository eventRepository) {
        this(configuration.monitoredDirectory(), configuration.baselineFile(),
                configuration.backupsDirectory(),
                baselineCoordinator, hashCalculator, eventRepository, Clock.systemUTC());
    }

    BackupService(
            Path monitoredRoot,
            Path baselineFile,
            Path backupsDirectory,
            BaselineRuntimeCoordinator baselineCoordinator,
            HashCalculator hashCalculator,
            EventRepository eventRepository,
            Clock clock) {
        this.monitoredRoot = Objects.requireNonNull(monitoredRoot, "monitoredRoot")
                .toAbsolutePath().normalize();
        this.baselineFile = Objects.requireNonNull(baselineFile, "baselineFile")
                .toAbsolutePath().normalize();
        this.backupsDirectory = Objects.requireNonNull(backupsDirectory, "backupsDirectory")
                .toAbsolutePath().normalize();
        this.baselineCoordinator = Objects.requireNonNull(
                baselineCoordinator, "baselineCoordinator");
        this.hashCalculator = Objects.requireNonNull(hashCalculator, "hashCalculator");
        this.eventRepository = Objects.requireNonNull(eventRepository, "eventRepository");
        this.clock = Objects.requireNonNull(clock, "clock");
        if (this.backupsDirectory.startsWith(this.monitoredRoot)) {
            throw new IllegalArgumentException("Backups must be stored outside monitored");
        }
    }

    public Path backupsDirectory() {
        return backupsDirectory;
    }

    Path monitoredRoot() {
        return monitoredRoot;
    }

    public int protectedFileCount() {
        return baselineCoordinator.snapshot().entryCount();
    }

    /** Creates no directories and writes nothing when there are no backups to list. */
    public List<BackupSummary> listBackups() throws IOException {
        if (!Files.exists(backupsDirectory, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        validateBackupsDirectory();
        List<BackupSummary> summaries = new ArrayList<>();
        try (Stream<Path> children = Files.list(backupsDirectory)) {
            for (Path child : children.filter(path ->
                    !path.getFileName().toString().startsWith(".")
                            && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)).toList()) {
                String id = child.getFileName().toString();
                try {
                    BackupManifest manifest = readManifest(id);
                    summaries.add(new BackupSummary(id, manifest.createdAt(),
                            manifest.totalFiles(), BackupStatus.AVAILABLE));
                } catch (IOException | RuntimeException exception) {
                    BackupStatus status = Files.exists(child.resolve("manifest.json"),
                            LinkOption.NOFOLLOW_LINKS)
                            ? BackupStatus.CORRUPTED : BackupStatus.NOT_AVAILABLE;
                    summaries.add(new BackupSummary(id, "", 0, status));
                }
            }
        }
        summaries.sort(Comparator.comparing(BackupSummary::createdAt)
                .thenComparing(BackupSummary::backupId).reversed());
        return List.copyOf(summaries);
    }

    public BackupManifest getBackup(String backupId) throws IOException {
        return readManifest(backupId);
    }

    boolean backupDirectoryPresent(String backupId) {
        if (backupId == null || !BACKUP_ID.matcher(backupId).matches()) {
            return false;
        }
        Path directory = backupsDirectory.resolve(backupId).normalize();
        return directory.startsWith(backupsDirectory)
                && Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                && !Files.isSymbolicLink(directory);
    }

    /** Creates a complete backup and publishes it only after files and manifest are verified. */
    public BackupManifest createBackup() throws IOException, SQLException {
        Instant createdAt = Instant.now(clock);
        String backupId = createBackupId(createdAt);
        Path stagingDirectory = null;
        BackupManifest manifest;

        OperationLease acquiredLease;
        try {
            acquiredLease = baselineCoordinator.acquireOperation();
        } catch (RuntimeException failure) {
            try {
                recordOperationEvent(EventType.BACKUP_FAILED, backupId,
                        null, null, "Backup creation failed: " + safeMessage(failure));
            } catch (SQLException loggingFailure) {
                failure.addSuppressed(loggingFailure);
            }
            throw failure;
        }

        try (OperationLease lease = acquiredLease) {
            try {
                validateBackupsLocation(true);
                if (!Files.isRegularFile(baselineFile, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("An existing Baseline is required to create a backup");
                }
                if (!lease.snapshot().monitoredRoot().equals(monitoredRoot)) {
                    throw new IOException("Active Baseline belongs to a different monitored root");
                }
                Files.createDirectories(backupsDirectory);
                validateBackupsDirectory();
                stagingDirectory = Files.createTempDirectory(
                        backupsDirectory, "." + backupId + ".tmp-");

                List<Map.Entry<String, String>> entries = lease.snapshot().entries().entrySet()
                        .stream().sorted(Map.Entry.comparingByKey()).toList();
                List<BackupFile> backupFiles = new ArrayList<>(entries.size());
                Set<String> destinationPaths = new HashSet<>();
                Path filesDirectory = stagingDirectory.resolve("files");

                for (Map.Entry<String, String> entry : entries) {
                    Path source = resolveBaselineSource(entry.getKey());
                    String sourceHash = hashCalculator.calculateSHA256(source);
                    if (!sourceHash.equalsIgnoreCase(entry.getValue())) {
                        throw new IOException("Protected file differs from Baseline: " + source);
                    }

                    Path relative = monitoredRoot.relativize(source);
                    String relativeValue = toManifestPath(relative);
                    String originalPath = "monitored/" + relativeValue;
                    String backupPath = "files/" + relativeValue;
                    if (!destinationPaths.add(backupPath)) {
                        throw new IOException("Duplicate path in active Baseline: " + source);
                    }

                    Path destination = resolveRelativePath(stagingDirectory, backupPath, "files");
                    Files.createDirectories(destination.getParent());
                    Files.copy(source, destination);
                    String copiedHash = hashCalculator.calculateSHA256(destination);
                    if (!copiedHash.equalsIgnoreCase(entry.getValue())) {
                        throw new IOException("Backup hash verification failed for " + source);
                    }
                    backupFiles.add(new BackupFile(
                            originalPath,
                            backupPath,
                            copiedHash,
                            Files.size(destination)));
                }

                manifest = new BackupManifest(
                        backupId, createdAt.toString(), backupFiles.size(), backupFiles);
                writeManifest(stagingDirectory, manifest);
                Path publishedDirectory = backupsDirectory.resolve(backupId);
                if (Files.exists(publishedDirectory, LinkOption.NOFOLLOW_LINKS)) {
                    throw new FileAlreadyExistsException(publishedDirectory.toString());
                }
                moveDirectory(stagingDirectory, publishedDirectory);
                stagingDirectory = null;
            } catch (IOException | RuntimeException failure) {
                deleteStagingDirectory(stagingDirectory, failure);
                try {
                    recordOperationEvent(EventType.BACKUP_FAILED, backupId,
                            null, null, "Backup creation failed: " + safeMessage(failure));
                } catch (SQLException loggingFailure) {
                    failure.addSuppressed(loggingFailure);
                }
                throw failure;
            }

            recordFileEvents(EventType.BACKUP_CREATED, backupId, manifest.files());
            return manifest;
        }
    }

    BackupManifest readManifest(String backupId) throws IOException {
        Path backupDirectory = resolveBackupDirectory(backupId);
        Path manifestFile = backupDirectory.resolve("manifest.json");
        if (!Files.isRegularFile(manifestFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Backup manifest is missing: " + backupId);
        }
        if (Files.isSymbolicLink(manifestFile)) {
            throw new IOException("Backup manifest must not be a symbolic link");
        }

        BackupManifest manifest;
        try (var input = Files.newInputStream(manifestFile)) {
            manifest = JSON.readValue(input, BackupManifest.class);
        }
        validateManifest(backupId, manifest);
        return manifest;
    }

    Path resolveBackupFile(String backupId, BackupFile file) throws IOException {
        Objects.requireNonNull(file, "file");
        BackupManifest manifest = readManifest(backupId);
        if (!manifest.files().contains(file)) {
            throw new IOException("File is not listed in the selected backup manifest");
        }
        Path backupDirectory = resolveBackupDirectory(backupId);
        Path storedFile = resolveRelativePath(backupDirectory, file.backupPath(), "files");
        ensureNoSymlinkComponents(backupDirectory.resolve("files"),
                backupDirectory.resolve("files").relativize(storedFile), true);
        return storedFile;
    }

    Path resolveMonitoredFile(String originalPath) throws IOException {
        Path relative = validateManifestPath(originalPath, "monitored");
        Path target = monitoredRoot.resolve(withoutPrefix(relative)).normalize();
        if (!target.startsWith(monitoredRoot) || target.equals(monitoredRoot)) {
            throw new IOException("Restore target is outside the monitored directory");
        }
        return target;
    }

    void recordOperationEvent(
            EventType type,
            String filePath,
            String oldHash,
            String newHash,
            String details) throws SQLException {
        eventRepository.saveOperationalEvent(
                monitoredRoot.toString(), filePath, type, oldHash, newHash, details);
    }

    void recordFileEvents(EventType type, String backupId, List<BackupFile> files)
            throws SQLException {
        if (files.isEmpty()) {
            recordOperationEvent(type, backupId, null, null,
                    type.name() + " for empty Baseline backup " + backupId);
            return;
        }
        List<FileEventRecord> events = new ArrayList<>(files.size());
        for (BackupFile file : files) {
            String absolutePath;
            try {
                absolutePath = resolveMonitoredFile(file.originalPath()).toString();
            } catch (IOException invalidManifestPath) {
                absolutePath = file.originalPath();
            }
            events.add(new FileEventRecord(0, null, monitoredRoot.toString(), absolutePath,
                    type, null, file.sha256(), type.name() + " in " + backupId,
                    DateTimeFormatter.ISO_INSTANT.format(Instant.now(clock))));
        }
        eventRepository.saveOperationalEvents(events);
    }

    private Path resolveBaselineSource(String pathValue) throws IOException {
        Path source;
        try {
            source = Path.of(pathValue).toAbsolutePath().normalize();
        } catch (RuntimeException exception) {
            throw new IOException("Invalid Baseline path: " + pathValue, exception);
        }
        if (!source.startsWith(monitoredRoot) || source.equals(monitoredRoot)) {
            throw new IOException("Baseline path is outside monitored: " + pathValue);
        }
        Path relative = monitoredRoot.relativize(source);
        ensureNoSymlinkComponents(monitoredRoot, relative, true);
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Protected file is missing or not a regular file: " + source);
        }
        return source;
    }

    private void validateManifest(String expectedId, BackupManifest manifest) throws IOException {
        if (manifest == null || !expectedId.equals(manifest.backupId())
                || !BACKUP_ID.matcher(manifest.backupId()).matches()) {
            throw new IOException("Backup manifest identity is invalid");
        }
        if (manifest.createdAt() == null || manifest.createdAt().isBlank()
                || manifest.totalFiles() < 0 || manifest.files() == null
                || manifest.totalFiles() != manifest.files().size()) {
            throw new IOException("Backup manifest metadata is invalid");
        }
        Set<String> originals = new HashSet<>();
        Set<String> backupPaths = new HashSet<>();
        for (BackupFile file : manifest.files()) {
            if (file == null || file.fileSize() < 0
                    || file.sha256() == null
                    || !file.sha256().matches("(?i)[0-9a-f]{64}")) {
                throw new IOException("Backup manifest contains an invalid file entry");
            }
            Path originalRelative = validateManifestPath(file.originalPath(), "monitored");
            Path storedRelative = validateManifestPath(file.backupPath(), "files");
            String expectedStored = "files/" + toManifestPath(withoutPrefix(originalRelative));
            if (!expectedStored.equals(file.backupPath())) {
                throw new IOException("Backup file path does not match its original path");
            }
            if (!originals.add(file.originalPath()) || !backupPaths.add(storedRelative.toString())) {
                throw new IOException("Backup manifest contains duplicate file paths");
            }
        }
    }

    private Path resolveBackupDirectory(String backupId) throws IOException {
        if (backupId == null || !BACKUP_ID.matcher(backupId).matches()) {
            throw new IOException("Invalid backup identifier");
        }
        validateBackupsDirectory();
        Path directory = backupsDirectory.resolve(backupId).normalize();
        if (!directory.startsWith(backupsDirectory) || directory.equals(backupsDirectory)
                || Files.isSymbolicLink(directory)
                || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Backup is not available: " + backupId);
        }
        return directory;
    }

    private Path resolveRelativePath(Path root, String value, String expectedFirstSegment)
            throws IOException {
        Path relative = validateManifestPath(value, expectedFirstSegment);
        Path resolved = root.resolve(relative).normalize();
        if (!resolved.startsWith(root) || resolved.equals(root)) {
            throw new IOException("Backup path escapes its permitted directory");
        }
        return resolved;
    }

    private Path validateManifestPath(String value, String expectedFirstSegment)
            throws IOException {
        if (value == null || value.isBlank() || value.indexOf('\\') >= 0
                || value.indexOf(':') >= 0 || value.startsWith("/")) {
            throw new IOException("Manifest contains an invalid relative path");
        }
        String[] segments = value.split("/", -1);
        if (segments.length < 2 || !expectedFirstSegment.equals(segments[0])) {
            throw new IOException("Manifest path must begin with " + expectedFirstSegment + "/");
        }
        for (String segment : segments) {
            if (segment.isBlank() || segment.equals(".") || segment.equals("..")) {
                throw new IOException("Manifest path contains an unsafe segment");
            }
        }
        Path relative = Path.of(String.join(java.io.File.separator, segments));
        if (relative.isAbsolute() || relative.normalize().startsWith("..")) {
            throw new IOException("Manifest path is not a safe relative path");
        }
        return relative;
    }

    private void validateBackupsLocation(boolean creating) throws IOException {
        if (backupsDirectory.startsWith(monitoredRoot)) {
            throw new IOException("Backup storage must be outside monitored");
        }
        if (!creating && !Files.exists(backupsDirectory, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.exists(backupsDirectory, LinkOption.NOFOLLOW_LINKS)) {
            validateBackupsDirectory();
        }
    }

    private void validateBackupsDirectory() throws IOException {
        if (Files.isSymbolicLink(backupsDirectory)
                || !Files.isDirectory(backupsDirectory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Backup storage is not a safe directory: " + backupsDirectory);
        }
        Path realMonitored = monitoredRoot.toRealPath();
        Path realBackups = backupsDirectory.toRealPath();
        if (realBackups.startsWith(realMonitored)) {
            throw new IOException("Backup storage resolves inside monitored");
        }
    }

    private void ensureNoSymlinkComponents(Path root, Path relative, boolean includeFile)
            throws IOException {
        if (Files.isSymbolicLink(root)) {
            throw new IOException("Symbolic links are not allowed in protected paths: " + root);
        }
        Path current = root;
        int end = includeFile ? relative.getNameCount() : relative.getNameCount() - 1;
        for (int index = 0; index < end; index++) {
            current = current.resolve(relative.getName(index));
            if (Files.isSymbolicLink(current)) {
                throw new IOException("Symbolic links are not allowed in protected paths: "
                        + current);
            }
        }
    }

    private void writeManifest(Path directory, BackupManifest manifest) throws IOException {
        Path manifestFile = directory.resolve("manifest.json");
        try (var output = Files.newOutputStream(manifestFile)) {
            JSON.writeValue(output, manifest);
        }
    }

    private void moveDirectory(Path source, Path destination) throws IOException {
        try {
            Files.move(source, destination, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(source, destination);
        }
    }

    private void deleteStagingDirectory(Path stagingDirectory, Throwable failure) {
        if (stagingDirectory == null || !Files.exists(stagingDirectory, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            Files.walkFileTree(stagingDirectory, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
                        throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path directory, IOException error)
                        throws IOException {
                    if (error != null) {
                        throw error;
                    }
                    Files.delete(directory);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException cleanupFailure) {
            failure.addSuppressed(cleanupFailure);
        }
    }

    private String createBackupId(Instant instant) {
        return "backup-" + BACKUP_ID_TIME.format(instant) + "-"
                + UUID.randomUUID().toString().substring(0, 8).toLowerCase(Locale.ROOT);
    }

    private String toManifestPath(Path path) {
        return path.toString().replace('\\', '/');
    }

    private Path withoutPrefix(Path path) {
        return path.subpath(1, path.getNameCount());
    }

    private String safeMessage(Throwable failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank()
                ? failure.getClass().getSimpleName() : message;
    }
}
