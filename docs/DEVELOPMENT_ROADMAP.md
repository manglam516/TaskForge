# TaskForge development roadmap

**Implementation complete through Phase 10. Verified progress remains 95%.** The final review separates implemented scope from [acceptance evidence and open release gates](BENCHMARKS.md). Percentages below are cumulative targets.

## Progress and delivery rules

Every phase uses two separate primary Codex prompts.

1. **Implementation** delivers only the named scope and its documentation. Record work as pending verification and stop.
2. **Verification** runs the applicable tests and acceptance checks, reviews documentation consistency and scans changes for secrets. Review the staged diff, commit the intended files, push to the configured remote and compare the remote branch commit ID to the local commit. Inspect and record the actual CI status for that commit, including the run link when available. Record absent workflows as unavailable, never as passing. Before CI exists, explicitly document applicability. Missing required checks, a blocked push or a mismatched commit leave verification pending.

Record phase, evidence, commit, remote comparison, CI outcome and verified percentage in the verification report. Keep the [README](../README.md) and this status summary aligned at each handoff. Do not automatically enter another phase. Each successor requires verified dependencies and a new implementation prompt.

## Deferred design checks

Verify handler execution bounds and polling fairness in Phase 4, retry jitter with automatic retry processing, and DST, misfires, quota deferral and priority fairness in Phase 5. See the [ownership protocol](WORKER_RECOVERY.md) for worker health thresholds and deadline classification. Recovery tuning remains in Phase 8. Validate the proposed workload in Phase 10. These choices remain subject to the approved limits.

## Phase 1 — Requirements and Engineering Blueprint (5%)

- **Objective** — Agree on scope, correctness guarantees and measurable targets.
- **Dependencies** — Approved product and engineering requirements.
- **Scope** — Documentation only, including component boundaries, contracts, diagrams and failure semantics.
- **Deliverables** — README, [engineering blueprint](ENGINEERING_BLUEPRINT.md), [decision records](ARCHITECTURE_DECISIONS.md) and this roadmap.
- **Required tests** — Review links, Mermaid syntax, 30 operations, state transitions, quotas, recovery and percentages.
- **Acceptance** — Four consistent documents distinguish targets from evidence and flag proposals. No application or infrastructure changes.
- **Documentation updates** — Establish navigation, verified status and phase handoff.

## Phase 2 — Project Initialization and Infrastructure (10%)

- **Objective** — Provide a reproducible backend and database foundation.
- **Dependencies** — Verified Phase 1.
- **Scope** — Java 21, com.taskforge, Spring Boot, Maven Wrapper, PostgreSQL 17, Flyway, Hibernate validation, role configuration, Docker Compose and GitHub Actions. Pin compatible versions here and at subsequent introductions.
- **Deliverables** — Build, development database, Flyway metadata with zero migrations, placeholder .env.example, startup checks and initial CI.
- **Required tests** — Clean build, PostgreSQL Testcontainers startup, migration and restart, invalid configuration rejection and Compose smoke test.
- **Acceptance** — Fresh checkout builds and boots against validated schema without committed secrets. Kafka waits for Phase 6.
- **Documentation updates** — Record prerequisites, versions, commands, configuration and troubleshooting.

**Local verification** — Clean wrapper builds produced identical executable JARs with warm and empty dependency caches. All three tests passed. Recreating the Compose container preserved the Flyway history table. Startup rejected an unsupported role. The CI workflow runs the same verification goal on Java 21.

## Phase 3 — Authentication and Job Management APIs (20%)

- **Objective** — Accept durable owner-scoped work securely.
- **Dependencies** — Phase 2 build, configuration and persistence.
- **Scope** — Users, secure admin bootstrap, JWT, ownership, jobs, validation, admission, submission keys, detail and history reads, cancellation, replay and admin account and job operations.
- **Deliverables** — Identity and job migrations, versioned endpoints, ProblemDetail and paged queries.
- **Required tests** — Concurrent duplicate and conflicting keys, boundary quotas, invalid input, disabled tokens, role checks and cross-owner access. Use failed-job fixtures for replay.
- **Acceptance** — 202 follows commit, conflicting keys yield 409, capacity violations yield 429 and inaccessible owned records yield 404.
- **Documentation updates** — Publish actual contracts, authentication setup, canonicalization and error examples.

**Verification checkpoint** — The [API guide](API.md) covers the original 15 routes. The [database guide](DATABASE.md) records the lock order. PostgreSQL tests cover concurrent admission and cancellation, rollback after injected failures, account lookup outages, and replay at quota. Restart checks preserved the original job ID and a single administrator. Phase 3 used fixtures for running and failed rows.

## Phase 4 — Basic Job Execution Engine (35%)

