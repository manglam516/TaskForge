package com.taskforge.dispatch;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeoutException;

import com.taskforge.config.RuntimeProperties;
import com.taskforge.jobs.ExecutionSettings;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.*;

class DispatchEventTest {
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final DispatchEvent valid = new DispatchEvent(1, UUID.randomUUID(), "42", 1, "HIGH", Instant.EPOCH);

    @Test
    void versionedEnvelopeRejectsWrongKeysAndUnsafeShapes() {
        var json = mapper.writeValueAsString(valid);
        assertThat(DispatchEvent.decode(mapper, "42", mapper.writeValueAsBytes(valid))).isEqualTo(valid);
        assertThatThrownBy(() -> DispatchEvent.decode(mapper, "43", mapper.writeValueAsBytes(valid)))
                .isInstanceOf(IllegalArgumentException.class);
        for (String bad : new String[]{"{}", json.replace("HIGH", "UNKNOWN"), json.replace("\"42\"", "42"),
                json.replace("\"dispatchVersion\":1", "\"dispatchVersion\":0"),
                json.replace("\"schemaVersion\":1", "\"schemaVersion\":2")}) {
            assertThatThrownBy(() -> DispatchEvent.decode(mapper, "42", bad.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void unavailableDeadLetterSinkKeepsPoisonUnresolved() {
        var settings = new DispatchSettings("localhost:9092", "workers", 250, 100, 30, 60);
        var broker = new Broker(settings, mapper) {
            @Override org.apache.kafka.clients.producer.RecordMetadata send(String topic, String key, Object event)
                    throws Exception {
                assertThat(topic).isEqualTo(DispatchSettings.DLT);
                assertThat(key).isEqualTo("3:12");
                throw new TimeoutException();
            }
        };
        try {
            var consumer = new DispatchConsumer(broker, null, mapper,
                    new RuntimeProperties(RuntimeProperties.Role.API), new ExecutionSettings(1, 250, 1));
            assertThatThrownBy(() -> consumer.resolve(new ConsumerRecord<>(DispatchSettings.TOPIC, 3, 12, "42", null)))
                    .isInstanceOf(TimeoutException.class);
        } finally {
            broker.close();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(DispatchSettings.class)
    static class Config {}

    @Test
    void invalidDispatchConfigurationFailsBinding() {
        for (var invalid : new String[]{"brokers=bad", "brokers=host:65536", "group=a b", "claim-seconds=2",
                "batch-size=0", "poll-millis=0", "grace-seconds=-1"}) {
            new ApplicationContextRunner().withUserConfiguration(Config.class)
                    .withPropertyValues("taskforge.dispatch." + invalid)
                    .run(context -> assertThat(context).hasFailed());
        }
    }
}
