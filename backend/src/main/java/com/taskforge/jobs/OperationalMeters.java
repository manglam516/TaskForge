package com.taskforge.jobs;

import com.taskforge.config.RuntimeProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import static com.taskforge.config.RuntimeProperties.Role.*;

@Component
class OperationalMeters {
    // Give rate queries a zero baseline before the first incident on each replica.
    OperationalMeters(RuntimeProperties runtime, MeterRegistry registry) {
        var role = runtime.role();
        if (role == ALL_IN_ONE || role == PUBLISHER) {
            registry.counter("taskforge.publish.failures");
            registry.counter("taskforge.repairs");
        }
        if (role == ALL_IN_ONE || role == SCHEDULER) {
            registry.timer("taskforge.schedule.delay");
            registry.timer("taskforge.cron.delay");
            for (String kind : new String[]{"SKIPPED", "COALESCED", "DEFERRED"}) {
                registry.counter("taskforge.schedule.events", "kind", kind);
            }
        }
        if (role == ALL_IN_ONE || role == RECOVERY) registry.timer("taskforge.recovery");
        if (role == ALL_IN_ONE || role == WORKER || role == RECOVERY) {
            registry.counter("taskforge.stale.writes");
            registry.counter("taskforge.retry");
            for (var handler : Job.Type.values()) {
                for (String outcome : new String[]{"COMPLETED", "FAILED", "ABANDONED", "TIMED_OUT"}) {
                    registry.timer("taskforge.execution", "outcome", outcome, "handler", handler.name());
                }
            }
        }
    }
}
