# Deploy TaskForge on a private host

Use Docker Engine with Compose 2.24.4 or later and BuildKit. Start at the repository root. The first build needs registry, Maven Central and npm access. The wrapper verifies its Maven download and npm uses the lockfile. Record resolved base image digests and archive the scanned binaries before release. Version tags alone can move.

## Start from a clean checkout

Use a fresh shell and unused project name. Export secrets from a protected store or generate disposable ones below. Keep the database password across restarts. A local environment file must be ignored and mode 600. Shell variables override it. Avoid shell tracing and expanded Compose output.

```sh
export POSTGRES_PASSWORD="$(openssl rand -hex 24)"
export TASKFORGE_JWT_SECRET="$(openssl rand -base64 32)"
export GRAFANA_ADMIN_PASSWORD="$(openssl rand -hex 24)"
taskforge_stack() {
  docker compose --env-file /dev/null -p taskforgelab -f compose.yaml \
    -f compose.single.yaml -f compose.private.yaml "$@"
}
taskforge_stack config -q
taskforge_stack build api web kafka postgres
taskforge_stack up --no-build --wait --wait-timeout 240
curl -fsS http://127.0.0.1:8088/
curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:8088/api/v1/jobs
```

Expect HTML then 401. Register at [the dashboard](http://127.0.0.1:8088). Submit a demo and inspect its attempt and result. For an administrator follow [one-time bootstrap](API.md#initial-administrator) before startup. Remove the pair and recreate the API after provisioning. Set WEB_PORT if occupied. The private overlay removes direct database, Kafka and API host ports. The development stack without it binds those ports to loopback.

Use `taskforge_stack down` to retain named storage. Stop the current topology before switching. For distributed operation redefine the function with compose.workers.yaml in place of compose.single.yaml. Insert `-f compose.monitoring.yaml` before the private file for distributed telemetry. Keep the project name and environment. Reuse the built images. When adding the monitoring overlay, run `taskforge_stack build grafana` first. On a 4 GiB VM start with `taskforge_stack up --no-build --wait --scale worker=1 --scale recovery=1`. Reapply scale flags on subsequent up commands. Use `taskforge_stack ps`, `taskforge_stack stats --no-stream` and [scrape checks](OBSERVABILITY.md#start-the-monitoring-overlay). Default distributed services include three workers and two recovery scanners. Scale scheduler to two for contention tests.

## Operations

- The JVM health check reads aggregate Actuator health on loopback, including PostgreSQL. Monitoring moves it to 9091. Verify broker health, publication age, worker heartbeats and a completed canary independently. Broker failure must still permit durable admission within quota. A healthy HTTP process alone cannot certify dispatch.
- Restart policy covers process exits. Docker health status alone does not restart a hung process. Alert on stale roles and failed probes. Allow the 60-second stop window for the default 30-second worker drain. Increase grace first if increasing drain. Stop ingress before a planned shutdown. Check unfinished work after restart using [the failure runbook](WORKER_RECOVERY.md#shutdown-and-failure-runbook).
- Before upgrades stop writers and take a consistent backup. With only PostgreSQL running, use `umask 077` and `taskforge_stack exec -T postgres pg_dump -U taskforge -Fc taskforge > backup.dump` for the default names. Store encrypted off-host, archive WAL for point-in-time recovery and regularly restore into an empty isolated database with pg_restore --exit-on-error. Verify users, attempts, results, capacity, pending dispatch and recovery time. Never restore against live consumers.
- Review [V5 broker cutover](MESSAGING.md#topology-and-startup) and [V6 ownership migration](WORKER_RECOVERY.md#deployment-and-upgrade). Test Flyway against the restored copy. Start one API first, check flyway_schema_history and validation, then start peers. Never edit applied migrations or use clean. On incompatible rollback stop all roles and restore matching storage and images. Reconcile Kafka offsets, unpublished rows and uncertain submissions by owner/key before reopening traffic.

## Production gates

Terminate TLS at a trusted ingress with HTTPS redirects, HSTS, rate limits and bounded bodies. Restrict registration, admin access and Grafana. Isolate management, broker and database networks. This local example uses plaintext internal traffic, a shared database bootstrap role and environment secrets visible to Docker administrators. Use separate least-privilege runtime and migration identities, authenticated encrypted database and Kafka connections, rotated secrets, restricted Docker access and protected log retention before external use. Never put secrets in the SPA. Nginx access logging is off. Audit error logs and avoid bodies, headers, tokens and raw SQL parameters.

Use redundant PostgreSQL with tested failover. Preprovision both six-partition topics with replication across at least three brokers, minimum two in-sync replicas, replicated internal topics and a resilient controller quorum. The sample creates single-replica topics. Configure ACLs and adapt client security before using a secured cluster. Maintain all acknowledgements and idempotence. Six partitions bound useful consumer parallelism per group. Budget five database connections per Compose JVM plus migrations, probes and operations. Watch admission contention, consumer lag and disk growth. Bound Docker log retention on the host. Treat [scan findings and acceptance gaps](BENCHMARKS.md) as release blockers.

## Private runtime changes

The private overlay uses the refreshed official PostgreSQL 17.12 Debian 13 base, starts directly as postgres (UID 999) and removes gosu. The data path and database major version are unchanged. Check ownership, backup and restore on an isolated copy first. The non-root entrypoint cannot repair permissions on foreign bind mounts. Stop and investigate unexpected ownership rather than recursively changing a live volume. Never add volume deletion to upgrade commands.

Grafana uses the official distroless slim image plus the same release's Prometheus plugin. Other bundled data sources, including Tempo, are intentionally unavailable. This deployment only provisions Prometheus. For an existing dashboard installation inventory custom plugins and data sources before switching. Keep management ports private. See [image findings](BENCHMARKS.md#remediation-security-review).
