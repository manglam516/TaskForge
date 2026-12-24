# TaskForge

**Schedule reliably. Execute at scale. Recover automatically.**

TaskForge is a planned distributed job scheduler and task execution engine. Its central engineering problem is the gap between accepting work and finishing it. An API can lose a response after committing a job, a broker can deliver a message twice, and a worker can resume after another worker has taken over. TaskForge will make each decision recoverable from durable state.

**Verified overall completion is 10%. Phases 1 and 2 are complete.** Phase 3 has not started.

## Run the development foundation

The backend starts an MVC server, connects to PostgreSQL, initializes Flyway and exposes aggregate health. Compose runs only PostgreSQL. No business endpoints, job execution, authentication, dashboard or distributed deployment exist yet.

Install a Java 21 JDK and Docker with Compose v2 or newer. Start Docker and check `java -version`, `docker info` and `docker compose version`. On macOS with multiple JDKs, run `export JAVA_HOME=$(/usr/libexec/java_home -v 21)` and `export PATH="$JAVA_HOME/bin:$PATH"`. The Maven Wrapper downloads Maven on first use. Use `mvnw.cmd` on Windows.

From the repository root in Bash or Zsh, create the ignored local environment file once. These commands require OpenSSL and leave any existing file untouched.

```sh
if [ ! -e .env ]; then
  (umask 077 && sed "s/^POSTGRES_PASSWORD=$/POSTGRES_PASSWORD=$(openssl rand -hex 24)/" .env.example > .env)
fi
docker compose up -d --wait
docker compose ps
```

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

The [GitHub Actions workflow](.github/workflows/backend.yml) runs the same build on pushes and pull requests. JUnit uses Testcontainers to start disposable PostgreSQL on a random port. Docker must be available. No local Compose database or credentials are required for tests. The executable JAR is written to `backend/target/`.

### Configuration and troubleshooting

| Setting in [.env.example](.env.example) | Development behavior |
|---|---|
| POSTGRES_DB, POSTGRES_USER | Both default to taskforge. Use a dedicated local database |
| POSTGRES_PASSWORD | Required. Generate once and keep private. The example is deliberately blank |
| DB_HOST, POSTGRES_PORT | 127.0.0.1 and 5432 on the host. The container listens internally on 5432 |
| SERVER_PORT | 8080 on loopback in the dev profile |
| SPRING_PROFILES_ACTIVE | dev for host development. Integration tests activate test |
| TASKFORGE_ROLE | ALL_IN_ONE is the only supported value in this phase |

- **Port conflict** — Change the host port in `.env`, reload variables, rerun Compose and restart the JVM. Adjust the health URL accordingly.
- **Authentication failure** — Check exported values and the original volume credentials. Changing environment variables cannot reset an initialized database password. Preserve the volume and restore matching credentials.
- **Docker unavailable** — Start the engine, verify the active context with `docker info` and check image registry access. Testcontainers requires permission to create containers.
- **Flyway reports no migrations** — Expected during Phase 2. Only the schema history table should exist. Never enable Hibernate schema updates to suppress validation errors.

See [ADR 013](docs/ARCHITECTURE_DECISIONS.md#adr-013--phase-2-version-baseline) for pinned versions and trade-offs.

## Planned capabilities

- Submit bounded report, CSV, simulated notification and demo jobs through REST or a React dashboard. Retry submissions safely with a user-scoped key.
- Run immediately, after a delay, at a timestamp or on a recurring cron schedule. Inspect attempts, results, skipped occurrences and failures.
- Scale workers independently, reclaim expired leases and fence stale writes. Support manual replay with a separate history.
- Give owners private job and schedule views and administrators system-wide management and monitoring.

## Planned architecture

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

The diagram shows the planned distributed deployment. One Java codebase will serve configurable runtime roles. PostgreSQL owns the execution history and pending work. Workers will initially claim jobs directly from PostgreSQL. Phase 6 adds Kafka and the outbox shown above. Delivery can repeat. Supported handlers will commit at most one database effect per logical job.

| Area | Planned tools |
|---|---|
| Backend | Java 21, Spring Boot, MVC, Security, Data JPA with Hibernate, Maven Wrapper |
| Persistence and delivery | PostgreSQL 17, Flyway, Apache Kafka in KRaft mode, Spring Kafka |
| UI | React, TypeScript, Vite, Tailwind CSS, React Router, Axios, Recharts |
| Operations | Docker Compose, Nginx, Actuator, Micrometer, Prometheus, Grafana |
| Quality | GitHub Actions, JUnit 5, Mockito, Testcontainers, Vitest, React Testing Library, Playwright, k6 |

## Roadmap

Cumulative targets apply after verification.

| Phase | Milestone | Target |
|---|---|---:|
| 1 | Requirements and Engineering Blueprint | 5% |
| 2 | Project Initialization and Infrastructure | 10% |
| 3 | Authentication and Job Management APIs | 20% |
| 4 | Basic Job Execution Engine | 35% |
| 5 | Scheduling Engine | 45% |
| 6 | Kafka and Transactional Outbox | 60% |
| 7 | Distributed Worker Coordination | 75% |
| 8 | Fault Tolerance, Analytics and Observability | 85% |
| 9 | Frontend Dashboard | 95% |
| 10 | Final Verification, Benchmarks and Deployment Readiness | 100% |

## Design documents

- [Engineering blueprint](docs/ENGINEERING_BLUEPRINT.md) defines the contracts, invariants, failure scenarios and measurement plan.
- [Architecture decisions](docs/ARCHITECTURE_DECISIONS.md) explains the design choices and their costs.
- [Development roadmap](docs/DEVELOPMENT_ROADMAP.md) tracks dependencies, phase gates and verified progress.
