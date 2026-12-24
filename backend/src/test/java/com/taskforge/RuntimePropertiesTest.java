package com.taskforge;

import com.taskforge.config.RuntimeProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

class RuntimePropertiesTest {
    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(RuntimeProperties.class)
    static class Config {}

    @Test
    void rejectsUnavailableRoleAtStartup() {
        new ApplicationContextRunner().withUserConfiguration(Config.class)
                .withPropertyValues("taskforge.role=UNKNOWN")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().hasStackTraceContaining("taskforge.role"));
    }
}
