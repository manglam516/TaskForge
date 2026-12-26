# Architecture decisions

These records document approved design choices. Implementation status lives in the [roadmap](DEVELOPMENT_ROADMAP.md). The [blueprint](ENGINEERING_BLUEPRINT.md) specifies operating parameters and contracts. Each group separates the reason for a choice from the obligations it creates.

## Group 1 — Product and backend boundaries

### ADR 001 — Bounded task catalog

**Context.** A portfolio scheduler needs realistic failures and verifiable results without trusting submitted programs.

**Decision and rationale.** Offer reports, CSV summaries, simulated notifications and demo work. Store effects with the result so ownership checks and effects share a transaction.

**Alternatives.** Script runners require isolation. Live webhooks introduce ambiguous external outcomes.

**Advantages.** Reproducible workloads and enforceable input and output bounds.

**Trade-offs and consequences.** New handlers require reviewed releases. Replay can intentionally create another effect. External delivery guarantees remain outside scope.

### ADR 002 — One role-configurable backend

**Context.** API traffic, polling and execution need different scaling and failure boundaries.

**Decision and rationale.** Use Java 21 and Spring Boot with MVC, Security, Data JPA and Hibernate in a package-by-feature modular monolith. Blocking request handling matches JDBC transactions. Use Maven Wrapper for repeatable builds. Select roles from one image.

**Alternatives.** Independent services add contracts and releases. A reactive stack would still need to isolate blocking persistence.

**Advantages.** Shared transition rules and a simple local process with independently scalable role instances.

**Trade-offs and consequences.** Releases remain coupled. Test role isolation, connection budgets and all-in-one resource contention.

## Group 2 — Persistence and admission

### ADR 003 — PostgreSQL as authority

**Context.** Job state, attempts, results and dispatch intent must agree after crashes.

**Decision and rationale.** PostgreSQL 17 combines relational invariants, JSONB and row locking. Use Flyway for versioned changes, Hibernate validation and explicit SQL for hot paths at READ COMMITTED.

**Alternatives.** A broker-only log complicates current-state queries. ORM-generated schema changes obscure partial constraints. Serializable isolation requires broader retry handling.

**Advantages.** One commit can establish the complete business outcome. Flexible payloads coexist with indexed lifecycle fields.

**Trade-offs and consequences.** PostgreSQL availability gates writes. Test native SQL on PostgreSQL and review index and archival costs as history grows.

### ADR 004 — Atomic quotas and keyed submissions

**Context.** Concurrent admissions and lost responses can multiply work or exceed limits.

**Decision and rationale.** Enforce unique owner/key pairs with canonical request hashes and reserve capacity in the creation transaction. A small locked counter table is proposed to serialize boundary checks.

**Alternatives.** Unlocked counts race. Process-local limits diverge across replicas. Expiring keys can admit duplicates later.

**Advantages.** Matching retries recover the original ID without another slot. Internal occurrences obey the same limits.

**Trade-offs and consequences.** Preserve keys with history, version canonicalization carefully and benchmark global lock contention. Verify counter conservation after rollback.

## Group 3 — Time and execution

### ADR 005 — Database polling and explicit cron policy

**Context.** Multiple schedulers may observe one deadline or resume after downtime.

**Decision and rationale.** Use database time, skip-locked batches and unique occurrence identities. Zoned Spring cron with FIRE_ONCE and SKIP bounds catch-up and prevents overlapping active children.

**Alternatives.** Process timers lose coordination on restart. Quartz would introduce a second scheduling model. Replaying every missed instant risks bursts.

**Advantages.** Recoverable cursors, independent occurrence histories and inspectable skips.

**Trade-offs and consequences.** Polling adds latency and query load. Some occurrences intentionally produce no work. [Phase 5 scheduling](SCHEDULING.md) uses a fixed numeric second and searches local Spring matches within successive UTC offset segments. This preserves both fold instants and avoids inventing gap matches. SKIP takes precedence over FIRE_ONCE. Five seconds of tolerated lateness covers ten nominal poll intervals. Quota deferral preserves the original cursor with a separate five-second rescan delay. One transaction per recurring decision limits lock lifetimes at the cost of additional round trips. Production jitter remains to be measured.

### ADR 006 — Capacity-first claims and fenced leases

