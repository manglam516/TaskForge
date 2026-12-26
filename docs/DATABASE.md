# PostgreSQL schema — Phase 7

[API guide](API.md) · [Target schema](ENGINEERING_BLUEPRINT.md#logical-data-model) · [Architecture decisions](ARCHITECTURE_DECISIONS.md)

Flyway owns the schema. [V1](../backend/src/main/resources/db/migration/V1__accounts_and_admission.sql) creates users and active-job counters. [V2](../backend/src/main/resources/db/migration/V2__jobs.sql) creates jobs. [V3](../backend/src/main/resources/db/migration/V3__execution.sql) adds attempts and results without rewriting existing jobs. Hibernate validates the mapped entities. Never enable automatic schema updates or edit applied migrations.

```mermaid
erDiagram
    users ||--o{ jobs : owns
    users ||--o{ schedules : owns
    schedules o|--o{ jobs : generates
    schedules ||--o{ schedule_events : records
    users o|--o| job_capacity : reserves
    jobs o|--o{ jobs : replay_source
    jobs ||--o{ outbox_events : dispatches
    jobs ||--o{ job_attempts : records
    workers o|--o{ jobs : holds
    workers ||--o{ job_attempts : executes
    workers {
        uuid id PK
        varchar status
        timestamptz last_heartbeat_at
    }
    jobs ||--o| job_results : commits
    job_attempts ||--o| job_results : produces
    users {
        bigint id PK
        varchar email UK
        varchar password_hash
        varchar role
        varchar status
    }
    jobs {
        bigint id PK
        bigint user_id FK
        varchar type
        varchar state
        varchar priority
        jsonb payload
        timestamptz scheduled_at
        timestamptz queued_at
        varchar idempotency_key
        varchar request_hash
        bigint dispatch_version
        integer published_partition
        bigint published_offset
        timestamptz published_at
        timestamptz next_reconcile_at
        uuid worker_id FK
        bigint ownership_version
        timestamptz lease_until
        timestamptz deadline_at
        timestamptz retry_at
        integer repair_count
        bigint replay_of_job_id FK
        bigint schedule_id FK
        timestamptz occurrence_at
    }
    outbox_events {
        uuid id PK
        bigint job_id FK
        bigint dispatch_version
        integer schema_version
        varchar priority
        varchar status
        uuid claim_token
        timestamptz claim_until
        timestamptz next_attempt_at
        timestamptz published_at
    }
    schedules {
        bigint id PK
        bigint user_id FK
        varchar state
        varchar cron
        varchar zone
        timestamptz next_fire_at
        timestamptz next_check_at
    }
    schedule_events {
        bigint id PK
        bigint schedule_id FK
        varchar kind
        timestamptz occurrence_at
        timestamptz range_end
    }
    job_capacity {
        bigint user_id FK
        integer active_count
    }
```

The diagram highlights keys and operational fields. Identity BIGINT keys identify users, jobs, schedules and events. Absolute times use TIMESTAMPTZ. JSONB stores validated handler data. The application measures compact JSON before storage because PostgreSQL's binary representation and rendered whitespace differ from input bytes.

- **users** stores unique lowercase emails, BCrypt hashes, constrained roles and account states, creation and update times. A registration transaction also creates its zero-count capacity row.
- **jobs** constrains types, priorities, lifecycle values, attempt counts, timeouts, nonnegative versions, paired keys and hashes, required timing fields and terminal finish times. Unique owner/key pairs permit multiple unkeyed jobs. A composite self-reference enforces same-owner replay. The service checks FAILED eligibility.
- **job_capacity** uses unique user IDs with NULLS NOT DISTINCT so only one global row can exist. Every active job occupies one owner slot and one global slot. Negative counts are forbidden. Missing counters fail the transaction. Configurable limits default to 1,000 per owner and 20,000 overall.

History indexes follow owner or system creation order with ID as the tie-breaker. Partial indexes narrow scans to failed jobs, due schedules, queued work and retry eligibility.

[V6](../backend/src/main/resources/db/migration/V6__worker_ownership.sql) archives historical worker identities and expires existing open attempts for recovery. The worker, lease and deadline are required together only for RUNNING jobs. A partial index on lease_until and ID supports bounded expiry scans. Stop older binaries before upgrading. See [deployment](WORKER_RECOVERY.md#deployment-and-upgrade).

## Acceptance and cancellation

```mermaid
flowchart TD
    Replay[Replay by scoped ID] --> Source{Lock source and check FAILED}
    Source -->|No| Refuse
    Source -->|Yes| ReplayLocks[Lock global then original owner counter]
    ReplayLocks --> Room
    Input[Validate and normalize] --> Lock[Lock global then owner counter]
    Lock --> Key{Existing owner and key}
    Key -->|Same hash| Repeat[200 existing job]
    Key -->|Different hash| Conflict[409 conflict]
    Key -->|Absent| Room{Both counters below limits}
    Room -->|No| Full[429 without reservation]
    Room -->|Yes| Insert[Increment counters and insert job]
    Insert --> Intent[Insert intent if QUEUED]
    Intent --> Commit[Commit before 202]
    Cancel[Cancel by scoped ID] --> Row[Lock job and recheck state]
    Row -->|Ineligible| Refuse[409 unchanged]
    Row -->|Eligible| Release[Lock global then owner counter]
    Release --> Finish[Commit cancellation and both decrements]
```

Canonicalization applies defaults before hashing the typed submission with SHA-256. It sorts object keys recursively, preserves array order, normalizes equivalent decimal amounts without floating-point rounding, treats zero simulated failures as the default, and normalizes offset timestamps to instants. Relative delays remain seconds. The key, generated IDs, owner and database clock are excluded. Retain key and fingerprint with the job.

The first statement locks both counters in global-first order. Under READ COMMITTED, a fresh statement checks the owner/key, updates both counters only on fresh admission and inserts only after two successful reservations. RETURNING supplies creation and eligibility timestamps. Even requests using different keys serialize at the global limit. This trades throughput for a simple invariant. Job insertion, capacity changes and any supplied key share one commit. Database errors roll all three back. V5 writes intent for queued jobs within the same transaction. Kafka I/O occurs separately.

Cancellation locks the accessible job before the counters, checks the state again in the update and decrements only after a successful transition. A second cancellation cannot release another slot. Replay locks the source before the global and owner counters so its foreign key check never needs to acquire a new source lock after those counters. The new job consumes its own capacity. A keyed repeat uses a nonlocking read under the counter locks, avoiding a cycle with cancellation. A repeat concurrent with cancellation can observe either committed state for the same ID. Disabling an account never releases slots. The following read-only diagnostic should return no rows.

```sql
WITH active AS (
    SELECT user_id FROM jobs WHERE state IN ('SCHEDULED','QUEUED','RUNNING','RETRY_PENDING')
)
SELECT c.user_id, c.active_count, count(a.user_id) AS expected
FROM job_capacity c
LEFT JOIN active a ON c.user_id IS NULL OR a.user_id = c.user_id
GROUP BY c.user_id, c.active_count
HAVING c.active_count <> count(a.user_id);
```

## Execution transactions

1. After reserving a slot, the consumer locks the referenced job with FOR UPDATE and verifies state and dispatch version. A lock timeout leaves the record unresolved. A conditional update increments attempt_count and ownership_version and timestamps RUNNING. The same transaction inserts the numbered job_attempts row with process UUID, version, start and fixed database deadline. Uniqueness covers job and attempt number, with a partial unique index for one open attempt. No quota changes occur. Claim also sets the UUID and lease capped at the deadline. Renewal locks the job and checks fresh database time and the current fence.
2. After commit the handler computes in memory without a connection. An exception produces a fixed failure classification. Raw exception text and submitted content stay out of failure summaries.
3. Settlement locks the job and matching open attempt. Success stages a unique result linked to its attempt before terminal release. A dependent update decrements global then owner counters. The final guarded statement uses fresh database time, closes the attempt, advances ownership_version and clears ownership. Normal writes require a matching worker and fence before both expiry boundaries. A failed guard rolls back provisional effects and accounting.
4. Concurrent scanners skip locked jobs and attempts. Each transaction closes one expired attempt as ABANDONED or, when the lease reaches the deadline, TIMED_OUT. Retryable closures with remaining budget store retry_at and retain capacity. Scheduler promotion creates a fresh outbox generation through V5.

Cancellation and claim contend on the same row. A cancellation winner leaves no attempt. A claim winner retains both reservations and prevents cancellation. A stale finisher cannot release capacity again. Dispatch reconciliation covers QUEUED jobs. RECOVERY handles expired RUNNING attempts.

## Scheduling transactions

[V4](../backend/src/main/resources/db/migration/V4__scheduling.sql) adds schedules, schedule_events and nullable job links. Existing jobs retain their state and capacity. A composite owner foreign key binds each generated job to its schedule. The occurrence pair is all-or-nothing and forbidden on replay. Unique (schedule_id, occurrence_at) survives cancellation and completion. A partial unique index allows only one active child across all four nonterminal states.

Enabled schedules are indexed by next_check_at and ID. The check may move later than next_fire_at under quota pressure. Schedule lists use owner history order and jobs and events use schedule history order. Event ranges cannot end before their occurrence.

One-time promotion uses the existing due index and no counter updates. Recurrence locks one schedule before the global and owner counters. Child insertion, capacity, events and cursor commit together. Enabled slots use a fresh count after locking the owner counter on creation or resume. Pause and edits serialize on the schedule. See [transaction diagrams](SCHEDULING.md).

## Dispatch transactions

[V5](../backend/src/main/resources/db/migration/V5__dispatch.sql) installs the prepare_queue and enqueue_job triggers and backfills existing QUEUED jobs in the migration transaction. See [cutover instructions](MESSAGING.md#topology-and-startup). A job's dispatch_version advances on queue entry or proven repair. Ownership_version advances on claim. Neither publication nor repair changes active capacity.

The outbox stores an immutable dispatch snapshot in typed columns. Its UUID identifies a logical intent across retries. The foreign key retains the job relationship. A unique job_id and dispatch_version pair prevents duplicate intent for a generation. Only CLAIMED rows have an owner, token and expiry. Only PUBLISHED rows have a publication timestamp. Partial indexes support priority scans, expired claims and seven-day cleanup.

1. Claim one eligible PENDING row with FOR UPDATE SKIP LOCKED, write a new token and deadline, then commit. Send to Kafka outside the transaction.
2. On broker confirmation lock the job, then the intent. Validate the unexpired token, mark PUBLISHED and write the current generation's partition, offset and receipt time together. A worker may have already claimed the job. On send failure lock only the intent and guard the reschedule with the same token and time checks.
3. Scan queued jobs by next_reconcile_at and ID with a grace interval. An autocommit FOR UPDATE SKIP LOCKED query excludes busy jobs from the batch. Collect offsets outside transactions. Lock and recheck each candidate separately. The repair update advances dispatch_version, clears old evidence and creates a replacement intent through the same triggers. A missing outbox row alone cannot invalidate a published job.

No Kafka call holds a database transaction. The [diagnostic queries](MESSAGING.md#operations-and-trade-offs) distinguish an outage, unresolved intent and abandoned execution.

## Phase 8 operational reads

No migration is required. Owner windows use jobs_user_history and global windows can use jobs_history. The publisher samples global reservations against active jobs in one statement. Investigate persistent differences per owner before intervention. The [retention procedure](OBSERVABILITY.md#failure-drills) preserves current publication evidence on jobs independently of outbox cleanup.
