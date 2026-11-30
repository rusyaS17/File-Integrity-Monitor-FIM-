package kz.kaznaru.fim.application;

import kz.kaznaru.fim.application.BaselineRuntimeCoordinator.OperationLease;
import kz.kaznaru.fim.model.FileStatus;
import kz.kaznaru.fim.model.ScanReport;

import java.io.IOException;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Submits and tracks bounded, asynchronous scan jobs. */
public final class ScanJobService {

    private static final Logger LOGGER = Logger.getLogger(ScanJobService.class.getName());
    private static final int MAX_RETAINED_JOBS = 256;
    private static final Duration JOB_RETENTION = Duration.ofHours(24);

    private final BaselineRuntimeCoordinator baselineCoordinator;
    private final BackgroundTaskService backgroundTaskService;
    private final ScanOperation scanOperation;
    private final Object jobsLock = new Object();
    private final Map<UUID, Job> jobs = new LinkedHashMap<>();
    private final AtomicBoolean apiScanActive = new AtomicBoolean();

    public ScanJobService(
            BaselineRuntimeCoordinator baselineCoordinator,
            BackgroundTaskService backgroundTaskService,
            ScanOperation scanOperation) {
        this.baselineCoordinator = Objects.requireNonNull(
                baselineCoordinator, "baselineCoordinator");
        this.backgroundTaskService = Objects.requireNonNull(
                backgroundTaskService, "backgroundTaskService");
        this.scanOperation = Objects.requireNonNull(scanOperation, "scanOperation");
    }

    /**
     * Queues one API scan. The operation lease is acquired by the worker so
     * rejected or cancelled queued tasks cannot leak a lease.
     */
    public ScanJobSnapshot submit() {
        if (baselineCoordinator.maintenanceState()
                != BaselineRuntimeCoordinator.MaintenanceState.OPEN) {
            throw new ScanConflictException(
                    "Baseline maintenance currently blocks new scans.");
        }
        if (!apiScanActive.compareAndSet(false, true)) {
            throw new ScanConflictException("An API scan is already queued or running.");
        }

        Job job = null;
        try {
            job = registerJob();
            Job submittedJob = job;
            BackgroundTaskService.TaskHandle<ScanJobSnapshot> handle =
                    backgroundTaskService.submitOrThrow(() -> execute(submittedJob));
            handle.completion().whenComplete((result, failure) -> {
                if (failure != null) {
                    submittedJob.fail(Instant.now());
                }
                releaseApiScanSlot(submittedJob);
            });
            return job.snapshot();
        } catch (RejectedExecutionException exception) {
            if (job != null) {
                job.fail(Instant.now());
                removeJob(job.id);
                releaseApiScanSlot(job);
            } else {
                apiScanActive.set(false);
            }
            throw new ScanUnavailableException(
                    "The scan queue is full or shutting down.", exception);
        } catch (RuntimeException exception) {
            if (job != null) {
                removeJob(job.id);
                releaseApiScanSlot(job);
            } else {
                apiScanActive.set(false);
            }
            throw exception;
        }
    }

    public Optional<ScanJobSnapshot> find(UUID id) {
        Objects.requireNonNull(id, "id");
        synchronized (jobsLock) {
            pruneExpiredJobs(Instant.now());
            Job job = jobs.get(id);
            return job == null ? Optional.empty() : Optional.of(job.snapshot());
        }
    }

    /** Exposes completion to application clients without retaining scan reports. */
    public CompletionStage<ScanJobSnapshot> completion(UUID id) {
        Objects.requireNonNull(id, "id");
        synchronized (jobsLock) {
            Job job = jobs.get(id);
            if (job == null) {
                throw new IllegalArgumentException("Unknown scan job: " + id);
            }
            return job.completion.minimalCompletionStage();
        }
    }

    private ScanJobSnapshot execute(Job job) throws IOException, SQLException {
        job.markRunning(Instant.now());
        try {
            ScanReport report;
            try (OperationLease lease = baselineCoordinator.acquireOperation()) {
                report = scanOperation.execute(lease);
            }
            ScanJobSnapshot result = job.succeed(report, Instant.now());
            return result;
        } catch (IOException | SQLException | RuntimeException | Error failure) {
            job.fail(Instant.now());
            LOGGER.log(Level.WARNING, "Scan job failed: " + job.id, failure);
            throw failure;
        } finally {
            releaseApiScanSlot(job);
        }
    }

