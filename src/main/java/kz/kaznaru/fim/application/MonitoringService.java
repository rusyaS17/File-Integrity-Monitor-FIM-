package kz.kaznaru.fim.application;

import kz.kaznaru.fim.core.FileWatchEvent;
import kz.kaznaru.fim.core.FileWatcher;
import kz.kaznaru.fim.core.WatchEventDebouncer;
import kz.kaznaru.fim.model.ScanReport;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Owns watcher, debounce, and reconciliation lifecycles for one monitored root. */
public final class MonitoringService implements AutoCloseable {

    private static final ConcurrentHashMap<Path, MonitoringService> ACTIVE_ROOTS =
            new ConcurrentHashMap<>();

    private final Path monitoredRoot;
    private final EventProcessor eventProcessor;
    private final BaselineRuntimeCoordinator baselineCoordinator;
    private final Duration debounceDuration;
    private final Duration reconciliationInterval;
    private final Consumer<Throwable> errorHandler;
    private final CopyOnWriteArrayList<Consumer<Throwable>> errorListeners =
            new CopyOnWriteArrayList<>();
    private final Object processingLock = new Object();

    private volatile boolean running;
    private volatile boolean finalReconciliationRequired;
    private volatile Throwable lastFailure;
    private FileWatcher fileWatcher;
    private WatchEventDebouncer debouncer;
    private ExecutorService watcherExecutor;
    private ScheduledExecutorService reconciliationExecutor;

    public MonitoringService(
            Path monitoredRoot,
            EventProcessor eventProcessor,
            Duration debounceDuration,
            Duration reconciliationInterval) {
        this(monitoredRoot, eventProcessor, debounceDuration, reconciliationInterval,
                failure -> System.err.println("Monitoring error: " + failure.getMessage()),
                null);
    }

    public MonitoringService(
            Path monitoredRoot,
            EventProcessor eventProcessor,
            Duration debounceDuration,
            Duration reconciliationInterval,
            Consumer<Throwable> errorHandler) {
        this(monitoredRoot, eventProcessor, debounceDuration, reconciliationInterval,
                errorHandler, null);
    }

    public MonitoringService(
            Path monitoredRoot,
            EventProcessor eventProcessor,
            Duration debounceDuration,
            Duration reconciliationInterval,
            BaselineRuntimeCoordinator baselineCoordinator) {
        this(monitoredRoot, eventProcessor, debounceDuration, reconciliationInterval,
                failure -> System.err.println("Monitoring error: " + failure.getMessage()),
                baselineCoordinator);
    }

    public MonitoringService(
            Path monitoredRoot,
            EventProcessor eventProcessor,
            Duration debounceDuration,
            Duration reconciliationInterval,
            Consumer<Throwable> errorHandler,
            BaselineRuntimeCoordinator baselineCoordinator) {
        this.monitoredRoot = Objects.requireNonNull(monitoredRoot, "monitoredRoot")
                .toAbsolutePath().normalize();
        this.eventProcessor = Objects.requireNonNull(eventProcessor, "eventProcessor");
        this.baselineCoordinator = baselineCoordinator;
        this.debounceDuration = requireNonNegative(debounceDuration, "debounceDuration");
        this.reconciliationInterval = requirePositive(
                reconciliationInterval, "reconciliationInterval");
        this.errorHandler = Objects.requireNonNull(errorHandler, "errorHandler");
    }

    public void start() throws IOException {
        if (baselineCoordinator == null) {
            startInternal();
            return;
        }
        try (BaselineRuntimeCoordinator.OperationLease ignored =
                     baselineCoordinator.acquireOperation()) {
            startInternal();
        }
    }

