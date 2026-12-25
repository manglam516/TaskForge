package com.taskforge.jobs;

import java.util.concurrent.*;

import com.taskforge.config.RuntimeProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Component
class RecoveryScanner {
    private final RuntimeProperties runtime;
    private final WorkerSettings settings;
    private final ExecutionStore store;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("recovery").factory());

    RecoveryScanner(RuntimeProperties runtime, WorkerSettings settings, ExecutionStore store) {
        this.runtime = runtime;
        this.settings = settings;
        this.store = store;
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        if (runtime.role() == RuntimeProperties.Role.RECOVERY || runtime.role() == RuntimeProperties.Role.ALL_IN_ONE) {
            timer.scheduleWithFixedDelay(this::scan, 0, settings.recoverySeconds(), TimeUnit.SECONDS);
        }
    }

    void scan() {
        try {
            for (int i = 0; i < settings.batchSize() && !timer.isShutdown(); i++) {
                if (!store.recoverOne()) break;
            }
        } catch (RuntimeException e) {
            LoggerFactory.getLogger(getClass()).warn("Recovery pass failed ({})", e.getClass().getSimpleName());
        }
    }

    @PreDestroy
    void stop() throws InterruptedException {
        timer.shutdown();
        if (!timer.awaitTermination(5, TimeUnit.SECONDS)) timer.shutdownNow();
    }
}
