package com.taskforge.jobs;

import java.util.List;
import java.util.concurrent.*;

import com.taskforge.PostgresTest;
import com.taskforge.api.Problem;
import com.taskforge.dispatch.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.*;

class ExecutionTest extends PostgresTest {
    private JdbcTemplate db;
    private JobService jobs;
    private ExecutionStore store;
    private ExecutionEngine engine;
    private JsonMapper mapper;
    private long owner;
    private static final String DEMO = """
            {"type":"DEMO_TASK","payload":{"durationMs":0}}
            """;

    @BeforeEach
    void setup() {
        db = application.getBean(JdbcTemplate.class);
        application.getBean(com.taskforge.jobs.WorkerRegistry.class).register();
        jobs = application.getBean(JobService.class);
        store = application.getBean(ExecutionStore.class);
        mapper = application.getBean(JsonMapper.class);
        owner = db.queryForObject("SELECT id FROM users WHERE role='ADMIN'", Long.class);
        db.execute("TRUNCATE jobs CASCADE");
        db.update("UPDATE job_capacity SET active_count=0");
        engine = engine(application.getBean(Handlers.class));
    }

    private ExecutionEngine engine(Handlers handlers) {
        return new ExecutionEngine(new ExecutionSettings(1, 10, 1),
                store, handlers);
    }

    private ScheduledExecutorService delivery;

    // In-process transport fixture for deterministic executor tests. Production only consumes Kafka.
    private void startDelivery() {
        var rotation = new PriorityRotation();
        var outbox = application.getBean(Outbox.class);
        delivery = Executors.newSingleThreadScheduledExecutor();
        delivery.scheduleWithFixedDelay(() -> {
            if (!engine.available()) return;
            var claim = rotation.next(outbox);
            if (claim == null) return;
            var event = claim.event();
            engine.dispatch(Long.parseLong(event.jobId()), event.dispatchVersion());
        }, 0, 10, TimeUnit.MILLISECONDS);
    }

    @AfterEach
    void stopEngine() throws Exception {
        if (delivery != null) delivery.close();
        engine.stop();
    }

    private long submit(String body) {
        return Long.parseLong(jobs.submit(owner, Submission.parse(mapper.readTree(body)), null).job().id());
    }

    private void capacity(int expected) {
        assertThat(db.queryForList("SELECT active_count FROM job_capacity", Integer.class))
                .containsExactly(expected, expected);
    }

