package com.taskforge.dispatch;

import java.util.concurrent.*;

import com.taskforge.api.JobLog;
import com.taskforge.config.RuntimeProperties;
import io.micrometer.core.instrument.Metrics;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
class Publisher {
    private final RuntimeProperties runtime;
    private final DispatchSettings settings;
    private final Broker broker;
    private final Outbox outbox;
    private final Reconciliation reconciliation;
    private final PriorityRotation rotation = new PriorityRotation();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("publisher").factory());
    private boolean provisioned;

    Publisher(RuntimeProperties runtime, DispatchSettings settings, Broker broker, Outbox outbox,
              Reconciliation reconciliation) {
        this.runtime = runtime;
        this.settings = settings;
        this.broker = broker;
        this.outbox = outbox;
        this.reconciliation = reconciliation;
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        if (runtime.role() == RuntimeProperties.Role.PUBLISHER || runtime.role() == RuntimeProperties.Role.ALL_IN_ONE) {
            timer.scheduleWithFixedDelay(this::poll, 0, settings.pollMillis(), TimeUnit.MILLISECONDS);
        }
    }

    void poll() {
        try {
            outbox.maintain();
            if (!provisioned) {
                broker.provision();
                provisioned = true;
            }
            reconciliation.scan(broker);
            for (int i = 0; i < settings.batchSize() && !timer.isShutdown(); i++) {
                var claim = rotation.next(outbox);
                if (claim == null) return;
                publish(claim);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LoggerFactory.getLogger(getClass()).warn("Publisher pass failed ({})", e.getClass().getSimpleName());
        }
    }

    void publish(Outbox.Claim claim) throws Exception {
        var event = claim.event();
        org.apache.kafka.clients.producer.RecordMetadata receipt;
        try {
            receipt = broker.send(DispatchSettings.TOPIC, event.jobId(), event);
        } catch (InterruptedException e) {
            throw e; // Leave uncertain ownership to claim expiry.
        } catch (Exception e) {
            Metrics.counter("taskforge.publish.failures").increment();
            JobLog.event(Long.parseLong(event.jobId()), "publication failed");
            outbox.failed(claim);
            provisioned = false;
            throw e;
        }
        if (outbox.published(claim, receipt.partition(), receipt.offset())) {
            JobLog.event(Long.parseLong(event.jobId()), "published");
        }
    }

    @PreDestroy
    void stop() throws InterruptedException {
        timer.shutdownNow();
        timer.awaitTermination(5, TimeUnit.SECONDS);
    }
}
