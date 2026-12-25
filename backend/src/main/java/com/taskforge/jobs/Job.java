package com.taskforge.jobs;

import java.time.Instant;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Entity
@Table(name = "jobs")
class Job {
    enum Type { REPORT_GENERATION, CSV_PROCESSING, NOTIFICATION, DEMO_TASK }
    enum Priority { HIGH, NORMAL, LOW }
    enum State {
        SCHEDULED, QUEUED, RUNNING, RETRY_PENDING, COMPLETED, FAILED, CANCELLED;

        boolean cancellable() {
            return this == SCHEDULED || this == QUEUED || this == RETRY_PENDING;
        }
    }

    @Id long id;
    long userId;
    @Enumerated(EnumType.STRING) Type type;
    @Enumerated(EnumType.STRING) Priority priority;
    @Enumerated(EnumType.STRING) State state;
    @JdbcTypeCode(SqlTypes.JSON) String payload;
    Instant createdAt;
    Instant scheduledAt;
    Instant queuedAt;
    Instant retryAt;
    Instant startedAt;
    Instant finishedAt;
    int attemptCount;
    int maxAttempts;
    int timeoutSeconds;
    String failureCode;
    String failureSummary;
    long ownershipVersion;
    long dispatchVersion;
    String idempotencyKey;
    String requestHash;
    Long replayOfJobId;
    Long scheduleId;
    Instant occurrenceAt;

    record Summary(String id, String userId, Type type, Priority priority, State state, Instant createdAt,
                   Instant scheduledAt, Instant queuedAt, Instant finishedAt, String replayOfJobId, String scheduleId, Instant occurrenceAt) {}

    record Detail(String id, String userId, Type type, Priority priority, State state, Instant createdAt,
                  Instant scheduledAt, Instant queuedAt, Instant finishedAt, String replayOfJobId,
                  JsonNode payload, int maxAttempts, int attemptCount, int timeoutSeconds,
                  Instant retryAt, Instant startedAt, String failureCode, String failureSummary,
                  String scheduleId, Instant occurrenceAt) {}

    Summary summary() {
        return new Summary(Long.toString(id), Long.toString(userId), type, priority, state, createdAt,
                scheduledAt, queuedAt, finishedAt, replayOfJobId == null ? null : replayOfJobId.toString(),
                scheduleId == null ? null : scheduleId.toString(), occurrenceAt);
    }

    Detail detail(JsonMapper mapper) {
        var s = summary();
        return new Detail(s.id(), s.userId(), type, priority, state, createdAt, scheduledAt, queuedAt,
                finishedAt, s.replayOfJobId(), mapper.readTree(payload), maxAttempts, attemptCount,
                timeoutSeconds, retryAt, startedAt, failureCode, failureSummary, s.scheduleId(), occurrenceAt);
    }
}
