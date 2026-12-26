package com.taskforge.dispatch;

import java.util.*;
import java.util.concurrent.*;

import com.taskforge.PostgresTest;
import org.junit.jupiter.api.*;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.*;

class OutboxTest extends PostgresTest {
    private JdbcTemplate db;
    private Outbox outbox;
    private Reconciliation reconciliation;
    private DispatchTarget target;
    private long id;

    @BeforeEach
    void seed() {
        db = application.getBean(JdbcTemplate.class);
        application.getBean(com.taskforge.jobs.WorkerRegistry.class).register();
        outbox = application.getBean(Outbox.class);
        target = application.getBean(DispatchTarget.class);
        reconciliation = application.getBean(Reconciliation.class);
        db.execute("TRUNCATE jobs CASCADE");
        db.update("UPDATE job_capacity SET active_count=1");
        id = db.queryForObject("""
                INSERT INTO jobs(user_id,type,priority,state,payload,queued_at,max_attempts,timeout_seconds)
                SELECT id,'DEMO_TASK','NORMAL','QUEUED','{"durationMs":0}',now(),3,30 FROM users RETURNING id
                """, Long.class);
    }

    @Test
    void competingPublishersAndExpiredToken() throws Exception {
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var gate = new CyclicBarrier(8);
            var calls = java.util.stream.IntStream.range(0, 8).mapToObj(i -> pool.submit(() -> {
                gate.await();
                return outbox.claim("NORMAL");
            })).toList();
            List<Outbox.Claim> winners = new ArrayList<>();
            for (var call : calls) {
                var claim = call.get(10, TimeUnit.SECONDS);
                if (claim != null) winners.add(claim);
            }
            assertThat(winners).hasSize(1);
            var first = winners.getFirst();
            db.update("UPDATE outbox_events SET claim_until=now()-interval '1 second'");
            assertThat(outbox.published(first, 0, 2)).isFalse();
            assertThat(outbox.failed(first)).isFalse();
            outbox.maintain();
            var second = outbox.claim("NORMAL");
            assertThat(second.event()).isEqualTo(first.event());
            assertThat(second.token()).isNotEqualTo(first.token());
            assertThat(outbox.failed(first)).isFalse();
            assertThat(outbox.published(second, 2, 3)).isTrue();
            assertThat(outbox.claim("NORMAL")).isNull();
        }
    }

    @Test
    void lateReceiptCannotOverwriteNewerDispatchEvidence() {
        var first = outbox.claim("NORMAL");
        db.update("UPDATE jobs SET dispatch_version=dispatch_version+1 WHERE id=?", id);
        var replacement = outbox.claim("NORMAL");
        assertThat(outbox.published(replacement, 2, 200)).isTrue();
        assertThat(outbox.published(first, 1, 100)).isTrue();
        assertThat(outbox.published(first, 1, 101)).isFalse();
        assertThat(db.queryForObject("SELECT published_offset FROM jobs", Long.class)).isEqualTo(200);
        assertThat(db.queryForObject("SELECT count(*) FROM outbox_events WHERE status='PUBLISHED'",
                Integer.class)).isEqualTo(2);
    }

    @Test
    void receiptRechecksExpiryAfterWaitingForTheEventLock() throws Exception {
        var claim = outbox.claim("NORMAL");
        try (var pool = Executors.newVirtualThreadPerTaskExecutor();
             var connection = db.getDataSource().getConnection();
             var statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute("SELECT id FROM outbox_events FOR UPDATE");
            var pending = pool.submit(() -> outbox.published(claim, 1, 100));
            try {
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (true) {
                    try (var rows = statement.executeQuery("""
                            SELECT EXISTS (SELECT FROM pg_stat_activity
                                WHERE pg_backend_pid()=ANY(pg_blocking_pids(pid)))
                            """)) {
                        rows.next();
                        if (rows.getBoolean(1)) break;
                    }
                    assertThat(System.nanoTime()).isLessThan(end);
                    Thread.sleep(10);
                }
                statement.executeUpdate("UPDATE outbox_events SET claim_until=clock_timestamp()-interval '1 second'");
            } finally {
                connection.commit();
            }
            assertThat(pending.get()).isFalse();
            assertThat(db.queryForObject("SELECT status FROM outbox_events", String.class)).isEqualTo("CLAIMED");
            assertThat(db.queryForObject("SELECT published_offset FROM jobs", Long.class)).isNull();
        }
    }

    @Test
    void receiptAndEvidenceRollBackTogether() {
        var claim = outbox.claim("NORMAL");
        db.execute("ALTER TABLE jobs ADD CONSTRAINT block_ack CHECK (published_offset IS NULL)");
        try {
            assertThatThrownBy(() -> outbox.published(claim, 2, 4)).isInstanceOf(DataAccessException.class);
            assertThat(db.queryForObject("SELECT status FROM outbox_events", String.class)).isEqualTo("CLAIMED");
        } finally {
            db.execute("ALTER TABLE jobs DROP CONSTRAINT block_ack");
        }
    }

    private void due() {
        db.update("UPDATE jobs SET next_reconcile_at=now()-interval '1 hour'");
    }

    private long version() {
        return db.queryForObject("SELECT dispatch_version FROM jobs", Long.class);
    }

    @Test
    void repairRequiresProofAndSurvivesCleanup() {
        due();
        var missing = new Reconciliation.Evidence(id, 1, null, null);
        reconciliation.recheck(missing, Map.of());
        assertThat(version()).isOne();
        var claim = outbox.claim("NORMAL");
        assertThat(outbox.published(claim, 3, 8)).isTrue();
        db.update("UPDATE outbox_events SET published_at=now()-interval '8 days'");
        outbox.maintain();
        assertThat(db.queryForObject("SELECT count(*) FROM outbox_events", Integer.class)).isZero();
        due();
        reconciliation.recheck(missing, Map.of());
        var published = new Reconciliation.Evidence(id, 1, 3, 8L);
        reconciliation.recheck(published, Map.of());
        assertThat(version()).isOne();
        due();
        reconciliation.recheck(published, Map.of(3, 8L));
        assertThat(version()).isOne();
        due();
        reconciliation.recheck(published, Map.of(3, 9L));
        assertThat(version()).isEqualTo(2);
        assertThat(db.queryForObject("SELECT next_reconcile_at>now() FROM jobs", Boolean.class)).isTrue();
        assertThat(outbox.claim("NORMAL").event().dispatchVersion()).isEqualTo(2);
        assertThat(target.dispatch(id, 1)).isEqualTo(DispatchTarget.Outcome.RESOLVED);
        assertThat(target.dispatch(id, 3)).isEqualTo(DispatchTarget.Outcome.INVALID);
        assertThat(db.queryForObject("SELECT state FROM jobs", String.class)).isEqualTo("QUEUED");
    }

    @Test
    void missingIntentIsRecreatedOnceAndPendingClaimIsPreserved() {
        db.update("DELETE FROM outbox_events");
        var broker = application.getBean(Broker.class);
        due();
        reconciliation.scan(broker);
        assertThat(version()).isEqualTo(2);
        var claim = outbox.claim("NORMAL");
        assertThat(claim.event().dispatchVersion()).isEqualTo(2);
        due();
        reconciliation.scan(broker);
        assertThat(version()).isEqualTo(2);
        assertThat(outbox.published(claim, 0, 0)).isTrue();
    }

    @Test
    void lockedHeadCannotHideAnotherMissingIntent() throws Exception {
        long next = db.queryForObject("""
                INSERT INTO jobs(user_id,type,priority,state,payload,queued_at,max_attempts,timeout_seconds)
                SELECT user_id,type,priority,state,payload,queued_at,max_attempts,timeout_seconds
                FROM jobs WHERE id=? RETURNING id
                """, Long.class, id);
        db.update("UPDATE job_capacity SET active_count=2");
        db.update("DELETE FROM outbox_events");
        due();
        var one = new Reconciliation(db, new DispatchSettings("localhost:9092", "test", 250, 1, 30, 60),
                application.getBean(org.springframework.transaction.support.TransactionTemplate.class));
        try (var connection = db.getDataSource().getConnection();
             var lock = connection.prepareStatement("SELECT id FROM jobs WHERE id=? FOR UPDATE")) {
            connection.setAutoCommit(false);
            lock.setLong(1, id);
            lock.execute();
            one.scan(application.getBean(Broker.class));
            assertThat(db.queryForList("SELECT job_id FROM outbox_events", Long.class)).containsExactly(next);
            connection.rollback();
        }
        one.scan(application.getBean(Broker.class));
        assertThat(db.queryForList("SELECT job_id FROM outbox_events", Long.class)).containsExactlyInAnyOrder(id, next);
        assertThat(db.queryForList("SELECT active_count FROM job_capacity", Integer.class)).containsOnly(2);
    }

    @Test
    void repairRacesClaimWithoutDuplicateExecution() throws Exception {
        db.update("DELETE FROM outbox_events");
        due();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var gate = new CyclicBarrier(2);
            var repair = pool.submit(() -> {
                gate.await();
                reconciliation.scan(application.getBean(Broker.class));
                return true;
            });
            var claim = pool.submit(() -> { gate.await(); return target.dispatch(id, 1); });
            repair.get();
            assertThat(claim.get()).isEqualTo(DispatchTarget.Outcome.RESOLVED);
            assertThat(target.dispatch(id, version())).isEqualTo(DispatchTarget.Outcome.RESOLVED);
        }
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (db.queryForObject("SELECT count(*) FROM job_results", Integer.class) == 0
                && System.nanoTime() < end) Thread.sleep(10);
        assertThat(db.queryForObject("SELECT count(*) FROM job_attempts", Integer.class)).isOne();
        assertThat(db.queryForObject("SELECT count(*) FROM job_results", Integer.class)).isOne();
        assertThat(db.queryForObject("SELECT sum(active_count) FROM job_capacity", Integer.class)).isZero();
    }

    @Test
    void concurrentCleanupPreservesUnresolvedAndRecentEvents() throws Exception {
        db.update("""
                INSERT INTO jobs(user_id,type,priority,state,payload,queued_at,max_attempts,timeout_seconds)
                SELECT user_id,type,priority,state,payload,queued_at,max_attempts,timeout_seconds
                FROM jobs CROSS JOIN generate_series(1,205)
                """);
        db.update("UPDATE outbox_events SET created_at=now()-interval '10 days'");
        db.update("""
                UPDATE outbox_events SET status='PUBLISHED',published_at=now()-interval '8 days'
                WHERE job_id IN (SELECT id FROM jobs ORDER BY id LIMIT 203)
                """);
        assertThat(outbox.published(outbox.claim("NORMAL"), 0, 1)).isTrue();
        var claim = outbox.claim("NORMAL");
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(outbox::maintain);
            var second = pool.submit(outbox::maintain);
            first.get();
            second.get();
        }
        assertThat(db.queryForObject("SELECT count(*) FROM outbox_events", Integer.class)).isEqualTo(6);
        outbox.maintain();
        assertThat(db.queryForList("SELECT status FROM outbox_events", String.class))
                .containsExactlyInAnyOrder("PUBLISHED", "CLAIMED", "PENDING");
        assertThat(outbox.published(claim, 2, 3)).isTrue();
    }

    @Test
    void stalledPartitionCannotHideMissingOrExpiredDispatchBehindMultipleBatches() {
        db.update("""
                INSERT INTO jobs(user_id,type,priority,state,payload,queued_at,max_attempts,timeout_seconds)
                SELECT user_id,type,priority,state,payload,queued_at,max_attempts,timeout_seconds
                FROM jobs CROSS JOIN generate_series(1,201)
                """);
        db.update("UPDATE outbox_events SET status='PUBLISHED',published_at=now()");
        db.update("UPDATE jobs SET published_at=now(),published_partition=0,published_offset=8");
        db.update("UPDATE jobs SET published_partition=1 WHERE id=(SELECT max(id)-1 FROM jobs)");
        db.update("DELETE FROM outbox_events WHERE job_id=(SELECT max(id) FROM jobs)");
        db.update("""
                UPDATE jobs SET published_at=NULL,published_partition=NULL,published_offset=NULL
                WHERE id=(SELECT max(id) FROM jobs)
                """);
        due();
        var broker = new Broker(application.getBean(DispatchSettings.class),
                application.getBean(tools.jackson.databind.json.JsonMapper.class)) {
            @Override Map<Integer, Long> boundaries() {
                return Map.of(0, 8L, 1, 9L);
            }
        };
        try {
            for (int i = 0; i < 4; i++) reconciliation.scan(broker);
            assertThat(db.queryForObject("SELECT count(*) FROM jobs WHERE dispatch_version=1", Integer.class))
                    .isEqualTo(200);
            assertThat(db.queryForObject("SELECT count(*) FROM outbox_events WHERE status='PENDING'", Integer.class))
                    .isEqualTo(2);
        } finally {
            broker.close();
        }
    }
}
