package com.taskforge.jobs;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import com.taskforge.api.Page;
import com.taskforge.api.Problem;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
class JobService {
    record Accepted(Job.Summary job, boolean created) {}

    private final JdbcClient sql;
    private final EntityManager em;
    private final AdmissionLimits limits;
    private final JsonMapper mapper;

    JobService(JdbcClient sql, EntityManager em, AdmissionLimits limits, JsonMapper mapper) {
        this.sql = sql;
        this.em = em;
        this.limits = limits;
        this.mapper = mapper;
    }

    @Transactional
    public Accepted submit(long owner, Submission request, String key) {
        String hash = key == null ? null : request.fingerprint();
        return admit(owner, request, key, hash, null);
    }

    @Transactional
    public Job.Summary replay(long id, Long scope) {
        // The replay foreign key references this row. Acquire it before either capacity lock.
        Job original = find(id, scope, true);
        if (original.state != Job.State.FAILED) {
            throw new Problem(409, "NOT_FAILED", "Only a failed job can be replayed.");
        }
        var request = new Submission(original.type, original.priority, original.payload,
                original.timeoutSeconds, original.maxAttempts, null, null);
        return admit(original.userId, request, null, null, id).job();
    }

    private Accepted admit(long owner, Submission request, String key, String hash, Long replay) {
        boolean available = lockCapacity(owner);
        // A new READ COMMITTED statement must see any winner committed while we waited.
        // A matching key bypasses quota, but never increments either counter.
        boolean immediate = request.delaySeconds() == null && request.at() == null;
        record Admission(Long previous, Long id, Instant created, Instant scheduled, Instant queued) {}
        var row = sql.sql("""
                WITH previous AS MATERIALIZED (
                    SELECT id FROM jobs WHERE user_id=:owner AND idempotency_key=:key
                ), reserved AS (
                    UPDATE job_capacity SET active_count=active_count+1
                    WHERE (user_id IS NULL OR user_id=:owner) AND :available
                        AND NOT EXISTS (SELECT FROM previous) RETURNING 1
                ), created AS (
                INSERT INTO jobs(user_id,type,priority,payload,timeout_seconds,max_attempts,state,
                                 scheduled_at,queued_at,idempotency_key,request_hash,replay_of_job_id)
                SELECT :owner,:type,:priority,CAST(:payload AS jsonb),:timeout,:attempts,:state,
                        COALESCE(CAST(:at AS timestamptz),
                                 statement_timestamp() + CAST(:delay AS integer) * interval '1 second'),
                        CASE WHEN :immediate THEN statement_timestamp() END,:key,:hash,:source
                WHERE (SELECT count(*) FROM reserved)=2
                RETURNING id,created_at,scheduled_at,queued_at
                )
                SELECT (SELECT id FROM previous),c.id,c.created_at,c.scheduled_at,c.queued_at
                FROM (VALUES (1)) AS singleton(n) LEFT JOIN created c ON true
                """).param("available", available).param("owner", owner).param("type", request.type().name())
                .param("priority", request.priority().name()).param("payload", request.payload())
                .param("timeout", request.timeoutSeconds()).param("attempts", request.maxAttempts())
                .param("state", immediate ? "QUEUED" : "SCHEDULED").param("immediate", immediate)
                .param("at", request.at() == null ? null : request.at().atOffset(ZoneOffset.UTC))
                .param("delay", request.delaySeconds()).param("key", key).param("hash", hash)
                .param("source", replay).query((r, n) -> new Admission(r.getObject(1, Long.class),
                        r.getObject(2, Long.class), instant(r.getTimestamp(3)), instant(r.getTimestamp(4)),
                        instant(r.getTimestamp(5)))).single();
        if (row.previous() != null) {
            Job job = em.find(Job.class, row.previous());
            if (!job.requestHash.equals(hash)) {
                throw new Problem(409, "IDEMPOTENCY_CONFLICT", "Key belongs to a different request.");
            }
            return new Accepted(job.summary(), false);
        }
        if (!available) throw new Problem(429, "JOB_QUOTA_EXCEEDED", "Active job limit reached.");
        if (row.id() == null) throw new IllegalStateException("Admission did not reserve two counters");
        long id = row.id();
        com.taskforge.config.Telemetry.committed(() ->
                com.taskforge.api.JobLog.event(id, replay == null ? "accepted" : "replayed"));
        return new Accepted(new Job.Summary(Long.toString(id), Long.toString(owner), request.type(),
                request.priority(), immediate ? Job.State.QUEUED : Job.State.SCHEDULED,
                row.created(), row.scheduled(), row.queued(), null, Objects.toString(replay, null), null, null), true);
    }

