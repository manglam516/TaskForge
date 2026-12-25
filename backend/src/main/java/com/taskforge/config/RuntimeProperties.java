package com.taskforge.config;

import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("taskforge")
public record RuntimeProperties(@NotNull Role role) {
    // Enable distributed roles only as their implementations become available.
    public boolean servesApi() { return role == Role.API || role == Role.ALL_IN_ONE; }
    public enum Role { ALL_IN_ONE, API, WORKER, SCHEDULER, PUBLISHER, RECOVERY }
}
