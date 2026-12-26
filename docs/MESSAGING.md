# Kafka dispatch and transactional outbox

TaskForge accepts jobs through a PostgreSQL transaction. A successful response means the database committed the job, its reservations and, when immediately queued, its publication intent. Kafka carries a small notification. PostgreSQL decides if the job may run and supplies the payload, handler settings and owner.

## Topology and startup

~~~mermaid
flowchart LR
    API[Submission or replay] --> DB[(PostgreSQL)]
    S[Scheduler] --> DB
    DB -->|Claim outbox row| P[Publisher]
    P -->|Job ID key| K[Six dispatch partitions]
    K --> W[Worker group]
    W -->|Lock job and commit attempt| DB
    W -->|Invalid record| D[Messaging DLT]
    W -->|Reserved slot| E[Bounded executor]
    E -->|Guarded settlement| DB
    P -->|Read offsets| K
    P -->|Recheck and repair| DB
~~~

Use the [development setup](../README.md#run-the-development-foundation). Compose runs Apache Kafka 4.3.2 with one combined KRaft controller and broker. The named volume stores logs and metadata. The host listener binds to loopback and the internal listener uses kafka:29092. The local plaintext, replication-factor-one setup cannot tolerate disk loss and is unsuitable for public access.

Spring Boot 4.2.1 manages Spring Kafka 4.2.1 and Kafka clients 4.4.0. PUBLISHER creates both topics explicitly on readiness and checks partition counts. Existing topic settings are preserved. Automatic creation is disabled. Start API, SCHEDULER, PUBLISHER, RECOVERY and WORKER with the same database, broker and group settings and distinct HTTP ports, or use ALL_IN_ONE. Only API and ALL_IN_ONE expose authenticated HTTP operations. The other roles retain health-only access. API, RECOVERY and SCHEDULER make no Kafka requests. A healthy JVM alone does not establish that publishing works.

| Topic | Partitions | Retention | Purpose |
|---|---:|---:|---|
| taskforge.jobs.dispatch | 6 | 7 days | Job dispatch by decimal ID |
| taskforge.jobs.dispatch.dlt | 6 | 30 days | Transport diagnostics by source partition and offset |

| Environment setting | Default | Bounds or meaning |
|---|---|---|
| KAFKA_PORT | 9092 | Compose host listener. Match the port in the broker list |
| TASKFORGE_DISPATCH_BROKERS | 127.0.0.1:9092 | Comma-separated host and port pairs |
| TASKFORGE_DISPATCH_GROUP | taskforge-workers | Shared group, also read by reconciliation |
| TASKFORGE_DISPATCH_POLLMILLIS | 250 | 10–60000 ms between publisher passes |
| TASKFORGE_DISPATCH_BATCHSIZE | 100 | 1–1000 rows per activity per pass |
| TASKFORGE_DISPATCH_CLAIMSECONDS | 30 | 10–3600 seconds of publication ownership |
| TASKFORGE_DISPATCH_GRACESECONDS | 60 | 1–86400 seconds before checking a queued generation |
| TASKFORGE_EXECUTION_THREADS | 4 | 1–64 slots per worker |
| TASKFORGE_EXECUTION_POLLMILLIS | 250 | 1–60000 ms Kafka poll timeout |

**Broker storage compatibility.** Phase 5 has no Kafka volume. For a fresh installation use the pinned broker image. If you tested a pre-release Phase 6 build with Kafka 4.4.0, do not mount its data directory in 4.3.2. Preserve both stores and use a separate Compose project with fresh volumes and ports for testing. An existing broker requires a compatible security update and a separate migration plan. Replacing the broker volume alone invalidates PostgreSQL delivery evidence. Follow the [V6 upgrade procedure](WORKER_RECOVERY.md#deployment-and-upgrade) before starting new workers.

For upgrades, drain and stop old JVMs first. Back up PostgreSQL. Run the new API to apply [V5](../backend/src/main/resources/db/migration/V5__dispatch.sql), then start publishers, workers and schedulers. V5 upgrades each existing QUEUED row in place and creates its intent under the migration transaction. Plan a maintenance window for the table lock and backlog write volume. SCHEDULED jobs wait until promotion. Existing RUNNING jobs need independent investigation. Do not run Phase 5 polling workers alongside the Kafka workers. Keep topic, cluster and group identity stable across restarts.

## Contract and state transitions

An example record with key `42` follows.

~~~json
{"schemaVersion":1,"eventId":"547d398b-66bd-4330-ac11-08168caa6421","jobId":"42","dispatchVersion":2,"priority":"NORMAL","queuedAt":"2026-12-24T12:00:00Z"}
~~~

The UTF-8 JSON envelope has exactly six fields and a 4096-byte read limit. The UUID identifies an intent, dispatchVersion identifies a queue generation, and ownershipVersion lives in PostgreSQL to fence execution. Priority and queue time are descriptive. All job data comes from the locked row. The event contains no credentials or payload. An incompatible envelope requires coordinated reader deployment before producers change.

V5 uses two row triggers. Before queue entry PostgreSQL assigns a generation and clears previous publication evidence. After insertion or transition the outbox receives the dispatch snapshot. A unique job and generation pair prevents a second intent. The triggers cover immediate submission, replay, delayed and timestamp promotion, and recurring child creation, including bulk SQL. Idempotent repeats return the existing job. The same mechanism writes a new intent during guarded repair. This centralizes an invariant across JPA and native SQL at the cost of PostgreSQL-specific triggers and extra writes.

~~~mermaid
sequenceDiagram
    participant P as Publisher
    participant DB as PostgreSQL
    participant K as Kafka
    P->>DB: Lock one pending intent and commit claim token
    P->>K: Send event with idempotence and acks all
    alt Acknowledged
        K-->>P: Partition and offset
        P->>DB: Lock job then intent and check token and expiry
        P->>DB: Commit PUBLISHED and current generation evidence
    else Error
        P->>DB: Guard token and commit retry time
    else Process exits
        DB-->>P: Expired claim eligible for later recovery
    end
~~~

The publisher reclaims expired claims and deletes only PUBLISHED rows older than seven days from publication. Each operation is bounded. Each publisher rotates HIGH, HIGH, NORMAL, HIGH, HIGH, NORMAL, LOW and falls back to available lanes. Each lane orders eligible records by next attempt then job ID. FOR UPDATE SKIP LOCKED allows peers to make progress. One claim at a time avoids starting expiry timers on a batch waiting behind network calls. Each acquisition uses a fresh UUID token. Database transactions end before broker I/O.

The default 30 seconds leaves room for metadata blocking (2 seconds), delivery (5 seconds), acknowledgment and database contention. Receipt and failure updates have a five-second transaction timeout. Expired owners cannot mark success or failure. A failed send records PUBLISH_FAILED and backs off for 1, 2, 4, 8, 16, 32 and then 60 seconds indefinitely. Publisher interruption can leave a CLAIMED row until expiry. The next pass returns expired rows to PENDING without changing the logical event. Producer idempotence reduces transport duplicates. A crash after broker acknowledgment can still duplicate the record.

## Consumer and offset safety

The Spring Kafka consumer factory disables auto-commit, uses earliest on a missing offset and fetches at most one record per poll. One consumer thread owns each worker's Kafka calls. It pauses assignments when all slots are occupied and continues polling. A busy handoff seeks back. The worker reserves a semaphore permit before taking the job lock. It returns the permit on a rejected claim or when execution exits, even if the timeout transaction finished earlier. The bounded queue absorbs thread handoff timing within the reserved limit.

| Decision | Durable action before committing source offset + 1 |
|---|---|
| Current eligible generation | Lock job, commit RUNNING and numbered attempt, submit to reserved executor |
| Cancelled, already claimed, terminal or older version | Confirm state or version under the job lock |
| Malformed envelope, missing ID or impossible future version | Await DLT confirmation with source topic, partition, offset and sanitized reason |
| Database error, uncertain offset commit or DLT failure | Abandon local positions and rejoin from committed progress |

For example, an invalid event at partition 3 offset 12 produces a diagnostic keyed `3:12`. Inspect the original record before its retention expires. The DLT omits arbitrary input bytes. DLT delivery can repeat. A handler failure stays in PostgreSQL's FAILED registry and is eligible for authorized manual replay.

The classic consumer group uses a 3-second Kafka heartbeat and a 15-second session timeout. The previous 45-second session could keep a failed member's partitions unavailable beyond execution recovery and retry eligibility. With five missed heartbeats the coordinator can start reassignment before the default 30-second execution lease expires. Shorter sessions can increase rebalances during JVM pauses. Verify broker session bounds before deploying. Group membership never transfers execution authority.

Synchronous commits cover only the resolved partition. No second record is processed behind an unresolved earlier offset. Revocation has no asynchronous completion buffer to flush. A failed commit can cause redelivery. A worker that has already committed an attempt continues executing through a rebalance. After a crash, [RECOVERY](WORKER_RECOVERY.md) closes expired RUNNING attempts independently of committed offsets. Due retries enter QUEUED with a new dispatch version. Exhausted jobs remain FAILED in PostgreSQL and never enter the messaging DLT.

## Evidence-based repair

Every pass examines at most the configured batch ordered by next check and ID. The candidate query skips locked rows before applying the limit and releases its locks at statement completion. This lets later jobs progress even when the oldest job stays locked. The 60-second grace exceeds the default claim window and gives ordinary publication time to settle. The publisher reads log starts and group offsets outside PostgreSQL transactions, then locks each due job with SKIP LOCKED and rechecks its generation and receipt. A concurrent claim, cancellation, publication or prior repair can make the observation obsolete.

~~~mermaid
flowchart TD
    Q[Due queued generation] --> I{Pending or claimed}
    I -->|Yes| Wait[Defer to publication recovery]
    I -->|No| R{Receipt on job}
    R -->|Missing and no intent| Repair[Advance generation and insert intent]
    R -->|Present| O{Offset below log start or group position}
    O -->|Yes| Repair
    O -->|No or unknown| Later[Advance next check]
~~~

For example, partition 2 offset 81 is still eligible if the group position is 81 and the log starts at 40. Position 82 or log start 82 proves the normal reader has passed it. Broker uncertainty and age alone never invalidate a readable message. Publication evidence survives outbox cleanup. A deferred check moves forward by one grace interval. Repairs wait 2, 4, 8 and up to 64 grace intervals before another check. The database stores the base timestamp and adds the configured grace in the eligibility comparison. A repair preserves job identity, capacity and attempt budget. Older versions become harmless.

## Operations and trade-offs

~~~sh
docker compose exec kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:29092 --describe --topic 'taskforge.jobs.dispatch.*'
docker compose exec kafka /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server kafka:29092 --describe --group taskforge-workers
~~~

~~~sql
SELECT status, count(*), min(created_at), min(next_attempt_at), min(claim_until)
FROM outbox_events GROUP BY status;

SELECT id, dispatch_version, queued_at, published_partition, published_offset,
       next_reconcile_at, repair_count
FROM jobs WHERE state='QUEUED' ORDER BY next_reconcile_at, id LIMIT 50;
~~~

- For rising PENDING age, check publisher role, host listener, topic permissions, partition counts, broker health and retry timestamps. Restore connectivity and let the publisher drain. Keep unresolved intent.
- For CLAIMED backlog, check database time and publisher liveness. Allow stale tokens to expire. Avoid manual state or offset edits.
- For an idle group, compare assignment, committed positions and worker slots. Check DLT access and database connectivity. Monitor sustained queue age independently of aggregate health.
- For a broker reset, missing volume or group replacement, investigate before resuming. The algorithm assumes continuous log identity. A recreated log with reused offsets can invalidate evidence.
- For capacity discrepancies use the [database guide](DATABASE.md). Treat RUNNING jobs with expired leases separately.

Direct dual writes can lose notifications between commits. Polling the outbox avoids an additional CDC service. One topic simplifies membership and ordering per job but weakens priority after publication. One-record polling and synchronous confirmations simplify recovery at a throughput cost. Six partitions cap active group assignments. Single-broker failover, production latency, sustained backlog, disk growth and retention under load remain unmeasured. Delivery is at least once under recoverable storage and service availability. Arbitrary external effects have no exactly-once guarantee.

## Local verification scope

The Phase 6 packaged smoke test migrated queued and scheduled V4 jobs, accepted work while the broker was offline, and restarted Kafka after publication. A one-slot worker drained its running handler on shutdown while another job remained queued. ALL_IN_ONE picked up the waiting job on restart. All nine intents reached PUBLISHED. Six jobs completed, one was cancelled before claim and two deliberately failed (a simulated failure and its manual replay). Eight attempts and zero remaining capacity reservations matched those outcomes.

The PostgreSQL regression suite verifies that a locked first candidate cannot hide a later missing intent in a one-row batch. The Kafka test blocks DLT publication, checks that the group position stays at the poison record, then restores publication and checks progress. The lost-receipt test omits the database acknowledgment after a real broker confirmation and expires the claim to simulate publisher interruption.

A separate check injected a missing intent and a receipt behind a real committed group position alongside an unread record. The publisher advanced only the first two generations. The worker completed all three and released their reservations. These injected cases exercise the repair predicates without waiting seven days for physical retention.

## Dispatch monitoring

Use the [Phase 8 dashboard and drills](OBSERVABILITY.md) to compare retained group lag, unresolved outbox age, repairs and publication failures. The sampler uses its own Admin client. A failed sample cannot advance offsets or replace reconciliation evidence.

### Deployment tuning

The synchronous Kafka producer sets linger.ms to zero while retaining all acknowledgements and producer idempotence. When every execution slot is busy, paused polls are capped at 10 ms to notice slot release. The configured poll still applies when slots are available. See [ADR 020](ARCHITECTURE_DECISIONS.md#adr-020--package-once-and-preserve-the-dispatch-boundary) and the [operator guide](DEPLOYMENT.md).
