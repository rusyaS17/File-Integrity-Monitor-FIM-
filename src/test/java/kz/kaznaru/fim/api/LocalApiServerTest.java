package kz.kaznaru.fim.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import kz.kaznaru.fim.application.ApiQueryService;
import kz.kaznaru.fim.application.BackgroundTaskService;
import kz.kaznaru.fim.application.BaselineRuntimeCoordinator;
import kz.kaznaru.fim.application.EventProcessor;
import kz.kaznaru.fim.application.MonitoringService;
import kz.kaznaru.fim.application.ScanJobService;
import kz.kaznaru.fim.application.ScanPersistenceService;
import kz.kaznaru.fim.core.BaselineSnapshot;
import kz.kaznaru.fim.core.DirectoryScanner;
import kz.kaznaru.fim.database.DatabaseManager;
import kz.kaznaru.fim.database.EventRepository;
import kz.kaznaru.fim.database.FileEventRecord;
import kz.kaznaru.fim.database.FileRepository;
import kz.kaznaru.fim.database.MonitoredFileRecord;
import kz.kaznaru.fim.model.FileStatus;
import kz.kaznaru.fim.model.EventType;
import kz.kaznaru.fim.model.ScanReport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class LocalApiServerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @TempDir
    Path temporaryDirectory;

    private Path monitoredRoot;
    private DatabaseManager databaseManager;
    private FileRepository fileRepository;
    private EventRepository eventRepository;
    private BaselineRuntimeCoordinator coordinator;
    private ScanPersistenceService persistenceService;
    private MonitoringService monitoringService;
    private BackgroundTaskService backgroundTaskService;
    private ScanJobService scanJobService;
    private LocalApiServer server;

    @BeforeEach
    void setUp() throws Exception {
        monitoredRoot = Files.createDirectory(temporaryDirectory.resolve("monitored"));
        databaseManager = new DatabaseManager(temporaryDirectory.resolve("fim.sqlite"));
        databaseManager.initializeSchema();
        fileRepository = new FileRepository(databaseManager);
        eventRepository = new EventRepository(databaseManager);
        coordinator = new BaselineRuntimeCoordinator(
                new BaselineSnapshot(monitoredRoot, Map.of()));
        persistenceService = new ScanPersistenceService(databaseManager);
        EventProcessor eventProcessor = new EventProcessor(
                monitoredRoot, coordinator, new DirectoryScanner(), persistenceService);
        monitoringService = new MonitoringService(
                monitoredRoot, eventProcessor, Duration.ofMillis(1),
                Duration.ofSeconds(30), coordinator);
        backgroundTaskService = new BackgroundTaskService();
        scanJobService = new ScanJobService(
                coordinator, backgroundTaskService, monitoringService::scanManually);
        server = createServer(new ApiQueryService(
                monitoredRoot, coordinator, databaseManager, fileRepository, eventRepository));
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.close();
        }
        if (monitoringService != null) {
            monitoringService.close();
        }
        if (backgroundTaskService != null) {
            backgroundTaskService.close();
        }
    }

    @Test
    void healthEndpointReportsServerDatabaseAndVersion() throws Exception {
        HttpResponse<String> response = get("/api/health");
        JsonNode body = json(response);

        assertEquals(200, response.statusCode());
        assertEquals("UP", body.path("serverStatus").asText());
        assertEquals("UP", body.path("databaseStatus").asText());
        assertEquals("OPEN", body.path("baselineState").asText());
        assertFalse(body.path("version").asText().isBlank());
    }

    @Test
    void emptyDatabaseReturnsEmptyFileAndEventPages() throws Exception {
        HttpResponse<String> files = get("/api/files");
        HttpResponse<String> events = get("/api/events");

        assertEquals(200, files.statusCode());
        assertEquals(0, json(files).path("items").size());
        assertEquals(50, json(files).path("limit").asInt());
        assertEquals(200, events.statusCode());
        assertEquals(0, json(events).path("items").size());
    }

    @Test
    void filesEndpointPaginatesAndFiltersByStatus() throws Exception {
        saveFile("a.txt", FileStatus.SAFE);
        long modifiedId = saveFile("b.txt", FileStatus.MODIFIED);

        HttpResponse<String> response = get("/api/files?limit=1&offset=0&status=modified");
        JsonNode body = json(response);

        assertEquals(200, response.statusCode());
        assertEquals(1, body.path("items").size());
        assertEquals(modifiedId, body.path("items").get(0).path("id").asLong());
        assertEquals("MODIFIED", body.path("items").get(0).path("status").asText());
        assertEquals(monitoredRoot.resolve("b.txt").toString(),
                body.path("items").get(0).path("path").asText());
    }

    @Test
    void fileEndpointReturnsRecordOnlyWhenItBelongsToConfiguredRoot() throws Exception {
        long monitoredId = saveFile("tracked.txt", FileStatus.NEW);
        long outsideId = fileRepository.save(new MonitoredFileRecord(
                0,
                temporaryDirectory.resolve("outside").toString(),
                temporaryDirectory.resolve("outside\\secret.txt").toString(),
                "b".repeat(64),
                FileStatus.SAFE,
                null,
                Instant.now().toString()));

        HttpResponse<String> found = get("/api/files/" + monitoredId);
        HttpResponse<String> outOfRoot = get("/api/files/" + outsideId);

        assertEquals(200, found.statusCode());
        assertEquals(monitoredId, json(found).path("id").asLong());
        assertEquals(404, outOfRoot.statusCode());
        assertFalse(outOfRoot.body().contains("outside"));
    }

    @Test
    void eventsEndpointReturnsPersistedEventsAndSupportsTypeFilter() throws Exception {
        long fileId = saveFile("event.txt", FileStatus.MODIFIED);
        eventRepository.save(new FileEventRecord(
                0,
                fileId,
                monitoredRoot.toString(),
                monitoredRoot.resolve("event.txt").toString(),
                EventType.MODIFIED,
                "a".repeat(64),
                "b".repeat(64),
                "content changed",
                Instant.now().toString()));
        eventRepository.save(new FileEventRecord(
                0,
                fileId,
                monitoredRoot.toString(),
                monitoredRoot.resolve("event.txt").toString(),
                EventType.SAFE,
                "b".repeat(64),
                "b".repeat(64),
                "verified",
                Instant.now().plusMillis(1).toString()));

        HttpResponse<String> response = get("/api/events?type=modified");
        JsonNode body = json(response);

        assertEquals(200, response.statusCode());
        assertEquals(1, body.path("items").size());
        assertEquals("MODIFIED", body.path("items").get(0).path("type").asText());
        assertEquals("content changed", body.path("items").get(0).path("details").asText());
    }

    @Test
    void missingAndMalformedFileIdsReturnNotFoundAndBadRequest() throws Exception {
        assertEquals(404, get("/api/files/99999").statusCode());
        assertEquals(400, get("/api/files/not-a-number").statusCode());
        assertEquals(400, get("/api/files/-1").statusCode());
    }

    @Test
    void invalidPaginationStatusAndUnknownParametersReturnBadRequest() throws Exception {
        assertEquals(400, get("/api/files?limit=0").statusCode());
        assertEquals(400, get("/api/files?offset=-1").statusCode());
        assertEquals(400, get("/api/files?limit=not-a-number").statusCode());
        assertEquals(400, get("/api/files?status=unknown").statusCode());
        assertEquals(400, get("/api/events?type=unknown").statusCode());
        assertEquals(400, get("/api/files?unsupported=true").statusCode());
    }

    @Test
    void requestsAreRejectedDuringBaselineMaintenance() throws Exception {
        BaselineRuntimeCoordinator.MaintenanceToken token =
                coordinator.beginMaintenance(Duration.ofSeconds(1));
        try {
            HttpResponse<String> response = get("/api/files");
            HttpResponse<String> scanResponse = postScan(server);
            assertEquals(409, response.statusCode());
            assertEquals("baseline_maintenance", json(response).path("error").asText());
            assertEquals(409, scanResponse.statusCode());
        } finally {
            coordinator.reopenAfterRollback(token);
        }
    }

    @Test
    void postScanRunsRealScanPersistsResultsAndExposesStatus() throws Exception {
        Files.writeString(monitoredRoot.resolve("new.txt"), "new content");

        HttpResponse<String> accepted = postScan(server);
        JsonNode acceptedBody = json(accepted);
        String id = acceptedBody.path("id").asText();

        assertEquals(202, accepted.statusCode());
        assertFalse(id.isBlank());
        assertEquals("/api/scans/" + id, accepted.headers().firstValue("Location").orElseThrow());
        assertTrue(java.util.Set.of("QUEUED", "RUNNING", "SUCCEEDED")
                .contains(acceptedBody.path("status").asText()));

        scanJobService.completion(java.util.UUID.fromString(id))
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
        HttpResponse<String> status = get("/api/scans/" + id);
        JsonNode result = json(status);

        assertEquals(200, status.statusCode());
        assertEquals("SUCCEEDED", result.path("status").asText());
        assertEquals(1, result.path("filesChecked").asInt());
        assertEquals(0, result.path("safeCount").asInt());
        assertEquals(0, result.path("modifiedCount").asInt());
        assertEquals(1, result.path("newCount").asInt());
        assertEquals(0, result.path("deletedCount").asInt());
        assertEquals(0, result.path("errorCount").asInt());
        assertEquals(1, json(get("/api/events?type=NEW")).path("items").size());
        assertEquals(0, coordinator.activeOperationCount());
    }

    @Test
    void unknownAndMalformedScanIdsReturnNotFoundAndBadRequest() throws Exception {
        assertEquals(404, get(
                "/api/scans/00000000-0000-0000-0000-000000000001").statusCode());
        assertEquals(400, get("/api/scans/not-a-uuid").statusCode());
    }

    @Test
    void failedScanIsReportedAndReleasesItsCoordinatorLease() throws Exception {
        ScanJobService failingService = new ScanJobService(
                coordinator, backgroundTaskService,
                lease -> {
                    throw new IOException("injected scanner failure");
                });
        LocalApiServer failingServer = createServer(
                new ApiQueryService(
                        monitoredRoot, coordinator, databaseManager,
                        fileRepository, eventRepository),
                failingService);
        failingServer.start();
        try {
            HttpResponse<String> accepted = postScan(failingServer);
            String id = json(accepted).path("id").asText();
            failingService.completion(java.util.UUID.fromString(id))
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);

            HttpResponse<String> status = HTTP.send(
                    HttpRequest.newBuilder(uri(failingServer, "/api/scans/" + id))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, status.statusCode());
            assertEquals("FAILED", json(status).path("status").asText());
            assertEquals(0, coordinator.activeOperationCount());
        } finally {
            failingServer.close();
        }
    }

    @Test
    void concurrentScanRequestsReturnConflictUntilTheAcceptedJobFinishes() throws Exception {
        CountDownLatch scanStarted = new CountDownLatch(1);
        CountDownLatch releaseScan = new CountDownLatch(1);
        ScanJobService blockingService = new ScanJobService(
                coordinator, backgroundTaskService, lease -> {
                    scanStarted.countDown();
                    try {
                        if (!releaseScan.await(5, TimeUnit.SECONDS)) {
                            throw new IOException("test scan release timed out");
                        }
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new IOException("test scan interrupted", exception);
                    }
                    return new ScanReport(java.util.List.of());
                });
        LocalApiServer blockingServer = createServer(
                new ApiQueryService(
                        monitoredRoot, coordinator, databaseManager,
                        fileRepository, eventRepository),
                blockingService);
        blockingServer.start();
        try {
            HttpResponse<String> first = postScan(blockingServer);
            String id = json(first).path("id").asText();
            assertTrue(scanStarted.await(5, TimeUnit.SECONDS));

            HttpResponse<String> second = postScan(blockingServer);
            assertEquals(202, first.statusCode());
            assertEquals(409, second.statusCode());

            releaseScan.countDown();
            blockingService.completion(java.util.UUID.fromString(id))
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(0, coordinator.activeOperationCount());
        } finally {
            releaseScan.countDown();
            blockingServer.close();
        }
    }

    @Test
    void healthReportsDatabaseUnavailableWithoutExposingInternalDetails() throws Exception {
        Path blocker = temporaryDirectory.resolve("not-a-directory");
        Files.writeString(blocker, "block");
        DatabaseManager unavailableDatabase =
                new DatabaseManager(blocker.resolve("fim.sqlite"));
        ApiQueryService unavailableQuery = new ApiQueryService(
                monitoredRoot,
                coordinator,
                unavailableDatabase,
                new FileRepository(unavailableDatabase),
                new EventRepository(unavailableDatabase));
        LocalApiServer unavailableServer = createServer(unavailableQuery);
        unavailableServer.start();
        try {
            HttpResponse<String> response = HTTP.send(
                    HttpRequest.newBuilder(uri(unavailableServer, "/api/health")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            JsonNode body = json(response);
            assertEquals(503, response.statusCode());
            assertEquals("DOWN", body.path("databaseStatus").asText());
            assertFalse(response.body().contains(blocker.toString()));
        } finally {
            unavailableServer.close();
        }
    }

    @Test
    void healthRejectsDatabaseWithoutInitializedSchema() throws Exception {
        DatabaseManager emptyDatabase =
                new DatabaseManager(temporaryDirectory.resolve("empty.sqlite"));
        ApiQueryService emptySchemaQuery = new ApiQueryService(
                monitoredRoot,
                coordinator,
                emptyDatabase,
                new FileRepository(emptyDatabase),
                new EventRepository(emptyDatabase));
        LocalApiServer emptySchemaServer = createServer(emptySchemaQuery);
        emptySchemaServer.start();
        try {
            HttpResponse<String> response = HTTP.send(
                    HttpRequest.newBuilder(uri(emptySchemaServer, "/api/health")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(503, response.statusCode());
            assertEquals("DOWN", json(response).path("databaseStatus").asText());
        } finally {
            emptySchemaServer.close();
        }
    }

    @Test
    void rejectsUnsupportedMethodsAndRequestBodies() throws Exception {
        HttpResponse<String> post = HTTP.send(
                HttpRequest.newBuilder(uri(server, "/api/files"))
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        HttpResponse<String> getWithBody = HTTP.send(
                HttpRequest.newBuilder(uri(server, "/api/files"))
                        .method("GET", HttpRequest.BodyPublishers.ofString("not-accepted"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        HttpResponse<String> oversizedBody = HTTP.send(
                HttpRequest.newBuilder(uri(server, "/api/files"))
                        .method("GET", HttpRequest.BodyPublishers.ofString(
                                "x".repeat(8 * 1024 + 1)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(405, post.statusCode());
        assertEquals(400, getWithBody.statusCode());
        assertEquals(400, oversizedBody.statusCode());
    }

    @Test
    void serverBindsOnlyToLoopbackAndStopsCleanly() throws Exception {
        assertEquals("127.0.0.1",
                server.socketAddress().getAddress().getHostAddress());
        assertEquals(200, get("/api/health").statusCode());

        int port = server.port();
        server.close();
        assertFalse(server.isRunning());
        assertThrows(IOException.class, () -> HTTP.send(
                HttpRequest.newBuilder(URI.create(
                        "http://127.0.0.1:" + port + "/api/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString()));
    }

    @Test
    void portConflictIsReportedAsAnIOException() throws Exception {
        try (ServerSocket occupied = new ServerSocket()) {
            occupied.setReuseAddress(false);
            occupied.bind(new InetSocketAddress(
                    InetAddress.getByName(LocalApiServer.LOOPBACK_ADDRESS), 0));
            LocalApiServer fixedPort = new LocalApiServer(
                    new ApiQueryService(monitoredRoot, coordinator, databaseManager,
                            fileRepository, eventRepository),
                    scanJobService,
                    occupied.getLocalPort());
            try {
                assertThrows(IOException.class, fixedPort::start);
            } finally {
                fixedPort.close();
            }
        }
    }

    private long saveFile(String name, FileStatus status) throws SQLException {
        Path file = monitoredRoot.resolve(name);
        return fileRepository.save(new MonitoredFileRecord(
                0,
                monitoredRoot.toString(),
                file.toString(),
                "a".repeat(64),
                status,
                null,
                Instant.now().toString()));
    }

    private LocalApiServer createServer(ApiQueryService service) {
        return createServer(service, scanJobService);
    }

    private LocalApiServer createServer(
            ApiQueryService service, ScanJobService jobs) {
        return new LocalApiServer(service, jobs, 0);
    }

    private HttpResponse<String> get(String path) throws Exception {
        return HTTP.send(
                HttpRequest.newBuilder(uri(server, path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postScan(LocalApiServer target) throws Exception {
        return HTTP.send(
                HttpRequest.newBuilder(uri(target, "/api/scans"))
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static URI uri(LocalApiServer target, String path) {
        return URI.create("http://127.0.0.1:" + target.port() + path);
    }

    private static JsonNode json(HttpResponse<String> response) throws IOException {
        return JSON.readTree(response.body());
    }
}
