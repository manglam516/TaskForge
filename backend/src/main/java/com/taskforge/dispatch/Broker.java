package com.taskforge.dispatch;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

import jakarta.annotation.PreDestroy;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.TopicExistsException;
import org.apache.kafka.common.serialization.*;
import org.springframework.kafka.core.*;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import static com.taskforge.dispatch.DispatchSettings.*;

@Component
class Broker {
    private final DispatchSettings settings;
    private final JsonMapper mapper;
    private final DefaultKafkaProducerFactory<String, byte[]> producers;
    private final KafkaTemplate<String, byte[]> template;
    private Admin admin;

    Broker(DispatchSettings settings, JsonMapper mapper) {
        this.settings = settings;
        this.mapper = mapper;
        producers = new DefaultKafkaProducerFactory<>(Map.of(
                "bootstrap.servers", settings.brokers(), "acks", "all", "enable.idempotence", true,
                // Publication waits for each receipt, so there is no next send to batch.
                "linger.ms", 0,
                "max.block.ms", 2000, "request.timeout.ms", 2000, "delivery.timeout.ms", 5000,
                "key.serializer", StringSerializer.class, "value.serializer", ByteArraySerializer.class));
        template = new KafkaTemplate<>(producers);
        // ProducerListener's default error log can include arbitrary record contents.
        template.setProducerListener(null);
    }

    Consumer<String, byte[]> consumer() {
        return new DefaultKafkaConsumerFactory<String, byte[]>(Map.of(
                "bootstrap.servers", settings.brokers(), "group.id", settings.group(),
                "enable.auto.commit", false, "auto.offset.reset", "earliest",
                // Reassign after five missed Kafka heartbeats, before the default execution lease expires.
                "session.timeout.ms", 15000, "heartbeat.interval.ms", 3000,
                "allow.auto.create.topics", false, "max.poll.records", 1,
                "key.deserializer", StringDeserializer.class, "value.deserializer", ByteArrayDeserializer.class))
                .createConsumer();
    }

    RecordMetadata send(String topic, String key, Object event) throws Exception {
        return template.send(topic, key, mapper.writeValueAsBytes(event)).get(6, TimeUnit.SECONDS).getRecordMetadata();
    }

    void provision() throws Exception {
        if (admin == null) admin = Admin.create(Map.of("bootstrap.servers", settings.brokers(),
                "request.timeout.ms", 2000, "default.api.timeout.ms", 5000));
        for (var name : List.of(TOPIC, DLT)) {
            var retention = Duration.ofDays(name.equals(TOPIC) ? 7 : 30).toMillis();
            var topic = new NewTopic(name, PARTITIONS, (short) 1)
                    .configs(Map.of("retention.ms", Long.toString(retention)));
            try {
                admin.createTopics(List.of(topic)).all().get();
            } catch (java.util.concurrent.ExecutionException e) {
                if (!(e.getCause() instanceof TopicExistsException)) throw e;
            }
            var description = admin.describeTopics(List.of(name)).allTopicNames().get().get(name);
            if (description.partitions().size() != PARTITIONS) throw new IllegalStateException("Expected six partitions");
        }
    }

    // A message below either boundary can no longer reach this consumer group normally.
    Map<Integer, Long> boundaries() throws Exception {
        Map<TopicPartition, OffsetSpec> request = new HashMap<>();
        for (int p = 0; p < PARTITIONS; p++) request.put(new TopicPartition(TOPIC, p), OffsetSpec.earliest());
        var starts = admin.listOffsets(request).all().get();
        var commits = admin.listConsumerGroupOffsets(settings.group()).partitionsToOffsetAndMetadata().get();
        Map<Integer, Long> result = new HashMap<>();
        starts.forEach((tp, start) -> {
            var commit = commits.get(tp);
            result.put(tp.partition(), Math.max(start.offset(), commit == null ? -1 : commit.offset()));
        });
        return result;
    }

    @PreDestroy
    void close() {
        if (admin != null) admin.close(Duration.ofSeconds(2));
        producers.destroy();
    }
}
