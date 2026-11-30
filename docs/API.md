# REST API

FIM SENTINEL starts this API with the JavaFX desktop application. The server binds to `127.0.0.1` only and defaults to port `8080`; it does not serve the desktop UI. If `FIM_API_PORT=0` (or `-Dfim.api.port=0`) is configured, the operating system chooses a free port and the bound port appears in Settings.

The API is local and unauthenticated. Do not expose it through a reverse proxy or port-forward. Any local process that can connect to loopback can call it. The examples below illustrate the response shape; they do not create or seed records.

## Common Behavior

- JSON responses use `Content-Type: application/json; charset=utf-8` and `Cache-Control: no-store`.
- Query parameters must be URL-encoded, recognized by the endpoint, and supplied at most once. Unknown, malformed, or duplicate parameters return `400`.
- `limit` defaults to `50` and must be from `1` to `200`. `offset` defaults to `0` and must be a non-negative integer.
- File `status` values are `SAFE`, `MODIFIED`, `NEW`, `DELETED`, and `ERROR`.
- Event `type` filter values are `SAFE`, `MODIFIED`, `NEW`, `DELETED`, `ERROR`, `BACKUP_CREATED`, `BACKUP_VERIFIED`, `BACKUP_FAILED`, `FILE_RESTORED`, and `RESTORE_FAILED`; matching is case-insensitive.
- `SAFE` is part of the accepted enum, but the current persistence service does not emit `SAFE` events for ordinary observations.
- File status describes the file's relationship to the baseline. Event type describes the recorded transition from the previous SQLite observation.
- Timestamps ending in `Z` are UTC.
- File and event response `path` values are configured absolute paths. Event `details` may also contain a path. The server has no authentication and is restricted to loopback, so any local process that can connect can read this metadata.
- An error response has this shape:

```json
{
  "error": "invalid_request",
  "message": "Request parameters are invalid."
}
```

There is no authentication endpoint, no arbitrary path input, and no `PUT` or `DELETE` endpoint. `POST /api/scans` asks the application to scan its configured root; the scan can persist observed state and resulting events but does not rewrite the baseline.

Backup and restore operations are initiated from the JavaFX Backup & Recovery screen; the REST API does not create backups or restore files. Their results are visible through `GET /api/events`. These operational event records have `fileId: null`; integrity scan events continue to contain the matching monitored-file ID.

## `GET /api/health`

Returns API, database, baseline-maintenance, and application-version state. `baselineState` is the runtime coordination state (`OPEN`, `QUIESCING`, `MAINTENANCE`, or `RECOVERY_REQUIRED`), not the Baseline Management label (`ACTIVE`, `RECOVERED`, or `NOT_CREATED`).

Request body: none. Query parameters: none.

Illustrative response (`200` when the database tables are available):

```json
{
  "serverStatus": "UP",
  "databaseStatus": "UP",
  "baselineState": "OPEN",
  "version": "1.0.0-SNAPSHOT"
}
```

Possible status codes: `200` database available; `503` database unavailable or the required tables are absent; `400` unexpected query parameters; `405` unsupported method.

PowerShell:

```powershell
$baseUrl = 'http://127.0.0.1:8080'
Invoke-RestMethod -Method Get -Uri "$baseUrl/api/health"
```

## `GET /api/files`

Returns a page of latest file-state rows scoped to the configured monitored root, ordered by file path.

Query parameters:

| Name | Required | Meaning |
| --- | --- | --- |
| `limit` | No | Page size, default `50`, range `1`–`200` |
| `offset` | No | Number of rows to skip, default `0` |
| `status` | No | Exact `FileStatus` enum-value filter (case-insensitive) |

Request body: none.

Illustrative response (`200`):

```json
{
  "items": [
    {
      "id": 12,
      "path": "C:\\fim-demo\\monitored\\protected.txt",
      "sha256Hash": "<64 hexadecimal characters>",
      "status": "SAFE",
      "details": "SHA-256 matches the baseline",
      "lastSeenUtc": "2026-11-29T12:34:56Z"
    }
  ],
  "limit": 50,
  "offset": 0
}
```

Possible status codes: `200`; `400` invalid, repeated, or unsupported query parameter; `409` while baseline maintenance blocks reads; `405` unsupported method; `503` database unavailable; `500` unexpected server error.

PowerShell:

```powershell
Invoke-RestMethod -Method Get -Uri "$baseUrl/api/files?limit=20&offset=0&status=MODIFIED"
```

## `GET /api/files/{id}`

Returns one file-state row by positive database ID, only if it belongs to the configured monitored root. A row outside that root is returned as not found.

Path parameter: `id`, a positive integer. Query parameters and request body: none.

Illustrative response (`200`):

