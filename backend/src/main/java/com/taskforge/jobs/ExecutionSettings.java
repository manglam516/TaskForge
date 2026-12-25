package com.taskforge.jobs;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("taskforge.execution")
public record ExecutionSettings(@Min(1) @Max(64) @DefaultValue("4") int threads,
                         @Min(1) @Max(60000) @DefaultValue("250") int pollMillis,
                         @Min(0) @Max(300) @DefaultValue("30") int drainSeconds) {}
