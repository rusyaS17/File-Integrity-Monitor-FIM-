package kz.kaznaru.fim.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import kz.kaznaru.fim.application.ApiQueryService;
import kz.kaznaru.fim.application.BaselineRuntimeCoordinator.OperationRejectedException;
import kz.kaznaru.fim.application.ScanJobService;
import kz.kaznaru.fim.database.FileEventRecord;
import kz.kaznaru.fim.database.MonitoredFileRecord;
import kz.kaznaru.fim.model.FileStatus;
import kz.kaznaru.fim.model.EventType;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Routes and validates local API requests and maps failures to safe HTTP responses. */
final class ApiRouter implements HttpHandler {

    private static final Logger LOGGER = Logger.getLogger(ApiRouter.class.getName());
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;
    private static final int MAX_REQUEST_BODY_BYTES = 8 * 1024;
    private static final String API_PREFIX = "/api";

    private final ApiQueryService queryService;
    private final ScanJobService scanJobService;

    ApiRouter(ApiQueryService queryService, ScanJobService scanJobService) {
        this.queryService = queryService;
        this.scanJobService = scanJobService;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        try {
            byte[] requestBody = readRequestBody(exchange.getRequestBody());
            if (requestBody.length > MAX_REQUEST_BODY_BYTES) {
                throw new HttpError(400, "request_too_large",
                        "Request body exceeds the allowed size.");
            }
            String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
            String path = exchange.getRequestURI().getPath();
            if ("GET".equals(method)) {
                if (requestBody.length > 0) {
                    throw new HttpError(400, "request_body_not_allowed",
                            "GET requests must not include a request body.");
                }
                routeGet(exchange);
            } else if ("POST".equals(method) && "/api/scans".equals(path)) {
                if (requestBody.length > 0) {
                    throw new HttpError(400, "request_body_not_allowed",
                            "POST /api/scans does not accept a request body.");
                }
                requireNoQueryParameters(exchange, List.of());
                submitScan(exchange);
            } else if ("POST".equals(method)) {
                rejectUnsupportedMethod(exchange, path);
            } else {
                rejectUnsupportedMethod(exchange, path);
            }
        } catch (HttpError error) {
            writeError(exchange, error.status(), error.code(), error.getMessage());
        } catch (ScanJobService.ScanConflictException exception) {
            writeError(exchange, 409, "scan_conflict", exception.getMessage());
        } catch (ScanJobService.ScanUnavailableException exception) {
            writeError(exchange, 503, "scan_unavailable",
                    "The scan service is unavailable. Try again later.");
        } catch (OperationRejectedException exception) {
            writeError(exchange, 409, "baseline_maintenance",
                    "The request is unavailable while baseline maintenance is in progress.");
        } catch (SQLException exception) {
            LOGGER.log(Level.WARNING, "Local API database query failed.", exception);
            writeError(exchange, 503, "database_unavailable",
                    "The local database is temporarily unavailable.");
        } catch (IllegalArgumentException exception) {
            writeError(exchange, 400, "invalid_request",
                    "Request parameters are invalid.");
        } catch (Exception exception) {
            LOGGER.log(Level.SEVERE, "Unexpected local API request failure.", exception);
            writeError(exchange, 500, "internal_error",
                    "The request could not be completed.");
        } finally {
            exchange.close();
        }
    }

    private void routeGet(HttpExchange exchange) throws IOException, SQLException {
        String path = exchange.getRequestURI().getPath();
        if ("/api/health".equals(path)) {
            requireNoQueryParameters(exchange, List.of());
            ApiQueryService.HealthSnapshot snapshot = queryService.health();
            ApiDtos.HealthResponse response = ApiDtos.HealthResponse.from(snapshot, true);
            writeJson(exchange, snapshot.databaseAvailable() ? 200 : 503, response);
            return;
        }

        if ("/api/files".equals(path)) {
            Map<String, String> parameters = queryParameters(exchange, List.of(
                    "limit", "offset", "status"));
            int limit = parseLimit(parameters.get("limit"));
            int offset = parseOffset(parameters.get("offset"));
            Optional<FileStatus> status = parseStatus(parameters.get("status"), "status");
            List<ApiDtos.FileResponse> files = queryService.files(limit, offset, status).stream()
                    .map(ApiDtos.FileResponse::from)
                    .toList();
            writeJson(exchange, 200, new ApiDtos.PageResponse<>(files, limit, offset));
            return;
        }

        if (path.startsWith("/api/files/")) {
            requireNoQueryParameters(exchange, List.of());
            String idValue = path.substring("/api/files/".length());
            if (idValue.isBlank() || idValue.contains("/")) {
                throw notFound();
            }
            long id = parseId(idValue);
            Optional<MonitoredFileRecord> record = queryService.file(id);
            if (record.isEmpty()) {
                throw notFound();
            }
            writeJson(exchange, 200, ApiDtos.FileResponse.from(record.orElseThrow()));
            return;
        }

        if ("/api/events".equals(path)) {
            Map<String, String> parameters = queryParameters(exchange, List.of(
                    "limit", "offset", "type"));
            int limit = parseLimit(parameters.get("limit"));
            int offset = parseOffset(parameters.get("offset"));
            Optional<EventType> eventType = parseEventType(parameters.get("type"));
            List<ApiDtos.EventResponse> events =
                    queryService.events(limit, offset, eventType).stream()
                            .map(ApiDtos.EventResponse::from)
                            .toList();
            writeJson(exchange, 200, new ApiDtos.PageResponse<>(events, limit, offset));
            return;
        }

        if (path.startsWith("/api/scans/")) {
            requireNoQueryParameters(exchange, List.of());
            String idValue = path.substring("/api/scans/".length());
            if (idValue.isBlank() || idValue.contains("/")) {
                throw notFound();
            }
            UUID id = parseUuid(idValue);
            ScanJobService.ScanJobSnapshot job = scanJobService.find(id)
                    .orElseThrow(ApiRouter::notFound);
            writeJson(exchange, 200, ApiDtos.ScanJobResponse.from(job));
            return;
        }

        if ("/api/scans".equals(path)) {
            rejectUnsupportedMethod(exchange, path);
        }

        throw notFound();
    }

