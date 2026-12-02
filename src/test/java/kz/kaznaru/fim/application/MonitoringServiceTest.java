package kz.kaznaru.fim.application;

import kz.kaznaru.fim.core.BaselineManager;
import kz.kaznaru.fim.core.BaselineSnapshot;
import kz.kaznaru.fim.core.DirectoryScanner;
import kz.kaznaru.fim.core.FileWatchEvent;
import kz.kaznaru.fim.core.HashCalculator;
import kz.kaznaru.fim.database.DatabaseManager;
import kz.kaznaru.fim.database.EventRepository;
import kz.kaznaru.fim.database.FileEventRecord;
import kz.kaznaru.fim.model.FileStatus;
import kz.kaznaru.fim.model.EventType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

class MonitoringServiceTest {

    @TempDir
    Path temporaryDirectory;

    private Path root;
    private DatabaseManager databaseManager;
    private ScanPersistenceService persistenceService;
    private EventRepository eventRepository;

    @BeforeEach
    void setUp() throws Exception {
        root = Files.createDirectory(temporaryDirectory.resolve("monitored"));
        databaseManager = new DatabaseManager(temporaryDirectory.resolve("fim.sqlite"));
        databaseManager.initializeSchema();
        persistenceService = new ScanPersistenceService(databaseManager);
        eventRepository = new EventRepository(databaseManager);
    }

    @Test
    void monitorsCreateModifyDeleteAndNeverChangesBaseline() throws Exception {
        Path trackedFile = root.resolve("tracked.txt");
        Files.writeString(trackedFile, "trusted");
        Path baselineFile = temporaryDirectory.resolve("baseline.txt");

        BaselineManager baselineManager = new BaselineManager();
        baselineManager.createBaseline(root);
        baselineManager.saveBaselineToFile(baselineFile);
        byte[] baselineBefore = Files.readAllBytes(baselineFile);
        EventProcessor processor = eventProcessor(baselineManager.getBaselineEntries());
        processor.reconcile();

        try (MonitoringService service = service(processor, Duration.ofMillis(80),
                Duration.ofSeconds(5))) {
            service.start();

            Files.writeString(trackedFile, "modified");
            awaitEvent(trackedFile, EventType.MODIFIED);

            Path createdFile = root.resolve("created.txt");
            Files.writeString(createdFile, "new");
            awaitEvent(createdFile, EventType.NEW);

            Files.delete(createdFile);
            awaitEvent(createdFile, EventType.DELETED);

            assertTrue(service.isRunning());
            assertNull(service.lastFailure());
        }

        assertArrayEquals(baselineBefore, Files.readAllBytes(baselineFile));
    }

    @Test
    void recursivelyRegistersDirectoriesCreatedWhileMonitoring() throws Exception {
        EventProcessor processor = eventProcessor(Map.of());
        processor.reconcile();

        try (MonitoringService service = service(processor, Duration.ofMillis(60),
                Duration.ofSeconds(5))) {
            service.start();

            Path nestedDirectory = Files.createDirectory(root.resolve("new-directory"));
            awaitCondition(() -> service.registeredDirectoryCount() == 2,
                    Duration.ofSeconds(3));
            Path nestedFile = nestedDirectory.resolve("nested.txt");
            Files.writeString(nestedFile, "first version");
            String firstVersionHash = hash(nestedFile);
            FileEventRecord[] created = new FileEventRecord[1];
            awaitCondition(() -> {
                created[0] = eventRepository.findByPath(
                                root.toString(), key(nestedFile)).stream()
                        .filter(event -> event.eventType() == EventType.NEW
                                && firstVersionHash.equals(event.newHash()))
                        .findFirst()
                        .orElse(null);
                return created[0] != null;
            }, Duration.ofSeconds(3));

            Files.writeString(nestedFile, "second version");
            AtomicReference<List<FileEventRecord>> observedEvents =
                    new AtomicReference<>(List.of());
            awaitCondition(() -> {
                        List<FileEventRecord> events = eventRepository.findByPath(
                                root.toString(), key(nestedFile));
                        observedEvents.set(events);
                        return events.stream()
                                .anyMatch(event -> !event.newHash().equals(created[0].newHash()));
                    },
                    Duration.ofSeconds(3),
                    () -> "Expected a new hash event; persisted events=" + observedEvents.get()
                            + ", monitoring failure=" + service.lastFailure());
        }
    }

