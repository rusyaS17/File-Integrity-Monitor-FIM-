# FIM SENTINEL Defense Demo Guide

This is a 10-minute walkthrough, plus setup, using a fresh temporary data directory. It does not use the repository's `monitored/`, `test.txt`, `baseline.txt`, or SQLite database. The examples create only `protected.txt` and `live-test.txt` under the temporary directory printed in Step 1.

## Prepare an Isolated Demo Directory (1 minute)

In PowerShell Terminal A, from the project root:

```powershell
$demoBase = Join-Path $env:TEMP ("fim-sentinel-defense-" + [guid]::NewGuid().ToString('N'))
$env:FIM_BASE_DIR = $demoBase
$monitored = Join-Path $demoBase 'monitored'
New-Item -ItemType Directory -Path $monitored -Force | Out-Null
Set-Content -LiteralPath (Join-Path $monitored 'protected.txt') -Value 'trusted baseline content'
Write-Host "Demo data directory: $demoBase"
.\mvnw.cmd javafx:run
```

The command starts the JavaFX desktop application and keeps Terminal A occupied until the window closes. Copy the printed demo directory path for Terminal B. If Maven or JavaFX cannot start, check the Java and Maven requirements in the README.

## Walkthrough

| Time | Screen / action | What to show |
| --- | --- | --- |
| 1:00–2:00 | Dashboard | Point out SQLite-backed file counts, the 24-hour hourly File activity chart, local-time labels, Recent Events, and monitoring controls. The chart may initially show 24 zero-valued intervals. |
| 2:00–3:00 | File Scanner | Show the monitored root and the `protected.txt` file. Run Scan Now and show the baseline-matching `SAFE` status and SHA-256. |
| 3:00–4:00 | Baseline Management | Show the primary baseline path and `ACTIVE` status. Explain that Create Initial Baseline is a one-time operation and is disabled when a primary baseline or backup exists. |
| 4:00–5:00 | Backup & Recovery | Create a backup while `protected.txt` still matches the Baseline, then verify it and show the manifest-backed file list. |
| 5:00–6:00 | File Monitoring | Start monitoring and show `RUNNING`. The watcher covers nested directories; periodic reconciliation is a fallback for missed notifications. |
| 6:00–8:00 | Create and modify files | Use the Terminal B commands below. Pause after each operation so the watcher can reconcile. |
| 8:00–9:00 | Restore the demo file | In Backup & Recovery, select the verified backup and `protected.txt`, choose Restore Selected File, and confirm the overwrite. This affects only the temporary demo directory. |
| 9:00–10:00 | Event History and REST API | Show NEW, MODIFIED, FILE_RESTORED, and DELETED events. Query health, files, and events, then submit a scan and poll its job status. |
| 10:00–11:00 | Settings and close | Show configured paths, loopback API address/port, Java and application versions, monitoring state, and baseline state. Stop monitoring before closing. |

## Create NEW, MODIFIED, and DELETED Events (Terminal B)

Open a second PowerShell window. Paste the exact temporary path printed in Terminal A:

```powershell
$env:FIM_BASE_DIR = 'C:\Users\<user>\AppData\Local\Temp\fim-sentinel-defense-<generated-id>'
$monitored = Join-Path $env:FIM_BASE_DIR 'monitored'
$protected = Join-Path $monitored 'protected.txt'
$liveFile = Join-Path $monitored 'live-test.txt'

Set-Content -LiteralPath $liveFile -Value 'created after the baseline'
Start-Sleep -Seconds 2
Add-Content -LiteralPath $liveFile -Value 'modified after the first observation'
Start-Sleep -Seconds 2
Add-Content -LiteralPath $protected -Value 'baseline file content changed'
Start-Sleep -Seconds 2
```

After the three `NEW`/`MODIFIED` observations appear, restore `protected.txt` through the UI as described above. Then remove it from Terminal B to demonstrate `DELETED`:

```powershell
Remove-Item -LiteralPath $protected
```

Expected event history:

| Operation | Event Type | File Status |
| --- | --- | --- |
| Create `live-test.txt` | `NEW` | `NEW` (the path is absent from the baseline) |
| Change `live-test.txt` after it was observed | `MODIFIED` | `NEW` (it remains absent from the baseline) |
| Change `protected.txt` | `MODIFIED` | `MODIFIED` |
| Restore `protected.txt` from the verified backup | `FILE_RESTORED` | `SAFE` after reconciliation |
| Delete `protected.txt` | `DELETED` | `DELETED` |

The pauses give WatchService processing time to persist each intermediate state. If an event is missed or delayed, periodic reconciliation runs every 30 seconds by default. Repeating an unchanged scan does not append another content-change event.

If `protected.txt` was not previously observed in SQLite, its first scan can also record `Event Type NEW` while showing `File Status SAFE`; that means the path is new to the database history but matches the trusted baseline.

## REST API Demonstration

The API is available while the desktop application is open. Run these commands in Terminal B after the file operations:

```powershell
$baseUrl = 'http://127.0.0.1:8080'
Invoke-RestMethod -Method Get -Uri "$baseUrl/api/health"
Invoke-RestMethod -Method Get -Uri "$baseUrl/api/files?limit=20&offset=0"
Invoke-RestMethod -Method Get -Uri "$baseUrl/api/events?limit=20&offset=0"

$job = Invoke-RestMethod -Method Post -Uri "$baseUrl/api/scans"
do {
    Start-Sleep -Seconds 1
    $job = Invoke-RestMethod -Method Get -Uri "$baseUrl/api/scans/$($job.id)"
} while ($job.status -eq 'QUEUED' -or $job.status -eq 'RUNNING')
$job
```

`POST /api/scans` has no request body. It scans the configured root and stores the resulting observations; it does not replace the baseline. See [API.md](API.md) for all endpoints and status codes.

## Close Safely

Stop monitoring from Dashboard or File Monitoring, then close the desktop window. The demonstration files, baseline, and database remain in the unique temporary directory so they can be reviewed. They are separate from repository and user data; remove that temporary directory later only after confirming the exact printed path and that the application is closed.
