package com.taskforge.dispatch;

import jakarta.validation.constraints.*;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("taskforge.dispatch")
public record DispatchSettings(
        @DefaultValue("127.0.0.1:9092") @NotBlank String brokers,
        @DefaultValue("taskforge-workers") @Pattern(regexp="[a-zA-Z0-9_-][a-zA-Z0-9_.-]{0,127}") String group,
        @DefaultValue("250") @Min(10) @Max(60000) int pollMillis,
        @DefaultValue("100") @Min(1) @Max(1000) int batchSize,
        @DefaultValue("30") @Min(10) @Max(3600) int claimSeconds,
        @DefaultValue("60") @Min(1) @Max(86400) int graceSeconds) {
    public static final String TOPIC = "taskforge.jobs.dispatch";
    public static final String DLT = TOPIC + ".dlt";
    static final int PARTITIONS = 6;

    @AssertTrue(message="Expected comma-separated host:port pairs")
    public boolean isValidBootstrap() {
        if (brokers == null) return false;
        for (var address : brokers.split(",", -1)) {
            if (!address.matches("([A-Za-z0-9_.-]+|\\[[0-9a-fA-F:]+]):[0-9]{1,5}")) return false;
            int port = Integer.parseInt(address.substring(address.lastIndexOf(':') + 1));
            if (port < 1 || port > 65535) return false;
        }
        return true;
    }
}
