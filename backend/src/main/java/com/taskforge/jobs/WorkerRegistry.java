package com.taskforge.jobs;

import java.time.Instant;
import java.util.UUID;

import com.taskforge.api.Page;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class WorkerRegistry {
    enum Health { ACTIVE, DRAINING, STALE, STOPPED }

    record View(UUID id, String instanceName, Health health, Instant createdAt, Instant lastHeartbeatAt,
                Integer concurrency, int activeSlots, Instant drainingAt) {}

    private final UUID id = UUID.randomUUID();
    private final JdbcTemplate db;
    private final WorkerSettings settings;
    private final ExecutionSettings execution;

    WorkerRegistry(JdbcTemplate db, WorkerSettings settings, ExecutionSettings execution) {
        this.db = db;
        this.settings = settings;
        this.execution = execution;
    }

    UUID id() {
        return id;
    }

    public void register() {
        db.update("""
                INSERT INTO workers(id,instance_name,status,concurrency) VALUES (?,?,'ACTIVE',?)
                ON CONFLICT(id) DO NOTHING
                """, id, settings.name(), execution.threads());
    }

    void heartbeat(int active) {
        db.update("""
                UPDATE workers SET active_slots=?,last_heartbeat_at=clock_timestamp()
                WHERE id=? AND status<>'STOPPED'
                """, active, id);
    }

    void draining(int active) {
        db.update("""
                UPDATE workers SET status='DRAINING',draining_at=clock_timestamp(),
                    active_slots=?,last_heartbeat_at=clock_timestamp() WHERE id=? AND status='ACTIVE'
                """, active, id);
    }

    void stopped() {
        db.update("""
                UPDATE workers SET status='STOPPED',active_slots=0,last_heartbeat_at=clock_timestamp(),
                    draining_at=coalesce(draining_at,clock_timestamp()) WHERE id=?
                """, id);
    }

    Page<View> list(Health health, int offset, int limit) {
        Page.check(offset, limit);
        String query = """
                FROM (SELECT *,CASE WHEN status='STOPPED' THEN status
                    WHEN last_heartbeat_at <= statement_timestamp()-? * interval '1 second' THEN 'STALE'
                    ELSE status END AS health FROM workers) w
                WHERE (?::text IS NULL OR health=?)
                """;
        String filter = health == null ? null : health.name();
        int stale = 3 * settings.heartbeatSeconds();
        var rows = db.query("SELECT * " + query + " ORDER BY created_at DESC,id DESC LIMIT ? OFFSET ?", (r, i) -> {
            var draining = r.getTimestamp("draining_at");
            return new View(r.getObject("id", UUID.class), r.getString("instance_name"),
                    Health.valueOf(r.getString("health")), r.getTimestamp("created_at").toInstant(),
                    r.getTimestamp("last_heartbeat_at").toInstant(), r.getObject("concurrency", Integer.class),
                    r.getInt("active_slots"), draining == null ? null : draining.toInstant());
        }, stale, filter, filter, limit, offset);
        return new Page<>(rows, offset, limit,
                db.queryForObject("SELECT count(*) " + query, Long.class, stale, filter, filter));
    }
}
