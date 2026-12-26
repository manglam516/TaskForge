package com.taskforge.jobs;

import jakarta.validation.constraints.*;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("taskforge.worker")
public record WorkerSettings(
        @DefaultValue("taskforge") @Pattern(regexp="[a-zA-Z0-9_.-]{1,128}") String name,
        @DefaultValue("10") @Min(1) @Max(300) int heartbeatSeconds,
        @DefaultValue("30") @Min(2) @Max(900) int leaseSeconds,
        @DefaultValue("5") @Min(1) @Max(300) int recoverySeconds,
        @DefaultValue("100") @Min(1) @Max(1000) int batchSize) {

    @AssertTrue(message="Allow at least two heartbeat intervals per lease")
    public boolean isLeaseValid() {
        return leaseSeconds >= 2 * heartbeatSeconds;
    }
}
