package com.taskforge.jobs;

import java.util.concurrent.*;

import com.taskforge.api.JobLog;
import com.taskforge.dispatch.DispatchTarget;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import static com.taskforge.jobs.ExecutionStore.Failure.*;

@Component
class ExecutionEngine implements DispatchTarget {
    private final ConcurrentMap<ExecutionStore.Claim, FutureTask<String>> active = new ConcurrentHashMap<>();
    private volatile boolean forced;
    private long drainUntil;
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
            JobLog.event(jobId, "claimed");
            workers.execute(() -> {
                try {
                    execute(claim.get());
                } catch (RuntimeException failure) {
                    LoggerFactory.getLogger(getClass()).atError().addKeyValue("correlationId", "job-" + jobId)
                            .log("Execution transaction failed ({})", failure.getClass().getSimpleName());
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

    int activeSlots() {
        return settings.threads() - slots.availablePermits();
    }

    void renew() {
        active.forEach((claim, task) -> {
            if (forced || task.isDone()) return;
            try {
                if (!store.renew(claim)) task.cancel(true);
            } catch (RuntimeException e) {
                // Uncertain ownership cannot authorize further work. Leave closure to recovery.
                task.cancel(true);
                LoggerFactory.getLogger(getClass()).warn("Lease renewal failed ({})", e.getClass().getSimpleName());
            }
        });
    }

    void execute(ExecutionStore.Claim claim) {
        // The slot remains reserved until the handler actually exits, even after cancellation.
        var task = new FutureTask<>(() -> handlers.execute(claim));
        active.put(claim, task);
        try {
            if (forced) return;
            var alarm = alarms.schedule(() -> {
                if (task.cancel(true) && !forced) {
                    try {
                        store.finish(claim, null, TIMED_OUT);
                    } catch (RuntimeException e) {
                        LoggerFactory.getLogger(getClass()).warn("Timeout transaction failed ({})",
                                e.getClass().getSimpleName());
                    }
                }
            }, claim.deadlineNanos() - System.nanoTime(), TimeUnit.NANOSECONDS);
            task.run();
            alarm.cancel(false);
            if (forced) return;
            String result = null;
            ExecutionStore.Failure failure = null;
            try {
                result = task.get();
            } catch (CancellationException e) {
                if (System.nanoTime() < claim.deadlineNanos()) return;
                failure = TIMED_OUT;
            } catch (InterruptedException e) {
                failure = INTERRUPTED;
            } catch (ExecutionException e) {
                failure = switch (e.getCause()) {
                    case InterruptedException interrupted -> INTERRUPTED;
                    case Handlers.TransientFailure transientFailure -> TRANSIENT_FAILURE;
                    default -> HANDLER_FAILED;
                };
            }
            Thread.interrupted();
            try {
                store.finish(claim, result, failure);
            } catch (ExecutionStore.Expired e) {
                // The attempt may have crossed the deadline while waiting for another lock.
                if (failure != TIMED_OUT) store.finish(claim, null, TIMED_OUT);
            }
        } finally {
            active.remove(claim);
        }
    }

    synchronized void beginDrain() {
        if (workers.isShutdown()) return;
        drainUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(settings.drainSeconds());
        workers.shutdown();
    }

    void stop() throws InterruptedException {
        beginDrain();
        try {
            if (!workers.awaitTermination(drainUntil - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                forced = true;
                active.values().forEach(task -> task.cancel(true));
                workers.shutdownNow();
                workers.awaitTermination(1, TimeUnit.SECONDS);
            }
        } finally {
            alarms.shutdownNow();
        }
    }
}
