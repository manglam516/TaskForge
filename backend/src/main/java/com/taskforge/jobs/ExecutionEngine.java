package com.taskforge.jobs;

import java.util.concurrent.*;

import com.taskforge.dispatch.DispatchTarget;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import static com.taskforge.jobs.ExecutionStore.Failure.*;

@Component
class ExecutionEngine implements DispatchTarget {
    private final Semaphore slots;
    private final ExecutionSettings settings;
    private final ExecutionStore store;
    private final Handlers handlers;
    private final ExecutorService workers;
    private final ScheduledThreadPoolExecutor alarms;

    ExecutionEngine(ExecutionSettings settings, ExecutionStore store, Handlers handlers) {
        this.settings = settings;
        slots = new Semaphore(settings.threads());
        this.store = store;
        this.handlers = handlers;
        workers = new ThreadPoolExecutor(settings.threads(), settings.threads(), 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(settings.threads()), Thread.ofPlatform().daemon().name("execution-", 0).factory());
        alarms = new ScheduledThreadPoolExecutor(settings.threads(),
                Thread.ofPlatform().daemon().name("deadline-", 0).factory());
        alarms.setRemoveOnCancelPolicy(true);
    }

    @Override
    public boolean available() {
        return !workers.isShutdown() && slots.availablePermits() > 0;
    }

    // Serialize shutdown with claim and handoff. Released slots may precede thread reuse.
    @Override
    public synchronized Outcome dispatch(long jobId, long version) {
        if (workers.isShutdown() || !slots.tryAcquire()) return Outcome.BUSY;
        boolean submitted = false;
        try {
            var claim = store.claim(jobId, version);
            if (claim.isEmpty()) return Outcome.RESOLVED;
            workers.execute(() -> {
                try {
                    execute(claim.get());
                } catch (RuntimeException failure) {
                    LoggerFactory.getLogger(getClass()).error("Execution transaction failed ({})",
                            failure.getClass().getSimpleName());
                } finally {
                    slots.release();
                }
            });
            submitted = true;
            return Outcome.RESOLVED;
        } catch (ExecutionStore.InvalidDispatch e) {
            return Outcome.INVALID;
        } finally {
            if (!submitted) slots.release();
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
    synchronized void stop() throws InterruptedException {
        workers.shutdown();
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
