package com.taskforge.jobs;

import java.time.*;
import java.util.Set;

import com.taskforge.api.Problem;
import org.springframework.scheduling.support.CronExpression;

record CronTiming(CronExpression expression, ZoneId zone) {
    private static final Set<String> ZONES = ZoneId.getAvailableZoneIds();

    static CronTiming parse(String cron, String zone) {
        if (!ZONES.contains(zone)) throw Problem.invalid("Expected an IANA time zone.");
        if (!cron.matches("[0-9]{1,2} +.+")) throw Problem.invalid("Use one fixed second per minute.");
        try {
            return new CronTiming(CronExpression.parse(cron), ZoneId.of(zone));
        } catch (IllegalArgumentException e) {
            throw Problem.invalid("Expected a six-field Spring cron expression.");
        }
    }

    Instant next(Instant after) {
        // Search each constant-offset segment independently, including the start of a fold.
        var rules = zone.getRules();
        Instant cursor = after;
        for (int i = 0; i < 800; i++) {
            var offset = rules.getOffset(cursor);
            var start = LocalDateTime.ofInstant(cursor, offset);
            var local = expression.next(i == 0 ? start : start.minusNanos(1));
            if (local == null) break;
            var candidate = local.toInstant(offset);
            var transition = rules.nextTransition(cursor);
            if (transition == null || candidate.isBefore(transition.getInstant())) return candidate;
            cursor = transition.getInstant();
        }
        throw Problem.invalid("No reachable cron occurrence.");
    }
}
