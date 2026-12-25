package com.taskforge.dispatch;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import com.taskforge.PostgresTest;
import com.taskforge.config.RuntimeProperties;
import com.taskforge.jobs.ExecutionSettings;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.*;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.json.JsonMapper;

import static com.taskforge.dispatch.DispatchSettings.*;
import static org.assertj.core.api.Assertions.*;

class KafkaDispatchTest extends PostgresTest {
    @Container
    static final KafkaContainer kafka = new KafkaContainer("apache/kafka:4.3.2")
            .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false")
            .withEnv("KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS", "0");

    private final RuntimeProperties worker = new RuntimeProperties(RuntimeProperties.Role.WORKER);
    private final ExecutionSettings execution = new ExecutionSettings(4, 50, 1);
    private JdbcTemplate db;
    private JsonMapper mapper;
    private DispatchSettings settings;
    private Broker broker;
    private Publisher publisher;
    private Outbox outbox;
    private long id;
    private final AtomicBoolean dltUnavailable = new AtomicBoolean(true);
    private final CountDownLatch dltFailed = new CountDownLatch(1);

    @BeforeEach
    void setup() throws Exception {
        db = application.getBean(JdbcTemplate.class);
        application.getBean(com.taskforge.jobs.WorkerRegistry.class).register();
        mapper = application.getBean(JsonMapper.class);
        outbox = application.getBean(Outbox.class);
        settings = new DispatchSettings(kafka.getBootstrapServers(), "taskforge-workers", 50, 10, 30, 60);
        broker = new Broker(settings, mapper) {
            @Override org.apache.kafka.clients.producer.RecordMetadata send(String topic, String key, Object event)
                    throws Exception {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                if (DLT.equals(topic) && dltUnavailable.get()) {
                    dltFailed.countDown();
                    throw new TimeoutException("DLT unavailable");
                }
                return super.send(topic, key, event);
            }
        };
        publisher = new Publisher(new RuntimeProperties(RuntimeProperties.Role.PUBLISHER), settings, broker,
                outbox, application.getBean(Reconciliation.class));
        publisher.poll();
        db.update("UPDATE job_capacity SET active_count=1");
        id = db.queryForObject("""
                INSERT INTO jobs(user_id,type,priority,state,payload,queued_at,max_attempts,timeout_seconds)
                SELECT id,'DEMO_TASK','NORMAL','QUEUED','{"durationMs":0}',now(),3,30 FROM users RETURNING id
                """, Long.class);
    }

    @AfterEach
    void close() throws Exception {
        publisher.stop();
        broker.close();
    }

    private interface Condition { boolean done() throws Exception; }

    private static void await(Condition check) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!check.done()) {
            if (System.nanoTime() > deadline) fail("Kafka condition timed out");
            Thread.sleep(100);
        }
    }

    @Test
    void outageLostReceiptRebalanceAndOrderedRedelivery() throws Exception {
        var claim = outbox.claim("NORMAL");
        var event = claim.event();
        var key = event.jobId();
        // Only suspend the disposable broker created by this test.
        var docker = kafka.getDockerClient();
        docker.pauseContainerCmd(kafka.getContainerId()).exec();
        try {
            assertThatThrownBy(() -> publisher.publish(claim)).isInstanceOf(Exception.class);
            assertThat(db.queryForObject("""
                    SELECT status='PENDING' AND next_attempt_at>created_at AND last_error_code='PUBLISH_FAILED'
                    FROM outbox_events
                    """, Boolean.class)).isTrue();
        } finally {
            docker.unpauseContainerCmd(kafka.getContainerId()).exec();
        }
        db.update("UPDATE outbox_events SET next_attempt_at=now()");
        var lost = outbox.claim("NORMAL");
        var receipt = broker.send(TOPIC, key, lost.event());
        // Broker acknowledged, publisher died before the database receipt.
        db.update("UPDATE outbox_events SET claim_until=now()-interval '1 second'");
        await(() -> {
            publisher.poll();
            return db.queryForObject("SELECT status='PUBLISHED' FROM outbox_events", Boolean.class);
        });
        assertThat(outbox.published(lost, receipt.partition(), receipt.offset())).isFalse();
        var tp = new TopicPartition(TOPIC, receipt.partition());
        assertThat(db.queryForObject("SELECT published_offset FROM jobs", Long.class)).isGreaterThan(receipt.offset());
        var poison = broker.send(TOPIC, key, Map.of("unexpected", "field"));
        var future = broker.send(TOPIC, key, new DispatchEvent(1, UUID.randomUUID(), key, 99, "NORMAL", event.queuedAt()));

        var real = application.getBean(DispatchTarget.class);
        var blocked = new AtomicBoolean(true);
        var transientFailure = new AtomicBoolean(true);
        var seen = new CountDownLatch(1);
        var target = new DispatchTarget() {
            public boolean available() { return !blocked.get() || seen.getCount() != 0; }
            public Outcome dispatch(long jobId, long version) {
                if (transientFailure.getAndSet(false)) throw new DataAccessResourceFailureException("test");
                seen.countDown();
                return blocked.get() ? Outcome.BUSY : real.dispatch(jobId, version);
            }
        };
        var first = new DispatchConsumer(broker, target, mapper, worker, execution);
        var second = new DispatchConsumer(broker, target, mapper, worker, execution);
        try (Admin admin = Admin.create(Map.of("bootstrap.servers", settings.brokers()))) {
            first.start();
            assertThat(seen.await(20, TimeUnit.SECONDS)).isTrue();
            second.start();
            await(() -> admin.describeConsumerGroups(List.of(settings.group())).all().get()
                    .get(settings.group()).members().size() == 2);
            assertThat(broker.boundaries().get(tp.partition())).isLessThanOrEqualTo(receipt.offset());
            assertThat(db.queryForObject("SELECT state FROM jobs", String.class)).isEqualTo("QUEUED");
            first.stop();
            blocked.set(false);
            assertThat(dltFailed.await(20, TimeUnit.SECONDS)).isTrue();
            // Only the valid records preceding the poison record can be committed.
            assertThat(broker.boundaries().get(tp.partition())).isEqualTo(poison.offset());
            dltUnavailable.set(false);
            await(() -> broker.boundaries().get(tp.partition()) == future.offset() + 1);
            await(() -> db.queryForObject("SELECT count(*) FROM job_results", Integer.class) == 1);
            assertThat(db.queryForObject("SELECT count(*) FROM job_attempts WHERE job_id=?", Integer.class, id)).isOne();
            assertThat(db.queryForObject("SELECT sum(active_count) FROM job_capacity", Integer.class)).isZero();
            try (var reader = broker.consumer()) {
                var partitions = reader.partitionsFor(DLT).stream().map(p -> new TopicPartition(DLT, p.partition())).toList();
                reader.assign(partitions);
                reader.seekToBeginning(partitions);
                Map<Long, String> reasons = new HashMap<>();
                await(() -> {
                    for (var record : reader.poll(Duration.ofMillis(200))) {
                        var payload = mapper.readTree(record.value());
                        assertThat(payload.get("partition").asInt()).isEqualTo(tp.partition());
                        reasons.put(payload.get("offset").asLong(), payload.get("reason").asString());
                    }
                    return reasons.size() >= 2;
                });
                assertThat(reasons).containsExactlyInAnyOrderEntriesOf(
                        Map.of(poison.offset(), "INVALID_EVENT", future.offset(), "INVALID_GENERATION"));
            }
        } finally {
            first.stop();
            second.stop();
        }
    }
}
