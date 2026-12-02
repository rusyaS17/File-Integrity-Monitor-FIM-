package kz.kaznaru.fim.application;

import kz.kaznaru.fim.core.BaselineSnapshot;
import kz.kaznaru.fim.core.DirectoryScanner;
import kz.kaznaru.fim.core.FileWatchEvent;
import kz.kaznaru.fim.core.HashCalculator;
import kz.kaznaru.fim.core.IntegrityChecker;
import kz.kaznaru.fim.database.DatabaseManager;
import kz.kaznaru.fim.database.EventRepository;
import kz.kaznaru.fim.database.FileEventRecord;
import kz.kaznaru.fim.database.FileRepository;
import kz.kaznaru.fim.model.EventType;
import kz.kaznaru.fim.model.FileStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class EventProcessorTest {

    @TempDir
    Path temporaryDirectory;

    private Path root;
    private DatabaseManager databaseManager;
    private FileRepository fileRepository;
    private EventRepository eventRepository;
    private ScanPersistenceService persistenceService;

    @BeforeEach
    void setUp() throws Exception {
        root = Files.createDirectory(temporaryDirectory.resolve("monitored"));
        databaseManager = new DatabaseManager(temporaryDirectory.resolve("fim.sqlite"));
        databaseManager.initializeSchema();
        fileRepository = new FileRepository(databaseManager);
        eventRepository = new EventRepository(databaseManager);
        persistenceService = new ScanPersistenceService(databaseManager);
    }

    @Test
    void modificationHashesOnlyTheChangedFileAndPreservesSiblingState() throws Exception {
        Path changed = write("changed.txt", "trusted changed");
        Path sibling = write("sibling.txt", "trusted sibling");
        Map<String, String> baseline = Map.of(
                key(changed), hash(changed),
                key(sibling), hash(sibling));
        CountingIntegrityChecker checker = new CountingIntegrityChecker();
        EventProcessor processor = processor(baseline, new DirectoryScanner(checker));
        processor.reconcile();
        checker.clear();

        Files.writeString(changed, "changed contents");
        processor.process(new FileWatchEvent(changed, FileWatchEvent.Kind.MODIFY, null));

        assertOnlyPhysicalFileHashed(changed, checker);
        assertEquals(FileStatus.MODIFIED,
                fileRepository.findByPath(root.toString(), key(changed)).orElseThrow().status());
        assertEquals(FileStatus.SAFE,
                fileRepository.findByPath(root.toString(), key(sibling)).orElseThrow().status());
        assertEquals(List.of(EventType.NEW, EventType.MODIFIED), eventTypes(changed));
    }

    @Test
    void creationPersistsOneNewObservation() throws Exception {
        Path created = write("created.txt", "new contents");
        CountingIntegrityChecker checker = new CountingIntegrityChecker();
        EventProcessor processor = processor(Map.of(), new DirectoryScanner(checker));

        processor.process(new FileWatchEvent(created, FileWatchEvent.Kind.CREATE, null));

        assertOnlyPhysicalFileHashed(created, checker);
        assertEquals(FileStatus.NEW,
                fileRepository.findByPath(root.toString(), key(created)).orElseThrow().status());
        assertEquals(List.of(EventType.NEW), eventTypes(created));
    }

    @Test
    void deletionBeforeProcessingUpdatesOnlyTheKnownFileAndRepeatedDeleteIsIdempotent()
            throws Exception {
        Path deleted = write("deleted.txt", "trusted contents");
        Map<String, String> baseline = Map.of(key(deleted), hash(deleted));
        EventProcessor processor = processor(baseline, new DirectoryScanner());
        processor.reconcile();
        Files.delete(deleted);

        processor.process(new FileWatchEvent(deleted, FileWatchEvent.Kind.DELETE, null));
        processor.process(new FileWatchEvent(deleted, FileWatchEvent.Kind.DELETE, null));

        assertEquals(FileStatus.DELETED,
                fileRepository.findByPath(root.toString(), key(deleted)).orElseThrow().status());
        assertEquals(List.of(EventType.NEW, EventType.DELETED), eventTypes(deleted));
    }

    @Test
    void unknownCreateThatDisappearsBeforeProcessingDoesNotCreatePhantomDeletion()
            throws Exception {
        Path transientFile = write("transient.txt", "short lived");
        Files.delete(transientFile);
        EventProcessor processor = processor(Map.of(), new DirectoryScanner());

        processor.process(new FileWatchEvent(
                transientFile, FileWatchEvent.Kind.CREATE, null));

        assertTrue(fileRepository.findByRoot(root.toString()).isEmpty());
        assertTrue(eventRepository.findAll().isEmpty());
    }

    @Test
    void overflowRunsAFullScanAcrossAllFiles() throws Exception {
        Path first = write("first.txt", "first trusted");
        Path second = write("second.txt", "second trusted");
        Path third = write("third.txt", "third trusted");
        Map<String, String> baseline = Map.of(
                key(first), hash(first), key(second), hash(second), key(third), hash(third));
        CountingIntegrityChecker checker = new CountingIntegrityChecker();
        EventProcessor processor = processor(baseline, new DirectoryScanner(checker));
        processor.reconcile();
        checker.clear();
        Files.writeString(second, "changed while events were lost");

        processor.process(new FileWatchEvent(
                root, FileWatchEvent.Kind.OVERFLOW, "synthetic overflow"));

        assertEquals(Set.of(key(first), key(second), key(third)),
                Set.copyOf(checker.hashedPaths().stream().map(Path::toString).toList()));
        assertEquals(List.of(EventType.NEW, EventType.MODIFIED), eventTypes(second));
    }

    @Test
    void manualMonitoringScanStillHashesEveryFile() throws Exception {
        Path first = write("first.txt", "first trusted");
        Path second = write("second.txt", "second trusted");
        Map<String, String> baseline = Map.of(
                key(first), hash(first), key(second), hash(second));
        BaselineRuntimeCoordinator coordinator = new BaselineRuntimeCoordinator(
                new BaselineSnapshot(root, baseline));
        CountingIntegrityChecker checker = new CountingIntegrityChecker();
        EventProcessor processor = new EventProcessor(
                root, coordinator, new DirectoryScanner(checker), persistenceService);
        processor.reconcile();
        checker.clear();
        Files.writeString(first, "changed before manual scan");
        MonitoringService monitoringService = new MonitoringService(
                root, processor, Duration.ZERO, Duration.ofHours(1), coordinator);

        try (monitoringService;
             BaselineRuntimeCoordinator.OperationLease lease = coordinator.acquireOperation()) {
            monitoringService.scanManually(lease);
        }

        assertEquals(Set.of(key(first), key(second)),
                Set.copyOf(checker.hashedPaths().stream().map(Path::toString).toList()));
        assertEquals(List.of(EventType.NEW, EventType.MODIFIED), eventTypes(first));
    }

    @Test
    void rejectsPathsOutsideRootWithoutPersistingThem() throws Exception {
        Path outside = writeOutside("outside.txt", "must not be scanned");
        EventProcessor processor = processor(Map.of(), new DirectoryScanner());

        assertThrows(IllegalArgumentException.class,
                () -> processor.process(new FileWatchEvent(
                        outside, FileWatchEvent.Kind.MODIFY, null)));

        assertTrue(fileRepository.findByRoot(root.toString()).isEmpty());
        assertTrue(eventRepository.findAll().isEmpty());
    }

    @Test
    void temporarilyUnavailableFileIsRecordedAsAnErrorWithoutScanningSiblings()
            throws Exception {
        Path file = write("unavailable.txt", "contents");
        Path sibling = write("sibling.txt", "sibling contents");
        AtomicInteger hashAttempts = new AtomicInteger();
        CountingIntegrityChecker checker = new CountingIntegrityChecker() {
            @Override
            public String getCurrentHash(Path filePath) throws IOException {
                hashAttempts.incrementAndGet();
                if (filePath.toRealPath().equals(file.toRealPath())) {
                    throw new AccessDeniedException(filePath.toString());
                }
                return super.getCurrentHash(filePath);
            }
        };
        EventProcessor processor = processor(Map.of(), new DirectoryScanner(checker));

        processor.process(new FileWatchEvent(file, FileWatchEvent.Kind.MODIFY, null));

        assertEquals(1, hashAttempts.get());
        assertTrue(checker.hashedPaths().isEmpty(),
                "No sibling file should be hashed after the target becomes unavailable");
        assertEquals(FileStatus.ERROR,
                fileRepository.findByPath(root.toString(), key(file)).orElseThrow().status());
        assertEquals(List.of(EventType.ERROR), eventTypes(file));
        assertTrue(fileRepository.findByPath(root.toString(), key(sibling)).isEmpty());
    }

    @Test
    void refusesToHashSymbolicLinksThatResolveOutsideRoot() throws Exception {
        Path outside = writeOutside("outside-link-target.txt", "outside contents");
        Path link = root.resolve("outside-link.txt");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
            assumeTrue(false, "Symbolic links are not available: " + unavailable);
        }
        CountingIntegrityChecker checker = new CountingIntegrityChecker();
        EventProcessor processor = processor(Map.of(), new DirectoryScanner(checker));

        processor.process(new FileWatchEvent(link, FileWatchEvent.Kind.CREATE, null));

        assertTrue(checker.hashedPaths().isEmpty());
        assertEquals(FileStatus.ERROR,
                fileRepository.findByPath(root.toString(), key(link)).orElseThrow().status());
        assertEquals(List.of(EventType.ERROR), eventTypes(link));

        processor.reconcile();

        assertTrue(checker.hashedPaths().isEmpty());
        assertEquals(List.of(EventType.ERROR), eventTypes(link));
    }

    @Test
    void duplicateCreateAndModifyEventsDoNotDuplicateNewEvents() throws Exception {
        Path file = write("duplicate.txt", "same contents");
        EventProcessor processor = processor(Map.of(), new DirectoryScanner());

        processor.process(new FileWatchEvent(file, FileWatchEvent.Kind.CREATE, null));
        processor.process(new FileWatchEvent(file, FileWatchEvent.Kind.CREATE, null));
        processor.process(new FileWatchEvent(file, FileWatchEvent.Kind.MODIFY, null));
        processor.process(new FileWatchEvent(file, FileWatchEvent.Kind.MODIFY, null));

        assertEquals(List.of(EventType.NEW), eventTypes(file));
        assertEquals(1, fileRepository.findByRoot(root.toString()).size());
    }

    @Test
    void recreatedFileStartsANewEventLifecycle() throws Exception {
        Path file = write("recreated.txt", "first contents");
        EventProcessor processor = processor(Map.of(), new DirectoryScanner());

        processor.process(new FileWatchEvent(file, FileWatchEvent.Kind.CREATE, null));
        Files.delete(file);
        processor.process(new FileWatchEvent(file, FileWatchEvent.Kind.DELETE, null));
        Files.writeString(file, "recreated contents");
        processor.process(new FileWatchEvent(file, FileWatchEvent.Kind.CREATE, null));

        assertEquals(List.of(EventType.NEW, EventType.DELETED, EventType.NEW),
                eventTypes(file));
        assertEquals(FileStatus.NEW,
                fileRepository.findByPath(root.toString(), key(file)).orElseThrow().status());
    }

    @Test
    void concurrentDuplicateEventsAreSerializedAndPersistOneNewEvent() throws Exception {
        Path file = write("concurrent.txt", "same contents");
        EventProcessor processor = processor(Map.of(), new DirectoryScanner());
        int workerCount = 6;
        ExecutorService executor = Executors.newFixedThreadPool(workerCount);
        CountDownLatch ready = new CountDownLatch(workerCount);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> tasks = new CopyOnWriteArrayList<>();
        try {
            for (int index = 0; index < workerCount; index++) {
                tasks.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(3, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Concurrent event test did not start");
                    }
                    processor.process(new FileWatchEvent(
                            file, FileWatchEvent.Kind.CREATE, null));
                    return null;
                }));
            }
            assertTrue(ready.await(3, TimeUnit.SECONDS));
            start.countDown();
            for (Future<?> task : tasks) {
                task.get(5, TimeUnit.SECONDS);
            }
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS),
                    "Event processing test executor did not terminate");
        }

        assertEquals(List.of(EventType.NEW), eventTypes(file));
        assertEquals(1, fileRepository.findByRoot(root.toString()).size());
    }

    private EventProcessor processor(Map<String, String> baseline, DirectoryScanner scanner) {
        return new EventProcessor(root, baseline, scanner, persistenceService);
    }

    private Path write(String name, String contents) throws IOException {
        return Files.writeString(root.resolve(name), contents);
    }

    private Path writeOutside(String name, String contents) throws IOException {
        return Files.writeString(temporaryDirectory.resolve(name), contents);
    }

    private List<EventType> eventTypes(Path path) throws SQLException {
        return eventRepository.findByPath(root.toString(), key(path)).stream()
                .map(FileEventRecord::eventType)
                .toList();
    }

    private String hash(Path path) throws IOException {
        return new HashCalculator().calculateSHA256(path);
    }

    private String key(Path path) {
        return path.toAbsolutePath().normalize().toString();
    }

    private void assertOnlyPhysicalFileHashed(
            Path expectedFile, CountingIntegrityChecker checker) throws IOException {
        List<Path> hashedPaths = checker.hashedPaths();
        assertEquals(1, hashedPaths.size(), "Exactly one file should be hashed");
        assertEquals(expectedFile.toRealPath(), hashedPaths.get(0).toRealPath(),
                "The changed physical file should be hashed, regardless of its path spelling");
    }

    private static class CountingIntegrityChecker extends IntegrityChecker {

        private final List<Path> hashedPaths = new CopyOnWriteArrayList<>();

        @Override
        public String getCurrentHash(Path filePath) throws IOException {
            hashedPaths.add(filePath.toAbsolutePath().normalize());
            return super.getCurrentHash(filePath);
        }

        private List<Path> hashedPaths() {
            return List.copyOf(hashedPaths);
        }

        private void clear() {
            hashedPaths.clear();
        }
    }
}