    private synchronized void startInternal() throws IOException {
        if (running) {
            return;
        }
        try {
            if (!Files.isDirectory(monitoredRoot)) {
                throw new IOException("Monitored root is not a directory: " + monitoredRoot);
            }
            MonitoringService active = ACTIVE_ROOTS.putIfAbsent(monitoredRoot, this);
            if (active != null && active != this) {
                throw new IllegalStateException(
                        "A monitoring service is already running for: " + monitoredRoot);
            }
            lastFailure = null;
            fileWatcher = new FileWatcher(monitoredRoot);
            debouncer = new WatchEventDebouncer(debounceDuration);
            watcherExecutor = Executors.newSingleThreadExecutor(
                    namedThreadFactory("fim-watcher-" + threadSuffix()));
            reconciliationExecutor = Executors.newSingleThreadScheduledExecutor(
                    namedThreadFactory("fim-reconcile-" + threadSuffix()));
            running = true;
            finalReconciliationRequired = true;

            watcherExecutor.submit(() -> {
                try {
                    fileWatcher.watch(event -> debouncer.submit(event, this::processEvent));
                } catch (IOException | RuntimeException exception) {
                    if (running) {
                        reportFailure(exception);
                    }
                }
            });

            reconciliationExecutor.scheduleWithFixedDelay(
                    this::reconcileSafely,
                    0,
                    reconciliationInterval.toNanos(),
                    TimeUnit.NANOSECONDS);
        } catch (IOException | RuntimeException exception) {
            running = false;
            finalReconciliationRequired = false;
            closeResources();
            ACTIVE_ROOTS.remove(monitoredRoot, this);
            reportFailure(exception);
            throw exception;
        }
    }

    public void stop() {
        if (baselineCoordinator == null) {
            stopInternal(null);
            return;
        }
        try (BaselineRuntimeCoordinator.OperationLease lease =
                     baselineCoordinator.acquireOperation()) {
            stopInternal(lease);
        } catch (BaselineRuntimeCoordinator.OperationRejectedException ignored) {
            // Baseline maintenance owns watcher shutdown and final reconciliation.
        }
    }

    private synchronized void stopInternal(
            BaselineRuntimeCoordinator.OperationLease lease) {
        Throwable failureBeforeStop = lastFailure;
        boolean reconcileFinalState = running || finalReconciliationRequired;
        if (!reconcileFinalState && fileWatcher == null && debouncer == null
                && watcherExecutor == null && reconciliationExecutor == null) {
            ACTIVE_ROOTS.remove(monitoredRoot, this);
            return;
        }
        running = false;
        closeResources();
        Throwable closeFailure = lastFailure != failureBeforeStop ? lastFailure : null;
        try {
            if (reconcileFinalState) {
                synchronized (processingLock) {
                    if (baselineCoordinator == null) {
                        eventProcessor.reconcile();
                    } else {
                        eventProcessor.reconcile(lease);
                    }
                    finalReconciliationRequired = false;
                }
            }
        } catch (IOException | java.sql.SQLException | RuntimeException exception) {
            reportFailure(exception);
        } finally {
            ACTIVE_ROOTS.remove(monitoredRoot, this);
        }
        if (closeFailure != null) {
            reportFailure(new IOException(
                    "Monitoring resources did not stop cleanly", closeFailure));
        }
    }

    /**
     * Stops monitoring and reconciles filesystem state while ordinary operations
     * are blocked by a valid baseline maintenance token.
     */
    public void stopForMaintenance(
            BaselineRuntimeCoordinator.MaintenanceToken token)
            throws IOException, java.sql.SQLException {
        if (baselineCoordinator == null) {
            throw new IllegalStateException(
                    "Maintenance shutdown requires a runtime coordinator");
        }
        baselineCoordinator.snapshotForMaintenance(token);
        synchronized (this) {
            Throwable failureBeforeStop = lastFailure;
            boolean reconcileFinalState = running || finalReconciliationRequired;
            running = false;
            closeResources();
            Throwable closeFailure = lastFailure != failureBeforeStop ? lastFailure : null;
            try {
                if (reconcileFinalState && baselineCoordinator.integrityTrusted()) {
                    synchronized (processingLock) {
                        eventProcessor.reconcileDuringMaintenance(token);
                        finalReconciliationRequired = false;
                    }
                } else if (!baselineCoordinator.integrityTrusted()) {
                    finalReconciliationRequired = false;
                }
            } catch (IOException | java.sql.SQLException | RuntimeException failure) {
                if (closeFailure != null && closeFailure != failure) {
                    failure.addSuppressed(closeFailure);
                }
                throw failure;
            } finally {
                ACTIVE_ROOTS.remove(monitoredRoot, this);
            }
            if (closeFailure != null) {
                throw new IOException(
                        "Monitoring resources did not stop cleanly", closeFailure);
            }
        }
    }

    public boolean isRunning() {
        return running;
    }

    /**
     * Runs a manual scan through the same serialization gate used by watcher
     * events and periodic reconciliation.
     */
    public ScanReport scanManually(BaselineRuntimeCoordinator.OperationLease lease)
            throws IOException, java.sql.SQLException {
        if (baselineCoordinator == null) {
            throw new IllegalStateException(
                    "Manual scans require a baseline runtime coordinator");
        }
        Objects.requireNonNull(lease, "lease");
        synchronized (processingLock) {
            return eventProcessor.reconcile(lease);
        }
    }

