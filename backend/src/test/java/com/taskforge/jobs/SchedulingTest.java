package com.taskforge.jobs;

import java.security.Principal;
import java.time.Instant;
import java.util.concurrent.*;

import com.taskforge.PostgresTest;
import com.taskforge.api.Problem;
import com.taskforge.config.RuntimeProperties;
import org.junit.jupiter.api.*;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.*;

class SchedulingTest extends PostgresTest {
    private JdbcTemplate db;
    private JobService jobs;
    private ScheduleController api;
    private Scheduler scheduler;
    private JsonMapper mapper;
    private long owner;
    private final Principal user = () -> Long.toString(owner);
    private static final String TEMPLATE = """
            {"type":"DEMO_TASK","payload":{"durationMs":0},"cron":"0 0 0 * * *"}
            """;

    private void connect() {
        db = application.getBean(JdbcTemplate.class);
        jobs = application.getBean(JobService.class);
        api = application.getBean(ScheduleController.class);
        mapper = application.getBean(JsonMapper.class);
        scheduler = application.getBean(Scheduler.class);
        owner = db.queryForObject("SELECT id FROM users WHERE role='ADMIN'", Long.class);
    }

    @BeforeEach
    void setup() {
        connect();
        db.execute("TRUNCATE schedules CASCADE");
        db.update("UPDATE job_capacity SET active_count=0");
    }

    private long schedule(int age) {
        long id = Long.parseLong(api.create(user, mapper.readTree(TEMPLATE)).id());
        due(id, age);
        return id;
    }

    private void due(long id, int age) {
        db.update("""
                UPDATE schedules SET next_fire_at=statement_timestamp()-? * interval '1 second',
                next_check_at=statement_timestamp()-? * interval '1 second' WHERE id=?
                """, age, age, id);
    }

    private long submit(String timing) {
        var body = mapper.readTree(TEMPLATE.replace("\"cron\":\"0 0 0 * * *\"", "\"timing\":" + timing));
        return Long.parseLong(jobs.submit(owner, Submission.parse(body), null).job().id());
    }