    @Test
    void newUnbaselinedFileThenChangeProducesOneNewAndOneModifiedEvent() throws Exception {
        EventProcessor processor = eventProcessor(Map.of());
        processor.reconcile();
        Path file = root.resolve("live-test.txt");

        try (MonitoringService service = service(
                processor, Duration.ofMillis(60), Duration.ofSeconds(5))) {
            service.start();
            Files.writeString(file, "first contents");
            awaitEvent(file, EventType.NEW);

            Files.writeString(file, "changed contents");
            awaitEvent(file, EventType.MODIFIED);

            processor.process(new FileWatchEvent(file, FileWatchEvent.Kind.CREATE, null));
            processor.process(new FileWatchEvent(file, FileWatchEvent.Kind.MODIFY, null));
            processor.process(new FileWatchEvent(file, FileWatchEvent.Kind.MODIFY, null));
            processor.reconcile();

            List<FileEventRecord> events = eventRepository.findByPath(
                    root.toString(), key(file));
            assertEquals(List.of(EventType.NEW, EventType.MODIFIED),
                    events.stream().map(FileEventRecord::eventType).toList());
            assertEquals(FileStatus.NEW, processorStatus(file),
                    "File status must remain baseline-relative for an unbaselined file");
        }
    }

    @Test
    void deletedFileThatReappearsStartsANewFileLifecycle() throws Exception {
        EventProcessor processor = eventProcessor(Map.of());
        Path file = root.resolve("recreated.txt");
        Files.writeString(file, "first");
        processor.reconcile();

        Files.delete(file);
        processor.reconcile();
        Files.writeString(file, "again");
        processor.reconcile();

        assertEquals(List.of(EventType.NEW, EventType.DELETED, EventType.NEW),
                eventRepository.findByPath(root.toString(), key(file)).stream()
                        .map(FileEventRecord::eventType).toList());
    }

    @Test
    void startIsIdempotentAndOnlyOneServiceCanMonitorARoot() throws Exception {
        EventProcessor processor = eventProcessor(Map.of());
        MonitoringService first = service(processor, Duration.ZERO, Duration.ofSeconds(5));
        MonitoringService duplicate = new MonitoringService(
                root, processor, Duration.ZERO, Duration.ofSeconds(5), failure -> { });

        try (first; duplicate) {
            first.start();
            first.start();
            assertTrue(first.isRunning());
            assertEquals(1, first.registeredDirectoryCount());
            assertThrows(IllegalStateException.class, duplicate::start);

            first.stop();
            assertFalse(first.isRunning());
            assertEquals(0, first.registeredDirectoryCount());

            duplicate.start();
            assertTrue(duplicate.isRunning());
        }
    }

    @Test
    void failedStartIsReportedAndSuccessfulRestartClearsTheFailure() throws Exception {
        Path missingRoot = root.resolve("missing-root");
        MonitoringService service = new MonitoringService(
                missingRoot,
                eventProcessor(Map.of()),
                Duration.ZERO,
                Duration.ofSeconds(5),
                failure -> { });
        AtomicReference<Throwable> observedFailure = new AtomicReference<>();
        service.addErrorListener(observedFailure::set);

        IOException failure = assertThrows(IOException.class, service::start);

        assertSame(failure, service.lastFailure());
        assertSame(failure, observedFailure.get());
        assertFalse(service.isRunning());

        Files.createDirectory(missingRoot);
        try (service) {
            service.start();
            assertNull(service.lastFailure());
            assertTrue(service.isRunning());
        }
    }

    @Test
    void overflowTriggersFullReconciliationAndPersistsTheChangedFile() throws Exception {
        Path file = root.resolve("tracked.txt");
        Files.writeString(file, "trusted");
        Map<String, String> baseline = Map.of(key(file), hash(file));
        EventProcessor processor = eventProcessor(baseline);
        processor.reconcile();
        Files.writeString(file, "changed without a watcher notification");

        processor.process(new FileWatchEvent(root, FileWatchEvent.Kind.OVERFLOW,
                "synthetic overflow for test"));

        awaitEvent(file, EventType.MODIFIED);
    }

