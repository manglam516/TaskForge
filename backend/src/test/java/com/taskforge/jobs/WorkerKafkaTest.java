package com.taskforge.jobs;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import com.taskforge.PostgresTest;
import com.taskforge.dispatch.DispatchSettings;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class WorkerKafkaTest extends PostgresTest {
    @Container
    static final KafkaContainer kafka = new KafkaContainer("apache/kafka:4.3.2")
            .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false")
            .withEnv("KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS", "0");

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) throw new AssertionError("Timed out waiting for worker transition");
            Thread.sleep(50);
        }
    }

    private JdbcTemplate restart(String role) {
        stop();
        startRole(role, "--taskforge.dispatch.brokers=" + kafka.getBootstrapServers(),
                "--taskforge.worker.recovery-seconds=1", "--taskforge.execution.drain-seconds=0");
        return application.getBean(JdbcTemplate.class);
    }

    @Test
    void workerLostAfterOffsetCommitRetriesViaFreshGeneration() throws Exception {
        var initial = restart("ALL_IN_ONE");
        var owner = initial.queryForObject("SELECT id FROM users WHERE role='ADMIN'", Long.class);
        var service = application.getBean(JobService.class);
        var mapper = application.getBean(JsonMapper.class);
        var request = Submission.parse(mapper.readTree("""
                {"type":"DEMO_TASK","payload":{"durationMs":5000},"timeoutSeconds":90}
                """));
        long id = Long.parseLong(service.submit(owner, request, null).job().id());
        await(() -> initial.queryForObject("""
                SELECT state='RUNNING' AND published_at IS NOT NULL FROM jobs WHERE id=?
                """, Boolean.class, id));
        var topic = new TopicPartition(DispatchSettings.TOPIC,
                initial.queryForObject("SELECT published_partition FROM jobs", Integer.class));
        long offset = initial.queryForObject("SELECT published_offset FROM jobs", Long.class);
        try (var admin = Admin.create(Map.of("bootstrap.servers", kafka.getBootstrapServers()))) {
            await(() -> {
                var offsets = admin.listConsumerGroupOffsets("taskforge-workers")
                        .partitionsToOffsetAndMetadata().toCompletionStage().toCompletableFuture().join();
                return offsets.get(topic) != null && offsets.get(topic).offset() > offset;
            });
        }
        var recovery = restart("RECOVERY");
        assertThat(recovery.queryForObject("SELECT state FROM jobs", String.class)).isEqualTo("RUNNING");
        assertThat(recovery.queryForObject("SELECT status FROM workers", String.class)).isEqualTo("STOPPED");
        recovery.update("UPDATE jobs SET lease_until=statement_timestamp()");
        await(() -> recovery.queryForObject("SELECT state FROM jobs", String.class).equals("RETRY_PENDING"));
        assertThat(recovery.queryForObject("SELECT sum(active_count) FROM job_capacity", Integer.class)).isEqualTo(2);
        assertThat(recovery.queryForObject("SELECT count(*) FROM outbox_events", Integer.class)).isOne();
        var next = restart("ALL_IN_ONE");
        await(() -> next.queryForObject("SELECT state FROM jobs", String.class).equals("COMPLETED"));
        assertThat(next.queryForList("SELECT outcome FROM job_attempts ORDER BY attempt_number", String.class))
                .containsExactly("ABANDONED", "COMPLETED");
        assertThat(next.queryForObject("SELECT count(DISTINCT worker_id) FROM job_attempts", Integer.class)).isEqualTo(2);
        assertThat(next.queryForObject("SELECT count(*) FROM job_results", Integer.class)).isOne();
        assertThat(next.queryForObject("SELECT sum(active_count) FROM job_capacity", Integer.class)).isZero();
        assertThat(next.queryForList("SELECT dispatch_version FROM outbox_events ORDER BY dispatch_version", Long.class))
                .containsExactly(1L, 2L);
        assertThat(next.queryForObject("""
                SELECT j.queued_at>=a.finished_at+interval '5 seconds' FROM jobs j
                JOIN job_attempts a ON j.id=a.job_id AND a.attempt_number=1
                """, Boolean.class)).isTrue();
    }
}