    private Job registerJob() {
        Instant now = Instant.now();
        synchronized (jobsLock) {
            pruneExpiredJobs(now);
            evictCompletedJobsIfFull();
            if (jobs.size() >= MAX_RETAINED_JOBS) {
                throw new ScanUnavailableException(
                        "The scan job registry is at capacity.");
            }
            Job job = new Job(UUID.randomUUID(), now);
            jobs.put(job.id, job);
            return job;
        }
    }

    private void pruneExpiredJobs(Instant now) {
        Instant expiration = now.minus(JOB_RETENTION);
        jobs.values().removeIf(job -> {
            ScanJobSnapshot snapshot = job.snapshot();
            return snapshot.completedAt() != null
                    && job.createdAt.isBefore(expiration);
        });
    }

    private void evictCompletedJobsIfFull() {
        while (jobs.size() >= MAX_RETAINED_JOBS) {
            Iterator<Map.Entry<UUID, Job>> iterator = jobs.entrySet().iterator();
            boolean removed = false;
            while (iterator.hasNext()) {
                Map.Entry<UUID, Job> entry = iterator.next();
                if (entry.getValue().isTerminal()) {
                    iterator.remove();
                    removed = true;
                    break;
                }
            }
            if (!removed) {
                return;
            }
        }
    }

    private void removeJob(UUID id) {
        synchronized (jobsLock) {
            jobs.remove(id);
        }
    }

    private void releaseApiScanSlot(Job job) {
        if (job.slotReleased.compareAndSet(false, true)) {
            apiScanActive.set(false);
        }
    }

    @FunctionalInterface
    public interface ScanOperation {
        ScanReport execute(OperationLease lease) throws IOException, SQLException;
    }

    public enum Status {
        QUEUED,
        RUNNING,
        SUCCEEDED,
        FAILED
    }

    public record ScanJobSnapshot(
            UUID id,
            Status status,
            String startedAt,
            String completedAt,
            Long filesChecked,
            Long safeCount,
            Long modifiedCount,
            Long newCount,
            Long deletedCount,
            Long errorCount) {
    }

    public static final class ScanConflictException extends IllegalStateException {
        public ScanConflictException(String message) {
            super(message);
        }
    }

    public static final class ScanUnavailableException extends IllegalStateException {
        public ScanUnavailableException(String message) {
            super(message);
        }

        public ScanUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static final class Job {
        private final UUID id;
        private final Instant createdAt;
        private final AtomicBoolean slotReleased = new AtomicBoolean();
        private final java.util.concurrent.CompletableFuture<ScanJobSnapshot> completion =
                new java.util.concurrent.CompletableFuture<>();
        private ScanJobSnapshot snapshot;

        private Job(UUID id, Instant createdAt) {
            this.id = id;
            this.createdAt = createdAt;
            this.snapshot = new ScanJobSnapshot(
                    id, Status.QUEUED, null, null, null, null, null, null, null, null);
        }

        private synchronized ScanJobSnapshot snapshot() {
            return snapshot;
        }

        private synchronized void markRunning(Instant startedAt) {
            if (snapshot.status() != Status.QUEUED) {
                return;
            }
            snapshot = new ScanJobSnapshot(
                    id, Status.RUNNING, startedAt.toString(), null,
                    null, null, null, null, null, null);
        }

        private synchronized ScanJobSnapshot succeed(ScanReport report, Instant completedAt) {
            if (snapshot.status() == Status.FAILED) {
                return snapshot;
            }
            snapshot = new ScanJobSnapshot(
                    id,
                    Status.SUCCEEDED,
                    snapshot.startedAt(),
                    completedAt.toString(),
                    (long) report.totalFiles(),
                    report.count(FileStatus.SAFE),
                    report.count(FileStatus.MODIFIED),
                    report.count(FileStatus.NEW),
                    report.count(FileStatus.DELETED),
                    report.count(FileStatus.ERROR));
            completion.complete(snapshot);
            return snapshot;
        }

        private synchronized void fail(Instant completedAt) {
            if (isTerminal()) {
                return;
            }
            snapshot = new ScanJobSnapshot(
                    id, Status.FAILED, snapshot.startedAt(), completedAt.toString(),
                    null, null, null, null, null, null);
            completion.complete(snapshot);
        }

        private synchronized boolean isTerminal() {
            return snapshot.status() == Status.SUCCEEDED || snapshot.status() == Status.FAILED;
        }
    }
}
