package com.taskforge.dispatch;

import java.util.Map;

import com.taskforge.api.JobLog;
import com.taskforge.config.Telemetry;
import io.micrometer.core.instrument.Metrics;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class Reconciliation {
    private final JdbcTemplate db;
    private final DispatchSettings settings;
    private final TransactionTemplate tx;

    Reconciliation(JdbcTemplate db, DispatchSettings settings, TransactionTemplate tx) {
        this.db = db;
        this.settings = settings;
        this.tx = tx;
    }

    record Evidence(long id, long version, Integer partition, Long offset) {}

    private static final RowMapper<Evidence> EVIDENCE = (r, i) ->
            new Evidence(r.getLong(1), r.getLong(2), r.getObject(3, Integer.class), r.getObject(4, Long.class));

    private static final String DUE = """
            SELECT id,dispatch_version,published_partition,published_offset FROM jobs
            WHERE state='QUEUED' AND next_reconcile_at<=statement_timestamp()-? * interval '1 second'
            """;

    void scan(Broker broker) {
        // Skip contended jobs before applying the batch limit. This autocommit statement
        // releases its locks before broker I/O. Recheck the evidence in a fresh transaction.
        var rows = db.query(DUE + " ORDER BY next_reconcile_at,id LIMIT ? FOR UPDATE SKIP LOCKED", EVIDENCE,
                settings.graceSeconds(), settings.batchSize());
        Map<Integer, Long> boundaries = Map.of();
        if (rows.stream().anyMatch(row -> row.offset() != null)) {
            try {
                boundaries = broker.boundaries();
            } catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                LoggerFactory.getLogger(getClass()).warn("Delivery evidence unavailable, deferring checks");
            }
        }
        for (var row : rows) recheck(row, boundaries);
    }

    void recheck(Evidence row, Map<Integer, Long> boundaries) {
        tx.executeWithoutResult(status -> {
            var current = db.query(DUE + " AND id=? FOR UPDATE SKIP LOCKED", EVIDENCE,
                    settings.graceSeconds(), row.id());
            if (current.isEmpty() || !row.equals(current.getFirst())) return;
            var intent = db.queryForList("SELECT status FROM outbox_events WHERE job_id=? AND dispatch_version=?",
                    String.class, row.id(), row.version());
            boolean repair = row.offset() == null ? intent.isEmpty()
                    : (intent.isEmpty() || intent.contains("PUBLISHED"))
                    && row.offset() < boundaries.getOrDefault(row.partition(), -1L);
            if (repair) {
                Telemetry.committed(() -> {
                    Metrics.counter("taskforge.repairs").increment();
                    JobLog.event(row.id(), "dispatch repaired");
                });
                db.update("""
                        UPDATE jobs SET dispatch_version=dispatch_version+1,repair_count=repair_count+1,
                            next_reconcile_at=statement_timestamp() +
                              (power(2,least(6,repair_count+1))-1)*? * interval '1 second'
                        WHERE id=?
                        """, settings.graceSeconds(), row.id());
            } else {
                db.update("UPDATE jobs SET next_reconcile_at=statement_timestamp() WHERE id=?", row.id());
            }
        });
    }
}