    private static Instant instant(java.sql.Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    boolean reserveOccurrence(long owner) {
        if (!lockCapacity(owner)) return false;
        int changed = sql.sql("UPDATE job_capacity SET active_count=active_count+1 WHERE user_id IS NULL OR user_id=?")
                .param(owner).update();
        if (changed != 2) throw new IllegalStateException("Missing capacity row");
        return true;
    }

    private boolean lockCapacity(long owner) {
        // Counter identities never change. Lock the global row before the owner in every transaction.
        var counts = sql.sql("""
                SELECT active_count FROM job_capacity WHERE user_id IS NULL OR user_id=?
                ORDER BY user_id NULLS FIRST FOR UPDATE
                """).param(owner).query(Integer.class).list();
        if (counts.size() != 2) throw new IllegalStateException("Missing capacity row");
        return counts.getFirst() < limits.system() && counts.getLast() < limits.user();
    }

    int lockUser(long owner) {
        return sql.sql("SELECT active_count FROM job_capacity WHERE user_id=? FOR UPDATE")
                .param(owner).query(Integer.class).single();
    }

    void releaseCapacity(long owner) {
        // The owner update consumes the global update's RETURNING row, enforcing lock order.
        int changed = sql.sql("""
                WITH released AS (
                    UPDATE job_capacity SET active_count=active_count-1 WHERE user_id IS NULL RETURNING 1
                )
                UPDATE job_capacity SET active_count=active_count-1
                WHERE user_id=? AND EXISTS (SELECT FROM released)
                """).param(owner).update();
        if (changed != 1) throw new IllegalStateException("Missing capacity row");
    }

    @Transactional
    public Job.Summary cancel(long id, Long scope) {
        Job job = find(id, scope, true);
        if (!job.state.cancellable()) {
            throw new Problem(409, "NOT_CANCELLABLE", "Current state prevents cancellation.");
        }
        int changed = sql.sql("""
                UPDATE jobs SET state='CANCELLED', finished_at=clock_timestamp(), retry_at=NULL
                WHERE id=? AND state IN ('SCHEDULED','QUEUED','RETRY_PENDING')
                """).param(id).update();
        if (changed != 1) throw new Problem(409, "NOT_CANCELLABLE", "Job state changed.");
        releaseCapacity(job.userId);
        em.refresh(job);
        return job.summary();
    }

    @Transactional(readOnly = true)
    public Job.Detail detail(long id, Long scope) {
        return find(id, scope, false).detail(mapper);
    }

    private Job find(long id, Long scope, boolean lock) {
        var query = em.createQuery("FROM Job WHERE id=:id" + (scope == null ? "" : " AND userId=:owner"), Job.class)
                .setParameter("id", id);
        if (scope != null) query.setParameter("owner", scope);
        if (lock) query.setLockMode(LockModeType.PESSIMISTIC_WRITE);
        return query.getResultList().stream().findFirst().orElseThrow(Problem::missing);
    }

    record Attempt(int attemptNumber, Instant startedAt, Instant deadlineAt, Instant finishedAt,
                   String outcome, String failureCode, String failureSummary) {}

    @Transactional(readOnly = true)
    public Page<Attempt> attempts(long id, Long scope, int offset, int limit) {
        find(id, scope, false);
        Page.check(offset, limit);
        // At most ten rows. Slice one snapshot so total and items always agree.
        var rows = sql.sql("""
                SELECT attempt_number,started_at,deadline_at,finished_at,outcome,failure_code,failure_summary
                FROM job_attempts WHERE job_id=? ORDER BY attempt_number DESC
                """).param(id).query((r, i) -> {
                    var end = r.getTimestamp(4);
                    return new Attempt(r.getInt(1), r.getTimestamp(2).toInstant(), r.getTimestamp(3).toInstant(),
                            end == null ? null : end.toInstant(), r.getString(5), r.getString(6), r.getString(7));
                }).list();
        return new Page<>(rows.stream().skip(offset).limit(limit).toList(), offset, limit, rows.size());
    }

    record Result(JsonNode result, Instant committedAt) {}

    @Transactional(readOnly = true)
    public Result result(long id, Long scope) {
        find(id, scope, false);
        return sql.sql("SELECT result, committed_at FROM job_results WHERE job_id=?").param(id)
                .query((r, i) -> new Result(mapper.readTree(r.getString(1)), r.getTimestamp(2).toInstant()))
                .optional().orElseThrow(() -> new Problem(409, "RESULT_UNAVAILABLE", "No committed result."));
    }

    record Filters(Job.State status, Job.Type type, Job.Priority priority, Instant from, Instant to,
                   Integer offset, Integer limit) {}

    @Transactional(readOnly = true)
    public Page<Job.Summary> list(Long scope, Filters filters, boolean deadLetter) {
        return list(scope, filters, deadLetter, null);
    }

    Page<Job.Summary> list(Long scope, Filters filters, boolean deadLetter, Long scheduleId) {
        int offset = Objects.requireNonNullElse(filters.offset(), 0);
        int limit = Objects.requireNonNullElse(filters.limit(), 20);
        Page.check(offset, limit);
        if (filters.from() != null && filters.to() != null && !filters.from().isBefore(filters.to())) {
            throw Problem.invalid("from must precede to.");
        }
        if (deadLetter && filters.status() != null && filters.status() != Job.State.FAILED) {
            throw Problem.invalid("The dead-letter registry contains FAILED jobs only.");
        }
        Map<String, Object> params = new LinkedHashMap<>();
        if (scheduleId != null) params.put("scheduleId", scheduleId);
        if (scope != null) params.put("userId", scope);
        if (deadLetter || filters.status() != null) params.put("state", deadLetter ? Job.State.FAILED : filters.status());
        if (filters.type() != null) params.put("type", filters.type());
        if (filters.priority() != null) params.put("priority", filters.priority());
        StringBuilder where = new StringBuilder(" FROM Job j WHERE 1=1");
        params.keySet().forEach(field -> where.append(" AND j.").append(field).append(" = :").append(field));
        if (filters.from() != null) {
            where.append(" AND j.createdAt >= :lower");
            params.put("lower", filters.from());
        }
        if (filters.to() != null) {
            where.append(" AND j.createdAt < :upper");
            params.put("upper", filters.to());
        }
        var rows = em.createQuery("SELECT j" + where + " ORDER BY j.createdAt DESC, j.id DESC", Job.class);
        var count = em.createQuery("SELECT count(j)" + where, Long.class);
        params.forEach(rows::setParameter);
        params.forEach(count::setParameter);
        var items = rows.setFirstResult(offset).setMaxResults(limit).getResultList().stream().map(Job::summary).toList();
        return new Page<>(items, offset, limit, count.getSingleResult());
    }
}
