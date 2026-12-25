# PostgreSQL schema — Phase 5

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
    jobs ||--o{ job_attempts : records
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
        bigint replay_of_job_id FK
        bigint schedule_id FK
        timestamptz occurrence_at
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

History indexes follow owner or system creation order with ID as the tie-breaker. Partial indexes narrow scans to failed jobs, due schedules, queued work and retry eligibility. Worker leases and outbox storage belong to later migrations.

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
    Insert --> Commit[Commit before 202]
    Cancel[Cancel by scoped ID] --> Row[Lock job and recheck state]
    Row -->|Ineligible| Refuse[409 unchanged]
    Row -->|Eligible| Release[Lock global then owner counter]
    Release --> Finish[Commit cancellation and both decrements]
```

Canonicalization applies defaults before hashing the typed submission with SHA-256. It sorts object keys recursively, preserves array order, normalizes equivalent decimal amounts without floating-point rounding, treats zero simulated failures as the default, and normalizes offset timestamps to instants. Relative delays remain seconds. The key, generated IDs, owner and database clock are excluded. Retain key and fingerprint with the job.

Under READ COMMITTED, a separate lookup after acquiring the locks observes committed concurrent submissions. Even requests using different keys serialize at the global limit. This trades throughput for a simple invariant. Job insertion, capacity changes and any supplied key share one commit. Database errors roll all three back. There is no broker or dispatch intent in this phase.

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

1. An available worker thread locks one eligible QUEUED row with FOR UPDATE SKIP LOCKED, ordered by queued_at and id within priority. A conditional update increments attempt_count and ownership_version and timestamps RUNNING. The same transaction inserts the numbered job_attempts row with process UUID, version, start and fixed database deadline. Uniqueness covers job and attempt number, with a partial unique index for one open attempt. No quota changes occur.
2. After commit the handler computes in memory without a connection. An exception produces a fixed failure classification. Raw exception text and submitted content stay out of failure summaries.
3. Settlement locks the job and its matching attempt, checks RUNNING, owner, current attempt, worker and version, then locks global and owner counters in that order. On success it stages job_results. Its primary key permits one effect per job and the composite foreign key ties the producing attempt to that job. Both counter decrements are tentative. The final statement samples clock_timestamp() once to close the attempt and job and advance the ownership version. A normal outcome requires time strictly before the deadline. A timeout requires time at or after it. A missed guard rolls back all tentative changes. An expired completion then tries timeout in a fresh transaction.

Cancellation and claim contend on the same row. A cancellation winner leaves no attempt. A claim winner retains both reservations and prevents cancellation. A stale finisher cannot release capacity again. The diagnostic above includes stranded RUNNING jobs, so also inspect unfinished attempts after an outage. No scanner repairs them in Phase 5.

## Scheduling transactions

[V4](../backend/src/main/resources/db/migration/V4__scheduling.sql) adds schedules, schedule_events and nullable job links. Existing jobs retain their state and capacity. A composite owner foreign key binds each generated job to its schedule. The occurrence pair is all-or-nothing and forbidden on replay. Unique (schedule_id, occurrence_at) survives cancellation and completion. A partial unique index allows only one active child across all four nonterminal states.

Enabled schedules are indexed by next_check_at and ID. The check may move later than next_fire_at under quota pressure. Schedule lists use owner history order and jobs and events use schedule history order. Event ranges cannot end before their occurrence.

One-time promotion uses the existing due index and no counter updates. Recurrence locks one schedule before the global and owner counters. Child insertion, capacity, events and cursor commit together. Enabled slots use a fresh count after locking the owner counter on creation or resume. Pause and edits serialize on the schedule. See [transaction diagrams](SCHEDULING.md).
