package com.taskforge.jobs;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

class RetryPolicyTest {
    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(WorkerSettings.class)
    static class Config {}

    @Test
    void rejectsUnsafeLeaseAndUnboundedScans() {
        for (String invalid : new String[]{"heartbeat-seconds=0", "lease-seconds=15",
                "recovery-seconds=0", "batch-size=1001", "name=bad name"}) {
            new ApplicationContextRunner().withUserConfiguration(Config.class)
                    .withPropertyValues("taskforge.worker." + invalid)
                    .run(context -> assertThat(context).hasFailed());
        }
    }

    @Test
    void firstRetryIsFixedThenJitterIsBoundedAndCapped() {
        assertThat(RetryPolicy.delayMillis(1)).isEqualTo(5000);
        long[] upper = {10000, 20000, 40000, 80000, 160000, 300000, 300000, 300000};
        for (int index = 0; index < upper.length; index++) {
            for (int sample = 0; sample < 100; sample++) {
                assertThat(RetryPolicy.delayMillis(index + 2)).isBetween(upper[index] / 2, upper[index]);
            }
        }
    }
}
