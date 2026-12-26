# TaskForge engineering blueprint

[Overview](../README.md) · [Decisions](ARCHITECTURE_DECISIONS.md) · [Delivery gates](DEVELOPMENT_ROADMAP.md)

This document specifies intended behavior. Examples, wire field names, additional tie-breakers and details explicitly marked proposed are design proposals. Performance and reliability criteria await measurement.

## Phase 8 implementation boundary

The [development setup](../README.md#run-the-development-foundation) runs one host JVM and the PostgreSQL and Kafka services in [Compose](../compose.yaml). The application root scans feature packages under `com.taskforge`. The identity and jobs features share configuration and HTTP error handling. See [current API contracts](API.md) and [database design](DATABASE.md). Typed configuration rejects unavailable roles. API serves requests, WORKER executes jobs with health-only HTTP access by default and SCHEDULER polls deadlines with health-only HTTP access by default. PUBLISHER sends outbox events and reconciles queued work with health-only HTTP access by default. RECOVERY closes expired attempts with health-only HTTP access by default. ALL_IN_ONE enables all five roles. See the [distributed deployment](WORKER_RECOVERY.md).

Flyway owns schema changes and creates its history table on first connection. V1 creates users and capacity counters. V2 creates jobs. V3 adds attempts and results. V4 persists schedules, child identities and events. V5 adds outbox triggers, publication evidence and repair scheduling. V6 adds worker identities, fenced leases and expiry scans. Hibernate validates account and job mappings without changing the schema. SQL script initialization and Flyway clean are disabled. Open Session in View is disabled to avoid extending persistence access through web rendering.

The dev profile binds HTTP to loopback with a five-connection pool. Tests bind to a random loopback port, use a two-connection pool and inject a disposable database URL and credentials. By default Actuator publishes only aggregate health, with discovery and probe groups disabled and component names and details hidden. The optional [monitoring profile](OBSERVABILITY.md) moves health and Prometheus to a dedicated internal port. Per-role metrics and structured job events complement scoped PostgreSQL aggregates. Compose readiness checks server availability with pg_isready. The JVM startup and integration tests additionally exercise authenticated database access. The rest of the blueprint after the execution walkthrough describes the full target system.

### Current execution walkthrough

Each publisher rotates HIGH, HIGH, NORMAL, HIGH, HIGH, NORMAL, LOW. Empty or locked lanes fall back to the remaining lanes in descending priority. Each lane uses next eligible publication time then job ID. The 4:2:1 weighting provides periodic opportunities under sustained load. Independent processes, contention and differing durations preclude global ordering. Publishers wait 250 ms by default after each pass. The [Kafka consumer](MESSAGING.md) reserves a slot before a targeted claim and synchronously commits resolved offsets in order.

```mermaid
sequenceDiagram
    participant T as Consumer and executor
    participant P as PostgreSQL
    participant A as Deadline timer
    T->>P: Lock one QUEUED job and commit RUNNING plus attempt
    P-->>T: Version and remaining time
    T->>A: Arm cooperative cancellation
    T->>T: Compute without transaction
    alt Handler exits before alarm
        T->>P: Guarded result or failure transaction
        opt Deadline passed during settlement
            P-->>T: Roll back tentative writes
            T->>P: Guarded timeout transaction
        end
    else Alarm wins
        A->>T: Interrupt handler
        A->>P: Guarded timeout transaction
        T->>P: On exit check timeout closure again
    end
    T->>T: Poll again only after handler exits
```

The fixed pool has a bounded queue within reserved concurrency. Each permit spans claim, handoff and actual handler exit. A separate timer pool can settle timeout while computation unwinds. Database time decides the outcome. Only one [guarded transaction](DATABASE.md#execution-transactions) can close the active attempt. Terminal closure releases admission quota even if a local thread remains busy. Shutdown stops intake, allows 30 seconds by default for drain, requests interruption and waits up to one additional second. Java cannot force a handler to exit safely.

The type registry binds validated JSON to four bounded functions. CSV validation and summarization each scan a line at a time. Only the result row carries an effect. See [handler contracts](API.md#execution-history-and-results). [Scheduling](SCHEDULING.md) promotes due retries alongside timed jobs. [Worker recovery](WORKER_RECOVERY.md) fences late commits and preserves attempt history.

## Scope and service contract

Users own jobs and schedules. Administrators can inspect activity across accounts and take explicit management actions. A successful asynchronous submission means the database committed the job and any immediately required dispatch intent. It promises neither a start time nor success. A client that loses the response can submit the same canonical request under the same key.

| Handler | Proposed bounded input example | Durable outcome |
|---|---|---|
| REPORT_GENERATION | `{"rows":[{"amount":12}]}` | Generated report with totals from supplied rows |
| CSV_PROCESSING | `{"csv":"name,count\na,2"}` | Row counts and column summaries |
| NOTIFICATION | `{"recipient":"demo","message":"ready"}` | Simulated delivery receipt stored as the effect |
| DEMO_TASK | `{"durationMs":500,"failFirstAttempts":1}` | Bounded elapsed-work summary or controlled failure |

Allow only these handlers. Validate schemas, sizes and numeric ranges before admission. Bound rows, columns, field lengths, nesting, allocation, output and iteration during processing. Stream CSV parsing with explicit limits. Reject malformed data and excessive results permanently. Cap demo duration by the execution timeout and failure simulation by the attempt budget. Pin handler-specific bounds with tests when introduced. No executable input, shell commands, user-controlled external URLs, real delivery, workflow DAGs, multi-tenancy, billing or AI features. No unnecessary microservices, Kubernetes, Redis, Quartz, ZooKeeper, Elasticsearch, Debezium or dedicated distributed tracing platform.

## Components and deployment

Package a modular monolith by feature under `com.taskforge`. Proposed boundaries are identity, jobs, scheduling, execution, dispatch and analytics. Expose narrow services for transitions. Spring MVC and Security govern entry, Spring Data JPA and Hibernate map durable records, parameterized native PostgreSQL operations handle contention, and Spring Kafka handles transport. Use Java 21, Spring Boot and Maven Wrapper. Pin exact compatible versions during Phase 2 or when each component enters scope.

| Configurable role | Responsibility |
|---|---|
| API | Authenticate, validate, admit, query, cancel, replay and manage schedules |
| Scheduler | Promote due jobs and retries, materialize cron occurrences |
| Recovery | Close expired execution leases. Publisher repairs dispatch. Workers report health |
| Outbox publisher | Claim intent, send and record broker acknowledgments |
| Worker | Register, reserve capacity, claim, execute and finalize attempts |
| All-in-one | Enable all applicable roles in one development process |

Use one backend Docker image with role selection. Maintain all-in-one development and distributed Docker Compose configurations. Planned distributed demonstration follows.

```mermaid
flowchart TB
    Browser --> Web[Nginx and React]
    Web --> API[1 API]
    API --> P[(1 PostgreSQL 17)]
    S[2 scheduler and recovery instances] --> P
    O[1 outbox publisher] --> P
    O --> K[1 Kafka KRaft broker]
    K --> W[3 workers]
    W --> P
    M[Prometheus] --> API
    M --> S
    M --> W
    M --> O
    G[Grafana] --> M
```

Nginx serves static assets and proxies API traffic. Require HTTPS publicly. Keep database, broker, metrics and management traffic on private networks with restricted access and persistent database and broker volumes. Gate readiness on role dependencies. Broker downtime should allow durable API acceptance while PostgreSQL and quotas permit. A single database and broker each represent a failure domain. This demonstration lacks production-grade infrastructure high availability. Public cloud hosting is optional.

## Lifecycle

```mermaid
stateDiagram-v2
    [*] --> SCHEDULED : delayed or timestamp
    [*] --> QUEUED : immediate or due cron
    SCHEDULED --> QUEUED : eligible
    RETRY_PENDING --> QUEUED : retry due
    QUEUED --> RUNNING : claim
    RUNNING --> COMPLETED : fenced success
    RUNNING --> RETRY_PENDING : retryable with budget
    RUNNING --> FAILED : permanent or exhausted
    SCHEDULED --> CANCELLED : cancel
    QUEUED --> CANCELLED : cancel
    RETRY_PENDING --> CANCELLED : cancel
```

Only these edges are legal. The four nonterminal states (SCHEDULED, QUEUED, RUNNING, RETRY_PENDING) consume capacity. COMPLETED, FAILED and CANCELLED are immutable. A claim creates a numbered attempt. Claim and cancellation serialize on the same job row and recheck state after locking. A rejected claim consumes no attempt. Timeouts and abandoned attempts follow the failure edges. Retries preserve the logical job. Replay of FAILED creates a new immediate job with the same owner, copied validated work and a source link, fresh budget and no schedule or occurrence identity. A running or terminal cancellation returns 409. If cancellation wins a race, any pending dispatch becomes harmless.

```mermaid
sequenceDiagram
    participant C as Client
    participant A as API
    participant P as PostgreSQL
    participant D as Publisher and Kafka
    participant W as Worker
    C->>A: Submit immediate job
    A->>P: Commit QUEUED and intent together
    P-->>A: Durable job ID
    A-->>C: 202 with job ID
    D->>P: Claim intent
    D->>W: Deliver dispatch
    W->>P: Commit claim and attempt
    W-->>D: Resolve offset in partition order
    W->>W: Run bounded handler
    W->>P: Commit fenced result and COMPLETED
```

V5 backfills existing queued rows during cutover. Workers discover work only through Kafka. PostgreSQL still serializes claims with cancellation and repair.

## Scheduling

Use PostgreSQL time throughout. Derive delays once from acceptance time and store absolute instants as TIMESTAMPTZ. Timestamp and delayed jobs start SCHEDULED even if already eligible on the first scan. Eligibility is the earliest allowed execution instant. Multiple schedulers poll every 500 ms by default, lock up to 100 due rows per batch with `FOR UPDATE SKIP LOCKED` and commit short transitions. Bound work per source so retries and cron scans make progress.

```mermaid
flowchart TD
    Poll[Poll using database time] --> Due{Due source}
    Due -->|Timestamp or delay| Q[Transition to QUEUED]
    Due -->|Retry eligibility| Q
    Due -->|Enabled cron| Lock[Lock schedule and read cursor]
    Lock --> Window[Determine normal or coalesced occurrence]
    Window --> Active{Active child}
    Active -->|Yes| Skip[Record skip and advance cursor]
    Active -->|No| Quota{Capacity}
    Quota -->|Yes| Create[Create independent QUEUED job and advance cursor]
    Quota -->|No| Defer[Defer admission with bounded rescan]
    Q --> Intent[Include intent from Phase 6]
    Create --> Intent
```

- Use Spring-compatible six-field cron (seconds through day of week), IANA zones defaulting to UTC, minimum interval 60 seconds. Validation requires one numeric second. Modern whole-minute zone offsets preserve this spacing across transitions. Reject expressions that cannot meet the bound.
- The DST policy skips nonexistent local times and treats both offsets of a repeated local time as distinct instants subject to overlap and misfire rules. Compute from the last cursor in zone, persist the next absolute instant. Test spring gaps, autumn repeats, UTC, non-hour shifts, minimum spacing and restart between repeated instants against the selected Spring version.
- Compare database time minus earliest due instant with a configurable misfire threshold. Default to 5 seconds, ten nominal poll intervals. Ordinary poll delay within threshold produces a normal occurrence. Beyond threshold, FIRE_ONCE represents the missed window through now by one recovery occurrence keyed by the first missed instant. Record the coalesced range and advance to the first future cron instant. Bound catch-up computation without generating a backlog of jobs.
- SKIP takes precedence when any active child exists, including a waiting retry. Record the skipped instant or range even when coalesced. Protect both occurrence uniqueness and the one-active-child rule in PostgreSQL. Quota handling records deferral, keeps the cursor due and delays the next check to avoid a hot loop. Re-evaluate misfire on readmission.
- Pausing excludes future generation while existing jobs continue. Resume and timing edits recompute from current database time without backfilling intentionally paused time. Serialize edits and generation on the schedule row.
- HIGH, NORMAL and LOW express best-effort priority. Weighted rotation across nonempty lanes with oldest first within each lane and periodic service for LOW applies at publication. Test sustained HIGH pressure. No global ordering or preemption.

## Execution ownership

Reserve one free slot before claiming. Each worker defaults to four execution threads with direct handoff or bounded buffering within reserved capacity. Pause partition intake when saturated while maintaining consumer polling and group membership. Release a reservation on failed claim. Keep a slot occupied until its handler actually exits.

```mermaid
sequenceDiagram
    participant A as Worker A
    participant P as PostgreSQL
    participant B as Worker B
    A->>P: Lock eligible QUEUED row
    B->>P: Compete for same row
    A->>P: Set RUNNING, increment fence, insert attempt
    P-->>A: Commit ownership
    P-->>B: Skip busy row or observe failed predicate
    A->>A: Execute outside transaction
```

For targeted dispatch, recheck after contention. A skipped lock alone never resolves a Kafka message. Recheck authoritative state. Each successful claim increments a monotonic per-job ownership version, sets worker UUID, 30-second lease and fixed deadline. Use fresh database wall time after acquiring the lock and after any blocking capacity locks, immediately before the guarded final write. Roll back the entire transaction, including tentative effects and counter changes, if the guard fails. Require RUNNING, matching worker and version, unexpired lease and unexpired deadline for every worker renewal, success, failure and effect. Never revive expired ownership during the recovery scan gap.

```mermaid
flowchart LR
    Tick[Execution heartbeat every 10 seconds] --> Guard{Ownership and time valid}
    Guard -->|Yes| Renew[Extend lease up to deadline]
    Guard -->|No| Stop[Stop work and discard stale output]
    Finish[Attempt finalization] --> Check{Same guard under lock}
    Check -->|Yes| Commit[Commit outcome atomically]
    Check -->|No| Reject[Reject stale write]
```

Separately update the workers registry every 10 seconds. Derive health from last heartbeat and draining status (stale after three missed intervals). Registry health alone cannot transfer ownership. Use independent capacity for heartbeat work. On deadline request cooperative interruption. A conditional timeout transaction checks RUNNING, the expected attempt and ownership version, and elapsed deadline, invalidates ownership and records timeout. Java interruption cannot force arbitrary code to terminate. Late writes fail even if interruption is ignored.

```mermaid
sequenceDiagram
    participant W as Original worker
    participant P as PostgreSQL
    participant R as Recovery
    W->>P: Last successful renewal
    Note over W: Crash or long pause
    R->>P: Scan every 5 seconds for expiry
    R->>P: Lock, recheck, invalidate and close attempt
    P-->>R: Commit RETRY_PENDING or FAILED
    W->>P: Late completion with old version
    P-->>W: Rejected
```

When lease and deadline coincide, deadline expiry takes precedence. Both timeout and abandonment consume the already numbered attempt. On shutdown mark draining, stop new claims and drain for 30 seconds with renewals for active work. Then request interruption and cease renewals for unfinished work. Recovery resolves expired attempts.

## Messaging and failure policy

From Phase 6 use one local KRaft broker with persistent storage, replication factor 1, explicit topic provisioning and automatic creation disabled. Use `taskforge.jobs.dispatch` with six partitions, seven-day retention, job ID key, producer idempotence enabled, group `taskforge-workers` and consumer auto-commit disabled. Provision a separate messaging dead-letter topic (`taskforge.jobs.dispatch.dlt`) with 30-day retention.

Dispatch event `{"schemaVersion":1,"eventId":"547d398b-66bd-4330-ac11-08168caa6421","jobId":"42","dispatchVersion":2,"priority":"NORMAL","queuedAt":"2026-12-24T12:00:00Z"}`. Fetch payload and current policy from PostgreSQL. Dispatch versions distinguish queue generations. Ownership versions protect execution writes.

```mermaid
sequenceDiagram
    participant J as Job service
    participant P as PostgreSQL
    participant O as Publisher
    participant K as Kafka
    J->>P: Commit queue transition and versioned intent
    O->>P: Commit bounded priority-aware claim with expiry
    O->>K: Publish outside transaction
    K-->>O: Broker acknowledgment
    O->>P: Mark published if claim still current
```

Poll eligible outbox rows with skip-locked claims. Use a unique claim token per acquisition. Require the current unexpired token for both success and failure updates. On error persist bounded exponential retry timing and a sanitized reason. Recover expired claims after crashes. An acknowledgment followed by a crash before marking publication permits duplicates even with producer idempotence. Never discard unresolved intent.

```mermaid
flowchart TD
    Read[Read partition in order] --> Valid{Decodable supported event}
    Valid -->|No| DLT[Publish to messaging dead letter]
    DLT -->|Confirmed| Done[Resolve record]
    DLT -->|Unavailable| Wait[Keep offset unresolved]
    Valid -->|Yes| State{Database outcome}
    State -->|Claim committed| Done
    State -->|Duplicate or obsolete confirmed| Done
    State -->|Transient error or busy| Wait
    Done --> Prefix[Commit only contiguous resolved prefix]
```

Resolve known stale versions, cancelled, terminal or already claimed jobs by durable state inspection. Quarantine permanently unprocessable identifiers or impossible future versions after verification. Preserve source partition and offset for diagnosis. Transient database failures must never become dead letters. Track the next offset after the highest contiguous resolved record per partition. On rebalance stop intake for revoked partitions, commit only safe progress while assigned and discard local unresolved buffers for redelivery. Keep valid database leases independent of assignment. RECOVERY resolves abandoned claims independently of Kafka offsets.

```mermaid
flowchart LR
    Problem{Failure class} -->|Malformed dispatch| DLT[Kafka messaging dead letter]
    Problem -->|Permanent handler failure| F[FAILED in PostgreSQL]
    Problem -->|Transient, timeout or abandoned| Budget{Attempts left}
    Budget -->|No| F
    Budget -->|Yes| Retry[RETRY_PENDING until database timestamp]
    Retry --> Queue[QUEUED with fresh dispatch version]
    F -->|Authorized replay| New[New independent job]
```

Default three total attempts including the first, configurable from one to ten. Treat transient resource failures as retryable and unsupported or invalid work as permanent. Jitter keeps the first delay at 5 seconds. For later failed attempt n, sample between half and all of `min(300, 5 × 2^(n−1))` seconds. Store the sampled eligibility once. Infrastructure uncertainty during finalization requires checking durable state before retrying a write. Never sleep inside a transaction. FAILED jobs form the business dead-letter registry.

```mermaid
flowchart TD
    Scan[Bounded scan of aging QUEUED rows] --> Lock[Lock and recheck state and version]
    Lock --> Same{Still queued and due for repair}
    Same -->|No| Leave[Leave unchanged]
    Same -->|Yes| Intent{Current intent}
    Intent -->|Live or uncertain delivery| Later[Defer and advance scan cursor]
    Intent -->|Pending or claimed| Recover[Use publisher recovery]
    Intent -->|Confirmed missing or stranded| Repair[Increment version and insert new intent atomically]
    Repair --> Old[Older deliveries become obsolete]
```

The Phase 6 repair policy records the acknowledged partition, offset and publication time against the current job generation so evidence survives published outbox cleanup. Obtain broker observations outside the transaction. Recheck the same generation and evidence under lock before repair.

- Repair a confirmed missing intent that was never published, or a still-queued generation whose acknowledged offset is behind the partition log start or the group's contiguous committed position. Normal claim and cancellation races must abort obsolete repairs.
- Age or aggregate lag alone cannot prove loss. Leave a readable, unconsumed message valid even during a long stall. For uncertain broker state, retry observation and alert on persistent age. Expired publisher claims retry the same intent.
- Order bounded scans by next check and ID, skipping locked rows at selection and recheck. Move deferred rows to a future check so a stalled batch cannot hide other jobs. Apply configurable grace and increasing cooldown to repairs. Validate thresholds in Phase 6 and stress-test in Phase 8 with stalled partitions, sustained backlog, expired retention and missing intent.

Transport is at least once. Computation can repeat. Only fenced, transactional database effects for supported handlers are protected against duplicate commits. No exactly-once execution or arbitrary external effect guarantee.

## Logical data model

Eight domain tables. Use BIGINT identity for users, jobs, job_attempts, schedules and schedule_events. Workers and outbox events use UUIDs. Job results share the job primary key. Absolute timestamps use TIMESTAMPTZ. Use VARCHAR Java enum mappings with CHECK constraints, JSONB documents, Flyway migrations and Hibernate schema validation.

```mermaid
erDiagram
    users ||--o{ jobs : owns
    users ||--o{ schedules : owns
    schedules o|--o{ jobs : generates
    schedules ||--o{ schedule_events : records
    jobs o|--o{ jobs : replay_source
    jobs ||--o{ job_attempts : has
    jobs ||--o| job_results : commits
    jobs ||--o{ outbox_events : dispatches
    workers o|--o{ jobs : holds
    workers ||--o{ job_attempts : executes
```

| Table | Logical columns and constraints |
|---|---|
| users | id, normalized unique email, password_hash, role, status, created_at, updated_at |
| jobs | id, user_id, type, priority, state, payload JSONB, created_at, scheduled_at, queued_at, retry_at, started_at, finished_at, attempt_count, max_attempts, timeout_seconds, failure_code, safe failure summary, worker_id, lease_until, deadline_at, ownership_version, dispatch_version, published_partition, published_offset, published_at, repair_count, next_reconcile_at, idempotency_key, request_hash, replay_of_job_id, schedule_id, occurrence_at |
| job_attempts | id, job_id, attempt_number, created_at, worker_id, ownership_version, started_at, deadline_at, finished_at, outcome, safe failure code and detail. Unique job and attempt number |
| job_results | job_id PK and FK, committed attempt reference, result JSONB, committed_at. Receipt or generated output is the committed effect |
| schedules | id, user_id, cron, zone, state, handler type, payload JSONB, priority, timeout, max_attempts, next_fire_at, next_check_at, created_at, updated_at |
| schedule_events | id, schedule_id, kind, occurrence_at, range_end, reason, metadata JSONB, created_at. Include SKIPPED and COALESCED |
| outbox_events | id, job_id, dispatch_version, schema_version, queued_at, priority, status, created_at, claim_owner, claim_token, claim_until, publish_attempts, next_attempt_at, last_error_code, published_at. Unique job and dispatch version |
| workers | id, instance name, status, created_at, last_heartbeat_at, concurrency, active_slots, draining_at |

Use foreign keys for all depicted relationships and ensure results reference an attempt of the same job. Enforce owner consistency across schedule children and replay links. Require paired schedule and occurrence fields, unique (schedule_id, occurrence_at), and a partial unique index on non-null schedule_id for all four active states. Replays must have null schedule and occurrence. Enforce unique (user_id, idempotency_key) for supplied keys, paired key and hash, valid attempt counts, timeout bounds, nonnegative versions, valid slot counts and state-specific required fields. Only RUNNING holds current execution ownership. Retain historical worker identities.

| Query | Proposed index keys and predicates |
|---|---|
| Due work | jobs (scheduled_at, id) for SCHEDULED and (retry_at, id) for RETRY_PENDING. Enabled schedules (next_check_at, id) with next check initialized to next fire |
| Expiry | RUNNING (lease_until, id) with lease capped at deadline |
| Publication | Pending (priority, next_attempt_at, id), claimed (claim_until, id) |
| Queue | QUEUED (priority, queued_at, id) and (next_reconcile_at, id) |
| History | jobs (user_id, created_at DESC, id DESC), jobs and events by schedule_id then creation time and ID |
| Worker health | workers (status, last_heartbeat_at) |

Validate plans and selectivity on representative volumes with EXPLAIN ANALYZE in performance testing. Include index write cost.

### Atomic boundaries

Use READ COMMITTED, explicit row locks, guarded updates with affected-row checks and constraints. Roll back dependent changes together. Never hold transactions during handler execution, network operations or retry waiting. Phase 3 adds one small capacity-control table with precreated global and per-user counters. Use consistent lock ordering for shared resources (existing schedule or job first when needed, then global and user counters), avoid waiting on competing child inserts while holding counters and retry deadlock victims safely.

| Transaction | Required work within one commit |
|---|---|
| Admission | Lock applicable counters in order. Recheck limits and reserve with job creation or schedule enablement. Release a job slot only on terminal transition and an enabled-schedule slot only on pause. Retries retain slots. Rollback undoes reservations |
| Submission | Resolve key before charging quota, recheck in a fresh statement after acquiring admission locks and before rejecting for quota, compare hash, insert job and any intent. Handle unique conflicts by rolling back and reading the winner. Return 202 only after commit |
| Recurrence | Lock enabled due schedule, recheck cursor and active child, record events, reserve capacity when creating, insert occurrence and intent, advance cursor or defer together |
| Claim | Verify QUEUED and matching dispatch generation when applicable, set owner, increment fence and count, set lease and deadline, create attempt |
| Completion | Lock and verify live ownership, insert unique effect/result, close attempt, clear lease and owner, mark COMPLETED and release capacity |
| Failure | Verify ownership, close attempt, clear ownership, store retry eligibility or terminal FAILED and release terminal capacity |
| Recovery | Lock expired RUNNING rows in bounded batches, recheck time and version, invalidate fence, close abandoned or timed-out attempt and apply failure policy once |
| Cancellation | Lock accessible job, conditionally transition only from allowed states and release slot. Subsequent claims fail |
| Outbox creation | Every queue entry from Phase 6 increments dispatch version and inserts unique intent in the originating transaction |
| Reconciliation | Recheck queued generation and repair eligibility under lock, insert replacement with incremented version and reset cooldown atomically |

Monitor counter consistency against authoritative rows. Global admission serialization is a throughput risk to benchmark. Preserve business history and idempotency records with jobs. No hard-delete APIs for users, attempts or jobs. Purge only published outbox rows after seven days from publication in bounded batches. History, JSONB and unresolved events will grow. Plan disk alerts, capacity forecasts and verified archival with reference and key preservation before production-scale retention changes.

## HTTP contracts and security

Prefix all operations with `/api/v1`. JSON examples use camelCase, string representations for BIGINT IDs and ISO 8601 timestamps with offsets. Access **self** means authenticated USER or ADMIN restricted to the caller's resources. **Admin** requires ADMIN and an explicit system operation. Public registration always creates USER. Never trust client owner, role or state assignments.

```mermaid
flowchart LR
    Login[Login] --> Verify[Verify BCrypt and account status]
    Verify --> Token[Issue signed access token]
    Request[Protected request] --> JWT{Valid bearer token}
    JWT -->|No| Unauthorized[401]
    JWT -->|Yes| Account{Active account and required role}
    Account -->|No| Forbidden[403]
    Account -->|Yes| Scope{Accessible resource}
    Scope -->|No| Hidden[404]
    Scope -->|Yes| Service[Apply operation rules]
```

Use Spring Security stateless JWTs, HS256 with a securely generated secret, explicit algorithm allowlist, signature, issuer, audience, subject and expiry checks. Lifetime 60 minutes. No refresh-token rotation in MVP. Recheck account status and current privileges on protected requests so disabling blocks issued tokens immediately. Fail closed on lookup outages. Preserve accepted jobs. Bootstrap the initial administrator once through secure environment configuration, hash credentials with BCrypt and remove bootstrap secrets after provisioning.

### Operation inventory

The [implemented subset](API.md) covers 32 routes including administrator worker monitoring and scoped analytics. Success bodies below are representative. Common errors apply to every relevant row. List means a scoped page. A job summary includes ID, type, priority, state and creation time. Details add scheduling, attempt and failure metadata.

| Method and path | Access | Input | Success | Specific errors |
|---|---|---|---|---|
| POST /auth/register | Public | Email, password | 201 account | 409 email conflict |
| POST /auth/login | Public | Email, password | 200 bearer token and expiresIn 3600 | 401 invalid credentials, 403 disabled |
| GET /auth/me | Self | Bearer token | 200 ID, email, role, status | 401 expired |
| POST /jobs | Self | Job request, optional Idempotency-Key | 202 committed job, 200 matching repeat | 409 key conflict, 413, 429 |
| GET /jobs | Self | Filters and page | 200 job list | 400 filters |
| GET /jobs/{id} | Self | Job ID | 200 job detail | 404 |
| GET /jobs/{id}/attempts | Self | Job ID, page | 200 list with attempt number, times, outcome | 404 |
| GET /jobs/{id}/result | Self | Job ID | 200 result and commit time | 404 job, 409 unavailable |
| POST /jobs/{id}/cancel | Self | Job ID | 200 cancelled job | 409 state |
| POST /jobs/{id}/replay | Self | Failed job ID | 202 new job and replayOfJobId | 409 state, 429 |
| POST /schedules | Self | Cron and job template | 201 schedule and next fire | 400 cron, 429 |
| GET /schedules | Self | Filters and page | 200 schedule list | 400 filters |
| GET /schedules/{id} | Self | Schedule ID | 200 template, state and next fire | 404 |
| PATCH /schedules/{id} | Self | Changed timing or template fields | 200 updated schedule | 400 validation |
| POST /schedules/{id}/pause | Self | Schedule ID | 200 paused schedule | 409 state |
| POST /schedules/{id}/resume | Self | Schedule ID | 200 enabled schedule | 409 state, 429 |
| GET /schedules/{id}/jobs | Self | Schedule ID and page | 200 occurrence job list | 404 |
| GET /schedules/{id}/events | Self | Schedule ID and page | 200 list of kinds, ranges and reasons | 404 |
| GET /analytics/overview | Self | Date range | 200 counts by state | 400 range |
| GET /analytics/timeseries | Self | Range and bucket | 200 time buckets and counts | 400 bucket |
| GET /analytics/job-types | Self | Date range | 200 counts by handler | 400 range |
| GET /admin/users | Admin | Status and page | 200 account list | 403 |
| PATCH /admin/users/{id}/status | Admin | ACTIVE or DISABLED status | 200 updated account | 404 |
| GET /admin/jobs | Admin | Filters, owner and page | 200 system job list | 400 filters |
| GET /admin/jobs/{id} | Admin | Job ID | 200 job detail and owner | 404 |
| GET /admin/workers | Admin | Health and page | 200 heartbeat, health and slot list | 403 |
| GET /admin/dead-letter | Admin | Filters and page | 200 FAILED job list | 400 filters |
| POST /admin/jobs/{id}/replay | Admin | Failed job ID | 202 new job for original owner | 409 state, 429 |
| POST /admin/jobs/{id}/cancel | Admin | Job ID | 200 cancelled job | 409 state |
| GET /admin/analytics | Admin | Date range | 200 system totals and trends | 400 range |

Proposed job request and initial response follow.

```json
{
  "type": "DEMO_TASK",
  "payload": {"durationMs": 500},
  "priority": "NORMAL",
  "timing": {"mode": "IMMEDIATE"},
  "timeoutSeconds": 30,
  "maxAttempts": 3
}
```

```json
{"id":"42","state":"QUEUED","type":"DEMO_TASK","priority":"NORMAL","createdAt":"2026-12-24T12:00:00Z"}
```

Replace timing with `{"mode":"DELAYED","delaySeconds":60}` or `{"mode":"TIMESTAMP","at":"2026-12-25T10:00:00Z"}`. Reject mixed modes. A recurring template replaces timing with top-level fields as in `{"type":"DEMO_TASK","payload":{"durationMs":500},"cron":"0 */5 * * * *","zone":"Asia/Kolkata"}`. The response includes `{"id":"7","state":"ENABLED","nextFireAt":"2026-12-24T12:05:00Z"}`.

Canonicalization for POST /jobs validates typed fields, applies defaults, normalizes absolute instants and report amounts, and hashes deterministic JSON with sorted object keys and preserved array order using SHA-256. Include payload, timing, priority, type and execution policy. Keep relative delays relative. Exclude generated IDs and server times. Reject duplicate JSON keys. Same owner and key with identical hash returns the existing job even after termination. Different hash returns 409. Unkeyed submissions are independent.

Offset pagination defaults to `offset=0&limit=20`, maximum 100, stable `created_at DESC, id DESC`. Return `{"items":[],"offset":0,"limit":20,"total":0}`. Support status, type, priority and creation date range filters where applicable, proposed inclusive from and exclusive to. Bound analytics ranges and bucket counts.

Common responses include 400 validation, 401 invalid or missing authentication, 403 disabled or forbidden, 404 absent or inaccessible owned object, 409 state or key conflict, 413 oversized payload, 429 quota exceeded and 503 unavailable persistence. Use RFC 9457 ProblemDetail with `application/problem+json`, stable code and correlation ID.

```json
{"type":"urn:taskforge:problem:idempotency-conflict","title":"Submission key already used","status":409,"detail":"The key belongs to a different request.","instance":"/api/v1/jobs","code":"IDEMPOTENCY_CONFLICT","correlationId":"req-83"}
```

### Resource and operational protection

| Resource | Limit |
|---|---|
| Job payload and result | 64 KiB and 256 KiB respectively, compact UTF-8 JSON byte measurement for current payloads |
| Timeout | Default 30 seconds, maximum 300 seconds |
| Attempts | Default 3, maximum 10 |
| Active jobs | 1,000 per user and 20,000 system-wide |
| Enabled schedules | 20 per user, at least 60 seconds between occurrences |
| Idempotency-Key | Up to 128 characters |

Limit request bodies before expensive parsing, validate types and allowlist sort and filter fields. Parameterize SQL. Restrict CORS to approved origins, methods and headers. Limit monitoring endpoints by network and authentication. Use environment-backed Spring configuration properties, validate on startup and supply a placeholder-only `.env.example` in the implementation phase. Never commit real .env files or credentials. Inject secrets securely. Validate role combinations, scheduling, concurrency, lease and heartbeat timing, recovery, retries, quotas and Kafka settings. Reject impossible intervals or missing required secrets. Never expose stack traces, SQL errors, credentials, tokens or sensitive payloads in logs or error bodies.

## Dashboard and telemetry

The [dashboard implementation](FRONTEND.md) uses a same-origin API proxy, memory-only bearer sessions and TanStack Query for request cancellation and polling. Owner and system views have separate resources. UTC creation buckets show volume, while current state counts describe execution outcomes for the selected cohort. Retry history comes from individual attempts. Schedule management remains owner-scoped for every role.

Phase 9 uses React, TypeScript, Vite, Tailwind CSS, React Router, Axios and Recharts. Provide registration, login, account details and logout that clears client credentials. Use protected routes and role-based navigation. Owners see statistics, trends, handler-specific forms for all one-time modes, filterable history, details, results, attempt timelines, failed-job replay and schedule management. Administrators get system overview, workers, all jobs, business dead letters and account status controls. Poll visible monitoring pages every five seconds by default, configurable. Suspend hidden or unmounted views and avoid overlapping requests. WebSockets and SSE require later approval.

```mermaid
flowchart LR
    Roles[Backend roles] --> Logs[Structured correlated logs]
    Roles --> Micrometer --> Actuator
    Prometheus -->|Scrape| Actuator
    Grafana -->|Query| Prometheus
    DB[(PostgreSQL)] --> Analytics[Authorized analytics API]
    Analytics --> React
```

Propagate correlation identifiers across API, outbox and execution logs. Provision Grafana dashboards for submission throughput and latency, scheduling delay, skipped and coalesced occurrences, execution throughput, duration and outcomes, retries, abandonments, worker health and slot utilization, publication failures, consumer lag, outbox depth and oldest pending age, lease expirations, recovery time, stale-owner rejections, JVM, CPU, memory and database connections. Use bounded dimensions such as role, handler and outcome. Never label metrics with job, event or user IDs. Keep business analytics scoped to database history.

## Verification and acceptance plan

Use JUnit 5 and Mockito for state rules, canonicalization, bounded handlers, cron and jitter. Use real PostgreSQL 17 and Kafka Testcontainers for integration, transaction, restart and race tests. H2 cannot substitute. Use barriers to force interleavings and inspect committed records from independent connections. Include API security tests, Vitest and React Testing Library, Playwright browser journeys, k6 load and controlled fault injection.

| Experiment | Required evidence |
|---|---|
| Concurrent same-key requests, changed input and separate owners | One logical job per matching owner/key, 409 on conflict, isolation across users |
| Concurrent admission at each boundary including cron, resume and replay | No excess capacity, no leaked slots, matching repeats still succeed at quota |
| Competing claims, cancellation race, concurrent schedulers | One winning attempt per claim generation, legal cancellation outcome, unique occurrence and no active overlap |
| Duplicate and outdated dispatch, rebalance with earlier unresolved offset | No extra committed effect, no skipped offset, eventual safe redelivery |
| Kill worker, suspend past lease, resume after takeover, ignore timeout | Count abandoned work once, reject stale renewal, failure and completion, recover within target under healthy infrastructure |
| Kill publisher after acknowledgment, interrupt Kafka then restore | Durable pending work drains despite duplicate delivery |
| Stop PostgreSQL then restore intact storage, restart applications | No false acceptance, fail closed, reconcile uncertain commits by key and recover durable work |
| Kill scheduler and restart across missed instants | Peer continues or FIRE_ONCE recovery applies, with SKIP history |
| Strand queued work and race repair against claim | Bounded repair restores dispatch without stale execution |
| Probe foreign resources, admin routes and disabled tokens | No unauthorized reads or mutations, including lists, results and analytics |

Reconcile the accepted ID ledger with jobs, attempts, events, results and dispatch history after recovery and drain. Require zero lost durably accepted jobs, duplicate recurring occurrences, unauthorized stale-owner commits, duplicate committed effects for supported handlers and unauthorized cross-user access in tested scenarios. A recorded FAILED outcome is accounted for. Investigate missing rows and indefinitely stranded eligible work as loss candidates. Exclude permanent storage loss and arbitrary external effects.

### Benchmark protocol and targets

| Measure | Boundary and target |
|---|---|
| Submission | Client request start to complete response. Sustain at least 200 fresh accepted jobs/s with P95 at most 100 ms |
| Scheduling delay | Due instant to durable QUEUED promotion, P95 at most 1 second under normal load. Separate retries, misfires and skipped events. Immediate jobs have no scheduler sample |
| Queue wait | Each QUEUED promotion to corresponding durable RUNNING claim |
| Execution | Attempt start to durable attempt closure. Report abandonment separately |
| End to end | Durable job acceptance to terminal commit, including intentional waits and retries |
| Worker crash recovery | From controlled worker termination to first durable recovery commit clearing old ownership and recording RETRY_PENDING or FAILED, within 45 seconds under healthy infrastructure. Report subsequent redispatch and claim separately |

Use database wall-time samples around transitions and fresh-connection commit visibility probes for timing-sensitive assertions. Record probe resolution, clock alignment and sampling uncertainty. Use a single observer clock for kill and recovery visibility. Test just after heartbeat renewal and vary crash phase. Lease plus scan nominally consumes up to 35 seconds before contention and commit overhead.

Proposed normal load uses two schedulers, three four-slot workers, healthy dependencies, 32 submitting clients across 40 users, small DEMO_TASK payloads under 1 KiB, 10 ms work, no injected failures, 80% immediate and 20% delayed five seconds. Warm up for two minutes, then offer 210 jobs/s for ten minutes and drain. Run at least 10,000 distinct logical jobs distributed across owners. Track active counts and throttle before configured limits, reporting throttling or missed throughput honestly. Exclude repeats from fresh admissions and count errors separately. Run equal backlog trials with one, two and three workers using the same 10,000-job mix and sufficient owners. Compare completions/s and efficiency as multi-worker throughput divided by (worker count × single-worker throughput).

Publish hardware, storage, network, OS, pinned versions, JVM and container limits, connection pools, runtime settings, data volumes, handler mix, concurrency, warm-up, measurement duration, repetitions, P50/P95/P99, throughput, errors by status, CPU, memory, lag, query plans and scaling efficiency. Separate fault runs from baseline. All numbers above are targets or proposed inputs. See the separate [local measurements](BENCHMARKS.md) for implementation evidence.