- **Objective** — Execute immediate jobs from PostgreSQL.
- **Dependencies** — Phase 3 durable queue.
- **Scope** — Four handlers, bounded local executor, atomic claims, worker identity, attempts, version guards, deadlines, result commits and bounded drain. Scheduled work stays waiting.
- **Deliverables** — Worker mode, history and results, transactional simulated delivery and failure classification.
- **Required tests** — Claim contention, cancel versus claim, interruption, handler bounds, result rollback and unique effects.
- **Acceptance** — One claim wins, execution holds no open transaction, failures preserve attempts, late writes fail and terminal transitions release both reservations once. Failures and timeouts are terminal in this milestone. The target retry design still retains capacity through RETRY_PENDING.
- **Documentation updates** — Record handler schemas, limits and direct polling behavior.

**Verification checkpoint** — PostgreSQL 17.12 tests cover the four handlers, four-slot backpressure, 4:2:1 rotation, competing claims, cancellation, rollback, timeout fencing and shutdown. Packaged startup checks exercised API, WORKER and ALL_IN_ONE against fresh and upgraded databases. A queued V2 job survived migration and its V3 attempt and receipt survived restart. See [ADR 015](ARCHITECTURE_DECISIONS.md#adr-015--direct-execution-before-distributed-recovery) for interim limits.

## Phase 5 — Scheduling Engine (45%)

- **Objective** — Promote eligible work safely across schedulers.
- **Dependencies** — Phase 4 execution. Retry promotion depends on implementing retry eligibility and timestamp calculation first.
- **Scope** — Delays, timestamps, zoned cron, occurrence events, overlap control, fairness and schedule APIs.
- **Deliverables** — Scheduler role, schedule management, history and calibrated misfire threshold.
- **Required tests** — Two schedulers, termination, DST gaps and folds, downtime, poll jitter, overlap, quota races, pause and resume, starvation prevention.
- **Acceptance** — No early promotion or duplicate occurrences. FIRE_ONCE and SKIP are auditable. Normal jitter stays distinct from misfires.
- **Documentation updates** — Specify validated time semantics, threshold evidence and scheduler settings.

**Verification checkpoint** — [Scheduling](SCHEDULING.md) documents V4, the role split, clock and policies. PostgreSQL tests exercise competing pollers, forced database session termination, rollback, restart, last-slot races, quota deferral, template snapshots, overlap and worker handoff. Calendar tests cover gaps and repeated offsets. A packaged V3-to-V4 upgrade preserved existing work. A separate packaged run exercised two schedulers, forced termination of one process and execution by a worker. Production-load failover, jitter and the P95 delay target remain unmeasured. Automatic retry processing remains deferred.

## Phase 6 — Kafka and Transactional Outbox (60%)

- **Objective** — Decouple dispatch from durable acceptance.
- **Dependencies** — Phase 5 queue transitions.
- **Scope** — KRaft, provisioned topics, outbox insertion, publisher claims, priority rotation, versioned consumers, safe offsets, messaging dead letters and initial reconciliation.
- **Deliverables** — Publisher role, Kafka worker path, persistent broker storage and transition plan for existing queued work.
- **Required tests** — Kafka and PostgreSQL Testcontainers, duplicate and obsolete events, crash after broker acknowledgment, outage, rebalance, offset gaps, poison records and missing intent.
- **Acceptance** — Every new queue transition commits intent atomically. Recovery drains pending events and unresolved offsets remain replayable.
- **Documentation updates** — Record event version, topic settings, cutover and publisher recovery procedures.

**Verification checkpoint** — [Messaging](MESSAGING.md) documents the V5 cutover, publication claims, offset discipline and evidence-based repair. Local coverage includes publisher contention, interruption, broker outage, redelivery, rebalancing and DLT behavior. Java 21 clean verification passed all 70 tests with PostgreSQL and Kafka Testcontainers. Packaged checks exercised migration, broker restart, bounded drain and capacity reconciliation. [Hosted CI for e65c2a0](https://github.com/manglam516/TaskForge/actions/runs/51805654729) passed. No distributed lease or execution retry processing was enabled at this checkpoint.

## Phase 7 — Distributed Worker Coordination (75%)

- **Objective** — Recover ownership safely after worker loss.
- **Dependencies** — Phase 6 durable dispatch and Phase 4 claim guards.
- **Scope** — Worker registry, execution and worker heartbeats, fencing, recovery scans, bounded intake, graceful drain and distributed role configuration.
- **Deliverables** — Recovery role, worker monitoring API and multi-instance Compose topology.
- **Required tests** — Three workers, saturated slots, lease expiry, stale renewal and finalization, timeout, termination after offset commit and shutdown drain.
- **Acceptance** — Late workers cannot commit. Abandonment consumes an attempt once. Demonstrate durable recovery within the 45-second target under healthy infrastructure.
- **Documentation updates** — Publish ownership protocol, timing boundaries and shutdown runbook.

**Verification checkpoint** — Java 21 clean verification passed 83 tests with PostgreSQL and Kafka Testcontainers. Three packaged workers and two scanners recorded durable recovery within 32.434 and 29.985 seconds after termination and 28.938 seconds after suspension. The [measurements](WORKER_RECOVERY.md#independent-recovery-measurements) separate recovery from retry eligibility, publication and replacement claims. A 34-second database outage also recovered. Remote main matched 5cfb687 and [hosted CI](https://github.com/manglam516/TaskForge/actions/runs/51810707692) passed.

## Phase 8 — Fault Tolerance, Analytics and Observability (85%)

- **Objective** — Demonstrate and diagnose recovery across components.
- **Dependencies** — Phase 7 distributed roles.
- **Scope** — Harden reconciliation, retry and business dead-letter operations, outbox retention, scoped analytics, structured logs, metrics and dashboards.
- **Deliverables** — Analytics APIs, Actuator, Micrometer, Prometheus, provisioned Grafana and incident procedures.
- **Required tests** — PostgreSQL and broker outage recovery, restarts, stranded dispatch, replay, retention safety, analytics isolation, redaction and bounded metric labels.
- **Acceptance** — Accepted work remains accounted for after recovery. Dashboards expose lag, backlog, slot pressure and stale writes. Unresolved events survive cleanup.
- **Documentation updates** — Add metric definitions, failure drills and retention limitations.

**Verification checkpoint** — Java 21 clean verification passed 92 tests with zero failures, errors or skips after correcting a CI race in the schedule edit test and measuring attempt durations with the database clock. The [distributed drill](OBSERVABILITY.md#local-verification-evidence) accounted for all 13 jobs, verified seven healthy scrape targets and exercised 26 dashboard queries. See the guide for remaining upstream image findings. Local and remote main matched at `72ef7cc8997edf96f8f94830eb0a2141f97a23fb` and [GitHub Actions passed](https://github.com/manglam516/TaskForge/actions/runs/51914736130). Verified cumulative completion is 85%.

## Phase 9 — Frontend Dashboard (95%)

**Verification checkpoint** — Phase 9 passed independent verification at 95% cumulative completion. The [dashboard guide](FRONTEND.md#verification-evidence) records the browser, security and test results for `743139c`. [GitHub Actions passed](https://github.com/manglam516/TaskForge/actions/runs/51921100850).

- **Objective** — Expose user and administrator workflows through the browser.
- **Dependencies** — Phase 8 APIs and analytics.
- **Scope** — React and TypeScript dashboard, protected navigation, authentication, account views, submission, trends, filtering, timelines, schedules, results, replay and administrator controls.
- **Deliverables** — Vite build, styled pages, Axios client, Recharts views, visibility-aware polling and Nginx integration.
- **Required tests** — Vitest, React Testing Library and Playwright for permissions, forms, errors, polling, logout and end-to-end workflows.
- **Acceptance** — Owners and admins complete authorized workflows. Hidden pages suspend polling and direct route access respects authorization.
- **Documentation updates** — Add frontend setup, screenshots, walkthroughs and polling controls.

## Phase 10 — Final Verification, Benchmarks and Deployment Readiness (100%)

- **Objective** — Establish reproducible Docker Compose deployment and evidence for reliability and performance.
- **Dependencies** — Verified Phases 1–9.
- **Scope** — Validate one backend image, both configurations, distributed topology, persistent storage, network isolation, HTTPS guidance and CI.
- **Deliverables** — Release-ready Compose package, reproducible benchmark inputs, measured reports and operations guide. Public cloud hosting is optional.
- **Required tests** — Clean deployment, full regression and fault matrix, security review, EXPLAIN ANALYZE, k6 sustained load, at least 10,000 logical jobs and one-, two- and three-worker comparison.
- **Acceptance** — Meet the blueprint's zero-violation criteria and measured targets for submissions, latency, scheduling and recovery within quotas. Record misses and leave verification pending until resolved.
- **Documentation updates** — Publish measured results with environment, methodology, scaling efficiency, limitations, deployment and recovery instructions.

**Final review.** Both [deployment topologies](DEPLOYMENT.md) started locally. Backend, frontend and browser suites passed. Scheduling and the measured worker kill met their timing limits. The sustained rerun missed throughput (195.37/s against 200/s) and API P95 (224.26 ms against 100 ms). High and critical image findings block release. The [remaining fault scenarios](BENCHMARKS.md#remaining-acceptance-work) and [hosted checks](https://github.com/manglam516/TaskForge/actions) remain release gates. Full acceptance has not been awarded.
