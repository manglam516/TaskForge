package com.taskforge.dispatch;

import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class Outbox {
    public record Claim(DispatchEvent event, UUID token) {}
    private final UUID owner = UUID.randomUUID();
    private final JdbcTemplate db;
    private final DispatchSettings settings;

    Outbox(JdbcTemplate db, DispatchSettings settings) {
        this.db = db;
        this.settings = settings;
    }

    public Claim claim(String lane) {
        var claims = db.query("""
                WITH candidate AS (
                    SELECT id FROM outbox_events
                    WHERE status='PENDING' AND priority=? AND next_attempt_at<=statement_timestamp()
                    ORDER BY next_attempt_at,job_id LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE outbox_events o SET status='CLAIMED',claim_token=gen_random_uuid(),claim_owner=?,
                    claim_until=clock_timestamp()+? * interval '1 second',publish_attempts=publish_attempts+1
                FROM candidate c WHERE o.id=c.id
                RETURNING o.schema_version,o.id,o.job_id,o.dispatch_version,o.priority,o.queued_at,o.claim_token
                """, (r, i) -> new Claim(new DispatchEvent(r.getInt(1), r.getObject(2, UUID.class),
                        r.getString(3), r.getLong(4), r.getString(5), r.getTimestamp(6).toInstant()),
                        r.getObject(7, UUID.class)), lane, owner, settings.claimSeconds());
        return claims.isEmpty() ? null : claims.getFirst();
    }

    @Transactional(timeout = 5)
    public boolean published(Claim claim, int partition, long offset) {
        var event = claim.event();
        // Match reconciliation's job-first lock order before checking token expiry.
        long id = Long.parseLong(event.jobId());
        // Materialized dependencies force job -> event -> live deadline check. A late
        // receipt may close an old event, but must never overwrite a new generation.
        return Boolean.TRUE.equals(db.queryForObject("""
                WITH locked_job AS MATERIALIZED (
                    SELECT id FROM jobs WHERE id=? FOR UPDATE
                ), locked_event AS MATERIALIZED (
                    SELECT e.id,e.claim_until FROM outbox_events e
                    WHERE e.id=? AND e.status='CLAIMED' AND e.claim_token=?
                      AND e.job_id=(SELECT id FROM locked_job) FOR UPDATE
                ), receipt AS (
                    UPDATE outbox_events e SET status='PUBLISHED',published_at=clock_timestamp(),
                        last_error_code=NULL,claim_token=NULL,claim_owner=NULL,claim_until=NULL
                    FROM locked_event l WHERE e.id=l.id AND l.claim_until>clock_timestamp()
                    RETURNING e.job_id,e.dispatch_version,e.published_at
                ), evidence AS (
                    UPDATE jobs j SET published_partition=?,published_offset=?,published_at=r.published_at
                    FROM receipt r WHERE j.id=r.job_id AND j.dispatch_version=r.dispatch_version
                )
                SELECT EXISTS (SELECT FROM receipt)
                """, Boolean.class, id, event.eventId(), claim.token(), partition, offset));
    }

    // Re-evaluate the deadline after any row-lock wait, even when a locker made no changes.
    private boolean lockClaim(Claim claim) {
        return !db.queryForList("""
                SELECT id FROM outbox_events WHERE id=? AND status='CLAIMED' AND claim_token=? FOR UPDATE
                """, UUID.class, claim.event().eventId(), claim.token()).isEmpty();
    }

    @Transactional(timeout = 5)
    public boolean failed(Claim claim) {
        if (!lockClaim(claim)) return false;
        return db.update("""
                UPDATE outbox_events SET status='PENDING',claim_token=NULL,claim_owner=NULL,claim_until=NULL,
                    last_error_code='PUBLISH_FAILED',
                    next_attempt_at=clock_timestamp()+least(60, power(2,least(6,publish_attempts-1))) * interval '1 second'
                WHERE id=? AND status='CLAIMED' AND claim_token=? AND claim_until>clock_timestamp()
                """, claim.event().eventId(), claim.token()) == 1;
    }

    public void maintain() {
        db.update("""
                UPDATE outbox_events SET status='PENDING',claim_owner=NULL,claim_token=NULL,claim_until=NULL,
                    last_error_code='CLAIM_EXPIRED',next_attempt_at=statement_timestamp()
                WHERE id IN (SELECT id FROM outbox_events WHERE status='CLAIMED' AND claim_until<=statement_timestamp()
                             ORDER BY claim_until,id LIMIT ? FOR UPDATE SKIP LOCKED)
                """, settings.batchSize());
        db.update("""
                DELETE FROM outbox_events WHERE id IN (
                    SELECT id FROM outbox_events WHERE status='PUBLISHED'
                    AND published_at < statement_timestamp()-interval '7 days'
                    ORDER BY published_at,id LIMIT ? FOR UPDATE SKIP LOCKED)
                """, settings.batchSize());
    }
}
