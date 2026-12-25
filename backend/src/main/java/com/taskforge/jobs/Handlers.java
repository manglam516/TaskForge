package com.taskforge.jobs;

import java.math.BigDecimal;
import java.util.Map;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
class Handlers {
    static class TransientFailure extends RuntimeException {}

    private interface Handler {
        Object run(JsonNode payload, int attempt) throws InterruptedException;
    }

    private final Map<Job.Type, Handler> registry = Map.of(
            Job.Type.REPORT_GENERATION, this::report,
            Job.Type.CSV_PROCESSING, this::csv,
            Job.Type.NOTIFICATION, (p, n) -> Map.of("recipient", p.get("recipient"), "status", "SIMULATED"),
            Job.Type.DEMO_TASK, this::demo);
    private final JsonMapper mapper;

    Handlers(JsonMapper mapper) {
        this.mapper = mapper;
    }

    String execute(ExecutionStore.Claim claim) throws InterruptedException {
        var payload = mapper.readTree(claim.payload());
        if (mapper.writeValueAsBytes(payload).length > 65536) throw new IllegalArgumentException("Payload exceeds limit");
        Submission.validate(claim.type(), payload, claim.timeout(), claim.maxAttempts(), true);
        checkInterrupted();
        return encode(registry.get(claim.type()).run(payload, claim.number()));
    }

    String encode(Object output) {
        byte[] bytes = mapper.writeValueAsBytes(output);
        if (bytes.length > 256 * 1024) throw new IllegalArgumentException("Result exceeds limit");
        return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
    }

    private Object report(JsonNode payload, int attempt) throws InterruptedException {
        BigDecimal total = BigDecimal.ZERO;
        var rows = payload.get("rows");
        for (var row : rows) {
            checkInterrupted();
            total = total.add(row.get("amount").decimalValue());
        }
        return Map.of("rowCount", rows.size(), "total", total);
    }

    private Object csv(JsonNode payload, int attempt) throws InterruptedException {
        var lines = payload.get("csv").asString().lines().iterator();
        int[] nonEmpty = new int[lines.next().split(",", -1).length];
        int count = 0;
        while (lines.hasNext()) {
            checkInterrupted();
            String[] fields = lines.next().split(",", -1);
            for (int i = 0; i < fields.length; i++) {
                if (!fields[i].isEmpty()) nonEmpty[i]++;
            }
            count++;
        }
        return Map.of("rowCount", count, "nonEmptyByColumn", nonEmpty);
    }

    private Object demo(JsonNode payload, int attempt) throws InterruptedException {
        long start = System.nanoTime();
        Thread.sleep(payload.get("durationMs").intValue());
        if (attempt <= payload.path("failFirstAttempts").asInt(0)) throw new TransientFailure();
        return Map.of("elapsedMs", (System.nanoTime() - start) / 1_000_000);
    }

    private static void checkInterrupted() throws InterruptedException {
        if (Thread.interrupted()) throw new InterruptedException();
    }
}
