# TaskForge

**Schedule reliably. Execute at scale. Recover automatically.**

TaskForge is a planned distributed job scheduler and task execution engine. Its central engineering problem is the gap between accepting work and finishing it. An API can lose a response after committing a job, a broker can deliver a message twice, and a worker can resume after another worker has taken over. TaskForge will make each decision recoverable from durable state.

**Phase 1 complete. Verified overall completion is 5%. Phase 2 has not started.** The design and delivery plan exist. Application features, infrastructure, tests, deployments and benchmark results are still planned.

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

One Java codebase will serve configurable runtime roles. PostgreSQL owns the execution history and pending work. Workers will initially claim jobs directly from PostgreSQL. Phase 6 adds Kafka and the outbox shown above. Delivery can repeat. Supported handlers will commit at most one database effect per logical job.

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
