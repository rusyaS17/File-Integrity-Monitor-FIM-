package kz.kaznaru.fim.application;

import kz.kaznaru.fim.core.BaselineSnapshot;
import kz.kaznaru.fim.database.DatabaseManager;
import kz.kaznaru.fim.database.EventRepository;
import kz.kaznaru.fim.database.FileEventRecord;
import kz.kaznaru.fim.database.FileRepository;
import kz.kaznaru.fim.database.MonitoredFileRecord;
import kz.kaznaru.fim.model.FileStatus;
import kz.kaznaru.fim.model.EventType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class EventHistoryQueryServiceTest {

    @TempDir
    Path temporaryDirectory;

    private Path monitoredRoot;
    private FileRepository fileRepository;
    private EventRepository eventRepository;
    private BaselineRuntimeCoordinator coordinator;
    private EventHistoryQueryService queryService;

    @BeforeEach
    void setUp() throws Exception {
        monitoredRoot = Files.createDirectory(temporaryDirectory.resolve("monitored"));
        DatabaseManager databaseManager =
                new DatabaseManager(temporaryDirectory.resolve("fim.sqlite"));
        databaseManager.initializeSchema();
        fileRepository = new FileRepository(databaseManager);
        eventRepository = new EventRepository(databaseManager);
        coordinator = new BaselineRuntimeCoordinator(
                new BaselineSnapshot(monitoredRoot, Map.of()));
        queryService = new EventHistoryQueryService(
                monitoredRoot, coordinator, eventRepository);
    }

    @Test
    void returnsRootScopedPagesFilteredByStatusAndPath() throws Exception {
        long firstFileId = saveFile("alpha.txt");
        long secondFileId = saveFile("folder\\Alpha.log");
        long thirdFileId = saveFile("beta.txt");
        saveEvent(firstFileId, EventType.NEW, "alpha.txt", "2026-01-01T10:00:00Z");
        saveEvent(secondFileId, EventType.MODIFIED,
                "folder\\Alpha.log", "2026-01-01T10:01:00Z");
        saveEvent(thirdFileId, EventType.SAFE, "beta.txt", "2026-01-01T10:02:00Z");

        Path outsideRoot = Files.createDirectory(temporaryDirectory.resolve("outside"));
        long outsideFileId = fileRepository.save(new MonitoredFileRecord(
                0,
                outsideRoot.toString(),
                outsideRoot.resolve("alpha-external.txt").toString(),
                "d".repeat(64),
                FileStatus.ERROR,
                null,
                Instant.now().toString()));
        eventRepository.save(new FileEventRecord(
                0,
                outsideFileId,
                outsideRoot.toString(),
                outsideRoot.resolve("alpha-external.txt").toString(),
                EventType.ERROR,
                null,
                null,
                "external",
                "2026-01-01T10:03:00Z"));

        EventHistoryQueryService.EventHistoryPage firstPage = queryService.query(
                1, 0, Optional.empty(), Optional.of("ALPHA"));
        EventHistoryQueryService.EventHistoryPage secondPage = queryService.query(
                1, 1, Optional.empty(), Optional.of("ALPHA"));
        EventHistoryQueryService.EventHistoryPage typeFiltered = queryService.query(
                10, 0, Optional.of(EventType.NEW), Optional.empty());

        assertEquals(1, firstPage.events().size());
        assertEquals(EventType.MODIFIED, firstPage.events().get(0).eventType());
        assertTrue(firstPage.hasNext());
        assertEquals(1, secondPage.events().size());
        assertEquals(EventType.NEW, secondPage.events().get(0).eventType());
        assertFalse(secondPage.hasNext());
        assertEquals(1, typeFiltered.events().size());
        assertEquals(EventType.NEW, typeFiltered.events().get(0).eventType());
    }

    @Test
    void emptyHistoryReturnsAnEmptyFirstPage() throws Exception {
        EventHistoryQueryService.EventHistoryPage page = queryService.query(
                50, 0, Optional.empty(), Optional.empty());

        assertTrue(page.events().isEmpty());
        assertFalse(page.hasNext());
        assertEquals(0, page.offset());
    }

    @Test
    void rejectsInvalidPagingAndPathSearchInputs() {
        assertThrows(IllegalArgumentException.class, () -> queryService.query(
                0, 0, Optional.empty(), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> queryService.query(
                50, -1, Optional.empty(), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> queryService.query(
                50, 0, Optional.empty(), Optional.of("x".repeat(513))));
    }

    @Test
    void rejectsHistoryQueriesDuringBaselineMaintenance() throws Exception {
        BaselineRuntimeCoordinator.MaintenanceToken token =
                coordinator.beginMaintenance(Duration.ofSeconds(1));
        try {
            assertThrows(BaselineRuntimeCoordinator.OperationRejectedException.class,
                    () -> queryService.query(
                            50, 0, Optional.empty(), Optional.empty()));
        } finally {
            coordinator.reopenAfterRollback(token);
        }
    }

    private long saveFile(String relativePath) throws Exception {
        Path file = monitoredRoot.resolve(relativePath);
        return fileRepository.save(new MonitoredFileRecord(
                0,
                monitoredRoot.toString(),
                file.toAbsolutePath().normalize().toString(),
                "a".repeat(64),
                FileStatus.SAFE,
                null,
                Instant.now().toString()));
    }

    private void saveEvent(
            long fileId, EventType status, String relativePath, String timestamp)
            throws Exception {
        eventRepository.save(new FileEventRecord(
                0,
                fileId,
                monitoredRoot.toString(),
                monitoredRoot.resolve(relativePath).toAbsolutePath().normalize().toString(),
                status,
                null,
                null,
                status.name(),
                timestamp));
    }
}