    @Test
    void eventProcessorUsesTheCurrentlyPublishedBaselineSnapshot() throws Exception {
        Path trackedFile = root.resolve("tracked.txt");
        Files.writeString(trackedFile, "trusted");
        BaselineRuntimeCoordinator coordinator = new BaselineRuntimeCoordinator(
                new BaselineSnapshot(root, Map.of()));
        EventProcessor processor = new EventProcessor(
                root, coordinator, new DirectoryScanner(), persistenceService);

        processor.reconcile();
        awaitEvent(trackedFile, EventType.NEW);

        BaselineRuntimeCoordinator.MaintenanceToken token =
                coordinator.beginMaintenance(Duration.ofSeconds(1));
        coordinator.publishSnapshot(token, new BaselineSnapshot(
                root, Map.of(key(trackedFile), hash(trackedFile))));
        coordinator.completeMaintenance(token);

        processor.reconcile();

        awaitCondition(() -> processorStatus(trackedFile) == FileStatus.SAFE,
                Duration.ofSeconds(3));
        assertEquals(FileStatus.SAFE,
                processorStatus(trackedFile));
        assertEquals(List.of(EventType.NEW), eventRepository.findByPath(
                root.toString(), key(trackedFile)).stream()
                .map(FileEventRecord::eventType).toList());
    }

    @Test
    void periodicReconciliationRunsAndDetectsMissedChanges() throws Exception {
        Path file = root.resolve("tracked.txt");
        Files.writeString(file, "trusted");
        Map<String, String> baseline = Map.of(key(file), hash(file));

        CountDownLatch reconciled = new CountDownLatch(1);
        AtomicInteger reconcileCount = new AtomicInteger();
        EventProcessor countingProcessor = new EventProcessor(
                root,
                baseline,
                new DirectoryScanner(),
                persistenceService) {
            @Override
            public void reconcile() throws IOException, SQLException {
                reconcileCount.incrementAndGet();
                super.reconcile();
                reconciled.countDown();
            }
        };
        Files.writeString(file, "changed before watcher registration");
        try (MonitoringService service = service(
                countingProcessor, Duration.ofMillis(50), Duration.ofMillis(100))) {
            service.start();
            assertTrue(reconciled.await(3, TimeUnit.SECONDS));
            awaitEvent(file, EventType.NEW);
            assertTrue(reconcileCount.get() >= 1);
        }
    }

    @Test
    void watcherErrorsArePersistedAsErrorEvents() throws Exception {
        EventProcessor processor = eventProcessor(Map.of());
        processor.process(new FileWatchEvent(root.resolve("unreadable"),
                FileWatchEvent.Kind.ERROR, "watch registration failed"));

        awaitEvent(root.resolve("unreadable"), EventType.ERROR);
    }

    @Test
    void forwardsMonitoringFailuresToRegisteredErrorListeners() throws Exception {
        CountDownLatch failureReceived = new CountDownLatch(1);
        AtomicReference<Throwable> observedFailure = new AtomicReference<>();
        EventProcessor failingProcessor = new EventProcessor(
                root, Map.of(), new DirectoryScanner(), persistenceService) {
            @Override
            public void process(FileWatchEvent event) throws IOException {
                throw new IOException("injected event-processing failure");
            }
        };
        MonitoringService monitoringService = new MonitoringService(
                root,
                failingProcessor,
                Duration.ZERO,
                Duration.ofSeconds(5),
                failure -> { });
        Consumer<Throwable> listener = failure -> {
            observedFailure.set(failure);
            failureReceived.countDown();
        };
        monitoringService.addErrorListener(listener);

        try (monitoringService) {
            monitoringService.start();
            Files.writeString(root.resolve("trigger.txt"), "trigger");

            assertTrue(failureReceived.await(3, TimeUnit.SECONDS));
            assertInstanceOf(IOException.class, observedFailure.get());
            assertTrue(monitoringService.removeErrorListener(listener));
        }
    }

