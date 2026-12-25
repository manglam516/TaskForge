package com.taskforge.jobs;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class ExecutionStore {
    record Claim(long id, long owner, long version, int number, Job.Type type, String payload,
                 int timeout, int maxAttempts, long deadlineNanos) {}

    enum Failure {
        HANDLER_FAILED("Handler failed."), TIMED_OUT("Execution deadline reached."),
        INTERRUPTED("Execution interrupted.");
        final String summary;
        Failure(String summary) { this.summary = summary; }
    }

    static class Expired extends RuntimeException {}

    private final JdbcClient sql;
    private final JobService jobs;
    private final UUID worker = UUID.randomUUID();

    ExecutionStore(JdbcClient sql, JobService jobs) {
        this.sql = sql;
        this.jobs = jobs;
    }

    @Transactional
    public Optional<Claim> claim(Job.Priority preferred) {
        var lanes = new LinkedHashSet<>(List.of(preferred, Job.Priority.HIGH, Job.Priority.NORMAL, Job.Priority.LOW));
        for (var lane : lanes) {
            var id = sql.sql("""
                    SELECT id FROM jobs WHERE state='QUEUED' AND priority=? AND attempt_count < max_attempts
                    ORDER BY queued_at,id LIMIT 1 FOR UPDATE SKIP LOCKED
                    """).param(lane.name()).query(Long.class).optional();
            if (id.isEmpty()) continue;
            return Optional.of(sql.sql("""
                    WITH claimed AS (
                        UPDATE jobs SET state='RUNNING', started_at=clock_timestamp(),
                            attempt_count=attempt_count+1, ownership_version=ownership_version+1
                        WHERE id=? AND state='QUEUED' RETURNING *
                    ), attempt AS (
                        INSERT INTO job_attempts(job_id,attempt_number,worker_id,ownership_version,
                                                 started_at,deadline_at,outcome)
                        SELECT id,attempt_count,?,ownership_version,started_at,
                               started_at+timeout_seconds*interval '1 second','RUNNING' FROM claimed
                        RETURNING deadline_at
                    )
                    SELECT id,user_id,ownership_version,attempt_count,type,payload,timeout_seconds,max_attempts,
                           ceil(extract(epoch FROM deadline_at-clock_timestamp())*1000)
                    FROM claimed CROSS JOIN attempt
                    """).params(id.get(), worker).query((r, i) -> new Claim(r.getLong(1), r.getLong(2),
                    r.getLong(3), r.getInt(4), Job.Type.valueOf(r.getString(5)), r.getString(6),
                    r.getInt(7), r.getInt(8), System.nanoTime() + r.getLong(9) * 1_000_000)).single());
        }
        return Optional.empty();
    }

    @Transactional
    public boolean finish(Claim c, String result, Failure failure) {
        var attempt = sql.sql("""
                SELECT a.id FROM jobs j JOIN job_attempts a ON a.job_id=j.id
                WHERE j.id=? AND j.user_id=? AND j.state='RUNNING' AND j.ownership_version=?
                  AND j.attempt_count=? AND a.attempt_number=j.attempt_count
                  AND a.ownership_version=j.ownership_version AND a.worker_id=? AND a.outcome='RUNNING'
                FOR UPDATE OF j, a
                """).params(c.id, c.owner, c.version, c.number, worker).query(Long.class).optional();
        if (attempt.isEmpty()) return false;
        jobs.lockSystem();
        jobs.lockUser(c.owner);
        if (failure == null) {
            sql.sql("INSERT INTO job_results(job_id,attempt_id,result) VALUES (?,?,CAST(? AS jsonb))")
                    .params(c.id, attempt.get(), result).update();
        }
        jobs.changeCapacity(c.owner, -1);
        // Check wall time after all potentially blocking writes. A missed guard rolls everything back.
        boolean timeout = failure == Failure.TIMED_OUT;
        String state = failure == null ? "COMPLETED" : "FAILED";
        int changed = sql.sql("""
                WITH stamp AS MATERIALIZED (SELECT clock_timestamp() AS t), closed AS (
                    UPDATE job_attempts SET outcome=?, finished_at=t, failure_code=?, failure_summary=?
                    FROM stamp WHERE id=? AND outcome='RUNNING' AND (t>=deadline_at)=?
                    RETURNING finished_at,failure_code,failure_summary
                )
                UPDATE jobs j SET state=?, finished_at=c.finished_at, failure_code=c.failure_code,
                    failure_summary=c.failure_summary, ownership_version=ownership_version+1
                FROM closed c WHERE j.id=? AND state='RUNNING' AND ownership_version=?
                """).params(timeout ? "TIMED_OUT" : state, failure == null ? null : failure.name(),
                failure == null ? null : failure.summary, attempt.get(), timeout, state, c.id, c.version).update();
        if (changed != 1) throw new Expired();
        return true;
    }
}
