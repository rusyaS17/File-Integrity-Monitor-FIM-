package kz.kaznaru.fim.core;

import kz.kaznaru.fim.model.FileScanResult;
import kz.kaznaru.fim.model.FileStatus;
import kz.kaznaru.fim.model.ScanReport;

import java.io.IOException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/** Compares all files in a folder with the saved baseline. */
public class DirectoryScanner {

    private final IntegrityChecker integrityChecker;

    public DirectoryScanner() {
        this.integrityChecker = new IntegrityChecker();
    }

    public DirectoryScanner(IntegrityChecker integrityChecker) {
        if (integrityChecker == null) {
            throw new IllegalArgumentException("IntegrityChecker must not be null");
        }
        this.integrityChecker = integrityChecker;
    }

    public ScanReport scan(Path directory, Map<String, String> baseline) throws IOException {
        Path monitoredRoot = normalizePath(directory);
        Objects.requireNonNull(baseline, "baseline");
        if (!Files.isDirectory(monitoredRoot)) {
            throw new IOException("Monitored folder does not exist: " + monitoredRoot);
        }
        Path realRoot = monitoredRoot.toRealPath();

        List<FileScanResult> results = new ArrayList<>();
        Set<String> foundPaths = new HashSet<>();

        try (Stream<Path> paths = Files.walk(monitoredRoot)) {
            for (Path path : paths.filter(Files::isRegularFile).toList()) {
                String key = normalize(path);
                foundPaths.add(key);
                String originalHash = baseline.get(key);

                try {
                    Path fileToHash = path;
                    if (Files.isSymbolicLink(path)) {
                        Path realFile = path.toRealPath();
                        if (!realFile.startsWith(realRoot)) {
                            results.add(new FileScanResult(path, FileStatus.ERROR,
                                    "File resolves outside the monitored root", null,
                                    originalHash));
                            continue;
                        }
                        fileToHash = realFile;
                    }
                    String currentHash = integrityChecker.getCurrentHash(fileToHash);
                    if (originalHash == null) {
                        results.add(new FileScanResult(path, FileStatus.NEW,
                                "File is not present in the baseline", currentHash));
                    } else if (!integrityChecker.isHashModified(currentHash, originalHash)) {
                        results.add(new FileScanResult(path, FileStatus.SAFE,
                                "SHA-256 matches the baseline", currentHash, originalHash));
                    } else {
                        results.add(new FileScanResult(path, FileStatus.MODIFIED,
                                "SHA-256 does not match the baseline", currentHash, originalHash));
                    }
                } catch (IOException exception) {
                    results.add(new FileScanResult(path, FileStatus.ERROR,
                            exception.getMessage(), null, originalHash));
                }
            }
        }

        for (String baselinePath : baseline.keySet()) {
            if (!foundPaths.contains(baselinePath)) {
                results.add(new FileScanResult(Path.of(baselinePath), FileStatus.DELETED,
                        "File from the baseline was not found", null, baseline.get(baselinePath)));
            }
        }

        results.sort((first, second) -> first.path().toString()
                .compareToIgnoreCase(second.path().toString()));
        return new ScanReport(List.copyOf(results));
    }

    /** Scans one changed path without traversing the rest of the monitored tree. */
    public Optional<FileScanResult> scanFile(
            Path directory, Path file, Map<String, String> baseline) throws IOException {
        Path monitoredRoot = normalizePath(directory);
        Path normalizedFile = normalizePath(file);
        Objects.requireNonNull(baseline, "baseline");
        if (!normalizedFile.startsWith(monitoredRoot)) {
            throw new IllegalArgumentException(
                    "Changed path is outside the monitored root: " + normalizedFile);
        }
        if (normalizedFile.equals(monitoredRoot)) {
            return Optional.empty();
        }
        if (!Files.isDirectory(monitoredRoot)) {
            throw new IOException("Monitored folder does not exist: " + monitoredRoot);
        }

        String key = normalize(normalizedFile);
        String originalHash = baseline.get(key);
        Path realRoot = monitoredRoot.toRealPath();
        Path realParent;
        try {
            realParent = normalizedFile.getParent().toRealPath();
        } catch (NoSuchFileException missingParent) {
            return Optional.of(deleted(normalizedFile, originalHash));
        } catch (IOException unavailable) {
            return Optional.of(error(normalizedFile, originalHash, unavailable));
        }
        if (!realParent.startsWith(realRoot)) {
            return Optional.of(new FileScanResult(normalizedFile, FileStatus.ERROR,
                    "File parent resolves outside the monitored root", null, originalHash));
        }

        BasicFileAttributes linkAttributes;
        try {
            linkAttributes = Files.readAttributes(
                    normalizedFile, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException missing) {
            return Optional.of(deleted(normalizedFile, originalHash));
        } catch (IOException unavailable) {
            return Optional.of(error(normalizedFile, originalHash, unavailable));
        }

        if (linkAttributes.isDirectory()) {
            return Optional.of(deleted(normalizedFile, originalHash));
        }

        Path realFile;
        try {
            realFile = normalizedFile.toRealPath();
        } catch (NoSuchFileException missingTarget) {
            return Optional.of(deleted(normalizedFile, originalHash));
        } catch (IOException unavailable) {
            return Optional.of(error(normalizedFile, originalHash, unavailable));
        }
        if (!realFile.startsWith(realRoot)) {
            return Optional.of(new FileScanResult(normalizedFile, FileStatus.ERROR,
                    "File resolves outside the monitored root", null, originalHash));
        }

        BasicFileAttributes fileAttributes;
        try {
            fileAttributes = Files.readAttributes(realFile, BasicFileAttributes.class);
        } catch (NoSuchFileException missingTarget) {
            return Optional.of(deleted(normalizedFile, originalHash));
        } catch (IOException unavailable) {
            return Optional.of(error(normalizedFile, originalHash, unavailable));
        }
        if (!fileAttributes.isRegularFile()) {
            return Optional.of(deleted(normalizedFile, originalHash));
        }

        try {
            String currentHash = integrityChecker.getCurrentHash(realFile);
            if (originalHash == null) {
                return Optional.of(new FileScanResult(normalizedFile, FileStatus.NEW,
                        "File is not present in the baseline", currentHash));
            }
            if (!integrityChecker.isHashModified(currentHash, originalHash)) {
                return Optional.of(new FileScanResult(normalizedFile, FileStatus.SAFE,
                        "SHA-256 matches the baseline", currentHash, originalHash));
            }
            return Optional.of(new FileScanResult(normalizedFile, FileStatus.MODIFIED,
                    "SHA-256 does not match the baseline", currentHash, originalHash));
        } catch (NoSuchFileException disappearedDuringHash) {
            return Optional.of(deleted(normalizedFile, originalHash));
        } catch (IOException unavailable) {
            return Optional.of(error(normalizedFile, originalHash, unavailable));
        }
    }

    private FileScanResult deleted(Path file, String baselineHash) {
        return new FileScanResult(file, FileStatus.DELETED,
                "File is no longer a regular file", null, baselineHash);
    }

    private FileScanResult error(Path file, String baselineHash, IOException failure) {
        return new FileScanResult(file, FileStatus.ERROR,
                failure.getMessage() == null ? failure.getClass().getSimpleName()
                        : failure.getMessage(),
                null, baselineHash);
    }

    private Path normalizePath(Path path) {
        return Objects.requireNonNull(path, "path").toAbsolutePath().normalize();
    }

    private String normalize(Path path) {
        return normalizePath(path).toString();
    }
}
