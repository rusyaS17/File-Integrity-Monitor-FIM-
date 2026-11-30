package kz.kaznaru.fim.api;

import kz.kaznaru.fim.application.ApiQueryService;
import kz.kaznaru.fim.application.ScanJobService;
import kz.kaznaru.fim.database.FileEventRecord;
import kz.kaznaru.fim.database.MonitoredFileRecord;
import kz.kaznaru.fim.model.FileStatus;
import kz.kaznaru.fim.model.EventType;

import java.util.List;

/** JSON-facing response types kept separate from database records. */
public final class ApiDtos {

    private ApiDtos() {
    }

    public record HealthResponse(
            String serverStatus,
            String databaseStatus,
            String baselineState,
            String version) {

        public static HealthResponse from(
                ApiQueryService.HealthSnapshot snapshot, boolean serverRunning) {
            return new HealthResponse(
                    serverRunning ? "UP" : "DOWN",
                    snapshot.databaseAvailable() ? "UP" : "DOWN",
                    snapshot.baselineState().name(),
                    snapshot.version());
        }
    }

    public record FileResponse(
            long id,
            String path,
            String sha256Hash,
            FileStatus status,
            String details,
            String lastSeenUtc) {

        public static FileResponse from(MonitoredFileRecord record) {
            return new FileResponse(
                    record.id(),
                    record.filePath(),
                    record.sha256Hash(),
                    record.status(),
                    record.details(),
                    record.lastSeenUtc());
        }
    }

    public record EventResponse(
            long id,
            Long fileId,
            String path,
            EventType type,
            String oldHash,
            String newHash,
            String details,
            String occurredAtUtc) {

        public static EventResponse from(FileEventRecord record) {
            return new EventResponse(
                    record.id(),
                    record.monitoredFileId(),
                    record.filePath(),
                    record.eventType(),
                    record.oldHash(),
                    record.newHash(),
                    record.details(),
                    record.occurredAtUtc());
        }
    }

    public record ScanJobResponse(
            String id,
            String status,
            String startedAt,
            String completedAt,
            Long filesChecked,
            Long safeCount,
            Long modifiedCount,
            Long newCount,
            Long deletedCount,
            Long errorCount) {

        public static ScanJobResponse from(ScanJobService.ScanJobSnapshot snapshot) {
            return new ScanJobResponse(
                    snapshot.id().toString(),
                    snapshot.status().name(),
                    snapshot.startedAt(),
                    snapshot.completedAt(),
                    snapshot.filesChecked(),
                    snapshot.safeCount(),
                    snapshot.modifiedCount(),
                    snapshot.newCount(),
                    snapshot.deletedCount(),
                    snapshot.errorCount());
        }
    }

    public record PageResponse<T>(List<T> items, int limit, int offset) {

        public PageResponse {
            items = List.copyOf(items);
        }
    }

    public record ErrorResponse(String error, String message) {
    }
}
