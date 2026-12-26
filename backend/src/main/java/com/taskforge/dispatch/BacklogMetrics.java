package com.taskforge.dispatch;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import com.taskforge.config.RuntimeProperties;
import com.taskforge.jobs.WorkerSettings;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import static com.taskforge.dispatch.DispatchSettings.*;

@Component
@Profile("monitoring")
@EnableScheduling
class BacklogMetrics {
    private final JdbcTemplate db;
    private final DispatchSettings settings;
    private final boolean publisher;
    private final int staleSeconds;
    private final Map<String, AtomicLong> values = new HashMap<>();
    private Admin admin;

    BacklogMetrics(JdbcTemplate db, DispatchSettings settings, RuntimeProperties runtime,
                   WorkerSettings worker, MeterRegistry registry) {
        this.db = db;
        staleSeconds = worker.heartbeatSeconds() * 3;
        this.settings = settings;
        publisher = runtime.role() == RuntimeProperties.Role.PUBLISHER || runtime.role() == RuntimeProperties.Role.ALL_IN_ONE;
        if (publisher) {
            for (String name : new String[]{"queued", "retries", "failed", "outbox", "oldest_seconds", "lag",
                    "workers_active", "workers_stale", "capacity_drift"}) {
                var value = new AtomicLong(Long.MIN_VALUE);
                values.put(name, value);
                registry.gauge("taskforge." + name, value, sample -> {
                    long current = sample.get();
                    return current == Long.MIN_VALUE ? Double.NaN : current;
                });
            }
        }
    }

    @Scheduled(fixedDelay = 10000)
    void sample() {
        if (!publisher) return;
        try {
            var row = db.queryForMap("""
                    WITH live AS (
                        SELECT last_heartbeat_at > statement_timestamp()-? * interval '1 second' AS fresh, status
                        FROM workers WHERE status<>'STOPPED'
                    )
                    SELECT (SELECT count(*) FROM live WHERE fresh AND status='ACTIVE') workers_active,
                           (SELECT count(*) FROM live WHERE NOT fresh) workers_stale,
                           (SELECT active_count FROM job_capacity WHERE user_id IS NULL) -
                           (SELECT count(*) FROM jobs WHERE state IN ('QUEUED','SCHEDULED','RUNNING','RETRY_PENDING'))
                               AS capacity_drift,
                           (SELECT count(*) FROM jobs WHERE state='QUEUED') queued,
                           (SELECT count(*) FROM jobs WHERE state='RETRY_PENDING') retries,
                           (SELECT count(*) FROM jobs WHERE state='FAILED') failed,
                           count(*) outbox,
                           coalesce(extract(epoch from statement_timestamp()-min(created_at)),0) oldest_seconds
                    FROM outbox_events WHERE status='PENDING' OR status='CLAIMED'
                    """, staleSeconds);
            row.forEach((key, value) -> values.get(key).set(((Number) value).longValue()));
        } catch (RuntimeException unavailable) {
            values.values().forEach(value -> value.set(Long.MIN_VALUE));
            LoggerFactory.getLogger(getClass()).warn("Backlog sample unavailable");
        }
        try {
            if (admin == null) admin = Admin.create(Map.of("bootstrap.servers", settings.brokers(),
                    "default.api.timeout.ms", 2500, "request.timeout.ms", 2000));
            var request = new HashMap<TopicPartition, OffsetSpec>();
            for (int i = 0; i < PARTITIONS; i++) request.put(new TopicPartition(TOPIC, i), OffsetSpec.earliest());
            var starts = admin.listOffsets(request).all().get();
            var commits = admin.listConsumerGroupOffsets(settings.group()).partitionsToOffsetAndMetadata().get();
            request.replaceAll((tp, spec) -> OffsetSpec.latest());
            var ends = admin.listOffsets(request).all().get();
            long lag = 0;
            for (var tp : request.keySet()) {
                var commit = commits.get(tp);
                long position = Math.max(starts.get(tp).offset(), commit == null ? 0 : commit.offset());
                lag += Math.max(0, ends.get(tp).offset() - position);
            }
            values.get("lag").set(lag);
        } catch (Exception unavailable) {
            if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
            values.get("lag").set(Long.MIN_VALUE);
        }
    }

    @PreDestroy
    void close() {
        if (admin != null) admin.close(Duration.ofSeconds(1));
    }
}
