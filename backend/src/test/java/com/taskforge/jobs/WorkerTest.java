package com.taskforge.jobs;

import java.util.concurrent.*;

import com.taskforge.PostgresTest;
import org.junit.jupiter.api.*;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static com.taskforge.jobs.ExecutionStore.Failure.*;
import static org.assertj.core.api.Assertions.*;

class WorkerTest extends PostgresTest {
    private JdbcTemplate db;
    private JobService jobs;
    private ExecutionStore store;
    private WorkerRegistry registry;
    private Scheduler scheduler;
    private long owner;

    @BeforeEach
    void setup() {
        db = application.getBean(JdbcTemplate.class);
        jobs = application.getBean(JobService.class);
        store = application.getBean(ExecutionStore.class);
        scheduler = application.getBean(Scheduler.class);
        registry = application.getBean(WorkerRegistry.class);
        db.execute("TRUNCATE workers CASCADE");
        db.update("UPDATE job_capacity SET active_count=0");
        owner = db.queryForObject("SELECT id FROM users WHERE role='ADMIN'", Long.class);
        registry.register();
    }

    private long submit(int attempts) {
        String body = """
                {"type":"DEMO_TASK","payload":{"durationMs":0},"timeoutSeconds":90,"maxAttempts":%d}
                """.formatted(attempts);
        var request = Submission.parse(application.getBean(JsonMapper.class).readTree(body));
        return Long.parseLong(jobs.submit(owner, request, null).job().id());
    }

