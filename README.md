# TaskForge

TaskForge is a distributed job scheduler and execution engine built with Java 21, Spring Boot, PostgreSQL, Kafka and React. It handles lost HTTP responses, duplicate deliveries and workers that resume after losing ownership. PostgreSQL decides who may commit a result. Kafka delivers references to eligible work.

**Implementation complete · Verified progress 95% · Performance and security gates remain open**

[Deployment](docs/DEPLOYMENT.md) · [Benchmarks and release gates](docs/BENCHMARKS.md) · [API](docs/API.md) · [Architecture decisions](docs/ARCHITECTURE_DECISIONS.md) · [Operations](docs/OBSERVABILITY.md)

## Start the dashboard

From a clean checkout with Docker and Compose 2.24.4+, run these commands in one shell with a fresh project name. Save the generated secrets securely for reuse with the same volumes.

```sh
export POSTGRES_PASSWORD="$(openssl rand -hex 24)"
export TASKFORGE_JWT_SECRET="$(openssl rand -base64 32)"
docker compose --env-file /dev/null -p taskforgelab -f compose.yaml -f compose.single.yaml -f compose.private.yaml up --build --wait
```

Open [localhost:8088](http://127.0.0.1:8088), create an account and submit a demo task. Inspect its attempts and committed result. For separate roles, monitoring, upgrades and shutdown see [deployment](docs/DEPLOYMENT.md).

![TaskForge owner dashboard with sample job history](docs/frontend-overview.png)

## Execution lifecycle

```mermaid
flowchart LR
    Submit -->|Immediate| Queued
    Submit -->|Delayed| Scheduled
    Scheduled -->|Due| Queued
    Cron -->|Reserve if no overlap| Queued
    Queued -->|Outbox and fenced claim| Running
    Running -->|Commit result| Completed
    Running -->|Transient failure or lease loss| RetryPending
    RetryPending -->|Due| Queued
    Running -->|Permanent or exhausted| Failed
    Failed -->|Manual replay as new ID| Queued
```

Owner-scoped keys make submission retries safe. Active-job limits apply through retries. A stale worker can repeat computation but cannot commit a second database effect. External side effects need their own idempotency strategy.

## Local performance

On an Apple M2 with a 4 GiB Docker VM, shorter database transactions and deployment tuning improved ten-minute distributed submission throughput by **105%** and reduced API P95 by **77%**.

| Metric | Baseline | Rerun | Target |
|---|---:|---:|---:|
| Committed submissions/s | 95.29 | 195.37 | ≥200 |
| API P50 / P95 | 101 / 967 ms | 8.89 / 224.26 ms | P95 ≤100 ms |
| Scheduling P95 upper bound | 894 ms | 565 ms | ≤1 s |
| Execution throughput | 81.01/s | 193.78/s | Separate measure |

All 117,219 issued requests succeeded. The driver missed 8,781 scheduled starts. Including warm-up, all 141,148 committed jobs reconciled. A separate worker kill drill observed recovery within 33.74 seconds against a 45-second target.

Short trials reached 210 submissions/s all-in-one and 285.32 completions/s draining a backlog with three workers. These local results do not predict production capacity. See [methodology and limitations](docs/BENCHMARKS.md) and [open image findings](docs/image-findings.csv).

![Provisioned Grafana runtime dashboard during an isolated drill](docs/grafana-runtime.png)

## Verification

Run `./mvnw clean verify` in `backend` with Java 21 and Docker. In `frontend`, run `npm ci`, then `npm run typecheck`, `npm run lint`, `npm test` and `npm run build`. The [deployment workflow](.github/workflows/release.yml) runs Playwright against disposable storage and checks startup, restart and runtime images.

<details>
<summary>Host development, configuration and troubleshooting</summary>

## Run the development foundation

Spring MVC and Spring Security provide registration, login, private job management and administrator operations. Compose runs PostgreSQL and a persistent Kafka KRaft broker. The [transactional outbox](docs/MESSAGING.md) dispatches queued jobs to workers with four execution slots by default. Set TASKFORGE_ROLE=API before startup to leave the queue untouched. The [scheduler](docs/SCHEDULING.md) promotes delayed and timestamp jobs and generates recurring jobs from zoned cron schedules. Starting ALL_IN_ONE also processes overdue work. Use fresh broker storage for Kafka 4.3.2. Before upgrading, stop all previous JVMs and follow the [V5 cutover](docs/MESSAGING.md#topology-and-startup). For V6 and the three-worker deployment see [worker recovery](docs/WORKER_RECOVERY.md#deployment-and-upgrade).

To try execution, submit the [sample report](docs/API.md#sign-in-and-submit) without its timing field. Follow the returned ID with GET /api/v1/jobs/{id}/attempts and /api/v1/jobs/{id}/result. The total is 19.25. Notifications only create database receipts. Workers renew fenced leases. RECOVERY closes abandoned attempts and SCHEDULER requeues eligible retries. The default budget is three attempts including the first. Permanent or exhausted failures enter FAILED and support manual replay.

See the [API guide](docs/API.md) for the 28 implemented operations and [database guide](docs/DATABASE.md) for migrations and transaction boundaries.

Install a Java 21 JDK and Docker with Compose v2 or newer. Start Docker and check `java -version`, `docker info` and `docker compose version`. On macOS with multiple JDKs, run `export JAVA_HOME=$(/usr/libexec/java_home -v 21)` and `export PATH="$JAVA_HOME/bin:$PATH"`. The Maven Wrapper downloads Maven on first use. Use `mvnw.cmd` on Windows.

From the repository root in Bash or Zsh, create the ignored local environment file once. These commands require OpenSSL. For an existing Phase 2 file, keep the database credentials and add the signing key once.

```sh
if [ ! -e .env ]; then
  (umask 077 && sed -e "s/^POSTGRES_PASSWORD=$/POSTGRES_PASSWORD=$(openssl rand -hex 24)/" \
    -e "s|^TASKFORGE_JWT_SECRET=$|TASKFORGE_JWT_SECRET=$(openssl rand -base64 32)|" .env.example > .env)
elif ! grep -q '^TASKFORGE_JWT_SECRET=' .env; then
  printf '\nTASKFORGE_JWT_SECRET=%s\n' "$(openssl rand -base64 32)" >> .env
fi
docker compose up -d --wait
docker compose ps
```

If the key line exists but is empty, fill it with the output of `openssl rand -base64 32`. Keep this key private and stable across restarts. Changing it invalidates issued tokens. For initial administrator setup, follow the [bootstrap instructions](docs/API.md#initial-administrator) before starting the JVM.

Compose reads `.env` automatically. The host JVM needs exported variables. Source only a trusted local file with shell-safe values. Run in the same shell from the root.

```sh
set -a
. ./.env
set +a
(cd backend && ./mvnw spring-boot:run)
```

From another terminal, check `curl -fsS http://127.0.0.1:8080/actuator/health` for `{"status":"UP"}`. Stop the JVM with Ctrl+C and run `docker compose down` at the root. The named database volume survives shutdown.

### Build and test

```sh
cd backend
./mvnw --version
./mvnw --batch-mode --no-transfer-progress clean verify
```

The [GitHub Actions workflow](.github/workflows/backend.yml) runs the same build on pushes and pull requests. JUnit uses Testcontainers to start disposable PostgreSQL and Kafka on random ports. Docker must be available. No local Compose database or credentials are required for tests. The executable JAR is written to `backend/target/`.

### Configuration and troubleshooting

| Setting in [.env.example](.env.example) | Development behavior |
|---|---|
| POSTGRES_DB, POSTGRES_USER | Both default to taskforge. Use a dedicated local database |
| POSTGRES_PASSWORD | Required. Generate once and keep private. The example is deliberately blank |
| DB_HOST, POSTGRES_PORT | 127.0.0.1 and 5432 on the host. The container listens internally on 5432 |
| SERVER_PORT | 8080 on loopback in the dev profile |
| SPRING_PROFILES_ACTIVE | dev for host development. Integration tests activate test |
| TASKFORGE_ROLE | ALL_IN_ONE runs all roles by default. API serves requests. SCHEDULER polls deadlines. PUBLISHER delivers outbox events. WORKER consumes Kafka. RECOVERY scans expired executions. Only API and ALL_IN_ONE serve business APIs |
| TASKFORGE_WORKER_NAME | Display label, default taskforge. Each process has a unique UUID |
| TASKFORGE_WORKER_HEARTBEATSECONDS / TASKFORGE_WORKER_LEASESECONDS | 10 / 30 seconds. Allow at least two heartbeat intervals |
| TASKFORGE_WORKER_RECOVERYSECONDS / TASKFORGE_WORKER_BATCHSIZE | 5 seconds between scans, up to 100 closures per pass |
| KAFKA_PORT, TASKFORGE_DISPATCH_BROKERS | Loopback host port 9092 and 127.0.0.1:9092. Change both together |
| TASKFORGE_DISPATCH_GROUP | Shared taskforge-workers consumer group |
| TASKFORGE_DISPATCH_POLLMILLIS, TASKFORGE_DISPATCH_BATCHSIZE | 250 ms fixed delay and 100 rows per activity |
| TASKFORGE_DISPATCH_CLAIMSECONDS, TASKFORGE_DISPATCH_GRACESECONDS | 30 seconds for publication ownership and 60 seconds before checking queued work |
| TASKFORGE_SCHEDULER_POLLMILLIS | Delay between passes in ms, 1–60000, default 500 |
| TASKFORGE_SCHEDULER_BATCHSIZE | Rows per source per pass, 1–1000, default 100 |
| TASKFORGE_SCHEDULER_MISFIREMILLIS | Lateness threshold in ms, 1–59999, default 5000 |
| TASKFORGE_EXECUTION_THREADS | 1–64 execution slots per JVM, default 4 |
| TASKFORGE_EXECUTION_POLLMILLIS | Kafka consumer poll timeout from 1 to 60000 ms, default 250 |
| TASKFORGE_EXECUTION_DRAINSECONDS | Graceful drain from 0 to 300 seconds, default 30 |
| TASKFORGE_JWT_SECRET | Required Base64 signing key with at least 32 random bytes |
| TASKFORGE_ADMIN_EMAIL, TASKFORGE_ADMIN_PASSWORD | Optional first administrator bootstrap pair for API and ALL_IN_ONE |
| TASKFORGE_QUOTA_USER, TASKFORGE_QUOTA_SYSTEM | Positive active job limits, default 1,000 and 20,000 |

- **Port conflict** — Change the host port in `.env`, reload variables, rerun Compose and restart the JVM. Adjust the health URL accordingly.
- **Authentication failure** — Check exported values and the original volume credentials. Changing environment variables cannot reset an initialized database password. Preserve the volume and restore matching credentials.
- **Docker unavailable** — Start the engine, verify the active context with `docker info` and check image registry access. Testcontainers requires permission to create containers.
- **Schema validation failure** — Confirm the correct database and all six Flyway migrations. Preserve existing history and keep Hibernate in validate mode.

See [ADR 013](docs/ARCHITECTURE_DECISIONS.md#adr-013--phase-2-version-baseline) for pinned versions and trade-offs.

</details>

## Operations

[Fault tolerance, analytics and observability](docs/OBSERVABILITY.md) adds four scoped analytics endpoints, structured job logs and an optional private monitoring overlay. Build the API and web images before starting the overlay. The guide covers Grafana credentials, failure drills and replay. See the [verified backend run](https://github.com/manglam516/TaskForge/actions/runs/51914736130) and the [local drill results and image scan limitations](docs/OBSERVABILITY.md#local-verification-evidence).

## Dashboard

With the API on port 8080, run `cd frontend`, `npm ci` and `npm run dev`. Open the local Vite URL and create an account. The [frontend guide](docs/FRONTEND.md) covers browser requirements, Nginx, screenshots, owner and administrator workflows and tests. See the [Phase 9 verification evidence](docs/FRONTEND.md#verification-evidence).

## Application architecture

```mermaid
flowchart LR
    Client[REST clients and React via Nginx] --> API
    API --> DB[(PostgreSQL)]
    Scheduler --> DB
    Recovery --> DB
    DB -->|Outbox intent| Publisher
    Publisher --> Kafka
    Kafka -->|Dispatch by job ID| Workers
    Workers -->|Claims, leases and results| DB
```

The current backend publishes one versioned job reference per queue generation through the PostgreSQL outbox. Workers use Kafka for discovery and lock the matching PostgreSQL job to claim it. Delivery can repeat. See [messaging operations](docs/MESSAGING.md#operations-and-trade-offs) for diagnostics and limitations.

| Area | Tools |
|---|---|
| Backend | Java 21, Spring Boot, MVC, Security, Data JPA with Hibernate, Maven Wrapper |
| Persistence and delivery | PostgreSQL 17, Flyway, Apache Kafka in KRaft mode, Spring Kafka |
| UI | React, TypeScript, Vite, Tailwind CSS, React Router, Axios, Recharts |
| Operations | Docker Compose, Nginx, Actuator, Micrometer, Prometheus, Grafana |
| Quality | GitHub Actions, JUnit 5, Mockito, Testcontainers, Vitest, React Testing Library, Playwright, Node.js load driver |

## Design documents

- [Engineering blueprint](docs/ENGINEERING_BLUEPRINT.md) defines the contracts, invariants, failure scenarios and measurement plan.
- [Architecture decisions](docs/ARCHITECTURE_DECISIONS.md) explains the design choices and their costs.
- [Development roadmap](docs/DEVELOPMENT_ROADMAP.md) tracks dependencies, phase gates and verified progress.
