package com.taskforge.jobs;

import com.taskforge.api.Page;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/admin")
class AdminJobs {
    private final JobService jobs;

    private final WorkerRegistry workers;

    AdminJobs(JobService jobs, WorkerRegistry workers) {
        this.workers = workers;
        this.jobs = jobs;
    }

    @GetMapping("/workers")
    Page<WorkerRegistry.View> workers(@RequestParam(required = false) WorkerRegistry.Health health,
                                      @RequestParam(defaultValue = "0") int offset,
                                      @RequestParam(defaultValue = "20") int limit) {
        return workers.list(health, offset, limit);
    }

    @GetMapping("/jobs")
    Page<Job.Summary> list(@RequestParam(required = false) Long userId, @ModelAttribute JobService.Filters filters) {
        return jobs.list(userId, filters, false);
    }

    @GetMapping("/dead-letter")
    Page<Job.Summary> failed(@RequestParam(required = false) Long userId, @ModelAttribute JobService.Filters filters) {
        return jobs.list(userId, filters, true);
    }

    @GetMapping("/jobs/{id}")
    Job.Detail detail(@PathVariable long id) {
        return jobs.detail(id, null);
    }

    @PostMapping("/jobs/{id}/cancel")
    Job.Summary cancel(@PathVariable long id) {
        return jobs.cancel(id, null);
    }

    @PostMapping("/jobs/{id}/replay")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Job.Summary replay(@PathVariable long id) {
        return jobs.replay(id, null);
    }

    @GetMapping("/jobs/{id}/attempts")
    Page<JobService.Attempt> attempts(@PathVariable long id,
                                      @RequestParam(defaultValue = "0") int offset,
                                      @RequestParam(defaultValue = "20") int limit) {
        return jobs.attempts(id, null, offset, limit);
    }

    @GetMapping("/jobs/{id}/result")
    JobService.Result result(@PathVariable long id) {
        return jobs.result(id, null);
    }
}
