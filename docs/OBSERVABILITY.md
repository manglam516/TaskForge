# Phase 8 — Fault Tolerance, Analytics and Observability

The operational question is whether an accepted job still has a path to completion or an explicit terminal outcome. PostgreSQL holds that evidence. Kafka offsets describe delivery, and metrics show where to investigate. See [ADR 019](ARCHITECTURE_DECISIONS.md#adr-019--separate-business-history-from-operational-telemetry) and the [ownership protocol](WORKER_RECOVERY.md).

```mermaid
flowchart LR
    Owner -->|Bearer| API
    Admin -->|System aggregates| API
    API -->|Bounded history| DB[(PostgreSQL)]
    Publisher -->|Outbox and backlog| DB
    Publisher -->|Dispatch| K[Kafka]
    K --> Worker
    Worker -->|Fenced writes| DB
    Scheduler --> DB
    Recovery --> DB
    P[Prometheus] -->|Private scrape per replica| A[Actuator on every role]
    G[Grafana] -->|PromQL| P
```

## Analytics

Use an access token from [login](API.md). These examples assume the development port.

```sh
base=http://127.0.0.1:8080/api/v1
curl -fsS -H "Authorization: Bearer $TOKEN" "$base/analytics/overview"
curl -fsS -H "Authorization: Bearer $TOKEN" "$base/analytics/job-types"
curl -fsS -H "Authorization: Bearer $TOKEN" "$base/analytics/timeseries?from=2026-12-01T00:00:00Z&to=2026-12-02T00:00:00Z&bucket=HOUR"
curl -fsS -H "Authorization: Bearer $ADMIN_TOKEN" "$base/admin/analytics?bucket=DAY"
```

The default interval spans seven days ending now. Use instants from 1970 through 9999 with an inclusive start and exclusive end. Daily queries allow 90 days and hourly queries allow 14 days, at most 91 or 337 populated buckets including partial edges. UTC buckets start at the hour or midnight. Empty groups are omitted. Invalid windows and unsupported bucket values return 400.

For a single completed demo the three owner responses can be `[{"state":"COMPLETED","count":1}]`, `[{"type":"DEMO_TASK","count":1}]` and `[{"bucket":"2026-12-01T03:00:00.000Z","count":1}]`. All count jobs created in the window. State is current at read time. Each recurring child and replay counts independently. Automatic retries remain part of one job. The authenticated subject fixes the owner, including for admins. Only ADMIN can read the system object with overview and timeseries arrays in one repeatable-read snapshot. The query timeout is five seconds. Reduce the range if large histories exceed it.

## Start the monitoring overlay

Use a fresh isolated project and free host ports. Follow [environment setup](../README.md#run-the-development-foundation) for PostgreSQL and JWT secrets. Set a separate Grafana password, for example with the command below. Keep the same environment for subsequent commands.

```sh
export GRAFANA_ADMIN_PASSWORD="$(openssl rand -hex 24)"
(cd backend && ./mvnw --batch-mode --no-transfer-progress clean verify)
taskforge_monitor() {
  docker compose -p taskforge8lab -f compose.yaml -f compose.workers.yaml -f compose.monitoring.yaml "$@"
}
taskforge_monitor config --quiet
taskforge_monitor build api web grafana
taskforge_monitor up -d --no-build
taskforge_monitor exec -T prometheus promtool check config /etc/prometheus/prometheus.yml
taskforge_monitor exec -T prometheus promtool query instant http://localhost:9090 up
```

Use `up -d --scale worker=1 --scale recovery=1` on a small Docker VM. Allow time for JVM startup and two scrape cycles. Expect eight role targets by default or five when reduced. Visit [Grafana](http://127.0.0.1:3000) as admin with the generated password. Change GRAFANA_PORT if needed. Look under Dashboards for TaskForge · Dispatch and recovery and TaskForge · Throughput and resources.

The optional monitoring profile moves aggregate health and /actuator/prometheus to TASKFORGE_METRICS_ADDRESS (loopback by default) and TASKFORGE_METRICS_PORT (9091). The port must differ from the application port. The overlay binds the management listener to all container interfaces on the isolated network. Never publish it or Prometheus. Both rely on network isolation. Only trusted services belong on this network. The normal profile exposes aggregate health alone. Grafana binds to host loopback and requires GRAFANA_ADMIN_PASSWORD. Prometheus and Grafana use named volumes. An existing Grafana volume retains its initial credentials. Recreate dashboards from [provisioning](../monitoring/provisioning) and [JSON](../monitoring/dashboards).

## Reading signals

Prometheus discovers replica addresses using Compose DNS every ten seconds and scrapes every ten seconds. Only the monitoring profile enables the backlog sampler. Publishers wait ten seconds between samples and use a separate Kafka Admin client. Sampling counts failed history and unresolved dispatches and can cost more as history grows. Inspect PostgreSQL plans before scaling. Multiple publishers can report the same snapshot, so dashboards take the maximum across replicas. An unavailable sample is NaN. Check target health and logs before interpreting gaps. The relevant roles initialize bounded operational counters and timers at startup. HTTP request series start on first use. Each process restart resets its counters. The dashboards compute two-minute rates per series before summing them, so a reset on one replica cannot mask activity on another. Mean latency divides summed duration rates by positive count rates. Idle panels show no observations. Allow two scrapes before interpreting rates.

| Prometheus name or prefix | Interpretation |
|---|---|
| taskforge_lag | Sum across partitions of end minus the greater of log start and next committed offset, floored at zero. Without a commit count retained records |
| taskforge_queued, taskforge_retries, taskforge_failed | Current QUEUED, RETRY_PENDING and FAILED job counts. A replay preserves the failed original |
| taskforge_outbox, taskforge_oldest_seconds | Unresolved PENDING and CLAIMED rows and age since the earliest creation |
| taskforge_capacity_drift | Global active_count minus active jobs. Investigate any sustained difference |
| taskforge_workers_active, taskforge_workers_stale | Fresh ACTIVE registrations and non-stopped registrations missing three heartbeat intervals |
| taskforge_slots_busy, taskforge_slots_capacity | Reserved execution slots and configured concurrency per live worker |
| taskforge_execution_seconds | Attempt duration through settlement by handler and outcome. Count supplies throughput |
| taskforge_recovery_seconds | ABANDONED lease expiry to the recorded attempt finish. Count supplies expirations |
| taskforge_stale_writes_total | Rejected renewals and ownership or expiry guards on settlement |
| taskforge_retry_total, taskforge_repairs_total, taskforge_publish_failures_total | Committed retry decisions, dispatch repairs and failed broker send attempts |
| taskforge_schedule_delay_seconds, taskforge_cron_delay_seconds | Due time to promotion for delayed jobs and retries, and fire time to recurring decision |
| taskforge_schedule_events_total | SKIPPED, DEFERRED and COALESCED decisions by kind |
| http_server_requests_seconds | Submission request rate and mean latency including rejected requests and keyed repeats |
| jvm_memory_used_bytes, jvm_threads_live_threads, process_cpu_usage, hikaricp_connections_active | Heap, thread count, CPU fraction and active JDBC connections by process |

Execution and recovery timers use PostgreSQL timestamps at both ends. They update after commit and exclude commit latency. If the database clock moves backward, the observation counts with zero duration. Timers export count, cumulative seconds and rolling maximum seconds. The dashboards use weighted means. No percentile histogram is enabled. Metric labels use bounded roles, handlers, outcomes and decision kinds. Follow the server-generated correlationId (for example job-42) through structured acceptance, publication, repair, claim and settlement events. Errors have a separate request UUID returned in X-Correlation-ID. Keep logs private. Never log tokens, email, request bodies, results or idempotency keys. Observations can be lost between commit and logging. Reconstruct history from jobs and attempts.

## Failure drills

```mermaid
flowchart TD
    Q[Queued beyond grace] --> R{Receipt on job?}
    R -->|No| I{Pending or claimed intent?}
    I -->|Yes| W[Retry or await claim expiry]
    I -->|No| F[Lock and recheck generation]
    R -->|Yes| B{Commit or log start past offset?}
    B -->|No or unknown| D[Defer and inspect backlog]
    B -->|Yes| F
    F -->|Still stranded| N[Advance generation and enqueue atomically]
    N --> Q
```

Run drills only on disposable data. Start with a valid token and record IDs and keys for every accepted request.

1. Stop Kafka with `taskforge_monitor stop kafka`. Submit the [demo payload](API.md) with a unique Idempotency-Key. Confirm QUEUED and unresolved outbox growth. Restart PostgreSQL with `taskforge_monitor restart postgres`, then run `taskforge_monitor start kafka`. Authentication can return 503 during reconnection. Pool acquisition defaults to five seconds. Repeat the original keyed request and verify the same ID. Check for one result after recovery.
2. Stop workers to build lag. Restart with `taskforge_monitor start worker`. Readable records remain eligible even beyond grace. Compare group commits with persisted partition and offset. Only proof of loss or missing intent permits repair. Never reset offsets or delete intents to reduce lag. See [messaging](MESSAGING.md).
3. For a long demo interrupt a worker as in the [failure runbook](WORKER_RECOVERY.md#shutdown-and-failure-runbook). Confirm one closed attempt, bounded retry, eventual settlement and no stale result. Check capacity against active jobs. A stale worker heartbeat alone grants no recovery authority.
4. Set maxAttempts to 1 and failFirstAttempts to 1. Inspect GET /api/v1/admin/dead-letter with admin credentials. Check attempts before POST /api/v1/jobs/{id}/replay as owner. Each call creates new work and consumes quota. The original stays FAILED and deterministic failures can repeat. The Kafka diagnostic DLT handles invalid transport records separately.
5. Maintenance removes only PUBLISHED rows older than seven days from publication, in dispatch batch sizes with locked rows skipped. Receipts stay on jobs. Unresolved rows, history and idempotency keys can grow indefinitely. Monitor disk and fix stuck publishers. Use OutboxTest for accelerated aging and simultaneous cleanup. Avoid manual deletion on live installations.

For local verification run the Java 21 command above in a shell with default worker timings. Keep drill overrides in the Compose environment. Exporting short heartbeat and lease intervals into Maven changes the defaults exercised by recovery tests. MonitoringTest disconnects the disposable database and checks private exposure. ApiTest checks isolation and log fields. OutboxTest exercises multi-batch stalls, missing intent and retention. KafkaDispatchTest and WorkerKafkaTest cover outages, lost receipts, restarts and retry delivery. For an empty dashboard check DNS targets, the active profile and the Grafana data source before changing application settings.

After a disposable drill use `taskforge_monitor down -v` only for the isolated lab. This removes its database and broker volumes.

## Local verification evidence

The Java 21 suite includes known UTC boundaries, empty scopes, duplicate delivery, stale writes, connection loss and concurrent retention. In a separate disposable deployment on a 4 GiB Docker VM, two workers, two recovery replicas and one each of API, scheduler and publisher produced seven healthy targets. The drill used 128 MiB JVM heaps, one active CPU per JVM, a 256 MiB Kafka heap, two-second heartbeats, eight-second leases and one-second recovery polling. Treat these as test settings only.

A job completed with both monitoring services absent. Pausing the owning worker past lease expiry produced one abandonment and one stale rejection. The new attempt completed. Four pending events accumulated during a Kafka outage and survived a PostgreSQL restart. One client timed out during reconnection. Repeating all four keys returned the same IDs. Both worker counters reset on restart. The final 13 jobs comprised ten completions, two deliberate failures including a replay and one cancellation. Ten results remained with zero active reservations and zero unresolved events. Both dashboards rendered in Chrome and all 26 queries ran through Grafana. This exercise measures correctness only.

Trivy identified upstream high-severity findings in the original monitoring images. The overlay uses Prometheus v3.17.0 and Grafana 13.3.4-distroless for security fixes and disables automatic plugin preinstallation. The slim variant lacked the Prometheus data source. The local ARM64 image scans still reported five distinct high-severity advisories for Prometheus and seven for Grafana in bundled Go components. No critical findings appeared. Keep management traffic isolated, restrict access to Grafana, and rescan replacement images and the deployment architecture before wider use. Scanner matches alone do not establish reachability.

## Phase 10 review

The initial [rescan](BENCHMARKS.md#initial-security-release-gate) retains the five Prometheus and seven Grafana high-severity findings as open release gates. The images are pinned by multi-platform digest. Prometheus and Grafana share Go advisories CVE-2026-97044, 97048, 97049, 97050 and 97053. Grafana also reported CVE-2026-21728 and CVE-2026-28377. Restrict access and rescan a fixed release before wider use.

![Grafana during the isolated outage drill](grafana-runtime.png)

The [remediation review](BENCHMARKS.md#remediation-security-review) supersedes the initial image counts. The minimal Grafana build includes the Prometheus plugin. The five shared Go findings remain open.
