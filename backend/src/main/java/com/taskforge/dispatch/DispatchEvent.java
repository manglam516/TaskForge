package com.taskforge.dispatch;

import java.time.Instant;
import java.util.UUID;

import tools.jackson.databind.json.JsonMapper;

public record DispatchEvent(int schemaVersion, UUID eventId, String jobId, long dispatchVersion,
                            String priority, Instant queuedAt) {
    static DispatchEvent decode(JsonMapper mapper, String key, byte[] value) {
        if (value == null || value.length > 4096) throw new IllegalArgumentException();
        var node = mapper.readTree(value);
        if (!node.isObject() || node.size() != 6 || !node.path("schemaVersion").isIntegralNumber()
                || !node.path("dispatchVersion").isIntegralNumber() || !node.path("jobId").isString()
                || !node.path("queuedAt").isString() || !node.path("eventId").isString()) {
            throw new IllegalArgumentException();
        }
        var event = mapper.treeToValue(node, DispatchEvent.class);
        if (event.schemaVersion != 1 || event.eventId == null || event.dispatchVersion < 1
                || !event.eventId.toString().equals(node.get("eventId").asString())
                || !event.jobId.equals(key) || !key.matches("[1-9][0-9]{0,18}") || Long.parseLong(key) < 1
                || event.queuedAt == null || event.priority == null || !event.priority.matches("HIGH|NORMAL|LOW")) {
            throw new IllegalArgumentException();
        }
        return event;
    }
}
