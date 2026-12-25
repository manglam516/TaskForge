package com.taskforge.jobs;

import java.time.Instant;

import com.taskforge.api.Problem;
import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Entity
@Table(name = "schedules")
class Schedule {
    enum State { ENABLED, PAUSED }

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) long id;
    long userId;
    String cron;
    String zone = "UTC";
    @Enumerated(EnumType.STRING) State state = State.ENABLED;
    @Enumerated(EnumType.STRING) Job.Type type;
    @Enumerated(EnumType.STRING) Job.Priority priority;
    @JdbcTypeCode(SqlTypes.JSON) String payload;
    int timeoutSeconds;
    int maxAttempts;
    Instant nextFireAt;
    Instant nextCheckAt;
    Instant createdAt;
    Instant updatedAt;

    record View(String id, String userId, State state, String cron, String zone, Job.Type type,
                Job.Priority priority, JsonNode payload, int timeoutSeconds, int maxAttempts,
                Instant nextFireAt, Instant nextCheckAt, Instant createdAt, Instant updatedAt) {}

    View view(JsonMapper mapper) {
        return new View(Long.toString(id), Long.toString(userId), state, cron, zone, type, priority,
                mapper.readTree(payload), timeoutSeconds, maxAttempts, nextFireAt, nextCheckAt, createdAt, updatedAt);
    }

    void edit(JsonNode body, JsonMapper mapper, Instant now) {
        Submission.fields(body, "cron", "zone", "type", "priority", "payload", "timeoutSeconds", "maxAttempts");
        if (body.isEmpty()) throw Problem.invalid("Expected schedule fields.");
        String newCron = cron == null || body.has("cron") ? Submission.text(body, "cron", 256).trim() : cron;
        String newZone = body.has("zone") ? Submission.text(body, "zone", 128) : zone;
        if (!newCron.equals(cron) || !newZone.equals(zone)) {
            cron = newCron;
            zone = newZone;
            reset(now);
        }
        ObjectNode template = mapper.createObjectNode();
        if (payload != null) {
            template.put("type", type.name()).put("priority", priority.name())
                    .put("timeoutSeconds", timeoutSeconds).put("maxAttempts", maxAttempts);
            template.set("payload", mapper.readTree(payload));
        }
        template.setAll((ObjectNode) body);
        template.remove("cron");
        template.remove("zone");
        var request = Submission.parse(template, !body.has("payload"));
        type = request.type();
        priority = request.priority();
        payload = request.payload();
        timeoutSeconds = request.timeoutSeconds();
        maxAttempts = request.maxAttempts();
        updatedAt = now;
    }

    void reset(Instant now) {
        nextCheckAt = nextFireAt = CronTiming.parse(cron, zone).next(now);
    }
}