    @Test
    void stoppingWaitsForAnInFlightFileEventAndTerminatesMonitoringWorkers() throws Exception {
        Path file = root.resolve("in-flight.txt");
        Files.writeString(file, "before");
        CountDownLatch eventProcessing = new CountDownLatch(1);
        CountDownLatch finishProcessing = new CountDownLatch(1);
        AtomicBoolean blockFirstModify = new AtomicBoolean(true);
        EventProcessor blockingProcessor = new EventProcessor(
                root, Map.of(), new DirectoryScanner(), persistenceService) {
            @Override
            public void process(FileWatchEvent event) throws IOException, SQLException {
                if (event.kind() == FileWatchEvent.Kind.MODIFY
                        && blockFirstModify.compareAndSet(true, false)) {
                    eventProcessing.countDown();
                    try {
                        if (!finishProcessing.await(5, TimeUnit.SECONDS)) {
                            throw new IOException("Test did not release the in-flight event");
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Interrupted while waiting in the test", interrupted);
                    }
                }
                super.process(event);
            }
        };
        MonitoringService service = service(
                blockingProcessor, Duration.ofMillis(10), Duration.ofHours(1));

        try (service) {
            service.start();
            awaitEvent(file, EventType.NEW);
            Files.writeString(file, "after");
            assertTrue(eventProcessing.await(3, TimeUnit.SECONDS),
                    "The file event did not enter processing");

            CountDownLatch stopInvoked = new CountDownLatch(1);
            Thread stopThread = new Thread(() -> {
                stopInvoked.countDown();
                service.stop();
            }, "fim-test-stop");
            stopThread.start();
            try {
                assertTrue(stopInvoked.await(1, TimeUnit.SECONDS));
                awaitCondition(() -> !service.isRunning(), Duration.ofSeconds(2));
                finishProcessing.countDown();
                stopThread.join(TimeUnit.SECONDS.toMillis(5));

                assertFalse(stopThread.isAlive(), "Monitoring stop did not finish");
                assertFalse(service.isRunning());
                assertEquals(0, service.registeredDirectoryCount());
                assertNull(service.lastFailure());
                assertEquals(FileStatus.NEW, processorStatus(file));
                assertEquals(List.of(EventType.NEW, EventType.MODIFIED),
                        eventRepository.findByPath(root.toString(), key(file)).stream()
                                .map(FileEventRecord::eventType)
                                .toList());

                String suffix = Integer.toHexString(System.identityHashCode(service));
                assertFalse(hasLiveThread("fim-watcher-" + suffix));
                assertFalse(hasLiveThread("fim-reconcile-" + suffix));
                assertFalse(hasLiveThread("fim-event-debouncer"));
            } finally {
                finishProcessing.countDown();
                if (stopThread.isAlive()) {
                    stopThread.join(TimeUnit.SECONDS.toMillis(5));
                }
            }
        }
    }

    private EventProcessor eventProcessor(Map<String, String> baseline) {
        return new EventProcessor(root, baseline, new DirectoryScanner(), persistenceService);
    }

    private MonitoringService service(
            EventProcessor processor, Duration debounce, Duration reconciliation) {
        return new MonitoringService(root, processor, debounce, reconciliation,
                failure -> fail("Unexpected monitoring failure: " + failure));
    }

    private FileEventRecord awaitEvent(Path path, EventType status) throws Exception {
        FileEventRecord[] found = new FileEventRecord[1];
        awaitCondition(() -> {
            found[0] = eventRepository.findByPath(root.toString(), key(path)).stream()
                    .filter(event -> event.eventType() == status)
                    .findFirst()
                    .orElse(null);
            return found[0] != null;
        }, Duration.ofSeconds(3));
        return found[0];
    }

    private FileStatus processorStatus(Path path) throws Exception {
        return new kz.kaznaru.fim.database.FileRepository(databaseManager)
                .findByPath(root.toString(), key(path))
                .orElseThrow()
                .status();
    }

    private void awaitCondition(CheckedBooleanSupplier condition, Duration timeout) throws Exception {
        awaitCondition(condition, timeout, () -> "Condition was not met before timeout");
    }

    private void awaitCondition(
            CheckedBooleanSupplier condition,
            Duration timeout,
            Supplier<String> failureMessage) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            long remaining = deadline - System.nanoTime();
            if (remaining > 0) {
                LockSupport.parkNanos(Math.min(
                        TimeUnit.MILLISECONDS.toNanos(10), remaining));
            }
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Interrupted while awaiting test condition");
            }
        }
        assertTrue(condition.getAsBoolean(), failureMessage.get());
    }

    @FunctionalInterface
    private interface CheckedBooleanSupplier {
        boolean getAsBoolean() throws Exception;
    }

    private String hash(Path path) throws Exception {
        return new HashCalculator().calculateSHA256(path);
    }

    private String key(Path path) {
        return path.toAbsolutePath().normalize().toString();
    }

    private boolean hasLiveThread(String name) {
        return Thread.getAllStackTraces().keySet().stream()
                .anyMatch(thread -> thread.isAlive() && thread.getName().equals(name));
    }
}
