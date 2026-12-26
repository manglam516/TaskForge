package com.taskforge.dispatch;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

import com.taskforge.config.RuntimeProperties;
import com.taskforge.jobs.ExecutionSettings;
import jakarta.annotation.PreDestroy;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import static com.taskforge.dispatch.DispatchSettings.*;

@Component
class DispatchConsumer {
    private final Broker broker;
    private final DispatchTarget target;
    private final JsonMapper mapper;
    private final RuntimeProperties runtime;
    private final Duration poll;
    private volatile Consumer<String, byte[]> active;
    private final ScheduledExecutorService loop = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("dispatch-consumer").factory());

    DispatchConsumer(Broker broker, DispatchTarget target, JsonMapper mapper,
                     RuntimeProperties runtime, ExecutionSettings settings) {
        this.broker = broker;
        this.target = target;
        this.mapper = mapper;
        this.runtime = runtime;
        poll = Duration.ofMillis(settings.pollMillis());
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        if (runtime.role() == RuntimeProperties.Role.ALL_IN_ONE || runtime.role() == RuntimeProperties.Role.WORKER) {
            loop.scheduleWithFixedDelay(this::listen, 0, 1, TimeUnit.SECONDS);
        }
    }

    private void listen() {
        Consumer<String, byte[]> consumer = null;
        try {
            consumer = broker.consumer();
            active = consumer;
            consumer.subscribe(List.of(TOPIC));
            while (!loop.isShutdown()) {
                boolean available = target.available();
                if (available) consumer.resume(consumer.paused());
                else consumer.pause(consumer.assignment());
                // One fetched record, no asynchronous commits and no unresolved local prefix.
                // No record can wake a fully paused poll when a short handler releases a slot.
                var wait = !available && poll.toMillis() > 10 ? Duration.ofMillis(10) : poll;
                for (var record : consumer.poll(wait)) {
                    var tp = new TopicPartition(record.topic(), record.partition());
                    if (!resolve(record)) {
                        consumer.seek(tp, record.offset());
                        break;
                    }
                    consumer.commitSync(Map.of(tp, new OffsetAndMetadata(record.offset() + 1)), Duration.ofSeconds(5));
                }
            }
        } catch (Exception e) {
            // Discard all fetched positions and rejoin from committed offsets on any uncertainty.
            if (!loop.isShutdown()) LoggerFactory.getLogger(getClass()).warn("Consumer rejoining ({})",
                    e.getClass().getSimpleName());
        } finally {
            active = null;
            if (consumer != null) {
                try {
                    consumer.close(CloseOptions.timeout(Duration.ofSeconds(2)));
                } catch (RuntimeException ignored) {
                    // Auto-commit is disabled. The next consumer rejoins at the broker's committed position.
                }
            }
        }
    }

    boolean resolve(ConsumerRecord<String, byte[]> record) throws Exception {
        DispatchEvent event;
        try {
            event = DispatchEvent.decode(mapper, record.key(), record.value());
        } catch (RuntimeException malformed) {
            quarantine(record, "INVALID_EVENT");
            return true;
        }
        var outcome = target.dispatch(Long.parseLong(event.jobId()), event.dispatchVersion());
        if (outcome == DispatchTarget.Outcome.INVALID) quarantine(record, "INVALID_GENERATION");
        return outcome != DispatchTarget.Outcome.BUSY;
    }

    private void quarantine(ConsumerRecord<String, byte[]> record, String reason) throws Exception {
        broker.send(DLT, record.partition() + ":" + record.offset(), Map.of(
                "topic", record.topic(), "partition", record.partition(), "offset", record.offset(), "reason", reason));
    }

    @PreDestroy
    void stop() throws InterruptedException {
        loop.shutdown();
        var current = active;
        if (current != null) current.wakeup();
        if (!loop.awaitTermination(10, TimeUnit.SECONDS)) loop.shutdownNow();
    }
}
