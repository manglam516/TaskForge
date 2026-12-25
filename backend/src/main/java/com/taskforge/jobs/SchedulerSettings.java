package com.taskforge.jobs;

import java.time.Instant;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("taskforge.scheduler")
record SchedulerSettings(@Min(1) @Max(60000) @DefaultValue("500") int pollMillis,
                         @Min(1) @Max(1000) @DefaultValue("100") int batchSize,
                         @Min(1) @Max(59999) @DefaultValue("5000") int misfireMillis) {
    boolean isMisfire(Instant fire, Instant now) {
        return now.isAfter(fire.plusMillis(misfireMillis));
    }
}