**Context.** A paused worker can appear dead and resume after reassignment.

**Decision and rationale.** Reserve bounded executor capacity, claim atomically and require live per-job versioned leases on every execution write. Keep worker health distinct from authority.

**Alternatives.** Heartbeat-only membership cannot fence late writes. Long database locks tie up connections. Forced thread termination is unsafe.

**Advantages.** Short transactions, bounded intake and recovery without trusting process liveness.

**Trade-offs and consequences.** Renewals cost writes. Pauses can consume attempts and repeat computation. Cooperative timeout requires bounded handlers and transactional effects.

## Group 4 — Dispatch and recovery

### ADR 007 — Staged Kafka adoption with polling outbox

**Context.** A database commit and broker send can fail independently.

**Decision and rationale.** Start with direct database claims. Introduce Spring Kafka and KRaft in Phase 6 with a transactional outbox, expiring publication claims and versioned messages. One keyed topic simplifies routing.

**Alternatives.** Direct dual writes risk lost dispatch. Debezium adds infrastructure. Separate priority topics complicate fairness.

**Advantages.** Acceptance survives temporary broker outages. Partitioned delivery scales consumers independently.

**Trade-offs and consequences.** Polling and reconciliation add load. Publisher retries can duplicate sends. Priorities weaken after publication and partition count limits concurrent group assignments.

### ADR 008 — Durable claims before offset acknowledgment

**Context.** Long tasks may outlive a consumer assignment.

**Decision and rationale.** Resolve offsets in partition order after durable claim or safe disposition. Phase 6 records business failures in PostgreSQL. Lease recovery and jittered execution retries use the Phase 7 ownership protocol. Quarantine malformed transport records in Kafka.

**Alternatives.** Early commits risk loss. Waiting for handler completion delays partition progress. Sleeping consumers waste capacity.

**Advantages.** Unresolved offsets survive rebalances and attempt histories remain queryable. Replay preserves the failed original.

**Trade-offs and consequences.** An unresolved record delays offset progress. Duplicate computation remains possible. Monitor lag, dead letters and stranded generations separately.

## Group 5 — Access and user experience

### ADR 009 — Owner-scoped REST and revocable access

**Context.** Dashboard and API clients need equivalent authorization, including immediate account disablement.

**Decision and rationale.** Use versioned REST, ProblemDetail, BCrypt and short-lived HS256 bearer tokens with current account checks. Combine roles with resource predicates. Use stable offset pagination for simple browsing.

**Alternatives.** Server sessions require shared session state. Token-only role checks allow stale access. Cursor pagination adds client state.

**Advantages.** Predictable failures, no refresh workflow and consistent access checks across replicas.

**Trade-offs and consequences.** Account lookups add database traffic. Protect and rotate the shared signing secret. Deep offsets cost more and concurrent inserts can shift pages.

### ADR 010 — Polling React dashboard

**Context.** Execution views need periodic updates and role-specific workflows.

**Decision and rationale.** React, TypeScript and Vite support typed views and fast builds. Tailwind CSS, React Router, Axios and Recharts cover styling, protected navigation, HTTP and charts. Poll only visible monitoring pages.

**Alternatives.** Server-rendered pages limit interactive filtering. WebSockets and SSE add connection lifecycle management.

**Advantages.** Reuse REST contracts and ordinary proxy behavior.

**Trade-offs and consequences.** Views lag by a polling interval. Bound request frequency and cancel obsolete requests. Server authorization remains mandatory.

**Phase 9 implementation.** [Browser architecture and validation](FRONTEND.md) uses TanStack Query to coordinate visible reads and cancellation across React routes. This adds one dependency and avoids maintaining per-component timers. Memory-only credentials require sign-in after reload and limit persistence on shared devices. Same-origin proxies keep the API target out of client configuration. Nginx serves the built SPA with history fallback. Grafana stays separate.

## Group 6 — Operations and evidence

### ADR 011 — Compose deployment and metrics

**Context.** The distributed topology must be reproducible on one host.

**Decision and rationale.** Docker Compose and Nginx provide role replication and a single ingress. Actuator and Micrometer expose metrics to Prometheus and provisioned Grafana dashboards. Structured logs link events by correlation ID.

