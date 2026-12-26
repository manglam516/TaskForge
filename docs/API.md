# TaskForge HTTP API — Phase 8

Start the [backend and database](../README.md#run-the-development-foundation). The development base URL is `http://127.0.0.1:8080/api/v1`. Send JSON with `Content-Type: application/json`. Resource IDs are decimal strings. Every operation except registration and login requires `Authorization: Bearer <accessToken>`. Never send credentials over public HTTP.

## Analytics filters

All four reads accept ISO-8601 instant parameters `from` inclusive and `to` exclusive on job creation, defaulting to the seven days ending now. Maximum 90 days. Timeseries and admin analytics accept `bucket=DAY` (default) or `HOUR` (maximum 14 days). Invalid ranges or buckets return 400. See [examples and counting rules](OBSERVABILITY.md#analytics).

## Initial administrator

For API or ALL_IN_ONE startup, supply both `TASKFORGE_ADMIN_EMAIL` and `TASKFORGE_ADMIN_PASSWORD` through the JVM environment. For example, on a trusted development host use a unique email and a random password generated with `openssl rand -hex 24`. Keep it in a password manager. Leave both unset or empty to skip provisioning.

RECOVERY, WORKER, PUBLISHER and SCHEDULER skip administrator bootstrap. Bootstrap serializes account creation and inserts an ADMIN only if none exists. Existing administrators retain their credentials. A colliding USER is never promoted. A malformed or incomplete pair fails startup. Remove both bootstrap variables from the environment and local file after provisioning, then restart. Keep the JWT signing secret separate. Avoid disabling the sole administrator.

## Operations

| Method and path | Access | Success |
|---|---|---|
| POST /auth/register | Public | 201 account, always USER |
| POST /auth/login | Public | 200 accessToken, tokenType Bearer and expiresIn 3600 |
| GET /auth/me | Signed in | 200 current account |
| POST /jobs | Owner | 202 new summary or 200 matching keyed repeat |
| GET /jobs | Owner | 200 page of job summaries |
| GET /jobs/{id} | Owner | 200 detail including payload and execution settings |
| POST /jobs/{id}/cancel | Owner | 200 cancelled summary |
| POST /jobs/{id}/replay | Owner | 202 new summary with replayOfJobId |
| GET /analytics/overview | Owner | 200 counts by current state |
| GET /analytics/timeseries | Owner | 200 job creation counts by UTC bucket |
| GET /analytics/job-types | Owner | 200 counts by handler type |
| GET /admin/analytics | ADMIN | 200 system overview and timeseries |
| GET /admin/users | ADMIN | 200 account page, optional status |
| PATCH /admin/users/{id}/status | ADMIN | 200 updated account |
| GET /admin/workers | ADMIN | 200 worker health page |
| GET /admin/jobs | ADMIN | 200 system job page |
| GET /admin/jobs/{id} | ADMIN | 200 job detail |
| POST /admin/jobs/{id}/cancel | ADMIN | 200 cancelled summary |
| POST /admin/jobs/{id}/replay | ADMIN | 202 new job for original owner |
| GET /admin/dead-letter | ADMIN | 200 page of FAILED jobs |

### Sign in and submit

Register with the following shape, replacing the password placeholder with a unique secret. Reuse the same fields for login. Use a valid email up to 254 characters. Passwords require at least 12 characters and at most 72 UTF-8 bytes. BCrypt uses cost 12. Responses omit hashes.

```json
{"email":"owner@example.org","password":"<unique-local-password>"}
```

The signed access token expires after 60 minutes. The server verifies HS256, issuer, audience, expiry and subject before checking account status and current role. No refresh route exists. The status update body accepts `{"status":"DISABLED"}` or `{"status":"ACTIVE"}`. Disabled users lose access on subsequent requests. If account lookup is unavailable, authentication fails closed with 503 and a correlation ID. Their jobs and reservations remain intact.

Submit the following to POST /jobs with an optional header such as `Idempotency-Key: report-dec24-01`. Keys are case-sensitive, 1–128 visible ASCII characters. Send one header. Omitting the key permits independent submissions.

```json
{
  "type": "REPORT_GENERATION",
  "priority": "HIGH",
  "payload": {"rows": [{"amount": 12}, {"amount": 7.25}]},
  "timing": {"mode": "DELAYED", "delaySeconds": 60},
  "timeoutSeconds": 30,
  "maxAttempts": 3
}
```

Example accepted summary, with nullable fields omitted for readability.

```json
{"id":"42","userId":"7","type":"REPORT_GENERATION","priority":"HIGH","state":"SCHEDULED","createdAt":"2026-12-24T12:00:00Z","scheduledAt":"2026-12-24T12:01:00Z"}
```

A 202 means PostgreSQL committed the job and any immediately due [dispatch intent](MESSAGING.md). Kafka can be offline at acceptance. Scheduled work gets its intent on promotion. An identical keyed request returns the current summary, even at quota or after cancellation. Equivalent report amounts such as `100`, `100.0` and `1e2` share a fingerprint. Changing normalized content under that key returns 409. Another owner can use the same key. See [fingerprinting and admission](DATABASE.md#acceptance-and-cancellation).

| Timing | Behavior |
|---|---|
| Omitted or `{"mode":"IMMEDIATE"}` | QUEUED with database queue timestamp |
| `{"mode":"DELAYED","delaySeconds":60}` | SCHEDULED relative to the database insert time, positive 32-bit integer seconds |
| `{"mode":"TIMESTAMP","at":"2030-01-01T08:00:00+05:30"}` | SCHEDULED at an absolute instant, ISO 8601 with offset and microsecond precision or coarser |

Eligibility does not guarantee a start. Even past timestamps enter SCHEDULED. Priority is HIGH, NORMAL (default) or LOW. Timeout is 1–300 seconds (default 30). Maximum attempts include the initial attempt and range from 1 to 10 (default 3).

### Payload validation

The entire request is bounded to 128 KiB and the compact UTF-8 JSON payload to 64 KiB. Unknown properties, duplicate keys, invalid types and mixed timing modes are rejected. Workers revalidate stored input.

| Type | Payload example | Accepted form |
|---|---|---|
| REPORT_GENERATION | `{"rows":[{"amount":12}]}` | 1–1,000 rows each containing one numeric amount with precision up to 18 and absolute decimal scale up to 12 |
| CSV_PROCESSING | `{"csv":"name,count\\na,2"}` | Unquoted comma-separated text, nonempty header fields, 1–1,000 data rows, constant width up to 64 columns, fields up to 4,096 characters |
| NOTIFICATION | `{"recipient":"demo","message":"ready"}` | Simulated recipient up to 128 ASCII letters, digits or characters from `_@.+-`, nonblank message up to 4,096 characters |
| DEMO_TASK | `{"durationMs":500,"failFirstAttempts":1}` | Integer duration from zero to timeout in milliseconds, optional failure count from zero through maxAttempts |

### Execution history and results

| GET path | Access | Response |
|---|---|---|
| /jobs/{id}/attempts | Owner | 200 page, newest attempt first |
| /jobs/{id}/result | Owner | 200 committed output or 409 RESULT_UNAVAILABLE |
| /admin/jobs/{id}/attempts | ADMIN | Same page across owners |
| /admin/jobs/{id}/result | ADMIN | Same result across owners |

Missing or out-of-scope jobs return 404. Attempts use the standard offset and limit below. Before claim the page is empty. Each item includes attemptNumber, startedAt, deadlineAt, finishedAt, outcome, failureCode and failureSummary. A RUNNING attempt has no finish time. COMPLETED has one committed result. An expired lease before the deadline produces ABANDONED. Deadline expiry produces TIMED_OUT. FAILED attempts distinguish permanent HANDLER_FAILED from retryable TRANSIENT_FAILURE and INTERRUPTED. Abandonment and timeout also consume one attempt and permit retry. RETRY_PENDING retains quota until cancellation or terminal settlement. Permanent failure or exhaustion ends in FAILED. With three attempts and failFirstAttempts=1, a healthy demo retries after five seconds and can succeed on attempt two. Replay restarts numbering.

Example successful response for the report above submitted without timing.

```json
{"result":{"rowCount":2,"total":19.25},"committedAt":"2026-12-25T10:00:00Z"}
```

Outputs are limited to 256 KiB compact UTF-8 JSON. Reports use exact decimal addition. CSV returns rowCount excluding the header and nonEmptyByColumn in header order. NOTIFICATION returns recipient and status SIMULATED. That receipt is the entire delivery effect. DEMO_TASK returns elapsedMs. Work at the exact timeout boundary may time out because the deadline includes finalization. Only QUEUED jobs run.

### Inspect and manage

For example, `GET /jobs?status=SCHEDULED&type=REPORT_GENERATION&priority=HIGH&offset=0&limit=20`. Optional creation time bounds are `from` inclusive and `to` exclusive, expressed as ISO instants. Administrative job lists also accept `userId`. Pages sort by creation time then ID, both descending. Offset defaults to zero. Limit defaults to 20 and must be 1–100.

```json
{"items":[],"offset":0,"limit":20,"total":0}
```

Cancel and replay take no body. Cancel accepts SCHEDULED, QUEUED or RETRY_PENDING only. Replay requires FAILED and creates an independent immediate job with a fresh attempt budget. DEMO_TASK can simulate a failure. Owner endpoints always scope reads and writes to the caller, including administrators.

### Worker monitoring

Administrators can request GET /api/v1/admin/workers?health=ACTIVE&offset=0&limit=20. Omit health for all workers or choose ACTIVE, DRAINING, STALE or STOPPED. Invalid filters or pagination return 400. The standard page lists newest registrations first with descending UUID as tie-breaker. Items include id, instanceName, createdAt, lastHeartbeatAt, health, concurrency, activeSlots and drainingAt. Legacy registrations can lack concurrency. Slot counts reflect the last report. Only [execution leases](WORKER_RECOVERY.md) authorize writes.

### Error contract

RFC 9457 errors use `application/problem+json`. The correlation ID is repeated in `X-Correlation-ID`. Example for conflicting keyed submissions follows.

```json
{"type":"urn:taskforge:problem:idempotency-conflict","title":"Conflict","status":409,"detail":"Key belongs to a different request.","instance":"/api/v1/jobs","code":"IDEMPOTENCY_CONFLICT","correlationId":"3a90c09e-03e0-4047-acde-6b279584b047"}
```

Expect 400 for invalid input, 401 for invalid credentials or tokens, 403 for disabled accounts or insufficient roles, 404 for missing or inaccessible jobs, 409 for conflicts, 413 for size violations, 429 for admission limits and 503 for unavailable persistence. Reuse the original key when retrying an uncertain submission.

### Recurring schedules

Every route below uses the authenticated owner, including for administrators. A missing or foreign schedule returns 404. Use the standard offset and limit on all three lists.

| Method and path | Success |
|---|---|
| POST /schedules | 201 enabled schedule |
| GET /schedules | 200 page, optional state (ENABLED or PAUSED) and type |
| GET /schedules/{id} | 200 schedule with template, state and cursor |
| PATCH /schedules/{id} | 200 updated schedule |
| POST /schedules/{id}/pause | 200 paused schedule |
| POST /schedules/{id}/resume | 200 enabled schedule |
| GET /schedules/{id}/jobs | 200 generated summaries with standard job filters |
| GET /schedules/{id}/events | 200 decisions, newest first |

Example creation body

~~~json
{"type":"DEMO_TASK","payload":{"durationMs":500},"cron":"0 */5 * * * *","zone":"Asia/Kolkata"}
~~~

Use the job fields and limits above, replacing timing with cron and optional zone (UTC by default). Supply six Spring fields starting with one fixed numeric second, up to 256 characters total. Use an IANA zone name up to 128 characters. Responses add id, userId, state, nextFireAt, nextCheckAt, createdAt and updatedAt. All instants are absolute. Invalid templates and empty patches return 400. At 20 enabled schedules, creation and resume return 429 SCHEDULE_QUOTA_EXCEEDED. Repeating the current state returns 409 SCHEDULE_STATE.

PATCH accepts a nonempty subset of creation fields. Supply the whole payload when changing it. Existing jobs retain their snapshots. Resume and timing changes start from database time. Pause and resume need no body. Job summaries and details include scheduleId and occurrenceAt for generated work. Replays have no schedule relationship.

Events include id, kind, reason, occurrenceAt, rangeEnd and createdAt. Kinds and reasons are SKIPPED/OVERLAP, COALESCED/MISFIRE and DEFERRED/JOB_QUOTA. See [scheduling examples](SCHEDULING.md) for range semantics.