    public void addErrorListener(Consumer<Throwable> listener) {
        errorListeners.addIfAbsent(Objects.requireNonNull(listener, "listener"));
    }

    public boolean removeErrorListener(Consumer<Throwable> listener) {
        return errorListeners.remove(Objects.requireNonNull(listener, "listener"));
    }

    public Throwable lastFailure() {
        return lastFailure;
    }

    public int registeredDirectoryCount() {
        FileWatcher watcher = fileWatcher;
        return watcher == null ? 0 : watcher.registeredDirectoryCount();
    }

    private void processEvent(FileWatchEvent event) {
        synchronized (processingLock) {
            if (!running) {
                return;
            }
            try {
                eventProcessor.process(event);
            } catch (BaselineRuntimeCoordinator.OperationRejectedException ignored) {
                // Maintenance will reconcile the final filesystem state before commit.
            } catch (IOException | java.sql.SQLException | RuntimeException exception) {
                reportFailure(exception);
            }
        }
    }

    private void reconcileSafely() {
        synchronized (processingLock) {
            if (!running) {
                return;
            }
            try {
                fileWatcher.registerExistingDirectories();
            } catch (IOException | RuntimeException exception) {
                reportFailure(exception);
            }
            try {
                eventProcessor.reconcile();
            } catch (BaselineRuntimeCoordinator.OperationRejectedException ignored) {
                // Maintenance will reconcile the final filesystem state before commit.
            } catch (IOException | java.sql.SQLException | RuntimeException exception) {
                reportFailure(exception);
            }
        }
    }

    private void reportFailure(Throwable failure) {
        lastFailure = failure;
        try {
            errorHandler.accept(failure);
        } catch (RuntimeException handlerFailure) {
            if (handlerFailure != failure) {
                failure.addSuppressed(handlerFailure);
            }
            System.err.println("Monitoring error handler failed: " + handlerFailure.getMessage());
        }
        for (Consumer<Throwable> listener : errorListeners) {
            try {
                listener.accept(failure);
            } catch (RuntimeException listenerFailure) {
                if (listenerFailure != failure) {
                    failure.addSuppressed(listenerFailure);
                }
                System.err.println(
                        "Monitoring error listener failed: " + listenerFailure.getMessage());
            }
        }
    }

    private void closeResources() {
        if (reconciliationExecutor != null) {
            reconciliationExecutor.shutdownNow();
        }
        if (fileWatcher != null) {
            try {
                fileWatcher.close();
            } catch (IOException exception) {
                reportFailure(exception);
            }
        }
        if (debouncer != null) {
            try {
                debouncer.close();
            } catch (RuntimeException exception) {
                reportFailure(exception);
            }
        }
        if (watcherExecutor != null) {
            watcherExecutor.shutdown();
        }
        awaitTermination(reconciliationExecutor, "reconciliation");
        awaitTermination(watcherExecutor, "watcher");

        reconciliationExecutor = null;
        watcherExecutor = null;
        debouncer = null;
        fileWatcher = null;
    }

    private void awaitTermination(ExecutorService executor, String name) {
        if (executor == null) {
            return;
        }
        try {
            if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
                executor.shutdownNow();
                if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
                    reportFailure(new IllegalStateException(
                            "Timed out while stopping " + name + " executor"));
                }
            }
        } catch (InterruptedException exception) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
            reportFailure(exception);
        }
    }

    private static ThreadFactory namedThreadFactory(String name) {
        AtomicInteger number = new AtomicInteger();
        return task -> {
            Thread thread = new Thread(task, name + "-" + number.incrementAndGet());
            thread.setDaemon(false);
            return thread;
        };
    }

    private String threadSuffix() {
        return Integer.toHexString(System.identityHashCode(this));
    }

    private static Duration requireNonNegative(Duration duration, String name) {
        Objects.requireNonNull(duration, name);
        if (duration.isNegative()) {
            throw new IllegalArgumentException(name + " must not be negative");
        }
        return duration;
    }

    private static Duration requirePositive(Duration duration, String name) {
        Objects.requireNonNull(duration, name);
        if (duration.isZero() || duration.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return duration;
    }

    @Override
    public void close() {
        stop();
    }
}