**Alternatives.** Kubernetes and a tracing platform increase operational scope. Logs alone make latency trends difficult to quantify.

**Advantages.** Repeatable failure demonstrations and inspectable resource use.

**Trade-offs and consequences.** Single-host storage and broker failures can interrupt service. Restrict monitoring access and bound label cardinality. Production high availability needs separate design.

### ADR 012 — Verify behavior on actual engines

**Context.** Lock conflicts, broker offsets and browser permissions cannot be proved by unit mocks alone.

**Decision and rationale.** Combine JUnit 5 and Mockito with Testcontainers, Vitest and React Testing Library, Playwright and k6. Track applicable checks through GitHub Actions and preserve controlled benchmark reports.

**Alternatives.** H2 and mocked brokers miss engine semantics. Manual-only demonstrations are hard to repeat.

**Advantages.** Separate fast feedback from evidence for races, faults and scaling.

**Trade-offs and consequences.** Container suites need time and resources. Control fault timing, record hardware and avoid inferring throughput from shared CI runners.

### ADR 013 — Phase 2 version baseline

**Context.** The foundation needs Java 21, PostgreSQL 17, JUnit 5 and reproducible dependency resolution for local and hosted builds.

**Decision and rationale.** Use the [Spring Boot parent in the backend POM](../backend/pom.xml) as the dependency management baseline. Its bill of materials (BOM) fixes compatible library versions together. Dependency scanning identified advisories in the original Boot 3.5.16 dependency set, including Spring MVC and embedded Tomcat. Boot 4.2.1 updates these together. Override the managed JUnit version to retain JUnit 5. The integration test starts and closes the real application directly, avoiding reliance on the JUnit 6 Spring extension. Local checks used Temurin 21.0.13.1. CI tracks Java 21 patch updates.

| Component | Selected version | Purpose |
|---|---|---|
| Spring Boot / Spring Framework | 4.2.1 / 7.1.1 | MVC, dependency injection, validation and Actuator integration |
| Hibernate ORM | 7.4.18.Final | JPA mapping and schema validation |
| PostgreSQL server / JDBC | 17.12 / 42.7.15 | Same engine patch for Compose and isolated tests, Java database connectivity |
| Flyway core and PostgreSQL module | 12.11.0 | Ordered schema migration history |
| JUnit Jupiter / Testcontainers | 5.14.5 / 2.0.5 | Repeatable tests against disposable real database instances |
| Maven / Wrapper | 3.10.2 / 3.3.4 | Project-local build tool selection with distribution checksum |

**Alternatives.** Independent library overrides require manual compatibility testing. A host-only Maven installation allows build tool drift. An in-memory database cannot exercise PostgreSQL initialization.

**Advantages.** One parent version controls dependency alignment. Script-only wrapper files avoid committing a bootstrap binary. A named Docker volume preserves database state between container replacements.

**Trade-offs and consequences.** First use requires network access and integration tests require Docker. Maven ignores repositories inherited from dependencies to avoid unnecessary metadata requests to the GitHub Packages repository declared by Flyway 11.7.2. New dependencies must resolve through project-approved repositories. Review parent and driver updates together and revalidate against the chosen database patch. Development binds PostgreSQL to loopback and uses the image bootstrap account for local setup. Separate migration and restricted runtime credentials are a deployment hardening concern before public use.

### ADR 014 — Authentication and admission in Phase 3

**Context.** A token can remain valid after access changes. Concurrent requests can race for the final capacity slot or retry a submission whose response was lost.

**Decision and rationale.** Keep the Phase 2 parent and add its managed Spring Security OAuth2 resource server starter (Spring Security 7.2.1). Use the Nimbus encoder and decoder for HS256. Resolve the subject against current PostgreSQL account state on each authenticated request. Store only BCrypt hashes. Use JPA for mapped reads and explicit parameterized SQL for conditional writes and counters in one transaction. Lock an existing job first for cancellation or replay. Serialize on the global counter, then the owner counter. Keep duplicate lookup nonlocking so it cannot wait on a cancellation holding the job row. Resolve the key in a fresh statement before enforcing limits. The [database guide](DATABASE.md) details the lock order.

**Alternatives.** Authorizing from token claims alone delays revocation. Counting active rows without serialization admits concurrent excess. Reserving capacity before resolving the key can reject an already accepted repeat.