```json
{
  "id": 12,
  "path": "C:\\fim-demo\\monitored\\protected.txt",
  "sha256Hash": "<64 hexadecimal characters>",
  "status": "MODIFIED",
  "details": "SHA-256 does not match the baseline",
  "lastSeenUtc": "2026-11-29T12:34:56Z"
}
```

Possible status codes: `200`; `400` invalid or non-positive ID or unexpected query; `404` no matching row in the configured root; `409` baseline maintenance; `405` unsupported method; `503` database unavailable; `500` unexpected server error.

PowerShell:

```powershell
$page = Invoke-RestMethod -Method Get -Uri "$baseUrl/api/files?limit=1&offset=0"
if ($page.items.Count -gt 0) {
    $fileId = $page.items[0].id
    Invoke-RestMethod -Method Get -Uri "$baseUrl/api/files/$fileId"
}
```

## `GET /api/events`

Returns recent persisted events scoped to the configured monitored root, newest first.

Query parameters:

| Name | Required | Meaning |
| --- | --- | --- |
| `limit` | No | Page size, default `50`, range `1`–`200` |
| `offset` | No | Number of rows to skip, default `0` |
| `type` | No | Exact `EventType` enum-value filter (case-insensitive) |

Request body: none.

Illustrative response (`200`):

```json
{
  "items": [
    {
      "id": 34,
      "fileId": 12,
      "path": "C:\\fim-demo\\monitored\\protected.txt",
      "type": "MODIFIED",
      "oldHash": "<previous SHA-256>",
      "newHash": "<current SHA-256>",
      "details": "SHA-256 does not match the baseline",
      "occurredAtUtc": "2026-11-29T12:34:56Z"
    }
  ],
  "limit": 50,
  "offset": 0
}
```

Backup and restore operations appear in this endpoint as event records with a null `fileId`:

```json
{
  "items": [
    {
      "id": 35,
      "fileId": null,
      "path": "C:\\fim-demo\\monitored\\protected.txt",
      "type": "FILE_RESTORED",
      "oldHash": "<previous SHA-256 or null>",
      "newHash": "<restored SHA-256>",
      "details": "Restored from backup backup-20261129-230000-a1b2c3d4",
      "occurredAtUtc": "2026-11-29T12:34:56Z"
    }
  ],
  "limit": 50,
  "offset": 0
}
```

Possible status codes: `200`; `400` invalid, repeated, or unsupported query parameter; `409` baseline maintenance; `405` unsupported method; `503` database unavailable; `500` unexpected server error.

PowerShell:

```powershell
Invoke-RestMethod -Method Get -Uri "$baseUrl/api/events?limit=20&offset=0&type=NEW"
```

## `POST /api/scans`

Submits one asynchronous scan for the configured monitored root. The request accepts no JSON body and no query parameters. The response includes a `Location` header pointing to the job status resource.

Request body: none.

Illustrative accepted response (`202`; the job may already be `RUNNING` by the time it is returned):

```json
{
  "id": "1cc93d31-2f14-4f98-8c2f-a77aa4d27050",
  "status": "QUEUED",
  "startedAt": null,
  "completedAt": null,
  "filesChecked": null,
  "safeCount": null,
  "modifiedCount": null,
  "newCount": null,
  "deletedCount": null,
  "errorCount": null
}
```

Possible status codes: `202` accepted; `400` request body or query parameters supplied; `409` another API scan is queued/running or baseline maintenance is active; `405` unsupported method; `503` scan queue/service unavailable; `500` unexpected server error.

PowerShell:

```powershell
$job = Invoke-RestMethod -Method Post -Uri "$baseUrl/api/scans"
$job
```

## `GET /api/scans/{id}`

Returns the status of an in-memory scan job. The job registry is bounded and retained only for the lifetime of the application; completed jobs expire after 24 hours, and a process restart loses all job status.

Path parameter: `id`, a UUID. Query parameters and request body: none.

Illustrative completed response (`200`):

```json
{
  "id": "1cc93d31-2f14-4f98-8c2f-a77aa4d27050",
  "status": "SUCCEEDED",
  "startedAt": "2026-11-29T12:35:00Z",
  "completedAt": "2026-11-29T12:35:02Z",
  "filesChecked": 5,
  "safeCount": 3,
  "modifiedCount": 1,
  "newCount": 1,
  "deletedCount": 0,
  "errorCount": 0
}
```

`status` is `QUEUED`, `RUNNING`, `SUCCEEDED`, or `FAILED`. Counts and timestamps are null until the job reaches the relevant stage.

Possible status codes: `200`; `400` invalid UUID or unexpected query; `404` unknown, expired, or pre-restart job; `405` unsupported method; `500` unexpected server error.

PowerShell:

```powershell
Invoke-RestMethod -Method Get -Uri "$baseUrl/api/scans/$($job.id)"
```
