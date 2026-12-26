package com.taskforge.jobs;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.concurrent.*;

import com.taskforge.config.RuntimeProperties;
import com.taskforge.config.Telemetry;
import io.micrometer.core.instrument.Metrics;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class Scheduler {
    private final JdbcTemplate db;
    private final JobService jobs;
    private final TransactionTemplate tx;
    private final SchedulerSettings settings;
    private final RuntimeProperties runtime;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("scheduler").factory());

    Scheduler(JdbcTemplate db, JobService jobs, TransactionTemplate tx,
              SchedulerSettings settings, RuntimeProperties runtime) {
        this.db = db;
        this.jobs = jobs;
        this.tx = tx;
        this.settings = settings;
        this.runtime = runtime;
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        if (runtime.role() == RuntimeProperties.Role.ALL_IN_ONE || runtime.role() == RuntimeProperties.Role.SCHEDULER) {
            timer.scheduleWithFixedDelay(this::poll, 0, settings.pollMillis(), TimeUnit.MILLISECONDS);
        }
    }

    @PreDestroy
    void stop() {
        timer.shutdownNow();
    }

    void poll() {
        try {
            promote();
            promoteRetries();
            for (int i = 0; i < settings.batchSize() && !timer.isShutdown(); i++) {
                if (!tx.execute(status -> fireOne())) break;
            }
        } catch (RuntimeException e) {
            LoggerFactory.getLogger(getClass()).error("Scheduling transaction failed ({})", e.getClass().getSimpleName());
        }
    }

    private void promote() {
        db.query("""
                WITH due AS (
                    SELECT id,scheduled_at due_at FROM jobs WHERE state='SCHEDULED' AND scheduled_at <= statement_timestamp()
                    ORDER BY scheduled_at,id LIMIT ? FOR UPDATE SKIP LOCKED
                )
                UPDATE jobs j SET state='QUEUED', queued_at=statement_timestamp()
                FROM due WHERE j.id=due.id AND j.state='SCHEDULED'
                RETURNING extract(epoch FROM j.queued_at-due.due_at)*1000000
                """, (org.springframework.jdbc.core.RowCallbackHandler) row ->
                Metrics.timer("taskforge.schedule.delay").record(row.getLong(1), TimeUnit.MICROSECONDS),
                settings.batchSize());
    }

    private void promoteRetries() {
        db.query("""
                WITH due AS (
                    SELECT id,retry_at due_at FROM jobs WHERE state='RETRY_PENDING' AND retry_at<=statement_timestamp()
                    ORDER BY retry_at,id LIMIT ? FOR UPDATE SKIP LOCKED
                )
                UPDATE jobs j SET state='QUEUED',queued_at=statement_timestamp(),retry_at=NULL
                FROM due WHERE j.id=due.id AND j.state='RETRY_PENDING'
                RETURNING extract(epoch FROM j.queued_at-due.due_at)*1000000
                """, (org.springframework.jdbc.core.RowCallbackHandler) row ->
                Metrics.timer("taskforge.schedule.delay").record(row.getLong(1), TimeUnit.MICROSECONDS),
                settings.batchSize());
    }

    private record Due(long id, long owner, String cron, String zone, Instant fire, Instant now) {}

    private boolean fireOne() {
        var rows = db.query("""
                SELECT id,user_id,cron,zone,next_fire_at,statement_timestamp() FROM schedules
                WHERE state='ENABLED' AND next_check_at <= statement_timestamp()
                ORDER BY next_check_at,id LIMIT 1 FOR UPDATE SKIP LOCKED
                """, (r, i) -> new Due(r.getLong(1), r.getLong(2), r.getString(3), r.getString(4),
                r.getTimestamp(5).toInstant(), r.getTimestamp(6).toInstant()));
        if (rows.isEmpty()) return false;
        var due = rows.getFirst();
        Telemetry.committed(() -> Metrics.timer("taskforge.cron.delay")
                .record(java.time.Duration.between(due.fire(), due.now())));
        // A fresh statement sees any child committed by the previous schedule lock holder.
        boolean active = db.queryForObject("""
                SELECT EXISTS (SELECT FROM jobs WHERE schedule_id=?
                    AND state IN ('SCHEDULED','QUEUED','RUNNING','RETRY_PENDING'))
                """, Boolean.class, due.id());
        boolean late = settings.isMisfire(due.fire(), due.now());
        var timing = CronTiming.parse(due.cron(), due.zone());
        Instant next = timing.next(late ? due.now() : due.fire());
        if (active) {
            event(due, "SKIPPED", "OVERLAP", late ? due.now() : due.fire());
        } else if (!jobs.reserveOccurrence(due.owner())) {
            event(due, "DEFERRED", "JOB_QUOTA", due.fire());
            db.update("UPDATE schedules SET next_check_at=statement_timestamp()+interval '5 seconds' WHERE id=?", due.id());
            return true;
        } else {
            db.update("""
                    INSERT INTO jobs(user_id,type,priority,payload,timeout_seconds,max_attempts,
                                     state,queued_at,schedule_id,occurrence_at)
                    SELECT user_id,type,priority,payload,timeout_seconds,max_attempts,
                           'QUEUED',statement_timestamp(),id,next_fire_at FROM schedules WHERE id=?
                    """, due.id());
            if (late) event(due, "COALESCED", "MISFIRE", due.now());
        }
        db.update("UPDATE schedules SET next_fire_at=?, next_check_at=? WHERE id=?",
                Timestamp.from(next), Timestamp.from(next), due.id());
        return true;
    }

    private void event(Due due, String kind, String reason, Instant end) {
        Telemetry.committed(() -> Metrics.counter("taskforge.schedule.events", "kind", kind).increment());
        db.update("""
                INSERT INTO schedule_events(schedule_id,kind,reason,occurrence_at,range_end)
                VALUES (?,?,?,?,?)
                """, due.id(), kind, reason, Timestamp.from(due.fire()), Timestamp.from(end));
    }
}