    private void awaitState(long id, Job.State state) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < end && jobs.detail(id, owner).state() != state) Thread.sleep(20);
        assertThat(jobs.detail(id, owner).state()).isEqualTo(state);
    }

    @Test
    void dispatchesAllHandlersAndLeavesPastSchedulesAlone() throws Exception {
        long scheduled = submit(DEMO.replace("\"payload\"", """
                "timing":{"mode":"TIMESTAMP","at":"2020-01-01T00:00:00Z"},"payload"
                """));
        startDelivery();
        for (String input : List.of(
                """
                {"type":"REPORT_GENERATION","payload":{"rows":[{"amount":0.1},{"amount":0.2}]}}
                """,
                """
                {"type":"CSV_PROCESSING","payload":{"csv":"a,b\\n1,\\n2,3"}}
                """,
                """
                {"type":"NOTIFICATION","payload":{"recipient":"demo","message":"private"}}
                """, DEMO)) {
            long id = submit(input);
            awaitState(id, Job.State.COMPLETED);
            var result = jobs.result(id, owner).result();
            switch (jobs.detail(id, owner).type()) {
                case REPORT_GENERATION -> assertThat(result.get("total").decimalValue()).isEqualByComparingTo("0.3");
                case CSV_PROCESSING -> assertThat(result.get("nonEmptyByColumn").toString()).isEqualTo("[2,1]");
                case NOTIFICATION -> assertThat(result.toString()).contains("SIMULATED").doesNotContain("private");
                case DEMO_TASK -> assertThat(result.get("elapsedMs").asLong()).isNotNegative();
            }
            capacity(1);
        }
        assertThat(jobs.detail(scheduled, owner).state()).isEqualTo(Job.State.SCHEDULED);
        assertThat(jobs.attempts(scheduled, owner, 0, 10).total()).isZero();
    }

    @Test
    void competingClaimsAndDuplicateCompletionsHaveOneWinner() throws Exception {
        long id = submit(DEMO);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var gate = new CyclicBarrier(8);
            var calls = java.util.stream.IntStream.range(0, 8).mapToObj(i -> pool.submit(() -> {
                gate.await();
                return store.claim(id, 1);
            })).toList();
            var winners = new java.util.ArrayList<ExecutionStore.Claim>();
            for (var call : calls) call.get(10, TimeUnit.SECONDS).ifPresent(winners::add);
            assertThat(winners).hasSize(1);
            capacity(1);
            var claim = winners.getFirst();
            var one = pool.submit(() -> store.finish(claim, "{}", null));
            var two = pool.submit(() -> store.finish(claim, "{}", null));
            assertThat(List.of(one.get(), two.get())).containsExactlyInAnyOrder(true, false);
        }
        assertThat(jobs.attempts(id, owner, 0, 10).total()).isOne();
        assertThat(db.queryForObject("SELECT count(*) FROM job_results", Integer.class)).isOne();
        capacity(0);
    }

    @Test
    void cancellationRacesClaim() throws Exception {
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 12; i++) {
                long id = submit(DEMO);
                var gate = new CyclicBarrier(2);
                var claim = pool.submit(() -> { gate.await(); return store.claim(id, 1); });
                gate.await();
                try {
                    jobs.cancel(id, owner);
                    assertThat(claim.get()).isEmpty();
                    assertThat(jobs.attempts(id, owner, 0, 10).total()).isZero();
                } catch (Problem conflict) {
                    var winner = claim.get().orElseThrow();
                    assertThat(jobs.detail(id, owner).state()).isEqualTo(Job.State.RUNNING);
                    capacity(1);
                    assertThat(store.finish(winner, "{}", null)).isTrue();
                }
                capacity(0);
            }
        }
    }

    @Test
    void failureIsTerminalAndSanitized() {
        long id = submit(DEMO.replace("\"payload\"", "\"maxAttempts\":1,\"payload\"").replace("0}", "0,\"failFirstAttempts\":1}"));
        engine.execute(store.claim(id, 1).orElseThrow());
        assertThat(jobs.detail(id, owner).state()).isEqualTo(Job.State.FAILED);
        assertThat(jobs.detail(id, owner).failureSummary()).isEqualTo("Handler failed.");
        assertThat(jobs.attempts(id, owner, 0, 10).items().getFirst().outcome()).isEqualTo("FAILED");
        capacity(0);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "SELECT * FROM job_capacity WHERE user_id IS NULL FOR UPDATE",
            "SELECT * FROM job_attempts FOR NO KEY UPDATE"
    })
    void deadlineAfterLockWaitRollsBackTentativeResult(String lock) throws Exception {
        long id = submit(DEMO.replace("\"payload\"", "\"maxAttempts\":1,\"timeoutSeconds\":1,\"payload\""));
        var claim = store.claim(id, 1).orElseThrow();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor();
             var connection = db.getDataSource().getConnection();
             var statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute(lock);
            var late = pool.submit(() -> store.finish(claim, "{}", null));
            Thread.sleep(1100);
            connection.commit();
            assertThatThrownBy(late::get).hasCauseInstanceOf(ExecutionStore.Expired.class);
        }
        capacity(1);
        assertThat(jobs.detail(id, owner).state()).isEqualTo(Job.State.RUNNING);
        assertThat(db.queryForObject("SELECT count(*) FROM job_results", Integer.class)).isZero();
        assertThat(store.finish(claim, null, ExecutionStore.Failure.TIMED_OUT)).isTrue();
        assertThat(store.finish(claim, "{}", null)).isFalse();
        capacity(0);
    }

    @Test
    void timeoutInvalidatesOwnershipButSlotWaitsForExit() throws Exception {
        var interrupted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        engine = engine(new Handlers(mapper) {
            @Override String execute(ExecutionStore.Claim c) throws InterruptedException {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                if (c.timeout() == 1) {
                    try {
                        Thread.sleep(10000);
                    } catch (InterruptedException e) {
                        interrupted.countDown();
                        release.await();
                    }
                }
                return "{}";
            }
        });
        long first = submit(DEMO.replace("\"payload\"", "\"maxAttempts\":1,\"timeoutSeconds\":1,\"payload\""));
        long second = submit(DEMO);
        startDelivery();
        try {
            assertThat(interrupted.await(4, TimeUnit.SECONDS)).isTrue();
            awaitState(first, Job.State.FAILED);
            assertThat(jobs.detail(first, owner).failureCode()).isEqualTo("TIMED_OUT");
            assertThat(jobs.detail(second, owner).state()).isEqualTo(Job.State.QUEUED);
            capacity(1);
        } finally {
            release.countDown();
        }
        awaitState(second, Job.State.COMPLETED);
        assertThatThrownBy(() -> jobs.result(first, owner)).isInstanceOf(Problem.class);
        capacity(0);
    }

    @Test
    void resultLimitUsesUtf8Bytes() {
        var handlers = application.getBean(Handlers.class);
        assertThatThrownBy(() -> handlers.encode("é".repeat(131072))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void sustainedHighBacklogStillServesNormalAndLowInFifoOrder() throws Exception {
        db.update("""
                INSERT INTO jobs(user_id,type,priority,state,payload,queued_at,max_attempts,timeout_seconds)
                SELECT ?, 'DEMO_TASK', lane, 'QUEUED', '{"durationMs":0}', statement_timestamp(), 3, 30
                FROM unnest(ARRAY['LOW','NORMAL','HIGH']) lane CROSS JOIN generate_series(1,10)
                """, owner);
        db.update("UPDATE job_capacity SET active_count=30");
        startDelivery();
        long last = db.queryForObject("SELECT max(id) FROM jobs WHERE priority='LOW'", Long.class);
        awaitState(last, Job.State.COMPLETED);
        assertThat(db.queryForList("""
                SELECT priority FROM jobs j JOIN job_attempts a ON a.job_id=j.id ORDER BY a.id LIMIT 7
                """, String.class)).containsExactly("HIGH", "HIGH", "NORMAL", "HIGH", "HIGH", "NORMAL", "LOW");
        assertThat(db.queryForList("""
                SELECT job_id FROM job_attempts a JOIN jobs j ON j.id=a.job_id WHERE priority='LOW' ORDER BY a.id
                """, Long.class)).isSorted();
        capacity(0);
    }

    @Test
    void boundedDrainInterruptsLongWorkAndLeavesWaitingJobQueued() throws Exception {
        long running = submit(DEMO.replace("0}", "20000}"));
        long waiting = submit(DEMO);
        startDelivery();
        awaitState(running, Job.State.RUNNING);
        long started = System.nanoTime();
        engine.stop();
        assertThat(System.nanoTime() - started).isLessThan(TimeUnit.SECONDS.toNanos(4));
        assertThat(jobs.detail(running, owner).state()).isEqualTo(Job.State.RUNNING);
        assertThat(jobs.detail(waiting, owner).state()).isEqualTo(Job.State.QUEUED);
        capacity(2);
    }

    @Test
    void rejectsStaleVersionAndRollsBackOnLateDatabaseError() {
        long id = submit(DEMO);
        var claim = store.claim(id, 1).orElseThrow();
        db.execute("ALTER TABLE jobs ADD CONSTRAINT inject_failure CHECK (state <> 'COMPLETED')");
        try {
            assertThatThrownBy(() -> store.finish(claim, "{}", null))
                    .isInstanceOf(org.springframework.dao.DataAccessException.class);
        } finally {
            db.execute("ALTER TABLE jobs DROP CONSTRAINT inject_failure");
        }
        assertThat(jobs.attempts(id, owner, 0, 10).items().getFirst().outcome()).isEqualTo("RUNNING");
        assertThat(db.queryForObject("SELECT count(*) FROM job_results", Integer.class)).isZero();
        db.update("UPDATE jobs SET ownership_version=ownership_version+1");
        assertThat(store.finish(claim, "{}", null)).isFalse();
        assertThat(store.finish(claim, null, ExecutionStore.Failure.HANDLER_FAILED)).isFalse();
        capacity(1);
    }

    @Test
    void defaultPoolClaimsOnlyFourUntilHandlersReturn() throws Exception {
        var settings = application.getBean(ExecutionSettings.class);
        assertThat(settings.threads()).isEqualTo(4);
        var entered = new CountDownLatch(4);
        var release = new CountDownLatch(1);
        engine = new ExecutionEngine(settings, store, new Handlers(mapper) {
                    @Override String execute(ExecutionStore.Claim c) throws InterruptedException {
                        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                        entered.countDown();
                        release.await();
                        return "{}";
                    }
                });
        db.update("""
                INSERT INTO jobs(user_id,type,priority,state,payload,queued_at,max_attempts,timeout_seconds)
                SELECT ?, 'DEMO_TASK', 'NORMAL', 'QUEUED', '{"durationMs":0}', statement_timestamp(), 3, 30
                FROM generate_series(1,8)
                """, owner);
        db.update("UPDATE job_capacity SET active_count=8");
        startDelivery();
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(db.queryForObject("SELECT count(*) FROM job_attempts", Integer.class)).isEqualTo(4);
            assertThat(db.queryForObject("SELECT count(*) FROM jobs WHERE state='QUEUED'", Integer.class)).isEqualTo(4);
            capacity(8);
        } finally {
            release.countDown();
        }
        for (long id : db.queryForList("SELECT id FROM jobs", Long.class)) awaitState(id, Job.State.COMPLETED);
        capacity(0);
    }

    @Test
    void duplicateDeliveryDoesNotCountAnotherSettlementOrStaleWrite() {
        var registry = application.getBean(io.micrometer.core.instrument.MeterRegistry.class);
        var timer = registry.timer("taskforge.execution", "handler", "DEMO_TASK", "outcome", "COMPLETED");
        var stale = registry.counter("taskforge.stale.writes");
        long before = timer.count();
        double micros = timer.totalTime(TimeUnit.MICROSECONDS);
        double rejections = stale.count();
        long id = submit(DEMO);
        var claim = store.claim(id, 1).orElseThrow();
        assertThat(store.claim(id, 1)).isEmpty();
        engine.execute(claim);
        assertThat(store.claim(id, 1)).isEmpty();
        assertThat(timer.count()).isEqualTo(before + 1);
        long elapsed = db.queryForObject("""
                SELECT (extract(epoch FROM finished_at-started_at)*1000000)::bigint
                FROM job_attempts WHERE job_id=?
                """, Long.class, id);
        assertThat(timer.totalTime(TimeUnit.MICROSECONDS) - micros).isEqualTo((double) elapsed);
        assertThat(stale.count()).isEqualTo(rejections);
        assertThat(store.finish(claim, "{}", null)).isFalse();
        assertThat(stale.count()).isEqualTo(rejections + 1);
        assertThat(timer.count()).isEqualTo(before + 1);
    }
}
