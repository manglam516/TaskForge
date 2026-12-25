package com.taskforge.jobs;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import com.taskforge.config.RuntimeProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import static com.taskforge.jobs.ExecutionStore.Failure.*;
import static com.taskforge.jobs.Job.Priority.*;

@Component
class ExecutionEngine {
    private static final Job.Priority[] ROTATION = {HIGH, HIGH, NORMAL, HIGH, HIGH, NORMAL, LOW};
    private final CountDownLatch draining = new CountDownLatch(1);
    private final AtomicInteger cursor = new AtomicInteger();
    private final ExecutionSettings settings;
    private final RuntimeProperties runtime;
    private final ExecutionStore store;
    private final Handlers handlers;
    private final ExecutorService workers;
    private final ScheduledThreadPoolExecutor alarms;

    ExecutionEngine(ExecutionSettings settings, RuntimeProperties runtime, ExecutionStore store, Handlers handlers) {
        this.settings = settings;
        this.runtime = runtime;
        this.store = store;
        this.handlers = handlers;
        workers = new ThreadPoolExecutor(settings.threads(), settings.threads(), 0, TimeUnit.SECONDS,
                new SynchronousQueue<>(), Thread.ofPlatform().daemon().name("execution-", 0).factory());
        alarms = new ScheduledThreadPoolExecutor(settings.threads(),
                Thread.ofPlatform().daemon().name("deadline-", 0).factory());
        alarms.setRemoveOnCancelPolicy(true);
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        if (runtime.role() != RuntimeProperties.Role.WORKER && runtime.role() != RuntimeProperties.Role.ALL_IN_ONE) return;
        for (int i = 0; i < settings.threads(); i++) workers.execute(this::poll);
    }

    private void poll() {
        while (!workers.isShutdown()) {
            try {
                var lane = ROTATION[cursor.getAndUpdate(i -> (i + 1) % ROTATION.length)];
                var claim = store.claim(lane);
                if (claim.isPresent()) {
                    execute(claim.get());
                    continue;
                }
            } catch (RuntimeException e) {
                LoggerFactory.getLogger(getClass()).error("Execution transaction failed ({})", e.getClass().getSimpleName());
            }
            try {
                draining.await(settings.pollMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                if (workers.isShutdown()) return;
            }
        }
    }

    void execute(ExecutionStore.Claim claim) {
        // Inline run retains the polling slot even if cancellation precedes handler exit.
        var task = new FutureTask<>(() -> handlers.execute(claim));
        var alarm = alarms.schedule(() -> {
            if (task.cancel(true)) {
                try {
                    store.finish(claim, null, TIMED_OUT);
                } catch (RuntimeException e) {
                    // The worker also attempts guarded closure when the handler exits.
                    LoggerFactory.getLogger(getClass()).error("Timeout transaction failed ({})", e.getClass().getSimpleName());
                }
            }
        }, claim.deadlineNanos() - System.nanoTime(), TimeUnit.NANOSECONDS);
        task.run();
        alarm.cancel(false);
        String result = null;
        ExecutionStore.Failure failure = null;
        try {
            result = task.get();
        } catch (CancellationException e) {
            failure = TIMED_OUT;
        } catch (InterruptedException e) {
            failure = INTERRUPTED;
        } catch (ExecutionException e) {
            failure = e.getCause() instanceof InterruptedException ? INTERRUPTED : HANDLER_FAILED;
        }
        Thread.interrupted();
        try {
            store.finish(claim, result, failure);
        } catch (ExecutionStore.Expired e) {
            store.finish(claim, null, TIMED_OUT);
        }
    }

    @PreDestroy
    void stop() throws InterruptedException {
        workers.shutdown();
        draining.countDown();
        try {
            if (!workers.awaitTermination(settings.drainSeconds(), TimeUnit.SECONDS)) {
                workers.shutdownNow();
                workers.awaitTermination(1, TimeUnit.SECONDS);
            }
        } finally {
            alarms.shutdownNow();
        }
    }
}