    private int count(String table) {
        return db.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    private void capacity(int n) {
        assertThat(db.queryForList("SELECT active_count FROM job_capacity", Integer.class)).containsOnly(n);
    }

    private void race(Runnable first, Runnable second) throws Exception {
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> { gate.await(); first.run(); return true; });
            var b = pool.submit(() -> { gate.await(); second.run(); return true; });
            a.get(10, TimeUnit.SECONDS);
            b.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void persistedDeadlinesAndMisfireSurviveContextRestart() {
        long delayed = submit("{\"mode\":\"DELAYED\",\"delaySeconds\":3600}");
        long past = submit("{\"mode\":\"TIMESTAMP\",\"at\":\"2020-01-01T00:00:00Z\"}");
        long id = schedule(864000);
        stop();
        start();
        connect();
        scheduler.poll();
        assertThat(jobs.detail(delayed, owner).state()).isEqualTo(Job.State.SCHEDULED);
        assertThat(jobs.detail(past, owner).state()).isEqualTo(Job.State.QUEUED);
        capacity(2);
        assertThat(api.events(user, id, 0, 1).items().getFirst().kind()).isEqualTo("DEFERRED");
        jobs.cancel(past, owner);
        db.update("UPDATE jobs SET scheduled_at=statement_timestamp() WHERE id=?", delayed);
        db.update("UPDATE schedules SET next_check_at=next_fire_at");
        scheduler.poll();
        assertThat(jobs.detail(delayed, owner).state()).isEqualTo(Job.State.QUEUED);
        capacity(2);
        var events = api.events(user, id, 0, 2).items();
        assertThat(events.getFirst().kind()).isEqualTo("COALESCED");
        assertThat(events.getFirst().occurrenceAt()).isEqualTo(events.getLast().occurrenceAt());
        assertThat(count("jobs")).isEqualTo(3);
    }

    @Test
    void competingSchedulersJitterOverlapAndImmutableHistory() throws Exception {
        long id = schedule(1);
        var peer = new Scheduler(db, jobs, application.getBean(TransactionTemplate.class),
                application.getBean(SchedulerSettings.class), new RuntimeProperties(RuntimeProperties.Role.SCHEDULER));
        race(scheduler::poll, peer::poll);
        assertThat(count("schedule_events")).isZero();
        assertThat(count("jobs")).isOne();
        capacity(1);
        var filters = new JobService.Filters(null, null, null, null, null, null, null);
        var child = api.history(user, id, filters).items().getFirst();
        api.patch(user, id, mapper.readTree("{\"priority\":\"LOW\"}"));
        assertThat(jobs.detail(Long.parseLong(child.id()), owner).priority()).isEqualTo(Job.Priority.NORMAL);
        due(id, 86400);
        race(scheduler::poll, peer::poll);
        var skipped = api.events(user, id, 0, 10);
        assertThat(skipped.total()).isOne();
        assertThat(skipped.items().getFirst().kind()).isEqualTo("SKIPPED");
        assertThat(skipped.items().getFirst().rangeEnd()).isAfter(skipped.items().getFirst().occurrenceAt());
        String copy = """
                INSERT INTO jobs(user_id,type,priority,payload,timeout_seconds,max_attempts,state,
                                 queued_at,schedule_id,occurrence_at)
                SELECT user_id,type,priority,payload,timeout_seconds,max_attempts,'QUEUED',
                       queued_at,schedule_id,occurrence_at FROM jobs
                """;
        assertThatThrownBy(() -> db.update(copy.replace("queued_at,schedule_id,occurrence_at FROM",
                "queued_at,schedule_id,now() FROM"))).isInstanceOf(DataIntegrityViolationException.class);
        jobs.cancel(Long.parseLong(child.id()), owner);
        assertThatThrownBy(() -> db.update(copy)).isInstanceOf(DataIntegrityViolationException.class);
        capacity(0);
    }

    @Test
    void cancellationAndPauseSerializeWithPolling() throws Exception {
        long past = submit("{\"mode\":\"TIMESTAMP\",\"at\":\"2020-01-01T00:00:00Z\"}");
        race(scheduler::poll, () -> jobs.cancel(past, owner));
        assertThat(jobs.detail(past, owner).state()).isEqualTo(Job.State.CANCELLED);
        capacity(0);
        long id = schedule(90);
        race(() -> api.pause(user, id), scheduler::poll);
        int children = count("jobs") - 1;
        assertThat(children).isBetween(0, 1);
        due(id, 120);
        scheduler.poll();
        api.resume(user, id);
        scheduler.poll();
        assertThat(count("jobs")).isEqualTo(children + 1);
        capacity(children);
    }

    @Test
    void scheduleUpdateFailureRollsBackReservationJobAndEvent() {
        long id = schedule(100);
        var original = api.get(user, id);
        db.execute("ALTER TABLE schedules ADD CONSTRAINT fail_advance CHECK (state='PAUSED') NOT VALID");
        try {
            scheduler.poll();
            assertThat(api.get(user, id)).isEqualTo(original);
            assertThat(count("outbox_events")).isZero();
            assertThat(count("jobs")).isZero();
            assertThat(count("schedule_events")).isZero();
            capacity(0);
        } finally {
            db.execute("ALTER TABLE schedules DROP CONSTRAINT fail_advance");
        }
        scheduler.poll();
        assertThat(count("jobs")).isOne();
        assertThat(count("schedule_events")).isOne();
        capacity(1);
    }

    @Test
    void templateEditAndGenerationProduceOneCompleteSnapshot() throws Exception {
        long id = schedule(100);
        race(scheduler::poll, () -> api.patch(user, id, mapper.readTree(
                "{\"priority\":\"HIGH\",\"payload\":{\"durationMs\":42}}")));
        // A patch holding the row lock makes SKIP LOCKED defer this occurrence by one pass.
        scheduler.poll();
        assertThat(count("jobs")).isOne();
        assertThat(db.queryForObject("SELECT priority || (payload->>'durationMs') FROM jobs", String.class))
                .isIn("NORMAL0", "HIGH42");
        assertThat(api.get(user, id).priority()).isEqualTo(Job.Priority.HIGH);
        capacity(1);
    }

    @Test
    void templateLockDefersGenerationUntilTheNextPoll() {
        long id = schedule(100);
        var original = api.get(user, id);
        try (var pool = Executors.newSingleThreadExecutor()) {
            application.getBean(TransactionTemplate.class).executeWithoutResult(status -> {
                api.patch(user, id, mapper.readTree("""
                        {"priority":"HIGH","payload":{"durationMs":42}}
                        """));
                assertThatCode(() -> pool.submit(scheduler::poll).get(5, TimeUnit.SECONDS))
                        .doesNotThrowAnyException();
                assertThat(count("jobs")).isZero();
            });
        }
        assertThat(api.get(user, id).nextFireAt()).isEqualTo(original.nextFireAt());
        scheduler.poll();
        scheduler.poll();
        assertThat(db.queryForList("SELECT priority || (payload->>'durationMs') FROM jobs", String.class))
                .containsExactly("HIGH42");
        capacity(1);
    }

    @Test
    void schedulerPublisherAndWorkerHandOffThroughKafka() throws Exception {
        schedule(100);
        stop();
        try {
            startRole("SCHEDULER");
            connect();
            awaitState("QUEUED");
            assertThat(count("job_attempts")).isZero();
            stop();
            try (var kafka = new org.testcontainers.kafka.KafkaContainer("apache/kafka:4.3.2")
                    .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false")) {
                kafka.start();
                String config = "--taskforge.dispatch.brokers=" + kafka.getBootstrapServers();
                startRole("PUBLISHER", config);
                connect();
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                while (count("outbox_events WHERE status='PUBLISHED'") == 0 && System.nanoTime() < end) Thread.sleep(50);
                assertThat(count("outbox_events WHERE status='PUBLISHED'")).isOne();
                assertThat(count("job_attempts")).isZero();
                stop();
                startRole("WORKER", config);
                connect();
                awaitState("COMPLETED");
                assertThat(count("job_results")).isOne();
                capacity(0);
                stop();
            }
        } finally {
            stop();
            start();
        }
    }

    private void awaitState(String state) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < end) {
            if (db.queryForObject("SELECT EXISTS(SELECT FROM jobs WHERE state=?)", Boolean.class, state)) return;
            Thread.sleep(20);
        }
        fail("Expected " + state);
    }

    @Test
    void peerSkipsLockedRowAndRecoversAfterSessionTermination() throws Exception {
        long locked = schedule(100);
        long available = schedule(90);
        try (var connection = java.sql.DriverManager.getConnection(
                application.getEnvironment().getRequiredProperty("spring.datasource.url"),
                application.getEnvironment().getRequiredProperty("spring.datasource.username"),
                application.getEnvironment().getRequiredProperty("spring.datasource.password"))) {
            connection.setAutoCommit(false);
            try (var statement = connection.prepareStatement(
                    "SELECT pg_backend_pid() FROM schedules WHERE id=? FOR UPDATE")) {
                statement.setLong(1, locked);
                var result = statement.executeQuery();
                assertThat(result.next()).isTrue();
                int pid = result.getInt(1);
                scheduler.poll();
                assertThat(db.queryForList("SELECT schedule_id FROM jobs", Long.class)).containsExactly(available);
                assertThat(db.queryForObject("SELECT pg_terminate_backend(?, 5000)", Boolean.class, pid)).isTrue();
                scheduler.poll();
                assertThat(db.queryForList("SELECT schedule_id FROM jobs", Long.class))
                        .containsExactlyInAnyOrder(locked, available);
                capacity(2);
            }
        }
    }

    @Test
    void lastJobSlotIsSharedByCompetingCronAndSubmission() throws Exception {
        submit("{\"mode\":\"IMMEDIATE\"}");
        schedule(120);
        race(scheduler::poll, () -> {
            try {
                submit("{\"mode\":\"IMMEDIATE\"}");
            } catch (Problem full) {
                assertThat(full).hasMessage("Active job limit reached.");
            }
        });
        capacity(2);
        assertThat(count("jobs")).isEqualTo(2);
        int children = count("jobs WHERE schedule_id IS NOT NULL");
        assertThat(count("schedule_events WHERE kind='DEFERRED'")).isEqualTo(1 - children);
        assertThat(count("schedule_events WHERE kind='COALESCED'")).isEqualTo(children);
    }

    @Test
    void misfireThresholdUsesStrictDatabaseMicrosecondBoundary() {
        var settings = application.getBean(SchedulerSettings.class);
        assertThat(settings.pollMillis()).isEqualTo(500);
        assertThat(settings.batchSize()).isEqualTo(100);
        var fire = Instant.parse("2026-12-25T00:00:00Z");
        var threshold = fire.plusSeconds(5);
        assertThat(settings.isMisfire(fire, threshold.minusNanos(1000))).isFalse();
        assertThat(settings.isMisfire(fire, threshold)).isFalse();
        assertThat(settings.isMisfire(fire, threshold.plusNanos(1000))).isTrue();
        assertThat(new SchedulerSettings(50, 1, 500).isMisfire(fire, fire.plusSeconds(1))).isTrue();
    }

    @Test
    void boundedPollLeavesFutureJobsAndReservationsUntouched() {
        long delayed = submit("{\"mode\":\"DELAYED\",\"delaySeconds\":600}");
        long absolute = submit("{\"mode\":\"TIMESTAMP\",\"at\":\"2099-01-01T00:00:00+05:30\"}");
        var single = new Scheduler(db, jobs, application.getBean(TransactionTemplate.class),
                new SchedulerSettings(10, 1, 5000), new RuntimeProperties(RuntimeProperties.Role.SCHEDULER));
        single.poll();
        assertThat(count("jobs WHERE state='SCHEDULED' AND queued_at IS NULL")).isEqualTo(2);
        assertThat(count("jobs WHERE scheduled_at=created_at + interval '600 seconds'")).isOne();
        assertThat(jobs.detail(absolute, owner).scheduledAt()).isEqualTo("2098-12-31T18:30:00Z");
        db.update("UPDATE jobs SET scheduled_at=statement_timestamp()-interval '1 second'");
        single.poll();
        assertThat(jobs.detail(delayed, owner).state()).isEqualTo(Job.State.QUEUED);
        assertThat(jobs.detail(absolute, owner).state()).isEqualTo(Job.State.SCHEDULED);
        single.poll();
        assertThat(count("jobs WHERE queued_at>=scheduled_at")).isEqualTo(2);
        assertThat(count("outbox_events")).isEqualTo(2);
        capacity(2);
        jobs.cancel(delayed, owner);
        jobs.cancel(absolute, owner);
        capacity(0);
        schedule(180);
        schedule(120);
        single.poll();
        assertThat(count("jobs WHERE schedule_id IS NOT NULL")).isOne();
        single.poll();
        assertThat(count("jobs WHERE schedule_id IS NOT NULL")).isEqualTo(2);
        assertThat(count("outbox_events")).isEqualTo(4);
        capacity(2);
    }

    @Test
    void minimumIntervalAcrossSpringGapAndRepeatedHour() {
        var cron = CronTiming.parse("0 * * * * *", "America/New_York");
        for (String time : new String[]{"2026-03-08T06:59:00Z", "2026-11-01T05:59:00Z"}) {
            Instant cursor = Instant.parse(time);
            assertThat(cron.next(cursor)).isEqualTo(cursor.plusSeconds(60));
        }
    }

    @Test
    void cronTraversesGapsAndBothFoldOffsets() {
        var ny = CronTiming.parse("0 30 1 * * *", "America/New_York");
        Instant first = ny.next(Instant.parse("2026-11-01T04:00:00Z"));
        assertThat(first).isEqualTo("2026-11-01T05:30:00Z");
        assertThat(ny.next(first)).isEqualTo("2026-11-01T06:30:00Z");
        assertThat(CronTiming.parse("0 30 2 * * *", "America/New_York")
                .next(Instant.parse("2026-03-08T05:00:00Z"))).isEqualTo("2026-03-09T06:30:00Z");
        assertThat(CronTiming.parse("0 * * * * *", "Australia/Lord_Howe")
                .next(Instant.parse("2026-04-04T14:59:00Z"))).isEqualTo("2026-04-04T15:00:00Z");
        assertThatThrownBy(() -> CronTiming.parse("0,30 * * * * *", "UTC")).isInstanceOf(Problem.class);
    }
}
