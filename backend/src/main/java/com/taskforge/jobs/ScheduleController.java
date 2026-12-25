package com.taskforge.jobs;

import java.security.Principal;
import java.sql.Timestamp;
import java.time.Instant;

import com.taskforge.api.Page;
import com.taskforge.api.Problem;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping("/api/v1/schedules")
@Transactional(readOnly = true)
class ScheduleController {
    private final EntityManager em;
    private final JdbcTemplate db;
    private final JsonMapper mapper;
    private final JobService jobs;

    ScheduleController(EntityManager em, JdbcTemplate db, JsonMapper mapper, JobService jobs) {
        this.em = em;
        this.db = db;
        this.mapper = mapper;
        this.jobs = jobs;
    }

    private Instant now() {
        return db.queryForObject("SELECT statement_timestamp()", Timestamp.class).toInstant();
    }

    private Schedule find(Principal principal, long id, boolean lock) {
        var query = em.createQuery("FROM Schedule WHERE userId=:owner AND id=:id", Schedule.class)
                .setParameter("owner", Long.parseLong(principal.getName())).setParameter("id", id);
        if (lock) query.setLockMode(LockModeType.PESSIMISTIC_WRITE);
        return query.getResultList().stream().findFirst().orElseThrow(Problem::missing);
    }

    private void checkSlot(long owner) {
        jobs.lockUser(owner);
        if (db.queryForObject("SELECT count(*) FROM schedules WHERE user_id=? AND state='ENABLED'",
                Long.class, owner) >= 20) {
            throw new Problem(429, "SCHEDULE_QUOTA_EXCEEDED", "Enabled schedule limit reached.");
        }
    }

    @PostMapping
    @Transactional
    @ResponseStatus(HttpStatus.CREATED)
    public Schedule.View create(Principal principal, @RequestBody JsonNode body) {
        Schedule schedule = new Schedule();
        schedule.userId = Long.parseLong(principal.getName());
        checkSlot(schedule.userId);
        schedule.createdAt = now();
        schedule.edit(body, mapper, schedule.createdAt);
        em.persist(schedule);
        return schedule.view(mapper);
    }

    @GetMapping
    public Page<Schedule.View> list(Principal principal, @RequestParam(required = false) Schedule.State state,
                                    @RequestParam(required = false) Job.Type type,
                                    @RequestParam(defaultValue = "0") int offset,
                                    @RequestParam(defaultValue = "20") int limit) {
        Page.check(offset, limit);
        String where = " FROM Schedule WHERE userId=:owner" + (state == null ? "" : " AND state=:state")
                + (type == null ? "" : " AND type=:type");
        var rows = em.createQuery(where + " ORDER BY createdAt DESC,id DESC", Schedule.class);
        var count = em.createQuery("SELECT count(*)" + where, Long.class);
        for (var q : java.util.List.of(rows, count)) {
            q.setParameter("owner", Long.parseLong(principal.getName()));
            if (state != null) q.setParameter("state", state);
            if (type != null) q.setParameter("type", type);
        }
        var items = rows.setFirstResult(offset).setMaxResults(limit).getResultList().stream()
                .map(s -> s.view(mapper)).toList();
        return new Page<>(items, offset, limit, count.getSingleResult());
    }

    @GetMapping("/{id}")
    public Schedule.View get(Principal principal, @PathVariable long id) {
        return find(principal, id, false).view(mapper);
    }

    @PatchMapping("/{id}")
    @Transactional
    public Schedule.View patch(Principal principal, @PathVariable long id, @RequestBody JsonNode body) {
        var schedule = find(principal, id, true);
        schedule.edit(body, mapper, now());
        return schedule.view(mapper);
    }

    @PostMapping("/{id}/pause")
    @Transactional
    public Schedule.View pause(Principal principal, @PathVariable long id) {
        return transition(principal, id, Schedule.State.PAUSED);
    }

    @PostMapping("/{id}/resume")
    @Transactional
    public Schedule.View resume(Principal principal, @PathVariable long id) {
        return transition(principal, id, Schedule.State.ENABLED);
    }

    private Schedule.View transition(Principal principal, long id, Schedule.State target) {
        var schedule = find(principal, id, true);
        if (schedule.state == target) throw new Problem(409, "SCHEDULE_STATE", "Already in requested state.");
        if (target == Schedule.State.ENABLED) checkSlot(schedule.userId);
        schedule.updatedAt = now();
        schedule.state = target;
        if (target == Schedule.State.ENABLED) schedule.reset(schedule.updatedAt);
        return schedule.view(mapper);
    }

    @GetMapping("/{id}/jobs")
    public Page<Job.Summary> history(Principal principal, @PathVariable long id, @ModelAttribute JobService.Filters filters) {
        return jobs.list(find(principal, id, false).userId, filters, false, id);
    }

    record Event(String id, String kind, String reason, Instant occurrenceAt, Instant rangeEnd, Instant createdAt) {}

    @GetMapping("/{id}/events")
    public Page<Event> events(Principal principal, @PathVariable long id,
                              @RequestParam(defaultValue = "0") int offset,
                              @RequestParam(defaultValue = "20") int limit) {
        find(principal, id, false);
        Page.check(offset, limit);
        var rows = db.query("""
                SELECT id,kind,reason,occurrence_at,range_end,created_at FROM schedule_events
                WHERE schedule_id=? ORDER BY created_at DESC,id DESC LIMIT ? OFFSET ?
                """, (r, i) -> new Event(r.getString(1), r.getString(2), r.getString(3),
                r.getTimestamp(4).toInstant(), r.getTimestamp(5).toInstant(), r.getTimestamp(6).toInstant()),
                id, limit, offset);
        return new Page<>(rows, offset, limit, db.queryForObject(
                "SELECT count(*) FROM schedule_events WHERE schedule_id=?", Long.class, id));
    }
}