**Advantages.** Disabling an account blocks its issued tokens on subsequent requests. Database uniqueness protects the key independently of application code. Cancellation releases both slots atomically.

**Trade-offs and consequences.** Authentication depends on database availability. The global lock can limit submission throughput. Measure contention before changing granularity. Maintain canonical request compatibility for retained keys. Bearer authentication uses no session cookies and grants no cross-origin access by default. Use HTTPS for public deployments.

### ADR 015 — Direct execution before distributed recovery

**Context.** Phase 4 needs to drain committed immediate work without overclaiming, starving low priority jobs or holding database connections during computation.

**Decision and rationale.** Let each idle execution thread claim one row with SKIP LOCKED. Rotate priority preferences 4:2:1 per process. Use the job row as the serialization point with cancellation. A numbered attempt records the worker UUID, ownership version and fixed deadline. Register bounded functions by job type. Stage the result, including any simulated receipt, in the same transaction as attempt closure, job state and quota changes. Check database time after lock waits. Roll back expired completions before recording timeout. See the [execution walkthrough](ENGINEERING_BLUEPRINT.md#current-execution-walkthrough).

**Alternatives.** Batch prefetch can strand work behind occupied threads. Strict HIGH-first ordering can starve LOW. Holding a transaction through the handler consumes connections and delays cancellation decisions. Returning a slot on future cancellation can exceed the configured concurrency when a handler ignores interruption.

**Advantages.** Database uniqueness and conditional closure protect supported effects. A fixed pool bounds active computation. The timeout path can invalidate ownership independently of handler exit.

**Trade-offs and consequences.** Idle polling costs queries. Fairness is approximate. A paused or crashed process can leave an open attempt and reserved quota. Interim failures and timeouts terminate the job even when attempts remain. The target retry policy, lease renewal and recovery protocol remain as specified in the blueprint. Manual replay creates a separate job and effect. ADR 018 supersedes these interim failure semantics.

### ADR 016 — Atomic queue entry, ordered offsets and provable repair

**Context.** Phase 6 replaces the direct polling portion of ADR 015. Submission, replay, bulk promotion and recurrence enter the same queue through different SQL paths. A process can fail between Kafka acknowledgment and database confirmation.

**Decision and rationale.** Use PostgreSQL row triggers for one intent per queue generation, including migration backfill. Keep the event UUID stable across sends. An expiring token protects each publication attempt. Transfer the 4:2:1 preference to publication. Use one Kafka record per poll and synchronous per-partition commits after a durable claim, confirmed obsolete state or acknowledged transport quarantine. Pause on slot exhaustion. The executor retains the existing attempt, deadline and result guards.

Store publication evidence on the job through outbox cleanup. After a configurable grace, repair only missing unpublished intent or a generation proven unreachable by log start or committed group position. Recheck the same evidence under the job lock. See [messaging policy](MESSAGING.md#evidence-based-repair).

**Alternatives.** Separate application writes at every call site risk missing bulk transitions. Kafka producer transactions alone cannot cover PostgreSQL. Concurrent offset tracking could improve throughput but requires gap tracking through revocation. Redispatch based on age would obsolete readable work during long backlogs.

**Consequences.** This design trades portability and throughput for explicit failure boundaries. Publication can repeat, and broker order weakens priority. An assignment change does not revoke a database attempt. ADR 018 handles abandoned attempts.

### ADR 017 — Kafka runtime dependency security baseline

**Context.** Trivy identified seven advisories across lz4-java 1.11.2 and snappy-java 1.1.10.7 in the Kafka 4.4.0 client dependency graph. The initial 4.4.0 broker image contained the same versions.

**Decision.** Retain the Boot-managed Spring Kafka 4.2.1 and Kafka client 4.4.0. Pin the transitive codecs to lz4-java 1.11.4 and snappy-java 1.1.10.9 in Maven dependency management. Use the Apache Kafka 4.3.2 broker image for both isolated Testcontainers and Compose. It packages lz4-java 1.11.4 and snappy-java 1.1.10.11.

**Consequences.** Client and broker versions differ. Verify their interoperability in CI. A custom broker image would require maintaining replacement JARs. Revisit the pins when the managed versions include the fixes. Follow the [storage precautions](MESSAGING.md#topology-and-startup) for pre-release data.

### ADR 018 — Fence attempts independently of consumer assignment

**Decision.** Use PostgreSQL time, a process UUID and an increasing job version for claims and renewal. Cap the lease at the fixed deadline. Check the fence again after blocking locks before committing any effect. Close an earlier lease expiry as abandonment and a tie as timeout. Keep the original reservation across retries and sample jitter once at closure. The scheduler promotes due rows through the same outbox as initial submissions.

**Alternatives and consequences.** Consumer assignment can change during a healthy execution. Registry staleness can outlast or precede an individual lease. Neither safely grants takeover. Independent renewal and bounded skip-locked scans cost writes but avoid a long transaction per handler. A database outage can cause repeated computation. External effects require separate idempotency guarantees. See the [failure runbook](WORKER_RECOVERY.md#shutdown-and-failure-runbook).

### ADR 019 — Separate business history from operational telemetry

**Decision.** Read bounded creation windows from indexed PostgreSQL history. Apply ownership inside each owner query. Administrator state and time aggregates share a repeatable-read snapshot. Keep job correlation in structured logs. Use Boot-managed Micrometer with the Prometheus registry, a separate private management listener and provisioned Grafana. With monitoring enabled, sample Kafka and database backlog outside dispatch transactions on publisher roles. Pin the full distroless Grafana image because the slim build lacks the required Prometheus data source.

**Alternatives and consequences.** Per-user metric labels risk disclosure and unbounded series. An analytics store would require another consistency protocol. Direct aggregation costs database reads. Counters reset on restart and a crash after commit can omit an observation. The [runbook](OBSERVABILITY.md) uses database records for reconciliation and distinguishes stale telemetry from recovery authority.

### ADR 020 — Package once and preserve the dispatch boundary

**Decision.** Build one Java 21 image for all roles and a separate Nginx image. Keep the API independently available during broker outages. Resolve the Compose API name at request time so replacing an API container does not require restarting the browser gateway. Disable upstream retries. Use the private overlay to remove development port mappings.

**Consequences.** Image rebuilds replace host JAR mounts. The synchronous producer has no subsequent record to batch before its acknowledgement, so it sets linger to zero. A paused consumer checks for freed slots within a 10 ms poll interval. An idle consumer retains the configured poll. This trades more frequent wakeups at saturation for less idle slot time. The claim, durability, offset and fencing rules are unchanged. See [benchmark evidence](BENCHMARKS.md).

### ADR 021 — Reduce work under the capacity locks

**Decision.** Keep exact global and owner counters. The original distributed diagnostic spent 222.8 aggregate seconds acquiring the global lock across concurrent sessions. Its mean lock statement took 42.5 ms. Increasing the API pool would add contenders. Independent per-worker quotas would require a new allocation and recovery protocol.

Acquire both rows with a global-first ordered locking read. In the next statement, check the owner and key against a fresh snapshot, skip repeat charges and use the two successful updates to gate insertion. Build a fresh summary from the request and database-returned identity and timestamps. Read the winning job only on repeats. A single statement using the pre-wait snapshot for key resolution could reject an identical concurrent request at capacity.

Stage a success result under job and attempt locks before entering the counter section. Decrement the owner only after the global decrement returns a row. Run the database-clock lease and deadline fence after all lock waits. Any failed guard rolls back the provisional result and both decrements. Retries keep both reservations. Receipt settlement similarly depends on the locked job, then the locked event and live claim token. It records only matching-generation evidence. No Kafka calls occur in these transactions.

**Consequences.** The hot path uses PostgreSQL-specific writable CTEs. The exact global limit still serializes admissions and terminal settlements. [Measured comparisons](BENCHMARKS.md) distinguish this change from local JVM tuning.

### ADR 022 — Minimize the private database and dashboard images

The private database starts as its existing PostgreSQL UID on the same Debian release, eliminating root startup and gosu. Its volume must already be writable by that UID. The Grafana image replaces ADR 019's full runtime with the matching slim server and only its bundled Prometheus plugin. This removes unused integrations while retaining the provisioned dashboards. Upstream image refreshes require checking digests, volume compatibility, the data source and [remaining advisories](BENCHMARKS.md#remediation-security-review).