    private int count(String table) {
        return db.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    private void capacity(int n) {
        assertThat(db.queryForList("SELECT active_count FROM job_capacity", Integer.class)).containsOnly(n);
    }

    private void expire() {
        db.update("UPDATE jobs SET lease_until=clock_timestamp()-interval '1 second' WHERE state='RUNNING'");
    }

    @Test
    void identityHealthAndLeaseAuthorityAreIndependent() {
        var claim = store.claim(submit(3), 1).orElseThrow();
        assertThat(count("jobs WHERE lease_until=started_at+interval '30 seconds'")).isOne();
        db.update("UPDATE workers SET last_heartbeat_at=now()-interval '40 seconds'");
        assertThat(registry.list(WorkerRegistry.Health.STALE, 0, 20).total()).isOne();
        db.update("UPDATE jobs SET lease_until=clock_timestamp()+interval '2 seconds'");
        assertThat(store.renew(claim)).isTrue();
        assertThat(count("jobs WHERE lease_until>clock_timestamp()+interval '20 seconds'")).isOne();
        assertThat(store.recoverOne()).isFalse();
        registry.heartbeat(1);
        assertThat(registry.list(WorkerRegistry.Health.ACTIVE, 0, 20).items().getFirst().activeSlots()).isOne();
        registry.draining(1);
        registry.heartbeat(1);
        assertThat(registry.list(WorkerRegistry.Health.DRAINING, 0, 20).total()).isOne();
        assertThat(store.renew(claim)).isTrue();
        expire();
        assertThat(store.renew(claim)).isFalse();
        assertThatThrownBy(() -> store.finish(claim, "{}", null)).isInstanceOf(ExecutionStore.Expired.class);
        assertThatThrownBy(() -> store.finish(claim, null, HANDLER_FAILED)).isInstanceOf(ExecutionStore.Expired.class);
        assertThat(count("job_results")).isZero();
        capacity(1);
        registry.stopped();
        registry.heartbeat(1);
        assertThat(registry.list(WorkerRegistry.Health.STOPPED, 0, 20).total()).isOne();
    }

    @Test
    void abandonedAttemptHasOneWinnerAndStaleWorkerCannotAffectTakeover() throws Exception {
        long id = submit(2);
        var old = store.claim(id, 1).orElseThrow();
        expire();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var gate = new CyclicBarrier(5);
            var calls = java.util.stream.IntStream.range(0, 5).mapToObj(i -> pool.submit(() -> {
                gate.await();
                return store.recoverOne();
            })).toList();
            int winners = 0;
            for (var call : calls) if (call.get(10, TimeUnit.SECONDS)) winners++;
            assertThat(winners).isOne();
        }
        assertThat(count("job_attempts WHERE outcome='ABANDONED'")).isOne();
        assertThat(count("""
                jobs j JOIN job_attempts a ON j.id=a.job_id
                WHERE j.retry_at=a.finished_at+interval '5 seconds' AND j.attempt_count=1
                AND j.worker_id IS NULL AND j.lease_until IS NULL AND j.deadline_at IS NULL
                """)).isOne();
        capacity(1);
        scheduler.poll();
        assertThat(count("outbox_events")).isOne();
        assertThat(store.claim(id, 1)).isEmpty();
        db.update("UPDATE jobs SET retry_at=now()");
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(scheduler::poll);
            var b = pool.submit(scheduler::poll);
            a.get();
            b.get();
        }
        assertThat(count("outbox_events")).isEqualTo(2);
        assertThat(store.claim(id, 1)).isEmpty();
        var settings = application.getBean(WorkerSettings.class);
        var peer = new WorkerRegistry(db, settings, application.getBean(ExecutionSettings.class));
        peer.register();
        assertThat(peer.id()).isNotEqualTo(registry.id());
        var other = new ExecutionStore(application.getBean(JdbcClient.class), jobs, peer, settings);
        var tx = application.getBean(TransactionTemplate.class);
        var next = tx.execute(status -> other.claim(id, 2).orElseThrow());
        assertThat(next.version()).isGreaterThan(old.version());
        assertThat(next.number()).isEqualTo(2);
        var meters = application.getBean(io.micrometer.core.instrument.MeterRegistry.class);
        var stale = meters.counter("taskforge.stale.writes");
        double before = stale.count();
        assertThat(store.renew(old)).isFalse();
        assertThat(store.renew(next)).isFalse();
        assertThat(store.finish(old, "{}", null)).isFalse();
        assertThat(store.finish(next, null, HANDLER_FAILED)).isFalse();
        assertThat(stale.count()).isEqualTo(before + 4);
        tx.executeWithoutResult(status -> assertThat(other.finish(next, "{}", null)).isTrue());
        assertThat(count("job_results")).isOne();
        assertThat(count("job_attempts")).isEqualTo(2);
        meters.find("taskforge.execution").timers().forEach(timer ->
                assertThat(timer.getId().getTags()).allMatch(tag ->
                        java.util.Set.of("handler", "outcome", "role").contains(tag.getKey())));
        capacity(0);
    }

    @Test
    void retryExhaustionAndReplayPreserveOriginalHistory() {
        long id = submit(3);
        for (int n = 1; n <= 3; n++) {
            var claim = store.claim(id, n).orElseThrow();
            assertThat(store.finish(claim, null, TRANSIENT_FAILURE)).isTrue();
            if (n < 3) {
                assertThat(count("jobs WHERE state='RETRY_PENDING' AND finished_at IS NULL")).isOne();
                capacity(1);
                db.update("UPDATE jobs SET retry_at=statement_timestamp()");
                scheduler.poll();
            }
        }
        assertThat(count("jobs WHERE state='FAILED' AND attempt_count=3 AND retry_at IS NULL")).isOne();
        assertThat(count("job_attempts WHERE outcome='FAILED'")).isEqualTo(3);
        assertThat(count("outbox_events")).isEqualTo(3);
        capacity(0);
        var replay = jobs.replay(id, owner);
        assertThat(replay.replayOfJobId()).isEqualTo(Long.toString(id));
        assertThat(count("outbox_events")).isEqualTo(4);
        assertThat(count("jobs WHERE state='FAILED'")).isOne();
        capacity(1);
    }

    @Test
    void permanentPayloadFailureAndExpiredDeadlineUseDifferentPolicies() {
        long id = submit(3);
        db.update("UPDATE jobs SET payload='{}'");
        application.getBean(ExecutionEngine.class).execute(store.claim(id, 1).orElseThrow());
        assertThat(jobs.detail(id, owner).failureCode()).isEqualTo("HANDLER_FAILED");
        assertThat(jobs.detail(id, owner).state()).isEqualTo(Job.State.FAILED);
        long timed = submit(2);
        store.claim(timed, 1).orElseThrow();
        db.update("UPDATE jobs SET deadline_at=now(),lease_until=now() WHERE id=?", timed);
        assertThat(store.recoverOne()).isTrue();
        assertThat(jobs.detail(timed, owner).state()).isEqualTo(Job.State.RETRY_PENDING);
        assertThat(jobs.attempts(timed, owner, 0, 10).items().getFirst().outcome()).isEqualTo("TIMED_OUT");
        jobs.cancel(timed, owner);
        scheduler.poll();
        assertThat(count("outbox_events")).isEqualTo(2);
        capacity(0);
    }

    @Test
    void abandonedLastAttemptReleasesExactlyOnceAfterRollback() {
        store.claim(submit(1), 1).orElseThrow();
        expire();
        db.execute("ALTER TABLE jobs ADD CONSTRAINT fail_recovery CHECK (state<>'FAILED')");
        try {
            assertThatThrownBy(store::recoverOne).isInstanceOf(DataAccessException.class);
            assertThat(count("job_attempts WHERE outcome='RUNNING'")).isOne();
            capacity(1);
        } finally {
            db.execute("ALTER TABLE jobs DROP CONSTRAINT fail_recovery");
        }
        assertThat(store.recoverOne()).isTrue();
        assertThat(store.recoverOne()).isFalse();
        assertThat(count("jobs WHERE state='FAILED' AND failure_code='ABANDONED'")).isOne();
        capacity(0);
    }

    @Test
    void lostDatabaseSessionRollsBackSettlementAndAllowsRecovery() throws Exception {
        var claim = store.claim(submit(3), 1).orElseThrow();
        try (var pool = Executors.newSingleThreadExecutor();
             var connection = db.getDataSource().getConnection();
             var statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute("SELECT * FROM job_capacity WHERE user_id IS NULL FOR UPDATE");
            var blocked = pool.submit(() -> store.finish(claim, "{}", null));
            boolean terminated = false;
            try {
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                while (!terminated && System.nanoTime() < end) {
                    try (var rows = statement.executeQuery("""
                            SELECT pg_terminate_backend(pid) FROM pg_stat_activity
                            WHERE datname=current_database() AND pg_backend_pid()=ANY(pg_blocking_pids(pid))
                            """)) {
                        terminated = rows.next() && rows.getBoolean(1);
                    }
                    if (!terminated) Thread.sleep(20);
                }
            } finally {
                connection.rollback();
            }
            assertThat(terminated).isTrue();
            assertThatThrownBy(blocked::get).isInstanceOf(ExecutionException.class);
        }
        assertThat(count("job_results")).isZero();
        assertThat(count("job_attempts WHERE outcome='RUNNING'")).isOne();
        capacity(1);
        expire();
        assertThat(store.recoverOne()).isTrue();
        assertThat(count("jobs WHERE state='RETRY_PENDING'")).isOne();
        capacity(1);
    }

    @Test
    void drainingSaturatedWorkerKeepsBothHeartbeatsUntilHandlerExit() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var handler = new Handlers(application.getBean(JsonMapper.class)) {
            @Override String execute(ExecutionStore.Claim claim) throws InterruptedException {
                entered.countDown();
                release.await();
                return "{}";
            }
        };
        var engine = new ExecutionEngine(new ExecutionSettings(1, 10, 5), store, handler);
        var lifecycle = new WorkerLifecycle(registry, engine, new WorkerSettings("test", 1, 30, 5, 10),
                new com.taskforge.config.RuntimeProperties(com.taskforge.config.RuntimeProperties.Role.WORKER),
                application.getBean(ExecutionSettings.class), application.getBean(io.micrometer.core.instrument.MeterRegistry.class));
        lifecycle.start();
        try {
            long id = submit(2);
            engine.dispatch(id, 1);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(engine.available()).isFalse();
            lifecycle.drain();
            assertThat(engine.dispatch(id, 1)).isEqualTo(com.taskforge.dispatch.DispatchTarget.Outcome.BUSY);
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (System.nanoTime() < end) {
                if (count("workers WHERE status='DRAINING' AND last_heartbeat_at>draining_at AND active_slots=1")==1
                        && count("jobs WHERE lease_until>started_at+interval '30 seconds'")==1) break;
                Thread.sleep(20);
            }
            assertThat(count("workers WHERE status='DRAINING' AND last_heartbeat_at>draining_at AND active_slots=1")).isOne();
            assertThat(count("jobs WHERE lease_until>started_at+interval '30 seconds'")).isOne();
        } finally {
            release.countDown();
            lifecycle.stop();
        }
        assertThat(count("workers WHERE status='STOPPED' AND active_slots=0")).isOne();
        assertThat(count("job_results")).isOne();
        capacity(0);
    }

    @Test
    void timeoutAndRecoveryShareOneClosureEvenWithLateSuccess() throws Exception {
        var claim = store.claim(submit(2), 1).orElseThrow();
        db.update("""
                UPDATE jobs SET deadline_at=statement_timestamp(),lease_until=statement_timestamp()
                WHERE id=?
                """, claim.id());
        try (var pool = Executors.newFixedThreadPool(3)) {
            var gate = new CyclicBarrier(3);
            var timeout = pool.submit(() -> { gate.await(); return store.finish(claim, null, TIMED_OUT); });
            var recovery = pool.submit(() -> { gate.await(); return store.recoverOne(); });
            var late = pool.submit(() -> {
                gate.await();
                try { return store.finish(claim, "{}", null); }
                catch (ExecutionStore.Expired e) { return false; }
            });
            assertThat(late.get()).isFalse();
            assertThat(timeout.get() ^ recovery.get()).isTrue();
        }
        assertThat(count("job_attempts WHERE outcome='TIMED_OUT'")).isOne();
        assertThat(count("jobs WHERE state='RETRY_PENDING' AND attempt_count=1 AND worker_id IS NULL")).isOne();
        assertThat(count("job_results")).isZero();
        capacity(1);
    }

    @Test
    void completionHeartbeatAndRecoverySerialize() throws Exception {
        try (var pool = Executors.newFixedThreadPool(3)) {
            for (int i = 0; i < 8; i++) {
                var claim = store.claim(submit(1), 1).orElseThrow();
                boolean expired = i % 2 == 0;
                if (expired) expire();
                var gate = new CyclicBarrier(3);
                var beat = pool.submit(() -> { gate.await(); return store.renew(claim); });
                var recovery = pool.submit(() -> { gate.await(); return store.recoverOne(); });
                var finish = pool.submit(() -> {
                    gate.await();
                    try { return store.finish(claim, "{}", null); }
                    catch (ExecutionStore.Expired e) { return false; }
                });
                if (expired) assertThat(beat.get()).isFalse();
                else beat.get();
                assertThat(finish.get()).isEqualTo(!expired);
                recovery.get();
                if (expired) store.recoverOne(); // Another transaction may have held the skipped lock.
                capacity(0);
            }
        }
        assertThat(count("job_results")).isEqualTo(4);
        assertThat(count("job_attempts WHERE outcome='ABANDONED'")).isEqualTo(4);
    }
}
