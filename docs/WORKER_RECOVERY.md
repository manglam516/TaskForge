# Worker reliability and recovery

PostgreSQL owns execution authority. A worker may compute a result after a network partition, a process pause or an interruption. Only a transaction that still owns the current attempt can commit that result. Kafka can redeliver and handlers can run more than once. The supported handlers keep their durable effects in the database.

## Deployment and upgrade

Use Java 21, Docker Compose and the local environment file from the [development setup](../README.md#run-the-development-foundation). After preparing the file, choose the overlay below instead of running a separate host JVM. Use one project per environment and unique host ports. Review [broker compatibility](MESSAGING.md#topology-and-startup) before reusing any volume.

~~~sh
(cd backend && ./mvnw --batch-mode --no-transfer-progress clean verify)
docker compose -f compose.yaml -f compose.workers.yaml config --quiet
docker compose -f compose.yaml -f compose.workers.yaml build api web
docker compose -f compose.yaml -f compose.workers.yaml up -d --no-build
docker compose -f compose.yaml -f compose.workers.yaml ps
~~~

The [overlay](../compose.workers.yaml) uses a shared non-root Java 21 application image for all roles. It starts one API, scheduler and publisher, three four-slot workers and two recovery scanners alongside PostgreSQL and Kafka. The API and Nginx publish loopback ports. See [private deployment](DEPLOYMENT.md). Allow time for the JVMs to become ready. Check aggregate health and the authenticated [worker list](API.md#worker-monitoring). The base Compose file still supports running ALL_IN_ONE on the host.

~~~mermaid
flowchart LR
    API --> DB[(PostgreSQL)]
    DB -->|Intent| Publisher --> Kafka
    Kafka -->|One shared group| Workers[Three workers]
    Workers -->|Claim, renew, settle| DB
    Recovery[Two scanners] -->|Close expired attempts| DB
    Scheduler -->|Promote due retries| DB
~~~

Before applying [V6](../backend/src/main/resources/db/migration/V6__worker_ownership.sql), back up the database and drain and stop earlier binaries. Do not mix versions across this migration. Historical worker UUIDs become STOPPED registry entries with unknown concurrency. V6 copies a matching open attempt's worker and deadline to its RUNNING job and expires the legacy lease at cutover or the deadline, whichever comes first. A RUNNING row without matching history fails the ownership constraint. Investigate inconsistent records before retrying the migration. Start the new API first for a controlled migration, then the remaining roles. Preserve both database and Kafka volumes.

## Identity and health

Each worker JVM generates a fresh UUID and registers before subscribing. Names are labels and may repeat. Worker and execution heartbeats run on two dedicated scheduler threads outside the bounded handler pool. They share the database connection pool, so database saturation or an outage can delay both. Each execution renewal covers a locally active task. No transaction remains open through handler execution.

| Setting | Default | Validation |
|---|---:|---|
| TASKFORGE_WORKER_NAME | taskforge | 1–128 ASCII letters, digits, dots, hyphens or underscores |
| TASKFORGE_WORKER_HEARTBEATSECONDS | 10 | 1–300 seconds, both heartbeat loops |
| TASKFORGE_WORKER_LEASESECONDS | 30 | 2–900 seconds, at least two heartbeat intervals |
| TASKFORGE_WORKER_RECOVERYSECONDS | 5 | 1–300 seconds between completed scans |
| TASKFORGE_WORKER_BATCHSIZE | 100 | 1–1000 closures per scan |
| TASKFORGE_EXECUTION_THREADS | 4 | 1–64 slots per worker |
| TASKFORGE_EXECUTION_DRAINSECONDS | 30 | 0–300 seconds |

Use matching timing settings for all roles. The API computes STALE at three heartbeat intervals since the last report, including a worker that vanished while draining. STOPPED remains historical. Active slots are a sample of reserved local capacity. They can include a timed-out handler that is still unwinding. Worker health helps operators diagnose problems. It never transfers ownership. A job lease can expire independently of registry freshness.

## Claim, renew and settle

Three identifiers serve different purposes. The worker UUID identifies the process. The dispatch version selects the current queue generation. The ownership version fences execution writes. A version may skip values because closure invalidates the current token and the next claim advances it again.

~~~mermaid
sequenceDiagram
    participant K as Kafka
    participant W as Worker
    participant P as PostgreSQL
    participant R as Recovery
    K->>W: Job ID and dispatch version
    W->>P: Reserve local slot, lock and verify job
    P-->>W: Commit RUNNING, attempt, token, deadline and lease
    W->>K: Commit resolved offset after handoff
    loop While executing
        W->>P: Renew current matching live lease
    end
    alt Valid completion
        W->>P: Guard result and terminal transition
    else Lost worker
        R->>P: Lock expired job and open attempt
        R->>P: Invalidate token, close attempt and decide retry
        W->>P: Late write rejected
    end
~~~

1. Reserve a permit before a targeted claim. A saturated worker pauses assignments while continuing consumer polls. A busy record is sought back. Lock the job and require QUEUED, available budget and the same dispatch generation. A single database timestamp starts the attempt and fixes its deadline. The initial lease ends at the earlier of the deadline and start plus the lease duration.
2. After commit, hand off to the bounded executor. [Offset rules](MESSAGING.md#consumer-and-offset-safety) still apply. A rebalance does not revoke a committed database claim. Duplicate deliveries see current state under lock.
3. A renewal locks the job, checks worker, attempt and token, then samples PostgreSQL wall time again. Extend to the lesser of the deadline and database time plus the lease. Equality with expiry is already too late. On rejected or uncertain renewal request interruption and discard the task's output. Never revive an expired lease.
4. For settlement lock the job and matching open attempt. For terminal outcomes also lock global then owner capacity. Stage any result and quota changes. A final database time guard rolls back provisional changes if ownership expired during a wait. A normal finish requires a live lease and deadline. Timeout or recovery may only close an expired attempt. Clear all owner fields and advance the token in the same commit.
5. The local timer requests cooperative cancellation at the fixed deadline. If renewal capped the lease at the deadline, expiry is TIMED_OUT. An earlier lease boundary means ABANDONED even when the scanner arrives after both boundaries. The timer and scanner serialize on the same job and attempt. The executor releases the local slot only after actual exit. Java cannot force arbitrary handler code to terminate safely.

For example, a job claimed at 12:00:00 with a 90-second timeout initially expires at 12:00:30. A renewal at 12:00:10 extends it to 12:00:40. Without further renewals a result submitted at 12:00:41 fails even if no scanner has run. A 20-second job instead has a 20-second lease cap from the start.

## Distributed recovery and retry

RECOVERY and ALL_IN_ONE scan expired RUNNING jobs ordered by lease and ID. Each scanner locks one job and its current attempt with FOR UPDATE SKIP LOCKED per short transaction. A pass stops at the batch bound or when no unlocked candidate remains. Recovery rechecks the token and expiry under lock. A rolled-back decision leaves the same attempt available to another pass. Each claim already consumed one attempt. Recovery never increments the count again.

~~~mermaid
flowchart TD
    Run[RUNNING] --> Outcome{Outcome}
    Outcome -->|Successful| Done[COMPLETED]
    Outcome -->|Invalid work or permanent handler failure| Failed[FAILED]
    Outcome -->|Transient failure, interruption, timeout, abandonment| Budget{Attempts remaining}
    Budget -->|No| Failed
    Budget -->|Yes| Retry[RETRY_PENDING with stored retry_at]
    Retry -->|Owner cancellation| Cancel[CANCELLED]
    Retry -->|Database time reaches retry_at| Queue[QUEUED with new dispatch intent]
    Queue -->|New claim| Run
    Failed -->|Manual replay| New[Separate immediate job]
~~~

The default budget is three **total** attempts, configurable from 1 to 10 per job. Attempt one waits five seconds after a retryable failure. For failed attempt n above one, compute `ceiling = min(300, 5 * 2^(n-1))` seconds and draw a uniform whole-millisecond delay from half that ceiling through the ceiling, inclusively. Store the sampled delay added to the database closure time once. A retryable failure closes the attempt as FAILED, TIMED_OUT or ABANDONED. Exhaustion and permanent errors terminate the job. DEMO_TASK simulates transient failures with failFirstAttempts. Invalid payloads, excess results and unclassified handler failures are permanent.

For a three-attempt job, failure at 12:00:00 makes the first retry eligible at 12:00:05. If attempt two fails at 12:00:08, a 7.250-second draw makes attempt three eligible at 12:00:15.250. Another failure ends the job. With larger budgets, the ceiling reaches 300 seconds after attempt seven. Eligibility is the earliest promotion time. Polling, partition assignment and slot pressure add latency.

The scheduler promotes eligible retries in a separate bounded statement. V5 creates the next outbox generation atomically. Both admission counters remain reserved until cancellation or terminal closure. A recurring child waiting to retry continues to block overlap. Manual replay is independent. Kafka DLT records describe transport errors. Handler failures and exhausted attempts remain in PostgreSQL.

## Shutdown and failure runbook

- On SIGTERM stop intake, signal DRAINING and retain heartbeats during the drain. Permit valid in-flight outcomes to settle. After the configured window request interruption and stop renewing unfinished tasks. Mark STOPPED when possible. If reporting fails, health eventually becomes STALE. Expiry closes any remaining claim.
- Keep the container grace period longer than the application drain plus shutdown overhead. The overlay uses 60 seconds. Increase it when configuring a longer drain. Stop workers before stopping the supporting roles when draining a deployment.
- On a database outage restore intact storage and connectivity first. A failed or ambiguous settlement must be resolved from durable state. A committed result survives, and an unresolved RUNNING attempt becomes recoverable after expiry. Avoid manual counter adjustments, offset resets or clearing ownership fields.
- For delayed work distinguish QUEUED delivery problems, RETRY_PENDING eligibility and expired RUNNING attempts. Inspect the [messaging diagnostics](MESSAGING.md#operations-and-trade-offs), scanner availability, scheduler and worker health, then [reconcile capacity](DATABASE.md).
- Stop the example project with `docker compose -f compose.yaml -f compose.workers.yaml down`. Omit volume deletion for persistent deployments.

~~~sql
SELECT id, worker_id, ownership_version, attempt_count, lease_until, deadline_at
FROM jobs WHERE state='RUNNING' AND lease_until <= statement_timestamp()
ORDER BY lease_until, id LIMIT 50;

SELECT id, attempt_count, max_attempts, retry_at, failure_code
FROM jobs WHERE state='RETRY_PENDING' ORDER BY retry_at, id LIMIT 50;
~~~

## Evidence and trade-offs

Before tuning the consumer session, a local packaged run used three worker JVMs, two recovery scanners, PostgreSQL 17.12 and Kafka 4.3.2. The observer verified the committed group position past the record, then killed or paused the owning container during a 55-second task. The default 10-second heartbeat, 30-second lease and 5-second scan delay were unchanged.

| Fault | Lease remaining just before fault | Durable recovery bracket | Next RUNNING observed |
|---|---:|---:|---:|
| SIGKILL just after renewal | 29.91 s | 31.419–31.983 s | 45.366 s |
| Process pause, resumed after takeover | 25.77 s | 27.775–28.151 s | 43.585 s |

Both observations met the 45-second target for a committed transition clearing ownership and recording RETRY_PENDING. The observer used one monotonic clock, bracketed the Docker command, and opened fresh PostgreSQL sessions with a 150 ms pause between probes. The lower bound uses the previous probe's start relative to command return. The upper bound uses visibility relative to command start. Probe and command overhead are included in that uncertainty. Subsequent claims include retry delay and Kafka group reassignment. Each job recorded one abandoned attempt, a different worker on the second attempt and one committed result.

A separate 34-second database stop with persistent storage recovered an abandoned task. A simulated two-failure job completed on attempt three. These four jobs left four results and zero active reservations. These are controlled local observations. No sustained-load percentile, permanent disk loss, broker failover or arbitrary external exactly-once effect is established.

A database fence costs heartbeat writes and scanner queries but works across assignment changes and process pauses. Registry-only takeover could invalidate a live lease. Holding a database lock for a handler would occupy connections and delay cancellation. Short leases shorten crash detection but tolerate less jitter. Long pauses, blocked connections, scanner backlog or unavailable infrastructure can exceed the nominal 35-second lease-plus-scan interval.

A separate upgrade drill seeded a V5 RUNNING job with one open attempt and both reservations. Two packaged RECOVERY instances applied V6 and closed the attempt once as ABANDONED. The historical worker was STOPPED, ownership cleared, and RETRY_PENDING retained both reservations.

### Independent recovery measurements

The [original acceptance threshold](ENGINEERING_BLUEPRINT.md) measures termination through the first durable transaction that clears ownership and records RETRY_PENDING or FAILED. The limit is 45 seconds under healthy infrastructure. The two kills below met it. The pause exercises a related failure mode. Redispatch, replacement execution and completion have separate timestamps.

On 2026-12-25 three packaged worker processes and two scanners ran against an isolated broker and database. Each 18-second DEMO_TASK had a 90-second deadline. The observer checked the committed Kafka offset past each original record before issuing the fault. It restarted or resumed the affected worker after the second claim. Each row produced exactly one ABANDONED attempt, one COMPLETED attempt under a different UUID and one result.

| Fault | UTC baseline | Injection by | Lease expiry | Recovery commit | Eligible | Queued | Publish receipt | Claim | Completion commit |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
| kill 1 | 15:53:12.194992 | 0.244 | 28.361 | 32.434 | 37.428 | 37.789 | 37.884 | 38.003 | 56.073 |
| pause 2 | 15:54:10.883199 | 0.112 | 28.112 | 28.938 | 33.937 | 34.083 | 34.192 | 34.286 | 52.348 |
| kill 3 | 15:55:05.037663 | 0.203 | 28.556 | 29.985 | 34.984 | 35.463 | 35.556 | 35.574 | 53.619 |

Times after the UTC baseline are seconds from the PostgreSQL sample immediately before the Docker command. Injection occurred between zero and the first post-command sample. This conservatively includes command overhead. The isolated database enabled track_commit_timestamp. The attempt closure and final job row versions supplied commit times. Retry eligibility uses closure statement time, which can precede commit by milliseconds. Queued and claim times come from the job. The publication timestamp records broker acknowledgment at the publisher's database write. Claim marks durable execution ownership, with a subsequent local handler handoff.

The old 45-second Kafka session could delay reassignment after the five-second retry backoff. The [15-second consumer session](MESSAGING.md) lets group recovery overlap the execution lease. This change leaves execution heartbeats, lease checks and the retry policy intact. These few runs measure specific failures under light load and establish no percentile guarantee.

A further 34-second database stop exceeded the lease. After restart the same process reclaimed the job under a new fence and completed attempt two. Across all four final drills the database contained four results, four abandoned attempts and zero active reservations at both quota levels.

## Monitoring overlay

The [operations guide](OBSERVABILITY.md) covers private scraping, stale ownership counters, worker heartbeats and slot pressure. Compare recovery timer samples with the durable attempt timeline. The timer starts at lease expiry, while the independent crash measurement starts at termination.
