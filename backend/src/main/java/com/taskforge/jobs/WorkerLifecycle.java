package com.taskforge.jobs;

import java.util.concurrent.*;

import com.taskforge.config.RuntimeProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

@Component
class WorkerLifecycle {
    private final WorkerRegistry registry;
    private final ExecutionEngine engine;
    private final WorkerSettings settings;
    private final RuntimeProperties runtime;
    private final ScheduledExecutorService beats = Executors.newScheduledThreadPool(2,
            Thread.ofPlatform().daemon().name("heartbeat-", 0).factory());
    private boolean registered;

    WorkerLifecycle(WorkerRegistry registry, ExecutionEngine engine, WorkerSettings settings, RuntimeProperties runtime,
                    ExecutionSettings execution, io.micrometer.core.instrument.MeterRegistry metrics) {
        if (runtime.role() == RuntimeProperties.Role.WORKER || runtime.role() == RuntimeProperties.Role.ALL_IN_ONE) {
            metrics.gauge("taskforge.slots.busy", engine, ExecutionEngine::activeSlots);
            metrics.gauge("taskforge.slots.capacity", execution, ExecutionSettings::threads);
        }
        this.registry = registry;
        this.engine = engine;
        this.settings = settings;
        this.runtime = runtime;
    }

    @Order(-100)
    @EventListener(ApplicationReadyEvent.class)
    void start() {
        if (runtime.role() != RuntimeProperties.Role.WORKER && runtime.role() != RuntimeProperties.Role.ALL_IN_ONE) return;
        registry.register();
        registered = true;
        LoggerFactory.getLogger(getClass()).info("Worker registered id={}", registry.id());
        int period = settings.heartbeatSeconds();
        beats.scheduleAtFixedRate(() -> report(() -> registry.heartbeat(engine.activeSlots())),
                period, period, TimeUnit.SECONDS);
        beats.scheduleAtFixedRate(engine::renew, period, period, TimeUnit.SECONDS);
    }

    @EventListener(ContextClosedEvent.class)
    void drain() {
        if (!registered) return;
        engine.beginDrain();
        beats.execute(() -> report(() -> registry.draining(engine.activeSlots())));
    }

    @PreDestroy
    void stop() throws InterruptedException {
        try {
            engine.stop();
        } finally {
            beats.shutdownNow();
            if (registered) report(registry::stopped);
        }
    }

    private void report(Runnable update) {
        try {
            update.run();
        } catch (RuntimeException e) {
            LoggerFactory.getLogger(getClass()).warn("Worker registry update failed ({})", e.getClass().getSimpleName());
        }
    }
}
