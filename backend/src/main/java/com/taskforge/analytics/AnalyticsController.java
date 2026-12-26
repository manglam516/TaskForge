package com.taskforge.analytics;

import java.security.Principal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.taskforge.api.Problem;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
@Transactional(readOnly = true, timeout = 5)
class AnalyticsController {
    private final JdbcTemplate db;

    AnalyticsController(JdbcTemplate db) {
        this.db = db;
    }

    enum Bucket { HOUR, DAY }

    record Window(Instant from, Instant to, Bucket bucket) {
        Window {
            if (to == null) to = Instant.now();
            if (to.isBefore(Instant.EPOCH)) throw Problem.invalid("Expected a date since 1970.");
            if (from == null) from = to.minus(Duration.ofDays(7));
            if (bucket == null) bucket = Bucket.DAY;
            if (from.isBefore(Instant.EPOCH) || to.isAfter(Instant.parse("9999-12-31T23:59:59Z"))
                    || !from.isBefore(to) || Duration.between(from, to).compareTo(Duration.ofDays(90)) > 0
                    || bucket == Bucket.HOUR && Duration.between(from, to).compareTo(Duration.ofDays(14)) > 0) {
                throw Problem.invalid("Expected an increasing range of up to 90 days or 14 days hourly.");
            }
        }
    }

    @GetMapping("/analytics/overview")
    List<Map<String, Object>> overview(Principal principal, @RequestParam(required = false) Instant from,
                                      @RequestParam(required = false) Instant to) {
        return counts(Long.parseLong(principal.getName()), new Window(from, to, null), "state");
    }

    @GetMapping("/analytics/job-types")
    List<Map<String, Object>> types(Principal principal, @RequestParam(required = false) Instant from,
                                   @RequestParam(required = false) Instant to) {
        return counts(Long.parseLong(principal.getName()), new Window(from, to, null), "type");
    }

    @GetMapping("/analytics/timeseries")
    List<Map<String, Object>> series(Principal principal, @RequestParam(required = false) Instant from,
                                    @RequestParam(required = false) Instant to,
                                    @RequestParam(defaultValue = "DAY") Bucket bucket) {
        return counts(Long.parseLong(principal.getName()), new Window(from, to, bucket), timeKey(bucket));
    }

    @GetMapping("/admin/analytics")
    @Transactional(readOnly = true, timeout = 5, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    Map<String, Object> system(@RequestParam(required = false) Instant from, @RequestParam(required = false) Instant to,
                               @RequestParam(defaultValue = "DAY") Bucket bucket) {
        var range = new Window(from, to, bucket);
        return Map.of("overview", counts(null, range, "state"), "timeseries", counts(null, range, timeKey(bucket)));
    }

    private String timeKey(Bucket bucket) {
        return "date_trunc('" + bucket.name() + "', created_at, 'UTC') AS bucket";
    }

    private List<Map<String, Object>> counts(Long owner, Window range, String key) {
        String query = "SELECT " + key + ", count(*) AS count FROM jobs WHERE created_at>=? AND created_at<?";
        var args = new java.util.ArrayList<Object>();
        args.add(Timestamp.from(range.from()));
        args.add(Timestamp.from(range.to()));
        if (owner != null) {
            query += " AND user_id=?";
            args.add(owner);
        }
        return db.queryForList(query + " GROUP BY 1 ORDER BY 1", args.toArray());
    }
}
