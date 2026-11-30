package kz.kaznaru.fim.application;

import kz.kaznaru.fim.application.BaselineRuntimeCoordinator.OperationLease;
import kz.kaznaru.fim.database.EventRepository;
import kz.kaznaru.fim.database.FileEventRecord;
import kz.kaznaru.fim.model.EventType;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Provides bounded, root-scoped event history pages for the desktop application. */
public final class EventHistoryQueryService {

    public static final int MAX_PAGE_SIZE = 200;
    private static final int MAX_PATH_QUERY_LENGTH = 512;

    private final String monitoredRoot;
    private final BaselineRuntimeCoordinator baselineCoordinator;
    private final EventRepository eventRepository;

    public EventHistoryQueryService(
            Path monitoredDirectory,
            BaselineRuntimeCoordinator baselineCoordinator,
            EventRepository eventRepository) {
        this.monitoredRoot = Objects.requireNonNull(
                monitoredDirectory, "monitoredDirectory")
                .toAbsolutePath().normalize().toString();
        this.baselineCoordinator = Objects.requireNonNull(
                baselineCoordinator, "baselineCoordinator");
        this.eventRepository = Objects.requireNonNull(eventRepository, "eventRepository");
    }

    public EventHistoryPage query(
            int limit,
            int offset,
            Optional<EventType> eventTypeFilter,
            Optional<String> filePathQuery) throws SQLException {
        if (limit < 1 || limit > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException(
                    "Page size must be between 1 and " + MAX_PAGE_SIZE);
        }
        if (offset < 0) {
            throw new IllegalArgumentException("Page offset must not be negative");
        }
        Objects.requireNonNull(eventTypeFilter, "eventTypeFilter");
        Optional<String> normalizedPathQuery = normalizePathQuery(filePathQuery);

        try (OperationLease ignored = baselineCoordinator.acquireOperation()) {
            List<FileEventRecord> fetched = eventRepository.findRecentByRoot(
                    monitoredRoot,
                    limit + 1,
                    offset,
                    eventTypeFilter,
                    normalizedPathQuery);
            boolean hasNext = fetched.size() > limit;
            List<FileEventRecord> pageItems = hasNext
                    ? fetched.subList(0, limit)
                    : fetched;
            return new EventHistoryPage(pageItems, limit, offset, hasNext);
        }
    }

    private Optional<String> normalizePathQuery(Optional<String> pathQuery) {
        Objects.requireNonNull(pathQuery, "filePathQuery");
        if (pathQuery.isEmpty()) {
            return Optional.empty();
        }
        String normalized = pathQuery.orElseThrow().strip();
        if (normalized.isEmpty()) {
            return Optional.empty();
        }
        if (normalized.length() > MAX_PATH_QUERY_LENGTH) {
            throw new IllegalArgumentException(
                    "File path search must not exceed " + MAX_PATH_QUERY_LENGTH + " characters");
        }
        return Optional.of(normalized);
    }

    public record EventHistoryPage(
            List<FileEventRecord> events,
            int limit,
            int offset,
            boolean hasNext) {

        public EventHistoryPage {
            events = List.copyOf(events);
        }
    }
}
