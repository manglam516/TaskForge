# Phase 10 validation record

Verified progress remains **95%**. The [blueprint](ENGINEERING_BLUEPRINT.md#benchmark-protocol-and-targets) defines the acceptance boundaries. These local runs are engineering evidence, not a production capacity guarantee.

## Reproduce

Use an isolated machine or project. The fault script stops services, pauses and kills a worker and inserts duplicate dispatch. Keep production credentials and data out of this lab. Use the [deployment exports](DEPLOYMENT.md#start-from-a-clean-checkout) and default taskforge database and user. The example uses the same nonstandard host ports as the drill.

```sh
export FAULT_PROJECT=tf10isolated WEB_PORT=28088 SERVER_PORT=28080
export POSTGRES_PORT=25432 KAFKA_PORT=29092 GRAFANA_PORT=23000
lab() {
  docker compose --env-file /dev/null -p "$FAULT_PROJECT" -f compose.yaml \
    -f compose.workers.yaml -f compose.monitoring.yaml "$@"
}
lab build api web grafana
lab up --no-build --wait --scale recovery=1 --scale worker=1
python3 benchmarks/faults.py
lab stop prometheus grafana
lab up -d --no-build --no-deps --scale recovery=1 --scale scheduler=1 scheduler recovery
python3 benchmarks/scale.py
```

Use Node 24+ and Python 3. The [load generator](../benchmarks/load.mjs) uses native fetch and monotonic time. No extra package or load container is needed. Registration and login precede timing. Each trial creates fresh users. Never publish the generated CSVs. Each records key, response status, accepted ID and elapsed milliseconds. Run at the repository root. Use a separate project for each experiment.

- For short all-in-one runs substitute compose.single.yaml for both role overlays. Use `WARM=1050 COUNT=10000 node benchmarks/load.mjs`. For one-owner burst use `OWNERS=1 BURST=1 WARM=0 COUNT=1200 node benchmarks/load.mjs`.
- For the normal profile start two schedulers, three four-slot workers and one recovery scanner with healthy dependencies. Start `python3 benchmarks/visibility.py > visibility.jsonl` in another terminal before `node benchmarks/load.mjs`. Stop the observer after drain. Repeat on fresh storage. Set BENCH_POSTGRES to the disposable PostgreSQL container ID to sample active counts and outbox every two seconds on stderr. The sampler withholds starts at 18,000 global or 900 per owner under the default quotas, and on probe errors. The default driver offers 210/s for 120 seconds of warm-up followed by 600 seconds, 32 clients across 40 owners, 80% immediate and 20% delayed five seconds, 10 ms DEMO_TASK. Requests scheduled more than 100 ms behind are counted as missed. Burst mode has no pacing. Report every rejection and missed start. Monitor global and per-owner active counts and stop a normal run approaching quota. Keep forced saturation separate.
- Time each POST from client start through body receipt. Count only 202 as fresh. The summary uses nearest-rank accepted latency. Inspect non-202 status groups separately. SQL uses interpolated percentiles. The fresh rate denominator includes late finishes. Execution throughput uses completions divided by the elapsed first start to last finish. This excludes provisioning and includes idle gaps within that span.
- Run `lab cp benchmarks/report.sql postgres:/tmp/report.sql` then `lab exec -T postgres psql -U taskforge -f /tmp/report.sql < RUN-measure.csv` with the generated filename after drain. Require every accepted key and ID, matching attempts and results, zero residual reservations and zero outstanding outbox records. Review transport failures by key. Use `lab stats --no-stream` and [operational queries](OBSERVABILITY.md#reading-signals) throughout.
- The SQL queue timestamp is a precommit proxy. For durable delay use the observer's first visible sample minus scheduled_at on the same database clock. Fresh connections target 100 ms spacing plus any Docker and query overruns. Cross-check all delayed IDs with the ledger. With incomplete coverage, report only conservative upper bounds with every missing sample placed at infinity. Never substitute the observed subset percentile. Exclude immediate jobs, retries and cron misfires. Inspect schedule_events separately.
- Scaling preloads 10,000 jobs with workers stopped and waits for promotion and publication before starting consumers. Efficiency is throughput divided by worker count times the single-worker rate. The [fault run](../benchmarks/faults.py) uses a monotonic clock before the Docker command through a fresh SQL observation of cleared ownership and ABANDONED history. Polling sleeps 250 ms between invocations. These are conservative upper bounds including command overhead.
- Finish with `lab down`. Only append `-v` for a confirmed disposable project. Remove generated ledgers after reconciling. Never prune shared Docker storage.

### Full local trial with remediation settings

After shutting down the previous project, choose a fresh FAULT_PROJECT value prefixed with tf10isolated and build its images. The small-VM overlay reduces each JVM to a 128 MiB heap and one active processor. Monitoring containers stay off for this trial. Keep the same environment in both shells.

```sh
normal_stack() {
  docker compose --env-file /dev/null -p "$FAULT_PROJECT" -f compose.yaml \
    -f compose.workers.yaml -f compose.private.yaml -f benchmarks/compact.yaml -f benchmarks/profile.yaml "$@"
}
normal_stack build api web kafka postgres
normal_stack up --no-build --wait --wait-timeout 300 --scale scheduler=2 --scale worker=3 --scale recovery=1
export BENCH_POSTGRES="$(normal_stack ps -q postgres)"
docker exec "$BENCH_POSTGRES" psql -U taskforge -c 'CREATE EXTENSION IF NOT EXISTS pg_stat_statements' -c 'SELECT pg_stat_statements_reset()'
python3 benchmarks/visibility.py > visibility.jsonl
```

In the second shell export the same BENCH_POSTGRES value, then run `node benchmarks/load.mjs 2>capacity.log`. Use normal_stack in place of lab for SQL checks and cleanup. Wait for zero active reservations and pending events before stopping the visibility observer. Reconcile both CSVs. Run `python3 benchmarks/delays.py RUN-measure.csv visibility.jsonl` with the actual filename.

## Local evidence

Apple M2 arm64, macOS 26.0, Docker Desktop Linux VM with 3.82 GiB usable memory, local named volumes, bridge networking and loopback Nginx. Node 26.8.1, Compose 5.5.1, Temurin 21 Serial GC, 192 MiB heap, two active processors per JVM, five Hikari connections per JVM. PostgreSQL 17.12, single Kafka 4.3.2 with 256 MiB heap. CPU and memory samples are point observations.

| All-in-one trial | Fresh / offered | Starts missed | Fresh/s | P50 / P95 / P99 ms | HTTP outcomes |
|---|---:|---:|---:|---:|---|
| Original waits | 9,162 / 10,000 | 838 | 191.47 | 17.0 / 275.8 / 645.9 | All sent returned 202 |
| Tuned waits | 10,000 / 10,000 | 0 | 209.99 | 4.2 / 26.2 / 116.5 | All sent returned 202 |
| Tuned burst | 1,043 / 1,200 | 0 | 373.34 | 68.3 / 143.8 / 187.1 | 157 returned 429 (13.08%) |

Both paced trials used five seconds of warm-up and 47.62 seconds of offered traffic. Original waits missed both 200/s and 100 ms P95. Tuned waits cleared both in this short sample. Browser traffic, scanning, warm state and a restart during baseline drain confound direct attribution. Do not infer a controlled speedup. [ADR 020](ARCHITECTURE_DECISIONS.md#adr-020--package-once-and-preserve-the-dispatch-boundary) explains the changes.

After submission the original sample had 8,850 queued and the system had 7,400 outstanding events. The tuned snapshot had 177 queued, 189 scheduled and 142 outstanding events. All three ledgers drained with zero missing accepted IDs, result or attempt inconsistencies, capacity mismatches or outstanding events. Tuned execution averaged 189.41/s. The original drain crossed versions. Its 75.87/s cannot serve as an unchanged execution baseline. Delayed timestamp P95 was 692.0 ms before and 485.8 ms after tuning. The tuned run had 2,000 delayed jobs. Its idle due lookup used jobs_due with one shared buffer hit, zero heap fetches and 0.026 ms execution. This plan does not measure lock contention. A tuned Docker sample showed API 96.2% CPU and 371 MiB, Kafka 33.3% and 386 MiB, PostgreSQL 39.8% and 93 MiB.

## Contention diagnostics

[Machine-readable profiles](../benchmarks/remediation.json) include a 10 s warm-up and 20 s measurement per diagnostic at 210/s with 32 clients, 40 owners and the sustained job mix. Each ran separately without dashboards. Sampling included warm-up. SQL times include concurrent waits.

| Profile | Fresh/s | Accepted P50 / P95 / P99 ms | Mean capacity waiters |
|---|---:|---:|---:|
| single0 · all-in-one baseline | 210.00 | 4 / 25 / 110 | 0.48 |
| dist0 · distributed baseline | 129.76 | 136 / 712 / 1,065 | 7.41 |
| dist1 · shorter transactions and refreshed PostgreSQL image | 179.36 | 78 / 364 / 557 | 5.20 |
| dist2 · plus lab JVM settings | 188.08 | 27 / 319 / 591 | 6.56 |

The baseline global row lock averaged 42.50 ms distributed versus 1.22 ms all-in-one. Distributed lock calls accumulated 222.8 s against 2.37 s inserting jobs. All five API connections were occupied with up to 27 pending and acquisition reaching 1.41 s. Enlarging the pool would send more waiters to the same row. The optimized path retains ordered locking, combines admission writes and shortens release and receipt transactions. In dist1 the admission lock averaged 20.46 ms and release still averaged 40.39 ms. These sequential trials cannot isolate the image change.

With a 96 MiB initial heap, 128 MiB ceiling, one active processor and C1 compilation, API GC pauses including startup fell from 6.26 to 3.51 s. Warm-up latency worsened and lock waits persisted. Keep these flags lab-only. For the sustained rerun the publisher poll interval fell from 250 to 50 ms to reduce fixed gaps between batches of 100. Producer acknowledgements, idempotence, consumer commits and quotas stayed unchanged. No isolated gain is attributed to polling. The observer reused Docker transport with fresh PostgreSQL connections. The driver sampled event loop delay at 10 ms resolution. Missed starts never count as submissions.

## Sustained distributed remediation

One Apple M2 rerun used the same 4 GiB VM, 120 s warm-up and 600 s measurement at 210/s. The historical baseline remains in [results.json](../benchmarks/results.json). The diagnostic trials above do not qualify for acceptance.

| Ten-minute window | Historical | Remediated | Goal |
|---|---:|---:|---:|
| Committed HTTP 202/s | 95.29 | 195.365 | ≥200 |
| Accepted P50 / P95 / P99 ms | 101 / 967 / 2,617 | 8.89 / 224.26 / 545.95 | P95 ≤100 |
| Completions/s over execution span | 81.01 | 193.78 | Separate metric |
| Scheduling P95 visibility upper bound ms | 894.25 | 565.23 | ≤1,000 |
| Peak sampled active / unresolved events including warm-up | 18,180 / 18,120 | 1,323 / 1,116 | Observe |

Warm-up admitted 23,929 and missed 1,271 starts. Measurement admitted 117,219 of 126,000 offered. All attempted requests succeeded with no rejection or guard withholding. The 8,781 late starts cost 6.97% of offered load. With 32 clients, long requests can occupy every slot. Driver event-loop P95 was 11.12 ms. Node reported a negative sub-millisecond timer delay rounded to 1 ms. After capture the driver switched to one clock read for the sleep calculation. The rate, deadline and accounting are unchanged.

All measured keys completed. The observer saw all 23,423 delayed jobs and confirmed 23,402 within one second. The remaining 21 lack that proof. Across both windows 141,148 jobs matched 141,148 completed attempts, results and published events with zero attempt mismatches, missing final publications, outstanding events or reservations. Sampled queued jobs peaked at 899, including a separately sampled maximum of 39 already published. Kafka offset lag was not measured.

During load, capacity queries accounted for 3.47 of 3.61 mean sampled lock waiters. The oldest API transaction reached 2.34 s. Admission and release averaged 7.40 and 7.74 ms with maxima over 2.36 s. Pool pending reached 27. Across capture, the API recorded 10.91 s of GC pauses, 340 ms maximum, and zero throttled CPU periods. The VM had at least 621 MiB available at sample times. PostgreSQL and Kafka peaked at 199% and 215% CPU respectively in Docker samples where 100% represents one core. CPU pressure reached 28.13% over ten seconds. These samples show contention without establishing a hardware ceiling. The combined changes improved submission rate by 105% and reduced P95 by 77%. Both targets still require further work and independent verification.

## Historical sustained distributed trial

[Recorded summaries](../benchmarks/results.json) retain the baseline, tuned, burst, scaling and full driver results. The full run used the compact configuration above. It missed the 200/s submission and 100 ms P95 latency targets. No threshold or quota was relaxed.

| Window | Offered | Missed starts | Withheld | Fresh | 503 | Transport errors | Fresh/s | Accepted P50 / P95 / P99 ms |
|---|---:|---:|---:|---:|---:|---:|---:|---|
| Warm-up, 121.20 s including tail | 25,200 | 22,269 | 0 | 2,839 | 90 | 2 | 23.42 | 605 / 4,075 / 7,780 |
| Measurement, 600.30 s including tail | 126,000 | 64,317 | 4,363 | 57,200 | 120 | 0 | 95.29 | 101 / 967 / 2,617 |

The measurement error fraction was 0.209% of 57,320 attempted requests. The guard withheld starts near the active limit and on missing samples. One capacity query failed across the two windows. Peak samples reached 18,180 active jobs, 468 for one owner and 18,120 outstanding outbox records. A snapshot at roughly 390 seconds showed 6,484 outstanding, the oldest 57.5 seconds old, and three published jobs waiting for execution. Published queue depth is a database signal. No exact Kafka group offset lag series was captured.

After drain the measured ledger reconciled 57,200 completed jobs, 57,200 results, 33 timed-out attempts, no committed 503 keys and 81.01 completions/s across the execution span. Warm-up added 2,839 acknowledged jobs and two committed transport-error keys. Across both windows 60,041 jobs produced 60,041 distinct results, 55 timed-out attempts and 60,096 published events. No job had a mismatched attempt count or missing final publication. Reservations and unresolved outbox records returned to zero. The logs do not establish a cause for every slow request.

A fresh PostgreSQL observer saw 11,394 of 11,417 delayed measurement jobs. Of the entire population, 10,965 were already visible by one second. Counting all 23 misses as infinitely late gives conservative P50/P95/P99 upper bounds of 367.3 / 894.3 / 2,260.7 ms. This supports the one-second P95 threshold for this achieved load only. The shortfall in throughput precludes sign-off at the intended normal load.

During contention 14 sessions waited on the global capacity lock. At one point the VM showed 48% CPU pressure over ten seconds and roughly 0.5 GiB of swap in use. Across periodic samples the API reached 319 MiB, Kafka 613 MiB and PostgreSQL 249 MiB. These observations include the cost of local observation and cannot isolate a single cause. The system serializes admission and terminal release through the global row to guarantee exact quotas. Profile lock hold time, WAL latency, Kafka publication and observer overhead on a larger isolated host before changing that protocol.

## Equal-backlog scaling

| Workers | Completed / admitted | Completions/s | Efficiency |
|---:|---:|---:|---:|
| 1 | 10,000 / 10,000 | 99.88 | 100% |
| 2 | 10,000 / 10,000 | 178.26 | 89.24% |
| 3 | 10,000 / 10,000 | 285.32 | 95.22% |

These are single sequential trials on the same distributed volumes with the monitoring profile enabled, scrapers stopped and one scheduler and recovery scanner. Workers were cold on each start. The first run included consumer coordinator disruption and rejoin near the tail, with image scanning on the host. That lowers the denominator and can overstate relative efficiency. All three reports showed zero missing accepted IDs, result or attempt mismatches, capacity mismatches and outstanding outbox records. The separate publication stage can limit sustained throughput even when workers can drain a preloaded topic quickly.

## Faults and reconciliation

A paused worker reached visible abandonment within 34.18 s. A killed worker reached it within 33.74 s, below 45 s. Both used one attempt, 35 seconds of work and a 100-second timeout with default 30-second lease and five-second recovery interval. Resumption left no stale result. These trials did not measure a second claim. PostgreSQL downtime returned 503. After restoration the keyed request completed once. Duplicate dispatch left a single attempt. Kafka downtime accumulated ten manual submissions and a recurring child. Publication drained after restoration. Two workers executed work with two recovery processes and two schedulers online. A 70-second child crossed the next minute and recorded SKIPPED for OVERLAP. With Grafana and Prometheus stopped, a two-attempt failure and its replay exhausted independently.

The drill owner had 16 jobs, 18 attempts, 12 completed results and four terminal failures with no results. The default-scale restart retained prior jobs. Five reduced-topology scrape targets were healthy before fault injection. Browser journeys failed when benchmark registrations displaced the target user from the first page and the queue exceeded UI timeouts. The isolated rerun passed all three. A final clean private build also passed all three. The API restart retained nine browser-created jobs and zero active reservations. Keep load and browser regression separate.

## Initial security release gate

Java 21 Maven clean verification passed 92 tests. npm ci, TypeScript, ESLint, 21 frontend tests, the production build and three Chromium journeys passed. npm audit returned zero vulnerabilities. A separate offline source secret scan returned no findings. Trivy 0.76.2 source scanning with the populated Maven cache found no high or critical matches in the POM or npm lockfile. The online Maven scan hit HTTP 429. The Java image index download did not finish, so local application and Kafka image checks used Syft 1.38.0 CycloneDX inventories and Trivy SBOM analysis. These inventories identified 110 Maven components in each JVM image. Coverage depends on available package metadata.

| ARM64 runtime | Local high and critical findings |
|---|---|
| Nginx | 13 high OS matches before targeted Alpine updates, zero afterward |
| Backend | 19 high OS matches before updates, zero OS or Java matches in the rebuilt inventory |
| Kafka | 27 high and one critical OS match before updates, zero OS or Java matches in the private overlay rebuild |
| PostgreSQL 17.12 | Direct scan flagged critical CVE-2026-6653 and CVE-2025-68121 plus high findings |
| Prometheus v3.17.0 | Five distinct high Go advisories, no critical |
| Grafana 13.3.4-distroless | Seven distinct high advisories, no critical |

The original Kafka image remains in development Compose. Use the private overlay for the patched broker. Do not substitute a different database distribution on an existing volume. At the initial review the scanned monitoring tags had no newer stable patch in their release lines at review. Keep monitoring private and optional. Track patched upstream builds, test restored data and dashboards, then repeat direct scans on each target architecture. CI fails on high or critical image matches. A scanner match does not demonstrate exploitability. No remote workflow was triggered. The [deployment workflow](../.github/workflows/release.yml) checks frontend quality, both stack configurations, browser journeys, source and runtime security alongside the [backend workflow](../.github/workflows/backend.yml).

## Final independent review

Recalculation from the saved summaries gives 117,219 / 600 = 195.365 committed submissions/s, a shortfall of 4.635/s. API P95 exceeded the limit by 124.26 ms. All 126,000 slots are accounted for by 117,219 successes and 8,781 missed starts. Warm-up adds 23,929 jobs. The worker kill observation of 33.733502292 s rounds upward to a 33.74 s bound. The saved summaries and driver establish how percentiles were reported. Raw request ledgers and probe streams were temporary, so the individual samples could not be independently re-ranked. No sustained workload was repeated.

Java 21 clean verification passed 95 tests without skips. A fresh npm install, audit, type check, lint, 21 tests, production build and three Chromium journeys passed. Private all-in-one startup returned 401 for anonymous job access and 404 for management metrics through Nginx. All nine browser-created jobs remained after switching to healthy distributed services. The image inventory below still blocks release.

## Remaining acceptance work

Repeat baseline and tuned runs independently under identical conditions. Investigate scheduling visibility gaps and contention before claiming the normal-load targets. Repeat lease loss immediately after renewal with retry and measure redispatch and claim separately. The pause and kill runs used one recovery scanner. The second scanner joined after database restoration. This session did not kill a publisher precisely between acknowledgement and outbox settlement, kill a scheduler across misfires, or force a rebalance at a specified unresolved offset in live Compose. Refer to the [full acceptance matrix](ENGINEERING_BLUEPRINT.md#verification-and-acceptance-plan). Independent review is complete with exceptions. No public deployment occurred.

## Remediation security review

Trivy 0.76.2 scanned local ARM64 image archives with high and critical severities and no vulnerability exclusions. The [CVE inventory](image-findings.csv) records installed packages and scanner fix versions. Counts below deduplicate by CVE within each image. Package fixes do not imply a compatible vendor image is available.

| Runtime | Before | After | Action |
|---|---:|---:|---|
| PostgreSQL 17.12 | 56 high, 2 critical | 26 high, 1 critical | Refreshed 17.12-trixie reduced the distinct count to 57. Removing the root-only helper reduced it to 27. |
| Grafana 13.3.4 | 7 high | 5 high | Slim server with only the matching Prometheus plugin |
| Prometheus v3.17.0 | 5 high | 5 high | Same official digest at review |

The refreshed Debian image still included gosu 1.20 built with Go 1.24.6. Removing it eliminates its embedded library matches including [CVE-2025-68121](https://pkg.go.dev/vuln/GO-2026-4337). This is an exposure reduction, not evidence that the helper used TLS session resumption. The original database, refreshed official image and non-root derivative each retained 3,459 completed jobs and results on the same isolated volume. [Debian tracks CVE-2026-6653](https://security-tracker.debian.org/tracker/CVE-2026-6653) in the trixie libxml2 package. No trixie fix was listed. Restrict SQL access, avoid untrusted XML processing and rescan Debian updates. Do not transplant another distribution's libraries onto this database.

Grafana's removed Tempo plugin contained the [CVE-2026-21728](https://grafana.com/security/security-advisories/cve-2026-21728/) and [CVE-2026-28377](https://grafana.com/security/security-advisories/cve-2026-28377/) matches. The deployment has no Tempo service or S3 trace credentials. Both monitoring images retain high Go findings CVE-2026-97044, CVE-2026-97048, CVE-2026-97049, CVE-2026-97050 and CVE-2026-97053. Require binaries incorporating [Go 1.27.5 fixes](https://go.dev/doc/devel/release#go1.27.5) and x/net 0.64.0 or later, then rescan. No newer stable patch in either monitored release line was found. Keep Grafana authenticated and loopback-only, restrict query access and trusted scrape targets, and leave the CI image gate enabled.

## Remediation regression checks

Java 21 Maven clean verification passed 95 tests with zero failures, errors or skips, including last-slot admission, receipt expiry and stale dispatch coverage. Restarting the private stack on retained test volumes preserved 141,148 completed jobs. A repeated key with a forced retry produced two published events and one result. Promtool accepted the configuration. Grafana loaded the dashboard, passed the data source health check and queried five healthy application roles.

The independent Trivy 0.76.2 archive scans completed with the Java index. No high or critical findings were reported for the local backend, Kafka or web images. PostgreSQL, Grafana and Prometheus matched the recorded CVE sets exactly. Maven Central rate-limited online POM resolution. Scanning with the populated Maven repository and a freshly downloaded vulnerability database found no reported dependency vulnerabilities in the POM or npm lockfile. Gitleaks found no secrets in the project snapshot. These results are specific to the scanned artifacts and database.
