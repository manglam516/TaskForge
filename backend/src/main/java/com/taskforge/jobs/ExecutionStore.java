package com.taskforge.jobs;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import com.taskforge.api.JobLog;
import com.taskforge.config.Telemetry;
import io.micrometer.core.instrument.Metrics;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class ExecutionStore {
    record Claim(long id, long owner, long version, int number, Job.Type type, String payload,
                 int timeout, int maxAttempts, long deadlineNanos) {}

    enum Failure {
        HANDLER_FAILED("Handler failed.", false), TRANSIENT_FAILURE("Handler failed.", true),
        TIMED_OUT("Execution deadline reached.", true), INTERRUPTED("Execution interrupted.", true),
        ABANDONED("Execution lease expired.", true);

        final String summary;
        final boolean retryable;

        Failure(String summary, boolean retryable) {
            this.summary = summary;
            this.retryable = retryable;
        }
    }

    static class Expired extends RuntimeException {}

    private final JdbcClient sql;
    private final JobService jobs;
    private final UUID worker;
    private final WorkerSettings settings;

    ExecutionStore(JdbcClient sql, JobService jobs, WorkerRegistry registry, WorkerSettings settings) {
        this.worker = registry.id();
        this.settings = settings;
        this.sql = sql;
        this.jobs = jobs;
    }

    static class InvalidDispatch extends RuntimeException {}

    @Transactional(timeout = 5)
    public Optional<Claim> claim(long id, long version) {
        // Never treat lock contention as proof that a Kafka record is obsolete.
        var current = sql.sql("""
                SELECT dispatch_version,state,attempt_count < max_attempts FROM jobs WHERE id=? FOR UPDATE
                """).param(id).query((r, i) -> new Generation(r.getLong(1), r.getString(2), r.getBoolean(3)))
                .optional().orElseThrow(InvalidDispatch::new);
        if (version > current.version()) throw new InvalidDispatch();
        if (version < current.version() || !"QUEUED".equals(current.state())) return Optional.empty();
        if (!current.eligible()) throw new InvalidDispatch();
        return Optional.of(sql.sql("""
                WITH stamp AS MATERIALIZED (SELECT clock_timestamp() t), claimed AS (
                    UPDATE jobs SET state='RUNNING',started_at=t,worker_id=?,
                        deadline_at=t+timeout_seconds*interval '1 second',
                        lease_until=t+least(timeout_seconds,?)*interval '1 second',
                        attempt_count=attempt_count+1,ownership_version=ownership_version+1,
                        failure_code=NULL,failure_summary=NULL
                    FROM stamp WHERE id=? AND dispatch_version=? AND state='QUEUED' RETURNING jobs.*
                ), attempt AS (
                    INSERT INTO job_attempts(job_id,attempt_number,worker_id,ownership_version,
                                             started_at,deadline_at,outcome)
                    SELECT id,attempt_count,worker_id,ownership_version,started_at,deadline_at,'RUNNING' FROM claimed
                    RETURNING job_id
                )
                SELECT id,user_id,ownership_version,attempt_count,type,payload,timeout_seconds,max_attempts,
                       ceil(extract(epoch FROM deadline_at-clock_timestamp())*1000)
                FROM claimed CROSS JOIN attempt
                """).params(worker, settings.leaseSeconds(), id, version).query((r, i) -> new Claim(r.getLong(1), r.getLong(2),
                r.getLong(3), r.getInt(4), Job.Type.valueOf(r.getString(5)), r.getString(6),
                r.getInt(7), r.getInt(8), System.nanoTime() + r.getLong(9) * 1_000_000)).single());
    }

    private record Generation(long version, String state, boolean eligible) {}

    @Transactional(timeout = 3)
    public boolean renew(Claim c) {
        // Evaluate time in a separate statement after the row lock, even for a read-only locker.
        var locked = sql.sql("""
                SELECT id FROM jobs WHERE id=? AND state='RUNNING' AND worker_id=?
                  AND ownership_version=? AND attempt_count=? FOR UPDATE
                """).params(c.id, worker, c.version, c.number).query(Long.class).optional();
        if (locked.isEmpty()) return stale();
        int changed = sql.sql("""
                WITH stamp AS MATERIALIZED (SELECT clock_timestamp() t)
                UPDATE jobs SET lease_until=least(deadline_at,t+?*interval '1 second')
                FROM stamp WHERE id=? AND worker_id=? AND state='RUNNING' AND ownership_version=?
                    AND attempt_count=? AND lease_until>t AND deadline_at>t
                """).params(settings.leaseSeconds(), c.id, worker, c.version, c.number).update();
        if (changed == 0) return stale();
        return true;
    }

    private boolean stale() {
        Metrics.counter("taskforge.stale.writes").increment();
        return false;
    }

    private record Ownership(long id, long owner, UUID worker, long version, int number, int maxAttempts,
                             long attemptId, boolean deadlineFirst, Instant started, Instant lease, String type) {}

    private static final String OPEN = """
            SELECT j.id,j.user_id,j.worker_id,j.ownership_version,j.attempt_count,j.max_attempts,a.id,
                   j.deadline_at=j.lease_until,j.started_at,j.lease_until,j.type
            FROM jobs j JOIN job_attempts a ON a.job_id=j.id AND a.attempt_number=j.attempt_count
                AND a.ownership_version=j.ownership_version AND a.worker_id=j.worker_id
            WHERE j.state='RUNNING' AND a.outcome='RUNNING'
            """;

    private static final RowMapper<Ownership> OWNERSHIP = (r, i) ->
            new Ownership(r.getLong(1), r.getLong(2), r.getObject(3, UUID.class), r.getLong(4),
                    r.getInt(5), r.getInt(6), r.getLong(7), r.getBoolean(8), r.getTimestamp(9).toInstant(),
                    r.getTimestamp(10).toInstant(), r.getString(11));

    @Transactional(timeout = 5)
    public boolean finish(Claim c, String result, Failure failure) {
        if (failure == Failure.ABANDONED) throw new IllegalArgumentException();
        var current = sql.sql(OPEN + """
                AND j.id=? AND j.user_id=? AND j.worker_id=? AND j.ownership_version=? AND j.attempt_count=?
                FOR UPDATE OF j,a
                """).params(c.id, c.owner, worker, c.version, c.number).query(OWNERSHIP).optional();
        if (current.isEmpty()) return stale();
        var ownership = current.get();
        if (failure == Failure.TIMED_OUT && !ownership.deadlineFirst) return false;
        settle(ownership, result, failure);
        return true;
    }

    @Transactional(timeout = 5)
    public boolean recoverOne() {
        var expired = sql.sql(OPEN + """
                AND j.lease_until<=statement_timestamp()
                ORDER BY j.lease_until,j.id LIMIT 1 FOR UPDATE OF j,a SKIP LOCKED
                """).query(OWNERSHIP).optional();
        if (expired.isEmpty()) return false;
        var ownership = expired.get();
        settle(ownership, null, ownership.deadlineFirst ? Failure.TIMED_OUT : Failure.ABANDONED);
        return true;
    }

    private void settle(Ownership o, String result, Failure failure) {
        boolean retry = failure != null && failure.retryable && o.number < o.maxAttempts;
        boolean expiry = failure == Failure.TIMED_OUT || failure == Failure.ABANDONED;
        String outcome = failure == null ? "COMPLETED" : expiry ? failure.name() : "FAILED";
        String state = retry ? "RETRY_PENDING" : failure == null ? "COMPLETED" : "FAILED";
        if (!retry) {
            jobs.lockSystem();
            jobs.lockUser(o.owner);
            if (failure == null) {
                sql.sql("INSERT INTO job_results(job_id,attempt_id,result) VALUES (?,?,CAST(? AS jsonb))")
                        .params(o.id, o.attemptId, result).update();
            }
            jobs.changeCapacity(o.owner, -1);
        }
        // Job and attempt are locked. A late guard failure rolls back even provisional effects.
        var settled = sql.sql("""
                WITH stamp AS MATERIALIZED (SELECT clock_timestamp() t), closed AS (
                    UPDATE job_attempts SET outcome=?, finished_at=t, failure_code=?, failure_summary=?
                    FROM stamp WHERE id=? AND outcome='RUNNING'
                    RETURNING finished_at,failure_code,failure_summary
                )
                UPDATE jobs j SET state=?,finished_at=CASE WHEN NOT ? THEN c.finished_at END,
                    retry_at=CASE WHEN ? THEN c.finished_at+?*interval '1 millisecond' END,
                    failure_code=c.failure_code,failure_summary=c.failure_summary,
                    ownership_version=ownership_version+1,worker_id=NULL,lease_until=NULL,deadline_at=NULL
                FROM closed c WHERE j.id=? AND state='RUNNING' AND worker_id=? AND ownership_version=?
                    AND attempt_count=? AND (lease_until<=c.finished_at)=?
                    AND (c.finished_at<deadline_at OR ?)
                RETURNING c.finished_at
                """).params(outcome, failure == null ? null : failure.name(), failure == null ? null : failure.summary,
                o.attemptId, state, retry, retry, retry ? RetryPolicy.delayMillis(o.number) : 0L,
                o.id, o.worker, o.version, o.number, expiry, expiry).query((r, i) -> r.getTimestamp(1).toInstant()).optional();
        if (settled.isEmpty()) {
            stale();
            throw new Expired();
        }
        Telemetry.committed(() -> {
            JobLog.event(o.id, outcome);
            // Both endpoints must use the database clock. Micrometer drops negative durations.
            var finished = settled.orElseThrow();
            Metrics.timer("taskforge.execution", "outcome", outcome, "handler", o.type)
                    .record(elapsed(o.started, finished));
            if (retry) Metrics.counter("taskforge.retry").increment();
            if (failure == Failure.ABANDONED) {
                Metrics.timer("taskforge.recovery").record(elapsed(o.lease, finished));
            }
        });
    }

    private static Duration elapsed(Instant start, Instant finish) {
        return finish.isBefore(start) ? Duration.ZERO : Duration.between(start, finish);
    }
}
