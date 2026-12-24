package com.taskforge.jobs;

import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("taskforge.quota")
record AdmissionLimits(@Positive @DefaultValue("1000") int user, @Positive @DefaultValue("20000") int system) {}