    private void submitScan(HttpExchange exchange) throws IOException {
        ScanJobService.ScanJobSnapshot job = scanJobService.submit();
        exchange.getResponseHeaders().set("Location", "/api/scans/" + job.id());
        writeJson(exchange, 202, ApiDtos.ScanJobResponse.from(job));
    }

    private static byte[] readRequestBody(InputStream input) throws IOException {
        return input.readNBytes(MAX_REQUEST_BODY_BYTES + 1);
    }

    private static Map<String, String> queryParameters(
            HttpExchange exchange, List<String> allowedNames) {
        String rawQuery = exchange.getRequestURI().getRawQuery();
        Map<String, String> parameters = new HashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return parameters;
        }
        for (String pair : rawQuery.split("&", -1)) {
            if (pair.isBlank()) {
                throw new HttpError(400, "invalid_query", "Query parameters are malformed.");
            }
            String[] parts = pair.split("=", 2);
            String name = decode(parts[0]);
            String value = parts.length == 2 ? decode(parts[1]) : "";
            if (!allowedNames.contains(name)) {
                throw new HttpError(400, "unknown_parameter",
                        "Unsupported query parameter: " + name);
            }
            if (parameters.putIfAbsent(name, value) != null) {
                throw new HttpError(400, "duplicate_parameter",
                        "Query parameter may only be supplied once: " + name);
            }
        }
        return parameters;
    }

    private static void requireNoQueryParameters(
            HttpExchange exchange, List<String> allowedNames) {
        if (!queryParameters(exchange, allowedNames).isEmpty()) {
            throw new HttpError(400, "unexpected_parameter",
                    "This endpoint does not accept query parameters.");
        }
    }

    private static String decode(String value) {
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException exception) {
            throw new HttpError(400, "invalid_query", "Query parameters are malformed.");
        }
    }

    private static int parseLimit(String value) {
        if (value == null) {
            return DEFAULT_LIMIT;
        }
        int limit = parseInteger(value, "limit");
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new HttpError(400, "invalid_limit",
                    "limit must be between 1 and " + MAX_LIMIT + ".");
        }
        return limit;
    }

    private static int parseOffset(String value) {
        if (value == null) {
            return 0;
        }
        int offset = parseInteger(value, "offset");
        if (offset < 0) {
            throw new HttpError(400, "invalid_offset", "offset must not be negative.");
        }
        return offset;
    }

    private static int parseInteger(String value, String name) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException exception) {
            throw new HttpError(400, "invalid_" + name,
                    name + " must be a whole number.");
        }
    }

    private static long parseId(String value) {
        try {
            long id = Long.parseLong(value);
            if (id <= 0) {
                throw new NumberFormatException("ID must be positive");
            }
            return id;
        } catch (NumberFormatException exception) {
            throw new HttpError(400, "invalid_id", "File ID must be a positive integer.");
        }
    }

    private static UUID parseUuid(String value) {
        try {
            UUID id = UUID.fromString(value);
            if (!id.toString().equalsIgnoreCase(value)) {
                throw new IllegalArgumentException("Invalid UUID format");
            }
            return id;
        } catch (IllegalArgumentException exception) {
            throw new HttpError(400, "invalid_id", "Scan ID must be a UUID.");
        }
    }

    private static Optional<FileStatus> parseStatus(String value, String parameterName) {
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(FileStatus.valueOf(value.toUpperCase(Locale.ROOT)));
        } catch (IllegalArgumentException exception) {
            throw new HttpError(400, "invalid_" + parameterName,
                    "Unsupported " + parameterName + " value.");
        }
    }

    private static Optional<EventType> parseEventType(String value) {
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(EventType.valueOf(value.toUpperCase(Locale.ROOT)));
        } catch (IllegalArgumentException exception) {
            throw new HttpError(400, "invalid_type", "Unsupported type value.");
        }
    }

    private static HttpError notFound() {
        return new HttpError(404, "not_found", "The requested resource was not found.");
    }

    private static void rejectUnsupportedMethod(HttpExchange exchange, String path) {
        String allowedMethods = allowedMethods(path);
        if (allowedMethods == null) {
            throw notFound();
        }
        exchange.getResponseHeaders().set("Allow", allowedMethods);
        throw new HttpError(405, "method_not_allowed",
                "The HTTP method is not supported for this endpoint.");
    }

    private static String allowedMethods(String path) {
        if ("/api/scans".equals(path)) {
            return "POST";
        }
        if ("/api/health".equals(path)
                || "/api/files".equals(path)
                || path.startsWith("/api/files/")
                || "/api/events".equals(path)
                || path.startsWith("/api/scans/")) {
            return "GET";
        }
        return null;
    }

    private static void writeJson(HttpExchange exchange, int status, Object response)
            throws IOException {
        byte[] body = JSON.writeValueAsBytes(response);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }

    private static void writeError(
            HttpExchange exchange, int status, String code, String message) {
        try {
            writeJson(exchange, status, new ApiDtos.ErrorResponse(code, message));
        } catch (IOException exception) {
            LOGGER.log(Level.FINE, "Could not write local API error response.", exception);
            exchange.close();
        }
    }

    private static final class HttpError extends RuntimeException {
        private final int status;
        private final String code;

        private HttpError(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }

        private int status() {
            return status;
        }

        private String code() {
            return code;
        }
    }
}
