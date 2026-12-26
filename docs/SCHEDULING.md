# Scheduling and dispatch

PostgreSQL stores every deadline and supplies every scheduling timestamp. ALL_IN_ONE starts all roles. API serves management requests, SCHEDULER promotes and generates work, PUBLISHER rotates priorities 4:2:1 and WORKER consumes dispatches. RECOVERY closes expired attempts. These four background roles expose only health. All roles share the same database and require the configured application secrets.

## Poll and transaction boundaries

The scheduler starts on application readiness and waits 500 ms after each pass. One pass promotes up to 100 one-time rows in one statement, promotes up to 100 due retries in another and handles up to 100 recurring decisions in separate READ COMMITTED transactions. See [settings and bounds](../README.md#configuration-and-troubleshooting). Fixed delay prevents overlapping polls in a single instance. Processing time adds to the delay. The batch limits bound work per source and leave the worker pool independent.

~~~mermaid
flowchart LR
    Submit -->|reserve once| S[SCHEDULED]
    S -->|due, retain slot| Q[QUEUED]
    Cron[Enabled schedule] -->|due, no active child, reserve| Q
    Q -->|Same transaction| O[Outbox]
    O --> P[Publisher]
    P --> K[Kafka]
    K --> W[Worker]
    W -->|terminal, release| History
    W -->|retryable, retain slot| R[RETRY_PENDING]
    R -->|retry_at reached| Q
    S -->|cancel, release| History
    Q -->|cancel, release| History
~~~

A delay is relative to the insert statement. A timestamp with offset denotes an absolute instant. Both enter SCHEDULED even for a past deadline. A single ordered CTE locks eligible rows by deadline and ID using FOR UPDATE SKIP LOCKED and updates state and queued_at together. Eligibility uses <= statement_timestamp(). Cancellation uses the same job lock and can still win after promotion until claim. Only terminal transitions release capacity.

~~~mermaid
sequenceDiagram
    participant S as Scheduler
    participant P as PostgreSQL
    S->>P: Begin and lock earliest due enabled schedule, skip locked
    S->>P: Read active children in a fresh statement
    alt Active child
        S->>P: Insert SKIPPED and advance
    else No active child
        S->>P: Lock system then owner capacity
        alt Capacity full
            S->>P: Insert DEFERRED and move next check only
        else Capacity available
            S->>P: Increment both counters and insert QUEUED snapshot
            S->>P: Record COALESCED if late and advance
        end
    end
    S->>P: Commit
~~~

The schedule lock orders generation against edits and competing pollers. The active-child read sees committed work after acquiring the lock. A child finishing just after that read still counts for this decision. Each advance writes next_fire_at and next_check_at together. Every queue entry creates an [outbox event](MESSAGING.md) in the same database transaction. Failure to insert it also rolls back promotion or the entire recurring decision. Broker outages delay execution while scheduling continues. A waiting QUEUED child still prevents overlap. The child stores the earliest due instant as occurrence_at. [Database constraints](DATABASE.md) protect both occurrence identity and active-child uniqueness. A failed transaction rolls back all of these writes. If the process exits before commit a peer can reclaim the row when PostgreSQL releases its locks. After commit the cursor and queued job survive independently of the process.

## Calendar and lateness

Use six Spring fields with a single numeric second from 0 through 59. This conservative subset excludes even equivalent lists, steps and macros. With modern IANA offsets and changes in whole minutes, every match has the same second modulo 60 in UTC. Strict advancement therefore spaces logical instants by at least 60 seconds. Execution start times can be closer together after downtime. UTC is the default. Use the same JDK time-zone data on all instances.

Spring computes the next local match within a constant-offset segment. If the match reaches or crosses an offset transition, search again starting inclusively at the new local boundary. This skips gaps and visits both sides of folds in instant order, including half-hour changes. Search is capped at 800 transitions. Invalid or unreachable expressions return 400 at creation.

- In America/New_York, 02:30 on March 8, 2026 does not exist. A daily schedule continues March 9 at 06:30 UTC.
- On November 1, 2026, 01:30 occurs at 05:30 and 06:30 UTC. Both are eligible. A persisted cursor distinguishes them after restart. SKIP still applies.

The default misfire threshold is 5,000 ms, ten nominal poll intervals and five times the blueprint's one-second P95 target. This leaves room for ordinary jitter while detecting downtime well within the shortest period. It is an engineering margin. Production latency calibration remains open. The threshold is strictly exceeded, so exactly five seconds is normal. Keep polling and processing time below the threshold for normal operation.

| Every minute, earliest due 12:00 UTC | Decision |
|---|---|
| Observed at 12:00:01 | Generate normally and advance from the cursor to 12:01 |
| Observed at 12:03:12 | FIRE_ONCE creates one 12:00 child, records COALESCED through 12:03:12 and jumps to 12:04 |
| Same outage with an active child | SKIP records only SKIPPED for that window and advances to 12:04 |
| No capacity | Record DEFERRED for 12:00 and check again in five seconds. Reassess overlap and lateness on each check |

Event ranges are inclusive decision windows. The end can fall between cron matches. Catch-up cost is independent of the number of missed ticks. Repeated quota deferrals can grow history. RUNNING and RETRY_PENDING children block overlap across [lease recovery and retries](WORKER_RECOVERY.md). A retry keeps its original occurrence identity.

## Changes and operational trade-offs

Creation and resume lock the owner's capacity row before counting enabled schedules. Pause frees a slot on commit. Paused cursors are informational. Resume and changed timing compute a strictly future occurrence from database time. A template-only patch preserves a due or deferred cursor. Payload replacement is atomic and existing children retain their original settings. Replay is independent.

Polling trades database traffic for restart safety and simple coordination. Skip-locked scans allow peers to pass busy rows without guaranteeing global order. The shared system counter serializes admissions. No database locks span handler execution. Check overdue next_check_at values, event reasons and the [capacity reconciliation query](DATABASE.md) when diagnosing delays.

## Verification scope

The PostgreSQL suite checks row locking, termination of a lock holder, transaction rollback and application restart. Boundary tests distinguish one microsecond below, exactly at and one microsecond above the five-second threshold. A packaged smoke test used two scheduler JVMs, a separate API and a worker. One scheduler was killed after commit and the peer continued processing. These functional checks do not measure sustained throughput, production jitter, failover latency or the P95 delay target.

## Operational signals

The [runtime dashboard](OBSERVABILITY.md) separates one-shot and retry promotion delay from cron delay. Check skipped, deferred and coalesced decisions against schedule_events. A single coalesced range can represent multiple missed fires.
