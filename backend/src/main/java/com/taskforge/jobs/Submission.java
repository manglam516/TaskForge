package com.taskforge.jobs;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.Set;

import com.taskforge.api.Problem;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

record Submission(Job.Type type, Job.Priority priority, String payload, int timeoutSeconds,
                  int maxAttempts, Integer delaySeconds, Instant at) {
    private static final JsonMapper CANONICAL = JsonMapper.builder()
            .enable(JsonNodeFeature.WRITE_PROPERTIES_SORTED).build();

    static Submission parse(JsonNode body) {
        return parse(body, false);
    }

    static Submission parse(JsonNode body, boolean storedPayload) {
        fields(body, "type", "priority", "payload", "timeoutSeconds", "maxAttempts", "timing");
        Job.Type type;
        Job.Priority priority;
        try {
            type = Job.Type.valueOf(text(body, "type", 32));
            priority = body.has("priority") ? Job.Priority.valueOf(text(body, "priority", 12)) : Job.Priority.NORMAL;
        } catch (IllegalArgumentException e) {
            throw Problem.invalid("Unknown job type or priority.");
        }
        int timeout = integer(body, "timeoutSeconds", 30, 1, 300);
        int attempts = integer(body, "maxAttempts", 3, 1, 10);
        JsonNode payload = body.path("payload");
        if (!payload.isObject()) throw Problem.invalid("Expected a payload object.");
        if (CANONICAL.writeValueAsBytes(payload).length > 65536) {
            throw new Problem(413, "PAYLOAD_TOO_LARGE", "Payload exceeds 64 KiB.");
        }
        validate(type, payload, timeout, attempts, storedPayload);

        Integer delay = null;
        Instant at = null;
        if (body.has("timing")) {
            var timing = body.get("timing");
            switch (text(timing, "mode", 16)) {
                case "IMMEDIATE" -> fields(timing, "mode");
                case "DELAYED" -> {
                    fields(timing, "mode", "delaySeconds");
                    delay = integer(timing, "delaySeconds", null, 1, Integer.MAX_VALUE);
                }
                case "TIMESTAMP" -> {
                    fields(timing, "mode", "at");
                    try {
                        var date = OffsetDateTime.parse(text(timing, "at", 40));
                        if (date.getYear() < 1 || date.getYear() > 9999 || date.getNano() % 1000 != 0) {
                            throw Problem.invalid("Expected a timestamp with at most microsecond precision.");
                        }
                        at = date.toInstant();
                    } catch (DateTimeParseException e) {
                        throw Problem.invalid("Expected ISO 8601 timestamp with offset.");
                    }
                }
                default -> throw Problem.invalid("Unknown timing mode.");
            }
        }
        return new Submission(type, priority, CANONICAL.writeValueAsString(payload), timeout, attempts, delay, at);
    }

    String fingerprint() {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(CANONICAL.writeValueAsBytes(this));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static void validate(Job.Type type, JsonNode payload, int timeout, int attempts, boolean stored) {
        switch (type) {
            case DEMO_TASK -> {
                fields(payload, "durationMs", "failFirstAttempts");
                integer(payload, "durationMs", null, 0, timeout * 1000);
                int failures = integer(payload, "failFirstAttempts", 0, 0, attempts);
                if (failures == 0) ((ObjectNode) payload).remove("failFirstAttempts");
            }
            case NOTIFICATION -> {
                fields(payload, "recipient", "message");
                if (!text(payload, "recipient", 128).matches("[A-Za-z0-9_@.+-]+")) {
                    throw Problem.invalid("Expected a simulated recipient identifier.");
                }
                text(payload, "message", 4096);
            }
            case CSV_PROCESSING -> {
                fields(payload, "csv");
                String csv = text(payload, "csv", 65536);
                if (csv.contains("\"")) throw Problem.invalid("Expected unquoted CSV.");
                var lines = csv.lines().iterator();
                int width = 0;
                int count = 0;
                while (lines.hasNext()) {
                    String line = lines.next();
                    String[] cells = line.split(",", 65);
                    if (count == 0) width = cells.length;
                    if (count > 1000 || line.isBlank() || width > 64 || cells.length != width) {
                        throw Problem.invalid("Invalid CSV dimensions.");
                    }
                    for (String cell : cells) {
                        if (cell.length() > 4096 || (count == 0 && cell.isBlank())) {
                            throw Problem.invalid("Invalid CSV field.");
                        }
                    }
                    count++;
                }
                if (count < 2) throw Problem.invalid("Expected a header and data.");
            }
            case REPORT_GENERATION -> {
                fields(payload, "rows");
                var rows = payload.path("rows");
                if (!rows.isArray() || rows.isEmpty() || rows.size() > 1000) {
                    throw Problem.invalid("Expected 1–1000 report rows.");
                }
                for (var row : rows) {
                    fields(row, "amount");
                    var amount = row.path("amount");
                    if (!amount.isNumber() || Math.abs((long) amount.decimalValue().scale()) > 12
                            || (amount.decimalValue().precision() > 18 && !(stored && expandedAmount(amount)))) {
                        throw Problem.invalid("Expected bounded numeric amounts.");
                    }
                    // The same exact amount may arrive as an integer, decimal or exponent.
                    var canonical = amount.decimalValue().stripTrailingZeros();
                    ((ObjectNode) row).put("amount", canonical.scale() < 0 ? canonical.setScale(0) : canonical);
                }
            }
        }
    }

    // PostgreSQL renders admitted exponent notation as expanded integers.
    private static boolean expandedAmount(JsonNode amount) {
        var n = amount.decimalValue().stripTrailingZeros();
        return n.precision() + Math.max(0, -n.scale() - 12) <= 18;
    }

    static void fields(JsonNode node, String... allowed) {
        if (!node.isObject() || !Set.of(allowed).containsAll(node.propertyNames())) {
            throw Problem.invalid("Unexpected fields or object shape.");
        }
    }

    static String text(JsonNode node, String name, int max) {
        JsonNode value = node.path(name);
        if (!value.isString() || value.asString().isBlank() || value.asString().length() > max
                || value.asString().indexOf(0) >= 0 || !StandardCharsets.UTF_8.newEncoder().canEncode(value.asString())) {
            throw Problem.invalid("Invalid " + name + ".");
        }
        return value.asString();
    }

    private static int integer(JsonNode node, String name, Integer fallback, int min, int max) {
        if (!node.has(name) && fallback != null) return fallback;
        JsonNode value = node.path(name);
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < min || value.intValue() > max) {
            throw Problem.invalid("Invalid " + name + ".");
        }
        return value.intValue();
    }
}
